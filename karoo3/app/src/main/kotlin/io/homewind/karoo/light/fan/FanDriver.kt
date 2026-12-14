package io.homewind.karoo.light.fan

import io.homewind.karoo.core.FanDot
import io.homewind.karoo.light.LightLog
import kotlinx.coroutines.flow.StateFlow
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket

enum class FanBrand(val id: String, val label: String) {
    XIAOMI("xiaomi", "Xiaomi"),
    DYSON("dyson", "Dyson");

    companion object {
        fun fromId(id: String?): FanBrand? = entries.firstOrNull { it.id == id }
    }
}

/**
 * One fan as Homewind stores it. [key]: the miIO token (32 hex) or the Dyson local credential.
 * [id]: Xiaomi device id (decimal, may be empty) or Dyson serial. [type]: Dyson product type
 * (MQTT topic), empty for Xiaomi.
 */
data class FanConfig(
    val name: String,
    val model: String,
    val ip: String,
    val key: String,
    val id: String = "",
    val type: String = "",
    val enabled: Boolean = true,
) {
    /** Never prints the key. */
    override fun toString(): String = "FanConfig(name=$name, model=$model, ip=$ip, id=$id, type=$type, enabled=$enabled, key=${LightLog.mask(key)})"
}

const val FAN_SLOTS = 4

/** Why a fan does not answer (FanCommon `FanErr`). */
enum class FanErr(val text: String) {
    TIMEOUT("No answer"),
    AUTH("Key rejected"),
    UNREACHABLE("Not reachable"),
    PROTOCOL("Unexpected answer"),
}

/** [ip]: the address the fan answered at (may be a new one); [model]: what the fan reports, when it does. */
data class FanTestResult(val ok: Boolean, val message: String, val ip: String? = null, val model: String? = null)

/** A dotted IPv4 address, the only form a fan address may have (no host names: nothing here does DNS). */
fun isIpv4(text: String): Boolean {
    val parts = text.split('.')
    return parts.size == 4 && parts.all { p -> p.length in 1..3 && p.all { it in '0'..'9' } && p.toInt() <= 255 }
}

/** Sockets on the Karoo's Wi-Fi network (the Karoo also has a cellular-less default network at times). */
interface LightNet {
    fun udpSocket(): DatagramSocket
    fun tcpSocket(): Socket

    /** Where a broadcast goes: 255.255.255.255 and the subnet's broadcast address. */
    fun broadcastAddresses(): List<InetAddress>

    /** Runs [block] while multicast and broadcast packets are let through (Android: multicast lock). */
    fun <T> withMulticast(block: () -> T): T = block()

    /**
     * Searches [serviceType] (e.g. `_dyson_mqtt._tcp`) with mDNS for up to [timeoutMs] and returns
     * the IPv4 address of the first instance whose name [match] accepts; null when none answers.
     */
    fun resolveMdns(serviceType: String, timeoutMs: Long, match: (instanceName: String) -> Boolean): String? = null

    /** Plain sockets of the default network (tests, and the fallback before Wi-Fi is known). */
    object Default : LightNet {
        override fun udpSocket(): DatagramSocket = DatagramSocket()
        override fun tcpSocket(): Socket = Socket()
        override fun broadcastAddresses(): List<InetAddress> = listOf(InetAddress.getByAddress(byteArrayOf(-1, -1, -1, -1)))
    }
}

/**
 * The fans of one brand, up to [FAN_SLOTS]. All fan I/O of Homewind Light goes through one
 * instance. Slot index = stored index.
 */
interface FanDriver {
    /** ON, OFF, ERROR or EMPTY per slot. */
    val dots: StateFlow<List<FanDot>>

    /**
     * Sets all set-up fans to [targetPct] (or off). Sends only what changed since the last
     * command a fan acknowledged; [force] sends anyway (fail-safe OFF). Fans that do not answer
     * get the target when they are back. True when every set-up, enabled fan acknowledged.
     */
    suspend fun apply(targetPct: Int, on: Boolean, force: Boolean = false): Boolean

    /** Connection check of one slot; the fan is not switched. */
    suspend fun test(slot: Int): FanTestResult

    /** Wi-Fi is back: try unreachable fans now instead of at the next retry time. */
    fun retryNow()

    /** Ends all fan I/O; nothing is sent afterwards. */
    fun stop()
}

/**
 * One fan of either brand, as [SlotFanDriver] drives it. Calls block (socket timeouts) and are
 * made by one thread at a time.
 */
internal interface FanLink {
    val ip: String

    /** Reaches the fan (miIO hello, MQTT connect); null = reachable. */
    fun connect(): FanErr?

    /**
     * Switches the fan. [knownOn]: the power state the fan last acknowledged, null = unknown.
     * Null = acknowledged.
     */
    fun set(on: Boolean, pct: Int, knownOn: Boolean?): FanErr?

    /**
     * Called about once a second while the fan counts as reachable and nothing else is sent:
     * keep-alive and a check that the fan is still there. Null = fine.
     */
    fun idle(): FanErr? = null

    /** Connection check for the setup; the fan is not switched. */
    fun check(): FanTestResult

    /** Searches the fan on the network when its stored address does not answer; the new IP, or null. */
    fun locate(): String?

    fun close()
}
