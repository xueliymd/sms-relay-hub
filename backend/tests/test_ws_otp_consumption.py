"""WS delivery consumes exactly the committed OTP, without a client ACK."""
import asyncio
from concurrent.futures import ThreadPoolExecutor
from threading import Barrier
from typing import Any
from uuid import UUID, uuid4

import pytest
from fastapi.testclient import TestClient
from sqlalchemy import select

from app.db.models import OtpModel
from app.services.otp_websocket import OtpSubscription, OtpWebSocketBroker
from app.services.store import RelayStore, store

from .test_relay import (
    ADMIN_HEADERS,
    create_claim_client,
    create_device,
    put_sim_profile,
    webmessage_event,
)

PHONE = "+15550100005"


def pending_event(client: TestClient) -> dict[str, Any]:
    created = create_device(client, client_type="ios_webmessage", auth_kind="bearer")
    put_sim_profile(client, created["device"]["id"], 0, subscription_id=None, phone_number=PHONE)
    response = client.post("/api/v1/ingest/webmessage", json=webmessage_event(),
                           headers={"Authorization": f"Bearer {created['credential']['secret']}"})
    assert response.status_code == 201
    event = store.get_otp_delivery(UUID(response.json()["message_id"]))
    assert event is not None
    return event


class RecordingSocket:
    def __init__(self) -> None:
        self.sent: list[dict[str, Any]] = []

    async def send_json(self, payload: dict[str, Any]) -> None:
        self.sent.append(payload)


def test_ws_success_consumes_without_ack_and_http_cannot_claim_again(client: TestClient) -> None:
    event = pending_event(client)
    socket = RecordingSocket()

    async def run() -> None:
        broker = OtpWebSocketBroker()
        await broker.add(socket, OtpSubscription(PHONE))
        await broker.publish(event)
        await broker.publish(event)

    asyncio.run(run())
    assert len(socket.sent) == 1
    assert socket.sent[0]["otp_id"] == event["otp_id"]
    assert socket.sent[0]["code"] == event["code"]
    assert "body" not in socket.sent[0]
    listed = client.get("/api/v1/admin/otps", headers=ADMIN_HEADERS).json()
    assert listed[0]["status"] == "claimed"
    assert listed[0]["claimed_at"] is not None
    token = create_claim_client(client)
    assert client.post("/api/v1/otp/claim", json={"phone_number": PHONE}, headers={"Authorization": f"Bearer {token}"}).status_code == 404


def test_ws_without_matching_subscriber_leaves_code_available(client: TestClient) -> None:
    event = pending_event(client)
    socket = RecordingSocket()

    async def run() -> None:
        broker = OtpWebSocketBroker()
        await broker.publish(event)
        await broker.add(socket, OtpSubscription(PHONE, keyword="not in this message"))
        await broker.publish(event)

    asyncio.run(run())
    assert not socket.sent
    assert store.get_otp_delivery(UUID(event["message_id"])) is not None


def test_ws_send_failure_preserves_code_and_removes_socket(client: TestClient) -> None:
    event = pending_event(client)

    class BrokenSocket(RecordingSocket):
        async def send_json(self, payload: dict[str, Any]) -> None:
            raise RuntimeError("closed")

    async def run() -> None:
        broker = OtpWebSocketBroker()
        await broker.add(BrokenSocket(), OtpSubscription(PHONE))
        await broker.publish(event)
        assert await broker.count() == 0

    asyncio.run(run())
    assert store.get_otp_delivery(UUID(event["message_id"])) is not None
    assert client.get("/api/v1/admin/otps", headers=ADMIN_HEADERS).json()[0]["status"] == "available"
    pending = store.get_otp_delivery(UUID(event["message_id"]))
    assert pending is not None
    assert pending["expires_at"] == event["expires_at"]
    assert store.claim(phone_number=PHONE).id == UUID(event["otp_id"])
    with pytest.raises(LookupError):
        store.claim(phone_number=PHONE)


