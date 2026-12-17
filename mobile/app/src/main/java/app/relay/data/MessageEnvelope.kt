package app.relay.data

import android.util.Base64
import org.json.JSONObject

/**
 * The `ciphertext` string the backend stores: a small JSON object around one libsignal message.
 *
 *   {"v": 1, "type": 3, "body": "<base64 of the serialized libsignal message>"}
 *
 * `type` is libsignal's CiphertextMessage type: 3 = PREKEY_TYPE (the first message of a session, it
 * carries the keys the receiver needs to start it), 2 = WHISPER_TYPE (every later message). The server
 * reads none of this. It only stores and returns the string.
 */
object MessageEnvelope {
    const val VERSION = 1

    class Parsed(val type: Int, val body: ByteArray)

    fun wrap(type: Int, body: ByteArray): String = JSONObject()
        .put("v", VERSION)
        .put("type", type)
        .put("body", Base64.encodeToString(body, Base64.NO_WRAP))
        .toString()

    /** Returns the type and body, or null when the string is not an envelope of this version. */
    fun unwrap(ciphertext: String): Parsed? = try {
        val json = JSONObject(ciphertext)
        if (json.getInt("v") != VERSION) null
        else Parsed(json.getInt("type"), Base64.decode(json.getString("body"), Base64.NO_WRAP))
    } catch (e: Exception) {
        null
    }
}
