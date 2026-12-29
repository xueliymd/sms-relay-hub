import time
from datetime import datetime

from app.core.manager_login_ticket import ManagerLoginTicketStore, TICKET_TYPE
from app.api.relay import manager_login_limiter, manager_login_tickets


def setup_function() -> None:
    manager_login_tickets.clear()
    manager_login_limiter.clear()


def teardown_function() -> None:
    manager_login_tickets.clear()
    manager_login_limiter.clear()


def _login_token(client) -> str:
    resp = client.post("/api/v1/admin/login", json={"username": "admin", "password": "neutral-admin-password-for-tests-123456"})
    assert resp.status_code == 200, resp.text
    return resp.json()["token"]


def test_manager_login_qr_flow_end_to_end(client) -> None:
    session_token = _login_token(client)

    unauth = client.post("/api/v1/admin/manager-login-qr")
    assert unauth.status_code == 401

    qr = client.post("/api/v1/admin/manager-login-qr", headers={"X-Admin-Token": session_token})
    assert qr.status_code == 200, qr.text
    body = qr.json()
    assert body["ttl_seconds"] == 300
    assert body["url"]

    payload = __import__("json").loads(body["qr_text"])
    assert payload["v"] == 1
    assert payload["type"] == TICKET_TYPE
    assert payload["url"] == body["url"]
    assert "password" not in payload
    ticket = payload["ticket"]

    consumed = client.post("/api/v1/admin/manager-login/consume", json={"ticket": ticket})
    assert consumed.status_code == 200, consumed.text
    mobile = consumed.json()
    assert mobile["username"] == "admin"
    mobile_token = mobile["token"]
    assert mobile_token != session_token

    # Mobile session lasts ~30 days, not the default 8 hours.
    exp = datetime.fromisoformat(mobile["expires_at"]).timestamp()
    assert exp - time.time() > 29 * 24 * 3600

    # Token works for admin APIs.
    runtime = client.get("/api/v1/admin/runtime", headers={"X-Admin-Token": mobile_token})
    assert runtime.status_code == 200, runtime.text

    # Single-use: second redemption fails with 401.
    replay = client.post("/api/v1/admin/manager-login/consume", json={"ticket": ticket})
    assert replay.status_code == 401
    assert replay.json()["error"]["code"] == "manager_login_ticket_invalid"


def test_manager_login_qr_with_static_admin_token(client) -> None:
    qr = client.post(
        "/api/v1/admin/manager-login-qr",
        headers={"X-Admin-Token": "neutral-admin-token-for-tests-123456"},
    )
    assert qr.status_code == 200, qr.text
    payload = __import__("json").loads(qr.json()["qr_text"])
    consumed = client.post("/api/v1/admin/manager-login/consume", json={"ticket": payload["ticket"]})
    assert consumed.status_code == 200, consumed.text


def test_manager_login_ticket_store_expiry_and_capacity() -> None:
    fake_now = [1_000_000]
    s = ManagerLoginTicketStore(max_entries=2, clock=lambda: fake_now[0])
    t1, _ = s.create("a", "admin", 1, ttl_seconds=60)
    t2, _ = s.create("a", "admin", 1, ttl_seconds=60)
    assert s.consume(t1) == ("a", "admin", 1)
    assert s.consume(t2, now=1_000_061) is None  # expired

    a, _ = s.create("a", "admin", 1, ttl_seconds=60)
    b, _ = s.create("a", "admin", 1, ttl_seconds=60)
    c, _ = s.create("a", "admin", 1, ttl_seconds=60)  # evicts oldest (a) since max_entries=2
    assert s.consume(a) is None
    assert s.consume(b) == ("a", "admin", 1)
    assert s.consume(c) == ("a", "admin", 1)
    assert s.consume("short") is None
