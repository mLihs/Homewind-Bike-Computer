// Written from the protocol description in this repository and own captures; contains no third-party implementation code.
//
// Port of the link-independent part of src/hrc_net.cpp (written from the WFTNP
// description, github.com/elfrances/wahoo-fitness-tnp, README): GATT table with
// the controller service and the door-opener trainer (FTMS 0x1826, CPS 0x1818),
// request handling, notification sequence counter, trainer data once a second.
// Sockets and mDNS live elsewhere (TcpNetTransport, Announcer), so this class
// runs on a host with a fake link and a fake clock.
//
// Threading: not thread-safe. Every method, and every Controller method, must
// be called from one thread (TcpNetTransport uses its own I/O thread for all of it).
package io.homewind.ridecontrol.zwift.net

import io.homewind.ridecontrol.zwift.controller.Controller
import io.homewind.ridecontrol.zwift.ftms.CHR_CONTROL_POINT
import io.homewind.ridecontrol.zwift.ftms.CHR_FEATURE
import io.homewind.ridecontrol.zwift.ftms.CHR_INDOOR_BIKE_DATA
import io.homewind.ridecontrol.zwift.ftms.CHR_POWER_RANGE
import io.homewind.ridecontrol.zwift.ftms.CHR_RESISTANCE_RANGE
import io.homewind.ridecontrol.zwift.ftms.CHR_STATUS
import io.homewind.ridecontrol.zwift.ftms.SVC_FITNESS_MACHINE
import io.homewind.ridecontrol.zwift.ftms.buildFeature
import io.homewind.ridecontrol.zwift.ftms.buildIndoorBikeData
import io.homewind.ridecontrol.zwift.ftms.buildPowerRange
import io.homewind.ridecontrol.zwift.ftms.buildResistanceRange
import io.homewind.ridecontrol.zwift.ftms.handleControlPoint
import io.homewind.ridecontrol.zwift.ftms.speedForPower
import io.homewind.ridecontrol.zwift.protocol.WRITE_COPY_MAX
import io.homewind.ridecontrol.zwift.protocol.formatHex
import io.homewind.ridecontrol.zwift.wftnp.Action
import io.homewind.ridecontrol.zwift.wftnp.Characteristic
import io.homewind.ridecontrol.zwift.wftnp.Framer
import io.homewind.ridecontrol.zwift.wftnp.Gatt
import io.homewind.ridecontrol.zwift.wftnp.Header
import io.homewind.ridecontrol.zwift.wftnp.Prop
import io.homewind.ridecontrol.zwift.wftnp.Service
import io.homewind.ridecontrol.zwift.wftnp.buildNotification
import io.homewind.ridecontrol.zwift.wftnp.finishRead
import io.homewind.ridecontrol.zwift.wftnp.handle
import io.homewind.ridecontrol.zwift.wftnp.uuidFrom16
import io.homewind.ridecontrol.zwift.wftnp.uuidFromString

/**
 * @param instance mDNS instance name: the name Zwift shows for the trainer and the controller.
 *   Up to 63 bytes (21 characters measured with Zwift).
 * @param instanceSuffix append " A3F2" (addr[4], addr[5]), so two devices differ:
 *   "Homewind Control A3F2"
 * @param hostname <hostname>.local (used by announcers that can set it; NsdManager cannot)
 * @param port TCP port; 0 = any free port (tests)
 * @param trainer FTMS + CPS door opener (needed by Zwift, NETWORK.md section 1)
 * @param localOnly accept only peers on the local network (TcpServer.localPeer). A refused peer
 *   never replaces the connected app. Default true: the port is open to the whole network
 *   otherwise.
 * @param acceptLimit at most this many accepted connections per [acceptWindowMs] (refused ones
 *   do not count); 0 = no limit, at most 8
 */
data class NetConfig(
    val instance: String = "Homewind Control",   // what Zwift shows; see NETWORK.md, "Names tested with Zwift"
    val instanceSuffix: Boolean = true,
    val localOnly: Boolean = true,
    val acceptLimit: Int = 5,
    val acceptWindowMs: Long = 10_000,
    val hostname: String = "homewind-net",
    val port: Int = 36866,
    val trainer: Boolean = true,
)

