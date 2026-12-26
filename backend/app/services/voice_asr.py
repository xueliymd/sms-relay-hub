"""Dual-engine Chinese voice-OTP ASR orchestrator (local-first + cloud fallback).

Design constraints:
- Local engine runs in a short-lived subprocess (``voice_asr_worker``) so idle
  memory usage is 0 MB and memory is freed immediately after each call.
- Cloud engine targets any OpenAI-compatible ``/audio/transcriptions`` endpoint
  (e.g. SiliconFlow ``FunAudioLLM/SenseVoiceSmall``, Bailian, Groq Whisper).
- Audio normalization converts ``m4a/amr/ogg/mp3/aac/opus`` or non-16kHz WAV to
  mono 16kHz 16-bit PCM WAV using ``ffmpeg`` when available, while already-valid
  16-bit PCM WAV passes straight through without requiring ``ffmpeg``.
- Both engines are optional and fallback is triggered automatically if the
  primary engine fails, returns empty text, or yields low confidence / no OTP.
"""

from __future__ import annotations

import importlib.util
import json
import logging
import shutil
import subprocess
import sys
import tempfile
import time
import wave
from collections.abc import Callable
from dataclasses import dataclass
from pathlib import Path
from typing import Any

import requests

from app.core.config import settings
from app.services.otp_parser import VoiceOtpResult, extract_voice_code

logger = logging.getLogger(__name__)

VOICE_ASR_ENGINES = frozenset({"local", "cloud", "none"})
# Reject truncated/placeholder files from interrupted manual downloads instead of
# reporting a broken local model as ready on the admin page.
MIN_MODEL_BYTES = 10 * 1024 * 1024
MIN_TOKENS_BYTES = 10 * 1024
VOICE_AUDIO_EXTENSIONS = {
    "audio/wav": ".wav",
    "audio/x-wav": ".wav",
    "audio/wave": ".wav",
    "audio/amr": ".amr",
    "audio/amr-wb": ".awb",
    "audio/mp4": ".m4a",
    "audio/m4a": ".m4a",
    "audio/x-m4a": ".m4a",
    "audio/aac": ".aac",
    "audio/ogg": ".ogg",
    "audio/opus": ".opus",
    "audio/mpeg": ".mp3",
    "audio/mp3": ".mp3",
    "audio/3gpp": ".3gp",
    "application/octet-stream": ".wav",
}


@dataclass(frozen=True)
class VoiceAsrConfig:
    enabled: bool = True
    primary_engine: str = "local"
    fallback_engine: str = "none"
    local_model_dir: str = "/data/voice-models/sensevoice-small-int8"
    cloud_api_url: str | None = None
    cloud_model: str = "FunAudioLLM/SenseVoiceSmall"
    cloud_api_key: str | None = None
    language: str = "zh"
    fallback_on_low_confidence: bool = True


@dataclass(frozen=True)
class VoiceAsrAttempt:
    engine: str
    ok: bool
    text: str
    otp_code: str | None
    confidence: str
    elapsed_ms: int
    error: str | None = None


@dataclass(frozen=True)
class VoiceAsrOutcome:
    transcript: str
    normalized_text: str
    otp_code: str | None
    confidence: str
    engine_used: str | None
    repeat_count: int
    attempts: tuple[VoiceAsrAttempt, ...]


def resolve_local_model_dir(model_dir: str) -> str:
    """Allow operators to point at either the model folder or its parent volume folder."""
    path = Path(model_dir)
    names = ("model.int8.onnx", "model.onnx")
    if any((path / name).is_file() for name in names):
        return str(path)
    nested = path / "sensevoice-small-int8"
    if any((nested / name).is_file() for name in names):
        return str(nested)
    return str(path)


