"""Google sign-in, with tokens signed by a key made here instead of Google's."""

import base64
import hmac
import time

import jwt
import pytest
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import rsa

from app import google_identity
from app.auth import UNUSABLE_PASSWORD
from app.config import settings
from app.models import AuthEvent, User, UserIdentity

CLIENT_ID = "test-client.apps.googleusercontent.com"
KEY = rsa.generate_private_key(public_exponent=65537, key_size=2048)
OTHER_KEY = rsa.generate_private_key(public_exponent=65537, key_size=2048)


class FakeKeys(jwt.PyJWKClient):
    """The real key lookup, without the download."""

    def fetch_data(self):
        key = jwt.algorithms.RSAAlgorithm.to_jwk(KEY.public_key(), as_dict=True)
        data = {"keys": [{**key, "kid": "k1", "use": "sig", "alg": "RS256"}]}
        if self.jwk_set_cache is not None:
            self.jwk_set_cache.put(data)
        return data


@pytest.fixture(autouse=True)
def google(monkeypatch):
    keys = FakeKeys("https://unused.invalid")
    monkeypatch.setattr(google_identity, "_keys", lambda: keys)
    monkeypatch.setattr(settings, "GOOGLE_CLIENT_ID", CLIENT_ID)


def make_token(key=KEY, kid="k1", algorithm="RS256", **changes):
    now = int(time.time())
    claims = {
        "iss": "https://accounts.google.com", "aud": CLIENT_ID, "sub": "g-1",
        "email": "ana.pop@example.com", "email_verified": True, "name": "Ana Pop",
        "iat": now, "exp": now + 3600, **changes,
    }
    claims = {name: value for name, value in claims.items() if value is not None}
    return jwt.encode(claims, key, algorithm=algorithm, headers={"kid": kid})


def sign_in(client, password=None, **changes):
    body = {"id_token": make_token(**changes)}
    if password is not None:
        body["password"] = password
    return client.post("/api/auth/google", json=body)


def bearer(response):
    return {"Authorization": f"Bearer {response.json()['access_token']}"}


def link(client, headers, password="password123", **changes):
    body = {"id_token": make_token(**changes), "password": password}
    return client.post("/api/auth/me/google", json=body, headers=headers)


def events(db_session, event_type):
    return db_session.query(AuthEvent).filter(AuthEvent.event_type == event_type).all()


# ===== First and later sign-ins =====

def test_first_sign_in_makes_an_account(client, db_session):
    response = sign_in(client)

    assert response.status_code == 200
    body = response.json()
    assert (body["username"], body["created"], body["token_type"]) == ("ana.pop", True, "bearer")
    me = client.get("/api/auth/me", headers=bearer(response)).json()
    assert (me["username"], me["email"], me["full_name"], me["role"]) == (
        "ana.pop", "ana.pop@example.com", "Ana Pop", "USER",
    )
    refreshed = client.post("/api/auth/refresh", json={"refresh_token": body["refresh_token"]})
    assert refreshed.status_code == 200
    assert events(db_session, "login")[0].reason == "google"


def test_later_sign_ins_open_the_same_account(client, db_session):
    first = sign_in(client)
    # The id stays when the person changes their Google email.
    second = sign_in(client, email="new.address@example.com")

    assert second.json()["created"] is False
    assert second.json()["username"] == first.json()["username"]
    assert db_session.query(User).count() == 1


@pytest.mark.parametrize("email, username", [
    ("testuser@example.org", "testuser2"),
    ("TestUser@example.org", "testuser2"),
    ("ana+shop@example.org", "anashop"),
    ("+@example.org", "user"),
    ("a" * 60 + "@example.org", "a" * 44),
])
def test_username_comes_from_the_email(client, sample_user, email, username):
    assert sign_in(client, email=email).json()["username"] == username


def test_taken_numbers_are_skipped(client, db_session):
    names = [
        sign_in(client, sub=f"g-{i}", email=f"ana@shop{i}.example.com").json()["username"]
        for i in range(3)
    ]
    assert names == ["ana", "ana2", "ana3"]


