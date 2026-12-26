"""Add indexed phone lookup hash for SIM profiles and OTP status/expiry composite index.

Revision ID: 20261227_0013
Revises: 20261223_0012
"""

from collections.abc import Sequence

import sqlalchemy as sa
from alembic import op

revision: str = "20261227_0013"
down_revision: str | None = "20261223_0012"
branch_labels: str | Sequence[str] | None = None
depends_on: str | Sequence[str] | None = None


def upgrade() -> None:
    bind = op.get_bind()
    inspector = sa.inspect(bind)
    existing_columns = {c["name"] for c in inspector.get_columns("device_sim_profiles")}
    if "phone_lookup_hash" not in existing_columns:
        op.add_column("device_sim_profiles", sa.Column("phone_lookup_hash", sa.String(length=64), nullable=True))

    # Backfill existing encrypted phone numbers into deterministic HMAC lookup hashes.
    from app.core.config import settings
    from app.core.crypto import EncryptedValue, FieldCrypto
    from app.services.store import normalize_phone_number

    crypto = FieldCrypto(settings.data_encryption_key)
    conn = op.get_bind()
    rows = conn.execute(
        sa.text(
            "SELECT device_id, slot_index, phone_number_nonce, phone_number_ciphertext, phone_number_key_version "
            "FROM device_sim_profiles WHERE phone_number_nonce IS NOT NULL AND phone_number_ciphertext IS NOT NULL "
            "AND phone_lookup_hash IS NULL"
        )
    ).fetchall()
    for device_id, slot_index, nonce, ciphertext, key_version in rows:
        try:
            plain = crypto.decrypt_text(
                EncryptedValue(nonce, ciphertext, key_version or 1),
                f"device-sim-profile:{device_id}:{slot_index}:phone:v1",
            )
            normalized = normalize_phone_number(plain)
        except Exception:
            continue
        digest = crypto.lookup_digest(normalized, "receiving-phone:v1")
        conn.execute(
            sa.text(
                "UPDATE device_sim_profiles SET phone_lookup_hash = :h "
                "WHERE device_id = :d AND slot_index = :s"
            ),
            {"h": digest, "d": device_id, "s": slot_index},
        )

    existing_indexes = {idx["name"] for idx in sa.inspect(conn).get_indexes("device_sim_profiles")}
    if "ix_device_sim_profiles_phone_lookup_hash" not in existing_indexes:
        op.create_index("ix_device_sim_profiles_phone_lookup_hash", "device_sim_profiles", ["phone_lookup_hash"])

    otp_indexes = {idx["name"] for idx in sa.inspect(conn).get_indexes("otps")}
    if "ix_otps_status_expires_created" not in otp_indexes:
        op.create_index("ix_otps_status_expires_created", "otps", ["status", "expires_at", "created_at"])
    if "ix_otps_created_at" not in otp_indexes:
        op.create_index("ix_otps_created_at", "otps", ["created_at"])

    message_indexes = {idx["name"] for idx in sa.inspect(conn).get_indexes("messages")}
    if "ix_messages_phone_created" not in message_indexes:
        op.create_index("ix_messages_phone_created", "messages", ["receiving_phone_lookup_hash", "created_at"])
    if "ix_messages_device_created" not in message_indexes:
        op.create_index("ix_messages_device_created", "messages", ["device_id", "created_at"])


def downgrade() -> None:
    bind = op.get_bind()
    message_indexes = {idx["name"] for idx in sa.inspect(bind).get_indexes("messages")}
    for name in ("ix_messages_device_created", "ix_messages_phone_created"):
        if name in message_indexes:
            op.drop_index(name, table_name="messages")
    otp_indexes = {idx["name"] for idx in sa.inspect(bind).get_indexes("otps")}
    for name in ("ix_otps_created_at", "ix_otps_status_expires_created"):
        if name in otp_indexes:
            op.drop_index(name, table_name="otps")
    sim_indexes = {idx["name"] for idx in sa.inspect(bind).get_indexes("device_sim_profiles")}
    if "ix_device_sim_profiles_phone_lookup_hash" in sim_indexes:
        op.drop_index("ix_device_sim_profiles_phone_lookup_hash", table_name="device_sim_profiles")
    cols = {c["name"] for c in sa.inspect(bind).get_columns("device_sim_profiles")}
    if "phone_lookup_hash" in cols:
        op.drop_column("device_sim_profiles", "phone_lookup_hash")
