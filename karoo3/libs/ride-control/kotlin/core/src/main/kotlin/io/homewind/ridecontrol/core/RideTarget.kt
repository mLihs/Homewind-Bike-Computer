// Written from the protocol description in this repository and own captures; contains no third-party implementation code.
//
// The common interface of both protocols (RIDE_CONTROL_LIB_SPEC.md section 1).
// Results and state are taken over from the Karoo app's ShiftTarget / ShiftResult /
// ShiftState (proven in the field), so its field texts and alerts work unchanged.
package io.homewind.ridecontrol.core

import kotlinx.coroutines.flow.StateFlow

enum class ShiftDir { UP, DOWN }

/** NONE = straight (no steer key held). */
enum class SteerDir { NONE, LEFT, RIGHT }

enum class NavDir { UP, DOWN, LEFT, RIGHT }

enum class Command { SHIFT_UP, SHIFT_DOWN, STEER_LEFT, STEER_RIGHT, NAV_UP, NAV_DOWN, NAV_LEFT, NAV_RIGHT, SELECT, BACK, BRAKE }

enum class RideResult {
    /** Press (and release) went out to at least one app. */
    SENT,
    /** Running, but no app connected (or Wi-Fi down). */
    NO_APP,
    /** Target not started. */
    OFF,
    /**
     * An app was connected but the command could not be written; also: the target does not
     * support the command (check [RideTarget.supports] first), or a turn() while a steer key is held.
     */
    FAILED,
}

data class RideState(val kind: Kind, val app: String? = null) {
    enum class Kind {
        /** Target stopped. */
        OFF,
        /** Not on Wi-Fi. */
        NO_WIFI,
        /** Server running, no app since start. */
        WAITING,
        /** At least one app connected (Zwift: handshake done). */
        APP,
        /** An app was connected, now none is. */
        LOST,
    }

    /** Field text: Off, Wi-Fi off, No App, the app name, Reconnect. */
    val text: String
        get() = when (kind) {
            Kind.OFF -> "Off"
            Kind.NO_WIFI -> "Wi-Fi off"
            Kind.WAITING -> "No App"
            Kind.APP -> app ?: GENERIC_APP
            Kind.LOST -> "Reconnect"
        }

    companion object {
        /** Shown when the app gave no (usable) name. */
        const val GENERIC_APP = "App"

        val OFF = RideState(Kind.OFF)
        val NO_WIFI = RideState(Kind.NO_WIFI)
        val WAITING = RideState(Kind.WAITING)
        val LOST = RideState(Kind.LOST)
        fun app(name: String) = RideState(Kind.APP, name)
    }
}

/** The Karoo app's names, for an unchanged migration. */
typealias ShiftResult = RideResult
typealias ShiftState = RideState

/**
 * Where the rider's commands go: OBC apps (ObcTarget) or Zwift (ZwiftTarget).
 * Extra features of one protocol live on the concrete class, not here.
 *
 * Every command suspends until it is done (a shift returns after its release).
 * Commands may be called from any coroutine; implementations are thread-safe.
 */
interface RideTarget {
    val state: StateFlow<RideState>

    /** Starts server and announcement (while Wi-Fi is up). Idempotent. */
    fun start()

    /** Releases what is held, closes clients, withdraws the announcement. Idempotent. */
    fun stop()

    fun supports(command: Command): Boolean

    /** Press, pause, release in one call. The release is always sent. */
    suspend fun shift(dir: ShiftDir): RideResult

    /**
     * Held steering: LEFT / RIGHT keep the steer key (OBC) or paddle (Zwift) pressed until
     * steer(NONE) or the other direction. Calling it again with the held direction changes nothing.
     */
    suspend fun steer(dir: SteerDir): RideResult

    /**
     * Held steering with a strength: LEFT / RIGHT with strength in 0.0..1.0 (0 = weakest steering
     * that still steers, 1 = full). NONE = straight (strength ignored). steer(dir) means
     * steer(dir, 1.0). Outside 0..1 is clamped; NaN counts as 1.0 ([steerStrength]).
     * May be called often (up to ~50 per second); a call that changes only the strength is cheap
     * and sends nothing by itself on OBC (pulse width per period) and at most a new paddle value
     * on Zwift (rate-limited). A target without strength support steers at full strength
     * (this default).
     */
    suspend fun steer(dir: SteerDir, strength: Double): RideResult = steer(dir)

    /**
     * One press of the turn key: press, [holdMs], release, as if the rider pressed it once.
     * FAILED while a held steer key is active (the bar has priority) or for NONE.
     */
    suspend fun turn(dir: SteerDir, holdMs: Long = TURN_HOLD_MS): RideResult

    /**
     * Held brake: 0 = released, 1..100 = strength in percent (clamped), until the next call. With no
     * app connected the value is kept and applied when one connects. Zwift only knows on and off
     * (two thresholds, see ZwiftTarget); braking has priority over steering there. OBC sends the
     * strength to apps that list the brake button. releaseAll() and stop() release it.
     * FAILED: not supported (this default), not sent, or no connected app takes the brake.
     */
    suspend fun setBrake(percent: Int): RideResult = RideResult.FAILED

    suspend fun nav(dir: NavDir): RideResult
    suspend fun select(): RideResult
    suspend fun back(): RideResult

    /** Releases every held key or paddle, the brake included. */
    suspend fun releaseAll()

    companion object {
        /** The Karoo field key holds a turn for 800 ms. */
        const val TURN_HOLD_MS = 800L

        /** Clamps a steer strength to 0..1; NaN counts as 1.0 (full, as steer(dir)). */
        fun steerStrength(strength: Double): Double = if (strength.isNaN()) 1.0 else strength.coerceIn(0.0, 1.0)

        fun command(dir: ShiftDir) = if (dir == ShiftDir.UP) Command.SHIFT_UP else Command.SHIFT_DOWN
        fun command(dir: NavDir) = when (dir) {
            NavDir.UP -> Command.NAV_UP
            NavDir.DOWN -> Command.NAV_DOWN
            NavDir.LEFT -> Command.NAV_LEFT
            NavDir.RIGHT -> Command.NAV_RIGHT
        }
    }
}
