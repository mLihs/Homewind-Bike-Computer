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
            if (wanted) ask(true)
        }
    }

    private fun want(on: Boolean) = synchronized(lock) {
        if (wanted != on) {
            wanted = on
            ask(on)
        }
    }

    /** The Karoo service may be gone without a word yet; asked again when it is back ([setLease]). */
    private fun ask(on: Boolean) {
        try {
            lease?.invoke(on)
        } catch (e: Exception) {
            ShiftLog.e("brake sensor: Bluetooth request failed", e)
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
            // The server runs a few seconds longer than the ride; the brake ends with it at once.
            combine(l.percent, ShiftRuntime.needed) { p, needed -> if (needed) p else 0 }
                .distinctUntilChanged()
                .collect { ShiftRuntime.brake(it) }
        }
        ShiftRuntime.scope.launch {
            combine(Prefs.brake(ctx), ShiftRuntime.direct) { on, direct -> on && direct }
                .distinctUntilChanged()
                .collect { want(it) }
        }
        ShiftRuntime.scope.launch {
            combine(Prefs.brake(ctx), ShiftRuntime.direct, searches) { on, direct, n -> if (on && direct) n else null }
                .distinctUntilChanged()
                .collectLatest { n ->
                    if (n == null) return@collectLatest
                    val scan = scanFirst
                    scanFirst = false
                    l.run(scan)
                }
        }
    }

    @Volatile private var scanFirst = false

    /** Settings: search now (also after the permission was given); the known sensor stays saved until another one is connected. */
    fun searchAgain() {
        synchronized(lock) {
            scanFirst = true
            searches.value++
        }
    }
}
