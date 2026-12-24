"""Suggesting aliases, and the admin's review of the suggestions."""

from typing import Literal

from fastapi import APIRouter, BackgroundTasks, Depends, Path, Query, Request
from sqlalchemy.orm import Session

from .. import alias_suggestions, models, schemas
from ..auth import get_current_admin_user, get_current_user
from ..database import get_db
from ..limiting import limiter
from ..websocket_manager import manager
from .catalog import product_updated_message


router = APIRouter()

_SuggestionId = Path(ge=1, le=schemas.SESSION_INT_MAX)


def _with_product(db: Session):
    return db.query(
        models.AliasSuggestion, models.Product.name, models.Product.aliases
    ).join(models.Product, models.Product.id == models.AliasSuggestion.product_id)


def _to_dto(suggestion, product_name, product_aliases) -> schemas.AliasSuggestionDTO:
    return schemas.AliasSuggestionDTO(
        id=suggestion.id,
        product_id=suggestion.product_id,
        product_name=product_name,
        product_aliases=product_aliases,
        phrase=suggestion.phrase,
        status=suggestion.status,
        user_count=suggestion.user_count,
        first_suggested_at=suggestion.first_suggested_at,
        last_suggested_at=suggestion.last_suggested_at,
    )


def _one(db: Session, suggestion_id: int) -> schemas.AliasSuggestionDTO:
    return _to_dto(*_with_product(db).filter(models.AliasSuggestion.id == suggestion_id).one())


def _announce(background: BackgroundTasks, product) -> None:
    """Phones refetch by ETag on their own; this tells the connected ones at once."""
    if product is not None:
        background.add_task(manager.broadcast, product_updated_message(product))


@router.post("/api/catalog/alias-suggestions", response_model=schemas.AliasSuggestionReceipt)
@limiter.limit("60/minute")
def suggest_alias(
    request: Request,
    suggestion: schemas.AliasSuggestionCreate,
    background: BackgroundTasks,
    db: Session = Depends(get_db),
    current_user: models.User = Depends(get_current_user),
):
    """Suggest that a spoken phrase means a product. An admin's suggestion applies at once."""
    status, suggestion_id, product = alias_suggestions.suggest(
        db,
        user_id=current_user.id,
        is_admin=current_user.role == "ADMIN",
        product_id=suggestion.product_id,
        raw_phrase=suggestion.phrase,
    )
    _announce(background, product)
    return schemas.AliasSuggestionReceipt(status=status, suggestion_id=suggestion_id)


@router.get("/api/admin/alias-suggestions", response_model=schemas.AliasSuggestionPageDTO)
def list_alias_suggestions(
    status: Literal["pending", "approved", "rejected"] = "pending",
    limit: int = Query(default=100, ge=1, le=200),
    offset: int = Query(default=0, ge=0, le=schemas.SESSION_INT_MAX),
    db: Session = Depends(get_db),
    current_user: models.User = Depends(get_current_admin_user),
):
    """Suggestions with one status, the ones most people made first."""
    query = _with_product(db).filter(models.AliasSuggestion.status == status)
    rows = (
        query.order_by(
            models.AliasSuggestion.user_count.desc(),
            models.AliasSuggestion.last_suggested_at.desc(),
            models.AliasSuggestion.id,
        )
        .limit(limit)
        .offset(offset)
        .all()
    )
    return schemas.AliasSuggestionPageDTO(
        items=[_to_dto(*row) for row in rows], total=query.count(), limit=limit, offset=offset
    )


@router.post(
    "/api/admin/alias-suggestions/{suggestion_id}/approve",
    response_model=schemas.AliasSuggestionDTO,
)
def approve_alias_suggestion(
    background: BackgroundTasks,
    suggestion_id: int = _SuggestionId,
    db: Session = Depends(get_db),
    current_user: models.User = Depends(get_current_admin_user),
):
    _announce(background, alias_suggestions.approve(db, suggestion_id))
    return _one(db, suggestion_id)


@router.post(
    "/api/admin/alias-suggestions/{suggestion_id}/reject",
    response_model=schemas.AliasSuggestionDTO,
)
def reject_alias_suggestion(
    suggestion_id: int = _SuggestionId,
    db: Session = Depends(get_db),
    current_user: models.User = Depends(get_current_admin_user),
):
    alias_suggestions.reject(db, suggestion_id)
    return _one(db, suggestion_id)
