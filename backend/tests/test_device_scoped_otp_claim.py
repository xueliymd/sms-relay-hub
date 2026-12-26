"""Device-scoped OTP routing & consumption (mode-3 / notification intake).

1. Script filters by phone_number (+ optional device_id): platform resolves receiving
   phone from the device's bound SIM slot profile, pushes via WS / claims via HTTP.
2. Slot-less notification messages ("未设置" receiving phone) are NOT leaked to a
   phone_number subscriber (no cross-SIM mixup), BUT can be claimed by device_id
   (or sim_slot) as the newest code and consumed.
"""
import time
from datetime import datetime, timezone
from uuid import UUID, uuid4

from app.services.store import store
from fastapi.testclient import TestClient

from .test_relay import (
    ADMIN_HEADERS,
    create_claim_client,
    create_device,
    hmac_request,
    put_sim_profile,
)


def _ingest_android_message(
    client: TestClient,
    created: dict,
    *,
    body: str,
    sender: str = "阿里巴巴",
    sim_slot: int | None = None,
    metadata: dict | None = None,
) -> dict:
    key = str(uuid4())
    payload = {
        "schema_version": 1,
        "client_message_id": key,
        "received_at": datetime.now(timezone.utc).isoformat(),
        "sender": sender,
        "body": body,
        "source": "android_app",
        "metadata": metadata or {"collector_mode": "android_app", "delivery_channel": "rcs_notification"},
    }
    if sim_slot is not None:
        payload["sim_slot"] = sim_slot
    raw, headers = hmac_request(
        created["device"]["id"], created["credential"]["secret"], payload, nonce=key,
    )
    response = client.post("/api/v1/ingest/messages", content=raw, headers=headers)
    assert response.status_code in (200, 201), response.text
    return response.json()


def test_phone_scoped_script_matches_bound_sim_slot_via_ws(client: TestClient) -> None:
    created = create_device(client, client_type="android_app", auth_kind="hmac")
    device_id = created["device"]["id"]
    put_sim_profile(client, device_id, 0, subscription_id=11, phone_number="+15550100005")
    put_sim_profile(client, device_id, 1, subscription_id=22, phone_number="+15550100006")
    token = create_claim_client(client)

    with client.websocket_connect("/api/v1/ws/otp") as ws:
        ws.send_json({"type": "auth", "token": token})
        assert ws.receive_json()["type"] == "auth_ok"
        ws.send_json({"type": "subscribe", "phone_number": "+15550100006", "device_id": device_id})
        assert ws.receive_json()["type"] == "subscribed"

        ing1 = _ingest_android_message(
            client, created, body="验证码：1111，请勿泄露。", sim_slot=0, metadata={"subscription_id": 11}
        )
        ing2 = _ingest_android_message(
            client, created, body="验证码：6941，请勿泄露。", sim_slot=1, metadata={"subscription_id": 22}
        )
        event = ws.receive_json()

    assert event["type"] == "otp"
    assert event["message_id"] == ing2["message_id"]
    assert event["code"] == "6941"
    assert event["phone_number"] == "+15550100006"
    assert event["sim_slot"] == 1

    # SIM1's OTP was never pushed to the SIM2 subscriber, so HTTP claim by SIM1 phone still gets it.
    resp = client.post(
        "/api/v1/otp/claim",
        json={"phone_number": "+15550100005", "device_id": device_id},
        headers={"Authorization": f"Bearer {token}"},
    )
    assert resp.status_code == 200
    assert resp.json()["code"] == "1111"
    assert resp.json()["message_id"] == ing1["message_id"]
    assert resp.json()["sim_slot"] == 0


