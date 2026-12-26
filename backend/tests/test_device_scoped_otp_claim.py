"""Phone-required OTP routing & mode-3 bound-device fallback tests.

Logic confirmed with user:
1. Script submits phone_number (required). Platform resolves receiving_phone from bound SIM profile
   and matches exactly first.
2. When exact pool for that phone is empty (e.g. mode-3 notification SMS cannot tell SIM slot and
   shows 未设置), platform finds the device(s) that have this phone_number bound in SIM profiles and
   picks the newest unresolved SMS from those device(s) and consumes it.
3. Unresolved SMS on other devices NOT bound to this phone is never delivered to this phone's script.
4. phone_number is required for /ws/otp, POST /otp/claim and GET /otp/claim.txt (device_id only -> 422).
"""
import time
from datetime import datetime, timezone
from uuid import UUID, uuid4

from fastapi.testclient import TestClient

from app.services.store import store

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

    ing_other_dev = _ingest_android_message(client, other_device, body="验证码：0000，其他设备。")

    _ingest_android_message(client, created, body="验证码：2918，请勿泄露，点击查看详情。")
    ing_new = _ingest_android_message(client, created, body="验证码：6941，请勿泄露，点击查看详情。")

    listed = client.get("/api/v1/admin/messages", headers=ADMIN_HEADERS).json()
    by_id = {item["id"]: item for item in listed}
    assert by_id[ing_new["message_id"]]["receiving_phone_masked"] is None
    assert by_id[ing_new["message_id"]]["otp_status"] == "available"
    assert by_id[ing_new["message_id"]]["read_at"] is None

    # 1) Exact pool empty -> fallback picks newest unresolved (6941) on device bound to 13900000001.
    claim1 = client.post("/api/v1/otp/claim", json={"phone_number": "+15550100005"}, headers=headers)
    assert claim1.status_code == 200
    assert claim1.json()["code"] == "6941"
    assert claim1.json()["message_id"] == ing_new["message_id"]

    # Consumed -> OTP claimed + message marked read automatically.
    listed_after = client.get("/api/v1/admin/messages", headers=ADMIN_HEADERS).json()
    by_id_after = {item["id"]: item for item in listed_after}
    assert by_id_after[ing_new["message_id"]]["otp_status"] == "claimed"
    assert by_id_after[ing_new["message_id"]]["otp_code"] is None
    assert by_id_after[ing_new["message_id"]]["read_at"] is not None

    # 2) Next claim gets 2918 (claim.txt with phone_number).
    claim2 = client.get("/api/v1/otp/claim.txt", params={"phone_number": "+15550100005"}, headers=headers)
    assert claim2.status_code == 200
    assert claim2.text == "2918"

    # 3) Other device's unresolved 0000 is never claimed for 13900000001.
    assert client.post("/api/v1/otp/claim", json={"phone_number": "+15550100005"}, headers=headers).status_code == 404
    # Even if script also passes another device's device_id, fallback requires device bound to this phone.
    assert client.post(
        "/api/v1/otp/claim",
        json={"phone_number": "+15550100005", "device_id": other_device["device"]["id"]},
        headers=headers,
    ).status_code == 404
    assert ing_other_dev["message_id"]


def test_exact_match_has_priority_over_unresolved_fallback(client: TestClient) -> None:
    created = create_device(client, client_type="android_app", auth_kind="hmac")
    device_id = created["device"]["id"]
    put_sim_profile(client, device_id, 0, subscription_id=11, phone_number="+15550100005")
    put_sim_profile(client, device_id, 1, subscription_id=22, phone_number="+15550100006")
    token = create_claim_client(client)
    headers = {"Authorization": f"Bearer {token}"}

    _ingest_android_message(client, created, body="验证码：1111（未设置卡槽）")
    exact_msg = _ingest_android_message(
        client, created, body="验证码：2222（卡1精确）", sim_slot=0, metadata={"subscription_id": 11}
    )

    claim_exact = client.post("/api/v1/otp/claim", json={"phone_number": "+15550100005"}, headers=headers)
    assert claim_exact.status_code == 200
    assert claim_exact.json()["code"] == "2222"
    assert claim_exact.json()["message_id"] == exact_msg["message_id"]

    claim_fallback = client.post("/api/v1/otp/claim", json={"phone_number": "+15550100005"}, headers=headers)
    assert claim_fallback.status_code == 200
    assert claim_fallback.json()["code"] == "1111"

    # Resolved SIM2 code never falls back to SIM1 phone.
    _ingest_android_message(
        client, created, body="验证码：3333（卡2精确）", sim_slot=1, metadata={"subscription_id": 22}
    )
    assert client.post("/api/v1/otp/claim", json={"phone_number": "+15550100005"}, headers=headers).status_code == 404
    assert client.post("/api/v1/otp/claim", json={"phone_number": "+15550100006"}, headers=headers).json()["code"] == "3333"


def test_ws_phone_subscription_receives_unresolved_fallback_from_bound_device_only(client: TestClient) -> None:
    dev_a = create_device(client, client_type="android_app", auth_kind="hmac")
    dev_b = create_device(client, client_type="android_app", auth_kind="hmac")
    put_sim_profile(client, dev_a["device"]["id"], 0, subscription_id=1, phone_number="+15550100005")
    put_sim_profile(client, dev_a["device"]["id"], 1, subscription_id=2, phone_number="+15550100006")
    token = create_claim_client(client)

    with client.websocket_connect("/api/v1/ws/otp") as ws:
        ws.send_json({"type": "auth", "token": token})
        assert ws.receive_json()["type"] == "auth_ok"
        ws.send_json({"type": "subscribe", "phone_number": "+15550100005"})
        assert ws.receive_json()["type"] == "subscribed"

        _ingest_android_message(client, dev_b, body="验证码：9999（别的设备未设置）")
        ws.send_json({"type": "ping"})
        assert ws.receive_json()["type"] == "pong"

        ing = _ingest_android_message(client, dev_a, body="验证码：8888（本机模式三未设置）")
        event = ws.receive_json()

    assert event["type"] == "otp"
    assert event["code"] == "8888"
    assert event["message_id"] == ing["message_id"]
    assert event["phone_number"] == "+15550100005"
    for _ in range(50):
        if store.get_otp_states([UUID(ing["message_id"])])[ing["message_id"]]["status"] == "claimed":
            break
        time.sleep(0.02)
    assert store.get_otp_states([UUID(ing["message_id"])])[ing["message_id"]]["status"] == "claimed"


def test_device_id_without_phone_number_is_rejected(client: TestClient) -> None:
    created = create_device(client, client_type="android_app", auth_kind="hmac")
    device_id = created["device"]["id"]
    token = create_claim_client(client)
    headers = {"Authorization": f"Bearer {token}"}

    assert client.post("/api/v1/otp/claim", json={"device_id": device_id}, headers=headers).status_code == 422
    assert client.get(f"/api/v1/otp/claim.txt?device_id={device_id}", headers=headers).status_code == 422

    with client.websocket_connect("/api/v1/ws/otp") as ws:
        ws.send_json({"type": "auth", "token": token})
        assert ws.receive_json()["type"] == "auth_ok"
        ws.send_json({"type": "subscribe", "device_id": device_id})
        err = ws.receive_json()
        assert err["type"] == "error"
        assert err["code"] == "invalid_subscription"

    with client.websocket_connect("/api/v1/ws/otp") as ws:
        ws.send_json({"type": "auth", "token": token})
        assert ws.receive_json()["type"] == "auth_ok"
        ws.send_json({"type": "subscribe"})
        assert ws.receive_json()["type"] == "error"
