package app.relay.data.api

import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong

/** Something that happened on the server that this phone should react to. */
sealed class RealtimeEvent {
    /**
     * A new message for this phone in [conversationId]. [deliveryId] is acked once it is stored. [ciphertext]
     * is decrypted with [senderPhone]'s session.
     */
    data class Message(
        val deliveryId: Long,
        val conversationId: Long,
        val messageId: Long,
        val senderId: Long = 0L,
        val senderPhone: String = "",
        val ciphertext: String = "",
        val replyTo: Long? = null,
        val createdAt: String = "",
    ) : RealtimeEvent()

    /** [name] started (active) or stopped typing in [conversationId]. */
    data class Typing(val conversationId: Long, val userId: Long, val name: String, val active: Boolean) : RealtimeEvent()

    /** A conversation that includes this account was created. */
    data class Conversation(val conversationId: Long) : RealtimeEvent()

    /**
     * Someone reacted to, or removed a reaction from, [messageId] in [conversationId]. [ciphertext] is the emoji
     * encrypted for this phone, decrypted with [userPhone]'s session; it is empty when [removed].
     */
    data class Reaction(
        val deliveryId: Long,
        val conversationId: Long,
        val messageId: Long,
        val userId: Long,
        val userPhone: String,
        val ciphertext: String,
        val removed: Boolean,
    ) : RealtimeEvent()

    /** The socket opened (or re-opened). The app can catch up on anything missed. */
    data object Connected : RealtimeEvent()

    /** The server is running short of one-time pre-keys for this account. Upload more. */
    data object KeysLow : RealtimeEvent()
}

/** The socket is not open, so the caller should use the REST call instead. */
class RealtimeOffline : Exception("Not connected.")

/**
 * One WebSocket to `/ws/chat/` for as long as the app is signed in. It carries everything live:
 *  - server to phone: pushed events (messages, reactions, typing, key stock, revoked sign-in);
 *  - phone to server: requests with an answer (send, react, unreact) and typing state.
 * Nothing here polls. The socket authenticates once, when it opens (same Basic header as REST).
 *
 * It reconnects with a growing delay (2 s up to 30 s) until [disconnect] is called. On each open it asks for
 * every pending delivery. A refused sign-in (4401) is not retried.
 *
 * A message or reaction is stored by [onDelivery] before it is shown and before it is acked. If storing fails,
 * nothing is acked and the server sends it again on the next connect.
 */
