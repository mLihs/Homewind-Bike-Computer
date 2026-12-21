// Written from Homewind's Companion ride control hand-over (KAROO_COMPANION_RIDE_CONTROL.md, package 4); Homewind's own protocol.
package io.homewind.karoo.shift

import io.homewind.karoo.core.StateParser
import io.homewind.karoo.net.HomewindHttp
import io.homewind.karoo.shift.CompanionProtocol.Info
import io.homewind.karoo.shift.CompanionProtocol.Rc
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import kotlin.math.abs

/**
 * The Karoo side of Homewind's Companion ride control channel.
 *
 * - [start] / [stop]: polls `GET /api/v1/state` every second and publishes [probe] (whether the
 *   Homewind runs Virtual Ride Control). ShiftRuntime decides from it whether the Karoo's own
 *   server may run (never both as controller).
 * - [sending] on (the Companion target is selected): keeps a session (session call, 2 s limit,
 *   Retry-After, no fight with another live companion) and sends over UDP: keep-alives at 4 Hz,
 *   the bar angle on change, shift / turn events 3 times with the same id.
 *
 * Blocking I/O runs on [Dispatchers.IO]. The token is never logged.
 */
class CompanionLink(
    private val host: () -> String?,
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    private val log: (String) -> Unit,
) {
    sealed class Probe {
        /** No answer yet since [start]. */
        object Unknown : Probe()
        /** Two polls in a row failed and nothing was known before. */
        object Unreachable : Probe()
        /** Homewind answers without `rc` / `rc_sess`: firmware without Virtual Ride Control. */
        object NoFeature : Probe()
        data class Feature(val info: Info) : Probe()
    }

    private val _probe = MutableStateFlow<Probe>(Probe.Unknown)
    val probe: StateFlow<Probe> = _probe.asStateFlow()

    /** True while own token held and Homewind confirms it (last poll). */
    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    /** Homewind answered the last poll. */
    @Volatile var reachable = false
        private set

    private val lock = Any()
    private var pollJob: Job? = null
    private var udpJob: Job? = null

    // Session and counters (inside lock).
    private var token: Long? = null
    private var port = CompanionProtocol.DEFAULT_PORT
    private var target: InetAddress? = null
    private var steerSeq = 0
    private var eventId = 0
    private var lastSessionAt = Long.MIN_VALUE / 2
    private var retryUntil = 0L
    private var lastSentAt = Long.MIN_VALUE / 2
    private var lastSteerAt = Long.MIN_VALUE / 2
    private var lastSteerTenths: Int? = null
    private var socket: DatagramSocket? = null

    /** Current bar angle in 0.1 degree (right positive); 0 while steering is off. */
    @Volatile private var angleTenths = 0

    @Volatile var sending = false
        private set

    fun start() = synchronized(lock) {
        if (pollJob?.isActive == true) return
        _probe.value = Probe.Unknown
        pollJob = scope.launch(Dispatchers.IO) { pollLoop() }
    }

    fun stop() {
        setSending(false)
        synchronized(lock) {
            pollJob?.cancel()
            pollJob = null
            reachable = false
            _probe.value = Probe.Unknown
            _connected.value = false
        }
    }

    /** The Companion target is selected (true) or not; off sends a straight angle once. */
    fun setSending(on: Boolean) {
        synchronized(lock) {
            if (sending == on) return
            sending = on
            if (on) {
                udpJob = scope.launch(Dispatchers.IO) { udpLoop() }
            } else {
                udpJob?.cancel()
                udpJob = null
                if (_connected.value) send(CompanionProtocol.STEER, 0) // let go at once, not after 1.5 s
                socket?.close()
                socket = null
            }
        }
    }

    fun setAngle(angleDeg: Double) {
        angleTenths = CompanionProtocol.tenths(angleDeg)
    }

    /** Current bar angle in degrees (for the turn rule). */
    val angle: Double get() = angleTenths / 10.0

    fun info(): Info? = (probe.value as? Probe.Feature)?.info

    /**
     * Shift or turn: 3 copies, [CompanionProtocol.EVENT_GAP_MS] apart, same event id. True when
     * the first copy went out; the copies stop if the session ends in between.
     */
    suspend fun event(type: Int): Boolean {
        val id: Int
        val tok: Long
        synchronized(lock) {
            tok = token ?: return false
            if (!_connected.value) return false
            eventId = (eventId + 1) and 0xFFFF
            id = eventId
        }
        val sendCopy = {
            synchronized(lock) { token == tok && _connected.value && send(type, 0, eventIdOverride = id) }
        }
        if (!sendCopy()) return false
        repeat(CompanionProtocol.EVENT_COPIES - 1) {
            delay(CompanionProtocol.EVENT_GAP_MS)
            if (!sendCopy()) return true // session ended in between: the first copy went out
        }
        return true
    }

    // ---- poll and session ------------------------------------------------------------------

    private suspend fun pollLoop() {
        var failures = 0
        while (currentCoroutineContext().isActive) {
            val h = host()
            if (h != null) {
                val result = try {
                    HomewindHttp.get(h, StateParser.PATH)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
                if (result != null && result.first == 200 && "v=" in result.second) {
                    failures = 0
                    reachable = true
                    val info = CompanionProtocol.parseState(result.second)
                    val next = if (info == null) Probe.NoFeature else Probe.Feature(info)
                    if (next != _probe.value) logProbe(next)
                    _probe.value = next
                } else {
                    failures++
                    reachable = false
                    if (failures == 2 && _probe.value == Probe.Unknown) {
                        log("companion: Homewind not reachable")
                        _probe.value = Probe.Unreachable
                    }
                }
                if (sending) session(h)
                else _connected.value = false
            }
            delay(CompanionProtocol.POLL_MS)
        }
    }

    private fun logProbe(p: Probe) {
        when (p) {
            is Probe.Feature -> with(p.info) {
                log("companion: rc=${rc.name.lowercase()} proto=${proto ?: "-"} input=${if (karooInput) "karoo" else "touch"} comp=${if (comp) 1 else 0} sess=${if (sess) 1 else 0} app=${app.ifEmpty { "-" }}")
            }
            Probe.NoFeature -> log("companion: firmware without Virtual Ride Control")
            Probe.Unreachable -> log("companion: Homewind not reachable")
            Probe.Unknown -> Unit
        }
    }

    private fun session(h: String) {
        val info = info()
        val now = clock()
        val register: Boolean
        synchronized(lock) {
            if (info == null || !reachable) {
                // Old firmware, or Homewind silent: nothing goes out until it answers again.
                if (info == null && token != null) dropToken("no feature")
                _connected.value = false
                return
            }
            if (token != null && !info.sess) dropToken("session ended at Homewind")
            _connected.value = CompanionProtocol.connected(info, token != null)
            register = CompanionProtocol.shouldRegister(info, token != null) &&
                now >= lastSessionAt + CompanionProtocol.SESSION_MIN_GAP_MS && now >= retryUntil
            if (register) lastSessionAt = now
        }
        if (register) callSession(h, now)
    }

    private fun dropToken(why: String) {
        token = null
        target = null
        log("companion: $why")
    }

    private fun callSession(h: String, now: Long) {
        val request = Request.Builder()
            .url("http://$h${CompanionProtocol.SESSION_PATH}")
            .header("X-Homewind", "1")
            .post(ByteArray(0).toRequestBody())
            .build()
        try {
            HomewindHttp.client.newCall(request).execute().use { r ->
                val body = r.body?.string().orEmpty()
                when (r.code) {
                    200 -> {
                        val s = CompanionProtocol.parseSession(body)
                        if (s == null) {
                            log("companion: session answer not understood")
                            return
                        }
                        val addr = InetAddress.getByName(h.substringBefore(':'))
                        synchronized(lock) {
                            token = s.first
                            port = s.second
                            target = addr
                            // New session: Homewind takes any first seq; counters restart.
                            steerSeq = 0
                            eventId = 0
                            lastSteerTenths = null
                            // Counts as connected until the next poll confirms it (rc_sess=1).
                            _connected.value = info()?.let { CompanionProtocol.connected(it.copy(sess = true), true) } == true
                        }
                        log("companion: session started (port ${s.second})")
                    }
                    429 -> {
                        val wait = r.header("Retry-After")?.trim()?.toLongOrNull() ?: 2
                        synchronized(lock) { retryUntil = now + wait.coerceIn(1, 60) * 1_000 }
                        log("companion: session 429, retry in ${wait}s")
                    }
                    404 -> {
                        log("companion: session 404 (firmware without the feature)")
                        _probe.value = Probe.NoFeature
                    }
                    else -> log("companion: session ${r.code} ${body.lineSequence().firstOrNull().orEmpty().take(40)}")
                }
            }
        } catch (e: Exception) {
            log("companion: session call failed: ${e.javaClass.simpleName}")
        }
    }

    // ---- UDP ---------------------------------------------------------------------------------

    private suspend fun udpLoop() {
        while (currentCoroutineContext().isActive && sending) {
            synchronized(lock) {
                if (_connected.value && token != null) {
                    val now = clock()
                    val a = angleTenths
                    val app = info()?.rc == Rc.APP
                    val last = lastSteerTenths
                    if (app && (last == null || abs(a - last) >= CompanionProtocol.STEER_STEP_TENTHS) &&
                        now - lastSteerAt >= CompanionProtocol.STEER_MIN_GAP_MS
                    ) {
                        send(CompanionProtocol.STEER, a)
                    } else if (now - lastSentAt >= CompanionProtocol.KEEP_ALIVE_MS) {
                        send(CompanionProtocol.KEEP_ALIVE, a)
                    }
                }
            }
            delay(TICK_MS)
        }
    }

    /**
     * One packet (inside [lock]). Steer and keep-alive count the shared steer seq; events carry
     * [eventIdOverride]. False on a send error.
     */
    private fun send(type: Int, value: Int, eventIdOverride: Int = 0): Boolean {
        val tok = token ?: return false
        val addr = target ?: return false
        val isSteer = type == CompanionProtocol.STEER || type == CompanionProtocol.KEEP_ALIVE
        val seq = if (isSteer) ((steerSeq + 1) and 0xFFFF) else 0
        val data = CompanionProtocol.packet(
            type, tok, seq,
            if (isSteer) value else 0,
            if (isSteer) 0 else eventIdOverride,
        )
        return try {
            val s = socket ?: DatagramSocket().also { socket = it }
            s.send(DatagramPacket(data, data.size, addr, port))
            val now = clock()
            lastSentAt = now
            if (isSteer) {
                steerSeq = seq
                lastSteerAt = now
                lastSteerTenths = value
            }
            true
        } catch (e: Exception) {
            log("companion: UDP send failed: ${e.javaClass.simpleName}")
            socket?.close()
            socket = null
            false
        }
    }

    private companion object {
        const val TICK_MS = 25L
    }
}
