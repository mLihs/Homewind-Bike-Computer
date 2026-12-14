package io.homewind.karoo.light.setup

import io.homewind.karoo.light.fan.FanBrand
import io.homewind.karoo.light.fan.FanConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fans screen without a draft: every action is one save; only a brand switch with fans asks first. */
class FanSetupModelTest {
    private val saves = ArrayList<Pair<FanBrand, List<FanConfig?>>>()
        private val a = FanConfig("A", "zhimi.fan.za5", "192.168.1.50", "a".repeat(32), id = "111")
    private val b = FanConfig("B", "dmaker.fan.p5", "192.168.1.60", "b".repeat(32), id = "222")

    private val baselines = ArrayList<List<FanConfig?>>()

    private fun model(vararg fans: FanConfig?) =
        FanSetupModel(FanBrand.XIAOMI, fans.toList()) { brand, list, baseline -> saves += brand to list; baselines += baseline }

    @Test
    fun everyActionIsSavedAtOnce() {
        val m = model()
        assertNull(m.put(0, a))
        assertEquals(1, saves.size)
        assertEquals(listOf(a, null, null, null), saves.last().second)
        assertNull(m.put(2, b))
        assertEquals(2, saves.size)
        assertNull(m.edit(0, " Living room ", "192.168.1.51"))
        assertEquals(3, saves.size)
        assertEquals("Living room", saves.last().second[0]!!.name)
        assertEquals("192.168.1.51", saves.last().second[0]!!.ip)
        m.setEnabled(2, false)
        assertEquals(4, saves.size)
        assertFalse(saves.last().second[2]!!.enabled)
        m.remove(0)
        assertEquals(5, saves.size)
        assertEquals(listOf(null, null, b.copy(enabled = false), null), saves.last().second) // slot index stays, no compaction
        assertTrue(saves.all { it.first == FanBrand.XIAOMI })
    }

    @Test
    fun nothingChangedOrNotValidMeansNoSave() {
        val m = model(a)
        assertNull(m.put(0, a))
        assertNull(m.edit(0, "A", "192.168.1.50"))
        m.setEnabled(0, true)
        m.remove(3)
        assertNotNull(m.edit(0, "A", "fan.local"))
        assertNotNull(m.put(1, b.copy(key = "short")))
        assertNotNull(m.put(1, a.copy(name = "Twice"))) // the same fan in two slots
        assertNotNull(m.put(7, b))
        assertNotNull(m.edit(2, "x", ""))
        assertTrue(saves.isEmpty())
        assertEquals(listOf(a, null, null, null), m.fans)
        // A fan without an address is stored: it is searched on the network.
        assertNull(m.put(1, b.copy(ip = "")))
        assertEquals(1, saves.size)
    }

    @Test
    fun aTestResultIsSavedWhenItFoundSomething() {
        val noIp = a.copy(ip = "", model = "")
        val m = model(noIp)
        assertFalse(m.found(0, noIp, null, null))
        assertTrue(m.found(0, noIp, "192.168.1.77", "zhimi.fan.za5"))
        assertEquals(1, saves.size)
        assertEquals(a.copy(ip = "192.168.1.77"), m[0])
        assertFalse(m.found(0, noIp, "192.168.1.78", null)) // the slot changed since that test started
        assertFalse(m.found(0, m[0]!!, "192.168.1.77", "other.model")) // nothing new; a known model stays
        assertEquals(1, saves.size)
    }

    @Test
    fun anAddressTheEngineFoundMeanwhileIsKept() {
        val m = model(a, b)
        m.setEnabled(1, false)
        assertEquals(listOf(a, b, null, null), baselines.last()) // the saver gets the list the change was made from
        // The saver (off the main thread) merges the address the engine found and reports what it stored.
        val stored = listOf(a.copy(ip = "192.168.1.99"), b, null, null)
        val merged = io.homewind.karoo.light.fan.FanDrivers.mergeFoundIps(saves.last().second, baselines.last(), stored)
        assertEquals("192.168.1.99", merged[0]!!.ip)
        m.adopt(saves.last().second, merged)
        assertEquals("192.168.1.99", m[0]!!.ip)
        assertFalse(m[1]!!.enabled)
        // The next action starts from the adopted list.
        m.remove(1)
        assertEquals(merged, baselines.last())
        // A list changed here meanwhile is not touched by an older save's result.
        val sent = saves.last().second
        m.edit(0, "Renamed", "192.168.1.7")
        m.adopt(sent, sent.map { it?.copy(ip = "192.168.1.50") })
        assertEquals("Renamed", m[0]!!.name)
        assertEquals("192.168.1.7", m[0]!!.ip)
    }

    @Test
    fun onlyABrandSwitchWithFansNeedsAConfirmation() {
        val empty = model()
        assertFalse(empty.switchNeedsConfirm(FanBrand.DYSON))
        empty.switchBrand(FanBrand.DYSON)
        assertEquals(FanBrand.DYSON, empty.brand)
        assertEquals(1, saves.size)
        saves.clear()

        val m = model(a, b)
        assertFalse(m.switchNeedsConfirm(FanBrand.XIAOMI))
        m.switchBrand(FanBrand.XIAOMI)
        assertTrue(saves.isEmpty())
        assertTrue(m.switchNeedsConfirm(FanBrand.DYSON)) // it deletes the Xiaomi fans
        assertEquals(listOf(a, b, null, null), m.fans) // nothing happens until confirmed
        m.switchBrand(FanBrand.DYSON)
        assertEquals(1, saves.size)
        assertEquals(FanBrand.DYSON to listOf<FanConfig?>(null, null, null, null), saves.last())
        // Dyson entries are checked with the Dyson rules.
        assertNotNull(m.put(0, a))
        val tp09 = FanConfig("TP09", "TP09", "", "c".repeat(88), id = "K3G-EU-PNA4034A", type = "438E")
        assertNull(m.put(0, tp09))
        assertEquals(FanBrand.DYSON, saves.last().first)
    }
}
