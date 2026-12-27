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
 * Whether direct mode is needed (the switch is combined with it elsewhere, see [run]).
 * With [indoor] it is needed while a user holds it (a ride recording or paused, a visible
 * Homewind field, the settings screen) or an app is connected. When the last of them goes,
 * [demand] turns false after [graceMs] (page swipes stop and restart field views; a reconnecting app).
 *
 * Without [indoor] ("Control without recording", default off in the settings) only a recording
 * or paused ride ([RIDE_KEY]) and the open settings (keys starting with [SETTINGS_KEY]: start screen, mode pages, Connect; for pairing) count: fields
 * and a connected app then neither start nor keep direct mode, so it does not run outside a ride.
 *
 * Only sets a flag: nothing of the OBC part is created here.
 */
class ShiftDemand(
    private val scope: CoroutineScope,
    private val graceMs: Long = GRACE_MS,
    initialIndoor: Boolean = true,
) {
    private val lock = Any()
    private val users = mutableSetOf<String>()
    private var appConnected = false
    private var indoor = initialIndoor
    private var pendingStop: Job? = null

    private val _demand = MutableStateFlow(false)
    val demand: StateFlow<Boolean> = _demand.asStateFlow()

    private val _needed = MutableStateFlow(false)

    /** As [demand] but without the grace time: false at once when the last user goes (the brake must not outlive the ride). */
    val needed: StateFlow<Boolean> = _needed.asStateFlow()

    fun acquire(key: String) = update { users += key }

    /** "Control without recording": fields and a connected app also keep direct mode running. */
    fun setIndoor(on: Boolean) = update { indoor = on }

    fun release(key: String) = update { users -= key }

    /** Target state is "app": with [indoor], keeps direct mode running without any user. */
    fun setAppConnected(connected: Boolean) = update { appConnected = connected }

    /** Service destroyed: forget all users and stop at once. */
    fun clear() {
        synchronized(lock) {
            users.clear()
            appConnected = false
            pendingStop?.cancel()
            pendingStop = null
            _demand.value = false
            _needed.value = false
        }
    }

    private fun update(change: () -> Unit) {
        synchronized(lock) {
            change()
            _needed.value = held()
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

    private fun held() =
        if (indoor) users.isNotEmpty() || appConnected else users.any { it == RIDE_KEY || it.startsWith(SETTINGS_KEY) }

    companion object {
        const val GRACE_MS = 10_000L

        /** User keys: a recording or paused ride, the open Homewind settings (prefix: every settings screen adds its own ending). */
        const val RIDE_KEY = "ride"
        const val SETTINGS_KEY = "settings"

        /** Direct mode runs while the switch is on and it is needed. */
        fun run(switchOn: Boolean, needed: Boolean): Boolean = switchOn && needed
    }
}
