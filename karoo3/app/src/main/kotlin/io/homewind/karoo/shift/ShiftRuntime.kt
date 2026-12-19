// Written from the OpenBikeControl specification (MIT) and Homewind captures; contains no third-party implementation code.
package io.homewind.karoo.shift

import android.content.Context
import android.os.SystemClock
import io.homewind.karoo.Prefs
import io.homewind.karoo.net.WifiWatcher
import io.homewind.ridecontrol.android.NsdAnnouncer
import io.homewind.ridecontrol.core.AnnouncerListener
import io.homewind.ridecontrol.core.RideResult
import io.homewind.ridecontrol.core.RideState
import io.homewind.ridecontrol.core.ShiftDir
import io.homewind.ridecontrol.core.SteerDir
import io.homewind.ridecontrol.obc.ObcAnnouncement
import io.homewind.ridecontrol.obc.ObcServer
import io.homewind.ridecontrol.obc.ObcTarget
import io.homewind.ridecontrol.obc.SteerPulse
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.util.concurrent.Executors

/**
 * Virtual Shifting (direct mode) for the process: owns the shift target and the controller.
 *
 * Isolated from the fan/sensor features: own single-thread dispatcher, own [SupervisorJob]
 * and exception handler; nothing of the OBC part is created while the switch is off, and no
 * Homewind host or connection is needed.
 *
 * Lifetime (maintainer decisions 2026-12-08): the target runs while the switch is on AND it is
 * needed: a ride recording or paused, any Homewind field on screen, the settings screen open, or
 * an app connected. The target itself keeps the server down while Wi-Fi is off. When the last
 * of them goes, it stops after [ShiftDemand.GRACE_MS] (page swipes stop and restart field views).
 */
object ShiftRuntime {
    private val dispatcher = Executors.newSingleThreadExecutor { r -> Thread(r, "homewind-shift").apply { isDaemon = true } }
        .asCoroutineDispatcher()

    val scope = CoroutineScope(
        SupervisorJob() + dispatcher + CoroutineExceptionHandler { _, e -> ShiftLog.e("shift coroutine failed", e) },
    )

    /** Users that keep direct mode running while the switch is on. */
    const val RIDE = "ride"
    const val SETTINGS = "settings"

    private val lock = Any()
    @Volatile private var appContext: Context? = null
    private val demand = ShiftDemand(scope)
    private val recording = MutableStateFlow(false)

    private val _state = MutableStateFlow(RideState.OFF)

    /** What the "Virtual Shifting" field shows. */
    val state: StateFlow<RideState> = _state.asStateFlow()

    private var parts: Parts? = null

    private class Parts(val server: ObcServer, val target: ObcTarget, val controller: ShiftController)

    private val clock = { SystemClock.elapsedRealtime() }

    private val STEER_TX = Regex("TX client \\d+: 01 1[89] 0[01]")
    private val alerts = ShiftAlerts(clock, ::showAlert)

    /** Set by the extension service; shows an in-ride alert with the shift alert id. */
    @Volatile var alertSink: ((title: String, detail: String?) -> Unit)? = null

    /** Idempotent. Watches the switch; starts nothing while it is off. */
    fun attach(context: Context) {
        val ctx = context.applicationContext
        synchronized(lock) {
            if (appContext != null) return
            appContext = ctx
        }
        ShiftLog.init(ctx)
        WifiWatcher.start(ctx)
        scope.launch {
            combine(Prefs.virtualShifting(ctx), demand.demand) { on, needed -> ShiftDemand.run(on, needed) }
                .distinctUntilChanged()
                .collect { run -> if (run) startTarget(ctx) else stopTarget() }
        }
    }

    /** [key] needs direct mode (a field view id, [RIDE], [SETTINGS]); only sets demand, creates nothing. */
    fun acquire(key: String) = demand.acquire(key)

    /** [key] no longer needs direct mode; it stops after [ShiftDemand.GRACE_MS] if nothing else needs it. */
    fun release(key: String) = demand.release(key)

    /** Ride state from the extension: recording or paused keeps direct mode running. */
    fun setRecording(active: Boolean) {
        recording.value = active
        if (active) acquire(RIDE) else release(RIDE)
    }

    /** One path for bonus actions and field keys; returns at once (binder thread). */
    fun enqueue(dir: ShiftDir) {
        val controller = synchronized(lock) { parts?.controller }
        if (controller == null) {
            // Switch never on (or never needed) in this process: nothing to shift with.
            ShiftLog.d("shift $dir while direct mode is not running")
            alerts.onResult(RideResult.OFF)
            return
        }
        controller.enqueue(dir)
    }

