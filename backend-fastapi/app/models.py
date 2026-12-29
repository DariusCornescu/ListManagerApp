# app/models.py
from sqlalchemy import BigInteger, Column, Float, Integer, String, Boolean, ForeignKey, DateTime, Text, func, UniqueConstraint, CheckConstraint, Index, Numeric
from sqlalchemy.orm import relationship
from .database import Base

class User(Base):
    __tablename__ = "users"
    
    id = Column(Integer, primary_key=True, index=True)
    username = Column(String(50), unique=True, nullable=False, index=True)
    email = Column(String(100), unique=True, nullable=False, index=True)
    hashed_password = Column(String(200), nullable=False)
    role = Column(String(20), default="USER")   # Possible roles: USER, ADMIN
    is_active = Column(Boolean, default=True)
    created_at = Column(DateTime, default=func.now())
    # Bumped to revoke every access token already issued to this user.
    token_version = Column(Integer, nullable=False, default=0, server_default="0")
    full_name = Column(String(100), nullable=True)
    company = Column(String(100), nullable=True)
    address = Column(String(255), nullable=True)


class RefreshToken(Base):
    """One rotating refresh token. Tokens from one login share a family_id."""

    __tablename__ = "refresh_tokens"

    id = Column(Integer, primary_key=True, index=True)
    user_id = Column(
        Integer, ForeignKey("users.id", ondelete="CASCADE"), nullable=False, index=True
    )
    token_hash = Column(String(64), nullable=False, unique=True, index=True)
    family_id = Column(String(36), nullable=False, index=True)
    created_at = Column(DateTime, default=func.now())
    expires_at = Column(DateTime, nullable=False)
    used_at = Column(DateTime, nullable=True)
    revoked_at = Column(DateTime, nullable=True)


class UserIdentity(Base):
    """An account at a sign-in provider that opens one of our accounts."""

    __tablename__ = "user_identities"

    id = Column(Integer, primary_key=True, index=True)
    user_id = Column(Integer, ForeignKey("users.id", ondelete="CASCADE"), nullable=False)
    provider = Column(String(20), nullable=False)
    # The provider's permanent id for the account; its email can change.
    subject = Column(String(255), nullable=False)
    # Only shown to the user, so they know which account they connected.
    email = Column(String(255), nullable=True)
    created_at = Column(DateTime, nullable=False, default=func.now(), server_default=func.now())

    __table_args__ = (
        UniqueConstraint("provider", "subject", name="uq_user_identities_provider_subject"),
        UniqueConstraint("user_id", "provider", name="uq_user_identities_user_id_provider"),
    )


class AuthEvent(Base):
    """One sign-in, sign-out or account action, kept for the admin activity view.

    Holds no IP address, no typed username and no token. Rows older than
    AUTH_EVENT_RETENTION_DAYS are deleted (see app/auth_events.py).
    """

    __tablename__ = "auth_events"

    id = Column(Integer, primary_key=True, index=True)
    # Empty for an unknown username, and once the account is deleted.
    user_id = Column(Integer, ForeignKey("users.id", ondelete="SET NULL"), nullable=True)
    # The admin who acted, for admin_* events only.
    actor_user_id = Column(Integer, ForeignKey("users.id", ondelete="SET NULL"), nullable=True)
    event_type = Column(String(30), nullable=False)
    reason = Column(String(30), nullable=True)
    client = Column(String(10), nullable=False, default="other", server_default="other")
    created_at = Column(DateTime, nullable=False, default=func.now(), server_default=func.now(), index=True)

    __table_args__ = (
        Index("ix_auth_events_user_id_created_at", "user_id", "created_at"),
    )


class Distributor(Base):
    __tablename__ = "distributors"
    
    id = Column(Integer, primary_key=True, index=True)
    distributor_name = Column(String(100), unique=True, nullable=False, index=True)
    created_at = Column(DateTime, default=func.now())
    
    products = relationship("Product", back_populates="distributor")

