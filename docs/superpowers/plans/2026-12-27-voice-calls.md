# Voice Calls Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** One-to-one encrypted voice calls in Relay that ring even when the app is closed.

**Architecture:** WebRTC carries the audio, direct or through coturn. Call setup travels as libsignal ciphertext over the existing WebSocket, held briefly in memory by one Django process. A content-free Firebase push wakes a closed app, which then fetches the waiting offer.

**Tech Stack:** Django Channels, google-auth 2.63.7, requests 2.34.2, coturn; Kotlin/Compose, `io.github.webrtc-sdk:android:150.7871.10`, `androidx.core:core-telecom:1.1.0`, `com.google.firebase:firebase-messaging:26.0.3`, `com.google.gms.google-services` 4.6.0.

**Spec:** `docs/superpowers/specs/2026-12-27-voice-calls-design.md`

## Global Constraints

- **No automated tests in the repo** (user decision, `CLAUDE.md`). Each task is proved by a throwaway script in the session scratchpad, a build, or a device check. This replaces the TDD steps.
- **Micro commits** (user decision). One small change per commit, in the order listed under each task. Stage files by path. Never stage `demo/`, `db.sqlite3`, or the Firebase service account file. Work on the current branch. Do not push unless asked.
- Python: no `_`-prefixed functions, inline single-use code, `database_sync_to_async` only at the thread boundary (`CLAUDE.md`).
- No unencrypted fallback for `offer`, `answer`, `ice`, `update`. Never log ciphertext, SDP, network addresses, or tokens.
- Ring time 45 s on the phone, 60 s on the server. Call cap 4 h. Lost connection ends a call after 20 s. At most 6 offers a minute per account. Ciphertext at most 64,000 characters. TURN login valid 12 h. Push lifetime 45 s.
- Android builds need `-PrelayEnv=local` or another named environment. minSdk 26, targetSdk 37. 64-bit native libraries (arm64-v8a, x86_64) must be 16 KB aligned, in the ELF file and in the APK. 32-bit ones may be 4 KB: Android uses 16 KB pages on 64-bit devices only.
- Before installing or launching the app, check that the backend answers.

## Review Focus

1. **A cancelled call must stop ringing**, even if the called phone's socket dropped at that moment. Task 2 check 7, Task 11 step 5.
2. **A repeated send after a lost answer** must not ring twice or break the call. Task 2 check 4, Task 9 step 4.
3. **A push that arrives after the call ended** shows a missed call and leaves no stuck notification. Task 12 step 5.
4. **A slow Firebase request** must not hold up messages for everyone. Task 4 check 3.
5. **Answering without microphone permission**, from the lock screen, asks first and never connects a silent call. Task 11 step 6.

## File Map

| File | Responsibility |
|---|---|
| `backend/chat/calls.py` (new) | In-memory call records, event queues, timers |
| `backend/chat/turn.py` (new) | Temporary TURN logins |
| `backend/chat/push.py` (new) | One Firebase request |
| `backend/chat/{models,services,consumers,serializers,views,urls}.py` | `PushToken`, missed calls, the `call` and `call_ack` requests, two endpoints |
| `deploy/coturn/turnserver.conf`, `docs/turn-setup.md` (new) | TURN server template and steps |
| `mobile/.../RelayApplication.kt` (new) | The single repository and call manager |
| `mobile/.../call/CallEvents.kt` (new) | Wire and payload types |
| `mobile/.../call/CallPeer.kt` (new) | WebRTC only; knows nothing of Relay |
| `mobile/.../call/CallManager.kt` (new) | Call state machine |
| `mobile/.../call/CallService.kt`, `CallNotifications.kt` (new) | Foreground service, core-telecom, notifications |
| `mobile/.../call/RelayPushService.kt` (new) | Firebase push and token |
| `mobile/.../ui/call/CallActivity.kt`, `CallScreen.kt` (new) | Call screens |

`mobile/...` means `mobile/app/src/main/java/app/relay`.

---

## Stage 1: Backend

### Task 1: Push token and missed-call storage

**Files:** Modify `backend/chat/models.py`, `services.py`, `serializers.py`, `views.py`, `urls.py`. Create migration `0012_pushtoken.py`.

**Interfaces, produces:**
- `PushToken(user: OneToOne related_name="push_token", token: CharField(max_length=512, blank=True), updated_at)`
- `services.record_missed_call(caller, conversation: Conversation, callee_id: int) -> None`
- `PUT /api/push-token/` with `{"token": str}` (blank allowed), answers 204

