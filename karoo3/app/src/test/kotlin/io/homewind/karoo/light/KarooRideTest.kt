package io.homewind.karoo.light

import io.hammerhead.karooext.models.DataType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KarooRideTest {
    @Test fun metresPerSecondToTenthsOfKmh() {
        assertEquals(360, KarooRide.kmh10(10.0))
        assertEquals(0, KarooRide.kmh10(0.0))
        assertNull(KarooRide.kmh10(null))
        assertNull(KarooRide.kmh10(Double.NaN))
    }

    @Test fun trainerHasPowerAndSpeed() {
        assertTrue(KarooRide.isTrainer(listOf(DataType.Source.SPEED, DataType.Source.POWER)))
        assertFalse(KarooRide.isTrainer(listOf(DataType.Source.POWER, DataType.Source.CADENCE)))
        assertFalse(KarooRide.isTrainer(listOf(DataType.Source.SPEED)))
    }

    @Test fun speedOfAnotherSensorIsNotTheTrainers() {
        assertTrue(KarooRide.fromTrainer("abc", "abc"))
        assertTrue(KarooRide.fromTrainer(null, "abc"))
        assertFalse(KarooRide.fromTrainer("gps", "abc"))
    }
}
