"""Aliases learned from Review (EX-181): only an admin changes the shared catalog."""
from concurrent.futures import ThreadPoolExecutor
from threading import Barrier
from unittest.mock import AsyncMock, patch

import pytest
from fastapi import status
from sqlalchemy import create_engine, text
from sqlalchemy.orm import sessionmaker

from app import alias_suggestions, models
from app.database import Base
from app.limiting import limiter

URL = "/api/catalog/alias-suggestions"
ADMIN_URL = "/api/admin/alias-suggestions"


@pytest.fixture
def broadcast():
    with patch("app.routers.alias_suggestions.manager.broadcast", new_callable=AsyncMock) as mocked:
        yield mocked


@pytest.fixture
def other_product(db_session, sample_distributor):
    product = models.Product(
        name="Șurub 4x40", distributor_id=sample_distributor.id, aliases="holșurub, cui|piron"
    )
    db_session.add(product)
    db_session.commit()
    return product


@pytest.fixture
def foreign_keys(db_session):
    """SQLite ignores ON DELETE unless asked; PostgreSQL never does."""
    db_session.execute(text("PRAGMA foreign_keys=ON"))
    yield
    db_session.rollback()
    db_session.execute(text("PRAGMA foreign_keys=OFF"))


def _suggest(client, headers, product, phrase):
    return client.post(URL, json={"product_id": product.id, "phrase": phrase}, headers=headers)


def _review(client, headers, suggestion_id, action):
    return client.post(f"{ADMIN_URL}/{suggestion_id}/{action}", headers=headers)


def _listed(client, headers, state="pending"):
    return client.get(ADMIN_URL, params={"status": state}, headers=headers).json()["items"]


def _aliases(db_session, product):
    db_session.expire_all()
    return db_session.get(models.Product, product.id).aliases


class TestPermissions:
    def test_anonymous(self, client, sample_product):
        calls = [
            _suggest(client, {}, sample_product, "ceva nou"),
            client.get(ADMIN_URL),
            _review(client, {}, 1, "approve"),
            _review(client, {}, 1, "reject"),
        ]
        assert [r.status_code for r in calls] == [status.HTTP_403_FORBIDDEN] * 4

    def test_user_cannot_review(self, client, db_session, sample_product, auth_headers):
        suggestion_id = _suggest(client, auth_headers, sample_product, "ceva nou").json()["suggestion_id"]
        calls = [
            client.get(ADMIN_URL, headers=auth_headers),
            _review(client, auth_headers, suggestion_id, "approve"),
            _review(client, auth_headers, suggestion_id, "reject"),
        ]
        assert [r.status_code for r in calls] == [status.HTTP_403_FORBIDDEN] * 3
        assert _aliases(db_session, sample_product) == "alias1, alias2"

    def test_user_suggestion_waits(self, client, db_session, sample_product, auth_headers, broadcast):
        resp = _suggest(client, auth_headers, sample_product, "ceva nou")
        assert resp.status_code == status.HTTP_200_OK
        assert resp.json()["status"] == "pending"
        assert _aliases(db_session, sample_product) == "alias1, alias2"
        broadcast.assert_not_awaited()

    def test_admin_suggestion_applies_at_once(
        self, client, db_session, sample_product, admin_headers, broadcast
    ):
        resp = _suggest(client, admin_headers, sample_product, "ceva nou")
        assert resp.json()["status"] == "approved"
        assert _aliases(db_session, sample_product) == "alias1, alias2, ceva nou"
        assert broadcast.await_args.args[0]["type"] == "product_updated"

    def test_admin_approves_what_a_user_suggested(
        self, client, db_session, sample_product, auth_headers, admin_headers
    ):
        first = _suggest(client, auth_headers, sample_product, "ceva nou").json()
        second = _suggest(client, admin_headers, sample_product, "ceva nou").json()
        assert second == {"status": "approved", "suggestion_id": first["suggestion_id"]}
        assert _listed(client, admin_headers, "approved")[0]["user_count"] == 2


