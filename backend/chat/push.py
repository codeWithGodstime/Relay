"""
The one Firebase request: a push with no content that wakes the app for a call. Tokens, response bodies and the
service account are never logged.
"""

import functools
import logging
import threading

import requests
from django.conf import settings
from google.auth.transport.requests import Request
from google.oauth2 import service_account

logger = logging.getLogger(__name__)

SCOPES = ["https://www.googleapis.com/auth/firebase.messaging"]
TIMEOUT_SECONDS = 10

# Loaded at the first send and shared by the threads that send, so only one of them loads or refreshes it at a time.
credentials = None
credentials_lock = threading.Lock()


def send_call_push(token: str) -> bool:
    """
    Blocks, so call it on a worker thread. False means Firebase no longer knows this token. Every other failure is
    logged and returns True, so a good token is not thrown away.
    """
    global credentials
    try:
        with credentials_lock:
            if credentials is None:
                credentials = service_account.Credentials.from_service_account_file(
                    settings.FIREBASE_CREDENTIALS, scopes=SCOPES
                )
            if not credentials.valid:
                # Without this the token request may wait 120 s.
                credentials.refresh(functools.partial(Request(), timeout=TIMEOUT_SECONDS))
            access_token = credentials.token
        response = requests.post(
            f"https://fcm.googleapis.com/v1/projects/{credentials.project_id}/messages:send",
            json={"message": {"token": token, "data": {"type": "call"}, "android": {"priority": "HIGH", "ttl": "45s"}}},
            headers={"Authorization": f"Bearer {access_token}"},
            timeout=TIMEOUT_SECONDS,
        )
    except Exception as exc:
        # Only the class name: the message and traceback can hold the token or the credentials.
        logger.warning("Could not send a call push: %s", type(exc).__name__)
        return True
    if response.ok:
        return True
    if response.status_code == 404:
        try:
            if any(detail.get("errorCode") == "UNREGISTERED" for detail in response.json()["error"]["details"]):
                return False
        except (AttributeError, KeyError, TypeError, ValueError):
            pass  # Not Firebase's error shape, so it says nothing about the token.
    logger.warning("Firebase refused a call push: HTTP %s", response.status_code)
    return True
