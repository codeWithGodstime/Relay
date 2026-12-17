import os

from .base import *  # noqa: F401,F403

DEBUG = True

SECRET_KEY = "django-insecure-local-only-change-me"

ALLOWED_HOSTS = ["localhost", "127.0.0.1", "[::1]", "10.0.2.2"] + [
    h.strip() for h in os.environ.get("RELAY_EXTRA_ALLOWED_HOSTS", "").split(",") if h.strip()
]

# Local default test code, so signup works without reading the console. Override with the env var.
TEST_OTP_CODE = os.environ.get("RELAY_TEST_OTP_CODE", "123456").strip()
