package app.relay

import android.app.Application
import app.relay.call.CallManager
import app.relay.data.RelayRepository

/** Holds what there must be only one of per process. */
class RelayApplication : Application() {
    /**
     * The repository and the call manager, made together on first use: call events that arrive with no manager are
     * lost until the socket next reconnects.
     */
    private val shared: Pair<RelayRepository, CallManager> by lazy {
        val repository = RelayRepository(this)
        repository to CallManager(this, repository)
    }

    /**
     * The one repository, so there is one socket and one encryption state. A push or a call can need them with no
     * screen open, so no screen owns it.
     */
    val repository: RelayRepository get() = shared.first

    /** The one call manager. */
    val callManager: CallManager get() = shared.second
}
