package app.relay.data

import android.content.Context
import android.os.Build
import app.relay.BuildConfig
import app.relay.call.CallEvent
import app.relay.call.CallPayload
import app.relay.call.IceServer
import app.relay.crypto.E2eeClient
import app.relay.crypto.E2eeException
import app.relay.crypto.Encrypted
import app.relay.data.api.ApiConversation
import app.relay.data.api.ApiMessage
import app.relay.data.api.ApiException
import app.relay.data.api.ApiUser
import app.relay.data.api.RealtimeClient
import app.relay.data.api.RealtimeEvent
import app.relay.data.api.RealtimeOffline
import app.relay.data.api.RelayApi
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/** A contact call failed. The message is written for the user and can be shown as is. */
class ContactException(message: String) : Exception(message)

/**
 * The contacts screen's lists: people on Relay, and address book numbers that are not. [discovered] is false until the
 * first sync with the server has worked. Until then nobody knows who is on Relay, and everyone is in [invite].
 */
data class ContactList(val onRelay: List<ContactPreview>, val invite: List<ContactPreview>, val discovered: Boolean)

/**
 * A decrypted call event. [blocked] means no call may go on with it: it came on a session that is not on a verified
 * contact's key, or [RelayRepository.callBlocked] was true for its sender. [payload] is null only when [blocked].
 */
class OpenedCall(val payload: CallPayload?, val blocked: Boolean)

/** Largest number of phones the server accepts in one `contacts/sync/` call. */
const val SYNC_BATCH_SIZE = 1000

/**
 * Calls to the backend and this phone's own history. Messages and reactions are decrypted once, when the socket
 * delivers them, and kept in [LocalStore]. Threads and the chats list are read from there, never from the server.
 * Call from a background dispatcher.
 */
class RelayRepository(context: Context) {
    private val appContext = context.applicationContext
    private val session = SessionStore(context.applicationContext)
    private val api = RelayApi(credentials = { session.credentials() })
    private val e2ee = E2eeClient(context.applicationContext, api)
    private val store = LocalStore(context.applicationContext)

    /** One decryption at a time. A ratchet message decrypts once, so the socket and the screen must not both try. */
    private val decryptLock = Any()

    /** Gets each call event, on the socket's thread. It must not block, and acks with [ackCall] once handled. */
    @Volatile
    var onCall: (CallEvent) -> Unit = {}

    /**
     * The WebSocket for real-time events. Each message or reaction is stored by [storeDelivery] before the socket
     * acks it and before the screens hear about it. See [RealtimeClient].
     */
    val realtime = RealtimeClient(
        url = BuildConfig.WS_URL,
        credentials = { session.credentials() },
        onDelivery = { event -> storeDelivery(event) },
        onCall = { event -> onCall(event) },
    )

    /** The names saved in this phone's address book, by +234 number. Null until they are first read. */
    @Volatile
    private var savedNames: Map<String, String>? = null

    /** Who is online, by phone number, for everyone this account chats with. Empty while this phone is offline. */
    val presence = MutableStateFlow<Map<String, Presence>>(emptyMap())

    val isSignedIn: Boolean get() = session.isSignedIn
    val myUserId: Long get() = session.userId
    val myName: String get() = session.name
    val myPhone: String get() = session.phone

    /** True when this phone already holds the account for [phone], so Start can open it with no code. */
    fun isSignedInAs(phone: String): Boolean = session.isSignedIn && session.phone == phone

    /**
     * Keeps this phone's pre-keys topped up. Call on app start and on a timer. Throws [ApiException]
     * when the server cannot be reached, so the caller can retry later.
     */
    fun maintainKeys() = e2ee.syncKeys()

    /** Tells the server which phone model this account is using. Throws [ApiException] when the server is unreachable. */
    fun registerDevice() = api.registerDevice(Build.MODEL)

    /** See [RelayApi.uploadPushToken]. Throws [ApiException] when the server is unreachable. */
    fun uploadPushToken(token: String) = api.uploadPushToken(token)

    /** The safety number and key state for a 1:1 contact. Call from a background dispatcher. */
    fun securityInfo(peerPhone: String): SecurityInfo = SecurityInfo(
        code = e2ee.safetyNumber(session.phone, peerPhone),
        verified = e2ee.isVerified(peerPhone),
        keyChanged = e2ee.hasPendingKeyChange(peerPhone),
        changedCode = e2ee.pendingSafetyNumber(session.phone, peerPhone),
    )

    /** Records that the user checked the safety number in person (or clears that record). */
    fun setVerified(peerPhone: String, verified: Boolean) = e2ee.setVerified(peerPhone, verified)

