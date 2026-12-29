"""New passwords have a minimum length; signing in does not reveal who has an account."""
import pytest

from app.auth import get_password_hash, verify_password

LOGIN = "/api/auth/login"


def _register(client, password):
    return client.post("/api/auth/register", json={
        "username": "ana", "email": "ana@example.com", "password": password,
    })


@pytest.mark.parametrize("password", ["", "12345"])
def test_a_short_password_is_refused_at_sign_up(client, password):
    # Not 400: the app shows that as "username already exists".
    assert _register(client, password).status_code == 422
    assert _register(client, "123456").status_code == 200


@pytest.mark.parametrize("password, status", [("", 422), ("12345", 422), ("x" * 73, 400)])
def test_a_refused_password_change_changes_nothing(
    client, auth_headers, sample_user, db_session, password, status
):
    change = {"password": password, "current_password": "password123"}
    response = client.put("/api/auth/me", json=change, headers=auth_headers)

    assert response.status_code == status
    db_session.refresh(sample_user)
    assert verify_password("password123", sample_user.hashed_password)
    assert client.get("/api/auth/me", headers=auth_headers).status_code == 200


def test_an_account_with_a_short_password_can_still_sign_in(client, sample_user, db_session):
    sample_user.hashed_password = get_password_hash("abc")
    db_session.commit()

    assert client.post(LOGIN, json={"username": "testuser", "password": "abc"}).status_code == 200


def test_an_overlong_password_does_not_reveal_that_the_user_exists(client, sample_user):
    answers = [
        client.post(LOGIN, json={"username": username, "password": "x" * 100})
        for username in ("testuser", "nobody")
    ]

    assert [a.status_code for a in answers] == [401, 401]
    assert answers[0].json() == answers[1].json()
