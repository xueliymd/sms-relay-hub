"""Reserve a specific OTP while delivering over WebSocket.

Revision ID: 20261117_0011
Revises: 20260910_0010
"""
from collections.abc import Sequence

import sqlalchemy as sa
from alembic import op

revision: str = "20261117_0011"
down_revision: str | None = "20260910_0010"
branch_labels: str | Sequence[str] | None = None
depends_on: str | Sequence[str] | None = None


def upgrade() -> None:
    op.add_column("otps", sa.Column("delivery_token", sa.String(length=36), nullable=True))


def downgrade() -> None:
    # An interrupted delivery may have reached the peer; never make it
    # available again during a schema rollback.
    op.execute("UPDATE otps SET status = 'expired' WHERE status = 'delivering'")
    op.drop_column("otps", "delivery_token")
