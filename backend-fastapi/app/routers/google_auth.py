"""Sign in with Google, next to the username and password."""

import re
from typing import Optional

from fastapi import APIRouter, Depends, HTTPException, Request
from sqlalchemy import func
from sqlalchemy.exc import IntegrityError
from sqlalchemy.orm import Session

from .. import auth_events, google_identity, models, schemas
from ..auth import (
    UNUSABLE_PASSWORD,
    create_user_access_token,
    get_current_user,
    issue_refresh_token,
    verify_password,
)
from ..database import get_db
from ..google_identity import PROVIDER, GoogleIdentity
from ..limiting import limiter


router = APIRouter()

USERNAME_MAX = models.User.username.type.length
EMAIL_MAX = models.User.email.type.length
FULL_NAME_MAX = models.User.full_name.type.length


def _refuse(status_code: int, code: str, message: str) -> HTTPException:
    return HTTPException(status_code=status_code, detail={"code": code, "message": message})


def _verified(id_token: str) -> GoogleIdentity:
    if not google_identity.is_configured():
        raise _refuse(503, "google_not_configured", "Google sign-in is not set up on this server")
    try:
        return google_identity.verify(id_token)
    except google_identity.InvalidGoogleToken:
        # Not 401: the app ends its login on a 401, and here only Google's token is wrong.
        raise _refuse(400, "invalid_google_token", "Google did not confirm this account")
    except google_identity.GoogleUnavailable:
        raise _refuse(503, "google_unavailable", "Google could not be reached, try again")


def _linked_user(identity: GoogleIdentity, db: Session) -> Optional[models.User]:
    return (
        db.query(models.User)
        .join(models.UserIdentity, models.UserIdentity.user_id == models.User.id)
        .filter(
            models.UserIdentity.provider == PROVIDER,
            models.UserIdentity.subject == identity.subject,
        )
        .first()
    )


def _identity_of(user: models.User, db: Session) -> Optional[models.UserIdentity]:
    return (
        db.query(models.UserIdentity)
        .filter(models.UserIdentity.user_id == user.id, models.UserIdentity.provider == PROVIDER)
        .first()
    )


def confirm_google_account(user: models.User, id_token: Optional[str], db: Session) -> None:
    """For an account without a password: its connected Google account says who is asking."""
    if id_token is None:
        raise _refuse(400, "google_confirmation_required", "Confirm with the connected Google account")
    identity = _verified(id_token)
    linked = _identity_of(user, db)
    if linked is None or linked.subject != identity.subject:
        raise _refuse(400, "wrong_google_account", "This Google account does not open this login")


def _link(user: models.User, identity: GoogleIdentity, db: Session, request: Request) -> None:
    db.add(models.UserIdentity(
        user_id=user.id, provider=PROVIDER, subject=identity.subject, email=identity.email
    ))
    auth_events.record(db, auth_events.GOOGLE_LINKED, user_id=user.id, request=request)


def _free_username(email: str, db: Session) -> str:
    """The part before the @, with a number after it when someone already has that name."""
    base = re.sub(r"[^a-z0-9._-]", "", email.split("@")[0].lower())[: USERNAME_MAX - 6] or "user"
    taken = {
        name.lower()
        for (name,) in db.query(models.User.username).filter(
            func.lower(models.User.username).startswith(base, autoescape=True)
        )
    }
    number = 1
    name = base
    while name in taken:
        number += 1
        name = f"{base}{number}"
    return name


def _new_user(identity: GoogleIdentity, db: Session, request: Request) -> models.User:
    if len(identity.email) > EMAIL_MAX:
        raise _refuse(422, "email_too_long", f"The email is over {EMAIL_MAX} characters")
    user = models.User(
        username=_free_username(identity.email, db),
        email=identity.email,
        hashed_password=UNUSABLE_PASSWORD,
        role="USER",
        is_active=True,
        full_name=(identity.name or "").strip()[:FULL_NAME_MAX] or None,
    )
    db.add(user)
    db.flush()
    _link(user, identity, db, request)
    return user


def _claim_existing(
    owners: list[models.User],
    identity: GoogleIdentity,
    password: Optional[str],
    db: Session,
    request: Request,
) -> models.User:
    """Link an account that has the same email, once its password proves who owns it.

    Sign-up never checks that an email belongs to the person typing it. Linking on the email
    alone would let someone register a stranger's address and later share the stranger's account.
    """
    if all(owner.hashed_password == UNUSABLE_PASSWORD for owner in owners):
        # Made with another Google account that had this email. There is no password to ask for.
        raise _refuse(409, "other_google_account", "The account uses another Google account")
    if password is None:
        raise _refuse(
            409, "account_exists", "An account with this email exists. Enter its password once."
        )
    user = next((u for u in owners if verify_password(password, u.hashed_password)), None)
    if user is None:
        auth_events.record(
            db, auth_events.LOGIN_FAILED, user_id=owners[0].id, reason="wrong_password",
            request=request,
        )
        db.commit()
        raise _refuse(403, "wrong_password", "Incorrect password")
    if _identity_of(user, db) is not None:
        raise _refuse(409, "other_google_account", "The account uses another Google account")
    if user.is_active:
        _link(user, identity, db, request)
    return user


