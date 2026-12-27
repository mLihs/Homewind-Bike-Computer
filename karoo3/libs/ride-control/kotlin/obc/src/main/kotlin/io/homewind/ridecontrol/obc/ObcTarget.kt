// Written from the OpenBikeControl specification (MIT) and Homewind captures; contains no third-party implementation code.
package io.homewind.ridecontrol.obc

import io.homewind.ridecontrol.core.Announcement
import io.homewind.ridecontrol.core.Announcer
import io.homewind.ridecontrol.core.Command
import io.homewind.ridecontrol.core.NavDir
import io.homewind.ridecontrol.core.RideResult
import io.homewind.ridecontrol.core.ShiftDir
import io.homewind.ridecontrol.core.RideTarget
import io.homewind.ridecontrol.core.SteerDir
import io.homewind.ridecontrol.core.SteerTimer
import io.homewind.ridecontrol.core.WifiTarget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.StateFlow

/** `_openbikecontrol._tcp` with the TXT fields of the spec (MDNS.md), as the Karoo app announces them. */
object ObcAnnouncement {
    const val SERVICE_TYPE = "_openbikecontrol._tcp"

    /** OBC service UUID (TXT `service-uuids`). */
    const val SERVICE_UUID = "d273f680-d548-419d-b9d1-fa0472345229"

    /**
     * @param deviceId unique and stable per install (TXT `id`)
     * @param name instance name and TXT `name` ("Homewind Karoo" in the Karoo app)
     */
    fun build(
        port: Int,
        deviceId: String,
        name: String = "Homewind Karoo",
        manufacturer: String = "Homewind",
        model: String = "Karoo 3",
        hostname: String = "",
    ) = Announcement(
        instance = name,
        hostname = hostname,
        port = port,
        serviceType = SERVICE_TYPE,
        txt = linkedMapOf(
            "version" to "1",
            "id" to deviceId,
            "name" to name,
            "service-uuids" to SERVICE_UUID,
            "manufacturer" to manufacturer,
            "model" to model,
        ),
    )
}

/**
 * Pulse width for steer(dir, strength) on OBC: the steer keys are on / off only, and apps steer
 * at a fixed rate while a key is held, so a weaker steer is a shorter press per period.
 * In each period of [periodMs] the key is pressed for duty x period, then released for the rest;
 * duty = [minDuty] + (1 - minDuty) x strength. Strength 1.0 (duty 1.0) holds the key (no frames
 * per period). Defaults: 100 ms pressed at strength 0, 250 ms at 0.5, held at 1.0.
 */
data class SteerPulse(val periodMs: Long = 400, val minDuty: Double = 0.25) {
    init {
        require(periodMs >= 2) { "periodMs" }
        require(minDuty in 0.0..1.0) { "minDuty" }
    }

    /** Pressed time in a period for [strength] (at least 1 ms), or null: held the whole period. */
    fun pressMs(strength: Double): Long? {
        val duty = minDuty + (1.0 - minDuty) * RideTarget.steerStrength(strength)
        if (duty >= 1.0) return null
        val ms = maxOf(1L, Math.round(duty * periodMs))
        return if (ms >= periodMs) null else ms
    }
}

/**
 * The device is the OBC controller itself (the Karoo app's DirectObcTarget, ported with its
 * behaviour unchanged): [ObcServer] takes the app connections, [announcer] announces
 * `_openbikecontrol._tcp` with the bound port, only while Wi-Fi is up (see [WifiTarget]).
 *
 * - A shift is press, [releaseDelayMs] pause, release, each as its own write. The release goes
 *   only to clients that got the press and are still connected.
 * - Steering is held: steer(LEFT) presses 0x18 and keeps it until steer(NONE) or RIGHT (0x19).
 *   An app that connects while a key is held gets the press too. turn() is one press of the key
 *   for holdMs; it is refused (FAILED) while the bar holds a key.
 * - steer(dir, strength) below 1.0 pulses the key ([SteerPulse], [timer]): pressed for part of
 *   each period, the strength read at the start of each period. The bar holds the direction for
 *   the whole time, also while the key is up between presses (turn() FAILED). steer(NONE),
 *   another direction, releaseAll() and stop() release a pressed key at once and end the pulsing.
 *   An app that connects while the key is up gets the press from the next period on.
 * - nav / select / back are taps of the spec's buttons 0x10-0x15 (not yet tried with an app).
 * - setBrake() sends button 0x1A with the strength, only to apps that list it (unlike the other
 *   commands not to an app without a list: a value other than 0 / 1 may mean nothing to it). An app
 *   that connects while the brake is held gets the value once it sent its list. FAILED when no
 *   connected app takes the brake. Independent of steering.
 * - supports(): every command while no app sent a button list; otherwise the command's button
 *   must be in the list of a connected app. shift() and steer() do not check it (as the Karoo app).
 */
