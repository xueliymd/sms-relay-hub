"""端到端全链路审查测试：短信读写/搜索分页/WS 消耗状态、语音接听策略/上传识别/设备隔离、指令删除隔离。"""
from __future__ import annotations

import base64
import io
import json
import os
import threading
import wave
from datetime import datetime, timedelta, timezone
from typing import Any

import pytest
from fastapi.testclient import TestClient
from sqlalchemy import update

from app.api import relay as relay_api
from app.db.models import DeviceVoicePolicyModel
from app.services.store import store, utc_now
from app.services.voice_asr import VoiceAsrService
from tests.test_device_commands import signed_headers
from tests.test_relay import ADMIN_HEADERS, create_claim_client, create_device, put_sim_profile


def _recv_json_with_timeout(ws: Any, timeout: float = 5.0) -> dict[str, Any]:
    box: dict[str, Any] = {}
    done = threading.Event()

    def worker() -> None:
        try:
            box["value"] = ws.receive_json()
        except BaseException as exc:  # noqa: BLE001 - surfaced to test thread
            box["error"] = exc
        finally:
            done.set()

    thread = threading.Thread(target=worker, daemon=True)
    thread.start()
    assert done.wait(timeout), "WebSocket receive_json timed out (no message arrived in time)"
    if "error" in box:
        raise box["error"]
    return box["value"]


def _make_wav() -> bytes:
    buf = io.BytesIO()
    with wave.open(buf, "wb") as wav_file:
        wav_file.setnchannels(1)
        wav_file.setsampwidth(2)
        wav_file.setframerate(16000)
        wav_file.writeframes(b"\x00\x00" * 1600)
    return buf.getvalue()


def _post_sms_hmac(
    client: TestClient,
    device_id: str,
    secret: str,
    *,
    client_id: str,
    body: str,
    sender: str = "106900123",
    sim_slot: int = 0,
    nonce: str | None = None,
    received_at: str | None = None,
) -> Any:
    payload = {
        "schema_version": 1,
        "client_message_id": client_id,
        "received_at": received_at or datetime.now(timezone.utc).isoformat(),
        "sender": sender,
        "body": body,
        "source": "android_app",
        "sim_slot": sim_slot,
        "metadata": {"collector_mode": "android_app", "subscription_id": "1"},
    }
    raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    headers = {
        **signed_headers(device_id, secret, raw, nonce=nonce or f"nonce-{client_id}"),
        "X-Idempotency-Key": client_id,
    }
    return client.post("/api/v1/ingest/messages", content=raw, headers=headers)


def test_real_ws_otp_delivery_marks_claimed_and_updates_admin_ws(client: TestClient) -> None:
    phone = "13800138000"
    dev = create_device(client, client_type="android_app", auth_kind="hmac")
    device_id = dev["device"]["id"]
    secret = dev["credential"]["secret"]
    put_sim_profile(client, device_id, 0, subscription_id=1, phone_number=phone)
    script_token = create_claim_client(client)
    admin_token = os.environ["ADMIN_TOKEN"]

    with client.websocket_connect("/api/v1/ws/otp") as otp_ws:
        otp_ws.send_json({"type": "auth", "token": script_token})
        assert _recv_json_with_timeout(otp_ws)["type"] == "auth_ok"
        otp_ws.send_json({"type": "subscribe", "phone_number": phone})
        assert _recv_json_with_timeout(otp_ws)["type"] == "subscribed"

        with client.websocket_connect("/api/v1/ws/admin/messages") as admin_ws:
            admin_ws.send_json({"type": "auth", "token": admin_token})
            assert _recv_json_with_timeout(admin_ws)["type"] == "auth_ok"
            admin_ws.send_json({"type": "subscribe"})
            assert _recv_json_with_timeout(admin_ws)["type"] == "subscribed"

            ingested = _post_sms_hmac(
                client,
                device_id,
                secret,
                client_id="ws-e2e-otp-1",
                body="您的验证码是 654321，五分钟内有效",
            )
            assert ingested.status_code == 201, ingested.text
            message_id = ingested.json()["message_id"]

            otp_frame = _recv_json_with_timeout(otp_ws)
            assert otp_frame.get("code") == "654321"
            assert otp_frame.get("otp_id")

            # 管理端广播在 OTP 投递结算后发出：第一次收到的 message 帧就应是 claimed，不再停在“待领取”。
            admin_frame = _recv_json_with_timeout(admin_ws)
            while admin_frame.get("id") != message_id:
                admin_frame = _recv_json_with_timeout(admin_ws)
            assert admin_frame.get("type") == "message"
            assert admin_frame.get("otp_status") == "claimed"

    listed = client.get(
        "/api/v1/admin/messages",
        params={"device_id": device_id},
        headers=ADMIN_HEADERS,
    ).json()
    assert len(listed) == 1
    assert listed[0]["otp_status"] == "claimed"
    # 已消耗领取后明文不再从列表接口下发（与 get_otp_states 的 deliverable-only 规则一致）。
    assert listed[0]["otp_code"] is None

    otp_rows = client.get("/api/v1/admin/otps", headers=ADMIN_HEADERS).json()
    assert len(otp_rows) == 1 and otp_rows[0]["status"] == "claimed"
    assert otp_rows[0]["claimed_at"] is not None

    # WS 已消耗后，HTTP 再领取同一手机号应 404，不能重复取同一个码。
    claim = client.post(
        "/api/v1/otp/claim",
        json={"phone_number": phone},
        headers={"Authorization": f"Bearer {script_token}"},
    )
    assert claim.status_code == 404


