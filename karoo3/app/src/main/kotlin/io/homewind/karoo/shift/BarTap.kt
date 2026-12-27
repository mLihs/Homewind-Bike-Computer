package io.homewind.karoo.shift

/**
 * Taps on the steering bar field. Data fields report finished taps only, no long press: a tap sets
 * straight at once (no waiting for a second one), a second tap within [doubleMs] turns steering off,
 * and while it is off a tap turns it on. The window is short: the field reacts up to a second late, and
 * a rider who taps "straight" again must not turn steering off. Not thread-safe.
 */
class BarTap(private val doubleMs: Long = 400) {
    enum class Action { STRAIGHT, ON, OFF, IGNORED }

    private var straightAt: Long? = null
    private var offAt: Long? = null

    fun tap(now: Long, on: Boolean): Action {
        val straight = straightAt
        val off = offAt
        straightAt = null
        offAt = null
        return when {
            // A third quick tap must not turn it on again.
            !on && off != null && now - off <= doubleMs -> Action.IGNORED.also { offAt = off }
            !on -> Action.ON
            straight != null && now - straight <= doubleMs -> Action.OFF.also { offAt = now }
            else -> Action.STRAIGHT.also { straightAt = now }
        }
    }
}