def test_phone_scoped_claim_falls_back_to_unresolved_on_bound_device(client: TestClient) -> None:
    created = create_device(client, client_type="android_app", auth_kind="hmac")
    device_id = created["device"]["id"]
    put_sim_profile(client, device_id, 0, subscription_id=11, phone_number="+15550100005")
    put_sim_profile(client, device_id, 1, subscription_id=22, phone_number="+15550100006")
    other_device = create_device(client, client_type="android_app", auth_kind="hmac")
    put_sim_profile(client, other_device["device"]["id"], 0, subscription_id=99, phone_number="+15550100055")
    token = create_claim_client(client)
    headers = {"Authorization": f"Bearer {token}"}

    # Unrelated device's unresolved code must never be claimed by phone_number!
    ing_other_dev = _ingest_android_message(client, other_device, body="验证码：0000，其他设备。")

    # Two unresolved mode-3 messages on our bound device.
    _ingest_android_message(client, created, body="验证码：2918，请勿泄露，点击查看详情。")
    ing_new = _ingest_android_message(client, created, body="验证码：6941，请勿泄露，点击查看详情。")

    # Exact tier empty -> fallback claims NEWEST unresolved (6941) on the device bound to phone 13900000001.
    claim1 = client.post(
        "/api/v1/otp/claim",
        json={"phone_number": "+15550100005"},
        headers=headers,
    )
    assert claim1.status_code == 200
    assert claim1.json()["code"] == "6941"
    assert claim1.json()["message_id"] == ing_new["message_id"]

    # Second claim gets 2918.
    claim2 = client.post(
        "/api/v1/otp/claim",
        json={"phone_number": "+15550100005"},
        headers=headers,
    )
    assert claim2.status_code == 200
    assert claim2.json()["code"] == "2918"

    # Now nothing left on our device; other device's 0000 is still untouched (404).
    claim3 = client.post(
        "/api/v1/otp/claim",
        json={"phone_number": "+15550100005"},
        headers=headers,
    )
    assert claim3.status_code == 404

    # By device_id alone (no phone_number) can claim the other device's unresolved code.
    claim_other = client.post(
        "/api/v1/otp/claim",
        json={"device_id": other_device["device"]["id"]},
        headers=headers,
    )
    assert claim_other.status_code == 200
    assert claim_other.json()["code"] == "0000"
    assert claim_other.json()["message_id"] == ing_other_dev["message_id"]


def test_exact_match_has_priority_over_unresolved_fallback(client: TestClient) -> None:
    """Resolved SIM codes win first; unresolved ones are only used when exact pool is empty."""
    created = create_device(client, client_type="android_app", auth_kind="hmac")
    device_id = created["device"]["id"]
    put_sim_profile(client, device_id, 0, subscription_id=11, phone_number="+15550100005")
    put_sim_profile(client, device_id, 1, subscription_id=22, phone_number="+15550100006")
    token = create_claim_client(client)
    headers = {"Authorization": f"Bearer {token}"}

    # Unresolved arrives FIRST (older), then exact SIM1 code arrives (newer).
    _ingest_android_message(client, created, body="验证码：1111（未设置卡槽）")
    exact_msg = _ingest_android_message(
        client, created, body="验证码：2222（卡1精确）", sim_slot=0, metadata={"subscription_id": 11}
    )

    claim_exact = client.post(
        "/api/v1/otp/claim",
        json={"phone_number": "+15550100005"},
        headers=headers,
    )
    assert claim_exact.status_code == 200
    assert claim_exact.json()["code"] == "2222"
    assert claim_exact.json()["message_id"] == exact_msg["message_id"]

    # Exact pool for phone 13900000001 now empty -> fallback gets the unresolved 1111.
    claim_fallback = client.post(
        "/api/v1/otp/claim",
        json={"phone_number": "+15550100005"},
        headers=headers,
    )
    assert claim_fallback.status_code == 200
    assert claim_fallback.json()["code"] == "1111"

    # Unresolved pool now empty. A resolved SIM2 code must NEVER fall back to SIM1's phone!
    _ingest_android_message(
        client, created, body="验证码：3333（卡2精确）", sim_slot=1, metadata={"subscription_id": 22}
    )
    assert client.post(
        "/api/v1/otp/claim",
        json={"phone_number": "+15550100005"},
        headers=headers,
    ).status_code == 404
    assert client.post(
        "/api/v1/otp/claim",
        json={"phone_number": "+15550100006"},
        headers=headers,
    ).json()["code"] == "3333"