def test_ws_two_subscribers_receive_only_one_copy(client: TestClient) -> None:
    event = pending_event(client)
    first, second = RecordingSocket(), RecordingSocket()

    async def run() -> None:
        broker = OtpWebSocketBroker()
        await broker.add(first, OtpSubscription(PHONE))
        await broker.add(second, OtpSubscription(PHONE))
        await asyncio.gather(broker.publish(event), broker.publish(event))

    asyncio.run(run())
    assert len(first.sent) + len(second.sent) == 1


def test_ws_inflight_delivery_blocks_http_claim_without_holding_transaction(client: TestClient) -> None:
    event = pending_event(client)

    async def run() -> None:
        entered, release = asyncio.Event(), asyncio.Event()

        class PausedSocket(RecordingSocket):
            async def send_json(self, payload: dict[str, Any]) -> None:
                entered.set()
                await release.wait()
                await super().send_json(payload)

        broker = OtpWebSocketBroker()
        socket = PausedSocket()
        await broker.add(socket, OtpSubscription(PHONE))
        publishing = asyncio.create_task(broker.publish(event))
        await asyncio.wait_for(entered.wait(), 2)
        try:
            claimed = await asyncio.wait_for(asyncio.to_thread(store.claim, phone_number=PHONE), 2)
        except LookupError:
            claimed = None
        finally:
            release.set()
            await publishing
        assert claimed is None
        assert len(socket.sent) == 1

    asyncio.run(run())


def test_ws_does_not_send_event_already_claimed_over_http(client: TestClient) -> None:
    event = pending_event(client)
    store.claim(phone_number=PHONE)
    socket = RecordingSocket()

    async def run() -> None:
        broker = OtpWebSocketBroker()
        await broker.add(socket, OtpSubscription(PHONE))
        await broker.publish(event)

    asyncio.run(run())
    assert not socket.sent


def test_ws_expired_event_is_not_sent(client: TestClient) -> None:
    event = pending_event(client)
    store.age_message(UUID(event["message_id"]), seconds=1)
    socket = RecordingSocket()

    async def run() -> None:
        broker = OtpWebSocketBroker()
        await broker.add(socket, OtpSubscription(PHONE))
        await broker.publish(event)

    asyncio.run(run())
    assert not socket.sent


def test_ws_timeout_returns_to_available_without_fanout(client: TestClient) -> None:
    event = pending_event(client)
    fast = RecordingSocket()

    async def run() -> None:
        never = asyncio.Event()

        class SlowSocket(RecordingSocket):
            async def send_json(self, payload: dict[str, Any]) -> None:
                await never.wait()

        broker = OtpWebSocketBroker(send_timeout_seconds=0.02)
        await broker.add(SlowSocket(), OtpSubscription(PHONE))
        await broker.add(fast, OtpSubscription(PHONE))
        await broker.publish(event)
        assert await broker.count() == 1

    asyncio.run(run())
    assert not fast.sent
    assert store.get_otp_delivery(UUID(event["message_id"])) is not None


def test_ws_revoked_subscriber_never_consumes_or_receives(client: TestClient) -> None:
    event = pending_event(client)
    socket = RecordingSocket()

    async def run() -> None:
        broker = OtpWebSocketBroker()
        await broker.add(socket, OtpSubscription(PHONE), script_token="revoked-test-token")
        await broker.publish(event)
        assert await broker.count() == 0

    asyncio.run(run())
    assert not socket.sent
    assert store.get_otp_delivery(UUID(event["message_id"])) is not None


def test_ws_rechecks_routing_instead_of_sending_a_stale_event(client: TestClient) -> None:
    event = pending_event(client)
    put_sim_profile(client, event["device_id"], 0, subscription_id=None, phone_number="+15550100006")
    socket = RecordingSocket()

    async def run() -> None:
        broker = OtpWebSocketBroker()
        await broker.add(socket, OtpSubscription(PHONE))
        await broker.publish(event)

    asyncio.run(run())
    assert not socket.sent
    assert store.get_otp_delivery(UUID(event["message_id"])) is not None


