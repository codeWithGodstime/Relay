package app.relay.call

import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.telecom.DisconnectCause
import androidx.core.net.toUri
import androidx.core.telecom.CallAttributesCompat
import androidx.core.telecom.CallControlResult
import androidx.core.telecom.CallControlScope
import androidx.core.telecom.CallEndpointCompat
import androidx.core.telecom.CallsManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Tells Android's telecom system about the current call, so that headset, watch and car buttons work, a normal phone
 * call and this one take turns, and the audio can be moved. One telecom session lasts as long as one [CallUi.session].
 *
 * Telecom is an extra: a call on a device without it, or one that it took and then loses, goes on without it, with the
 * speaker and the earpiece switched here instead.
 *
 * Main thread only.
 */
class CallTelecom(private val context: Context, private val calls: CallManager) {
    /** The call as it is now, and once it is over, how it ended. */
    private data class State(val call: CallUi, val end: CallEnd?)

    private class Session(val id: Int, val state: MutableStateFlow<State>) {
        lateinit var job: Job

        /** What talks to telecom inside the session. */
        var work: Job? = null

        /** Null until telecom took the call. */
        var control: CallControlScope? = null

        /** A headset, watch or car answered, so telecom must not be told again. */
        var answeredByTelecom = false

        /** Telecom asked for the end. */
        var disconnected = false

        /**
         * Telecom holds the call. Known here at once, where [CallUi.held] follows only after a trip through the
         * [CallManager].
         */
        var inactive = false

        /** Telecom stopped carrying the call. */
        var lost = false
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val audio = context.getSystemService(AudioManager::class.java)
    private var telecom: CallsManager? = null
    private var session: Session? = null

    /** The session before [session], which has to be gone before telecom takes the next one. */
    private var previous: Job? = null

    /** The audio mode to go back to, while the audio is switched here and not by telecom. */
    private var modeBefore: Int? = null

    init {
        calls.offerResume(::resume)
    }

    fun update(call: CallUi?) {
        session?.let {
            if (call == null || call.phase == CallPhase.Ended || call.session != it.id) end(it)
        }
        if (call == null || call.phase == CallPhase.Ended) return
        val current = session ?: start(call)
        current.state.value = State(call, null)
        if (current.lost) switchHere(call)
    }

    /** With [again], for a call that telecom had already and dropped. */
    private fun start(call: CallUi, again: Boolean = false): Session {
        val new = Session(call.session, MutableStateFlow(State(call, null)))
        session = new
        val before = previous
        new.job = scope.launch {
            before?.join()
            // Over already, while the one before was let go of.
            if (new.state.value.end != null) return@launch
            val manager = registered()
            var added = false
            if (manager != null) try {
                val attributes = CallAttributesCompat(
                    displayName = call.name.ifBlank { "Relay" },
                    // Not the number: what telecom is given can reach other devices and system logs.
                    address = "sip:relay".toUri(),
                    direction = if (call.outgoing) {
                        CallAttributesCompat.DIRECTION_OUTGOING
                    } else {
                        CallAttributesCompat.DIRECTION_INCOMING
                    },
                    callType = CallAttributesCompat.CALL_TYPE_AUDIO_CALL,
                )
                manager.addCall(
                    attributes,
                    onAnswer = { answered(new) },
                    onDisconnect = { disconnected(new) },
                    onSetActive = {
                        new.inactive = false
                        if (session === new) calls.setHeld(false)
                    },
                    onSetInactive = {
                        new.inactive = true
                        if (session === new) calls.setHeld(true)
                    },
                ) {
                    added = true
                    val control = this
                    new.control = control
                    if (!new.disconnected) new.work = launch { control.carry(new) }
                }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                // Android would not take the call, for example during another one. Not so for one it had already.
                if (!added && !again && session === new) calls.busyBySystem()
            }
            if ((manager == null || added || again) && session === new && !new.disconnected) {
                new.lost = true
                switchHere(new.state.value.call)
            }
        }
        return new
    }

    private fun end(ended: Session, how: CallEnd = calls.lastEnd) {
        ended.state.value = ended.state.value.copy(end = how)
        session = null
        previous = ended.job
        // Telecom may never answer, and the next call must not wait for it.
        scope.launch { if (withTimeoutOrNull(RELEASE_MS) { ended.job.join() } == null) ended.job.cancel() }
        calls.offerRoutes(emptyList()) {}
        modeBefore?.let {
            speaker(false)
            audio.mode = it
            modeBefore = null
        }
    }

    /** Null on a device that has no telecom support to register with. */
    @Suppress("DEPRECATION")
    private fun registered(): CallsManager? {
        telecom?.let { return it }
        // Phones that were updated to Android 13 may still declare only the older feature.
        val features = context.packageManager
        if (!features.hasSystemFeature(PackageManager.FEATURE_TELECOM) &&
            !features.hasSystemFeature(PackageManager.FEATURE_CONNECTION_SERVICE)
        ) return null
        return runCatching {
            CallsManager(context).also { it.registerAppWithTelecom(CallsManager.CAPABILITY_BASELINE) }
        }.getOrNull().also { telecom = it }
    }

