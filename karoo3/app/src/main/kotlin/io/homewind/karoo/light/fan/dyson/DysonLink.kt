package io.homewind.karoo.light.fan.dyson

import io.homewind.karoo.light.LightLog
import io.homewind.karoo.light.fan.FanErr
import io.homewind.karoo.light.fan.FanLink
import io.homewind.karoo.light.fan.FanTestResult
import io.homewind.karoo.light.fan.LightNet
import io.homewind.karoo.light.fan.isIpv4
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/** What Homewind sends to a Dyson fan. Port of DysonFanAsync 0.3.0 `DysonCore.cpp`. */
object DysonProtocol {
    const val PORT = 1883
    const val CONNECT_TIMEOUT_MS = 5000
    const val CMD_TIMEOUT_MS = 3000
    const val KEEPALIVE_S = 30
    const val MDNS_SERVICE = "_dyson_mqtt._tcp"

    /** Percent to fan stage: 0 = off, else ceil(pct / 10) in 1..10. */
    fun pctToStage(pct: Int): Int = if (pct <= 0) 0 else ((pct + 9) / 10).coerceAtMost(10)

    /**
     * STATE-SET message for stage 0 (off) to 10; [powerOnly] switches on without a speed. Every
     * ON and speed message also turns `auto` and oscillation off: Homewind controls the airflow.
     * `time` is not checked by the fan; a fixed value, as in the library.
     */
    fun stateSet(stage: Int, powerOnly: Boolean): String {
        val head = "{\"msg\":\"STATE-SET\",\"time\":\"2026-01-01T00:00:00Z\",\"mode-reason\":\"LAPP\",\"data\":{"
        return when {
            stage == 0 -> "$head\"fpwr\":\"OFF\",\"auto\":\"OFF\"}}"
            powerOnly -> "$head\"fpwr\":\"ON\",\"auto\":\"OFF\",\"oson\":\"OFF\"}}"
            else -> "$head\"fpwr\":\"ON\",\"auto\":\"OFF\",\"oson\":\"OFF\",\"fnsp\":\"${"%04d".format(stage)}\"}}"
        }
    }

    /** `<product type>/<serial>/command`. The product type comes from the Dyson account, not from mDNS. */
    fun commandTopic(productType: String, serial: String): String = "$productType/$serial/command"

    private fun serialChar(c: Char) = c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '-'

    /**
     * True when the mDNS instance name `<prefix>_<serial>` (e.g. `438_K3G-EU-PNA4034A`) belongs to
     * [serial]; ASCII case-insensitive. The prefix is not the topic product type and is ignored.
     * Port of the firmware's `DysonMdnsName.h`.
     */
    fun instanceMatches(instance: String?, serial: String?): Boolean {
        if (instance == null || serial.isNullOrEmpty()) return false
        val sep = instance.indexOf('_')
        if (sep <= 0) return false
        val name = instance.substring(sep + 1)
        return name.length == serial.length && name.all { serialChar(it) } && name.equals(serial, ignoreCase = true)
    }

    /** Serial and product type end up in the MQTT topic: letters, digits and (serial) '-'. */
    fun serialValid(serial: String): Boolean = serial.isNotEmpty() && serial.length < 24 && serial.all { serialChar(it) }

    fun productTypeValid(type: String): Boolean = type.isNotEmpty() && type.length < 8 && type.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' }

    fun credentialValid(cred: String): Boolean = cred.isNotEmpty() && cred.length < 96 && cred.all { it > ' ' && it <= '~' }
}

/**
 * One Dyson fan over its local MQTT broker (TCP 1883, no TLS). CONNECT with the serial as user
 * name and the local credential as password; commands are QoS 1 publishes that count once the
 * PUBACK is in. Keep-alive 30 s: a PINGREQ after 25 s without sending.
 *
 * Blocking; one thread at a time.
 */
