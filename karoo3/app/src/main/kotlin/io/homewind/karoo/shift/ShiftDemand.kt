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
 * A connected app keeps direct mode up without any user (riding in MyWhoosh or Zwift without
 * recording on the Karoo). After a Karoo ride ends ([rideEnded]) it no longer counts until the
 * next ride starts: a ride app left open does not keep the server, Wi-Fi and steering sensor
 * running (maintainer 2026-12-20).
 *
 * Only sets a flag: nothing of the OBC part is created here.
 */
class ShiftDemand(private val scope: CoroutineScope, private val graceMs: Long = GRACE_MS) {
    private val lock = Any()
    private val users = mutableSetOf<String>()
    private var appConnected = false
    private var appIgnored = false    // after a ride ended, until the next acquire(RIDE_KEY) or until direct mode stops
    private var pendingStop: Job? = null

    private val _demand = MutableStateFlow(false)
    val demand: StateFlow<Boolean> = _demand.asStateFlow()

    fun acquire(key: String) = update {
        users += key
        if (key == RIDE_KEY) appIgnored = false
    }

    /** A Karoo ride ended (saved or discarded): a connected app alone no longer keeps it running. */
    fun rideEnded() = update {
        users -= RIDE_KEY
        appIgnored = true
    }

    fun release(key: String) = update { users -= key }

    /** Target state is "app": keeps direct mode running without any user. */
    fun setAppConnected(connected: Boolean) = update { appConnected = connected }

    /** Service destroyed: forget all users and stop at once. */
    fun clear() {
        synchronized(lock) {
            users.clear()
            appConnected = false
            appIgnored = false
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
                        if (!held()) {
                            _demand.value = false
                            // Stopped: the app is disconnected, a later connection counts again.
                            appIgnored = false
                        }
                    }
                }
            }
        }
    }

    private fun held() = users.isNotEmpty() || (appConnected && !appIgnored)

    companion object {
        const val GRACE_MS = 10_000L

        /** The user key of a recording or paused ride (ShiftRuntime.RIDE). */
        const val RIDE_KEY = "ride"

        /** Direct mode runs while the switch is on and it is needed. */
        fun run(switchOn: Boolean, needed: Boolean): Boolean = switchOn && needed
    }
}
