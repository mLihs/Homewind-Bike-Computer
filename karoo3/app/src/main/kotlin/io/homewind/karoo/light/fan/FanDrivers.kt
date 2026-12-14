package io.homewind.karoo.light.fan

import io.homewind.karoo.light.fan.dyson.DysonLink
import io.homewind.karoo.light.fan.dyson.DysonProtocol
import io.homewind.karoo.light.fan.miio.XiaomiLink

/** Builds the driver for the stored brand and fan list. */
object FanDrivers {
    /**
     * [fans]: one entry per slot (index = stored index), null = free. Fans switched off in the
     * setup and fans with an unusable key are not driven.
     */
    fun create(
        brand: FanBrand,
        fans: List<FanConfig?>,
        net: LightNet,
        onIpFound: (slot: Int, ip: String) -> Unit = { _, _ -> },
        /** Prefix of the MQTT client ids (Dyson), at most 21 characters; unique per Karoo. */
        clientPrefix: String = "hwk",
    ): FanDriver {
        val disabled = fans.indices.filter { fans[it]?.enabled == false }.toSet()
        lateinit var links: List<FanLink?>
        // Addresses of the other slots, so a search does not hand one fan's address to another slot.
        fun taken(self: Int): Set<String> = links.filterIndexed { i, l -> i != self && l != null }.mapNotNull { it?.ip }.toSet()
        links = List(FAN_SLOTS) { i ->
            val f = fans.getOrNull(i)?.takeIf { it.enabled && it.key.isNotEmpty() } ?: return@List null
            runCatching { link(brand, f, net, "${clientPrefix.take(21)}-$i") { taken(i) } }.getOrNull()
        }
        return SlotFanDriver(links, disabled, onIpFound)
    }

    private fun link(brand: FanBrand, f: FanConfig, net: LightNet, clientId: String, taken: () -> Set<String>): FanLink = when (brand) {
        FanBrand.XIAOMI -> XiaomiLink(net, f.ip, f.key, f.model, f.id.toLongOrNull() ?: 0L, takenIps = taken)
        FanBrand.DYSON -> {
            require(DysonProtocol.serialValid(f.id) && DysonProtocol.productTypeValid(f.type) && DysonProtocol.credentialValid(f.key)) { "unusable Dyson entry" }
            DysonLink(net, f.ip, f.id, f.type, f.key, clientId)
        }
    }

    /**
     * Save of the setup draft: an address the engine found meanwhile ([stored], written when a
     * fan answered at a new IP) is kept, unless the rider changed that fan's address in the draft.
     * [baseline]: the list the draft was started from.
     */
    fun mergeFoundIps(draft: List<FanConfig?>, baseline: List<FanConfig?>, stored: List<FanConfig?>): List<FanConfig?> =
        draft.mapIndexed { i, f ->
            val base = baseline.getOrNull(i)
            val now = stored.getOrNull(i)
            if (f != null && base != null && now != null && f.key == base.key && f.key == now.key && f.ip == base.ip && now.ip != base.ip && isIpv4(now.ip)) {
                f.copy(ip = now.ip)
            } else {
                f
            }
        }

    /** Fans of [old] that [new] no longer drives (other brand, removed, replaced or switched off). */
    fun removed(oldBrand: FanBrand, old: List<FanConfig?>, newBrand: FanBrand, new: List<FanConfig?>): List<FanConfig?> {
        val kept = if (oldBrand == newBrand) new.filterNotNull().filter { it.enabled }.map { it.key }.toSet() else emptySet()
        return old.map { f -> f?.takeIf { it.enabled && it.key.isNotEmpty() && it.key !in kept } }
    }

    fun present(fans: List<FanConfig?>): Boolean = fans.any { it != null && it.enabled && it.key.isNotEmpty() }
}
