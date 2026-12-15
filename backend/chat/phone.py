import re

_LOCAL = re.compile(r"^0\d{10}$")
_INTL = re.compile(r"^\+234\d{10}$")


def normalize_ng_phone(raw: str) -> str:
    """Return the +234 form of a Nigerian mobile number, or raise ValueError."""
    compact = re.sub(r"[\s\-()]", "", raw or "")
    if _LOCAL.match(compact):
        return "+234" + compact[1:]
    if _INTL.match(compact):
        return compact
    raise ValueError("Enter a valid Nigerian number, e.g. 0803 123 4567")
