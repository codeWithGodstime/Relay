import hashlib
import re

_LOCAL = re.compile(r"^0\d{10}$")
_BARE = re.compile(r"^[1-9]\d{9}$")
_INTL = re.compile(r"^\+234\d{10}$")


def normalize_ng_phone(raw: str) -> str:
    """
    Return the +234 form of a Nigerian mobile number, or raise ValueError.
    Accepted: +234 followed by 10 digits (the national number, no leading zero), the same
    10 digits alone, or a local 0-prefixed 11-digit number.
    """
    compact = re.sub(r"[\s\-()]", "", raw or "")
    if _LOCAL.match(compact):
        return "+234" + compact[1:]
    if _INTL.match(compact):
        return compact
    if _BARE.match(compact):
        return "+234" + compact
    raise ValueError("Enter a valid Nigerian number, e.g. 803 123 4567")


def hash_phone(phone: str) -> str:
    """
    SHA-256 of the +234 form, as hex. The phone computes the same value for each saved contact (PhoneNumber.kt), so
    contact numbers are matched without being uploaded. There are few enough phone numbers that a hash can be
    guessed by trying them all, so hashes that match nobody are never stored or logged.
    """
    return hashlib.sha256(phone.encode()).hexdigest()