def test_sms_hmac_ingest_search_pagination_read_unread_and_delete(client: TestClient) -> None:
    dev_a = create_device(client, client_type="android_app", auth_kind="hmac")
    dev_b = create_device(client, client_type="android_app", auth_kind="hmac")
    a_id, a_secret = dev_a["device"]["id"], dev_a["credential"]["secret"]
    b_id, b_secret = dev_b["device"]["id"], dev_b["credential"]["secret"]
    put_sim_profile(client, a_id, 0, subscription_id=1, phone_number="13800138000")
    put_sim_profile(client, b_id, 0, subscription_id=2, phone_number="+15550100005")

    bodies = [
        ("a-1", "BankCode 111111 first"),
        ("a-2", "普通物流通知"),
        ("a-3", "你的 bankcode 是 222222"),
        ("a-4", "银行余额变动"),
        ("a-5", "天气提醒"),
        ("a-6", "话费到账通知"),
    ]
    ids_a: list[str] = []
    fixed_ts = datetime.now(timezone.utc).isoformat()
    for client_id, body in bodies:
        resp = _post_sms_hmac(client, a_id, a_secret, client_id=client_id, body=body, received_at=fixed_ts)
        assert resp.status_code == 201, resp.text
        ids_a.append(resp.json()["message_id"])

    b_resp = _post_sms_hmac(client, b_id, b_secret, client_id="b-1", body="BankCode 999999 other device")
    assert b_resp.status_code == 201
    b_msg_id = b_resp.json()["message_id"]

    # 幂等重发（同 client_message_id + 同 body，新 nonce）：200 duplicate，不新增记录。
    dup = _post_sms_hmac(
        client, a_id, a_secret, client_id="a-1", body=bodies[0][1], nonce="nonce-dup-a-1", received_at=fixed_ts,
    )
    assert dup.status_code == 200 and dup.json()["duplicate"] is True
    assert dup.json()["message_id"] == ids_a[0]
    # 同幂等键但 body 不同：必须 409 拒绝覆盖。
    conflict = _post_sms_hmac(
        client, a_id, a_secret, client_id="a-1", body="篡改后的正文", nonce="nonce-conflict-a-1", received_at=fixed_ts,
    )
    assert conflict.status_code == 409 and conflict.json()["error"]["code"] == "idempotency_conflict"

    # SQL 分页路径（无 keyword/sender）：三页不重叠且覆盖全部 6 条，不含设备 B 的数据。
    p1 = client.get("/api/v1/admin/messages", params={"device_id": a_id, "limit": 2, "offset": 0}, headers=ADMIN_HEADERS).json()
    p2 = client.get("/api/v1/admin/messages", params={"device_id": a_id, "limit": 2, "offset": 2}, headers=ADMIN_HEADERS).json()
    p3 = client.get("/api/v1/admin/messages", params={"device_id": a_id, "limit": 2, "offset": 4}, headers=ADMIN_HEADERS).json()
    assert len(p1) == len(p2) == len(p3) == 2
    union_ids = {m["id"] for m in p1 + p2 + p3}
    assert len(union_ids) == 6 and b_msg_id not in union_ids
    assert set(ids_a) == union_ids

    # 正文关键词大小写不敏感、先过滤再分页、严格设备隔离。
    kw_all = client.get("/api/v1/admin/messages", params={"device_id": a_id, "keyword": "BANKCODE"}, headers=ADMIN_HEADERS).json()
    assert {m["client_message_id"] for m in kw_all} == {"a-1", "a-3"}
    kw_p1 = client.get("/api/v1/admin/messages", params={"device_id": a_id, "keyword": "bankcode", "limit": 1, "offset": 0}, headers=ADMIN_HEADERS).json()
    kw_p2 = client.get("/api/v1/admin/messages", params={"device_id": a_id, "keyword": "bankcode", "limit": 1, "offset": 1}, headers=ADMIN_HEADERS).json()
    assert len(kw_p1) == len(kw_p2) == 1 and kw_p1[0]["id"] != kw_p2[0]["id"]
    kw_b = client.get("/api/v1/admin/messages", params={"device_id": b_id, "keyword": "bankcode"}, headers=ADMIN_HEADERS).json()
    assert [m["id"] for m in kw_b] == [b_msg_id]

    # 已读 / 未读状态读写。
    assert client.post(f"/api/v1/admin/messages/{ids_a[0]}/read", headers=ADMIN_HEADERS).status_code == 200
    unread = client.get("/api/v1/admin/messages", params={"device_id": a_id, "read": "false"}, headers=ADMIN_HEADERS).json()
    read_items = client.get("/api/v1/admin/messages", params={"device_id": a_id, "read": "true"}, headers=ADMIN_HEADERS).json()
    assert len(unread) == 5 and [m["id"] for m in read_items] == [ids_a[0]]
    assert client.post(f"/api/v1/admin/messages/{ids_a[0]}/unread", headers=ADMIN_HEADERS).status_code == 200
    assert len(client.get("/api/v1/admin/messages", params={"device_id": a_id, "read": "false"}, headers=ADMIN_HEADERS).json()) == 6

    # 单条删除 + 批量删除只影响目标设备。
    assert client.delete(f"/api/v1/admin/messages/{ids_a[1]}", headers=ADMIN_HEADERS).status_code == 204
    assert client.delete(f"/api/v1/admin/messages/{ids_a[1]}", headers=ADMIN_HEADERS).status_code == 404
    bulk = client.post("/api/v1/admin/messages/bulk-delete", json={"message_ids": [ids_a[2], ids_a[3]]}, headers=ADMIN_HEADERS)
    assert bulk.status_code == 200 and bulk.json() == {"deleted": 2}
    left_a = client.get("/api/v1/admin/messages", params={"device_id": a_id}, headers=ADMIN_HEADERS).json()
    left_b = client.get("/api/v1/admin/messages", params={"device_id": b_id}, headers=ADMIN_HEADERS).json()
    assert len(left_a) == 3 and [m["id"] for m in left_b] == [b_msg_id]


