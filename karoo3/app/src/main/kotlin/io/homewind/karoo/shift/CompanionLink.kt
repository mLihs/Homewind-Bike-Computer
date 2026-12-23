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
import java.net.Inet4Address
import java.net.InetAddress
import kotlin.math.abs

/**
 * The Karoo side of Homewind's Companion ride control channel.
 *
 * - [start] / [stop]: for one Homewind address (another address = stop, then start), polls
 *   `GET /api/v1/state` every second and publishes [probe] (whether the Homewind runs Virtual
 *   Ride Control). In Companion mode the Karoo never runs its own server. Failed polls count only while the Karoo's Wi-Fi is
 *   up; a Homewind once seen stays [Probe.Feature] until [stop] (a silent Homewind never starts a
 *   second controller), [Probe.Unreachable] only when it never answered since [start].
 * - [setSending] on (the Companion target is selected): keeps a session (session call, 2 s limit,
 *   Retry-After, back-off on refusals, no fight with another live companion) and sends over UDP:
 *   keep-alives at 4 Hz, the bar angle on change, shift / turn events 3 times with the same id.
 *
 * Blocking I/O runs on [Dispatchers.IO]; every write after a blocking call checks the generation
 * ([gen]) so a call still running when [stop] came changes nothing. The token is never logged.
 */
