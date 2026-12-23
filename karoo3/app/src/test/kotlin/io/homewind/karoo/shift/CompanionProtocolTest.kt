package io.homewind.karoo.shift

import io.homewind.karoo.shift.CompanionProtocol.Rc
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionProtocolTest {
    @Test fun packetLayoutIsLittleEndian() {
        val p = CompanionProtocol.packet(CompanionProtocol.STEER, 0xA1B2C3D4L, 0x0102, -80, 0)
        assertArrayEquals(
            byteArrayOf(
                0x48, 0x57, 1, 1,
                0xD4.toByte(), 0xC3.toByte(), 0xB2.toByte(), 0xA1.toByte(),
                0x02, 0x01,
                0xB0.toByte(), 0xFF.toByte(), // -80
                0, 0, 0, 0,
            ),
            p,
        )
    }

    @Test fun eventPacketCarriesTheId() {
        val p = CompanionProtocol.packet(CompanionProtocol.SHIFT_UP, 1, 0, 0, 0xFFFF)
        assertEquals(16, p.size)
        assertEquals(2, p[3].toInt())
        assertEquals(0xFF.toByte(), p[12])
        assertEquals(0xFF.toByte(), p[13])
    }

    @Test fun angleInTenthsRightPositive() {
        assertEquals(150, CompanionProtocol.tenths(15.0))
        assertEquals(-80, CompanionProtocol.tenths(-8.0))
        assertEquals(0, CompanionProtocol.tenths(Double.NaN))
        assertEquals(1800, CompanionProtocol.tenths(500.0))
    }

    @Test fun parsesStateKeys() {
        val info = CompanionProtocol.parseState("v=1\nmode=pure\nrc=app\nrc_proto=zwift\nrc_input=karoo\nrc_comp=1\nrc_sess=1\nrc_app=Zwift Desktop, PC\n")!!
        assertEquals(Rc.APP, info.rc)
        assertEquals("zwift", info.proto)
        assertTrue(info.karooInput)
        assertTrue(info.comp)
        assertTrue(info.sess)
        assertEquals("Zwift Desktop, PC", info.app)
    }

    @Test fun oldFirmwareHasNoInfo() {
        assertNull(CompanionProtocol.parseState("v=1\nmode=pure\n"))
        assertNull(CompanionProtocol.parseState("v=1\nrc=off\n")) // no rc_sess
    }

    @Test fun featureOffDoesNotControl() {
        val info = CompanionProtocol.parseState("v=1\nrc=off\nrc_input=karoo\nrc_comp=0\nrc_sess=0\nrc_app=\n")!!
        assertFalse(CompanionProtocol.shouldRegister(info, haveToken = false))
    }

    @Test fun parsesSession() {
        assertEquals(0x0a1b2c3dL to 47112, CompanionProtocol.parseSession("token=0a1b2c3d\nport=47112\n"))
        assertNull(CompanionProtocol.parseSession("token=00000000\nport=47112"))
        assertNull(CompanionProtocol.parseSession("ERR:wait"))
        assertEquals(5L to 47112, CompanionProtocol.parseSession("token=00000005"))
    }

    private fun info(rc: Rc = Rc.WAITING, karoo: Boolean = true, comp: Boolean = false, sess: Boolean = false) =
        CompanionProtocol.Info(rc, "obc", karoo, comp, sess, "")

    @Test fun registerRules() {
        // Table of the hand-over, section 4.
        assertFalse(CompanionProtocol.shouldRegister(info(rc = Rc.NOWIFI), false))
        assertFalse(CompanionProtocol.shouldRegister(info(karoo = false), false))
        assertTrue(CompanionProtocol.shouldRegister(info(sess = false), false))
        assertTrue(CompanionProtocol.shouldRegister(info(sess = true), false)) // ours from an earlier run
        assertFalse(CompanionProtocol.shouldRegister(info(sess = true), true)) // connected
        // Another host holds it and is live: wait instead of taking it back.
        assertFalse(CompanionProtocol.shouldRegister(info(sess = false, comp = true), false))
        // Session lost (reboot, IP change) and nobody live: register again.
        assertTrue(CompanionProtocol.shouldRegister(info(sess = false, comp = false), true))
    }

    @Test fun connectedNeedsTokenAndSession() {
        assertTrue(CompanionProtocol.connected(info(sess = true), true))
        assertFalse(CompanionProtocol.connected(info(sess = true), false))
        assertFalse(CompanionProtocol.connected(info(sess = false), true))
        assertFalse(CompanionProtocol.connected(info(sess = true, karoo = false), true))
        assertFalse(CompanionProtocol.connected(null, true))
    }

    @Test fun oldFirmwareWithoutStateApiCountsAsAnswered() {
        assertTrue(CompanionProtocol.stateAnswered(404, "", featureSeen = false)) // before 2.2: "Needs a Homewind update"
        assertFalse(CompanionProtocol.stateAnswered(404, "", featureSeen = true)) // passing state
        assertTrue(CompanionProtocol.stateAnswered(200, "v=1\nrc=app", featureSeen = true))
        assertFalse(CompanionProtocol.stateAnswered(200, "<html>", featureSeen = false))
        assertFalse(CompanionProtocol.stateAnswered(503, "v=1", featureSeen = false))
    }
}
