package io.homewind.karoo.light.fan.miio

import io.homewind.karoo.light.LightLog
import io.homewind.karoo.light.fan.FanErr
import io.homewind.karoo.light.fan.FanLink
import io.homewind.karoo.light.fan.FanTestResult
import io.homewind.karoo.light.fan.LightNet
import io.homewind.karoo.light.fan.isIpv4
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

/** Why a miIO exchange failed (SmartMiFanAsync `MiioErr`). */
enum class MiioErr { TIMEOUT, WRONG_DEVICE, DECRYPT_FAIL, INVALID_RESPONSE, SOCKET }

fun MiioErr.toFanErr(): FanErr = when (this) {
    MiioErr.TIMEOUT -> FanErr.TIMEOUT
    MiioErr.DECRYPT_FAIL -> FanErr.AUTH
    MiioErr.SOCKET -> FanErr.UNREACHABLE
    MiioErr.WRONG_DEVICE, MiioErr.INVALID_RESPONSE -> FanErr.PROTOCOL
}

/** Answer of the fan to one request. [deviceError]: the fan reported an error for it (logged, not fatal). */
class MiioReply(val json: String, val deviceError: Boolean)

class MiioInfo(val model: String, val fwVer: String, val hwVer: String)

/** A fan that answered a broadcast hello. */
class MiioCandidate(val ip: String, val deviceId: ByteArray, val ts: Long)

/**
 * One Xiaomi fan over miIO (UDP port 54321): hello handshake, then encrypted JSON requests.
 * Port of the session part of SmartMiFanAsync 3.0.0 (`SmartMiFanManager.inl`): hello with
 * 500 ms timeout and 3 repeats, a new handshake when the last one is older than [ttlMs] (60 s),
 * replies awaited for 1.5 s, and one retry through a fresh handshake when a request times out.
 *
 * Blocking; one thread at a time.
 */
