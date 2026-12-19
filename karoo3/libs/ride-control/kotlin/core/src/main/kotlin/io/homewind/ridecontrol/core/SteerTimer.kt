// Written from the protocol description in this repository and own captures; contains no third-party implementation code.
package io.homewind.ridecontrol.core

import kotlinx.coroutines.delay

/**
 * The clock of timed steering (OBC pulse width, Zwift's paddle update limit). Tests pass a fake
 * one that they advance by hand.
 */
interface SteerTimer {
    /** Milliseconds, monotonic. */
    fun nowMs(): Long

    /** Suspends until [nowMs] has reached [atMs] (returns at once when it has). */
    suspend fun sleepUntil(atMs: Long)

    companion object {
        val REAL: SteerTimer = object : SteerTimer {
            override fun nowMs(): Long = System.nanoTime() / 1_000_000
            override suspend fun sleepUntil(atMs: Long) {
                val d = atMs - nowMs()
                if (d > 0) delay(d)
            }
        }
    }
}
