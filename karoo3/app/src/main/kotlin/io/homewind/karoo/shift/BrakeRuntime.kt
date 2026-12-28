// Written from the OpenBikeControl specification (MIT) and Homewind captures; contains no third-party implementation code.
package io.homewind.karoo.shift

import android.content.Context
import io.homewind.karoo.Prefs
import io.homewind.ridecontrol.core.RideResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Brake sensor (beta): Bluetooth LE ([BrakeLink]) → brake in the connected ride app
 * ([ShiftRuntime.brake]). Connected only while its switch is on and either the Karoo's own OBC / Zwift
 * server runs (Virtual Ride Control on, Homewind Karoo mode, ride or settings open) or the Karoo
 * wants the sensor it has in its sensor list ([BrakeDevice]). The brake goes out only in the first
 * case. With the switch off there is no connection; a search only while the Karoo's list searches.
 */
object BrakeRuntime {
    private val lock = Any()
    @Volatile private var link: BrakeLink? = null
    private val searches = MutableStateFlow(0)
    private val idle = MutableStateFlow(BrakeLink.Status.OFF)
    private val none = MutableStateFlow(0)

    val status: StateFlow<BrakeLink.Status> get() = link?.status ?: idle
    /** Address of the sensor connected now, null = none. */
    val connectedTo: String? get() = link?.connectedTo
    val percent: StateFlow<Int> get() = link?.percent ?: none
    /** The connected sensor can be calibrated from here (sensor software 1.1.0 and later). */
    val canCalibrate: Boolean get() = link?.canCalibrate == true
    val calibration: BrakeCalibration? get() = link?.calibration?.value

    fun calibrate() {
        link?.calibrate()
    }

    /** Who needs Bluetooth (the link, a search in the Karoo's sensor list); guarded by lock. */
    private val holders = mutableSetOf<String>()
    private var lease: ((Boolean) -> Unit)? = null

    /** The Karoo's sensor list wants the sensor connected: running requests, key to address. */
    private val karoo = MutableStateFlow<Map<String, String>>(emptyMap())
    @Volatile private var directNow = false

    /** Set by the extension service once the Karoo system is connected: asks it to turn Bluetooth on for us. */
    fun setLease(sink: ((Boolean) -> Unit)?) {
        synchronized(lock) {
            lease = sink
            if (holders.isNotEmpty()) ask(true)
        }
    }

    /** [key] needs Bluetooth, or no longer. The Karoo is asked for the first and told after the last. */
    fun hold(key: String, on: Boolean) = synchronized(lock) {
        val before = holders.isNotEmpty()
        if (on) holders += key else holders -= key
        val after = holders.isNotEmpty()
        if (before != after) ask(after)
    }

    /**
     * The Karoo connects the sensor at [address]. This also turns the switch on if the rider never
     * touched it; otherwise the switch in the Homewind settings decides. Another address than the saved one
     * replaces it, unless the Karoo asks for the saved one too. A sensor connected now stays until its
     * connection ends.
     */
    fun demand(context: Context, key: String, address: String) {
        val saved = Prefs.brakeSensor(context)
        if (!Prefs.brakeChosen(context)) Prefs.setBrake(context, true)
        if (saved != address && saved !in karoo.value.values) Prefs.setBrakeSensor(context, address)
        // Searching or in a long pause: try at once, the rider may just have turned the sensor on.
        if (status.value != BrakeLink.Status.CONNECTED && status.value != BrakeLink.Status.CONNECTING) searches.update { it + 1 }
        karoo.update { it + (key to address) }
    }

    fun release(key: String) = karoo.update { it - key }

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
            BrakeLink(ctx, urgent = { directNow }, only = { karoo.value.values.toSet() }) { ShiftLog.d(it) }.also { link = it }
        }
        var refused: RideResult? = null
        // Own collector: a value is never held up by the connection. Conflated: only the latest counts.
        ShiftRuntime.scope.launch {
            // The server runs a few seconds longer than the ride; the brake ends with it at once.
            combine(l.percent, ShiftRuntime.needed, ShiftRuntime.direct) { p, needed, direct -> if (needed && direct) p else 0 }
                .distinctUntilChanged()
                .collect { p ->
                    val r = ShiftRuntime.brake(p)
                    // Once per press: why the app does not get it (no app connected, app without a brake).
                    if (p == 0) refused = null else if (r != RideResult.SENT && r != refused) {
                        refused = r
                        ShiftLog.d("brake: not sent ($r)")
                    }
                }
        }
        ShiftRuntime.scope.launch { ShiftRuntime.direct.collect { directNow = it } }
        ShiftRuntime.scope.launch {
            combine(Prefs.brake(ctx), ShiftRuntime.direct, karoo) { on, direct, k -> on && (direct || k.isNotEmpty()) }
                .distinctUntilChanged()
                .collect { hold("link", it) }
        }
        ShiftRuntime.scope.launch {
            combine(Prefs.brake(ctx), ShiftRuntime.direct, karoo, searches) { on, direct, k, n -> if (on && (direct || k.isNotEmpty())) n else null }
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
            searches.update { it + 1 }
        }
    }

    /** Settings: ends the connection, forgets the sensor and searches as on the first use. */
    fun forget(context: Context) {
        Prefs.setBrakeSensor(context, null)
        ShiftLog.d("brake sensor: forgotten")
        searchAgain()
    }
}
