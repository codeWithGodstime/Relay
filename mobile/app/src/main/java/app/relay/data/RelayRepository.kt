package app.relay.data

import android.content.Context
import app.relay.data.api.ApiConversation
import app.relay.data.api.ApiException
import app.relay.data.api.ApiMessage
import app.relay.data.api.ApiUser
import app.relay.data.api.RelayApi
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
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

    val isSignedIn: Boolean get() = session.isSignedIn
    val myUserId: Long get() = session.userId
    val myName: String get() = session.name
    val myPhone: String get() = session.phone

    /** Signs in by checking the phone and password against `me/`. Stores them only on success. */
    fun signIn(phone: String, password: String): ApiUser {
        session.saveCredentials(phone, password)
        try {
            val me = api.me()
            session.userId = me.id
            session.name = me.name
            session.phone = me.phone
            return me
        } catch (e: Exception) {
            session.clear()
            throw e
        }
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

    fun signOut() = session.clear()

    /** Conversations, each with its latest message as the preview. */
    fun loadChats(conversations: List<ApiConversation>): List<ChatPreview> =
        conversations.map { conversation ->
            val last = api.messages(conversation.id).lastOrNull()
            val others = conversation.others()
            ChatPreview(
                conversationId = conversation.id,
                name = conversationName(conversation),
                initials = initialsOf(conversationName(conversation)),
                preview = last?.let { MessageEnvelope.open(it.ciphertext) }.orEmpty(),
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

    fun loadMessages(conversationId: Long): List<MessagePreview> =
        api.messages(conversationId).map { it.toPreview() }

    /** Posts [text] and returns the saved message. Throws [app.relay.data.api.ApiException] on failure. */
    fun send(conversationId: Long, text: String): MessagePreview =
        api.sendMessage(conversationId, MessageEnvelope.seal(text)).toPreview()

    private fun ApiMessage.toPreview(): MessagePreview = MessagePreview(
        id = id,
        text = MessageEnvelope.open(ciphertext) ?: "[Unreadable message]",
        outgoing = sender.id == myUserId,
        time = formatTime(createdAt),
        read = false,
    )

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
        val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH)
        val DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH)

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
