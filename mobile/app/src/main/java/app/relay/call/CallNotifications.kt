package app.relay.call

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import app.relay.R
import app.relay.RelayApplication
import app.relay.ui.call.CallActivity
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The call's notification and the notification channels. There is one call at a time, so one notification. */
object CallNotifications {
    const val ID = 1

    private const val CHANNEL_INCOMING = "calls_incoming"
    private const val CHANNEL_ONGOING = "calls_ongoing"
    private const val CHANNEL_MISSED = "calls_missed"

    /** Longer than any call can ring, so that a notification left by a process that died does not ring for ever. */
    private const val RING_LIMIT_MS = 60_000L

    /** How often it is looked whether Android rings for a call, and how long it is given to start. */
    private const val RING_CHECK_MS = 1_500L

    /** The [CallUi.session] of the last incoming call whose notification went up, and so has sounded. */
    private var rang = 0

    private val ringPattern = longArrayOf(0, 1000, 1000)
    private val ringAttributes: AudioAttributes by lazy {
        AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
    }

    /** How the app itself rings. */
    private enum class Ring { None, Vibration, Sound }

    /** The repeated look of [ringFromApp], how the app is ringing now, and what plays its ringtone. */
    private val main = Handler(Looper.getMainLooper())
    private var ringCheck: Runnable? = null
    private var appRinging = Ring.None
    private var ringtone: MediaPlayer? = null

    private fun createChannels(context: Context) {
        val incoming = NotificationChannel(CHANNEL_INCOMING, "Incoming calls", NotificationManager.IMPORTANCE_HIGH)
        incoming.setSound(Settings.System.DEFAULT_RINGTONE_URI, ringAttributes)
        incoming.enableVibration(true)
        incoming.vibrationPattern = ringPattern
        incoming.lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        val ongoing = NotificationChannel(CHANNEL_ONGOING, "Ongoing calls", NotificationManager.IMPORTANCE_LOW)
        ongoing.setSound(null, null)
        val missed = NotificationChannel(CHANNEL_MISSED, "Missed calls", NotificationManager.IMPORTANCE_DEFAULT)
        context.getSystemService(NotificationManager::class.java)
            .createNotificationChannels(listOf(incoming, ongoing, missed))
    }

    /**
     * While [waiting], which is while a call rings with Relay on screen, rings from the app if Android does not ring
     * for it: incoming calls are blocked, or notifications are refused and the call's is not shown. Android 13 and
     * later can show a call's notification despite the refusal, so it is looked for, again and again, since it can
     * come late. A channel that the user made silent stays silent, and one without a sound only vibrates.
     */
    fun ringFromApp(context: Context, waiting: Boolean) {
        if (!waiting) {
            ringCheck?.let(main::removeCallbacks)
            ringCheck = null
            ring(context, Ring.None)
            return
        }
        if (ringCheck != null) return
        val notifications = context.getSystemService(NotificationManager::class.java)
        val check = object : Runnable {
            override fun run() {
                val channel = notifications.getNotificationChannel(CHANNEL_INCOMING)
                val heard = channel?.importance != NotificationManager.IMPORTANCE_NONE && (
                    notifications.areNotificationsEnabled() ||
                        notifications.activeNotifications.any {
                            it.id == ID && it.notification.channelId == CHANNEL_INCOMING
                        }
                    )
                // What the user chose for the channel. A blocked one is no such choice: the call still has to be heard.
                val most = when {
                    channel == null || channel.importance == NotificationManager.IMPORTANCE_NONE -> Ring.Sound
                    channel.importance < NotificationManager.IMPORTANCE_DEFAULT -> Ring.None
                    !channel.sound?.toString().isNullOrEmpty() -> Ring.Sound
                    channel.shouldVibrate() -> Ring.Vibration
                    else -> Ring.None
                }
                ring(context, if (heard) Ring.None else most)
                main.postDelayed(this, RING_CHECK_MS)
            }
        }
        ringCheck = check
        // Not at once: the notification has to have had the time to go up.
        main.postDelayed(check, RING_CHECK_MS)
    }

