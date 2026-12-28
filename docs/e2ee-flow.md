# End-to-end encryption: how a message gets from one phone to another

Relay uses the Signal Protocol (libsignal 0.86.5) for 1:1 chats. The server stores and relays
ciphertext. It holds public keys and never a private key, session, or plaintext.

Code:

- Phone: `mobile/app/src/main/java/app/relay/crypto/E2eeClient.kt` (protocol steps),
  `crypto/PersistentSignalStore.kt` (key storage), `data/MessageEnvelope.kt` (wire format),
  `data/PlaintextCache.kt` (decrypted text).
- Server: `backend/chat/views.py` (`SignalIdentityView`, `OneTimePreKeyUploadView`,
  `PreKeyStatusView`, `PreKeyBundleView`, `TypingView`), models `SignalIdentity`, `OneTimePreKey`,
  `TypingState`.
- Calls: phone `mobile/app/src/main/java/app/relay/call/` (`CallManager.kt`, `CallPeer.kt`,
  `CallSender.kt`, `CallEvents.kt`, `CallService.kt`, `CallNotifications.kt` with `CallActionReceiver`, `CallTelecom.kt`),
  and `mobile/app/src/main/java/app/relay/ui/call/` (`CallActivity.kt`, `CallScreen.kt`). Server `backend/chat/calls.py`, `turn.py`, `push.py`.

## 1. The keys each phone makes

Made once per install, on the phone, by `E2eeClient.createIdentity()`:

| Key | Kind | Private part | Public part sent to server | Used for |
|---|---|---|---|---|
| Identity key pair | Long-term, Curve25519 | stays on phone | `identity_key` (33 bytes) | Who you are. Signs the other keys. |
| Registration id | random 14-bit number | n/a | `registration_id` | Names this install. |
| Signed pre-key | medium-term, Curve25519 | stays on phone | `signed_prekey` + signature | Half of the start-of-session key agreement. Signed by the identity key, so a sender can check it. **Rotated about every 7 days** (section 2b). |
| Last-resort Kyber pre-key | post-quantum KEM (Kyber-1024) | stays on phone | `kyber_prekey` + signature | Post-quantum part of the start (PQXDH). Signed by the identity key. |
| One-time pre-keys | Curve25519, many | stays on phone until used | `prekeys` (id + public key) | Gives the first message forward secrecy. Each is used once. |

The signature is `identityPrivate.calculateSignature(publicKeyBytes)`. A sender checks it when
it builds a session. A forged key is refused (verified in the round-trip check below).

## 2. Publishing keys

`E2eeClient.syncKeys()` runs at sign-in and then every 60 seconds (`MainShell`):

1. If there is no local identity, create one (section 1). Identity is written last.
2. `GET keys/status/`. If the server has no identity, or this is a new identity, `PUT keys/identity/`
   sends the identity key, registration id, signed pre-key and Kyber pre-key. The server
   deletes this account's old one-time pre-keys in the same step, because their private halves
   belonged to the old install.
3. Read the status again. If `low` is true (fewer than 20 one-time pre-keys left on the server),
   make `min(100, 200 - remaining)` new one-time pre-keys, store each private half on the phone,
   and `POST keys/prekeys/` with the public halves. The server caps the total at 200.

So the server gets low when peers use up pre-keys, and the phone tops it up on its next check.

## 2b. Rotating the signed pre-key (weekly)

The signed pre-key is replaced about every 7 days (`E2eeClient.rotateSignedPreKeyIfDue`):

1. A new signed pre-key and a new Kyber pre-key are made with the next id. Both are signed by the identity key.
2. `PUT keys/signed-prekey/` replaces the server's copy. The server refuses an id it already had. One-time pre-keys are kept.
3. The server also reports which signed pre-key it holds (`signed_prekey_id` in `keys/status/`). If that
   differs from the phone's newest, the phone uploads again. This recovers an interrupted rotation.
4. Old private keys stay on the phone for 30 days. A message sent before the rotation still opens with
   the old key. After 30 days they are deleted.

Why it matters: if the signed key were never replaced, one leaked copy would be valid for as long as the account existed.

## 2c. The ephemeral ("base") key

Sender-side, during `SessionBuilder.process`, libsignal makes a fresh random key pair for that session. The
public half is the **base key**. It is not published anywhere: it travels only inside the first PreKey
message (`PreKeySignalMessage.getBaseKey()`). Bob combines it with his signed and one-time pre-key private
keys to get the same shared secret Alice got. After the session starts, the ratchet makes new ephemeral
keys with each reply, so each message uses different key material.

