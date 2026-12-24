# Relay

Relay is an end-to-end encrypted messaging app for Nigerian mobile numbers (+234). Your phone number is your identity,
and messages are encrypted on the phone with libsignal. The server only passes on ciphertext.

## Demo

[**Watch the demo video**](https://drive.google.com/file/d/1hW8EpT5X3VzwnO0KAC_9zsF6WDA9iJFo/view?usp=sharing) (Google Drive)

## What is in this repo

- `backend/`: Django, Django REST Framework and Channels, with SQLite.
- `mobile/`: Android app in Kotlin and Jetpack Compose (Android 8.0 or later).
- `design/relay-design-system.md`: screens, colours and components.
- `docs/e2ee-flow.md`: how the encryption, key changes and contact discovery work.

## Run the backend

On Windows, from `backend/`:

```powershell
python -m venv .venv
.venv\Scripts\python -m pip install -r requirements.txt
.venv\Scripts\python manage.py migrate
.venv\Scripts\python manage.py runserver 0.0.0.0:8000
```

## Build the Android app

Start the backend first. Then, from `mobile/`:

```powershell
.\gradlew.bat :app:assembleDebug -PrelayEnv=local
```

`relayEnv` is required and has no default. `local` reaches the backend on this PC from an emulator. The other
environments are listed in `mobile/app/build.gradle.kts`. The choice is built into the APK, so rebuild and reinstall
after changing it.
