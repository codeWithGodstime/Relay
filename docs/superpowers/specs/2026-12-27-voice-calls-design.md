# Voice calls: design

Status: approved 2026-12-27. Date: 2026-12-27.

## 1. What we are building

One-to-one voice calls in Relay, end-to-end encrypted, that ring even when the app is closed.

**Why (my reading):** Relay's promise is that only the two people can read a chat. Calls should keep the same promise,
under the same security code.

**Goals**

- Tap the phone icon in a one-to-one chat and talk.
- The other phone rings when Relay is open, in the background, closed, or the phone is locked.
- The server and the TURN relay cannot hear the call. A contact's security code covers calls as well as messages.
- A call survives a switch between Wi-Fi and mobile data.

**Not in this version:** group calls, video, call recording, more than one phone per account, push notifications for
messages, blocking people.

**It has failed if:** a call connects without the encrypted setup, if caller names reach Google, or if calls only
work while both people have the app open.

## 2. Approaches

| Approach | Trade-off |
|---|---|
| **A. WebRTC, with call setup encrypted by libsignal (picked by the user)** | Private, and WebRTC handles echo, jitter and weak networks. One-to-one only. |
| B. A plus our own encryption of each audio frame | Needed only when a media server sits in the middle (group calls). Adds little one-to-one. |
| C. Our own audio over the WebSocket, encrypted with libsignal | No TURN server, but delay and gaps on mobile data, and we would build all audio handling. |

## 3. What the user sees

```
 Chat top bar              Calling                  Incoming (also on lock screen)

 <- (AO) Amaka   [phone]        (AO)                       (AO)
         Online                Amaka                      Amaka
                              Ringing...            Relay voice call
                         Encrypted end to end

                        [mute] [end] [speaker]      [Decline]   [Answer]
```

- The phone icon shows only in one-to-one chats. The first call asks for the microphone.
- Status line: "Calling...", "Ringing...", "Connecting...", then a timer. "Reconnecting..." when the network drops.
- Colours, type and motion come from `design/relay-design-system.md`. End and Decline use `error`, Answer uses `primary`.
- Leaving the call screen keeps the call going. A notification with a timer returns to it.
- Each call leaves a line in the chat: "Voice call, 4 min", "Missed voice call", "No answer" or "Declined".
- A missed call also shows a notification.

| Situation | What happens |
|---|---|
| No answer | Stops after 45 seconds. Caller sees "No answer". |
| Other person is on a call | Caller sees "On another call". The other person gets a missed call. |
| Both call each other at once | They are joined into one call (rule in 4.3). |
| Contact has an app version without calls | "Amaka needs to update Relay to receive calls." |
| Verified contact whose security code changed | The call is refused until the new code is accepted, as with messages. An incoming one becomes a missed call. |
| Microphone refused | The call does not start or is not answered. The screen says why and links to settings. |
| Caller has no internet | "Can't reach Relay. Check your connection." |

Anyone who can message you can call you. That matches messages today.

## 4. How it works

### 4.1 Encryption

- WebRTC makes a new certificate for every call and encrypts audio with DTLS-SRTP. The keys exist only on the phones.
- The certificate's fingerprint is inside the call setup (offer and answer). Those are encrypted with the existing
  libsignal session (`E2eeClient.encrypt` / `decrypt`), so the server can neither read nor swap them.
- The encrypted text is JSON holding `call_id`, `kind` and the data. The receiver drops the event if either differs
  from the values the server sent alongside it.
- There is no unencrypted fallback. If encryption fails, there is no call.
- Audio is Opus at a constant bitrate (`cbr=1`, no DTX, FEC on, about 24 kbps). Variable bitrate can leak speech patterns
  through packet sizes. Estimated use, with packet overhead, is about 0.7 MB a minute, both directions together.

**Still visible to the server:** who calls whom, when, for roughly how long, and whether it was answered. The TURN relay
sees both IP addresses and the amount of traffic. Google sees that a phone was woken, and when.

**Limit, as with messages:** for a contact whose code was never compared, whoever controls the server could present
their own key. Comparing security codes closes this.

### 4.2 Direct or relayed

Each phone decides for itself:

- The other person is saved in this phone's address book: connect directly when possible, else through TURN.
- Not saved, or no contacts permission: TURN only, so the other person never learns this phone's IP address.