Mapping of the key you asked about:

- Identity key: long-term. Never leaves the phone.
- Signed pre-key: rotated weekly. Its public half is on the server.
- One-time pre-key: single use. Deleted from the server when handed out, and from the receiver's phone when used.
- Base key (ephemeral): made per session by the sender. Sent in the first message only.
- Ratchet keys: made as messages go back and forth. Used for each message key.

## 3. Starting a session (sender)

The first time Alice messages Bob, and no session exists yet:

1. Alice `GET keys/bundle/<bob's phone>/`. The server returns Bob's identity key, registration id,
   signed pre-key, Kyber pre-key and one one-time pre-key. It deletes that one-time pre-key, so
   each is handed out once. If none are left, `one_time_prekey` is null and the session still works,
   with less forward secrecy.
2. Alice builds a `PreKeyBundle` from those values and calls
   `SessionBuilder.process(bundle)`. libsignal verifies both signatures, then runs the key agreement
   (X3DH combined with the Kyber KEM, PQXDH). Both sides end up with the same shared secrets.
   Alice saves the session and Bob's identity key (trust on first use).

## 4. Sending a message (Alice's phone)

`E2eeClient.encrypt(bobPhone, text)`:

1. Make sure a session exists (section 3).
2. `SessionCipher.encrypt(textBytes)`. The first message in a session is a PreKey message (type 3).
   It carries Alice's identity key, base key and the ids of the pre-keys she used, so Bob can
   start his side. Later messages are Whisper messages (type 2) and use the Double Ratchet, which
   gives a new message key for each message.
3. Wrap the result in the envelope (`MessageEnvelope.wrap`):

   ```json
   {"v": 1, "type": 3, "body": "<base64 of the libsignal message>"}
   ```

4. `POST conversations/<id>/messages/` with `{"ciphertext": "<that JSON string>"}`. The server
   stores the string as is.
5. Alice caches the plaintext locally (`PlaintextCache`). She cannot decrypt her own ciphertext,
   so this is how her sent messages still show.

## 5. Receiving a message (Bob's phone)

`E2eeClient.decrypt(senderPhone, ciphertext)`, run for each message in the conversation:

1. Parse the envelope and read `type`.
2. If type 3: `PreKeySignalMessage(body)`. `SessionCipher.decrypt` uses Bob's signed pre-key,
   Kyber pre-key and the named one-time pre-key to start his side of the session. It then decrypts.
   After success, Bob deletes that one-time pre-key from his store (`removePreKey`). It was
   single-use.
3. If type 2: `SignalMessage(body)`. `SessionCipher.decrypt` advances the ratchet. It derives the
   key for this message, and keys for any skipped messages are kept in case they arrive late.
4. Store the plaintext in `PlaintextCache`. A message decrypts only once: a second attempt is
   rejected as a duplicate. This is why the chat screen reads from the cache and not by
   decrypting again on each poll.

## 6. Typing indicator

Typing and new messages travel over one WebSocket (section 6b). REST typing calls are a fallback.

- While Alice types, the composer sends `{"type":"typing","conversation_id":n,"active":true}` on the
  socket, at most once every 3 seconds. Sending sends `"active": false`.
- The server pushes `typing` to Bob's socket. Bob shows "typing…" and a bubble for six seconds after
  the last event, or until a "stopped" event arrives.
- The server never echoes a person's own typing back to them.
- Typing state is plain metadata: the server knows who is typing in which conversation. The
  message content is still encrypted.

## 6b. Real-time transport (WebSocket)

- Server: Django Channels, served by daphne (`config/asgi.py`). The socket is `/ws/chat/`.
- Handshake: the same HTTP Basic header as the REST API. A bad login is refused before the socket opens.
- Each account joins its group `user.<id>`. When something changes, the server pushes to every participant's group:
  - `message`: a new message was stored (the phone then reloads the chat and decrypts it).
  - `typing`: someone started or stopped typing.
  - `conversation`: a new conversation includes this account (the chat list reloads).
- REST writes publish the same events, so the socket reflects anything sent over REST.
- Phone: `RealtimeClient` (OkHttp). It reconnects with a delay that doubles up to 30 seconds. Chat
  polling is a fallback at 10 seconds.
- Scaling: the in-memory channel layer reaches only sockets in the same process. Run one process, or
  switch to a Redis channel layer before adding workers.

