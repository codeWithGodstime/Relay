"""
One-time codes for phone signup. The code is random, stored only as an HMAC, and
checked on the server. The verification token returned after a correct code is signed
with Django's signing module and is what `register/` accepts.
"""

import hashlib
import hmac
import logging
import secrets
from datetime import timedelta

from django.conf import settings
from django.core import signing
from django.utils import timezone

from .models import PhoneVerification

CODE_TTL = timedelta(minutes=5)
RESEND_WAIT = timedelta(seconds=30)
MAX_ATTEMPTS = 5
TOKEN_MAX_AGE_SECONDS = 15 * 60
TOKEN_SALT = "chat.phone-verification"

logger = logging.getLogger(__name__)


def hash_code(phone: str, code: str) -> str:
    return hmac.new(settings.SECRET_KEY.encode(), f"{phone}:{code}".encode(), hashlib.sha256).hexdigest()


class ResendTooSoon(Exception):
    pass


def issue_code(phone: str) -> None:
    """Creates a new code for `phone` and sends it. Raises ResendTooSoon if one was sent moments ago."""
    if test_code():
        # Test mode: nothing is sent. The fixed test code is accepted for any number instead.
        logger.warning("Test OTP mode: no code sent to %s", phone)
        return

    now = timezone.now()
    latest = PhoneVerification.objects.filter(phone=phone).first()
    if latest and now - latest.created_at < RESEND_WAIT:
        raise ResendTooSoon()

    PhoneVerification.objects.filter(phone=phone, consumed=False).update(consumed=True)
    code = f"{secrets.randbelow(10**6):06d}"
    PhoneVerification.objects.create(phone=phone, code_hash=hash_code(phone, code))
    send_code(phone, code)


def send_code(phone: str, code: str) -> None:
    """
    Delivers the code. No SMS provider is wired yet: in local development the code is
    printed to the console. Production must set up a sender before signup works there.
    """
    if settings.DEBUG:
        logger.warning("Relay verification code for %s: %s", phone, code)
        print(f"[relay] verification code for {phone}: {code}", flush=True)
        return
    raise RuntimeError("No SMS sender is configured for production.")


def test_code() -> str:
    """The fixed test code, or "" when test mode is off."""
    return getattr(settings, "TEST_OTP_CODE", "") or ""


def check_code(phone: str, code: str) -> bool:
    """True when `code` is the live code for `phone`. A wrong try counts against the code."""
    if test_code() and hmac.compare_digest(test_code(), code):
        return True

    record = PhoneVerification.objects.filter(phone=phone, consumed=False).first()
    if record is None or timezone.now() - record.created_at > CODE_TTL:
        return False
    if record.attempts >= MAX_ATTEMPTS:
        return False
    if hmac.compare_digest(record.code_hash, hash_code(phone, code)):
        record.consumed = True
        record.save(update_fields=["consumed"])
        return True
    record.attempts += 1
    record.save(update_fields=["attempts"])
    return False


def make_token(phone: str) -> str:
    return signing.dumps({"phone": phone}, salt=TOKEN_SALT)


def phone_from_token(token: str) -> str | None:
    try:
        data = signing.loads(token, salt=TOKEN_SALT, max_age=TOKEN_MAX_AGE_SECONDS)
    except signing.BadSignature:
        return None
    return data.get("phone")
