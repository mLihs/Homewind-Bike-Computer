package io.homewind.karoo.shift

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BrakeProtocolTest {
    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test fun valuesToPercent() {
        assertEquals(0, BrakeProtocol.percent(b(1, 0x1A, 0)))
        assertEquals(100, BrakeProtocol.percent(b(1, 0x1A, 1)))
        assertEquals(1, BrakeProtocol.percent(b(1, 0x1A, 2)))
        assertEquals(50, BrakeProtocol.percent(b(1, 0x1A, 0x33)))
        assertEquals(100, BrakeProtocol.percent(b(1, 0x1A, 0x65)))
    }

    @Test fun invalidMessagesAreIgnored() {
        assertNull(BrakeProtocol.percent(b()))
        assertNull(BrakeProtocol.percent(b(1, 0x1A)))
        assertNull(BrakeProtocol.percent(b(2, 0x1A, 0x33)))
        assertNull(BrakeProtocol.percent(b(1, 0x18, 1)))
        assertNull(BrakeProtocol.percent(b(1, 0x1A, 0x66)))
        assertNull(BrakeProtocol.percent(b(1, 0x1A, 0xFF)))
    }

    @Test fun brakeAmongOtherButtons() {
        assertEquals(9, BrakeProtocol.percent(b(1, 0x01, 1, 0x1A, 10)))
        assertEquals(0, BrakeProtocol.percent(b(1, 0x1A, 10, 0x1A, 0)))
    }

    @Test fun modelTellsTheSensorApart() {
        assertTrue(BrakeProtocol.isBrakeSensor("Brake Sensor".toByteArray()))
        assertTrue(BrakeProtocol.isBrakeSensor("Brake Sensor\u0000".toByteArray()))
        assertFalse(BrakeProtocol.isBrakeSensor("Click".toByteArray()))
        assertFalse(BrakeProtocol.isBrakeSensor(null))
    }

    @Test fun watchAsksOnlyWhileBraking() {
        val w = BrakeWatch()
        w.heard(1_000)
        assertEquals(BrakeWatch.Step.WAIT, w.step(60_000, braking = false))
        w.heard(60_000)
        assertEquals(BrakeWatch.Step.WAIT, w.step(60_999, braking = true))
        assertEquals(1, w.waitMs(60_999, braking = true))
        assertEquals(BrakeWatch.Step.ASK, w.step(61_000, braking = true))
    }

    @Test fun watchGivesUpWithoutAnAnswer() {
        val w = BrakeWatch()
        w.heard(0)
        w.asked(1_000)
        assertEquals(BrakeWatch.Step.WAIT, w.step(2_499, braking = true))
        assertEquals(BrakeWatch.Step.LOST, w.step(2_500, braking = true))
        w.answered(2_000)
        assertEquals(BrakeWatch.Step.WAIT, w.step(2_500, braking = true))
        assertEquals(BrakeWatch.Step.ASK, w.step(3_000, braking = true))
    }

    @Test fun calibrationMessages() {
        assertEquals(BrakeCalibration(BrakeCalibration.State.RUNNING, 8_000, 96, 5), BrakeCalibration.parse(b(1, 1, 80, 96), 5))
        assertEquals(255, BrakeCalibration.parse(b(1, 2, 0, 0xFF), 5)?.level)
        assertEquals(BrakeCalibration.State.NOT_STORED, BrakeCalibration.parse(b(1, 6, 0, 0), 5)?.state)
        assertNull(BrakeCalibration.parse(b(1, 0, 0, 0), 5))
        assertNull(BrakeCalibration.parse(b(1, 7, 0, 0), 5))
        assertNull(BrakeCalibration.parse(b(2, 1, 0, 0), 5))
        assertNull(BrakeCalibration.parse(b(1, 1, 0), 5))
    }

    @Test fun calibrationIsShownForAWhile() {
        val done = BrakeCalibration(BrakeCalibration.State.DONE, at = 0)
        assertEquals(done, done.shown(9_999))
        assertNull(done.shown(10_000))
        val running = BrakeCalibration(BrakeCalibration.State.RUNNING, 5_000, at = 0)
        assertEquals(running, running.shown(2_999))
        assertEquals(BrakeCalibration.State.NO_ANSWER, running.shown(3_000)?.state)
        assertNull(running.shown(13_000))
    }

    @Test fun uidInTheSensorList() {
        val a = "AA:BB:CC:DD:EE:0F"
        assertEquals(a, BrakeProtocol.address(BrakeProtocol.uid(a)))
        assertNull(BrakeProtocol.address(a))
        assertNull(BrakeProtocol.address("brake-"))
        assertNull(BrakeProtocol.address("brake-AA:BB"))
    }
}