def test_an_email_too_long_for_the_column_is_refused(client, db_session):
    response = sign_in(client, email="a" * 60 + "@" + "b" * 50 + ".example.com")
    assert response.status_code == 422
    assert db_session.query(User).count() == 0


def test_a_long_name_is_cut(client, db_session):
    assert sign_in(client, name="x" * 300).status_code == 200
    assert len(db_session.query(User).one().full_name) == 100


# ===== Tokens that must not open anything =====

@pytest.mark.parametrize("changes", [
    {"key": OTHER_KEY},
    {"kid": "unknown"},
    {"aud": "someone-elses-app.apps.googleusercontent.com"},
    {"iss": "https://evil.example.com"},
    {"exp": int(time.time()) - 60},
    {"exp": None},
    {"sub": None},
    {"email": None},
    {"email_verified": False},
    {"email_verified": None},
], ids=lambda changes: "-".join(f"{k}" for k in changes))
def test_bad_tokens_are_refused(client, db_session, changes):
    response = sign_in(client, **changes)
    assert response.status_code == 400
    assert response.json()["detail"]["code"] == "invalid_google_token"
    assert db_session.query(User).count() == 0


def test_a_token_signed_with_the_public_key_as_a_secret_is_refused(client, db_session):
    # By hand, because the library refuses to sign with a public key.
    public = KEY.public_key().public_bytes(
        serialization.Encoding.PEM, serialization.PublicFormat.SubjectPublicKeyInfo
    )
    header = base64.urlsafe_b64encode(b'{"alg":"HS256","kid":"k1"}').rstrip(b"=")
    signed = header + b"." + make_token().split(".")[1].encode()
    signature = base64.urlsafe_b64encode(hmac.digest(public, signed, "sha256")).rstrip(b"=")
    forged = (signed + b"." + signature).decode()
    assert client.post("/api/auth/google", json={"id_token": forged}).status_code == 400

    unsigned = make_token(key=None, algorithm="none")
    assert client.post("/api/auth/google", json={"id_token": unsigned}).status_code == 400


@pytest.mark.parametrize("text", ["x", "a.b.c", "ă.ă.ă", "..", "\x00"])
def test_text_that_is_no_token_is_refused(client, text):
    assert client.post("/api/auth/google", json={"id_token": text}).status_code == 400


def test_our_own_access_token_is_no_google_token(client, user_token):
    assert client.post("/api/auth/google", json={"id_token": user_token}).status_code == 400


def test_without_a_client_id_google_is_off(client, auth_headers, monkeypatch):
    monkeypatch.setattr(settings, "GOOGLE_CLIENT_ID", "")
    assert sign_in(client).status_code == 503
    assert link(client, auth_headers).json()["detail"]["code"] == "google_not_configured"
    status = client.get("/api/auth/me/google", headers=auth_headers).json()
    assert status["available"] is False


@pytest.mark.parametrize("answer", [
    jwt.PyJWKClientConnectionError("timed out"),
    ConnectionResetError("reset"),
    ValueError("an HTML page instead of JSON"),
    {"keys": []},
], ids=["timeout", "reset", "not-json", "no-keys"])
def test_google_out_of_reach_is_not_a_bad_token(client, monkeypatch, answer):
    class Unreachable(jwt.PyJWKClient):
        def fetch_data(self):
            if isinstance(answer, Exception):
                raise answer
            return answer

    keys = Unreachable("https://unused.invalid")
    monkeypatch.setattr(google_identity, "_keys", lambda: keys)
    response = sign_in(client)
    assert response.status_code == 503
    assert response.json()["detail"]["code"] == "google_unavailable"


# ===== An account with the same email already exists =====

def test_same_email_is_not_linked_without_the_password(client, db_session, sample_user):
    response = sign_in(client, email="Test@Example.com")

    assert response.status_code == 409
    assert response.json()["detail"]["code"] == "account_exists"
    assert "testuser" not in response.text
    assert db_session.query(UserIdentity).count() == 0