    /** The user accepts a verified contact's new key. Messages that contact asked for again can go out now. */
    fun acceptKeyChange(peerPhone: String): Boolean {
        val accepted = e2ee.acceptKeyChange(peerPhone)
        if (accepted) {
            e2ee.forgetSession(peerPhone) // the next send builds a session with the accepted key
            requeueFailed(peerPhone)
            realtime.reconnectNow() // the server repeats its open resend requests
        }
        return accepted
    }

    /** Says whether [conversationId]'s other participants are typing. */
    fun typingNames(conversationId: Long): List<String> = api.typingNames(conversationId)

    /** Shows "typing" to the other participants. Send again while the user types. */
    fun startTyping(conversationId: Long) = api.startTyping(conversationId)

    /** Clears the typing indicator, for example after sending. */
    fun stopTyping(conversationId: Long) = api.stopTyping(conversationId)

    private fun wipeEncryption() {
        session.conversationsJson = ""
        session.contactsJson = ""
        presence.value = emptyMap()
        e2ee.wipe()
        store.wipe()
    }

    /** Sends a sign-up code to [phone]. Throws [app.relay.data.api.ApiException] on failure. */
    fun requestCode(phone: String) = api.requestCode(phone)

    /** Checks the sign-up code and returns the token that [register] needs. */
    fun verifyCode(phone: String, code: String): String = api.verifyCode(phone, code)

    /**
     * Creates the account with a verified [verificationToken] and signs in with the user the server returns, with no
     * second request. The keys are made here if sign-up has not made them already; the main screen publishes them.
     */
    fun register(phone: String, name: String, password: String, verificationToken: String) {
        val previousPhone = session.phone
        val user = api.register(phone, name, password, verificationToken)
        // Another account used this phone before: its keys and history must not leak across.
        if (previousPhone.isNotEmpty() && previousPhone != user.phone) wipeEncryption()
        session.saveCredentials(user.phone, password)
        session.userId = user.id
        session.name = user.name
        session.phone = user.phone
        e2ee.prepareKeys()
    }

    /** The chats tab. Each preview is the newest message this phone has stored, so no request is needed for it. */
    suspend fun loadChats(conversations: List<ApiConversation>): List<ChatPreview> = withContext(insertDispatcher) {
        // Newest conversation first, by its newest stored message (or by creation when it has none).
        conversations.map { conversation ->
            val last = store.latestMessage(conversation.id)
            val others = conversation.others()
            val chat = ChatPreview(
                conversationId = conversation.id,
                name = conversationName(conversation),
                initials = initialsOf(conversationName(conversation)),
                preview = last?.text.orEmpty(),
                time = last?.let { timeLabel(it.createdAtMs) } ?: formatTime(conversation.createdAt),
                unread = store.unreadCount(conversation.id),
                phone = if (conversation.isGroup) "" else others.firstOrNull()?.phone.orEmpty(),
                unsaved = isUnsaved(conversation),
            )
            (last?.createdAtMs ?: epochMillis(conversation.createdAt)) to chat
        }.sortedByDescending { it.first }.map { it.second }
    }

    /** The newest message of [conversationId] as a chats-list preview, or null when this phone has none. */
    suspend fun latestPreview(conversationId: Long): MessagePreview? =
        withContext(insertDispatcher) { store.latestMessage(conversationId)?.toPreview() }

    /** How many messages in [conversationId] have arrived since it was last open on screen. */
    suspend fun unreadCount(conversationId: Long): Int =
        withContext(insertDispatcher) { store.unreadCount(conversationId) }

    /** The reader is looking at [conversationId]: nothing in it is unread any more. Returns what was, or null. */
    suspend fun markRead(conversationId: Long): UnreadMark? = withContext(insertDispatcher) {
        val ids = store.markSeen(conversationId)
        ids.firstOrNull()?.let { UnreadMark(firstId = it, count = ids.size) }
    }

    /**
     * Reads the address book again, for example after the user saved a number. Returns true when a name changed, so
     * the screens should be redrawn. Without contacts access there are no names, and accounts show their own.
     */
    fun refreshSavedNames(): Boolean {
        val names = readDeviceContacts(appContext).filter { it.name.isNotEmpty() }.associate { it.phoneE164 to it.name }
        val changed = names != savedNames
        savedNames = names
        return changed
    }

    /** The name this phone's owner saved for a number, or null when it is not in the address book. */
    private fun savedName(phone: String): String? {
        if (savedNames == null) refreshSavedNames()
        return savedNames?.get(phone)
    }