class Product(Base):
    __tablename__ = "products"
    
    id = Column(Integer, primary_key=True, index=True)
    name = Column(String(200), nullable=False, index=True)
    distributor_id = Column(Integer, ForeignKey("distributors.id"), nullable=False)
    aliases = Column(String, nullable=True)
    price = Column(Numeric(10, 2), nullable=True)
    created_at = Column(DateTime, default=func.now())
    distributor = relationship("Distributor", back_populates="products")

class AliasSuggestion(Base):
    """A spoken phrase that someone matched to a product by hand.

    It becomes an alias only once an admin approves it, because anyone may register.
    """

    __tablename__ = "alias_suggestions"

    id = Column(Integer, primary_key=True, index=True)
    # A suggestion means nothing without its product, so it goes with it.
    product_id = Column(Integer, ForeignKey("products.id", ondelete="CASCADE"), nullable=False)
    phrase = Column(String(80), nullable=False)
    # The phrase without diacritics, as the phone's ranker compares it.
    phrase_key = Column(String(80), nullable=False)
    status = Column(String(10), nullable=False, default="pending", index=True)  # pending | approved | rejected
    user_count = Column(Integer, nullable=False, default=0)
    first_suggested_at = Column(DateTime, nullable=False, default=func.now())
    last_suggested_at = Column(DateTime, nullable=False, default=func.now())

    __table_args__ = (
        UniqueConstraint("product_id", "phrase_key", name="uq_alias_suggestions_product_id_phrase_key"),
    )


class AliasSuggestionUser(Base):
    """Who suggested what, so that one person counts once."""

    __tablename__ = "alias_suggestion_users"

    # CASCADE on both: deleting an account or a suggestion must never be blocked by a vote.
    suggestion_id = Column(
        Integer, ForeignKey("alias_suggestions.id", ondelete="CASCADE"), primary_key=True
    )
    user_id = Column(
        Integer, ForeignKey("users.id", ondelete="CASCADE"), primary_key=True, index=True
    )


class Team(Base):
    __tablename__ = "teams"

    id = Column(Integer, primary_key=True, index=True)
    name = Column(String(100), nullable=False)
    created_at = Column(DateTime, default=func.now())
    created_by = Column(Integer, ForeignKey("users.id"), nullable=True)

    members = relationship(
        "TeamMember",
        back_populates="team",
        cascade="all, delete-orphan",
    )
    sessions = relationship("GlobalSession", back_populates="team")


class TeamMember(Base):
    __tablename__ = "team_members"

    id = Column(Integer, primary_key=True, index=True)
    team_id = Column(Integer, ForeignKey("teams.id"), nullable=False, index=True)
    user_id = Column(Integer, ForeignKey("users.id"), nullable=False, index=True)
    role = Column(String(20), nullable=False, default="member")  # admin | member (TEAM-scoped)
    created_at = Column(DateTime, default=func.now())

    __table_args__ = (UniqueConstraint("team_id", "user_id"),)

    team = relationship("Team", back_populates="members")
    user = relationship("User")


class TeamInvite(Base):
    __tablename__ = "team_invites"

    id = Column(Integer, primary_key=True, index=True)
    team_id = Column(Integer, ForeignKey("teams.id"), nullable=False)
    code = Column(String(32), unique=True, nullable=False, index=True)
    role = Column(String(20), default="member")
    created_by = Column(Integer, ForeignKey("users.id"))
    expires_at = Column(DateTime, nullable=False)
    accepted_at = Column(DateTime, nullable=True)
    created_at = Column(DateTime, default=func.now())


