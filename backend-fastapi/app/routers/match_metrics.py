"""Voice-matching quality counters. Counts only, never what was said."""

from datetime import datetime, timedelta, timezone

from fastapi import APIRouter, Depends, Query, Request
from sqlalchemy import func
from sqlalchemy.exc import IntegrityError
from sqlalchemy.orm import Session

from .. import match_metrics_retention, models, schemas
from ..auth import get_current_admin_user, get_current_user
from ..database import get_db
from ..limiting import limiter


router = APIRouter()

_COUNTERS = tuple(schemas.MatchCounters.model_fields)


def _already_counted(db: Session, batch_id: str) -> bool:
    return (
        db.query(models.MatchMetricBatch.id)
        .filter(models.MatchMetricBatch.batch_id == batch_id)
        .first()
        is not None
    )


@router.post("/api/match-metrics", response_model=schemas.MatchMetricsReceipt)
@limiter.limit("10/minute")
def report_match_metrics(
    request: Request,
    batch: schemas.MatchMetricsCreate,
    db: Session = Depends(get_db),
    current_user: models.User = Depends(get_current_user),
):
    """Store one batch of counters. A repeated batch_id is counted once."""
    batch_id = str(batch.batch_id)
    if _already_counted(db, batch_id):
        return schemas.MatchMetricsReceipt(batch_id=batch_id, duplicate=True)

    db.add(models.MatchMetricBatch(**batch.model_dump(exclude={"batch_id"}), batch_id=batch_id))
    # The service has no scheduled jobs, so a new batch also clears out old ones.
    match_metrics_retention.purge_if_due(db)
    try:
        db.commit()
    except IntegrityError:
        db.rollback()
        if _already_counted(db, batch_id):
            return schemas.MatchMetricsReceipt(batch_id=batch_id, duplicate=True)
        raise
    return schemas.MatchMetricsReceipt(batch_id=batch_id, duplicate=False)


@router.get("/api/admin/match-metrics", response_model=schemas.MatchMetricsReportDTO)
def get_match_metrics(
    days: int = Query(default=30, ge=1, le=365),
    db: Session = Depends(get_db),
    current_user: models.User = Depends(get_current_admin_user),
):
    """Totals and one row per day, counted on the day the server received a batch."""
    since = (datetime.now(timezone.utc) - timedelta(days=days - 1)).date()
    day = func.date(models.MatchMetricBatch.created_at)
    rows = (
        db.query(
            day,
            func.count(models.MatchMetricBatch.id),
            *(func.sum(getattr(models.MatchMetricBatch, name)) for name in _COUNTERS),
        )
        .filter(day >= since.isoformat())
        .group_by(day)
        .all()
    )
    # func.date() gives text on SQLite and a date on PostgreSQL.
    by_day = {
        str(row[0])[:10]: dict(zip(("batches", *_COUNTERS), row[1:])) for row in rows
    }

    daily = []
    for offset in range(days):
        key = (since + timedelta(days=offset)).isoformat()
        daily.append(schemas.MatchDayDTO(date=key, **by_day.get(key, {})))
    totals = schemas.MatchTotalsDTO(
        **{name: sum(getattr(row, name) for row in daily) for name in ("batches", *_COUNTERS)}
    )
    return schemas.MatchMetricsReportDTO(days=days, totals=totals, daily=daily)
