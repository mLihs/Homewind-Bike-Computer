package io.homewind.karoo.shift

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The Karoo takes one drawing per second from a data field. A drawing goes straight to the newest
 * value; so that it does not jump, it carries a short glide there from the value shown before, as
 * [Frame]s of [FRAME_MS] each, which the Karoo plays by itself.
 *
 * With [keepPeaks] a short press of the brake between two drawings is not lost: the glide goes over
 * its highest value to the newest one. Thread-safe.
 */
class BarPlayback(private val keepPeaks: Boolean) {
    data class Frame(val bar: Int, val number: Int)

    /** The newest value. */
    private var current = 0

    /** Highest value since the last drawing. */
    private var peak = 0

    /** Where the last drawing ended. */
    private var shown = 0
    private var changedAt: Long? = null

    @Synchronized
    fun record(now: Long, value: Int) {
        if (value == current) return
        current = value
        peak = maxOf(peak, value)
        if (changedAt == null) changedAt = now
    }

    /** When the oldest change not drawn yet came in, null = none. */
    @Synchronized
    fun waitingSince(): Long? = changedAt

    /**
     * The glide to the newest value in [glideMs]; its last frame is repeated up to [HOLD_FRAMES], longer
     * than the gap to the next drawing, because the Karoo starts again at the first frame. One single
     * frame = nothing moves any more.
     */
    @Synchronized
    fun next(glideMs: Long): List<Frame> {
        val from = shown
        val to = current
        val top = peak.takeIf { keepPeaks && it >= maxOf(from, to) + PEAK_MIN }
        shown = to
        peak = to
        changedAt = null
        if (from == to && top == null) return listOf(Frame(to, to))

        val count = (glideMs / FRAME_MS).toInt().coerceAtLeast(1)
        val frames = ArrayList<Frame>(HOLD_FRAMES)
        if (top == null) {
            glide(frames, from, to, count)
        } else {
            // Time by distance: up to the peak, then down.
            val up = (count * abs(top - from).toDouble() / (abs(top - from) + abs(top - to))).roundToInt().coerceAtLeast(1)
            glide(frames, from, top, up)
            glide(frames, top, to, (count - up).coerceAtLeast(1))
        }
        while (frames.size < HOLD_FRAMES) frames += Frame(to, to)
        return frames
    }

    private fun glide(frames: MutableList<Frame>, from: Int, to: Int, count: Int) {
        for (f in 1..count) frames += Frame((from + (to - from) * f.toDouble() / count).roundToInt(), to)
    }

    /** Without a sensor: starts again at 0; a value that comes later is recorded as new. */
    @Synchronized
    fun reset() {
        current = 0
        peak = 0
        shown = 0
        changedAt = null
    }

    companion object {
        const val FRAME_MS = 100L
        const val HOLD_FRAMES = 16

        /** A peak counts from this far above both ends. */
        private const val PEAK_MIN = 5
    }
}
