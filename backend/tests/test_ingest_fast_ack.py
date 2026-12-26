import asyncio
import gc
import json
import threading
import time
import warnings
from collections.abc import Callable
from datetime import datetime, timezone
from typing import Any
from uuid import UUID, uuid4

import anyio
import pytest
from fastapi.testclient import TestClient

from app.api import relay
from app.core.config import settings
from app.services.admin_message_websocket import (
    AdminMessageSubscription,
    AdminMessageWebSocketBroker,
)
from app.services.mqtt_contract import build_mqtt_envelope, mqtt_message_topic
from app.services.otp_websocket import OtpWebSocketBroker, otp_broker
from app.services.store import store

from .test_relay import (
    create_claim_client,
    create_device,
    put_sim_profile,
    relay_payload,
    webmessage_event,
)
from .test_root_ingest_websocket import _create_root_device, _signed_frame

PHONE = "+15550100005"
SLOW_PUBLISH_SECONDS = 0.5
FAST_ACK_LIMIT_SECONDS = 0.25


def _receive_json(websocket: Any, timeout: float = 3.0) -> dict[str, Any]:
    async def receive() -> dict[str, Any]:
        with anyio.fail_after(timeout):
            message = await websocket._send_rx.receive()
        websocket._raise_on_close(message)
        data = json.loads(message["text"])
        assert isinstance(data, dict)
        return data

    return websocket.portal.call(receive)


def _wait_until(predicate: Callable[[], bool], timeout: float = 3.0) -> None:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if predicate():
            return
        time.sleep(0.02)
    assert predicate()


def _drain_ingest_tasks(timeout: float = 4.0) -> None:
    _wait_until(
        lambda: not otp_broker._deliveries and not relay._ingest_background_tasks,
        timeout=timeout,
    )


def _subscribe_otp(client: TestClient, token: str, phone: str = PHONE) -> Any:
    websocket = client.websocket_connect("/api/v1/ws/otp")
    websocket.__enter__()
    try:
        websocket.send_json({"type": "auth", "token": token})
        assert websocket.receive_json()["type"] == "auth_ok"
        websocket.send_json({"type": "subscribe", "phone_number": phone})
        assert websocket.receive_json()["type"] == "subscribed"
    except Exception:
        websocket.__exit__(None, None, None)
        raise
    return websocket


def _close_ws(websocket: Any) -> None:
    websocket.__exit__(None, None, None)


def _subscribe_admin(client: TestClient, device_id: str | None = None) -> Any:
    websocket = client.websocket_connect("/api/v1/ws/admin/messages")
    websocket.__enter__()
    try:
        websocket.send_json({"type": "auth", "token": settings.admin_token})
        assert websocket.receive_json()["type"] == "auth_ok"
        subscription: dict[str, Any] = {"type": "subscribe"}
        if device_id is not None:
            subscription["device_id"] = device_id
        websocket.send_json(subscription)
        assert websocket.receive_json()["type"] == "subscribed"
    except Exception:
        websocket.__exit__(None, None, None)
        raise
    return websocket


class _ThreadCounter:
    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._count = 0

    def increment(self) -> None:
        with self._lock:
            self._count += 1

    def count(self) -> int:
        with self._lock:
            return self._count


def _install_slow_publishers(
    monkeypatch: pytest.MonkeyPatch,
) -> tuple[list[dict[str, Any]], _ThreadCounter]:
    original_publish_one = otp_broker._publish_one
    original_admin_publish = relay.admin_message_broker.publish
    real_schedule = otp_broker.schedule
    scheduled_events: list[dict[str, Any]] = []
    otp_started = _ThreadCounter()

    async def slow_publish_one(event: dict[str, Any]) -> bool:
        otp_started.increment()
        await asyncio.sleep(SLOW_PUBLISH_SECONDS)
        return await original_publish_one(event)

    async def slow_admin_publish(event: dict[str, Any]) -> int:
        await asyncio.sleep(SLOW_PUBLISH_SECONDS)
        return await original_admin_publish(event)

    def spy_schedule(event: dict[str, Any]) -> asyncio.Task[bool]:
        scheduled_events.append(event)
        return real_schedule(event)

    monkeypatch.setattr(otp_broker, "_publish_one", slow_publish_one)
    monkeypatch.setattr(otp_broker, "schedule", spy_schedule)
    monkeypatch.setattr(relay.admin_message_broker, "publish", slow_admin_publish)
    return scheduled_events, otp_started


