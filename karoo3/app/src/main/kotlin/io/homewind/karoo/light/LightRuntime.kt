package io.homewind.karoo.light

import android.content.Context
import android.os.SystemClock
import android.util.Log
import io.hammerhead.karooext.KarooSystemService
import io.hammerhead.karooext.models.DataType
import io.hammerhead.karooext.models.OnStreamState
import io.hammerhead.karooext.models.SavedDevices
import io.hammerhead.karooext.models.StreamState
import io.hammerhead.karooext.models.UserProfile
import io.homewind.karoo.HomewindRuntime
import io.homewind.karoo.Prefs
import io.homewind.karoo.core.FanMode
import io.homewind.karoo.core.HomewindState
import io.homewind.karoo.core.HrStep
import io.homewind.karoo.core.Link
import io.homewind.karoo.core.LocalSource
import io.homewind.karoo.light.fan.FanBrand
import io.homewind.karoo.light.fan.FanConfig
import io.homewind.karoo.light.fan.FanDriver
import io.homewind.karoo.light.fan.FanDrivers
import io.homewind.karoo.light.fan.FanTestResult
import io.homewind.karoo.light.logic.FanModeRules
import io.homewind.karoo.light.logic.HrRange
import io.homewind.karoo.light.logic.HybridBlock
import io.homewind.karoo.light.logic.SavedSensor
import io.homewind.karoo.light.logic.SavedSensors
import io.homewind.karoo.light.logic.SensorKind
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

    /**
     * How long an OFF that is owed keeps being retried (with backoff) while the process lives.
     * The `light_engine_active` flag stays set until every fan acknowledged or this window is
     * over, so a process that dies meanwhile retries at its next start.
     */
    private const val OFF_WINDOW_MS = 15 * 60_000L

    private const val ALERT_GAP_MS = 5 * 60_000L

    private val dispatcher = Executors.newSingleThreadExecutor { r -> Thread(r, "homewind-light").apply { isDaemon = true } }.asCoroutineDispatcher()
    private val scope = CoroutineScope(
        SupervisorJob() + dispatcher + CoroutineExceptionHandler { _, e -> Log.e(TAG, "light coroutine failed", e) },
    )

    private val lock = Any()
    private var engine: LightEngine? = null
    private var driver: FanDriver? = null

    /** Brand and fans the running driver was built from (the store may change under it). */
    private var driverConfig: FanStore.Stored? = null
    private var offJob: Job? = null
    /** The fans the pending [offJob] is for (guarded by [lock]). */
    private var owedConfig: FanStore.Stored? = null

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
    private var profileConsumer: String? = null

    /** `SavedDevices` consumer: only while the engine runs or a page shows the sensors ([watchSensors]). */
    private var savedConsumer: String? = null
    private val sensorWatchers = HashSet<String>()
    private val sensors = KarooSensors()

    /** Set by the extension service; shows an in-ride alert with the id `homewind-light`. */
    @Volatile var alertSink: ((title: String, detail: String?) -> Unit)? = null

    @Volatile private var recording = false
    private val rideLog = RideLog()

    /** "Use this mode": which of the two controls the fans from now on. */
    fun logModeSwitch(context: Context, karoo: Boolean) {
        init(context)
        LightLog.d("mode switch: " + (if (karoo) "Homewind Karoo" else "Homewind Companion") + " in use")
    }

    /** The rider's on/off switch of fan control; every new ride starts with ON. */
    private val fanSwitch = FanSwitch()

    /** True = fan control is switched on (the fans run during a ride). */
    val fansOn: StateFlow<Boolean> get() = fanSwitch.on

    /** Field "Fans on/off" and the bonus action: flips the switch and shows it in the fields at once. */
    fun toggleFans(): Boolean {
        val on = fanSwitch.toggle() // logs the change
        HomewindRuntime.showFansOn(on)
        return on
    }

    /** A ride is being recorded (or paused). */
    val riding: Boolean get() = recording

    /** The engine runs, a ride is recorded and the switch is on: the fans are being controlled. */
    val controlling: Boolean get() = synchronized(lock) { engine?.fansPresent == true } && recording && fanSwitch.on.value
    @Volatile private var firstRideStateSeen = false
    @Volatile private var lastAlertMs = 0L

    private class KarooSensors : LightSensors {
        @Volatile var hr = SensorReading()
        @Volatile var pw = SensorReading()
        @Volatile var cad = SensorReading()

        /** The Karoo's saved sensors; null until the list arrived. Kept when the streams are reset. */
        @Volatile var saved: List<SavedSensor>? = null
        override fun heartRate() = hr
        override fun power() = pw
        override fun cadence() = cad
        override fun hrConfigured() = SavedSensors.configured(saved, SensorKind.HR, hr.streaming)
        override fun powerConfigured() = SavedSensors.configured(saved, SensorKind.POWER, pw.streaming)
        fun reset() {
            hr = SensorReading()
            pw = SensorReading()
            cad = SensorReading()
        }
    }

    private fun init(context: Context) {
        if (appContext == null) {
            val app = context.applicationContext
            appContext = app
            // "OFF in this ride" outlives a process kill, so a restart mid-ride keeps the switch OFF.
            fanSwitch.bind({ Prefs.lightFansOffInRide(app) }, { Prefs.setLightFansOffInRide(app, it) })
        }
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
            synchronized(lock) {
                // The rider profile is read in both modes: "Use from Karoo" also copies it into a Homewind Companion.
                profileConsumer?.let { id -> runCatching { service.removeConsumer(id) } }
                profileConsumer = service.addConsumer<UserProfile> { p -> onProfile(RiderProfile(p.ftp, p.heartRateZones.map { it.min to it.max })) }
                if (engine != null) subscribeLocked()
                // karoo-ext registers its listeners again on a reconnect: remove the old one first, or it stays as a second consumer.
                savedConsumer?.let { id -> runCatching { service.removeConsumer(id) } }
                savedConsumer = null
                syncSavedLocked()
            }
        } else {
            sensors.reset() // no stream events arrive any more: old values must not keep the fans running
        }
    }

    /** The extension service is being destroyed. */
    fun onKarooGone() {
        synchronized(lock) {
            unsubscribeLocked()
            profileConsumer?.let { id -> runCatching { karoo?.removeConsumer(id) } }
            profileConsumer = null
            savedConsumer?.let { id -> runCatching { karoo?.removeConsumer(id) } }
            savedConsumer = null
        }
        karoo = null
        _karooConnected.value = false
        sensors.reset()
    }

    /**
     * Ride state from the extension. The first one after a service start settles a set
     * `light_engine_active` flag (process death while fans ran): recording = the engine takes over
     * through the normal start; otherwise one OFF goes out and the flag is cleared.
     */
    fun onRideState(context: Context, recording: Boolean, paused: Boolean = false) {
        init(context)
        rideLog.line(if (!recording) RideLog.Phase.IDLE else if (paused) RideLog.Phase.PAUSED else RideLog.Phase.RECORDING)?.let { LightLog.d(it) }
        // The switch first: a restart mid-ride with the stored OFF must not tick once with "recording, switch ON".
        fanSwitch.onRide(recording) // a ride that starts sets the switch to ON
        this.recording = recording
        HomewindRuntime.showFansOn(fanSwitch.on.value)
        if (firstRideStateSeen) return
        firstRideStateSeen = true
        if (recording || !Prefs.lightEngineActive(context)) return
        synchronized(lock) {
            if (engine != null || offJob?.isActive == true) return
            LightLog.d("fans may still run from before a restart: sending OFF once")
            val app = context.applicationContext
            val stored = FanStore.load(app)
            owedConfig = stored
            offJob = scope.launch { owedOff(app, null, stored, clearFlag = true) }
        }
    }

    // ---- Engine ----------------------------------------------------------------------------

    /** Starts the engine for the loop of [HomewindRuntime]; null when it could not be started. */
    fun start(context: Context): LocalSource? = try {
        init(context)
        val app = context.applicationContext
        synchronized(lock) {
            // An OFF that is still owed: the engine takes over the fans of the list it starts with
            // (below); the rest of the owed list is kept.
            val owed = owedConfig.takeIf { offJob?.isActive == true }
            offJob?.cancel()
            offJob = null
            owedConfig = null
            // An engine of a loop that is just ending (restart after a settings change): close it
            // without an OFF; the new engine takes its fans over.
            val previous = engine
            previous?.close()
            driver?.stop()
            engine = null
            driver = null
            driverConfig = null
            // Fans may still run from before: the previous engine's, or (flag set, no engine) an
            // OFF that is still owed or a process death during a ride.
            val fansFromBefore = previous?.fansMaybeOn ?: Prefs.lightEngineActive(app)
            sensors.reset()
            val e = LightEngine(
                sensors, PrefsStore(app), { WifiWatcher.up.value }, scope, { SystemClock.elapsedRealtime() }, EngineListener,
                riding = { recording }, switchOn = { fanSwitch.on.value },
            )
            val config = FanStore.load(app)
            val d = buildDriver(app, config)
            e.setDriver(d?.first, d?.second.orEmpty())
            if (fansFromBefore && d != null) e.assumeFansRunning()
            driver = d?.first
            driverConfig = config.takeIf { d != null }
            engine = e
            // Fans the owed OFF was for and this engine does not drive (removed meanwhile, or no usable fan at all,
            // e.g. keys lost): their OFF goes on. Without a driver the flag stays set until that OFF is through.
            val rest = owed?.let { FanStore.Stored(it.brand, FanDrivers.removed(it.brand, it.fans, config.brand, if (d != null) config.fans else emptyList())) }
                ?.takeIf { it.driven.isNotEmpty() }
            if (rest != null) {
                LightLog.d("OFF still owed to ${rest.driven.size} fan(s) the engine does not drive")
                val job = scope.launch { owedOff(app, null, rest, clearFlag = d == null) }
                if (d == null) {
                    offJob = job
                    owedConfig = rest
                }
            }
            if (d != null) Prefs.setLightEngineActive(app, true) else if (rest == null) Prefs.setLightEngineActive(app, false)
            subscribeLocked()
            syncSavedLocked()
            LightLog.d("engine started, ${d?.second?.size ?: 0} fan(s)")
            e
        }
    } catch (e: Exception) {
        Log.e(TAG, "engine start failed", e)
        null
    }

    /** [persistIps]: a found address is written to the store (only for a driver of the stored list). */
    private fun buildDriver(app: Context, stored: FanStore.Stored, persistIps: Boolean = true): Pair<FanDriver, Set<Int>>? {
        if (stored.driven.isEmpty()) return null
        val d = FanDrivers.create(
            stored.brand, stored.fans, AndroidLightNet(app),
            onIpFound = { slot, ip -> if (persistIps) FanStore.setIp(app, slot, ip, stored.fans.getOrNull(slot)?.key) },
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
                val config = driverConfig
                engine = null
                driver = null
                driverConfig = null
                e.close()
                unsubscribeLocked()
                syncSavedLocked()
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
                owedConfig = config
                LightLog.d("OFF owed: queued for ${config?.driven?.size ?: 0} fan(s)")
                offJob = scope.launch {
                    e.drain() // a command still on its way must not land after the OFF
                    owedOff(app, d, config, clearFlag = true)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "engine stop failed", e)
        }
    }

    /**
     * Sends an OFF that is owed to the fans of [config] (the list the fans were driven from, which
     * may differ from the store by now). Waits for Wi-Fi, then retries with backoff for up to
     * [OFF_WINDOW_MS]. With [clearFlag] the `light_engine_active` flag is cleared once every fan
     * acknowledged or the window is over; until then it stays set, so the next service start
     * retries after a process death. [open]: the engine's driver, if still open.
     *
     * The first OFF is always sent. The retries are given up when a Homewind device has taken
     * over (device mode connected): from then on its fans must not be switched off from here.
     */
    private suspend fun owedOff(app: Context, open: FanDriver?, config: FanStore.Stored?, clearFlag: Boolean) {
        var d = open
        try {
            if (!WifiWatcher.up.value) {
                // Nothing can be sent now; a fresh driver is built once Wi-Fi is back.
                d?.stop()
                d = null
                LightLog.d("OFF owed: waiting for Wi-Fi")
                WifiWatcher.up.first { it }
            }
            // A driver built here is for a list that may no longer be the stored one: it does not write addresses.
            val use = d ?: config?.let { buildDriver(app, it, persistIps = false) }?.first.also { d = it }
            if (use != null) {
                // One forced OFF always goes out, also when a Homewind Companion is connected by now: it may not
                // drive these fans. Only the retries end once the device has taken over.
                val ok = FanOff.send(use, OFF_WINDOW_MS) { deviceTookOver(app) }
                LightLog.d(if (ok) "OFF owed: delivered (all fans acknowledged)" else if (deviceTookOver(app)) "OFF owed: sent once, then given up (a Homewind device controls the fans now)" else "OFF owed: given up (not all fans acknowledged)")
            }
            if (clearFlag) Prefs.setLightEngineActive(app, false)
        } finally {
            d?.stop()
        }
    }

    /** Device mode is on and connected to a Homewind: from then on the fans are its business. */
    private fun deviceTookOver(app: Context): Boolean {
        if (Prefs.lightMode(app).value || Prefs.demoMode(app).value) return false
        val f = HomewindRuntime.field.value
        return !f.light && f.link == Link.CONNECTED
    }

    /** Nobody needs the engine any more: true while the cool-down after a ride runs and the engine must stay alive for it. */
    fun beginStop(): Boolean = try {
        synchronized(lock) { engine?.beginStop() == true }
    } catch (e: Exception) {
        Log.e(TAG, "stop ramp failed", e)
        false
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
                alertSink?.invoke("Homewind Karoo", "Fans not reachable")
            }
        }

        override fun onRampDone() {
            // The ramp is over: end the loop at once (no grace time in which the logic could run again).
            scope.launch { HomewindRuntime.stopAfterRamp() }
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
        )
    }

    private fun unsubscribeLocked() {
        val k = karoo
        if (k != null) consumers.forEach { id -> runCatching { k.removeConsumer(id) } }
        consumers = emptyList()
    }

    /**
     * The Karoo's saved sensors are read only while somebody needs them: the engine (Hybrid
     * preconditions) or an open Homewind Karoo page. Call with [lock] held after either changed.
     */
    private fun syncSavedLocked() {
        val k = karoo
        val want = k != null && _karooConnected.value && (engine != null || sensorWatchers.isNotEmpty())
        if (want && savedConsumer == null) {
            savedConsumer = k!!.addConsumer<SavedDevices> { event ->
                sensors.saved = event.devices.map { d ->
                    val types = d.supportedDataTypes
                    SavedSensor(
                        name = d.name,
                        enabled = d.enabled,
                        hr = DataType.Type.HEART_RATE in types,
                        power = DataType.Type.POWER in types,
                        cadence = DataType.Type.CADENCE in types || DataType.Source.CADENCE in types,
                    )
                }
            }
        } else if (!want && savedConsumer != null) {
            val id = savedConsumer
            if (k != null && id != null) runCatching { k.removeConsumer(id) }
            savedConsumer = null
        }
    }

    /** A page shows the Karoo's sensors: the saved list is read until [unwatchSensors]. */
    fun watchSensors(key: String) {
        try {
            synchronized(lock) {
                sensorWatchers.add(key)
                syncSavedLocked()
            }
        } catch (e: Exception) {
            Log.e(TAG, "saved sensors: watch failed", e)
        }
    }

    fun unwatchSensors(key: String) {
        try {
            synchronized(lock) {
                sensorWatchers.remove(key)
                syncSavedLocked()
            }
        } catch (e: Exception) {
            Log.e(TAG, "saved sensors: unwatch failed", e)
        }
    }

    /** The "Sensors" lines of the Homewind Karoo page: kind, text, and whether something is missing. Cadence only when there is one. */
    fun sensorRows(): List<Triple<SensorKind, String, Boolean>> {
        val saved = sensors.saved
        val live = recording && running
        return SensorKind.entries.mapNotNull { kind ->
            val streaming = live && when (kind) {
                SensorKind.HR -> sensors.hr.streaming
                SensorKind.POWER -> sensors.pw.streaming
                SensorKind.CADENCE -> sensors.cad.streaming
            }
            if (kind == SensorKind.CADENCE && !streaming && SavedSensors.names(saved, kind).isNullOrEmpty()) return@mapNotNull null
            val (text, missing) = SavedSensors.row(saved, kind, streaming)
            Triple(kind, text, missing)
        }
    }

    private fun stream(k: KarooSystemService, type: String, field: String, set: (SensorReading) -> Unit): String {
        // Interval between Streaming events, logged once a minute (maintainer test: stream rate).
        val stats = StreamStats(type.removePrefix("TYPE_").removeSuffix("_ID"))
        return k.addConsumer<OnStreamState>(OnStreamState.StartStreaming(type)) { event ->
            if (event.state is StreamState.Streaming) stats.event(SystemClock.elapsedRealtime())?.let { LightLog.d(it) } else stats.reset()
            set(
                when (val s = event.state) {
                    // Stamped with the engine's clock: a stream that stops delivering counts as lost after a few seconds.
                    is StreamState.Streaming -> SensorReading(
                        StreamStatus.STREAMING,
                        (s.dataPoint.values[field] ?: s.dataPoint.singleValue)?.takeIf { it.isFinite() }?.roundToInt(),
                        SystemClock.elapsedRealtime(),
                    )
                    is StreamState.Searching -> SensorReading(StreamStatus.SEARCHING, atMs = SystemClock.elapsedRealtime())
                    is StreamState.NotAvailable -> SensorReading(StreamStatus.NOT_AVAILABLE, atMs = SystemClock.elapsedRealtime())
                    is StreamState.Idle -> SensorReading(StreamStatus.IDLE, atMs = SystemClock.elapsedRealtime())
                },
            )
        }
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
            ftpW = FanModeRules.ftpChoice(Prefs.lightFtp(app).value, _profile.value?.ftp),
        )

        override fun setRange(range: HrRange) = Prefs.setLightRange(app, range)
        override fun setMode(mode: FanMode) = Prefs.setLightFanMode(app, mode)
    }

    /** The current settings as the engine uses them. */
    fun settings(context: Context): LightSettings = PrefsStore(context.applicationContext).settings()

    /** Why Hybrid cannot run; with a running engine the sensors count too. */
    fun hybridBlock(context: Context): HybridBlock =
        synchronized(lock) { engine }?.hybridBlock() ?: LightActions.hybridBlock(settings(context), sensors)

    /** FTP the fan logic uses (100..500 W): the manual value, else the Karoo profile's; null when there is none. */
    fun ftpUsed(context: Context): Int? = FanModeRules.ftpUsed(settings(context).ftpW)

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

    private class FanSave(val app: Context, val brand: FanBrand, val fans: List<FanConfig?>, val baseline: List<FanConfig?>)

    /**
     * Saves of the Fans screen, one after the other; quick follow-ups (several taps) become one
     * save, which keeps the baseline of the first of them: the list the store still holds.
     */
    private val saves = SaveCoalescer<FanSave>(
        scope,
        merge = { waiting, newer -> if (waiting.brand == newer.brand) FanSave(newer.app, newer.brand, newer.fans, waiting.baseline) else newer },
    ) { s ->
        // An address the engine found meanwhile is kept unless these changes touched it (reads the store: off the main thread).
        val now = FanStore.load(s.app)
        val merged = if (now.brand == s.brand) FanDrivers.mergeFoundIps(s.fans, s.baseline, now.fans) else s.fans
        lastStored = merged
        saveFans(s.app, s.brand, merged)
    }
    @Volatile private var lastStored: List<FanConfig?> = emptyList()

    /**
     * [saveFans] that outlives the screen it was started from: a change made just before the Fans
     * screen closes is still written. [baseline]: the list the change was made from. [done] is
     * called on the main thread with the result and the list that was stored.
     */
    fun saveFansDetached(context: Context, brand: FanBrand, fans: List<FanConfig?>, baseline: List<FanConfig?>, done: (Boolean, List<FanConfig?>) -> Unit) {
        val item = FanSave(context.applicationContext, brand, fans, baseline)
        saves.submit(item) { ok ->
            val stored = lastStored // the save that covered this change
            android.os.Handler(android.os.Looper.getMainLooper()).post { done(ok, stored) }
        }
    }

    /**
     * Save of the fan setup: brand and list in one commit, then the running engine gets a driver
     * for the new list. Fans that stay in the list keep running: there is no OFF round for them,
     * the new driver just gets the current target. Only fans that left the list or were switched
     * off in it get an OFF (owed, with retries). False when the write failed.
     */
    suspend fun saveFans(context: Context, brand: FanBrand, fans: List<FanConfig?>): Boolean = withContext(dispatcher) {
        val app = context.applicationContext
        init(app)
        setupIo.withLock {
            if (!FanStore.save(app, brand, fans)) return@withLock false
            val (e, old, oldConfig) = synchronized(lock) { Triple(engine, driver, driverConfig) }
            if (e != null) {
                val wereOn = e.fansMaybeOn
                // Pause: no commands reach the old driver from here on.
                e.setDriver(null, emptySet())
                e.drain()
                old?.stop()
                val gone = oldConfig?.let { FanStore.Stored(it.brand, FanDrivers.removed(it.brand, it.fans, brand, fans)) }
                if (wereOn && gone != null && gone.driven.isNotEmpty()) {
                    LightLog.d("OFF to ${gone.driven.size} fan(s) that left the list")
                    scope.launch { owedOff(app, null, gone, clearFlag = false) }
                }
                val config = FanStore.load(app)
                val d = buildDriver(app, config)
                synchronized(lock) {
                    if (engine === e) {
                        driver = d?.first
                        driverConfig = config.takeIf { d != null }
                        e.setDriver(d?.first, d?.second.orEmpty())
                        // Fans that stayed keep running: with a target they get it again (no gap), without one they go off.
                        if (wereOn && d != null) e.assumeFansRunning()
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
