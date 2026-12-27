package app.relay.data.api

import android.util.Base64
import app.relay.BuildConfig
import app.relay.call.IceServer
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** A reply from the server that is not a success, or no reply at all. */
class ApiException(val code: Int, message: String) : Exception(message)

/** The server's user shape: `{id, phone, name}`. */
data class ApiUser(val id: Long, val phone: String, val name: String)

data class ApiConversation(
    val id: Long,
    val isGroup: Boolean,
    val title: String,
    val participants: List<ApiUser>,
    val createdAt: String,
)

/** A message as the server returns it after a send. The server keeps it only until the recipient acks it. */
data class ApiMessage(
    val id: Long,
    val conversationId: Long,
    val sender: ApiUser,
    val ciphertext: String,
    val replyTo: Long?,
    val createdAt: String,
)

/** Server view of this account's pre-key stock. `low` means the phone should upload more one-time keys. */
data class ApiKeyStatus(
    val identityUploaded: Boolean,
    /** Id of the signed pre-key the server currently serves, or null before the identity is uploaded. */
    val signedPreKeyId: Int?,
    val oneTimePreKeys: Int,
    val low: Boolean,
    val maxOneTimePreKeys: Int,
)

/** A signed pre-key or the Kyber pre-key: id, public key, and the identity key's signature over it. */
data class ApiSignedPreKey(val id: Int, val publicKey: ByteArray, val signature: ByteArray)

/** Everything this phone publishes so others can start a session with it. */
data class ApiIdentityUpload(
    val registrationId: Int,
    val identityKey: ByteArray,
    val signedPreKey: ApiSignedPreKey,
    val kyberPreKey: ApiSignedPreKey,
)

data class ApiOneTimePreKey(val id: Int, val publicKey: ByteArray)

/** What a sender gets from `keys/bundle/<phone>/`. [oneTimePreKey] is null when the peer has none left. */
data class ApiBundle(
    val deviceId: Int,
    val registrationId: Int,
    val identityKey: ByteArray,
    val signedPreKey: ApiSignedPreKey,
    val kyberPreKey: ApiSignedPreKey,
    val oneTimePreKey: ApiOneTimePreKey?,
)

/**
 * Thin client for `backend/chat`. Every call except [register] sends HTTP Basic auth
 * with the phone number and password. All calls block, so run them off the main thread.
 */