class MiioSession(
    private val net: LightNet,
    @Volatile var ip: String,
    tokenHex: String,
    model: String,
    private val port: Int = MiioCodec.PORT,
    private val ttlMs: Long = HANDSHAKE_TTL_MS,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val token: ByteArray = requireNotNull(MiioCodec.hexToBytes16(tokenHex)) { "token must be 32 hex characters" }
    private val keyIv = MiioCodec.computeKeyIv(token)
    @Volatile var modelType: XiaomiCatalog.Type = XiaomiCatalog.type(model)
        private set

    private var socket: DatagramSocket? = null
    private var deviceId = ByteArray(4)
    private var deviceKnown = false
    private var deviceTs = 0L
    private var lastHandshakeMs: Long? = null
    private var nextMsgId = 1L
    private val rx = ByteArray(RX_BUFFER)

    /** Device id (the cloud's `did`) once the fan answered a hello; 0 before. */
    val did: Long get() = if (deviceKnown) MiioCodec.didFromDeviceId(deviceId) else 0

    /** Forget the handshake and the device identity (the fan got a new address). */
    fun reset(newIp: String? = null) {
        newIp?.let { ip = it }
        deviceKnown = false
        lastHandshakeMs = null
        close()
    }

    fun close() {
        runCatching { socket?.close() }
        socket = null
    }

    private fun socket(): DatagramSocket = socket ?: net.udpSocket().also { socket = it }

    private fun address(): InetSocketAddress {
        require(isIpv4(ip)) { "no address" } // an empty text would mean the loopback address
        return InetSocketAddress(InetAddress.getByName(ip), port)
    }

    /** Sends the hello until the fan answers; takes over its device id and timestamp. Null = ok. */
    fun hello(): MiioErr? {
        try {
            val s = socket()
            val to = address()
            repeat(1 + HELLO_RETRIES) {
                s.send(DatagramPacket(MiioCodec.hello(), MiioCodec.HEADER_SIZE, to))
                val deadline = clock() + HELLO_TIMEOUT_MS
                while (true) {
                    val len = receive(s, deadline, to.address) ?: break
                    if (!MiioCodec.isHelloReply(rx, len)) continue
                    if (deviceKnown && !rx.copyOfRange(8, 12).contentEquals(deviceId)) {
                        LightLog.d("miio $ip: hello from another device")
                        return MiioErr.WRONG_DEVICE
                    }
                    rx.copyInto(deviceId, 0, 8, 12)
                    deviceKnown = true
                    deviceTs = MiioCodec.be32(rx, 12)
                    lastHandshakeMs = clock()
                    return null
                }
            }
            close() // the next try gets a fresh socket on the Wi-Fi network of that moment
            return MiioErr.TIMEOUT
        } catch (e: Exception) {
            LightLog.d("miio $ip: hello failed: ${e.javaClass.simpleName}")
            close()
            return MiioErr.SOCKET
        }
    }

    /** Takes over the identity a broadcast hello found, so no second hello is needed. */
    fun adopt(candidate: MiioCandidate) {
        reset(candidate.ip)
        candidate.deviceId.copyInto(deviceId)
        deviceKnown = true
        deviceTs = candidate.ts
        lastHandshakeMs = clock()
    }

    /** The last handshake is older than the TTL (or there was none). */
    fun handshakeDue(): Boolean = ttlExpired()

    private fun ttlExpired(): Boolean {
        val last = lastHandshakeMs ?: return true
        return ttlMs == 0L || clock() - last >= ttlMs
    }

    /** One request; [json] gets the message id. */
    fun request(json: (id: Long) -> String): Result<MiioReply> {
        if (ttlExpired()) hello()?.let { return Result.failure(MiioException(it)) }
        val first = exchange(json)
        if (first.exceptionOrNull().let { it is MiioException && it.err == MiioErr.TIMEOUT }) {
            // The fan may have restarted: one more try through a fresh handshake.
            hello()?.let { return Result.failure(MiioException(it)) }
            return exchange(json)
        }
        return first
    }

    private fun exchange(json: (id: Long) -> String): Result<MiioReply> {
        try {
            val s = socket()
            val to = address()
            val id = nextMsgId++
            deviceTs = (deviceTs + 1) and 0xFFFFFFFFL
            val packet = MiioCodec.buildPacket(token, keyIv, deviceId, deviceTs, json(id))
            s.send(DatagramPacket(packet, packet.size, to))
            val deadline = clock() + REPLY_TIMEOUT_MS
            while (true) {
                val len = receive(s, deadline, to.address) ?: return Result.failure(MiioException(MiioErr.TIMEOUT))
                if (len <= MiioCodec.HEADER_SIZE) continue // a late hello reply
                val ts = MiioCodec.parseHeader(rx, len) ?: continue
                val plain = MiioCodec.decrypt(keyIv, rx, MiioCodec.HEADER_SIZE, len - MiioCodec.HEADER_SIZE)
                    ?: return Result.failure(MiioException(MiioErr.DECRYPT_FAIL))
                // The payload ends with a NUL byte.
                val text = String(plain, Charsets.UTF_8).trimEnd('\u0000')
                if (!text.startsWith("{")) return Result.failure(MiioException(MiioErr.DECRYPT_FAIL))
                if (!text.contains("\"id\"")) return Result.failure(MiioException(MiioErr.INVALID_RESPONSE))
                if (MiioCodec.jsonExtractUint(text, "id") != id) continue // answer to an older request
                deviceTs = ts
                val deviceError = MiioCodec.jsonHasError(text)
                // Only the error code goes to the log: a reply can carry the token (miIO.info).
                if (deviceError) LightLog.d("miio $ip: device error, code ${Regex("\"code\"\\s*:\\s*(-?\\d+)").find(text)?.groupValues?.get(1) ?: "?"}")
                return Result.success(MiioReply(text, deviceError))
            }
        } catch (e: Exception) {
            LightLog.d("miio $ip: request failed: ${e.javaClass.simpleName}")
            close()
            return Result.failure(MiioException(MiioErr.SOCKET))
        }
    }

    /** Next packet from [from] before [deadline]; its length, or null on timeout. */
    private fun receive(s: DatagramSocket, deadline: Long, from: InetAddress): Int? {
        while (true) {
            val left = deadline - clock()
            if (left <= 0) return null
            s.soTimeout = left.toInt().coerceAtLeast(1)
            val p = DatagramPacket(rx, rx.size)
            try {
                s.receive(p)
            } catch (e: SocketTimeoutException) {
                return null
            }
            if (p.address == from) return p.length
        }
    }

    /** `miIO.info`: model and versions. Also takes the model for the speed property when it was unknown. */
    fun info(): Result<MiioInfo> = request { XiaomiCatalog.infoJson(it) }.map { reply ->
        val model = MiioCodec.jsonExtractString(reply.json, "model").orEmpty()
        if (modelType == XiaomiCatalog.Type.UNKNOWN) modelType = XiaomiCatalog.type(model)
        MiioInfo(
            model,
            MiioCodec.jsonExtractString(reply.json, "fw_ver").orEmpty(),
            MiioCodec.jsonExtractString(reply.json, "hw_ver").orEmpty(),
        )
    }

    fun setPower(on: Boolean): MiioErr? = request { XiaomiCatalog.powerJson(it, on) }.err()

    fun setSpeed(pct: Int): MiioErr? = request { XiaomiCatalog.speedJson(it, modelType, pct) }.err()

    private fun Result<*>.err(): MiioErr? = (exceptionOrNull() as? MiioException)?.err ?: if (isFailure) MiioErr.SOCKET else null

    class MiioException(val err: MiioErr) : Exception(err.name)

    companion object {
        const val HANDSHAKE_TTL_MS = 60_000L
        const val HELLO_TIMEOUT_MS = 500L
        const val HELLO_RETRIES = 3
        const val REPLY_TIMEOUT_MS = 1500L
        const val RX_BUFFER = 768
        const val HELLO_INTERVAL_MS = 500L
        const val DISCOVERY_MS = 3000L

        /**
         * Broadcast hello for [durationMs], repeated every 500 ms: every miIO device that answers.
         * Needs the multicast lock on Android. May not cross Wi-Fi bands or a repeater.
         */
        fun discover(net: LightNet, port: Int = MiioCodec.PORT, durationMs: Long = DISCOVERY_MS, clock: () -> Long = { System.nanoTime() / 1_000_000 }): List<MiioCandidate> =
            net.withMulticast { discoverLocked(net, port, durationMs, clock) }

        private fun discoverLocked(net: LightNet, port: Int, durationMs: Long, clock: () -> Long): List<MiioCandidate> {
            val found = LinkedHashMap<String, MiioCandidate>()
            var socket: DatagramSocket? = null
            try {
                val s = net.udpSocket().also { socket = it }
                s.broadcast = true
                val targets = net.broadcastAddresses()
                val rx = ByteArray(RX_BUFFER)
                val end = clock() + durationMs
                var nextHello = clock()
                while (clock() < end) {
                    if (clock() >= nextHello) {
                        for (t in targets) runCatching { s.send(DatagramPacket(MiioCodec.hello(), MiioCodec.HEADER_SIZE, t, port)) }
                        nextHello = clock() + HELLO_INTERVAL_MS
                    }
                    s.soTimeout = (minOf(end, nextHello) - clock()).toInt().coerceAtLeast(1)
                    val p = DatagramPacket(rx, rx.size)
                    try {
                        s.receive(p)
                    } catch (e: SocketTimeoutException) {
                        continue
                    }
                    if (!MiioCodec.isHelloReply(rx, p.length)) continue
                    val ip = p.address.hostAddress ?: continue
                    found[ip] = MiioCandidate(ip, rx.copyOfRange(8, 12), MiioCodec.be32(rx, 12))
                }
            } catch (e: Exception) {
                LightLog.d("miio discovery failed: ${e.javaClass.simpleName}")
            } finally {
                runCatching { socket?.close() }
            }
            return found.values.toList()
        }
    }
}