    /** The address book and who in it is on Relay, as of the last [syncContacts]. Read from this phone, so it works offline. */
    fun loadContacts(): ContactList {
        refreshSavedNames()
        val saved = session.contactsJson
        val accounts = if (saved.isEmpty()) emptyList() else api.parseContacts(saved)
        val phonesOnRelay = accounts.map { it.phone }.toSet()
        val invite = readDeviceContacts(appContext)
            .filter { it.phoneE164 != session.phone && it.phoneE164 !in phonesOnRelay }
            .map {
                ContactPreview(
                    name = it.name.ifEmpty { formatNgPhone(it.phoneE164) },
                    initials = initialsOf(it.name),
                    phone = formatNgPhone(it.phoneE164),
                )
            }
        return ContactList(
            onRelay = accounts.map { it.toContactPreview() }.sortedBy { it.name.lowercase() },
            invite = invite.sortedBy { it.name.lowercase() },
            discovered = saved.isNotEmpty(),
        )
    }

    /**
     * Adds a contact by number. Accepts the same formats as sign-up and returns the saved contact.
     * Throws [ContactException] with a message to show.
     */
    fun addContact(phone: String): ContactPreview {
        val e164 = normalizeNgPhone(phone)
            ?: throw ContactException("Enter a valid Nigerian number, e.g. 0803 123 4567")
        val saved = try {
            api.addContact(e164)
        } catch (e: ApiException) {
            throw ContactException(contactErrorMessage(e))
        }
        return saved.toContactPreview()
    }

    /**
     * Finds which address book numbers are on Relay and keeps the answer on this phone for [loadContacts]. Only a hash
     * of each number is sent, at most [SYNC_BATCH_SIZE] per call. Throws [ApiException] when the server cannot be
     * reached; the last answer is kept.
     */
    fun syncContacts() {
        readDeviceContacts(appContext).filter { it.phoneE164 != session.phone }
            .map { hashPhone(it.phoneE164) }
            .chunked(SYNC_BATCH_SIZE)
            .forEach { api.syncContacts(it) }
        session.contactsJson = api.contactsJson()
    }

    /** Raw conversations for the chats tab and for finding an existing chat. */
    fun loadConversations(): List<ApiConversation> {
        val json = api.conversationsJson()
        session.conversationsJson = json
        return api.parseConversations(json)
    }

    /** The conversations as of the last load, from this phone. Empty when there is no copy. */
    fun savedConversations(): List<ApiConversation> =
        session.conversationsJson.takeIf { it.isNotEmpty() }?.let { api.parseConversations(it) }.orEmpty()

    /** Finds an existing 1:1 conversation with [phone], or starts one. */
    fun openDirect(phone: String, conversations: List<ApiConversation>): ChatPreview {
        val existing = conversations.firstOrNull { c ->
            !c.isGroup && c.others().any { it.phone == phone }
        }
        val conversation = existing ?: api.startConversation(listOf(phone))
        val name = conversationName(conversation)
        return ChatPreview(
            conversationId = conversation.id,
            name = name,
            initials = initialsOf(name),
            preview = "",
            time = "",
            unread = 0,
            phone = phone,
            unsaved = isUnsaved(conversation),
        )
    }

    /** Messages in one conversation, from this phone's store. Nothing is fetched from the server. */
    suspend fun loadMessages(conversationId: Long): List<MessagePreview> = withContext(insertDispatcher) {
        val reactions = store.reactionsIn(conversationId).groupBy { it.messageId }
        store.messages(conversationId).map { it.toPreview(reactions[it.id].orEmpty()) }
    }

    // ---- Outbox ----------------------------------------------------------------------------

    /** Hands out ids for messages that are typed but not numbered by the server yet. Negative and unique. */
    private val localIds = AtomicLong(-System.currentTimeMillis())

    fun newLocalId(): Long = localIds.getAndDecrement()

    /** The scope for the outbox worker. It outlives every screen, so a message typed in a chat is still delivered after leaving it. */
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Inserts and reads of the thread share this one lane, in call order: quick sends keep their order and a read never overtakes an insert asked for before it. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val insertDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val insertScope = CoroutineScope(SupervisorJob() + insertDispatcher)

    private val kicks = Channel<Unit>(Channel.CONFLATED)

    /** The id of a conversation whose stored messages just changed (queued, sent, waiting, failed). */
    val threadChanges = MutableSharedFlow<Long>(extraBufferCapacity = 64)

    /** Messages other phones could not decrypt, to encrypt again one at a time. */
    private val resends = Channel<RealtimeEvent.Resend>(Channel.UNLIMITED)

