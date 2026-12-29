"""Check the ID token the phone gets from Google when someone picks their account."""

import logging
from dataclasses import dataclass
from functools import lru_cache
from typing import Optional

import jwt

from .config import settings


logger = logging.getLogger(__name__)

PROVIDER = "google"
CERTS_URL = "https://www.googleapis.com/oauth2/v3/certs"
ISSUERS = ["https://accounts.google.com", "accounts.google.com"]
# Google's clock and ours may differ by a few seconds.
LEEWAY_SECONDS = 10


class InvalidGoogleToken(Exception):
    """The token is not one Google issued for this app, or it has expired."""


class GoogleUnavailable(Exception):
    """Google's public keys could not be fetched, so nothing can be checked."""


@dataclass(frozen=True)
class GoogleIdentity:
    # Google's permanent id for the account. The email can change, so it is never the key.
    subject: str
    email: str
    name: Optional[str]


@lru_cache(maxsize=1)
def _keys() -> jwt.PyJWKClient:
    # Keeps the keys between requests and fetches them again when Google rotates them.
    return jwt.PyJWKClient(CERTS_URL, timeout=5)


def is_configured() -> bool:
    return bool(settings.GOOGLE_CLIENT_ID)


def _unavailable(error: Exception) -> GoogleUnavailable:
    logger.warning("Google's public keys could not be fetched: %r", error)
    return GoogleUnavailable(str(error))


def verify(id_token: str) -> GoogleIdentity:
    """Return who the token is about, or raise."""
    client = _keys()
    try:
        client.get_signing_keys()
    except (jwt.PyJWTError, OSError, ValueError) as error:
        raise _unavailable(error)
    try:
        # An unknown key id downloads the keys again, so this can fail to reach Google too.
        key = client.get_signing_key_from_jwt(id_token)
        claims = jwt.decode(
            id_token,
            key.key,
            algorithms=["RS256"],
            audience=settings.GOOGLE_CLIENT_ID,
            issuer=ISSUERS,
            leeway=LEEWAY_SECONDS,
            options={"require": ["exp", "iat", "iss", "aud", "sub"]},
        )
    except (jwt.PyJWKClientConnectionError, jwt.PyJWKSetError, OSError, ValueError) as error:
        raise _unavailable(error)
    except jwt.PyJWTError as error:
        raise InvalidGoogleToken from error

    email = claims.get("email")
    # An unverified address could be someone else's, and accounts are matched by email.
    if not email or claims.get("email_verified") is not True:
        raise InvalidGoogleToken("no verified email")
    return GoogleIdentity(subject=claims["sub"], email=email, name=claims.get("name"))
