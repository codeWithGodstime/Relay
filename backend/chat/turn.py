"""
Temporary TURN logins for calls. coturn with `use-auth-secret` accepts any username of the form `<unix expiry>:<id>`,
and the password is base64(HMAC-SHA1(shared secret, username)). The phone never sees the shared secret, and a login
stops working at its expiry time.
"""

import base64
import hashlib
import hmac
import secrets
import time

from django.conf import settings

TURN_TTL_SECONDS = 12 * 60 * 60


def ice_servers() -> list[dict]:
    if not settings.TURN_HOST:
        return []
    # The username holds only the expiry and a random id. No phone number, user id or other account data.
    username = f"{int(time.time()) + TURN_TTL_SECONDS}:{secrets.token_hex(8)}"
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
