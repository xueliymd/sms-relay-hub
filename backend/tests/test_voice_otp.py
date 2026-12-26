from __future__ import annotations

import base64
import hashlib
import hmac
import io
import json
import os
import time
import wave
from pathlib import Path
from typing import Any

import pytest

from app.api import relay as relay_api
from app.services.otp_parser import extract_code, extract_voice_code, normalize_voice_transcript
from app.services.voice_asr import (
    MIN_MODEL_BYTES,
    MIN_TOKENS_BYTES,
    VoiceAsrConfig,
    VoiceAsrService,
    probe_local_asr_runtime,
)


def _make_silence_wav(duration_ms: int = 200, sample_rate: int = 16000) -> bytes:
    buf = io.BytesIO()
    num_frames = int(sample_rate * duration_ms / 1000)
    with wave.open(buf, "wb") as wav_file:
        wav_file.setnchannels(1)
        wav_file.setsampwidth(2)
        wav_file.setframerate(sample_rate)
        wav_file.writeframes(b"\x00\x00" * num_frames)
    return buf.getvalue()


def _sign_hmac(secret: str, raw: bytes, device_id: str, nonce: str) -> dict[str, str]:
    ts = str(int(time.time()))
    body_hash = hashlib.sha256(raw).hexdigest()
    canonical = f"{ts}\n{nonce}\n{body_hash}".encode()
    key = base64.urlsafe_b64decode(secret + "=" * (-len(secret) % 4))
    sig = base64.urlsafe_b64encode(hmac.new(key, canonical, hashlib.sha256).digest()).decode().rstrip("=")
    return {
        "X-Device-Id": device_id,
        "X-Timestamp": ts,
        "X-Nonce": nonce,
        "X-Signature": sig,
    }


def test_normalize_and_extract_chinese_voice_otp() -> None:
    text = "您好，您的验证码是 幺 两 三 四 五 六，再为您播报一遍，1 2 3 4 5 6，切勿泄露。"
    normalized = normalize_voice_transcript(text)
    assert "123456" in normalized
    result = extract_voice_code(text)
    assert result.code == "123456"
    assert result.confidence == "high"
    assert result.repeat_count == 2

    concat_result = extract_voice_code("您的语音验证码是482910482910，五分钟内有效")
    assert concat_result.code == "482910"
    assert concat_result.confidence == "high"
    assert concat_result.repeat_count == 2

    cn_plain = extract_voice_code("您的动态码为四八洞九幺七，请勿告诉他人")
    assert cn_plain.code == "480917"
    assert cn_plain.confidence == "medium"

    # Standard extract_code also handles spoken Chinese digits when keyword exists
    assert extract_code("您的验证码是 幺 洞 拐 勾 五 二") == "107952"


def test_dual_engine_local_first_then_cloud_fallback() -> None:
    calls: list[str] = []

    def fake_local(audio: bytes, filename: str | None, ct: str | None, cfg: VoiceAsrConfig) -> str:
        calls.append("local")
        raise RuntimeError("local model missing")

    def fake_cloud(audio: bytes, filename: str | None, ct: str | None, cfg: VoiceAsrConfig) -> str:
        calls.append("cloud")
        return "您的验证码是 6 5 4 3 2 1，重复一遍 6 5 4 3 2 1"

    svc = VoiceAsrService(local_fn=fake_local, cloud_fn=fake_cloud)
    cfg = VoiceAsrConfig(
        enabled=True,
        primary_engine="local",
        fallback_engine="cloud",
        cloud_api_url="https://example.invalid/v1/audio/transcriptions",
        cloud_api_key="test-key",
    )
    outcome = svc.transcribe_and_extract(_make_silence_wav(), config=cfg)
    assert calls == ["local", "cloud"]
    assert outcome.engine_used == "cloud"
    assert outcome.otp_code == "654321"
    assert outcome.confidence == "high"
    assert len(outcome.attempts) == 2
    assert outcome.attempts[0].ok is False
    assert outcome.attempts[1].ok is True


