"""
Temporary TURN logins for calls. coturn with `use-auth-secret` accepts any username of the form `<unix expiry>:<id>`,
and the password is base64(HMAC-SHA1(shared secret, username)). The phone never sees the shared secret, and a login
stops working at its expiry time.

coturn's user-quota counts per username, so one account gets the same username for six hours.
"""

import base64
import hashlib
import hmac
import time

from django.conf import settings

TURN_TTL_SECONDS = 12 * 60 * 60
TURN_USERNAME_SECONDS = 6 * 60 * 60


def ice_servers(user_id: int) -> list[dict]:
    if not settings.TURN_HOST:
        return []
    # The username holds only the expiry and a keyed hash, which cannot be linked to the account without the secret.
    # The expiry is rounded up to the next six-hour boundary, so a login is valid 12 to 18 hours and at most three
    # usernames of one account are valid at once. The label keeps the hash's input apart from the password's,
    # which starts with a digit.
    expiry = (int(time.time()) // TURN_USERNAME_SECONDS + 1) * TURN_USERNAME_SECONDS + TURN_TTL_SECONDS
    account = hmac.new(settings.TURN_SECRET.encode(), f"turn-user-id:{user_id}:{expiry}".encode(), hashlib.sha256)
    username = f"{expiry}:{account.hexdigest()[:16]}"
    digest = hmac.new(settings.TURN_SECRET.encode(), username.encode(), hashlib.sha1).digest()
    host = settings.TURN_HOST
    return [
        {
            "urls": [
                f"stun:{host}:3478",
                f"turn:{host}:3478?transport=udp",
                f"turn:{host}:3478?transport=tcp",
                f"turns:{host}:5349?transport=tcp",
            ],
            "username": username,
            "credential": base64.b64encode(digest).decode(),
        }
    ]