def test_the_password_links_the_account_once(client, db_session, sample_user):
    linked = sign_in(client, password="password123", email="test@example.com")
    assert linked.status_code == 200
    assert (linked.json()["username"], linked.json()["created"]) == ("testuser", False)

    again = sign_in(client, email="test@example.com")
    assert again.json()["username"] == "testuser"
    assert db_session.query(User).count() == 1
    # The password still works.
    login = client.post(
        "/api/auth/login", json={"username": "testuser", "password": "password123"}
    )
    assert login.status_code == 200


def test_a_wrong_password_links_nothing(client, db_session, sample_user):
    response = sign_in(client, password="wrong", email="test@example.com")

    assert response.status_code == 403
    assert db_session.query(UserIdentity).count() == 0
    failed = events(db_session, "login_failed")
    assert [(e.user_id, e.reason) for e in failed] == [(sample_user.id, "wrong_password")]


def test_an_account_keeps_its_first_google_account(client, sample_user):
    sign_in(client, password="password123", email="test@example.com")
    other = sign_in(client, password="password123", email="test@example.com", sub="g-2")
    assert other.status_code == 409
    assert other.json()["detail"]["code"] == "other_google_account"


def test_another_google_account_with_a_known_email_is_not_asked_for_a_password(client):
    # Someone made the account with Google, then the address went to a new Google account.
    sign_in(client)
    other = sign_in(client, sub="g-2")
    assert (other.status_code, other.json()["detail"]["code"]) == (409, "other_google_account")


def test_a_deactivated_account_stays_closed(client, db_session, sample_user):
    sample_user.is_active = False
    db_session.commit()
    response = sign_in(client, password="password123", email="test@example.com")
    assert response.status_code == 403
    assert response.json()["detail"]["code"] == "inactive"
    assert db_session.query(UserIdentity).count() == 0


def test_a_linked_account_can_be_deactivated(client, db_session):
    sign_in(client)
    db_session.query(User).one().is_active = False
    db_session.commit()
    assert sign_in(client).status_code == 403
    assert events(db_session, "login_failed")[0].reason == "inactive"


# ===== Two requests at once =====

def test_a_username_taken_meanwhile_is_replaced(client, db_session, monkeypatch):
    from app.routers import google_auth

    db_session.add(User(username="ana.pop", email="x@example.com", hashed_password="x"))
    db_session.commit()
    real, answers = google_auth._free_username, ["ana.pop"]
    monkeypatch.setattr(
        google_auth, "_free_username",
        lambda email, db: answers.pop() if answers else real(email, db),
    )
    response = sign_in(client)
    assert (response.status_code, response.json()["username"]) == (200, "ana.pop2")


def test_a_collision_that_stays_is_a_409(client, db_session, monkeypatch):
    from app.routers import google_auth

    db_session.add(User(username="ana.pop", email="x@example.com", hashed_password="x"))
    db_session.commit()
    monkeypatch.setattr(google_auth, "_free_username", lambda email, db: "ana.pop")
    response = sign_in(client)
    assert (response.status_code, response.json()["detail"]["code"]) == (409, "try_again")


# ===== Connecting and disconnecting from the profile =====

def test_connect_and_disconnect(client, db_session, auth_headers):
    before = client.get("/api/auth/me/google", headers=auth_headers).json()
    assert before == {"available": True, "linked": False, "email": None, "has_password": True}

    connected = link(client, auth_headers)
    assert connected.json()["linked"] is True
    assert connected.json()["email"] == "ana.pop@example.com"
    # Repeating it, after a lost answer, changes nothing.
    assert link(client, auth_headers).status_code == 200
    assert len(events(db_session, "google_linked")) == 1
    assert sign_in(client).json()["username"] == "testuser"

    gone = client.delete("/api/auth/me/google", headers=auth_headers)
    assert (gone.status_code, gone.json()["linked"]) == (200, False)
    assert client.delete("/api/auth/me/google", headers=auth_headers).status_code == 200
    assert len(events(db_session, "google_unlinked")) == 1
    assert sign_in(client).json()["created"] is True


