package io.homewind.karoo.light.fan

import io.homewind.karoo.light.fan.miio.MiioCodec
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList

/**
 * UDP stand-in for a Xiaomi fan on the loopback interface, after the firmware repo's
 * `tools/miio_fake/fake_miio.py`: answers the hello and, with the right token, `miIO.info` and
 * `set_properties`. Packets with a wrong checksum or token get no answer, like a real fan.
 */
class FakeMiioFan(
    tokenHex: String = TOKEN,
    private val model: String = "zhimi.fan.za5",
    private val deviceId: ByteArray = byteArrayOf(1, 2, 3, 4),
    host: String = "127.0.0.1",
) : AutoCloseable {
    private val token = MiioCodec.hexToBytes16(tokenHex)!!
    private val keyIv = MiioCodec.computeKeyIv(token)
    private val socket = DatagramSocket(0, InetAddress.getByName(host))
    val port: Int get() = socket.localPort
    val ip: String = host

    /** Requests the fan understood, as JSON text. */
    val requests = CopyOnWriteArrayList<String>()
    @Volatile var hellos = 0

    /** Unplugged: no answers at all. */
    @Volatile var silent = false

    /** Answer `set_properties` with an error object. */
    @Volatile var deviceError = false

    /** Drop this many encrypted requests (lost packets). */
    @Volatile var dropRequests = 0
    private var ts = 1000L

    var power: Boolean? = null
    var speed: Int? = null

    private val thread = Thread({ serve() }, "fake-miio").apply { isDaemon = true; start() }

    private fun serve() {
        val buf = ByteArray(2048)
        while (!socket.isClosed) {
            val p = DatagramPacket(buf, buf.size)
            try {
                socket.receive(p)
            } catch (e: SocketException) {
                return
            }
            if (silent) continue
            val data = buf.copyOf(p.length)
            if (MiioCodec.isHelloReply(data, data.size)) { // the hello has the same first four bytes
                hellos++
                ts++
                val reply = MiioCodec.buildHeader(32, deviceId, ts)
                socket.send(DatagramPacket(reply, reply.size, p.socketAddress))
                continue
            }
            if (data.size < 48 || MiioCodec.parseHeader(data, data.size) == null) continue
            if (!MiioCodec.verifyChecksum(data, data.size, token)) continue
            val plain = MiioCodec.decrypt(keyIv, data, 32, data.size - 32) ?: continue
            val json = String(plain, Charsets.UTF_8).trimEnd('\u0000')
            if (dropRequests > 0) {
                dropRequests--
                continue
            }
            requests += json
            val id = MiioCodec.jsonExtractUint(json, "id")
            ts++
            val answer = when {
                json.contains("\"miIO.info\"") ->
                    "{\"id\":$id,\"result\":{\"model\":\"$model\",\"fw_ver\":\"2.0.0\",\"hw_ver\":\"ESP32\"}}"
                json.contains("\"set_properties\"") -> {
                    if (deviceError) "{\"id\":$id,\"error\":{\"code\":-4004,\"message\":\"busy\"}}"
                    else {
                        Regex("\"siid\":(\\d+),\"piid\":(\\d+),\"value\":(\\w+)").find(json)?.let { m ->
                            val value = m.groupValues[3]
                            if (value == "true" || value == "false") power = value == "true" else speed = value.toInt()
                        }
                        "{\"id\":$id,\"result\":[\"ok\"]}"
                    }
                }
                else -> "{\"id\":$id,\"error\":{\"code\":-1,\"message\":\"unknown\"}}"
            }
            val reply = MiioCodec.buildPacket(token, keyIv, deviceId, ts, answer)
            socket.send(DatagramPacket(reply, reply.size, p.socketAddress))
        }
    }

    override fun close() {
        socket.close()
        thread.join(1000)
    }

    companion object {
        /** Test token (the one of the firmware's fake fan), not a real one. */
        const val TOKEN = "00112233445566778899aabbccddeeff"

        /** Linux answers on all of 127.0.0.0/8; macOS only on 127.0.0.1. Tests that need a second address are skipped there. */
        fun secondLoopback(vararg hosts: String): Boolean = hosts.all { h ->
            runCatching { DatagramSocket(0, InetAddress.getByName(h)).close() }.isSuccess
        }
    }
}
