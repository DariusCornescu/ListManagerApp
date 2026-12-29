"""Bad values get a 4xx on real PostgreSQL, which refuses what SQLite stores.

Uses the fixtures, and so the POSTGRES_TEST_URL rules, of test_postgres_admin.py.
"""
import pytest

from app import models
from app.auth import create_user_access_token, get_password_hash
from tests.test_postgres_admin import pg_client, pg_session, pytestmark  # noqa: F401

LONG = "x" * 300
NUL = "a\x00b"
HUGE = 2**70
LONG_EMAIL = "a" * 60 + "@" + "b" * 60 + ".com"


def _headers(db, username, role):
    user = models.User(
        username=username,
        email=f"{username}@example.com",
        hashed_password=get_password_hash("password123"),
        role=role,
    )
    db.add(user)
    db.commit()
    return {"Authorization": f"Bearer {create_user_access_token(user)}"}


@pytest.fixture()
def api(pg_session, pg_client):
    """Sends one request and returns its status, with ids filled into the path and body."""
    admin = _headers(pg_session, "boss", "ADMIN")
    member = _headers(pg_session, "ana", "USER")

    def post(path, body, headers=member):
        response = pg_client.post(path, json=body, headers=headers)
        assert response.status_code == 200, response.text
        return response.json()["id"]

    distributor = post("/api/catalog/distributors", {"distributor_name": "First"}, admin)
    ids = {
        "distributor": distributor,
        "other_distributor": post("/api/catalog/distributors", {"distributor_name": "Second"}, admin),
        "product": post("/api/catalog/products", {"name": "Milk", "distributor_id": distributor}, admin),
        "team": post("/api/teams", {"name": "Shop"}),
        "session": post("/api/session/create", {"name": "Mine"}),
        "inventory": pg_client.get("/api/inventory/active", headers=member).json()["id"],
    }
    post("/api/session/create", {"name": "Shared", "team_id": ids["team"]})

    def call(who, method, path, body=None):
        headers = {"admin": admin, "member": member, "nobody": {}}[who]
        body = {k: ids[v[1:]] if isinstance(v, str) and v.startswith("$") else v
                for k, v in (body or {}).items()}
        response = pg_client.request(method, path.format(**ids), json=body or None, headers=headers)
        pg_session.rollback()
        return response.status_code

    return call


def _account(**changes):
    return {"username": "new", "email": "new@example.com", "password": "password123", **changes}


CASES = [
    ("nobody", "POST", "/api/auth/register", _account(username=LONG), 422),
    ("nobody", "POST", "/api/auth/register", _account(email=LONG_EMAIL), 422),
    ("nobody", "POST", "/api/auth/register", _account(username=NUL), 422),
    ("nobody", "POST", "/api/auth/login", {"username": NUL, "password": "x"}, 422),
    ("nobody", "POST", "/api/crashes", {"stacktrace": NUL}, 422),
    ("member", "PUT", "/api/auth/me", {"email": LONG_EMAIL}, 422),
    ("member", "PUT", "/api/auth/me", {"company": NUL}, 422),
    ("admin", "POST", "/api/catalog/distributors", {"distributor_name": LONG}, 422),
    ("admin", "POST", "/api/catalog/distributors", {"distributor_name": NUL}, 422),
    ("admin", "PUT", "/api/catalog/distributors/{other_distributor}", {"distributor_name": "First"}, 400),
    ("admin", "POST", "/api/catalog/products", {"name": LONG, "distributor_id": "$distributor"}, 422),
    ("admin", "POST", "/api/catalog/products", {"name": "a", "distributor_id": 9999}, 404),
    ("admin", "POST", "/api/catalog/products", {"name": "a", "distributor_id": HUGE}, 422),
    ("admin", "POST", "/api/catalog/products", {"name": "a", "distributor_id": "$distributor", "price": 1e12}, 422),
    ("admin", "PUT", "/api/catalog/products/{product}", {"name": "a", "distributor_id": 9999}, 404),
    ("admin", "GET", "/api/admin/catalog/products?q=a%00b", None, 422),
    ("admin", "GET", f"/api/admin/catalog/products?offset={HUGE}", None, 422),
    ("member", "POST", "/api/teams", {"name": LONG}, 422),
    ("member", "PUT", "/api/teams/{team}", {"name": LONG}, 422),
    ("member", "POST", "/api/teams/{team}/invites", {"role": LONG}, 422),
    ("member", "POST", "/api/teams/invites/a%00b/accept", None, 422),
    ("member", "DELETE", "/api/teams/{team}", None, 409),
    ("member", "POST", "/api/session/create", {"name": LONG}, 422),
    ("member", "POST", "/api/session/create", {"name": NUL}, 422),
    ("member", "GET", f"/api/session/{HUGE}/items", None, 404),
    ("member", "POST", "/api/session/{session}/items", {"product_id": HUGE}, 404),
    ("member", "POST", "/api/inventory/{inventory}/items", {"item_uuid": "k", "name": NUL}, 422),
    ("member", "DELETE", "/api/inventory/{inventory}/items/a%00b", None, 422),
]


def test_bad_values_never_cause_a_server_error(api):
    """One test for all cases, because every test rebuilds the whole schema."""
    answers = {(who, method, path, str(body)[:60]): (api(who, method, path, body), expected)
               for who, method, path, body, expected in CASES}

    assert {case: pair for case, pair in answers.items() if pair[0] != pair[1]} == {}
