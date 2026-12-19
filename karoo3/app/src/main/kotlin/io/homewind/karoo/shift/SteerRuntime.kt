// Written from the OpenBikeControl specification (MIT) and Homewind captures; contains no third-party implementation code.
package io.homewind.karoo.shift

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import io.homewind.karoo.Prefs
import io.homewind.ridecontrol.core.RideResult
import io.homewind.ridecontrol.core.RideState
import io.homewind.ridecontrol.core.SteerDir
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.math.atan2

/**
 * Steering with the Karoo (beta): the bar angle from the game rotation vector presses the OBC
 * steer keys 0x18 / 0x19 in the connected app (MyWhoosh). OBC keys are on/off only, so a stronger
 * angle means a longer press per period ([SteerPulse]): short pulses from the press angle (slow
 * turn), held from the full angle (full turn). All values: [SteerTuning].
 *
 * Runs only while the steering switch is on, Virtual Shifting is on and an app is connected;
 * otherwise the sensor is off. Sensor events come on their own thread; every bar change goes
 * through [keys] (a FIFO mutex around the session check and the call), so changes keep their
 * order and a change from a stopped sensor session never goes out.
 *
 * The key itself is held by the ride control target ([ShiftRuntime.steer] / [ShiftRuntime.turn]):
 * it presses it for an app that connects while another stays connected, lets the bar take over a
 * field key's press, and releases a held key on stop. When the last app
 * goes (Wi-Fi off, app closed) the sensor stops and lets go; the bar presses again once it is back.
 */
object SteerRuntime : SensorEventListener {
    private val lock = Any()
    @Volatile private var attached = false
    private var sm: SensorManager? = null

    // Guarded by lock.
    private var thread: HandlerThread? = null
    // Deadband = press threshold: "straight" follows a small offset (sensor step, trainer turned on
    // the mat) whenever no key is held, so the margin to a false press stays the full 4°.
    private val logic = SteerLogic(
        pressDeg = SteerTuning.BAR_PRESS_DEG,
        releaseDeg = SteerTuning.BAR_RELEASE_DEG,
        deadbandDeg = SteerTuning.BAR_RECENTRE_DEG,
    )
    private val pulse = SteerPulse()
    private var lastDir = SteerDir.NONE
    /** Rises on every sensor start and stop; a key change from an older session is dropped. */
    private var session = 0L
    private val r = FloatArray(9)
    private val v4 = FloatArray(4)

    /** Serialises key calls (session check and call), in the order they were made. */
    private val keys = Mutex()

    /** Serialises bar direction changes: the running pulse loop ends before the next one starts. */
    private val control = Mutex()
    private var pulseJob: Job? = null   // inside control only

    // Field key sequence (guarded by tapLock).
    private val tapLock = Any()
    private var tapDir = SteerDir.NONE
    private var tapLeft = 0
    private var tapJob: Job? = null
    private var tapGen = 0L             // rises on every tap
    private val tapWake = Channel<Unit>(Channel.CONFLATED)

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    data class Status(val running: Boolean = false, val angle: Double = 0.0, val dir: SteerDir = SteerDir.NONE)

    fun attach(context: Context) {
        val ctx = context.applicationContext
        synchronized(lock) {
            if (attached) return
            attached = true
        }
        sm = ctx.getSystemService(SensorManager::class.java)
        ShiftRuntime.scope.launch {
            combine(Prefs.steering(ctx), Prefs.virtualShifting(ctx), ShiftRuntime.state) { steer, shifting, s ->
                steer && shifting && s.kind == RideState.Kind.APP
            }.distinctUntilChanged().collect { on -> if (on) startSensor() else stopSensor() }
        }
    }

    /** The current bar position becomes straight (settings button). */
    fun setStraight() {
        synchronized(lock) {
            logic.setStraight()
            lastDir = SteerDir.NONE
            if (thread != null) _status.value = Status(true, 0.0, SteerDir.NONE)
            // Launched under the lock: bar changes reach barTo() in the order lastDir took them.
            ShiftRuntime.scope.launch { barTo(SteerDir.NONE, null) }
        }
    }

    /**
     * Steer key from the field: [TAP_COUNT] presses of [TAP_HOLD_MS] with [TAP_GAP_MS] between
     * (MyWhoosh turns at the next junction, or steers a bit). A new tap ends the running sequence
     * after its current press (at most [TAP_HOLD_MS] later) and starts [TAP_COUNT] presses in the
     * tapped direction. The bar has priority: while it holds a key the sequence stops.
     *
     * The data field only reports a finished tap (RemoteViews), not press and release, so the key
     * cannot follow the finger.
     */
    fun tapSteer(dir: SteerDir) {
        if (dir == SteerDir.NONE) return
        synchronized(tapLock) {
            tapDir = dir
            tapLeft = TAP_COUNT
            tapGen++
            if (tapJob?.isActive == true) {
                tapWake.trySend(Unit) // skip the pause after the current press
                ShiftLog.d("steer key $dir: restart")
                return
            }
            ShiftLog.d("steer key $dir: ${TAP_COUNT}x $TAP_HOLD_MS ms")
            tapWake.tryReceive() // no wake left over from an earlier sequence
            tapJob = ShiftRuntime.scope.launch { tapLoop() }
        }
    }

