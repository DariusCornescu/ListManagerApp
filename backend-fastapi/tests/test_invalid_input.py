"""Values that cannot be stored get a clear 4xx instead of a server error.

What only PostgreSQL refuses is in test_postgres_invalid_input.py.
"""
import pytest

from app import models


@pytest.mark.parametrize("field, value", [
    ("username", "x" * 51),
    ("email", "a" * 60 + "@" + "b" * 60 + ".com"),
])
def test_register_refuses_what_the_columns_cannot_hold(client, field, value):
    account = {"username": "ana", "email": "ana@example.com", "password": "password123"}

    assert client.post("/api/auth/register", json={**account, field: value}).status_code == 422
    assert client.post("/api/auth/register", json=account).status_code == 200


def test_a_validation_error_does_not_repeat_what_was_sent(client):
    response = client.post(
        "/api/auth/register",
        json={"username": "x" * 51, "email": "not-an-email", "password": ["my secret"]},
    )

    assert response.status_code == 422
    assert [error["loc"][-1] for error in response.json()["detail"]] == ["username", "email", "password"]
    assert "my secret" not in response.text
    assert "x" * 51 not in response.text


def test_not_a_number_is_a_validation_error(client, auth_headers):
    inventory = client.get("/api/inventory/active", headers=auth_headers).json()["id"]

    response = client.post(
        f"/api/inventory/{inventory}/items",
        content='{"item_uuid": "k", "name": "a", "quantity": NaN}',
        headers={**auth_headers, "Content-Type": "application/json"},
    )

    assert response.status_code == 422


def test_renaming_a_distributor_to_a_taken_name_is_refused(client, admin_headers):
    ids = [
        client.post("/api/catalog/distributors", json={"distributor_name": name}, headers=admin_headers).json()["id"]
        for name in ("First", "Second")
    ]

    response = client.put(
        f"/api/catalog/distributors/{ids[1]}", json={"distributor_name": "First"}, headers=admin_headers
    )

    assert response.status_code == 400
    assert response.json()["detail"] == "Distributor 'First' already exists"


def test_a_team_with_lists_cannot_be_deleted(client, auth_headers, db_session):
    team = client.post("/api/teams", json={"name": "Shop"}, headers=auth_headers).json()["id"]
    created = client.post(
        "/api/session/create", json={"name": "List", "team_id": team}, headers=auth_headers
    )

    assert client.delete(f"/api/teams/{team}", headers=auth_headers).status_code == 409
    assert db_session.get(models.GlobalSession, created.json()["id"]).team_id == team


@pytest.mark.parametrize("row, reason", [
    ("D" * 101 + ",Milk,1", "distributor longer than 100 characters"),
    ("Metro," + "x" * 201 + ",1", "product_name longer than 200 characters"),
    ("Metro,Milk,100000000", "price too high '100000000'"),
    ("Metro,Mi\x00lk,1", "invalid characters"),
])
def test_one_bad_csv_row_does_not_stop_the_import(client, admin_headers, row, reason):
    csv = f"distributor,product_name,price\n{row}\nMetro,Bread,2\n"

    response = client.post(
        "/api/admin/catalog/import",
        params={"dry_run": False},
        files={"file": ("catalog.csv", csv.encode(), "text/csv")},
        headers=admin_headers,
    )

    assert response.status_code == 200, response.text
    assert response.json()["errors"] == [{"line": 2, "reason": reason}]
    assert response.json()["new"] == 1
