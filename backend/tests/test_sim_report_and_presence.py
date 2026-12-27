"""Event-driven SIM profile reporting and command-poll online presence tests (1.2.19)."""
import base64
import hashlib
import hmac
import json
import time
from datetime import datetime, timezone
from typing import Any
from uuid import uuid4

from fastapi.testclient import TestClient

from .test_relay import ADMIN_HEADERS, create_device, put_sim_profile

PHONE_A = "+86" + "13800001111"
PHONE_B = "+86" + "13900002222"
REPORT_URL = "/api/v1/devices/self/sim-profiles"


def _signed_post(client: TestClient, device_id: str, secret: str, payload: dict[str, Any], nonce: str | None = None):
    raw = json.dumps(payload, separators=(",", ":")).encode()
    timestamp = str(int(time.time()))
    nonce_value = nonce or str(uuid4())
    key = base64.urlsafe_b64decode(secret + "=" * (-len(secret) % 4))
    canonical = f"{timestamp}\n{nonce_value}\n{hashlib.sha256(raw).hexdigest()}".encode()
    signature = (
        base64.urlsafe_b64encode(hmac.new(key, canonical, hashlib.sha256).digest())
        .decode()
        .rstrip("=")
    )
    headers = {
        "Content-Type": "application/json",
        "X-Device-Id": device_id,
        "X-Timestamp": timestamp,
        "X-Nonce": nonce_value,
        "X-Signature": signature,
    }
    return client.post(REPORT_URL, content=raw, headers=headers)


def _ingest_slot_only(client: TestClient, device_id: str, secret: str, sim_slot: int, body: str):
    from .test_relay import hmac_request

    data: dict[str, Any] = {
        "schema_version": 1,
        "client_message_id": f"sim-report-{uuid4()}",
        "received_at": datetime.now(timezone.utc).isoformat(),
        "sender": "10680000",
        "body": body,
        "source": "android_app",
        "sim_slot": sim_slot,
        "metadata": {"subscription_id": "5" if sim_slot == 1 else "6", "collector_version": "1.0.48"},
    }
    raw, headers = hmac_request(device_id, secret, data, nonce=str(uuid4()))
    resp = client.post("/api/v1/ingest/messages", content=raw, headers=headers)
    assert resp.status_code == 201, resp.text


def test_event_sim_report_creates_profiles_and_resolves_history_without_overwriting_manual(
    client: TestClient,
) -> None:
    created = create_device(client, client_type="android_app", auth_kind="hmac")
    device_id = created["device"]["id"]
    secret = created["credential"]["secret"]

    # 1) 初始未上报 SIM 时短信只有 slot=1，接收号码为未设置
    _ingest_slot_only(client, device_id, secret, sim_slot=1, body="验证码 123456")
    before = client.get("/api/v1/admin/messages", headers=ADMIN_HEADERS).json()
    assert before[0]["receiving_phone_masked"] is None
    assert before[0]["receiving_identity_status"] == "unresolved"

    # 2) 用户在平台手动给卡2（slot=1）绑定了手机号 PHONE_A
    put_sim_profile(client, device_id, 1, subscription_id=None, phone_number=PHONE_A)
    after_manual = client.get("/api/v1/admin/messages", headers=ADMIN_HEADERS).json()
    assert after_manual[0]["receiving_phone_masked"].endswith(PHONE_A[-4:])
    assert after_manual[0]["receiving_identity_status"] == "resolved"

    # 3) App 主动上报卡1（slot=0）号码 PHONE_B 与卡2（slot=1）号码（与手动不同的干扰值，不应覆盖手动）
    payload = {
        "client_version": "1.0.48",
        "client_mode": "android_app",
        "collector_instance_id": "instance-test-1",
        "sim_profiles": [
            {"slot_index": 0, "subscription_id": 6, "carrier_name": "中国电信", "phone_number": "13900002222"},
            {"slot_index": 1, "subscription_id": 5, "carrier_name": "中国电信", "phone_number": "13711112222"},
        ],
    }
    resp = _signed_post(client, device_id, secret, payload)
    assert resp.status_code == 200, resp.text
    assert resp.json()["changed"] is True
    profiles = {p["slot_index"]: p for p in resp.json()["sim_profiles"]}
    assert profiles[0]["phone_number_masked"].endswith(PHONE_B[-4:])
    assert profiles[0]["carrier_name"] == "中国电信"
    # 手动手机号不被自动上报覆盖
    assert profiles[1]["phone_number_masked"].endswith(PHONE_A[-4:])
    assert profiles[1]["source"] == "manual"
    assert profiles[1]["subscription_id"] == 5

    # 4) 重复内容再次上报 changed=False
    repeat = _signed_post(client, device_id, secret, payload)
    assert repeat.status_code == 200
    assert repeat.json()["changed"] is False

    # 5) 设备列表已更新版本和在线时间（因为 SIM 上报顺带更新 last_seen_at）
    devices = client.get("/api/v1/admin/devices", headers=ADMIN_HEADERS).json()
    dev = next(d for d in devices if d["id"] == device_id)
    assert dev["client_version"] == "1.0.48"
    assert dev["online"] is True

    # 6) 空 SIM 列表上报不清空已有档案，也不覆盖已有号码
    empty_resp = _signed_post(client, device_id, secret, {"sim_profiles": []})
    assert empty_resp.status_code == 200
    assert len(empty_resp.json()["sim_profiles"]) == 2