    init {
        ioScope.launch { realtime.events.collect { if (it is RealtimeEvent.Resend) resends.trySend(it) } }
        // Who is online. One collector handles both, so a drop is never applied after the next connection's news.
        ioScope.launch {
            realtime.events.collect { event ->
                if (event is RealtimeEvent.Presence) {
                    val lastSeen = event.lastSeenAt?.let { epochMillis(it) }?.takeIf { it > 0L }
                    presence.update { it + (event.phone to Presence(event.online, lastSeen)) }
                } else if (event is RealtimeEvent.Disconnected) {
                    presence.value = emptyMap()
                }
            }
        }
        // Each connect retries every failed message; one whose contact still has no keys simply fails again.
        ioScope.launch {
            realtime.events.collect { event ->
                if (event !is RealtimeEvent.Connected) return@collect
                insertScope.launch {
                    store.requeueFailed().forEach { threadChanges.tryEmit(it) }
                    kicks.trySend(Unit)
                }
            }
        }
        ioScope.launch {
            val rebuiltAt = HashMap<String, Long>()
            for (request in resends) {
                try {
                    answerResend(request, rebuiltAt)
                } catch (e: Exception) {
                    // The request stays open on the server. It comes back on the next connect, and when the other
                    // phone publishes its keys.
                }
            }
        }
        // One worker delivers the outbox. After a network problem it waits up to 5 s for a kick, then tries again.
        ioScope.launch {
            for (kick in kicks) {
                var offline = deliverOutbox()
                while (offline) {
                    withTimeoutOrNull(RETRY_WAIT_MS) { kicks.receive() }
                    offline = deliverOutbox()
                }
            }
        }
    }

    /**
     * Stores a message typed on this phone (pending, at the end of its thread) and wakes the worker. Returns at once;
     * the insert runs on the repository's own scope. [localId] comes from [newLocalId].
     */
    fun queueMessage(localId: Long, conversationId: Long, peerPhone: String, text: String, replyTo: Long?) {
        insertScope.launch {
            try {
                store.putInOrder(
                    StoredMessage(
                        id = localId,
                        conversationId = conversationId,
                        senderId = myUserId,
                        text = text,
                        replyTo = replyTo,
                        createdAtMs = System.currentTimeMillis(),
                        localId = localId,
                        state = MessageState.PENDING,
                        peerPhone = peerPhone,
                    ),
                )
            } catch (e: Exception) {
                return@launch
            }
            threadChanges.tryEmit(conversationId)
            kicks.trySend(Unit)
        }
    }

    /**
     * Stores a line about a call at the end of its thread, on this phone only. Returns at once, like [queueMessage].
     * [text] is what the thread shows.
     */
    fun addCallLine(conversationId: Long, outgoing: Boolean, text: String) {
        val id = newLocalId()
        val now = System.currentTimeMillis()
        insertScope.launch {
            try {
                store.putInOrder(
                    StoredMessage(
                        id = id,
                        conversationId = conversationId,
                        senderId = if (outgoing) myUserId else CALL_PEER_SENDER,
                        text = text,
                        replyTo = null,
                        createdAtMs = now,
                        kind = CALL_KIND,
                    ),
                )
            } catch (e: Exception) {
                return@launch
            }
            threadChanges.tryEmit(conversationId)
        }
    }

    /** Tries a failed message again. */
    fun retryMessage(localId: Long) {
        insertScope.launch {
            store.setState(localId, MessageState.PENDING)
            kicks.trySend(Unit)
        }
    }

    /** Wakes the worker, for example when the socket is back or the app opens. */
    fun kickOutbox() {
        kicks.trySend(Unit)
    }

    /**
     * Sends unsent messages one by one, oldest first. Returns true when it stopped because the network is down
     * (the rest stay waiting), false when the outbox is empty. Never throws.
     */
    private fun deliverOutbox(): Boolean {
        try {
            while (session.isSignedIn) {
                val row = store.nextUnsent() ?: return false
                try {
                    val saved = transmit(row)
                    store.markSent(row.id, saved.id)
                } catch (e: RealtimeOffline) {
                    store.setState(row.id, MessageState.WAITING)
                    threadChanges.tryEmit(row.conversationId)
                    return true
                } catch (e: ApiException) {
                    if (e.code == 0 || e.code >= 500) {
                        store.setState(row.id, MessageState.WAITING)
                        threadChanges.tryEmit(row.conversationId)
                        return true
                    }
                    store.setState(row.id, MessageState.FAILED)
                } catch (e: Exception) {
                    store.setState(row.id, MessageState.FAILED)
                }
                threadChanges.tryEmit(row.conversationId)
            }
        } catch (e: Exception) {
            // The worker must survive anything unexpected; the next kick tries again.
        }
        return false
    }