- [ ] **Step 1:** Add `PushToken`. The docstring says the row itself means "this app supports calls". Run `makemigrations chat -n pushtoken`; expect one new file and no other changes.
- [ ] **Step 2:** Add the endpoint. The same token held by another account is removed from that account first (one phone, one account).
- [ ] **Step 3:** In `RegisterSerializer.create`, delete the `PushToken` when an account moves to a new phone, beside the key deletes.
- [ ] **Step 4:** Add `record_missed_call`: a `Message` with `kind="missed_call"`, empty ciphertext, sender = caller, and one `MessageDelivery` for the callee only. Set `has_messages`, and call `introduce` when it was the first, as `store_message` does. Do nothing if the conversation or callee is gone.
- [ ] **Step 5:** Extend the `Message.kind` comment with `missed_call`.
- [ ] **Step 6:** Run `manage.py check` and `makemigrations --check --dry-run`. Expected: no issues, no changes.

**Commits:** `Add PushToken model` · `Add push token endpoint` · `Drop the push token when an account moves phones` · `Store missed calls as a server event`

### Task 2: Call events over the socket

**Files:** Create `backend/chat/calls.py`. Modify `backend/chat/consumers.py`, `backend/chat/services.py`.

**Interfaces, consumes:** `record_missed_call`, `check_recipient_key`, `ServiceError`.

**Produces:**

```python
RING_SECONDS = 60; ENDED_KEEP_SECONDS = 60; MAX_CALL_SECONDS = 4 * 60 * 60; MAX_OFFERS_PER_MINUTE = 6

@dataclass
class Call:
    id: str; conversation_id: int
    caller_id: int; callee_id: int
    state: str                       # "ringing", "answered", "ended"
    started: float                   # time.monotonic()
    next_seq: dict[int, int]         # by user id
    unacked: dict[int, list[dict]]   # by user id
    timer: asyncio.Task | None

calls: dict[str, Call] = {}          # changed only from the event loop
async def deliver(call, user_id: int, event: dict) -> None      # adds seq, queues, group_send
async def finish(call, reason: str, by: int | None) -> None     # by=None: the server
def pending_calls(user_id: int) -> list[dict]
def ack_call(user_id: int, call_id: str, seq: int) -> None
```

Wire event to a phone: `{"type": "call", "call_id", "conversation_id", "kind", "seq", "from_phone", "from_name", "age_ms", "ciphertext"?, "reason"?}`. `age_ms` is the call's age when sent, so a late phone rings for only the time left.

Request errors: 400 bad fields, 404 unknown call or not in it, 409 key changed, 410 contact gone, 426 callee has no `PushToken` row, 429 too many offers.

- [ ] **Step 1:** Write `calls.py`. Rules the signatures do not show:
  - `finish` sets `ended`, drops everything still queued for the other side, and queues only `end`. A phone that wakes late therefore never rings, and one that is already ringing always hears the end. Phones ignore an `end` for a call they do not know. Records stay 60 s after ending so an unacked `end` can be repeated, then are deleted.
  - A missed call is recorded when the state was `ringing` and `(by, reason)` is caller or server with any reason, or callee with `busy` or `blocked`. Never for `declined`, `unreadable` or `joined`.
  - The ring timer calls `finish(call, "ended", None)`. On answer it is replaced by the 4 h timer.
- [ ] **Step 2:** Add `call` and `call_ack` to the consumer. Validation: `call_id` parses as a UUID; `kind` is one of `offer ringing answer ice update end`; `reason` only with `end` and from the spec's list; ciphertext required for `offer answer ice update` and refused for the others; `ringing` and `answer` only from the callee, `offer` only from the caller. Database checks run in `write_to_db`; the `calls` dict is touched only on the event loop.
- [ ] **Step 3:** Repeats: an `offer` with a known `call_id`, or an `answer` to an answered call, is acked and does nothing. A new `offer` from a caller ends that caller's previous call.
- [ ] **Step 4:** `resume` sends `pending_calls` after messages. `chat_revoked` finishes that account's calls. Extend the consumer docstring.
- [ ] **Step 5:** Write `check_calls.py` in the scratchpad. It uses `websockets` against daphne on port 8001, with a scratchpad settings module that imports `config.settings.local` and points `DATABASES` at a scratch file. Shorten the timers there by patching `chat.calls` constants. Checks:
  1. offer, ringing, answer, ice, update, end arrive in order with rising `seq`, ciphertext unchanged
  2. callee without a `PushToken`: 426
  3. callee offline: offer arrives after `resume`; caller cancels first instead: no `offer`, only `end`, and one `missed_call`
  4. same offer sent twice: callee gets one
  5. unacked event repeats after reconnect; acked one does not
  6. `declined` and `joined`: no missed call. `busy`: exactly one
  7. callee acks the offer, drops, caller ends, callee reconnects: gets `end`
  8. third person sending to the `call_id`: 404. Group conversation: 400
  9. seventh offer in a minute: 429. Old `recipient_identity_key`: 409
  10. ring timeout: both sides end, one missed call, `calls` is empty after the keep time
  11. the scratch database file contains none of the test ciphertext strings