## 6c. Safety numbers and changed keys

The security code is a 60-digit number made from both identity keys and both phone numbers
(`NumericFingerprintGenerator`, version 2, 5200 iterations). Both phones compute the same number, and it
changes when either key changes.

- **Showing it.** Tap a contact's name in the chat. The screen shows the code in 12 groups of five digits.
- **Verifying.** Optional. The user compares the code in person or on a trusted call, then marks it "The codes
  match". The app stores a copy of the verified key.
- **Key changed, contact not verified.** The new key is used at once and the chat shows a "security code changed" note.
- **Key changed, contact verified.** The new key is kept as *pending*. Their messages can be read, but sending is
  refused until the user accepts the new code on the security screen. Accepting clears the verified mark.
- **Which key counts.** For a verified contact the phone judges each received message by the identity key of the
  libsignal session that decrypted it, not by the key written in the message, which is not authenticated in a pre-key
  message. A session on another key leaves that key pending. A message or reaction is still shown, with the warning. A
  call event is not used at all, readable or not: it ends the current call, and an offer is turned away as `blocked`.
  A later message on a session with the verified key removes the pending mark again.
- **Thread note.** When a key changes, the server stores a `key_changed` event in each one-to-one thread that has messages.
  It has no ciphertext. Both people get it as a delivery, so both phones show the note. The changed account's phone
  says "Your security code changed"; the contact's phone says "<name>'s security code changed".
- **Server.** The server never sees the code or the keys used to make it. Comparing codes is done outside Relay.

## 6d. Moving to a new phone

Registering a number that already has an account keeps the account: same user id, chats and contacts. The new
password signs the old phone out, and the old phone's public keys are deleted. The new phone starts with empty threads,
because history is only on phones. The other person's history is not touched.

- **Sending with an old key.** `send`, `react` and `resend` carry `recipient_identity_key`, the key the text was
  encrypted for. If it is not the recipient's current key the server answers 409 and stores nothing. The phone fetches
  the new keys, encrypts again and sends once more.
- **Messages already waiting for the old phone.** The new phone cannot decrypt them. It shows "Waiting for this
  message", does not ack, and sends `retry`. The server marks the delivery `needs_resend` and sends the sender's phone a
  `resend` event (repeated on connect and when the new keys are published). The sender encrypts its stored copy again
  and answers with `resend`; the message keeps its id and place.
- **Limits.** At most 2 resends for one message. A phone resends only its own messages, up to 30 days old. When the
  sender no longer has the text, the placeholder becomes "[Unreadable message]".
- **Reactions** sent to the old phone are not resent.
- **Contacts' sessions.** When an account's identity key changes (a new install, or a new phone), the server owes each
  one-to-one contact an `identity` event. `PUT keys/identity/` and the move in `register/` both create it. It is stored in
  `IdentityChange` (one row per pair, the newest change only), sent at once when the contact is online, and sent again at
  the start of every `resume` until the contact's phone answers `identity_ack`. So a phone that was offline still gets it.
  On the event the phone drops the session built on the old key (`E2eeClient.forgetSession`) before it opens any later
  message, fetches the new keys, builds a new session, puts messages that failed back in the outbox, and only then
  acks. The event carries the current identity key, so a repeat does not drop a session already built on it. The
  history on the contact's phone is not touched. The 409 check on send stays as a second guard.
- **Verified contacts.** A contact the user verified keeps the verified key. Their new key waits until the user accepts it
  on the security screen. Accepting re-sends the messages that failed.

## 6e. Finding contacts

The phone reads the address book, turns each number into its +234 form and sends only the SHA-256 of it
(`hashPhone`, `POST contacts/sync/` with `{"hashes": [...]}`). The server compares with `Profile.phone_hash` and returns
only the matches. Hashes that match nobody are not stored. Names in the address book never leave the phone: chats,
contacts and notes show the saved name, and only someone who is not saved shows under the name they chose.

The contacts screen is built from the address book and the phone's own copy of the last `GET contacts/` answer, so it
opens without internet. The sync runs in the background when the tab opens, and on the first connect after a failed one.

Limit: there are only about 10 billion possible numbers, so whoever runs the server could work back from a hash to its
number by trying them all. Hashing keeps the address book out of requests, logs and the database; it is not
encryption. Closing that gap needs private set intersection or a secure enclave, as Signal uses.

## 6f. Online and last seen

