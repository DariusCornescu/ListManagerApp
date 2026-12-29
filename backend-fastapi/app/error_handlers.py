"""Answers for values the database or JSON cannot hold.

Phones retry a 5xx for ever, and one operation that can never succeed blocks everything
queued behind it, so a bad value must come back as a 4xx.
"""
import logging

from fastapi import FastAPI, Request
from fastapi.encoders import jsonable_encoder
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from sqlalchemy.exc import DataError


logger = logging.getLogger(__name__)
_INVALID_VALUE = {"detail": "A value is too long, out of range or has invalid characters"}


async def _invalid_request(request: Request, exc: RequestValidationError) -> JSONResponse:
    # Without "input": it repeats what was sent, passwords included, and a NaN in it
    # cannot be written as JSON.
    errors = [{k: v for k, v in error.items() if k != "input"} for error in exc.errors()]
    return JSONResponse({"detail": jsonable_encoder(errors)}, status_code=422)


async def _value_refused_by_database(request: Request, exc: DataError) -> JSONResponse:
    # The original error is not logged, because it can quote what the user sent.
    logger.warning("Value refused by the database: %s %s", request.method, request.url.path)
    return JSONResponse(_INVALID_VALUE, status_code=422)


async def _nul_character(request: Request, exc: ValueError) -> JSONResponse:
    # psycopg2 refuses NUL characters itself, with a plain ValueError.
    if "NUL (0x00)" not in str(exc):
        raise exc
    return JSONResponse(_INVALID_VALUE, status_code=422)


def add_error_handlers(app: FastAPI) -> None:
    app.add_exception_handler(RequestValidationError, _invalid_request)
    app.add_exception_handler(DataError, _value_refused_by_database)
    app.add_exception_handler(ValueError, _nul_character)
