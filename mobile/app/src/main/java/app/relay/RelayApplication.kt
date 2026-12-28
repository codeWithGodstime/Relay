package app.relay

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle
import app.relay.call.CallManager
import app.relay.call.CallNotifications
import app.relay.call.CallPhase
import app.relay.call.CallService
import app.relay.call.CallTelecom
import app.relay.call.CallUi
import app.relay.data.RelayRepository
import app.relay.ui.call.CallActivity
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Holds what there must be only one of per process. */
class RelayApplication : Application() {
    /**
     * The repository and the call manager, made together on first use: call events that arrive with no manager are
     * lost until the socket next reconnects.
     */
    private val shared: Lazy<Pair<RelayRepository, CallManager>> = lazy {
        val repository = RelayRepository(this)
        repository to CallManager(this, repository).also(::watch)
    }

    /**
     * The one repository, so there is one socket and one encryption state. A push or a call can need them with no
     * screen open, so no screen owns it.
     */
    val repository: RelayRepository get() = shared.value.first

    /** The one call manager. */
    val callManager: CallManager get() = shared.value.second

    /** The app's activities that are on screen. */
    private val started = HashSet<Activity>()

    /** The session of the last call whose screen has been up, so that it is opened once only. */
    private var shown = 0

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                started.add(activity)
                // A call may have rung with the app off screen. Looking must not make the call manager.
                if (shared.isInitialized()) showRinging(callManager.call.value)
            }

            override fun onActivityStopped(activity: Activity) {
                started.remove(activity)
                // The app's own ringing stops with its last screen, but not for a turn of the phone.
                if (started.isEmpty() && !activity.isChangingConfigurations) {
                    CallNotifications.ringFromApp(this@RelayApplication, false)
                }
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    /** The one place that tells Android about the current call, with a screen open or not. */
    private fun watch(calls: CallManager) {
        val telecom = CallTelecom(this, calls)
        MainScope().launch {
            // Muting shows nowhere outside the call screen.
            calls.call.map { it?.copy(muted = false) }.distinctUntilChanged().collect {
                // The notification first: Android wants to see it soon after it hears of the call.
                CallService.show(this@RelayApplication, it)
                telecom.update(it)
                showRinging(it)
            }
        }
    }

    /**
     * With notifications refused nothing else shows a ringing call, or sounds for it. The call screen follows the call
     * by itself.
     */
    private fun showRinging(call: CallUi?) {
        CallNotifications.ringFromApp(this, call?.phase == CallPhase.Incoming && started.isNotEmpty())
        if (call == null) return
        // Also when the notification opened it.
        if (started.any { it is CallActivity }) {
            shown = call.session
        } else if (call.phase == CallPhase.Incoming && call.session != shown && started.isNotEmpty()) {
            shown = call.session
            startActivity(Intent(this, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}