def test_a_google_account_opens_only_one_account(client, auth_headers, second_user_headers):
    link(client, auth_headers)
    taken = link(client, second_user_headers)
    assert taken.status_code == 409
    assert taken.json()["detail"]["code"] == "google_account_in_use"


def test_a_second_google_account_needs_a_disconnect_first(client, auth_headers):
    link(client, auth_headers)
    other = link(client, auth_headers, sub="g-2")
    assert other.json()["detail"]["code"] == "other_google_account"


def test_a_bad_token_does_not_look_like_an_ended_login(client, auth_headers):
    # The app signs out on a 401.
    assert link(client, auth_headers, key=OTHER_KEY).status_code == 400


def test_connecting_needs_the_password(client, db_session, auth_headers):
    # Otherwise a borrowed phone could add a way in that a new password does not close.
    refused = link(client, auth_headers, password="wrong")
    assert (refused.status_code, refused.json()["detail"]["code"]) == (403, "wrong_password")
    body = {"id_token": make_token()}
    missing = client.post("/api/auth/me/google", json=body, headers=auth_headers)
    assert missing.status_code == 422
    assert db_session.query(UserIdentity).count() == 0


@pytest.mark.parametrize("method", ["GET", "POST", "DELETE"])
def test_the_profile_routes_need_a_login(client, method):
    body = {"json": {"id_token": "x", "password": "x"}} if method == "POST" else {}
    assert client.request(method, "/api/auth/me/google", **body).status_code == 403


# ===== Accounts without a password =====

def test_no_password_opens_a_google_account(client, db_session):
    sign_in(client)
    for password in ("", UNUSABLE_PASSWORD, "password123"):
        response = client.post(
            "/api/auth/login", json={"username": "ana.pop", "password": password}
        )
        assert response.status_code == 401


def test_google_can_be_disconnected_only_after_setting_a_password(client, db_session):
    headers = bearer(sign_in(client))
    assert client.get("/api/auth/me/google", headers=headers).json()["has_password"] is False
    refused = client.delete("/api/auth/me/google", headers=headers)
    assert (refused.status_code, refused.json()["detail"]["code"]) == (409, "password_required")

    change = {"password": "new-password", "google_id_token": make_token()}
    assert client.put("/api/auth/me", json=change, headers=headers).status_code == 200
    login = client.post(
        "/api/auth/login", json={"username": "ana.pop", "password": "new-password"}
    )
    assert login.status_code == 200
    gone = client.delete("/api/auth/me/google", headers=bearer(login))
    assert (gone.status_code, gone.json()["linked"]) == (200, False)


# ===== Changing an account that has no password =====

@pytest.mark.parametrize("proof, code", [
    ({}, "google_confirmation_required"),
    ({"current_password": "anything"}, "google_confirmation_required"),
    ({"google_id_token": "not-a-token"}, "invalid_google_token"),
    ({"google_id_token": {"sub": "g-2"}}, "wrong_google_account"),
])
def test_an_account_without_a_password_is_changed_only_with_its_google_account(
    client, db_session, proof, code
):
    headers = bearer(sign_in(client))
    if isinstance(proof.get("google_id_token"), dict):
        proof = {"google_id_token": make_token(**proof["google_id_token"])}

    for change in ({"password": "new-password"}, {"email": "other@example.com"}):
        response = client.put("/api/auth/me", json={**change, **proof}, headers=headers)
        assert (response.status_code, response.json()["detail"]["code"]) == (400, code)

    user = db_session.query(User).one()
    assert (user.email, user.hashed_password) == ("ana.pop@example.com", UNUSABLE_PASSWORD)


def test_an_account_with_a_password_is_not_changed_with_google_alone(
    client, auth_headers, sample_user
):
    assert link(client, auth_headers).status_code == 200

    change = {"password": "new-password", "google_id_token": make_token()}
    response = client.put("/api/auth/me", json=change, headers=auth_headers)

    assert response.json()["detail"]["code"] == "current_password_required"
