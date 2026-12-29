"""Admin routes against real PostgreSQL.

SQLite in the main suite does not enforce foreign keys and buckets dates as text,
so only this file can prove the delete answers and the reports on production's engine.
Set POSTGRES_TEST_URL to an isolated database whose name ends in ``_test``. The
fixture recreates that database's public schema, so production URLs are rejected.
"""

import os
from pathlib import Path

import pytest
from alembic import command
from alembic.config import Config
from fastapi.testclient import TestClient
from sqlalchemy import create_engine, text
from sqlalchemy.engine import make_url
from sqlalchemy.orm import sessionmaker

from app import models
from app.auth import create_user_access_token, get_password_hash
from app.database import get_db
from app.main import app


POSTGRES_TEST_URL = os.environ.get("POSTGRES_TEST_URL")
pytestmark = pytest.mark.skipif(
    not POSTGRES_TEST_URL,
    reason="POSTGRES_TEST_URL is required for the real PostgreSQL delete checks",
)


@pytest.fixture()
def pg_session():
    url = make_url(POSTGRES_TEST_URL)
    if url.get_backend_name() != "postgresql":
        pytest.fail("POSTGRES_TEST_URL must use PostgreSQL")
    if not (url.database or "").endswith("_test"):
        pytest.fail("POSTGRES_TEST_URL database name must end with '_test'")

    engine = create_engine(POSTGRES_TEST_URL)
    config = Config(str(Path(__file__).resolve().parents[1] / "alembic.ini"))
    config.set_main_option("sqlalchemy.url", POSTGRES_TEST_URL)

    def recreate_public_schema():
        with engine.begin() as connection:
            connection.execute(text("DROP SCHEMA IF EXISTS public CASCADE"))
            connection.execute(text("CREATE SCHEMA public"))

    recreate_public_schema()
    command.upgrade(config, "head")
    session = sessionmaker(autocommit=False, autoflush=False, bind=engine)()
    try:
        yield session
    finally:
        session.close()
        recreate_public_schema()
        engine.dispose()


@pytest.fixture()
def pg_client(pg_session):
    def override_get_db():
        yield pg_session

    app.dependency_overrides[get_db] = override_get_db
    yield TestClient(app, raise_server_exceptions=False)
    app.dependency_overrides.clear()


def _user(session, name, role="USER"):
    user = models.User(
        username=name,
        email=f"{name}@example.com",
        hashed_password=get_password_hash("test-only-password"),
        role=role,
        is_active=True,
    )
    session.add(user)
    session.commit()
    return user


@pytest.fixture()
def admin_headers(pg_session):
    admin = _user(pg_session, "pg-admin", role="ADMIN")
    return {"Authorization": f"Bearer {create_user_access_token(admin)}"}


def test_delete_user_in_a_team_answers_409(pg_client, pg_session, admin_headers):
    user = _user(pg_session, "pg-member")
    team = models.Team(name="PG Team")
    pg_session.add(team)
    pg_session.commit()
    pg_session.add(models.TeamMember(team_id=team.id, user_id=user.id, role="member"))
    pg_session.commit()

    response = pg_client.delete(f"/api/admin/users/{user.id}", headers=admin_headers)

    assert response.status_code == 409
    assert response.json()["detail"]["blockers"] == {"team_memberships": 1}


def test_delete_user_with_a_list_answers_409(pg_client, pg_session, admin_headers):
    user = _user(pg_session, "pg-owner")
    pg_session.add(models.GlobalSession(name="PG List", owner_user_id=user.id))
    pg_session.commit()

    response = pg_client.delete(f"/api/admin/users/{user.id}", headers=admin_headers)

    assert response.status_code == 409
    assert response.json()["detail"]["blockers"] == {"lists": 1}


def test_delete_user_without_data_cascades_their_tokens(
    pg_client, pg_session, admin_headers
):
    user = _user(pg_session, "pg-free")
    user_id = user.id
    login = pg_client.post(
        "/api/auth/login",
        json={"username": "pg-free", "password": "test-only-password"},
    )
    assert login.status_code == 200
    pg_session.add(models.UserIdentity(user_id=user_id, provider="google", subject="g-1"))
    pg_session.commit()

    response = pg_client.delete(f"/api/admin/users/{user_id}", headers=admin_headers)

    assert response.status_code == 200
    pg_session.expire_all()
    assert pg_session.get(models.User, user_id) is None
    assert (
        pg_session.query(models.RefreshToken)
        .filter(models.RefreshToken.user_id == user_id)
        .count()
        == 0
    )
    # Otherwise the person could never use that Google account here again.
    assert pg_session.query(models.UserIdentity).count() == 0


def _product(session, distributor_name="PG Distributor"):
    distributor = models.Distributor(distributor_name=distributor_name)
    session.add(distributor)
    session.commit()
    product = models.Product(name="PG Product", distributor_id=distributor.id)
    session.add(product)
    session.commit()
    return product


