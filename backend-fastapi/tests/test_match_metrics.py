"""Match-quality counters (EX-180): counts only, one per batch_id."""
import uuid
from datetime import datetime, timedelta, timezone

import pytest
from fastapi import status

from app import match_metrics_retention, models
from app.config import settings
from app.limiting import limiter

URL = "/api/match-metrics"
ADMIN_URL = "/api/admin/match-metrics"
COUNTERS = [
    "auto_add",
    "auto_add_undo",
    "review_shown",
    "review_selected_first",
    "review_selected_second",
    "review_selected_third",
    "review_selected_other",
    "review_dismissed",
    "unknown_count",
]


def _batch(**fields):
    return {"batch_id": str(uuid.uuid4()), **fields}


def _rows(db_session):
    return db_session.query(models.MatchMetricBatch).count()


def _utcnow():
    return datetime.now(timezone.utc).replace(tzinfo=None)


class TestPermissions:
    def test_anonymous_cannot_report(self, client, db_session):
        assert client.post(URL, json=_batch()).status_code == status.HTTP_403_FORBIDDEN
        assert _rows(db_session) == 0

    def test_anonymous_cannot_read(self, client):
        assert client.get(ADMIN_URL).status_code == status.HTTP_403_FORBIDDEN

    def test_user_cannot_read(self, client, auth_headers):
        assert client.get(ADMIN_URL, headers=auth_headers).status_code == status.HTTP_403_FORBIDDEN

    @pytest.mark.parametrize("headers_name", ["auth_headers", "admin_headers"])
    def test_signed_in_users_can_report(self, request, client, headers_name):
        headers = request.getfixturevalue(headers_name)
        body = _batch(app_version="2.0.12-preview", auto_add=3)
        resp = client.post(URL, json=body, headers=headers)
        assert resp.status_code == status.HTTP_200_OK
        assert resp.json() == {"batch_id": body["batch_id"], "duplicate": False}


def test_retry_is_counted_once(client, db_session, auth_headers, admin_headers):
    body = _batch(auto_add=4, auto_add_undo=1)
    client.post(URL, json=body, headers=auth_headers)
    retry = client.post(URL, json=body, headers=auth_headers)
    assert retry.status_code == status.HTTP_200_OK
    assert retry.json()["duplicate"] is True
    assert _rows(db_session) == 1
    totals = client.get(ADMIN_URL, headers=admin_headers).json()["totals"]
    assert (totals["batches"], totals["auto_add"], totals["auto_add_undo"]) == (1, 4, 1)


def test_same_uuid_in_another_case_is_the_same_batch(client, db_session, auth_headers):
    body = _batch(auto_add=1)
    client.post(URL, json=body, headers=auth_headers)
    body["batch_id"] = body["batch_id"].upper()
    assert client.post(URL, json=body, headers=auth_headers).json()["duplicate"] is True
    assert _rows(db_session) == 1


@pytest.mark.parametrize("name", COUNTERS)
@pytest.mark.parametrize("value", [-1, 10_001, 1.5, "3", True, None])
def test_bad_counter_is_rejected(client, db_session, auth_headers, name, value):
    limiter.reset()
    resp = client.post(URL, json=_batch(**{name: value}), headers=auth_headers)
    assert resp.status_code == status.HTTP_422_UNPROCESSABLE_ENTITY
    assert _rows(db_session) == 0


def test_counter_limits_are_accepted(client, auth_headers):
    body = _batch(**{name: 10_000 for name in COUNTERS})
    assert client.post(URL, json=body, headers=auth_headers).status_code == status.HTTP_200_OK


@pytest.mark.parametrize(
    "extra",
    [
        {"transcript": "doi saci de ciment"},
        {"product_name": "Ciment 40kg"},
        {"app_version": "doi saci de ciment"},
        {"app_version": "x" * 51},
        {"batch_id": "not-a-uuid"},
        {"batch_id": None},
    ],
)
def test_text_and_unknown_fields_are_rejected(client, db_session, auth_headers, extra):
    resp = client.post(URL, json={**_batch(), **extra}, headers=auth_headers)
    assert resp.status_code == status.HTTP_422_UNPROCESSABLE_ENTITY
    assert _rows(db_session) == 0


def test_report_is_rate_limited(client, auth_headers):
    limiter.reset()
    limiter.enabled = True
    try:
        codes = [
            client.post(URL, json=_batch(), headers=auth_headers).status_code for _ in range(11)
        ]
    finally:
        limiter.enabled = False
        limiter.reset()
    assert codes == [200] * 10 + [429]


def test_empty_report_has_a_zero_row_for_every_day(client, admin_headers):
    body = client.get(ADMIN_URL, headers=admin_headers).json()
    assert body["days"] == 30
    assert len(body["daily"]) == 30
    assert body["totals"] == {"batches": 0, **{name: 0 for name in COUNTERS}}
    assert body["daily"][-1]["date"] == _utcnow().date().isoformat()


def test_report_sums_by_day_within_the_period(client, db_session, admin_headers):
    now = _utcnow()
    for age, count in ((0, 2), (0, 3), (2, 5), (7, 100)):
        db_session.add(models.MatchMetricBatch(
            batch_id=str(uuid.uuid4()), review_shown=count, created_at=now - timedelta(days=age)
        ))
    db_session.commit()

    body = client.get(ADMIN_URL, params={"days": 7}, headers=admin_headers).json()
    assert [day["review_shown"] for day in body["daily"]] == [0, 0, 0, 0, 5, 0, 5]
    assert [day["batches"] for day in body["daily"]] == [0, 0, 0, 0, 1, 0, 2]
    assert body["totals"]["review_shown"] == 10
    assert body["totals"]["batches"] == 3


@pytest.mark.parametrize("days", [0, 366, "many"])
def test_period_is_bounded(client, admin_headers, days):
    resp = client.get(ADMIN_URL, params={"days": days}, headers=admin_headers)
    assert resp.status_code == status.HTTP_422_UNPROCESSABLE_ENTITY


@pytest.mark.parametrize("retention, left", [(180, 1), (0, 2)])
def test_old_batches_are_purged(db_session, monkeypatch, retention, left):
    monkeypatch.setattr(settings, "MATCH_METRICS_RETENTION_DAYS", retention)
    for age in (1, 181):
        db_session.add(models.MatchMetricBatch(
            batch_id=str(uuid.uuid4()), created_at=_utcnow() - timedelta(days=age)
        ))
    db_session.commit()
    match_metrics_retention.purge_old(db_session)
    db_session.commit()
    assert _rows(db_session) == left
