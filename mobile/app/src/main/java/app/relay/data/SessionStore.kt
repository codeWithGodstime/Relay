package app.relay.data

import android.content.Context

/**
 * The signed-in account. Basic auth needs the password on every request, so it is kept
 * on device.
 *
 * TODO: move the password into EncryptedSharedPreferences or the Android Keystore before release.
 */
class SessionStore(context: Context) {
    private val prefs = context.getSharedPreferences("relay_session", Context.MODE_PRIVATE)

    var userId: Long
        get() = prefs.getLong(KEY_USER_ID, 0L)
        set(value) = prefs.edit().putLong(KEY_USER_ID, value).apply()

    var phone: String
        get() = prefs.getString(KEY_PHONE, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_PHONE, value).apply()

    var name: String
        get() = prefs.getString(KEY_NAME, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_NAME, value).apply()

    /** The last conversation list from the server, as JSON. Lets the chats show at once when the app opens. */
    var conversationsJson: String
        get() = prefs.getString(KEY_CONVERSATIONS, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_CONVERSATIONS, value).apply()

    /**
     * The last contact list from the server, as JSON: everyone from the address book who is on Relay. Lets the contacts
     * show without internet. Empty until the first sync.
     */
    var contactsJson: String
        get() = prefs.getString(KEY_CONTACTS, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_CONTACTS, value).apply()

    val isSignedIn: Boolean get() = phone.isNotEmpty() && password().isNotEmpty()

    fun saveCredentials(phone: String, password: String) {
        prefs.edit().putString(KEY_PHONE, phone).putString(KEY_PASSWORD, password).apply()
    }

    fun password(): String = prefs.getString(KEY_PASSWORD, "").orEmpty()

    /** Phone and password for Basic auth, or null when signed out. */
    fun credentials(): Pair<String, String>? {
        val phone = phone
        val password = password()
        return if (phone.isNotEmpty() && password.isNotEmpty()) phone to password else null
    }

    fun clear() {
        prefs.edit().clear().apply()
    }

    private companion object {
        const val KEY_USER_ID = "user_id"
        const val KEY_PHONE = "phone"
        const val KEY_NAME = "name"
        const val KEY_PASSWORD = "password"
        const val KEY_CONVERSATIONS = "conversations"
        const val KEY_CONTACTS = "contacts"
    }
}
