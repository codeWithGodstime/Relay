package app.relay

import android.app.Application
import app.relay.call.CallManager
import app.relay.call.CallService
import app.relay.call.CallTelecom
import app.relay.data.RelayRepository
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
    private val shared: Pair<RelayRepository, CallManager> by lazy {
        val repository = RelayRepository(this)
        repository to CallManager(this, repository).also(::watch)
    }

    /**
     * The one repository, so there is one socket and one encryption state. A push or a call can need them with no
     * screen open, so no screen owns it.
     */
    val repository: RelayRepository get() = shared.first

    /** The one call manager. */
    val callManager: CallManager get() = shared.second

    /** The one place that tells Android about the current call, with a screen open or not. */
    private fun watch(calls: CallManager) {
        val telecom = CallTelecom(this, calls)
        MainScope().launch {
            // Muting shows nowhere outside the call screen.
            calls.call.map { it?.copy(muted = false) }.distinctUntilChanged().collect {
                // The notification first: Android wants to see it soon after it hears of the call.
                CallService.show(this@RelayApplication, it)
                telecom.update(it)
            }
        }
    }
}
