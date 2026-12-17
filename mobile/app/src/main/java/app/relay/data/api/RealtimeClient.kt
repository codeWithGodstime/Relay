package app.relay.data.api

import android.util.Base64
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
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Something that happened on the server that this phone should react to. */
sealed class RealtimeEvent {
    /**
     * A new message was stored in [conversationId]. It carries the ciphertext, so the screen decrypts and
     * shows just this message. [senderId] lets the phone skip its own sends, which it already shows.
     */
    data class Message(
        val conversationId: Long,
        val messageId: Long,
        val senderId: Long = 0L,
        val ciphertext: String = "",
        val replyTo: Long? = null,
        val createdAt: String = "",
    ) : RealtimeEvent()

    /** [name] started (active) or stopped typing in [conversationId]. */
    data class Typing(val conversationId: Long, val userId: Long, val name: String, val active: Boolean) : RealtimeEvent()

    /** A conversation that includes this account was created. */
    data class Conversation(val conversationId: Long) : RealtimeEvent()

    /** Someone reacted to, or removed a reaction from, [messageId] in [conversationId]. */
    data class Reaction(val conversationId: Long, val messageId: Long, val userId: Long) : RealtimeEvent()
}

/**
 * One WebSocket to `/ws/chat/` for as long as the app is signed in. The server pushes events
 * (see backend `chat/realtime.py`). The phone sends typing state and keep-alive pings.
 *
 * The handshake uses the same HTTP Basic header as the REST calls. It reconnects with a growing
 * delay (2 s up to 30 s) until [disconnect] is called. When the socket is down, the screens fall
 * back to the slower REST polling, so nothing is lost.
 */
class RealtimeClient(
    /** Full WebSocket URL, e.g. `wss://host/ws/chat/`. Comes from BuildConfig.WS_URL, set at build time. */
    private val url: String,
    private val credentials: () -> Pair<String, String>?,
) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .pingInterval(25, TimeUnit.SECONDS) // keeps the socket open through proxies
        .build()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _events = MutableSharedFlow<RealtimeEvent>(extraBufferCapacity = 64)
    val events: SharedFlow<RealtimeEvent> = _events.asSharedFlow()

    @Volatile
    private var socket: WebSocket? = null

    @Volatile
    private var wanted = false

    @Volatile
    private var connected = false

    private var backoffMs = MIN_BACKOFF_MS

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
    }

    /** True when the socket is open and the message was handed to it. */
    fun sendTyping(conversationId: Long, active: Boolean): Boolean {
        if (!connected) return false
        val body = JSONObject()
            .put("type", "typing")
            .put("conversation_id", conversationId)
            .put("active", active)
        return socket?.send(body.toString()) ?: false
    }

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
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val event = parse(text) ?: return
            _events.tryEmit(event)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            connected = false
            // 4401 means the credentials were refused. Retrying cannot help until the user signs in again.
            if (code != UNAUTHORIZED) scheduleReconnect()
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            connected = false
            if (response?.code != 401 && response?.code != 403) scheduleReconnect()
        }
    }

    private fun parse(text: String): RealtimeEvent? = try {
        val json = JSONObject(text)
        when (json.getString("type")) {
            "message" -> RealtimeEvent.Message(
                conversationId = json.getLong("conversation_id"),
                messageId = json.getLong("message_id"),
                senderId = json.getLong("sender_id"),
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
                json.getLong("conversation_id"),
                json.getLong("message_id"),
                json.getLong("user_id"),
            )
            else -> null // ready, pong, error: nothing for the screens to do
        }
    } catch (e: Exception) {
        null
    }

    private companion object {
        const val NORMAL_CLOSURE = 1000
        const val UNAUTHORIZED = 4401
        const val MIN_BACKOFF_MS = 2_000L
        const val MAX_BACKOFF_MS = 30_000L
    }
}
