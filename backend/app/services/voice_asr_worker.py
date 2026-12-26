"""On-demand isolated subprocess worker for local sherpa-onnx Chinese ASR.

Running local ASR inside a short-lived child process guarantees zero resident
RAM overhead when idle: the ONNX model is loaded only for the duration of a
single voice-OTP call (typically 1-3 seconds) and all memory is returned to
the OS immediately when the child process exits.
"""

from __future__ import annotations

import argparse
import json
import sys
import wave
from pathlib import Path
from typing import Any


def _load_wav_mono_float32(wav_path: Path) -> tuple[list[float], int]:
    with wave.open(str(wav_path), "rb") as wav_file:
        channels = wav_file.getnchannels()
        sample_width = wav_file.getsampwidth()
        sample_rate = wav_file.getframerate()
        frame_count = wav_file.getnframes()
        raw = wav_file.readframes(frame_count)
    if sample_width != 2:
        raise ValueError(f"Unsupported WAV sample width: {sample_width * 8} bits (expected 16-bit PCM)")
    if channels < 1:
        raise ValueError("WAV file has no channels")
    import struct

    total_samples = len(raw) // 2
    ints = struct.unpack(f"<{total_samples}h", raw)
    if channels == 1:
        samples = [sample / 32768.0 for sample in ints]
    else:
        samples = []
        for offset in range(0, total_samples, channels):
            frame = ints[offset : offset + channels]
            samples.append(sum(frame) / (channels * 32768.0))
    return samples, sample_rate


def _find_model_files(model_dir: Path) -> tuple[str, Path, Path]:
    tokens = model_dir / "tokens.txt"
    if not tokens.is_file():
        raise FileNotFoundError(f"Missing tokens.txt in {model_dir}")

    # SenseVoice int8 / fp32 ONNX layout
    for candidate in ("model.int8.onnx", "model.onnx"):
        model_file = model_dir / candidate
        if model_file.is_file():
            # Distinguish SenseVoice vs Paraformer by filename or sibling metadata
            lower_name = model_dir.name.lower()
            if "paraformer" in lower_name:
                return "paraformer", model_file, tokens
            return "sensevoice", model_file, tokens

    raise FileNotFoundError(f"No model.int8.onnx or model.onnx found in {model_dir}")


def run_local_asr(
    *,
    audio_path: Path,
    model_dir: Path,
    language: str,
    num_threads: int,
) -> dict[str, Any]:
    try:
        import sherpa_onnx  # type: ignore[import-not-found]
    except ImportError as exc:
        raise RuntimeError(
            "sherpa-onnx is not installed in the backend environment"
        ) from exc

    model_kind, model_file, tokens_file = _find_model_files(model_dir)
    samples, sample_rate = _load_wav_mono_float32(audio_path)
    if not samples:
        return {"text": "", "model_kind": model_kind, "sample_rate": sample_rate}

    if model_kind == "paraformer":
        recognizer = sherpa_onnx.OfflineRecognizer.from_paraformer(
            paraformer=str(model_file),
            tokens=str(tokens_file),
            num_threads=num_threads,
            decoding_method="greedy_search",
            debug=False,
        )
    else:
        recognizer = sherpa_onnx.OfflineRecognizer.from_sense_voice(
            model=str(model_file),
            tokens=str(tokens_file),
            language=language or "zh",
            use_itn=True,
            num_threads=num_threads,
            debug=False,
        )

    stream = recognizer.create_stream()
    stream.accept_waveform(sample_rate, samples)
    recognizer.decode_stream(stream)
    text = str(getattr(stream.result, "text", "") or "").strip()
    return {
        "text": text,
        "model_kind": model_kind,
        "sample_rate": sample_rate,
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Run isolated local sherpa-onnx ASR once.")
    parser.add_argument("--audio", required=True, help="Path to 16-bit PCM WAV audio file")
    parser.add_argument("--model-dir", required=True, help="Directory containing model.int8.onnx and tokens.txt")
    parser.add_argument("--language", default="zh", help="Language code, default zh")
    parser.add_argument("--num-threads", type=int, default=2, help="ONNX runtime CPU threads")
    args = parser.parse_args(argv)
    try:
        result = run_local_asr(
            audio_path=Path(args.audio),
            model_dir=Path(args.model_dir),
            language=args.language,
            num_threads=max(1, args.num_threads),
        )
    except Exception as exc:
        sys.stdout.write(json.dumps({"ok": False, "error": str(exc)}, ensure_ascii=False))
        return 1
    sys.stdout.write(json.dumps({"ok": True, **result}, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
