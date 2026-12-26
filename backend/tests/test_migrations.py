from datetime import datetime, timedelta, timezone
from pathlib import Path
from uuid import uuid4

import pytest
from alembic import command
from alembic.config import Config
from sqlalchemy import MetaData, Table, create_engine, inspect, select, update

EXPECTED_TABLES = {
    "alembic_version",
    "api_clients",
    "audit_events",
    "device_nonces",
    "device_sim_profiles",
    "devices",
    "messages",
    "otps",
}


def test_upgrade_head_creates_expected_schema(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    backend_root = Path(__file__).resolve().parents[1]
    database_url = f"sqlite+pysqlite:///{(tmp_path / 'migration-test.db').as_posix()}"
    monkeypatch.delenv("DATABASE_URL", raising=False)
    config = Config(str(backend_root / "alembic.ini"))
    config.set_main_option("sqlalchemy.url", database_url)
    command.upgrade(config, "head")

    engine = create_engine(database_url)
    inspector = inspect(engine)
    assert EXPECTED_TABLES <= set(inspector.get_table_names())
    device_columns = {column["name"]: column for column in inspector.get_columns("devices")}
    assert {
        "client_instance_id",
        "client_version",
        "client_mode",
        "last_source_fingerprint",
        "runtime_updated_at",
        "credential_reuse_warning",
        "duplicate_collection_warning",
    } <= set(device_columns)
    assert device_columns["client_instance_id"]["nullable"] is True
    assert device_columns["runtime_updated_at"]["nullable"] is True
    columns = {column["name"]: column for column in inspector.get_columns("device_sim_profiles")}
    assert set(columns) == {
        "device_id",
        "slot_index",
        "subscription_id",
        "phone_number_nonce",
        "phone_number_ciphertext",
        "phone_number_key_version",
        "phone_lookup_hash",
        "carrier_name",
        "source",
        "updated_at",
    }
    assert columns["subscription_id"]["nullable"] is True
    assert "phone_number" not in columns
    assert columns["phone_number_nonce"]["nullable"] is True
    assert columns["phone_number_ciphertext"]["nullable"] is True
    assert columns["phone_number_key_version"]["nullable"] is True
    assert columns["carrier_name"]["nullable"] is True
    assert inspector.get_pk_constraint("device_sim_profiles")["constrained_columns"] == [
        "device_id",
        "slot_index",
    ]
    assert inspector.get_unique_constraints("device_sim_profiles") == []
    sim_indexes = {index["name"] for index in inspector.get_indexes("device_sim_profiles")}
    assert "ix_device_sim_profiles_phone_lookup_hash" in sim_indexes
    message_columns = {column["name"]: column for column in inspector.get_columns("messages")}
    assert {
        "receiving_phone_lookup_hash",
        "receiving_phone_nonce",
        "receiving_phone_ciphertext",
        "receiving_phone_key_version",
        "receiving_identity_status",
        "read_at",
    } <= set(message_columns)
    message_indexes = {index["name"] for index in inspector.get_indexes("messages")}
    assert "ix_messages_receiving_phone_lookup_hash" in message_indexes
    assert "ix_messages_receiving_identity_status" in message_indexes
    api_client_columns = {column["name"]: column for column in inspector.get_columns("api_clients")}
    assert {
        "token_nonce",
        "token_ciphertext",
        "token_key_version",
    } <= set(api_client_columns)
    assert api_client_columns["token_nonce"]["nullable"] is True
    assert api_client_columns["token_ciphertext"]["nullable"] is True
    assert api_client_columns["token_key_version"]["nullable"] is True
    assert "device_id" in api_client_columns
    assert api_client_columns["device_id"]["nullable"] is True
    api_client_indexes = {index["name"]: index for index in inspector.get_indexes("api_clients")}
    assert api_client_indexes["ix_api_clients_device_id"]["unique"] == 1
    otp_columns = {column["name"]: column for column in inspector.get_columns("otps")}
    assert otp_columns["delivery_token"]["nullable"] is True
    assert otp_columns["delivery_token"]["type"].length == 36
    engine.dispose()


def test_sim_profile_revision_downgrades_without_removing_initial_schema(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    backend_root = Path(__file__).resolve().parents[1]
    database_url = f"sqlite+pysqlite:///{(tmp_path / 'migration-downgrade.db').as_posix()}"
    monkeypatch.delenv("DATABASE_URL", raising=False)
    config = Config(str(backend_root / "alembic.ini"))
    config.set_main_option("sqlalchemy.url", database_url)
    command.upgrade(config, "head")

    command.downgrade(config, "20260816_0001")

    engine = create_engine(database_url)
    tables = set(inspect(engine).get_table_names())
    assert "device_sim_profiles" not in tables
    assert "devices" in tables
    engine.dispose()


def test_message_identity_revision_downgrades_to_sim_profile_schema(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    backend_root = Path(__file__).resolve().parents[1]
    database_url = f"sqlite+pysqlite:///{(tmp_path / 'message-identity-downgrade.db').as_posix()}"
    monkeypatch.delenv("DATABASE_URL", raising=False)
    config = Config(str(backend_root / "alembic.ini"))
    config.set_main_option("sqlalchemy.url", database_url)
    command.upgrade(config, "head")

    command.downgrade(config, "20260817_0002")

    engine = create_engine(database_url)
    columns = {column["name"] for column in inspect(engine).get_columns("messages")}
    assert "receiving_phone_lookup_hash" not in columns
    assert "read_at" not in columns
    assert "device_id" in columns
    engine.dispose()


def test_device_runtime_revision_downgrades_to_admin_credentials_schema(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    backend_root = Path(__file__).resolve().parents[1]
    database_url = f"sqlite+pysqlite:///{(tmp_path / 'runtime-downgrade.db').as_posix()}"
    monkeypatch.delenv("DATABASE_URL", raising=False)
    config = Config(str(backend_root / "alembic.ini"))
    config.set_main_option("sqlalchemy.url", database_url)
    command.upgrade(config, "head")

    command.downgrade(config, "20260824_0006")

    engine = create_engine(database_url)
    columns = {column["name"] for column in inspect(engine).get_columns("devices")}
    assert "client_instance_id" not in columns
    assert "credential_reuse_warning" not in columns
    assert "last_seen_at" in columns
    engine.dispose()


@pytest.mark.parametrize("initial_status", ["available", "claimed"])
def test_otp_delivery_upgrade_preserves_existing_records_and_safe_downgrade(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, initial_status: str,
) -> None:
    backend_root = Path(__file__).resolve().parents[1]
    database_url = f"sqlite+pysqlite:///{(tmp_path / 'otp-delivery-migration.db').as_posix()}"
    monkeypatch.delenv("DATABASE_URL", raising=False)
    config = Config(str(backend_root / "alembic.ini"))
    config.set_main_option("sqlalchemy.url", database_url)
    command.upgrade(config, "20260910_0010")
    engine = create_engine(database_url)
    try:
        metadata = MetaData()
        devices = Table("devices", metadata, autoload_with=engine)
        messages = Table("messages", metadata, autoload_with=engine)
        otps = Table("otps", metadata, autoload_with=engine)
        assert "delivery_token" not in otps.c
        device_id, message_id, otp_id = (str(uuid4()) for _ in range(3))
        now = datetime.now(timezone.utc)
        with engine.begin() as connection:
            connection.execute(devices.insert().values(
                id=device_id, name="Migration fixture", client_type="ios_webmessage",
                auth_kind="bearer", created_at=now, updated_at=now,
            ))
            connection.execute(messages.insert().values(
                id=message_id, device_id=device_id, client_message_id="migration-fixture",
                request_hash="0" * 64, received_at=now, created_at=now,
                sender_summary="Migration fixture", source="ios_webmessage",
            ))
            connection.execute(otps.insert().values(
                id=otp_id, message_id=message_id, status=initial_status,
                expires_at=now + timedelta(minutes=10), created_at=now,
                claimed_at=now if initial_status == "claimed" else None,
                code_nonce=b"migration-nonce", code_ciphertext=b"migration-ciphertext", code_key_version=1,
            ))
            before = dict(connection.execute(select(otps)).mappings().one())
        command.upgrade(config, "head")
        upgraded = Table("otps", MetaData(), autoload_with=engine)
        with engine.begin() as connection:
            after = dict(connection.execute(select(upgraded)).mappings().one())
            assert after.pop("delivery_token") is None
            assert after == before
            # Simulate an interrupted WS reservation before rolling back.
            connection.execute(update(upgraded).where(upgraded.c.id == otp_id).values(
                status="delivering", delivery_token=str(uuid4()), claimed_at=None,
            ))
        command.downgrade(config, "20260910_0010")
        rolled_back = Table("otps", MetaData(), autoload_with=engine)
        assert "delivery_token" not in rolled_back.c
        with engine.connect() as connection:
            record = connection.execute(select(rolled_back)).mappings().one()
            assert record["status"] == "expired"
            assert record["code_ciphertext"] == before["code_ciphertext"]
            assert record["expires_at"] == before["expires_at"]
    finally:
        engine.dispose()
