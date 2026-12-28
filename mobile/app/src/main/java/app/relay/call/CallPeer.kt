package app.relay.call

import android.content.Context
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.Loggable
import org.webrtc.Logging
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule

/**
 * The WebRTC side of one call: the audio, the offer and answer, and the network addresses. It knows nothing of Relay.
 *
 * Threading: all of this class's state belongs to the main thread. Construct it and call the plain functions there; the
 * suspend functions switch there themselves. WebRTC reports on its own threads, and those callbacks only post to the
 * main thread or complete a deferred. So [Listener] is always called on the main thread, and may call [close] directly.
 *
 * After [close] the listener is never called, the plain functions do nothing, and the suspend functions, the waiting
 * ones included, throw [CancellationException].
 *
 * Every description, this phone's and the other one's, goes through [withCallAudio].
 *
 * With [relayOnly] only relay (TURN) addresses are gathered, reported or written into an offer or answer.
 *
 * With [gatherEarly] this phone's addresses are looked up from the start, so that they are ready when the call is
 * answered. They stay in here, and nothing is sent to the other phone, until [acceptOffer].
 */
class CallPeer(
    context: Context,
    iceServers: List<IceServer>,
    private val relayOnly: Boolean,
    gatherEarly: Boolean,
    private val listener: Listener,
) {
    interface Listener {
        /** This phone's addresses to send to the other one: a JSON array of {sdpMid, sdpMLineIndex, candidate}. */
        fun onCandidates(batch: JSONArray)
        fun onConnected()
        fun onDisconnected()
        fun onFailed()

        /** The microphone did not start or stopped working, so the other side hears nothing. Told once. */
        fun onMicrophoneFailed()
    }

    private val main = Handler(Looper.getMainLooper())

    /** Offers and answers take several steps each, and one has to finish before the next starts. */
    private val negotiation = Mutex()

    /** The WebRTC step being waited for, which [close] has to fail: WebRTC may never report on it. */
    private var pending: CompletableDeferred<SessionDescription?>? = null
    private var closed = false
    private var muted = false
    private var held = false
    private var remoteSet = false
    private var microphoneFailed = false

    /** The other phone's addresses that came before its offer or answer. */
    private val early = mutableListOf<IceCandidate>()
    private var outgoing = JSONArray()
    private val flush = Runnable {
        val batch = outgoing
        outgoing = JSONArray()
        listener.onCandidates(batch)
    }

    private val observer = object : PeerConnection.Observer {
        override fun onIceCandidate(candidate: IceCandidate) = onMain {
            val address = if (relayOnly) relayCandidate(candidate.sdp) else candidate.sdp
            if (address != null) {
                if (outgoing.length() == 0) main.postDelayed(flush, CANDIDATE_BATCH_MS)
                outgoing.put(
                    JSONObject().put("sdpMid", candidate.sdpMid).put("sdpMLineIndex", candidate.sdpMLineIndex)
                        .put("candidate", address)
                )
            }
        }

        override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) = onMain {
            when (newState) {
                PeerConnection.PeerConnectionState.CONNECTED -> listener.onConnected()
                PeerConnection.PeerConnectionState.DISCONNECTED -> listener.onDisconnected()
                PeerConnection.PeerConnectionState.FAILED -> listener.onFailed()
                else -> {}
            }
        }

        override fun onSignalingChange(state: PeerConnection.SignalingState) {}
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {}
        override fun onIceConnectionReceivingChange(receiving: Boolean) {}
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {}
        override fun onIceCandidatesRemoved(candidates: Array<IceCandidate>) {}
        override fun onAddStream(stream: MediaStream) {}
        override fun onRemoveStream(stream: MediaStream) {}
        override fun onDataChannel(channel: DataChannel) {}
        override fun onRenegotiationNeeded() {}
    }

    private val peer: PeerConnection
    private val source: AudioSource
    private val track: AudioTrack

    init {
        checkMainThread()
        val factory = factory(context)
        val servers = iceServers.filter { it.urls.isNotEmpty() }.map {
            PeerConnection.IceServer.builder(it.urls).setUsername(it.username).setPassword(it.credential)
                .createIceServer()
        }
        val configuration = PeerConnection.RTCConfiguration(servers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            // One is enough: with one audio track there is one transport.
            iceCandidatePoolSize = if (gatherEarly) 1 else 0
            iceTransportsType =
                if (relayOnly) PeerConnection.IceTransportsType.RELAY else PeerConnection.IceTransportsType.ALL
        }
        peer = checkNotNull(factory.createPeerConnection(configuration, observer)) { "Could not set up the call" }
        source = factory.createAudioSource(MediaConstraints())
        track = factory.createAudioTrack("audio", source)
        peer.addTrack(track, listOf("call"))
        inUse = this
    }

    /** Makes an offer and sets it as this side's description. [iceRestart] is for after a network change. */
    suspend fun createOffer(iceRestart: Boolean = false): String = negotiate {
        if (iceRestart) peer.restartIce()
        setLocal(await { peer.createOffer(it, MediaConstraints()) })
    }

    /** Takes the other phone's offer and returns the answer. Throws when the offer is not valid. */
    suspend fun acceptOffer(sdp: String): String = negotiate {
        setRemote(SessionDescription.Type.OFFER, sdp)
        setLocal(await { peer.createAnswer(it, MediaConstraints()) })
    }

    /** Takes the other phone's answer to [createOffer]. Throws when it is not valid. */
    suspend fun acceptAnswer(sdp: String): Unit = negotiate { setRemote(SessionDescription.Type.ANSWER, sdp) }

    /** Takes a batch of the other phone's addresses. It comes from outside, so entries that make no sense are left. */
    fun addCandidates(batch: JSONArray) {
        checkMainThread()
        if (closed) return
        for (i in 0 until minOf(batch.length(), MAX_CANDIDATES)) {
            val entry = batch.optJSONObject(i) ?: continue
            val mid = entry.opt("sdpMid") as? String ?: continue
            val line = entry.opt("sdpMLineIndex") as? Int ?: continue
            val address = entry.opt("candidate") as? String ?: continue
            if (mid.length > 64 || line !in 0..15 || address.length > 1000 || !address.startsWith("candidate:")) continue
            val candidate = IceCandidate(mid, line, address)
            if (remoteSet) {
                peer.addIceCandidate(candidate)
            } else if (early.size < MAX_CANDIDATES) {
                early.add(candidate)
            }
        }
    }

    /** Stops sending the microphone. */
    fun setMuted(muted: Boolean) {
        checkMainThread()
        if (closed) return
        this.muted = muted
        applyAudio()
    }

    /** Stops both sending the microphone and playing the other side. */
    fun setHeld(held: Boolean) {
        checkMainThread()
        if (closed) return
        this.held = held
        applyAudio()
    }

    fun close() {
        checkMainThread()
        if (closed) return
        closed = true
        if (inUse === this) inUse = null
        main.removeCallbacks(flush)
        pending?.completeExceptionally(CancellationException(CLOSED))
        peer.dispose()
        track.dispose()
        source.dispose()
    }

    private fun reportMicrophone() {
        if (closed || microphoneFailed) return
        microphoneFailed = true
        listener.onMicrophoneFailed()
    }

    private fun applyAudio() {
        track.setEnabled(!muted && !held)
        peer.receivers.forEach { it.track()?.setEnabled(!held) }
    }

    private suspend fun <T> negotiate(steps: suspend () -> T): T = withContext(Dispatchers.Main.immediate) {
        negotiation.withLock {
            checkOpen()
            steps()
        }
    }

    /**
     * Runs one WebRTC step and waits for its report: the description made, or null for a step that only sets one.
     * WebRTC's error text can quote the SDP, so it is not passed on.
     */
    private suspend fun await(step: (SdpObserver) -> Unit): SessionDescription? {
        checkOpen()
        val result = CompletableDeferred<SessionDescription?>()
        pending = result
        step(object : SdpObserver {
            override fun onCreateSuccess(description: SessionDescription) {
                result.complete(description)
            }

            override fun onSetSuccess() {
                result.complete(null)
            }

            override fun onCreateFailure(error: String?) {
                result.completeExceptionally(IllegalStateException("Could not make the call description"))
            }

            override fun onSetFailure(error: String?) {
                result.completeExceptionally(IllegalStateException("Could not use the call description"))
            }
        })
        val description = result.await()
        checkOpen()
        return description
    }

    private suspend fun setLocal(made: SessionDescription?): String {
        checkNotNull(made)
        var sdp = withCallAudio(made.description)
        if (relayOnly) sdp = relayDescription(sdp)
        await { peer.setLocalDescription(it, SessionDescription(made.type, sdp)) }
        return sdp
    }

    private suspend fun setRemote(type: SessionDescription.Type, sdp: String) {
        await { peer.setRemoteDescription(it, SessionDescription(type, withCallAudio(sdp))) }
        remoteSet = true
        early.forEach { peer.addIceCandidate(it) }
        early.clear()
        // The other side's track exists from here on, and may have to start out silent.
        applyAudio()
    }

    /** [sdp] without any address of this phone's own: relay candidates only, and blank connection lines. */
    private fun relayDescription(sdp: String): String = sdp.split("\r\n").mapNotNull {
        when {
            it.startsWith("a=candidate:") -> relayCandidate(it)
            it.startsWith("c=") -> "c=IN IP4 0.0.0.0"
            else -> it
        }
    }.joinToString("\r\n")

    /** Null unless [line] is a relay candidate. Its related address, which would be this phone's own, is blanked. */
    private fun relayCandidate(line: String): String? =
        if (" typ relay" in line) line.replace(RELATED_ADDRESS, "raddr 0.0.0.0 rport 0") else null

    private fun onMain(action: () -> Unit) {
        main.post { if (!closed) action() }
    }

    private fun checkMainThread() = check(Looper.myLooper() == Looper.getMainLooper()) {
        "CallPeer is used from the main thread"
    }

    private fun checkOpen() {
        if (closed) throw CancellationException(CLOSED)
    }

    private companion object {
        const val CANDIDATE_BATCH_MS = 200L
        const val MAX_CANDIDATES = 100
        const val CLOSED = "The call is closed"
        val RELATED_ADDRESS = Regex("raddr \\S+ rport \\d+")

        /** One per process. Only touched on the main thread. */
        var shared: PeerConnectionFactory? = null

        /** The peer that the one audio module records for, so that its errors reach it. Only on the main thread. */
        var inUse: CallPeer? = null

        /** The audio module reports on its own threads. Its error text is not passed on. */
        private val recordErrors = object : JavaAudioDeviceModule.AudioRecordErrorCallback {
            private val main = Handler(Looper.getMainLooper())

            override fun onWebRtcAudioRecordInitError(error: String?) = report()

            override fun onWebRtcAudioRecordStartError(
                code: JavaAudioDeviceModule.AudioRecordStartErrorCode?,
                error: String?,
            ) = report()

            override fun onWebRtcAudioRecordError(error: String?) = report()

            private fun report() {
                main.post { inUse?.reportMicrophone() }
            }
        }

        fun factory(context: Context): PeerConnectionFactory = shared ?: run {
            val app = context.applicationContext
            // At LS_NONE an injected logger is given nothing, which silences WebRTC's Java side. It does NOT silence
            // the native side: this library version writes its own lines to logcat at info level whatever is set here
            // or with Logging.enableLogToDebugOutput. They have no SDP and cut addresses down to their network part, but
            // they do name ICE passwords and ports.
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(app)
                    .setInjectableLogger(Loggable { _, _, _ -> }, Logging.Severity.LS_NONE)
                    .createInitializationOptions()
            )
            val audio = JavaAudioDeviceModule.builder(app)
                .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .setUseHardwareAcousticEchoCanceler(JavaAudioDeviceModule.isBuiltInAcousticEchoCancelerSupported())
                .setUseHardwareNoiseSuppressor(JavaAudioDeviceModule.isBuiltInNoiseSuppressorSupported())
                .setAudioRecordErrorCallback(recordErrors)
                .createAudioDeviceModule()
            val factory = PeerConnectionFactory.builder().setAudioDeviceModule(audio).createPeerConnectionFactory()
            // The factory holds its own reference.
            audio.release()
            factory.also { shared = it }
        }
    }
}

