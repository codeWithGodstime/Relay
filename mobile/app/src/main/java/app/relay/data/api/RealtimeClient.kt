package app.relay.data.api

import android.util.Base64
import android.util.Log
import app.relay.call.CallEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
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
import java.util.concurrent.ExecutionException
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
        /** "message", or "key_changed": a participant's identity key changed. Its ciphertext is empty. */
        val kind: String = "message",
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

    /**
     * [recipientPhone] could not decrypt [messageId], which this phone sent. Encrypt it again for their current key.
     * [attempt] counts the requests for this message, from 1.
     */
    data class Resend(
        val conversationId: Long,
        val messageId: Long,
        val recipientPhone: String,
        val attempt: Int,
    ) : RealtimeEvent()

    /**
     * [phone]'s identity key changed: they reinstalled or moved to a new phone. Any session built on the old key
     * must go, and this phone's messages that failed while their keys were missing can be sent again. The server
     * repeats it on every connect until this phone answers with `identity_ack` and [changeId]. [identityKey] is their
     * key now (base64), or null while their new phone has not published one.
     */
    data class IdentityChanged(val changeId: Long, val phone: String, val identityKey: String?) : RealtimeEvent()

    /** [phone] opened or left the app. [lastSeenAt] is an ISO time, or null when they never opened it. */
    data class Presence(val phone: String, val online: Boolean, val lastSeenAt: String?) : RealtimeEvent()

    /** This phone's own socket went down, so what it knew about who is online is out of date. */
    data object Disconnected : RealtimeEvent()

    /** The socket opened (or re-opened). The app can catch up on anything missed. */
    data object Connected : RealtimeEvent()

    /** The server is running short of one-time pre-keys for this account. Upload more. */
    data object KeysLow : RealtimeEvent()
}

/** The signed-in screens are open. Each window adds its own suffix. */
const val OWNER_APP = "app"

/** A call is ringing or running, which can be with no screen open. */
const val OWNER_CALL = "call"

/** The socket is not open, so the caller should use the REST call instead. */
class RealtimeOffline : Exception("Not connected.")

/**
 * One WebSocket to `/ws/chat/` for as long as something needs it (see [connect]). It carries everything live:
 *  - server to phone: pushed events (messages, reactions, typing, key stock, revoked sign-in);
 *  - phone to server: requests with an answer (send, react, unreact, retry, resend) and typing state.
 * Nothing here polls. The socket authenticates once, when it opens (same Basic header as REST).
 *
 * It reconnects with a growing delay (1 s up to 30 s) while it has an owner, and at once on [reconnectNow]
 * (the app came back to the front, or a network appeared). On each open it asks for
 * every pending delivery. A refused sign-in (4401) is not retried.
 *
 * Call events go to [onCall] only, never to [events], whose buffer can drop items. They are not acked here.
 *
 * A message or reaction is stored by [onDelivery] before it is shown and before it is acked. If storing fails,
 * nothing is acked and the server sends it again on the next connect. The same goes for a message this phone
 * cannot decrypt, while its sender is asked to encrypt it again.
 */