    /**
     * Encrypts one unsent message and posts it, over the socket or over REST when it is closed. The local id goes
     * along as `client_id`, so a resend after a lost answer does not store the message twice.
     */
    private fun transmit(row: StoredMessage): ApiMessage {
        val peerPhone = row.peerPhone.orEmpty()
        if (peerPhone.isEmpty()) throw E2eeException("Group chats are not end-to-end encrypted yet.")
        val clientId = row.id.toString()
        return sendEncrypted(peerPhone, row.text) { message ->
            val fields = JSONObject()
                .put("conversation_id", row.conversationId)
                .put("ciphertext", message.ciphertext)
                .put("recipient_identity_key", message.recipientKey)
                .put("client_id", clientId)
            if (row.replyTo != null) fields.put("reply_to", row.replyTo)
            try {
                api.messageFrom(realtime.request("send", fields).getJSONObject("message"))
            } catch (e: RealtimeOffline) {
                // No socket: the same send over REST.
                api.sendMessage(row.conversationId, message.ciphertext, message.recipientKey, row.replyTo, clientId)
            }
        }
    }

    /**
     * Encrypts [text] for [peerPhone] and hands it to [send]. The server answers 409 when the contact has moved to a
     * new phone; then their new key is fetched and the text is encrypted and sent once more.
     */
    private fun <T> sendEncrypted(peerPhone: String, text: String, send: (Encrypted) -> T): T {
        val result = try {
            send(e2ee.encrypt(peerPhone, text))
        } catch (e: ApiException) {
            if (e.code != KEY_CHANGED) throw e
            e2ee.rebuildSession(peerPhone)
            send(e2ee.encrypt(peerPhone, text))
        }
        return result
    }

    /**
     * Encrypts one sent message again for a phone that could not read it. Only this phone's own recent messages are
     * sent again, so a dishonest server cannot use this to pull old history out of the phone. An empty ciphertext
     * tells the other phone to stop waiting. [rebuiltAt] spares the other side's pre-keys when many are asked for.
     */
    private suspend fun answerResend(request: RealtimeEvent.Resend, rebuiltAt: MutableMap<String, Long>) {
        var row = store.message(request.messageId)
        var tries = 0
        while (row == null && tries < 3) {
            delay(1_000) // the request can arrive just before the outbox has saved the server's id
            row = store.message(request.messageId)
            tries++
        }
        val now = System.currentTimeMillis()
        val fields = JSONObject()
            .put("conversation_id", request.conversationId)
            .put("message_id", request.messageId)
        if (row == null || row.senderId != myUserId || row.conversationId != request.conversationId ||
            row.kind == CALL_KIND || now - row.createdAtMs > RESEND_MAX_AGE_MS
        ) {
            realtime.request("resend", fields.put("ciphertext", ""))
            return
        }
        val phone = request.recipientPhone
        if (request.attempt > 1 || now - (rebuiltAt[phone] ?: 0L) > REBUILD_INTERVAL_MS) {
            e2ee.rebuildSession(phone)
            rebuiltAt[phone] = now
        }
        sendEncrypted(phone, row.text) { message ->
            fields.put("ciphertext", message.ciphertext).put("recipient_identity_key", message.recipientKey)
            realtime.request("resend", fields)
        }
    }

    /**
     * A contact's identity key changed: they reinstalled or moved to a new phone. The session built on their old key is
     * dropped at once, before any message made with the new keys is opened. Then, off the socket's thread, their new
     * keys are fetched and a new session is built. Only after that is the event acked, so if the network fails or the app
     * is closed half-way the server sends it again on the next connect.
     */
    private fun syncChangedKeys(event: RealtimeEvent.IdentityChanged) {
        e2ee.forgetSession(event.phone, event.identityKey)
        ioScope.launch {
            try {
                e2ee.prepareSession(event.phone)
            } catch (e: E2eeException) {
                // A verified contact: their new key waits until the user accepts it on the security screen.
            } catch (e: ApiException) {
                // 404: their new phone has no keys on the server yet. Publishing them sends another event.
                if (e.code != 404) return@launch
            }
            requeueFailed(event.phone)
            try {
                realtime.request("identity_ack", JSONObject().put("change_id", event.changeId))
            } catch (e: Exception) {
                // The event comes again on the next connect. The new session is kept then.
            }
        }
    }

    /** Sends again what failed to go to [peerPhone] while their keys were missing or not accepted. */
    private fun requeueFailed(peerPhone: String) {
        insertScope.launch {
            store.requeueFailed(peerPhone).forEach { threadChanges.tryEmit(it) }
            kicks.trySend(Unit)
        }
    }

    /** Builds the Signal session with [peerPhone] ahead of the first message. A failure only makes the first send slower. */
    fun prepareSession(peerPhone: String) = e2ee.prepareSession(peerPhone)

    /** Makes this phone's encryption keys locally (no network), so sign-up does not wait for them later. */
    fun prepareKeys() = e2ee.prepareKeys()

