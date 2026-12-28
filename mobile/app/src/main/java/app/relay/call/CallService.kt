package app.relay.call

import android.Manifest
import android.app.ActivityManager
import android.app.ActivityManager.RunningAppProcessInfo
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import app.relay.RelayApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred

/**
 * Keeps the process alive for the current call, and from the answer on, the microphone allowed. It does not hold the
 * socket: [CallManager] does that for as long as there is a call.
 *
 * Android allows the microphone type only when the user just acted (dialled, or tapped Answer). So the type is
 * "phoneCall" while a call rings, and "microphone" is added when the call is answered or was made here. A call is not
 * answered, and does not go on, without it: it would connect with no sound.
 *
 * Everything here, the companion's functions too, runs on the main thread.
 */
class CallService : Service() {
    private val calls get() = (application as RelayApplication).callManager
    private var inForeground = false

    /** The [CallUi.session] that the microphone type was added for, or 0. */
    private var microphoneFor = 0
    private var lastStartId = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        running = this
        val call = calls.call.value
        // The call that the answer is for may have ended, and another one may ring by now: that one is left alone.
        val answerFor = if (intent?.action == ANSWER) intent.getIntExtra(SESSION, 0) else 0
        val answering = call?.phase == CallPhase.Incoming && call.session == answerFor
        // Android ends the app unless every start goes to the foreground, so also when the call is over by now.
        val asWanted = enterForeground(call, answering || needsMicrophone(call))
        when {
            call == null -> stop()
            // Refused: it keeps ringing, and sounds again so that the user sees it and answers from the screen.
            answering -> if (asWanted) {
                calls.answer(answerFor)
            } else {
                CallNotifications.post(this, call, true, alert = true)
            }
            !asWanted -> calls.microphoneFailed()
        }
        if (answerFor != 0 && answerFor == answerSession) answerResult?.complete(answering && asWanted)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (running === this) running = null
    }

    private fun update(call: CallUi) {
        val added = microphoneFor == call.session
        if (needsMicrophone(call) && !added) {
            if (!enterForeground(call, true)) calls.microphoneFailed()
        } else if (!added && microphoneFor != 0) {
            // A new call rings right after one that had the microphone, which it may not have before the user acts.
            enterForeground(call, false)
        } else {
            CallNotifications.post(this, call, inForeground)
        }
    }

    /**
     * Goes to the foreground, or changes the type and notification there. False when [withMicrophone] was asked for and
     * is not allowed. Once added, the microphone stays for as long as that call lasts.
     */
    private fun enterForeground(call: CallUi?, withMicrophone: Boolean): Boolean {
        val kept = call != null && call.session == microphoneFor
        val wanted = kept || (withMicrophone && mayRecord())
        var type = 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) type = ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
        if (wanted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        try {
            ServiceCompat.startForeground(
                this, CallNotifications.ID, CallNotifications.build(this, call, foreground = true), type,
            )
            CallNotifications.posted(call)
            inForeground = true
            microphoneFor = if (wanted) call?.session ?: 0 else 0
        } catch (e: Exception) {
            // Refused from the background. Without the microphone it is allowed.
            if (wanted && !kept) enterForeground(call, false)
        }
        return !withMicrophone || (call != null && call.session == microphoneFor)
    }

    /**
     * Android 14 and later refuse the microphone type when it may not be used. Android 11 to 13 give the type and then
     * record silence for a service that was not started from the screen, so there the app has to be on screen.
     */
    private fun mayRecord(): Boolean {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return false
        if (Build.VERSION.SDK_INT !in Build.VERSION_CODES.R..Build.VERSION_CODES.TIRAMISU) return true
        val process = RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(process)
        return process.importance == RunningAppProcessInfo.IMPORTANCE_FOREGROUND ||
            process.importance == RunningAppProcessInfo.IMPORTANCE_VISIBLE
    }

    private fun stop() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        inForeground = false
        microphoneFor = 0
        // False when another start is on its way, which then needs this service.
        if (stopSelfResult(lastStartId)) running = null
    }

    companion object {
        private const val ANSWER = "app.relay.call.ANSWER"

        /** In an [ANSWER] intent, the [CallUi.session] of the call to answer. */
        private const val SESSION = "session"
        private var running: CallService? = null

        /** Whether the answer that is on its way went ahead, and the [CallUi.session] it is for. */
        private var answerResult: CompletableDeferred<Boolean>? = null
        private var answerSession = 0

        /** Outgoing calls are made from the screen, so theirs is on from the start. */
        private fun needsMicrophone(call: CallUi?): Boolean =
            call != null && call.phase != CallPhase.Ended && (call.outgoing || call.phase != CallPhase.Incoming)

        /** False when Android refuses: the app is in the background and the user did nothing to allow it. */
        fun start(context: Context): Boolean = start(context, Intent(context, CallService::class.java))

        private fun start(context: Context, intent: Intent): Boolean = try {
            context.startForegroundService(intent)
            true
        } catch (e: IllegalStateException) {
            // ForegroundServiceStartNotAllowedException, from Android 12.
            false
        }

        /**
         * Shows [call] to Android: through the service, or while Android refuses that, by the notification alone, which
         * still rings. The service then starts when the user acts.
         */
        fun show(context: Context, call: CallUi?) {
            val service = running
            when {
                call == null -> {
                    service?.stop()
                    CallNotifications.cancel(context)
                }
                service != null -> service.update(call)
                call.phase == CallPhase.Ended -> CallNotifications.cancel(context)
                !start(context) ->
                    if (needsMicrophone(call)) {
                        (context.applicationContext as RelayApplication).callManager.microphoneFailed()
                    } else {
                        CallNotifications.post(context, call, false)
                    }
            }
        }

        /**
         * Answers the ringing call, with the microphone type on the service first. When that cannot be had, the call
         * keeps ringing and the notification sounds again, so that the user answers from the screen. From a headset,
         * watch or car with no screen open, Android may refuse.
         *
         * The result is true when the call was answered. It comes once the service has started.
         */
        fun answer(context: Context): Deferred<Boolean> {
            val call = (context.applicationContext as RelayApplication).callManager.call.value
            if (call == null || call.phase != CallPhase.Incoming) return CompletableDeferred(false)
            // An answer on its way for an earlier call did not happen.
            if (answerSession != call.session) answerResult?.complete(false)
            val result = answerResult?.takeUnless { it.isCompleted } ?: CompletableDeferred()
            answerResult = result
            answerSession = call.session
            val granted =
                context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            val intent = Intent(context, CallService::class.java).setAction(ANSWER).putExtra(SESSION, call.session)
            if (!granted || !start(context, intent)) {
                CallNotifications.post(context, call, running != null, alert = true)
                result.complete(false)
            }
            return result
        }
    }
}
