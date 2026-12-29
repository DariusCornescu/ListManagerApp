"""CSV catalog import — pure parsing + DB upsert.

The parser is DB-free and fully unit-testable. `apply_catalog_import` performs
an upsert keyed on (distributor, product_name), case-insensitive and trimmed,
auto-creating distributors. A dry run makes no persistent writes.
"""
from __future__ import annotations

import csv
import io
import re
from dataclasses import dataclass, field
from decimal import Decimal, InvalidOperation
from typing import Optional

from sqlalchemy.orm import Session

from .. import models
from ..schemas import DISTRIBUTOR_NAME_MAX, PRICE_MAX, PRODUCT_NAME_MAX

REQUIRED_COLUMNS = ("distributor", "product_name")
MAX_PREVIEW_CHANGES = 50

_PLAIN_INT_RE = re.compile(r"^\d+$")
_SIMPLE_DECIMAL_RE = re.compile(r"^\d+[.,]\d{1,2}$")
_SUBUNIT_DECIMAL_RE = re.compile(r"^0[.,]\d+$")
_EU_THOUSANDS_DEC_RE = re.compile(r"^\d{1,3}(?:\.\d{3})+,\d{1,4}$")
_US_THOUSANDS_DEC_RE = re.compile(r"^\d{1,3}(?:,\d{3})+\.\d{1,4}$")
_MULTI_COMMA_THOUSANDS_RE = re.compile(r"^[1-9]\d{0,2}(?:,\d{3}){2,}$")
_MULTI_DOT_THOUSANDS_RE = re.compile(r"^[1-9]\d{0,2}(?:\.\d{3}){2,}$")
_AMBIGUOUS_GROUP_RE = re.compile(r"^[1-9]\d{0,2}[.,]\d{3}$")


def _parse_price(raw: str) -> tuple[Optional[Decimal], Optional[str]]:
    """Parse a non-negative price string without silently truncating thousands.

    Supports plain integers (`5`), dot/comma decimals (`8.50`, `8,50`),
    leading-zero sub-unit decimals (`0,125`), and explicit thousands formats
    (`1.234,50`, `1,234.50`, `1,234,567`). Rejects ambiguous single-separator
    3-digit groups such as `1,234` or `1.234` rather than turning 1,234 into 1.23.
    """
    value = raw.strip()
    if not value:
        return None, None

    negative = value.startswith("-")
    unsigned = value[1:].strip() if negative else value

    normalized: Optional[str] = None
    if _PLAIN_INT_RE.match(unsigned):
        normalized = unsigned
    elif _SIMPLE_DECIMAL_RE.match(unsigned) or _SUBUNIT_DECIMAL_RE.match(unsigned):
        normalized = unsigned.replace(",", ".")
    elif _EU_THOUSANDS_DEC_RE.match(unsigned):
        normalized = unsigned.replace(".", "").replace(",", ".")
    elif _US_THOUSANDS_DEC_RE.match(unsigned):
        normalized = unsigned.replace(",", "")
    elif _MULTI_COMMA_THOUSANDS_RE.match(unsigned):
        normalized = unsigned.replace(",", "")
    elif _MULTI_DOT_THOUSANDS_RE.match(unsigned):
        normalized = unsigned.replace(".", "")
    elif _AMBIGUOUS_GROUP_RE.match(unsigned):
        if negative:
            return None, f"negative price '{raw}'"
        return (
            None,
            f"ambiguous price '{raw}' (use decimals like 1234.00 or 1.234,00)",
        )
    else:
        return None, f"invalid price '{raw}'"

    if negative:
        return None, f"negative price '{raw}'"

    try:
        price = Decimal(normalized)
    except (InvalidOperation, ValueError):
        return None, f"invalid price '{raw}'"

    if not price.is_finite():
        return None, f"invalid price '{raw}'"
    if price < 0:
        return None, f"negative price '{raw}'"
    if price > PRICE_MAX:
        return None, f"price too high '{raw}'"
    return price.quantize(Decimal("0.01")), None


@dataclass
class ParsedRow:
    line: int
    distributor: str
    product_name: str
    aliases: Optional[str]
    price: Optional[Decimal]


@dataclass
class RowError:
    line: int
    reason: str


@dataclass
class ParsedCsv:
    rows: list[ParsedRow] = field(default_factory=list)
    errors: list[RowError] = field(default_factory=list)
    header_error: Optional[str] = None
    columns: frozenset[str] = field(default_factory=frozenset)


