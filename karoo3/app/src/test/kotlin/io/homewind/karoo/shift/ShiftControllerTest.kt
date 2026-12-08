// Written from the OpenBikeControl specification (MIT) and Homewind captures; contains no third-party implementation code.
package io.homewind.karoo.shift

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShiftControllerTest {
    private var now = 0L
    private val clock = { now }

    private class FakeTarget(var result: ShiftResult = ShiftResult.SENT) : ShiftTarget {
        val sent = mutableListOf<ShiftDir>()
        var fail = false
        override val state: StateFlow<ShiftState> = MutableStateFlow(ShiftState.WAITING)
        override fun start() {}
        override fun stop() {}
        override suspend fun shift(dir: ShiftDir): ShiftResult {
            if (fail) throw IllegalStateException("boom")
            sent += dir
            return result
        }
    }

    private val target = FakeTarget()
    private val fired = mutableListOf<ShiftAlert>()
    private val alerts = ShiftAlerts(clock, { fired += it })
    private val controller = ShiftController(target, alerts, clock)

    @Test fun sendsInOrder() = runTest {
        controller.enqueue(ShiftDir.UP)
        controller.enqueue(ShiftDir.DOWN)
        controller.enqueue(ShiftDir.UP)
        controller.drain()
        assertEquals(listOf(ShiftDir.UP, ShiftDir.DOWN, ShiftDir.UP), target.sent)
        assertTrue(fired.isEmpty())
    }

    @Test fun queueHoldsFour() = runTest {
        repeat(4) { assertTrue(controller.enqueue(ShiftDir.UP)) }
        assertFalse(controller.enqueue(ShiftDir.DOWN))
        assertFalse(controller.enqueue(ShiftDir.DOWN))
        controller.drain()
        assertEquals(List(4) { ShiftDir.UP }, target.sent)
    }

    @Test fun dropsStaleShifts() = runTest {
        controller.enqueue(ShiftDir.UP)
        now = 1_000
        controller.enqueue(ShiftDir.DOWN)
        now = 1_501 // UP waited 1501 ms, DOWN 501 ms
        controller.drain()
        assertEquals(listOf(ShiftDir.DOWN), target.sent)
    }

    @Test fun exactlyMaxAgeIsStillSent() = runTest {
        controller.enqueue(ShiftDir.UP)
        now = ShiftController.MAX_AGE_MS
        controller.drain()
        assertEquals(listOf(ShiftDir.UP), target.sent)
    }

    @Test fun noAppAlertAtMostEveryTenSeconds() = runTest {
        target.result = ShiftResult.NO_APP
        controller.enqueue(ShiftDir.UP)
        controller.enqueue(ShiftDir.UP)
        controller.drain()
        assertEquals(listOf(ShiftAlert.NO_APP), fired)
        now = 9_999
        controller.enqueue(ShiftDir.UP)
        controller.drain()
        assertEquals(1, fired.size)
        now = 10_000
        controller.enqueue(ShiftDir.UP)
        controller.drain()
        assertEquals(2, fired.size)
    }

    @Test fun offAndFailedAlerts() = runTest {
        target.result = ShiftResult.OFF
        controller.enqueue(ShiftDir.UP)
        controller.drain()
        target.fail = true
        controller.enqueue(ShiftDir.DOWN)
        controller.drain()
        assertEquals(listOf(ShiftAlert.OFF, ShiftAlert.FAILED), fired)
    }

    @Test fun lostAlertOnAppToLostOnly() {
        alerts.onState(ShiftState.WAITING, recording = false)
        alerts.onState(ShiftState.LOST, recording = false) // was not "app" just before
        assertTrue(fired.isEmpty())
        alerts.onState(ShiftState.app("MyWhoosh"), recording = false)
        alerts.onState(ShiftState.LOST, recording = false)
        assertEquals(listOf(ShiftAlert.LOST), fired)
    }

    @Test fun lostAlertRateLimitedWhenFlapping() {
        repeat(5) {
            alerts.onState(ShiftState.app("MyWhoosh"), recording = true)
            alerts.onState(ShiftState.LOST, recording = true)
            now += 5_000
        }
        assertEquals(listOf(ShiftAlert.LOST), fired)
        now = 60_000
        alerts.onState(ShiftState.app("MyWhoosh"), recording = true)
        alerts.onState(ShiftState.LOST, recording = true)
        assertEquals(2, fired.size)
    }

    @Test fun noWifiAlertOnlyWhileRecording() {
        alerts.onState(ShiftState.NO_WIFI, recording = false)
        assertTrue(fired.isEmpty())
        // Recording starts with Wi-Fi still off (the Karoo turns it off in the ride app).
        alerts.onState(ShiftState.NO_WIFI, recording = true)
        assertEquals(listOf(ShiftAlert.NO_WIFI), fired)
        // Same condition again: no repeat.
        alerts.onState(ShiftState.NO_WIFI, recording = true)
        assertEquals(1, fired.size)
    }
}
