// Written from the OpenBikeControl specification (MIT) and Homewind captures; contains no third-party implementation code.
package io.homewind.karoo.shift

import android.content.Context
import android.os.SystemClock
import io.homewind.karoo.Prefs
import io.homewind.karoo.net.WifiWatcher
import io.homewind.ridecontrol.android.NsdAnnouncer
import io.homewind.ridecontrol.core.AnnouncerListener
import io.homewind.ridecontrol.core.Command
import io.homewind.ridecontrol.core.NavDir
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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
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
     * Where ride control goes (maintainer 2026-12-21). DIRECT: Homewind Karoo mode, the Karoo's own
     * OBC / Zwift server (Prefs.rideApp). HOMEWIND: Companion mode, always through Homewind
     * ([CompanionLink]); the Karoo never runs its own server there (never two controllers).
     */
    enum class Route { DIRECT, HOMEWIND }

    /** Null = Companion mode without a saved Homewind address (nothing runs). */
    private val _route = MutableStateFlow<Route?>(null)
    val route: StateFlow<Route?> = _route.asStateFlow()

    private val link = CompanionLink(
        wifiUp = WifiWatcher.up,
        scope = scope,
        clock = { SystemClock.elapsedRealtime() },
        log = { ShiftLog.d(it) },
    )

    /** Homewind has not answered for a while (Companion route; settings status). */
    val homewindSilent: Boolean get() = link.silent

    /** The target the switch has selected (null = stopped); the state follows it. */
    private val selected = MutableStateFlow<RideTarget?>(null)

    /** The Karoo's own OBC / Zwift server is selected (Homewind Karoo mode); the brake runs only then. */
    val direct: Flow<Boolean> = selected.map { it != null && it !is CompanionTarget }.distinctUntilChanged()

    /** Ride control is needed right now, without the grace time after a ride ([ShiftDemand.needed]). */
    val needed: StateFlow<Boolean> get() = demand.needed

    private val clock = { SystemClock.elapsedRealtime() }

    private val STEER_TX = Regex("TX client \\d+: 01 (1[89] 0[01]|1A [0-6][0-9A-F])", RegexOption.IGNORE_CASE)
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
            _route.value = routeOf(Prefs.lightMode(ctx).value, Prefs.hostState(ctx).value)
        }
        ShiftLog.init(ctx)
        WifiWatcher.start(ctx)
        // Field state: here, not in createParts, so it is right before any target ran.
        scope.launch {
            @OptIn(ExperimentalCoroutinesApi::class)
            val state = selected.flatMapLatest { t ->
                t?.state ?: flowOf(RideState.OFF)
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
            // For the settings and the field only; what runs is decided below from the same values.
            combine(Prefs.lightMode(ctx), Prefs.hostState(ctx)) { light, host -> routeOf(light, host) }.collect { next ->
                if (next != _route.value) ShiftLog.d("route ${next?.name ?: "no Homewind set up"}")
                _route.value = next
            }
        }
        scope.launch {
            // What to serve while ride control runs, null = stopped. A change of the ride app or the
            // route while running stops the old target (its keys released) and starts the new one.
            // One collector for the target and the link, so their order is fixed (see [applySelection]).
            combine(
                Prefs.virtualShifting(ctx), demand.demand, Prefs.rideApp(ctx), Prefs.lightMode(ctx), Prefs.hostState(ctx),
            ) { on, needed, app, light, host -> selection(ShiftDemand.run(on, needed), app, light, host) }
                .distinctUntilChanged()
                .collect { applySelection(ctx, it) }
        }
    }

    /**
     * The Karoo's own OBC / Zwift server only in Homewind Karoo mode (maintainer 2026-12-21).
     * Companion mode always goes through Homewind; with a Homewind without Virtual Ride Control
     * (or with it off) nothing runs and the settings say why.
     */
    internal fun routeOf(light: Boolean, host: String?): Route? = when {
        light -> Route.DIRECT
        host != null -> Route.HOMEWIND
        else -> null
    }

    /** What runs: the Karoo's own server for [app], or the link to Homewind at [host]. */
    internal sealed class Selection {
        data class Direct(val app: Prefs.RideApp) : Selection()
        data class ViaHomewind(val host: String) : Selection()
    }

    /** Null = nothing runs. Through Homewind the Karoo's ride app does not matter (Homewind's protocol counts). */
    internal fun selection(run: Boolean, app: Prefs.RideApp, light: Boolean, host: String?): Selection? = when {
        !run -> null
        light -> Selection.Direct(app)
        host != null -> Selection.ViaHomewind(host)
        else -> null
    }

    /** Homewind the link talks to (selection collector only). */
    private var linkHost: String? = null

    /**
     * The target always lets go before the link stops: the other way round the target would see
     * "connection gone" and report "Shifting lost" for a switch the rider made. Another Homewind
     * (or the same one at a new address) gets a new session, never the old token.
     */
    private suspend fun applySelection(ctx: Context, sel: Selection?) {
        val host = (sel as? Selection.ViaHomewind)?.host
        if (linkHost != null && host != null && host != linkHost) {
            stopTarget()
            // The target's state must have left "connected" before it starts again.
            synchronized(lock) { parts }?.let { p -> withTimeoutOrNull(500) { p.companion.state.first { it.kind == RideState.Kind.OFF } } }
        }
        if (host != linkHost && host != null) {
            link.stop()
            link.start(host)
            linkHost = host
        }
        when (sel) {
            null -> stopTarget()
            is Selection.Direct -> startTarget(ctx, Route.DIRECT, sel.app)
            is Selection.ViaHomewind -> startTarget(ctx, Route.HOMEWIND, Prefs.RideApp.OBC)
        }
        if (host == null && linkHost != null) {
            link.stop()
            linkHost = null
        }
    }

    /** Why ride control is off although the main switch is on, for the field and the alert; null = no reason to name. */
    private fun offHint(indoor: Boolean, recording: Boolean, route: Route?, probe: CompanionLink.Probe): String? = when {
        route == null -> "Use Homewind Karoo" // no device: the mode in which the Karoo shifts itself
        !indoor && !recording -> "Starts with the ride"
        route == Route.HOMEWIND && probe is CompanionLink.Probe.NoFeature -> "Update Homewind"
        route == Route.HOMEWIND && probe is CompanionLink.Probe.Feature && probe.info.rc == CompanionProtocol.Rc.OFF -> "Off on Homewind"
        route == Route.HOMEWIND && probe is CompanionLink.Probe.Feature && !probe.info.karooInput -> "Homewind uses Touch"
        else -> null
    }

    /** [offHint] as a flow for the field; null also while the main switch is off. */
    fun offHints(context: Context): Flow<String?> {
        val hint = combine(Prefs.controlWithoutRecording(context), recording, _route, link.probe) { i, r, rt, p -> offHint(i, r, rt, p) }
        return combine(Prefs.virtualShifting(context), hint) { on, h -> if (on) h else null }.distinctUntilChanged()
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

    /**
     * Turn field: take the next junction left or right. Zwift: the arrow buttons of a Zwift Ride.
     * OpenBikeControl has no such command (MyWhoosh 5.7.0 takes no junction with any button), so there
     * and through Homewind it is the same as the steer key.
     */
    fun junction(dir: SteerDir) {
        val zwift = !viaHomewind && appContext?.let { Prefs.rideApp(it).value } == Prefs.RideApp.ZWIFT
        if (!zwift) {
            SteerRuntime.tapSteer(dir)
            return
        }
        scope.launch {
            val switch = synchronized(lock) { parts?.switch }
            val r = switch?.nav(if (dir == SteerDir.LEFT) NavDir.LEFT else NavDir.RIGHT) ?: RideResult.OFF
            ShiftLog.d("turn $dir: $r")
            notifySteer(r)
        }
    }

    /**
     * Held brake, 0..100 % (0 = released), until the next call. Only for the Karoo's own server: in
     * Companion mode the brake goes nowhere (Homewind 3.1.0 has none).
     */
    suspend fun brake(percent: Int): RideResult {
        val switch = synchronized(lock) { parts?.switch } ?: return RideResult.OFF
        return switch.setBrake(percent)
    }

    /** A connected app takes no brake (its button list has none, e.g. MyWhoosh 5.7.0). */
    val appWithoutBrake: Boolean
        get() = _state.value.kind == RideState.Kind.APP && !viaHomewind &&
            synchronized(lock) { parts?.switch }?.supports(Command.BRAKE) == false

    /** Ride control goes through Homewind now (Companion channel selected). */
    val viaHomewind: Boolean
        get() = synchronized(lock) { parts?.companion }?.let { selected.value === it } == true

    /** Homewind's Virtual Ride Control state (Companion mode), null = not known / not used. */
    fun companionInfo(): CompanionProtocol.Info? = link.info()

    /** Companion: Homewind answered without Virtual Ride Control (firmware too old). */
    val homewindWithoutFeature: Boolean get() = link.probe.value == CompanionLink.Probe.NoFeature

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
                if (!switchOn) "Virtual Ride Control off" to "Turn it on in the Homewind app"
                else {
                    val hint = appContext?.let { offHint(Prefs.controlWithoutRecording(it).value, recording.value, _route.value, link.probe.value) }
                    if (hint != null) "Shifting is off" to hint else "No app connected" to "Shift dropped"
                }
            ShiftAlert.FAILED -> "Shift failed" to "Reconnect in your app"
            ShiftAlert.LOST -> "Shifting lost" to "Reconnect in your app"
            ShiftAlert.NO_WIFI -> "Wi-Fi off" to "Turn Wi-Fi on for Virtual Shifting"
        }
        ShiftLog.d("alert $alert: $title / $detail")
        alertSink?.invoke(title, detail)
    }
}
