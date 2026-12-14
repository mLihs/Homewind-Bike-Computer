package io.homewind.karoo.light.fan

import io.homewind.karoo.light.fan.dyson.MqttMin
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Minimal MQTT broker that behaves like a Dyson fan (TP09), after the firmware repo's
 * `tools/dyson_fake_broker`: CONNECT without clean session gets CONNACK 3, a wrong user or
 * password CONNACK 4, a PUBLISH to a topic other than `<product>/<serial>/command` gets its
 * PUBACK but is not applied.
 */
class FakeDysonBroker(
    private val serial: String = SERIAL,
    private val product: String = PRODUCT,
    private val password: String = CREDENTIAL,
    host: String = "127.0.0.1",
) : AutoCloseable {
    class Command(val topic: String, val body: String, val applied: Boolean)

    private val server = ServerSocket(0, 8, InetAddress.getByName(host))
    val port: Int get() = server.localPort
    val ip: String = host

    val commands = CopyOnWriteArrayList<Command>()
    val clientIds = CopyOnWriteArrayList<String>()
    @Volatile var connects = 0
    @Volatile var pings = 0
    @Volatile var disconnects = 0

    /** Take the PUBLISH but send no PUBACK. */
    @Volatile var swallowPublish = false
    private val sockets = CopyOnWriteArrayList<Socket>()

    /** Fan state as the applied commands left it. */
    val power: Boolean? get() = commands.lastOrNull { it.applied && it.body.contains("\"fpwr\"") }?.body?.contains("\"fpwr\":\"ON\"")
    val stage: Int? get() = commands.lastOrNull { it.applied && it.body.contains("\"fnsp\"") }
        ?.let { Regex("\"fnsp\":\"(\\d+)\"").find(it.body)?.groupValues?.get(1)?.toInt() }

    private val acceptor = Thread({
        while (!server.isClosed) {
            val s = try { server.accept() } catch (e: Exception) { return@Thread }
            sockets += s
            Thread({ serve(s) }, "fake-dyson-client").apply { isDaemon = true; start() }
        }
    }, "fake-dyson").apply { isDaemon = true; start() }

    private fun serve(s: Socket) {
        try {
            val input = s.getInputStream()
            val out = s.getOutputStream()
            val buf = ByteArray(4096)
            var len = 0
            while (true) {
                val n = input.read(buf, len, buf.size - len)
                if (n < 0) return
                len += n
                while (true) {
                    if (len < 2) break
                    val (rem, pos) = MqttMin.decodeRemainingLength(buf, len, 1) ?: break
                    val total = pos + rem
                    if (len < total) break
                    val packet = buf.copyOf(total)
                    System.arraycopy(buf, total, buf, 0, len - total)
                    len -= total
                    val type = (packet[0].toInt() and 0xFF) shr 4
                    when (type) {
                        1 -> {
                            connects++
                            var at = pos
                            fun str(): String {
                                val l = ((packet[at].toInt() and 0xFF) shl 8) or (packet[at + 1].toInt() and 0xFF)
                                return String(packet, at + 2, l).also { at += 2 + l }
                            }
                            str() // protocol name
                            at++ // level
                            val flags = packet[at++].toInt() and 0xFF
                            at += 2 // keep-alive
                            val clientId = str()
                            val user = if (flags and 0x80 != 0) str() else ""
                            val pass = if (flags and 0x40 != 0) str() else ""
                            clientIds += clientId
                            val code = when {
                                flags and 0x02 == 0 -> 3 // no clean session
                                user != serial || pass != password -> 4
                                else -> 0
                            }
                            out.write(byteArrayOf(0x20, 0x02, 0x00, code.toByte()))
                            out.flush()
                            if (code != 0) return
                        }
                        3 -> {
                            var at = pos
                            val tl = ((packet[at].toInt() and 0xFF) shl 8) or (packet[at + 1].toInt() and 0xFF)
                            val topic = String(packet, at + 2, tl)
                            at += 2 + tl
                            val id = packet.copyOfRange(at, at + 2)
                            val body = String(packet, at + 2, total - at - 2)
                            commands += Command(topic, body, topic == "$product/$serial/command")
                            if (!swallowPublish) {
                                out.write(byteArrayOf(0x40, 0x02, id[0], id[1]))
                                out.flush()
                            }
                        }
                        12 -> {
                            pings++
                            out.write(byteArrayOf(0xD0.toByte(), 0x00))
                            out.flush()
                        }
                        14 -> {
                            disconnects++
                            return
                        }
                    }
                }
            }
        } catch (e: Exception) {
            // client gone
        } finally {
            runCatching { s.close() }
        }
    }

    /** The fan drops all connections (power cut with a clean TCP close). */
    fun dropClients() = sockets.forEach { runCatching { it.close() } }

    override fun close() {
        server.close()
        dropClients()
        acceptor.join(1000)
    }

    companion object {
        const val SERIAL = "NK6-EU-P0PROBE01"
        const val PRODUCT = "438E"

        /** An 88-character credential, as the Dyson account gives it (test value). */
        val CREDENTIAL = "aA".repeat(44)
    }
}