def test_dual_engine_skips_fallback_when_primary_high_confidence() -> None:
    calls: list[str] = []

    def fake_local(audio: bytes, filename: str | None, ct: str | None, cfg: VoiceAsrConfig) -> str:
        calls.append("local")
        return "您的验证码是 987654，再播报一遍 987654"

    def fake_cloud(audio: bytes, filename: str | None, ct: str | None, cfg: VoiceAsrConfig) -> str:
        calls.append("cloud")
        return "不应被调用"

    svc = VoiceAsrService(local_fn=fake_local, cloud_fn=fake_cloud)
    cfg = VoiceAsrConfig(
        enabled=True,
        primary_engine="local",
        fallback_engine="cloud",
        fallback_on_low_confidence=True,
    )
    outcome = svc.transcribe_and_extract(_make_silence_wav(), config=cfg)
    assert calls == ["local"]
    assert outcome.engine_used == "local"
    assert outcome.otp_code == "987654"
    assert outcome.confidence == "high"


def test_voice_asr_settings_policy_window_and_ingest_end_to_end(
    client: Any,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    admin_headers = {"X-Admin-Token": os.environ["ADMIN_TOKEN"]}
    # 1. Configure ASR settings (local primary + cloud fallback with encrypted API key)
    resp = client.get("/api/v1/admin/voice-asr", headers=admin_headers)
    assert resp.status_code == 200
    assert resp.json()["primary_engine"] == "local"

    update_resp = client.put(
        "/api/v1/admin/voice-asr",
        headers=admin_headers,
        json={
            "enabled": True,
            "primary_engine": "local",
            "fallback_engine": "cloud",
            "local_model_dir": "/data/voice-models/sensevoice-small-int8",
            "cloud_api_url": "https://api.siliconflow.cn/v1/audio/transcriptions",
            "cloud_model": "FunAudioLLM/SenseVoiceSmall",
            "cloud_api_key": "sk-test-voice-secret-key",
            "language": "zh",
            "fallback_on_low_confidence": True,
        },
    )
    assert update_resp.status_code == 200
    body = update_resp.json()
    assert body["cloud_api_key_configured"] is True
    assert "sk-test-voice-secret-key" not in json.dumps(body)

    # 2. Create an android_app device, bind a SIM phone number, and configure voice policy
    dev_resp = client.post(
        "/api/v1/admin/devices",
        headers=admin_headers,
        json={"name": "VoiceTestAndroid", "client_type": "android_app", "auth_kind": "hmac"},
    )
    assert dev_resp.status_code == 201
    dev = dev_resp.json()
    device_id = dev["device"]["id"]
    hmac_secret = dev["credential"]["secret"]

    sim_resp = client.put(
        f"/api/v1/admin/devices/{device_id}/sim-profiles/0",
        headers=admin_headers,
        json={"phone_number": "13800138000", "carrier_name": "CMCC", "source": "manual"},
    )
    assert sim_resp.status_code == 200

    policy_resp = client.put(
        f"/api/v1/admin/devices/{device_id}/voice-policy",
        headers=admin_headers,
        json={
            "enabled": True,
            "mode": "window",
            "answer_delay_seconds": 2,
            "max_record_seconds": 30,
            "auto_hangup": True,
            "caller_prefixes": ["95", "400", "0"],
            "allow_unknown_callers": True,
        },
    )
    assert policy_resp.status_code == 200
    assert policy_resp.json()["window_active"] is False

    # 3. Open voice window via script API token by phone_number
    client_resp = client.post("/api/v1/admin/api-clients", headers=admin_headers)
    assert client_resp.status_code == 201
    script_token = client_resp.json()["token"]

    win_resp = client.post(
        "/api/v1/voice/window",
        headers={"Authorization": f"Bearer {script_token}"},
        json={"phone_number": "13800138000", "ttl_seconds": 180},
    )
    assert win_resp.status_code == 200
    assert win_resp.json()["opened"] == 1
    assert win_resp.json()["policies"][0]["window_active"] is True

    # 4. Device polls its active voice policy via HMAC
    poll_headers = _sign_hmac(hmac_secret, b"", device_id, "nonce-poll-voice-1")
    dev_policy_resp = client.get(f"/api/v1/devices/{device_id}/voice-policy", headers=poll_headers)
    assert dev_policy_resp.status_code == 200
    assert dev_policy_resp.json()["should_auto_answer_now"] is True
    assert dev_policy_resp.json()["window_active"] is True

    # 5. Stub ASR service and upload recorded voice call via /api/v1/ingest/voice-call
    fake_service = VoiceAsrService(
        local_fn=lambda audio, fn, ct, cfg: "您好，您的验证码是 幺 九 五 八 三 二，再说一遍 1 9 5 8 3 2",
    )
    monkeypatch.setattr(relay_api, "voice_asr_service", fake_service)

    wav_bytes = _make_silence_wav()
    upload_payload = {
        "schema_version": 1,
        "client_message_id": "voice-call-test-001",
        "sender": "95533",
        "received_at": "2026-12-23T12:00:00+08:00",
        "sim_slot": 0,
        "audio_format": "wav",
        "duration_seconds": 18.5,
        "audio_base64": base64.b64encode(wav_bytes).decode("ascii"),
    }
    raw_upload = json.dumps(upload_payload).encode("utf-8")
    ingest_headers = {
        **_sign_hmac(hmac_secret, raw_upload, device_id, "nonce-voice-upload-1"),
        "Content-Type": "application/json",
        "X-Idempotency-Key": "voice-call-test-001",
    }
    ingest_resp = client.post("/api/v1/ingest/voice-call", content=raw_upload, headers=ingest_headers)
    assert ingest_resp.status_code == 201
    ingest_data = ingest_resp.json()
    assert ingest_data["accepted"] is True
    assert ingest_data["otp_code"] == "195832"
    assert ingest_data["confidence"] == "high"
    assert ingest_data["engine_used"] == "local"

    # 6. Script claims OTP from the standard /api/v1/otp/claim endpoint (zero downstream change)
    claim_resp = client.post(
        "/api/v1/otp/claim",
        headers={"Authorization": f"Bearer {script_token}"},
        json={"phone_number": "13800138000"},
    )
    assert claim_resp.status_code == 200
    assert claim_resp.json()["code"] == "195832"

    # 7. Admin message list displays source="voice_call" and transcript
    msgs_resp = client.get("/api/v1/admin/messages", headers=admin_headers)
    assert msgs_resp.status_code == 200
    msgs = msgs_resp.json()
    assert len(msgs) == 1
    assert msgs[0]["source"] == "voice_call"
    assert "195832" in msgs[0]["body"]
    assert msgs[0]["metadata"]["asr_engine"] == "local"
    assert msgs[0]["metadata"]["asr_confidence"] == "high"

    # 8. Admin test endpoint works with uploaded audio
    test_resp = client.post(
        "/api/v1/admin/voice-asr/test",
        headers=admin_headers,
        json={
            "audio_base64": base64.b64encode(wav_bytes).decode("ascii"),
            "audio_filename": "sample.wav",
            "content_type": "audio/wav",
        },
    )
    assert test_resp.status_code == 200
    assert test_resp.json()["otp_code"] == "195832"

    # 9. iOS WebMessage Bearer device can poll /api/v1/devices/self/voice-policy
    ios_dev = client.post(
        "/api/v1/admin/devices",
        headers=admin_headers,
        json={"name": "iPhone6-Voice", "client_type": "ios_webmessage", "auth_kind": "bearer"},
    )
    assert ios_dev.status_code == 201
    ios_id = ios_dev.json()["device"]["id"]
    ios_token = ios_dev.json()["credential"]["secret"]
    client.post(
        f"/api/v1/admin/devices/{ios_id}/voice-window",
        headers=admin_headers,
        json={"ttl_seconds": 120},
    )
    self_pol = client.get(
        "/api/v1/devices/self/voice-policy",
        headers={"Authorization": f"Bearer {ios_token}"},
    )
    assert self_pol.status_code == 200
    assert self_pol.json()["window_active"] is True
    assert self_pol.json()["window_expires_epoch"] > 0

    # 10. Root module latest & Magisk/KSU update.json endpoints respond cleanly
    root_latest = client.get("/api/v1/releases/root/latest?current_version_code=1")
    assert root_latest.status_code == 200
    assert root_latest.json()["update_available"] is True
    update_json = client.get("/api/v1/releases/root/update.json")
    assert update_json.status_code == 200
    u_body = update_json.json()
    assert u_body["versionCode"] >= 1
    assert u_body["zipUrl"].endswith(".zip")
    assert "/api/v1/releases/root/changelog.md" in u_body["changelog"]


_DUAL_SIM_PHONE_0 = "13800138000"
_DUAL_SIM_PHONE_1 = "139" "1234" "5678"


def _create_dual_sim_device(client: Any, admin_headers: dict[str, str], client_type: str) -> tuple[str, str]:
    dev_resp = client.post(
        "/api/v1/admin/devices",
        headers=admin_headers,
        json={"name": f"VoiceDualSim-{client_type}-{time.time_ns()}", "client_type": client_type, "auth_kind": "hmac"},
    )
    assert dev_resp.status_code == 201, dev_resp.text
    dev = dev_resp.json()
    device_id = dev["device"]["id"]
    hmac_secret = dev["credential"]["secret"]
    for slot, phone in ((0, _DUAL_SIM_PHONE_0), (1, _DUAL_SIM_PHONE_1)):
        sim_resp = client.put(
            f"/api/v1/admin/devices/{device_id}/sim-profiles/{slot}",
            headers=admin_headers,
            json={"phone_number": phone, "carrier_name": "CMCC", "source": "manual"},
        )
        assert sim_resp.status_code == 200, sim_resp.text
    return device_id, hmac_secret


def _voice_json_body(client_message_id: str, audio: bytes, **extra: Any) -> dict[str, Any]:
    payload: dict[str, Any] = {
        "schema_version": 1,
        "client_message_id": client_message_id,
        "sender": "95533",
        "audio_format": "wav",
        "audio_base64": base64.b64encode(audio).decode("ascii"),
    }
    payload.update(extra)
    return payload


def _post_voice_json(
    client: Any,
    device_id: str,
    hmac_secret: str,
    payload: dict[str, Any],
    nonce: str,
    extra_headers: dict[str, str] | None = None,
) -> Any:
    raw = json.dumps(payload).encode("utf-8")
    headers = {
        **_sign_hmac(hmac_secret, raw, device_id, nonce),
        "Content-Type": "application/json",
        "X-Idempotency-Key": str(payload["client_message_id"]),
    }
    if extra_headers:
        headers.update(extra_headers)
    return client.post("/api/v1/ingest/voice-call", content=raw, headers=headers)


def _post_voice_binary(
    client: Any,
    device_id: str,
    hmac_secret: str,
    audio: bytes,
    client_message_id: str,
    nonce: str,
    extra_headers: dict[str, str] | None = None,
) -> Any:
    headers = {
        **_sign_hmac(hmac_secret, audio, device_id, nonce),
        "Content-Type": "audio/wav",
        "X-Idempotency-Key": client_message_id,
    }
    if extra_headers:
        headers.update(extra_headers)
    return client.post("/api/v1/ingest/voice-call", content=audio, headers=headers)


def _claim_by_phone(client: Any, script_token: str, phone_number: str) -> Any:
    return client.post(
        "/api/v1/otp/claim",
        headers={"Authorization": f"Bearer {script_token}"},
        json={"phone_number": phone_number},
    )


@pytest.mark.parametrize("client_type", ["android_app", "root_module"])
def test_voice_upload_dual_sim_slot_routing_isolation_and_claim(
    client: Any,
    monkeypatch: pytest.MonkeyPatch,
    client_type: str,
) -> None:
    admin_headers = {"X-Admin-Token": os.environ["ADMIN_TOKEN"]}
    device_id, hmac_secret = _create_dual_sim_device(client, admin_headers, client_type)

    transcripts = iter(
        [
            "您的验证码是 1 9 5 8 3 2，再播报一遍 1 9 5 8 3 2",
            "您的验证码是 6 5 4 3 2 1，再播报一遍 6 5 4 3 2 1",
            "您的验证码是 9 8 7 6 5 4，再播报一遍 9 8 7 6 5 4",
            "您的验证码是 1 2 3 4 5 6，再播报一遍 1 2 3 4 5 6",
        ]
    )
    fake_service = VoiceAsrService(local_fn=lambda audio, fn, ct, cfg: next(transcripts))
    monkeypatch.setattr(relay_api, "voice_asr_service", fake_service)

    wav = _make_silence_wav()

    sim0_resp = _post_voice_json(
        client,
        device_id,
        hmac_secret,
        _voice_json_body("dual-sim-0-json", wav, sim_slot=0),
        "nonce-dual-sim-0-json",
    )
    assert sim0_resp.status_code == 201, sim0_resp.text
    assert sim0_resp.json()["otp_code"] == "195832"

    sim1_resp = _post_voice_json(
        client,
        device_id,
        hmac_secret,
        _voice_json_body("dual-sim-1-json", wav, sim_slot=1),
        "nonce-dual-sim-1-json",
    )
    assert sim1_resp.status_code == 201, sim1_resp.text
    assert sim1_resp.json()["otp_code"] == "654321"

    sim1_header_resp = _post_voice_binary(
        client,
        device_id,
        hmac_secret,
        wav,
        "dual-sim-1-header",
        "nonce-dual-sim-1-header",
        extra_headers={"X-Sim-Slot": "1"},
    )
    assert sim1_header_resp.status_code == 201, sim1_header_resp.text
    assert sim1_header_resp.json()["otp_code"] == "987654"

    no_slot_resp = _post_voice_json(
        client,
        device_id,
        hmac_secret,
        _voice_json_body("dual-sim-none", wav),
        "nonce-dual-sim-none",
    )
    assert no_slot_resp.status_code == 201, no_slot_resp.text
    assert no_slot_resp.json()["otp_code"] == "123456"

    messages = client.get(
        "/api/v1/admin/messages",
        headers=admin_headers,
        params={"source": "voice_call", "limit": 100},
    ).json()
    assert len(messages) == 4
    by_id = {item["id"]: item for item in messages}
    assert by_id[sim0_resp.json()["message_id"]]["sim_slot"] == 0
    assert by_id[sim0_resp.json()["message_id"]]["receiving_identity_status"] == "resolved"
    assert by_id[sim1_resp.json()["message_id"]]["sim_slot"] == 1
    assert by_id[sim1_resp.json()["message_id"]]["receiving_identity_status"] == "resolved"
    assert by_id[sim1_header_resp.json()["message_id"]]["sim_slot"] == 1
    assert by_id[sim1_header_resp.json()["message_id"]]["receiving_identity_status"] == "resolved"
    assert by_id[no_slot_resp.json()["message_id"]]["sim_slot"] is None
    assert by_id[no_slot_resp.json()["message_id"]]["receiving_identity_status"] == "conflict"

    slot1_messages = client.get(
        "/api/v1/admin/messages",
        headers=admin_headers,
        params={"source": "voice_call", "sim_slot": 1},
    ).json()
    assert {item["id"] for item in slot1_messages} == {
        sim1_resp.json()["message_id"],
        sim1_header_resp.json()["message_id"],
    }

    script_resp = client.post("/api/v1/admin/api-clients", headers=admin_headers)
    assert script_resp.status_code == 201
    script_token = script_resp.json()["token"]

    claim0 = _claim_by_phone(client, script_token, _DUAL_SIM_PHONE_0)
    assert claim0.status_code == 200, claim0.text
    assert claim0.json()["code"] == "195832"
    assert claim0.json()["message_id"] == sim0_resp.json()["message_id"]

    claim1_first = _claim_by_phone(client, script_token, _DUAL_SIM_PHONE_1)
    claim1_second = _claim_by_phone(client, script_token, _DUAL_SIM_PHONE_1)
    assert claim1_first.status_code == 200 and claim1_second.status_code == 200
    assert {
        (claim1_first.json()["message_id"], claim1_first.json()["code"]),
        (claim1_second.json()["message_id"], claim1_second.json()["code"]),
    } == {
        (sim1_resp.json()["message_id"], "654321"),
        (sim1_header_resp.json()["message_id"], "987654"),
    }

    # The no-sim_slot upload has conflict identity on a 2-SIM device, so it must
    # not be claimable under either bound phone number.
    assert _claim_by_phone(client, script_token, _DUAL_SIM_PHONE_0).status_code == 404
    assert _claim_by_phone(client, script_token, _DUAL_SIM_PHONE_1).status_code == 404


def test_voice_upload_sim_slot_conflict_returns_422_and_header_fallback(
    client: Any,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    admin_headers = {"X-Admin-Token": os.environ["ADMIN_TOKEN"]}
    device_id, hmac_secret = _create_dual_sim_device(client, admin_headers, "android_app")
    fake_service = VoiceAsrService(
        local_fn=lambda audio, fn, ct, cfg: "您的验证码是 9 8 7 6 5 4，再播报一遍 9 8 7 6 5 4",
    )
    monkeypatch.setattr(relay_api, "voice_asr_service", fake_service)
    wav = _make_silence_wav()

    conflict_resp = _post_voice_json(
        client,
        device_id,
        hmac_secret,
        _voice_json_body("voice-slot-conflict", wav, sim_slot=0),
        "nonce-voice-slot-conflict",
        extra_headers={"X-Sim-Slot": "1"},
    )
    assert conflict_resp.status_code == 422
    assert conflict_resp.json()["error"]["code"] == "invalid_voice_upload"

    two_headers_conflict = _post_voice_json(
        client,
        device_id,
        hmac_secret,
        _voice_json_body("voice-slot-two-header-conflict", wav),
        "nonce-voice-slot-two-header-conflict",
        extra_headers={"X-Sim-Slot": "0", "X-Voice-Sim-Slot": "1"},
    )
    assert two_headers_conflict.status_code == 422

    matching_resp = _post_voice_json(
        client,
        device_id,
        hmac_secret,
        _voice_json_body("voice-slot-matching", wav, sim_slot=1),
        "nonce-voice-slot-matching",
        extra_headers={"X-Sim-Slot": "1"},
    )
    assert matching_resp.status_code == 201, matching_resp.text

    fallback_resp = _post_voice_json(
        client,
        device_id,
        hmac_secret,
        _voice_json_body("voice-slot-header-fallback", wav),
        "nonce-voice-slot-header-fallback",
        extra_headers={"X-Sim-Slot": "1"},
    )
    assert fallback_resp.status_code == 201, fallback_resp.text

    messages = client.get("/api/v1/admin/messages", headers=admin_headers, params={"source": "voice_call"}).json()
    assert len(messages) == 2
    by_id = {item["id"]: item for item in messages}
    assert by_id[matching_resp.json()["message_id"]]["sim_slot"] == 1
    assert by_id[fallback_resp.json()["message_id"]]["sim_slot"] == 1
    assert by_id[matching_resp.json()["message_id"]]["receiving_identity_status"] == "resolved"

    script_token = client.post("/api/v1/admin/api-clients", headers=admin_headers).json()["token"]
    claimed = _claim_by_phone(client, script_token, _DUAL_SIM_PHONE_1)
    assert claimed.status_code == 200
    assert claimed.json()["code"] == "987654"
    assert _claim_by_phone(client, script_token, _DUAL_SIM_PHONE_0).status_code == 404


def test_voice_upload_sim_slot_invalid_json_values_return_422(
    client: Any,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    admin_headers = {"X-Admin-Token": os.environ["ADMIN_TOKEN"]}
    device_id, hmac_secret = _create_dual_sim_device(client, admin_headers, "android_app")
    monkeypatch.setattr(
        relay_api,
        "voice_asr_service",
        VoiceAsrService(local_fn=lambda audio, fn, ct, cfg: "不应触发 ASR"),
    )
    wav = _make_silence_wav()

    bad_values: list[Any] = [-1, 8, "abc", True, False, 1.5, "1.5"]
    for index, bad_value in enumerate(bad_values):
        resp = _post_voice_json(
            client,
            device_id,
            hmac_secret,
            _voice_json_body(f"invalid-json-slot-{index}", wav, sim_slot=bad_value),
            f"nonce-invalid-json-slot-{index}",
        )
        assert resp.status_code == 422, f"sim_slot={bad_value!r} -> {resp.status_code} {resp.text}"
        assert resp.json()["error"]["code"] == "invalid_voice_upload"


@pytest.mark.parametrize("header_name", ["X-Sim-Slot", "X-Voice-Sim-Slot"])
def test_voice_upload_sim_slot_invalid_header_values_return_422(
    client: Any,
    monkeypatch: pytest.MonkeyPatch,
    header_name: str,
) -> None:
    admin_headers = {"X-Admin-Token": os.environ["ADMIN_TOKEN"]}
    device_id, hmac_secret = _create_dual_sim_device(client, admin_headers, "root_module")
    monkeypatch.setattr(
        relay_api,
        "voice_asr_service",
        VoiceAsrService(local_fn=lambda audio, fn, ct, cfg: "不应触发 ASR"),
    )
    wav = _make_silence_wav()

    for index, bad_header in enumerate(["-1", "8", "abc", "true", "1.5"]):
        msg_id = f"invalid-header-{header_name}-{index}"
        resp = _post_voice_binary(
            client,
            device_id,
            hmac_secret,
            wav,
            msg_id,
            f"nonce-{msg_id}",
            extra_headers={header_name: bad_header},
        )
        assert resp.status_code == 422, f"{header_name}={bad_header!r} -> {resp.status_code} {resp.text}"
        assert resp.json()["error"]["code"] == "invalid_voice_upload"

        json_resp = _post_voice_json(
            client,
            device_id,
            hmac_secret,
            _voice_json_body(f"{msg_id}-json", wav),
            f"nonce-{msg_id}-json",
            extra_headers={header_name: bad_header},
        )
        assert json_resp.status_code == 422


def test_decode_voice_upload_accepts_sim_slot_boundaries_0_and_7() -> None:
    wav = _make_silence_wav()
    for slot in (0, 7):
        raw = json.dumps(_voice_json_body(f"boundary-{slot}", wav, sim_slot=slot)).encode("utf-8")
        decoded = relay_api._decode_voice_upload(
            raw=raw,
            content_type="application/json",
            idempotency_key=None,
            header_caller=None,
            header_received_at=None,
            header_sim_slot=str(slot),
            header_format=None,
            header_duration=None,
        )
        assert decoded["sim_slot"] == slot


def test_probe_local_asr_runtime_enforces_minimum_file_sizes(tmp_path: Path) -> None:
    model_path = tmp_path / "model.int8.onnx"
    tokens_path = tmp_path / "tokens.txt"
    with open(model_path, "wb") as handle:
        handle.truncate(MIN_MODEL_BYTES - 1)
    with open(tokens_path, "wb") as handle:
        handle.truncate(MIN_TOKENS_BYTES)

    too_small_model = probe_local_asr_runtime(str(tmp_path))
    assert too_small_model["model_file"] is None
    assert too_small_model["model_size_bytes"] == 0
    assert too_small_model["tokens_present"] is True
    assert too_small_model["ready"] is False

    with open(model_path, "r+b") as handle:
        handle.truncate(MIN_MODEL_BYTES)
    sized_model = probe_local_asr_runtime(str(tmp_path))
    assert sized_model["model_file"] == "model.int8.onnx"
    assert sized_model["model_size_bytes"] == MIN_MODEL_BYTES
    assert sized_model["tokens_present"] is True
    assert sized_model["ready"] is sized_model["sherpa_onnx_installed"]

    with open(tokens_path, "r+b") as handle:
        handle.truncate(MIN_TOKENS_BYTES - 1)
    too_small_tokens = probe_local_asr_runtime(str(tmp_path))
    assert too_small_tokens["tokens_present"] is False
    assert too_small_tokens["ready"] is False


def test_voice_otp_single_unlabeled_token_falls_back_to_pool_candidate() -> None:
    for transcript in ("123456", "请按提示输入 8842", "本次播报结果 492017 结束"):
        result = extract_voice_code(transcript)
        assert result.code is not None, transcript
        assert result.confidence in {"high", "medium"}

    bare = extract_voice_code("本次播报结果 739201 接听完毕")
    assert bare.code == "739201"
    assert bare.confidence == "medium"


def test_voice_otp_does_not_extract_digits_from_mobile_or_hotline() -> None:
    assert extract_voice_code("来电号码 12345678 正在拨打").code is None
    assert extract_voice_code("客服电话 95588 请注意接听").code is None