def probe_local_asr_runtime(model_dir: str) -> dict[str, Any]:
    """Report local sherpa-onnx + ffmpeg + model-file readiness without loading the model."""
    sherpa_installed = importlib.util.find_spec("sherpa_onnx") is not None
    ffmpeg_path = shutil.which("ffmpeg")
    path = Path(resolve_local_model_dir(model_dir))
    tokens_ok = (path / "tokens.txt").is_file()
    model_file = None
    model_size = 0
    for candidate in ("model.int8.onnx", "model.onnx"):
        candidate_path = path / candidate
        if candidate_path.is_file():
            size = candidate_path.stat().st_size
            if size >= MIN_MODEL_BYTES:
                model_file = candidate
                model_size = size
                break
    try:
        tokens_size = (path / "tokens.txt").stat().st_size if tokens_ok else 0
    except OSError:
        tokens_ok = False
        tokens_size = 0
    tokens_ok = tokens_ok and tokens_size >= MIN_TOKENS_BYTES
    model_ready = tokens_ok and model_file is not None
    return {
        "sherpa_onnx_installed": sherpa_installed,
        "ffmpeg_available": ffmpeg_path is not None,
        "model_dir": str(path),
        "model_file": model_file,
        "model_size_bytes": model_size,
        "tokens_present": tokens_ok,
        "ready": sherpa_installed and model_ready,
    }


def _guess_extension(filename: str | None, content_type: str | None) -> str:
    if filename:
        suffix = Path(filename).suffix.lower()
        if suffix in {".wav", ".amr", ".awb", ".m4a", ".aac", ".ogg", ".opus", ".mp3", ".3gp", ".pcm"}:
            return suffix
    normalized_ct = (content_type or "").split(";", 1)[0].strip().lower()
    return VOICE_AUDIO_EXTENSIONS.get(normalized_ct, ".wav")


def _is_valid_16bit_wav(path: Path) -> bool:
    try:
        with wave.open(str(path), "rb") as wav_file:
            return wav_file.getsampwidth() == 2 and wav_file.getnchannels() >= 1 and wav_file.getframerate() >= 8000
    except (wave.Error, EOFError, OSError):
        return False


def _prepare_wav_for_local_asr(source_path: Path, work_dir: Path) -> Path:
    if source_path.suffix.lower() == ".wav" and _is_valid_16bit_wav(source_path):
        return source_path
    ffmpeg = shutil.which("ffmpeg")
    if not ffmpeg:
        if _is_valid_16bit_wav(source_path):
            return source_path
        raise RuntimeError(
            f"Audio format {source_path.suffix or 'unknown'} requires ffmpeg to convert to 16kHz PCM WAV"
        )
    target_wav = work_dir / "normalized.wav"
    proc = subprocess.run(
        [
            ffmpeg,
            "-y",
            "-loglevel",
            "error",
            "-i",
            str(source_path),
            "-ac",
            "1",
            "-ar",
            "16000",
            "-c:a",
            "pcm_s16le",
            str(target_wav),
        ],
        capture_output=True,
        text=True,
        timeout=20,
        check=False,
    )
    if proc.returncode != 0 or not target_wav.is_file():
        detail = (proc.stderr or "").strip()[:200] or f"exit {proc.returncode}"
        raise RuntimeError(f"ffmpeg conversion failed: {detail}")
    return target_wav