    /** Sets this phone's reaction on a message to [emoji], replacing an earlier one. One-to-one chats only. */
    fun react(conversationId: Long, peerPhone: String, messageId: Long, emoji: String) {
        if (peerPhone.isEmpty()) throw E2eeException("Reactions are only available in one-to-one chats.")
        sendEncrypted(peerPhone, emoji) { message ->
            try {
                val fields = JSONObject()
                    .put("conversation_id", conversationId)
                    .put("message_id", messageId)
                    .put("ciphertext", message.ciphertext)
                    .put("recipient_identity_key", message.recipientKey)
                realtime.request("react", fields)
            } catch (e: RealtimeOffline) {
                // No socket: the same change over REST.
                api.putReaction(conversationId, messageId, message.ciphertext, message.recipientKey)
            }
        }
        store.putReaction(StoredReaction(messageId = messageId, userId = myUserId, emoji = emoji, deliveryId = 0L))
    }

    /** Removes this phone's reaction from a message. */
    fun unreact(conversationId: Long, messageId: Long) {
        val fields = JSONObject().put("conversation_id", conversationId).put("message_id", messageId)
        try {
            realtime.request("unreact", fields)
        } catch (e: RealtimeOffline) {
            api.deleteReaction(conversationId, messageId)
        }
        store.putReaction(StoredReaction(messageId = messageId, userId = myUserId, emoji = "", deliveryId = 0L))
    }

    /**
     * Sends one call event, over the socket only: a call cannot be set up without it. [payload] is encrypted for
     * [peerPhone]; it is null for "ringing" and "end", and only "end" has a [reason]. Blocks, so call it from a
     * background lane. Throws [RealtimeOffline], [ApiException] or [E2eeException].
     */
    fun sendCall(
        conversationId: Long,
        callId: String,
        kind: String,
        peerPhone: String,
        payload: CallPayload?,
        reason: String? = null,
    ) {
        val fields = JSONObject().put("conversation_id", conversationId).put("call_id", callId).put("kind", kind)
        if (reason != null) fields.put("reason", reason)
        if (payload == null) {
            realtime.request("call", fields)
            return
        }
        // The encrypted id and kind are copied from the request, so the two cannot differ.
        sendEncrypted(peerPhone, payload.copy(callId = callId, kind = kind).toJson()) { message ->
            fields.put("ciphertext", message.ciphertext).put("recipient_identity_key", message.recipientKey)
            realtime.request("call", fields)
        }
    }

    /**
     * Decrypts the payload of a call event. Null when it cannot be decrypted, is not a call payload, or names another
     * call or kind than the event does. An event decrypts once, so skip a handled seq before calling this.
     *
     * A verified contact's changed key still decrypts, so [OpenedCall.blocked] has to be looked at first, even without
     * a payload. An event that is not trusted never has one.
     */
    fun openCall(event: CallEvent): OpenedCall? = synchronized(decryptLock) {
        val opened = runCatching { e2ee.decrypt(event.fromPhone, event.ciphertext) }.getOrNull()
            ?: return@synchronized null
        val payload = opened.text.takeIf { opened.trusted }?.let(CallPayload::parse)
            ?.takeIf { it.callId == event.callId && it.kind == event.kind }
        // A check that fails counts as blocked.
        val blocked = !opened.trusted || runCatching { callBlocked(event.fromPhone) }.getOrDefault(true)
        if (payload == null && !blocked) null else OpenedCall(payload, blocked)
    }

    /**
     * Tells the server a call event was handled, without waiting for the answer. A lost ack is harmless: the event
     * comes again and is skipped.
     */
    fun ackCall(callId: String, seq: Int) {
        ioScope.launch {
            runCatching { realtime.request("call_ack", JSONObject().put("call_id", callId).put("seq", seq)) }
        }
    }

    /** The STUN and TURN servers for a call. Throws [ApiException] when the server cannot be reached. */
    fun iceServers(): List<IceServer> = api.iceServers()

    /** True when [phone] is in this phone's address book. */
    fun isSaved(phone: String): Boolean = savedName(phone) != null

    /** The name to show for [phone]: the saved one, else [fallback] (their own), else the number. */
    fun nameFor(phone: String, fallback: String): String =
        savedName(phone) ?: fallback.ifBlank { formatNgPhone(phone) }

    /** True when a verified contact's key changed and was not accepted yet, so no call may be set up with them. */
    fun callBlocked(phone: String): Boolean = e2ee.isVerified(phone) && e2ee.hasPendingKeyChange(phone)

    /** Starts a new session with [phone], after a call they could not decrypt. Blocks on the network. */
    fun rebuildSession(phone: String) = e2ee.rebuildSession(phone)

