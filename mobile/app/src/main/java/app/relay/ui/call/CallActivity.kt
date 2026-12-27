package app.relay.ui.call

import android.Manifest
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.relay.RelayApplication
import app.relay.call.AudioRoute
import app.relay.call.CallNotifications
import app.relay.call.CallPhase
import app.relay.call.CallService
import app.relay.call.CallUi
import app.relay.ui.theme.RelayTheme
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** The screen of the current call. It shows over the lock screen, so nothing in it leads to the chats. */
class CallActivity : ComponentActivity() {
    /** Kept while the activity is made again, as on a turn of the phone. */
    class Kept : ViewModel() {
        /** A call that was declined for want of the microphone, which stays on screen to say why. */
        var refused by mutableStateOf<CallUi?>(null)
    }

    private val calls get() = (application as RelayApplication).callManager
    private val kept: Kept by viewModels()

    /** The id of the call that the microphone dialog is up for. */
    private var askingFor by mutableStateOf<String?>(null)

    /**
     * The id of the call whose notification's Answer was pressed: answered once the screen is up, which unlocking needs.
     */
    private var answerAsked: String? = null
    private var unlocking = false

    /** Turns the screen off while something is near it. Null on a phone that cannot. */
    private val proximity: PowerManager.WakeLock? by lazy {
        getSystemService(PowerManager::class.java)
            .takeIf { it.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK) }
            ?.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "relay:call")
            ?.apply { setReferenceCounted(false) }
    }

    // Several permissions, though one is asked: only this tells a dialog that was taken down from a refusal.
    private val microphone = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        val asked = askingFor
        askingFor = null
        val call = calls.call.value
        // The call may be over, or another one, by now.
        if (grants.isNotEmpty() && call != null && call.callId == asked && call.phase == CallPhase.Incoming) {
            if (grants.values.all { it }) {
                CallService.answer(this)
            } else {
                kept.refused = call.copy(phase = CallPhase.Ended, message = "Call declined")
                calls.decline()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        volumeControlStream = AudioManager.STREAM_VOICE_CALL
        askingFor = savedInstanceState?.getString(ASKING_FOR)
        // Not when made again: the intent is the same one as before.
        if (savedInstanceState == null && intent.action == ANSWER) {
            answerAsked = intent.getStringExtra(CallNotifications.CALL_ID)
        }
        holdProximityAtTheEar()
        setContent {
            RelayTheme {
                val current by calls.call.collectAsState()
                val routes by calls.audioRoutes.collectAsState()
                // A new call takes the place of the one that was refused.
                LaunchedEffect(current?.session) {
                    current?.let { if (it.session != kept.refused?.session) kept.refused = null }
                }
                val refused = kept.refused?.takeIf { current == null || current?.session == it.session }
                val call = refused ?: current
                // Not while the microphone dialog is up: its answer comes here.
                val over = call == null && askingFor == null
                LaunchedEffect(over) { if (over) finish() }
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    call?.let {
                        CallScreen(
                            call = it,
                            routes = routes,
                            onAnswer = { answer(it.callId) },
                            onDecline = calls::decline,
                            onHangUp = calls::hangUp,
                            onToggleMute = calls::toggleMute,
                            onChooseRoute = calls::chooseRoute,
                            onResume = calls::resume,
                            microphoneRefused = refused != null,
                            onOpenSettings = ::openSettings,
                        )
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == ANSWER) answerAsked = intent.getStringExtra(CallNotifications.CALL_ID)
    }

    override fun onResume() {
        super.onResume()
        answerAsked?.let {
            answerAsked = null
            answer(it)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(ASKING_FOR, askingFor)
    }

    override fun onStop() {
        super.onStop()
        // Left while it says why the call was declined: there is nothing to come back to.
        if (kept.refused != null && !unlocking && !isChangingConfigurations) finish()
    }

    /** Answers the ringing call if it is [callId], after asking for the microphone when that is missing. */
    private fun answer(callId: String) {
        val call = calls.call.value
        if (call?.callId != callId || call.phase != CallPhase.Incoming || askingFor != null) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            CallService.answer(this)
            return
        }
        // Some Android versions show no permission dialog over the lock screen.
        unlocked {
            val now = calls.call.value
            if (now?.callId == call.callId && now.phase == CallPhase.Incoming && askingFor == null) {
                askingFor = call.callId
                microphone.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
            }
        }
    }

    private fun openSettings() = unlocked {
        startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        finish()
    }

    /** Runs [then] with the phone unlocked, asking for the unlock first when it is locked. */
    private fun unlocked(then: () -> Unit) {
        val keyguard = getSystemService(KeyguardManager::class.java)
        if (!keyguard.isKeyguardLocked) return then()
        if (unlocking) return
        unlocking = true
        keyguard.requestDismissKeyguard(
            this,
            object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() {
                    unlocking = false
                    if (!isDestroyed && !isFinishing) then()
                }

                override fun onDismissCancelled() {
                    unlocking = false
                }

                // There was nothing to unlock after all.
                override fun onDismissError() = onDismissSucceeded()
            },
        )
    }

    /** While the screen is up and the call is on the earpiece. A ringing or ended call leaves the screen alone. */
    private fun holdProximityAtTheEar() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                try {
                    combine(calls.call, calls.audioRoutes) { call, routes ->
                        call != null && call.phase != CallPhase.Incoming && call.phase != CallPhase.Ended &&
                            routes.any { it.selected && it.kind == AudioRoute.Kind.Earpiece }
                    }.collect(::holdProximity)
                } finally {
                    // The screen was left.
                    holdProximity(false)
                }
            }
        }
    }

    private fun holdProximity(hold: Boolean) {
        val lock = proximity ?: return
        if (hold) lock.acquire(CALL_LIMIT_MS) else if (lock.isHeld) lock.release()
    }

    companion object {
        /** The intent action of the notification's Answer button. */
        const val ANSWER = "app.relay.call.ANSWER"

        private const val ASKING_FOR = "asking_for"

        /** The longest a call can last. */
        private const val CALL_LIMIT_MS = 4 * 60 * 60 * 1000L
    }
}
