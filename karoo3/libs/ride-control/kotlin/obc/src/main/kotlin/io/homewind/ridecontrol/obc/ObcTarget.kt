// Written from the OpenBikeControl specification (MIT) and Homewind captures; contains no third-party implementation code.
package io.homewind.ridecontrol.obc

import io.homewind.ridecontrol.core.Announcement
import io.homewind.ridecontrol.core.Announcer
import io.homewind.ridecontrol.core.Command
import io.homewind.ridecontrol.core.NavDir
import io.homewind.ridecontrol.core.RideResult
import io.homewind.ridecontrol.core.ShiftDir
import io.homewind.ridecontrol.core.SteerDir
import io.homewind.ridecontrol.core.WifiTarget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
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
 * The device is the OBC controller itself (the Karoo app's DirectObcTarget, ported with its
 * behaviour unchanged): [ObcServer] takes the app connections, [announcer] announces
 * `_openbikecontrol._tcp` with the bound port, only while Wi-Fi is up (see [WifiTarget]).
 *
 * - A shift is press, [releaseDelayMs] pause, release, each as its own write. The release goes
 *   only to clients that got the press and are still connected.
 * - Steering is held: steer(LEFT) presses 0x18 and keeps it until steer(NONE) or RIGHT (0x19).
 *   An app that connects while a key is held gets the press too. turn() is one press of the key
 *   for holdMs; it is refused (FAILED) while the bar holds a key.
 * - nav / select / back are taps of the spec's buttons 0x10-0x15 (not yet tried with an app).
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
) : WifiTarget(wifiUp, scope, retryMs, log) {
    override val label = "direct mode"

    private val steerLock = Mutex()
    private val tapLock = Mutex()           // one button tap (shift, nav, select, back) at a time
    @Volatile private var held = SteerDir.NONE        // written under steerLock (and by beforeStop)
    @Volatile private var heldTo = emptySet<Long>()   // clients that got the held press
    private var tapOwns = false             // the held key was pressed by turn(); guarded by steerLock
    private val turnToken = java.util.concurrent.atomic.AtomicReference<Any?>(null)   // the running turn; cleared by start / stop
    private val pressGate = Any()           // recording a held press and queueing it vs. beforeStop()'s release
    // Bumped by start and stop: a press that waited on the server while a whole stop() ran sees
    // it changed and leaves the state alone (stop already released and reset it).
    private val epoch = java.util.concurrent.atomic.AtomicInteger()
    /** Tests only: runs between the precheck and the queueing of a press. */
    @Volatile internal var pressGapHookForTest: (() -> Unit)? = null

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
    }

    override fun launchExtras(scope: CoroutineScope) {
        scope.launch { server.status.collect { pressHeldForNewApps(it) } }
    }

    override fun onStart() {
        epoch.incrementAndGet()
        turnToken.set(null)
        held = SteerDir.NONE
        heldTo = emptySet()
        tapOwns = false
    }

    override fun beforeStop() {
        epoch.incrementAndGet()
        turnToken.set(null)   // a running turn neither blocks new turns after a restart nor releases anything
        // Release a held steer key before the clients are closed, without the steer lock and
        // without blocking: the release is queued on the server thread ahead of its stop task.
        // Under pressGate: a press that steerLocked() recorded is already queued, so the release
        // goes out after it (never a release before its press, or a press left alone).
        synchronized(pressGate) {
            val h = held
            val to = heldTo
            held = SteerDir.NONE
            heldTo = emptySet()
            if (h != SteerDir.NONE && to.isNotEmpty()) server.sendLater(ObcFrames.steer(h, pressed = false), only = to)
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
    override suspend fun steer(dir: SteerDir): RideResult = steerLock.withLock {
        tapOwns = false
        steerLocked(dir)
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
                precheck()?.let { return@withLock it }
                if (held != SteerDir.NONE) {
                    log("turn $dir skipped: bar holds $held")
                    return@withLock RideResult.FAILED
                }
                val res = steerLocked(dir)
                if (res == RideResult.SENT) tapOwns = true
                res
            }
            if (r != RideResult.SENT) return r
            delay(holdMs)
            // A turn that outlived a stop() (and maybe a new start) lets nothing go.
            steerLock.withLock { if (turnToken.get() === me && tapOwns && held == dir) steerLocked(SteerDir.NONE) }
            return RideResult.SENT
        } finally {
            turnToken.compareAndSet(me, null)   // a turn from before a restart clears nothing
        }
    }

    override suspend fun releaseAll() {
        steerLock.withLock {
            tapOwns = false
            if (held != SteerDir.NONE) steerLocked(SteerDir.NONE)
        }
    }

    // ---- internals ------------------------------------------------------------------------

    private suspend fun steerLocked(dir: SteerDir): RideResult {
        val ep = epoch.get()
        when (val pre = precheck()) {
            RideResult.OFF -> { held = SteerDir.NONE; heldTo = emptySet(); return pre }
            // No app: the bar's state is kept and pressed when an app connects.
            RideResult.NO_APP -> { held = dir; heldTo = emptySet(); return pre }
            else -> Unit
        }
        if (dir == held) return RideResult.SENT
        if (dir == SteerDir.NONE) tapOwns = false
        if (held != SteerDir.NONE) {
            val released = server.send(ObcFrames.steer(held, pressed = false), only = heldTo)
            if (released.size < heldTo.size) log("steer release reached ${released.size} of ${heldTo.size} clients")
            held = SteerDir.NONE
            heldTo = emptySet()
        }
        if (dir == SteerDir.NONE) return RideResult.SENT
        pressGapHookForTest?.invoke()
        // Recorded and queued in one step (pressGate), checked against stop() in the same step:
        // a beforeStop() that ran since this call began found nothing held and released nothing,
        // so nothing may be queued then; one that runs later sees the key and queues its release
        // after the press (to the clients connected now, which are the ones the press goes to).
        val queued = synchronized(pressGate) {
            if (epoch.get() != ep || stoppingNow) return RideResult.OFF
            held = dir
            heldTo = server.status.value.clientIds
            server.sendQueued(ObcFrames.steer(dir, pressed = true))
        }
        val pressed = queued?.await() ?: emptySet()
        if (pressed.isEmpty()) {
            if (held == dir) { held = SteerDir.NONE; heldTo = emptySet() }
            return if (server.status.value.clients == 0) RideResult.NO_APP else RideResult.FAILED
        }
        // stop() came after the press was queued: its beforeStop() saw the key (or will) and queues
        // the release after the press; state is reset by it (and by a new start), not here.
        if (epoch.get() != ep || stoppingNow) return RideResult.OFF
        if (held == dir) heldTo = pressed   // unless stop() took it meanwhile
        return RideResult.SENT
    }

    /** An app that connected while a key is held gets the press too. */
    private suspend fun pressHeldForNewApps(status: ObcServer.Status) {
        if (!status.running || status.clients == 0) return
        steerLock.withLock {
            if (held == SteerDir.NONE) return@withLock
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
    }

    companion object {
        /** Press → release (constant; may become 0 if press and release in one TCP segment work). */
        const val RELEASE_DELAY_MS = 100L
        const val BIND_RETRY_MS = WifiTarget.BIND_RETRY_MS
    }
}