def test_phrase_is_normalized_and_listed(client, sample_product, auth_headers, admin_headers):
    _suggest(client, auth_headers, sample_product, "  Țeavă \t  Rotundă \n")
    [item] = _listed(client, admin_headers)
    assert item["phrase"] == "țeavă rotundă"
    assert item["product_id"] == sample_product.id
    assert item["product_name"] == "Test Product"
    assert item["product_aliases"] == "alias1, alias2"
    assert item["status"] == "pending"
    assert item["user_count"] == 1
    assert item["first_suggested_at"] and item["last_suggested_at"]


def test_users_are_counted_once_each(
    client, db_session, sample_product, auth_headers, second_user_headers, admin_headers
):
    ids = {
        _suggest(client, headers, sample_product, phrase).json()["suggestion_id"]
        for headers, phrase in (
            (auth_headers, "țeavă"),
            (auth_headers, "ȚEAVĂ "),
            (second_user_headers, "teava"),
        )
    }
    assert len(ids) == 1
    assert [item["user_count"] for item in _listed(client, admin_headers)] == [2]
    assert db_session.query(models.AliasSuggestionUser).count() == 2


@pytest.mark.parametrize(
    "phrase, reason",
    [
        ("", "too_short"),
        ("   ab   ", "too_short"),
        ("a" * 81, "too_long"),
        ("12345", "no_letters"),
        ("26 175", "no_letters"),
        ("teava, rotunda", "contains_separator"),
        ("teava|rotunda", "contains_separator"),
        ("teava\u0000", "invalid_characters"),
        ("teava\u200brotunda", "invalid_characters"),
    ],
)
def test_unusable_phrase_is_rejected(client, db_session, sample_product, auth_headers, phrase, reason):
    resp = _suggest(client, auth_headers, sample_product, phrase)
    assert resp.status_code == status.HTTP_422_UNPROCESSABLE_ENTITY
    assert resp.json()["detail"] == {"code": "invalid_phrase", "reason": reason}
    assert db_session.query(models.AliasSuggestion).count() == 0


@pytest.mark.parametrize("phrase", ["abc", "a" * 80])
def test_length_limits_are_inclusive(client, sample_product, auth_headers, phrase):
    assert _suggest(client, auth_headers, sample_product, phrase).json()["status"] == "pending"


def test_oversized_body_and_bad_product_id(client, sample_product, auth_headers):
    for body in (
        {"product_id": sample_product.id, "phrase": "a" * 501},
        {"product_id": 2**31, "phrase": "ceva"},
        {"product_id": sample_product.id},
    ):
        resp = client.post(URL, json=body, headers=auth_headers)
        assert resp.status_code == status.HTTP_422_UNPROCESSABLE_ENTITY


def test_unknown_product_and_suggestion(client, auth_headers, admin_headers):
    resp = client.post(URL, json={"product_id": 999, "phrase": "ceva"}, headers=auth_headers)
    assert resp.status_code == status.HTTP_404_NOT_FOUND
    for action in ("approve", "reject"):
        assert _review(client, admin_headers, 999, action).status_code == status.HTTP_404_NOT_FOUND


@pytest.mark.parametrize("phrase", ["Test  Product", "ALIAS2"])
def test_own_name_or_alias_is_ignored(client, db_session, sample_product, auth_headers, phrase):
    resp = _suggest(client, auth_headers, sample_product, phrase)
    assert resp.status_code == status.HTTP_200_OK
    assert resp.json() == {"status": "ignored", "suggestion_id": None}
    assert db_session.query(models.AliasSuggestion).count() == 0


@pytest.mark.parametrize("phrase", ["surub 4x40", "Holsurub", "piron"])
@pytest.mark.parametrize("headers_name", ["auth_headers", "admin_headers"])
def test_another_products_name_or_alias_is_refused(
    request, client, db_session, sample_product, other_product, headers_name, phrase
):
    headers = request.getfixturevalue(headers_name)
    resp = _suggest(client, headers, sample_product, phrase)
    assert resp.status_code == status.HTTP_409_CONFLICT
    assert resp.json()["detail"]["code"] == "phrase_belongs_to_other_product"
    assert db_session.query(models.AliasSuggestion).count() == 0
    assert _aliases(db_session, sample_product) == "alias1, alias2"


