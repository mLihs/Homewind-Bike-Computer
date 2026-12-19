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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.abs
import kotlin.math.atan2

/**
 * Steering with the Karoo (beta): the bar angle from the game rotation vector holds the OBC
 * steer keys 0x18 / 0x19 in the connected app (MyWhoosh).
 *
 * Runs only while the steering switch is on, Virtual Shifting is on and an app is connected;
 * otherwise the sensor is off. Sensor events come on their own thread; every key change goes
 * through [keys] (a FIFO mutex around the sends), so frames never interleave and a release
 * can never be overtaken by an older press.
 */
object SteerRuntime : SensorEventListener {
    private val lock = Any()
    @Volatile private var attached = false
    private var sm: SensorManager? = null

    // Guarded by lock.
    private var thread: HandlerThread? = null
    private val logic = SteerLogic()
    private var lastDir = SteerDir.NONE
    /** Rises on every sensor start and stop; a key change from an older session is dropped. */
    private var session = 0L
    private val r = FloatArray(9)
    private val v4 = FloatArray(4)

    /** Serialises key frames; [held] and [blocked] only change inside it. */
    private val keys = Mutex()
    private var held = SteerDir.NONE

    /** True while [held] is a field tap's key (not the bar's); inside [keys] only. */
    private var tapOwns = false

    /** Set by [releaseNow] (direct mode stopping); no new press until the sensor starts again. */
    private var blocked = false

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
                steer && shifting && s.kind == ShiftState.Kind.APP
            }.distinctUntilChanged().collect { on -> if (on) startSensor() else stopSensor() }
        }
        // An app joined (reconnect while the old socket is still open): it never saw the held key.
        ShiftRuntime.scope.launch {
            ShiftRuntime.connects.collect {
                keys.withLock {
                    if (held != SteerDir.NONE) {
                        ShiftRuntime.sendFrame(ObcFrames.steer(held, pressed = true))
                        ShiftLog.d("steer: $held pressed again for a new app")
                    }
                }
            }
        }
    }

    /** The current bar position becomes straight (settings button). */
    fun setStraight() {
        synchronized(lock) {
            logic.setStraight()
            lastDir = SteerDir.NONE
            if (thread != null) _status.value = Status(true, 0.0, SteerDir.NONE)
        }
        ShiftRuntime.scope.launch { apply(SteerDir.NONE) }
    }

    /**
     * Steer key from the field: held [TAP_HOLD_MS] like a long press (MyWhoosh turns at the next
     * junction). Skipped while the bar holds a steer key; live steering waits until it is done.
     */
    fun tapSteer(dir: SteerDir) {
        if (dir == SteerDir.NONE) return
        // One tap at a time; taps during a tap are dropped, they do not queue up.
        if (!tapBusy.compareAndSet(false, true)) return
        ShiftRuntime.scope.launch {
            try {
                // Press under the lock, as the held key: releaseNow, a new app's re-press and
                // the bar all see it. The lock is not held during the hold time.
                val pressed = keys.withLock {
                    when {
                        blocked || ShiftRuntime.state.value.kind != ShiftState.Kind.APP -> {
                            ShiftRuntime.notifyNoApp()
                            false
                        }
                        held != SteerDir.NONE -> {
                            ShiftLog.d("steer key $dir skipped: bar holds $held")
                            false
                        }
                        else -> {
                            ShiftRuntime.sendFrame(ObcFrames.steer(dir, pressed = true))
                            held = dir
                            tapOwns = true
                            true
                        }
                    }
                }
                if (!pressed) return@launch
                delay(TAP_HOLD_MS)
                keys.withLock {
                    // Still the tap's key (not released or taken over by the bar): let go.
                    if (tapOwns && held == dir) release()
                }
                ShiftLog.d("steer key $dir held $TAP_HOLD_MS ms")
            } finally {
                tapBusy.set(false)
            }
        }
    }

    private val tapBusy = java.util.concurrent.atomic.AtomicBoolean(false)

    /** BikeControl holds a steer key tap for 800 ms (own capture, 2026-12-10). */
    private const val TAP_HOLD_MS = 800L

    /** Direct mode starts again: steer keys may press again (cleared by [releaseNow]). */
    suspend fun unblock() {
        keys.withLock { blocked = false }
    }

    /** Direct mode is about to stop: let go of a held key while the app is still connected. */
    suspend fun releaseNow() {
        keys.withLock {
            blocked = true
            release()
        }
    }

    fun available(context: Context): Boolean =
        context.getSystemService(SensorManager::class.java)?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR) != null

    private suspend fun startSensor() {
        val sensor = sm?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
        if (sensor == null) {
            ShiftLog.d("steer: no game rotation vector")
            return
        }
        keys.withLock { blocked = false }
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
        apply(SteerDir.NONE)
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
        }
        if (changed != null) ShiftRuntime.scope.launch { apply(changed, sess) }
    }

    override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit

    /** Lets go of the held key and presses [dir]. */
    private suspend fun apply(dir: SteerDir, from: Long? = null) {
        keys.withLock {
            // A press queued before the sensor stopped must not go out after the final release,
            // nor in a later session.
            val (running, current) = synchronized(lock) { (thread != null) to session }
            if (from != null && from != current) return@withLock
            val target = if (!running || blocked) SteerDir.NONE else dir
            // The bar decides from here on, also when it keeps the tap's key.
            tapOwns = false
            if (target == held) return@withLock
            release()
            if (target != SteerDir.NONE) {
                ShiftRuntime.sendFrame(ObcFrames.steer(target, pressed = true))
                held = target
                ShiftLog.d("steer: $target pressed")
            }
        }
    }

    /** Inside [keys] only. */
    private suspend fun release() {
        if (held == SteerDir.NONE) return
        ShiftRuntime.sendFrame(ObcFrames.steer(held, pressed = false))
        ShiftLog.d("steer: $held released")
        held = SteerDir.NONE
        tapOwns = false
    }
}
