package app.relay.call

/**
 * One call event from the server. It comes again after a reconnect until it is acked, so [seq] says whether this one
 * was handled already. [ciphertext] is empty for "ringing" and "end", and only "end" has a [reason].
 */
data class CallEvent(
    val callId: String,
    val conversationId: Long,
    /** "offer", "ringing", "answer", "ice", "update" or "end". */
    val kind: String,
    val seq: Int,
    val fromPhone: String,
    val fromName: String,
    /** How long ago the server got it. */
    val ageMs: Long,
    val ciphertext: String,
    val reason: String,
)
