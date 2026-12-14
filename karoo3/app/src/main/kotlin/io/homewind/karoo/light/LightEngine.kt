package io.homewind.karoo.light

import io.homewind.karoo.core.FanDot
import io.homewind.karoo.core.FanMode
import io.homewind.karoo.core.HomewindState
import io.homewind.karoo.core.HrStep
import io.homewind.karoo.core.Link
import io.homewind.karoo.core.LocalSource
import io.homewind.karoo.core.Sensor
import io.homewind.karoo.core.SensorType
import io.homewind.karoo.light.fan.FAN_SLOTS
import io.homewind.karoo.light.fan.FanDriver
import io.homewind.karoo.light.logic.FanCommand
import io.homewind.karoo.light.logic.FanConst
import io.homewind.karoo.light.logic.FanControl
import io.homewind.karoo.light.logic.FanModeReason
import io.homewind.karoo.light.logic.FanModeRules
import io.homewind.karoo.light.logic.FanSettings
import io.homewind.karoo.light.logic.FanStatus
import io.homewind.karoo.light.logic.HrRange
import io.homewind.karoo.light.logic.HybridBlock
import io.homewind.karoo.light.logic.StopRamp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs

/** State of one Karoo data stream. */
enum class StreamStatus { UNKNOWN, STREAMING, SEARCHING, NOT_AVAILABLE, IDLE }

/** Latest value of a sensor stream of the Karoo. */
data class SensorReading(
    val status: StreamStatus = StreamStatus.UNKNOWN,
    val value: Int? = null,
    /** When the stream event arrived, on the engine's clock. */
    val atMs: Long = 0L,
) {
    val streaming: Boolean get() = status == StreamStatus.STREAMING && value != null

    /** Streaming, and (backstop) the last event is not older than [LightEngine.STREAM_STALE_MS]. */
    fun live(nowMs: Long): Boolean = streaming && nowMs - atMs <= LightEngine.STREAM_STALE_MS

    /** A source is set up on the Karoo; null while no stream state arrived yet. */
    val present: Boolean? get() = when (status) {
        StreamStatus.UNKNOWN -> null
        StreamStatus.NOT_AVAILABLE -> false
        else -> true
    }
}

/** The sensors paired on the Karoo, read through karoo-ext streams. */
interface LightSensors {
    fun heartRate(): SensorReading
    fun power(): SensorReading
    fun cadence(): SensorReading

    /** A heart-rate source is set up on the Karoo (saved and enabled; it need not be connected). Null = not known. */
    fun hrConfigured(): Boolean? = null

    /** A power source (power meter or trainer) is set up on the Karoo. Null = not known. */
    fun powerConfigured(): Boolean? = null
}

/** The stored Light settings. [ftpW]: the FTP to use, the manual value or else the Karoo profile's (null or 0 = none). */
data class LightSettings(
    val mode: FanMode = FanMode.PURE,
    val range: HrRange = HrRange.DEFAULT,
    val cooldown: Int = 0,
    val ftpW: Int? = null,
)

interface LightSettingsStore {
    fun settings(): LightSettings
    fun setRange(range: HrRange)
    fun setMode(mode: FanMode)
}

/** Plus, minus and mode on the stored settings; the same rules with and without a running engine. */
object LightActions {
    /**
     * Whether Hybrid can be chosen: by what is set up on the Karoo, not by what streams right now
     * (streams only run in a ride). [sensors] null: the sensor preconditions are not checked.
     * In a ride a source that does not deliver makes Hybrid run as Smart ([LightEngine.tick]).
     */
    fun hybridBlock(s: LightSettings, sensors: LightSensors?): HybridBlock =
        FanModeRules.hybridBlock(s.range, s.ftpW, sensors?.hrConfigured(), sensors?.powerConfigured())

    fun step(store: LightSettingsStore, direction: HrStep.Direction) {
        val steps = if (direction == HrStep.Direction.PLUS) -1 else 1
        store.settings().range.shifted(steps)?.let { store.setRange(it) }
    }

