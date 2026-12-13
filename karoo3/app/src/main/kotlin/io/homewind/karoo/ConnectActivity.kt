package io.homewind.karoo

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.homewind.karoo.core.HostAddress
import io.homewind.karoo.net.HomewindHttp
import io.homewind.karoo.net.WifiWatcher
import io.homewind.karoo.shift.ShiftRuntime
import io.homewind.karoo.ui.ViewKit
import kotlin.concurrent.thread

/**
 * "Connect Homewind": search the Homewind Companion with mDNS or type its IP address. A found
 * device is tested and saved with one tap; an address that does not answer is not saved.
 * Close returns to the Companion page.
 */
class ConnectActivity : Activity() {
    private val kit by lazy { ViewKit(this) }
    private lateinit var scroll: ScrollView
    private lateinit var hostField: EditText
    private lateinit var status: TextView
    private lateinit var message: TextView
    private lateinit var found: LinearLayout
    private var discovery: Discovery? = null
    private val results = LinkedHashMap<String, String>() // host → name, in the order found
    private var testing = false
    private var searchTimeout: Runnable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        HomewindRuntime.attach(this) // Wi-Fi state
        val root = kit.root()
        root.addView(kit.title("Connect Homewind"))
        status = kit.text("", 15f, bold = true)
        root.addView(status)
        showSaved()
        root.addView(kit.hint("Karoo and Homewind must be on the same Wi-Fi network."))

        root.addView(kit.button("Search", primary = true) { search() }, kit.block(10))
        found = kit.column()
        root.addView(found)

        root.addView(kit.heading("Or type the IP address"))
        hostField = EditText(this).apply {
            hint = "192.168.1.20"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine()
            textSize = 18f
            setTextColor(Color.WHITE)
            setHintTextColor(ViewKit.MUTED)
            background = kit.rounded(ViewKit.CONTROL)
            setPadding(kit.dp(12), kit.dp(10), kit.dp(12), kit.dp(10))
            setText(Prefs.host(this@ConnectActivity).orEmpty())
        }
        root.addView(hostField, kit.block(6))
        root.addView(kit.hint("The device's web UI or your router shows the address."))
        root.addView(kit.button("Test and save") { testAndSave(hostField.text.toString(), null) }, kit.block(8))
        message = kit.text("", 14f, bold = true, color = ViewKit.ORANGE)
        root.addView(message)
        root.addView(kit.button("Close") { finish() }, kit.block(16))

        scroll = ScrollView(this).apply { setBackgroundColor(Color.BLACK); addView(root) }
        setContentView(scroll)
    }

    private fun showSaved() {
        val host = Prefs.host(this)
        status.text = if (host == null) "No device saved yet" else "Saved: " + listOfNotNull(Prefs.name(this), host).joinToString(" · ")
        status.setTextColor(if (host == null) ViewKit.ORANGE else Color.WHITE)
    }

    private fun search() {
        results.clear()
        found.removeAllViews()
        if (!WifiWatcher.up.value) {
            found.addView(kit.warn("Wi-Fi off. Turn Wi-Fi on, then search again."))
            return
        }
        found.addView(kit.hint("Searching…"))
        discovery?.stop()
        discovery = Discovery(this) { name, host ->
            results[host] = name
            showResults()
        }.also { it.start() }
        // Nothing found: the router may block multicast; the IP field stays the fallback.
        searchTimeout?.let { found.removeCallbacks(it) } // a second search restarts the 8 s
        val timeout = Runnable {
            discovery?.stop()
            if (results.isEmpty()) {
                found.removeAllViews()
                found.addView(kit.warn("Nothing found. Is the device on and on this Wi-Fi? Else type its address below."))
            }
        }
        searchTimeout = timeout
        found.postDelayed(timeout, 8_000)
    }

    /** One entry per found Homewind: name, address, and whether it is the saved one. A tap tests and saves it. */
    private fun showResults() {
        found.removeAllViews()
        val saved = Prefs.host(this)
        results.forEach { (host, name) ->
            val isSaved = host == saved
            found.addView(
                kit.card(name, if (isSaved) "$host · ✓ saved" else "$host · tap to connect", detailColor = if (isSaved) ViewKit.GREEN else ViewKit.PINK) { testAndSave(host, name) },
                kit.block(8),
            )
        }
    }

    /** Tests [input]; saves it when Homewind answers. The saved address stays when a new one fails. */
    private fun testAndSave(input: String, name: String?) {
        if (testing) {
            message.text = "Still checking, one moment…"
            return
        }
        val host = Prefs.normalize(input)
        message.setTextColor(ViewKit.ORANGE)
        message.text = when {
            host.isEmpty() -> "Enter an address."
            !HostAddress.isValid(host) -> "Not a valid address. Enter the IP, e.g. 192.168.1.20."
            !WifiWatcher.up.value -> "Wi-Fi off. Turn Wi-Fi on first."
            else -> ""
        }
        if (message.text.isNotEmpty()) return
        val saved = Prefs.host(this)
        testing = true
        message.setTextColor(Color.WHITE)
        message.text = "Checking $host…"
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(hostField.windowToken, 0)
        thread {
            val (info, error) = HomewindHttp.testConnection(host)
            runOnUiThread {
                testing = false
                if (isDestroyed) return@runOnUiThread
                if (info != null) {
                    // Name for the saved entry: what the device reports, else the name the search found.
                    val newName = info.hostname ?: name ?: results[host] ?: Prefs.name(this).takeIf { saved == host }
                    // Only a changed address restarts the connection; a re-check must not reset running fields.
                    if (host != saved || newName != Prefs.name(this)) Prefs.save(this, host, newName)
                    // Not while Homewind Karoo is in use: its engine must not restart (mid-ride) for a device address.
                    if (host != saved && !Prefs.lightMode(this).value) HomewindRuntime.reconnect()
                    // Connected: on to the Companion page (from the start tile), or back to it.
                    if (intent?.getBooleanExtra(EXTRA_OPEN_PAGE, false) == true) startActivity(Intent(this, CompanionActivity::class.java))
                    finish()
                } else {
                    message.setTextColor(ViewKit.ORANGE)
                    message.text = "No answer from $host. Not saved.\n${error.orEmpty()}" + (saved?.takeIf { it != host }?.let { "\nStill saved: $it" } ?: "")
                    showSaved()
                    if (results.isNotEmpty()) showResults()
                }
            }
        }
    }

    // Virtual Shifting stays up while the setup screens are open, as on the start screen.
    override fun onStart() {
        super.onStart()
        ShiftRuntime.attach(this)
        ShiftRuntime.acquire(SHIFT_KEY)
    }

    override fun onStop() {
        ShiftRuntime.release(SHIFT_KEY)
        super.onStop()
    }

    override fun onDestroy() {
        searchTimeout?.let { found.removeCallbacks(it) }
        discovery?.stop()
        super.onDestroy()
    }

    companion object {
        /** Started from the start tile without a device: open the Companion page once one is connected. */
        const val EXTRA_OPEN_PAGE = "open_page"
        private const val SHIFT_KEY = "settings-connect"
    }
}
