package io.homewind.karoo.shift

import io.homewind.karoo.shift.BarPlayback.Frame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BarPlaybackTest {
    private val p = BarPlayback(keepPeaks = true)

    @Test fun nothingMovesGivesOneFrame() {
        assertEquals(listOf(Frame(0, 0)), p.next(200))
    }

    @Test fun glidesToTheNewestValueAndHolds() {
        p.record(10, 40)
        p.record(20, 100)
        val f = p.next(500)
        assertEquals(BarPlayback.HOLD_FRAMES, f.size)
        assertEquals(listOf(20, 40, 60, 80, 100), f.take(5).map { it.bar })
        assertTrue(f.all { it.number == 100 })
        assertTrue(f.drop(5).all { it.bar == 100 })
        assertEquals(listOf(Frame(100, 100)), p.next(500))
    }

    @Test fun shortGlideIsThereAtOnce() {
        p.record(10, 60)
        assertEquals(listOf(30, 60, 60), p.next(200).take(3).map { it.bar })
    }

    @Test fun aShortPressShowsItsPeakAndEndsAtZero() {
        p.record(10, 60)
        p.record(20, 0)
        val f = p.next(200)
        assertEquals(listOf(Frame(60, 60), Frame(0, 0)), f.take(2))
        assertEquals(0, f.last().bar)
        assertEquals(listOf(Frame(0, 0)), p.next(200))
    }

    @Test fun withoutPeaksOnlyTheNewestCounts() {
        val s = BarPlayback(keepPeaks = false)
        s.record(10, -60)
        s.record(20, 0)
        assertEquals(1, s.next(200).size)
        s.record(30, -40)
        assertEquals(listOf(-20, -40), s.next(200).take(2).map { it.bar })
    }

    @Test fun releasingIsNoPeak() {
        p.record(10, 80)
        p.next(200)
        p.record(20, 0)
        assertEquals(listOf(40, 0), p.next(200).take(2).map { it.bar })
    }

    @Test fun waitingSinceNamesTheOldestChangeNotDrawn() {
        assertNull(p.waitingSince())
        p.record(300, 10)
        p.record(400, 20)
        assertEquals(300L, p.waitingSince())
        p.next(200)
        assertNull(p.waitingSince())
    }

    @Test fun everyDrawingEndsOnTheNewestValue() {
        val rnd = java.util.Random(1)
        for (glide in listOf(200L, 500L, 1_000L)) for (peaks in listOf(true, false)) {
            val b = BarPlayback(peaks)
            repeat(500) { t ->
                var last: Int? = null
                repeat(rnd.nextInt(4)) { b.record(t.toLong(), (rnd.nextInt(201) - 100).also { last = it }) }
                val f = b.next(glide)
                last?.let { assertEquals(it, f.last().bar) }
                assertTrue(f.size == 1 || f.size == BarPlayback.HOLD_FRAMES)
            }
        }
    }
}
