"""1.2.17 SIM enrichment tests: iOS companion 0.2.3, Shortcut top-level phone/sim_slot,
and Android string subscription_id resolution.
"""
from datetime import datetime, timezone
from typing import Any
from uuid import uuid4

from fastapi.testclient import TestClient

from .test_relay import (
    ADMIN_HEADERS,
    create_device,
    hmac_request,
    put_sim_profile,
    webmessage_event,
)

PHONE_LINE_A = "+86" + "13800138000"
PHONE_LINE_B = "+86" + "13900139000"
PHONE_IOS_SIM = "1" + "3500002814"


def test_webmessage_ingest_reports_sim_slot_phone_and_carrier(client: TestClient) -> None:
    created = create_device(client, client_type="ios_webmessage", auth_kind="bearer")
    token = created["credential"]["secret"]
    event = webmessage_event(
        guid=str(uuid4()),
        sim_slot=0,
        metadata={"phone_number": PHONE_IOS_SIM, "carrier_name": "中国移动"},
    )
    response = client.post(
        "/api/v1/ingest/webmessage",
        json=event,
        headers={"Authorization": f"Bearer {token}"},
    )
    assert response.status_code == 201, response.text

    listed = client.get("/api/v1/admin/messages", headers=ADMIN_HEADERS).json()
    assert len(listed) == 1
    item = listed[0]
    assert item["sim_slot"] == 0
    assert item["receiving_identity_status"] == "resolved"
    assert item["receiving_phone_masked"].endswith(PHONE_IOS_SIM[-4:])

    # Auto profile must be populated for slot 0 without manual binding.
    profiles = client.get(
        f"/api/v1/admin/devices/{created['device']['id']}/sim-profiles",
        headers=ADMIN_HEADERS,
    ).json()
    slot0 = next(p for p in profiles if p["slot_index"] == 0)
    assert slot0["carrier_name"] == "中国移动"


def test_webmessage_ingest_ignores_invalid_sim_enrichment(client: TestClient) -> None:
    created = create_device(client, client_type="ios_webmessage", auth_kind="bearer")
    token = created["credential"]["secret"]
    for idx, bad_slot in enumerate([-1, 8, True, "0"]):
        event = webmessage_event(
            guid=f"BAD-SLOT-{idx}",
            sim_slot=bad_slot,
            metadata={"phone_number": "not-a-phone", "carrier_name": "x" * 65},
        )
        response = client.post(
            "/api/v1/ingest/webmessage",
            json=event,
            headers={"Authorization": f"Bearer {token}"},
        )
        assert response.status_code == 201, response.text


def test_shortcut_top_level_phone_and_slot_resolve_bound_sim(client: TestClient) -> None:
    created = create_device(client, client_type="ios_shortcut", auth_kind="bearer")
    device_id = created["device"]["id"]
    put_sim_profile(client, device_id, 0, subscription_id=None, phone_number=PHONE_LINE_A)
    put_sim_profile(client, device_id, 1, subscription_id=None, phone_number=PHONE_LINE_B)
    headers = {"Authorization": f"Bearer {created['credential']['secret']}"}

    response = client.post(
        "/api/v1/ingest/shortcut",
        json={
            "message": {
                "Sender": "Service Relay",
                "Content": "验证码 639120",
                "Date": datetime.now(timezone.utc).isoformat(),
            },
            "phone_number": PHONE_LINE_B,
            "sim_slot": 1,
        },
        headers=headers,
    )
    assert response.status_code == 201, response.text

    listed = client.get("/api/v1/admin/messages", headers=ADMIN_HEADERS).json()
    assert len(listed) == 1
    assert listed[0]["sim_slot"] == 1
    assert listed[0]["receiving_phone_masked"].endswith(PHONE_LINE_B[-4:])
    assert listed[0]["receiving_identity_status"] == "resolved"

    bad = client.post(
        "/api/v1/ingest/shortcut",
        json={"message": "验证码 111222", "sim_slot": 9},
        headers=headers,
    )
    assert bad.status_code == 422


def test_android_string_subscription_id_matches_bound_sim_without_slot(
    client: TestClient,
) -> None:
    """Android SubscriptionSnapshot.toMetadata serializes subscription_id as a string.
    When slot is unknown (e.g. partial broadcast hints) but sub_id=22 is known and bound
    to SIM slot 1, backend must still resolve the correct receiving phone."""
    created = create_device(client, client_type="android_app", auth_kind="hmac")
    device_id = created["device"]["id"]
    put_sim_profile(client, device_id, 0, subscription_id=11, phone_number=PHONE_LINE_A)
    put_sim_profile(client, device_id, 1, subscription_id=22, phone_number=PHONE_LINE_B)

    body: dict[str, Any] = {
        "schema_version": 1,
        "client_message_id": f"android-substr-{uuid4()}",
        "received_at": datetime.now(timezone.utc).isoformat(),
        "sender": "10690000",
        "body": "验证码 552719",
        "source": "android_app",
        "metadata": {"subscription_id": "22", "collector_mode": "android_app"},
    }
    raw, headers = hmac_request(
        device_id,
        created["credential"]["secret"],
        body,
        nonce=str(uuid4()),
    )
    response = client.post("/api/v1/ingest/messages", content=raw, headers=headers)
    assert response.status_code in (200, 201), response.text

    listed = client.get("/api/v1/admin/messages", headers=ADMIN_HEADERS).json()
    assert len(listed) == 1
    assert listed[0]["receiving_phone_masked"].endswith(PHONE_LINE_B[-4:])
    assert listed[0]["receiving_identity_status"] == "resolved"
