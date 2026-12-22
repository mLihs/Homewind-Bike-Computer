package io.homewind.karoo.shift

import io.homewind.karoo.Prefs.RideApp
import io.homewind.karoo.shift.ShiftRuntime.Selection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The Karoo's own server runs only in Homewind Karoo mode. */
class RouteTest {
    @Test fun companionNeverRunsTheKaroosOwnServer() {
        for (app in RideApp.entries) {
            assertEquals(Selection.ViaHomewind("h"), ShiftRuntime.selection(true, app, light = false, host = "h"))
            assertNull(ShiftRuntime.selection(true, app, light = false, host = null))
        }
    }

    @Test fun karooModeRunsTheChosenAppWithOrWithoutADevice() {
        assertEquals(Selection.Direct(RideApp.ZWIFT), ShiftRuntime.selection(true, RideApp.ZWIFT, light = true, host = "h"))
        assertEquals(Selection.Direct(RideApp.OBC), ShiftRuntime.selection(true, RideApp.OBC, light = true, host = null))
    }

    @Test fun nothingRunsWhenNotNeededAndAnotherAddressIsAnotherSelection() {
        assertNull(ShiftRuntime.selection(false, RideApp.OBC, light = true, host = "h"))
        assert(ShiftRuntime.selection(true, RideApp.OBC, false, "a") != ShiftRuntime.selection(true, RideApp.OBC, false, "b"))
    }
}