- [ ] **Step 6:** Run it. Expected: `11 checks passed`.

**Commits:** `Add in-memory call records` · `Relay call events over the socket` · `Repeat unacked call events on resume` · `Limit offers and end calls of revoked accounts`

### Task 3: TURN logins and server template

**Files:** Create `backend/chat/turn.py`, `deploy/coturn/turnserver.conf`, `docs/turn-setup.md`. Modify `backend/config/settings/base.py`, `views.py`, `urls.py`.

**Interfaces, produces:** `ice_servers() -> list[dict]`; `GET /api/calls/ice/` answers `{"ice_servers": [{"urls": [...], "username", "credential"}]}`, or an empty list when TURN is not set. Settings `TURN_HOST`, `TURN_SECRET` from `RELAY_TURN_HOST`, `RELAY_TURN_SECRET`; only one set raises `ImproperlyConfigured`.

- [ ] **Step 1:** Username is `<unix expiry>:<16 random hex>`. Credential is `base64(HMAC-SHA1(secret, username))`, which is what coturn's `use-auth-secret` expects. URLs: `stun:HOST:3478`, `turn:HOST:3478?transport=udp`, `turn:HOST:3478?transport=tcp`, `turns:HOST:5349?transport=tcp`.
- [ ] **Step 2:** Template: `use-auth-secret`, `static-auth-secret=REPLACE_ME`, `realm`, `fingerprint`, ports 3478 and 5349, `min-port=49152`, `max-port=49999`, `total-quota=200`, `max-bps=64000`, `no-multicast-peers`, `no-cli`, certificate paths, and `denied-peer-ip` for `0.0.0.0/8`, `10/8`, `100.64/10`, `127/8`, `169.254/16`, `172.16/12`, `192.168/16`, `::1`, `fc00::/7`, `fe80::/10`, all written as first-last ranges. Then `allowed-peer-ip` for the droplet's own public address, so two relayed phones can reach each other.
- [ ] **Step 3:** `docs/turn-setup.md`: install, firewall ports, secret generated on the server with `openssl rand -hex 32`, certificate copy on renewal, matching environment variable on each backend.
- [ ] **Step 4:** Check: the endpoint needs sign-in, and a hand-computed HMAC matches.
- [ ] **Step 5 (needs the user):** Set it up on the droplet, by the user or by us with their go-ahead. Prove it with `turnutils_uclient` using a login from the endpoint. Expected: no lost packets. A wrong password is refused, and a peer address of `127.0.0.1` is refused.

**Commits:** `Add temporary TURN logins` · `Add coturn template and setup steps`

### Task 4: Firebase push

**Files:** Create `backend/chat/push.py`. Modify `requirements.txt`, `base.py`, `calls.py` or `consumers.py` where the offer is accepted.

**Interfaces, produces:** `send_call_push(token: str) -> bool` (blocking; `False` means the token is no longer registered). Setting `FIREBASE_CREDENTIALS` from `RELAY_FIREBASE_CREDENTIALS` (a file path; a missing file raises `ImproperlyConfigured`).