def test_otp_broker_schedule_nonblocking_tracked_and_logs_errors(
    monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    async def scenario() -> None:
        broker = OtpWebSocketBroker()
        started = asyncio.Event()
        release = asyncio.Event()

        async def fake_publish_one(event: dict[str, Any]) -> bool:
            if event.get("fail"):
                raise RuntimeError("injected otp failure")
            started.set()
            await release.wait()
            return True

        monkeypatch.setattr(broker, "_publish_one", fake_publish_one)
        task = broker.schedule({"otp_id": str(uuid4())})
        assert isinstance(task, asyncio.Task)
        assert not task.done()
        assert task in broker._deliveries
        assert len(broker._deliveries) == 1

        await asyncio.wait_for(started.wait(), timeout=1)
        release.set()
        assert await asyncio.wait_for(task, timeout=1) is True
        await asyncio.sleep(0)
        assert broker._deliveries == set()

        with caplog.at_level("ERROR", logger="app.services.otp_websocket"):
            failing = broker.schedule({"fail": True})
            for _ in range(10):
                await asyncio.sleep(0)
            assert failing.done()
            assert failing not in broker._deliveries
            assert broker._deliveries == set()
        assert "OTP delivery failed" in caplog.text

        release.clear()
        direct_publish = asyncio.create_task(broker.publish({"otp_id": str(uuid4())}))
        await asyncio.wait_for(started.wait(), timeout=1)
        assert not direct_publish.done()
        release.set()
        assert await asyncio.wait_for(direct_publish, timeout=1) is True
        await asyncio.sleep(0)
        assert broker._deliveries == set()

    asyncio.run(scenario())


def test_admin_broker_schedule_nonblocking_tracked_and_logs_errors(
    monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    async def scenario() -> None:
        broker = AdminMessageWebSocketBroker()
        started = asyncio.Event()
        release = asyncio.Event()

        async def fake_publish(event: dict[str, Any]) -> int:
            if event.get("fail"):
                raise RuntimeError("injected admin failure")
            started.set()
            await release.wait()
            return 1

        monkeypatch.setattr(broker, "publish", fake_publish)
        task = broker.schedule({"type": "message"})
        assert isinstance(task, asyncio.Task)
        assert not task.done()
        assert task in broker._scheduled_tasks
        assert len(broker._scheduled_tasks) == 1

        await asyncio.wait_for(started.wait(), timeout=1)
        release.set()
        assert await asyncio.wait_for(task, timeout=1) == 1
        await asyncio.sleep(0)
        assert broker._scheduled_tasks == set()

        with caplog.at_level("ERROR", logger="app.services.admin_message_websocket"):
            failing = broker.schedule({"fail": True})
            for _ in range(10):
                await asyncio.sleep(0)
            assert failing.done()
            assert broker._scheduled_tasks == set()
        assert "Admin message WebSocket delivery failed (RuntimeError)" in caplog.text

        release.clear()
        never = asyncio.Event()

        async def hanging_publish(_event: dict[str, Any]) -> int:
            await never.wait()
            return 1

        monkeypatch.setattr(broker, "publish", hanging_publish)
        cancelled = broker.schedule({"type": "message"})
        assert cancelled in broker._scheduled_tasks
        cancelled.cancel()
        with pytest.raises(asyncio.CancelledError):
            await cancelled
        await asyncio.sleep(0)
        assert broker._scheduled_tasks == set()
        assert await broker.count() == 0

    asyncio.run(scenario())


def test_broker_schedule_without_running_loop_is_safe() -> None:
    for broker in (OtpWebSocketBroker(), AdminMessageWebSocketBroker()):
        with warnings.catch_warnings(record=True) as caught:
            warnings.simplefilter("always")
            with pytest.raises(RuntimeError):
                broker.schedule({"type": "otp", "message_id": str(uuid4())})
            gc.collect()
        assert not [item for item in caught if issubclass(item.category, RuntimeWarning)]


def test_admin_broker_schedule_delivers_to_real_subscriber() -> None:
    async def scenario() -> None:
        broker = AdminMessageWebSocketBroker()

        class FakeSocket:
            def __init__(self) -> None:
                self.sent: list[dict[str, Any]] = []

            async def send_json(self, payload: dict[str, Any]) -> None:
                self.sent.append(payload)

        socket = FakeSocket()
        await broker.add(socket, AdminMessageSubscription(device_id="dev-1"))
        task = broker.schedule({"type": "message", "device_id": "dev-1"})
        assert await asyncio.wait_for(task, timeout=1) == 1
        await asyncio.sleep(0)
        assert broker._scheduled_tasks == set()
        assert socket.sent == [{"type": "message", "device_id": "dev-1"}]

    asyncio.run(scenario())


def test_http_ingest_fast_ack_and_background_delivery(
    client: TestClient, monkeypatch: pytest.MonkeyPatch
) -> None:
    created = create_device(client, client_type="ios_shortcut", auth_kind="bearer")
    device_id = created["device"]["id"]
    put_sim_profile(client, device_id, 0, subscription_id=None, phone_number=PHONE)
    token = created["credential"]["secret"]
    script_token = create_claim_client(client)
    scheduled_events, otp_started_count = _install_slow_publishers(monkeypatch)

    otp_socket = _subscribe_otp(client, script_token)
    admin_socket = _subscribe_admin(client, device_id)
    try:
        message_id_key = str(uuid4())
        payload = relay_payload(message_id_key)
        payload["sim_slot"] = 0
        headers = {"Authorization": f"Bearer {token}", "X-Idempotency-Key": message_id_key}

        started_at = time.perf_counter()
        response = client.post("/api/v1/ingest/messages", json=payload, headers=headers)
        elapsed = time.perf_counter() - started_at

        assert response.status_code == 201
        body = response.json()
        assert set(body) == {"accepted", "duplicate", "message_id"}
        assert body["accepted"] is True
        assert body["duplicate"] is False
        message_id = body["message_id"]
        assert elapsed < FAST_ACK_LIMIT_SECONDS, f"HTTP ingest ack took {elapsed:.3f}s"
        assert len(scheduled_events) == 1, "otp_broker.schedule should run before HTTP response"
        assert scheduled_events[0]["message_id"] == message_id

        listed = client.get("/api/v1/admin/messages", headers={"X-Admin-Token": settings.admin_token})
        assert listed.status_code == 200
        assert [row["id"] for row in listed.json()] == [message_id], "DB commit must precede ack"

        otp_message = _receive_json(otp_socket)
        assert otp_message["type"] == "otp"
        assert otp_message["message_id"] == message_id
        assert otp_message["code"] == "482731"

        admin_message = _receive_json(admin_socket)
        assert admin_message["type"] == "message"
        assert admin_message["id"] == message_id
        assert admin_message["body"] == payload["body"]
        _drain_ingest_tasks()

        duplicate = client.post("/api/v1/ingest/messages", json=payload, headers=headers)
        assert duplicate.status_code == 200
        assert duplicate.json() == {"accepted": True, "duplicate": True, "message_id": message_id}
        assert len(scheduled_events) == 1

        conflict_payload = relay_payload(message_id_key, body="Your one-time access code is 927415")
        conflict = client.post(
            "/api/v1/ingest/messages", json=conflict_payload, headers=headers
        )
        assert conflict.status_code == 409
        assert conflict.json()["error"]["code"] == "idempotency_conflict"
        assert len(scheduled_events) == 1

        otp_socket.send_json({"type": "ping"})
        assert _receive_json(otp_socket) == {"type": "pong"}
        admin_socket.send_json({"type": "ping"})
        assert _receive_json(admin_socket) == {"type": "pong"}
        _drain_ingest_tasks()
        assert otp_started_count.count() == 1
    finally:
        _drain_ingest_tasks()
        _close_ws(admin_socket)
        _close_ws(otp_socket)


def test_ws_ingest_fast_ack_before_push_and_delivery_preserved(
    client: TestClient, monkeypatch: pytest.MonkeyPatch
) -> None:
    created = _create_root_device(client)
    device_id = created["device"]["id"]
    put_sim_profile(client, device_id, 0, subscription_id=None, phone_number=PHONE)
    script_token = create_claim_client(client)
    _scheduled_events, _otp_started_count = _install_slow_publishers(monkeypatch)

    otp_socket = _subscribe_otp(client, script_token)
    admin_socket = _subscribe_admin(client, device_id)
    ingest_socket = client.websocket_connect("/api/v1/ws/ingest")
    ingest_socket.__enter__()
    try:
        assert ingest_socket.receive_json() == {"type": "ready"}
        frame = _signed_frame(created, nonce="fast-ack-ws-nonce-1", message_id="fast-ack-ws-1")

        started_at = time.perf_counter()
        ingest_socket.send_json(frame)
        ack = _receive_json(ingest_socket, timeout=1.0)
        elapsed = time.perf_counter() - started_at

        assert elapsed < FAST_ACK_LIMIT_SECONDS, f"WS ingest ack took {elapsed:.3f}s"
        assert set(ack) == {
            "type",
            "accepted",
            "duplicate",
            "status_code",
            "message_id",
        }
        assert ack["type"] == "accepted"
        assert ack["accepted"] is True
        assert ack["duplicate"] is False
        assert ack["status_code"] == 201
        assert isinstance(ack["message_id"], str)

        ingest_socket.send_json({"type": "ping"})
        assert _receive_json(ingest_socket, timeout=1.0) == {"type": "pong"}

        otp_message = _receive_json(otp_socket)
        assert otp_message["type"] == "otp"
        assert otp_message["message_id"] == ack["message_id"]
        assert otp_message["code"] == "482731"

        admin_message = _receive_json(admin_socket)
        assert admin_message["type"] == "message"
        assert admin_message["id"] == ack["message_id"]
        _drain_ingest_tasks()

        ingest_socket.send_json(frame)
        duplicate_ack = _receive_json(ingest_socket, timeout=1.0)
        assert duplicate_ack == {
            "type": "accepted",
            "accepted": True,
            "duplicate": True,
            "status_code": 200,
            "message_id": ack["message_id"],
        }

        bad_frame = dict(frame, nonce="fast-ack-ws-bad-nonce", signature="invalid-signature")
        ingest_socket.send_json(bad_frame)
        auth_error = _receive_json(ingest_socket, timeout=1.0)
        assert auth_error["type"] == "error"
        assert auth_error["accepted"] is False
        assert auth_error["status_code"] == 401
        assert auth_error["code"] == "invalid_device_token"

        otp_socket.send_json({"type": "ping"})
        assert _receive_json(otp_socket) == {"type": "pong"}
        admin_socket.send_json({"type": "ping"})
        assert _receive_json(admin_socket) == {"type": "pong"}
        ingest_socket.send_json({"type": "ping"})
        assert _receive_json(ingest_socket) == {"type": "pong"}
        _drain_ingest_tasks()
    finally:
        _drain_ingest_tasks()
        ingest_socket.__exit__(None, None, None)
        _close_ws(admin_socket)
        _close_ws(otp_socket)


@pytest.mark.parametrize("route", ["shortcut", "webmessage", "mqtt"])
def test_other_http_ingest_routes_fast_ack_and_push(
    client: TestClient, monkeypatch: pytest.MonkeyPatch, route: str
) -> None:
    scheduled_events, _ = _install_slow_publishers(monkeypatch)

    if route == "shortcut":
        created = create_device(client, client_type="ios_shortcut", auth_kind="bearer")
        device_id = created["device"]["id"]
        put_sim_profile(client, device_id, 0, subscription_id=None, phone_number=PHONE)
        path = "/api/v1/ingest/shortcut"
        body: dict[str, Any] = {"message": "Your verification code is 482731"}
        headers = {"Authorization": f"Bearer {created['credential']['secret']}"}
    elif route == "webmessage":
        created = create_device(client, client_type="ios_webmessage", auth_kind="bearer")
        device_id = created["device"]["id"]
        put_sim_profile(client, device_id, 0, subscription_id=None, phone_number=PHONE)
        path = "/api/v1/ingest/webmessage"
        body = webmessage_event(guid=str(uuid4()))
        headers = {"Authorization": f"Bearer {created['credential']['secret']}"}
    else:
        created = create_device(client, client_type="air724_mqtt", auth_kind="hmac")
        device_id = created["device"]["id"]
        put_sim_profile(client, device_id, 0, subscription_id=None, phone_number=PHONE)
        monkeypatch.setattr(settings, "mqtt_bridge_token", "mqtt-bridge-token-for-tests-1234567890")
        envelope = build_mqtt_envelope(
            device_id=device_id,
            hmac_secret=created["credential"]["secret"],
            message={
                "schema_version": 1,
                "client_message_id": f"mqtt-fast-{uuid4()}",
                "received_at": "2026-09-02T01:02:03+00:00",
                "sender": "10690000",
                "body": "验证码 482731",
                "source": "air724_mqtt",
                "metadata": {"imei": "868600000000001"},
                "sim_slot": 0,
            },
            timestamp=str(int(datetime.now(timezone.utc).timestamp())),
            nonce=f"mqtt-fast-nonce-{uuid4()}",
        )
        path = "/api/v1/ingest/mqtt"
        body = envelope
        headers = {
            "Authorization": "Bearer mqtt-bridge-token-for-tests-1234567890",
            "X-MQTT-Topic": mqtt_message_topic(device_id),
        }

    script_token = create_claim_client(client)
    otp_socket = _subscribe_otp(client, script_token)
    try:
        started_at = time.perf_counter()
        response = client.post(path, json=body, headers=headers)
        elapsed = time.perf_counter() - started_at

        assert response.status_code == 201, response.text
        assert response.json()["duplicate"] is False
        assert elapsed < FAST_ACK_LIMIT_SECONDS, f"{route} ingest ack took {elapsed:.3f}s"
        assert len(scheduled_events) == 1

        received = _receive_json(otp_socket)
        assert received["type"] == "otp"
        assert received["message_id"] == response.json()["message_id"]
        assert received["code"] == "482731"
        assert store.get_message(UUID(response.json()["message_id"])) is not None
        _drain_ingest_tasks()
    finally:
        _drain_ingest_tasks()
        _close_ws(otp_socket)


def test_broker_schedule_methods_are_synchronous() -> None:
    broker = OtpWebSocketBroker()
    assert not asyncio.iscoroutinefunction(broker.schedule)
    admin_broker = AdminMessageWebSocketBroker()
    assert not asyncio.iscoroutinefunction(admin_broker.schedule)
