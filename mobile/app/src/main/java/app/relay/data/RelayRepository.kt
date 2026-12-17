package app.relay.data

import android.content.Context
import android.os.Build
import app.relay.BuildConfig
import app.relay.crypto.E2eeClient
import app.relay.crypto.E2eeException
import app.relay.data.api.RealtimeClient
import app.relay.data.api.RealtimeEvent
import app.relay.data.api.RealtimeOffline
import app.relay.data.api.ApiConversation
import app.relay.data.api.ApiException
import app.relay.data.api.ApiMessage
import app.relay.data.api.ApiReaction
import app.relay.data.api.ApiUser
import app.relay.data.api.RelayApi
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import org.json.JSONObject
import java.util.Locale

/** A contact call failed. The message is written for the user and can be shown as is. */
class ContactException(message: String) : Exception(message)

/** Result of matching device contacts: numbers on Relay, and numbers that are not. */
data class ContactSync(val onRelay: List<ContactPreview>, val invite: List<ContactPreview>)

/** Largest number of phones the server accepts in one `contacts/sync/` call. */
const val SYNC_BATCH_SIZE = 1000

/**
 * Blocking calls to the backend, mapped to UI previews. Call from a background dispatcher.
 */
class RelayRepository(context: Context) {
    private val session = SessionStore(context.applicationContext)
    private val api = RelayApi(credentials = { session.credentials() })
    private val e2ee = E2eeClient(context.applicationContext, api)
    private val plaintext = PlaintextCache(context.applicationContext)

    /** One decryption at a time. A ratchet message can only be decrypted once, so the socket and the screen must not both try. */
    private val decryptLock = Any()

