package io.homewind.karoo.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.widget.ScrollView
import io.homewind.karoo.shift.ShiftRuntime

/**
 * Explanations live in info overlays, not on the pages: a page shows values, status and what
 * needs an action now; the "why" and "how" open from the section heading (ⓘ at its right).
 * One overlay for all of them: title, short paragraphs, a big Close button.
 */
class Info(val title: String, val paragraphs: List<String>) {
    fun show(context: Context) {
        context.startActivity(
            Intent(context, InfoActivity::class.java)
                .putExtra(InfoActivity.EXTRA_TITLE, title)
                .putStringArrayListExtra(InfoActivity.EXTRA_TEXT, ArrayList(paragraphs)),
        )
    }

    /** The texts. Wording moved here from the pages (2026-12-13); nothing was dropped. */
    companion object {
        private const val TWO_CONTROLLERS = "Use only one of the two modes for the same fans: two controllers fight over the fan speed. If a Homewind Companion drives the same fans as this Karoo, remove them in one place."
        private const val WIFI = "The Karoo turns Wi-Fi off when a ride starts. Tap a Homewind field that says Wi-Fi off to turn it back on."

        val START = Info(
            "Homewind",
            listOf(
                "Homewind Companion: a Homewind device on your Wi-Fi controls the fans. The Karoo shows and changes its settings.",
                "Homewind Karoo: this Karoo controls your Xiaomi or Dyson fans itself, from the sensors paired on the Karoo. No device needed.",
                "The framed tile is the mode in use; tap it for its settings. Tap the other tile to switch: it asks first, and \"Open settings\" there opens its page without switching.",
                TWO_CONTROLLERS,
                "More about Homewind, setup and help: homewind.io",
            ),
        )

        val RIDE_CONTROL = Info(
            "Virtual Ride Control",
            listOf(
                "One switch for Virtual Shifting; Steering has its own below it. Homewind Karoo: this Karoo is the controller for the ride app. Homewind Companion: the Homewind device is.",
                "Virtual Shifting: for MyWhoosh and other OpenBikeControl apps. Enable OpenBikeControl in the app; in MyWhoosh, accept the controller \"Homewind Karoo\" (this Karoo, in Homewind Karoo mode). Works with AXS bonus buttons and Blips, not with the plain shift paddles.",
                "Zwift: choose Zwift under Ride app (Homewind Karoo mode). The Karoo shows up as \"Homewind Karoo\" with 4 characters after it. After every Zwift start: pick it as trainer, then under Controls, then your normal trainer again (as trainer the Karoo sends 0 W). Restart Zwift if it does not appear.",
                "Virtual Shifting runs during a recorded ride, and in these settings for pairing. To shift and steer without recording on the Karoo (the ride app records), turn on \"Control without recording\". With it on, a connected app keeps it running until you close the app or turn Virtual Ride Control off. Without it: start the ride on the Karoo first, then connect in the app.",
                "In a ride: open the ride app, turn Wi-Fi on, then connect in the app.",
                "Homewind Companion: the Karoo shifts and steers through Homewind (needs Virtual Ride Control on Homewind); connect MyWhoosh or Zwift to Homewind, not to the Karoo. The app is chosen on Homewind. The Karoo is the controller itself only in Homewind Karoo mode.",
                "Steering with the Karoo: turn the bar to steer left or right in MyWhoosh or Zwift. It starts at about 4°; in MyWhoosh the further you turn, the faster it steers, full from about 12° (Zwift steers at one speed). Straight is where the bar is when the app connects; it follows slowly while you ride straight. Needs Virtual Ride Control and a connected app.",
                "Steering field: a tap on ◀ or ▶ gives 3 short steer presses; a new tap restarts in its direction.",
                "Turn field: the arrows choose the direction at the next junction in Zwift; MyWhoosh takes no junctions, there they steer.",
                "Brake sensor (beta, Homewind Karoo): brake in the ride app with the Homewind brake sensor over Bluetooth. Zwift only knows brake on and off, so a light pull brakes in short pulses; while you brake, steering pauses. Too hard? Lower \"Braking Sensitivity\" in Zwift's settings. Other apps get the strength if they support an OpenBikeControl brake; MyWhoosh does not yet. If the sensor is lost, the brake is released. Android asks for \"Nearby devices\" to find it. You can also add the sensor in the Karoo's own Sensors list; turn the switch on here once first. \"Calibrate\" sets your 100 %: tap it, then pull the brake as hard as 100 % should be, within 8 s (sensor software 1.1.0 or later; no button right after its update: turn Bluetooth off and on once). To change to another sensor: \"Forget sensor\" here, and remove the old one from the Sensors list.",
            ),
        )

        val DIAGNOSIS = Info(
            "Diagnosis & Demo",
            listOf(
                "Demo mode: all Homewind fields show a 10-minute ride with intervals and a sprint, for demos and photos. No fans, device or Wi-Fi needed. Plus, minus and mode work on it. While demo mode is on, no fans are controlled.",
                "Live test (Homewind Companion): shows interface, mode, fan speed, HR range and fans for 12 s, or why the connection fails.",
                "Shift log to file: writes the Virtual Ride Control log to a file, for diagnosis.",
            ),
        )

        fun mode(companion: Boolean) = Info(
            "Mode",
            listOf(
                "Pure: the fan follows your heart rate directly.",
                "Smart: follows heart rate and falls slowly after hard efforts.",
                "Hybrid: like Smart, and power raises the fan before the heart rate follows.",
                if (companion) "Hybrid needs a heart rate sensor and a power sensor or trainer paired with the device, an FTP, and HR min and HR max at least 30 bpm apart."
                else "Hybrid needs a heart rate sensor and a power meter or trainer saved on the Karoo (Karoo sensor settings, and switched on in your ride profile), an FTP (below or in your Karoo profile), and HR min and HR max at least 30 bpm apart.",
                if (companion) "Without power data Hybrid runs as Smart."
                else "In a ride Hybrid runs as Smart while the power meter does not deliver. Check that the sensor is on in your ride profile.",
            ),
        )

        /** [unknown]: the device has not reported its cool-down (Companion with the state API, nothing set from here yet). */
        fun cooldown(companion: Boolean, unknown: Boolean = false) = Info(
            "Cooldown",
            listOfNotNull(
                "How slowly the fan falls after an effort (Smart, Hybrid): XS fast, XL slow.",
                if (companion) null else "Also the cool-down after a ride: the fans fall to their minimum at this rate, then switch off.",
                if (unknown) "The device does not report its value to the Karoo; tap one to set it." else null,
            ),
        )

        fun hr(companion: Boolean) = Info(
            "Heart rate",
            listOfNotNull(
                "The fan starts at Min HR and reaches full speed at Max HR. 50 to 200 bpm, at least 10 apart; Hybrid needs 30.",
                "From Karoo: from the heart rate zones of your Karoo profile, start of zone 2 to end of zone 4. Copied once; later changes in the profile are not followed. \"Take from profile again\" copies again.",
                if (companion) "From Karoo copies into the device. A range set in its web UI or on its touch display is overwritten." else null,
            ),
        )

        fun ftp(companion: Boolean) = Info(
            "FTP",
            listOf(
                "100 to 500 W. Hybrid uses it to judge your power; without an FTP Hybrid is not available.",
                if (companion) "From Karoo copies the FTP of your Karoo profile into the device once. An FTP set in its web UI or on its touch display is overwritten."
                else "From Karoo follows the FTP of your Karoo profile. Manual is used instead of it.",
            ),
        )

        val SENSORS = Info(
            "Sensors",
            listOf(
                "These are the Karoo's own sensors. Homewind only reads them.",
                "Sensors are added in the Karoo's sensor settings and must be switched on in the ride profile you use with Homewind.",
                "Hybrid needs a heart rate sensor and a power meter (or trainer); a trainer counts as a power source. They connect when you ride.",
                "Without heart rate the fans go off. If a field says No HR in a ride, check that the sensor is on in your ride profile.",
            ),
        )

        val KAROO = Info(
            "Homewind Karoo",
            listOf(
                "Fans start when a ride is recorded (also while it is paused). After the ride they cool down and switch off. Outside a ride the fans are off.",
                "Fans ON / OFF: OFF switches the fans off at once and they stay off until you switch them on. Every ride starts with ON.",
                "$WIFI Without Wi-Fi the fans get no commands.",
                "A fan that does not answer: is it plugged in and on the same Wi-Fi? Tap it to test or find it again.",
                "If the Karoo ends the app during a ride, the fans keep their last speed until Homewind starts again.",
                "The fields for sensors and trainer need a Homewind Companion.",
                TWO_CONTROLLERS,
            ),
        )

        val COMPANION = Info(
            "Homewind Companion",
            listOf(
                "Changes made here go to the device at once. Its web UI and touch display show them too.",
                "Karoo and device must be on the same Wi-Fi. $WIFI",
                "While Homewind Karoo is in use, the device's settings are shown only: switch the mode on the start screen first.",
                TWO_CONTROLLERS,
            ),
        )

        val DEVICE = Info(
            "Homewind Device",
            listOf(
                "Web interface: shows a QR code; scan it to open the device's web UI on your phone (sensors, fans, updates).",
                "Change device: search for a device or type its address.",
            ),
        )

        val CONNECT = Info(
            "Connect Homewind",
            listOf(
                "Karoo and Homewind must be on the same Wi-Fi network.",
                "Search finds the device on the network; tap it to connect. If nothing is found (some routers block the search), type its IP address. The device's web UI or your router shows the address.",
                "An address that does not answer is not saved.",
            ),
        )

        val FAN_SETUP = Info(
            "Fan Setup",
            listOf(
                "Up to four fans of one brand. Tap a slot to add a fan from your Xiaomi or Dyson account or by hand. Every change is saved at once.",
                "The Xiaomi and Dyson logins use unofficial cloud interfaces. You log in yourself on this Karoo; there is no Homewind server in between. Passwords and login codes are not stored; the fan keys are stored encrypted on this Karoo.",
                "Dyson Hot+Cool models: turn the heating off in the Dyson app first. Homewind only sets the airflow.",
                "Xiaomi: standing and tower fans of Xiaomi, Mi and Smartmi (zhimi.fan, dmaker.fan, xiaomi.fan). The Smart Standing Fan 2 Lite is not supported.",
                "Test checks the connection and searches the fan on the network if its address changed. The fan is not switched.",
                "Adding by hand: without a model the Karoo asks the fan for it at the test.",
                TWO_CONTROLLERS,
            ),
        )
    }
}

/** The one info overlay: title, short paragraphs, Close. */
class InfoActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val kit = ViewKit(this)
        val root = kit.root()
        root.addView(kit.title(intent?.getStringExtra(EXTRA_TITLE).orEmpty()))
        for (p in intent?.getStringArrayListExtra(EXTRA_TEXT).orEmpty()) {
            root.addView(kit.text(p, 15f), kit.block(8))
        }
        root.addView(kit.button("Close") { finish() }, kit.block(20))
        setContentView(ScrollView(this).apply { setBackgroundColor(Color.BLACK); addView(root) })
    }

    // Ride control stays up while its pairing steps are read, as on the settings screens.
    override fun onStart() {
        super.onStart()
        ShiftRuntime.attach(this)
        ShiftRuntime.acquire(SHIFT_KEY)
    }

    override fun onStop() {
        ShiftRuntime.release(SHIFT_KEY)
        super.onStop()
    }

    companion object {
        private const val SHIFT_KEY = "settings-info"
        const val EXTRA_TITLE = "title"
        const val EXTRA_TEXT = "text"
    }
}
