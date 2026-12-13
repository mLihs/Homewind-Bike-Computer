package io.homewind.karoo.light.fan

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** Rules found in the review of the first version: stop under the slot mutex, addresses and removed fans at Save. */
class DriverRulesTest {
    private fun fan(key: String, ip: String, enabled: Boolean = true) = FanConfig("n", "zhimi.fan.za5", ip, key, enabled = enabled)

    @Test
    fun anAddressTheEngineFoundSurvivesSaveUnlessItWasEdited() {
        val a = "a".repeat(32)
        val b = "b".repeat(32)
        val baseline = listOf(fan(a, "192.168.1.50"), fan(b, "192.168.1.60"), null, null)
        val stored = listOf(fan(a, "192.168.1.77"), fan(b, "192.168.1.88"), null, null) // both found at new addresses meanwhile
        // Slot 0 untouched in the draft (only renamed), slot 1 address edited by the rider.
        val draft = listOf(baseline[0]!!.copy(name = "Renamed"), fan(b, "192.168.1.61"), null, null)
        val merged = FanDrivers.mergeFoundIps(draft, baseline, stored)
        assertEquals("192.168.1.77", merged[0]!!.ip)
        assertEquals("Renamed", merged[0]!!.name)
        assertEquals("192.168.1.61", merged[1]!!.ip)
        // Another fan in the slot, or nothing stored: the draft stands.
        assertEquals(draft, FanDrivers.mergeFoundIps(draft, baseline, listOf(fan(b, "10.0.0.1"), null, null, null)))
        assertEquals(draft, FanDrivers.mergeFoundIps(draft, baseline, emptyList()))
        val replaced = listOf(fan("c".repeat(32), "192.168.1.50"), null, null, null)
        assertEquals(replaced, FanDrivers.mergeFoundIps(replaced, baseline, stored))
    }

    @Test
    fun fansThatLeftTheListAreKnownForTheOwedOff() {
        val a = fan("a".repeat(32), "192.168.1.50")
        val b = fan("b".repeat(32), "192.168.1.60")
        val c = fan("c".repeat(32), "192.168.1.70", enabled = false)
        val old = listOf(a, b, c, null)
        // b removed, a kept with a new address.
        assertEquals(listOf(null, b, null, null), FanDrivers.removed(FanBrand.XIAOMI, old, FanBrand.XIAOMI, listOf(a.copy(ip = "192.168.1.51"), null, null, null)))
        // a switched off in the new list: it is no longer driven, so it is owed an OFF too.
        assertEquals(listOf(a, null, null, null), FanDrivers.removed(FanBrand.XIAOMI, old, FanBrand.XIAOMI, listOf(a.copy(enabled = false), b, null, null)))
        // Other brand: all fans that were driven.
        assertEquals(listOf(a, b, null, null), FanDrivers.removed(FanBrand.XIAOMI, old, FanBrand.DYSON, listOf(a, null, null, null)))
        assertEquals(listOf<FanConfig?>(null, null, null, null), FanDrivers.removed(FanBrand.XIAOMI, old, FanBrand.XIAOMI, old))
    }

    /** A link whose command takes a while, and that records the order of calls. */
    private class SlowLink(private val log: MutableList<String>, private val setMs: Long) : FanLink {
        override val ip = "192.168.1.50"
        override fun connect(): FanErr? = null
        override fun set(on: Boolean, pct: Int, knownOn: Boolean?): FanErr? {
            log += "set start"
            Thread.sleep(setMs)
            log += "set end"
            return null
        }
        override fun check() = FanTestResult(true, "ok")
        override fun locate(): String? = null
        override fun close() { log += "close" }
    }

    @Test
    fun stopClosesALinkOnlyAfterItsRunningCommand() {
        val log = CopyOnWriteArrayList<String>()
        val driver = SlotFanDriver(listOf(SlowLink(log, 400)), pollMs = 10_000)
        val apply = Thread { runBlocking { driver.apply(40, true) } }.apply { start() }
        while ("set start" !in log) Thread.sleep(5)
        driver.stop()
        apply.join(3000)
        val end = System.currentTimeMillis() + 3000
        while ("close" !in log && System.currentTimeMillis() < end) Thread.sleep(10)
        assertEquals(listOf("set start", "set end", "close"), log.toList())
        assertFalse(runBlocking { driver.apply(50, true) })
    }

    @Test
    fun stopDoesNotWaitForeverForAStuckLink() {
        val log = CopyOnWriteArrayList<String>()
        val driver = SlotFanDriver(listOf(SlowLink(log, 1500)), pollMs = 10_000, closeWaitMs = 200)
        val apply = Thread { runBlocking { driver.apply(40, true) } }.apply { isDaemon = true; start() }
        while ("set start" !in log) Thread.sleep(5)
        driver.stop()
        val end = System.currentTimeMillis() + 1000
        while ("close" !in log && System.currentTimeMillis() < end) Thread.sleep(10)
        assertTrue("close" in log) // closed after the wait although the command still runs
        assertFalse("set end" in log)
        apply.join(3000)
    }

    /** Review: an OFF still owed when the engine starts goes on for the fans the new list does not drive. */
    @Test
    fun owedOffIsKeptForFansTheNewEngineDoesNotDrive() {
        val a = FanConfig("A", "m", "192.168.1.10", "k".repeat(32), id = "1")
        val b = FanConfig("B", "m", "192.168.1.11", "l".repeat(32), id = "2")
        // B was removed between the stop and the next start: its OFF stays owed, A is the engine's.
        assertEquals(listOf(null, b), FanDrivers.removed(FanBrand.XIAOMI, listOf(a, b), FanBrand.XIAOMI, listOf(a, null)))
        // No usable fan in the new list (all removed, or the keys could not be read): all stay owed.
        assertEquals(listOf(a, b), FanDrivers.removed(FanBrand.XIAOMI, listOf(a, b), FanBrand.XIAOMI, emptyList()))
        assertEquals(listOf(a, b), FanDrivers.removed(FanBrand.XIAOMI, listOf(a, b), FanBrand.XIAOMI, listOf(a.copy(key = ""), b.copy(key = ""))))
        // Same list: nothing is left over, the engine reconciles its own fans.
        assertEquals(listOf(null, null), FanDrivers.removed(FanBrand.XIAOMI, listOf(a, b), FanBrand.XIAOMI, listOf(a, b)))
    }
}
