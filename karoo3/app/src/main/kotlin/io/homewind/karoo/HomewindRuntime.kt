package io.homewind.karoo

import android.content.Context
import io.homewind.karoo.core.DemoRide
import io.homewind.karoo.core.FrameParser
import io.homewind.karoo.core.History
import io.homewind.karoo.core.HomewindState
import io.homewind.karoo.core.Link
import io.homewind.karoo.core.LocalSource
import io.homewind.karoo.core.NetError
import io.homewind.karoo.core.Sample
import io.homewind.karoo.core.SensorType
import io.homewind.karoo.net.HomewindHttp
import io.homewind.karoo.light.LightRuntime
import io.homewind.karoo.net.WifiWatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import io.homewind.karoo.core.StateParser
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import kotlin.coroutines.resume

/**
 * One connection to Homewind per process, shared by the data fields and the bonus actions.
 *
 * State comes from `GET /api/v1/state` every [POLL_MS] (Homewind 2.2; takes no WebSocket
 * slot). Older firmware answers 404 there; then the state comes from the WebSocket `/ws`,
 * which takes one of Homewind's two browser slots. Either way the connection runs only
 * while somebody needs it: a Homewind field on screen, a ride being recorded, or a bonus
 * action for a few seconds. Actions go through HTTP ([HomewindActions]).
 */
object HomewindRuntime {
    /** [error]: why the last connection attempt ended (shown under "Offline"). */
    /** How the state is read. */
    enum class Api { UNKNOWN, STATE, WEBSOCKET }

    data class FieldState(
        val link: Link,
        val hw: HomewindState,
        val error: String? = null,
        val api: Api = Api.UNKNOWN,
        /**
         * True once HR range and fan control arrived on the current connection, so actions
         * never plan from values of an earlier connection.
         */
        val fresh: Boolean = false,
        /** Bumped on every graph sample, so graph fields redraw. */
        val historyVersion: Int = 0,
        /** Graph data for the field preview (demo); null = use [history]. */
        val demoSamples: List<Sample>? = null,
        /** Homewind Light runs: the Karoo controls the fans, there is no Homewind device (apps, sensors, trainer). */
        val light: Boolean = false,
        /** Homewind Light's on/off switch of fan control (field "Fans on/off"). */
        val fansOn: Boolean = true,
    )

    /** Fan speed and heart rate over the last 10 minutes, for the graph fields. */
    val history = History()

    /** Keep the connection this long after the last user left (page swipes, repeated button presses). */
    private const val RELEASE_GRACE_MS = 10_000L

    /** State poll interval (2–3 s is fine for Homewind). */
    private const val POLL_MS = 2_500L

    /** Poll failures in a row tolerated before the field shows "Offline". */
    private const val POLL_MISSES = 2

    /** Read the state again at once (after an action). */
    private val pollNow = Channel<Unit>(Channel.CONFLATED)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _field = MutableStateFlow(FieldState(Link.IDLE, HomewindState()))
    val field: StateFlow<FieldState> = _field.asStateFlow()

    /** Set by the extension service; shows a short in-ride alert. */
    @Volatile var alertSink: ((title: String, detail: String?) -> Unit)? = null

    private val lock = Any()
    private val users = mutableSetOf<String>()
    private var loop: Job? = null
    private var pendingStop: Job? = null
    @Volatile private var appContext: Context? = null

    /** Increases with every WebSocket attempt; callbacks of older sockets are ignored. */
    @Volatile private var generation = 0L

    @Volatile private var api = Api.UNKNOWN

    // ---- lifecycle -------------------------------------------------------------------------

    /** Context for actions and the setup screen before any view or ride acquired the runtime. */
    fun attach(context: Context) {
        synchronized(lock) {
            if (appContext == null) appContext = context.applicationContext
        }
        WifiWatcher.start(context.applicationContext)
    }

    fun context(): Context? = appContext

    /**
     * Need key of Homewind Light's stop ramp: after the last user left, the engine stays alive
     * while the fans cool down to their minimum and go off ([LightRuntime]).
     */
    const val STOPPING = "stopping"

