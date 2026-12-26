"""Oversized bodies are refused before FastAPI stores them."""
import pytest

from app.body_limit import MULTIPART_OVERHEAD_BYTES
from app.config import settings

LOGIN = "/api/auth/login"


def _chunks(total, size=64 * 1024):
    """A body without a declared length."""
    for _ in range(total // size):
        yield b"x" * size


def test_a_declared_oversized_body_is_refused(client):
    response = client.post(LOGIN, content=b"x" * (settings.MAX_BODY_BYTES + 1))

    assert response.status_code == 413
    assert response.json() == {"detail": "Request body too large"}


@pytest.mark.parametrize("path, content_type", [
    (LOGIN, "application/json"),
    ("/api/admin/catalog/import", "multipart/form-data; boundary=b"),
])
def test_a_chunked_oversized_body_is_refused(client, monkeypatch, path, content_type):
    monkeypatch.setattr(settings, "MAX_BODY_BYTES", 128 * 1024)
    monkeypatch.setattr(settings, "MAX_IMPORT_BYTES", 128 * 1024)

    response = client.post(
        path, content=_chunks(1024 * 1024), headers={"Content-Type": content_type}
    )

    assert response.status_code == 413


def test_an_upload_is_refused_before_the_sign_in_check(client, monkeypatch):
    """Without the limit the whole file would be stored first, then answered with 403."""
    monkeypatch.setattr(settings, "MAX_AUDIO_BYTES", 10)
    file = {"file": ("a.wav", b"x" * (MULTIPART_OVERHEAD_BYTES + 100), "audio/wav")}

    assert client.post("/api/speech/transcribe", files=file).status_code == 413


def test_uploads_may_be_larger_than_other_bodies(client, auth_headers, monkeypatch):
    monkeypatch.setattr(settings, "MAX_BODY_BYTES", 10)
    file = {"file": ("a.txt", b"x" * 1000, "text/plain")}

    # 415: the route itself looked at the file.
    assert client.post("/api/speech/transcribe", files=file, headers=auth_headers).status_code == 415


def test_a_refusal_carries_cors_headers(client):
    """The admin page's browser would otherwise report a network error."""
    middleware = [m.cls.__name__ for m in client.app.user_middleware]

    assert middleware.index("CORSMiddleware") < middleware.index("BodyLimitMiddleware")
