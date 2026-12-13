package io.homewind.karoo

import android.graphics.Color
import android.widget.LinearLayout
import io.homewind.karoo.core.FanMode
import io.homewind.karoo.core.SettingsRules
import io.homewind.karoo.light.logic.FanConst
import io.homewind.karoo.light.logic.FanModeRules
import io.homewind.karoo.light.logic.HybridBlock
import io.homewind.karoo.ui.ViewKit

/**
 * The settings both modes share, as plain views: Mode (Pure | Smart | Hybrid), Cooldown
 * (XS…XL), a "Heart rate" card and an "FTP" card. The cards open the overlays "Setup HR" and
 * "Setup FTP": "Use from Karoo" or "Manual" with −/value/+ in steps of 5.
 *
 * Used by the pages "Homewind Karoo" and "Homewind Companion" and by the compact screen the
 * settings field opens in a ride. [port] is where the values live.
 */
class SettingsControls(
    private val kit: ViewKit,
    private val box: LinearLayout,
    private val port: SettingsPort,
    /** An overlay opened or closed: the page hides its other parts while one is open. */
    private val onPanel: (overlay: Boolean) -> Unit = {},
) {
    private enum class Panel { MAIN, HR, FTP }

    private var panel = Panel.MAIN
    private var shown: Any? = null

    /** The rider's choice in an open overlay; null = as the values say. */
    private var hrManual: Boolean? = null
    private var ftpManual: Boolean? = null

    val overlayOpen: Boolean get() = panel != Panel.MAIN

    /** Back: closes an open overlay. False when there was none. */
    fun back(): Boolean {
        if (panel == Panel.MAIN) return false
        open(Panel.MAIN)
        return true
    }

    private fun open(p: Panel) {
        panel = p
        hrManual = null
        ftpManual = null
        onPanel(p != Panel.MAIN)
        refresh()
    }

    /** Redraws when something changed (also from plus, minus, mode in a ride). Call about once a second. */
    fun refresh() {
        val v = port.values()
        val readOnly = port.readOnly()
        val key = listOf(v, if (v == null) port.unknown() else "", port.message(), port.busy(), port.profile(), panel, hrManual, ftpManual, readOnly)
        if (key == shown) return
        shown = key
        box.removeAllViews()
        if (v == null) {
            if (panel != Panel.MAIN) {
                panel = Panel.MAIN
                onPanel(false)
            }
            box.addView(kit.warn(port.unknown()), kit.block(12))
            if (port.companion) box.addView(kit.hint("Settings show here as soon as the device answers."))
            return
        }
        if (readOnly) {
            if (panel != Panel.MAIN) {
                panel = Panel.MAIN
                onPanel(false)
            }
            shownOnly(v)
            return
        }
        when (panel) {
            Panel.MAIN -> main(v)
            Panel.HR -> hr(v)
            Panel.FTP -> ftp(v)
        }
    }

    private fun act(action: () -> Unit) {
        action()
        refresh()
    }

    /** The values without controls: the Companion page while Homewind Karoo is in use. */
    private fun shownOnly(v: SettingsPort.Values) {
        box.addView(kit.warn("Use this mode to change the device. Until then its settings are shown only."), kit.block(10))
        val mode = v.mode.label + (if (v.runsAs != v.mode) " (runs as ${v.runsAs.label})" else "")
        box.addView(kit.card("Mode", mode, detailColor = Color.WHITE, onClick = null), kit.block(8))
        box.addView(kit.card("Cooldown", v.cooldown?.let { FanModeRules.cooldownLabel(it) } ?: "Not reported by the device", detailColor = Color.WHITE, onClick = null), kit.block(8))
        box.addView(kit.card("Heart rate", "HR min ${v.range.min} · HR max ${v.range.max}", detailColor = Color.WHITE, onClick = null), kit.block(8))
        box.addView(kit.card("FTP", v.ftp?.let { "$it W" } ?: "Not set", detailColor = Color.WHITE, onClick = null), kit.block(8))
    }

    private fun message() {
        val m = port.message() ?: return
        box.addView(kit.text(m.first, 14f, bold = true, color = if (m.second) ViewKit.ORANGE else Color.WHITE), kit.block(8))
    }

    private fun main(v: SettingsPort.Values) {
        box.addView(kit.heading("Mode"))
        val modes = FanMode.entries.toList()
        val blocked = v.hybrid != HybridBlock.NONE
        box.addView(
            kit.segments(modes.map { it.label }, modes.indexOf(v.mode), disabled = if (blocked && v.mode != FanMode.HYBRID) setOf(modes.indexOf(FanMode.HYBRID)) else emptySet()) { i ->
                act { port.setMode(modes[i]) }
            },
            kit.block(4),
        )
        box.addView(
            kit.hint(
                when (v.mode) {
                    FanMode.PURE -> "Pure: the fan follows your heart rate directly."
                    FanMode.SMART -> "Smart: follows heart rate and falls slowly after hard efforts."
                    FanMode.HYBRID -> "Hybrid: like Smart, and power raises the fan before the heart rate follows."
                },
            ),
        )
        if (blocked) {
            val why = when (v.hybrid) {
                HybridBlock.NO_HR_SENSOR ->
                    if (port.companion) "No heart rate sensor. Pair one with the device."
                    else "No heart rate sensor saved on the Karoo. Add it in the Karoo sensor settings and switch it on in your ride profile."
                HybridBlock.NO_POWER_SOURCE ->
                    if (port.companion) "No power sensor. Pair a power sensor or trainer with the device."
                    else "No power meter saved on the Karoo. Add a power meter or trainer in the Karoo sensor settings and switch it on in your ride profile."
                HybridBlock.NO_FTP -> "Set FTP below or in your Karoo profile."
                HybridBlock.HR_SPAN_TOO_SMALL -> "HR range under 30 bpm. Set HR min and HR max at least 30 bpm apart."
                HybridBlock.NONE -> ""
            }
            box.addView(kit.warn("Hybrid not available: $why" + (if (v.mode == FanMode.HYBRID) " Runs as ${v.runsAs.label}." else "")))
        } else if (v.runsAs != v.mode) {
            box.addView(kit.warn("Runs as ${v.runsAs.label} right now: no power data."))
        } else if (!port.companion && v.mode == FanMode.HYBRID) {
            box.addView(kit.hint("In a ride Hybrid runs as Smart while the power meter does not deliver. Check that the sensor is on in your ride profile."))
        }

        box.addView(kit.heading("Cooldown"))
        box.addView(
            kit.segments(FanModeRules.COOLDOWN_LABELS, v.cooldown?.let { it - FanConst.COOLDOWN_MIN } ?: -1) { i ->
                act { port.setCooldown(i + FanConst.COOLDOWN_MIN) }
            },
            kit.block(4),
        )
        box.addView(
            kit.hint(
                "How slowly the fan falls after an effort (Smart, Hybrid): XS fast, XL slow." +
                    (if (port.companion) "" else " Also the cool-down after a ride.") +
                    (if (v.cooldown == null) " The device does not report its value; tap to set one." else ""),
            ),
        )

        box.addView(
            kit.card("Heart rate", "HR min ${v.range.min} · HR max ${v.range.max}", detailColor = Color.WHITE) { open(Panel.HR) },
            kit.block(14),
        )
        box.addView(
            kit.card("FTP", v.ftp?.let { "$it W" } ?: "Not set", detailColor = if (v.ftp == null) ViewKit.ORANGE else Color.WHITE) { open(Panel.FTP) },
            kit.block(8),
        )
        message()
    }

    private fun hr(v: SettingsPort.Values) {
        box.addView(kit.title("Setup HR"))
        val manual = hrManual ?: !v.hrFromKaroo
        box.addView(
            kit.segments(listOf("Use from Karoo", "Manual"), if (manual) 1 else 0) { i ->
                if (i == 1) {
                    hrManual = true
                    refresh()
                } else {
                    // The view follows the values: it shows "Use from Karoo" once the copy has happened.
                    if (port.profile() != null) hrManual = null
                    act { port.hrFromKaroo() }
                }
            },
            kit.block(8),
        )
        if (manual) {
            box.addView(
                kit.stepper("Min HR", "${v.range.min} bpm", { act { port.setRange(SettingsRules.hrMinStep(v.range, -1)) } }, { act { port.setRange(SettingsRules.hrMinStep(v.range, +1)) } }),
                kit.block(10),
            )
            box.addView(
                kit.stepper("Max HR", "${v.range.max} bpm", { act { port.setRange(SettingsRules.hrMaxStep(v.range, -1)) } }, { act { port.setRange(SettingsRules.hrMaxStep(v.range, +1)) } }),
                kit.block(8),
            )
            box.addView(kit.hint("The fan starts at Min HR and reaches full speed at Max HR. 50 to 200 bpm, at least 10 apart."))
        } else {
            box.addView(kit.text("HR min ${v.range.min} · HR max ${v.range.max}", 17f, bold = true), kit.block(10))
            box.addView(kit.hint("From the heart rate zones of your Karoo profile: start of zone 2 to end of zone 4. Copied once; later changes in the profile are not followed."))
            if (port.companion) box.addView(kit.warn("Copies into the device. A range set in its web UI or on its touch display is overwritten."))
            if (port.profile() == null) box.addView(kit.warn("Karoo profile not read yet."))
            box.addView(kit.button("Take from profile again", enabled = port.profile() != null) { act { port.hrFromKaroo() } }, kit.block(8))
        }
        if (!v.range.hybridSpanOk) box.addView(kit.warn("Under 30 bpm between min and max: Hybrid is not available."))
        message()
        box.addView(kit.button("Close") { open(Panel.MAIN) }, kit.block(16))
    }

    private fun ftp(v: SettingsPort.Values) {
        box.addView(kit.title("Setup FTP"))
        val manual = if (port.companion) ftpManual ?: !v.ftpFromKaroo else !v.ftpFromKaroo
        val profile = port.profile()
        val profileFtp = FanModeRules.ftpUsed(profile?.ftp)
        box.addView(
            kit.segments(listOf("Use from Karoo", "Manual"), if (manual) 1 else 0) { i ->
                if (i == 1) {
                    ftpManual = true
                    // On the Karoo "Manual" starts from the value in use.
                    if (!port.companion && v.ftpFromKaroo) port.setFtp(v.ftp ?: FanConst.FTP_DEFAULT_W)
                    refresh()
                } else {
                    if (!port.companion || profileFtp != null) ftpManual = null
                    act { port.ftpFromKaroo() }
                }
            },
            kit.block(8),
        )
        if (manual) {
            val now = v.ftp ?: FanConst.FTP_DEFAULT_W
            box.addView(
                kit.stepper("FTP", v.ftp?.let { "$it W" } ?: "–", { act { port.setFtp(SettingsRules.ftpStep(now, -1)) } }, { act { port.setFtp(SettingsRules.ftpStep(now, +1)) } }),
                kit.block(10),
            )
            box.addView(kit.hint("100 to 500 W. Hybrid uses it to judge your power."))
        } else {
            box.addView(kit.text(v.ftp?.let { "$it W" } ?: "Not set", 17f, bold = true, color = if (v.ftp == null) ViewKit.ORANGE else Color.WHITE), kit.block(10))
            when {
                profile == null -> box.addView(kit.warn("Karoo profile not read yet."))
                profileFtp == null -> box.addView(kit.warn("No FTP in your Karoo profile. Set it there, or choose Manual. Hybrid needs an FTP."))
                profile.ftp != profileFtp -> box.addView(kit.hint("Your Karoo profile says ${profile.ftp} W; $profileFtp W is used (100 to 500 W)."))
                else -> box.addView(kit.hint("From your Karoo profile."))
            }
            if (port.companion) {
                box.addView(kit.warn("Copied into the device once. An FTP set in its web UI or on its touch display is overwritten."))
                box.addView(kit.button("Take from profile again", enabled = profileFtp != null) { act { port.ftpFromKaroo() } }, kit.block(8))
            } else {
                box.addView(kit.hint("Follows your Karoo profile."))
            }
        }
        message()
        box.addView(kit.button("Close") { open(Panel.MAIN) }, kit.block(16))
    }
}

/** Switching the mode: never both. Leaving Homewind Karoo switches its fans off at once; the connection starts over. */
object Modes {
    fun use(context: android.content.Context, karoo: Boolean) {
        if (Prefs.lightMode(context).value == karoo) return
        Prefs.setLightMode(context, karoo)
        HomewindRuntime.reconnect()
    }
}