    /** [key] needs the connection (a view id, "ride", "action"). */
    fun acquire(context: Context, key: String) {
        attach(context)
        synchronized(lock) {
            // The cool-down after a ride goes on while somebody else holds the runtime; only a ride ends it early.
            users.remove(STOPPING)
            users += key
            pendingStop?.cancel()
            pendingStop = null
            if (loop?.isActive != true) loop = startLoop()
        }
    }

    /** [key] no longer needs the connection; it closes after [RELEASE_GRACE_MS] if nobody else does. */
    fun release(key: String) {
        synchronized(lock) {
            users -= key
            if (users.isEmpty() && loop != null && pendingStop == null) {
                pendingStop = scope.launch {
                    delay(RELEASE_GRACE_MS)
                    val self = currentCoroutineContext()[Job]
                    synchronized(lock) {
                        // A newer acquire/release may have replaced this timer meanwhile.
                        if (pendingStop !== self) return@launch
                        pendingStop = null
                        if (users.isEmpty()) {
                            // Homewind Light with running fans: cool down first; the engine releases STOPPING when done.
                            if (local != null && loop?.isActive == true && LightRuntime.beginStop()) users += STOPPING
                            else stopLoopLocked()
                        }
                    }
                }
            }
        }
    }

    /**
     * Homewind Light's stop ramp is over and the fans are off: end the loop now. Nothing happens
     * when somebody needed the runtime again meanwhile (the ramp was cancelled then).
     */
    fun stopAfterRamp() {
        synchronized(lock) {
            if (users.size != 1 || STOPPING !in users) return
            users.clear()
            pendingStop?.cancel()
            pendingStop = null
            stopLoopLocked()
        }
    }

    /** The address changed in the settings: start over with empty state and history. */
    fun reconnect() {
        synchronized(lock) {
            users.remove(STOPPING) // a stop ramp ends with its engine
            loop?.cancel()
            generation++
            history.clear()
            api = Api.UNKNOWN
            _field.value = FieldState(Link.IDLE, HomewindState())
            loop = if (users.isNotEmpty()) startLoop() else null
        }
    }

    /** Service destroyed: close at once. */
    fun releaseAll() {
        synchronized(lock) {
            users.clear()
            pendingStop?.cancel()
            pendingStop = null
            stopLoopLocked()
        }
    }

    private fun startLoop(): Job = scope.launch {
        // One source: demo, Homewind Light, or a Homewind device. Demo wins over Light (it needs no fans).
        val context = appContext
        if (context?.let { Prefs.demoMode(it).value } == true) {
            demoLoop()
            return@launch
        }
        if (context != null && Prefs.lightMode(context).value) {
            lightLoop(context) // no device connection in Light: connectLoop and sampleLoop do not run
            return@launch
        }
        api = Api.UNKNOWN // probe again: the firmware may have been updated meanwhile
        launch { sampleLoop() }
        connectLoop()
    }

    private fun stopLoopLocked() {
        loop?.cancel() // closes the WebSocket and frees the browser slot
        loop = null
        generation++
        _field.update { it.copy(link = Link.IDLE, fresh = false) }
    }

    // ---- connection ------------------------------------------------------------------------

    private suspend fun connectLoop() {
        var backoffMs = 3_000L
        var fastRetries = 0
        var fullWaits = 0
        while (currentCoroutineContext().isActive) {
            val host = appContext?.let { Prefs.host(it) }
            if (host == null) {
                setError("no address saved")
                setLink(Link.NOT_CONFIGURED)
                awaitCancellation() // reconnect() restarts the loop after a save
            }
            if (!WifiWatcher.up.value) {
                setError(WIFI_TAP)
                setLink(Link.WIFI_OFF)
                WifiWatcher.up.first { it } // wait for Wi-Fi, then connect at once
                backoffMs = 3_000L
                continue
            }
            setLink(Link.CONNECTING)
            val outcome = if (api == Api.WEBSOCKET) connectOnce(host) else pollSession(host)
            if (outcome.link == Link.CONNECTING) continue // state API missing: WebSocket next
            if (outcome.opened) { backoffMs = 3_000L; fastRetries = 0; fullWaits = 0 }
            when (outcome.link) {
                Link.FULL -> {
                    setLink(Link.FULL)
                    // First retry soon: the slot may only be our own previous socket not yet freed.
                    delay(if (fullWaits++ == 0) 5_000 else 30_000)
                }
                Link.BUSY -> {
                    setLink(Link.BUSY)
                    // Update, maintenance or fan setup: present, only busy. A button press asks again at once.
                    withTimeoutOrNull(10_000) { pollNow.receive() }
                }
                else -> {
                    if (!WifiWatcher.up.value) continue // handled at the top of the loop
                    setLink(Link.UNREACHABLE)
                    if (outcome.error == NetError.HOST_UNREACHABLE && fastRetries < 3) {
                        fastRetries++
                        delay(1_000) // EHOSTUNREACH: retry after 1 s, up to 3 times
                    } else {
                        // Wait for the backoff, or less if Wi-Fi drops and comes back meanwhile.
                        withTimeoutOrNull(backoffMs) { WifiWatcher.up.first { !it }; WifiWatcher.up.first { it } }
                        backoffMs = (backoffMs * 2).coerceAtMost(30_000)
                    }
                }
            }
        }
    }

