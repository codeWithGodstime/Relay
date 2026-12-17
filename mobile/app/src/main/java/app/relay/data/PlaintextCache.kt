package app.relay.data

import android.content.Context

/**
 * Message text this phone has already read or sent, keyed by server message id.
 *
 * A Double Ratchet message can be decrypted only once: the key that opens it is then gone. The chat
 * screen reloads every message on each poll, so the decrypted text is kept here. The server never
 * sees this. It is cleared on sign-out.
 */
class PlaintextCache(context: Context) {
    private val prefs = context.getSharedPreferences("relay_plaintext", Context.MODE_PRIVATE)

    @Synchronized
    fun get(messageId: Long): String? = prefs.getString(key(messageId), null)

    @Synchronized
    fun put(messageId: Long, text: String) {
        prefs.edit().putString(key(messageId), text).apply()
    }

    @Synchronized
    fun clear() {
        prefs.edit().clear().apply()
    }

    private fun key(messageId: Long) = "m/$messageId"
}