class RelayApi(
    private val baseUrl: String = BuildConfig.API_BASE_URL,
    private val credentials: () -> Pair<String, String>?,
) {

    /** Asks the server to text a six-digit code to a new number. A number that already has an account moves to this phone. */
    fun requestCode(phone: String) {
        request("POST", "otp/request/", JSONObject().put("phone", phone), auth = false)
    }

    /** Checks the code. Returns the token that [register] needs. A wrong code is an [ApiException] with code 400. */
    fun verifyCode(phone: String, code: String): String {
        val body = JSONObject().put("phone", phone).put("code", code)
        return JSONObject(request("POST", "otp/verify/", body, auth = false)).getString("verification_token")
    }

    fun register(phone: String, name: String, password: String, verificationToken: String): ApiUser {
        val body = JSONObject()
            .put("phone", phone)
            .put("name", name)
            .put("password", password)
            .put("verification_token", verificationToken)
        return parseUser(request("POST", "register/", body, auth = false))
    }

    fun me(): ApiUser = parseUser(request("GET", "me/"))

    /** Deletes this account on the server, with its messages, keys, contacts and reactions. */
    fun deleteAccount() {
        request("DELETE", "me/")
    }

    /** The server's conversation list as JSON text, so the phone can keep a copy. Read it with [parseConversations]. */
    fun conversationsJson(): String = request("GET", "conversations/")

    fun parseConversations(json: String): List<ApiConversation> {
        val array = JSONArray(json)
        return List(array.length()) { parseConversation(array.getJSONObject(it)) }
    }

    /** Starts a conversation with the given numbers. The caller is added automatically. */
    fun startConversation(phones: List<String>, title: String = ""): ApiConversation {
        val body = JSONObject()
            .put("phones", JSONArray(phones))
            .put("title", title)
        return parseConversation(JSONObject(request("POST", "conversations/", body)))
    }

    /** The signed-in user's contacts as JSON text, so the phone can keep a copy. Read it with [parseContacts]. */
    fun contactsJson(): String = request("GET", "contacts/")

    fun parseContacts(json: String): List<ApiUser> {
        val array = JSONArray(json)
        return List(array.length()) { parseUser(array.getJSONObject(it)) }
    }

    /**
     * Adds a contact by +234 number. 404 when no account has that number, 409 when it is already a
     * contact, 400 for an invalid number.
     */
    fun addContact(phone: String): ApiUser {
        val body = JSONObject().put("phone", phone)
        return parseUser(request("POST", "contacts/", body))
    }

    /**
     * Sends hashed address book numbers. The server saves the ones that are on Relay as contacts, so [contactsJson]
     * returns them afterwards. Send at most 1000 hashes per call.
     */
    fun syncContacts(hashes: List<String>) {
        request("POST", "contacts/sync/", JSONObject().put("hashes", JSONArray(hashes)))
    }

    /** Posts an encrypted message over REST. Used only when the socket is closed; see [RealtimeClient.request]. */
    fun sendMessage(
        conversationId: Long,
        ciphertext: String,
        recipientKey: String,
        replyTo: Long? = null,
        clientId: String? = null,
    ): ApiMessage {
        val body = JSONObject().put("ciphertext", ciphertext).put("recipient_identity_key", recipientKey)
        if (replyTo != null) body.put("reply_to", replyTo)
        if (clientId != null) body.put("client_id", clientId)
        return parseMessage(JSONObject(request("POST", "conversations/$conversationId/messages/", body)))
    }

    /** Sets this account's reaction on a message, replacing any earlier one. [ciphertext] is the encrypted emoji. */
    fun putReaction(conversationId: Long, messageId: Long, ciphertext: String, recipientKey: String) {
        val body = JSONObject().put("ciphertext", ciphertext).put("recipient_identity_key", recipientKey)
        request("PUT", "conversations/$conversationId/messages/$messageId/reaction/", body)
    }

    /** Removes this account's reaction from a message. Removing one that is not there is not an error. */
    fun deleteReaction(conversationId: Long, messageId: Long) {
        request("DELETE", "conversations/$conversationId/messages/$messageId/reaction/")
    }

    /** Whether the server has our identity and how many one-time pre-keys it holds. */
    fun keyStatus(): ApiKeyStatus {
        val json = JSONObject(request("GET", "keys/status/"))
        return ApiKeyStatus(
            identityUploaded = json.getBoolean("identity_uploaded"),
            signedPreKeyId = if (json.isNull("signed_prekey_id")) null else json.getInt("signed_prekey_id"),
            oneTimePreKeys = json.getInt("one_time_prekeys"),
            low = json.getBoolean("low"),
            maxOneTimePreKeys = json.getInt("max_one_time_prekeys"),
        )
    }

    /** Records this phone model on the account. Repeating the same model only refreshes its last-seen time. */
    fun registerDevice(model: String) {
        request("POST", "devices/", JSONObject().put("model", model))
    }

    /** Stores the token that wakes this phone for a call. An empty one only says that this app can take calls. */
    fun uploadPushToken(token: String) {
        request("PUT", "push-token/", JSONObject().put("token", token))
    }

    /** Publishes (or replaces) this phone's identity, signed pre-key and Kyber pre-key. */
    fun uploadIdentity(upload: ApiIdentityUpload) {
        val body = JSONObject()
            .put("registration_id", upload.registrationId)
            .put("identity_key", b64(upload.identityKey))
            .put("signed_prekey", signedPreKeyJson(upload.signedPreKey))
            .put("kyber_prekey", signedPreKeyJson(upload.kyberPreKey))
        request("PUT", "keys/identity/", body)
    }

    /** Replaces the signed pre-key and Kyber pre-key on the server. One-time pre-keys are kept. */
    fun rotateSignedPreKey(signed: ApiSignedPreKey, kyber: ApiSignedPreKey) {
        val body = JSONObject()
            .put("signed_prekey", signedPreKeyJson(signed))
            .put("kyber_prekey", signedPreKeyJson(kyber))
        request("PUT", "keys/signed-prekey/", body)
    }

    /** Adds one-time pre-keys. Returns how many the server holds afterwards. */
    fun uploadPreKeys(keys: List<ApiOneTimePreKey>): Int {
        val array = JSONArray()
        keys.forEach { array.put(JSONObject().put("key_id", it.id).put("public_key", b64(it.publicKey))) }
        return JSONObject(request("POST", "keys/prekeys/", JSONObject().put("prekeys", array))).getInt("remaining")
    }

    /** The keys needed to start a session with [phone]. The server hands out one one-time key per call. */
    fun preKeyBundle(phone: String): ApiBundle {
        val json = JSONObject(request("GET", "keys/bundle/$phone/"))
        val oneTime = if (json.isNull("one_time_prekey")) null else json.getJSONObject("one_time_prekey").let {
            ApiOneTimePreKey(id = it.getInt("id"), publicKey = unb64(it.getString("public_key")))
        }
        return ApiBundle(
            deviceId = json.getInt("device_id"),
            registrationId = json.getInt("registration_id"),
            identityKey = unb64(json.getString("identity_key")),
            signedPreKey = parseSignedPreKey(json.getJSONObject("signed_prekey")),
            kyberPreKey = parseSignedPreKey(json.getJSONObject("kyber_prekey")),
            oneTimePreKey = oneTime,
        )
    }

    /** Says in a conversation that this user is typing. Send it again while typing; the server forgets after a few seconds. */
    fun startTyping(conversationId: Long) {
        request("POST", "conversations/$conversationId/typing/")
    }

    /** Clears the typing state, for example when the message is sent. */
    fun stopTyping(conversationId: Long) {
        request("DELETE", "conversations/$conversationId/typing/")
    }

    /** Names of the other participants who are typing in [conversationId] right now. */
    fun typingNames(conversationId: Long): List<String> {
        val array = JSONObject(request("GET", "conversations/$conversationId/typing/")).getJSONArray("typing")
        return List(array.length()) { array.getJSONObject(it).getString("name") }
    }

    /** The STUN and TURN servers for a call. The login is temporary. Empty when the server has none. */
    fun iceServers(): List<IceServer> {
        val array = JSONObject(request("GET", "calls/ice/")).getJSONArray("ice_servers")
        return List(array.length()) { index ->
            val server = array.getJSONObject(index)
            val urls = server.getJSONArray("urls")
            IceServer(
                urls = List(urls.length()) { urls.getString(it) },
                username = server.getString("username"),
                credential = server.getString("credential"),
            )
        }
    }

    private fun signedPreKeyJson(key: ApiSignedPreKey): JSONObject = JSONObject()
        .put("id", key.id)
        .put("public_key", b64(key.publicKey))
        .put("signature", b64(key.signature))

    private fun parseSignedPreKey(json: JSONObject) = ApiSignedPreKey(
        id = json.getInt("id"),
        publicKey = unb64(json.getString("public_key")),
        signature = unb64(json.getString("signature")),
    )

    private fun b64(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)

    private fun unb64(text: String): ByteArray = Base64.decode(text, Base64.NO_WRAP)

    /**
     * A kept-alive socket that the server has already closed fails on its first use, with no reply at all.
     * Retry once on a fresh socket, but only when repeating the call cannot do harm: reads, deletes, and the
     * sign-up calls (no account yet). A POST that is signed in (a message, a contact) is never repeated.
     */
    private fun request(
        method: String,
        path: String,
        body: JSONObject? = null,
        auth: Boolean = true,
    ): String {
        val repeatable = method != "POST" || !auth
        return try {
            send(method, path, body, auth)
        } catch (e: ApiException) {
            if (e.code == 0 && repeatable) send(method, path, body, auth) else throw e
        }
    }

    private fun send(
        method: String,
        path: String,
        body: JSONObject?,
        auth: Boolean,
    ): String {
        val connection = (URL(baseUrl + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 10_000
            readTimeout = 15_000
            setRequestProperty("Accept", "application/json")
            if (auth) {
                val (phone, password) = credentials()
                    ?: throw ApiException(401, "Not signed in")
                val token = Base64.encodeToString("$phone:$password".toByteArray(), Base64.NO_WRAP)
                setRequestProperty("Authorization", "Basic $token")
            }
        }
        try {
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(body.toString().toByteArray()) }
            }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (status !in 200..299) throw ApiException(status, errorMessage(text, status))
            return text
        } catch (e: IOException) {
            // A broken connection must not go back to the pool.
            connection.disconnect()
            throw ApiException(0, "Can't reach Relay. Check your connection.")
        }
        // No disconnect on success: the body was read and closed, so the socket stays open for the next call
        // and skips a new TLS handshake.
    }

    /** DRF errors are JSON: `{"detail": "..."}` or `{"field": ["msg"]}`. Show the first message. */
    private fun errorMessage(text: String, status: Int): String {
        return try {
            val json = JSONObject(text)
            when {
                json.has("detail") -> json.getString("detail")
                else -> {
                    val key = json.keys().asSequence().firstOrNull() ?: return "Request failed ($status)"
                    val value = json.get(key)
                    if (value is JSONArray && value.length() > 0) value.getString(0) else value.toString()
                }
            }
        } catch (e: Exception) {
            "Request failed ($status)"
        }
    }

    private fun parseUser(text: String): ApiUser = parseUser(JSONObject(text))

    private fun parseUser(json: JSONObject) = ApiUser(
        id = json.getLong("id"),
        phone = json.getString("phone"),
        name = json.getString("name"),
    )

    private fun parseConversation(json: JSONObject): ApiConversation {
        val participants = json.getJSONArray("participants")
        return ApiConversation(
            id = json.getLong("id"),
            isGroup = json.getBoolean("is_group"),
            title = json.optString("title", ""),
            participants = List(participants.length()) { parseUser(participants.getJSONObject(it)) },
            createdAt = json.getString("created_at"),
        )
    }

    /** A message from a socket answer or a REST body, in the same shape. */
    fun messageFrom(json: JSONObject): ApiMessage = parseMessage(json)

    private fun parseMessage(json: JSONObject): ApiMessage = ApiMessage(
        id = json.getLong("id"),
        conversationId = json.getLong("conversation"),
        sender = parseUser(json.getJSONObject("sender")),
        ciphertext = json.getString("ciphertext"),
        replyTo = if (json.isNull("reply_to")) null else json.getLong("reply_to"),
        createdAt = json.getString("created_at"),
    )
}