- [ ] **Step 1:** POST to `https://fcm.googleapis.com/v1/projects/<project_id>/messages:send` with `{"message": {"token", "data": {"type": "call"}, "android": {"priority": "HIGH", "ttl": "45s"}}}`, timeout 10 s. A 404 with `UNREGISTERED` returns `False`. Other failures log the status code only.
- [ ] **Step 2:** On each accepted new offer, start a background task and keep a reference to it. **Read the token with `database_sync_to_async`, send with `asyncio.to_thread`, blank the token with `database_sync_to_async`.** Sending inside `database_sync_to_async` would block the one database thread everyone shares.
- [ ] **Step 3:** Not configured: one warning at the first offer; the call continues.
- [ ] **Step 4:** Check with a fake sender: (1) the payload has exactly the fields above, (2) `False` blanks the token, (3) with a 5 s sleep in the sender, another account's message is acked in under 1 s, (4) unset credentials still deliver the offer.

**Commits:** `Add Firebase sender` · `Wake the called phone on each offer`

---

## Stage 2: Calls while the app is open

### Task 5: One repository per process

**Files:** Create `mobile/.../RelayApplication.kt`. Modify `AndroidManifest.xml`, `ui/RelayApp.kt`, `data/api/RealtimeClient.kt`.

**Interfaces, produces:** `class RelayApplication : Application() { val repository: RelayRepository by lazy }`; `RealtimeClient.connect(owner: String)`, `disconnect(owner: String)`, `disconnectAll()`; constants `OWNER_APP = "app"`, `OWNER_CALL = "call"`.

- [ ] **Step 1:** Add the class and `android:name`. `RelayApp` takes its repository from it.
- [ ] **Step 2:** `wanted` becomes "the owner set is not empty". `MainShell` uses `OWNER_APP`. `deleteAccount` uses `disconnectAll()`.
- [ ] **Step 3:** Build: `.\gradlew.bat :app:assembleDebug -PrelayEnv=local` from `mobile/`. Then on an emulator: messages both ways, rotate the screen, sign up fresh, delete account.

**Commits:** `Keep one repository for the whole app process` · `Let the app and calls share the socket`

### Task 6: Call events on the phone

**Files:** Create `mobile/.../call/CallEvents.kt`. Modify `RealtimeClient.kt`, `RelayApi.kt`, `RelayRepository.kt`.

**Interfaces, produces:**

```kotlin
data class CallEvent(val callId: String, val conversationId: Long, val kind: String, val seq: Int,
    val fromPhone: String, val fromName: String, val ageMs: Long, val ciphertext: String, val reason: String)
data class IceServer(val urls: List<String>, val username: String, val credential: String)
/** Encrypted JSON: call_id, kind, n, and "sdp", "candidates" or "restart". */
data class CallPayload(val callId: String, val kind: String, val n: Int, val body: JSONObject)

// RealtimeClient constructor gains: onCall: (CallEvent) -> Unit
// RelayRepository:
var onCall: (CallEvent) -> Unit
fun sendCall(conversationId: Long, callId: String, kind: String, peerPhone: String, payload: CallPayload?, reason: String? = null)
fun openCall(event: CallEvent): CallPayload?      // null: cannot be decrypted, or does not match call_id and kind
fun ackCall(callId: String, seq: Int)
fun iceServers(): List<IceServer>
fun isSaved(phone: String): Boolean
fun nameFor(phone: String, fallback: String): String
fun callBlocked(phone: String): Boolean           // verified contact with a pending key
fun rebuildSession(phone: String)
fun uploadPushToken(token: String)
```

- [ ] **Step 1:** Call events go to `onCall` only, not to `events`, whose buffer can drop items.
- [ ] **Step 2:** `sendCall` uses `sendEncrypted`, so the 409 retry is shared. No REST fallback.
- [ ] **Step 3:** After keys are published in `MainShell`, upload an empty push token. This marks the app as able to take calls until Task 12 supplies a real one. A later empty upload must not replace a real token, so remove this call in Task 12.
- [ ] **Step 4:** Build passes.

**Commits:** `Parse and ack call events` · `Encrypt call setup with the Signal session` · `Tell the server this app supports calls`

### Task 7: Call lines in the chat

**Files:** Modify `LocalStore.kt` (version 4), `RelayRepository.kt`, `SampleData.kt`, `ConversationScreen.kt`.

**Interfaces, produces:** `StoredMessage.kind: String = "message"`; `MessagePreview.callNote: Boolean`; `RelayRepository.addCallLine(conversationId: Long, outgoing: Boolean, text: String)`.

