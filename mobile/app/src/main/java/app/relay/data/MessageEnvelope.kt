package app.relay.data

import android.util.Base64

/**
 * Turns message text into the `ciphertext` string the backend stores, and back.
 *
 * WARNING: this is NOT encryption. It is base64 of the UTF-8 text, so the server can read every
 * message. It exists so the send and receive path works end to end. Replace the body of [seal]
 * and [open] with libsignal sessions (see CLAUDE.md, "Open decisions") before any real use.
 */
object MessageEnvelope {

    fun seal(text: String): String =
        Base64.encodeToString(text.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)

    /** Returns the text, or null when the payload is not something this client produced. */
    fun open(ciphertext: String): String? = try {
        String(Base64.decode(ciphertext, Base64.DEFAULT), Charsets.UTF_8)
    } catch (e: IllegalArgumentException) {
        null
    }
}
