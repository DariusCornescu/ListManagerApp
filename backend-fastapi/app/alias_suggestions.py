"""Aliases learned from the phone's Review screen.

A suggestion changes the shared catalog only when an admin approves it (or makes
it). Aliases live in Product.aliases as one comma-separated string, which is how
the Android ranker splits them.
"""

import re
import unicodedata
from datetime import datetime, timezone
from typing import Optional

from fastapi import HTTPException
from sqlalchemy import text, update
from sqlalchemy.exc import IntegrityError
from sqlalchemy.orm import Session

from . import models


PENDING = "pending"
APPROVED = "approved"
REJECTED = "rejected"
IGNORED = "ignored"  # Answer only, never stored.

PHRASE_MIN_LENGTH = 3
PHRASE_MAX_LENGTH = 80
# "," separates aliases. "|" is refused too, because the admin form has shown it as one.
SEPARATORS = ",|"

# Any constant: it only has to differ from other advisory locks in this database.
_APPROVAL_LOCK_KEY = 181_000_001


def normalize_phrase(raw: str) -> str:
    """Trim, collapse spaces and lower-case, or raise 422 for an unusable phrase."""
    phrase = " ".join(unicodedata.normalize("NFC", raw).split()).lower()
    if not phrase.isprintable():
        reason = "invalid_characters"
    elif any(separator in phrase for separator in SEPARATORS):
        reason = "contains_separator"
    elif len(phrase) < PHRASE_MIN_LENGTH:
        reason = "too_short"
    elif len(phrase) > PHRASE_MAX_LENGTH:
        reason = "too_long"
    elif not any(character.isalpha() for character in phrase):
        reason = "no_letters"
    else:
        return phrase
    raise HTTPException(status_code=422, detail={"code": "invalid_phrase", "reason": reason})


def phrase_key(value: str) -> str:
    """How two phrases are compared: ignoring case, spacing and diacritics."""
    decomposed = unicodedata.normalize("NFD", value.lower())
    return " ".join("".join(c for c in decomposed if not unicodedata.combining(c)).split())


def _keys_of(name: str, aliases: Optional[str]) -> set[str]:
    return {phrase_key(part) for part in [name, *re.split(f"[{SEPARATORS}]", aliases or "")]}


def _require_free(db: Session, product_id: int, key: str) -> None:
    """Refuse a phrase that names another product."""
    others = db.query(models.Product.name, models.Product.aliases).filter(
        models.Product.id != product_id
    )
    if any(key in _keys_of(name, aliases) for name, aliases in others):
        db.rollback()
        raise HTTPException(
            status_code=409,
            detail={
                "code": "phrase_belongs_to_other_product",
                "message": "Phrase is the name or alias of another product.",
            },
        )


def _lock_for_approval(db: Session, product_id: int) -> None:
    """Hold, until commit, the right to change aliases. Call before reading the product.

    On PostgreSQL one approval runs at a time, so two cannot give one phrase to two
    products. The no-op UPDATE locks the product row against a normal edit, and
    is what makes SQLite serialize the writers.
    """
    if db.get_bind().dialect.name == "postgresql":
        db.execute(text("SELECT pg_advisory_xact_lock(:key)"), {"key": _APPROVAL_LOCK_KEY})
    db.execute(
        update(models.Product)
        .where(models.Product.id == product_id)
        .values(aliases=models.Product.aliases)
        .execution_options(synchronize_session=False)
    )


def _get_product(db: Session, product_id: int) -> models.Product:
    product = (
        db.query(models.Product)
        .filter(models.Product.id == product_id)
        .populate_existing()
        .first()
    )
    if product is None:
        db.rollback()
        raise HTTPException(status_code=404, detail="Product not found")
    return product


def _locked_suggestion(db: Session, *conditions) -> Optional[models.AliasSuggestion]:
    return (
        db.query(models.AliasSuggestion)
        .filter(*conditions)
        .populate_existing()
        .with_for_update()
        .first()
    )


