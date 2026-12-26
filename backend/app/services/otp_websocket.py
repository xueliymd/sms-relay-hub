"""Single-consumer live OTP delivery, consumed by the server without an ACK.

The broker deliberately has no backlog. A reconnecting client must use the
HTTP claim endpoint once to recover codes that arrived while its socket was
down, then subscribe again for new events.
"""

import asyncio
import logging
from dataclasses import dataclass, field
from typing import Any
from uuid import UUID, uuid4

from app.services.store import normalize_phone_number, store

logger = logging.getLogger(__name__)


@dataclass(frozen=True, slots=True)
class OtpSubscription:
    phone_number: str
    device_id: str | None = None
    sender: str | None = None
    keyword: str | None = None

    def __post_init__(self) -> None:
        object.__setattr__(self, "phone_number", normalize_phone_number(self.phone_number))
        if self.device_id is not None:
            object.__setattr__(self, "device_id", str(self.device_id))
        if self.sender is not None:
            normalized_sender = self.sender.strip()
            object.__setattr__(self, "sender", normalized_sender or None)
        if self.keyword is not None:
            normalized_keyword = self.keyword.strip()
            object.__setattr__(self, "keyword", normalized_keyword or None)

    def matches(self, event: dict[str, Any]) -> bool:
        raw_phone = event.get("phone_number")
        if not isinstance(raw_phone, str):
            return False
        # 事件里的号码来自消息路由字段，历史消息可能仍是 E.164 统一之前
        # 的裸 11 位，所以比较前两侧都规范化。
        try:
            event_phone = normalize_phone_number(raw_phone)
        except ValueError:
            return False
        if event_phone != self.phone_number:
            return False
        if self.device_id is not None and str(event.get("device_id")) != self.device_id:
            return False
        sender = str(event.get("sender", ""))
        if self.sender is not None and self.sender.casefold() not in sender.casefold():
            return False
        body = str(event.get("body", ""))
        if self.keyword is not None and self.keyword.casefold() not in body.casefold():
            return False
        return True


@dataclass(slots=True)
class _Connection:
    websocket: Any
    subscription: OtpSubscription
    script_token: str | None = field(default=None, repr=False)
    delivery_lock: asyncio.Lock = field(default_factory=asyncio.Lock)


class OtpWebSocketBroker:
    def __init__(self, *, send_timeout_seconds: float = 5.0) -> None:
        self._connections: dict[int, _Connection] = {}
        self._lock = asyncio.Lock()
        self.send_timeout_seconds = send_timeout_seconds
        self._deliveries: set[asyncio.Task[bool]] = set()

    async def add(
        self, websocket: Any, subscription: OtpSubscription, *,
        script_token: str | None = None, subscribed_frame: dict[str, Any] | None = None,
    ) -> None:
        connection = _Connection(websocket, subscription, script_token)
        # Make the subscription visible before sending its acknowledgement,
        # but serialize OTPs behind that frame. This closes both the lost-event
        # window and the possibility of an OTP arriving before 'subscribed'.
        async with connection.delivery_lock:
            async with self._lock:
                self._connections[id(websocket)] = connection
            if subscribed_frame is not None:
                try:
                    await asyncio.wait_for(websocket.send_json(subscribed_frame), self.send_timeout_seconds)
                except (Exception, asyncio.CancelledError):
                    await self.remove(websocket)
                    raise

    async def remove(self, websocket: Any) -> None:
        async with self._lock:
            self._connections.pop(id(websocket), None)

    async def count(self) -> int:
        async with self._lock:
            return len(self._connections)

    def schedule(self, event: dict[str, Any]) -> asyncio.Task[bool]:
        """Start a tracked delivery without waiting for it to finish.

        Raises RuntimeError before creating a coroutine when no event loop is
        running so callers never leak an unawaited coroutine.
        """
        asyncio.get_running_loop()
        return self._start_delivery(event)

    def _start_delivery(self, event: dict[str, Any]) -> asyncio.Task[bool]:
        task = asyncio.create_task(self._publish_one(event))
        self._deliveries.add(task)
        task.add_done_callback(self._delivery_done)
        return task

    async def publish(self, event: dict[str, Any]) -> bool:
        # The ingress request can be cancelled after its SMS is committed. Keep
        # the bounded delivery alive so its reservation is always settled.
        task = self._start_delivery(event)
        return await asyncio.shield(task)

    def _delivery_done(self, task: asyncio.Task[bool]) -> None:
        self._deliveries.discard(task)
        if not task.cancelled() and task.exception() is not None:
            logger.error("OTP delivery failed; reservation retained until expiry")

    async def _publish_one(self, event: dict[str, Any]) -> bool:
        try:
            otp_id = UUID(event["otp_id"])
            message_id = UUID(event["message_id"])
        except (KeyError, TypeError, ValueError, AttributeError):
            return False
        async with self._lock:
            connections = list(self._connections.values())
        for connection in connections:
            if not connection.subscription.matches(event):
                continue
            async with connection.delivery_lock:
                async with self._lock:
                    if self._connections.get(id(connection.websocket)) is not connection:
                        continue
                if connection.script_token is not None and not await asyncio.to_thread(store.authenticate_api_client, connection.script_token):
                    await self.remove(connection.websocket)
                    continue
                delivery_token = str(uuid4())
                subscription = connection.subscription
                # Cancellation must not lose the result of a worker thread
                # that successfully committed a reservation.
                reserving = asyncio.create_task(asyncio.to_thread(
                    store.reserve_otp_delivery, otp_id=otp_id, message_id=message_id,
                    delivery_token=delivery_token, phone_number=subscription.phone_number,
                    device_id=subscription.device_id, sender=subscription.sender, keyword=subscription.keyword,
                ))
                try:
                    payload = await asyncio.shield(reserving)
                except asyncio.CancelledError:
                    payload = await reserving
                    if payload is not None:
                        await asyncio.shield(asyncio.to_thread(store.finish_otp_delivery, otp_id=otp_id, delivery_token=delivery_token, delivered=False))
                    raise
                if payload is None:
                    return False
                sent = False
                try:
                    await asyncio.wait_for(
                        connection.websocket.send_json(payload),
                        timeout=self.send_timeout_seconds,
                    )
                    sent = True
                except asyncio.CancelledError:
                    await self.remove(connection.websocket)
                    raise
                except Exception as error:
                    # Transport exceptions can contain frame data; never log
                    # their messages or payloads. No other subscriber is tried
                    # in this publish after an ambiguous network failure.
                    logger.warning("OTP WebSocket send failed (%s)", type(error).__name__)
                    await self.remove(connection.websocket)
                finally:
                    settled = await asyncio.shield(asyncio.to_thread(
                        store.finish_otp_delivery, otp_id=otp_id,
                        delivery_token=delivery_token, delivered=sent,
                    ))
                return sent and settled
        return False


otp_broker = OtpWebSocketBroker()