    /** The WebSocket for real-time events. Connect while signed in; see [RealtimeClient]. */
    val realtime = RealtimeClient(
        url = BuildConfig.WS_URL,
        credentials = { session.credentials() },
        lastMessageId = { session.lastMessageId },
        rememberMessageId = { session.lastMessageId = it },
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
            // Another account used this phone before: its keys and decrypted text must not leak across.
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
        plaintext.clear()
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

    /** Conversations, each with its latest message as the preview. */
    /** The chats list from the conversations already loaded. Each thread's last message comes with them: no extra requests. */
    fun loadChats(conversations: List<ApiConversation>): List<ChatPreview> =
        conversations.map { conversation ->
            val last = conversation.lastMessage
            session.lastMessageId = maxOf(session.lastMessageId, last?.id ?: 0L)
            val others = conversation.others()
            ChatPreview(
                conversationId = conversation.id,
                name = conversationName(conversation),
                initials = initialsOf(conversationName(conversation)),
                preview = last?.let { readText(it) }.orEmpty(),
                time = last?.let { formatTime(it.createdAt) } ?: formatTime(conversation.createdAt),
                unread = 0,
                phone = if (conversation.isGroup) "" else others.firstOrNull()?.phone.orEmpty(),
            )
        }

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

    /** Messages in one conversation, decrypted where this phone holds the key. [peerPhone] is the other person. */
    fun loadMessages(conversationId: Long, peerPhone: String): List<MessagePreview> {
        val messages = api.messages(conversationId)
        messages.maxOfOrNull { it.id }?.let { session.lastMessageId = it }
        return messages.map { it.toPreview(peerPhone) }
    }

    /**
     * Encrypts [text] for [peerPhone], posts it, and remembers the text locally, since this phone cannot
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
        plaintext.put(saved.id, text)
        session.lastMessageId = saved.id
        return saved.toPreview(peerPhone)
    }

    /**
     * The emoji of a reaction event from the other person, decrypted here (a ratchet message decrypts once, so
     * the result is cached). Null when it was removed or cannot be read.
     */
    fun receiveReaction(event: RealtimeEvent.Reaction, peerPhone: String): String? =
        synchronized(decryptLock) { receiveReactionUnlocked(event, peerPhone) }

    private fun receiveReactionUnlocked(event: RealtimeEvent.Reaction, peerPhone: String): String? {
        if (event.removed || peerPhone.isEmpty()) return null
        plaintext.getReaction(event.reactionId)?.let { return it }
        val emoji = try {
            e2ee.decrypt(peerPhone, event.ciphertext)
        } catch (e: Exception) {
            null
        } ?: return null
        plaintext.putReaction(event.reactionId, emoji)
        return emoji
    }

    /**
     * Decrypts one message that arrived over the socket, without fetching the thread. Null when it cannot be
     * read here, so the caller can fall back to a full refresh.
     */
    fun receive(event: RealtimeEvent.Message, peerPhone: String): MessagePreview? {
        if (peerPhone.isEmpty() || event.ciphertext.isEmpty()) return null
        return synchronized(decryptLock) { runCatching {
            ApiMessage(
                id = event.messageId,
                conversationId = event.conversationId,
                sender = ApiUser(id = event.senderId, phone = peerPhone, name = ""),
                ciphertext = event.ciphertext,
                replyTo = event.replyTo,
                createdAt = event.createdAt.ifEmpty { java.time.Instant.now().toString() },
            ).toPreview(peerPhone)
        }.getOrNull() }
    }

    /** The time shown beside a message in the chats list. */
    fun previewTime(createdAt: String): String = formatTime(createdAt)

    /**
     * Sets this phone's reaction on a message to [emoji], replacing an earlier one. The emoji is encrypted
     * for [peerPhone], so the server only ever sees ciphertext. One-to-one chats only.
     */
    fun react(conversationId: Long, peerPhone: String, messageId: Long, emoji: String) {
        if (peerPhone.isEmpty()) throw E2eeException("Reactions are only available in one-to-one chats.")
        val ciphertext = e2ee.encrypt(peerPhone, emoji)
        val reactionId = try {
            val fields = JSONObject()
                .put("conversation_id", conversationId)
                .put("message_id", messageId)
                .put("ciphertext", ciphertext)
            api.reactionFrom(realtime.request("react", fields).getJSONObject("reaction")).id
        } catch (e: RealtimeOffline) {
            api.putReaction(conversationId, messageId, ciphertext).id // no socket: the same change over REST
        }
        plaintext.putReaction(reactionId, emoji)
    }

    /** Removes this phone's reaction from a message. */
    fun unreact(conversationId: Long, messageId: Long) {
        val fields = JSONObject().put("conversation_id", conversationId).put("message_id", messageId)
        try {
            realtime.request("unreact", fields)
        } catch (e: RealtimeOffline) {
            api.deleteReaction(conversationId, messageId)
        }
    }

    /** Removes this account from the server: messages, keys, contacts, reactions. Then forgets everything on this phone. */
    fun deleteAccount() {
        api.deleteAccount()
        realtime.disconnect()
        e2ee.wipe()
        plaintext.clear()
        session.clear()
    }

    private fun ApiMessage.toPreview(peerPhone: String): MessagePreview {
        // Each emoji once, with how many people picked it. The reaction ids are kept so each one decrypts once.
        val emojiByUser = reactions.mapNotNull { r -> readReaction(r, peerPhone)?.let { r.userId to it } }.toMap()
        val mine = emojiByUser[myUserId]
        val others = emojiByUser.filterKeys { it != myUserId }
        return MessagePreview(
            id = id,
            text = readText(this),
            outgoing = sender.id == myUserId,
            time = formatTime(createdAt),
            read = false,
            sentAt = epochMillis(createdAt),
            reactions = MessagePreview.chipsOf(others, mine),
            myReaction = mine,
            replyToId = replyTo,
            othersReactions = others,
        )
    }

    /** The emoji of one reaction, from the cache first. Null when it cannot be read. */
    private fun readReaction(reaction: ApiReaction, peerPhone: String): String? =
        synchronized(decryptLock) { readReactionUnlocked(reaction, peerPhone) }

    private fun readReactionUnlocked(reaction: ApiReaction, peerPhone: String): String? {
        plaintext.getReaction(reaction.id)?.let { return it }
        // Only the other person's reactions are decrypted here. Our own are always in the cache.
        if (reaction.userId == myUserId || peerPhone.isEmpty()) return null
        val emoji = try {
            e2ee.decrypt(peerPhone, reaction.ciphertext)
        } catch (e: Exception) {
            null
        } ?: return null
        plaintext.putReaction(reaction.id, emoji)
        return emoji
    }

    /**
     * The text of one message. Uses the local cache first. A message decrypts once, so a new text is
     * cached as soon as it is read. Sent messages are cached when they are sent.
     */
    private fun readText(message: ApiMessage): String = synchronized(decryptLock) { readTextUnlocked(message) }

    private fun readTextUnlocked(message: ApiMessage): String {
        plaintext.get(message.id)?.let { return it }
        if (message.sender.id == myUserId) return SENT_ELSEWHERE
        val text = try {
            e2ee.decrypt(message.sender.phone, message.ciphertext)
        } catch (e: Exception) {
            null
        }
        if (text == null) return UNREADABLE
        plaintext.put(message.id, text)
        return text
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
        const val SENT_ELSEWHERE = "[Sent from another phone]"
        val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH)
        val DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH)

        /** Epoch milliseconds of an ISO timestamp from the server, or 0 when it cannot be read. */
        fun epochMillis(iso: String): Long = try {
            OffsetDateTime.parse(iso).toInstant().toEpochMilli()
        } catch (e: Exception) {
            0L
        }

        /** Local time of day for today, otherwise the date. */
        fun formatTime(iso: String): String = try {
            val local = OffsetDateTime.parse(iso).atZoneSameInstant(ZoneId.systemDefault())
            if (local.toLocalDate() == LocalDate.now()) local.format(TIME)
            else local.format(DATE)
        } catch (e: Exception) {
            ""
        }
    }
}
