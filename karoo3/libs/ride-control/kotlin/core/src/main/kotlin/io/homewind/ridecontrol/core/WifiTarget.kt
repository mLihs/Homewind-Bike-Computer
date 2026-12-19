// Written from the OpenBikeControl specification (MIT) and Homewind captures; contains no third-party implementation code.
//
// The Wi-Fi lifecycle and state of a network target, taken over unchanged from the
// Karoo app's DirectObcTarget (proven in the field) so both protocols share it.
package io.homewind.ridecontrol.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * While started, the link (server + announcement) runs only while Wi-Fi is up: Wi-Fi
 * down closes all clients, stops the server and withdraws the announcement; Wi-Fi up
 * starts both again. A failed start is retried every [retryMs] while Wi-Fi stays up.
 *
 * State: OFF (stopped), NO_WIFI, WAITING (no app since start), APP(name), LOST (an app
 * was there since start, none is now).
 */
abstract class WifiTarget(
    protected val wifiUp: StateFlow<Boolean>,
    private val scope: CoroutineScope,
    private val retryMs: Long = BIND_RETRY_MS,
    protected val log: (String) -> Unit = {},
    /** Automatic restarts after the link ended by itself: gap from retryMs, doubling up to this. */
    private val restartCapMs: Long = RESTART_CAP_MS,
    /** A link that stayed up this long resets the restart gap to retryMs. */
    private val restartStableMs: Long = RESTART_STABLE_MS,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) : RideTarget {
    /** What the link reports: is it running, is an app connected (and its display name). */
    data class LinkStatus(val running: Boolean = false, val connected: Boolean = false, val appName: String? = null)

    /** The link's status; must emit on every change. */
    protected abstract val linkStatus: Flow<LinkStatus>

    /** The link's status now. */
    protected abstract fun currentLink(): LinkStatus

    /**
     * Starts server and announcement; throws when the server cannot start. Called outside the
     * target's lock (it may block, e.g. while an old server thread ends); a stop() that came
     * meanwhile is followed by stopLink().
     */
    protected abstract fun startLink()

    /** Withdraws the announcement and stops the server (closes all clients). */
    protected abstract fun stopLink(reason: String)

    /** Short name for logs, e.g. "direct mode". */
    protected abstract val label: String

    private val _state = MutableStateFlow(RideState.OFF)
    override val state: StateFlow<RideState> = _state.asStateFlow()

    protected val lock = Any()
    private var job: Job? = null
    @Volatile private var stopping = false
    private val linkUp = java.util.concurrent.atomic.AtomicBoolean(false)   // started by bringUp, not yet brought down
    private val restart = MutableStateFlow(0)                              // bumped when the link ended by itself
    @Volatile private var runScope: CoroutineScope? = null
    @Volatile private var linkUpSince = 0L
    @Volatile private var restartGap = 0L                                  // last automatic restart gap; 0 = none yet

    /** stop() has begun: commands answer OFF; state written after a send must be dropped. */
    protected val stoppingNow: Boolean get() = stopping

    /** An app was connected since [start]: no app now means "lost", not "waiting". */
    private var hadApp = false

    protected val started: Boolean get() = synchronized(lock) { job != null }

    override fun start() {
        synchronized(lock) {
            if (job != null) return
            hadApp = false
            stopping = false
            onStart()
            log("$label start")
            restartGap = 0L
            job = scope.launch {
                runScope = this
                launchExtras(this)
                launch {
                    combine(wifiUp, restart) { up, _ -> up }
                        .collectLatest { up -> if (up) bringUp() else bringDown("Wi-Fi off") }
                }
                // The server ended by itself (e.g. its thread died): start it again while Wi-Fi is up.
                launch {
                    linkStatus.collect { st ->
                        if (!st.running && linkUp.compareAndSet(true, false)) linkEnded()
                    }
                }
                combine(wifiUp, linkStatus) { wifi, status -> stateFor(wifi, status) }
                    .collect { s ->
                        synchronized(lock) { if (job != null) _state.value = s }
                    }
            }
        }
    }

    override fun stop() {
        synchronized(lock) {
            if (job == null || stopping) return
            stopping = true   // commands answer OFF from here on
        }
        beforeStop() // must not block or wait for command locks
        val j = synchronized(lock) {
            val j = job ?: return
            job = null
            _state.value = RideState.OFF
            j
        }
        j.cancel()
        bringDown("stopped")
        log("$label stop")
    }

    /**
     * Called by stop() before the link goes down (e.g. to queue the release of held keys).
     * Commands already answer OFF. Must not block: stop() may be called on any thread.
     */
    protected open fun beforeStop() {}

    /** Called by start() before anything runs: reset per-start state (e.g. a held key left by a racing stop). */
    protected open fun onStart() {}

    /** Extra coroutines that run while started (cancelled by stop()). */
    protected open fun launchExtras(scope: CoroutineScope) {}

    /** OFF, NO_APP, or null when a command can go out. */
    protected fun precheck(): RideResult? {
        if (!started || stopping) return RideResult.OFF
        val status = currentLink()
        if (!wifiUp.value || !status.running || !status.connected) return RideResult.NO_APP
        return null
    }

    private suspend fun bringUp() {
        while (true) {
            if (!started) return
            // Outside the lock (startLink may block); a stop() that came meanwhile has run its
            // stopLink() already, so the link started here is stopped again.
            val ok = try {
                startLink()
                true
            } catch (e: Exception) {
                log("server start failed: $e; retry in $retryMs ms")
                false
            }
            if (ok) {
                linkUpSince = clock()
                linkUp.set(true)
                if (!started) {
                    linkUp.set(false)
                    stopLink("stopped while starting")
                    return
                }
                // It may have died already, before the flag was set (the collector missed it).
                if (!currentLink().running && linkUp.compareAndSet(true, false)) linkEnded()
                return
            }
            delay(retryMs) // cancelled by collectLatest when Wi-Fi changes
        }
    }

    /**
     * The link ended by itself (e.g. the server thread died) while it should run: withdraw what is
     * left (the announcement), then start it again after a gap: retryMs, doubling up to
     * restartCapMs while the link keeps dying soon; back to retryMs after it stayed up restartStableMs.
     */
    private fun linkEnded() {
        if (stopping || !started || !wifiUp.value) return
        val upFor = clock() - linkUpSince
        val previous = restartGap
        restartGap = if (previous == 0L || upFor >= restartStableMs) retryMs else minOf(previous * 2, restartCapMs)
        if (restartGap > previous && previous != 0L) {
            log("$label link ended again after $upFor ms; backing off, next start in $restartGap ms")
        } else if (restartGap != previous || upFor >= restartStableMs) {
            log("$label link ended unexpectedly; starting it again in $restartGap ms")
        }
        runCatching { stopLink("ended by itself") }.onFailure { log("stop after end failed: $it") }
        val gap = restartGap
        runScope?.launch {
            delay(gap)
            if (started && !stopping) restart.value = restart.value + 1
        }
    }

    private fun bringDown(reason: String) {
        linkUp.set(false)
        if (currentLink().running) log("server down: $reason")
        stopLink(reason)
    }

    private fun stateFor(wifi: Boolean, status: LinkStatus): RideState {
        if (!wifi) return RideState.NO_WIFI
        if (status.connected) {
            hadApp = true
            return RideState.app(status.appName ?: RideState.GENERIC_APP)
        }
        return if (hadApp) RideState.LOST else RideState.WAITING
    }

    companion object {
        const val BIND_RETRY_MS = 5_000L
        const val RESTART_CAP_MS = 60_000L
        const val RESTART_STABLE_MS = 30_000L
    }
}
