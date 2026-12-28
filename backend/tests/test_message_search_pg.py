from __future__ import annotations

import base64
import hashlib
import hmac
import json
import time
from datetime import datetime, timezone
import pytest
from uuid import UUID, uuid4

from fastapi.testclient import TestClient
from sqlalchemy import event, select

from app.db.models import MessageModel, OtpModel
from app.services.store import store

ADMIN_HEADERS = {"X-Admin-Token": "neutral-admin-token-for-tests-123456"}


def _create_device(client: TestClient) -> dict:
    response = client.post(
        "/api/v1/admin/devices",
        json={"name": "search-test", "client_type": "android_app", "auth_kind": "hmac"},
        headers=ADMIN_HEADERS,
    )
    assert response.status_code == 201, response.text
    return response.json()


def _ingest(client: TestClient, device: dict, client_id: str, body: str, sender: str = "10690001") -> str:
    payload = {
        "schema_version": 1,
        "client_message_id": client_id,
        "received_at": datetime.now(timezone.utc).isoformat(),
        "sender": sender,
        "body": body,
        "source": "android_app",
        "sim_slot": 0,
        "metadata": {"subscription_id": 1},
    }
    raw = json.dumps(payload, separators=(",", ":"), ensure_ascii=False).encode("utf-8")
    device_id = device["device"]["id"]
    secret_b64 = device["credential"]["secret"]
    secret = base64.urlsafe_b64decode(secret_b64 + "=" * (-len(secret_b64) % 4))
    timestamp = str(int(time.time()))
    nonce = str(uuid4())
    digest = hashlib.sha256(raw).hexdigest()
    signature = (
        base64.urlsafe_b64encode(
            hmac.new(secret, f"{timestamp}\n{nonce}\n{digest}".encode(), hashlib.sha256).digest()
        )
        .decode()
        .rstrip("=")
    )
    headers = {
        "Content-Type": "application/json",
        "X-Device-Id": device_id,
        "X-Timestamp": timestamp,
        "X-Nonce": nonce,
        "X-Signature": signature,
        "X-Idempotency-Key": client_id,
    }
    resp = client.post("/api/v1/ingest/messages", content=raw, headers=headers)
    assert resp.status_code == 201, resp.text
    return resp.json()["message_id"]


def test_keyword_search_binds_varchar_strings_not_uuid_objects(client: TestClient) -> None:
    """Regression: keyword search passed UUID objects to OtpModel.message_id (VARCHAR(36)).

    On PostgreSQL that compiled to `otps.message_id IN (%s::UUID)` which fails with
    SQLSTATE 42883 (operator does not exist: character varying = uuid) -> HTTP 500
    whenever a search actually matched at least one message.
    """
    raw_params: list[tuple] = []

    def capture_raw(conn, cursor, statement, parameters, context, executemany) -> None:  # type: ignore[no-untyped-def]
        raw_params.append(tuple(parameters) if parameters is not None else ())

    device = _create_device(client)
    _ingest(client, device, "m1", "驿站验证码482731，请凭码取件", sender="10690001")
    _ingest(client, device, "m2", "取件码 123 已生效", sender="10690002")
    _ingest(client, device, "m3", "普通广告信息", sender="10690003")

    engine = store.session_factory.kw["bind"]
    event.listen(engine, "before_cursor_execute", capture_raw)
    try:
        r_yz = client.get(
            "/api/v1/admin/messages", params={"keyword": "驿站", "limit": 500}, headers=ADMIN_HEADERS
        )
        r_123 = client.get(
            "/api/v1/admin/messages", params={"keyword": "123", "limit": 500}, headers=ADMIN_HEADERS
        )
        r_none = client.get(
            "/api/v1/admin/messages", params={"keyword": "不存在词xyz", "limit": 500}, headers=ADMIN_HEADERS
        )
        r_sender = client.get(
            "/api/v1/admin/messages",
            params={"sender": "10690001", "limit": 500},
            headers=ADMIN_HEADERS,
        )
    finally:
        event.remove(engine, "before_cursor_execute", capture_raw)

    assert r_yz.status_code == 200, r_yz.text
    assert len(r_yz.json()) == 1
    assert r_yz.json()[0]["body"] == "驿站验证码482731，请凭码取件"
    assert r_yz.json()[0]["otp_status"] in ("available", "delivering", "claimed", "expired")

    assert r_123.status_code == 200, r_123.text
    assert len(r_123.json()) == 1

    assert r_none.status_code == 200 and r_none.json() == []

    assert r_sender.status_code == 200 and len(r_sender.json()) == 1

    # Every SQL query executed during search must bind plain strings, never UUID objects.
    uuid_leaks = [params for params in raw_params if any(isinstance(p, UUID) for p in params)]
    assert not uuid_leaks, f"UUID objects leaked into SQL params: {uuid_leaks}"


