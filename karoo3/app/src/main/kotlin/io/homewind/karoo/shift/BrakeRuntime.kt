// Written from the OpenBikeControl specification (MIT) and Homewind captures; contains no third-party implementation code.
package io.homewind.karoo.shift

import android.content.Context
import io.homewind.karoo.Prefs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Brake sensor (beta): Bluetooth LE ([BrakeLink]) → brake in the connected ride app
 * ([ShiftRuntime.brake]). Runs only while its switch is on and the Karoo's own OBC / Zwift server
 * runs (Virtual Ride Control on, Homewind Karoo mode, ride or settings open); otherwise there is no
 * Bluetooth connection, no search and no Bluetooth request to the Karoo.
 */
object BrakeRuntime {
    private val lock = Any()
    @Volatile private var link: BrakeLink? = null
    private val searches = MutableStateFlow(0)
    private val idle = MutableStateFlow(BrakeLink.Status.OFF)
    private val none = MutableStateFlow(0)

    val status: StateFlow<BrakeLink.Status> get() = link?.status ?: idle
    val percent: StateFlow<Int> get() = link?.percent ?: none

    /** Bluetooth is wanted (true) or no longer needed. */
    private var wanted = false
    private var lease: ((Boolean) -> Unit)? = null

    /** Set by the extension service once the Karoo system is connected: asks it to turn Bluetooth on for us. */
    fun setLease(sink: ((Boolean) -> Unit)?) {
        synchronized(lock) {
            lease = sink
            if (wanted) sink?.invoke(true)
        }
    }

    private fun want(on: Boolean) = synchronized(lock) {
        if (wanted != on) {
            wanted = on
            lease?.invoke(on)
        }
    }

    /** Idempotent. */
    fun attach(context: Context) {
        val ctx = context.applicationContext
        val l = synchronized(lock) {
            if (link != null) return
            BrakeLink(ctx) { ShiftLog.d(it) }.also { link = it }
        }
        // Own collector: a value is never held up by the connection. Conflated: only the latest counts.
        ShiftRuntime.scope.launch {
            l.percent.collect { ShiftRuntime.brake(it) }
        }
        ShiftRuntime.scope.launch {
            combine(Prefs.brake(ctx), ShiftRuntime.direct, searches) { on, direct, n -> if (on && direct) n else null }
                .distinctUntilChanged()
                .collectLatest { n ->
                    if (n == null) return@collectLatest
                    want(true)
                    try {
                        l.run()
                    } finally {
                        want(false)
                    }
                }
        }
    }

    /** Settings: forget the sensor used last and search for one (also after the permission was given). */
    fun searchAgain(context: Context, forget: Boolean) {
        if (forget) Prefs.setBrakeSensor(context, null)
        searches.value++
    }
}
