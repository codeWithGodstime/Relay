package app.relay

import android.app.Application
import app.relay.data.RelayRepository

/** Holds what there must be only one of per process. */
class RelayApplication : Application() {
    /**
     * The one repository, so there is one socket and one encryption state. A push or a call can need them with no
     * screen open, so no screen owns it. Made on first use.
     */
    val repository: RelayRepository by lazy { RelayRepository(this) }
}