    /**
     * Reads `/api/v1/state` until it fails. Returns [Link.CONNECTING] when the firmware has no
     * state endpoint (404 or no `v=`), after switching to the WebSocket.
     */
    private suspend fun pollSession(host: String): Outcome {
        var opened = false
        var misses = 0
        val gen = ++generation
        while (currentCoroutineContext().isActive) {
            val error: Outcome? = try {
                val (code, body) = HomewindHttp.get(host, StateParser.PATH)
                val valid = code == 200 && StateParser.parse(body, HomewindState()) != null
                when {
                    valid -> {
                        // Parse inside update(): an action result applied meanwhile (limit, mode) is the base,
                        // and a poll that returns after release cannot mark the link connected again.
                        var applied = false
                        _field.update {
                            applied = gen == generation
                            if (!applied) it
                            else it.copy(link = Link.CONNECTED, hw = StateParser.parse(body, it.hw) ?: it.hw, error = null, api = Api.STATE, fresh = true)
                        }
                        if (!applied) return Outcome(Link.IDLE, opened, null)
                        opened = true
                        misses = 0
                        api = Api.STATE
                        null
                    }
                    !opened && (code == 404 || code == 200) -> {
                        api = Api.WEBSOCKET
                        _field.update { it.copy(api = Api.WEBSOCKET) }
                        return Outcome(Link.CONNECTING, false, null)
                    }
                    code == 503 -> NetError.busy(body).let { setError(it.text); Outcome(Link.BUSY, opened, it) }
                    else -> { setError("HTTP $code ${body.take(40)}".trim()); Outcome(Link.UNREACHABLE, opened, NetError.OTHER) }
                }
            } catch (e: Exception) {
                val kind = HomewindHttp.logFailure(e, null, host, "state")
                setError(kind.text)
                Outcome(if (kind == NetError.BUSY) Link.BUSY else Link.UNREACHABLE, opened, kind)
            }
            if (error != null) {
                // Connected: one or two missed polls keep the last state (Wi-Fi hiccup).
                if (!opened || ++misses > POLL_MISSES) return error
            }
            withTimeoutOrNull(POLL_MS) { pollNow.receive() }
        }
        return Outcome(Link.IDLE, opened, null)
    }

    /**
     * Feedback for the tap on a "Wi-Fi off" field: the fields say that Wi-Fi is being turned on.
     * Back to the tap hint after 15 s if no Wi-Fi network came up (none in range, airplane mode).
     */
    fun wifiTurningOn() {
        _field.update { if (it.link == Link.WIFI_OFF) it.copy(error = WIFI_TURNING_ON) else it }
        scope.launch {
            delay(15_000)
            _field.update { if (it.link == Link.WIFI_OFF && it.error == WIFI_TURNING_ON) it.copy(error = WIFI_TAP) else it }
        }
    }

    private const val WIFI_TAP = "Tap to turn Wi-Fi on"
    private const val WIFI_TURNING_ON = "Turning Wi-Fi on…"

    /** Next poll at once (after an action, or a button press while busy); no effect on a live WebSocket. */
    fun refreshSoon() {
        pollNow.trySend(Unit)
    }

