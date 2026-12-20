package app.relay.data

import android.content.Context
import android.os.Build
import app.relay.BuildConfig
import app.relay.crypto.E2eeClient
import app.relay.crypto.E2eeException
import app.relay.data.api.ApiConversation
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
import org.json.JSONObject

/** A contact call failed. The message is written for the user and can be shown as is. */
class ContactException(message: String) : Exception(message)

/** Result of matching device contacts: numbers on Relay, and numbers that are not. */
data class ContactSync(val onRelay: List<ContactPreview>, val invite: List<ContactPreview>)

/** Largest number of phones the server accepts in one `contacts/sync/` call. */
const val SYNC_BATCH_SIZE = 1000

/**
 * Calls to the backend and this phone's own history. Messages and reactions are decrypted once, when the socket
 * delivers them, and kept in [LocalStore]. Threads and the chats list are read from there, never from the server.
 * Call from a background dispatcher.
 */
class RelayRepository(context: Context) {
    private val session = SessionStore(context.applicationContext)
    private val api = RelayApi(credentials = { session.credentials() })
    private val e2ee = E2eeClient(context.applicationContext, api)
    private val store = LocalStore(context.applicationContext)

    /** One decryption at a time. A ratchet message decrypts once, so the socket and the screen must not both try. */
    private val decryptLock = Any()

    /**
     * The WebSocket for real-time events. Each message or reaction is stored by [storeDelivery] before the socket
     * acks it and before the screens hear about it. See [RealtimeClient].
     */
    val realtime = RealtimeClient(
        url = BuildConfig.WS_URL,
        credentials = { session.credentials() },
        onDelivery = { event -> storeDelivery(event) },
    )

    val isSignedIn: Boolean get() = session.isSignedIn
    val myUserId: Long get() = session.userId
    val myName: String get() = session.name
    val myPhone: String get() = session.phone

    /**
     * Signs in by checking the phone and password against `me/`. Stores them only on success. Then makes
     * sure this phone's encryption keys are on the server. A failure there does not block sign-in.
     */
    fun signIn(phone: String, password: String): ApiUser {
        val previousPhone = session.phone
        val previousPassword = session.password()
        session.saveCredentials(phone, password)
        try {
            val me = api.me()
            // Another account used this phone before: its keys and history must not leak across.
            if (previousPhone.isNotEmpty() && previousPhone != me.phone) wipeEncryption()
            session.userId = me.id
            session.name = me.name
            session.phone = me.phone
            runCatching { e2ee.syncKeys() }
            runCatching { api.registerDevice(Build.MODEL) }
            return me
        } catch (e: Exception) {
            // A failed attempt must not sign out the account already on this device.
            if (previousPhone.isNotEmpty() && previousPassword.isNotEmpty()) {
                session.saveCredentials(previousPhone, previousPassword)
            } else {
                session.clear()
            }
            throw e
        }
    }

    /**
     * Keeps this phone's pre-keys topped up. Call on app start and on a timer. Throws [ApiException]
     * when the server cannot be reached, so the caller can retry later.
     */
    fun maintainKeys() = e2ee.syncKeys()

    /** Tells the server which phone model this account is using. Throws [ApiException] when the server is unreachable. */
    fun registerDevice() = api.registerDevice(Build.MODEL)

    /** The safety number and key state for a 1:1 contact. Call from a background dispatcher. */
    fun securityInfo(peerPhone: String): SecurityInfo = SecurityInfo(
        code = e2ee.safetyNumber(session.phone, peerPhone),
        verified = e2ee.isVerified(peerPhone),
        keyChanged = e2ee.hasPendingKeyChange(peerPhone),
        changedCode = e2ee.pendingSafetyNumber(session.phone, peerPhone),
    )

    /** Records that the user checked the safety number in person (or clears that record). */
    fun setVerified(peerPhone: String, verified: Boolean) = e2ee.setVerified(peerPhone, verified)

    /** The user compared the new safety number and accepts the contact's new key. */
    fun acceptKeyChange(peerPhone: String): Boolean = e2ee.acceptKeyChange(peerPhone)

    /** Says whether [conversationId]'s other participants are typing. */
    fun typingNames(conversationId: Long): List<String> = api.typingNames(conversationId)

