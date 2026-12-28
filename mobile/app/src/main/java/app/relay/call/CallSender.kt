package app.relay.call

import android.os.SystemClock
import app.relay.data.RelayRepository
import app.relay.data.api.ApiException
import app.relay.data.api.RealtimeOffline
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Sends one call's events, in order, on its own coroutine, so a slow send never holds up the call's state.
 *
 * An event is repeated while there is no connection, with the same call id and the same payload `n`, so the server and
 * the other phone can tell that it is a repeat. [end] drops whatever is not sent yet, and the "end" goes out after the
 * send already under way, never before it: an "end" that overtook its offer would leave the other phone ringing.
 * [offerMayBeOut] says whether the other phone may have heard of the call at all.
 *
 * Safe to call from any thread. [onResult] is called on the sender's own thread, with null when the server took the
 * event and with the error when it never will. It is not called for "end".
 */
class CallSender(
    scope: CoroutineScope,
    private val repo: RelayRepository,
    private val conversationId: Long,
    val callId: String,
    private val peerPhone: String,
    /** True when this phone made the call, so the server has none until the offer was sent. */
    private val outgoing: Boolean,
    private val onResult: (kind: String, error: Exception?) -> Unit,
) {
    private class Item(
        val kind: String,
        val payload: CallPayload?,
        val reason: String?,
        val restart: Boolean,
        val laterReason: String? = null,
        val atOnce: () -> Unit = {},
    )

    /** Guarded by the lock, as is completing [closed]. */
    private val queue = ArrayDeque<Item>()
    private val wake = Channel<Unit>(Channel.CONFLATED)

    /** Completed when nothing more will be queued. Waiting between two tries stops then. */
    private val closed = CompletableDeferred<Unit>()

    /** When to give up on the "end". */
    @Volatile
    private var endUntil = 0L

    /** Whether the offer was handed to [RelayRepository.sendCall], and whether the server said it has it. */
    private var offerTried = false
    private var offerTaken = false

    /** False until a try at the offer that may have reached the server. A try with no connection cannot have. */
    @Volatile
    var offerMayBeOut = false
        private set

    private val job: Job = scope.launch {
        while (true) {
            val (item, last) = synchronized(this@CallSender) { queue.removeFirstOrNull() to closed.isCompleted }
            when {
                item == null -> if (last) break else wake.receive()
                item.kind == "end" -> sendEnd(item)
                else -> sendEvent(item)
            }
        }
    }

    /** Queues one event. With [restart] it takes the place of a restart that is still waiting. */
    @Synchronized
    fun send(kind: String, payload: CallPayload?, restart: Boolean = false) {
        if (closed.isCompleted) return
        if (restart) queue.removeAll { it.restart }
        queue.add(Item(kind, payload, null, restart))
        wake.trySend(Unit)
    }

    /**
     * Drops what is not sent and sends "end" with [reason], trying for up to a minute. Does this once: later calls only
     * return the job, which completes when there is nothing left to send.
     *
     * [atOnce] is called, on the sender's own thread, when the server answers the first try. When that try does not get
     * through, the later ones say [laterReason].
     */
    @Synchronized
    fun end(reason: String, laterReason: String = reason, atOnce: () -> Unit = {}): Job {
        if (!closed.isCompleted) {
            endUntil = SystemClock.elapsedRealtime() + END_TRIES_MS
            queue.clear()
            queue.add(Item("end", null, reason, false, laterReason, atOnce))
            closed.complete(Unit)
            wake.trySend(Unit)
        }
        return job
    }

    /** Drops what is not sent. For a call the server ended, or never had. */
    @Synchronized
    fun stop() {
        if (closed.isCompleted) return
        queue.clear()
        closed.complete(Unit)
        wake.trySend(Unit)
    }

    private suspend fun sendEvent(item: Item) {
        var wait = FIRST_WAIT_MS
        // A restart that is waiting for the network is given up when a newer one is queued.
        while (!closed.isCompleted && !(item.restart && synchronized(this) { queue.any { it.restart } })) {
            val outBefore = offerMayBeOut
            if (item.kind == "offer") {
                // Together with end(): once that has returned, either this try counts or there is none.
                synchronized(this) {
                    if (closed.isCompleted) return
                    offerTried = true
                    offerMayBeOut = true
                }
            }
            try {
                repo.sendCall(conversationId, callId, item.kind, peerPhone, item.payload)
                if (item.kind == "offer") offerTaken = true
                onResult(item.kind, null)
                return
            } catch (e: Exception) {
                if (item.kind == "offer" && (e is RealtimeOffline || !worthRepeating(e))) offerMayBeOut = outBefore
                if (!worthRepeating(e)) {
                    onResult(item.kind, e)
                    return
                }
            }
            withTimeoutOrNull(wait) { closed.await() }
            wait = minOf(wait * 2, LONGEST_WAIT_MS)
        }
    }

    private suspend fun sendEnd(item: Item) {
        if (outgoing && !offerTried) return
        var wait = FIRST_WAIT_MS
        // With no word about the offer, "no such call" may only mean that the server is still working on it.
        var unknownTries = if (outgoing && !offerTaken) 2 else 0
        var first = true
        while (SystemClock.elapsedRealtime() < endUntil) {
            try {
                val reason = if (first) item.reason else item.laterReason
                repo.sendCall(conversationId, callId, item.kind, peerPhone, null, reason)
                if (first) item.atOnce()
                return
            } catch (e: Exception) {
                val unknown = e is ApiException && e.code == 404 && unknownTries-- > 0
                if (!unknown && !worthRepeating(e)) {
                    if (first) item.atOnce()
                    return
                }
            }
            first = false
            delay(wait)
            wait = minOf(wait * 2, LONGEST_WAIT_MS)
        }
    }

    /** No connection, no answer in time, or a server fault. */
    private fun worthRepeating(e: Exception): Boolean =
        e is RealtimeOffline || (e is ApiException && (e.code == 0 || e.code >= 500))

    private companion object {
        const val FIRST_WAIT_MS = 500L
        const val LONGEST_WAIT_MS = 2_000L
        const val END_TRIES_MS = 60_000L
    }
}