def test_delete_distributor_with_products_answers_409(
    pg_client, pg_session, admin_headers
):
    product = _product(pg_session)

    response = pg_client.delete(
        f"/api/catalog/distributors/{product.distributor_id}", headers=admin_headers
    )

    assert response.status_code == 409
    assert response.json()["detail"]["product_count"] == 1


def test_delete_product_on_a_list_answers_409(pg_client, pg_session, admin_headers):
    product = _product(pg_session)
    owner = _user(pg_session, "pg-list-owner")
    session = models.GlobalSession(name="PG Order", owner_user_id=owner.id)
    pg_session.add(session)
    pg_session.commit()
    pg_session.add(
        models.GlobalSessionItem(session_id=session.id, product_id=product.id, quantity=1)
    )
    pg_session.commit()

    response = pg_client.delete(
        f"/api/catalog/products/{product.id}", headers=admin_headers
    )

    assert response.status_code == 409
    assert response.json()["detail"]["list_item_count"] == 1


def test_delete_unused_product_then_distributor_succeeds(
    pg_client, pg_session, admin_headers
):
    product = _product(pg_session)
    distributor_id = product.distributor_id

    assert (
        pg_client.delete(
            f"/api/catalog/products/{product.id}", headers=admin_headers
        ).status_code
        == 200
    )
    assert (
        pg_client.delete(
            f"/api/catalog/distributors/{distributor_id}", headers=admin_headers
        ).status_code
        == 200
    )


def test_delete_race_answers_409_not_500(
    pg_client, pg_session, admin_headers, monkeypatch
):
    """A foreign key the blocker check missed still ends in 409."""
    from app.routers import admin as admin_router

    user = _user(pg_session, "pg-race")
    pg_session.add(models.GlobalSession(name="PG Race", owner_user_id=user.id))
    pg_session.commit()
    monkeypatch.setattr(admin_router, "_user_delete_blockers", lambda *_: {})

    response = pg_client.delete(f"/api/admin/users/{user.id}", headers=admin_headers)

    assert response.status_code == 409
    assert response.json()["detail"]["code"] == "user_has_linked_data"


def test_dashboard_and_orders_report_on_postgres(pg_client, pg_session, admin_headers):
    from datetime import datetime, timezone

    product = _product(pg_session)
    owner = _user(pg_session, "pg-buyer")
    order = models.GlobalSession(
        name="PG Done",
        owner_user_id=owner.id,
        is_active=False,
        completed_at=datetime.now(timezone.utc),
    )
    pg_session.add(order)
    pg_session.commit()
    pg_session.add_all(
        [
            models.GlobalSessionItem(session_id=order.id, product_id=product.id, quantity=3),
            models.SessionOp(session_id=order.id, seq=1, op_type="AddItem", actor_user_id=owner.id),
        ]
    )
    pg_session.commit()

    dashboard = pg_client.get("/api/admin/dashboard", headers=admin_headers)
    assert dashboard.status_code == 200
    today = dashboard.json()["activity"][-1]
    assert today["lists_completed"] == 1
    assert today["documents"] == 1
    assert today["active_users"] == 1
    assert dashboard.json()["documents_count"] == 1

    orders = pg_client.get("/api/admin/orders", headers=admin_headers)
    assert orders.status_code == 200
    assert orders.json()["items"][0]["total_quantity"] == 3

    details = pg_client.get("/api/admin/users/details", headers=admin_headers)
    assert details.status_code == 200
    row = next(u for u in details.json() if u["username"] == "pg-buyer")
    assert row["last_activity_at"] is not None


def test_auth_events_survive_account_delete_on_postgres(pg_client, pg_session, admin_headers):
    user = _user(pg_session, "pg-leaver")
    user_id = user.id
    login = pg_client.post(
        "/api/auth/login", json={"username": "pg-leaver", "password": "test-only-password"}
    )
    assert login.status_code == 200

    assert pg_client.delete(f"/api/admin/users/{user_id}", headers=admin_headers).status_code == 200

    pg_session.expire_all()
    events = pg_session.query(models.AuthEvent).filter(models.AuthEvent.event_type == "login").all()
    assert len(events) == 1
    assert events[0].user_id is None  # SET NULL kept the row, not the person

    today = pg_client.get("/api/admin/dashboard", headers=admin_headers).json()["activity"][-1]
    assert today["sign_ins"] == 1


def test_crash_purge_and_index_on_postgres(pg_session):
    from datetime import datetime, timedelta

    from sqlalchemy import inspect

    from app import crash_retention

    indexes = {i["name"] for i in inspect(pg_session.get_bind()).get_indexes("crash_reports")}
    assert "ix_crash_reports_created_at" in indexes

    now = datetime.utcnow()
    pg_session.add_all([
        models.CrashReport(stacktrace="old", signature="a", created_at=now - timedelta(days=200)),
        models.CrashReport(stacktrace="new", signature="b", created_at=now - timedelta(days=10)),
    ])
    pg_session.commit()

    assert crash_retention.purge_old(pg_session) == 1
    pg_session.commit()
    assert [r.stacktrace for r in pg_session.query(models.CrashReport).all()] == ["new"]
