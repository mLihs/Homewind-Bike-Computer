// Written from the OpenBikeControl specification (MIT) and Homewind captures; contains no third-party implementation code.
package io.homewind.karoo.shift

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Direct mode: the Karoo itself is the OBC controller. [ObcServer] takes the app connections,
 * [ServiceAnnouncer] announces `_openbikecontrol._tcp` with the bound port.
 *
 * While started, the server runs only while Wi-Fi is up: Wi-Fi down closes all clients,
 * stops the server and withdraws the announcement; Wi-Fi up starts both again.
 *
 * A shift is press, [releaseDelayMs] pause, release, each as its own write. MyWhoosh shifts on
 * the press; the release triggers nothing there but the spec asks for it. The release goes only
 * to clients that got the press and are still connected.
 */
class DirectObcTarget(
    private val server: ObcServer,
    private val announcer: ServiceAnnouncer,
    private val wifiUp: StateFlow<Boolean>,
    private val scope: CoroutineScope,
    private val releaseDelayMs: Long = RELEASE_DELAY_MS,
    private val retryMs: Long = BIND_RETRY_MS,
    private val log: (String) -> Unit = {},
) : ShiftTarget {
    private val _state = MutableStateFlow(ShiftState.OFF)
    override val state: StateFlow<ShiftState> = _state.asStateFlow()

    private val lock = Any()
    private var job: Job? = null

    /** An app was connected since [start]: no app now means "lost", not "waiting". */
    private var hadApp = false

    override fun start() {
        synchronized(lock) {
            if (job != null) return
            hadApp = false
            log("direct mode start")
            job = scope.launch {
                launch { wifiUp.collectLatest { up -> if (up) bringUp() else bringDown("Wi-Fi off") } }
                combine(wifiUp, server.status) { wifi, status -> stateFor(wifi, status) }
                    .collect { s ->
                        synchronized(lock) { if (job != null) _state.value = s }
                    }
            }
        }
    }

    override fun stop() {
        val j = synchronized(lock) {
            val j = job ?: return
            job = null
            _state.value = ShiftState.OFF
            j
        }
        j.cancel()
        bringDown("stopped")
        log("direct mode stop")
    }

    override suspend fun shift(dir: ShiftDir): ShiftResult {
        if (synchronized(lock) { job == null }) return ShiftResult.OFF
        val status = server.status.value
        if (!wifiUp.value || !status.running || status.clients == 0) return ShiftResult.NO_APP
        val pressed = server.send(ObcFrames.press(dir))
        if (pressed.isEmpty()) {
            return if (server.status.value.clients == 0) ShiftResult.NO_APP else ShiftResult.FAILED
        }
        delay(releaseDelayMs)
        val released = server.send(ObcFrames.release(dir), only = pressed)
        if (released.size < pressed.size) log("release reached ${released.size} of ${pressed.size} clients")
        return ShiftResult.SENT
    }

    /** Starts server and announcement; a failed bind is retried while Wi-Fi stays up. */
    private suspend fun bringUp() {
        while (true) {
            // Under the lock, so a concurrent stop() cannot leave a server or an announcement behind.
            val started = synchronized(lock) {
                if (job == null) return
                try {
                    val port = server.start()
                    runCatching { announcer.announce(port) }.onFailure { log("announce failed: $it") }
                    true
                } catch (e: Exception) {
                    log("server start failed: $e; retry in $retryMs ms")
                    false
                }
            }
            if (started) return
            delay(retryMs) // cancelled by collectLatest when Wi-Fi changes
        }
    }

    private fun bringDown(reason: String) {
        runCatching { announcer.withdraw() }.onFailure { log("withdraw failed: $it") }
        if (server.status.value.running) log("server down: $reason")
        server.stop() // closes all clients
    }

    private fun stateFor(wifi: Boolean, status: ObcServer.Status): ShiftState {
        if (!wifi) return ShiftState.NO_WIFI
        if (status.clients > 0) {
            hadApp = true
            return ShiftState.app(ObcFrames.displayName(status.appId))
        }
        return if (hadApp) ShiftState.LOST else ShiftState.WAITING
    }

    companion object {
        /** Press → release (constant; may become 0 if press and release in one TCP segment work). */
        const val RELEASE_DELAY_MS = 100L
        const val BIND_RETRY_MS = 5_000L
    }
}
