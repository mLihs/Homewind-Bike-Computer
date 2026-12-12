package io.homewind.karoo.light.setup

import io.homewind.karoo.light.fan.FAN_SLOTS
import io.homewind.karoo.light.fan.FanBrand
import io.homewind.karoo.light.fan.FanConfig
import io.homewind.karoo.light.fan.FanDrivers
import io.homewind.karoo.light.fan.dyson.DysonProtocol
import io.homewind.karoo.light.fan.isIpv4
import io.homewind.karoo.light.fan.miio.XiaomiCatalog

/**
 * The fan list of the Fans screen (decision 2026-12-12 afternoon: no draft, no Save). Every
 * add, edit, remove and on/off is saved at once: one [save] per action, with brand and list.
 * Only a brand switch that would delete fans needs a confirmation first ([switchNeedsConfirm]).
 *
 * [save] gets the list to store; [stored] reads the stored list, so an address the engine found
 * meanwhile is kept unless the action changed that fan's address.
 */
class FanSetupModel(
    brand: FanBrand,
    fans: List<FanConfig?>,
    private val stored: () -> List<FanConfig?> = { emptyList() },
    private val save: (FanBrand, List<FanConfig?>) -> Unit,
) {
    var brand: FanBrand = brand
        private set
    private val slots = arrayOfNulls<FanConfig>(FAN_SLOTS).also { a -> fans.take(FAN_SLOTS).forEachIndexed { i, f -> a[i] = f } }

    /** The list as it was last saved (or loaded). */
    private var baseline: List<FanConfig?> = slots.toList()

    val fans: List<FanConfig?> get() = slots.toList()

    operator fun get(slot: Int): FanConfig? = slots.getOrNull(slot)

    private fun commit() {
        val merged = FanDrivers.mergeFoundIps(slots.toList(), baseline, stored())
        merged.forEachIndexed { i, f -> slots[i] = f }
        baseline = slots.toList()
        save(brand, baseline)
    }

    /** Why [f] cannot be stored for [brand], or null. A missing address is fine: the fan is searched on the network. */
    fun problem(f: FanConfig, brand: FanBrand = this.brand): String? = when {
        f.ip.isNotEmpty() && !isIpv4(f.ip) -> "The address must look like 192.168.1.50."
        brand == FanBrand.XIAOMI && !XiaomiCatalog.tokenValid(f.key) -> "The token must be 32 characters, 0-9 and a-f."
        brand == FanBrand.DYSON && !DysonProtocol.serialValid(f.id) -> "The serial number is not valid."
        brand == FanBrand.DYSON && !DysonProtocol.productTypeValid(f.type) -> "The product type is not valid (e.g. 438E)."
        brand == FanBrand.DYSON && !DysonProtocol.credentialValid(f.key) -> "The credential is not valid."
        else -> null
    }

    /** Adds or replaces the fan of [slot]. Returns the problem that kept it from being stored, or null (saved). */
    fun put(slot: Int, f: FanConfig): String? {
        if (slot !in 0 until FAN_SLOTS) return "No such slot."
        problem(f)?.let { return it }
        if (slots.withIndex().any { (i, o) -> i != slot && o != null && o.key == f.key }) return "This fan is already in another slot."
        if (slots[slot] == f) return null
        slots[slot] = f
        commit()
        return null
    }

    /** Name and address of the fan in [slot]. Returns the problem, or null (saved, or nothing changed). */
    fun edit(slot: Int, name: String, ip: String): String? {
        val f = slots.getOrNull(slot) ?: return "No fan in this slot."
        return put(slot, f.copy(name = name.trim().take(63), ip = ip.trim()))
    }

    /** "Use this fan". */
    fun setEnabled(slot: Int, enabled: Boolean) {
        val f = slots.getOrNull(slot) ?: return
        if (f.enabled == enabled) return
        slots[slot] = f.copy(enabled = enabled)
        commit()
    }

    fun remove(slot: Int) {
        if (slots.getOrNull(slot) == null) return
        slots[slot] = null
        commit()
    }

    /** A test found the fan at [ip] or learned its [model]: stored when it differs. True when something was saved. */
    fun found(slot: Int, tested: FanConfig, ip: String?, model: String?): Boolean {
        val f = slots.getOrNull(slot) ?: return false
        if (f != tested) return false // the slot holds another fan by now
        var updated: FanConfig = f
        if (!ip.isNullOrEmpty() && isIpv4(ip) && ip != f.ip) updated = updated.copy(ip = ip)
        if (f.model.isEmpty() && !model.isNullOrEmpty()) updated = updated.copy(model = model)
        if (updated == f) return false
        slots[slot] = updated
        commit()
        return true
    }

    /** A switch to [to] deletes the fans of the current brand: ask first. */
    fun switchNeedsConfirm(to: FanBrand): Boolean = to != brand && slots.any { it != null }

    /** Switches the brand; the other brand's fans are removed. Call after the confirmation when [switchNeedsConfirm]. */
    fun switchBrand(to: FanBrand) {
        if (to == brand) return
        brand = to
        slots.fill(null)
        commit()
    }
}
