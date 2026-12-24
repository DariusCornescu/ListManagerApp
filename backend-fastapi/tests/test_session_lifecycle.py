from app import models


def test_create_session_replays_by_client_uuid(
    client,
    auth_headers,
    sample_user,
    db_session,
):
    payload = {
        "name": "Offline session",
        "client_uuid": "11111111-1111-1111-1111-111111111111",
    }

    first = client.post("/api/session/create", headers=auth_headers, json=payload)
    second = client.post("/api/session/create", headers=auth_headers, json=payload)

    assert first.status_code == 200
    assert second.status_code == 200
    assert second.json() == first.json()
    assert first.json()["client_uuid"] == payload["client_uuid"]
    assert db_session.query(models.GlobalSession).filter(
        models.GlobalSession.owner_user_id == sample_user.id,
        models.GlobalSession.client_uuid == payload["client_uuid"],
    ).count() == 1


def test_client_uuid_cannot_be_claimed_by_another_account(
    client,
    auth_headers,
    second_user_headers,
):
    payload = {
        "name": "Private offline session",
        "client_uuid": "22222222-2222-2222-2222-222222222222",
    }
    assert client.post(
        "/api/session/create", headers=auth_headers, json=payload
    ).status_code == 200

    collision = client.post(
        "/api/session/create", headers=second_user_headers, json=payload
    )
    assert collision.status_code == 409
    assert collision.json()["detail"] == "Session identity already exists"


def test_completed_session_is_immutable_and_completion_is_idempotent(
    client,
    auth_headers,
    sample_session,
    sample_product,
    db_session,
):
    added = client.post(
        f"/api/session/{sample_session.id}/items",
        headers=auth_headers,
        json={
            "product_id": sample_product.id,
            "quantity": 2,
            "idempotency_key": "lifecycle-add",
        },
    )
    assert added.status_code == 200
    item = added.json()

    first_completion = client.post(
        f"/api/session/{sample_session.id}/complete",
        headers=auth_headers,
    )
    second_completion = client.post(
        f"/api/session/{sample_session.id}/complete",
        headers=auth_headers,
    )
    assert first_completion.status_code == 200
    assert second_completion.status_code == 200
    assert second_completion.json() == first_completion.json()

    update = client.put(
        f"/api/session/items/{item['id']}",
        headers=auth_headers,
        json={"quantity": 9, "version": item["version"]},
    )
    delete = client.delete(
        f"/api/session/items/{item['id']}",
        headers=auth_headers,
    )
    clear = client.delete(
        f"/api/session/{sample_session.id}/items",
        headers=auth_headers,
    )

    assert [update.status_code, delete.status_code, clear.status_code] == [400, 400, 400]
    assert update.json()["detail"] == "Session is no longer active."
    assert delete.json()["detail"] == "Session is no longer active."
    assert clear.json()["detail"] == "Session is no longer active."
    stored = db_session.query(models.GlobalSessionItem).one()
    assert stored.quantity == 2
    assert db_session.query(models.SessionOp).count() == 1


def test_update_replay_is_acknowledged_after_completion_but_new_writes_are_not(
    client,
    auth_headers,
    sample_product,
):
    """A retry whose first response was lost still gets its stored result after
    another device completes the session; a new key is rejected."""
    session = client.post(
        "/api/session/create", headers=auth_headers, json={"name": "Replay"}
    ).json()
    item = client.post(
        f"/api/session/{session['id']}/items",
        headers=auth_headers,
        json={"product_id": sample_product.id, "quantity": 1},
    ).json()

    update = {
        "quantity": 5,
        "version": item["version"],
        "idempotency_key": "lost-response-update",
    }
    first = client.put(
        f"/api/session/items/{item['id']}", headers=auth_headers, json=update
    )
    assert first.status_code == 200

    assert client.post(
        f"/api/session/{session['id']}/complete", headers=auth_headers
    ).status_code == 200

    replay = client.put(
        f"/api/session/items/{item['id']}", headers=auth_headers, json=update
    )
    assert replay.status_code == 200
    assert replay.json() == first.json()

    new_write = client.put(
        f"/api/session/items/{item['id']}",
        headers=auth_headers,
        json={**update, "version": first.json()["version"], "idempotency_key": "new-write"},
    )
    assert new_write.status_code == 400


def test_offline_team_session_create_returns_existing_active_team_session(
    client,
    auth_headers,
    team_member_headers,
    team,
    team_session,
    team_session_item,
    db_session,
):
    """A teammate replaying an offline team session create must join the live
    team list instead of retiring it without a PDF."""
    resp = client.post(
        "/api/session/create",
        headers=team_member_headers,
        json={
            "name": "Offline Team List",
            "team_id": team.id,
            "client_uuid": "33333333-3333-3333-3333-333333333333",
        },
    )
    assert resp.status_code == 200
    body = resp.json()
    assert body["id"] == team_session.id
    assert body["is_active"] is True
    assert body["team_id"] == team.id

    db_session.expire_all()
    sessions = (
        db_session.query(models.GlobalSession)
        .filter(models.GlobalSession.team_id == team.id)
        .all()
    )
    assert len(sessions) == 1
    assert sessions[0].id == team_session.id
    assert sessions[0].is_active is True

    # Existing teammate items are still intact on the active team list.
    items = client.get(
        f"/api/session/{team_session.id}/items", headers=auth_headers
    ).json()
    assert len(items) == 1
    assert items[0]["id"] == team_session_item.id
    assert items[0]["quantity"] == team_session_item.quantity


def test_team_session_create_makes_new_session_after_previous_completes(
    client,
    auth_headers,
    team_member_headers,
    team,
    team_session,
    team_session_item,
):
    """Once the active team session is completed, creating a new team session succeeds."""
    completed = client.post(
        f"/api/session/{team_session.id}/complete", headers=auth_headers
    )
    assert completed.status_code == 200

    created = client.post(
        "/api/session/create",
        headers=team_member_headers,
        json={
            "name": "Next Team List",
            "team_id": team.id,
            "client_uuid": "44444444-4444-4444-4444-444444444444",
        },
    )
    assert created.status_code == 200
    body = created.json()
    assert body["id"] != team_session.id
    assert body["is_active"] is True
    assert body["team_id"] == team.id