def test_approval_rechecks_the_catalog(
    client, db_session, sample_product, other_product, auth_headers, admin_headers
):
    suggestion_id = _suggest(client, auth_headers, sample_product, "diblu").json()["suggestion_id"]
    other_product.aliases = "diblu"
    db_session.commit()
    resp = _review(client, admin_headers, suggestion_id, "approve")
    assert resp.status_code == status.HTTP_409_CONFLICT
    assert _aliases(db_session, sample_product) == "alias1, alias2"
    assert [item["status"] for item in _listed(client, admin_headers)] == ["pending"]


def test_approve_updates_aliases_etag_and_phones(
    client, db_session, sample_product, auth_headers, admin_headers, broadcast
):
    suggestion_id = _suggest(client, auth_headers, sample_product, "ceva nou").json()["suggestion_id"]
    etag = client.get("/api/catalog/products", headers=auth_headers).headers["etag"]

    resp = _review(client, admin_headers, suggestion_id, "approve")
    assert resp.status_code == status.HTTP_200_OK
    assert resp.json()["status"] == "approved"
    assert resp.json()["product_aliases"] == "alias1, alias2, ceva nou"

    fresh = client.get("/api/catalog/products", headers={**auth_headers, "If-None-Match": etag})
    assert fresh.status_code == status.HTTP_200_OK
    assert fresh.headers["etag"] != etag
    broadcast.assert_awaited_once_with({
        "type": "product_updated",
        "data": {
            "product_id": sample_product.id,
            "product_name": "Test Product",
            "distributor_id": sample_product.distributor_id,
            "aliases": "alias1, alias2, ceva nou",
            "user_id": 0,
            "username": "anonymous",
        },
    })

    # Approving twice changes nothing and tells no one.
    assert _review(client, admin_headers, suggestion_id, "approve").status_code == status.HTTP_200_OK
    assert _aliases(db_session, sample_product) == "alias1, alias2, ceva nou"
    broadcast.assert_awaited_once()
    resp = _review(client, admin_headers, suggestion_id, "reject")
    assert resp.json()["detail"]["code"] == "suggestion_approved"


@pytest.mark.parametrize("before", [None, "", "vechi,", "vechi, "])
def test_alias_is_appended_cleanly(client, db_session, sample_product, admin_headers, before):
    sample_product.aliases = before
    db_session.commit()
    _suggest(client, admin_headers, sample_product, "ceva nou")
    assert _aliases(db_session, sample_product) == ("vechi, ceva nou" if before else "ceva nou")


def test_alias_added_by_hand_is_not_duplicated(
    client, db_session, sample_product, auth_headers, admin_headers, broadcast
):
    suggestion_id = _suggest(client, auth_headers, sample_product, "țeavă").json()["suggestion_id"]
    sample_product.aliases = "Teava"
    db_session.commit()
    assert _review(client, admin_headers, suggestion_id, "approve").json()["status"] == "approved"
    assert _aliases(db_session, sample_product) == "Teava"
    broadcast.assert_not_awaited()


def test_rejected_stays_rejected(
    client, db_session, sample_product, auth_headers, second_user_headers, admin_headers
):
    suggestion_id = _suggest(client, auth_headers, sample_product, "prostie").json()["suggestion_id"]
    assert _review(client, admin_headers, suggestion_id, "reject").json()["status"] == "rejected"
    assert _review(client, admin_headers, suggestion_id, "reject").status_code == status.HTTP_200_OK

    for headers in (auth_headers, second_user_headers, admin_headers):
        resp = _suggest(client, headers, sample_product, "Prostie")
        assert resp.json() == {"status": "rejected", "suggestion_id": suggestion_id}
    resp = _review(client, admin_headers, suggestion_id, "approve")
    assert resp.status_code == status.HTTP_409_CONFLICT
    assert _aliases(db_session, sample_product) == "alias1, alias2"
    assert _listed(client, admin_headers) == []