def _transcribe_local_subprocess(
    audio_bytes: bytes,
    *,
    filename: str | None,
    content_type: str | None,
    config: VoiceAsrConfig,
) -> str:
    ext = _guess_extension(filename, content_type)
    with tempfile.TemporaryDirectory(prefix="sms-relay-asr-") as tmp:
        work_dir = Path(tmp)
        source_path = work_dir / f"input{ext}"
        source_path.write_bytes(audio_bytes)
        wav_path = _prepare_wav_for_local_asr(source_path, work_dir)
        proc = subprocess.run(
            [
                sys.executable,
                "-m",
                "app.services.voice_asr_worker",
                "--audio",
                str(wav_path),
                "--model-dir",
                resolve_local_model_dir(config.local_model_dir),
                "--language",
                config.language or "zh",
                "--num-threads",
                str(settings.voice_asr_num_threads),
            ],
            capture_output=True,
            text=True,
            timeout=settings.voice_asr_local_timeout_seconds,
            check=False,
        )
    stdout = (proc.stdout or "").strip()
    if not stdout:
        stderr = (proc.stderr or "").strip()[:200]
        raise RuntimeError(f"local ASR worker returned empty output (code={proc.returncode}): {stderr}")
    try:
        payload = json.loads(stdout.splitlines()[-1])
    except json.JSONDecodeError as exc:
        raise RuntimeError(f"local ASR worker returned invalid JSON: {stdout[:200]}") from exc
    if not payload.get("ok"):
        raise RuntimeError(str(payload.get("error") or "local ASR worker failed"))
    return str(payload.get("text") or "").strip()


def _transcribe_cloud_api(
    audio_bytes: bytes,
    *,
    filename: str | None,
    content_type: str | None,
    config: VoiceAsrConfig,
) -> str:
    url = (config.cloud_api_url or "").strip()
    api_key = (config.cloud_api_key or "").strip()
    if not url:
        raise RuntimeError("cloud_api_url is not configured")
    if not api_key:
        raise RuntimeError("cloud_api_key is not configured")

    ext = _guess_extension(filename, content_type)
    upload_name = filename or f"voice_call{ext}"
    mime = (content_type or "audio/wav").split(";", 1)[0].strip() or "audio/wav"

    response = requests.post(
        url,
        headers={"Authorization": f"Bearer {api_key}"},
        files={"file": (upload_name, audio_bytes, mime)},
        data={
            "model": config.cloud_model or "FunAudioLLM/SenseVoiceSmall",
            "language": config.language or "zh",
        },
        timeout=settings.voice_asr_cloud_timeout_seconds,
    )
    if response.status_code >= 400:
        raise RuntimeError(f"cloud ASR HTTP {response.status_code}")
    try:
        payload = response.json()
    except ValueError:
        text = response.text.strip()
        if text:
            return text
        raise RuntimeError("cloud ASR returned empty response") from None
    if isinstance(payload, dict):
        text = payload.get("text") or payload.get("transcript") or ""
        if isinstance(text, str):
            return text.strip()
    raise RuntimeError("cloud ASR JSON missing text field")


LocalTranscriberFn = Callable[[bytes, str | None, str | None, VoiceAsrConfig], str]
CloudTranscriberFn = Callable[[bytes, str | None, str | None, VoiceAsrConfig], str]


