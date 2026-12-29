"""One-time, short-lived tickets for scanning a manager login QR code.

Tickets live in process memory only (no database migration needed). Only SHA-256
digests are stored, each ticket is redeemed at most once, and consumed tickets are
exchanged for a normal signed admin session validated against ``session_version``.
"""

import hashlib
import secrets
import threading
import time

TICKET_TYPE = "sms-relay-manager-login"
DEFAULT_TTL_SECONDS = 300


class ManagerLoginTicketStore:
    def __init__(self, *, max_entries: int = 64, clock=time.time) -> None:
        self.max_entries = max_entries
        self._clock = clock
        self._lock = threading.Lock()
        self._entries: dict[str, tuple[str, str, int, int]] = {}

    def clear(self) -> None:
        with self._lock:
            self._entries.clear()

    def create(
        self,
        account_id: str,
        username: str,
        session_version: int,
        *,
        ttl_seconds: int = DEFAULT_TTL_SECONDS,
        now: int | None = None,
    ) -> tuple[str, int]:
        if ttl_seconds < 60 or ttl_seconds > 900:
            raise ValueError("ticket TTL must be between 60 and 900 seconds")
        current = int(self._clock()) if now is None else now
        raw_ticket = secrets.token_urlsafe(32)
        digest = hashlib.sha256(raw_ticket.encode()).hexdigest()
        expires_at = current + ttl_seconds
        with self._lock:
            self._prune_locked(current)
            while len(self._entries) >= self.max_entries:
                oldest = min(self._entries, key=lambda k: self._entries[k][3])
                self._entries.pop(oldest, None)
            self._entries[digest] = (account_id, username, session_version, expires_at)
        return raw_ticket, expires_at

    def consume(self, raw_ticket: str, *, now: int | None = None) -> tuple[str, str, int] | None:
        current = int(self._clock()) if now is None else now
        if not isinstance(raw_ticket, str) or not (32 <= len(raw_ticket) <= 256):
            return None
        digest = hashlib.sha256(raw_ticket.encode()).hexdigest()
        with self._lock:
            self._prune_locked(current)
            entry = self._entries.pop(digest, None)
        if entry is None or entry[3] <= current:
            return None
        return entry[0], entry[1], entry[2]

    def _prune_locked(self, current: int) -> None:
        expired = [k for k, v in self._entries.items() if v[3] <= current]
        for k in expired:
            self._entries.pop(k, None)