    /** Removes this account from the server: messages, keys, contacts, reactions. Then forgets everything on this phone. */
    fun deleteAccount() {
        api.deleteAccount()
        realtime.disconnectAll()
        wipeEncryption()
        session.clear()
    }

    /**
     * Stores one message or reaction from the server, decrypting it here. Returns true when it is stored, so the
     * socket acks it. A delivery that is already stored (the server resent it after a lost ack) is not decrypted
     * again: a ratchet message decrypts only once.
     */
    private fun storeDelivery(event: RealtimeEvent): Boolean = synchronized(decryptLock) {
        when (event) {
            is RealtimeEvent.Message -> storeMessage(event)
            is RealtimeEvent.Reaction -> storeReaction(event)
            is RealtimeEvent.IdentityChanged -> {
                syncChangedKeys(event)
                false // acked by syncChangedKeys once the new keys are here
            }
            else -> false
        }
    }

    /**
     * The server's "key changed" event for a thread. It becomes a note, and every phone in the thread shows it. There is
     * nothing to decrypt: the event carries no ciphertext.
     */
    private fun storeKeyChange(event: RealtimeEvent.Message): Boolean {
        store.putInOrder(
            StoredMessage(
                id = event.messageId,
                conversationId = event.conversationId,
                senderId = if (event.senderId == myUserId) NOTE_SELF_SENDER else NOTE_SENDER,
                text = "",
                replyTo = null,
                createdAtMs = epochMillis(event.createdAt),
            ),
        )
        threadChanges.tryEmit(event.conversationId)
        return true
    }

    /**
     * The server's "missed call" event, sent only to the person who was called. It becomes an unread line in the thread.
     * There is nothing to decrypt. The server's id is kept, so a repeat is ignored.
     */
    private fun storeMissedCall(event: RealtimeEvent.Message): Boolean {
        store.putInOrder(
            StoredMessage(
                id = event.messageId,
                conversationId = event.conversationId,
                senderId = event.senderId,
                text = MISSED_CALL_TEXT,
                replyTo = null,
                createdAtMs = epochMillis(event.createdAt),
                seen = false,
                kind = CALL_KIND,
            ),
        )
        threadChanges.tryEmit(event.conversationId)
        return true
    }

    /**
     * A message this phone cannot decrypt (usually one encrypted for an earlier phone) is shown as a placeholder and
     * not acked, and its sender is asked to encrypt it again. The new copy arrives as the same message id.
     */
    private fun storeMessage(event: RealtimeEvent.Message): Boolean {
        val existing = store.message(event.messageId)
        if (existing != null && existing.state != MessageState.UNREADABLE) return true
        if (event.kind == KEY_CHANGED_KIND) return storeKeyChange(event)
        if (event.kind == MISSED_CALL_KIND) return storeMissedCall(event)
        val text = try {
            // A verified contact's changed key stays readable. The pending mark shows the warning.
            e2ee.decrypt(event.senderPhone, event.ciphertext)?.text
        } catch (e: Exception) {
            null
        }
        if (existing == null) {
            store.putInOrder(
                StoredMessage(
                    id = event.messageId,
                    conversationId = event.conversationId,
                    senderId = event.senderId,
                    text = text ?: WAITING_FOR_SENDER,
                    replyTo = event.replyTo,
                    createdAtMs = epochMillis(event.createdAt),
                    state = if (text == null) MessageState.UNREADABLE else MessageState.SENT,
                    seen = event.senderId == myUserId,
                ),
            )
        } else if (text != null) {
            store.setText(event.messageId, text, unread = event.senderId != myUserId)
        }
        if (text != null) return true

        threadChanges.tryEmit(event.conversationId)
        // Not on this thread: it is the socket's own, and the answer arrives on it.
        ioScope.launch {
            try {
                val fields = JSONObject()
                    .put("conversation_id", event.conversationId)
                    .put("message_id", event.messageId)
                if (!realtime.request("retry", fields).getBoolean("accepted")) {
                    store.setText(event.messageId, UNREADABLE, unread = false)
                    threadChanges.tryEmit(event.conversationId)
                    realtime.request("ack", JSONObject().put("ids", JSONArray().put(event.deliveryId)))
                }
            } catch (e: Exception) {
                // Not acked, so the server delivers it again on the next connect and this runs again.
            }
        }
        return false
    }

    private fun storeReaction(event: RealtimeEvent.Reaction): Boolean {
        // Only a newer delivery than the one already applied changes the reaction. Older or repeated ones are skipped.
        val existing = store.reactionOf(event.messageId, event.userId)
        if (existing != null && existing.deliveryId >= event.deliveryId) return true
        // A reaction that cannot be read counts as removed, so the list never shows an emoji that is not really there.
        val emoji = if (event.removed) "" else try {
            e2ee.decrypt(event.userPhone, event.ciphertext)?.text
        } catch (e: Exception) {
            null
        } ?: ""
        store.putReaction(
            StoredReaction(messageId = event.messageId, userId = event.userId, emoji = emoji, deliveryId = event.deliveryId),
        )
        return true
    }