def _resolve(
    identity: GoogleIdentity, password: Optional[str], db: Session, request: Request
) -> tuple[models.User, bool]:
    """The account to sign in, and whether it was made just now. Caller commits."""
    owners = (
        db.query(models.User)
        .filter(func.lower(models.User.email) == identity.email.lower())
        .order_by(models.User.id)
        .all()
    )
    # After the owners: a first sign-in finishing on another phone in between would otherwise
    # show up as an owner of this email that Google does not open.
    user = _linked_user(identity, db)
    if user is not None:
        return user, False
    if owners:
        return _claim_existing(owners, identity, password, db, request), False
    return _new_user(identity, db, request), True


@router.post("/api/auth/google", response_model=schemas.GoogleSignInDTO)
@limiter.limit("10/minute")
def google_sign_in(
    request: Request, data: schemas.GoogleSignInRequest, db: Session = Depends(get_db)
):
    """Sign in with a Google account, making a new account the first time. Public endpoint."""
    identity = _verified(data.id_token)
    for last_try in (False, False, True):
        try:
            user, created = _resolve(identity, data.password, db, request)
            if not user.is_active:
                auth_events.record(
                    db, auth_events.LOGIN_FAILED, user_id=user.id, reason="inactive",
                    request=request,
                )
                db.commit()
                raise _refuse(403, "inactive", "User account is inactive")
            refresh_token = issue_refresh_token(user, db)
            auth_events.record(
                db, auth_events.LOGIN, user_id=user.id, reason=PROVIDER, request=request
            )
            db.commit()
            break
        except IntegrityError:
            # Another request took the username, or made this very account, since the checks.
            db.rollback()
            if last_try:
                raise _refuse(409, "try_again", "The account is being created, try again")

    return {
        "access_token": create_user_access_token(user),
        "refresh_token": refresh_token,
        "username": user.username,
        "created": created,
    }


def _status(user: models.User, db: Session) -> dict:
    identity = _identity_of(user, db)
    return {
        "available": google_identity.is_configured(),
        "linked": identity is not None,
        "email": identity.email if identity else None,
        "has_password": user.hashed_password != UNUSABLE_PASSWORD,
    }


@router.get("/api/auth/me/google", response_model=schemas.GoogleLinkDTO)
def google_link(
    current_user: models.User = Depends(get_current_user), db: Session = Depends(get_db)
):
    """Whether the caller's account can be opened with Google."""
    return _status(current_user, db)


@router.post("/api/auth/me/google", response_model=schemas.GoogleLinkDTO)
@limiter.limit("10/minute")
def link_google(
    request: Request,
    data: schemas.GoogleLinkRequest,
    current_user: models.User = Depends(get_current_user),
    db: Session = Depends(get_db),
):
    """Let the caller's account be opened with this Google account too.

    Asks for the password: the link outlives a password change and a sign-out everywhere, so a
    borrowed phone must not be enough to add one.
    """
    identity = _verified(data.id_token)
    owner = _linked_user(identity, db)
    if owner is not None and owner.id != current_user.id:
        raise _refuse(409, "google_account_in_use", "This Google account opens another account")
    if owner is None:
        if _identity_of(current_user, db) is not None:
            raise _refuse(409, "other_google_account", "Disconnect the current Google account first")
        if not verify_password(data.password, current_user.hashed_password):
            raise _refuse(403, "wrong_password", "Incorrect password")
        _link(current_user, identity, db, request)
        try:
            db.commit()
        except IntegrityError:
            db.rollback()
            raise _refuse(409, "try_again", "The Google account was just connected, try again")
    return _status(current_user, db)


@router.delete("/api/auth/me/google", response_model=schemas.GoogleLinkDTO)
def unlink_google(
    request: Request,
    current_user: models.User = Depends(get_current_user),
    db: Session = Depends(get_db),
):
    """Stop opening the caller's account with Google. Refused when there is no other way in."""
    identity = _identity_of(current_user, db)
    if identity is not None:
        if current_user.hashed_password == UNUSABLE_PASSWORD:
            raise _refuse(409, "password_required", "Set a password before disconnecting Google")
        db.delete(identity)
        auth_events.record(
            db, auth_events.GOOGLE_UNLINKED, user_id=current_user.id, request=request
        )
        db.commit()
    return _status(current_user, db)