    /** Shows "typing" to the other participants. Send again while the user types. */
    fun startTyping(conversationId: Long) = api.startTyping(conversationId)

    /** Clears the typing indicator, for example after sending. */
    fun stopTyping(conversationId: Long) = api.stopTyping(conversationId)

    private fun wipeEncryption() {
        e2ee.wipe()
        store.wipe()
    }

    /** Sends a sign-up code to [phone]. Throws [app.relay.data.api.ApiException] on failure. */
    fun requestCode(phone: String) = api.requestCode(phone)

    /** Checks the sign-up code and returns the token that [register] needs. */
    fun verifyCode(phone: String, code: String): String = api.verifyCode(phone, code)

    /** Creates the account with a verified [verificationToken], then signs in with it. */
    fun register(phone: String, name: String, password: String, verificationToken: String) {
        api.register(phone, name, password, verificationToken)
        signIn(phone, password)
    }

    fun signOut() {
        session.clear()
        wipeEncryption()
    }

    /** The chats tab. Each preview is the newest message this phone has stored, so no request is needed for it. */
    fun loadChats(conversations: List<ApiConversation>): List<ChatPreview> =
        conversations.map { conversation ->
            val last = store.latestMessage(conversation.id)
            val others = conversation.others()
            ChatPreview(
                conversationId = conversation.id,
                name = conversationName(conversation),
                initials = initialsOf(conversationName(conversation)),
                preview = last?.text.orEmpty(),
                time = last?.let { timeLabel(it.createdAtMs) } ?: formatTime(conversation.createdAt),
                unread = 0,
                phone = if (conversation.isGroup) "" else others.firstOrNull()?.phone.orEmpty(),
            )
        }

    /** The newest message of [conversationId] as a chats-list preview, or null when this phone has none. */
    fun latestPreview(conversationId: Long): MessagePreview? = store.latestMessage(conversationId)?.toPreview()

    /** The signed-in user's saved contacts from the server. */
    fun loadContacts(): List<ContactPreview> = api.listContacts().map { it.toContactPreview() }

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
     * Checks device numbers against Relay. Returns the numbers on Relay and the rest, each with a
     * display name: the server's name when on Relay, otherwise the device name. Sends at most
     * [SYNC_BATCH_SIZE] numbers per call. Throws [ContactException] with a message to show.
     */
    fun syncDeviceContacts(contacts: List<DeviceContact>): ContactSync {
        val deviceNames = contacts.associate { it.phoneE164 to it.name.trim() }
        val onRelay = mutableListOf<ContactPreview>()
        val invite = mutableListOf<ContactPreview>()
        try {
            contacts.map { it.phoneE164 }.chunked(SYNC_BATCH_SIZE).forEach { batch ->
                api.syncContacts(batch).forEach { match ->
                    val rawName = if (match.onRelay) {
                        match.name?.trim()?.takeIf { it.isNotEmpty() } ?: deviceNames[match.phone].orEmpty()
                    } else {
                        deviceNames[match.phone].orEmpty()
                    }
                    val preview = ContactPreview(
                        name = rawName.ifEmpty { formatNgPhone(match.phone) },
                        initials = initialsOf(rawName),
                        phone = formatNgPhone(match.phone),
                    )
                    if (match.onRelay) onRelay += preview else invite += preview
                }
            }
        } catch (e: ApiException) {
            throw ContactException(contactErrorMessage(e))
        }
        return ContactSync(
            onRelay = onRelay.sortedBy { it.name.lowercase() },
            invite = invite.sortedBy { it.name.lowercase() },
        )
    }

