package app.relay.call

import org.json.JSONObject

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

/** One STUN or TURN server, with the temporary login for TURN. */
data class IceServer(val urls: List<String>, val username: String, val credential: String)

/**
 * The encrypted part of a call event: JSON holding `call_id`, `kind`, the sender's counter `n`, and the [body], which
 * is "sdp", "candidates" or "restart". The server sends [callId] and [kind] in the clear as well, and the receiver
 * drops the event when they differ.
 */
data class CallPayload(val callId: String, val kind: String, val n: Int, val body: JSONObject) {
    /** The text to encrypt. */
    fun toJson(): String = JSONObject(body.toString()).put("call_id", callId).put("kind", kind).put("n", n).toString()

    companion object {
        /** Reads decrypted text. Null when it is not a call payload. */
        fun parse(text: String): CallPayload? = try {
            val body = JSONObject(text)
            val payload = CallPayload(body.getString("call_id"), body.getString("kind"), body.getInt("n"), body)
            listOf("call_id", "kind", "n").forEach { body.remove(it) }
            payload
        } catch (e: Exception) {
            null
        }
    }
}