def parse_catalog_csv(content: str) -> ParsedCsv:
    result = ParsedCsv()
    text = content.lstrip("\ufeff")  # strip UTF-8 BOM if present
    if not text.strip():
        result.header_error = "File is empty"
        return result

    reader = csv.DictReader(io.StringIO(text))
    if reader.fieldnames is None:
        result.header_error = "File is empty"
        return result

    fieldnames = [(h or "").strip().lower() for h in reader.fieldnames]
    duplicates = sorted({h for h in fieldnames if h and fieldnames.count(h) > 1})
    if duplicates:
        result.header_error = f"Duplicate column(s): {', '.join(duplicates)}"
        return result
    headers = set(fieldnames)
    missing = [c for c in REQUIRED_COLUMNS if c not in headers]
    if missing:
        result.header_error = f"Missing required column(s): {', '.join(missing)}"
        return result
    result.columns = frozenset(h for h in headers if h)

    # DictReader: header is line 1, so first data row is line 2.
    for line, raw in enumerate(reader, start=2):
        try:
            # `k is not None` drops csv.DictReader's overflow bucket (extra cells
            # in a ragged row land under the None key as a list); non-str values
            # are coerced to "" defensively.
            row = {
                (k or "").strip().lower(): (v.strip() if isinstance(v, str) else "")
                for k, v in raw.items()
                if k is not None
            }
            distributor = row.get("distributor", "")
            product_name = row.get("product_name", "")
            if not distributor:
                result.errors.append(RowError(line, "missing distributor"))
                continue
            if not product_name:
                result.errors.append(RowError(line, "missing product_name"))
                continue
            if len(distributor) > DISTRIBUTOR_NAME_MAX:
                result.errors.append(RowError(line, f"distributor longer than {DISTRIBUTOR_NAME_MAX} characters"))
                continue
            if len(product_name) > PRODUCT_NAME_MAX:
                result.errors.append(RowError(line, f"product_name longer than {PRODUCT_NAME_MAX} characters"))
                continue
            if any("\x00" in value for value in row.values()):
                result.errors.append(RowError(line, "invalid characters"))
                continue

            price: Optional[Decimal] = None
            if "price" in result.columns:
                price_raw = row.get("price", "")
                price, price_error = _parse_price(price_raw)
                if price_error is not None:
                    result.errors.append(RowError(line, price_error))
                    continue

            aliases = (row.get("aliases", "") or None) if "aliases" in result.columns else None
            result.rows.append(ParsedRow(line, distributor, product_name, aliases, price))
        except Exception:
            result.errors.append(RowError(line, "could not parse row"))

    return result


class CatalogImportError(Exception):
    """Structural problem with the file (bad/missing header, empty)."""


@dataclass
class ImportChange:
    line: int
    action: str  # "new" | "updated"
    distributor: str
    product_name: str
    changed_fields: list[str] = field(default_factory=list)
    old_aliases: Optional[str] = None
    new_aliases: Optional[str] = None
    old_price: Optional[Decimal] = None
    new_price: Optional[Decimal] = None


@dataclass
class ImportResult:
    """Outcome of an import.

    Note: a product appearing twice in the SAME file is last-wins — the second
    occurrence matches the row just inserted and is counted under `updated`
    (or `unchanged` if identical), not `new`. A dedicated duplicate-in-file
    warning is a possible follow-on.
    """
    new: int = 0
    updated: int = 0
    unchanged: int = 0
    committed: bool = False
    errors: list[RowError] = field(default_factory=list)
    changes: list[ImportChange] = field(default_factory=list)
    changes_truncated: bool = False


def _norm(value: str) -> str:
    return value.strip().lower()


def _record_change(result: ImportResult, change: ImportChange) -> None:
    if len(result.changes) < MAX_PREVIEW_CHANGES:
        result.changes.append(change)
    else:
        result.changes_truncated = True


def apply_catalog_import(db: Session, parsed: ParsedCsv, commit: bool) -> ImportResult:
    result = ImportResult(errors=list(parsed.errors))
    # Only overwrite optional columns actually present in the CSV header.
    # If a caller constructs ParsedCsv directly without `columns`, fall back to updating both.
    has_aliases = (not parsed.columns) or ("aliases" in parsed.columns)
    has_price = (not parsed.columns) or ("price" in parsed.columns)

    dist_by_name = {_norm(d.distributor_name): d for d in db.query(models.Distributor).all()}
    prod_by_key = {(p.distributor_id, _norm(p.name)): p for p in db.query(models.Product).all()}

    for row in parsed.rows:
        dkey = _norm(row.distributor)
        dist = dist_by_name.get(dkey)
        if dist is None:
            dist = models.Distributor(distributor_name=row.distributor.strip())
            db.add(dist)
            db.flush()  # assign id so later rows match this distributor
            dist_by_name[dkey] = dist

        pkey = (dist.id, _norm(row.product_name))
        existing = prod_by_key.get(pkey)
        if existing is None:
            initial_aliases = row.aliases if has_aliases else None
            initial_price = row.price if has_price else None
            product = models.Product(
                name=row.product_name.strip(),
                distributor_id=dist.id,
                aliases=initial_aliases,
                price=initial_price,
            )
            db.add(product)
            db.flush()
            prod_by_key[pkey] = product
            result.new += 1
            new_fields = ["product_name"]
            if initial_aliases is not None:
                new_fields.append("aliases")
            if initial_price is not None:
                new_fields.append("price")
            _record_change(
                result,
                ImportChange(
                    line=row.line,
                    action="new",
                    distributor=dist.distributor_name,
                    product_name=product.name,
                    changed_fields=new_fields,
                    new_aliases=initial_aliases,
                    new_price=initial_price,
                ),
            )
        else:
            next_aliases = row.aliases if has_aliases else existing.aliases
            next_price = row.price if has_price else existing.price
            changed_fields: list[str] = []
            if has_aliases and existing.aliases != next_aliases:
                changed_fields.append("aliases")
            if has_price and existing.price != next_price:
                changed_fields.append("price")

            if changed_fields:
                _record_change(
                    result,
                    ImportChange(
                        line=row.line,
                        action="updated",
                        distributor=dist.distributor_name,
                        product_name=existing.name,
                        changed_fields=changed_fields,
                        old_aliases=existing.aliases,
                        new_aliases=next_aliases,
                        old_price=existing.price,
                        new_price=next_price,
                    ),
                )
                existing.aliases = next_aliases
                existing.price = next_price
                result.updated += 1
            else:
                result.unchanged += 1

    if commit:
        db.commit()
        result.committed = True
    else:
        db.rollback()  # discard all flushed inserts/updates — true dry run
        result.committed = False

    return result


def import_catalog_csv(db: Session, content: str, commit: bool) -> ImportResult:
    parsed = parse_catalog_csv(content)
    if parsed.header_error:
        raise CatalogImportError(parsed.header_error)
    return apply_catalog_import(db, parsed, commit)