    fun cycleMode(store: LightSettingsStore, sensors: LightSensors?) {
        val s = store.settings()
        store.setMode(FanModeRules.nextMode(s.mode, hybridBlock(s, sensors)))
    }
}

/**
 * Homewind Light: the Karoo controls the fans. One [tick] per second reads the Karoo's sensors,
 * runs the Homewind fan logic ([FanControl]) and hands its commands to the fan driver; the
 * result is a [HomewindState] like the one a Homewind device reports, so the fields render it
 * unchanged.
 *
 * The fans are controlled only while a ride is recorded (or paused) and the rider's switch is on
 * (decisions 2026-12-12 afternoon); an open field or settings screen only shows the status.
 * When the ride ends the fans cool down to their minimum and go off (stop ramp); switching
 * off is at once. Commands go out only while Wi-Fi is up; the last one waits for Wi-Fi.
 *
 * [scope]: where fan commands are sent (the engine's own dispatcher); cancelled by the owner.
 */
class LightEngine(
    private val sensors: LightSensors,
    private val store: LightSettingsStore,
    private val wifiUp: () -> Boolean,
    private val scope: CoroutineScope,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val listener: Listener = object : Listener {},
    /** A ride is being recorded (or paused). The fans are only controlled then. */
    private val riding: () -> Boolean = { true },
    /** The rider's on/off switch for fan control ([FanSwitch]). */
    private val switchOn: () -> Boolean = { true },
) : LocalSource {
    interface Listener {
        /** Every driven fan became unreachable (was not so before). */
        fun onAllFansLost() {}

        /** The stop ramp ended and the OFF command was handed to the fans. */
        fun onRampDone() {}
    }

    private val lock = Any()
    private val control = FanControl()
    private var hadHr = false
    private var status = FanStatus()
    private var state = HomewindState()
    private var link = Link.CONNECTING

    private var driver: FanDriver? = null
    private var driven: Set<Int> = emptySet()
    private var allLost = false

    private var reconcileAtMs: Long? = null

    // Stop ramp
    private var ramp: StopRamp? = null
    private var rampPct = 0
    private var rampSentMs = 0L

    /** The stop ramp ended: the fans stay off and the logic does not run until the next ride. */
    private var stopped = false
    private var wasRiding = false
    private var wasActive = false

    // What the log last said, so every transition is logged once ([logChanges]).
    private var loggedSettings: LightSettings? = null
    private var loggedRunsAs: String? = null
    private var loggedNoHr = false
    private var loggedWifi: Boolean? = null

    // Commands on their way to the fans
    private var unsent: FanCommand? = null // waits for Wi-Fi
    private var lastWifi = true
    private var seq = 0L
    @Volatile private var lastQueuedSeq = 0L

    /** False once an ON command went out and no later OFF was acknowledged by every fan. */
    @Volatile var offConfirmed: Boolean = true
        private set

    private class Sent(val command: FanCommand, val seq: Long, val driver: FanDriver)

    private val sendQueue = Channel<Sent>(Channel.CONFLATED)
    private val sending = Mutex()

    /** The driver commands may go to; a command queued for another one is dropped. */
    @Volatile private var activeDriver: FanDriver? = null

    init {
        scope.launch {
            for (s in sendQueue) {
                sending.withLock {
                    if (s.driver !== activeDriver) return@withLock
                    val ok = try {
                        withTimeoutOrNull(APPLY_TIMEOUT_MS) { s.driver.apply(s.command.pct, s.command.on, s.command.force) } ?: false
                    } catch (e: CancellationException) {
                        // A driver that was stopped under the call: this command is lost, the sender goes on.
                        if (!currentCoroutineContext().isActive) throw e
                        false
                    } catch (e: Exception) {
                        LightLog.d("fan command failed: ${e.javaClass.simpleName}")
                        false
                    }
                    // Only the newest OFF counts: an ON queued meanwhile leaves the fans possibly running.
                    // Under the engine lock: an ON that the tick queues at this moment must win.
                    synchronized(lock) {
                        if (!s.command.on && ok && s.seq == lastQueuedSeq && unsent?.on != true) offConfirmed = true
                    }
                }
            }
        }
    }

    /** Waits until no command of this engine is on its way to a fan. */
    suspend fun drain() = sending.withLock { }

    /** The engine is done: no further command leaves it. */
    fun close() {
        activeDriver = null
        sendQueue.close()
    }

    /** The driver for the stored fans; [drivenSlots]: slots with a fan that is switched on in the setup. Null = no fans. */
    fun setDriver(newDriver: FanDriver?, drivenSlots: Set<Int>) = synchronized(lock) {
        driver = newDriver
        activeDriver = newDriver
        driven = if (newDriver == null) emptySet() else drivenSlots
        allLost = false
        // The new fans' state is unknown: start from "off" and send the target at the next tick.
        control.assumeSent(false, 0)
        control.sendSoon()
        unsent = null
    }

    /**
     * The fans may be running from before this engine (an OFF still owed, a restart of the
     * engine, a process death during a ride): if the logic has not switched them by itself
     * within [RECONCILE_MS], and its target is OFF, one forced OFF goes out.
     */
    fun assumeFansRunning() = synchronized(lock) {
        reconcileAtMs = clock() + RECONCILE_MS
        offConfirmed = false
    }

    val fansPresent: Boolean get() = synchronized(lock) { driver != null && driven.isNotEmpty() }

    /** The fans may be running from a command of this engine. */
    val fansMaybeOn: Boolean get() = !offConfirmed

    override fun tick(): HomewindState = synchronized(lock) {
        val now = clock()
        val s = store.settings()
        val ftp = FanModeRules.ftpUsed(s.ftpW)
        val hr = sensors.heartRate()
        val power = sensors.power()
        val cadence = sensors.cadence()

        // The latest value of each stream is sampled once a second. The stream state decides loss
        // (not Streaming = lost at once); a Streaming stream without any event for STREAM_STALE_MS
        // is lost as well: HR goes the fail-safe way, power turns stale (BIKE_STALE_MS later).
        val hrLive = hr.live(now)
        if (hrLive) {
            control.onHeartRate(hr.value!!)
            hadHr = true
        } else if (hadHr) {
            control.onHeartRateLost()
            hadHr = false
        }
        if (power.live(now)) control.onPower(power.value!!, now, ftp)
        if (cadence.live(now)) control.onCadence(cadence.value!!, now)

        val fanSettings = FanSettings(s.mode, s.range, ftp, s.cooldown, powerConfigured = power.present == true && ftp != null)
        val present = driver != null && driven.isNotEmpty()
        val wifi = wifiUp()
        // Fans are controlled only during a ride (recording or paused) and while the switch is on.
        val ride = riding()
        val active = ride && switchOn()
        if (ride && !wasRiding) {
            // A ride starts: normal control, from the cool-down's speed if one was running.
            val from = if (ramp != null) rampPct else 0
            if (ramp != null) LightLog.d("cool-down: cancelled by a new ride at $from %")
            ramp = null
            stopped = false
            control.resume(from > 0, from)
            LightLog.d("ride: started → " + if (active) "fan control on" else "fans stay off (switch OFF)")
        } else if (!ride && wasRiding && ramp == null && !stopped) {
            // The ride ended: cool down to the fan minimum, then off.
            startRamp(now, s)
            if (ramp == null) LightLog.d("ride: ended → fans are off")
        }
        if (wasActive && !active && ride) {
            // Switched off by the rider: off at once, no ramp.
            control.assumeSent(false, 0)
            if (!offConfirmed || status.targetOn) queue(FanCommand(false, 0, force = true))
        } else if (!wasActive && active && wasRiding) {
            control.resume(false, 0)
        }
        if (!switchOn() && ramp != null) {
            // Switched off during the cool-down after a ride: off at once as well.
            ramp = null
            rampPct = 0
            stopped = true
            control.assumeSent(false, 0)
            queue(FanCommand(false, 0, force = true))
            LightLog.d("cool-down: ended by the switch → OFF sent")
            listener.onRampDone()
        }
        wasRiding = ride
        wasActive = active

        val r = ramp
        if (stopped) {
            // After the stop ramp: nothing switches the fans on again, whatever the sensors say.
        } else if (r != null) {
            runRamp(r, now)
        } else {
            if (active) {
                val command = control.loop(now, fanSettings, present)
                if (command != null) {
                    queue(command)
                    reconcileAtMs = null // every fan gets this command; nothing is left from before
                }
            }
            val due = reconcileAtMs
            if (due != null && now >= due) {
                reconcileAtMs = null
                if (present && !(active && control.status(fanSettings).targetOn)) {
                    LightLog.d("fans may run from before and nothing calls for them: OFF")
                    queue(FanCommand(false, 0, force = true))
                }
            }
        }
        if (wifi && !lastWifi) driver?.retryNow()
        lastWifi = wifi
        flush(wifi)

        status = control.status(fanSettings)
        logChanges(s, ftp, wifi, active && r == null && !stopped, hr.value?.takeIf { hrLive })
        val dots = driver?.dots?.value ?: List(FAN_SLOTS) { FanDot.EMPTY }
        val lost = driven.isNotEmpty() && driven.all { dots.getOrNull(it) == FanDot.ERROR }
        if (lost && !allLost) listener.onAllFansLost()
        allLost = lost

        link = when {
            !wifi -> Link.WIFI_OFF
            !present -> Link.NO_FANS
            active && status.failsafe && r == null && !stopped -> Link.NO_HR
            else -> Link.CONNECTED
        }
        val on = if (stopped) false else if (r != null) rampPct > 0 else status.targetOn
        val pct = if (stopped) 0 else if (r != null) rampPct else status.targetPct
        state = HomewindState(
            hrMin = s.range.min,
            hrMax = s.range.max,
            heartRate = hr.value?.takeIf { hrLive },
            mode = s.mode,
            effective = status.effective,
            targetOn = on,
            targetPct = pct,
            ftpW = ftp,
            cooldown = s.cooldown,
            fans = dots,
            fansKnown = true,
            // The graph header reads the heart rate through the sensor list.
            sensors = listOf(Sensor("Karoo", SensorType.HR, hrLive, null)),
            limit = s.range.limit,
        )
        state
    }

    private fun runRamp(r: StopRamp, now: Long) {
        val pct = r.pctAt(now)
        if (pct == null) {
            ramp = null
            rampPct = 0
            stopped = true
            control.assumeSent(false, 0)
            queue(FanCommand(false, 0, force = true))
            LightLog.d("cool-down: finished → OFF sent")
            listener.onRampDone()
        } else if (now - rampSentMs >= FanConst.UPDATE_INTERVAL_MS && abs(pct - rampPct) >= FanConst.SPEED_DEADBAND_PCT) {
            rampSentMs = now
            rampPct = pct
            queue(FanCommand(true, pct))
        }
    }

    private fun queue(command: FanCommand) {
        unsent = command
        if (command.on) offConfirmed = false
    }

    /** Hands the newest command to the driver while Wi-Fi is up. */
    private fun flush(wifi: Boolean) {
        val command = unsent ?: return
        val d = driver
        if (d == null) {
            unsent = null
            return
        }
        if (!wifi) return
        unsent = null
        lastQueuedSeq = ++seq
        sendQueue.trySend(Sent(command, lastQueuedSeq, d))
    }

    /** The last state, with the stored range and mode as they are now (a plus, minus or mode press shows at once). */
    override fun state(): HomewindState = synchronized(lock) {
        val s = store.settings()
        state.copy(hrMin = s.range.min, hrMax = s.range.max, limit = s.range.limit, mode = s.mode)
    }

    override fun link(): Link = synchronized(lock) { link }

    override fun step(direction: HrStep.Direction) = LightActions.step(store, direction)

    override fun cycleMode() = LightActions.cycleMode(store, sensors)

    /** Why Hybrid cannot run right now, for the setup screen. */
    fun hybridBlock(): HybridBlock = LightActions.hybridBlock(store.settings(), sensors)

    private fun startRamp(now: Long, s: LightSettings) {
        if (!status.targetOn || driver == null) return
        ramp = StopRamp(now, status.targetPct, StopRamp.cooldownFor(s.mode, s.cooldown))
        rampPct = status.targetPct
        rampSentMs = now
        LightLog.d("ride: ended → cool-down from ${status.targetPct} %")
    }

    /**
     * One log line per change, never per tick: settings (mode, HR range, FTP, cooldown), what
     * really runs (Hybrid as Smart and back, with the reason), the heart-rate fail-safe and
     * Wi-Fi as the engine sees it. [controlling]: the logic runs (ride, switch on, no cool-down).
     */
    private fun logChanges(s: LightSettings, ftp: Int?, wifi: Boolean, controlling: Boolean, heartRate: Int?) {
        val now = s.copy(ftpW = ftp)
        val before = loggedSettings
        if (before == null) {
            LightLog.d("settings: ${describe(now)}")
        } else if (before != now) {
            if (before.mode != now.mode) LightLog.d("mode: ${before.mode.label} → ${now.mode.label}")
            if (before.range != now.range) LightLog.d("HR range: ${now.range.min}–${now.range.max} (was ${before.range.min}–${before.range.max})")
            if (before.ftpW != now.ftpW) LightLog.d("FTP: ${now.ftpW?.let { "$it W" } ?: "none"} (was ${before.ftpW?.let { "$it W" } ?: "none"})")
            if (before.cooldown != now.cooldown) LightLog.d("cooldown: ${FanModeRules.cooldownLabel(now.cooldown)} (was ${FanModeRules.cooldownLabel(before.cooldown)})")
        }
        loggedSettings = now

        // What really runs is only known while the logic runs. Said when the chosen mode runs as
        // another one (with the reason), and when it runs as itself again.
        val runsAs = if (controlling && status.effective != s.mode) {
            val why = when (status.reason) {
                FanModeReason.NO_POWER -> if (ftp == null) "no FTP" else "no power data"
                FanModeReason.SPAN_TOO_SMALL -> "HR range under 30 bpm"
                FanModeReason.NONE -> "no reason given"
            }
            "${s.mode.label} runs as ${status.effective.label} ($why)"
        } else {
            null
        }
        if (runsAs != loggedRunsAs) {
            if (runsAs != null) LightLog.d("mode: $runsAs")
            else if (controlling && loggedRunsAs?.startsWith(s.mode.label + " ") == true) LightLog.d("mode: ${s.mode.label} runs as ${s.mode.label} again")
        }
        loggedRunsAs = runsAs

        val noHr = controlling && status.failsafe
        if (noHr != loggedNoHr) LightLog.d(if (noHr) "HR: none → fans off (fail-safe)" else if (controlling) "HR: back" + (heartRate?.let { " ($it bpm)" } ?: "") else "HR: fail-safe ended (fan control not running)")
        loggedNoHr = noHr

        if (loggedWifi != null && loggedWifi != wifi) LightLog.d(if (wifi) "Wi-Fi: up → commands go out again" else "Wi-Fi: down → commands wait")
        loggedWifi = wifi
    }

    private fun describe(s: LightSettings) =
        "${s.mode.label}, HR ${s.range.min}–${s.range.max}, FTP ${s.ftpW?.let { "$it W" } ?: "none"}, cooldown ${FanModeRules.cooldownLabel(s.cooldown)}"

    /**
     * Nobody needs the engine any more (no ride, no field, no settings screen). True while the
     * cool-down after a ride still runs: the engine must stay alive for it. The ramp itself starts
     * when the ride ends, and only a new ride ends it early.
     */
    fun beginStop(): Boolean = synchronized(lock) { ramp != null }

    val stopping: Boolean get() = synchronized(lock) { ramp != null }

    /** The cool-down after a ride ended and no ride has started since. */
    val stoppedAfterRamp: Boolean get() = synchronized(lock) { stopped }

    /** A command that could not be sent because Wi-Fi is down. */
    val hasUnsent: Boolean get() = synchronized(lock) { unsent != null }

    companion object {
        const val APPLY_TIMEOUT_MS = 15_000L

        /** Time the sensors get to deliver before fans left running are switched off. */
        const val RECONCILE_MS = 5_000L

        /**
         * Backstop only: the Karoo's stream state (Searching, NotAvailable, Idle) decides when a
         * sensor is lost. A stream that still says Streaming but has delivered no event for this
         * long counts as lost too. karoo-ext does not promise an event while the value is
         * unchanged, so the limit comes from a measurement: in a 50-minute ride (2026-12-14, log
         * line "stream … interval" of [StreamStats]) heart rate arrived every 1.0 s (longest gap
         * 1.4 s), power and cadence every 1.0 to 1.1 s (longest gap 2.4 s). 10 s is more than
         * four times the longest gap seen.
         */
        const val STREAM_STALE_MS = 10_000L
    }
}