class RealtimeClient(
    /** Full WebSocket URL, e.g. `wss://host/ws/chat/`. Comes from BuildConfig.WS_URL, set at build time. */
    private val url: String,
    private val credentials: () -> Pair<String, String>?,
    /**
     * Stores one delivery on this phone. Returns true when it is safely stored, so it can be acked. Also gets each
     * [RealtimeEvent.IdentityChanged], before any message that follows it; that one is acked by the callee later.
     */
    private val onDelivery: (RealtimeEvent) -> Boolean,
    /**
     * Gets each call event, on the socket's thread and in the order they arrive, so it must not block. Whoever handles
     * the event acks it with `call_ack`.
     */
    private val onCall: (CallEvent) -> Unit,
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

    /** Who needs the socket open right now: [OWNER_APP], [OWNER_CALL]. Guarded by the lock. */
    private val owners = mutableSetOf<String>()

    private val wanted: Boolean get() = owners.isNotEmpty()

    @Volatile
    private var connected = false

    private var backoffMs = MIN_BACKOFF_MS

    /** The app is in front. The server shows this account as online while it is. */
    @Volatile
    private var foreground = false

    /** Requests waiting for the server's answer, by request id. */
    private val pending = ConcurrentHashMap<String, CompletableFuture<JSONObject>>()
    private val nextRequestId = AtomicLong(1)

    /**
     * Adds [owner]. The first owner opens the socket, which stays open until the last one calls [disconnect]. Safe to
     * call more than once. With an owner already there it opens only when there is no socket and none is due: the
     * last open had no sign-in, or the server refused it.
     */
    @Synchronized
    fun connect(owner: String) {
        owners.add(owner)
        if (socket == null && reconnectJob?.isActive != true) open()
    }

    /** Call when the app comes to the front or leaves it. Told to the server now, or when the socket opens. */
    fun setForeground(active: Boolean) {
        foreground = active
        if (connected) socket?.send(presenceJson(active))
    }

    private fun presenceJson(active: Boolean) =
        JSONObject().put("type", "presence").put("active", active).toString()

    /** The one pending reconnect timer. There is never more than one. */
    private var reconnectJob: Job? = null

    /** When the current socket opened, so a fresh link is not probed for nothing. */
    @Volatile
    private var openedAt = 0L

    /**
     * Call when the app returns to the front or a network appears. A closed socket (or one waiting out its backoff)
     * reopens at once. An open one may be dead without telling us (sleep, network change), so it is probed with a
     * `resume`; with no answer it is dropped and a new one opens at once. The resume also fetches anything missed.
     */
    fun reconnectNow() {
        val probed: WebSocket
        synchronized(this) {
            if (!wanted) return
            if (!connected) {
                reopen()
                return
            }
            if (System.currentTimeMillis() - openedAt < FRESH_LINK_MS) return
            probed = socket ?: return
        }
        scope.launch {
            try {
                request("resume", JSONObject(), PROBE_TIMEOUT_MS)
            } catch (e: RealtimeOffline) {
                dropAndReopen(probed)
            } catch (e: ApiException) {
                if (e.code == 0) dropAndReopen(probed)
            }
        }
    }

    /** Drops [dead] if it is still the current socket and opens a new one now. */
    private fun dropAndReopen(dead: WebSocket) = synchronized(this) {
        if (socket === dead && wanted) reopen()
    }

    /** Cancels the current socket and any timer, resets the backoff, and opens a new socket. Holds the lock. */
    private fun reopen() {
        reconnectJob?.cancel()
        reconnectJob = null
        backoffMs = MIN_BACKOFF_MS
        val old = socket
        socket = null
        connected = false
        failPending()
        old?.cancel() // its late callbacks are ignored: it is no longer the current socket
        open()
    }

    /** Removes [owner]. The socket closes when no owner is left. Does nothing for an owner that is not there. */
    @Synchronized
    fun disconnect(owner: String) {
        if (owners.remove(owner) && owners.isEmpty()) close()
    }

    /** Closes the socket whoever owns it, for when the account is gone. */
    @Synchronized
    fun disconnectAll() {
        owners.clear()
        foreground = false // the next account says so itself
        close()
    }

    /** Closes the socket and leaves nothing behind for the next one. Holds the lock. */
    private fun close() {
        connected = false
        reconnectJob?.cancel()
        reconnectJob = null
        backoffMs = MIN_BACKOFF_MS
        socket?.close(NORMAL_CLOSURE, "signed out")
        socket = null
        failPending() // also says Disconnected, so who was online is forgotten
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
            } catch (e: ExecutionException) {
                // The socket dropped while waiting. The future wraps the reason, and callers expect it unwrapped.
                throw e.cause ?: RealtimeOffline()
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

    @Synchronized
    private fun scheduleReconnect() {
        if (!wanted || reconnectJob?.isActive == true) return
        val wait = backoffMs
        backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
        reconnectJob = scope.launch {
            delay(wait)
            synchronized(this@RealtimeClient) {
                reconnectJob = null // before open(), so a quick failure can schedule the next try
                if (wanted && !connected && socket == null) open()
            }
        }
    }

    /**
     * Marks [webSocket] as gone if it is the current one and says so. A late callback from an older socket
     * returns false and must be ignored, so it cannot mark the new socket as down.
     */
    private fun markDown(webSocket: WebSocket): Boolean = synchronized(this) {
        if (webSocket !== socket) return false
        socket = null
        connected = false
        true
    }

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            synchronized(this@RealtimeClient) {
                if (webSocket !== socket) return
                connected = true
                openedAt = System.currentTimeMillis()
            }
            backoffMs = MIN_BACKOFF_MS
            // Ask for everything this phone has not stored yet. The server answers with ordinary delivery events.
            webSocket.send(JSONObject().put("type", "resume").put("id", "resume").toString())
            if (foreground) webSocket.send(presenceJson(true)) // the answer says who is online
            _events.tryEmit(RealtimeEvent.Connected)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (webSocket !== socket) return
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
                "call" -> parseCall(json)?.let { runCatching { onCall(it) } }
                else -> parse(json)?.let { event ->
                    if (event is RealtimeEvent.IdentityChanged) {
                        runCatching { onDelivery(event) }
                        return
                    }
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
            if (!markDown(webSocket)) return
            failPending()
            // 4401 means the account is not signed in any more. Retrying cannot help until the user signs in again.
            if (code != UNAUTHORIZED) scheduleReconnect()
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (!markDown(webSocket)) return
            failPending()
            if (response?.code != 401 && response?.code != 403) scheduleReconnect()
        }
    }

    private fun failPending() {
        pending.values.forEach { it.completeExceptionally(RealtimeOffline()) }
        pending.clear()
        _events.tryEmit(RealtimeEvent.Disconnected)
    }

    private fun parseCall(json: JSONObject): CallEvent? = try {
        CallEvent(
            callId = json.getString("call_id"),
            conversationId = json.getLong("conversation_id"),
            kind = json.getString("kind"),
            seq = json.getInt("seq"),
            fromPhone = json.getString("from_phone"),
            fromName = json.getString("from_name"),
            ageMs = json.getLong("age_ms"),
            ciphertext = if (json.isNull("ciphertext")) "" else json.getString("ciphertext"),
            reason = if (json.isNull("reason")) "" else json.getString("reason"),
        )
    } catch (e: Exception) {
        null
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
                kind = json.optString("kind", "message"),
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
            "resend" -> RealtimeEvent.Resend(
                conversationId = json.getLong("conversation_id"),
                messageId = json.getLong("message_id"),
                recipientPhone = json.getString("recipient_phone"),
                attempt = json.getInt("attempt"),
            )
            "keys_low" -> RealtimeEvent.KeysLow
            "identity" -> RealtimeEvent.IdentityChanged(
                changeId = json.getLong("change_id"),
                phone = json.getString("phone"),
                identityKey = if (json.isNull("identity_key")) null else json.getString("identity_key"),
            )
            "presence" -> RealtimeEvent.Presence(
                phone = json.getString("phone"),
                online = json.getBoolean("online"),
                lastSeenAt = if (json.isNull("last_seen_at")) null else json.getString("last_seen_at"),
            )
            else -> null // ready, pong: nothing for the screens to do
        }
    } catch (e: Exception) {
        null
    }

    private companion object {
        const val NORMAL_CLOSURE = 1000
        const val UNAUTHORIZED = 4401
        const val MIN_BACKOFF_MS = 1_000L
        const val MAX_BACKOFF_MS = 30_000L
        const val REQUEST_TIMEOUT_MS = 8_000L
        const val PROBE_TIMEOUT_MS = 3_000L
        const val FRESH_LINK_MS = 3_000L
        const val TAG = "RelayRealtime"
    }
}
