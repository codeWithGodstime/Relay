"""
WebSocket authentication. The phone sends the same HTTP Basic header it uses for the REST API, on the
handshake request. The middleware checks it and stores the user in the scope. Anything else is
anonymous, and the consumer refuses it.
"""

import base64
import binascii

from channels.db import database_sync_to_async
from django.contrib.auth import authenticate
from django.contrib.auth.models import AnonymousUser


@database_sync_to_async
def _user_for(header: bytes):
    try:
        scheme, _, token = header.decode("latin-1").partition(" ")
        if scheme.lower() != "basic":
            return AnonymousUser()
        username, _, password = base64.b64decode(token, validate=True).decode("utf-8").partition(":")
    except (binascii.Error, UnicodeDecodeError, ValueError):
        return AnonymousUser()
    user = authenticate(username=username, password=password)
    return user or AnonymousUser()


class BasicAuthMiddleware:
    def __init__(self, inner):
        self.inner = inner

    async def __call__(self, scope, receive, send):
        header = dict(scope.get("headers", [])).get(b"authorization", b"")
        scope = dict(scope, user=await _user_for(header) if header else AnonymousUser())
        return await self.inner(scope, receive, send)
