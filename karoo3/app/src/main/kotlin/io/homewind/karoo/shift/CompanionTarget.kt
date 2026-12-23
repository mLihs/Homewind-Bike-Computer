// Written from Homewind's Companion ride control hand-over (KAROO_COMPANION_RIDE_CONTROL.md, package 4); Homewind's own protocol.
package io.homewind.karoo.shift

import io.homewind.karoo.shift.CompanionLink.Probe
import io.homewind.karoo.shift.CompanionProtocol.Rc
import io.homewind.ridecontrol.core.Command
import io.homewind.ridecontrol.core.NavDir
import io.homewind.ridecontrol.core.RideResult
import io.homewind.ridecontrol.core.RideState
import io.homewind.ridecontrol.core.RideTarget
import io.homewind.ridecontrol.core.ShiftDir
import io.homewind.ridecontrol.core.SteerDir
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlin.math.abs

/**
 * Ride control through Homewind (Companion mode, Homewind firmware with Virtual Ride Control):
 * Homewind is the controller for MyWhoosh / Zwift; this target only hands shifts, field-key turns
 * and the bar angle to [link]. The bar angle goes straight from SteerRuntime to the link
 * ([CompanionLink.setAngle]); Homewind turns it into steering, so [steer] sends nothing itself.
 */
class CompanionTarget(
    private val link: CompanionLink,
    wifiUp: StateFlow<Boolean>,
    scope: CoroutineScope,
) : RideTarget {
    private val running = MutableStateFlow(false)

    override val state: StateFlow<RideState> =
        combine(running, link.probe, link.connected, wifiUp) { on, probe, connected, wifi -> stateOf(on, probe, connected, wifi) }
            .stateIn(scope, SharingStarted.Eagerly, RideState.OFF)

    private var last = RideState.OFF

    private fun stateOf(on: Boolean, probe: Probe, connected: Boolean, wifi: Boolean): RideState {
        val s = when {
            !on -> RideState.OFF
            !wifi -> RideState.NO_WIFI
            probe is Probe.Feature -> {
                val info = probe.info
                when {
                    !info.karooInput || info.rc == Rc.OFF -> RideState.OFF
                    info.rc == Rc.NOWIFI -> RideState.NO_WIFI
                    !connected -> if (wasApp()) RideState.LOST else RideState.WAITING
                    info.rc == Rc.APP -> RideState.app(info.app.ifEmpty { RideState.GENERIC_APP })
                    info.rc == Rc.LOST -> RideState.LOST
                    else -> RideState.WAITING
                }
            }
            probe is Probe.NoFeature -> RideState.OFF // Homewind without Virtual Ride Control
            else -> if (wasApp()) RideState.LOST else RideState.WAITING
        }
        last = s
        return s
    }

    /** An app was connected and nothing has replaced it since: stays "Reconnect" (as the direct targets). */
    private fun wasApp() = last.kind == RideState.Kind.APP || last.kind == RideState.Kind.LOST

    override fun start() {
        link.setSending(true)
        running.value = true
    }

    override fun stop() {
        running.value = false
        link.setSending(false)
    }

    override fun supports(command: Command): Boolean = when (command) {
        Command.SHIFT_UP, Command.SHIFT_DOWN, Command.STEER_LEFT, Command.STEER_RIGHT -> true
        else -> false
    }

    override suspend fun shift(dir: ShiftDir): RideResult =
        event(if (dir == ShiftDir.UP) CompanionProtocol.SHIFT_UP else CompanionProtocol.SHIFT_DOWN)

    /** The bar's steering goes through the angle; nothing to send per direction. */
    override suspend fun steer(dir: SteerDir): RideResult = readiness()

    override suspend fun steer(dir: SteerDir, strength: Double): RideResult = readiness()

    /**
     * Field key: one turn event; Homewind chooses the duration. FAILED while the bar is turned
     * (Homewind refuses a turn while a steer is held, also between 3 and 4 degrees).
     */
    override suspend fun turn(dir: SteerDir, holdMs: Long): RideResult {
        if (dir == SteerDir.NONE) return RideResult.FAILED
        if (abs(link.angle) >= TURN_BLOCK_DEG) return RideResult.FAILED
        return event(if (dir == SteerDir.LEFT) CompanionProtocol.TURN_LEFT else CompanionProtocol.TURN_RIGHT)
    }

    override suspend fun nav(dir: NavDir) = RideResult.FAILED
    override suspend fun select() = RideResult.FAILED
    override suspend fun back() = RideResult.FAILED

    /** Nothing is held here; Homewind releases a steer when the angle is straight or stale. */
    override suspend fun releaseAll() = Unit

    private suspend fun event(type: Int): RideResult {
        val r = readiness()
        if (r != RideResult.SENT) return r
        return if (link.event(type)) RideResult.SENT else RideResult.FAILED
    }

    /** SENT when commands would reach an app now, else why not. */
    private fun readiness(): RideResult = when {
        !running.value -> RideResult.OFF
        state.value.kind == RideState.Kind.APP -> RideResult.SENT
        state.value.kind == RideState.Kind.OFF -> RideResult.OFF // off or missing on Homewind: the alert names the reason
        else -> RideResult.NO_APP
    }

    private companion object {
        /** Homewind's release point: a turn below it is never refused. */
        const val TURN_BLOCK_DEG = 3.0
    }
}