The called phone looks up its own addresses while it rings, from the STUN and TURN server only, so that an answered call
connects sooner. It sends the caller nothing about them until the user answers, so ringing reveals nothing to the caller.

### 4.3 Call events on the existing WebSocket

New request `call`: `{conversation_id, call_id, kind, ciphertext?, recipient_identity_key?, reason?}`. `call_id` is a random
UUID from the caller's phone.

| Kind | From | Encrypted content |
|---|---|---|
| `offer` | caller | WebRTC offer |
| `ringing` | called phone | none |
| `answer` | called phone | WebRTC answer |
| `ice` | both | a batch of network addresses |
| `update` | both | new offer or answer after a network change |
| `end` | both | none; `reason` is in the clear |

- `reason` is one of `ended`, `declined`, `busy`, `unreadable`, `blocked`, `joined`.
- Encrypted kinds carry `recipient_identity_key`. A 409 is handled as for messages: fetch the new key and send once more.
- Every event to a phone has a `seq`. The phone answers `call_ack {call_id, seq}`. Unacked events are sent again after
  `resume`, and the phone skips a `seq` it has handled before it tries to decrypt.
- `unreadable`: the caller rebuilds the session and tries once more with a new `call_id`.
- **Both call at once:** the call from the lower phone number wins. The other phone drops its own call
  (`joined`) and answers.
- Server checks: sender is in the conversation, it is one-to-one, the sender is in that call, ciphertext is at most
  64,000 characters, and at most 6 offers a minute from one account.

### 4.4 Backend

- **`chat/calls.py`** (new): a short-lived record of each call (never audio), in memory like `presence.py`, so still one server process. It holds the two people,
  the state and unacked events. **No call setup is written to the database.**
- A call is removed on `end`, 60 seconds after an unanswered offer, or after 4 hours. A new offer from the same caller
  ends their previous call.
- The 60-second limit is a backup for a caller that vanished. Normally the caller's phone ends the call at 45 seconds.
- **Missed calls:** when a call ends unanswered by cancel, timeout, `busy` or `blocked`, the server stores a `Message` with
  `kind="missed_call"` and no ciphertext, owed only to the called person. This reuses the `key_changed` path, so a phone that
  was off still gets it. Only the server creates missed calls, so there are no duplicates. `declined`, `unreadable` and
  `joined` create none.
- A first call in a new chat makes the chat visible to the other person, as a first message does.
- **`PushToken`** (new model, one row per account): `user`, `token`, `updated_at`. `PUT /api/push-token/` sets it. The token may be
  empty (no Google services); the row itself says "this app supports calls". Moving to a new phone deletes the row.
- **`chat/push.py`** (new): sends through Firebase's HTTP v1 API, off the event loop. The content is only `{"type": "call"}`, high
  priority, 45 second lifetime. A token Firebase reports as unregistered is blanked.
- Every offer sends a push, even when a socket looks open, because Android can freeze a background app without closing it.
  The phone ignores a push for a call it already shows.
- **`GET /api/calls/ice/`**: TURN addresses with a temporary login (HMAC of an expiry time and an account id, valid 12 to 18 hours; the expiry is rounded up to the next six-hour boundary).
- Settings: `RELAY_TURN_HOST`, `RELAY_TURN_SECRET`, `RELAY_FIREBASE_CREDENTIALS` (path to the service account file). When Firebase
  is not set, calls still ring in an open app and the server logs a warning. New Python dependency: `google-auth`, with `requests`.

### 4.5 TURN server

coturn on the DigitalOcean droplet, also used as the STUN server, so no third party sees users' addresses.

- `use-auth-secret` with the shared secret, a total quota, a bandwidth cap, and private address ranges denied as peers.
- Firewall: 3478 UDP and TCP, 5349 TCP (TLS), and 49152 to 49999 UDP.
- The local and Render backends use the same TURN server. Emulators cannot reach each other directly, so local call tests need it.

### 4.6 Android app

**Change needed first:** `RelayRepository` is created inside the `RelayApp` composable and its socket closes with the screen. A push
can arrive with no screen, and two repositories would mean two copies of the encryption state. So:

