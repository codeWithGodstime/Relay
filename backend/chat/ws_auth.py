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


class BasicAuthMiddleware:
    def __init__(self, inner):
        self.inner = inner

    async def __call__(self, scope, receive, send):
        user = AnonymousUser()
        header = dict(scope.get("headers", [])).get(b"authorization", b"").decode("latin-1")
        scheme, _, token = header.partition(" ")
        if scheme.lower() == "basic":
            try:
                username, _, password = base64.b64decode(token, validate=True).decode("utf-8").partition(":")
            except (binascii.Error, UnicodeDecodeError, ValueError):
                username = None
            if username is not None:
                # authenticate() reads the database, so it runs in a worker thread.
                user = await database_sync_to_async(authenticate)(username=username, password=password) or user
        scope = dict(scope, user=user)
        return await self.inner(scope, receive, send)