- [ ] **Step 1:** Version 4: `ALTER TABLE messages ADD COLUMN kind TEXT NOT NULL DEFAULT 'message'`, and the column in `onCreate`. Call lines use `kind = "call"`, a negative id from `newLocalId()`, `localId = null`, state `SENT`, and the display text in `text`.
- [ ] **Step 2:** `storeMessage` handles `missed_call` before decrypting: text "Missed voice call", `seen = false`, server id as the id, so repeats are ignored.
- [ ] **Step 3:** Texts: "Voice call, 35 sec" under a minute, else "Voice call, 4 min" (rounded down); "No answer"; "Declined"; "Missed voice call". `buildRows` shows them as a centred line with a phone icon. They do not group with bubbles and cannot be reacted to or replied to.
- [ ] **Step 4:** Upgrade check: install the previous build, send messages, install this one. History is intact.

**Commits:** `Add a kind column to stored messages` · `Store missed calls on the phone` · `Show call lines in the chat`

### Task 8: WebRTC wrapper

**Files:** Create `mobile/.../call/CallPeer.kt`. Modify `gradle/libs.versions.toml`, `app/build.gradle.kts`, `proguard-rules.pro`, `AndroidManifest.xml` (`RECORD_AUDIO`, `MODIFY_AUDIO_SETTINGS`).

**Interfaces, produces:**

```kotlin
class CallPeer(context: Context, iceServers: List<IceServer>, relayOnly: Boolean, listener: Listener) {
    interface Listener {
        fun onCandidates(batch: JSONArray)          // batched every 200 ms
        fun onConnected(); fun onDisconnected(); fun onFailed()
    }
    suspend fun createOffer(iceRestart: Boolean = false): String
    suspend fun acceptOffer(sdp: String): String    // returns the answer
    suspend fun acceptAnswer(sdp: String)
    fun addCandidates(batch: JSONArray)             // held until the remote description is set
    fun setMuted(muted: Boolean); fun setHeld(held: Boolean)
    fun close()
}
fun withCallAudio(sdp: String): String
```

- [ ] **Step 1:** Add the library. Confirm its classes are in `org.webrtc`, and check every `libjingle_peerconnection_so.so` with the NDK's `llvm-readelf -l`: `LOAD` alignment must be `0x4000` for `arm64-v8a` and `x86_64`; `0x1000` is accepted for `armeabi-v7a` and `x86`, as with libsignal. **If a 64-bit one fails, stop and report** before writing more code. After the build, confirm the zip alignment too: `zipalign -c -P 16 -v 4 <apk>`.
- [ ] **Step 2:** `withCallAudio` finds the Opus payload type and sets `cbr=1;usedtx=0;useinbandfec=1;maxaveragebitrate=24000` in its `fmtp` line, replacing existing values. Apply it to local and remote descriptions.
- [ ] **Step 3:** Configuration: Unified Plan, max-bundle, `GATHER_CONTINUALLY`, `RELAY` when `relayOnly` else `ALL`, one audio track, no video. One factory per process.
- [ ] **Step 4:** Keep `org.webrtc.**` from the shrinker.
- [ ] **Step 5:** Check with a temporary debug button: two `CallPeer`s in one process connect, and `getStats` shows a DTLS cipher and audio packets of constant size. Remove the button.

**Commits:** `Add the WebRTC library` · `Wrap WebRTC in CallPeer` · `Use constant bitrate call audio`

### Task 9: Call state machine

**Files:** Create `mobile/.../call/CallManager.kt`. Modify `RelayApplication.kt`.

**Interfaces, consumes:** Tasks 6 to 8. **Produces:**

```kotlin
enum class CallPhase { Dialing, RingingOut, Incoming, Connecting, Active, Reconnecting, Ended }
data class CallUi(val callId: String, val name: String, val phone: String, val initials: String, val phase: CallPhase,
    val outgoing: Boolean, val connectedAtMs: Long?, val muted: Boolean, val message: String?)

class CallManager(context: Context, repo: RelayRepository) {
    val call: StateFlow<CallUi?>
    fun dial(conversationId: Long, phone: String, name: String)
    fun answer(); fun decline(); fun hangUp()
    fun toggleMute(); fun setHeld(held: Boolean)
    fun busyBySystem()                     // Android refused the call
}
```

