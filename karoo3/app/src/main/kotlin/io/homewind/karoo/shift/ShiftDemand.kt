// Written from the OpenBikeControl specification (MIT) and Homewind captures; contains no third-party implementation code.
package io.homewind.karoo.shift

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Whether direct mode is needed (the switch is combined with it elsewhere, see [run]):
 * needed while a user holds it (a ride recording or paused, a visible Homewind field, the
 * settings screen) or an app is connected. When the last of them goes, [demand] turns false
 * after [graceMs] (page swipes stop and restart field views; a reconnecting app).
 *
 * Only sets a flag: nothing of the OBC part is created here.
 */
class ShiftDemand(private val scope: CoroutineScope, private val graceMs: Long = GRACE_MS) {
    private val lock = Any()
    private val users = mutableSetOf<String>()
    private var appConnected = false
    private var pendingStop: Job? = null

    private val _demand = MutableStateFlow(false)
    val demand: StateFlow<Boolean> = _demand.asStateFlow()

    fun acquire(key: String) = update { users += key }

    fun release(key: String) = update { users -= key }

    /** Target state is "app": keeps direct mode running without any user. */
    fun setAppConnected(connected: Boolean) = update { appConnected = connected }

    /** Service destroyed: forget all users and stop at once. */
    fun clear() {
        synchronized(lock) {
            users.clear()
            appConnected = false
            pendingStop?.cancel()
            pendingStop = null
            _demand.value = false
        }
    }

    private fun update(change: () -> Unit) {
        synchronized(lock) {
            change()
            if (held()) {
                pendingStop?.cancel()
                pendingStop = null
                _demand.value = true
            } else if (_demand.value && pendingStop == null) {
                pendingStop = scope.launch {
                    delay(graceMs)
                    val self = currentCoroutineContext()[Job]
                    synchronized(lock) {
                        // A newer acquire may have replaced or cancelled this timer meanwhile.
                        if (pendingStop !== self) return@launch
                        pendingStop = null
                        if (!held()) _demand.value = false
                    }
                }
            }
        }
    }

    private fun held() = users.isNotEmpty() || appConnected

    companion object {
        const val GRACE_MS = 10_000L

        /** Direct mode runs while the switch is on and it is needed. */
        fun run(switchOn: Boolean, needed: Boolean): Boolean = switchOn && needed
    }
}
