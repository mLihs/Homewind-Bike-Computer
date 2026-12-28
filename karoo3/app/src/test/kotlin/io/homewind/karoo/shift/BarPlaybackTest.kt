package io.homewind.karoo.shift

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BarPlaybackTest {
    private val p = BarPlayback(keepPeaks = true)

    @Test fun nothingMovesGivesOneFrame() {
        assertEquals(listOf(BarPlayback.Frame(0, 0)), p.next(0, 1_000, 200))
    }

    @Test fun barGlidesAndNumberFollowsTheStep() {
        p.record(500, 100)
        val f = p.next(0, 1_000, 1_000)
        assertEquals(BarPlayback.HOLD_FRAMES, f.size)
        assertEquals((10..100 step 10).toList(), f.take(10).map { it.bar })
        assertTrue(f.all { it.number == 100 })
        assertTrue(f.drop(10).all { it.bar == 100 })
        assertEquals(listOf(BarPlayback.Frame(100, 100)), p.next(1_000, 2_000, 1_000))
    }

    @Test fun shortStepsFollowTheLever() {
        p.record(300, 80)
        p.record(700, 0)
        val f = p.next(0, 1_000, 200)
        assertEquals(listOf(0, 0, 40, 80, 80, 80, 40, 0, 0, 0), f.take(10).map { it.bar })
        assertEquals(0, f.last().bar)
    }

    @Test fun aShortPressIsNotLostAndTheEndIsAlwaysTheNewestValue() {
        p.record(100, 60)
        p.record(300, 0)
        val first = p.next(0, 1_000, 1_000)
        assertEquals(60, first.last().bar) // the highest within the step
        val second = p.next(1_000, 2_000, 1_000)
        assertEquals(0, second.last().bar)
        assertEquals(1, p.next(2_000, 3_000, 1_000).size)
    }

    @Test fun shortWindowPlaysShort() {
        p.record(50, 40)
        val f = p.next(0, 200, 200)
        assertEquals(listOf(20, 40, 40), f.take(3).map { it.bar })
    }

    @Test fun everyRandomRunEndsOnTheNewestValue() {
        val rnd = java.util.Random(1)
        for (step in listOf(200L, 500L, 1_000L)) repeat(200) {
            val b = BarPlayback(keepPeaks = rnd.nextBoolean())
            var last = 0
            for (t in 0L until 3_000L step 50) if (rnd.nextInt(3) == 0) b.record(t, rnd.nextInt(101).also { last = it })
            var from = 0L
            var frames: List<BarPlayback.Frame>
            var rounds = 0
            do {
                frames = b.next(from, from + 1_030, step)
                from += 1_030
                assertTrue(++rounds < 8)
            } while (frames.size > 1 || from < 3_000)
            assertEquals(last, frames.single().bar)
        }
    }

    @Test fun waitingSinceNamesTheOldestValueNotDrawn() {
        assertEquals(null, p.waitingSince())
        p.record(300, 10)
        p.record(400, 20)
        assertEquals(300L, p.waitingSince())
        p.next(300, 500, 200)
        assertEquals(null, p.waitingSince())
    }
}