def test_removed_alias_can_be_suggested_again(
    client, db_session, sample_product, auth_headers, admin_headers
):
    first = _suggest(client, admin_headers, sample_product, "ceva nou").json()
    sample_product.aliases = "alias1"
    db_session.commit()
    again = _suggest(client, auth_headers, sample_product, "ceva nou").json()
    assert again == {"status": "pending", "suggestion_id": first["suggestion_id"]}
    assert _aliases(db_session, sample_product) == "alias1"


def test_script_like_text_stays_inert_data(client, db_session, sample_product, auth_headers, admin_headers):
    phrase = '<img src=x onerror="alert(1)"></script>'
    assert _suggest(client, auth_headers, sample_product, phrase).json()["status"] == "pending"
    resp = client.get(ADMIN_URL, headers=admin_headers)
    assert resp.headers["content-type"] == "application/json"
    assert resp.json()["items"][0]["phrase"] == phrase
    # The page is a static file that writes every value as text.
    page = client.get("/admin").text
    assert phrase not in page
    for sink in ("innerHTML", "outerHTML", "insertAdjacentHTML", "document.write", "eval("):
        assert sink not in page


def test_deleting_the_product_removes_its_suggestions(
    client, db_session, sample_product, auth_headers, admin_headers, foreign_keys
):
    _suggest(client, auth_headers, sample_product, "ceva nou")
    resp = client.delete(f"/api/catalog/products/{sample_product.id}", headers=admin_headers)
    assert resp.status_code == status.HTTP_200_OK
    assert db_session.query(models.AliasSuggestion).count() == 0
    assert db_session.query(models.AliasSuggestionUser).count() == 0


def test_deleting_a_user_keeps_the_suggestion(
    client, db_session, sample_product, sample_user, auth_headers, admin_headers, foreign_keys
):
    _suggest(client, auth_headers, sample_product, "ceva nou")
    resp = client.delete(f"/api/admin/users/{sample_user.id}", headers=admin_headers)
    assert resp.status_code == status.HTTP_200_OK
    assert db_session.query(models.AliasSuggestionUser).count() == 0
    assert [item["user_count"] for item in _listed(client, admin_headers)] == [1]


def test_suggestions_are_rate_limited(client, sample_product, auth_headers):
    limiter.reset()
    limiter.enabled = True
    try:
        codes = [
            _suggest(client, auth_headers, sample_product, "alias1").status_code for _ in range(61)
        ]
    finally:
        limiter.enabled = False
        limiter.reset()
    assert codes == [200] * 60 + [429]


def test_concurrent_approvals_keep_every_alias(tmp_path):
    engine = create_engine(
        f"sqlite:///{tmp_path / 'approvals.db'}",
        connect_args={"check_same_thread": False, "timeout": 30},
    )
    Base.metadata.create_all(engine)
    factory = sessionmaker(autocommit=False, autoflush=False, bind=engine)
    phrases = [f"expresie {letter}" for letter in "abcdefgh"]
    with factory() as db:
        distributor = models.Distributor(distributor_name="D")
        db.add(distributor)
        db.flush()
        product = models.Product(name="Produs", distributor_id=distributor.id)
        db.add(product)
        db.flush()
        rows = [
            models.AliasSuggestion(product_id=product.id, phrase=p, phrase_key=p) for p in phrases
        ]
        db.add_all(rows)
        db.commit()
        product_id, ids = product.id, [row.id for row in rows]

    start = Barrier(len(ids))

    def approve(suggestion_id):
        with factory() as db:
            start.wait()
            alias_suggestions.approve(db, suggestion_id)

    try:
        with ThreadPoolExecutor(len(ids)) as pool:
            list(pool.map(approve, ids))
        with factory() as db:
            aliases = db.get(models.Product, product_id).aliases
    finally:
        engine.dispose()
    assert sorted(aliases.split(", ")) == phrases
