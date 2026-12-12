package io.homewind.karoo.light.setup

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import io.homewind.karoo.HomewindRuntime
import io.homewind.karoo.Prefs
import io.homewind.karoo.Qr
import io.homewind.karoo.light.LightRuntime
import io.homewind.karoo.light.fan.FAN_SLOTS
import io.homewind.karoo.light.fan.FanBrand
import io.homewind.karoo.light.fan.FanConfig
import io.homewind.karoo.light.fan.FanDrivers
import io.homewind.karoo.light.fan.FanTestResult
import io.homewind.karoo.light.fan.dyson.DysonProtocol
import io.homewind.karoo.light.fan.isIpv4
import io.homewind.karoo.light.fan.miio.XiaomiCatalog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Fan setup of Homewind Light: brand (Xiaomi or Dyson), four slots, add from the account
 * (Xiaomi: QR login with Mi Home; Dyson: e-mail code and password), add by hand, edit, test,
 * remove. Everything is a draft until Save; Save writes brand and list in one commit and hands
 * the running engine the new list.
 *
 * Passwords, codes, tokens and credentials are never logged or shown; the cloud sessions are
 * dropped as soon as the device list is read, the lists when the screen closes.
 *
 * Started with [EXTRA_SAMPLE] the screen is a click dummy: sample fans instead of logins,
 * tests always pass, nothing is saved.
 */
class FansActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var scroll: ScrollView
    private lateinit var root: LinearLayout
    private var sample = false

    // Draft and what is stored.
    private var brand = FanBrand.XIAOMI
    private val slots = arrayOfNulls<FanConfig>(FAN_SLOTS)
    private var savedBrand = FanBrand.XIAOMI
    private var savedSlots: List<FanConfig?> = List(FAN_SLOTS) { null }
    private val tests = arrayOfNulls<FanTestResult>(FAN_SLOTS)
    private val testing = BooleanArray(FAN_SLOTS)
    private var notice = ""

    // Account lists, kept while the screen is open so several fans can be added after one login.
    private var xiaomiFans: List<XiaomiCloud.Fan>? = null
    private var xiaomiNote = ""
    private var dysonDevices: List<DysonCloud.Device>? = null
    private var dyson: DysonCloud? = null
    private var dysonEmail = ""
    private var flow: Job? = null
    private var onMain = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sample = intent?.getBooleanExtra(EXTRA_SAMPLE, false) == true
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(16))
            setBackgroundColor(Color.BLACK)
        }
        scroll = ScrollView(this).apply { setBackgroundColor(Color.BLACK); addView(root) }
        setContentView(scroll)
        if (sample) {
            slots[0] = FanConfig("Living room fan", "dmaker.fan.p33", "192.168.1.50", SAMPLE_TOKEN, id = "111")
        } else {
            val stored = FanStore.load(this)
            brand = stored.brand
            stored.fans.forEachIndexed { i, f -> if (i < FAN_SLOTS) slots[i] = f }
        }
        savedBrand = brand
        savedSlots = slots.toList()
        showMain()
    }

    // The engine runs while the setup is open (Light on), so a saved list is driven at once.
    override fun onStart() {
        super.onStart()
        if (!sample && Prefs.lightMode(this).value) HomewindRuntime.acquire(this, KEY)
    }

    override fun onStop() {
        HomewindRuntime.release(KEY)
        super.onStop()
    }

    override fun onDestroy() {
        endFlow()
        scope.cancel()
        // Drop what came from the accounts.
        xiaomiFans = null
        dysonDevices = null
        dyson?.wipe()
        dyson = null
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            !onMain -> {
                endFlow()
                showMain()
            }
            dirty() && notice != LEAVE_HINT -> {
                notice = LEAVE_HINT
                showMain()
            }
            else -> finish()
        }
    }

    private fun dirty(): Boolean = brand != savedBrand || slots.toList() != savedSlots

    private fun endFlow() {
        flow?.cancel()
        flow = null
    }

    // ---- Main page: brand and slots ---------------------------------------------------------

    private fun page(title: String, main: Boolean = false) {
        onMain = main
        hideKeyboard()
        root.removeAllViews()
        root.addView(text(title, 20f, bold = true))
        if (sample) root.addView(banner("SAMPLE DATA · click dummy, nothing is saved"), block(4))
        scroll.scrollTo(0, 0)
    }

    private fun showMain() {
        page("Fans", main = true)
        root.addView(heading("Brand"))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (b in FanBrand.entries) {
            row.addView(
                button(b.label, primary = b == brand) { chooseBrand(b) },
                LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { if (b.ordinal > 0) marginStart = dp(8) },
            )
        }
        root.addView(row, block(4))
        if (brand == FanBrand.DYSON) {
            root.addView(text("Hot+Cool models: turn the heating off in the Dyson app first. Homewind only sets the airflow.", 13f, color = MUTED))
        }

        root.addView(heading("Fans (up to $FAN_SLOTS)"))
        for (i in 0 until FAN_SLOTS) root.addView(slotRow(i), block(8))

        if (notice.isNotEmpty()) root.addView(text(notice, 14f, bold = true, color = ORANGE), block(8))
        val changed = dirty()
        root.addView(button(if (changed) "Save" else "Saved", primary = changed) { if (dirty()) save() }, block(12))
        if (changed) root.addView(button("Discard changes", primary = false) { discard() }, block(8))
        root.addView(button("Close", primary = false) { if (dirty() && notice != LEAVE_HINT) { notice = LEAVE_HINT; showMain() } else finish() }, block(8))

        root.addView(
            text(
                "If a Homewind device controls the same fans, turn it off or remove the fans there. Two controllers fight over the fan speed.",
                13f, color = MUTED,
            ),
            block(12),
        )
        root.addView(
            text(
                "The Xiaomi and Dyson logins use unofficial cloud interfaces. You log in yourself on this Karoo; there is no Homewind server in between. " +
                    "Passwords and login codes are not stored; the fan keys are stored encrypted on this Karoo.",
                13f, color = MUTED,
            ),
        )
    }

    private fun slotRow(i: Int): View {
        val f = slots[i]
        val entry = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(CONTROL)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            isClickable = true
        }
        if (f == null) {
            entry.addView(text("${i + 1}  Free", 16f, bold = true, color = MUTED))
            entry.addView(text("Tap to add a fan", 14f, bold = true, color = PINK))
            entry.setOnClickListener { showAdd(i) }
            return entry
        }
        entry.addView(text("${i + 1}  ${f.name.ifEmpty { f.model.ifEmpty { "Fan" } }}", 16f, bold = true))
        entry.addView(text(listOf(f.model, f.ip.ifEmpty { "address not known yet" }).filter { it.isNotEmpty() }.joinToString(" · "), 14f, color = MUTED))
        val t = tests[i]
        val (status, color) = when {
            f.key.isEmpty() -> "Key missing: remove and add again" to ORANGE
            !f.enabled -> "Switched off" to MUTED
            testing[i] -> "Testing…" to Color.WHITE
            t == null -> "Not tested" to MUTED
            t.ok -> "✓ ${t.message}" to GREEN
            else -> "${t.message} · tap for Find again" to ORANGE
        }
        entry.addView(text(status, 14f, bold = true, color = color))
        entry.setOnClickListener { showSlot(i) }
        return entry
    }

    private fun chooseBrand(b: FanBrand) {
        if (b == brand) return
        if (slots.all { it == null }) {
            brand = b
            notice = ""
            showMain()
            return
        }
        page("Switch to ${b.label}?")
        root.addView(text("Homewind Light drives one brand at a time. The ${brand.label} fans are removed when you save.", 15f), block(8))
        root.addView(
            button("Switch to ${b.label}", primary = true) {
                brand = b
                for (i in 0 until FAN_SLOTS) { slots[i] = null; tests[i] = null }
                notice = ""
                showMain()
            },
            block(12),
        )
        root.addView(button("Keep ${brand.label}", primary = false) { showMain() }, block(8))
    }

    private fun discard() {
        brand = savedBrand
        savedSlots.forEachIndexed { i, f -> slots[i] = f; tests[i] = null }
        notice = ""
        showMain()
    }

    private fun save() {
        val problem = validate()
        if (problem != null) {
            notice = problem
            showMain()
            return
        }
        if (sample) {
            savedBrand = brand
            savedSlots = slots.toList()
            notice = "Sample data: nothing was saved."
            showMain()
            return
        }
        notice = "Saving…"
        showMain()
        // An address the engine found while this screen was open is kept, unless it was edited here.
        val merged = if (brand == savedBrand) FanDrivers.mergeFoundIps(slots.toList(), savedSlots, FanStore.load(this).fans) else slots.toList()
        merged.forEachIndexed { i, f -> slots[i] = f }
        val list = slots.toList()
        val b = brand
        scope.launch {
            val ok = try {
                LightRuntime.saveFans(this@FansActivity, b, list)
            } catch (e: Exception) {
                false
            }
            if (isDestroyed) return@launch
            if (ok) {
                savedBrand = b
                savedSlots = list
                notice = "Saved."
            } else {
                notice = "Not saved: the fan list could not be written."
            }
            if (onMain) showMain()
        }
    }

    /** A problem that keeps the draft from being saved, or null. */
    private fun validate(): String? {
        for (i in 0 until FAN_SLOTS) {
            val problem = slots[i]?.let { entryProblem(it) }
            if (problem != null) return "Fan ${i + 1}: $problem"
        }
        val keys = slots.filterNotNull().map { it.key }.filter { it.isNotEmpty() }
        if (keys.size != keys.toSet().size) return "The same fan is in two slots."
        return null
    }

    private fun entryProblem(f: FanConfig): String? = when {
        f.ip.isNotEmpty() && !isIpv4(f.ip) -> "the address must look like 192.168.1.50"
        f.key.isEmpty() -> null // shown as "Key missing"; not driven
        brand == FanBrand.XIAOMI && !XiaomiCatalog.tokenValid(f.key) -> "the token must be 32 characters, 0-9 and a-f"
        brand == FanBrand.XIAOMI && f.ip.isEmpty() -> "enter the fan's address"
        brand == FanBrand.DYSON && !DysonProtocol.serialValid(f.id) -> "the serial number is not valid"
        brand == FanBrand.DYSON && !DysonProtocol.productTypeValid(f.type) -> "the product type is not valid (e.g. 438E)"
        brand == FanBrand.DYSON && !DysonProtocol.credentialValid(f.key) -> "the credential is not valid"
        else -> null
    }

    // ---- One slot: edit, test, replace, remove ------------------------------------------------

    private fun showSlot(i: Int) {
        val f = slots[i] ?: return showAdd(i)
        page("Fan ${i + 1}")
        val name = field("Name", f.name)
        val ip = field("192.168.1.50", f.ip, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        root.addView(label("Name"))
        root.addView(name, block(2))
        root.addView(label("IP address"))
        root.addView(ip, block(2))
        root.addView(text(listOf(f.model, f.id).filter { it.isNotEmpty() }.joinToString(" · "), 13f, color = MUTED))
        val use = Switch(this).apply {
            text = "Use this fan"
            textSize = 17f
            setTextColor(Color.WHITE)
            minHeight = dp(48)
            isChecked = f.enabled
        }
        root.addView(use, block(4))
        val message = text("", 14f, bold = true, color = ORANGE)

        fun edited(): FanConfig? {
            val address = ip.text.toString().trim()
            if (address.isNotEmpty() && !isIpv4(address)) {
                message.text = "The address must look like 192.168.1.50."
                return null
            }
            return f.copy(name = name.text.toString().trim().take(63), ip = address, enabled = use.isChecked)
        }
        root.addView(
            button("Test", primary = true) {
                edited()?.let { e ->
                    if (e != slots[i]) tests[i] = null
                    slots[i] = e
                    showMain()
                    test(i)
                }
            },
            block(12),
        )
        root.addView(text("Checks the connection (and searches the fan on the network if the address changed). The fan is not switched.", 13f, color = MUTED))
        root.addView(
            button("Apply", primary = false) {
                edited()?.let { e ->
                    if (e.ip != f.ip) tests[i] = null
                    slots[i] = e
                    notice = ""
                    showMain()
                }
            },
            block(8),
        )
        root.addView(button("Replace with another fan", primary = false) { showAdd(i) }, block(8))
        root.addView(
            button("Remove", primary = false) {
                slots[i] = null
                tests[i] = null
                notice = ""
                showMain()
            },
            block(8),
        )
        root.addView(message)
        root.addView(button("Back", primary = false) { showMain() }, block(8))
    }

    private fun test(i: Int) {
        val f = slots[i] ?: return
        if (testing[i]) return
        if (f.key.isEmpty()) return
        testing[i] = true
        if (onMain) showMain()
        val b = brand
        scope.launch {
            val result = if (sample) {
                delay(800)
                FanTestResult(true, if (b == FanBrand.XIAOMI) "${f.model.ifEmpty { "zhimi.fan.za5" }} · 2.0.0" else "Connected", f.ip.ifEmpty { "192.168.1.60" })
            } else {
                try {
                    LightRuntime.testFan(this@FansActivity, b, f)
                } catch (e: Exception) {
                    FanTestResult(false, "Test failed")
                }
            }
            testing[i] = false
            if (isDestroyed) return@launch
            // Only if the slot still holds the fan that was tested.
            if (slots[i] == f) {
                tests[i] = result
                var updated: FanConfig = f
                val foundIp = result.ip.orEmpty()
                val foundModel = result.model.orEmpty()
                // A found new address goes into the draft and is stored with Save.
                if (result.ok && foundIp.isNotEmpty() && foundIp != f.ip) updated = updated.copy(ip = foundIp)
                if (result.ok && f.model.isEmpty() && foundModel.isNotEmpty()) updated = updated.copy(model = foundModel)
                slots[i] = updated
            }
            if (onMain) showMain()
        }
    }

    // ---- Add: from the account or by hand ----------------------------------------------------

    private fun showAdd(i: Int) {
        page("Add a ${brand.label} fan")
        root.addView(text("Slot ${i + 1}", 14f, color = MUTED))
        if (brand == FanBrand.XIAOMI) {
            root.addView(button("Add from your Xiaomi account", primary = true) { if (xiaomiFans != null) showXiaomiList(i) else showXiaomiRegion(i) }, block(12))
            root.addView(text("Shows a QR code. Scan it with the Mi Home app on your phone; the Karoo then reads your fans and their tokens.", 13f, color = MUTED))
        } else {
            root.addView(button("Add from your Dyson account", primary = true) { if (dysonDevices != null) showDysonList(i) else showDysonEmail(i) }, block(12))
            root.addView(text("Dyson mails you a code. Enter the code and your Dyson password here; the Karoo then reads your fans.", 13f, color = MUTED))
        }
        root.addView(button("Add by hand", primary = false) { showManual(i) }, block(12))
        root.addView(
            text(
                if (brand == FanBrand.XIAOMI) "Needs the fan's IP address and its 32-character token."
                else "Needs the serial number, the product type (e.g. 438E) and the local credential.",
                13f, color = MUTED,
            ),
        )
        root.addView(button("Back", primary = false) { showMain() }, block(12))
    }

    private fun put(i: Int, f: FanConfig) {
        slots[i] = f
        tests[i] = null
        notice = ""
        showMain()
        test(i)
    }

    private fun showManual(i: Int) {
        page("Add by hand")
        val message = text("", 14f, bold = true, color = ORANGE)
        val name = field("Name", "")
        val ip = field("192.168.1.50", "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        root.addView(label("Name"))
        root.addView(name, block(2))
        root.addView(label(if (brand == FanBrand.XIAOMI) "IP address" else "IP address (empty: searched on the network)"))
        root.addView(ip, block(2))
        if (brand == FanBrand.XIAOMI) {
            val token = field("32 characters, 0-9 a-f", "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
            val model = field("e.g. zhimi.fan.za5 (optional)", "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
            root.addView(label("Token"))
            root.addView(token, block(2))
            root.addView(label("Model"))
            root.addView(model, block(2))
            root.addView(text("Without a model the Karoo asks the fan for it at the test.", 13f, color = MUTED))
            root.addView(
                button("Add and test", primary = true) {
                    val f = FanConfig(
                        name = name.text.toString().trim().take(63), model = model.text.toString().trim().lowercase().take(39),
                        ip = ip.text.toString().trim(), key = token.text.toString().trim().lowercase(),
                    )
                    val problem = when {
                        !isIpv4(f.ip) -> "Enter the fan's address, e.g. 192.168.1.50."
                        !XiaomiCatalog.tokenValid(f.key) -> "The token must be 32 characters, 0-9 and a-f."
                        f.model.isNotEmpty() && !XiaomiCatalog.supported(f.model) -> "This model is not supported."
                        else -> null
                    }
                    if (problem != null) message.text = problem else put(i, f)
                },
                block(12),
            )
        } else {
            val serial = field("e.g. K3G-EU-PNA4034A", "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS)
            val type = field("e.g. 438E", "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS)
            val cred = field("88 characters", "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
            root.addView(label("Serial number"))
            root.addView(serial, block(2))
            root.addView(label("Product type"))
            root.addView(type, block(2))
            root.addView(label("Local credential"))
            root.addView(cred, block(2))
            root.addView(
                button("Add and test", primary = true) {
                    val f = FanConfig(
                        name = name.text.toString().trim().take(63), model = "", ip = ip.text.toString().trim(),
                        key = cred.text.toString().trim(), id = serial.text.toString().trim().uppercase(), type = type.text.toString().trim().uppercase(),
                    )
                    val problem = when {
                        f.ip.isNotEmpty() && !isIpv4(f.ip) -> "The address must look like 192.168.1.50."
                        !DysonProtocol.serialValid(f.id) -> "The serial number is not valid."
                        !DysonProtocol.productTypeValid(f.type) -> "The product type is not valid (e.g. 438E)."
                        !DysonProtocol.credentialValid(f.key) -> "The credential is not valid."
                        else -> null
                    }
                    if (problem != null) message.text = problem else put(i, f.copy(name = f.name.ifEmpty { "Dyson ${f.id}" }))
                },
                block(12),
            )
        }
        root.addView(message)
        root.addView(button("Back", primary = false) { showAdd(i) }, block(8))
    }

    // ---- Xiaomi account -------------------------------------------------------------------------

    private fun showXiaomiRegion(i: Int) {
        page("Xiaomi region")
        root.addView(text("Where is your Mi Home account? Automatic tries all regions, Europe first.", 14f, color = MUTED))
        root.addView(button("Automatic", primary = true) { xiaomiLogin(i, XiaomiCloud.SERVERS) }, block(8))
        for ((server, label) in XIAOMI_REGIONS) root.addView(button(label, primary = false) { xiaomiLogin(i, listOf(server)) }, block(8))
        root.addView(button("Back", primary = false) { showAdd(i) }, block(12))
    }

    private fun xiaomiLogin(i: Int, servers: List<String>) {
        page("Xiaomi login")
        val status = text("Asking Xiaomi for a QR code…", 15f, bold = true)
        val qrView = ImageView(this).apply { visibility = View.GONE }
        root.addView(status, block(8))
        root.addView(qrView, LinearLayout.LayoutParams(dp(QR_DP), dp(QR_DP)).apply { topMargin = dp(8); gravity = Gravity.CENTER_HORIZONTAL })
        val hint = text("", 13f, color = MUTED)
        root.addView(hint)
        root.addView(button("Cancel", primary = false) { endFlow(); showAdd(i) }, block(12))
        endFlow()
        flow = scope.launch {
            if (sample) {
                qrView.setImageBitmap(Qr.bitmap("https://homewind.io/", dp(QR_DP)))
                qrView.visibility = View.VISIBLE
                status.text = "Scan with the Mi Home app"
                hint.text = "Sample: no login happens. The sample fans appear in a moment."
                delay(2500)
                xiaomiFans = SAMPLE_XIAOMI
                xiaomiNote = ""
                showXiaomiList(i)
                return@launch
            }
            val cloud = XiaomiCloud(OkCloudHttp())
            try {
                val qr = withContext(Dispatchers.IO) { cloud.start() }.getOrElse {
                    status.text = it.message ?: "Xiaomi: no QR code"
                    status.setTextColor(ORANGE)
                    return@launch
                }
                qrView.setImageBitmap(Qr.bitmap(qr.loginUrl, dp(QR_DP)))
                qrView.visibility = View.VISIBLE
                status.text = "Scan with the Mi Home app"
                hint.text = "Mi Home on your phone: + (top right) › Scan, then confirm the login. Waiting…"
                val deadline = System.currentTimeMillis() + qr.timeoutS * 1000L
                var done = false
                while (isActive && System.currentTimeMillis() < deadline) {
                    val (result, error) = withContext(Dispatchers.IO) { cloud.pollLogin() }
                    if (result == XiaomiCloud.Poll.DONE) {
                        done = true
                        break
                    }
                    if (result == XiaomiCloud.Poll.FAILED) {
                        qrView.visibility = View.GONE
                        status.text = error ?: "Xiaomi login failed"
                        status.setTextColor(ORANGE)
                        return@launch
                    }
                    delay(300) // an answer that is not the login may come at once
                }
                qrView.visibility = View.GONE
                if (!done) {
                    status.text = "The QR code expired. Go back and try again."
                    status.setTextColor(ORANGE)
                    hint.text = ""
                    return@launch
                }
                status.text = "Logged in. Reading your fans…"
                hint.text = ""
                val tokenError = withContext(Dispatchers.IO) { cloud.fetchServiceToken() }
                if (tokenError != null) {
                    status.text = tokenError
                    status.setTextColor(ORANGE)
                    return@launch
                }
                val fans = ArrayList<XiaomiCloud.Fan>()
                val notes = ArrayList<String>()
                var seen = 0
                for (server in servers) {
                    if (!isActive) break
                    status.text = "Reading your fans… (${regionLabel(server)})"
                    val r = withContext(Dispatchers.IO) { cloud.fansOnServer(server, fans) }
                    seen += r.devicesSeen
                    // In Automatic most regions have nothing; only say why when one region was asked for.
                    if (r.error != null && servers.size == 1) notes += r.error
                }
                xiaomiFans = fans
                xiaomiNote = when {
                    fans.isNotEmpty() -> ""
                    notes.isNotEmpty() -> notes.joinToString("\n")
                    seen > 0 -> "The account has $seen device(s), but no supported fan."
                    else -> "No devices found in this account and region."
                }
                showXiaomiList(i)
            } finally {
                cloud.stopRequested = true
                cloud.wipe() // the login is not needed once the list is read
            }
        }
    }

    private fun showXiaomiList(i: Int) {
        val fans = xiaomiFans.orEmpty()
        page("Your Xiaomi fans")
        if (fans.isEmpty()) {
            root.addView(text(xiaomiNote.ifEmpty { "No supported fan found." }, 15f, color = ORANGE), block(8))
            root.addView(text("Supported: Xiaomi / Mi / Smartmi standing and tower fans (zhimi.fan, dmaker.fan, xiaomi.fan). The Smart Standing Fan 2 Lite is not supported.", 13f, color = MUTED))
        }
        val used = slots.filterNotNull().map { it.key }.toSet()
        for (f in fans) {
            val taken = f.token in used
            val entry = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(CONTROL)
                setPadding(dp(12), dp(8), dp(12), dp(8))
                addView(text(f.name, 16f, bold = true))
                addView(text(listOf(f.model, f.ip.ifEmpty { "no address" }, if (f.online) "online" else "offline").joinToString(" · "), 14f, color = MUTED))
                addView(text(if (taken) "✓ Already in a slot" else "Tap to add", 14f, bold = true, color = if (taken) GREEN else PINK))
                if (!taken) {
                    isClickable = true
                    setOnClickListener { put(i, FanConfig(name = f.name, model = f.model, ip = f.ip, key = f.token, id = f.did)) }
                }
            }
            root.addView(entry, block(8))
        }
        root.addView(button("Log in again", primary = false) { xiaomiFans = null; showXiaomiRegion(i) }, block(12))
        root.addView(button("Back", primary = false) { showAdd(i) }, block(8))
    }

    // ---- Dyson account ----------------------------------------------------------------------------

    private fun showDysonEmail(i: Int, error: String = "") {
        page("Dyson login")
        val email = field("E-mail of your Dyson account", dysonEmail, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
        val country = field("DE", defaultCountry(), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS)
        root.addView(label("E-mail"))
        root.addView(email, block(2))
        root.addView(label("Account country (two letters, e.g. DE, GB, US)"))
        root.addView(country, block(2))
        val message = text(error, 14f, bold = true, color = ORANGE)
        root.addView(
            button("Send code", primary = true) {
                val mail = email.text.toString().trim()
                val c = country.text.toString().trim().uppercase()
                when {
                    !mail.contains('@') || mail.length > 120 -> message.text = "Enter the e-mail address of your Dyson account."
                    c.length != 2 || !c.all { it in 'A'..'Z' } -> message.text = "The country is two letters, e.g. DE."
                    else -> dysonRequestCode(i, mail, c)
                }
            },
            block(12),
        )
        root.addView(text("Dyson sends a code to this address. Keep this screen open.", 13f, color = MUTED))
        root.addView(message)
        root.addView(button("Back", primary = false) { showAdd(i) }, block(8))
    }

    private fun defaultCountry(): String =
        Locale.getDefault().country.uppercase().takeIf { it.length == 2 && it.all { c -> c in 'A'..'Z' } } ?: "DE"

    private fun culture(country: String): String {
        val lang = Locale.getDefault().language.lowercase().takeIf { it.length == 2 && it.all { c -> c in 'a'..'z' } } ?: "en"
        return "$lang-$country"
    }

    private fun dysonRequestCode(i: Int, mail: String, country: String) {
        page("Dyson login")
        root.addView(text("Asking Dyson to send the code…", 15f, bold = true), block(8))
        root.addView(button("Cancel", primary = false) { endFlow(); showDysonEmail(i) }, block(12))
        dysonEmail = mail
        endFlow()
        flow = scope.launch {
            if (sample) {
                delay(800)
                showDysonCode(i)
                return@launch
            }
            val cloud = DysonCloud(OkCloudHttp(), country, culture(country))
            val step = withContext(Dispatchers.IO) { cloud.requestCode(mail) }
            if (!isActive) {
                cloud.wipe()
                return@launch
            }
            if (!step.ok) {
                cloud.wipe()
                showDysonEmail(i, step.error ?: "Dyson did not accept the request.")
                return@launch
            }
            dyson?.wipe()
            dyson = cloud
            showDysonCode(i)
        }
    }

    private fun showDysonCode(i: Int, error: String = "") {
        page("Dyson login")
        root.addView(text("Dyson mailed a code to $dysonEmail.", 14f, color = MUTED))
        val code = field("Code from the mail", "", InputType.TYPE_CLASS_NUMBER)
        val password = field("Dyson password", "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        root.addView(label("Code"))
        root.addView(code, block(2))
        root.addView(label("Password"))
        root.addView(password, block(2))
        // Typing on the Karoo is slow: let the rider see what was typed.
        root.addView(
            Switch(this).apply {
                text = "Show password"
                textSize = 15f
                setTextColor(MUTED)
                minHeight = dp(48)
                setOnCheckedChangeListener { _, show ->
                    val at = password.selectionEnd
                    password.inputType = InputType.TYPE_CLASS_TEXT or
                        if (show) InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD else InputType.TYPE_TEXT_VARIATION_PASSWORD
                    password.setSelection(at.coerceIn(0, password.text.length))
                }
            },
        )
        val message = text(error, 14f, bold = true, color = ORANGE)
        root.addView(
            button("Log in", primary = true) {
                val c = code.text.toString().trim()
                val p = password.text.toString()
                when {
                    c.isEmpty() -> message.text = "Enter the code from the mail."
                    p.isEmpty() -> message.text = "Enter your Dyson password."
                    else -> {
                        password.setText("") // not kept in the view
                        dysonVerify(i, c, p)
                    }
                }
            },
            block(12),
        )
        root.addView(message)
        root.addView(button("Back", primary = false) { showDysonEmail(i) }, block(8))
    }

    private fun dysonVerify(i: Int, code: String, password: String) {
        page("Dyson login")
        root.addView(text("Logging in and reading your fans…", 15f, bold = true), block(8))
        endFlow()
        flow = scope.launch {
            if (sample) {
                delay(800)
                dysonDevices = SAMPLE_DYSON
                showDysonList(i)
                return@launch
            }
            val cloud = dyson
            if (cloud == null) {
                showDysonEmail(i, "Request a code first.")
                return@launch
            }
            val mail = dysonEmail
            val step = withContext(Dispatchers.IO) { cloud.verify(mail, code, password) }
            if (!step.ok) {
                // The code stays valid for another try unless Dyson says otherwise.
                showDysonCode(i, step.error ?: "Login failed.")
                return@launch
            }
            val (listStep, devices) = withContext(Dispatchers.IO) { cloud.manifest() }
            cloud.wipe() // the login is not needed once the list is read
            dyson = null
            if (!listStep.ok) {
                showDysonEmail(i, listStep.error ?: "Dyson: no device list.")
                return@launch
            }
            dysonDevices = devices
            showDysonList(i)
        }
    }

    private fun showDysonList(i: Int) {
        val all = dysonDevices.orEmpty()
        val fans = all.filter { it.usable }
        page("Your Dyson fans")
        if (fans.isEmpty()) {
            root.addView(
                text(
                    if (all.isEmpty()) "No devices in this account." else "The account has ${all.size} device(s), but no fan Homewind can drive.",
                    15f, color = ORANGE,
                ),
                block(8),
            )
        }
        val used = slots.filterNotNull().map { it.id }.toSet()
        for (d in fans) {
            val taken = d.serial in used
            val entry = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(CONTROL)
                setPadding(dp(12), dp(8), dp(12), dp(8))
                addView(text(d.name, 16f, bold = true))
                addView(text(listOf(d.model, d.serial).filter { it.isNotEmpty() }.joinToString(" · "), 14f, color = MUTED))
                if (d.support == DysonCloud.Support.EXPERIMENTAL) addView(text("Not tested with Homewind yet", 13f, color = ORANGE))
                addView(text(if (taken) "✓ Already in a slot" else "Tap to add", 14f, bold = true, color = if (taken) GREEN else PINK))
                if (!taken) {
                    isClickable = true
                    // No address from the account: the test searches the fan on the network.
                    setOnClickListener { put(i, FanConfig(name = d.name, model = d.model, ip = "", key = d.credential, id = d.serial, type = d.mqttType)) }
                }
            }
            root.addView(entry, block(8))
        }
        val others = all.size - fans.size
        if (others > 0 && fans.isNotEmpty()) root.addView(text("$others other device(s) in the account are not fans Homewind can drive.", 13f, color = MUTED))
        root.addView(text("Hot+Cool models: turn the heating off in the Dyson app first.", 13f, color = MUTED))
        root.addView(button("Log in again", primary = false) { dysonDevices = null; showDysonEmail(i) }, block(12))
        root.addView(button("Back", primary = false) { showAdd(i) }, block(8))
    }

    // ---- Views (as in the settings screen) ---------------------------------------------------------

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(scroll.windowToken, 0)
    }

    private fun text(value: String, size: Float, bold: Boolean = false, color: Int = Color.WHITE) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(3), 0, dp(3))
    }

    private fun heading(value: String) = text(value, 16f, bold = true).apply { setPadding(0, dp(18), 0, dp(2)) }

    private fun label(value: String) = text(value, 13f, color = MUTED).apply { setPadding(0, dp(10), 0, 0) }

    private fun banner(value: String) = text(value, 14f, bold = true, color = Color.BLACK).apply {
        background = rounded(ORANGE)
        setPadding(dp(12), dp(8), dp(12), dp(8))
        gravity = Gravity.CENTER
    }

    private fun field(hintText: String, value: String, type: Int = InputType.TYPE_CLASS_TEXT) = EditText(this).apply {
        hint = hintText
        inputType = type
        setSingleLine()
        textSize = 18f
        setTextColor(Color.WHITE)
        setHintTextColor(MUTED)
        background = rounded(CONTROL)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        setText(value)
    }

    private fun button(labelText: String, primary: Boolean, onClick: () -> Unit) = TextView(this).apply {
        text = labelText
        textSize = 17f
        setTextColor(Color.WHITE)
        setTypeface(typeface, Typeface.BOLD)
        gravity = Gravity.CENTER
        background = rounded(if (primary) PINK else CONTROL)
        minHeight = dp(48)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        isClickable = true
        setOnClickListener { onClick() }
    }

    private fun rounded(color: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(8).toFloat() }

    private fun block(top: Int) = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(top) }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun regionLabel(server: String) = XIAOMI_REGIONS.firstOrNull { it.first == server }?.second ?: server

    companion object {
        /** Boolean extra: click dummy with sample data (no login, no fan I/O, nothing saved). */
        const val EXTRA_SAMPLE = "sample"
        private const val KEY = "fans-setup"
        private const val QR_DP = 200
        private const val LEAVE_HINT = "Unsaved changes: Save, or press back again to leave without saving."

        private const val GREEN = 0xFF06BB60.toInt()
        private const val ORANGE = 0xFFFC9300.toInt()
        private const val PINK = 0xFFF00F66.toInt()
        private const val CONTROL = 0xFF1E1E2A.toInt()
        private const val MUTED = 0xB3FFFFFF.toInt()

        private val XIAOMI_REGIONS = listOf(
            "de" to "Europe (de)", "i2" to "India (i2)", "us" to "United States (us)", "sg" to "Singapore (sg)",
            "ru" to "Russia (ru)", "in" to "India, old (in)", "tw" to "Taiwan (tw)", "cn" to "China (cn)",
        )

        // Sample data of the click dummy: made-up fans, the keys are placeholders.
        private const val SAMPLE_TOKEN = "00000000000000000000000000000000"
        private val SAMPLE_XIAOMI = listOf(
            XiaomiCloud.Fan("111", "Living room fan", "dmaker.fan.p33", SAMPLE_TOKEN, "192.168.1.50", "de", true),
            XiaomiCloud.Fan("121", "Standing Fan 2", "zhimi.fan.za5", "11111111111111111111111111111111", "192.168.1.60", "de", true),
            XiaomiCloud.Fan("131", "Tower fan (garage)", "xiaomi.fan.p70", "22222222222222222222222222222222", "", "de", false),
        )
        private val SAMPLE_DYSON = listOf(
            DysonCloud.Device("Bedroom", "TP09", "K3G-EU-SAMPLE01", "438", "438E", "sample-credential-1", DysonCloud.Support.OK),
            DysonCloud.Device("Office Hot+Cool", "HP07", "A1B-EU-SAMPLE02", "527", "527K", "sample-credential-2", DysonCloud.Support.OK),
            DysonCloud.Device("Robot vacuum", "RB03", "R2D-EU-SAMPLE03", "277", "277", "sample-credential-3", DysonCloud.Support.UNSUPPORTED),
        )
    }
}