class GlobalSession(Base):
    __tablename__ = "global_sessions"

    id = Column(Integer, primary_key=True, index=True)
    name = Column(String(100), nullable=False)
    is_active = Column(Boolean, default=True, index=True)
    created_at = Column(DateTime, default=func.now())
    completed_at = Column(DateTime, nullable=True)
    version = Column(Integer, default=0)
    # The next per-session operation-log sequence. Mutations reserve a value
    # with one atomic UPDATE, which also serializes writers for this session on
    # PostgreSQL.
    next_op_seq = Column(Integer, nullable=False, default=1, server_default="1")
    # Stable client identity for idempotent offline-session promotion.
    client_uuid = Column(String(36), nullable=True, unique=True, index=True)

    # Exactly one of these is set: owner_user_id => personal, team_id => team session.
    # The exactly-one rule is enforced at app level in Wave 2 (no DB CHECK here).
    owner_user_id = Column(Integer, ForeignKey("users.id"), nullable=True, index=True)
    team_id = Column(Integer, ForeignKey("teams.id"), nullable=True, index=True)

    __table_args__ = (
        CheckConstraint(
            "(owner_user_id IS NULL) != (team_id IS NULL)",
            name="ck_session_one_owner",
        ),
    )

    items = relationship("GlobalSessionItem", back_populates="session")
    owner = relationship("User")
    team = relationship("Team", back_populates="sessions")

class GlobalSessionItem(Base):
    __tablename__ = "global_session_items"
    
    id = Column(Integer, primary_key=True, index=True)
    session_id = Column(Integer, ForeignKey("global_sessions.id"), nullable=False)
    product_id = Column(Integer, ForeignKey("products.id"), nullable=False)
    quantity = Column(Integer, default = 1, nullable=False)
    created_at = Column(DateTime, default=func.now())
    updated_at = Column(DateTime, default=func.now(), onupdate=func.now())
    version = Column(Integer, default=0)
    # Wave 0 (additive, nullable): server-populated client-stable UUID (set in Wave 2).
    item_uuid = Column(String(36), nullable=True)

    session = relationship("GlobalSession", back_populates="items")
    product = relationship("Product")


class AppliedOp(Base):
    """Idempotency ledger: a repeat idempotency key returns the stored result
    instead of re-applying the operation (fixes FM3)."""
    __tablename__ = "applied_ops"

    # Composite PK (key, session_id): an idempotency key is unique PER SESSION,
    # not globally. Prevents a key reused across sessions from returning another
    # session's stored result (cross-tenant disclosure).
    key = Column(String(64), primary_key=True)  # the idempotency key
    session_id = Column(
        Integer, ForeignKey("global_sessions.id"), primary_key=True, nullable=False
    )
    item_id = Column(Integer, nullable=True)
    result_json = Column(Text, nullable=True)  # JSON string of the produced response
    created_at = Column(DateTime, default=func.now())


class SessionOp(Base):
    """Append-only op-log with a per-session monotonic seq (assigned by app code).
    Deletes are recorded as RemoveItem ops (tombstones)."""
    __tablename__ = "session_ops"

    id = Column(Integer, primary_key=True, index=True)
    session_id = Column(Integer, ForeignKey("global_sessions.id"), nullable=False, index=True)
    seq = Column(Integer, nullable=False)  # per-session monotonic, assigned by app code
    op_type = Column(String(20), nullable=False)  # AddItem | ChangeQty | RemoveItem | ClearSession
    item_uuid = Column(String(36), nullable=True)
    product_id = Column(Integer, nullable=True)
    qty_delta = Column(Integer, nullable=True)
    # No longer globally unique: record_op writes None today, and a future
    # per-session use must not be blocked by a global unique constraint.
    idempotency_key = Column(String(64), nullable=True)
    actor_user_id = Column(Integer, nullable=True)
    created_at = Column(DateTime, default=func.now())

    __table_args__ = (
        UniqueConstraint(
            "session_id",
            "seq",
            name="uq_session_ops_session_id_seq",
        ),
    )

