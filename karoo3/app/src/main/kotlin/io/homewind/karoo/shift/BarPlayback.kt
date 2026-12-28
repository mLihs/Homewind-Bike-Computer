package io.homewind.karoo.shift

import kotlin.math.roundToInt

/**
 * The Karoo takes one drawing per second from a data field. So a drawing carries the values since the
 * last one as [Frame]s of [FRAME_MS] each, which the Karoo plays by itself: the bar glides, up to a
 * second behind the lever or the handlebar.
 *
 * The values are taken every "step" (0.2, 0.5 or 1 s); with [keepPeaks] the highest within a step, so
 * a short press of the brake is not lost, else the last one. The bar moves evenly between them, the
 * number changes with the step. Thread-safe.
 */
class BarPlayback(private val keepPeaks: Boolean) {
    data class Frame(val bar: Int, val number: Int)

    private class Event(val at: Long, val value: Int)

    private val events = ArrayList<Event>()

    /** The newest value recorded. */
    private var current = 0

    /** Where the last drawing ended. */
    private var end = 0

    /** The real value at that time; lower than [end] when a peak was shown. */
    private var played = 0

    @Synchronized
    fun record(now: Long, value: Int) {
        if (value == current) return
        current = value
        events += Event(now, value)
        if (events.size > MAX_EVENTS) events.removeAt(0)
    }

    /** When the oldest value not drawn yet came in, null = none. */
    @Synchronized
    fun waitingSince(): Long? = events.firstOrNull()?.at

    /**
     * Frames for the time from [from] to [now]; the last one is held up to [HOLD_FRAMES], longer than
     * the gap to the next drawing, because the Karoo starts again at the first frame. One single frame
     * = nothing moves any more and the newest value is shown.
     */
    @Synchronized
    fun next(from: Long, now: Long, stepMs: Long): List<Frame> {
        val span = (now - from).coerceIn(FRAME_MS, WINDOW_MS)
        val count = (span / FRAME_MS).toInt()
        val steps = ((span + stepMs - 1) / stepMs).toInt().coerceAtLeast(1)
        val length = (now - from).coerceAtLeast(1)

        val points = IntArray(steps + 1)
        points[0] = end
        for (k in 1..steps) {
            val until = if (k == steps) now else from + length * k / steps
            var highest: Int? = null
            while (events.isNotEmpty() && events[0].at <= until) {
                played = events.removeAt(0).value
                highest = maxOf(highest ?: played, played)
            }
            points[k] = if (keepPeaks) highest ?: played else played
        }
        end = points[steps]
        if (points.all { it == end } && end == current) return listOf(Frame(end, end))

        val frames = ArrayList<Frame>(HOLD_FRAMES)
        for (f in 1..count) {
            val x = f.toDouble() * steps / count
            val k = Math.ceil(x - 1e-9).toInt().coerceIn(1, steps)
            val part = x - (k - 1)
            frames += Frame((points[k - 1] + (points[k] - points[k - 1]) * part).roundToInt(), points[k])
        }
        while (frames.size < HOLD_FRAMES) frames += Frame(end, end)
        return frames
    }

    /** Without a sensor: starts again at 0; a value that comes later is recorded as new. */
    @Synchronized
    fun reset() {
        events.clear()
        current = 0
        end = 0
        played = 0
    }

    companion object {
        const val FRAME_MS = 100L
        const val WINDOW_MS = 1_000L
        const val HOLD_FRAMES = 16
        private const val MAX_EVENTS = 300
    }
}
