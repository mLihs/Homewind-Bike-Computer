// Written from the protocol description in this repository and own captures; contains no third-party implementation code.
//
// The Zwift announcement (NETWORK.md section 2): service type, TXT entries and the
// per-device identity. The Announcer interface itself is in core.
package io.homewind.ridecontrol.zwift.net

import io.homewind.ridecontrol.zwift.controller.Config
import io.homewind.ridecontrol.zwift.controller.suffixedName
import io.homewind.ridecontrol.zwift.controller.cutUtf8
import io.homewind.ridecontrol.zwift.protocol.Identity
import io.homewind.ridecontrol.zwift.protocol.manufacturerDataHex
import io.homewind.ridecontrol.core.Announcement
import java.security.SecureRandom
import java.util.Random

const val SERVICE_TYPE = "_wahoo-fitness-tnp._tcp"

/**
 * The per-device values that the ESP32 takes from its eFuse and Wi-Fi MAC.
 * Android has neither (the Wi-Fi MAC is hidden from apps), so the app creates
 * these once with [random], stores them, and passes the same values on every start.
 *
 * @param addr 6 bytes, the controller's address value (serial in the info answer, manufacturer data)
 * @param serialNumber TXT `serial-number`, 0 .. 2^32-1, sent in decimal
 * @param macAddress TXT `mac-address`, "AA:BB:CC:DD:EE:FF" (colons measured working)
 */
class DeviceIdentity(addr: ByteArray, val serialNumber: Long, val macAddress: String) {
    val addr: ByteArray = addr.copyOf(6)

    init {
        require(addr.size >= 6)
        require(serialNumber in 0..0xFFFFFFFFL)
    }

    companion object {
        /**
         * New random values: addr with the two top bits set (static random form, as
         * deriveAddress gives) and neither all 0 nor all 1 in the other 46 bits;
         * macAddress locally administered unicast. Untested with Zwift (NETWORK.md section 2).
         */
        fun random(rnd: Random = SecureRandom()): DeviceIdentity {
            val a = ByteArray(6).also { rnd.nextBytes(it) }
            a[0] = (a[0].toInt() or 0xC0).toByte()
            val rest = (a[0].toInt() and 0x3F)
            val allZero = rest == 0 && (1 until 6).all { a[it].toInt() == 0 }
            val allOne = rest == 0x3F && (1 until 6).all { a[it].toInt() == -1 }
            if (allZero || allOne) a[5] = (a[5].toInt() xor 1).toByte()
            val m = ByteArray(6).also { rnd.nextBytes(it) }
            m[0] = ((m[0].toInt() or 0x02) and 0xFE).toByte()
            val serial = rnd.nextInt().toLong() and 0xFFFFFFFFL
            return DeviceIdentity(a, serial, formatMac(m))
        }

        fun formatMac(m: ByteArray): String = m.take(6).joinToString(":") { "%02X".format(it.toInt() and 0xFF) }
    }
}

/**
 * TXT `serial-number`: a hash (FNV-1a, 32 bit) of the device's stored serial value and the name
 * Zwift shows (the announced mDNS instance), sent in decimal. Zwift remembers a device, and the name it shows for it, by
 * this value (device tests 2026-12-19 on the ESP32): a renamed device is a new device for Zwift.
 * The ESP32 hashes its eFuse MAC and the name the same way (hrc::serialNumber).
 */
fun serialFor(base: Long, name: String): Long {
    var h = 2166136261L
    for (i in 0 until 4) { h = h xor ((base shr (8 * i)) and 0xFF); h = (h * 16777619L) and 0xFFFFFFFFL }
    for (b in name.toByteArray(Charsets.UTF_8)) { h = h xor (b.toLong() and 0xFF); h = (h * 16777619L) and 0xFFFFFFFFL }
    return if (h == 0L) 1L else h
}

/** TXT entries as in NETWORK.md section 2 and src/hrc_net.cpp. */
fun txtEntries(controller: Config, net: NetConfig, serialNumber: Long, macAddress: String): Map<String, String> =
    linkedMapOf(
        "ble-service-uuids" to if (net.trainer) "0x1818,0x1826,0xfc82" else "0xfc82",
        "mac-address" to macAddress,
        "serial-number" to serialFor(serialNumber, instanceName(controller, net)).toString(),
        "manufacturer-data" to manufacturerDataHex(Identity(controller.name, controller.deviceId, controller.addr)),
    )

/** mDNS instance names: at most 63 bytes. */
const val MDNS_INSTANCE_MAX = 63

/** The announced instance: the name Zwift shows. Suffix off and empty: the hostname (as in C++). */
fun instanceName(controller: Config, net: NetConfig): String =
    if (net.instanceSuffix) suffixedName(net.instance, controller.addr, MDNS_INSTANCE_MAX)
    else cutUtf8(net.instance.ifEmpty { net.hostname.ifEmpty { "homewind" } }, MDNS_INSTANCE_MAX)

fun buildAnnouncement(controller: Config, net: NetConfig, port: Int, serialNumber: Long, macAddress: String) =
    Announcement(
        serviceType = SERVICE_TYPE,
        instance = instanceName(controller, net),
        hostname = net.hostname,
        port = port,
        txt = txtEntries(controller, net, serialNumber, macAddress),
    )
