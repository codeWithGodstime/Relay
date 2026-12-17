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
)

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
    /** Epoch milliseconds when the message was sent. 0 when unknown (not yet sent, or unparsable). */
    val sentAt: Long = 0L,
    val reactions: List<ReactionChip> = emptyList(),
    /** The emoji this phone reacted with, or null. */
    val myReaction: String? = null,
    /** Id of the message this one replies to, or null. The screen finds that message's text to quote it. */
    val replyToId: Long? = null,
) {
    /**
     * This message with this phone's reaction set to [emoji] (or removed when null). Used to update the
     * screen at once, before the server confirms.
     */
    fun withMyReaction(emoji: String?): MessagePreview {
        val others = reactions.mapNotNull { chip ->
            when {
                !chip.mine -> chip
                chip.count > 1 -> chip.copy(count = chip.count - 1, mine = false)
                else -> null
            }
        }
        val updated = if (emoji == null) {
            others
        } else {
            val at = others.indexOfFirst { it.emoji == emoji }
            if (at >= 0) others.toMutableList().also { it[at] = it[at].copy(count = it[at].count + 1, mine = true) }
            else others + ReactionChip(emoji, count = 1, mine = true)
        }
        return copy(reactions = updated, myReaction = emoji)
    }
}

/** Initials for an avatar: first and last word, or the first two letters of one word. */
fun initialsOf(name: String): String {
    val parts = name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    return when {
        parts.isEmpty() -> "?"
        parts.size >= 2 -> "${parts.first().first()}${parts.last().first()}".uppercase()
        else -> parts.first().take(2).uppercase()
    }
}
