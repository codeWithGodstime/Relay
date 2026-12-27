# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Current state

Git repo at the root. Scaffolded so far:

- `backend/`: Django project with split settings, SQLite3, DRF basic auth, and the `chat` app (register, `me`, conversations, messages). Migrations for `chat` exist.
- `mobile/`: Gradle/Kotlin/Compose skeleton with libsignal-android 0.63.0 and Relay colour tokens. No Gradle wrapper yet and it has not been built (no JDK or Gradle on this machine).
- `design/relay-design-system.md`: design source of truth.

Tests are intentionally not written for either app (user decision).

## Commands

Backend (run from `backend/`, Windows venv at `.venv`):

- Setup: `python -m venv .venv` then `.venv\Scripts\python -m pip install -r requirements.txt`
- Run dev server: `.venv\Scripts\python manage.py runserver` (defaults to `config.settings.local`)
- Migrate: `.venv\Scripts\python manage.py migrate`
- Check: `.venv\Scripts\python manage.py check`
- Production settings need `DJANGO_SECRET_KEY` and `DJANGO_ALLOWED_HOSTS`, and select with `DJANGO_SETTINGS_MODULE=config.settings.production`.

## Mobile backend environment (strict)

- The Android build **requires** an environment: `-PrelayEnv=local` or `-PrelayEnv=render` (or the `RELAY_ENV` variable). `mobile/app/build.gradle.kts` fails the build when it is missing or unknown. There is **no default and no fallback**.
- Environments are defined only in `relayEnvs` in `mobile/app/build.gradle.kts`. Add new ones there and nowhere else.
- `local` = backend on this PC at port 8000, reached from an emulator at `10.0.2.2:8000`. Start the backend first (`runserver` on `0.0.0.0:8000`).
- Before building, installing or launching the app, check that the backend answers on port 8000. If the env is missing or the backend is down, stop and report. Do not install or launch the app.
- The app's build env is baked into the APK. After switching env, rebuild and reinstall the APK on each phone.

## Code style (Python)

- **No private functions.** Do not prefix functions or methods with `_`. Do not add new ones either.
- **Inline single-use code.** If a helper is called from only one place, put its code at that call site. Do not split a block into a function just to name it.
- **Extract only reusable code.** Keep a helper as a normal (non-underscore) function only when several places call it. Two call sites in the same file count as reuse.
- **Thread boundary exception.** The one place a sync callable is needed is `database_sync_to_async(...)` in async code (for example `ChatConsumer.write_to_db`). Keep that as the only wrapper.
- Prefer short, readable functions over clever ones, but do not chase length: a longer straight-line function that reads top to bottom beats several one-use helpers.

## Backend structure

- `config/settings/{base,local,production}.py`: `local` and `production` both import `base`.
- `chat/phone.py`: the only place phone numbers are normalized to `+234` form.
- `chat/presence.py`: who is online (in memory, so one server process) and last seen (`Profile.last_seen_at`).
- `chat/calls.py`: calls in progress and their unacked events, in memory like `presence.py`, so one server process. Call setup is never written to the database; only missed calls are stored.
- `chat/turn.py`: temporary TURN logins for `GET /api/calls/ice/`, valid 12 to 18 hours, made with `RELAY_TURN_SECRET`. One account gets the same username for six hours, and at most three are valid at once, for coturn's `user-quota`.
- `chat/push.py`: the one Firebase request that wakes a phone for a call. Its content is only `{"type": "call"}`. Tokens and responses are never logged.
- Settings `RELAY_TURN_HOST` and `RELAY_TURN_SECRET` (set both or neither, see `docs/turn-setup.md`) and `RELAY_FIREBASE_CREDENTIALS` (path to the Firebase service account file, kept outside the repo; unset means no pushes).
- Contact sync takes SHA-256 hashes of +234 numbers, never the numbers. `hash_phone` (`chat/phone.py`) and `hashPhone` (`PhoneNumber.kt`) must stay the same. Names saved on the phone are never sent; the app shows them over the account's own name.
- Key changes are queued per contact in `IdentityChange` until the contact's phone sends `identity_ack`.
- Server stores libsignal ciphertext only (`Message.ciphertext`). It does not parse message content.
- API is under `/api/`. Basic auth on every endpoint except `register/`, `otp/request/` and `otp/verify/`.
- Registering a number that already has an account moves it to the new phone: the user, chats and contacts stay, the password and keys are replaced. See `docs/e2ee-flow.md` section 6d before changing key or resend code.
- Signup verification: `otp/request/` texts a 6-digit code (stored as an HMAC in `PhoneVerification`, 5 min, 5 tries, 30 s resend wait). `otp/verify/` returns a signed `verification_token`, which `register/` requires. `chat/otp.py` has the logic. Locally the code prints to the runserver console. Production has no SMS sender yet, so signup fails there until one is added.

## Product

Relay is a 1:1 and group messaging app for Nigerian mobile numbers (+234) only. Phone numbers are the identity. Auth is basic auth for the MVP, with a one-time code step in the design (see the design doc's Verify code screen). Messages are end-to-end encrypted with libsignal.

## Architecture

Monorepo with two apps:

- **Backend:** Django, with settings split into `base`, `local`, and `production` modules. SQLite3 is the first database; switching to another database later should only touch `production` settings.
- **Mobile client:** Kotlin app. Screens follow `design/relay-design-system.md` (390 x 844, Inter, the colour tokens listed there, screens 1 to 13).
- **Calls (Android):** `call/CallService.kt` is a foreground service that keeps the process up during a call. Its microphone
  type is added only after the user acts (dials, or taps Answer), never at other times. `call/CallTelecom.kt` registers the
  call with Android telecom for headset, watch and car buttons and audio routes, and falls back to in-app audio without it.
  `ui/call/CallActivity.kt` shows over the lock screen and must never open a chat.
- **One repository per process:** `RelayApplication` holds the one `RelayRepository` and the one `CallManager`. No screen creates either.

Design constraints that affect code:

- **No file uploads** in the current scope. Do not add upload endpoints or media handling.
- **Message types in scope:** replies, reactions, start conversation, and chat. Models and API should be shaped around these.
- **Encryption:** libsignal handles session setup and message encryption on the client. The server relays ciphertext and must not need plaintext to route or store messages.
- **Phone rules:** the 10 digits after `+234` are the national number and do not start with 0 (e.g. `803 123 4567`). Also accept the same 10 digits alone, or a local `0XXXXXXXXXX` form. Store and display in `+234` form. Validation happens in the UI and on the server; the server is the authority.

## Stitch design source

The screens were designed in Stitch (project `12099491652211047995`). The Stitch MCP is configured but was still connecting at setup time. Use the design doc's tokens as the source of truth if Stitch output drifts from them.

## Open decisions

- Which Django REST approach to use (plain Django views with JSON, or Django REST Framework).
- How libsignal is wired in the Kotlin client (library dependency and key storage).
- Monorepo tooling: a single Gradle build for Kotlin plus a Python project for Django, or a root task runner.
