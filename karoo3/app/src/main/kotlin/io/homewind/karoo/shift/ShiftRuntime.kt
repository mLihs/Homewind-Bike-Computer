// Written from the OpenBikeControl specification (MIT) and Homewind captures; contains no third-party implementation code.
package io.homewind.karoo.shift

import android.content.Context
import android.os.SystemClock
import io.homewind.karoo.Prefs
import io.homewind.karoo.net.WifiWatcher
import io.homewind.ridecontrol.android.NsdAnnouncer
import io.homewind.ridecontrol.core.AnnouncerListener
import io.homewind.ridecontrol.core.RideControlSwitch
import io.homewind.ridecontrol.core.RideResult
import io.homewind.ridecontrol.core.RideState
import io.homewind.ridecontrol.core.RideTarget
import io.homewind.ridecontrol.core.ShiftDir
import io.homewind.ridecontrol.core.SteerDir
import io.homewind.ridecontrol.obc.ObcAnnouncement
import io.homewind.ridecontrol.obc.ObcServer
import io.homewind.ridecontrol.obc.ObcTarget
import io.homewind.ridecontrol.obc.SteerPulse
import io.homewind.ridecontrol.zwift.ZwiftTarget
import io.homewind.ridecontrol.zwift.controller.Config
import io.homewind.ridecontrol.zwift.controller.Controller
import io.homewind.ridecontrol.zwift.net.NetConfig
import io.homewind.ridecontrol.zwift.net.TcpNetTransport
import io.homewind.ridecontrol.zwift.net.instanceName
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch
import java.util.concurrent.Executors

/**
 * Virtual Shifting for the process: owns the ride control targets (OpenBikeControl and Zwift,
 * Prefs.rideApp, or through Homewind in Companion mode, [Route]; one selected at a time through a
 * [RideControlSwitch]) and the shift controller.
 *
 * Isolated from the fan/sensor features: own single-thread dispatcher, own [SupervisorJob]
 * and exception handler; nothing of the OBC part is created while the switch is off, and no
 * Homewind host or connection is needed.
 *
 * Lifetime (maintainer decisions 2026-12-08, 2026-12-20): the target runs while the switch is on
 * AND it is needed: a ride recording or paused, or the settings screen open (pairing). With
 * "Control without recording (indoor)" on, also any Homewind field on screen or an app connected. The target itself keeps the server down while Wi-Fi is off. When the last
 * of them goes, it stops after [ShiftDemand.GRACE_MS] (page swipes stop and restart field views).
 */
object ShiftRuntime {
    private val dispatcher = Executors.newSingleThreadExecutor { r -> Thread(r, "homewind-shift").apply { isDaemon = true } }
        .asCoroutineDispatcher()

    val scope = CoroutineScope(
        SupervisorJob() + dispatcher + CoroutineExceptionHandler { _, e -> ShiftLog.e("shift coroutine failed", e) },
    )

    /** Users that keep direct mode running while the switch is on. */
    const val RIDE = ShiftDemand.RIDE_KEY
    const val SETTINGS = ShiftDemand.SETTINGS_KEY

    private val lock = Any()
    @Volatile private var appContext: Context? = null
    // Indoor off until the Prefs value is read in attach: a field acquired first must not start it.
    private val demand = ShiftDemand(scope, initialIndoor = false)
    private val recording = MutableStateFlow(false)

    private val _state = MutableStateFlow(RideState.OFF)

    /** What the "Virtual Shifting" field shows. */
    val state: StateFlow<RideState> = _state.asStateFlow()

    private var parts: Parts? = null

    private class Parts(
        val obcServer: ObcServer,
        val obc: ObcTarget,
        val zwift: ZwiftTarget,
        val companion: CompanionTarget,
        val switch: RideControlSwitch,
        val controller: ShiftController,
    ) {
        fun target(app: Prefs.RideApp): RideTarget = if (app == Prefs.RideApp.ZWIFT) zwift else obc
    }

    /**
     * Where ride control goes. DIRECT: the Karoo's own OBC / Zwift server (Homewind Karoo mode, or
     * Companion mode with a Homewind without Virtual Ride Control or with it off). HOMEWIND:
     * Companion mode and Homewind runs Virtual Ride Control: the Karoo's own server stays off
     * (never two controllers in one network) and commands go to Homewind ([CompanionLink]).
     */
    enum class Route { DIRECT, HOMEWIND }

    /**
     * Null = Companion mode and Homewind's answer not in yet, or ride control not needed (nothing
     * runs meanwhile; decided afresh on every start, so an old answer never picks the route).
     */
    private val _route = MutableStateFlow<Route?>(Route.DIRECT)
    val route: StateFlow<Route?> = _route.asStateFlow()