    /** Passes on what happens to the call, until it is over. */
    private suspend fun CallControlScope.carry(of: Session) = coroutineScope {
        val control = this@carry
        // A child of this coroutine, so that both stop together.
        val endpoints = launch {
            combine(availableEndpoints, currentCallEndpoint) { all, current -> all to current }
                .collect { (all, current) -> offer(of, control, all, current) }
        }
        var answered = of.state.value.call.outgoing
        var active = false
        of.state.takeWhile { it.end == null }.collect { (call, _) ->
            if (!answered && call.phase != CallPhase.Incoming) {
                answered = true
                if (!of.answeredByTelecom) {
                    withTimeoutOrNull(RELEASE_MS) { answer(CallAttributesCompat.CALL_TYPE_AUDIO_CALL) }
                }
            }
            // Not while held: that would take the call back from whatever it is held for.
            if (!active && call.phase == CallPhase.Active && !call.held && !of.inactive) {
                active = true
                withTimeoutOrNull(RELEASE_MS) { setActive() }
            }
        }
        // Telecom takes no "busy": that is one more way for the other side to end it.
        val cause = when (of.state.value.end) {
            CallEnd.Remote -> DisconnectCause.REMOTE
            CallEnd.Missed -> DisconnectCause.MISSED
            CallEnd.Rejected -> DisconnectCause.REJECTED
            else -> DisconnectCause.LOCAL
        }
        disconnect(DisconnectCause(cause))
        endpoints.cancel()
    }

    /**
     * A headset, watch or car pressed answer. When the call cannot be answered, it keeps ringing here.
     *
     * Telecom shows the call as answered by now (Android 14 and later), and takes that back only by dropping the call,
     * which is what throwing from here does. So telecom is then given the call again, as one that rings.
     */
    private suspend fun answered(of: Session) {
        if (session !== of || of.state.value.call.phase != CallPhase.Incoming) return
        if (withTimeoutOrNull(ANSWER_MS) { CallService.answer(context).await() } == true) {
            of.answeredByTelecom = true
            return
        }
        // Over, or answered from the screen, while the service was waited for.
        val call = of.state.value.call
        if (session !== of || call.phase != CallPhase.Incoming) return
        end(of, CallEnd.Local)
        start(call, again = true)
        // A cancellation, so that the failure ends this callback and nothing else.
        throw CancellationException()
    }

    /**
     * Resume was pressed. The call comes off hold only when telecom takes it back, which it may refuse, for example
     * while a mobile call is still on: it then stays held. Without telecom there is nobody to ask. When telecom makes
     * the call active by itself, onSetActive does the same.
     */
    private fun resume() {
        scope.launch {
            val current = session ?: return@launch
            if (!current.lost) {
                // Before Android 14 telecom agrees to whatever is asked, so a mobile call is looked for here.
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                    audio.mode == AudioManager.MODE_IN_CALL
                ) return@launch
                val control = current.control ?: return@launch
                // Cleared before asking: a hold that arrives during the wait sets it again, and then stands.
                val wasInactive = current.inactive
                current.inactive = false
                val result = runCatching { withTimeoutOrNull(RELEASE_MS) { control.setActive() } }.getOrNull()
                if (result !is CallControlResult.Success) {
                    current.inactive = current.inactive || wasInactive
                    return@launch
                }
                if (session !== current || current.inactive) return@launch
            }
            calls.setHeld(false)
        }
    }

    /** A button or the system ended the call. It is not told back: telecom knows. */
    private fun disconnected(of: Session) {
        of.disconnected = true
        if (session === of) calls.hangUp()
        // Lets the session finish.
        of.work?.cancel()
    }

    private fun offer(of: Session, control: CallControlScope, all: List<CallEndpointCompat>, current: CallEndpointCompat) {
        if (session !== of) return
        val routes = all.map { AudioRoute(kind(it), it.name.toString(), it.identifier == current.identifier) }
        calls.offerRoutes(routes) { route ->
            scope.launch {
                val to = all.firstOrNull { kind(it) == route.kind && it.name.toString() == route.name }
                if (to != null && session === of) control.requestEndpointChange(to)
            }
        }
    }

    private fun kind(endpoint: CallEndpointCompat) = when (endpoint.type) {
        CallEndpointCompat.TYPE_EARPIECE -> AudioRoute.Kind.Earpiece
        CallEndpointCompat.TYPE_SPEAKER -> AudioRoute.Kind.Speaker
        CallEndpointCompat.TYPE_BLUETOOTH -> AudioRoute.Kind.Bluetooth
        CallEndpointCompat.TYPE_WIRED_HEADSET -> AudioRoute.Kind.Headset
        else -> AudioRoute.Kind.Other
    }

    /** Sets up the audio without telecom. Not while it rings: the audio mode would move the ringtone. */
    private fun switchHere(call: CallUi) {
        if (call.phase == CallPhase.Incoming || modeBefore != null) return
        modeBefore = audio.mode
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        offerHere(speakerOn = false)
    }

    private fun offerHere(speakerOn: Boolean) {
        val routes = listOf(
            AudioRoute(AudioRoute.Kind.Earpiece, "Phone", !speakerOn),
            AudioRoute(AudioRoute.Kind.Speaker, "Speaker", speakerOn),
        )
        calls.offerRoutes(routes) { route ->
            scope.launch {
                if (modeBefore == null) return@launch
                val on = route.kind == AudioRoute.Kind.Speaker
                speaker(on)
                offerHere(on)
            }
        }
    }

    private fun speaker(on: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            @Suppress("DEPRECATION")
            audio.isSpeakerphoneOn = on
        } else if (on) {
            audio.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                ?.let(audio::setCommunicationDevice)
        } else {
            audio.clearCommunicationDevice()
        }
    }

    private companion object {
        const val RELEASE_MS = 3_000L

        /** Telecom gives its callback 5 seconds. */
        const val ANSWER_MS = 3_000L
    }
}
