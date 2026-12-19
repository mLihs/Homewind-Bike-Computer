// Written from the OpenBikeControl specification (MIT) and Homewind captures; contains no third-party implementation code.
package io.homewind.karoo.shift

import io.homewind.ridecontrol.core.RideState
import io.homewind.ridecontrol.core.RideResult
import io.homewind.ridecontrol.core.ShiftDir
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel

/**
 * One path for every shift (AXS bonus action and field key): [enqueue] only queues and returns
 * at once (it is called on the binder thread of `onBonusAction`), [run] sends one shift at a time.
 *
 * - At most [capacity] shifts wait; more are dropped.
 * - A shift that waited longer than [maxAgeMs] is dropped (the rider has moved on).
 * - Each [RideResult] goes to [alerts].
 */
class ShiftController(
    /** Sends one shift and returns after its release (RideTarget.shift, later the RideControlSwitch's). */
    private val shift: suspend (ShiftDir) -> RideResult,
    private val alerts: ShiftAlerts,
    private val clock: () -> Long,
    private val log: (String) -> Unit = {},
    private val capacity: Int = CAPACITY,
    private val maxAgeMs: Long = MAX_AGE_MS,
) {
    private data class Request(val dir: ShiftDir, val at: Long)

    private val queue = Channel<Request>(capacity)

    /** Queues a shift; false when the queue is full (the shift is dropped). */
    fun enqueue(dir: ShiftDir): Boolean {
        val ok = queue.trySend(Request(dir, clock())).isSuccess
        if (!ok) log("queue full, $dir dropped")
        return ok
    }

    /** Sends queued shifts one by one, until cancelled. */
    suspend fun run() {
        for (request in queue) process(request)
    }

    /** Sends what is queued now and returns (tests). */
    suspend fun drain() {
        while (true) process(queue.tryReceive().getOrNull() ?: return)
    }

    private suspend fun process(request: Request) {
        val waited = clock() - request.at
        if (waited > maxAgeMs) {
            log("${request.dir} dropped after $waited ms in the queue")
            return
        }
        val result = try {
            shift(request.dir)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("${request.dir} failed: $e")
            RideResult.FAILED
        }
        log("shift ${request.dir}: $result (queued $waited ms)")
        alerts.onResult(result)
    }

    companion object {
        const val CAPACITY = 4
        const val MAX_AGE_MS = 1_500L
    }
}

enum class ShiftAlert {
    /** Shift without an app: "No app connected"; the shift is dropped. */
    NO_APP,
    /** Shift while direct mode is not running. */
    OFF,
    /** Shift could not be written. */
    FAILED,
    /** App → lost: "Shifting lost — reconnect in your app". */
    LOST,
    /** Karoo not on Wi-Fi while recording. */
    NO_WIFI,
}

/**
 * When to show which alert, rate-limited per kind ([limits], ms). [sink] shows it; the texts
 * live with the sink. Results come from the controller, states from the target.
 */
class ShiftAlerts(
    private val clock: () -> Long,
    private val sink: (ShiftAlert) -> Unit,
    private val limits: Map<ShiftAlert, Long> = LIMITS,
) {
    private val last = mutableMapOf<ShiftAlert, Long>()
    private var previous: RideState.Kind? = null
    private var noWifiWhileRecording = false

    @Synchronized
    fun onResult(result: RideResult) {
        when (result) {
            RideResult.SENT -> Unit
            RideResult.NO_APP -> fire(ShiftAlert.NO_APP)
            RideResult.OFF -> fire(ShiftAlert.OFF)
            RideResult.FAILED -> fire(ShiftAlert.FAILED)
        }
    }

    @Synchronized
    fun onState(state: RideState, recording: Boolean) {
        val before = previous
        previous = state.kind
        if (before == RideState.Kind.APP && state.kind == RideState.Kind.LOST) fire(ShiftAlert.LOST)
        val noWifi = recording && state.kind == RideState.Kind.NO_WIFI
        if (noWifi && !noWifiWhileRecording) fire(ShiftAlert.NO_WIFI)
        noWifiWhileRecording = noWifi
    }

    private fun fire(alert: ShiftAlert) {
        val now = clock()
        val limit = limits[alert] ?: 0L
        val at = last[alert]
        if (at != null && now - at < limit) return
        last[alert] = now
        sink(alert)
    }

    companion object {
        /** "No app connected" at most once per 10 s; lost and Wi-Fi alerts once a minute if they flap. */
        val LIMITS = mapOf(
            ShiftAlert.NO_APP to 10_000L,
            ShiftAlert.OFF to 10_000L,
            ShiftAlert.FAILED to 10_000L,
            ShiftAlert.LOST to 60_000L,
            ShiftAlert.NO_WIFI to 60_000L,
        )
    }
}