    /**
     * Starts, changes or stops the app's own ringing, which is [most] at the most. Silent, vibrate and Do Not Disturb
     * count as they do for a ringtone, also when they change while it rings, since it is asked again and again. Under
     * Do Not Disturb it stays quiet for every caller, since the app cannot tell whom that lets through.
     */
    private fun ring(context: Context, most: Ring) {
        val mode = context.getSystemService(AudioManager::class.java).ringerMode
        val filter = context.getSystemService(NotificationManager::class.java).currentInterruptionFilter
        val wanted = when {
            most == Ring.None || mode == AudioManager.RINGER_MODE_SILENT -> Ring.None
            filter > NotificationManager.INTERRUPTION_FILTER_ALL -> Ring.None
            mode == AudioManager.RINGER_MODE_VIBRATE -> Ring.Vibration
            else -> most
        }
        if (wanted == appRinging) return
        appRinging = wanted
        val vibrator = context.getSystemService(Vibrator::class.java)
        ringtone?.release()
        ringtone = null
        vibrator.cancel()
        if (wanted == Ring.None) return
        val vibration = VibrationEffect.createWaveform(ringPattern, 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            vibrator.vibrate(vibration, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_RINGTONE))
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(vibration, ringAttributes)
        }
        if (wanted != Ring.Sound) return
        val player = MediaPlayer()
        // With no ringtone set, or one that cannot be read, the vibration is left.
        runCatching {
            player.setAudioAttributes(ringAttributes)
            player.setDataSource(context, Settings.System.DEFAULT_RINGTONE_URI)
            player.isLooping = true
            player.setOnPreparedListener { it.start() }
            player.prepareAsync()
            ringtone = player
        }.onFailure { player.release() }
    }

    /** Where the call stands, in words. Empty while the audio is up, where the time is shown instead. */
    fun status(call: CallUi): String = if (call.held) "On hold" else when (call.phase) {
        CallPhase.Dialing -> "Calling..."
        CallPhase.RingingOut -> "Ringing..."
        CallPhase.Incoming -> "Relay voice call"
        CallPhase.Connecting -> "Connecting..."
        CallPhase.Active -> ""
        CallPhase.Reconnecting -> "Reconnecting..."
        CallPhase.Ended -> call.message ?: "Call ended"
    }

    /**
     * [call] as a notification. With no call it is a stand-in, for a service that was started for a call that is over
     * already. [foreground] says that the service shows it: Android takes the call style for an ongoing call only then.
     * A call that has not rung yet sounds, also when the notification of the one before is still up. With [alert] a
     * call that has rung sounds again.
     */
    fun build(context: Context, call: CallUi?, foreground: Boolean, alert: Boolean = false): Notification {
        createChannels(context)
        val ringing = call?.phase == CallPhase.Incoming
        val unheard = ringing && call?.session != rang
        val builder = NotificationCompat.Builder(context, if (ringing) CHANNEL_INCOMING else CHANNEL_ONGOING)
            .setSmallIcon(R.drawable.ic_call)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(!alert && !unheard)
            .setOngoing(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        if (call == null) return builder.setContentTitle("Relay voice call").build()

        val name = call.name.ifBlank { "Relay" }
        val open = activity(context, null, null)
        builder.setContentTitle(name).setContentText(status(call).ifEmpty { null }).setContentIntent(open)
        if (call.phase == CallPhase.Ended) return builder.build()

        val connectedAt = call.connectedAtMs
        if (call.phase == CallPhase.Active && connectedAt != null) {
            // The chronometer counts from a time of day, and the call's time is on the clock since the phone started.
            builder.setWhen(System.currentTimeMillis() - (SystemClock.elapsedRealtime() - connectedAt))
                .setUsesChronometer(true).setShowWhen(true)
        } else {
            builder.setShowWhen(false)
        }
        val person = Person.Builder().setName(name).setImportant(true).build()
        if (ringing) {
            builder.setStyle(
                NotificationCompat.CallStyle.forIncomingCall(
                    person,
                    action(context, CallActionReceiver.DECLINE, call.callId),
                    activity(context, CallActivity.ANSWER, call.callId),
                )
            )
            builder.setFullScreenIntent(open, true).setPriority(NotificationCompat.PRIORITY_MAX)
                .setTimeoutAfter(RING_LIMIT_MS)
        } else if (foreground) {
            builder.setStyle(
                NotificationCompat.CallStyle.forOngoingCall(
                    person, action(context, CallActionReceiver.END, call.callId),
                )
            )
        } else {
            builder.addAction(R.drawable.ic_call, "End", action(context, CallActionReceiver.END, call.callId))
        }
        return builder.build().also { if (ringing) it.flags = it.flags or Notification.FLAG_INSISTENT }
    }

    /** Takes note that the notification of [call] went up. */
    fun posted(call: CallUi?) {
        if (call?.phase == CallPhase.Incoming) rang = call.session
    }

    /**
     * Shows [call] without the service. Android drops it when the user refused notifications. Nothing to do about a
     * refusal here, so it is not passed on.
     */
    fun post(context: Context, call: CallUi, foreground: Boolean, alert: Boolean = false) {
        runCatching {
            context.getSystemService(NotificationManager::class.java)
                .notify(ID, build(context, call, foreground, alert))
            posted(call)
        }
    }

    /** Does nothing to a notification that the service holds. */
    fun cancel(context: Context) {
        context.getSystemService(NotificationManager::class.java).cancel(ID)
    }

    /**
     * Opens the call screen, and with [CallActivity.ANSWER] answers the call [callId] from there.
     *
     * A button has a request code of its call's own. With one code for all calls, a new call would put its id into the
     * buttons of the one before, since extras do not tell two PendingIntents apart.
     */
    private fun activity(context: Context, action: String?, callId: String?): PendingIntent = PendingIntent.getActivity(
        context,
        callId?.hashCode() ?: 0,
        Intent(context, CallActivity::class.java).setAction(action).putExtra(CALL_ID, callId)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun action(context: Context, action: String, callId: String): PendingIntent = PendingIntent.getBroadcast(
        context,
        callId.hashCode(),
        Intent(context, CallActionReceiver::class.java).setAction(action).putExtra(CALL_ID, callId),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** In the intent of a button, the [CallUi.callId] of the call it was shown for. */
    const val CALL_ID = "callId"
}

/**
 * Decline and End in the notification. A receiver, since it can be reached from the background on every Android version,
 * where starting a service cannot. Not exported.
 */
class CallActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val calls = (context.applicationContext as RelayApplication).callManager
        // Left over from a process that has gone.
        if (calls.call.value == null) return CallNotifications.cancel(context)
        // Whether the button's call is still the current one is for the CallManager to tell, which alone knows at once.
        val callId = intent.getStringExtra(CallNotifications.CALL_ID) ?: return
        when (intent.action) {
            DECLINE -> calls.decline(callId)
            END -> calls.hangUp(callId)
            else -> return
        }
        // With no service running, keeps the process awake long enough to send the word to the other phone.
        val pending = goAsync()
        MainScope().launch {
            delay(SEND_MS)
            pending.finish()
        }
    }

    companion object {
        const val DECLINE = "app.relay.call.DECLINE"
        const val END = "app.relay.call.END"
        private const val SEND_MS = 3_000L
    }
}
