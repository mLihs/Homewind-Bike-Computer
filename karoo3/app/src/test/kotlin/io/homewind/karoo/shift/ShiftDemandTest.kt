// Written from the OpenBikeControl specification (MIT) and Homewind captures; contains no third-party implementation code.
package io.homewind.karoo.shift

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Real time with a short grace (200 ms instead of 10 s). */
class ShiftDemandTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val grace = 200L
    private val d = ShiftDemand(scope, grace)

    @After fun tearDown() = scope.cancel()

    private fun eventually(timeoutMs: Long = 2_000, check: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (check()) return
            Thread.sleep(10)
        }
        assertTrue(check())
    }

    @Test fun runNeedsSwitchAndDemand() {
        assertTrue(ShiftDemand.run(switchOn = true, needed = true))
        assertFalse(ShiftDemand.run(switchOn = false, needed = true))
        assertFalse(ShiftDemand.run(switchOn = true, needed = false))
    }

    @Test fun userHoldsThenGrace() {
        assertFalse(d.demand.value)
        d.acquire("view:a")
        assertTrue(d.demand.value)
        d.release("view:a")
        assertTrue("still on during the grace", d.demand.value)
        eventually { !d.demand.value }
    }

    @Test fun reacquireDuringGraceKeepsRunning() {
        d.acquire("view:a")
        d.release("view:a")
        Thread.sleep(grace / 2)
        d.acquire("view:b") // page swipe: next field view
        Thread.sleep(grace * 2)
        assertTrue(d.demand.value)
    }

    @Test fun anyOfSeveralUsersHolds() {
        d.acquire("ride")
        d.acquire("view:a")
        d.release("ride")
        Thread.sleep(grace * 2)
        assertTrue(d.demand.value)
        d.release("view:a")
        eventually { !d.demand.value }
    }

    @Test fun connectedAppKeepsRunningWithoutUsers() {
        d.acquire("ride")
        d.setAppConnected(true)
        d.release("ride") // ride ended, MyWhoosh still connected
        Thread.sleep(grace * 2)
        assertTrue(d.demand.value)
        d.setAppConnected(false) // app gone, nobody else: normal grace
        assertTrue(d.demand.value)
        eventually { !d.demand.value }
    }

    @Test fun rideEndedStopsDespiteConnectedApp() {
        d.acquire(ShiftDemand.RIDE_KEY)
        d.setAppConnected(true)
        d.rideEnded() // ride saved, MyWhoosh / Zwift still open
        assertTrue(d.demand.value) // grace first
        eventually { !d.demand.value }
    }

    @Test fun rideEndedKeepsRunningWhileAFieldIsShown() {
        d.acquire(ShiftDemand.RIDE_KEY)
        d.acquire("view:shift")
        d.setAppConnected(true)
        d.rideEnded()
        Thread.sleep(grace * 2)
        assertTrue(d.demand.value)
        d.release("view:shift")
        eventually { !d.demand.value }
    }

    @Test fun nextRideCountsTheAppAgain() {
        d.acquire(ShiftDemand.RIDE_KEY)
        d.setAppConnected(true)
        d.rideEnded()
        d.acquire(ShiftDemand.RIDE_KEY) // next ride starts before the grace ran out
        Thread.sleep(grace * 2)
        assertTrue(d.demand.value)
    }

    @Test fun afterTheStopAConnectedAppCountsAgain() {
        d.acquire(ShiftDemand.RIDE_KEY)
        d.setAppConnected(true)
        d.rideEnded()
        eventually { !d.demand.value }
        d.setAppConnected(false) // the stop disconnected the app
        // Later, riding without recording: settings open, app connects, settings closed.
        d.acquire("settings")
        d.setAppConnected(true)
        d.release("settings")
        Thread.sleep(grace * 2)
        assertTrue(d.demand.value)
    }

    @Test fun appReconnectDuringGraceKeepsRunning() {
        d.setAppConnected(true)
        assertTrue(d.demand.value)
        d.setAppConnected(false)
        Thread.sleep(grace / 2)
        d.setAppConnected(true)
        Thread.sleep(grace * 2)
        assertTrue(d.demand.value)
    }

    @Test fun releaseOfUnknownKeyChangesNothing() {
        d.release("never")
        assertFalse(d.demand.value)
        d.acquire("a")
        d.release("other")
        Thread.sleep(grace * 2)
        assertTrue(d.demand.value)
    }

    @Test fun clearStopsAtOnce() {
        d.acquire("a")
        d.setAppConnected(true)
        d.clear()
        assertFalse(d.demand.value)
    }
}