    private val link = CompanionLink(
        host = { appContext?.let { Prefs.host(it) } },
        wifiUp = WifiWatcher.up,
        scope = scope,
        clock = { SystemClock.elapsedRealtime() },
        log = { ShiftLog.d(it) },
    )

    /** Companion mode and ride control needed: the link asks Homewind. */
    private val polling = MutableStateFlow(false)

    /** Homewind answered the last poll (Companion route; settings status). */
    val homewindReachable: Boolean get() = link.reachable

    /** The target the switch has selected (null = stopped); the state follows it. */
    private val selected = MutableStateFlow<RideTarget?>(null)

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
            demand.setIndoor(Prefs.controlWithoutRecording(ctx).value) // before any acquire counts
        }
        ShiftLog.init(ctx)
        WifiWatcher.start(ctx)
        // Field state: here, not in createParts, so "Wi-Fi off" shows before any target ran.
        scope.launch {
            @OptIn(ExperimentalCoroutinesApi::class)
            val state = selected.flatMapLatest { t ->
                // Waiting for Homewind's answer with the Karoo's Wi-Fi off: say so (turn it on).
                t?.state ?: combine(polling, _route, WifiWatcher.up) { p, r, w ->
                    if (p && r == null && !w) RideState.NO_WIFI else RideState.OFF
                }
            }
            combine(state, recording) { s, r -> s to r }.collect { (s, r) ->
                if (s != _state.value) ShiftLog.d("state ${s.kind} ${s.app.orEmpty()}")
                _state.value = s
                demand.setAppConnected(s.kind == RideState.Kind.APP) // with indoor on, a connected app keeps the server up
                alerts.onState(s, r)
            }
        }
        scope.launch {
            Prefs.controlWithoutRecording(ctx).collect { demand.setIndoor(it) }
        }
        scope.launch {
            // Companion mode: ask Homewind (state poll) whether it runs Virtual Ride Control,
            // only while ride control is needed.
            combine(Prefs.virtualShifting(ctx), demand.demand, Prefs.lightMode(ctx), Prefs.hostState(ctx)) { on, needed, light, host ->
                ShiftDemand.run(on, needed) && !light && host != null
            }
                .distinctUntilChanged()
                .collect { poll ->
                    polling.value = poll
                    if (poll) link.start() else link.stop()
                }
        }
        scope.launch {
            combine(link.probe, Prefs.lightMode(ctx), Prefs.hostState(ctx)) { probe, light, host -> Triple(probe, light, host) }.collect { (probe, light, host) ->
                val prev = _route.value
                // A short Homewind gap keeps Feature in the link (CompanionLink.HOLD_MS), so no second
                // controller starts during it; Unreachable means gone (or never there): serve directly.
                val next = if (light || host == null) Route.DIRECT else when (probe) {
                    is CompanionLink.Probe.Feature -> if (probe.info.homewindControls) Route.HOMEWIND else Route.DIRECT
                    CompanionLink.Probe.NoFeature, CompanionLink.Probe.Unreachable -> Route.DIRECT
                    CompanionLink.Probe.Unknown -> null
                }
                if (next != prev) {
                    ShiftLog.d("route ${next?.name ?: "waiting for Homewind"}")
                    _route.value = next
                }
            }
        }
        scope.launch {
            // What to serve while ride control runs, null = stopped. A change of the ride app or the
            // route while running stops the old target (its keys released) and starts the new one.
            // Through Homewind the Karoo's ride app choice does not matter (Homewind's protocol counts).
            combine(Prefs.virtualShifting(ctx), demand.demand, Prefs.rideApp(ctx), _route) { on, needed, app, route ->
                if (!ShiftDemand.run(on, needed) || route == null) null
                else if (route == Route.HOMEWIND) route to Prefs.RideApp.OBC
                else route to app
            }
                .distinctUntilChanged()
                .collect { sel -> if (sel != null) startTarget(ctx, sel.first, sel.second) else stopTarget() }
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
        val switch = synchronized(lock) { parts?.switch } ?: return RideResult.OFF
        return if (strength >= 1.0) switch.steer(dir) else switch.steer(dir, strength)
    }

    /**
     * One press of the steer key for [holdMs] (field key). FAILED during another turn or while
     * the bar holds a key. OFF when direct mode does not run.
     */
    suspend fun turn(dir: SteerDir, holdMs: Long): RideResult {
        val switch = synchronized(lock) { parts?.switch } ?: return RideResult.OFF
        return switch.turn(dir, holdMs)
    }

    /** Ride control goes through Homewind now (Companion channel selected). */
    val viaHomewind: Boolean
        get() = synchronized(lock) { parts?.companion }?.let { selected.value === it } == true

    /** Homewind's Virtual Ride Control state (Companion mode), null = not known / not used. */
    fun companionInfo(): CompanionProtocol.Info? = link.info()

    /** Bar angle from SteerRuntime (degrees, right positive; 0 when steering is off) for Homewind. */
    fun setAngle(angleDeg: Double) = link.setAngle(angleDeg)

    /** Port the OpenBikeControl server listens on, 0 when it does not run (settings screen). */
    fun port(): Int = synchronized(lock) { parts?.obcServer?.status?.value?.port } ?: 0

    /** The name Zwift shows for this Karoo ("Homewind Karoo A3F2"); stays the same per Karoo. */
    fun zwiftName(context: Context): String =
        zwiftNameCache ?: instanceName(Config(addr = Prefs.zwiftIdentity(context.applicationContext).addr), ZWIFT_NET)
            .also { zwiftNameCache = it }

    @Volatile private var zwiftNameCache: String? = null

    /** Zwift: the network announcement and port; [NetConfig.instance] plus the address suffix. */
    private val ZWIFT_NET = NetConfig(instance = "Homewind Karoo")

    /** Service destroyed: stop at once, forget all users. */
    fun shutdown() {
        demand.clear()
        val p = synchronized(lock) { parts } ?: return
        val target = p.switch.current ?: return
        // Releases a held steer key first; waits for the server thread (OBC up to 1 s, Zwift up
        // to 3 s; main thread). The collector's stop (demand cleared) resets the switch.
        target.stop()
        link.stop()
    }

    private suspend fun startTarget(ctx: Context, route: Route, app: Prefs.RideApp) {
        val p = synchronized(lock) { parts ?: createParts(ctx).also { parts = it } }
        val target = if (route == Route.HOMEWIND) p.companion else p.target(app)
        if (p.switch.current !== target) ShiftLog.d(if (route == Route.HOMEWIND) "ride control through Homewind" else "ride app $app")
        // The field follows the new target from now on (not the old one stopping).
        val before = selected.value
        selected.value = target
        try {
            // Starts the new target first; then releases and stops the old one (app change).
            p.switch.select(target, stopOld = true)
        } catch (e: Exception) {
            selected.value = before
            throw e
        }
    }

    private suspend fun stopTarget() {
        val p = synchronized(lock) { parts } ?: return
        // The switch would press a held steer again on the next start: forget it first.
        p.switch.releaseAll()
        p.switch.select(null, stopOld = true) // releases a held steer key before the sockets close
        selected.value = null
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
        val zwift = createZwift(ctx, log)
        val companion = CompanionTarget(link, WifiWatcher.up, scope)
        val switch = RideControlSwitch()
        val controller = ShiftController(switch::shift, alerts, clock, log)
        scope.launch { controller.run() }
        return Parts(server, target, zwift, companion, switch, controller)
    }

    /**
     * Zwift over the network (WFTNP): the Karoo announces itself as "Homewind Karoo XXXX" with a
     * controller and a trainer service; in Zwift pair it as trainer, then under Controls, then set
     * the trainer back to the real one. Own announcer instance (one per service).
     */
    private fun createZwift(ctx: Context, log: (String) -> Unit): ZwiftTarget {
        val id = Prefs.zwiftIdentity(ctx)
        val announcer = NsdAnnouncer(ctx).apply {
            setListener(AnnouncerListener { state, detail -> log("zwift mDNS $state${detail?.let { " \"$it\"" }.orEmpty()}") })
        }
        // Key frames (paddle updates up to 5 a second while the bar steers) and Zwift's requests
        // are not logged one by one; connect, disconnect, warnings and the state are.
        val zlog: (String) -> Unit = { if (!ZWIFT_QUIET.containsMatchIn(it)) log("zwift $it") }
        val transport = TcpNetTransport(Controller(Config(addr = id.addr)), ZWIFT_NET, id, announcer, log = zlog)
        val target = ZwiftTarget(transport, WifiWatcher.up, scope, log = zlog)
        // The trainer service is only Zwift's door opener for the controller. It sends the library
        // default 0 W / 0 rpm (maintainer 2026-12-20): a Karoo left as power source in Zwift then
        // shows nothing instead of a made-up ride. First test with zeros (ESP tests used 150 W).
        return target
    }

    private val ZWIFT_QUIET = Regex("NET (TX key|RX type|RX FTMS)")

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
