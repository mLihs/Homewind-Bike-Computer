package io.homewind.karoo.light

import android.content.Context
import android.os.SystemClock
import android.util.Log
import io.hammerhead.karooext.KarooSystemService
import io.hammerhead.karooext.models.DataType
import io.hammerhead.karooext.models.OnStreamState
import io.hammerhead.karooext.models.StreamState
import io.hammerhead.karooext.models.UserProfile
import io.homewind.karoo.HomewindRuntime
import io.homewind.karoo.Prefs
import io.homewind.karoo.core.FanMode
import io.homewind.karoo.core.HomewindState
import io.homewind.karoo.core.HrStep
import io.homewind.karoo.core.LocalSource
import io.homewind.karoo.light.fan.FanBrand
import io.homewind.karoo.light.fan.FanConfig
import io.homewind.karoo.light.fan.FanDriver
import io.homewind.karoo.light.fan.FanDrivers
import io.homewind.karoo.light.fan.FanTestResult
import io.homewind.karoo.light.logic.FanModeRules
import io.homewind.karoo.light.logic.HrRange
import io.homewind.karoo.light.logic.HybridBlock
import io.homewind.karoo.light.setup.FanStore
import io.homewind.karoo.net.WifiWatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/** What Homewind Light reads from the Karoo profile. [hrZones]: (min, max) per zone, zone 1 first. */
data class RiderProfile(val ftp: Int, val hrZones: List<Pair<Int, Int>>)

/**
 * Homewind Light on the Karoo: owns the [LightEngine], its fan driver and the Karoo stream
 * consumers. Nothing here runs while Light is off: [start] is called by [HomewindRuntime] when
 * its loop starts in Light mode, [stop] when the loop ends.
 *
 * Own dispatcher with a supervisor job; a fault here is logged and never reaches the device
 * mode, Virtual Shifting or Steering.
 */
object LightRuntime {
    private const val TAG = LightLog.TAG

    /** How long a final OFF waits for fans that do not answer at once. */
    private const val OFF_WAIT_MS = 20_000L
    private const val ALERT_GAP_MS = 5 * 60_000L

    private val dispatcher = Executors.newSingleThreadExecutor { r -> Thread(r, "homewind-light").apply { isDaemon = true } }.asCoroutineDispatcher()
    private val scope = CoroutineScope(
        SupervisorJob() + dispatcher + CoroutineExceptionHandler { _, e -> Log.e(TAG, "light coroutine failed", e) },
    )

    private val lock = Any()
    private var engine: LightEngine? = null
    private var driver: FanDriver? = null
    private var offJob: Job? = null

    /** One fan I/O user at a time besides the engine's own commands: setup tests and the final OFF. */
    private val setupIo = Mutex()

    // ---- Karoo system connection, shared with the extension --------------------------------

    private val _karooConnected = MutableStateFlow(false)

    /** True while the extension's [KarooSystemService] is connected. */
    val karooConnected: StateFlow<Boolean> = _karooConnected.asStateFlow()

    private val _profile = MutableStateFlow<RiderProfile?>(null)

    /** The latest Karoo profile; null until it arrived (the consumer runs while the engine runs). */
    val profile: StateFlow<RiderProfile?> = _profile.asStateFlow()

    @Volatile private var karoo: KarooSystemService? = null
    @Volatile private var appContext: Context? = null
    private var consumers: List<String> = emptyList()
    private val sensors = KarooSensors()

    /** Set by the extension service; shows an in-ride alert with the id `homewind-light`. */
    @Volatile var alertSink: ((title: String, detail: String?) -> Unit)? = null

    @Volatile private var recording = false
    @Volatile private var firstRideStateSeen = false
    @Volatile private var lastAlertMs = 0L

    private class KarooSensors : LightSensors {
        @Volatile var hr = SensorReading()
        @Volatile var pw = SensorReading()
        @Volatile var cad = SensorReading()
        override fun heartRate() = hr
        override fun power() = pw
        override fun cadence() = cad
        fun reset() {
            hr = SensorReading()
            pw = SensorReading()
            cad = SensorReading()
        }
    }

    private fun init(context: Context) {
        if (appContext == null) appContext = context.applicationContext
        if (LightLog.sink == null) LightLog.sink = { Log.d(TAG, it) }
    }

