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

data class MessagePreview(
    val id: Long,
    val text: String,
    val outgoing: Boolean,
    val time: String,
    val read: Boolean = false,
    val failed: Boolean = false,
)

/** Initials for an avatar: first and last word, or the first two letters of one word. */
fun initialsOf(name: String): String {
    val parts = name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    return when {
        parts.isEmpty() -> "?"
        parts.size >= 2 -> "${parts.first().first()}${parts.last().first()}".uppercase()
        else -> parts.first().take(2).uppercase()
    }
}