    /** Result of one connection attempt. */
    private data class Outcome(val link: Link, val opened: Boolean, val error: NetError?)

    /** Runs until the socket closes; returns why it ended and whether it was open. */
    private suspend fun connectOnce(host: String): Outcome {
        val loopScope = CoroutineScope(currentCoroutineContext()) // refresh job dies with the loop
        val gen = ++generation
        return suspendCancellableCoroutine { cont ->
            var opened = false
            var refreshRequested = false
            var sawRange = false
            var sawFanControl = false
            fun current() = cont.isActive && gen == generation

            val request = Request.Builder().url("ws://$host/ws").build()
            val ws = HomewindHttp.client.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (!current()) return
                    opened = true
                    _field.update { it.copy(api = Api.WEBSOCKET) }
                    // New connection: fan list, sensors and trainer have to arrive again (staged connect or refresh).
                    _field.update {
                        it.copy(link = Link.CONNECTED, hw = it.hw.copy(fansKnown = false, sensors = null, clientId = null), error = null, fresh = false)
                    }
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    if (!current()) return
                    val data = bytes.toByteArray()
                    when (data.firstOrNull()?.toInt()?.and(0xFF)) {
                        FrameParser.HEART_RATE_SETTINGS -> sawRange = true
                        FrameParser.FAN_CONTROL -> sawFanControl = true
                    }
                    val freshNow = sawRange && sawFanControl
                    // Apply inside update() so a concurrent change from an action is not lost.
                    val after = _field.updateAndGetState { it.copy(hw = FrameParser.apply(it.hw, data), fresh = freshNow) }.hw
                    // Homewind sends fan list, sensors and trainer only to its first client;
                    // as second client ask once, unicast, the way the web UI does.
                    val id = after.clientId
                    if (!refreshRequested && id != null && data.firstOrNull()?.toInt() == FrameParser.CLIENT_ID) {
                        refreshRequested = true
                        loopScope.launch {
                            delay(2_000)
                            val now = _field.value
                            if (gen == generation && now.link == Link.CONNECTED && (!now.hw.fansKnown || now.hw.sensors == null)) {
                                HomewindHttp.post(host, "/api/v1/action/telemetry/refresh", "client_id" to id.toString())
                            }
                        }
                    }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                    if (!current()) return
                    setError("closed $code ${reason.take(40)}".trim())
                    cont.resume(Outcome(if (code == 1008) Link.FULL else Link.UNREACHABLE, opened, null))
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (!current()) return // our own cancel after release: not a failure
                    val error = HomewindHttp.logFailure(t, response?.code, host, "websocket")
                    setError(error.text)
                    cont.resume(Outcome(if (error == NetError.BUSY) Link.BUSY else Link.UNREACHABLE, opened, error))
                }
            })
            // close() sends the close frame so Homewind frees the slot at once; no cancel() right after it.
            cont.invokeOnCancellation { ws.close(1000, null) }
        }
    }

    private inline fun MutableStateFlow<FieldState>.updateAndGetState(f: (FieldState) -> FieldState): FieldState {
        while (true) {
            val prev = value
            val next = f(prev)
            if (compareAndSet(prev, next)) return next
        }
    }

    private fun setLink(link: Link) = _field.update { it.copy(link = link) }

    private fun setError(error: String) = _field.update { it.copy(error = error) }

    /**
     * One graph sample every 2 s while the loop runs. Without data (not connected) the sample
     * is empty, so an outage shows as a gap instead of disappearing from the time axis.
     */
    private suspend fun sampleLoop() {
        while (currentCoroutineContext().isActive) {
            delay(History.INTERVAL_MS)
            val f = _field.value
            val hw = f.hw
            val connected = f.link == Link.CONNECTED
            val hrConnected = hw.sensors?.any { it.type == SensorType.HR && it.connected } ?: (hw.heartRate != null)
            history.add(
                Sample(
                    fanPct = if (connected && hw.hasFanControl) hw.shownPct else null,
                    hr = if (connected && hrConnected) hw.heartRate?.takeIf { it > 0 } else null,
                ),
            )
            _field.update { it.copy(historyVersion = it.historyVersion + 1) }
        }
    }

    // ---- demo mode --------------------------------------------------------------------------

    /**
     * The source that runs on the Karoo itself while the loop runs: the simulated ride of the
     * demo mode or Homewind Light's engine; null in device mode.
     */
    @Volatile private var local: LocalSource? = null

    /**
     * Demo mode: a simulated Zwift ride instead of Homewind (no Wi-Fi, no address needed).
     * The graphs start full (last 10 minutes), then the ride runs on in real time.
     */
    private suspend fun demoLoop() {
        val ride = DemoRide()
        val gen = generation // reconnect()/stop bump it; a late tick of this loop must not write then
        history.clear()
        ride.prefill { history.add(it) }
        local = ride
        try {
            var second = 0
            while (currentCoroutineContext().isActive) {
                val hw = synchronized(ride) { ride.tick() }
                second++
                val sample = second % 2 == 0
                currentCoroutineContext().ensureActive()
                if (gen != generation) break
                if (sample) history.add(Sample(hw.shownPct, hw.heartRate))
                _field.update {
                    if (gen != generation) it
                    else FieldState(Link.CONNECTED, hw, api = Api.STATE, fresh = true, historyVersion = it.historyVersion + if (sample) 1 else 0)
                }
                delay(1_000)
            }
        } finally {
            if (local === ride) local = null
        }
    }

    // ---- Homewind Light -------------------------------------------------------------------------

    /**
     * Homewind Light: the Karoo controls the fans itself ([LightRuntime]). The engine is ticked
     * once a second and its state shown like a Homewind device's; it writes the graph samples
     * itself, like the demo. Ends with the loop: the fans are switched off then.
     */
    private suspend fun lightLoop(context: Context) {
        val source = LightRuntime.start(context)
        if (source == null) {
            setError("Homewind Light could not start")
            setLink(Link.UNREACHABLE)
            awaitCancellation()
        }
        val gen = generation
        history.clear()
        local = source
        try {
            var second = 0
            while (currentCoroutineContext().isActive) {
                val ticked = try {
                    synchronized(source) { source.tick() to source.link() }
                } catch (e: Exception) {
                    // A fault in Light must not end the loop (and with it the fields).
                    android.util.Log.e("HomewindLight", "tick failed", e)
                    null
                }
                if (ticked == null) {
                    delay(1_000)
                    continue
                }
                val (hw, link) = ticked
                second++
                val sample = second % 2 == 0
                currentCoroutineContext().ensureActive()
                if (gen != generation) break
                if (sample) history.add(Sample(if (link == Link.CONNECTED) hw.shownPct else null, hw.heartRate))
                _field.update {
                    if (gen != generation) it
                    else FieldState(
                        link, hw,
                        // Wi-Fi off: keep the "turning on" feedback of a tap, else the tap hint.
                        error = if (link == Link.WIFI_OFF) (it.error?.takeIf { e -> it.link == Link.WIFI_OFF && e == WIFI_TURNING_ON } ?: WIFI_TAP) else null,
                        api = Api.STATE, fresh = true,
                        historyVersion = it.historyVersion + if (sample) 1 else 0,
                        light = true,
                        fansOn = LightRuntime.fansOn.value,
                    )
                }
                delay(1_000)
            }
        } finally {
            if (local === source) local = null
            LightRuntime.stop(context, source)
        }
    }

    /**
     * Runs a plus, minus or mode press on the running local source (demo ride or Homewind Light)
     * and shows the result at once. False when none runs.
     */
    fun localAction(action: (LocalSource) -> Unit): Boolean {
        val source = local ?: return false
        val hw = synchronized(source) { action(source); source.state() }
        _field.update { if (it.link == Link.CONNECTED) it.copy(hw = hw) else it }
        return true
    }

    /** Homewind Light's fan switch changed: the fields show it at once. */
    fun showFansOn(on: Boolean) = _field.update { if (it.fansOn == on) it else it.copy(fansOn = on) }

    /** Applies an action result (new HR range or mode) to the state. */
    fun applyLocal(f: (HomewindState) -> HomewindState) = _field.update { it.copy(hw = f(it.hw)) }

    fun alert(title: String, detail: String?) {
        alertSink?.invoke(title, detail)
    }
}
