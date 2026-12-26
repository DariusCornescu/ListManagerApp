"""Refuses oversized request bodies before they are stored.

FastAPI reads the whole body, uploads included, before a route or its sign-in check runs,
so a route's own size check is too late to protect the disk and memory.
"""
from fastapi import HTTPException
from starlette.datastructures import Headers
from starlette.responses import JSONResponse

from .config import settings

# Boundaries and part headers around an uploaded file.
MULTIPART_OVERHEAD_BYTES = 64 * 1024
_DETAIL = "Request body too large"


def _limit_for(path: str) -> int:
    if path == "/api/admin/catalog/import":
        return settings.MAX_IMPORT_BYTES + MULTIPART_OVERHEAD_BYTES
    if path == "/api/speech/transcribe":
        return settings.MAX_AUDIO_BYTES + MULTIPART_OVERHEAD_BYTES
    return settings.MAX_BODY_BYTES


class BodyLimitMiddleware:
    def __init__(self, app):
        self.app = app

    async def __call__(self, scope, receive, send):
        if scope["type"] != "http":
            await self.app(scope, receive, send)
            return

        limit = _limit_for(scope["path"])
        declared = Headers(scope=scope).get("content-length", "")
        if declared.isdecimal() and int(declared) > limit:
            await JSONResponse({"detail": _DETAIL}, status_code=413)(scope, receive, send)
            return

        received = 0

        async def limited_receive():
            # A chunked body declares no length, so it is counted as it arrives.
            nonlocal received
            message = await receive()
            if message["type"] == "http.request":
                received += len(message.get("body", b""))
                if received > limit:
                    raise HTTPException(status_code=413, detail=_DETAIL)
            return message

        await self.app(scope, limited_receive, send)