def test_ws_device_only_subscription_pushes_unresolved_message_and_consumes(client: TestClient) -> None:
    created = create_device(client, client_type="android_app", auth_kind="hmac")
    device_id = created["device"]["id"]
    put_sim_profile(client, device_id, 0, subscription_id=11, phone_number="+15550100005")
    put_sim_profile(client, device_id, 1, subscription_id=22, phone_number="+15550100006")
    token = create_claim_client(client)

    with client.websocket_connect("/api/v1/ws/otp") as ws:
        ws.send_json({"type": "auth", "token": token})
        assert ws.receive_json()["type"] == "auth_ok"
        ws.send_json({"type": "subscribe", "device_id": device_id, "keyword": "验证码"})
        sub = ws.receive_json()
        assert sub["type"] == "subscribed"
        assert sub["phone_number"] is None

        ing = _ingest_android_message(client, created, body="验证码：8855，请勿泄露。")
        event = ws.receive_json()

    assert event["type"] == "otp"
    assert event["code"] == "8855"
    assert event["message_id"] == ing["message_id"]
    assert event["phone_number"] is None

    assert client.post(
        "/api/v1/otp/claim",
        json={"device_id": device_id},
        headers={"Authorization": f"Bearer {token}"},
    ).status_code == 404
    otps = client.get("/api/v1/admin/otps", headers=ADMIN_HEADERS).json()
    assert any(row["id"] == event["otp_id"] and row["status"] == "claimed" for row in otps)


def test_ws_sim_slot_subscription_and_invalid_empty_subscription(client: TestClient) -> None:
    created = create_device(client, client_type="android_app", auth_kind="hmac")
    device_id = created["device"]["id"]
    token = create_claim_client(client)

    with client.websocket_connect("/api/v1/ws/otp") as ws:
        ws.send_json({"type": "auth", "token": token})
        assert ws.receive_json()["type"] == "auth_ok"
        ws.send_json({"type": "subscribe"})
        err = ws.receive_json()
        assert err["type"] == "error"
        assert err["code"] == "invalid_subscription"

    with client.websocket_connect("/api/v1/ws/otp") as ws:
        ws.send_json({"type": "auth", "token": token})
        assert ws.receive_json()["type"] == "auth_ok"
        ws.send_json({"type": "subscribe", "device_id": device_id, "sim_slot": 1})
        assert ws.receive_json()["type"] == "subscribed"

        _ingest_android_message(client, created, body="验证码：1234", sim_slot=0)
        ing1 = _ingest_android_message(client, created, body="验证码：5678", sim_slot=1)
        event = ws.receive_json()

    assert event["code"] == "5678"
    assert event["message_id"] == ing1["message_id"]
    assert event["sim_slot"] == 1
    for _ in range(50):
        if store.get_otp_states([UUID(ing1["message_id"])])[ing1["message_id"]]["status"] == "claimed":
            break
        time.sleep(0.02)
    assert store.get_otp_states([UUID(ing1["message_id"])])[ing1["message_id"]]["status"] == "claimed"


def test_ws_phone_subscription_receives_unresolved_fallback_from_bound_device_only(client: TestClient) -> None:
    dev_a = create_device(client, client_type="android_app", auth_kind="hmac")
    dev_b = create_device(client, client_type="android_app", auth_kind="hmac")
    put_sim_profile(client, dev_a["device"]["id"], 0, subscription_id=1, phone_number="+15550100005")
    put_sim_profile(client, dev_a["device"]["id"], 1, subscription_id=2, phone_number="+15550100006")
    # dev_b is NOT bound to phone 13900000001
    token = create_claim_client(client)

    with client.websocket_connect("/api/v1/ws/otp") as ws:
        ws.send_json({"type": "auth", "token": token})
        assert ws.receive_json()["type"] == "auth_ok"
        ws.send_json({"type": "subscribe", "phone_number": "+15550100005"})
        assert ws.receive_json()["type"] == "subscribed"

        # Unresolved message on dev_b (not bound to 13900000001): must not be pushed.
        _ingest_android_message(client, dev_b, body="验证码：9999（别的设备未设置）")
        ws.send_json({"type": "ping"})
        assert ws.receive_json()["type"] == "pong"

        # Unresolved message on dev_a (bound to 13900000001): pushed as fallback.
        ing = _ingest_android_message(client, dev_a, body="验证码：8888（本机模式三未设置）")
        event = ws.receive_json()

    assert event["type"] == "otp"
    assert event["code"] == "8888"
    assert event["message_id"] == ing["message_id"]
    assert event["phone_number"] == "+15550100005"