/** A Xiaomi fan as the driver sees it. [knownDid]: the cloud's device id, 0 when unknown. */
internal class XiaomiLink(
    private val net: LightNet,
    ip: String,
    tokenHex: String,
    model: String,
    private val knownDid: Long,
    private val port: Int = MiioCodec.PORT,
    private val takenIps: () -> Set<String> = { emptySet() },
) : FanLink {
    private val session = MiioSession(net, ip, tokenHex, model, port)

    override val ip: String get() = session.ip

    override fun connect(): FanErr? = session.hello()?.toFanErr()

    override fun set(on: Boolean, pct: Int, knownOn: Boolean?): FanErr? {
        if (!on) return session.setPower(false)?.toFanErr()
        // Power first, then the speed, as Homewind sends them.
        if (knownOn != true) session.setPower(true)?.let { return it.toFanErr() }
        return session.setSpeed(pct)?.toFanErr()
    }

    /** No exchange for the handshake TTL (60 s): a hello shows whether the fan is still there. */
    override fun idle(): FanErr? = if (session.handshakeDue()) session.hello()?.toFanErr() else null

    override fun check(): FanTestResult {
        var hello = session.hello()
        if (hello != null && hello != MiioErr.WRONG_DEVICE) {
            // "Find again": the fan may have a new address.
            if (locate() != null) hello = session.hello()
        }
        hello?.let { return FanTestResult(false, it.toFanErr().text, session.ip) }
        val info = session.info().getOrElse {
            val err = (it as? MiioSession.MiioException)?.err?.toFanErr() ?: FanErr.UNREACHABLE
            return FanTestResult(false, if (err == FanErr.AUTH) "Token rejected" else err.text, session.ip)
        }
        return FanTestResult(
            true, listOf(info.model, info.fwVer).filter { it.isNotEmpty() }.joinToString(" · ").ifEmpty { "Connected" },
            session.ip, info.model.ifEmpty { null },
        )
    }

    /**
     * Broadcast hello, then `miIO.info` with this fan's token on each answer: the address where
     * the token fits and the model is a supported fan. An answer with the known device id is tried first.
     */
    override fun locate(): String? {
        val taken = takenIps()
        val candidates = MiioSession.discover(net, port)
            .filter { it.ip != session.ip && it.ip !in taken }
            .sortedByDescending { knownDid != 0L && MiioCodec.didFromDeviceId(it.deviceId) == knownDid }
        for (c in candidates) {
            val probe = MiioSession(net, c.ip, MiioCodec.bytesToHex(tokenBytes), "", port)
            probe.adopt(c)
            val info = probe.info().getOrNull()
            probe.close()
            if (info != null && XiaomiCatalog.supported(info.model)) {
                LightLog.d("miio: fan found at ${c.ip} (was ${session.ip})")
                session.reset(c.ip)
                return c.ip
            }
        }
        return null
    }

    private val tokenBytes = requireNotNull(MiioCodec.hexToBytes16(tokenHex))

    override fun close() = session.close()
}