internal class DysonLink(
    private val net: LightNet,
    @Volatile private var address: String,
    private val serial: String,
    private val productType: String,
    private val credential: String,
    private val clientId: String,
    private val port: Int = DysonProtocol.PORT,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) : FanLink {
    private var socket: Socket? = null
    private val rx = ByteArray(RX_MAX)
    private var rxLen = 0
    private var packetId = 0
    private var lastTxMs = 0L
    private var lastPower: Boolean? = null // what the fan acknowledged on this connection
    private var lastStage: Int? = null

    override val ip: String get() = address

    private fun connected(): Boolean = socket?.let { !it.isClosed && it.isConnected } == true

    override fun connect(): FanErr? {
        if (connected()) return null
        dropSocket()
        if (!isIpv4(address)) return FanErr.UNREACHABLE // no address yet: not found on the network so far
        val s = try {
            net.tcpSocket().also {
                it.tcpNoDelay = true
                it.connect(InetSocketAddress(address, port), DysonProtocol.CONNECT_TIMEOUT_MS)
            }
        } catch (e: Exception) {
            LightLog.d("dyson $address: connect failed: ${e.javaClass.simpleName}")
            return FanErr.UNREACHABLE
        }
        socket = s
        rxLen = 0
        lastPower = null
        lastStage = null
        return try {
            send(MqttMin.buildConnect(clientId, serial, credential, DysonProtocol.KEEPALIVE_S))
            val ack = await(DysonProtocol.CONNECT_TIMEOUT_MS) { it.kind == MqttMin.RxKind.CONNACK }
            when {
                ack == null -> fail(FanErr.TIMEOUT)
                ack.connackCode == 0 -> null
                // 4 = bad user name or password, 5 = not authorised.
                ack.connackCode == 4 || ack.connackCode == 5 -> fail(FanErr.AUTH)
                else -> fail(FanErr.PROTOCOL)
            }
        } catch (e: Exception) {
            fail(FanErr.UNREACHABLE)
        }
    }

    private fun fail(err: FanErr): FanErr {
        LightLog.d("dyson $address: ${err.name}")
        dropSocket()
        return err
    }

    private fun dropSocket() {
        runCatching { socket?.close() }
        socket = null
        rxLen = 0
    }

    private fun send(bytes: ByteArray) {
        val s = socket ?: throw java.io.IOException("not connected")
        s.getOutputStream().apply {
            write(bytes)
            flush()
        }
        lastTxMs = clock()
    }

    /** Reads until a packet matches [want] or [timeoutMs] is over; other packets are dropped. */
    private fun await(timeoutMs: Int, want: (MqttMin.RxEvent) -> Boolean): MqttMin.RxEvent? {
        val s = socket ?: return null
        val deadline = clock() + timeoutMs
        while (true) {
            while (true) {
                val ev = MqttMin.poll(rx, rxLen)
                if (ev.consumed == 0) break
                System.arraycopy(rx, ev.consumed, rx, 0, rxLen - ev.consumed)
                rxLen -= ev.consumed
                if (want(ev)) return ev
            }
            if (rxLen == rx.size) throw java.io.IOException("packet too long") // only small packets are expected
            val left = deadline - clock()
            if (left <= 0) return null
            s.soTimeout = left.toInt().coerceAtLeast(1)
            val n = try {
                s.getInputStream().read(rx, rxLen, rx.size - rxLen)
            } catch (e: SocketTimeoutException) {
                return null
            }
            if (n < 0) throw java.io.IOException("closed by the fan")
            rxLen += n
        }
    }

    /** One STATE-SET, acknowledged by PUBACK. */
    private fun publish(payload: String): FanErr? {
        return try {
            packetId = if (packetId >= 0xFFFF) 1 else packetId + 1
            val id = packetId
            send(MqttMin.buildPublishQos1(DysonProtocol.commandTopic(productType, serial), payload.toByteArray(Charsets.UTF_8), id))
            val ack = await(DysonProtocol.CMD_TIMEOUT_MS) { it.kind == MqttMin.RxKind.PUBACK && it.packetId == id }
            if (ack == null) fail(FanErr.TIMEOUT) else null
        } catch (e: Exception) {
            fail(FanErr.UNREACHABLE)
        }
    }

    override fun set(on: Boolean, pct: Int, knownOn: Boolean?): FanErr? {
        connect()?.let { return it }
        if (!on) {
            publish(DysonProtocol.stateSet(0, false))?.let { return it }
            lastPower = false
            return null
        }
        // Power first, then the speed, as Homewind sends them.
        if (lastPower != true) {
            publish(DysonProtocol.stateSet(1, true))?.let { return it }
            lastPower = true
        }
        val stage = DysonProtocol.pctToStage(pct).coerceAtLeast(1)
        if (lastStage == stage) return null // the same stage is not sent again while the fan is on
        publish(DysonProtocol.stateSet(stage, false))?.let { return it }
        lastStage = stage
        return null
    }

    override fun idle(): FanErr? {
        if (!connected()) return FanErr.UNREACHABLE
        return try {
            // Anything waiting, or the fan closed the connection?
            await(1) { false }
            if (clock() - lastTxMs >= KEEPALIVE_PING_MS) {
                send(MqttMin.buildPingReq())
                if (await(DysonProtocol.CMD_TIMEOUT_MS) { it.kind == MqttMin.RxKind.PINGRESP } == null) return fail(FanErr.TIMEOUT)
            }
            null
        } catch (e: Exception) {
            fail(FanErr.UNREACHABLE)
        }
    }

    override fun check(): FanTestResult {
        var err = connect()
        // No address yet (added from the account) or a new one: search the fan with mDNS.
        if ((err == FanErr.UNREACHABLE || err == FanErr.TIMEOUT) && locate() != null) err = connect()
        return when (err) {
            null -> FanTestResult(true, "Connected", address)
            FanErr.AUTH -> FanTestResult(false, "Credential rejected", address)
            else -> FanTestResult(false, err.text, address)
        }
    }

    /** mDNS `_dyson_mqtt._tcp`, instance `<prefix>_<serial>`. */
    override fun locate(): String? {
        val found = net.resolveMdns(DysonProtocol.MDNS_SERVICE, MDNS_TIMEOUT_MS) { DysonProtocol.instanceMatches(it, serial) } ?: return null
        if (found == address) return null
        LightLog.d("dyson: fan found at $found (was $address)")
        dropSocket()
        address = found
        return found
    }

    override fun close() {
        if (connected()) runCatching { send(MqttMin.buildDisconnect()) }
        dropSocket()
    }

    private companion object {
        const val RX_MAX = 512

        /** Keep-alive minus a sixth, as the library pings. */
        const val KEEPALIVE_PING_MS = DysonProtocol.KEEPALIVE_S * 1000L * 5 / 6
        const val MDNS_TIMEOUT_MS = 5000L
    }
}