def test_voice_policy_modes_window_expiry_and_device_isolation(client: TestClient) -> None:
    dev_a = create_device(client, client_type="android_app", auth_kind="hmac")
    dev_b = create_device(client, client_type="android_app", auth_kind="hmac")
    dev_c = create_device(client, client_type="android_app", auth_kind="hmac")
    a_id, a_secret = dev_a["device"]["id"], dev_a["credential"]["secret"]
    b_id, b_secret = dev_b["device"]["id"], dev_b["credential"]["secret"]
    c_id, c_secret = dev_c["device"]["id"], dev_c["credential"]["secret"]

    r = client.put(
        f"/api/v1/admin/devices/{a_id}/voice-policy",
        headers=ADMIN_HEADERS,
        json={"enabled": True, "mode": "always", "caller_prefixes": ["95", "400"], "allow_unknown_callers": False},
    )
    assert r.status_code == 200 and r.json()["should_auto_answer_now"] is True
    r = client.put(
        f"/api/v1/admin/devices/{b_id}/voice-policy",
        headers=ADMIN_HEADERS,
        json={"enabled": True, "mode": "window", "caller_prefixes": ["95"], "allow_unknown_callers": True},
    )
    assert r.status_code == 200 and r.json()["should_auto_answer_now"] is False

    pa = client.get(f"/api/v1/devices/{a_id}/voice-policy", headers=signed_headers(a_id, a_secret, b"", nonce="vp-a-1")).json()
    pb = client.get(f"/api/v1/devices/{b_id}/voice-policy", headers=signed_headers(b_id, b_secret, b"", nonce="vp-b-1")).json()
    pc = client.get(f"/api/v1/devices/{c_id}/voice-policy", headers=signed_headers(c_id, c_secret, b"", nonce="vp-c-1")).json()
    assert pa["should_auto_answer_now"] is True and pa["mode"] == "always"
    assert pb["window_active"] is False and pb["should_auto_answer_now"] is False
    assert pc["enabled"] is False and pc["should_auto_answer_now"] is False

    opened = client.post(f"/api/v1/admin/devices/{b_id}/voice-window", headers=ADMIN_HEADERS, json={"ttl_seconds": 120})
    assert opened.status_code == 200
    pb = client.get(f"/api/v1/devices/{b_id}/voice-policy", headers=signed_headers(b_id, b_secret, b"", nonce="vp-b-2")).json()
    assert pb["window_active"] is True and pb["should_auto_answer_now"] is True and pb["window_remaining_seconds"] > 0

    # 直接把窗口过期时间拨到过去，验证服务端按过期时间关闭自动接听（不依赖 sleep）。
    with store.session_factory.begin() as session:
        session.execute(
            update(DeviceVoicePolicyModel)
            .where(DeviceVoicePolicyModel.device_id == b_id)
            .values(window_expires_at=utc_now() - timedelta(seconds=5))
        )
    pb = client.get(f"/api/v1/devices/{b_id}/voice-policy", headers=signed_headers(b_id, b_secret, b"", nonce="vp-b-3")).json()
    assert pb["window_active"] is False and pb["should_auto_answer_now"] is False
    # 其他设备策略不受影响。
    pa = client.get(f"/api/v1/devices/{a_id}/voice-policy", headers=signed_headers(a_id, a_secret, b"", nonce="vp-a-2")).json()
    assert pa["should_auto_answer_now"] is True


