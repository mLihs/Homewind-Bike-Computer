// Written from the protocol description in this repository and own captures; contains no third-party implementation code.
//
// RideTarget for Zwift over the LAN (WFTNP). Every Controller call runs on the
// transport's thread (TcpNetTransport.call).
package io.homewind.ridecontrol.zwift

import io.homewind.ridecontrol.core.Command
import io.homewind.ridecontrol.core.NavDir
import io.homewind.ridecontrol.core.RideResult
import io.homewind.ridecontrol.core.ShiftDir
import io.homewind.ridecontrol.core.RideTarget
import io.homewind.ridecontrol.core.SteerDir
import io.homewind.ridecontrol.core.SteerTimer
import io.homewind.ridecontrol.core.WifiTarget
import io.homewind.ridecontrol.zwift.buttons.Cmd
import io.homewind.ridecontrol.zwift.controller.Controller
import io.homewind.ridecontrol.zwift.net.TcpNetTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * steer(dir, strength) on Zwift: the paddle is held at
 * value = [minPaddle] + (100 - minPaddle) x strength (sign by side). Strength changes go out as a
 * new paddle value only when it moves by at least [paddleStep], or at the latest [maxDelayMs]
 * after the last value sent. Untested with Zwift: how Zwift steers with paddle values below 100
 * is unknown ([minPaddle] 30 is a guess).
 */
data class ZwiftSteer(val minPaddle: Int = 30, val paddleStep: Int = 5, val maxDelayMs: Long = 200) {
    init {
        require(minPaddle in 1..100) { "minPaddle" }
        require(paddleStep >= 1) { "paddleStep" }
    }

    /** Paddle magnitude (1..100) for [strength]; 100 at strength 1.0. */
    fun magnitude(strength: Double): Int =
        Math.round(minPaddle + (100 - minPaddle) * RideTarget.steerStrength(strength)).toInt().coerceIn(1, 100)
}

/**
 * The update limit of [ZwiftSteer] for one held side, without threads or timers (ZwiftTarget
 * and the C++ ZwiftTarget use the same rules; test/compare in the C++ repository checks them
 * byte by byte): which magnitude goes out when.
 */
class PaddleShaper(private val cfg: ZwiftSteer) {
    /** The magnitude the bar wants now. */
    var wantedMag = 100
        private set
    /** The magnitude given to the controller last, and when. */
    var sentMag = 100
        private set
    var sentAtMs = 0L
        private set

    fun reset() { wantedMag = 100; sentMag = 100; sentAtMs = 0L }

    /** [mag] went to the controller at [nowMs] (new side, turn, re-apply, an update). */
    fun sent(mag: Int, nowMs: Long) { wantedMag = mag; sentMag = mag; sentAtMs = nowMs }

    /** The wanted magnitude only (no app yet). */
    fun want(mag: Int) { wantedMag = mag }

    /**
     * Same side, magnitude [mag] at [nowMs]: true when it must go out now (at least a step away,
     * or the limit since the last value sent is over, or [immediate]). Otherwise it waits:
     * [dueAtMs].
     */
    fun update(mag: Int, nowMs: Long, immediate: Boolean): Boolean {
        wantedMag = mag
        return mag != sentMag &&
            (immediate || kotlin.math.abs(mag - sentMag) >= cfg.paddleStep || nowMs - sentAtMs >= cfg.maxDelayMs)
    }

    /** When the waiting magnitude goes out (maxDelayMs after the last value sent); null: none waits. */
    val dueAtMs: Long? get() = if (wantedMag != sentMag) sentAtMs + cfg.maxDelayMs else null
}

/**
 * Zwift as a [io.homewind.ridecontrol.core.RideTarget].
 *
 * - State APP("Zwift") once the handshake is done and 0002 is enabled (Controller.ready).
 * - shift(): one tap of the measured shift button (press 100 ms, release); returns after the
 *   release is due.
 * - steer(): held paddle (left -100 / right +100) until steer(NONE). The held direction is
 *   kept by the target and applied again when Zwift reconnects (checked every 100 ms).
 * - steer(dir, strength): the paddle held at a smaller value ([ZwiftSteer]); same ownership with
 *   turn() as steer(dir).
 * - turn(): one press of the turn key: the paddle held for holdMs, owned by the tap (see turn()).
 * - setBrake(): both paddles held inward. Zwift knows on and off only: on from [BRAKE_ON_PERCENT],
 *   off below [BRAKE_OFF_PERCENT]. The brake has priority: it ends a held steer and a turn; the bar's
 *   direction is remembered and held again after the brake. turn() is refused meanwhile. Applied
 *   again when Zwift reconnects. Not yet measured with Zwift: holds longer than 300 ms.
 * - nav(): the Ride's arrow buttons (measured: act once on the press).
 * - select() / back(): not supported (no documented Zwift meaning for A / B); FAILED.
 * - Extras: [brake], [analog], [tap] for Y, Z, power-up, on/off, [setTrainerData].
 */
