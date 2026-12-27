package app.relay.ui.call

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import app.relay.RelayApplication
import app.relay.call.CallNotifications
import app.relay.call.CallService
import app.relay.ui.theme.RelayTheme

/** The screen of the current call. It shows over the lock screen, so nothing in it leads to the chats. */
class CallActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        val calls = (application as RelayApplication).callManager
        answerIfAsked(intent)
        setContent {
            RelayTheme {
                val call by calls.call.collectAsState()
                LaunchedEffect(call == null) { if (call == null) finish() }
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Column(
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(call?.name.orEmpty(), style = MaterialTheme.typography.headlineMedium)
                        Text(call?.let(CallNotifications::status).orEmpty())
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        answerIfAsked(intent)
    }

    /** The notification's Answer button opens this screen, so that Android allows the microphone. Once only. */
    private fun answerIfAsked(intent: Intent) {
        if (intent.action != ANSWER) return
        intent.action = null
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            CallService.answer(this)
        }
    }

    companion object {
        /** The intent action of the notification's Answer button. */
        const val ANSWER = "app.relay.call.ANSWER"
    }
}