def test_ws_cancelled_ingress_finishes_the_owned_delivery(client: TestClient) -> None:
    event = pending_event(client)

    async def run() -> None:
        entered, release = asyncio.Event(), asyncio.Event()

        class PausedSocket(RecordingSocket):
            async def send_json(self, payload: dict[str, Any]) -> None:
                entered.set()
                await release.wait()
                await super().send_json(payload)

        socket = PausedSocket()
        broker = OtpWebSocketBroker()
        await broker.add(socket, OtpSubscription(PHONE))
        publishing = asyncio.create_task(broker.publish(event))
        await asyncio.wait_for(entered.wait(), 2)
        publishing.cancel()
        with pytest.raises(asyncio.CancelledError):
            await publishing
        deliveries = list(broker._deliveries)
        assert len(deliveries) == 1
        release.set()
        await asyncio.wait_for(asyncio.gather(*deliveries), 2)
        assert len(socket.sent) == 1

    asyncio.run(run())
    assert client.get("/api/v1/admin/otps", headers=ADMIN_HEADERS).json()[0]["status"] == "claimed"


def test_ws_cancelled_delivery_releases_reservation(client: TestClient) -> None:
    event = pending_event(client)

    async def run() -> None:
        entered = asyncio.Event()

        class PausedSocket(RecordingSocket):
            async def send_json(self, payload: dict[str, Any]) -> None:
                entered.set()
                await asyncio.Event().wait()

        broker = OtpWebSocketBroker()
        await broker.add(PausedSocket(), OtpSubscription(PHONE))
        publishing = asyncio.create_task(broker.publish(event))
        await asyncio.wait_for(entered.wait(), 2)
        for delivery in tuple(broker._deliveries):
            delivery.cancel()
        with pytest.raises(asyncio.CancelledError):
            await publishing

    asyncio.run(run())
    assert store.get_otp_delivery(UUID(event["message_id"])) is not None


def test_ws_delivery_token_prevents_stale_finalization(client: TestClient) -> None:
    event = pending_event(client)
    otp_id = UUID(event["otp_id"])
    first_token, second_token = str(uuid4()), str(uuid4())
    args = {"otp_id": otp_id, "message_id": UUID(event["message_id"]), "phone_number": PHONE}
    assert store.reserve_otp_delivery(**args, delivery_token=first_token) is not None
    assert store.finish_otp_delivery(otp_id=otp_id, delivery_token=first_token, delivered=False)
    assert store.reserve_otp_delivery(**args, delivery_token=second_token) is not None
    assert not store.finish_otp_delivery(otp_id=otp_id, delivery_token=first_token, delivered=True)
    assert store.finish_otp_delivery(otp_id=otp_id, delivery_token=second_token, delivered=True)


def test_ws_atomic_reservation_across_separate_store_instances(client: TestClient, database_url: str) -> None:
    event = pending_event(client)
    other = RelayStore()
    other.configure(database_url)
    barrier = Barrier(2)

    def reserve(candidate: RelayStore) -> dict[str, Any] | None:
        barrier.wait(timeout=3)
        return candidate.reserve_otp_delivery(otp_id=UUID(event["otp_id"]), message_id=UUID(event["message_id"]), phone_number=PHONE, delivery_token=str(uuid4()))

    try:
        with ThreadPoolExecutor(max_workers=2) as executor:
            results = list(executor.map(reserve, (store, other)))
        assert sum(result is not None for result in results) == 1
        with pytest.raises(LookupError):
            other.claim(phone_number=PHONE)
    finally:
        other.dispose()