/** One TCP connection as the core sees it. */
interface Link {
    /** Writes all of data or fewer bytes; returns the number written (less = failure). */
    fun write(data: ByteArray): Int
    fun close()
}

/** Characteristic identifiers (as in hrc_net.h). */
object CharId {
    const val MEAS = 1
    const val CTRL = 2
    const val RESP = 3
    const val FT_FEATURE = 10
    const val FT_DATA = 11
    const val FT_RESRANGE = 12
    const val FT_PWRRANGE = 13
    const val FT_CP = 14
    const val FT_STATUS = 15
    const val CP_MEAS = 20
    const val CP_FEATURE = 21
    const val CP_LOCATION = 22
    const val COUNT = 32
}

const val UUID_MEAS = "00000002-19ca-4651-86e5-fa29dcdd09d1"
const val UUID_CTRL = "00000003-19ca-4651-86e5-fa29dcdd09d1"
const val UUID_RESP = "00000004-19ca-4651-86e5-fa29dcdd09d1"
const val SVC_CONTROLLER = 0xFC82
const val SVC_CYCLING_POWER = 0x1818

/** The services discovery returns, in this order: FC82, 1826, 1818 (NETWORK.md section 4). */
fun buildGatt(trainer: Boolean): Gatt {
    val ctl = Service(
        uuidFrom16(SVC_CONTROLLER),
        listOf(
            Characteristic(uuidFromString(UUID_MEAS)!!, Prop.NOTIFY, CharId.MEAS),
            Characteristic(uuidFromString(UUID_CTRL)!!, Prop.WRITE, CharId.CTRL),
            Characteristic(uuidFromString(UUID_RESP)!!, Prop.NOTIFY or Prop.READ, CharId.RESP),
        ),
    )
    if (!trainer) return Gatt(listOf(ctl))
    val ft = Service(
        uuidFrom16(SVC_FITNESS_MACHINE),
        listOf(
            Characteristic(uuidFrom16(CHR_FEATURE), Prop.READ, CharId.FT_FEATURE),
            Characteristic(uuidFrom16(CHR_INDOOR_BIKE_DATA), Prop.NOTIFY, CharId.FT_DATA),
            Characteristic(uuidFrom16(CHR_RESISTANCE_RANGE), Prop.READ, CharId.FT_RESRANGE),
            Characteristic(uuidFrom16(CHR_POWER_RANGE), Prop.READ, CharId.FT_PWRRANGE),
            Characteristic(uuidFrom16(CHR_CONTROL_POINT), Prop.WRITE or Prop.NOTIFY, CharId.FT_CP),
            Characteristic(uuidFrom16(CHR_STATUS), Prop.NOTIFY, CharId.FT_STATUS),
        ),
    )
    val cp = Service(
        uuidFrom16(SVC_CYCLING_POWER),
        listOf(
            Characteristic(uuidFrom16(0x2A63), Prop.NOTIFY, CharId.CP_MEAS),
            Characteristic(uuidFrom16(0x2A65), Prop.READ, CharId.CP_FEATURE),
            Characteristic(uuidFrom16(0x2A5D), Prop.READ, CharId.CP_LOCATION),
        ),
    )
    return Gatt(listOf(ctl, ft, cp))
}

