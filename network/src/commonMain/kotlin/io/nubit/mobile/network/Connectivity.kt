package io.nubit.mobile.network

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Whether the phone has a network. It says nothing of whether the server answers: a request can still fail as
 * offline, and that answer is the one to trust. Use it to try again when the connection is back, not to decide
 * whether to try.
 */
public interface Connectivity {
    public val online: StateFlow<Boolean>

    /** Where nothing watches the network: always online, so nothing waits for a connection that is never announced. */
    public object Unknown : Connectivity {
        override val online: StateFlow<Boolean> = MutableStateFlow(true)
    }
}

/** Runs [action] every time the network comes back, until cancelled: what sends an outbox again. */
public suspend fun Connectivity.whenBack(action: suspend () -> Unit) {
    var before = online.value
    online.collect { now ->
        if (now && !before) action()
        before = now
    }
}