    /** The status line for someone who is not online, for example "Last seen today at 9:41 AM". */
    fun lastSeenLabel(epochMs: Long): String {
        val local = Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault())
        val today = LocalDate.now()
        val day = when (local.toLocalDate()) {
            today -> "today"
            today.minusDays(1) -> "yesterday"
            else -> local.format(DATE)
        }
        return "Last seen $day at ${local.format(TIME)}"
    }

    /** The time shown beside a message in the chats list. */
    fun previewTime(epochMs: Long): String = timeLabel(epochMs)

    private fun StoredMessage.toPreview(reactions: List<StoredReaction> = store.reactionsOn(id)): MessagePreview {
        // Each emoji once, with how many people picked it. This phone's own reaction is kept apart from the others.
        val emojiByUser = reactions.associate { it.userId to it.emoji }
        val mine = emojiByUser[myUserId]
        val others = emojiByUser.filterKeys { it != myUserId }
        return MessagePreview(
            id = id,
            text = text,
            outgoing = senderId == myUserId,
            time = timeLabel(createdAtMs),
            read = false,
            failed = state == MessageState.FAILED,
            waiting = state == MessageState.WAITING,
            localId = localId,
            sentAt = createdAtMs,
            reactions = MessagePreview.chipsOf(others, mine),
            myReaction = mine,
            replyToId = replyTo,
            othersReactions = others,
            keyChangeNote = senderId == NOTE_SENDER || senderId == NOTE_SELF_SENDER,
            keyChangeSelf = senderId == NOTE_SELF_SENDER,
            callNote = kind == CALL_KIND,
        )
    }

    private fun ApiUser.toContactPreview() = ContactPreview(
        name = displayName(),
        initials = initialsOf(displayName()),
        phone = formatNgPhone(phone),
    )

    /** The name saved on this phone. Someone who is not saved shows under the name they chose themselves. */
    private fun ApiUser.displayName(): String = savedName(phone) ?: name

    private fun isUnsaved(conversation: ApiConversation): Boolean =
        !conversation.isGroup && conversation.others().any { savedName(it.phone) == null }

    /** Keeps the server's wording for known cases and falls back to a plain message otherwise. */
    private fun contactErrorMessage(e: ApiException): String {
        val serverText = e.message?.takeIf { it.isNotBlank() }
        return when (e.code) {
            400 -> serverText ?: "Enter a valid Nigerian number, e.g. 0803 123 4567"
            401 -> "Your session has ended. Sign in again."
            404 -> serverText ?: "No Relay account for this number."
            409 -> serverText ?: "Already in your contacts."
            else -> serverText ?: "Something went wrong. Try again."
        }
    }

    private fun ApiConversation.others(): List<ApiUser> =
        participants.filter { it.id != myUserId }

    private fun conversationName(conversation: ApiConversation): String {
        if (conversation.title.isNotBlank()) return conversation.title
        val names = conversation.others().map { it.displayName() }
        return names.joinToString(", ").ifEmpty { "Just you" }
    }

    private companion object {
        const val UNREADABLE = "[Unreadable message]"
        const val WAITING_FOR_SENDER = "Waiting for this message. It will show when the sender is online."

        /** The server's answer when the ciphertext was made for a key the contact no longer uses. */
        const val KEY_CHANGED = 409
        const val KEY_CHANGED_KIND = "key_changed"
        const val MISSED_CALL_KIND = "missed_call"
        const val RESEND_MAX_AGE_MS = 30L * 24 * 60 * 60 * 1000
        const val REBUILD_INTERVAL_MS = 60_000L
        const val RETRY_WAIT_MS = 5_000L
        val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH)
        val DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH)

        /** Epoch milliseconds of an ISO timestamp from the server, or 0 when it cannot be read. */
        fun epochMillis(iso: String): Long = try {
            OffsetDateTime.parse(iso).toInstant().toEpochMilli()
        } catch (e: Exception) {
            0L
        }

        /** Local time of day for today, otherwise the date, for a stored message. */
        fun timeLabel(epochMs: Long): String {
            val local = Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault())
            return if (local.toLocalDate() == LocalDate.now()) local.format(TIME) else local.format(DATE)
        }

        /** Local time of day for today, otherwise the date, for an ISO timestamp from the server. */
        fun formatTime(iso: String): String = try {
            timeLabel(OffsetDateTime.parse(iso).toInstant().toEpochMilli())
        } catch (e: Exception) {
            ""
        }
    }
}
