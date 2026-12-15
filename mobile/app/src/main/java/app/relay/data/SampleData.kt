package app.relay.data

/**
 * Sample data copied from the Stitch designs (Nigerian sample names).
 * Replace with repository data once the backend endpoints are wired.
 */
data class ContactPreview(
    val name: String,
    val initials: String,
    val phone: String,
)

data class ChatPreview(
    val name: String,
    val initials: String,
    val preview: String,
    val time: String,
    val unread: Int,
)

data class MessagePreview(
    val id: Long,
    val text: String,
    val outgoing: Boolean,
    val time: String,
    val read: Boolean = false,
    val failed: Boolean = false,
)

val sampleChats = listOf(
    ChatPreview("Amaka Okafor", "AO", "Sent the transfer receipt, please confirm.", "9:41 AM", 2),
    ChatPreview("Chinedu Eze", "CE", "Are we still meeting at Victoria Island?", "9:18 AM", 0),
    ChatPreview("Tunde Bakare", "TB", "Let me know when you get to the office.", "Yesterday", 1),
    ChatPreview("Ngozi Adeyemi", "NA", "Thanks for the update, appreciate it!", "Yesterday", 0),
    ChatPreview("Emeka Nwosu", "EN", "I'll call you once the network is stable.", "Tue", 0),
)

val sampleContacts = listOf(
    ContactPreview("Amaka Okafor", "AO", "+234 803 412 8891"),
    ContactPreview("Chinedu Eze", "CE", "+234 812 904 3310"),
    ContactPreview("Tunde Adeyemi", "TA", "+234 706 551 0924"),
    ContactPreview("Zainab Bello", "ZB", "+234 809 227 6415"),
)

val sampleThread = listOf(
    MessagePreview(1, "Good morning! Did the dispatch rider drop off the documents at Victoria Island?", outgoing = false, time = "09:38 AM"),
    MessagePreview(2, "Yes, just received them at reception. Everything is signed and intact.", outgoing = true, time = "09:40 AM", read = true),
    MessagePreview(3, "Awesome, thank you! I will send over the updated invoice shortly.", outgoing = false, time = "09:41 AM"),
)