class ObcTarget(
    val server: ObcServer,
    private val announcer: Announcer,
    private val announcementFor: (port: Int) -> Announcement,
    wifiUp: StateFlow<Boolean>,
    scope: CoroutineScope,
    private val releaseDelayMs: Long = RELEASE_DELAY_MS,
    retryMs: Long = BIND_RETRY_MS,
    log: (String) -> Unit = {},
    /** Pulse width of steer(dir, strength). */
    private val pulse: SteerPulse = SteerPulse(),
    /** Clock of the pulsing (tests: a fake one). */
    private val timer: SteerTimer = SteerTimer.REAL,
) : WifiTarget(wifiUp, scope, retryMs, log) {
    override val label = "direct mode"

    private val steerLock = Mutex()
    private val brakeLock = Mutex()
    @Volatile private var brakePct = 0                 // the held brake; written under brakeLock (and by beforeStop)
    @Volatile private var brakeTo = emptySet<Long>()   // clients that hold a brake value above 0
    private val tapLock = Mutex()           // one button tap (shift, nav, select, back) at a time
    @Volatile private var held = SteerDir.NONE        // the direction steered (bar or turn); written under steerLock (and by beforeStop)
    @Volatile private var keyDown = false             // the key of [held] is pressed now (false between pulses)
    @Volatile private var heldTo = emptySet<Long>()   // clients that got the held press
    @Volatile private var strength = 1.0              // of the bar's steer; read at the start of each pulse period
    private val pulseGen = java.util.concurrent.atomic.AtomicInteger()   // the running pulsing; bumped to end it
    private var pulsing = false                       // a pulse loop runs for [held]; guarded by steerLock
    @Volatile private var runScope: CoroutineScope? = null
    private var tapOwns = false             // the held key was pressed by turn(); guarded by steerLock
    private val turnToken = java.util.concurrent.atomic.AtomicReference<Any?>(null)   // the running turn; cleared by start / stop
    private val pressGate = Any()           // recording a held press and queueing it vs. beforeStop()'s release
    // Bumped by start and stop: a press that waited on the server while a whole stop() ran sees
    // it changed and leaves the state alone (stop already released and reset it).
    private val epoch = java.util.concurrent.atomic.AtomicInteger()
    /** Tests only: runs between the precheck and the queueing of a press. */
    @Volatile internal var pressGapHookForTest: (() -> Unit)? = null

    /** Tests only. */
    internal val tapOwnsForTest: Boolean get() = tapOwns

    /** The steer key held now (NONE = straight). */
    val heldSteer: SteerDir get() = held

    override val linkStatus: Flow<LinkStatus> = server.status
        .map { LinkStatus(it.running, it.clients > 0, if (it.clients > 0) ObcFrames.displayName(it.appId) else null) }

    override fun currentLink(): LinkStatus = server.status.value.let {
        LinkStatus(it.running, it.clients > 0, if (it.clients > 0) ObcFrames.displayName(it.appId) else null)
    }

    override fun startLink() {
        val port = server.start()
        runCatching { announcer.start(announcementFor(port)) }.onFailure { log("announce failed: $it") }
    }

    override fun stopLink(reason: String) {
        runCatching { announcer.stop() }.onFailure { log("withdraw failed: $it") }
        server.stop() // closes all clients
        // The clients that got the held press are gone; the held direction stays and is
        // pressed for the apps that connect after the link is up again.
        heldTo = emptySet()
        brakeTo = emptySet()
    }

    override fun launchExtras(scope: CoroutineScope) {
        runScope = scope
        scope.launch { server.status.collect { pressHeldForNewApps(it) } }
        scope.launch { server.status.collect { brakeForNewApps(it) } }
    }

    override fun onStart() {
        epoch.incrementAndGet()
        pulseGen.incrementAndGet()
        turnToken.set(null)
        held = SteerDir.NONE
        keyDown = false
        heldTo = emptySet()
        tapOwns = false
        pulsing = false
        strength = 1.0
        brakePct = 0
        brakeTo = emptySet()
    }

    override fun beforeStop() {
        epoch.incrementAndGet()
        pulseGen.incrementAndGet()   // the pulsing ends; a press it has not queued yet is refused (epoch)
        turnToken.set(null)   // a running turn neither blocks new turns after a restart nor releases anything
        // Release a held steer key before the clients are closed, without the steer lock and
        // without blocking: the release is queued on the server thread ahead of its stop task.
        // Under pressGate: a press that steerLocked() recorded is already queued, so the release
        // goes out after it (never a release before its press, or a press left alone).
        synchronized(pressGate) {
            val h = held
            val down = keyDown
            val to = heldTo
            held = SteerDir.NONE
            keyDown = false
            heldTo = emptySet()
            if (h != SteerDir.NONE && down && to.isNotEmpty()) server.sendLater(ObcFrames.steer(h, pressed = false), only = to)
            val braked = brakeTo
            brakePct = 0
            brakeTo = emptySet()
            if (braked.isNotEmpty()) server.sendLater(ObcFrames.brake(0), only = braked)
        }
    }

    /** One shift at a time: concurrent shifts go out press/release, press/release. */
    override suspend fun shift(dir: ShiftDir): RideResult = tapLock.withLock { tap(ObcFrames.buttonId(dir), releaseDelayMs) }

    /**
     * True while no app is connected, and when at least one connected app has sent no button
     * list yet or lists the command's button (the same rule nav / select / back use to send).
     */
    override fun supports(command: Command): Boolean {
        val id = buttonId(command)
        val st = server.status.value
        if (st.clientIds.isEmpty()) return true
        return st.clientIds.any { c -> st.buttonsByClient[c]?.contains(id) ?: true }
    }

    override suspend fun nav(dir: NavDir): RideResult = tapIfSupported(ObcFrames.buttonId(dir))
    override suspend fun select(): RideResult = tapIfSupported(ObcFrames.BUTTON_SELECT)
    override suspend fun back(): RideResult = tapIfSupported(ObcFrames.BUTTON_BACK)

    /** The bar decides from here on, also when it keeps a key that turn() pressed. */
    override suspend fun steer(dir: SteerDir): RideResult = steer(dir, 1.0)

    /**
     * Below strength 1.0 the key is pulsed ([SteerPulse]). A call that changes only the strength
     * sends nothing: the pulsing reads it at the start of the next period.
     */
    override suspend fun steer(dir: SteerDir, strength: Double): RideResult = steerLock.withLock {
        val s = RideTarget.steerStrength(strength)
        val ep = epoch.get()
        tapOwns = false
        val r = steerLocked(dir)
        if (dir != SteerDir.NONE && held == dir && (r == RideResult.SENT || r == RideResult.NO_APP)) {
            this.strength = s
            if (s < 1.0) {
                if (!pulsing) startPulsing(dir)
            } else if (pulsing) {
                // Full strength: held from now on, not from the next period start.
                endPulsing()
                if (!keyDown) return@withLock pressKeyLocked(dir, ep, setHeld = false)
            }
        }
        r
    }

    /**
     * The Karoo app's tapSteer model: the key is pressed under the steer lock as the held key
     * (owned by the tap), the lock is free during the hold (steer(), releaseAll(), stop() and a
     * new app's re-press see it), and afterwards it is released only if the tap still owns it.
     * A turn during a turn is dropped (FAILED), as is a turn while the bar holds a key.
     */
    override suspend fun turn(dir: SteerDir, holdMs: Long): RideResult {
        if (dir == SteerDir.NONE) return RideResult.FAILED
        val me = Any()
        if (!turnToken.compareAndSet(null, me)) return RideResult.FAILED
        try {
            val r = steerLock.withLock {
                // a releaseAll() that ran while this turn waited for the lock ended it already
                if (turnToken.get() !== me) return@withLock RideResult.FAILED
                precheck()?.let { return@withLock it }
                if (held != SteerDir.NONE) {
                    log("turn $dir skipped: bar holds $held")
                    return@withLock RideResult.FAILED
                }
                // Owned before the press, so a cancel while it goes out still lets it go below.
                tapOwns = true
                val res = steerLocked(dir)
                if (res != RideResult.SENT) tapOwns = false
                res
            }
            if (r != RideResult.SENT) return r
            delay(holdMs)
            return RideResult.SENT
        } finally {
            // The end of the hold, also when the caller is cancelled (during the hold or the press):
            // let go if the tap still owns the key. A turn that outlived a stop() (and maybe a new
            // start) lets nothing go.
            withContext(NonCancellable) {
                steerLock.withLock {
                    if (turnToken.get() === me && tapOwns) {
                        // cancelled before its press went out: nothing held, just drop the ownership
                        if (held == dir) steerLocked(SteerDir.NONE) else tapOwns = false
                    }
                }
            }
            turnToken.compareAndSet(me, null)   // a turn from before a restart clears nothing
        }
    }

    override suspend fun releaseAll() {
        steerLock.withLock {
            tapOwns = false
            turnToken.set(null)   // the turn's key is let go here; a new turn may start at once (as C++)
            endPulsing()
            if (held != SteerDir.NONE) steerLocked(SteerDir.NONE)
        }
        brakeLock.withLock { setBrakeLocked(0) }
    }

    override suspend fun setBrake(percent: Int): RideResult = brakeLock.withLock { setBrakeLocked(percent.coerceIn(0, 100)) }

    /** Clients whose button list has the brake. */
    private fun brakeTakers(st: ObcServer.Status): Set<Long> =
        st.clientIds.filter { c -> st.buttonsByClient[c]?.contains(ObcFrames.BUTTON_BRAKE) == true }.toSet()

    private suspend fun setBrakeLocked(percent: Int): RideResult {
        val ep = epoch.get()
        when (val pre = precheck()) {
            RideResult.OFF -> { brakePct = 0; brakeTo = emptySet(); return pre }
            RideResult.NO_APP -> { brakePct = percent; brakeTo = emptySet(); return pre }   // sent when an app connects
            else -> Unit
        }
        return sendBrakeLocked(percent, ep, null)
    }

    /**
     * Records and queues in one step, checked against stop() in the same step (as [pressKeyLocked]):
     * a stop() that runs later queues its release after this value. [only]: these clients (new
     * apps), null = every app that takes the brake, for 0 the ones that hold a value.
     */
    private suspend fun sendBrakeLocked(percent: Int, ep: Int, only: Set<Long>?): RideResult {
        val to: Set<Long>
        val queued = synchronized(pressGate) {
            if (epoch.get() != ep || stoppingNow) return RideResult.OFF
            brakePct = percent
            to = only ?: if (percent > 0) brakeTakers(server.status.value) else brakeTo
            brakeTo = if (percent > 0) brakeTo + to else emptySet()
            if (to.isEmpty()) return if (percent > 0) RideResult.FAILED else RideResult.SENT
            server.sendQueued(ObcFrames.brake(percent), only = to)
        }
        val sent = queued?.await() ?: emptySet()
        if (epoch.get() != ep || stoppingNow) return RideResult.OFF
        return if (sent.isEmpty()) RideResult.FAILED else RideResult.SENT
    }

    /** An app that connects (or sends its button list) while the brake is held gets the value. */
    private suspend fun brakeForNewApps(status: ObcServer.Status) {
        if (!status.running) return
        brakeLock.withLock {
            val gone = brakeTo - status.clientIds
            if (gone.isNotEmpty()) synchronized(pressGate) { brakeTo = brakeTo - gone }
            if (brakePct == 0) return@withLock
            val fresh = brakeTakers(status) - brakeTo
            if (fresh.isEmpty()) return@withLock
            if (sendBrakeLocked(brakePct, epoch.get(), fresh) == RideResult.SENT) log("brake: $brakePct % sent to a new app")
        }
    }

    // ---- internals ------------------------------------------------------------------------

    private suspend fun steerLocked(dir: SteerDir): RideResult {
        val ep = epoch.get()
        when (val pre = precheck()) {
            RideResult.OFF -> { endPulsing(); held = SteerDir.NONE; keyDown = false; heldTo = emptySet(); return pre }
            // No app: the bar's state is kept and pressed when an app connects.
            RideResult.NO_APP -> {
                if (dir != held) { endPulsing(); held = dir; keyDown = dir != SteerDir.NONE; heldTo = emptySet() }
                return pre
            }
            else -> Unit
        }
        if (dir == held) return RideResult.SENT
        endPulsing()
        if (dir == SteerDir.NONE) tapOwns = false
        if (held != SteerDir.NONE) {
            if (keyDown) releaseKeyLocked()
            held = SteerDir.NONE
            keyDown = false
            heldTo = emptySet()
        }
        if (dir == SteerDir.NONE) return RideResult.SENT
        return pressKeyLocked(dir, ep, setHeld = true)
    }

    /**
     * Presses [dir]'s key for the connected apps (under steerLock). Recorded and queued in one step
     * (pressGate), checked against stop() in the same step: a beforeStop() that ran since [ep] was
     * read found nothing pressed and released nothing, so nothing may be queued then; one that runs
     * later sees the key and queues its release after the press (to the clients connected now,
     * which are the ones the press goes to).
     */
    private suspend fun pressKeyLocked(dir: SteerDir, ep: Int, setHeld: Boolean): RideResult {
        pressGapHookForTest?.invoke()
        val queued = synchronized(pressGate) {
            if (epoch.get() != ep || stoppingNow) return RideResult.OFF
            if (setHeld) held = dir
            keyDown = true
            heldTo = server.status.value.clientIds
            server.sendQueued(ObcFrames.steer(dir, pressed = true))
        }
        val pressed = queued?.await() ?: emptySet()
        if (pressed.isEmpty()) {
            if (setHeld) {
                if (held == dir) { held = SteerDir.NONE; keyDown = false; heldTo = emptySet() }
            } else if (held == dir) {
                heldTo = emptySet()   // pulsing with no app: pressed for apps that connect now
            }
            return if (server.status.value.clients == 0) RideResult.NO_APP else RideResult.FAILED
        }
        // stop() came after the press was queued: its beforeStop() saw the key (or will) and queues
        // the release after the press; state is reset by it (and by a new start), not here.
        if (epoch.get() != ep || stoppingNow) return RideResult.OFF
        if (held == dir && keyDown) heldTo = pressed   // unless stop() took it meanwhile
        return RideResult.SENT
    }

    /** Releases the pressed key of [held] for the apps that got its press (under steerLock). */
    private suspend fun releaseKeyLocked() {
        val h = held
        val to = heldTo
        keyDown = false
        heldTo = emptySet()
        if (h == SteerDir.NONE || to.isEmpty()) return
        val released = server.send(ObcFrames.steer(h, pressed = false), only = to)
        if (released.size < to.size) log("steer release reached ${released.size} of ${to.size} clients")
    }

    // ---- pulse width (steer with strength) --------------------------------------------------

    /** Under steerLock; the key of [dir] is pressed (or pressed for the next app) now: period 1 starts. */
    private fun startPulsing(dir: SteerDir) {
        val scope = runScope ?: return
        val g = pulseGen.incrementAndGet()
        pulsing = true
        val t0 = timer.nowMs()
        val firstPressMs = pulse.pressMs(strength)   // read at the start of the first period, not when the loop runs
        scope.launch { pulseLoop(g, dir, t0, firstPressMs) }
    }

    /** Under steerLock (or from start / stop): the running pulse loop does nothing more. */
    private fun endPulsing() {
        if (pulsing) pulseGen.incrementAndGet()
        pulsing = false
    }

    private suspend fun pulseLoop(g: Int, dir: SteerDir, t0: Long, firstPressMs: Long?) {
        var start = t0
        var pressMs = firstPressMs
        while (true) {
            if (pressMs != null) {
                timer.sleepUntil(start + pressMs)
                steerLock.withLock {
                    if (pulseGen.get() != g || held != dir) return
                    if (keyDown) releaseKeyLocked()
                }
            }
            start += pulse.periodMs
            timer.sleepUntil(start)
            steerLock.withLock {
                if (pulseGen.get() != g || held != dir) return
                // Late by a full period or more (a stall): the new period starts now; the
                // missed ones are not replayed as zero-width presses.
                val now = timer.nowMs()
                if (now - start >= pulse.periodMs) start = now
                pressMs = pulse.pressMs(strength)
                if (!keyDown) {
                    val ep = epoch.get()
                    if (stoppingNow) return
                    if (pressKeyLocked(dir, ep, setHeld = false) == RideResult.OFF) return
                }
            }
        }
    }

    /** An app that connected while a key is held gets the press too. */
    private suspend fun pressHeldForNewApps(status: ObcServer.Status) {
        if (!status.running || status.clients == 0) return
        steerLock.withLock {
            if (held == SteerDir.NONE || !keyDown) return@withLock   // pulsing, key up: next period
            val fresh = status.clientIds - heldTo
            if (fresh.isEmpty()) return@withLock
            val sent = server.send(ObcFrames.steer(held, pressed = true), only = fresh)
            heldTo = (heldTo intersect status.clientIds) + sent
            if (sent.isNotEmpty()) log("steer: $held pressed again for a new app")
        }
    }

    /**
     * nav / select / back go only to apps that list the button, and to apps that sent no list
     * (yet). FAILED when no connected app can take it.
     */
    private suspend fun tapIfSupported(id: Int): RideResult {
        precheck()?.let { return it }
        val st = server.status.value
        val to = st.clientIds.filter { c -> st.buttonsByClient[c]?.contains(id) ?: true }.toSet()
        if (to.isEmpty()) return RideResult.FAILED
        return tapLock.withLock { tap(id, releaseDelayMs, to) }
    }

    /** Press, [pauseMs], release; the release goes only to clients that got the press. */
    private suspend fun tap(id: Int, pauseMs: Long, only: Set<Long>? = null): RideResult {
        precheck()?.let { return it }
        val pressed = server.send(ObcFrames.button(id, true), only)
        if (pressed.isEmpty()) {
            return if (server.status.value.clients == 0) RideResult.NO_APP else RideResult.FAILED
        }
        delay(pauseMs)
        val released = server.send(ObcFrames.button(id, false), only = pressed)
        if (released.size < pressed.size) log("release reached ${released.size} of ${pressed.size} clients")
        return RideResult.SENT
    }

    private fun steerId(dir: SteerDir) =
        if (dir == SteerDir.LEFT) ObcFrames.BUTTON_STEER_LEFT else ObcFrames.BUTTON_STEER_RIGHT

    private fun buttonId(c: Command): Int = when (c) {
        Command.SHIFT_UP -> ObcFrames.BUTTON_SHIFT_UP
        Command.SHIFT_DOWN -> ObcFrames.BUTTON_SHIFT_DOWN
        Command.STEER_LEFT -> ObcFrames.BUTTON_STEER_LEFT
        Command.STEER_RIGHT -> ObcFrames.BUTTON_STEER_RIGHT
        Command.NAV_UP -> ObcFrames.BUTTON_NAV_UP
        Command.NAV_DOWN -> ObcFrames.BUTTON_NAV_DOWN
        Command.NAV_LEFT -> ObcFrames.BUTTON_NAV_LEFT
        Command.NAV_RIGHT -> ObcFrames.BUTTON_NAV_RIGHT
        Command.SELECT -> ObcFrames.BUTTON_SELECT
        Command.BACK -> ObcFrames.BUTTON_BACK
        Command.BRAKE -> ObcFrames.BUTTON_BRAKE
    }

    companion object {
        /** Press → release (constant; may become 0 if press and release in one TCP segment work). */
        const val RELEASE_DELAY_MS = 100L
        const val BIND_RETRY_MS = WifiTarget.BIND_RETRY_MS
    }
}
