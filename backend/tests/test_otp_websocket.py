import asyncio
from typing import Any
from uuid import UUID, uuid4

from fastapi.testclient import TestClient

from app.services.otp_websocket import OtpSubscription, OtpWebSocketBroker
from app.services.store import store

from .test_relay import create_device, put_sim_profile, webmessage_event

PHONE = "+15550100005"
OTHER_PHONE = "+15550100006"


def persisted_event(client: TestClient, phone: str = PHONE) -> dict[str, Any]:
    created = create_device(client, client_type="ios_webmessage", auth_kind="bearer")
    put_sim_profile(client, created["device"]["id"], 0, subscription_id=None, phone_number=phone)
    response = client.post(
        "/api/v1/ingest/webmessage",
        json=webmessage_event(guid=str(uuid4()), body="Your access code is 482731"),
        headers={"Authorization": f"Bearer {created['credential']['secret']}"},
    )
    assert response.status_code == 201
    event = store.get_otp_delivery(UUID(response.json()["message_id"]))
    assert event is not None
    return event


class FakeWebSocket:
    def __init__(self) -> None:
        self.sent: list[dict[str, object]] = []

    async def send_json(self, payload: dict[str, object]) -> None:
        self.sent.append(payload)


def test_broker_delivers_only_matching_phone_and_optional_filters(client: TestClient) -> None:
    event = persisted_event(client)
    other_event = persisted_event(client, OTHER_PHONE)
    asyncio.run(_test_broker_delivers_only_matching_phone_and_optional_filters(event, other_event))


async def _test_broker_delivers_only_matching_phone_and_optional_filters(
    event: dict[str, Any], other_event: dict[str, Any],
) -> None:
    broker = OtpWebSocketBroker()
    socket = FakeWebSocket()
    subscription = OtpSubscription(phone_number="+15550100005", sender="Service", keyword="code")
    await broker.add(socket, subscription)

    assert await broker.publish(event)
    assert not await broker.publish(other_event)

    assert [item["code"] for item in socket.sent] == ["482731"]


def test_broker_removes_socket_when_send_fails(client: TestClient) -> None:
    asyncio.run(_test_broker_removes_socket_when_send_fails(persisted_event(client)))


async def _test_broker_removes_socket_when_send_fails(event: dict[str, Any]) -> None:
    broker = OtpWebSocketBroker()

    class BrokenSocket(FakeWebSocket):
        async def send_json(self, payload: dict[str, object]) -> None:
            raise RuntimeError("closed")

    socket = BrokenSocket()
    await broker.add(socket, OtpSubscription(phone_number="+15550100005"))
    assert not await broker.publish(event)
    assert await broker.count() == 0


def test_slow_socket_does_not_block_delivery_to_another_phone(client: TestClient) -> None:
    slow_event = persisted_event(client)
    fast_event = persisted_event(client, OTHER_PHONE)
    asyncio.run(_test_slow_socket_does_not_block_other_subscribers(slow_event, fast_event))


async def _test_slow_socket_does_not_block_other_subscribers(
    slow_event: dict[str, Any], fast_event: dict[str, Any],
) -> None:
    broker = OtpWebSocketBroker(send_timeout_seconds=5.0)
    slow_started = asyncio.Event()
    release_slow = asyncio.Event()
    fast_sent = asyncio.Event()

    class SlowSocket(FakeWebSocket):
        async def send_json(self, payload: dict[str, object]) -> None:
            slow_started.set()
            await release_slow.wait()
            await super().send_json(payload)

    class FastSocket(FakeWebSocket):
        async def send_json(self, payload: dict[str, object]) -> None:
            await super().send_json(payload)
            fast_sent.set()

    slow, fast = SlowSocket(), FastSocket()
    await broker.add(slow, OtpSubscription(PHONE))
    await broker.add(fast, OtpSubscription(OTHER_PHONE))
    publish_task = asyncio.create_task(broker.publish(slow_event))
    try:
        await asyncio.wait_for(slow_started.wait(), timeout=2)
        assert await asyncio.wait_for(broker.publish(fast_event), timeout=2)
        assert fast_sent.is_set()
        assert not slow.sent
    finally:
        release_slow.set()
        await publish_task
    assert len(slow.sent) == len(fast.sent) == 1


def test_subscription_normalizes_phone_number() -> None:
    subscription = OtpSubscription(phone_number="+1 (555) 010-0005")
    assert subscription.phone_number == "+15550100005"


def test_subscription_normalizes_mainland_phone_number_variants() -> None:
    assert OtpSubscription(phone_number="13800138000").phone_number == "+8613800138000"
    assert OtpSubscription(phone_number="8613800138000").phone_number == "+8613800138000"
    assert OtpSubscription(phone_number="+8613800138000").phone_number == "+8613800138000"


def test_subscription_matches_event_phone_written_before_e164_unification() -> None:
    subscription = OtpSubscription(phone_number="13800138001")
    event = {
        "phone_number": "13800138001",
        "sender": "Service",
        "body": "code 482731",
    }
    assert subscription.matches(event)
