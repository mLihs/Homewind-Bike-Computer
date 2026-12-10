// Written from the OpenBikeControl specification (MIT) and Homewind captures; contains no third-party implementation code.
package io.homewind.karoo.shift

import android.content.Context
import android.os.SystemClock
import io.homewind.karoo.Prefs
import io.homewind.karoo.net.WifiWatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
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

    private val _state = MutableStateFlow(ShiftState.OFF)

    private val _connects = MutableStateFlow(0L)

    /** Connections accepted so far (steering re-sends a held key when it rises). */
    val connects: StateFlow<Long> = _connects.asStateFlow()

    /** What the "Virtual Shifting" field shows. */
    val state: StateFlow<ShiftState> = _state.asStateFlow()

    private var parts: Parts? = null

    private class Parts(val server: ObcServer, val target: ShiftTarget, val controller: ShiftController)

    private val clock = { SystemClock.elapsedRealtime() }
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
            alerts.onResult(ShiftResult.OFF)
            return
        }
        controller.enqueue(dir)
    }

    /**
     * Writes [frame] to every connected app (steering keys); false when direct mode does not run
     * or no app got it. Call from [scope] so frames keep their order.
     */
    suspend fun sendFrame(frame: ByteArray): Boolean {
        val server = synchronized(lock) { parts?.server } ?: return false
        return server.send(frame).isNotEmpty()
    }

    /**
     * Field key for an OBC button ([ObcKeysField]): press, release after
     * [DirectObcTarget.RELEASE_DELAY_MS]. Returns at once; without an app the shift alert shows.
     */
    fun tapButton(id: Int, holdMs: Long = DirectObcTarget.RELEASE_DELAY_MS) {
        scope.launch {
            if (synchronized(lock) { parts } == null) {
                alerts.onResult(ShiftResult.OFF)
                return@launch
            }
            if (_state.value.kind != ShiftState.Kind.APP) {
                alerts.onResult(ShiftResult.NO_APP)
                return@launch
            }
            val ok = sendFrame(ObcFrames.button(id, pressed = true))
            delay(holdMs)
            sendFrame(ObcFrames.button(id, pressed = false))
            ShiftLog.d("button %02X: %s".format(id, if (ok) "sent" else "failed"))
            if (!ok) alerts.onResult(ShiftResult.FAILED)
        }
    }

    /** Port the server listens on, 0 when it does not run (settings screen). */
    fun port(): Int = synchronized(lock) { parts?.server?.status?.value?.port } ?: 0

    /** Service destroyed: stop at once, forget all users. */
    fun shutdown() {
        demand.clear()
        val target = synchronized(lock) { parts?.target } ?: return
        // Let go of a held steer key while the app is still connected (short wait, main thread).
        runBlocking { withTimeoutOrNull(RELEASE_WAIT_MS) { SteerRuntime.releaseNow() } }
        target.stop()
    }

    private const val RELEASE_WAIT_MS = 300L

    private fun startTarget(ctx: Context) {
        val p = synchronized(lock) { parts ?: createParts(ctx).also { parts = it } }
        p.target.start()
    }

    private suspend fun stopTarget() {
        val target = synchronized(lock) { parts }?.target ?: return
        SteerRuntime.releaseNow() // before the sockets close
        target.stop()
    }

    /** Created on first use only, so nothing of the OBC part exists while the switch stays off. */
    private fun createParts(ctx: Context): Parts {
        val log: (String) -> Unit = ShiftLog::d
        val server = ObcServer(clock = clock, log = log)
        val announcer = NsdAnnouncer(ctx, Prefs.obcDeviceId(ctx), log)
        val target = DirectObcTarget(server, announcer, WifiWatcher.up, scope, log = log)
        val controller = ShiftController(target, alerts, clock, log)
        scope.launch { controller.run() }
        scope.launch {
            // Server restarts count from 0 again; this flow only ever rises.
            var last = 0L
            server.status.collect {
                if (it.connects < last) last = 0
                if (it.connects > last) {
                    _connects.value += it.connects - last
                    last = it.connects
                }
            }
        }
        scope.launch {
            combine(target.state, recording) { s, r -> s to r }.collect { (s, r) ->
                if (s != _state.value) ShiftLog.d("state ${s.kind} ${s.app.orEmpty()}")
                _state.value = s
                demand.setAppConnected(s.kind == ShiftState.Kind.APP) // a connected app keeps the server up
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