def test_voice_upload_isolated_idempotent_and_claimable_once(
    client: TestClient,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    phone_a = "13800138000"
    phone_b = "+15550100005"
    dev_a = create_device(client, client_type="android_app", auth_kind="hmac")
    dev_b = create_device(client, client_type="android_app", auth_kind="hmac")
    a_id, a_secret = dev_a["device"]["id"], dev_a["credential"]["secret"]
    b_id = dev_b["device"]["id"]
    put_sim_profile(client, a_id, 0, subscription_id=1, phone_number=phone_a)
    put_sim_profile(client, b_id, 0, subscription_id=1, phone_number=phone_b)

    monkeypatch.setattr(
        relay_api,
        "voice_asr_service",
        VoiceAsrService(local_fn=lambda audio, fn, ct, cfg: "您好，您的验证码是 七 七 八 八 九 九，重复 778899"),
    )
    wav_bytes = _make_wav()
    payload = {
        "schema_version": 1,
        "client_message_id": "voice-iso-1",
        "sender": "95588",
        "received_at": "2026-12-26T12:05:00+08:00",
        "sim_slot": 0,
        "audio_format": "wav",
        "duration_seconds": 12.0,
        "audio_base64": base64.b64encode(wav_bytes).decode("ascii"),
    }
    raw = json.dumps(payload).encode("utf-8")

    def upload(nonce: str) -> Any:
        return client.post(
            "/api/v1/ingest/voice-call",
            content=raw,
            headers={
                **signed_headers(a_id, a_secret, raw, nonce=nonce),
                "X-Idempotency-Key": "voice-iso-1",
            },
        )

    first = upload("voice-iso-nonce-1")
    assert first.status_code == 201
    assert first.json()["otp_code"] == "778899" and first.json()["accepted"] is True
    voice_id = first.json()["message_id"]

    second = upload("voice-iso-nonce-2")
    assert second.status_code == 200 and second.json()["duplicate"] is True
    assert second.json()["message_id"] == voice_id and second.json()["otp_code"] == "778899"

    va = client.get("/api/v1/admin/messages", params={"device_id": a_id, "source": "voice_call"}, headers=ADMIN_HEADERS).json()
    vb = client.get("/api/v1/admin/messages", params={"device_id": b_id, "source": "voice_call"}, headers=ADMIN_HEADERS).json()
    assert len(va) == 1 and va[0]["device_id"] == a_id and va[0]["otp_code"] == "778899"
    assert vb == []

    token = create_claim_client(client)
    claim_b = client.post("/api/v1/otp/claim", json={"phone_number": phone_b}, headers={"Authorization": f"Bearer {token}"})
    assert claim_b.status_code == 404
    claim_a = client.post("/api/v1/otp/claim", json={"phone_number": phone_a}, headers={"Authorization": f"Bearer {token}"})
    assert claim_a.status_code == 200 and claim_a.json()["code"] == "778899"
    claim_again = client.post("/api/v1/otp/claim", json={"phone_number": phone_a}, headers={"Authorization": f"Bearer {token}"})
    assert claim_again.status_code == 404


def test_command_delete_clear_and_cross_device_isolation(client: TestClient) -> None:
    dev_a = create_device(client, client_type="android_app", auth_kind="hmac")
    dev_b = create_device(client, client_type="android_app", auth_kind="hmac")
    a_id = dev_a["device"]["id"]
    b_id, b_secret = dev_b["device"]["id"], dev_b["credential"]["secret"]

    cmd1 = client.post(f"/api/v1/admin/devices/{a_id}/commands", json={"command_type": "query_battery"}, headers=ADMIN_HEADERS).json()["id"]
    cmd2 = client.post(f"/api/v1/admin/devices/{a_id}/commands", json={"command_type": "trigger_upload"}, headers=ADMIN_HEADERS).json()["id"]
    cmd_b = client.post(f"/api/v1/admin/devices/{b_id}/commands", json={"command_type": "query_battery"}, headers=ADMIN_HEADERS).json()["id"]

    # B 不能读取或回写 A 的指令结果（跨设备拒绝）。
    cross_result = client.post(
        f"/api/v1/devices/{b_id}/commands/{cmd1}/result",
        content=json.dumps({"result": {"battery_percent": 1}}).encode(),
        headers=signed_headers(b_id, b_secret, json.dumps({"result": {"battery_percent": 1}}).encode(), nonce="cross-cmd-1"),
    )
    assert cross_result.status_code in (400, 403, 404, 422)
    cross_poll = client.get(
        f"/api/v1/devices/{a_id}/commands/pending",
        headers=signed_headers(b_id, b_secret, b"", nonce="cross-cmd-2"),
    )
    assert cross_poll.status_code in (401, 403, 404)

    # 单条删除与不存在重复删除。
    deleted = client.delete(f"/api/v1/admin/devices/{a_id}/commands/{cmd1}", headers=ADMIN_HEADERS)
    assert deleted.status_code == 200 and deleted.json()["deleted"] is True
    assert client.delete(f"/api/v1/admin/devices/{a_id}/commands/{cmd1}", headers=ADMIN_HEADERS).status_code == 404

    list_a = client.get(f"/api/v1/admin/devices/{a_id}/commands", headers=ADMIN_HEADERS).json()
    list_b = client.get(f"/api/v1/admin/devices/{b_id}/commands", headers=ADMIN_HEADERS).json()
    ids_a = [c["id"] for c in (list_a.get("commands") if isinstance(list_a, dict) else list_a)]
    ids_b = [c["id"] for c in (list_b.get("commands") if isinstance(list_b, dict) else list_b)]
    assert cmd2 in ids_a and cmd1 not in ids_a
    assert cmd_b in ids_b

    cleared = client.delete(f"/api/v1/admin/devices/{a_id}/commands", headers=ADMIN_HEADERS)
    assert cleared.status_code == 200 and cleared.json()["deleted_count"] == 1
    list_b_after = client.get(f"/api/v1/admin/devices/{b_id}/commands", headers=ADMIN_HEADERS)
    assert list_b_after.status_code == 200
    remaining_b = list_b_after.json()
    remaining_b_ids = [c["id"] for c in (remaining_b.get("commands") if isinstance(remaining_b, dict) else remaining_b)]
    assert cmd_b in remaining_b_ids
