"""Add voice ASR settings and per-device voice auto-answer policies.

Revision ID: 20261223_0012
Revises: 20261117_0011
"""

from collections.abc import Sequence

import sqlalchemy as sa
from alembic import op

revision: str = "20261223_0012"
down_revision: str | None = "20261117_0011"
branch_labels: str | Sequence[str] | None = None
depends_on: str | Sequence[str] | None = None


def upgrade() -> None:
    op.create_table(
        "voice_asr_settings",
        sa.Column("id", sa.String(length=32), primary_key=True),
        sa.Column("enabled", sa.Boolean(), nullable=False, server_default=sa.true()),
        sa.Column("primary_engine", sa.String(length=16), nullable=False, server_default="local"),
        sa.Column("fallback_engine", sa.String(length=16), nullable=False, server_default="none"),
        sa.Column(
            "local_model_dir",
            sa.String(length=512),
            nullable=False,
            server_default="/data/voice-models/sensevoice-small-int8",
        ),
        sa.Column("cloud_api_url", sa.String(length=512), nullable=True),
        sa.Column(
            "cloud_model",
            sa.String(length=160),
            nullable=False,
            server_default="FunAudioLLM/SenseVoiceSmall",
        ),
        sa.Column("cloud_api_key_nonce", sa.LargeBinary(), nullable=True),
        sa.Column("cloud_api_key_ciphertext", sa.LargeBinary(), nullable=True),
        sa.Column("cloud_api_key_version", sa.Integer(), nullable=True),
        sa.Column("language", sa.String(length=16), nullable=False, server_default="zh"),
        sa.Column(
            "fallback_on_low_confidence", sa.Boolean(), nullable=False, server_default=sa.true()
        ),
        sa.Column("updated_at", sa.DateTime(timezone=True), nullable=False),
    )

    op.create_table(
        "device_voice_policies",
        sa.Column(
            "device_id",
            sa.String(length=36),
            sa.ForeignKey("devices.id", ondelete="CASCADE"),
            primary_key=True,
        ),
        sa.Column("enabled", sa.Boolean(), nullable=False, server_default=sa.false()),
        sa.Column("mode", sa.String(length=16), nullable=False, server_default="window"),
        sa.Column("window_expires_at", sa.DateTime(timezone=True), nullable=True),
        sa.Column("answer_delay_seconds", sa.Integer(), nullable=False, server_default="2"),
        sa.Column("max_record_seconds", sa.Integer(), nullable=False, server_default="30"),
        sa.Column("auto_hangup", sa.Boolean(), nullable=False, server_default=sa.true()),
        sa.Column("caller_prefixes", sa.JSON(), nullable=False),
        sa.Column("allow_unknown_callers", sa.Boolean(), nullable=False, server_default=sa.true()),
        sa.Column("updated_at", sa.DateTime(timezone=True), nullable=False),
    )
    op.create_index(
        "ix_device_voice_policies_window_expires_at",
        "device_voice_policies",
        ["window_expires_at"],
    )


def downgrade() -> None:
    op.drop_index("ix_device_voice_policies_window_expires_at", table_name="device_voice_policies")
    op.drop_table("device_voice_policies")
    op.drop_table("voice_asr_settings")