class NetCore(
    val controller: Controller,
    val config: NetConfig = NetConfig(),
    /** Optional log: connections, every message as hex (at most 64 bytes), errors. */
    var log: ((String) -> Unit)? = null,
) : Controller.Output {
    val gatt = buildGatt(config.trainer)

    private var link: Link? = null
    private val framer = Framer()
    private val notifyOn = BooleanArray(CharId.COUNT)
    private var respValue = ByteArray(0)
    /** One running 8-bit counter for all characteristics; not reset per connection. */
    var seq = 0; private set
    private var ftControl = false
    private var nowMs = 0L

    @Volatile private var powerW = 0
    @Volatile private var cadenceRpm = 0
    private var lastTrainerMs = 0L
    private var milliRevs = 0L
    private var lastCrankEvent = 0

    val clientConnected: Boolean get() = link != null

    /**
     * Values the door-opener trainer reports once a second (default 0 W, 0 rpm).
     * 0 W / 0 rpm is the decision (NETWORK.md section 4); with it Zwift still offers the
     * controller (measured on a Karoo, 2026-12-20). Do not send made-up values.
     */
    fun setTrainerData(powerW: Int, cadenceRpm: Int) {
        this.powerW = powerW.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
        this.cadenceRpm = cadenceRpm.coerceIn(0, 0xFFFF)
    }

    private fun logLine(s: String) = log?.invoke("[%10d] %s".format(nowMs, s))
    private fun logHex(label: String, d: ByteArray) {
        if (log != null) logLine("$label len=${d.size}: ${formatHex(d, d.size, 64)}")
    }

    // --- connection ----------------------------------------------------------------

    /** A new client; one at a time, a new one replaces the old one. */
    fun onClientConnected(newLink: Link, peer: String = "") {
        if (link != null) drop("replaced by a new connection")
        link = newLink
        framer.reset()
        notifyOn.fill(false)
        respValue = ByteArray(0)
        ftControl = false
        controller.onConnect()
        logLine("NET CONNECT from $peer")
    }

    /** The app closed the connection (end of stream or read error). */
    fun onClientClosed(closedLink: Link) = dropLink(closedLink, "closed by the app")

    /** Drops theLink if it is still the current client. */
    fun dropLink(theLink: Link, why: String) {
        if (theLink === link) drop(why)
    }

    /** Closes the current client (if any) and resets the controller. */
    fun drop(why: String) {
        val l = link ?: return
        link = null
        l.close()
        framer.reset()
        notifyOn.fill(false)
        respValue = ByteArray(0)
        ftControl = false
        controller.onDisconnect()
        logLine("NET DISCONNECT ($why)")
    }

    /** Bytes received from fromLink (ignored if that link is no longer the current one). */
    fun onBytes(fromLink: Link, data: ByteArray, off: Int = 0, len: Int = data.size - off) {
        if (fromLink !== link) return
        var o = 0
        while (link === fromLink && o < len) {
            o += framer.feed(data, off + o, len - o)
            if (framer.error) {
                drop("framing error")
                return
            }
            if (framer.complete) {
                handleMessage(framer.header, framer.data())
                framer.consume()
            }
        }
    }

    // --- sending ----------------------------------------------------------------------

    // A failed write calls drop(), which calls Controller.onDisconnect(). This can
    // happen inside Controller.loop() (through notifyMeasurement); the controller
    // resets its pending frame there, so the rest of that pass sends nothing.
    private fun sendRaw(buf: ByteArray): Boolean {
        val l = link ?: return false
        if (buf.isEmpty()) return false
        val w = try { l.write(buf) } catch (e: Exception) { -1 }
        if (w != buf.size) {
            // A partial message would put the app's framing out of step: close.
            logLine("NET WARN TCP write $w of ${buf.size} bytes")
            drop("TCP write failed")
            return false
        }
        return true
    }

    private fun notify(id: Int, value: ByteArray, logIt: Boolean): Boolean {
        val ch = gatt.charById(id) ?: return false
        if (id >= CharId.COUNT || !notifyOn[id]) return false
        val msg = buildNotification(seq, ch.uuid, value) ?: return false
        seq = (seq + 1) and 0xFF
        if (logIt) logHex("NET TX notify", value)
        return sendRaw(msg)
    }

    override fun notifyMeasurement(data: ByteArray): Boolean {
        val ok = notify(CharId.MEAS, data, false)
        if (ok && data.size > 7) logHex("NET TX key", data)
        return ok
    }

    // --- requests ---------------------------------------------------------------------

    private fun handleControllerWrite(value: ByteArray) {
        val keep = minOf(value.size, WRITE_COPY_MAX)
        val rep = controller.onWrite(value.copyOf(keep), keep, value.size)
        logHex("NET RX write [${rep.kind.label}]", value)
        if (rep.encryptedStop) {
            logLine("NET STOP: RideOn followed by more bytes (encrypted handshake). Nothing more is answered.")
            return
        }
        if (!rep.indicate) return
        respValue = rep.data.copyOf()
        if (!notifyOn[CharId.RESP]) {
            logHex("NET TX response NOT SENT (0004 not enabled)", rep.data)
            return
        }
        if (notify(CharId.RESP, rep.data, true)) controller.responseSent(rep.kind)
    }

    private fun handleTrainerWrite(value: ByteArray) {
        logHex("NET RX FTMS control point", value)
        val r = handleControlPoint(value, ftControl)
        if (r.response.isEmpty()) return
        if (r.controlGranted) ftControl = true
        if (r.controlReleased) ftControl = false
        notify(CharId.FT_CP, r.response, true)
        if (r.status.isNotEmpty()) notify(CharId.FT_STATUS, r.status, true)
    }

    private fun trainerRead(id: Int): ByteArray = when (id) {
        CharId.FT_FEATURE -> buildFeature()
        CharId.FT_RESRANGE -> buildResistanceRange()
        CharId.FT_PWRRANGE -> buildPowerRange()
        CharId.CP_FEATURE -> byteArrayOf(0x08, 0x00, 0x00, 0x00)   // crank revolution data supported
        CharId.CP_LOCATION -> byteArrayOf(0x0D)                    // rear hub
        else -> ByteArray(0)
    }

    private fun handleMessage(h: Header, data: ByteArray) {
        logHex("NET RX type ${h.type} seq=${h.seq}", data)
        val handled = handle(gatt, h, data)
        val req = handled.request
        var out = handled.answer
        if (req.action == Action.Read) {
            val value = if (req.charId == CharId.RESP) respValue.copyOf() else trainerRead(req.charId)
            out = finishRead(h.seq, data, value)
        }
        if (out == null || out.isEmpty()) {
            drop("answer could not be built")
            return
        }
        if (!sendRaw(out)) return

        if (req.action == Action.Enable) {
            if (req.charId < CharId.COUNT) notifyOn[req.charId] = req.enable
            if (req.charId == CharId.MEAS) controller.onMeasurementSubscription(req.enable)
            if (req.charId == CharId.RESP) controller.onResponseSubscription(req.enable)
        } else if (req.action == Action.Write) {
            if (req.charId == CharId.CTRL) handleControllerWrite(req.value)
            else if (req.charId == CharId.FT_CP) handleTrainerWrite(req.value)
        }
    }

    // --- every pass ------------------------------------------------------------------

    /** Runs the controller and the trainer data. Call every few ms with a monotonic clock. */
    fun loop(now: Long) {
        nowMs = now
        controller.loop(now, this)
        pumpTrainer(now)
    }

    private fun pumpTrainer(now: Long) {
        if (!config.trainer || link == null) return
        if (!notifyOn[CharId.FT_DATA] && !notifyOn[CharId.CP_MEAS]) return
        if (now - lastTrainerMs < 1000) return
        lastTrainerMs = now
        val p = powerW
        val cad = cadenceRpm
        val msg = buildIndoorBikeData(speedForPower(p), (cad * 2) and 0xFFFF, p)
        if (notifyOn[CharId.FT_DATA]) notify(CharId.FT_DATA, msg, false)

        // Cycling Power Measurement: flags 0x0020 (crank data), power, crank revs,
        // last crank event in 1/1024 s, back-dated to the last whole revolution.
        val before = milliRevs / 1000
        milliRevs = (milliRevs + cad.toLong() * 1000 / 60) and 0xFFFFFFFFL
        if (milliRevs / 1000 != before && cad > 0) {
            val sinceRev = (milliRevs % 1000) * 60L * 1024L / (cad.toLong() * 1000L)
            lastCrankEvent = ((now * 1024 / 1000 - sinceRev) and 0xFFFF).toInt()
        }
        val revs = ((milliRevs / 1000) and 0xFFFF).toInt()
        val cp = byteArrayOf(
            0x20, 0x00, p.toByte(), (p ushr 8).toByte(), revs.toByte(), (revs ushr 8).toByte(),
            lastCrankEvent.toByte(), (lastCrankEvent ushr 8).toByte(),
        )
        if (notifyOn[CharId.CP_MEAS]) notify(CharId.CP_MEAS, cp, false)
    }
}
