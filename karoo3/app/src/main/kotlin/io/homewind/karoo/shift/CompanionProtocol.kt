// Written from Homewind's Companion ride control hand-over (KAROO_COMPANION_RIDE_CONTROL.md, package 4); Homewind's own protocol.
package io.homewind.karoo.shift

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Homewind Virtual Ride Control, Companion channel (Homewind firmware with `rc*` state keys):
 * Homewind runs the OBC / Zwift server, the Karoo only sends shifts, turns and the bar angle
 * over UDP after a session call. Pure logic, no Android, no I/O.
 */
object CompanionProtocol {
    const val SESSION_PATH = "/api/v1/action/ridecontrol/session"
    const val DEFAULT_PORT = 47112

    // Packet types.
    const val STEER = 1
    const val SHIFT_UP = 2
    const val SHIFT_DOWN = 3
    const val TURN_LEFT = 4
    const val TURN_RIGHT = 5
    const val KEEP_ALIVE = 6

    const val PACKET_SIZE = 16

    /** Each event goes out this often, [EVENT_GAP_MS] apart, with the same event id. */
    const val EVENT_COPIES = 3
    const val EVENT_GAP_MS = 30L

    /** Keep-alive when nothing else went out for this long (4 Hz). */
    const val KEEP_ALIVE_MS = 250L
    /**
     * Steer packet when the angle moved by this much (0.1 degree units: 1 degree) ... The hand-over
     * allows 0.5 degree up to 20 Hz; Homewind smooths about 100 ms and receives in 100-300 ms bursts
     * while BLE runs, so more only loads its Wi-Fi (maintainer 2026-12-21).
     */
    const val STEER_STEP_TENTHS = 10
    /** ... at most this often (10 Hz). */
    const val STEER_MIN_GAP_MS = 100L

    /** State poll while the channel runs (the reference sender polls every second). */
    const val POLL_MS = 1_000L
    /** Never call the session faster (Homewind answers 429 below 2 s). */
    const val SESSION_MIN_GAP_MS = 2_000L

    /**
     * One 16-byte packet, little endian: 'H' 'W' version 1, [type], [token] (u32), steer seq (u16),
     * value (i16, angle in 0.1 degree, right positive), event id (u16), reserved 0.
     */
    fun packet(type: Int, token: Long, steerSeq: Int, value: Int, eventId: Int): ByteArray {
        val b = ByteBuffer.allocate(PACKET_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        b.put(0x48).put(0x57).put(1).put(type.toByte())
        b.putInt((token and 0xFFFFFFFFL).toInt())
        b.putShort((steerSeq and 0xFFFF).toShort())
        b.putShort(value.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
        b.putShort((eventId and 0xFFFF).toShort())
        b.putShort(0)
        return b.array()
    }

    /** Bar angle in degrees → 0.1 degree units, right positive. */
    fun tenths(angleDeg: Double): Int =
        if (angleDeg.isNaN()) 0 else Math.round(angleDeg * 10).toInt().coerceIn(-1800, 1800)

    /** `rc` values. */
    enum class Rc { OFF, NOWIFI, WAITING, APP, LOST }

    /**
     * The `rc*` keys of `GET /api/v1/state`. Null from [parseState] = firmware without the feature
     * (no `rc` or no `rc_sess`).
     */
    data class Info(
        val rc: Rc,
        val proto: String?,
        /** True = input is the Karoo (`rc_input=karoo`); false = the Touch. */
        val karooInput: Boolean,
        /** Companion connected at Homewind (valid packet within 3 s), from any host. */
        val comp: Boolean,
        /** A session exists for this caller's address. */
        val sess: Boolean,
        val app: String,
    )

    /**
     * Did Homewind answer a state poll? 404 = firmware before 2.2, which has no state API and so
     * no Virtual Ride Control. Not when the feature was seen before ([featureSeen]): then a 404 is
     * a passing state (fan setup, restart) and counts as no answer.
     */
    fun stateAnswered(code: Int, body: String, featureSeen: Boolean): Boolean =
        if (code == 404) !featureSeen else code == 200 && "v=" in body

    fun parseState(body: String): Info? {
        val kv = HashMap<String, String>()
        for (raw in body.lineSequence()) {
            val line = raw.trimEnd('\r')
            val eq = line.indexOf('=')
            if (eq <= 0) continue
            kv[line.substring(0, eq).trim()] = line.substring(eq + 1)
        }
        val rc = when (kv["rc"]?.trim()) {
            null -> return null
            "off" -> Rc.OFF
            "nowifi" -> Rc.NOWIFI
            "waiting" -> Rc.WAITING
            "app" -> Rc.APP
            "lost" -> Rc.LOST
            else -> return null
        }
        val sess = kv["rc_sess"]?.trim() ?: return null
        return Info(
            rc = rc,
            proto = kv["rc_proto"]?.trim(),
            karooInput = kv["rc_input"]?.trim() != "touch",
            comp = kv["rc_comp"]?.trim() == "1",
            sess = sess == "1",
            app = kv["rc_app"].orEmpty().trim(),
        )
    }

    /** Session answer `token=<8 hex>` newline `port=<n>`; null when it is not one. */
    fun parseSession(body: String): Pair<Long, Int>? {
        var token: Long? = null
        var port: Int? = null
        for (raw in body.lineSequence()) {
            val line = raw.trim()
            when {
                line.startsWith("token=") -> token = line.removePrefix("token=").trim().toLongOrNull(16)
                line.startsWith("port=") -> port = line.removePrefix("port=").trim().toIntOrNull()
            }
        }
        val t = token?.takeIf { it in 1..0xFFFFFFFFL } ?: return null
        return t to (port?.takeIf { it in 1..65535 } ?: DEFAULT_PORT)
    }

    /**
     * Whether to make the session call now (hand-over section 4, plus the policy for a session
     * another host holds): only with the feature on, input Karoo and no own token; and only when no
     * other companion is live ([Info.comp] = 0) unless Homewind reports the session as this
     * address's (then it is ours from an earlier run). So two Karoos never take it from each other
     * in a loop: the second waits until the first is silent for 3 s.
     */
    fun shouldRegister(info: Info, haveToken: Boolean): Boolean {
        if (info.rc == Rc.OFF || info.rc == Rc.NOWIFI || !info.karooInput) return false
        if (haveToken && info.sess) return false
        return if (info.sess) true else !info.comp
    }

    /** Connected: own token held and Homewind confirms the session for this address. */
    fun connected(info: Info?, haveToken: Boolean): Boolean =
        info != null && haveToken && info.sess && info.karooInput && info.rc != Rc.OFF && info.rc != Rc.NOWIFI
}