    /** Result of a steer key from the field: NO_APP and OFF show the same alert as a shift. */
    fun notifySteer(result: RideResult) {
        if (result == RideResult.NO_APP || result == RideResult.OFF) alerts.onResult(result)
    }

    /**
     * The bar's steering: LEFT / RIGHT until NONE, with [strength] 0..1; below 1.0 the target
     * pulses the OBC key, at 1.0 it holds it. A pressed key also goes to an app that connects
     * while another stays connected, and is released on stop. OFF when direct mode does not run.
     */
    suspend fun steer(dir: SteerDir, strength: Double = 1.0): RideResult {
        val target = synchronized(lock) { parts?.target } ?: return RideResult.OFF
        return target.steer(dir, strength)
    }

    /**
     * One press of the steer key for [holdMs] (field key). FAILED during another turn or while
     * the bar holds a key. OFF when direct mode does not run.
     */
    suspend fun turn(dir: SteerDir, holdMs: Long): RideResult {
        val target = synchronized(lock) { parts?.target } ?: return RideResult.OFF
        return target.turn(dir, holdMs)
    }

    /** Port the server listens on, 0 when it does not run (settings screen). */
    fun port(): Int = synchronized(lock) { parts?.server?.status?.value?.port } ?: 0

    /** Service destroyed: stop at once, forget all users. */
    fun shutdown() {
        demand.clear()
        val target = synchronized(lock) { parts?.target } ?: return
        // Releases a held steer key first; waits up to 1 s for the server thread (main thread).
        target.stop()
    }

    private suspend fun startTarget(ctx: Context) {
        val p = synchronized(lock) { parts ?: createParts(ctx).also { parts = it } }
        p.target.start()
    }

    private fun stopTarget() {
        val target = synchronized(lock) { parts }?.target ?: return
        target.stop() // releases a held steer key before the sockets close
    }

    /** Created on first use only, so nothing of the OBC part exists while the switch stays off. */
    private fun createParts(ctx: Context): Parts {
        // Steer frames go out up to 5 times a second while the bar pulses: not one log line each
        // (SteerRuntime logs the direction changes and field keys instead).
        val log: (String) -> Unit = { if (!STEER_TX.matches(it)) ShiftLog.d(it) }
        val server = ObcServer(clock = clock, log = log)
        // The library's announcer logs to logcat only; its state goes to the shift log here.
        val announcer = NsdAnnouncer(ctx).apply {
            setListener(AnnouncerListener { state, detail -> log("mDNS $state${detail?.let { " \"$it\"" }.orEmpty()}") })
        }
        val deviceId = Prefs.obcDeviceId(ctx)
        val target = ObcTarget(
            server, announcer, { port -> ObcAnnouncement.build(port, deviceId) }, WifiWatcher.up, scope,
            log = log,
            pulse = SteerPulse(periodMs = SteerTuning.PULSE_PERIOD_MS, minDuty = SteerTuning.PULSE_MIN_DUTY),
        )
        val controller = ShiftController(target::shift, alerts, clock, log)
        scope.launch { controller.run() }
        scope.launch {
            combine(target.state, recording) { s, r -> s to r }.collect { (s, r) ->
                if (s != _state.value) ShiftLog.d("state ${s.kind} ${s.app.orEmpty()}")
                _state.value = s
                demand.setAppConnected(s.kind == RideState.Kind.APP) // a connected app keeps the server up
                alerts.onState(s, r)
            }
        }
        return Parts(server, target, controller)
    }

    private fun showAlert(alert: ShiftAlert) {
        val switchOn = appContext?.let { Prefs.virtualShifting(it).value } == true
        val (title, detail) = when (alert) {
            ShiftAlert.NO_APP -> "No app connected" to "Shift dropped"
            ShiftAlert.OFF ->
                if (switchOn) "No app connected" to "Shift dropped"
                else "Virtual Shifting off" to "Turn it on in the Homewind app"
            ShiftAlert.FAILED -> "Shift failed" to "Reconnect in your app"
            ShiftAlert.LOST -> "Shifting lost" to "Reconnect in your app"
            ShiftAlert.NO_WIFI -> "Wi-Fi off" to "Turn Wi-Fi on for Virtual Shifting"
        }
        ShiftLog.d("alert $alert: $title / $detail")
        alertSink?.invoke(title, detail)
    }
}
