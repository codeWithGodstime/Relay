package app.relay.call

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.SystemClock
import android.util.Log
import app.relay.crypto.E2eeException
import app.relay.data.MISSED_CALL_TEXT
import app.relay.data.OpenedCall
import app.relay.data.RelayRepository
import app.relay.data.api.ApiException
import app.relay.data.api.OWNER_CALL
import app.relay.data.callDurationText
import app.relay.data.initialsOf
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject

/** Where the current call stands. [RingingOut] is a call of this phone's that is ringing on the other one. */
enum class CallPhase { Dialing, RingingOut, Incoming, Connecting, Active, Reconnecting, Ended }

/** How the last call ended, as far as Android's telecom system wants to know. */
enum class CallEnd { Local, Remote, Missed, Rejected }

/** One place the call's audio can go. */
data class AudioRoute(val kind: Kind, val name: String, val selected: Boolean) {
    enum class Kind { Earpiece, Speaker, Bluetooth, Headset, Other }
}

/**
 * What the screens and notifications show of the current call. [connectedAtMs] is when the audio first connected, on
 * the clock of [SystemClock.elapsedRealtime], not the time of day. [message] is only set when [phase] is Ended. [session]
 * stays the same when [callId] changes under a call that goes on: both called at once, or the offer was sent again.
 */
data class CallUi(
    val callId: String,
    val name: String,
    val phone: String,
    val initials: String,
    val phase: CallPhase,
    val outgoing: Boolean,
    val connectedAtMs: Long?,
    val muted: Boolean,
    /** Android put the call on hold, for example for a mobile call: neither side hears the other. */
    val held: Boolean,
    val message: String?,
    val session: Int,
    /** Whether the other person is in this phone's address book, as far as was looked up. */
    val saved: Boolean,
)

/**
 * The one current call: its state, the events in and out, and the time limits.
 *
 * Threading: all state belongs to one lane, which runs one task at a time, each to its end. Public functions, socket
 * events, [CallPeer] callbacks, timers and network callbacks only post a task to it. Nothing slow runs on it: what
 * needs the network or the address book runs on [background] and posts its result back, which is dropped when its call
 * is over. Sending goes through each call's [CallSender].
 */
class CallManager(context: Context, private val repo: RelayRepository) {
    private class Call(
        val id: String,
        val conversationId: Long,
        val phone: String,
        var name: String,
        /** True when this phone made the call. */
        val outgoing: Boolean,
    ) {
        lateinit var sender: CallSender
        var session = 0

        /** The ids this call had before, which a button of its notification may still name. */
        var formerIds = emptyList<String>()
        var phase = if (outgoing) CallPhase.Dialing else CallPhase.Incoming

        /** False while an incoming call is still being checked, and nothing is shown. */
        var visible = outgoing
        var peer: CallPeer? = null

        /** The offer or answer is being made, or was. For an incoming call [peer] is there before that. */
        var negotiating = false

        /** True until the address book was asked, so that a saved contact's number never flashes up. */
        var saved = true

        /** Null until the address book was asked. */
        var relayOnly: Boolean? = null
        var iceServers: List<IceServer>? = null
        var fetchingIceServers = false

        /** The caller's offer, for an incoming call. */
        var offerSdp = ""

        /** The offer was made under a key that a verified contact's security code does not cover. */
        var offerBlocked = false

        /** By the user here for an incoming call, by the other phone's answer for an outgoing one. */
        var answered = false

        /** The server has the offer. Only for an outgoing call. */
        var reached = false
        var redialled = false

        /** The other person's offer that was left alone because this phone's own call to them wins. */
        var ignoredOffer: CallEvent? = null
        var ringUntil = 0L
        var connectingSince = 0L
        var connectedAt: Long? = null
        var muted = false
        var held = false
        var message: String? = null

        /** The `n` of the last payload sent, and those of the payloads received. */
        var sent = 0
        val received = HashSet<Int>()

        /** The other phone's addresses that came before [peer] was made. */
        val earlyCandidates = ArrayList<JSONArray>()
        val timers = HashMap<String, Job>()

        /** The server took this phone's answer. */
        var answerSent = false

        /** The `n` of the newest restart offer, or 0. */
        var restartOffer = 0
        var network: Network? = null
        var networkCallback: ConnectivityManager.NetworkCallback? = null

        /** The called person said no. */
        var declined = false
    }