def test_ws_interrupted_reservation_expires_instead_of_resending(client: TestClient) -> None:
    event = pending_event(client)
    message_id = UUID(event["message_id"])
    assert store.reserve_otp_delivery(otp_id=UUID(event["otp_id"]), message_id=message_id, phone_number=PHONE, delivery_token=str(uuid4())) is not None
    with pytest.raises(LookupError):
        store.claim(phone_number=PHONE)
    store.age_message(message_id, seconds=1)
    store.cleanup_otps()
    with store.session_factory() as session:
        assert session.scalar(select(OtpModel).where(OtpModel.id == event["otp_id"])) is None


def test_ws_subscription_is_registered_without_otp_overtaking_confirmation(client: TestClient) -> None:
    event = pending_event(client)

    async def run() -> None:
        confirming, release = asyncio.Event(), asyncio.Event()

        class ConfirmingSocket(RecordingSocket):
            async def send_json(self, payload: dict[str, Any]) -> None:
                if payload["type"] == "subscribed":
                    confirming.set()
                    await release.wait()
                await super().send_json(payload)

        broker = OtpWebSocketBroker()
        socket = ConfirmingSocket()
        adding = asyncio.create_task(broker.add(
            socket, OtpSubscription(PHONE), subscribed_frame={"type": "subscribed"},
        ))
        await asyncio.wait_for(confirming.wait(), 2)
        assert await broker.count() == 1
        assert not socket.sent
        publishing = asyncio.create_task(broker.publish(event))
        release.set()
        await adding
        assert await publishing
        assert [frame["type"] for frame in socket.sent] == ["subscribed", "otp"]

    asyncio.run(run())


def test_ws_failed_subscription_confirmation_cannot_consume(client: TestClient) -> None:
    event = pending_event(client)

    class BrokenSocket(RecordingSocket):
        async def send_json(self, payload: dict[str, Any]) -> None:
            raise RuntimeError("closed")

    async def run() -> None:
        broker = OtpWebSocketBroker()
        with pytest.raises(RuntimeError, match="closed"):
            await broker.add(BrokenSocket(), OtpSubscription(PHONE), subscribed_frame={"type": "subscribed"})
        assert await broker.count() == 0
        assert not await broker.publish(event)

    asyncio.run(run())
    assert store.get_otp_delivery(UUID(event["message_id"])) is not None


@pytest.mark.parametrize("field", ["sender", "keyword"])
@pytest.mark.parametrize("value", [1, [], {}])
def test_http_claim_rejects_invalid_filter_without_consuming(
    client: TestClient, field: str, value: Any,
) -> None:
    event = pending_event(client)
    token = create_claim_client(client)
    response = client.post(
        "/api/v1/otp/claim", json={"phone_number": PHONE, field: value},
        headers={"Authorization": f"Bearer {token}"},
    )
    assert response.status_code == 422
    assert store.get_otp_delivery(UUID(event["message_id"])) is not None


def test_http_and_ws_reservation_compete_across_store_instances(
    client: TestClient, database_url: str,
) -> None:
    event = pending_event(client)
    other = RelayStore()
    other.configure(database_url)
    barrier = Barrier(2)

    def reserve_ws() -> bool:
        barrier.wait(timeout=3)
        return store.reserve_otp_delivery(
            otp_id=UUID(event["otp_id"]), message_id=UUID(event["message_id"]),
            phone_number=PHONE, delivery_token=str(uuid4()),
        ) is not None

    def claim_http() -> bool:
        barrier.wait(timeout=3)
        try:
            other.claim(phone_number=PHONE)
            return True
        except LookupError:
            return False

    try:
        with ThreadPoolExecutor(max_workers=2) as executor:
            ws_result = executor.submit(reserve_ws)
            http_result = executor.submit(claim_http)
            assert sum((ws_result.result(timeout=5), http_result.result(timeout=5))) == 1
    finally:
        other.dispose()