def test_sim_report_rejects_replay_and_bad_slot_and_manual_delete_not_resurrected(
    client: TestClient,
) -> None:
    created = create_device(client, client_type="android_app", auth_kind="hmac")
    device_id = created["device"]["id"]
    secret = created["credential"]["secret"]

    payload = {"sim_profiles": [{"slot_index": 0, "subscription_id": 9, "phone_number": "13800001111"}]}
    nonce = str(uuid4())
    first = _signed_post(client, device_id, secret, payload, nonce=nonce)
    assert first.status_code == 200
    replay = _signed_post(client, device_id, secret, payload, nonce=nonce)
    assert replay.status_code == 401

    bad_slot = _signed_post(client, device_id, secret, {"sim_profiles": [{"slot_index": -1}]})
    assert bad_slot.status_code == 422
    bad_phone = _signed_post(client, device_id, secret, {"sim_profiles": [{"slot_index": 0, "phone_number": "abc"}]})
    assert bad_phone.status_code == 422

    # 用户手动删除映射（墓碑行 source=manual, phone=None）后，自动上报不得把已清空手机号重新填回
    deleted = client.delete(f"/api/v1/admin/devices/{device_id}/sim-profiles/0", headers=ADMIN_HEADERS)
    assert deleted.status_code == 204
    again = _signed_post(client, device_id, secret, payload)
    assert again.status_code == 200
    assert again.json()["sim_profiles"] == []


def test_command_poll_refreshes_last_seen_without_extra_requests(client: TestClient) -> None:
    created = create_device(client, client_type="android_app", auth_kind="hmac")
    device_id = created["device"]["id"]
    secret = created["credential"]["secret"]
    before = client.get("/api/v1/admin/devices", headers=ADMIN_HEADERS).json()
    dev_before = next(d for d in before if d["id"] == device_id)
    assert dev_before["last_seen_at"] is None

    timestamp = str(int(time.time()))
    nonce = str(uuid4())
    key = base64.urlsafe_b64decode(secret + "=" * (-len(secret) % 4))
    canonical = f"{timestamp}\n{nonce}\n{hashlib.sha256(b'').hexdigest()}".encode()
    signature = base64.urlsafe_b64encode(hmac.new(key, canonical, hashlib.sha256).digest()).decode().rstrip("=")
    poll = client.get(
        f"/api/v1/devices/{device_id}/commands/pending",
        headers={"X-Device-Id": device_id, "X-Timestamp": timestamp, "X-Nonce": nonce, "X-Signature": signature},
    )
    assert poll.status_code == 200
    after = client.get("/api/v1/admin/devices", headers=ADMIN_HEADERS).json()
    dev_after = next(d for d in after if d["id"] == device_id)
    assert dev_after["last_seen_at"] is not None
    assert dev_after["online"] is True