class VoiceAsrService:
    """Orchestrates primary + fallback ASR engines and OTP extraction."""

    def __init__(
        self,
        *,
        local_fn: LocalTranscriberFn | None = None,
        cloud_fn: CloudTranscriberFn | None = None,
    ) -> None:
        self._local_fn = local_fn
        self._cloud_fn = cloud_fn

    def _run_engine(
        self,
        engine: str,
        audio_bytes: bytes,
        *,
        filename: str | None,
        content_type: str | None,
        config: VoiceAsrConfig,
    ) -> tuple[VoiceAsrAttempt, VoiceOtpResult]:
        started = time.monotonic()
        try:
            if engine == "local":
                if self._local_fn is not None:
                    text = self._local_fn(audio_bytes, filename, content_type, config)
                else:
                    text = _transcribe_local_subprocess(
                        audio_bytes,
                        filename=filename,
                        content_type=content_type,
                        config=config,
                    )
            elif engine == "cloud":
                if self._cloud_fn is not None:
                    text = self._cloud_fn(audio_bytes, filename, content_type, config)
                else:
                    text = _transcribe_cloud_api(
                        audio_bytes,
                        filename=filename,
                        content_type=content_type,
                        config=config,
                    )
            else:
                raise RuntimeError(f"Unsupported ASR engine: {engine}")
            parsed = extract_voice_code(text)
            elapsed_ms = int((time.monotonic() - started) * 1000)
            attempt = VoiceAsrAttempt(
                engine=engine,
                ok=True,
                text=text,
                otp_code=parsed.code,
                confidence=parsed.confidence,
                elapsed_ms=elapsed_ms,
            )
            return attempt, parsed
        except Exception as exc:
            elapsed_ms = int((time.monotonic() - started) * 1000)
            logger.warning("Voice ASR engine=%s failed: %s", engine, type(exc).__name__)
            empty_parsed = extract_voice_code("")
            attempt = VoiceAsrAttempt(
                engine=engine,
                ok=False,
                text="",
                otp_code=None,
                confidence="low",
                elapsed_ms=elapsed_ms,
                error=str(exc)[:240],
            )
            return attempt, empty_parsed

    def transcribe_and_extract(
        self,
        audio_bytes: bytes,
        *,
        filename: str | None = None,
        content_type: str | None = None,
        config: VoiceAsrConfig,
    ) -> VoiceAsrOutcome:
        if not config.enabled:
            raise RuntimeError("voice_asr_disabled")
        if not audio_bytes:
            raise ValueError("audio payload is empty")
        if len(audio_bytes) > settings.voice_asr_max_audio_bytes:
            raise ValueError("audio payload exceeds maximum allowed size")

        engines: list[str] = []
        if config.primary_engine in {"local", "cloud"}:
            engines.append(config.primary_engine)
        if config.fallback_engine in {"local", "cloud"} and config.fallback_engine not in engines:
            engines.append(config.fallback_engine)
        if not engines:
            raise RuntimeError("no_voice_asr_engine_configured")

        attempts: list[VoiceAsrAttempt] = []
        best_attempt: VoiceAsrAttempt | None = None
        best_parsed: VoiceOtpResult | None = None

        confidence_rank = {"low": 0, "medium": 1, "high": 2}

        for index, engine in enumerate(engines):
            attempt, parsed = self._run_engine(
                engine,
                audio_bytes,
                filename=filename,
                content_type=content_type,
                config=config,
            )
            attempts.append(attempt)

            if attempt.ok:
                if best_attempt is None or best_parsed is None:
                    best_attempt, best_parsed = attempt, parsed
                else:
                    new_score = (
                        1 if parsed.code else 0,
                        confidence_rank.get(parsed.confidence, 0),
                        parsed.repeat_count,
                        len(attempt.text),
                    )
                    old_score = (
                        1 if best_parsed.code else 0,
                        confidence_rank.get(best_parsed.confidence, 0),
                        best_parsed.repeat_count,
                        len(best_attempt.text),
                    )
                    if new_score > old_score:
                        best_attempt, best_parsed = attempt, parsed

            # "fallback_on_low_confidence" means low confidence only. A keyword-matched
            # code spoken once has medium confidence and is already usable; re-running
            # cloud ASR for it doubles latency, uploads audio unnecessarily, and delays
            # OTP delivery. Fall back only on engine error/no code (low confidence),
            # or on any code when the operator explicitly disables low-confidence
            # fallback (legacy switch behavior).
            if index == 0 and attempt.ok and parsed.code is not None:
                if parsed.confidence != "low" or not config.fallback_on_low_confidence:
                    break

        if best_attempt is None or best_parsed is None:
            return VoiceAsrOutcome(
                transcript="",
                normalized_text="",
                otp_code=None,
                confidence="low",
                engine_used=None,
                repeat_count=0,
                attempts=tuple(attempts),
            )

        return VoiceAsrOutcome(
            transcript=best_attempt.text,
            normalized_text=best_parsed.normalized_text,
            otp_code=best_parsed.code,
            confidence=best_parsed.confidence,
            engine_used=best_attempt.engine,
            repeat_count=best_parsed.repeat_count,
            attempts=tuple(attempts),
        )


voice_asr_service = VoiceAsrService()