- [ ] **Step 1:** Everything runs on one lane (`Dispatchers.IO.limitedParallelism(1)`), fed by a channel. Sending has its own ordered lane that retries while offline until the call ends, so a slow request never delays hanging up. Ack each event after handling it. Skip a `(callId, seq)` already handled, before decrypting.
- [ ] **Step 2:** Outgoing: `callBlocked` check, `iceServers()`, `CallPeer` with `relayOnly = !isSaved(phone)`, offer, candidates. Stop at 45 s with "No answer".
- [ ] **Step 3:** Incoming: decrypt the offer; `unreadable` when that fails; `blocked` when `callBlocked`; `busy` when another call exists; otherwise `ringing` and phase `Incoming` for 45 s minus `ageMs`. **Create no `CallPeer` before `answer()`**; hold early candidates.
- [ ] **Step 4:** Payload rules: a payload whose `n` was already seen is dropped. Only the caller makes restart offers. The called phone asks with `update` and `{"restart": true}`. This avoids both sides offering at once.
- [ ] **Step 5:** Both dialling each other: the call from the lower phone number wins. The higher one sends `end` with `joined` for its own call and answers the incoming one without asking. The lower one ignores the incoming offer.
- [ ] **Step 6:** On `unreadable`, call `rebuildSession` and dial once more with a new id. A second failure ends with "Couldn't connect. Try again."
- [ ] **Step 7:** Restart on a default network change, or 3 s after `onDisconnected`, or on `onFailed`. End after 20 s without recovery.
- [ ] **Step 8:** On end: close the peer, write the call line (none for unanswered incoming; the server sends that, but "Declined" when this phone declined), hold `Ended` with its message for 2 s, then null. Messages follow the spec's table; error 426 gives "<name> needs to update Relay to receive calls."; TURN missing with `relayOnly` gives "Calls aren't available right now."
- [ ] **Step 9:** Build passes. Behaviour is checked in Task 11.

**Commits:** `Add the outgoing call flow` · `Add the incoming call flow` · `Join calls made at the same time` · `Recover a call after a network change` · `Record each call in the chat`

### Task 10: Service, notifications and system calls

**Files:** Create `CallService.kt`, `CallNotifications.kt`. Modify `AndroidManifest.xml`, `app/build.gradle.kts`, `CallManager.kt`.

**Interfaces, produces:** `CallService.start(context: Context, checking: Boolean)`; `CallManager.audioRoutes: StateFlow<List<AudioRoute>>`, `fun chooseRoute(route: AudioRoute)`; channels `calls_incoming`, `calls_ongoing`, `calls_missed`.

