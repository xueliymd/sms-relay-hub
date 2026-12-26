from fastapi.testclient import TestClient

from tests.test_relay import ADMIN_HEADERS, create_device, ingest_root_message


def test_deleted_manual_sim_profile_does_not_resurrect_from_history(client: TestClient) -> None:
    created = create_device(client, client_type="root_module", auth_kind="hmac")
    device_id = created["device"]["id"]
    base = "/api/v1"
    phone = "+13900001234"
    ingest_root_message(
        client,
        created,
        "sim-delete-history-1",
        nonce="sim-delete-history-1",
        sim_slot=0,
        metadata={"subscription_id": 5, "phone_number": phone},
    )

    listed_auto = client.get(f"{base}/admin/devices/{device_id}/sim-profiles", headers=ADMIN_HEADERS)
    assert listed_auto.status_code == 200 and len(listed_auto.json()) == 1

    deleted = client.delete(f"{base}/admin/devices/{device_id}/sim-profiles/0", headers=ADMIN_HEADERS)
    assert deleted.status_code == 204

    for _ in range(3):
        after = client.get(f"{base}/admin/devices/{device_id}/sim-profiles", headers=ADMIN_HEADERS)
        assert after.status_code == 200 and after.json() == []
        single = client.get(f"{base}/admin/devices/{device_id}/sim-profiles/0", headers=ADMIN_HEADERS)
        assert single.status_code == 404

    rebind = client.put(
        f"{base}/admin/devices/{device_id}/sim-profiles/0",
        json={"phone_number": phone, "source": "manual"},
        headers=ADMIN_HEADERS,
    )
    assert rebind.status_code == 200
    restored = client.get(f"{base}/admin/devices/{device_id}/sim-profiles", headers=ADMIN_HEADERS)
    assert len(restored.json()) == 1