    private suspend fun tapLoop() {
        var seen = -1L
        while (true) {
            val (dir, gen) = synchronized(tapLock) {
                if (tapLeft <= 0) {
                    tapJob = null
                    return
                }
                tapLeft--
                tapDir to tapGen
            }
            if (gen != seen) {
                // A new tap is honoured from here: its wake signal is used up.
                if (seen >= 0) tapWake.tryReceive()
                seen = gen
            }
            val stop: String? = if (synchronized(lock) { lastDir } != SteerDir.NONE) {
                "bar holds a key"
            } else {
                when (val r = ShiftRuntime.turn(dir, TAP_HOLD_MS)) {
                    RideResult.SENT -> null
                    RideResult.FAILED -> "bar holds a key, or not sent"
                    RideResult.NO_APP, RideResult.OFF -> {
                        ShiftRuntime.notifySteer(r)
                        r.name
                    }
                }
            }
            if (stop != null) {
                // Ends only if no tap came meanwhile; a new tap starts its own presses.
                val ended = synchronized(tapLock) {
                    if (tapGen != gen) {
                        false
                    } else {
                        tapLeft = 0
                        tapJob = null
                        true
                    }
                }
                if (ended) {
                    ShiftLog.d("steer key $dir stopped: $stop")
                    return
                }
                continue
            }
            withTimeoutOrNull(TAP_GAP_MS) { tapWake.receive() }
        }
    }

    private const val TAP_COUNT = SteerTuning.TAP_COUNT
    private const val TAP_HOLD_MS = SteerTuning.TAP_HOLD_MS
    private const val TAP_GAP_MS = SteerTuning.TAP_GAP_MS

    fun available(context: Context): Boolean =
        context.getSystemService(SensorManager::class.java)?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR) != null

    private suspend fun startSensor() {
        val sensor = sm?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
        if (sensor == null) {
            ShiftLog.d("steer: no game rotation vector")
            return
        }
        synchronized(lock) {
            if (thread != null) return
            logic.reset()
            lastDir = SteerDir.NONE
            session++
            val t = HandlerThread("homewind-steer").also { it.start() }
            thread = t // before registering: the first event may come at once
            if (sm?.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME, Handler(t.looper)) != true) {
                thread = null
                t.quitSafely()
                ShiftLog.d("steer: sensor registration failed")
                return
            }
            _status.value = Status(running = true)
        }
        ShiftLog.d("steer: sensor on")
    }

    private suspend fun stopSensor() {
        synchronized(lock) {
            val t = thread ?: return@synchronized
            sm?.unregisterListener(this)
            t.quitSafely()
            thread = null
            session++
            lastDir = SteerDir.NONE
            _status.value = Status()
            ShiftLog.d("steer: sensor off")
        }
        barTo(SteerDir.NONE, null)
    }

    override fun onSensorChanged(event: SensorEvent) {
        val changed: SteerDir?
        val sess: Long
        synchronized(lock) {
            if (thread == null) return
            val values = if (event.values.size > 4) event.values.copyInto(v4, 0, 0, 4) else event.values
            SensorManager.getRotationMatrixFromVector(r, values)
            // Device x axis (left to right across the screen) in the horizontal plane.
            val heading = Math.toDegrees(atan2(r[3].toDouble(), r[0].toDouble()))
            // Sensor time (ns): correct spacing even when the sensor hub delivers in bursts.
            val dir = logic.update(heading, event.timestamp / 1_000_000)
            val angle = logic.angle
            val prev = _status.value
            if (prev.dir != dir || abs(prev.angle - angle) >= 0.5) _status.value = Status(true, angle, dir)
            changed = if (dir != lastDir) dir else null
            lastDir = dir
            sess = session
            // Launched under the lock: bar changes reach barTo() in the order lastDir took them.
            if (changed != null) ShiftRuntime.scope.launch { barTo(changed, sess) }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit

    /**
     * The bar changed direction: the running pulse loop ends (its last call done), then NONE
     * lets go, LEFT / RIGHT start a new pulse loop. [from] = sensor session of the change.
     */
    private suspend fun barTo(dir: SteerDir, from: Long?) {
        control.withLock {
            pulseJob?.cancelAndJoin()
            pulseJob = null
            if (dir == SteerDir.NONE) {
                apply(SteerDir.NONE, from)
                ShiftLog.d("steer: straight")
            } else if (barCurrent(dir, from)) {
                ShiftLog.d("steer: $dir")
                pulseJob = ShiftRuntime.scope.launch { pulseLoop(dir, from) }
            }
        }
    }

    /** Presses [dir] for [SteerPulse.onMs] of each period, from the current angle; held at full angle. */
    private suspend fun pulseLoop(dir: SteerDir, from: Long?) {
        var pressed = false
        while (true) {
            if (!barCurrent(dir, from)) {
                // The bar moved on or the sensor stopped without a barTo() for it: let go, end.
                if (pressed) withContext(NonCancellable) { apply(SteerDir.NONE) }
                return
            }
            val on = pulse.onMs(synchronized(lock) { logic.angle })
            if (!pressed) {
                withContext(NonCancellable) { apply(dir, from) }
                pressed = true
            }
            if (on >= pulse.periodMs) {
                delay(pulse.periodMs) // full angle: stays pressed
            } else {
                delay(on)
                withContext(NonCancellable) { apply(SteerDir.NONE, from) }
                pressed = false
                delay(pulse.periodMs - on)
            }
        }
    }

    /** [dir] is still the bar's direction in a running sensor session ([from], null = any). */
    private fun barCurrent(dir: SteerDir, from: Long?): Boolean = synchronized(lock) {
        thread != null && lastDir == dir && (from == null || from == session)
    }

    /** Hands a direction to the target (NONE lets go). */
    private suspend fun apply(dir: SteerDir, from: Long? = null) {
        keys.withLock {
            // A press queued before the sensor stopped must not go out after the final release,
            // nor in a later session.
            val (running, current) = synchronized(lock) { (thread != null) to session }
            if (from != null && from != current) return@withLock
            val target = if (running) dir else SteerDir.NONE
            val r = ShiftRuntime.steer(target)
            if (r != RideResult.SENT) ShiftLog.d("steer: $target $r")
        }
    }
}