/** Switching the fans off outside the control loop: at a stop, and for an OFF that is still owed. */
object FanOff {
    /**
     * Sends OFF through [driver] until every fan acknowledged, for at most [windowMs]: the first
     * retry after [retryMs], then doubling up to [maxRetryMs]. Fans that do not answer are also
     * retried by the driver meanwhile. [abort] is asked before every retry (true = give up: the
     * fans are somebody else's now). True when all acknowledged.
     */
    suspend fun send(
        driver: FanDriver,
        windowMs: Long,
        retryMs: Long = 3_000L,
        maxRetryMs: Long = 30_000L,
        abort: () -> Boolean = { false },
    ): Boolean = withTimeoutOrNull(windowMs) {
        var force = true
        var wait = retryMs
        while (true) {
            if (driver.apply(0, false, force)) return@withTimeoutOrNull true
            force = false // fans that acknowledged need no second OFF
            delay(wait)
            if (abort()) return@withTimeoutOrNull false
            wait = (wait * 2).coerceAtMost(maxRetryMs)
            driver.retryNow()
        }
        @Suppress("UNREACHABLE_CODE")
        false
    } ?: false
}

/**
 * Measures how often a Karoo stream delivers events: one log line per minute with the number of
 * events and the shortest, average and longest interval. For the maintainer test (is an event
 * delivered while the value does not change?); [LightEngine.STREAM_STALE_MS] was set from it.
 */