    private val context = context.applicationContext

    /** For the lane and for everything that may block. */
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tasks = Channel<suspend () -> Unit>(Channel.UNLIMITED)

    /** The current call, ended or not. */
    private var current: Call? = null

    /** The events handled, by call id and `seq`, for the last few calls. An event can come more than once. */
    private val handled = object : LinkedHashMap<String, HashSet<Int>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, HashSet<Int>>): Boolean =
            size > REMEMBERED_CALLS
    }

    /** Calls this phone is done with, so that their offer is not taken for a new call. */
    private val finished = LinkedHashSet<String>()

    private val state = MutableStateFlow<CallUi?>(null)
    val call: StateFlow<CallUi?> = state.asStateFlow()

    /** Set before [call] shows the end, or goes to null. */
    @Volatile
    var lastEnd = CallEnd.Local
        private set
    private var sessions = 0

    private val routes = MutableStateFlow<List<AudioRoute>>(emptyList())

    /** Where the call's audio can go, and where it goes now. Empty while nothing can tell. */
    val audioRoutes: StateFlow<List<AudioRoute>> = routes.asStateFlow()
    private var switchRoute: (AudioRoute) -> Unit = {}
    private var askResume: () -> Unit = {}

    init {
        @OptIn(ExperimentalCoroutinesApi::class)
        val lane = Dispatchers.IO.limitedParallelism(1)
        background.launch(lane) {
            for (task in tasks) {
                try {
                    task()
                } catch (e: Exception) {
                    // A CallPeer step that timed out lands here as well. Only the end of this coroutine gets past.
                    currentCoroutineContext().ensureActive()
                    runCatching { current?.let { finish(it, FAILED, "ended") } }
                }
            }
        }
        repo.onCall = { event -> post { receive(event) } }
    }

    private fun post(task: suspend () -> Unit) {
        tasks.trySend(task)
    }

    // ---- What the user and Android do ------------------------------------------------------

    /** Calls [phone]. Does nothing during another call. The microphone permission must be granted already. */
    fun dial(conversationId: Long, phone: String, name: String) = post {
        if (liveCall() == null) {
            val call = newCall(UUID.randomUUID().toString(), conversationId, phone, name, outgoing = true)
            call.ringUntil = SystemClock.elapsedRealtime() + RING_MS
            show(call)
            startRinging(call)
            prepare(call)
        }
    }

    /**
     * Answers the ringing call, with [session] only if it is still the one with that [CallUi.session]. The microphone
     * permission must be granted already.
     */
    fun answer(session: Int? = null) = post {
        val call = liveCall()
        val meant = call != null && (session == null || call.session == session)
        if (call != null && meant && call.visible && call.phase == CallPhase.Incoming) {
            call.answered = true
            call.phase = CallPhase.Connecting
            cancel(call, "ring")
            startConnecting(call)
            publish()
            // Already fetched as a rule. Asked again here when that failed.
            fetchIceServers(call)
            startPeer(call)
        }
    }

    fun decline(callId: String? = null) = post {
        val call = liveCall()
        val meant = callId == null || callId == call?.id
        if (call != null && meant && call.phase == CallPhase.Incoming) refuse(call)
    }

    /** Ends the call, or declines it while it still rings here. With [callId] only if that is, or was, its id. */
    fun hangUp(callId: String? = null) = post {
        val call = liveCall() ?: return@post
        if (callId != null && callId != call.id && callId !in call.formerIds) return@post
        if (call.phase == CallPhase.Incoming) refuse(call) else finish(call, CALL_ENDED, "ended")
    }

    /** Android refused the call, for example because another one is going on. */
    fun busyBySystem() = post {
        val call = liveCall() ?: return@post
        if (call.outgoing) finish(call, "Couldn't start the call.", "ended") else finish(call, CALL_ENDED, "busy")
    }

    /** The microphone cannot be used, so the call would be silent: ends it. */
    fun microphoneFailed() = post {
        val call = liveCall() ?: return@post
        finish(call, NO_MICROPHONE, "ended")
    }

    fun toggleMute() = post {
        val call = liveCall() ?: return@post
        call.muted = !call.muted
        withContext(Dispatchers.Main) { call.peer?.setMuted(call.muted) }
        publish()
    }

    /** Moves the audio to one of [audioRoutes]. */
    fun chooseRoute(route: AudioRoute) = post { switchRoute(route) }

    /** For whatever can move the audio: where it can go, and [choose] to move it there. */
    fun offerRoutes(offered: List<AudioRoute>, choose: (AudioRoute) -> Unit) = post {
        switchRoute = choose
        routes.value = offered
    }

    /** Puts the call on hold, or takes it off. Only this phone: the other one is told nothing. */
    fun setHeld(held: Boolean) = post {
        val call = liveCall() ?: return@post
        call.held = held
        withContext(Dispatchers.Main) { call.peer?.setHeld(held) }
        publish()
    }

    /** The user wants the held call back. Whether it can be is for what was given to [offerResume] to find out. */
    fun resume() = post { askResume() }

    /** For whatever put the call on hold: [ask] takes it off with [setHeld], when it may. */
    fun offerResume(ask: () -> Unit) = post { askResume = ask }

    private suspend fun refuse(call: Call) {
        call.declined = true
        finish(call, CALL_ENDED, "declined")
    }

    // ---- Setting a call up -----------------------------------------------------------------

    private fun newCall(id: String, conversationId: Long, phone: String, name: String, outgoing: Boolean): Call {
        val call = Call(id, conversationId, phone, name, outgoing)
        call.session = ++sessions
        call.sender = CallSender(background, repo, conversationId, id, phone, outgoing) { kind, error ->
            post { if (isLive(call)) sent(call, kind, error) }
        }
        return call
    }

    /** Looks up, off the lane, what has to be known before going on. [theirName] is the caller's own name. */
    private fun prepare(call: Call, theirName: String? = null) {
        val name = call.name
        background.launch {
            val checks = runCatching {
                Triple(
                    call.offerBlocked || repo.callBlocked(call.phone),
                    repo.isSaved(call.phone),
                    if (theirName == null) name else repo.nameFor(call.phone, theirName),
                )
            }
            post {
                if (!isLive(call)) return@post
                val (blocked, saved, shownName) = checks.getOrElse { return@post finish(call, FAILED, "ended") }
                if (blocked) {
                    // A verified contact's security code changed, and the new one is not accepted.
                    // A call that is not on screen yet goes away without a word.
                    val message = if (call.visible) codeChanged(call) else null
                    finish(call, message, if (call.outgoing) null else "blocked")
                    return@post
                }
                call.saved = saved
                call.relayOnly = !saved
                if (!call.visible) {
                    call.name = shownName
                    call.visible = true
                    send(call, "ringing", null)
                }
                publish()
                fetchIceServers(call)
                startPeer(call)
            }
        }
    }

    private fun fetchIceServers(call: Call) {
        if (call.iceServers != null || call.fetchingIceServers) return
        call.fetchingIceServers = true
        background.launch {
            val servers = runCatching { repo.iceServers() }
            post {
                if (!isLive(call)) return@post
                call.fetchingIceServers = false
                servers.onSuccess {
                    call.iceServers = it
                    startPeer(call)
                }.onFailure {
                    // While it only rings here, answering tries again.
                    if (call.outgoing || call.answered) finish(call, messageFor(call, it), "ended")
                }
            }
        }
    }

    /**
     * Makes the [CallPeer] and the offer or answer, once everything for that is here. An incoming call gets its peer
     * while it rings, because starting WebRTC and logging in to the TURN server take time that would otherwise come
     * after the answer. Until the user answers, the peer is not given the offer and sends the caller nothing, so
     * ringing reveals no network address to them.
     */
    private suspend fun startPeer(call: Call) {
        val servers = call.iceServers ?: return
        val relayOnly = call.relayOnly ?: return
        if (call.negotiating) return
        val ringingHere = !call.outgoing && !call.answered
        if (relayOnly && servers.none { server -> server.urls.any { it.startsWith("turn") } }) {
            if (!ringingHere) finish(call, "Calls aren't available right now.", "ended")
            return
        }
        if (ringingHere) {
            // Only a head start: when it fails, answering tries again.
            quietly { makePeer(call, servers, relayOnly) }
            return
        }
        call.negotiating = true
        val peer = makePeer(call, servers, relayOnly)
        if (call.outgoing) {
            val sdp = negotiate { peer.createOffer() }
            send(call, "offer", JSONObject().put("sdp", sdp))
        } else {
            val sdp = negotiate { peer.acceptOffer(call.offerSdp) }
            send(call, "answer", JSONObject().put("sdp", sdp))
        }
    }

    /** The call's [CallPeer], made now if there is none yet. */
    private suspend fun makePeer(call: Call, servers: List<IceServer>, relayOnly: Boolean): CallPeer {
        val peer = call.peer ?: withContext(Dispatchers.Main) {
            CallPeer(context, servers, relayOnly, gatherEarly = !call.outgoing, listener(call)).also {
                call.peer = it
                it.setMuted(call.muted)
                it.setHeld(call.held)
                call.earlyCandidates.forEach(it::addCandidates)
                call.earlyCandidates.clear()
            }
        }
        if (call.networkCallback == null) watchNetwork(call)
        return peer
    }

    private suspend fun <T> negotiate(step: suspend () -> T): T = withTimeout(NEGOTIATE_MS) { step() }

    private fun listener(call: Call) = object : CallPeer.Listener {
        override fun onCandidates(batch: JSONArray) = post {
            if (isLive(call)) send(call, "ice", JSONObject().put("candidates", batch))
        }

        override fun onConnected() = post { if (isLive(call)) connected(call) }

        override fun onDisconnected() = post {
            if (isLive(call) && call.connectedAt != null) {
                connectionLost(call)
                // WebRTC often recovers by itself in a moment.
                after(call, "restart", RESTART_AFTER_MS) { restart(call) }
            }
        }

        override fun onFailed() = post {
            if (isLive(call)) {
                if (call.connectedAt != null) connectionLost(call)
                restart(call)
            }
        }

        override fun onMicrophoneFailed() = post {
            if (isLive(call)) finish(call, NO_MICROPHONE, "ended")
        }
    }

    /** Queues one event of [call], with [body] as the part to encrypt. Returns the payload's `n`. */
    private fun send(call: Call, kind: String, body: JSONObject?, restart: Boolean = false): Int {
        val payload = body?.let { CallPayload(call.id, kind, ++call.sent, it) }
        call.sender.send(kind, payload, restart)
        return call.sent
    }

    /** What became of an event that was sent. */
    private suspend fun sent(call: Call, kind: String, error: Exception?) {
        if (error == null) {
            if (kind == "offer") call.reached = true
            if (kind == "answer") call.answerSent = true
            return
        }
        // The others can fail: a server that restarted knows no call, and the audio goes on without it.
        when (kind) {
            "offer" -> finish(call, messageFor(call, error), null)
            // With 404 the caller is gone, and there is nobody to tell.
            "answer" -> {
                val gone = error is ApiException && error.code == 404
                finish(call, messageFor(call, error), if (gone) null else "ended")
            }
        }
    }

    private fun connected(call: Call) {
        cancel(call, "connect")
        cancel(call, "lost")
        cancel(call, "restart")
        if (call.connectedAt == null) {
            val now = SystemClock.elapsedRealtime()
            call.connectedAt = now
            Log.d(TAG, "Audio connected ${now - call.connectingSince} ms after the answer")
        }
        call.phase = CallPhase.Active
        publish()
    }

    // ---- Events from the server ------------------------------------------------------------

    private suspend fun receive(event: CallEvent) {
        try {
            // Looked at before decrypting: a message decrypts only once.
            if (handled.getOrPut(event.callId) { HashSet() }.add(event.seq)) handle(event)
        } finally {
            repo.ackCall(event.callId, event.seq)
        }
    }

    private suspend fun handle(event: CallEvent) {
        if (event.kind == "offer") {
            offered(event)
            return
        }
        // The other events are about the current call, and only count when they come from the other person in it.
        val call = liveCall()?.takeIf { it.id == event.callId && it.phone == event.fromPhone } ?: return
        when (event.kind) {
            "ringing" -> if (call.phase == CallPhase.Dialing) {
                call.reached = true
                call.phase = CallPhase.RingingOut
                publish()
            }
            "answer" -> answeredByPeer(call, event)
            "ice" -> {
                val candidates = open(call, event)?.body?.optJSONArray("candidates") ?: return
                val peer = call.peer
                if (peer != null) {
                    withContext(Dispatchers.Main) { peer.addCandidates(candidates) }
                } else if (call.earlyCandidates.size < MAX_EARLY_BATCHES) {
                    call.earlyCandidates.add(candidates)
                }
            }
            "update" -> updated(call, event)
            "end" -> endedByPeer(call, event.reason)
        }
    }

    /**
     * The payload of [event], or null when it cannot be read or was here before. Also null when it came under a changed
     * key of a verified contact: the call is ended then, whatever the event holds, and nothing of it is used.
     */
    private suspend fun open(call: Call, event: CallEvent): CallPayload? {
        val opened = repo.openCall(event) ?: return null
        if (opened.blocked) {
            // Nobody answered an incoming call yet: "blocked" leaves a missed call.
            val reason = if (!call.outgoing && !call.answered) "blocked" else "ended"
            finish(call, codeChanged(call).takeIf { call.visible }, reason)
            return null
        }
        return opened.payload?.takeIf { call.received.add(it.n) }
    }

    private suspend fun answeredByPeer(call: Call, event: CallEvent) {
        val peer = call.peer ?: return
        if (!call.outgoing || call.answered) return
        // After a changed key the call has ended already, and finishing it again does nothing.
        val payload = open(call, event) ?: return finish(call, FAILED, "ended")
        call.reached = true
        call.answered = true
        call.phase = CallPhase.Connecting
        cancel(call, "ring")
        startConnecting(call)
        publish()
        negotiate { peer.acceptAnswer(payload.body.getString("sdp")) }
    }

    private suspend fun endedByPeer(call: Call, reason: String) {
        if (call.outgoing && !call.answered) {
            call.reached = true
            if (reason == "unreadable") {
                // The other phone could not decrypt the offer. One more try, with a new session.
                if (call.redialled) finish(call, FAILED, null) else redial(call)
                return
            }
        }
        if (reason == "declined") call.declined = true
        // The other phone's limit on connecting can run out a moment before this one's.
        val gaveUp = call.answered && call.connectedAt == null &&
            SystemClock.elapsedRealtime() - call.connectingSince > CONNECT_MS - LIMITS_APART_MS
        val message = when {
            gaveUp -> FAILED
            !call.outgoing || call.answered -> CALL_ENDED
            reason == "declined" -> "Declined"
            reason == "busy" -> "On another call"
            // "blocked" reads the same as no answer, so the caller does not learn of it.
            else -> NO_ANSWER
        }
        finish(call, message, null)
    }

    /** Calls again under a new id, with the same screen and the same time limit. */
    private suspend fun redial(old: Call) {
        val call = newCall(UUID.randomUUID().toString(), old.conversationId, old.phone, old.name, outgoing = true)
        call.redialled = true
        call.session = old.session
        call.formerIds = old.formerIds + old.id
        call.saved = old.saved
        call.reached = old.reached
        call.ringUntil = old.ringUntil
        call.iceServers = old.iceServers
        call.muted = old.muted
        call.held = old.held
        drop(old)
        old.sender.stop()
        show(call)
        startRinging(call)
        background.launch {
            val rebuilt = runCatching { repo.rebuildSession(call.phone) }
            post {
                if (!isLive(call)) return@post
                rebuilt.onSuccess { prepare(call) }.onFailure { finish(call, messageFor(call, it), "ended") }
            }
        }
    }

    // ---- Incoming calls --------------------------------------------------------------------

    private suspend fun offered(event: CallEvent) {
        if (current?.id == event.callId || event.callId in finished) return
        val ringFor = RING_MS - event.ageMs
        if (ringFor <= 0) return
        val live = liveCall()
        // Both called each other at once. The call from the lower number wins.
        if (live != null && live.outgoing && live.phone == event.fromPhone &&
            (live.phase == CallPhase.Dialing || live.phase == CallPhase.RingingOut)
        ) {
            if (repo.myPhone < event.fromPhone) {
                // Ours. The other phone drops this one, so it is not even read.
                finished.add(event.callId)
                live.ignoredOffer = event
                return
            }
            val offer = repo.openCall(event)
            val payload = offer?.payload
            if (payload != null) {
                join(live, event, offer, payload)
            } else {
                val blocked = offer?.blocked == true
                turnAway(event, if (blocked) "blocked" else "unreadable")
                // Not trusted: this phone's own call to them ends too.
                if (blocked) finish(live, codeChanged(live), "ended")
            }
            return
        }
        // Read even when it is turned away, so that the session stays in step.
        val offer = repo.openCall(event)
        val payload = offer?.payload
        if (payload == null || live != null) {
            turnAway(
                event,
                when {
                    offer == null -> "unreadable"
                    payload == null -> "blocked"
                    else -> "busy"
                },
            )
            return
        }
        val call = incoming(event, offer, payload, event.fromName)
        call.ringUntil = SystemClock.elapsedRealtime() + ringFor
        show(call)
        // Only the server and the caller decide that a call was missed, so nothing is sent when the time is up.
        after(call, "ring", ringFor) { finish(call, null, null) }
        prepare(call, event.fromName)
    }

    private fun incoming(event: CallEvent, offer: OpenedCall, payload: CallPayload, name: String): Call {
        val call = newCall(event.callId, event.conversationId, event.fromPhone, name, outgoing = false)
        call.offerSdp = payload.body.optString("sdp")
        call.offerBlocked = offer.blocked
        call.received.add(payload.n)
        return call
    }

    /**
     * Says no to an offer without ringing. It has no part in the current call. The reason is [otherwise], unless the
     * caller is blocked.
     */
    private fun turnAway(event: CallEvent, otherwise: String) {
        finished.add(event.callId)
        background.launch {
            // "blocked" comes first: it leaves a missed call, and reading the offer again would not help.
            val blocked = runCatching { repo.callBlocked(event.fromPhone) }.getOrDefault(false)
            val reason = if (blocked) "blocked" else otherwise
            val sender = CallSender(
                background, repo, event.conversationId, event.callId, event.fromPhone, outgoing = false,
            ) { _, _ -> }
            sendEnd(sender, reason)
        }
    }

    /**
     * Takes the other phone's call in place of this phone's own one to the same person, and answers it at once: the
     * user dialled, so wants to talk. The screen stays up.
     */
    private suspend fun join(own: Call, event: CallEvent, offer: OpenedCall, payload: CallPayload) {
        val call = incoming(event, offer, payload, own.name)
        call.session = own.session
        call.formerIds = own.formerIds + own.id
        call.saved = own.saved
        call.visible = true
        call.answered = true
        call.phase = CallPhase.Connecting
        call.iceServers = own.iceServers
        call.muted = own.muted
        call.held = own.held
        drop(own)
        sendEnd(own.sender, "joined")
        show(call)
        startConnecting(call)
        prepare(call)
    }

    // ---- Network changes -------------------------------------------------------------------

    private suspend fun updated(call: Call, event: CallEvent) {
        val peer = call.peer ?: return
        val payload = open(call, event) ?: return
        val sdp = payload.body.optString("sdp")
        if (call.outgoing) {
            if (payload.body.optBoolean("restart")) {
                restart(call)
            } else if (call.restartOffer != 0 && payload.body.optInt("for") == call.restartOffer) {
                // An answer to an older offer is left alone.
                quietly { negotiate { peer.acceptAnswer(sdp) } }
            }
        } else if (call.answered && sdp.isNotEmpty()) {
            quietly {
                val answer = negotiate { peer.acceptOffer(sdp) }
                send(call, "update", JSONObject().put("sdp", answer).put("for", payload.n), restart = true)
            }
        }
    }

    /**
     * Looks for a new path for the audio. Only the caller makes the offer for that, and the called phone asks for one,
     * so the two never offer at once.
     */
    private suspend fun restart(call: Call) {
        val peer = call.peer ?: return
        if (!call.outgoing) {
            if (call.answerSent) send(call, "update", JSONObject().put("restart", true), restart = true)
        } else if (call.answered) {
            quietly {
                val sdp = negotiate { peer.createOffer(iceRestart = true) }
                call.restartOffer = send(call, "update", JSONObject().put("sdp", sdp), restart = true)
            }
        }
    }

    /** A step that may fail without ending the call. The time limit on a lost connection still applies. */
    private suspend fun quietly(step: suspend () -> Unit) {
        try {
            step()
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
        }
    }

    private fun connectionLost(call: Call) {
        // Counted from the first sign of trouble, however many follow.
        if ("lost" !in call.timers) {
            after(call, "lost", RECOVER_MS) { finish(call, "Call ended. The connection was lost.", "ended") }
        }
        call.phase = CallPhase.Reconnecting
        publish()
    }

    private fun watchNetwork(call: Call) {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        // The first report is about the network in use now, which is no change.
        call.network = connectivity.activeNetwork
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = post {
                if (isLive(call) && network != call.network) {
                    call.network = network
                    // The socket is likely dead too, and the restart has to travel on it.
                    repo.realtime.reconnectNow()
                    restart(call)
                }
            }
        }
        connectivity.registerDefaultNetworkCallback(callback)
        call.networkCallback = callback
    }

    // ---- Ending ----------------------------------------------------------------------------

    /**
     * Ends [call], once. [message] is shown for a moment; with none the call just goes away. [reason] is sent to the
     * other phone, and is null when the server ended the call or never had it.
     */
    private suspend fun finish(call: Call, message: String?, reason: String?) {
        if (!isLive(call)) return
        drop(call)
        call.message = message
        lastEnd = when {
            reason == "declined" -> CallEnd.Rejected
            reason != null -> CallEnd.Local
            // The other phone or the server ended it.
            !call.outgoing && !call.answered -> CallEnd.Missed
            call.declined -> CallEnd.Rejected
            else -> CallEnd.Remote
        }
        // This phone gave up before the server took its answer. The server stores a missed call when the other phone
        // gave up first, but not for this "end", unless it says "blocked".
        val unsentAnswer = !call.outgoing && call.answered && !call.answerSent && call.connectedAt == null
        when {
            reason == null -> call.sender.stop()
            // When the "end" goes through at once the call was still on, and the line is this phone's to write. When it
            // does not, the other phone may have given up unheard, so the server is left to write it either way.
            unsentAnswer && reason == "ended" -> sendEnd(call.sender, reason, "blocked") {
                repo.addCallLine(call.conversationId, false, MISSED_CALL_TEXT)
            }
            else -> sendEnd(call.sender, reason)
        }
        // The other phone called at the same time and was to drop that call on getting this one's offer. With no offer
        // it would ring for nothing.
        if (!call.sender.offerMayBeOut) call.ignoredOffer?.let { turnAway(it, "ended") }
        writeLine(call)
        if (message == null || !call.visible) {
            clear()
        } else {
            publish()
            after(call, "hold", ENDED_HOLD_MS) { clear() }
        }
    }

    /** Stops everything [call] has running, apart from its sender. */
    private suspend fun drop(call: Call) {
        call.phase = CallPhase.Ended
        finished.add(call.id)
        if (finished.size > REMEMBERED_CALLS) finished.remove(finished.first())
        call.timers.values.forEach { it.cancel() }
        call.timers.clear()
        call.networkCallback?.let {
            context.getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it)
        }
        call.networkCallback = null
        call.peer?.let { withContext(Dispatchers.Main) { it.close() } }
        call.peer = null
    }

    /** Holds the socket open until the "end" is out, also with no screen open, so that a cancel arrives. */
    private fun sendEnd(sender: CallSender, reason: String, laterReason: String = reason, atOnce: () -> Unit = {}) {
        val owner = "$OWNER_CALL-end-${sender.callId}"
        repo.realtime.connect(owner)
        sender.end(reason, laterReason, atOnce).invokeOnCompletion { repo.realtime.disconnect(owner) }
    }

    /**
     * The call's line in the chat. A call that rang here unanswered gets none: the server sends "Missed voice call" for
     * it, as it does when the caller gave up before this phone's answer arrived. See [finish] for an answer given up
     * here before the server had it.
     */
    private fun writeLine(call: Call) {
        val connectedAt = call.connectedAt
        val text = when {
            connectedAt != null -> callDurationText((SystemClock.elapsedRealtime() - connectedAt) / 1000)
            call.declined -> "Declined"
            call.outgoing -> if (call.reached || call.sender.offerMayBeOut) NO_ANSWER else null
            call.answered && call.answerSent -> MISSED_CALL_TEXT
            else -> null
        }
        if (text != null) repo.addCallLine(call.conversationId, call.outgoing, text)
    }

    // ---- The current call ------------------------------------------------------------------

    private fun liveCall(): Call? = current?.takeIf { it.phase != CallPhase.Ended }

    private fun isLive(call: Call): Boolean = call === current && call.phase != CallPhase.Ended

    /** Makes [call] the current one, in place of one that has ended, and keeps the socket open for it. */
    private fun show(call: Call) {
        current?.timers?.values?.forEach { it.cancel() }
        current = call
        repo.realtime.connect(OWNER_CALL)
        publish()
    }

    private fun clear() {
        current = null
        repo.realtime.disconnect(OWNER_CALL)
        publish()
    }

    private fun publish() {
        state.value = current?.takeIf { it.visible }?.let {
            CallUi(
                callId = it.id,
                name = it.name,
                phone = it.phone,
                initials = initialsOf(it.name),
                phase = it.phase,
                outgoing = it.outgoing,
                connectedAtMs = it.connectedAt,
                muted = it.muted,
                // Not while it rings or once it is over, where there is nothing to resume.
                held = it.held && it.phase != CallPhase.Incoming && it.phase != CallPhase.Ended,
                message = it.message,
                session = it.session,
                saved = it.saved,
            )
        }
    }

    // ---- Time limits and messages ----------------------------------------------------------

    /** Runs [action] on the lane after [ms], unless the timer called [name] was cancelled or set again by then. */
    private fun after(call: Call, name: String, ms: Long, action: suspend () -> Unit) {
        cancel(call, name)
        var timer: Job? = null
        timer = background.launch(start = CoroutineStart.LAZY) {
            delay(ms)
            post { if (call === current && call.timers.remove(name, timer)) action() }
        }
        call.timers[name] = timer
        timer.start()
    }

    private fun cancel(call: Call, name: String) {
        call.timers.remove(name)?.cancel()
    }

    /** The limit on ringing out. The server has the offer by then, or this phone never reached it. */
    private fun startRinging(call: Call) =
        after(call, "ring", call.ringUntil - SystemClock.elapsedRealtime()) {
            finish(call, if (call.reached) NO_ANSWER else CANT_REACH, "ended")
        }

    private fun startConnecting(call: Call) {
        call.connectingSince = SystemClock.elapsedRealtime()
        after(call, "connect", CONNECT_MS) { finish(call, FAILED, "ended") }
    }

    private fun codeChanged(call: Call) = "${call.name}'s security code changed. Check it before you call."

    private fun messageFor(call: Call, error: Throwable): String = when {
        error is E2eeException -> codeChanged(call)
        error !is ApiException -> FAILED
        error.code == 0 -> CANT_REACH
        error.code == 410 -> "This contact is no longer on Relay."
        error.code == 426 -> "${call.name} needs to update Relay to receive calls."
        error.code == 429 -> "Too many calls. Wait a minute."
        else -> FAILED
    }

    private companion object {
        const val TAG = "RelayCall"
        const val RING_MS = 45_000L
        const val CONNECT_MS = 30_000L

        /** How far apart the two phones may start counting the time to connect. */
        const val LIMITS_APART_MS = 5_000L
        const val RECOVER_MS = 20_000L
        const val RESTART_AFTER_MS = 3_000L
        const val ENDED_HOLD_MS = 2_000L
        const val NEGOTIATE_MS = 5_000L
        const val REMEMBERED_CALLS = 20
        const val MAX_EARLY_BATCHES = 100
        const val CALL_ENDED = "Call ended"
        const val NO_ANSWER = "No answer"
        const val FAILED = "Couldn't connect. Try again."
        const val CANT_REACH = "Can't reach Relay. Check your connection."
        const val NO_MICROPHONE = "Couldn't use the microphone. Try again."
    }
}
