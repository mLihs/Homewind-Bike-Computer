package io.homewind.karoo.shift

import io.homewind.karoo.shift.BarTap.Action
import org.junit.Assert.assertEquals
import org.junit.Test

class BarTapTest {
    private val t = BarTap(700) // times below fit this window

    @Test fun singleTapsSetStraight() {
        assertEquals(Action.STRAIGHT, t.tap(1_000, on = true))
        assertEquals(Action.STRAIGHT, t.tap(1_701, on = true))
    }

    @Test fun doubleTapTurnsOffAndAThirdDoesNothing() {
        assertEquals(Action.STRAIGHT, t.tap(1_000, on = true))
        assertEquals(Action.OFF, t.tap(1_400, on = true))
        assertEquals(Action.IGNORED, t.tap(1_700, on = false))
        assertEquals(Action.ON, t.tap(2_200, on = false))
        assertEquals(Action.STRAIGHT, t.tap(2_400, on = true)) // a double tap on "off" never ends off
    }
}