    /** The extension service started: the next first ride state decides about an OFF that is still owed. */
    fun onServiceStart(context: Context) {
        init(context)
        firstRideStateSeen = false
    }

    /** From the extension's `connect` callback: the engine's consumers are added again after a reconnect. */
    fun onKarooConnection(service: KarooSystemService, connected: Boolean) {
        karoo = service
        _karooConnected.value = connected
        if (connected) {
            synchronized(lock) { if (engine != null) subscribeLocked() }
        } else {
            sensors.reset() // no stream events arrive any more: old values must not keep the fans running
        }
    }

    /** The extension service is being destroyed. */
    fun onKarooGone() {
        synchronized(lock) { unsubscribeLocked() }
        karoo = null
        _karooConnected.value = false
        sensors.reset()
    }

    /**
     * Ride state from the extension. The first one after a service start settles a set
     * `light_engine_active` flag (process death while fans ran): recording = the engine takes over
     * through the normal start; otherwise one OFF goes out and the flag is cleared.
     */
    fun onRideState(context: Context, recording: Boolean) {
        init(context)
        this.recording = recording
        if (firstRideStateSeen) return
        firstRideStateSeen = true
        if (recording || !Prefs.lightEngineActive(context)) return
        synchronized(lock) {
            if (engine != null || offJob?.isActive == true) return
            LightLog.d("fans may still run from before a restart: sending OFF once")
            offJob = scope.launch { owedOff(context.applicationContext, null) }
        }
    }

    // ---- Engine ----------------------------------------------------------------------------

    /** Starts the engine for the loop of [HomewindRuntime]; null when it could not be started. */
    fun start(context: Context): LocalSource? = try {
        init(context)
        val app = context.applicationContext
        synchronized(lock) {
            offJob?.cancel() // the engine takes over; the flag stays set
            offJob = null
            // An engine of a loop that is just ending (restart after a settings change): close it
            // without an OFF; the new engine takes its fans over.
            val previous = engine
            previous?.close()
            driver?.stop()
            engine = null
            driver = null
            // Fans may still run from before: the previous engine's, or (flag set, no engine) an
            // OFF that is still owed or a process death during a ride.
            val fansFromBefore = previous?.fansMaybeOn ?: Prefs.lightEngineActive(app)
            sensors.reset()
            val e = LightEngine(sensors, PrefsStore(app), { WifiWatcher.up.value }, scope, { SystemClock.elapsedRealtime() }, EngineListener)
            val d = buildDriver(app)
            e.setDriver(d?.first, d?.second.orEmpty())
            if (fansFromBefore && d != null) e.assumeFansRunning()
            driver = d?.first
            engine = e
            Prefs.setLightEngineActive(app, d != null)
            subscribeLocked()
            LightLog.d("engine started, ${d?.second?.size ?: 0} fan(s)")
            e
        }
    } catch (e: Exception) {
        Log.e(TAG, "engine start failed", e)
        null
    }

    private fun buildDriver(app: Context): Pair<FanDriver, Set<Int>>? {
        val stored = FanStore.load(app)
        if (stored.driven.isEmpty()) return null
        val d = FanDrivers.create(
            stored.brand, stored.fans, AndroidLightNet(app),
            onIpFound = { slot, ip -> FanStore.setIp(app, slot, ip) },
            clientPrefix = "hwk-" + Prefs.obcDeviceId(app),
        )
        return d to stored.driven
    }