class StreamStats(private val name: String, private val periodMs: Long = 60_000L) {
    private var last = 0L
    private var periodStart = 0L
    private var count = 0
    private var min = Long.MAX_VALUE
    private var max = 0L
    private var sum = 0L

    /** Notes an event at [nowMs]; returns the log line when a period is over, else null. */
    @Synchronized
    fun event(nowMs: Long): String? {
        if (periodStart == 0L) periodStart = nowMs
        if (last != 0L) {
            val d = nowMs - last
            count++
            sum += d
            if (d < min) min = d
            if (d > max) max = d
        }
        last = nowMs
        if (nowMs - periodStart < periodMs || count == 0) return null
        val line = "stream $name interval: $count intervals, min $min ms, avg ${sum / count} ms, max $max ms"
        periodStart = nowMs
        count = 0
        min = Long.MAX_VALUE
        max = 0L
        sum = 0L
        return line
    }

    @Synchronized
    fun reset() {
        last = 0L
        periodStart = 0L
        count = 0
        min = Long.MAX_VALUE
        max = 0L
        sum = 0L
    }
}

/**
 * The Karoo's ride state as log lines, one per change: recording started, paused, resumed,
 * ended. [first] call after a start says what was found.
 */
class RideLog {
    enum class Phase { IDLE, RECORDING, PAUSED }