- [ ] **Step 1:** Manifest: `MANAGE_OWN_CALLS`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_PHONE_CALL`, `FOREGROUND_SERVICE_MICROPHONE`, `POST_NOTIFICATIONS`, `USE_FULL_SCREEN_INTENT`, `VIBRATE`. Service type `phoneCall|microphone`, not exported.
- [ ] **Step 2:** Start with type `phoneCall`. Add `microphone` only once the user has answered or dialled from a visible screen; adding it from the background throws `SecurityException`.
- [ ] **Step 3:** Register with core-telecom once, then `addCall` per call, with a `CallStyle` notification within 5 s. Map `onAnswer`, `onDisconnect`, `onSetActive`, `onSetInactive` to `answer`, `hangUp`, `setHeld(false)`, `setHeld(true)`; each must return within 5 s. If `addCall` throws: `busy` for an incoming call, "Couldn't start the call." for an outgoing one.
- [ ] **Step 4:** Incoming: high-importance channel with the phone's ringtone, repeating, full-screen intent. **Answer opens `CallActivity` directly**, so the microphone is allowed. Decline goes to the service. Ongoing: timer and End.
- [ ] **Step 5:** The service holds `OWNER_CALL` on the socket and stops itself when the call is null.
- [ ] **Step 6:** Build passes, and lint reports no missing foreground type or permission.

**Commits:** `Add call notifications` · `Run calls in a foreground service` · `Register calls with Android`

### Task 11: Call screens

**Files:** Create `CallActivity.kt`, `CallScreen.kt`. Modify `ConversationScreen.kt`, `RelayApp.kt`, `AndroidManifest.xml`.

**Interfaces, produces:** `CallScreen(call: CallUi, routes: List<AudioRoute>, onAnswer, onDecline, onHangUp, onToggleMute, onChooseRoute)`; `ConversationScreen` gains `onCall: (() -> Unit)?` (null in groups).

- [ ] **Step 1:** Layout from the spec's sketch, with existing tokens, `InitialsAvatar`, `RelayIconButton`, 48 dp targets and spoken labels. Unsaved callers show their number under the name.
- [ ] **Step 2:** `CallActivity`: `showWhenLocked`, `turnScreenOn`, `singleTask`, proximity screen-off on the earpiece, finishes when the call is null. Nothing in it opens a chat.
- [ ] **Step 3:** Phone icon in the chat's top bar. Ask for the microphone at the first call. Refused: a line saying why, with a link to the app's settings.
- [ ] **Step 4:** Speaker button switches between earpiece and speaker, and opens a list when a headset is connected.
- [ ] **Step 5:** Device check on two phones with Relay open, on different networks: answer, decline, no answer, cancel while ringing (also with the called phone in flight mode for 5 s as the caller cancels), busy, both dialling at once, mute, speaker, leave and return, headset, incoming normal call.
- [ ] **Step 6:** Answer from the lock screen with no microphone permission: it asks, then connects with sound; refusing ends as declined.
- [ ] **Step 7:** Wi-Fi to mobile data and back: audio returns within 20 s. An unsaved number: `getStats` shows a `relay` candidate only.

**Commits:** `Add the call screen` · `Show calls over the lock screen` · `Add the call button to chats` · `Ask for the microphone before a call`

---

## Stage 3: Ringing when closed

### Task 12: Push wake-up

**Needs the user:** `mobile/app/google-services.json`, and the service account file on the server.

**Files:** Create `RelayPushService.kt`. Modify both `build.gradle.kts` files, `libs.versions.toml`, `AndroidManifest.xml`, `RelayApp.kt`, `CallService.kt`.

- [ ] **Step 1:** Add the plugin and `firebase-messaging`, without Analytics. A missing JSON file fails the build, like a missing `relayEnv`.
- [ ] **Step 2:** Upload the real token after keys are published and in `onNewToken`. No Google services: upload an empty one. Remove Task 6's empty upload.
- [ ] **Step 3:** `onMessageReceived`: ignore when signed out or a call exists. Only when `priority` is `PRIORITY_HIGH`, start `CallService` with `checking = true` at once and show "Checking for calls". At normal priority, or if the start is refused, connect the socket for the time allowed so a missed call can still be shown.
- [ ] **Step 4:** While checking, wait for `resume` to finish (needs its ack exposed: `RealtimeEvent.CaughtUp`, added to the `when` in `ConversationHost`). An offer: ring. None: show any missed call and stop. Stop after 20 s in every case.
- [ ] **Step 5:** Device check: background, swiped away, locked and idle for an hour (`adb shell dumpsys deviceidle force-idle`), caller cancels before the phone wakes, phone off then on. Missed calls appear once and no notification is stuck.

**Commits:** `Add Firebase messaging` · `Upload the push token` · `Ring when Relay is closed` · `Notify about missed calls`

### Task 13: Permissions and settings

**Files:** Modify `RelayApp.kt`, `SettingsScreen.kt`.

- [ ] **Step 1:** After the main screen opens, ask once for notifications, with one line first: "So you know when someone calls or you miss a call."
- [ ] **Step 2:** A "Calls" row in Settings, shown only when notifications are off or `canUseFullScreenIntent()` is false (Android 14 and later). It opens the matching system page and refreshes on return.
- [ ] **Step 3:** Check with each permission off: a call still shows what Android allows, and nothing crashes.

**Commits:** `Ask for notifications` · `Show call permission problems in Settings`

### Task 14: Docs and release check

- [ ] **Step 1:** `docs/e2ee-flow.md`: a calls section, and the server, TURN and Google visibility in section 7. `design/relay-design-system.md`: call screens and the top-bar icon. `CLAUDE.md`: `calls.py`, `turn.py`, `push.py`, new settings, one repository per process.
- [ ] **Step 2:** Release build. Repeat one call, one closed-app ring, and the 16 KB check on the 64-bit merged libraries and the APK (same rule as Task 8 step 1).
- [ ] **Step 3:** Run the rest of the spec's section 7, including one Tecno, Infinix or itel phone, and a changed security code for a verified and an unverified contact. Report anything not tested.

**Commits:** `Document voice calls` · `Update the design system for calls` · `Update CLAUDE.md for calls`

## What blocks what

- Tasks 1 to 11 need no Firebase. Tasks 3 step 5 and 11 need the TURN server.
- Task 12 needs both Firebase files. Tasks 11, 12 and 14 need two real phones.
- Deploying the backend and changing the droplet each need the user's go-ahead at that point.