class CrashReport(Base):
    """Self-hosted crash telemetry: the Android app uploads uncaught-exception
    reports on its next launch; admins read them in the /admin page."""
    __tablename__ = "crash_reports"

    id = Column(Integer, primary_key=True, index=True)
    event_id = Column(String(100), nullable=True, unique=True, index=True)
    app_version = Column(String(50), nullable=True)
    android_version = Column(String(50), nullable=True)
    device = Column(String(100), nullable=True)
    username = Column(String(50), nullable=True)
    stacktrace = Column(Text, nullable=False)
    signature = Column(String(64), nullable=True, index=True)
    # Indexed for the retention purge and the per-day admin charts.
    created_at = Column(DateTime, default=func.now(), index=True)


class MatchMetricBatch(Base):
    """Voice-matching quality counters sent by one phone for one stretch of use.

    Counts only: no transcript, product name or user is stored. Rows older than
    MATCH_METRICS_RETENTION_DAYS are deleted (see app/match_metrics_retention.py).
    """

    __tablename__ = "match_metric_batches"

    id = Column(Integer, primary_key=True, index=True)
    # Chosen by the phone, so a retried upload is counted once.
    batch_id = Column(String(36), nullable=False, unique=True, index=True)
    app_version = Column(String(50), nullable=True)
    auto_add = Column(Integer, nullable=False, default=0)
    auto_add_undo = Column(Integer, nullable=False, default=0)
    review_shown = Column(Integer, nullable=False, default=0)
    review_selected_first = Column(Integer, nullable=False, default=0)
    review_selected_second = Column(Integer, nullable=False, default=0)
    review_selected_third = Column(Integer, nullable=False, default=0)
    review_selected_other = Column(Integer, nullable=False, default=0)
    review_dismissed = Column(Integer, nullable=False, default=0)
    unknown_count = Column(Integer, nullable=False, default=0)
    created_at = Column(DateTime, nullable=False, default=func.now(), index=True)


class Inventory(Base):
    """The one shared stock-taking list of a person or a team (EX-44)."""

    __tablename__ = "inventories"

    id = Column(Integer, primary_key=True, index=True)
    # Exactly one is set. NULLs do not collide, so each owner still has at most one.
    owner_user_id = Column(Integer, ForeignKey("users.id", ondelete="CASCADE"), nullable=True, unique=True)
    team_id = Column(Integer, ForeignKey("teams.id", ondelete="CASCADE"), nullable=True, unique=True)
    created_at = Column(DateTime, default=func.now())

    __table_args__ = (
        CheckConstraint(
            "(owner_user_id IS NULL) != (team_id IS NULL)",
            name="ck_inventory_one_owner",
        ),
    )


class InventoryItem(Base):
    __tablename__ = "inventory_items"

    id = Column(Integer, primary_key=True, index=True)
    inventory_id = Column(Integer, ForeignKey("inventories.id", ondelete="CASCADE"), nullable=False, index=True)
    # Chosen by the phone before sending, so a retried add finds the row it created.
    item_uuid = Column(String(36), nullable=False)
    name = Column(String(200), nullable=False)
    product_id = Column(Integer, ForeignKey("products.id", ondelete="SET NULL"), nullable=True)
    quantity = Column(Float(precision=53), nullable=True)
    price_bani = Column(BigInteger, nullable=True)
    version = Column(Integer, nullable=False, default=1, server_default="1")
    created_at = Column(DateTime, default=func.now())
    updated_at = Column(DateTime, default=func.now())
    # Kept as a tombstone, so a retried add cannot bring a removed row back.
    deleted_at = Column(DateTime, nullable=True)

    __table_args__ = (
        UniqueConstraint("inventory_id", "item_uuid", name="uq_inventory_item_uuid"),
    )

    @property
    def deleted(self) -> bool:
        return self.deleted_at is not None


class InventoryAppliedOp(Base):
    """Idempotency ledger for inventory writes that have no natural identity."""

    __tablename__ = "inventory_applied_ops"

    key = Column(String(64), primary_key=True)
    inventory_id = Column(Integer, ForeignKey("inventories.id", ondelete="CASCADE"), primary_key=True)
    result_json = Column(Text, nullable=False)
    created_at = Column(DateTime, default=func.now())