def test_webmessage_ingest_ws_updates_admin_message_and_otp_records(client: TestClient) -> None:
    created = create_device(client, client_type="ios_webmessage", auth_kind="bearer")
    device_id = created["device"]["id"]
    put_sim_profile(client, device_id, 0, subscription_id=None, phone_number=PHONE)
    token = create_claim_client(client)
    with client.websocket_connect("/api/v1/ws/otp") as websocket:
        websocket.send_json({"type": "auth", "token": token})
        assert websocket.receive_json()["type"] == "auth_ok"
        websocket.send_json({"type": "subscribe", "phone_number": PHONE, "device_id": device_id})
        assert websocket.receive_json()["type"] == "subscribed"
        response = client.post(
            "/api/v1/ingest/webmessage", json=webmessage_event(),
            headers={"Authorization": f"Bearer {created['credential']['secret']}"},
        )
        assert response.status_code == 201
        received = websocket.receive_json()
    assert received["message_id"] == response.json()["message_id"]
    assert received["code"] == "482731"
    messages = client.get("/api/v1/admin/messages", headers=ADMIN_HEADERS).json()
    assert messages[0]["otp_status"] == "claimed"
    assert messages[0]["otp_code"] is None
    otps = client.get("/api/v1/admin/otps", headers=ADMIN_HEADERS).json()
    assert otps[0]["id"] == received["otp_id"]
    assert otps[0]["status"] == "claimed"
    assert otps[0]["claimed_at"] is not None
    assert "code" not in otps[0]
    assert "delivery_token" not in received
    assert "delivery_token" not in otps[0]


@pytest.mark.parametrize("transport", ["websocket", "http", "text"])
def test_successful_delivery_synchronizes_admin_live_message(
    client: TestClient, transport: str,
) -> None:
    created = create_device(client, client_type="ios_webmessage", auth_kind="bearer")
    device_id = created["device"]["id"]
    put_sim_profile(client, device_id, 0, subscription_id=None, phone_number=PHONE)

    def ingest() -> str:
        response = client.post(
            "/api/v1/ingest/webmessage", json=webmessage_event(guid=str(uuid4())),
            headers={"Authorization": f"Bearer {created['credential']['secret']}"},
        )
        assert response.status_code == 201
        return str(response.json()["message_id"])

    message_id = ingest() if transport != "websocket" else ""
    token = create_claim_client(client)
    headers = {"Authorization": f"Bearer {token}"}
    with client.websocket_connect("/api/v1/ws/admin/messages") as admin_socket:
        admin_socket.send_json({"type": "auth", "token": ADMIN_HEADERS["X-Admin-Token"]})
        assert admin_socket.receive_json()["type"] == "auth_ok"
        admin_socket.send_json({"type": "subscribe", "device_id": device_id})
        assert admin_socket.receive_json()["type"] == "subscribed"
        if transport == "websocket":
            with client.websocket_connect("/api/v1/ws/otp") as socket:
                socket.send_json({"type": "auth", "token": token})
                assert socket.receive_json()["type"] == "auth_ok"
                socket.send_json({"type": "subscribe", "phone_number": PHONE})
                assert socket.receive_json()["type"] == "subscribed"
                message_id = ingest()
                received = socket.receive_json()
                assert received["message_id"] == message_id
                assert received["code"] == "482731"
        elif transport == "text":
            result = client.get("/api/v1/otp/claim.txt", params={"phone_number": PHONE}, headers=headers)
            assert result.status_code == 200
            assert result.text == "482731"
        else:
            result = client.post("/api/v1/otp/claim", json={"phone_number": PHONE}, headers=headers)
            assert result.status_code == 200
            assert result.json()["message_id"] == message_id
            assert result.json()["code"] == "482731"
        notification = admin_socket.receive_json()
    assert notification["type"] == "message"
    assert notification["id"] == message_id
    assert notification["otp_status"] == "claimed"
    assert notification["otp_code"] is None
