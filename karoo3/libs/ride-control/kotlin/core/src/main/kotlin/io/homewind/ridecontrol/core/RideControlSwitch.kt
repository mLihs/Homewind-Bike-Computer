// Written from the protocol description in this repository and own captures; contains no third-party implementation code.
package io.homewind.ridecontrol.core

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Holds the selected target and forwards commands to it. Thread-safe.
 *
 * - Commands run concurrently (a shift does not wait for an 800 ms turn), but are
 *   ordered against the switch-over: once select() has replaced the target, no new
 *   command reaches the old one, and select() waits until the commands already
 *   running on the old one are done before it calls the old one's releaseAll().
 * - The blocking parts of select() (start of the new target, release and stop of
 *   the old one) run outside the command lock, so commands to the current target
 *   do not wait for them. select() calls are serialised among themselves.
 * - If the new target's start() throws, nothing changes: the old target stays
 *   selected and the exception is passed on.
 * - The last steer() state (direction and strength) is carried over: the old target releases its
 *   key, then the new target gets steer(last, lastStrength) once (after select() has started it).
 *   turn() is not. A held brake ([setBrake]) is carried over the same way.
 * - Never call the switch (or a target) from a target's own internal thread, such as
 *   the Zwift transport thread (e.g. from a log callback).
 */
class RideControlSwitch(initial: RideTarget? = null) {
    private val lock = Any()                         // short sections only, never across a suspension
    private val selectLock = Mutex()
    /** Orders "set lastSteer + dispatch" (steer, releaseAll) against "read lastSteer + re-apply" (select). */
    private val steerLock = Mutex()
    private val inFlight = HashMap<RideTarget, Int>() // guarded by lock

    @Volatile var current: RideTarget? = initial
        private set

    /** The last steer() direction given through the switch (NONE after releaseAll()). */
    @Volatile var lastSteer: SteerDir = SteerDir.NONE
        private set

    /** The strength of the last steer() (1.0 for steer(dir) and after releaseAll()). */
    @Volatile var lastStrength: Double = 1.0
        private set

    /** Orders "set lastBrake + dispatch" against "read lastBrake + re-apply" (select). */
    private val brakeLock = Mutex()

    /** The last setBrake() percent given through the switch (0 after releaseAll()). */
    @Volatile var lastBrake: Int = 0
        private set

    suspend fun select(target: RideTarget?, stopOld: Boolean = false, startNew: Boolean = true) {
        selectLock.withLock {
            if (current === target) return
            if (target != null && startNew) target.start()   // may throw: nothing changed yet
            val old = synchronized(lock) { current.also { current = target } }
            if (old != null) {
                while (synchronized(lock) { inFlight[old] ?: 0 } > 0) delay(2)
                old.releaseAll()
                if (stopOld) old.stop()
            }
            if (target != null) steerLock.withLock {
                val last = lastSteer
                val strength = lastStrength
                if (last != SteerDir.NONE) withCurrent(Unit) {
                    if (it === target) { if (strength >= 1.0) it.steer(last) else it.steer(last, strength) }
                }
            }
            if (target != null) brakeLock.withLock {
                val percent = lastBrake
                if (percent > 0) withCurrent(Unit) { if (it === target) it.setBrake(percent) }
            }
        }
    }

    private suspend fun <T> withCurrent(default: T, block: suspend (RideTarget) -> T): T {
        val t = synchronized(lock) {
            current?.also { inFlight[it] = (inFlight[it] ?: 0) + 1 }
        } ?: return default
        try {
            return block(t)
        } finally {
            synchronized(lock) {
                val n = (inFlight[t] ?: 1) - 1
                if (n <= 0) inFlight.remove(t) else inFlight[t] = n
            }
        }
    }

    val state: RideState get() = current?.state?.value ?: RideState.OFF

    fun supports(c: Command) = current?.supports(c) ?: false
    suspend fun shift(dir: ShiftDir) = withCurrent(RideResult.OFF) { it.shift(dir) }
    suspend fun steer(dir: SteerDir): RideResult = steerLock.withLock {
        lastSteer = dir
        lastStrength = 1.0
        withCurrent(RideResult.OFF) { it.steer(dir) }
    }
    suspend fun steer(dir: SteerDir, strength: Double): RideResult = steerLock.withLock {
        val s = RideTarget.steerStrength(strength)
        lastSteer = dir
        lastStrength = s
        withCurrent(RideResult.OFF) { it.steer(dir, s) }
    }
    suspend fun turn(dir: SteerDir, holdMs: Long = RideTarget.TURN_HOLD_MS) = withCurrent(RideResult.OFF) { it.turn(dir, holdMs) }
    suspend fun setBrake(percent: Int): RideResult = brakeLock.withLock {
        val p = percent.coerceIn(0, 100)
        lastBrake = p
        withCurrent(RideResult.OFF) { it.setBrake(p) }
    }
    suspend fun nav(dir: NavDir) = withCurrent(RideResult.OFF) { it.nav(dir) }
    suspend fun select() = withCurrent(RideResult.OFF) { it.select() }
    suspend fun back() = withCurrent(RideResult.OFF) { it.back() }
    suspend fun releaseAll() = steerLock.withLock {
        brakeLock.withLock {
            lastSteer = SteerDir.NONE
            lastStrength = 1.0
            lastBrake = 0
            withCurrent(Unit) { it.releaseAll() }
        }
    }
}
