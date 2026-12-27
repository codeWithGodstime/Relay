import os
import re
from pathlib import Path

from django.core.exceptions import ImproperlyConfigured

BASE_DIR = Path(__file__).resolve().parent.parent.parent

# Test OTP. When set to a 6-digit code, that code passes signup for ANY number and no SMS is
# sent. Leave it empty to turn test mode off. Set it per environment, never in shared code.
TEST_OTP_CODE = os.environ.get("RELAY_TEST_OTP_CODE", "").strip()
if TEST_OTP_CODE and not re.fullmatch(r"\d{6}", TEST_OTP_CODE):
    raise ImproperlyConfigured("RELAY_TEST_OTP_CODE must be exactly 6 digits.")

# TURN server for calls (see docs/turn-setup.md). TURN_HOST is the server name on its certificate. TURN_SECRET is the
# shared secret that coturn's static-auth-secret must match. Set both or neither. Never commit the secret.
TURN_HOST = os.environ.get("RELAY_TURN_HOST", "").strip()
TURN_SECRET = os.environ.get("RELAY_TURN_SECRET", "").strip()
if bool(TURN_HOST) != bool(TURN_SECRET):
    raise ImproperlyConfigured("Set both RELAY_TURN_HOST and RELAY_TURN_SECRET, or neither.")

# Firebase service account file, for the push that wakes a closed app for a call. Leave it unset to send no pushes.
# Never commit the file.
FIREBASE_CREDENTIALS = os.environ.get("RELAY_FIREBASE_CREDENTIALS", "").strip()
if FIREBASE_CREDENTIALS and not Path(FIREBASE_CREDENTIALS).is_file():
    raise ImproperlyConfigured("RELAY_FIREBASE_CREDENTIALS must be the path of the service account file.")

INSTALLED_APPS = [
    # daphne must come first so `runserver` serves HTTP and WebSockets over ASGI.
    "daphne",
    "django.contrib.admin",
    "django.contrib.auth",
    "django.contrib.contenttypes",
    "django.contrib.sessions",
    "django.contrib.messages",
    "django.contrib.staticfiles",
    "rest_framework",
    "channels",
    "chat",
]

MIDDLEWARE = [
    "django.middleware.security.SecurityMiddleware",
    "django.contrib.sessions.middleware.SessionMiddleware",
    "django.middleware.common.CommonMiddleware",
    "django.middleware.csrf.CsrfViewMiddleware",
    "django.contrib.auth.middleware.AuthenticationMiddleware",
    "django.contrib.messages.middleware.MessageMiddleware",
    "django.middleware.clickjacking.XFrameOptionsMiddleware",
]

ROOT_URLCONF = "config.urls"

TEMPLATES = [
    {
        "BACKEND": "django.template.backends.django.DjangoTemplates",
        "DIRS": [],
        "APP_DIRS": True,
        "OPTIONS": {
            "context_processors": [
                "django.template.context_processors.request",
                "django.contrib.auth.context_processors.auth",
                "django.contrib.messages.context_processors.messages",
            ],
        },
    },
]

WSGI_APPLICATION = "config.wsgi.application"
ASGI_APPLICATION = "config.asgi.application"

# Real-time events (messages, typing, new chats) are pushed over WebSockets through this layer.
# The in-memory layer only reaches sockets in the same process. Run one process, or switch to a
# Redis layer (channels-redis) in production before scaling out.
CHANNEL_LAYERS = {"default": {"BACKEND": "channels.layers.InMemoryChannelLayer"}}

DATABASES = {
    "default": {
        "ENGINE": "django.db.backends.sqlite3",
        "NAME": BASE_DIR / "db.sqlite3",
        # Take the write lock when a transaction starts. Otherwise two transactions that read and then write at the
        # same time fail at once with "database is locked", which drops the phone's socket.
        "OPTIONS": {"transaction_mode": "IMMEDIATE"},
    }
}

# In-process cache. It remembers recent password checks, and sent-message ids so a resend is not
# stored twice. A restart clears it.
CACHES = {
    "default": {
        "BACKEND": "django.core.cache.backends.locmem.LocMemCache",
        "OPTIONS": {"MAX_ENTRIES": 10000},
    }
}

# Sign in with the phone number or the account's email address (admin and the API's basic auth).
AUTHENTICATION_BACKENDS = ["chat.backends.PhoneOrEmailBackend"]

AUTH_PASSWORD_VALIDATORS = [
    {"NAME": "django.contrib.auth.password_validation.UserAttributeSimilarityValidator"},
    {"NAME": "django.contrib.auth.password_validation.MinimumLengthValidator"},
    {"NAME": "django.contrib.auth.password_validation.CommonPasswordValidator"},
    {"NAME": "django.contrib.auth.password_validation.NumericPasswordValidator"},
]

LANGUAGE_CODE = "en-ng"
TIME_ZONE = "Africa/Lagos"
USE_I18N = True
USE_TZ = True

STATIC_URL = "static/"
STATIC_ROOT = BASE_DIR / "staticfiles"

DEFAULT_AUTO_FIELD = "django.db.models.BigAutoField"

REST_FRAMEWORK = {
    "DEFAULT_AUTHENTICATION_CLASSES": [
        "rest_framework.authentication.BasicAuthentication",
    ],
    "DEFAULT_PERMISSION_CLASSES": [
        "rest_framework.permissions.IsAuthenticated",
    ],
}