The phone sends `{"type":"presence","active":true|false}` when the app comes to the front or leaves it. An account is online
while a socket of its is active (`chat/presence.py`, in memory, one process). A closed socket counts as leaving; a phone that
vanishes is noticed when the server's pings go unanswered, in under a minute. The time is stored in `Profile.last_seen_at`.
Only people who share a one-to-one chat with at least one message see each other's presence.

## 6g. Voice calls

Calls are one-to-one only. The audio is WebRTC. Its setup (the offer, the answer and the network
addresses) travels as libsignal ciphertext over the same WebSocket, using the session from section 3 onward.
The server relays that ciphertext and holds it in memory (`backend/chat/calls.py`). Nothing about a call
is written to the database, except the missed-call line below.

Setup events, sent as the `call` request with `conversation_id`, `call_id` (a UUID the caller's phone made) and `kind`:

| Kind | Sent by | Encrypted | What it carries |
|---|---|---|---|
| `offer` | caller | yes | WebRTC offer |
| `ringing` | called phone | no | Sent once the offer is read and the call is shown |
| `answer` | called phone | yes | WebRTC answer |
| `ice` | both | yes | Addresses, batched for about 200 ms |
| `update` | both | yes | New offer or answer after a network change, or a request to restart |
| `end` | both | no | `reason` in the clear: `ended`, `declined`, `busy`, `unreadable`, `blocked` or `joined` |

- **Inside the ciphertext** is JSON with `call_id`, `kind`, a counter `n` (per phone, per call) and the body
  (`sdp`, `candidates`, or `restart`). The receiver reads `call_id` and `kind` from the decrypted text and drops the
  event if either differs from the clear fields the server sent.
- **Repeats.** The server numbers each event to a phone with `seq`. The phone checks `call_id` and `seq` before it
  decrypts, so a repeat is skipped and never decrypted twice (a message decrypts only once, as in section 5). It sends
  `call_ack` after each event, also a skipped one. Unacked events come again on `resume`.
- **Repeated sends.** If a send gets no answer, the phone sends the same event again with the same `call_id` and
  payload counter. A repeated `answer` is acked and does nothing, and so is an `end` for an ended call.
- **Both call at once.** The call from the lower phone number wins. The other phone drops its own call with
  `joined` and answers the winner's offer.
- **Unreadable.** If the called phone cannot decrypt the offer, it sends `end` with `unreadable`, and nothing rings.
  The caller rebuilds its session with that contact and dials once more, under a new `call_id`. A second failure ends
  the call. `unreadable` never creates a missed call.
- **Network change.** When the phone's default network changes, it reconnects its socket and asks for a restart. Only
  the caller makes the new offer (an ICE restart): the called phone sends `update` with `restart`, and the caller
  sends an offer. The called phone answers it. When the connection drops, a restart follows after 3 seconds (at once if
  it fails). If it has not recovered after 20 seconds, the call ends with "Call ended. The connection was lost."
- **Hold.** When Android puts a call on hold, for example for a mobile call, the phone sends and plays no audio and
  shows "On hold" with a Resume button. Resume asks Android's telecom system first, and the call stays held if it
  refuses. Hold is local: the other phone and the server are told nothing.
- **Keys in the call.** WebRTC encrypts the audio with DTLS-SRTP. Each call has its own PeerConnection and certificate,
  and the certificate's fingerprint is in the SDP. The SDP travels only inside the ciphertext, so the server cannot
  swap the fingerprint and listen in. There is no unencrypted fallback: if encryption fails, the call does not start.
- **Direct or relayed.** A contact saved in this phone's address book may connect directly, using STUN and TURN.
  Anyone else (not saved, or no contacts permission) gets relay (TURN) addresses only, and the SDP carries only those, so the
  other person never sees this phone's address. The called phone looks its own addresses up while it rings, from the
  STUN and TURN server only, so that an answered call connects sooner. It sends the caller none of them, and does not
  use the caller's, until the user answers.
- **Audio.** Opus with `cbr=1`, `usedtx=0`, FEC on, and `maxaveragebitrate=24000` (about 24 kbps), set in both the
  offer and the answer. A constant rate keeps packet sizes from showing when someone speaks.
- **Limits.** Ringing lasts 45 seconds on the phone and 60 seconds on the server, which is only a backup for a caller
  that vanished. A call lasts at most 4 hours. Each account may make 6 offers a minute. An encrypted event may be at most
  64,000 characters. A new offer from a caller ends that caller's previous call.
- **Missed calls.** The server stores a `missed_call` event for the called person when a call that was still ringing
  ends by the caller, by the timer, or by a `busy` or `blocked` reason. It is a `Message` with `kind="missed_call"`
  and no ciphertext, delivered only to the called person, in the same way as the `key_changed` note, so a phone that
  was off still gets it. `declined`, `unreadable` and `joined` create none. Each phone also writes a call line in the chat.

Limits:

- **One process.** Call records are in memory, like presence, so the server must run as one process. A restart forgets
  every call in progress, and their setup and `end` events can no longer be relayed. Audio does not go through the
  server, so a call already connected keeps its audio.
- **WebRTC logs.** The WebRTC native library writes its own lines to the phone's system log. They hold ICE passwords,
  ports and shortened addresses, but no SDP. This library version cannot switch that off, even though the Java-side
  logger is silenced.
- **Ringing when closed is not built.** A call rings while Relay's process runs with its socket open, also in the
  background. The server sends a content-free Firebase push (`{"type": "call"}`) when `RELAY_FIREBASE_CREDENTIALS` is
  set, but the phone does not receive it yet, so a call does not ring when the app is closed.
- **Not run on phones.** No call has been tested between two phones yet.
- **First call.** A first call in a new chat makes the chat visible to the called person, as a first message does.

## 7. What the server can and cannot read

It can read: phone numbers, who messages whom and when, message sizes, typing times, when each person
has the app open, and public keys with signatures.

It cannot read: message text, identity or signed private keys, session state, or ratchet keys.
A sender's trust in a key comes from the server: it uses the key the server gives for that number. Whoever controls
the server, or can pass the code step for a number, could present their own key and receive new and undelivered messages.
The contact sees the "security code changed" note, and a verified contact is protected from this.

For calls, the server can also read who calls whom, when, how long the call lasted, whether it was answered, why
it ended, and the missed calls it stored. It sees the size and timing of each call event, but not the offer, the
answer or the addresses, and not the audio.

- **TURN server (coturn on the droplet, also the STUN server).** It sees both phones' IP addresses and ports and the
  traffic of each relayed call. A saved contact's direct call still asks it for addresses over
  STUN, so it sees those too. Its logins carry only an expiry time and a keyed hash of the account id and that expiry, never a phone number or the id itself. Without the TURN secret, which the backend and coturn hold, the hash cannot be linked to an account.
  Relayed audio is DTLS-SRTP encrypted, so it cannot hear the call.
- **Google (Firebase).** It sees that a push went to one phone's token, and when. The push holds only
  `{"type": "call"}`, so it does not see the caller, the number or the call id. The phone side of this is not built yet.

## 8. Known gaps (not built yet)

- **History on a new phone.** No backup or device transfer. A new phone starts empty.
- **Private keys in app storage.** They are plain bytes in SharedPreferences. Move them into the
  Android Keystore before release.
- **One last-resort Kyber key.** Kyber pre-keys are not one-time, and rotate with the signed pre-key. Making them one-time is a later step.
- **Group chats.** Not encrypted. Sending to a group is refused.
- **Multi-device.** One device per account. A new install replaces the identity.
- **Metadata.** The server sees who talks to whom. Sealed sender is not used.
- **Voice calls.** Ringing when the app is closed (the Firebase push on the phone) is not built yet. Calls live in
  one server process and are lost on restart (section 6g).

## 9. How it was checked

- Backend: `manage.py check`, migrations check, and a scripted test of every key and typing
  endpoint on a throwaway database (including the 400/401/404 cases).
- Protocol: a JVM harness on the libsignal 0.86.5 library covered session setup, PreKey and
  Whisper messages, one-time pre-key removal, a session with no one-time key, a replayed message,
  and a forged signed pre-key. All passed.
- End to end: a Java client, mirroring the phone code, ran against the Django dev server on a
  scratch database. It registered users through the OTP flow, uploaded keys, built a session,
  exchanged messages both ways, checked typing, and confirmed the low-water top-up. 13 checks
  passed. The stored ciphertext contained no plaintext.
- WebSockets: a Java WebSocket client ran against daphne on the scratch database. 10 checks passed: the
  handshake, typing both ways, no echo, the message and conversation events, a non-participant refused,
  and bad credentials refused.
- Rotation: the endpoint was checked (duplicate id refused, new id accepted, one-time keys kept).
- Android: `:app:compileDebugKotlin` passes. The app has not been run on a device or emulator.
