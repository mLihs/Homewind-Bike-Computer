// Written from the OpenBikeControl specification (MIT) and Homewind captures; contains no third-party implementation code.
package io.homewind.karoo.shift

import android.content.Context
import android.os.SystemClock
import io.homewind.karoo.Prefs
import io.homewind.karoo.net.WifiWatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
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
 * Lifetime: the target runs while the switch is on AND somebody needs it: a ride recording or
 * paused, a "Virtual Shifting" field on screen, or the settings screen open. The target itself
 * keeps the server down while Wi-Fi is off. The last user leaving stops it after [RELEASE_GRACE_MS]
 * (page swipes on the Karoo stop and restart field views).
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

    /** Keep running this long after the last user left (page swipes stop and restart field views). */
    private const val RELEASE_GRACE_MS = 10_000L

    private val lock = Any()
    @Volatile private var appContext: Context? = null
    private val users = mutableSetOf<String>()
    private var pendingStop: Job? = null
    private val demand = MutableStateFlow(false)
    private val recording = MutableStateFlow(false)

    private val _state = MutableStateFlow(ShiftState.OFF)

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
            combine(Prefs.virtualShifting(ctx), demand) { on, needed -> on && needed }
                .distinctUntilChanged()
                .collect { run -> if (run) startTarget(ctx) else stopTarget() }
        }
    }

    /** [key] needs direct mode (a field view id, [RIDE], [SETTINGS]). */
    fun acquire(key: String) {
        synchronized(lock) {
            users += key
            pendingStop?.cancel()
            pendingStop = null
            demand.value = true
        }
    }

    /** [key] no longer needs direct mode; it stops after [RELEASE_GRACE_MS] if nobody else does. */
    fun release(key: String) {
        synchronized(lock) {
            if (!users.remove(key) || users.isNotEmpty() || pendingStop != null) return
            pendingStop = scope.launch {
                delay(RELEASE_GRACE_MS)
                val self = currentCoroutineContext()[Job]
                synchronized(lock) {
                    if (pendingStop !== self) return@launch
                    pendingStop = null
                    if (users.isEmpty()) demand.value = false
                }
            }
        }
    }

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

    /** Port the server listens on, 0 when it does not run (settings screen). */
    fun port(): Int = synchronized(lock) { parts?.server?.status?.value?.port } ?: 0

    /** Service destroyed: stop at once, forget all users. */
    fun shutdown() {
        val target = synchronized(lock) {
            users.clear()
            pendingStop?.cancel()
            pendingStop = null
            demand.value = false
            parts?.target
        }
        target?.stop()
    }

    private fun startTarget(ctx: Context) {
        val p = synchronized(lock) { parts ?: createParts(ctx).also { parts = it } }
        p.target.start()
    }

    private fun stopTarget() {
        synchronized(lock) { parts }?.target?.stop()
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
            combine(target.state, recording) { s, r -> s to r }.collect { (s, r) ->
                if (s != _state.value) ShiftLog.d("state ${s.kind} ${s.app.orEmpty()}")
                _state.value = s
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