class CompanionLink(
    private val wifiUp: StateFlow<Boolean>,
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    private val log: (String) -> Unit,
) {
    sealed class Probe {
        /** No answer yet since [start]. */
        object Unknown : Probe()
        /** Two polls in a row failed with Wi-Fi up and no answer since [start]. */
        object Unreachable : Probe()
        /** Firmware without Virtual Ride Control (no `rc` / `rc_sess`, or the session call answered 404). */
        object NoFeature : Probe()
        data class Feature(val info: Info) : Probe()
    }

    private val _probe = MutableStateFlow<Probe>(Probe.Unknown)
    val probe: StateFlow<Probe> = _probe.asStateFlow()

    /** Own token held and Homewind confirms it (last poll). */
    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    /** Homewind answered the last poll (inside lock). */
    private var reachable = false

    /** Never answered since [start], or no answer for longer than one lost poll or two. */
    val silent: Boolean
        get() = synchronized(lock) {
            _probe.value == Probe.Unreachable || (_probe.value != Probe.Unknown && !answeredLately())
        }

    /** The last answered poll is recent enough to keep sending (inside lock). */
    private fun answeredLately() = clock() - lastPollOkAt < CONNECTED_GRACE_MS

    private val lock = Any()
    private var gen = 0L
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
    private var refusals = 0
    private var lastRefusal: String? = null
    private var sessionEndpoint = true
    private var lastSteerAt = Long.MIN_VALUE / 2
    private var lastSteerTenths: Int? = null
    private var sendFailLogged = false
    /** Time of the last answered state poll (inside lock). */
    private var lastPollOkAt = Long.MIN_VALUE / 2
    private var socket: DatagramSocket? = null

    /** Current bar angle in 0.1 degree (right positive); 0 while steering is off. */
    @Volatile private var angleTenths = 0

    @Volatile var sending = false
        private set

    fun start(host: String) = synchronized(lock) {
        if (pollJob != null) return
        gen++
        sessionEndpoint = true
        refusals = 0
        retryUntil = 0L
        reachable = false
        _probe.value = Probe.Unknown
        val g = gen
        pollJob = scope.launch(Dispatchers.IO) { pollLoop(host, g) }
    }

    fun stop() {
        setSending(false)
        synchronized(lock) {
            gen++
            pollJob?.cancel()
            pollJob = null
            reachable = false
            token = null
            target = null
            _probe.value = Probe.Unknown
            _connected.value = false
        }
    }

    /** The Companion target is selected (true) or not; off sends a straight angle once. */
    fun setSending(on: Boolean) {
        val tok: Long?
        val addr: InetAddress?
        val p: Int
        val seq: Int
        synchronized(lock) {
            if (sending == on) return
            sending = on
            if (on) {
                udpJob = scope.launch(Dispatchers.IO) { udpLoop() }
                return
            }
            udpJob?.cancel()
            udpJob = null
            socket?.close()
            socket = null
            // Let go at once rather than after Homewind's 1.5 s.
            tok = if (_connected.value) token else null
            addr = target
            p = port
            steerSeq = (steerSeq + 1) and 0xFFFF
            seq = steerSeq
            lastSteerTenths = 0
        }
        if (tok == null || addr == null) return
        // Off the caller's thread (shutdown runs on the main thread); own short-lived socket.
        scope.launch(Dispatchers.IO) {
            try {
                DatagramSocket().use { s ->
                    val data = CompanionProtocol.packet(CompanionProtocol.STEER, tok, seq, 0, 0)
                    s.send(DatagramPacket(data, data.size, addr, p))
                }
            } catch (e: Exception) {
                log("companion: final straight not sent: ${e.javaClass.simpleName}")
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
     * the first copy went out; later copies stop if the session ends in between.
     */
    suspend fun event(type: Int): Boolean {
        val id: Int
        val tok: Long
        synchronized(lock) {
            tok = token ?: return false
            if (!_connected.value || !sending || !answeredLately()) return false
            eventId = (eventId + 1) and 0xFFFF
            id = eventId
        }
        val sendCopy = {
            synchronized(lock) { token == tok && _connected.value && sending && send(type, 0, eventIdOverride = id) }
        }
        if (!sendCopy()) return false
        repeat(CompanionProtocol.EVENT_COPIES - 1) {
            delay(CompanionProtocol.EVENT_GAP_MS)
            if (!sendCopy()) return true // session ended in between: the first copy went out
        }
        return true
    }

    // ---- poll and session ------------------------------------------------------------------

    private suspend fun pollLoop(h: String, g: Long) {
        var failures = 0
        var wifiUpAt = if (wifiUp.value) clock() - WIFI_SETTLE_MS else -1L
        while (currentCoroutineContext().isActive) {
            val result = try {
                HomewindHttp.get(h, StateParser.PATH)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            val now = clock()
            synchronized(lock) {
                if (g != gen) return
                if (result != null && CompanionProtocol.stateAnswered(result.first, result.second, _probe.value is Probe.Feature)) {
                    failures = 0
                    lastPollOkAt = now
                    if (wifiUpAt < 0) wifiUpAt = now
                    reachable = true
                    val info = if (sessionEndpoint && result.first == 200) CompanionProtocol.parseState(result.second) else null
                    val next = if (info == null) Probe.NoFeature else Probe.Feature(info)
                    val prevInfo = (_probe.value as? Probe.Feature)?.info
                    if (info != null && (prevInfo?.rc != info.rc || prevInfo.karooInput != info.karooInput)) {
                        // Homewind changed (ready after a boot, input back to Karoo): try again now.
                        refusals = 0
                        retryUntil = 0L
                    }
                    if (next != _probe.value) logProbe(next)
                    _probe.value = next
                } else {
                    reachable = false
                    if (!wifiUp.value) wifiUpAt = -1L else if (wifiUpAt < 0) wifiUpAt = now
                    // Right after Wi-Fi comes up the first requests often fail (address, ARP):
                    // count failures only once it has been up for WIFI_SETTLE_MS.
                    if (wifiUp.value && now - wifiUpAt >= WIFI_SETTLE_MS) {
                        failures++
                        val p = _probe.value
                        // Once Homewind answered in this run it stays the controller: a silent
                        // Homewind (measured 2026-12-21: up to ~25 s, its app lost at the same time)
                        // comes back with the same session; a Karoo server meanwhile would be a
                        // second controller. The route is decided afresh at the next start.
                        val gone = p == Probe.Unknown && failures >= 2
                        if (gone) {
                            log("companion: Homewind not reachable")
                            _probe.value = Probe.Unreachable
                        }
                    } else {
                        // Karoo Wi-Fi off: nothing is known about Homewind, no decision either way.
                        failures = 0
                    }
                }
            }
            if (sending) session(h, g) else synchronized(lock) { if (g == gen) _connected.value = false }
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

    private fun session(h: String, g: Long) {
        val now = clock()
        val register: Boolean
        synchronized(lock) {
            if (g != gen) return
            val info = info()
            if (info != null && !reachable && token != null && now - lastPollOkAt < CONNECTED_GRACE_MS) {
                // One slow or lost poll (Homewind's Wi-Fi sleeps while BLE runs): stay connected and
                // keep sending; Homewind's own 3 s liveness decides, not a single HTTP timeout.
                return
            }
            if (info == null || !reachable) {
                // Old firmware, or Homewind silent: nothing goes out until it answers again.
                if (info == null && token != null && _probe.value == Probe.NoFeature) dropToken("no feature")
                if (_connected.value) log("companion: Homewind silent, sending paused")
                _connected.value = false
                return
            }
            if (token != null && !info.sess) dropToken("session ended at Homewind")
            _connected.value = CompanionProtocol.connected(info, token != null)
            register = CompanionProtocol.shouldRegister(info, token != null) &&
                now >= lastSessionAt + CompanionProtocol.SESSION_MIN_GAP_MS && now >= retryUntil
            if (register) lastSessionAt = now
        }
        if (register) callSession(h, g, now)
    }

    private fun dropToken(why: String) {
        token = null
        target = null
        _connected.value = false
        log("companion: $why")
    }

    private fun callSession(h: String, g: Long, now: Long) {
        // The session is bound to the Karoo's IPv4 address; UDP goes to Homewind's IPv4 address.
        val addr = try {
            InetAddress.getAllByName(h.substringBefore(':')).firstOrNull { it is Inet4Address }
        } catch (e: Exception) {
            null
        }
        if (addr == null) {
            synchronized(lock) { if (g == gen) refused(now, "no IPv4 address for Homewind") }
            return
        }
        val request = Request.Builder()
            .url("http://$h${CompanionProtocol.SESSION_PATH}")
            .header("X-Homewind", "1")
            .post(ByteArray(0).toRequestBody())
            .build()
        try {
            HomewindHttp.client.newCall(request).execute().use { r ->
                val body = r.body?.string().orEmpty()
                val retryAfter = r.header("Retry-After")?.trim()?.toLongOrNull()
                synchronized(lock) {
                    if (g != gen || !sending) return // stopped meanwhile: keep nothing
                    when (r.code) {
                        200 -> {
                            val s = CompanionProtocol.parseSession(body)
                            if (s == null) {
                                refused(now, "session answer not understood")
                                return
                            }
                            token = s.first
                            port = s.second
                            target = addr
                            // New session: Homewind takes any first seq; counters restart.
                            steerSeq = 0
                            eventId = 0
                            lastSteerTenths = null
                            refusals = 0
                            lastRefusal = null
                            // Counts as connected until the next poll confirms it (rc_sess=1).
                            _connected.value = info()?.let { CompanionProtocol.connected(it.copy(sess = true), true) } == true
                            log("companion: session started (port ${s.second})")
                        }
                        429 -> {
                            val wait = (retryAfter ?: 2).coerceIn(1, 60)
                            retryUntil = now + wait * 1_000
                            log("companion: session 429, retry in ${wait}s")
                        }
                        404 -> {
                            // Endpoint missing: no Virtual Ride Control until the next start.
                            sessionEndpoint = false
                            log("companion: session 404 (firmware without the feature)")
                            _probe.value = Probe.NoFeature
                        }
                        else -> refused(now, "session ${r.code} ${body.lineSequence().firstOrNull().orEmpty().take(40)}")
                    }
                }
            }
        } catch (e: Exception) {
            synchronized(lock) { if (g == gen) refused(now, "session call failed: ${e.javaClass.simpleName}") }
        }
    }

    /** 403 / 409 / 503 or a failed call (inside [lock]): back off 5 s, from the 4th in a row 10 s; log changes only. */
    private fun refused(now: Long, why: String) {
        refusals++
        retryUntil = now + if (refusals > 3) 10_000L else 5_000L
        if (why != lastRefusal) log("companion: $why")
        lastRefusal = why
    }

    // ---- UDP ---------------------------------------------------------------------------------

    private suspend fun udpLoop() {
        while (currentCoroutineContext().isActive && sending) {
            synchronized(lock) {
                if (_connected.value && !answeredLately()) {
                    // A hanging poll must not stretch the limit: checked here, not only after it.
                    log("companion: Homewind silent, sending paused")
                    _connected.value = false
                }
                if (sending && _connected.value && token != null) {
                    val now = clock()
                    val a = angleTenths
                    val app = info()?.rc == Rc.APP
                    val last = lastSteerTenths
                    // Steer and keep-alive are the angle samples; events do not reset this timer.
                    if (app && (last == null || abs(a - last) >= CompanionProtocol.STEER_STEP_TENTHS) &&
                        now - lastSteerAt >= CompanionProtocol.STEER_MIN_GAP_MS
                    ) {
                        send(CompanionProtocol.STEER, a)
                    } else if (now - lastSteerAt >= CompanionProtocol.KEEP_ALIVE_MS) {
                        send(CompanionProtocol.KEEP_ALIVE, a)
                    }
                }
            }
            delay(TICK_MS)
        }
    }

    /**
     * One packet (inside [lock]). Steer and keep-alive count the shared steer seq; events carry
     * [eventIdOverride]. False on a send error (logged once per run of errors).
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
        if (isSteer) lastSteerAt = clock() // also on failure: retry at the keep-alive rate, not every tick
        return try {
            val s = socket ?: DatagramSocket().also { socket = it }
            s.send(DatagramPacket(data, data.size, addr, port))
            if (isSteer) {
                steerSeq = seq
                lastSteerTenths = value
            }
            sendFailLogged = false
            true
        } catch (e: Exception) {
            if (!sendFailLogged) log("companion: UDP send failed: ${e.javaClass.simpleName}")
            sendFailLogged = true
            socket?.close()
            socket = null
            false
        }
    }

    private companion object {
        const val TICK_MS = 25L
        /** Failed polls this long after the last answer keep a session connected (and sending). */
        const val CONNECTED_GRACE_MS = 6_000L
        /** Failed polls count only once the Karoo's Wi-Fi has been up this long. */
        const val WIFI_SETTLE_MS = 5_000L
    }
}