    /** Raw conversations for the chats tab and for finding an existing chat. */
    fun loadConversations(): List<ApiConversation> = api.conversations()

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
        )
    }

    /** Messages in one conversation, from this phone's store. Nothing is fetched from the server. */
    fun loadMessages(conversationId: Long): List<MessagePreview> =
        store.messages(conversationId).map { it.toPreview() }

    /**
     * Encrypts [text] for [peerPhone], posts it, and stores the text locally, since this phone cannot
     * decrypt its own ciphertext. Throws [E2eeException] or [ApiException] on failure.
     */
    fun send(conversationId: Long, peerPhone: String, text: String, replyTo: Long? = null): MessagePreview {
        if (peerPhone.isEmpty()) throw E2eeException("Group chats are not end-to-end encrypted yet.")
        val ciphertext = e2ee.encrypt(peerPhone, text)
        val saved = try {
            val fields = JSONObject().put("conversation_id", conversationId).put("ciphertext", ciphertext)
            if (replyTo != null) fields.put("reply_to", replyTo)
            api.messageFrom(realtime.request("send", fields).getJSONObject("message"))
        } catch (e: RealtimeOffline) {
            api.sendMessage(conversationId, ciphertext, replyTo) // no socket: the same send over REST
        }
        val stored = StoredMessage(
            id = saved.id,
            conversationId = conversationId,
            senderId = myUserId,
            text = text,
            replyTo = replyTo,
            createdAtMs = epochMillis(saved.createdAt),
        )
        store.putMessage(stored)
        return stored.toPreview()
    }

    /** Sets this phone's reaction on a message to [emoji], replacing an earlier one. One-to-one chats only. */
    fun react(conversationId: Long, peerPhone: String, messageId: Long, emoji: String) {
        if (peerPhone.isEmpty()) throw E2eeException("Reactions are only available in one-to-one chats.")
        val ciphertext = e2ee.encrypt(peerPhone, emoji)
        try {
            val fields = JSONObject()
                .put("conversation_id", conversationId)
                .put("message_id", messageId)
                .put("ciphertext", ciphertext)
            realtime.request("react", fields)
        } catch (e: RealtimeOffline) {
            api.putReaction(conversationId, messageId, ciphertext) // no socket: the same change over REST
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

    /** Removes this account from the server: messages, keys, contacts, reactions. Then forgets everything on this phone. */
    fun deleteAccount() {
        api.deleteAccount()
        realtime.disconnect()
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
            else -> false
        }
    }

    private fun storeMessage(event: RealtimeEvent.Message): Boolean {
        if (store.hasMessage(event.messageId)) return true
        val text = try {
            e2ee.decrypt(event.senderPhone, event.ciphertext)
        } catch (e: Exception) {
            null
        } ?: UNREADABLE
        store.putMessage(
            StoredMessage(
                id = event.messageId,
                conversationId = event.conversationId,
                senderId = event.senderId,
                text = text,
                replyTo = event.replyTo,
                createdAtMs = epochMillis(event.createdAt),
            ),
        )
        return true
    }

    private fun storeReaction(event: RealtimeEvent.Reaction): Boolean {
        // Only a newer delivery than the one already applied changes the reaction. Older or repeated ones are skipped.
        val existing = store.reactionOf(event.messageId, event.userId)
        if (existing != null && existing.deliveryId >= event.deliveryId) return true
        // A reaction that cannot be read counts as removed, so the list never shows an emoji that is not really there.
        val emoji = if (event.removed) "" else try {
            e2ee.decrypt(event.userPhone, event.ciphertext)
        } catch (e: Exception) {
            null
        } ?: ""
        store.putReaction(
            StoredReaction(messageId = event.messageId, userId = event.userId, emoji = emoji, deliveryId = event.deliveryId),
        )
        return true
    }

    /** The time shown beside a message in the chats list. */
    fun previewTime(epochMs: Long): String = timeLabel(epochMs)

    private fun StoredMessage.toPreview(): MessagePreview {
        // Each emoji once, with how many people picked it. This phone's own reaction is kept apart from the others.
        val emojiByUser = store.reactionsOn(id).associate { it.userId to it.emoji }
        val mine = emojiByUser[myUserId]
        val others = emojiByUser.filterKeys { it != myUserId }
        return MessagePreview(
            id = id,
            text = text,
            outgoing = senderId == myUserId,
            time = timeLabel(createdAtMs),
            read = false,
            sentAt = createdAtMs,
            reactions = MessagePreview.chipsOf(others, mine),
            myReaction = mine,
            replyToId = replyTo,
            othersReactions = others,
        )
    }

    private fun ApiUser.toContactPreview() = ContactPreview(
        name = name,
        initials = initialsOf(name),
        phone = formatNgPhone(phone),
    )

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
        val names = conversation.others().map { it.name }
        return names.joinToString(", ").ifEmpty { "Just you" }
    }

    private companion object {
        const val UNREADABLE = "[Unreadable message]"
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
