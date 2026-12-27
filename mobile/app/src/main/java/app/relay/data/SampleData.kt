package app.relay.data

/**
 * Preview models the UI renders. Built from backend data by [RelayRepository].
 */
data class ContactPreview(
    val name: String,
    val initials: String,
    val phone: String,
)

data class ChatPreview(
    val conversationId: Long,
    val name: String,
    val initials: String,
    val preview: String,
    val time: String,
    val unread: Int,
    /** Other party's +234 number for 1:1 chats, empty for groups. */
    val phone: String = "",
    /** The other person is not in this phone's address book, so [name] is the one they chose themselves. */
    val unsaved: Boolean = false,
)

/** Where the unread messages of a chat began when it was opened, and how many there were. */
data class UnreadMark(val firstId: Long, val count: Int)

/** Whether a contact has the app open now, and when they last did (null when unknown). */
data class Presence(val online: Boolean, val lastSeenMs: Long?)

/** One emoji on a message: how many people chose it, and whether it is this phone's own reaction. */
data class ReactionChip(
    val emoji: String,
    val count: Int,
    val mine: Boolean,
)

data class MessagePreview(
    val id: Long,
    val text: String,
    val outgoing: Boolean,
    val time: String,
    val read: Boolean = false,
    val failed: Boolean = false,
    /** Not delivered yet because the phone is offline. It sends by itself when the connection is back. */
    val waiting: Boolean = false,
    /** The id this phone gave the message when it was typed (negative), or null for received messages. */
    val localId: Long? = null,
    /** Epoch milliseconds when the message was sent. 0 when unknown (not yet sent, or unparsable). */
    val sentAt: Long = 0L,
    val reactions: List<ReactionChip> = emptyList(),
    /** The emoji this phone reacted with, or null. */
    val myReaction: String? = null,
    /** Id of the message this one replies to, or null. The screen finds that message's text to quote it. */
    val replyToId: Long? = null,
    /** Emoji chosen by the other people in the chat, by user id. This phone's own choice is [myReaction]. */
    val othersReactions: Map<Long, String> = emptyMap(),
    /** Not a message: a note that the contact's security code changed. */
    val keyChangeNote: Boolean = false,
    /** The note is about this phone's own account (it moved to a new phone), not about the contact. */
    val keyChangeSelf: Boolean = false,
    /** Not a message: a line about a voice call. [outgoing] says who placed it. */
    val callNote: Boolean = false,
) {
    /** Identity of the row on screen. It does not change when the server numbers a message. */
    val key: Long get() = localId ?: id

    /**
     * This message with this phone's reaction set to [emoji] (or removed when null). Used to update the
     * screen at once, before the server confirms.
     */
    fun withMyReaction(emoji: String?): MessagePreview =
        copy(myReaction = emoji, reactions = chipsOf(othersReactions, emoji))

    companion object {
        /** Each emoji once, with how many people picked it, and whether it is this phone's own. */
        fun chipsOf(others: Map<Long, String>, mine: String?): List<ReactionChip> {
            val counts = linkedMapOf<String, Int>()
            others.values.forEach { counts[it] = (counts[it] ?: 0) + 1 }
            if (mine != null) counts[mine] = (counts[mine] ?: 0) + 1
            return counts.map { (emoji, count) -> ReactionChip(emoji, count, mine = emoji == mine) }
        }
    }
}

/** The text of the line for a call that was not answered here. */
const val MISSED_CALL_TEXT = "Missed voice call"

/** The text of the line for a call that was answered and lasted [seconds]. Minutes are rounded down. */
fun callDurationText(seconds: Long): String =
    if (seconds < 60) "Voice call, $seconds sec" else "Voice call, ${seconds / 60} min"

/** Initials for an avatar: first and last word, or the first two letters of one word. */
fun initialsOf(name: String): String {
    val parts = name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    return when {
        parts.isEmpty() -> "?"
        parts.size >= 2 -> "${parts.first().first()}${parts.last().first()}".uppercase()
        else -> parts.first().take(2).uppercase()
    }
}
