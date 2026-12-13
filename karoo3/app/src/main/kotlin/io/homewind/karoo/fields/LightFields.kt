package io.homewind.karoo.fields

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.glance.GlanceModifier
import androidx.glance.LocalContext
import androidx.glance.action.actionStartActivity
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.layout.Alignment
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxWidth
import androidx.glance.text.Text
import io.hammerhead.karooext.models.ViewConfig
import io.homewind.karoo.HomewindActions
import io.homewind.karoo.HomewindRuntime
import io.homewind.karoo.Prefs
import io.homewind.karoo.R
import io.homewind.karoo.light.LightRuntime
import io.homewind.karoo.light.setup.LightSettingsActivity
import io.homewind.karoo.ui.CONTROL
import io.homewind.karoo.ui.Card
import io.homewind.karoo.ui.GREEN
import io.homewind.karoo.ui.Value
import io.homewind.karoo.ui.bold
import io.homewind.karoo.ui.small
import io.homewind.karoo.ui.tap

/** Two short lines for a field that has nothing to do in the current mode. */
@Composable
private fun Hint(title: String, text: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(title, style = small(), maxLines = 1)
        Text(text, style = bold(13), maxLines = 2)
    }
}

/**
 * "Homewind fan · on off": the one switch of fan control in Homewind Karoo. One tap toggles.
 * OFF = the fans go off at once and stay off; ON = normal control during a ride. Every new ride
 * starts with ON. With a Homewind device it shows "Needs Homewind firmware" and does nothing.
 */
class FansSwitchField(extension: String) : HomewindGraphicField(extension, "homewind-fans-switch") {
    override val alwaysContent = true

    override fun renderKey(state: HomewindRuntime.FieldState): Any = listOf(state.link, state.light, state.fansOn)

    @Composable
    override fun Content(config: ViewConfig, state: HomewindRuntime.FieldState) {
        if (!Prefs.lightMode(LocalContext.current).value) {
            Hint("Fans on/off", HomewindActions.NEEDS_FIRMWARE)
            return
        }
        val on = state.fansOn
        Card(
            R.drawable.ic_fan, if (on) GREEN else Color.White, "Fans",
            background = CONTROL,
            modifier = GlanceModifier.tap(actionRunCallback<FansSwitchAction>()),
            config = config,
        ) {
            Row(modifier = GlanceModifier.fillMaxWidth()) {
                Spacer(GlanceModifier.defaultWeight())
                Value(if (on) "ON" else "OFF", if (on) GREEN else Color.White, config, max = 32)
            }
        }
    }
}

/**
 * "Homewind settings": one tap opens the compact settings screen (mode, cooldown, heart rate
 * range, FTP) of the mode in use from a ride page: Homewind Karoo, or the Homewind Companion
 * (the Karoo sets the device through its API). The type id is still `homewind-light-settings`,
 * so ride pages keep the field.
 */
class LightSettingsField(extension: String) : HomewindGraphicField(extension, "homewind-light-settings") {
    override val alwaysContent = true

    override fun renderKey(state: HomewindRuntime.FieldState): Any =
        listOf(state.link, state.light, state.hw.mode, state.hw.effective, state.hw.hrMin, state.hw.hrMax)

    @Composable
    override fun Content(config: ViewConfig, state: HomewindRuntime.FieldState) {
        val context = LocalContext.current
        val value = if (Prefs.lightMode(context).value) {
            val s = LightRuntime.settings(context)
            "${s.mode.label} ${s.range.min}–${s.range.max}"
        } else {
            // Companion: what the device reports; before it answers the field still opens the screen.
            val hw = state.hw
            if (hw.mode != null && hw.hrMin != null && hw.hrMax != null) "${hw.mode.label} ${hw.hrMin}–${hw.hrMax}" else "Open"
        }
        Card(
            R.drawable.ic_homewind, GREEN, "Settings",
            background = CONTROL,
            modifier = GlanceModifier.tap(actionStartActivity<LightSettingsActivity>()),
            config = config,
        ) {
            Row(modifier = GlanceModifier.fillMaxWidth()) {
                Spacer(GlanceModifier.defaultWeight())
                Value(value, Color.White, config, max = 22)
            }
        }
    }
}