    private var last: Phase? = null

    /** The line for [phase], or null when nothing changed. */
    fun line(phase: Phase): String? {
        val before = last
        last = phase
        return when {
            before == phase -> null
            before == null -> when (phase) {
                Phase.IDLE -> "ride: none (at start)"
                Phase.RECORDING -> "ride: recording (at start)"
                Phase.PAUSED -> "ride: paused (at start)"
            }
            phase == Phase.IDLE -> "ride: recording ended"
            phase == Phase.PAUSED -> "ride: paused"
            before == Phase.PAUSED -> "ride: resumed"
            else -> "ride: recording started"
        }
    }
}

/**
 * The one on/off switch of fan control (field "Fans on/off", bonus action). OFF: the fans go off
 * at once and stay off. ON: normal control, during a ride. Every new ride starts with ON, so a
 * switch left OFF cannot be forgotten.
 *
 * An OFF set during a ride is persisted ([saveOffInRide]) until that ride ends: if the process
 * dies and restarts while the ride is still recorded, the first ride state finds the marker and
 * the switch stays OFF instead of counting the restart as a new ride.
 */
class FanSwitch(
    /** True when the rider had switched OFF in a ride that had not ended when the process stopped. */
    private var loadOffInRide: () -> Boolean = { false },
    private var saveOffInRide: (Boolean) -> Unit = {},
) {
    private val _on = kotlinx.coroutines.flow.MutableStateFlow(true)
    val on: kotlinx.coroutines.flow.StateFlow<Boolean> get() = _on
    private var recording = false
    private var firstRideState = true

    /** Where the "OFF in this ride" marker lives; set before the first ride state arrives. */
    @Synchronized
    fun bind(load: () -> Boolean, save: (Boolean) -> Unit) {
        loadOffInRide = load
        saveOffInRide = save
    }

    /** Flips the switch; returns the new state. */
    @Synchronized
    fun toggle(): Boolean {
        _on.value = !_on.value
        saveOffInRide(!_on.value && recording)
        LightLog.d("fans switch: " + (if (_on.value) "ON" else "OFF") + (if (recording) "" else " (outside a ride)"))
        return _on.value
    }

    /**
     * Ride state from the Karoo: recording or paused = true. A ride that starts sets the switch
     * to ON; the first state after a process start that says "recording" with the marker set is
     * the same ride going on, and the switch stays OFF. The marker is cleared when the ride ends.
     */
    @Synchronized
    fun onRide(nowRecording: Boolean) {
        val first = firstRideState
        firstRideState = false
        if (nowRecording && !recording) {
            if (first && loadOffInRide()) {
                _on.value = false
                LightLog.d("fans switch: stays OFF (same ride after a restart)")
            } else {
                if (!_on.value) LightLog.d("fans switch: reset to ON (ride start)")
                _on.value = true
                saveOffInRide(false)
            }
        } else if (!nowRecording && (recording || first)) {
            saveOffInRide(false)
        }
        recording = nowRecording
    }
}