- `RelayApplication` (new) holds the single `RelayRepository` for the process.
- The socket stays open while either the app or a call needs it, and closes when neither does.

New parts:

| Part | Job |
|---|---|
| `call/CallManager` | The one current call: its state, events in and out, timeouts. |
| `call/CallPeer` | Wraps WebRTC: audio, offer and answer, network addresses, restart after a network change. |
| `call/CallService` | Foreground service (`phoneCall`, plus `microphone` once answered). Owns the notifications. |
| `call/RelayPushService` | Receives the Firebase push and new tokens. |
| `ui/call/CallActivity` | Calling, incoming and in-call screens. Shows over the lock screen, but never gives access to chats. |

Libraries (newest on Maven on 2026-12-27):

- `io.github.webrtc-sdk:android` 150.7871.10. Chosen over Stream's build (1.3.10, last published September 2025) because it is
  updated far more recently, which matters for security fixes.
- `androidx.core:core-telecom` 1.1.0, for headset and car buttons, audio routing, and clashes with normal phone calls.
- `com.google.firebase:firebase-messaging` 26.0.3, with Analytics left out.

**Ringing when closed**

1. The push starts `CallService`, which shows a quiet "Checking for calls" notification at once, as Android requires.
2. The service opens the socket. `resume` brings the waiting offer, which is decrypted on the phone.
3. The phone sends `ringing` and shows the incoming call with the caller's saved name, full screen when locked.
4. Answer opens `CallActivity`. Android allows the microphone only from here, because the user acted.
5. If the call is already over, the missed call arrives in the same `resume` and is shown instead.

**Permissions:** microphone (first call), notifications (once, on the main screen, with a reason), Bluetooth if core-telecom needs it.
Settings gets a "Calls" row when notifications or full-screen calls are off, since Android 14 and later can withhold the latter.

**Phone database:** version 4 adds a `kind` column for call lines. Existing messages are kept.

**During a call:** a lost connection triggers a WebRTC restart sent as `update`. After 20 seconds without recovery the call ends.
Audio does not depend on the server, so a server restart does not cut a call in progress.

## 5. What you need to do

The first two stages below do not need Firebase, so this does not hold up the start.

1. Create a project at console.firebase.google.com. Analytics can stay off.
2. Add an Android app with package name `app.relay`. Save `google-services.json` in `mobile/app/`.
3. Under Project settings, Service accounts, generate a private key. Put that file on the server, outside the repository.
   **It is a secret: do not commit it or paste it into chat.** `google-services.json` is not secret and can be committed.
4. Allow coturn to be installed and the ports in 4.5 opened on the droplet, or do it from the steps I write.

## 6. Order of work

1. **Backend:** call events, missed calls, TURN logins, and coturn.
2. **App, while open:** the single repository, WebRTC, call screens, call lines in the chat.
3. **Ringing when closed:** Firebase, the push service, lock screen, permissions.
4. **Docs:** `docs/e2ee-flow.md`, `design/relay-design-system.md` and `CLAUDE.md`.

## 7. Checking it

No automated tests, following the project's decision. Checked by hand on two real phones, on different networks:

- Ring and answer with the app open, in the background, swiped away, and with the phone locked and idle for an hour.
- Decline, no answer, busy, both calling at once, and a called phone that is switched off.
- Wi-Fi to mobile data during a call; both phones on mobile data; a forced TURN-only call.
- Server log and database: no offer, answer or address in readable form. The push contains only `{"type": "call"}`.
- Changed security code, for a verified and an unverified contact. Bluetooth headset. A normal phone call during a Relay call.
- Release build: WebRTC works after shrinking, and its native library is 16 KB aligned like the others.

## 8. Known limits and risks

- **Force stop:** Android delivers no push to an app the user force-stopped, until it is opened again.
- **Battery savers:** some brands, such as Tecno, Infinix and itel, may stop apps in the background. Test on at least one.
- **No Google services:** those phones ring only while Relay is running.
- **Relayed calls use the droplet's bandwidth**, in and out.
- **To confirm early on a device:** background-start and microphone rules on Android 14 and later. They were read from extracts of
  Google's documentation, because the full pages could not be opened. The same goes for core-telecom's exact permissions.

## 9. Left to the builder

Function names, notification wording, icons, the coturn quota numbers, and how `ice` events are batched.
