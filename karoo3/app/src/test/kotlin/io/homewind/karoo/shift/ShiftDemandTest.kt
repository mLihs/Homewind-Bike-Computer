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

    @Test fun withoutIndoorOnlyRideAndSettingsCount() {
        d.setIndoor(false)
        d.acquire("view:shift")
        d.setAppConnected(true)
        assertFalse(d.demand.value) // a field or an app alone does not start it
        d.acquire(ShiftDemand.SETTINGS_KEY)
        assertTrue(d.demand.value) // settings open: pairing
        d.release(ShiftDemand.SETTINGS_KEY)
        eventually { !d.demand.value }
        d.acquire(ShiftDemand.RIDE_KEY)
        assertTrue(d.demand.value)
        d.release(ShiftDemand.RIDE_KEY) // ride ended, app still connected, field still shown
        eventually { !d.demand.value }
    }

    @Test fun startingWithIndoorOffAFieldDoesNotStartIt() {
        val off = ShiftDemand(scope, grace, initialIndoor = false)
        off.acquire("view:shift")
        assertFalse(off.demand.value)
        off.setIndoor(true)
        assertTrue(off.demand.value)
    }

    @Test fun switchingIndoorOnKeepsItRunningWithTheApp() {
        d.setIndoor(false)
        d.acquire(ShiftDemand.RIDE_KEY)
        d.setAppConnected(true)
        d.setIndoor(true)
        d.release(ShiftDemand.RIDE_KEY)
        Thread.sleep(grace * 2)
        assertTrue(d.demand.value)
        d.setIndoor(false) // off again: nothing holds it any more
        eventually { !d.demand.value }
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

    @Test fun everySettingsScreenCountsWithoutIndoor() {
        d.setIndoor(false)
        d.acquire("view:shift")
        assertFalse(d.demand.value)
        d.acquire("settings-page-1")
        assertTrue(d.demand.value)
        d.release("settings-page-1")
        eventually { !d.demand.value }
    }

    /** The brake follows [ShiftDemand.needed]: it ends with the ride, not after the grace time. */
    @Test fun neededHasNoGrace() {
        d.setIndoor(false)
        d.acquire(ShiftDemand.RIDE_KEY)
        assertTrue(d.needed.value)
        d.release(ShiftDemand.RIDE_KEY)
        assertFalse(d.needed.value)
        assertTrue(d.demand.value)
        d.acquire(ShiftDemand.RIDE_KEY)
        d.clear()
        assertFalse(d.needed.value)
    }
}