/**
 * Runs saves one after the other and merges saves that come in quick succession: while one
 * runs (or within [settleMs] of being asked), only the newest item is kept, and every caller
 * hears the result of the save that covered its item. [merge] makes the item to save from a
 * waiting one and the newer one that replaces it (default: the newer one as it is).
 */
class SaveCoalescer<T>(
    private val scope: CoroutineScope,
    private val settleMs: Long = 300L,
    private val merge: (waiting: T, newer: T) -> T = { _, newer -> newer },
    private val save: suspend (T) -> Boolean,
) {
    private class Pending<T>(val item: T, val done: List<(Boolean) -> Unit>)

    private val lock = Any()
    private var pending: Pending<T>? = null
    private var running = false

    fun submit(item: T, done: (Boolean) -> Unit = {}) {
        synchronized(lock) {
            val waiting = pending
            pending = Pending(if (waiting == null) item else merge(waiting.item, item), waiting?.done.orEmpty() + done)
            if (running) return
            running = true
        }
        scope.launch {
            while (true) {
                delay(settleMs) // quick follow-ups join this save
                val next = synchronized(lock) {
                    val p = pending
                    pending = null
                    if (p == null) running = false
                    p
                } ?: break
                val ok = try {
                    save(next.item)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    false
                }
                next.done.forEach { runCatching { it(ok) } }
            }
        }
    }
}