def test_keyword_search_survives_corrupted_historical_ciphertext(client: TestClient) -> None:
    device = _create_device(client)
    _ingest(client, device, "bad-old", "历史验证码882211", sender="10690009")
    _ingest(client, device, "good-new", "驿站取件验证码123456", sender="10690001")

    with store.session_factory.begin() as s:
        model = s.scalar(select(MessageModel).where(MessageModel.client_message_id == "bad-old"))
        assert model is not None
        assert model.body_ciphertext is not None
        corrupted = bytearray(model.body_ciphertext)
        corrupted[-1] ^= 0xFF
        model.body_ciphertext = bytes(corrupted)
        if model.metadata_ciphertext:
            meta_bad = bytearray(model.metadata_ciphertext)
            meta_bad[0] ^= 0xFF
            model.metadata_ciphertext = bytes(meta_bad)

    r_keyword = client.get(
        "/api/v1/admin/messages", params={"keyword": "驿站", "limit": 500}, headers=ADMIN_HEADERS
    )
    assert r_keyword.status_code == 200, r_keyword.text
    assert [m["body"] for m in r_keyword.json()] == ["驿站取件验证码123456"]

    r_miss = client.get(
        "/api/v1/admin/messages", params={"keyword": "完全不存在的词999", "limit": 500}, headers=ADMIN_HEADERS
    )
    assert r_miss.status_code == 200, r_miss.text

    r_list = client.get("/api/v1/admin/messages", params={"limit": 500}, headers=ADMIN_HEADERS)
    assert r_list.status_code == 200, r_list.text
    bodies = [m["body"] for m in r_list.json()]
    assert "驿站取件验证码123456" in bodies
    bad_item = next(m for m in r_list.json() if m["client_message_id"] == "bad-old")
    assert bad_item["body"] == ""

    with store.session_factory.begin() as s:
        otp = s.scalar(
            select(OtpModel)
            .join(MessageModel, MessageModel.id == OtpModel.message_id)
            .where(MessageModel.client_message_id == "good-new")
        )
        assert otp is not None and otp.code_ciphertext
        bad_code = bytearray(otp.code_ciphertext)
        bad_code[0] ^= 0xFF
        otp.code_ciphertext = bytes(bad_code)

    r_otp_bad = client.get("/api/v1/admin/messages", params={"limit": 500}, headers=ADMIN_HEADERS)
    assert r_otp_bad.status_code == 200, r_otp_bad.text
    good_item = next(m for m in r_otp_bad.json() if m["client_message_id"] == "good-new")
    assert good_item["otp_code"] is None


def test_invalid_phone_filter_returns_clear_chinese_reason(client: TestClient) -> None:
    r = client.get("/api/v1/admin/messages", params={"phone_number": "驿站"}, headers=ADMIN_HEADERS)
    assert r.status_code == 422
    err = r.json()["error"]
    assert err["code"] == "invalid_filter"
    assert "正文关键词" in err["message"]
    assert "数字" in err["message"]



def test_postgres_compiled_sql_uses_varchar_for_search_otp_lookup(client: TestClient, monkeypatch) -> None:
    """Compile the exact OTP-status query built inside store.list_messages using the
    real PostgreSQL dialect, proving binds are VARCHAR and never `::UUID`.
    """
    from sqlalchemy.dialects import postgresql
    from sqlalchemy.sql.expression import TextClause

    device = _create_device(client)
    _ingest(client, device, "pg-sql-1", "驿站包裹验证码482731", sender="10690001")

    from sqlalchemy.orm import Session
    real_execute = Session.execute
    pg_sqls: list[str] = []

    def spy_execute(self, statement, *args, **kwargs):  # type: ignore[no-untyped-def]
        try:
            compiled = statement.compile(
                dialect=postgresql.dialect(), compile_kwargs={"render_postcompile": True}
            )
            sql_str = str(compiled)
            pg_sqls.append(sql_str)
            assert "::UUID" not in sql_str, f"PostgreSQL query casts bind to UUID -> 500 on VARCHAR column: {sql_str}"
        except AttributeError:
            pass
        return real_execute(self, statement, *args, **kwargs)

    monkeypatch.setattr(Session, "execute", spy_execute)
    resp = client.get(
        "/api/v1/admin/messages", params={"keyword": "驿站", "limit": 500}, headers=ADMIN_HEADERS
    )
    assert resp.status_code == 200, resp.text
    assert any("otps.message_id IN" in s for s in pg_sqls), pg_sqls