    /**
     * Ends the engine: the fans are switched off at once (no ramp). When that cannot be confirmed
     * (Wi-Fi down, a fan not answering), the OFF stays owed: it is sent when Wi-Fi is back, and
     * the `light_engine_active` flag stays set until then.
     */
    fun stop(context: Context, source: LocalSource) {
        try {
            val app = context.applicationContext
            synchronized(lock) {
                val e = engine ?: return
                if (e !== source) return // a newer loop already took over
                val d = driver
                engine = null
                driver = null
                e.close()
                unsubscribeLocked()
                LightLog.d("engine stopped")
                if (d == null) {
                    Prefs.setLightEngineActive(app, false)
                    return
                }
                if (!e.fansMaybeOn) {
                    d.stop()
                    Prefs.setLightEngineActive(app, false)
                    return
                }
                offJob = scope.launch {
                    e.drain() // a command still on its way must not land after the OFF
                    owedOff(app, d)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "engine stop failed", e)
        }
    }

    /** Sends the OFF that is owed, waiting for Wi-Fi if needed, then clears the flag. [open]: the engine's driver, if still open. */
    private suspend fun owedOff(app: Context, open: FanDriver?) {
        var d = open
        try {
            if (!WifiWatcher.up.value) {
                // Nothing can be sent now; a fresh driver is built once Wi-Fi is back.
                d?.stop()
                d = null
                LightLog.d("OFF is owed, waiting for Wi-Fi")
                WifiWatcher.up.first { it }
            }
            val use = d ?: buildDriver(app)?.first.also { d = it }
            if (use != null) {
                val ok = setupIo.withLock { FanOff.send(use, OFF_WAIT_MS) }
                LightLog.d(if (ok) "OFF acknowledged by all fans" else "OFF not acknowledged by all fans")
            }
            Prefs.setLightEngineActive(app, false)
        } finally {
            d?.stop()
        }
    }

    /** Nobody needs the engine any more: true when the stop ramp runs and the engine must stay alive for it. */
    fun beginStop(): Boolean = try {
        synchronized(lock) { engine?.beginStop() == true }
    } catch (e: Exception) {
        Log.e(TAG, "stop ramp failed", e)
        false
    }

    /** A ride or a field needs the engine again during the stop ramp. */
    fun cancelStop() {
        try {
            synchronized(lock) { engine?.cancelStop() }
        } catch (e: Exception) {
            Log.e(TAG, "cancel stop failed", e)
        }
    }

    val running: Boolean get() = synchronized(lock) { engine != null }

    private object EngineListener : LightEngine.Listener {
        // Called inside the engine's tick: answer on the Light dispatcher, never call back into the engine or the runtime from here.
        override fun onAllFansLost() {
            scope.launch {
                val now = SystemClock.elapsedRealtime()
                // Once per outage (the engine reports the change only), and not more often than every 5 minutes.
                if (!recording || (lastAlertMs != 0L && now - lastAlertMs < ALERT_GAP_MS)) return@launch
                lastAlertMs = now
                LightLog.d("all fans unreachable")
                alertSink?.invoke("Homewind Light", "Fans not reachable")
            }
        }

        override fun onRampDone() {
            scope.launch { HomewindRuntime.release(HomewindRuntime.STOPPING) }
        }
    }

    // ---- Karoo streams -----------------------------------------------------------------------

    private fun subscribeLocked() {
        val k = karoo ?: return
        unsubscribeLocked()
        consumers = listOf(
            stream(k, DataType.Type.HEART_RATE, DataType.Field.HEART_RATE) { sensors.hr = it },
            stream(k, DataType.Type.POWER, DataType.Field.POWER) { sensors.pw = it },
            stream(k, DataType.Type.CADENCE, DataType.Field.CADENCE) { sensors.cad = it },
            k.addConsumer<UserProfile> { p -> onProfile(RiderProfile(p.ftp, p.heartRateZones.map { it.min to it.max })) },
        )
    }

    private fun unsubscribeLocked() {
        val k = karoo
        if (k != null) consumers.forEach { id -> runCatching { k.removeConsumer(id) } }
        consumers = emptyList()
    }

    private fun stream(k: KarooSystemService, type: String, field: String, set: (SensorReading) -> Unit): String =
        k.addConsumer<OnStreamState>(OnStreamState.StartStreaming(type)) { event ->
            set(
                when (val s = event.state) {
                    is StreamState.Streaming -> SensorReading(
                        StreamStatus.STREAMING,
                        (s.dataPoint.values[field] ?: s.dataPoint.singleValue)?.takeIf { it.isFinite() }?.roundToInt(),
                    )
                    is StreamState.Searching -> SensorReading(StreamStatus.SEARCHING)
                    is StreamState.NotAvailable -> SensorReading(StreamStatus.NOT_AVAILABLE)
                    is StreamState.Idle -> SensorReading(StreamStatus.IDLE)
                },
            )
        }

    private fun onProfile(p: RiderProfile) {
        _profile.value = p
        // First setup: the HR range comes from the profile once; later profile changes do not move it.
        val context = appContext ?: return
        if (Prefs.lightMode(context).value && Prefs.lightRange(context).value == null) {
            val range = HrRange.fromZones(p.hrZones)
            Prefs.setLightRange(context, range)
            LightLog.d("HR range from the Karoo profile: ${range.min}-${range.max}")
        }
    }

    /** "Take from Karoo profile": reads the HR range again. False when no profile is known yet. */
    fun rangeFromProfile(context: Context): Boolean {
        val p = _profile.value ?: return false
        Prefs.setLightRange(context, HrRange.fromZones(p.hrZones))
        return true
    }

    // ---- Settings ------------------------------------------------------------------------------

    private class PrefsStore(private val app: Context) : LightSettingsStore {
        override fun settings() = LightSettings(
            mode = Prefs.lightFanMode(app).value,
            range = Prefs.lightRange(app).value ?: HrRange.DEFAULT,
            cooldown = Prefs.lightCooldown(app).value,
            profileFtp = _profile.value?.ftp,
        )

        override fun setRange(range: HrRange) = Prefs.setLightRange(app, range)
        override fun setMode(mode: FanMode) = Prefs.setLightFanMode(app, mode)
    }

    /** The current settings as the engine uses them. */
    fun settings(context: Context): LightSettings = PrefsStore(context.applicationContext).settings()

    /** Why Hybrid cannot run; with a running engine the sensors count too. */
    fun hybridBlock(context: Context): HybridBlock =
        synchronized(lock) { engine }?.hybridBlock() ?: LightActions.hybridBlock(settings(context), null)

    /** FTP the fan logic uses (100..500 W), null when the Karoo profile has none or is not known yet. */
    fun ftpUsed(): Int? = FanModeRules.ftpUsed(_profile.value?.ftp)

    /**
     * Plus, minus and mode while no engine runs: only the stored setting changes; the engine is
     * not started for it.
     */
    fun stored(context: Context): LocalSource = object : LocalSource {
        private val store = PrefsStore(context.applicationContext)
        override fun tick() = HomewindState()
        override fun state() = HomewindState()
        override fun step(direction: HrStep.Direction) = LightActions.step(store, direction)
        override fun cycleMode() = LightActions.cycleMode(store, null)
    }

    // ---- Fan setup -------------------------------------------------------------------------------

    /**
     * Connection check of a draft fan from the setup screen; the fan is not switched. Runs on the
     * Light dispatcher with its own short-lived link, one check at a time.
     */
    suspend fun testFan(context: Context, brand: FanBrand, fan: FanConfig): FanTestResult = withContext(dispatcher) {
        val app = context.applicationContext
        init(app)
        setupIo.withLock {
            // A fan the engine already drives is checked through the engine's driver (one connection per fan).
            val running = synchronized(lock) { driver }
            if (running != null) {
                val stored = FanStore.load(app)
                val slot = stored.fans.indexOfFirst { it != null && it.copy(name = "", enabled = true) == fan.copy(name = "", enabled = true) }
                if (stored.brand == brand && slot in stored.driven) return@withLock running.test(slot)
            }
            val d = try {
                FanDrivers.create(brand, listOf(fan.copy(enabled = true)), AndroidLightNet(app), clientPrefix = "hwk-" + Prefs.obcDeviceId(app) + "-t")
            } catch (e: Exception) {
                return@withLock FanTestResult(false, "Could not start the test")
            }
            try {
                d.test(0)
            } finally {
                d.stop()
            }
        }
    }

    /**
     * Save of the fan setup: brand and list in one commit, then the running engine gets a driver
     * for the new list (the old fans are switched off first). False when the write failed.
     */
    suspend fun saveFans(context: Context, brand: FanBrand, fans: List<FanConfig?>): Boolean = withContext(dispatcher) {
        val app = context.applicationContext
        init(app)
        setupIo.withLock {
            if (!FanStore.save(app, brand, fans)) return@withLock false
            val (e, old) = synchronized(lock) { engine to driver }
            if (e != null) {
                // Pause: no commands reach the old driver from here on.
                e.setDriver(null, emptySet())
                e.drain()
                if (old != null) {
                    if (WifiWatcher.up.value) FanOff.send(old, 4_000L)
                    old.stop()
                }
                val d = buildDriver(app)
                synchronized(lock) {
                    if (engine === e) {
                        driver = d?.first
                        e.setDriver(d?.first, d?.second.orEmpty())
                        if (d != null) Prefs.setLightEngineActive(app, true)
                    } else {
                        d?.first?.stop()
                    }
                }
            }
            LightLog.d("fan setup saved: ${brand.label}, ${fans.count { it != null }} fan(s)")
            true
        }
    }
}