def _add_alias(product: models.Product, phrase: str) -> None:
    current = (product.aliases or "").rstrip(" ,|")
    product.aliases = f"{current}, {phrase}" if current else phrase


def suggest(
    db: Session, user_id: int, is_admin: bool, product_id: int, raw_phrase: str
) -> tuple[str, Optional[int], Optional[models.Product]]:
    """Record one user's suggestion and commit.

    Returns the status, the suggestion id and, when an alias was added, the product.
    """
    phrase = normalize_phrase(raw_phrase)
    key = phrase_key(phrase)
    # The second try finds the row that another request inserted during the first.
    for attempt in (1, 2):
        try:
            if is_admin:
                _lock_for_approval(db, product_id)
            product = _get_product(db, product_id)
            if key in _keys_of(product.name, product.aliases):
                db.rollback()
                return IGNORED, None, None
            _require_free(db, product_id, key)

            now = datetime.now(timezone.utc).replace(tzinfo=None)
            suggestion = _locked_suggestion(
                db,
                models.AliasSuggestion.product_id == product_id,
                models.AliasSuggestion.phrase_key == key,
            )
            if suggestion is None:
                suggestion = models.AliasSuggestion(
                    product_id=product_id,
                    phrase=phrase,
                    phrase_key=key,
                    status=PENDING,
                    user_count=0,
                    first_suggested_at=now,
                    last_suggested_at=now,
                )
                db.add(suggestion)
                db.flush()
            elif suggestion.status == APPROVED:
                # Removed from the product since, by an edit or a CSV import: ask again.
                suggestion.status = PENDING

            suggestion.last_suggested_at = now
            if db.get(models.AliasSuggestionUser, (suggestion.id, user_id)) is None:
                db.add(models.AliasSuggestionUser(suggestion_id=suggestion.id, user_id=user_id))
                suggestion.user_count = models.AliasSuggestion.user_count + 1

            added_to = None
            if is_admin and suggestion.status == PENDING:
                suggestion.status = APPROVED
                _add_alias(product, suggestion.phrase)
                added_to = product

            db.commit()
            return suggestion.status, suggestion.id, added_to
        except IntegrityError:
            db.rollback()
            if attempt == 2:
                raise


def _require_suggestion(db: Session, suggestion: Optional[models.AliasSuggestion]):
    if suggestion is None:
        db.rollback()
        raise HTTPException(status_code=404, detail="Suggestion not found")
    return suggestion


def _require_not(db: Session, suggestion: models.AliasSuggestion, status: str) -> None:
    if suggestion.status == status:
        db.rollback()
        raise HTTPException(
            status_code=409,
            detail={"code": f"suggestion_{status}", "message": f"Suggestion is already {status}."},
        )


def approve(db: Session, suggestion_id: int) -> Optional[models.Product]:
    """Add the phrase to the product and commit. Returns the product if it changed."""
    by_id = models.AliasSuggestion.id == suggestion_id
    product_id = db.query(models.AliasSuggestion.product_id).filter(by_id).scalar()
    if product_id is None:
        raise HTTPException(status_code=404, detail="Suggestion not found")

    _lock_for_approval(db, product_id)
    suggestion = _require_suggestion(db, _locked_suggestion(db, by_id))
    _require_not(db, suggestion, REJECTED)
    if suggestion.status == APPROVED:
        db.rollback()
        return None

    product = _get_product(db, product_id)
    changed = None
    if suggestion.phrase_key not in _keys_of(product.name, product.aliases):
        # The catalog may have changed since the phrase was suggested.
        _require_free(db, product_id, suggestion.phrase_key)
        _add_alias(product, suggestion.phrase)
        changed = product
    suggestion.status = APPROVED
    db.commit()
    return changed


def reject(db: Session, suggestion_id: int) -> None:
    """Mark the phrase as never to be added for this product, and commit."""
    suggestion = _require_suggestion(
        db, _locked_suggestion(db, models.AliasSuggestion.id == suggestion_id)
    )
    _require_not(db, suggestion, APPROVED)
    suggestion.status = REJECTED
    db.commit()