/**
 * [sdp] with Opus set to a constant bitrate: no silence suppression, so packets keep coming at one size and do not
 * give away the rhythm of the speech, with error correction on, at about 24 kbps.
 *
 * The header extensions for audio levels are left out: encryption does not cover them, so every packet would show how
 * loud the speech in it is.
 */
fun withCallAudio(sdp: String): String {
    val levels = listOf(":rtp-hdrext:ssrc-audio-level", ":rtp-hdrext:csrc-audio-level")
    val ours = listOf("cbr=1", "usedtx=0", "useinbandfec=1", "maxaveragebitrate=24000")
    val end = if ("\r\n" in sdp) "\r\n" else "\n"
    val lines = sdp.split(end)
        .filterNot { it.startsWith("a=extmap:") && levels.any { level -> level in it } }
        .toMutableList()
    val opus = Regex("a=rtpmap:(\\d+) opus/48000.*", RegexOption.IGNORE_CASE)
    for ((rtpmap, type) in lines.mapNotNull { line -> opus.matchEntire(line)?.let { line to it.groupValues[1] } }) {
        val prefix = "a=fmtp:$type "
        val at = lines.indexOfFirst { it.startsWith(prefix) }
        // Keyed by name, so that ours take the place of values already there.
        val given = if (at < 0) emptyList() else lines[at].removePrefix(prefix).split(';')
        val parameters = (given + ours).filter { it.isNotBlank() }
            .associateBy { it.substringBefore('=').trim().lowercase() }
        val fmtp = prefix + parameters.values.joinToString(";") { it.trim() }
        if (at < 0) lines.add(lines.indexOf(rtpmap) + 1, fmtp) else lines[at] = fmtp
    }
    return lines.joinToString(end)
}