class ZwiftTarget(
    val transport: TcpNetTransport,
    wifiUp: StateFlow<Boolean>,
    scope: CoroutineScope,
    retryMs: Long = BIND_RETRY_MS,
    log: (String) -> Unit = {},
    /** How long a tap may take until its release went out; then FAILED. */
    private val settleTimeoutMs: Long = SETTLE_TIMEOUT_MS,
    /** Paddle values of steer(dir, strength). */
    private val steering: ZwiftSteer = ZwiftSteer(),
    /** Clock of the paddle update limit (tests: a fake one). */
    private val timer: SteerTimer = SteerTimer.REAL,
    /** How often a held paddle is checked and applied again after Zwift reconnected. */
    private val reapplyPollMs: Long = REAPPLY_POLL_MS,
) : WifiTarget(wifiUp, scope, retryMs, log) {
    override val label = "zwift"

    private val controller: Controller get() = transport.controller
    private val steerLock = Mutex()
    private val tapLock = Mutex()                  // one button tap at a time
    @Volatile private var wanted = SteerDir.NONE   // the held direction; written under steerLock (and by beforeStop)
    private var tapOwns = false                    // the held paddle was pressed by turn(); guarded by steerLock
    private val turnToken = java.util.concurrent.atomic.AtomicReference<Any?>(null)   // the running turn; cleared by start / stop
    // Bumped by start and stop: a steer / turn that waited on the transport while a whole stop()
    // ran sees it changed and leaves the state alone (stop already released and reset it).
    private val epoch = java.util.concurrent.atomic.AtomicInteger()
    @Volatile private var brakeOn = false          // the held brake; written under steerLock (and by beforeStop)
    private val shaper = PaddleShaper(steering)    // paddle magnitudes of [wanted]; under steerLock
    private var flushPending = false               // a delayed magnitude update is scheduled; under steerLock
    @Volatile private var runScope: CoroutineScope? = null

    /** The direction steer() holds (the target's view; re-applied after a reconnect). */
    val heldSteer: SteerDir get() = wanted

    /** The brake was let go but the transport has not confirmed it; under steerLock. The re-apply poll sends it again. */
    private var releaseOpen = false

    /** The brake is held (the target's view; re-applied after a reconnect). */
    val heldBrake: Boolean get() = brakeOn

    override val linkStatus: Flow<LinkStatus> = transport.status.map { link(it) }

    override fun currentLink(): LinkStatus = link(transport.status.value)

    private fun link(s: TcpNetTransport.Status) = LinkStatus(s.running, s.ready, if (s.ready) APP_NAME else null)

    override fun startLink() = transport.start()   // may wait for an old transport thread (up to 3 s); not under a lock

    override fun stopLink(reason: String) = transport.stop()

    override fun launchExtras(scope: CoroutineScope) {
        runScope = scope
        // Zwift reconnected (or finished the handshake) while the bar is turned: hold the paddle
        // again. Polled, because a quick drop and return of readiness may not show in the flow.
        scope.launch {
            while (true) {
                delay(reapplyPollMs)
                steerLock.withLock {
                    val w = wanted
                    if (brakeOn) {
                        onTransport { if (brakeOn && controller.ready && !controller.heldBrake) controller.holdBrake(true) }
                    } else if (releaseOpen) {
                        // The transport did not take setBrake(0) in time; steering follows in the next round.
                        if (onTransport { if (!brakeOn) controller.holdBrake(false) else false } != null) releaseOpen = false
                    } else if (w != SteerDir.NONE) {
                        // wanted is checked again on the transport thread: a stop() in between wins.
                        val m = shaper.wantedMag
                        val done = onTransport {
                            if (wanted == w && !brakeOn && controller.ready && controller.heldSteer != w) controller.steer(w, m) else false
                        }
                        if (done == true) shaper.sent(m, timer.nowMs())
                    }
                }
            }
        }
    }

    override fun onStart() {
        epoch.incrementAndGet()
        turnToken.set(null)
        wanted = SteerDir.NONE
        brakeOn = false
        shaper.reset()
        flushPending = false
        tapOwns = false
    }

    override fun beforeStop() {
        epoch.incrementAndGet()
        turnToken.set(null)   // a running turn neither blocks new turns after a restart nor releases anything
        // Without the steer lock and without blocking: the release is queued on the transport
        // thread ahead of its stop task, whose last pass sends it. A re-apply queued later checks
        // wanted again and does nothing.
        wanted = SteerDir.NONE
        brakeOn = false
        transport.post { controller.releaseAll() }
    }

    private suspend fun <T> onTransport(block: () -> T): T? = withContext(Dispatchers.IO) { transport.call(block = block) }

    override fun supports(command: Command): Boolean = when (command) {
        Command.SELECT, Command.BACK -> false
        else -> true
    }

    /** One shift at a time: each returns after its own release. */
    override suspend fun shift(dir: ShiftDir): RideResult = tapCmd(if (dir == ShiftDir.UP) Cmd.ShiftUp else Cmd.ShiftDown)

    override suspend fun nav(dir: NavDir): RideResult = tapCmd(
        when (dir) {
            NavDir.UP -> Cmd.Up
            NavDir.DOWN -> Cmd.Down
            NavDir.LEFT -> Cmd.Left
            NavDir.RIGHT -> Cmd.Right
        },
    )

    override suspend fun select(): RideResult = precheck() ?: RideResult.FAILED
    override suspend fun back(): RideResult = precheck() ?: RideResult.FAILED

    /** The bar decides from here on, also when it keeps a paddle that turn() pressed. */
    override suspend fun steer(dir: SteerDir): RideResult = steerWith(dir, 100, immediate = true)

    /** The paddle held at [ZwiftSteer.magnitude]; a strength-only change is rate-limited. */
    override suspend fun steer(dir: SteerDir, strength: Double): RideResult =
        steerWith(dir, steering.magnitude(strength), immediate = false)

    private suspend fun steerWith(dir: SteerDir, mag: Int, immediate: Boolean): RideResult = steerLock.withLock {
        tapOwns = false
        val ep = epoch.get()
        when (val pre = precheck()) {
            RideResult.OFF -> { wanted = SteerDir.NONE; return@withLock pre }
            RideResult.NO_APP -> { wanted = dir; shaper.want(mag); return@withLock pre }   // applied when Zwift is ready
            else -> Unit
        }
        if (brakeOn) {
            // The brake has the paddles: remember the bar, it is held again after the brake.
            wanted = dir
            shaper.want(mag)
            return@withLock RideResult.SENT
        }
        if (dir != SteerDir.NONE && dir == wanted) {
            // Same side: only the magnitude may change.
            if (shaper.update(mag, timer.nowMs(), immediate)) return@withLock sendMagLocked(dir, mag, ep)
            // Nothing due by the limit, but the controller may have lost the paddle (Zwift
            // reconnected): hold it again at once instead of waiting for the re-apply poll.
            val applied = onTransport {
                if (wanted == dir && controller.ready && controller.heldSteer != dir) controller.steer(dir, mag) else false
            }
            if (stoppingNow) return@withLock droppedByStop()
            if (epoch.get() != ep) return@withLock RideResult.OFF
            if (applied == true) {
                shaper.sent(mag, timer.nowMs())
            } else if (shaper.dueAtMs != null) {
                scheduleFlushLocked(dir, ep)
            }
            return@withLock RideResult.SENT
        }
        var afterBrake = false
        val ok = onTransport {
            // Just released: the brake's 0 entry is not out yet. The re-apply poll steers right after it.
            if (dir != SteerDir.NONE && controller.braking) { afterBrake = true; true } else controller.steer(dir, mag)
        }
        if (stoppingNow) return@withLock droppedByStop()
        if (epoch.get() != ep) return@withLock RideResult.OFF   // a whole stop() ran meanwhile
        if (ok == true && afterBrake) {
            wanted = dir
            shaper.want(mag)
            RideResult.SENT
        } else if (ok == true) {
            wanted = dir
            shaper.sent(mag, timer.nowMs())
            RideResult.SENT
        } else RideResult.FAILED
    }

    /** Under steerLock: the held paddle of [dir] takes [mag]. */
    private suspend fun sendMagLocked(dir: SteerDir, mag: Int, ep: Int): RideResult {
        val ok = onTransport { if (wanted == dir) controller.steer(dir, mag) else false }
        if (stoppingNow) return droppedByStop()
        if (epoch.get() != ep) return RideResult.OFF
        if (ok != true) return RideResult.FAILED
        shaper.sent(mag, timer.nowMs())
        return RideResult.SENT
    }

    /**
     * Under steerLock: sends the latest wanted magnitude [ZwiftSteer.maxDelayMs] after the last
     * value sent. The deadline follows every value that goes out meanwhile (also one sent at once
     * because it moved by a full step), so two values are never closer than maxDelayMs by this path.
     */
    private fun scheduleFlushLocked(dir: SteerDir, ep: Int) {
        if (flushPending) return
        val scope = runScope ?: return
        flushPending = true
        scope.launch {
            var at = shaper.sentAtMs + steering.maxDelayMs
            while (true) {
                timer.sleepUntil(at)
                val again = steerLock.withLock {
                    if (epoch.get() != ep || stoppingNow || wanted != dir || brakeOn) { flushPending = false; return@withLock null }
                    val due = shaper.dueAtMs
                    if (due != null && timer.nowMs() < due) return@withLock due   // a value went out meanwhile: wait from it
                    flushPending = false
                    if (due != null) sendMagLocked(dir, shaper.wantedMag, ep)
                    null
                } ?: return@launch
                at = again
            }
        }
    }

    /**
     * The Karoo app's tapSteer model, as on OBC: the paddle is held under the steer lock (owned
     * by the tap), the lock is free during the hold, afterwards the paddle is let go only if the
     * tap still owns it. A turn during a turn, or while the bar holds a paddle, is dropped (FAILED).
     * Same frames as a timed movement (value once, 0 entry at the end).
     */
    override suspend fun turn(dir: SteerDir, holdMs: Long): RideResult {
        if (dir == SteerDir.NONE) return RideResult.FAILED
        val me = Any()
        if (!turnToken.compareAndSet(null, me)) return RideResult.FAILED
        try {
            val r = steerLock.withLock {
                // a releaseAll() that ran while this turn waited for the lock ended it already
                if (turnToken.get() !== me) return@withLock RideResult.FAILED
                val ep = epoch.get()
                precheck()?.let { return@withLock it }
                if (brakeOn) return@withLock RideResult.FAILED
                if (wanted != SteerDir.NONE) {
                    log("turn $dir skipped: bar holds $wanted")
                    return@withLock RideResult.FAILED
                }
                // Owned before the paddle is moved, so a cancel while it goes out still lets it go below.
                wanted = dir
                tapOwns = true
                // Right after a brake its 0 entry goes out first (a few ms).
                var ok: Boolean? = false
                for (i in 0 until BRAKE_END_TRIES) {
                    var busy = false   // read together with the steer, in one step on the transport thread
                    ok = onTransport { busy = controller.braking; !busy && controller.steer(dir) }
                    if (ok == null || !busy || epoch.get() != ep || stoppingNow) break
                    delay(SETTLE_POLL_MS)
                }
                if (ok != true) {
                    if (wanted == dir) wanted = SteerDir.NONE
                    tapOwns = false
                    return@withLock RideResult.FAILED
                }
                if (stoppingNow) return@withLock droppedByStop()
                if (epoch.get() != ep) return@withLock RideResult.OFF   // a whole stop() ran meanwhile
                shaper.sent(100, timer.nowMs())
                RideResult.SENT
            }
            if (r != RideResult.SENT) return r
            delay(holdMs)
            return RideResult.SENT
        } finally {
            // The end of the hold, also when the caller is cancelled (during the hold or while the
            // paddle went out): let go if the tap still owns it. A turn that outlived a stop() (and
            // maybe a new start) lets nothing go.
            withContext(NonCancellable) {
                steerLock.withLock {
                    if (turnToken.get() === me && tapOwns) {
                        tapOwns = false
                        if (wanted == dir) {
                            wanted = SteerDir.NONE
                            onTransport { controller.steer(SteerDir.NONE) }
                        }
                    }
                }
            }
            turnToken.compareAndSet(me, null)   // a turn from before a restart clears nothing
        }
    }

    /** stop() raced a steer: drop the state; release on the transport if it still takes work. */
    private fun droppedByStop(): RideResult {
        wanted = SteerDir.NONE
        brakeOn = false
        tapOwns = false
        transport.post { controller.releaseAll() }
        return RideResult.OFF
    }

    override suspend fun setBrake(percent: Int): RideResult = steerLock.withLock {
        val ep = epoch.get()
        val on = percent >= if (brakeOn) BRAKE_OFF_PERCENT else BRAKE_ON_PERCENT
        when (val pre = precheck()) {
            RideResult.OFF -> { brakeOn = false; return@withLock pre }
            RideResult.NO_APP -> { if (brakeOn && !on) releaseOpen = true; brakeOn = on; return@withLock pre }   // applied when Zwift is ready
            else -> Unit
        }
        if (on == brakeOn) return@withLock RideResult.SENT
        if (on && tapOwns) {   // a running turn ends here and lets nothing go later
            tapOwns = false
            turnToken.set(null)
            wanted = SteerDir.NONE
        }
        brakeOn = on
        releaseOpen = !on   // stays set when the call gets no answer or is cancelled
        val ok = onTransport {
            if (brakeOn == on && epoch.get() == ep && !stoppingNow) controller.holdBrake(on) else false
        }
        if (ok != null) releaseOpen = false
        if (stoppingNow) return@withLock droppedByStop()
        if (epoch.get() != ep) { brakeOn = false; return@withLock RideResult.OFF }   // a whole stop() ran meanwhile
        if (ok != true) return@withLock RideResult.FAILED
        if (!on) steerAgainLocked(ep)
        RideResult.SENT
    }

    /** Under steerLock, after the brake: the bar is still turned, so its paddle is held again. */
    private suspend fun steerAgainLocked(ep: Int) {
        val w = wanted
        if (w == SteerDir.NONE) return
        val m = shaper.wantedMag
        // The brake's 0 entry goes out first (a few ms); if the link stalls, the re-apply poll steers.
        for (i in 0 until BRAKE_END_TRIES) {
            if (epoch.get() != ep || stoppingNow) return
            val done = onTransport { if (wanted == w && !brakeOn && !controller.braking) controller.steer(w, m) else false }
            if (done == null) return
            if (done) { shaper.sent(m, timer.nowMs()); return }
            delay(SETTLE_POLL_MS)
        }
    }

    override suspend fun releaseAll() {
        steerLock.withLock {
            tapOwns = false
            turnToken.set(null)   // the turn's paddle is let go here; a new turn may start at once (as C++)
            wanted = SteerDir.NONE
            if (brakeOn) releaseOpen = true
            brakeOn = false
            if (onTransport { controller.releaseAll() } != null) releaseOpen = false
        }
    }

    // ---- Zwift extras ---------------------------------------------------------------------

    /** Both paddles inward for ms. */
    suspend fun brake(ms: Long = 300): RideResult = precheck() ?: result(onTransport { controller.brake(ms) })

    /** Free paddle movement: value -100..100 on location 0 (left) or 1 (right) for durationMs. */
    suspend fun analog(location: Int, value: Int, durationMs: Long): RideResult =
        precheck() ?: result(onTransport { controller.analog(location, value, durationMs) })

    /** One tap of any Ride button (Y, Z, power-up, on/off, ...). */
    suspend fun tap(c: Cmd): RideResult = tapCmd(c)

    /** See TcpNetTransport.setTrainerData. */
    fun setTrainerData(powerW: Int, cadenceRpm: Int) = transport.setTrainerData(powerW, cadenceRpm)

    private fun result(ok: Boolean?) = if (ok == true) RideResult.SENT else RideResult.FAILED

    /** Tap, then wait until its release frame actually went out (press, pressMs, release, gap counted). */
    private suspend fun tapCmd(c: Cmd): RideResult = tapLock.withLock {
        precheck()?.let { return@withLock it }
        if (onTransport { controller.tap(c) } != true) return@withLock RideResult.FAILED
        delay(controller.config.pressMs)
        val end = System.nanoTime() / 1_000_000 + settleTimeoutMs
        var settled = false
        while (System.nanoTime() / 1_000_000 < end) {
            settled = onTransport { !controller.ready || controller.buttonsSettled } ?: return@withLock RideResult.FAILED
            if (settled) break
            delay(SETTLE_POLL_MS)
        }
        if (!settled) {
            log("tap $c: release not out after $settleTimeoutMs ms")
            return@withLock RideResult.FAILED
        }
        if (precheck() != null) RideResult.FAILED else RideResult.SENT
    }

    companion object {
        const val APP_NAME = "Zwift"
        const val BIND_RETRY_MS = WifiTarget.BIND_RETRY_MS
        private const val SETTLE_POLL_MS = 5L
        const val SETTLE_TIMEOUT_MS = 2_000L
        const val REAPPLY_POLL_MS = 100L
        /** setBrake(): on from here, off below [BRAKE_OFF_PERCENT] (proposal of the brake sensor concept). */
        const val BRAKE_ON_PERCENT = 10
        const val BRAKE_OFF_PERCENT = 6
        private const val BRAKE_END_TRIES = 20
    }
}