class RealtimeClient(
    /** Full WebSocket URL, e.g. `wss://host/ws/chat/`. Comes from BuildConfig.WS_URL, set at build time. */
    private val url: String,
    private val credentials: () -> Pair<String, String>?,
    /** Stores one delivery on this phone. Returns true when it is safely stored, so it can be acked. */
    private val onDelivery: (RealtimeEvent) -> Boolean,
) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .pingInterval(25, TimeUnit.SECONDS) // keeps the socket open through proxies
        .build()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _events = MutableSharedFlow<RealtimeEvent>(extraBufferCapacity = 256)
    val events: SharedFlow<RealtimeEvent> = _events.asSharedFlow()

    @Volatile
    private var socket: WebSocket? = null

    @Volatile
    private var wanted = false

    @Volatile
    private var connected = false

    private var backoffMs = MIN_BACKOFF_MS

    /** Requests waiting for the server's answer, by request id. */
    private val pending = ConcurrentHashMap<String, CompletableFuture<JSONObject>>()
    private val nextRequestId = AtomicLong(1)

    /** Opens the socket and keeps it open until [disconnect]. Safe to call more than once. */
    @Synchronized
    fun connect() {
        if (wanted) return
        wanted = true
        open()
    }

    @Synchronized
    fun disconnect() {
        wanted = false
        connected = false
        socket?.close(NORMAL_CLOSURE, "signed out")
        socket = null
        pending.values.forEach { it.completeExceptionally(RealtimeOffline()) }
        pending.clear()
    }

    /** True when the socket is open and the typing state was handed to it. */
    fun sendTyping(conversationId: Long, active: Boolean): Boolean {
        if (!connected) return false
        val body = JSONObject()
            .put("type", "typing")
            .put("conversation_id", conversationId)
            .put("active", active)
        return socket?.send(body.toString()) ?: false
    }

    /**
     * Sends one request and waits for the server's answer (usually a few milliseconds). Returns the answer
     * JSON. Throws [RealtimeOffline] when the socket is not open, [ApiException] when the server refuses
     * (with its status), and [ApiException] with code 0 when no answer comes in time.
     */
    fun request(type: String, fields: JSONObject, timeoutMs: Long = REQUEST_TIMEOUT_MS): JSONObject {
        val ws = socket
        if (!connected || ws == null) throw RealtimeOffline()
        val id = nextRequestId.getAndIncrement().toString()
        val future = CompletableFuture<JSONObject>()
        pending[id] = future
        val startedAt = System.nanoTime()
        try {
            val body = JSONObject(fields.toString()).put("type", type).put("id", id)
            if (!ws.send(body.toString())) throw RealtimeOffline()
            val answer = try {
                future.get(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (e: TimeoutException) {
                throw ApiException(0, "Can't reach Relay. Check your connection.")
            }
            Log.d(TAG, "$type answered in ${(System.nanoTime() - startedAt) / 1_000_000} ms")
            if (answer.optString("type") == "error") {
                throw ApiException(answer.optInt("status", 400), answer.optString("detail", "Request failed."))
            }
            return answer
        } finally {
            pending.remove(id)
        }
    }

    @Synchronized
    private fun open() {
        val (phone, password) = credentials() ?: return
        val token = Base64.encodeToString("$phone:$password".toByteArray(), Base64.NO_WRAP)
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Basic $token")
            .build()
        socket = client.newWebSocket(request, listener)
    }

    private fun scheduleReconnect() {
        if (!wanted) return
        val wait = backoffMs
        backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
        scope.launch {
            delay(wait)
            synchronized(this@RealtimeClient) { if (wanted && !connected) open() }
        }
    }

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            connected = true
            backoffMs = MIN_BACKOFF_MS
            // Ask for everything this phone has not stored yet. The server answers with ordinary delivery events.
            webSocket.send(JSONObject().put("type", "resume").put("id", "resume").toString())
            _events.tryEmit(RealtimeEvent.Connected)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val json = try {
                JSONObject(text)
            } catch (e: Exception) {
                return
            }
            when (json.optString("type")) {
                "ack", "error" -> {
                    // Answers to requests. Resume answers have no waiting caller, so they are simply dropped.
                    pending[json.optString("id")]?.complete(json)
                }
                else -> parse(json)?.let { event ->
                    val deliveryId = when (event) {
                        is RealtimeEvent.Message -> event.deliveryId
                        is RealtimeEvent.Reaction -> event.deliveryId
                        else -> 0L
                    }
                    if (deliveryId > 0L) {
                        // Stored before anything shows it. If storing fails, nothing is acked and the server resends it.
                        if (!runCatching { onDelivery(event) }.getOrDefault(false)) return
                        webSocket.send(JSONObject().put("type", "ack").put("ids", JSONArray().put(deliveryId)).toString())
                    }
                    _events.tryEmit(event)
                }
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            connected = false
            failPending()
            // 4401 means the account is not signed in any more. Retrying cannot help until the user signs in again.
            if (code != UNAUTHORIZED) scheduleReconnect()
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            connected = false
            failPending()
            if (response?.code != 401 && response?.code != 403) scheduleReconnect()
        }
    }

    private fun failPending() {
        pending.values.forEach { it.completeExceptionally(RealtimeOffline()) }
        pending.clear()
    }

    private fun parse(json: JSONObject): RealtimeEvent? = try {
        when (json.getString("type")) {
            "message" -> RealtimeEvent.Message(
                deliveryId = json.getLong("delivery_id"),
                conversationId = json.getLong("conversation_id"),
                messageId = json.getLong("message_id"),
                senderId = json.getLong("sender_id"),
                senderPhone = json.getString("sender_phone"),
                ciphertext = json.getString("ciphertext"),
                replyTo = if (json.isNull("reply_to")) null else json.getLong("reply_to"),
                createdAt = json.getString("created_at"),
            )
            "typing" -> RealtimeEvent.Typing(
                json.getLong("conversation_id"),
                json.getLong("user_id"),
                json.getString("name"),
                json.getBoolean("active"),
            )
            "conversation" -> RealtimeEvent.Conversation(json.getLong("conversation_id"))
            "reaction" -> RealtimeEvent.Reaction(
                deliveryId = json.getLong("delivery_id"),
                conversationId = json.getLong("conversation_id"),
                messageId = json.getLong("message_id"),
                userId = json.getLong("user_id"),
                userPhone = json.getString("user_phone"),
                ciphertext = json.optString("ciphertext", ""),
                removed = json.optBoolean("removed", false),
            )
            "keys_low" -> RealtimeEvent.KeysLow
            else -> null // ready, pong: nothing for the screens to do
        }
    } catch (e: Exception) {
        null
    }

    private companion object {
        const val NORMAL_CLOSURE = 1000
        const val UNAUTHORIZED = 4401
        const val MIN_BACKOFF_MS = 2_000L
        const val MAX_BACKOFF_MS = 30_000L
        const val REQUEST_TIMEOUT_MS = 8_000L
        const val TAG = "RelayRealtime"
    }
}
