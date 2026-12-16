package be.lanblik.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.database.sqlite.SQLiteDatabase
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.text.DateFormat
import java.util.Collections
import java.util.Date
import java.util.UUID

/**
 * Single-screen inventory app: header, tab content and a floating bottom bar.
 * All views are built in code, so the layout follows the current data directly.
 */
@Suppress("DEPRECATION")
class MainActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java)!! }

    private lateinit var db: SQLiteDatabase
    private lateinit var root: LinearLayout
    private lateinit var content: LinearLayout
    private lateinit var nav: LinearLayout

    private val profiles = mutableListOf<JSONObject>()
    private var profile: JSONObject? = null

    /** 0 = Overview, 1 = Devices, 2 = History, 3 = Wi-Fi. */
    private var tab = 0
    private var index = 0
    private var base = 1
    private var query = ""
    private var filter = "All"

    private var scan: Discovery? = null
    private var confirmedSession = ""
    private var scanSession = ""
    private var visible = false
    private var radio = Radio()

    private var scanToken = 0
    private var liveProbes: Map<String, LiveProbe> = emptyMap()
    private var sweepProgress: Pair<Int, Int>? = null
    private var lastAnnounceAt = 0L
    private val probeRowViews = mutableMapOf<String, ProbeRowViews>()
    private var sweepCounterView: TextView? = null
    private val wakeSockets = Collections.synchronizedSet(mutableSetOf<DatagramSocket>())

    private data class LiveProbe(val phase: String, val count: Int = 0, val reason: String = "")

    private data class ProbeRowViews(
        val row: LinearLayout,
        val glyph: TextView,
        val state: TextView
    )

    private val tabs = listOf("Overview", "Devices", "History", "Wi-Fi")
    private val tabGlyphs = listOf("▦", "▤", "◷", "⌁")
    private val icons = mapOf(
        "Device" to "◇",
        "Computer" to "▣",
        "Phone" to "▯",
        "Router" to "⌁",
        "Storage" to "▤",
        "Media" to "▷",
        "Printer" to "▧",
        "Home" to "⌂"
    )

    private val ink = Color.rgb(16, 36, 46)
    private val green = Color.rgb(0, 105, 93)
    private val paper = Color.rgb(243, 247, 245)
    private val lime = Color.rgb(172, 245, 131)
    private val muted = Color.rgb(96, 120, 112)
    private val outline = Color.rgb(216, 229, 223)
    private val warning = Color.rgb(138, 90, 28)
    private val cardTint = Color.rgb(247, 250, 249)
    private val navIdle = Color.rgb(183, 207, 198)
    private val seenBadge = Color.rgb(225, 245, 238)
    private val returnedBadge = Color.rgb(255, 238, 196)
    private val returnedText = Color.rgb(120, 84, 0)
    private val absentBadge = Color.rgb(235, 241, 238)
    private val absentText = Color.rgb(100, 120, 112)

    /** Snapshot of the current Wi-Fi link. */
    private data class Radio(
        val network: Network? = null,
        val name: String = "",
        val ip: String = "",
        val gateway: String = "",
        val dns: String = "",
        val signal: Int? = null,
        val frequency: Int? = null,
        val speed: Int? = null,
        val status: String = "Connect to Wi-Fi"
    ) {
        val session get() = network?.let { it.networkHandle.toString() + "|" + gateway + "|" + name }.orEmpty()

        val band get() = when (frequency ?: 0) {
            in 2400..2500 -> "2.4 GHz"
            in 4900..5924 -> "5 GHz"
            in 5925..7125 -> "6 GHz"
            else -> "Unavailable"
        }
    }

    private val refresh = object : Runnable {
        override fun run() {
            if (!visible) return
            val latest = readRadio()
            if (latest != radio) {
                if (latest.session != radio.session) {
                    confirmedSession = ""
                    scan?.cancelForWifiChange()
                }
                radio = latest
                if (tab == 0 || tab == 3) render()
            }
            handler.postDelayed(this, RADIO_REFRESH_MS)
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        openDatabase()
        buildLayout()
        registerBackHandler()
        radio = readRadio()
        render()
    }

    override fun onStart() {
        super.onStart()
        visible = true
        render()
        refresh.run()
    }

    override fun onStop() {
        visible = false
        handler.removeCallbacks(refresh)
        scan?.cancel()
        val copy = synchronized(wakeSockets) { wakeSockets.toList() }
        copy.forEach { runCatching { it.close() } }
        super.onStop()
    }

    override fun onDestroy() {
        db.close()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- setup

    private fun openDatabase() {
        db = openOrCreateDatabase("lanblik.db", MODE_PRIVATE, null)
        db.execSQL("CREATE TABLE IF NOT EXISTS profiles (id TEXT PRIMARY KEY, body TEXT NOT NULL)")
        db.rawQuery("SELECT body FROM profiles ORDER BY rowid DESC", null).use { cursor ->
            while (cursor.moveToNext()) profiles += JSONObject(cursor.getString(0))
        }
        profile = profiles.firstOrNull()
    }

    private fun buildLayout() {
        root = column().apply { setBackgroundColor(paper) }
        root.setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(
                WindowInsets.Type.systemBars() or
                    WindowInsets.Type.displayCutout() or
                    WindowInsets.Type.ime()
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsets.CONSUMED
        }

        val scroll = ScrollView(this)
        content = column().apply { setPadding(dp(20), dp(15), dp(20), dp(24)) }
        scroll.addView(content)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = panel(ink, 24)
            elevation = dp(10).toFloat()
        }
        root.addView(nav, LinearLayout.LayoutParams(-1, -2).apply {
            setMargins(dp(12), dp(2), dp(12), dp(12))
        })
        setContentView(root)
    }

    private fun registerBackHandler() {
        onBackInvokedDispatcher.registerOnBackInvokedCallback(0) {
            when {
                scan != null -> scan?.cancel()
                tab != 0 -> go(0)
                else -> finish()
            }
        }
    }

    // ------------------------------------------------------------ Wi-Fi state

    private fun readRadio(): Radio {
        val wifiNetworks = connectivity.allNetworks.filter { wifiCapabilities(it) != null }
        val network = listOfNotNull(connectivity.activeNetwork, radio.network)
            .firstOrNull { it in wifiNetworks }
            ?: wifiNetworks.firstOrNull()
            ?: return Radio()

        val capabilities = connectivity.getNetworkCapabilities(network) ?: return Radio()
        val link = connectivity.getLinkProperties(network) ?: return Radio()

        val primaryInfo = runCatching { getSystemService(WifiManager::class.java)?.connectionInfo }.getOrNull()
        val wifi = (capabilities.transportInfo as? WifiInfo) ?: primaryInfo
        val name = listOfNotNull(wifi?.ssid, primaryInfo?.ssid)
            .firstOrNull { it != WifiManager.UNKNOWN_SSID }
            ?.trim('"')
            .orEmpty()

        val addresses = link.linkAddresses.map { it.address }.filterNot { it.isLinkLocalAddress }
        val gateways = link.routes.filter { it.isDefaultRoute && it.hasGateway() }.mapNotNull { it.gateway }

        return Radio(
            network = network,
            name = name,
            ip = addressOf(addresses),
            gateway = addressOf(gateways),
            dns = link.dnsServers.joinToString { it.hostAddress.orEmpty() },
            signal = wifi?.rssi?.takeIf { it in -126..-1 },
            frequency = wifi?.frequency?.takeIf { it > 0 },
            speed = wifi?.linkSpeed?.takeIf { it > 0 },
            status = connectionStatus(capabilities)
        )
    }

    private fun wifiCapabilities(network: Network): NetworkCapabilities? =
        connectivity.getNetworkCapabilities(network)?.takeIf {
            it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        }

    /** Prefers an IPv4 address, because the sweep works on IPv4. */
    private fun addressOf(addresses: List<InetAddress>): String =
        (addresses.firstOrNull { it is Inet4Address } ?: addresses.firstOrNull())
            ?.hostAddress
            .orEmpty()

    private fun connectionStatus(capabilities: NetworkCapabilities): String = when {
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) -> "Sign-in required"
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) -> "Internet verified"
        else -> "Internet unconfirmed"
    }

    // ---------------------------------------------------------------- render

    private fun render() {
        content.removeAllViews()
        nav.removeAllViews()
        probeRowViews.clear()
        sweepCounterView = null

        label(content, "LANblik", 26, green, bold = true)
        button(content, profile?.optString("name") ?: "Network profiles") { profilesMenu() }
        label(content, tabs[tab], 28, ink, bold = true)

        when (tab) {
            0 -> overview()
            1 -> devices()
            2 -> history()
            3 -> wifiScreen()
        }
        tabs.forEachIndexed { position, title -> navItem(nav, title, tabGlyphs[position], position) }
    }

    private fun overview() {
        overviewHero()
        scanAction()
        if (scan != null) scanProgress()

        val current = profile
        if (current == null) {
            label(content, "Choose a profile to save your first scan.")
            return
        }
        val latest = current.getJSONArray("scans").optJSONObject(0)
        if (latest == null) {
            label(content, "Your first scan creates a baseline.")
            return
        }

        label(content, "Last scan", 20, ink, bold = true)
        label(content, stamp(latest.getLong("at")))
        stats(Inventory.compare(current, 0, 1))
        val deviceCount = latest.getJSONArray("rows").length()
        diagnosticsCard(latest, deviceCount)

        if (deviceCount == 0) {
            label(
                content,
                "No devices were found in this scan. Guest Wi-Fi or client isolation can block device-to-device traffic. See Scan diagnostics in History for what each probe reported.",
                13,
                warning
            )
        }
    }

    private fun overviewHero() {
        val hero = column().apply {
            background = panel(ink)
            setPadding(dp(18), dp(14), dp(18), dp(14))
        }
        content.addView(hero)

        val title = radio.name.ifEmpty { if (radio.network != null) "Current Wi-Fi" else "Wi-Fi disconnected" }
        label(hero, title, 21, Color.WHITE, bold = true)
        val details = listOfNotNull(
            radio.signal?.let { "$it dBm" },
            radio.frequency?.let { radio.band }
        ).joinToString("   ·   ")
        label(hero, details, 24, Color.WHITE)
        label(hero, radio.status, 14, lime)
    }

    private fun scanAction() {
        val title = when {
            scan != null -> "Cancel scan"
            radio.network == null -> "Open Wi-Fi settings"
            else -> "Scan network"
        }
        button(content, title, accent = scan == null && radio.network != null) {
            when {
                scan != null -> scan?.cancel()
                radio.network == null -> startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
                else -> confirmScan()
            }
        }
        label(content, "Checks mDNS, UPnP, router names and every address on this Wi-Fi.", 12, muted)
    }

    private fun scanProgress() {
        val card = column().apply {
            background = panel(Color.WHITE, 16)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        content.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        card.addView(header)
        val title = TextView(this).apply {
            text = "Checking this Wi-Fi…"
            textSize = 15f
            setTextColor(ink)
            setTypeface(null, Typeface.BOLD)
        }
        header.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
        val counter = TextView(this).apply {
            text = sweepCounterText()
            textSize = 13f
            setTextColor(muted)
            gravity = Gravity.END
        }
        header.addView(counter, LinearLayout.LayoutParams(-2, -2))
        sweepCounterView = counter

        for (id in Probe.ALL) probeRow(card, id)
        label(content, "Listening for services and probing addresses for about 10 seconds.")
    }

    private fun probeRow(parent: LinearLayout, id: String) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(6))
        }
        val glyph = TextView(this).apply {
            textSize = 18f
            gravity = Gravity.CENTER
            includeFontPadding = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        row.addView(glyph, LinearLayout.LayoutParams(dp(32), dp(32)))

        val texts = column().apply { setPadding(dp(10), 0, 0, 0) }
        texts.addView(TextView(this).apply {
            text = Probe.title(id)
            textSize = 15f
            setTextColor(ink)
            setTypeface(null, Typeface.BOLD)
        })
        val state = TextView(this).apply {
            textSize = 13f
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        texts.addView(state)
        row.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
        parent.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })

        probeRowViews[id] = ProbeRowViews(row, glyph, state)
        applyProbeState(id, glyph, state, row)
    }

    private fun liveProbe(id: String): LiveProbe =
        liveProbes[id] ?: LiveProbe(ProbePhase.PENDING)

    private fun othersRunning(id: String): Boolean = Probe.ALL.any { other ->
        if (other == id) return@any false
        val phase = liveProbes[other]?.phase ?: ProbePhase.PENDING
        phase == ProbePhase.PENDING || phase == ProbePhase.PROBING
    }

    private fun probeStateText(id: String, live: LiveProbe): String = when (live.phase) {
        ProbePhase.PROBING -> when (id) {
            Probe.SWEEP -> "Probing addresses…"
            Probe.DNS -> "Asking router…"
            else -> "Probing… listening for answers"
        }
        ProbePhase.DONE -> when {
            id == Probe.SWEEP -> "Done · ${live.count} reachable"
            live.count == 0 && othersRunning(id) -> "No answers — others still running"
            else -> "Done · ${live.count} found"
        }
        ProbePhase.SKIPPED -> "Skipped — ${live.reason.ifEmpty { SkipReason.PROBE_ERROR }}"
        else -> "Pending — waiting to start"
    }

    private fun applyProbeState(id: String, glyph: TextView, state: TextView, row: LinearLayout) {
        val live = liveProbe(id)
        val text = probeStateText(id, live)
        state.text = text
        when (live.phase) {
            ProbePhase.PROBING -> {
                glyph.text = "◌"
                glyph.setTextColor(ink)
                glyph.background = panel(lime, 10)
            }
            ProbePhase.DONE -> {
                glyph.text = "●"
                glyph.setTextColor(green)
                glyph.background = null
            }
            ProbePhase.SKIPPED -> {
                glyph.text = "▲"
                glyph.setTextColor(warning)
                glyph.background = null
            }
            else -> {
                glyph.text = "○"
                glyph.setTextColor(muted)
                glyph.background = null
            }
        }
        state.setTextColor(
            when (live.phase) {
                ProbePhase.SKIPPED -> warning
                ProbePhase.PENDING -> muted
                else -> ink
            }
        )
        row.contentDescription = "${Probe.title(id)}, $text"
    }

    private fun refreshProbeRows() {
        probeRowViews.forEach { (id, views) ->
            applyProbeState(id, views.glyph, views.state, views.row)
        }
        sweepCounterView?.text = sweepCounterText()
    }

    private fun sweepCounterText(): String {
        val progress = sweepProgress ?: return ""
        val sweep = liveProbe(Probe.SWEEP)
        return if (sweep.phase == ProbePhase.PROBING) {
            "Probing ${progress.first}/${progress.second}"
        } else {
            ""
        }
    }

    private fun updateProbe(id: String, live: LiveProbe) {
        val previous = liveProbe(id)
        liveProbes = liveProbes + (id to live)
        if (id == Probe.SWEEP && live.phase != ProbePhase.PROBING) sweepProgress = null
        val changed = previous.phase != live.phase || previous.reason != live.reason
        refreshProbeRows()
        if (changed) announceProbeState(id)
    }

    private fun announceProbeState(id: String) {
        if (!visible) return
        val now = System.currentTimeMillis()
        if (now - lastAnnounceAt < ANNOUNCE_INTERVAL_MS) return
        lastAnnounceAt = now
        val live = liveProbe(id)
        content.announceForAccessibility("${Probe.title(id)}, ${probeStateText(id, live)}")
    }

    private fun diagnosticsCard(scan: JSONObject, deviceCount: Int) {
        val card = column().apply {
            background = panel(Color.WHITE, 16)
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        content.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        val heading = label(card, "Scan diagnostics", 15, ink, bold = true)
        heading.isAccessibilityHeading = true
        val diagnostics = ScanDiagnostics.fromScan(scan)
        if (diagnostics == null) {
            label(card, "Diagnostics not recorded (saved by an older version).", 13, muted)
            return
        }
        val warnings = ScanDiagnostics.scanWarnings(scan)
        if (warnings.isNotEmpty()) {
            val warningView = label(card, warnings.first(), 13, warning)
            warningView.setLineSpacing(dp(2).toFloat(), 1f)
            label(card, "Details in History.", 13, muted)
        } else {
            val probesDone = diagnostics.probes.count { it.state == ProbePhase.DONE }
            val seconds = (diagnostics.durationMs + 500L) / 1000L
            val deviceWord = if (deviceCount == 1) "device" else "devices"
            val summaryView = label(
                card,
                "All $probesDone probes answered · $deviceCount $deviceWord · ${seconds}s. Details in History.",
                13,
                ink
            )
            summaryView.setLineSpacing(dp(2).toFloat(), 1f)
        }
    }

    /** Four clickable cards: visible, new, returned and no longer seen. */
    private fun stats(rows: List<ResultRow>) {
        val states = listOf("Visible", "New", "Returned", "Not seen")
        states.chunked(2).forEach { pair ->
            val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            content.addView(line, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

            pair.forEachIndexed { position, state ->
                val count = rows.count {
                    if (state == "Visible") it.status != "Not seen" else it.status == state
                }
                val card = column().apply {
                    background = panel(if (state == "Visible") lime else Color.WHITE, 16)
                    setPadding(dp(14), dp(10), dp(14), dp(10))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { showDeviceFilter(state) }
                }
                label(card, count.toString(), 26, ink, bold = true)
                label(card, state, 12, green)
                line.addView(card, LinearLayout.LayoutParams(0, -2, 1f).apply {
                    if (position > 0) leftMargin = dp(8)
                })
            }
        }
    }

    private fun showDeviceFilter(state: String) {
        tab = 1
        index = 0
        base = 1
        query = ""
        filter = state
        render()
    }

    // -------------------------------------------------------------- profiles

    private fun profilesMenu() {
        if (scan != null) return notice("Finish or cancel the scan first.")

        val actions = buildList {
            addAll(profiles.map { it.getString("name") })
            add("Create profile")
            if (profile != null) {
                add("Rename selected profile")
                add("Delete selected profile")
            }
        }
        AlertDialog.Builder(this)
            .setTitle("Network profiles")
            .setItems(actions.toTypedArray()) { _, position ->
                when {
                    position < profiles.size -> selectProfile(position)
                    position == profiles.size -> editProfileName(rename = false)
                    position == profiles.size + 1 -> editProfileName(rename = true)
                    else -> deleteProfile()
                }
            }
            .show()
    }

    private fun selectProfile(position: Int) {
        profile = profiles[position]
        confirmedSession = ""
        go(0)
    }

    private fun editProfileName(rename: Boolean, after: (() -> Unit)? = null) {
        val field = EditText(this).apply {
            setSingleLine()
            setText(if (rename) profile?.getString("name") else radio.name.ifEmpty { "Home" })
            selectAll()
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (rename) "Rename profile" else "New profile")
            .setView(field)
            .setPositiveButton("Save", null)
            .setNegativeButton("Cancel", null)
            .show()

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val name = field.text.toString().trim()
            if (!isValidProfileName(name, rename)) {
                field.error = "Enter a unique name, up to 40 characters."
                return@setOnClickListener
            }
            val updated = if (rename) {
                JSONObject(profile.toString()).put("name", name)
            } else {
                Inventory.create(UUID.randomUUID().toString(), name)
            }
            if (persist(updated)) {
                dialog.dismiss()
                confirmedSession = ""
                go(0)
                after?.invoke()
            }
        }
    }

    private fun isValidProfileName(name: String, rename: Boolean): Boolean {
        if (name.isEmpty() || name.length > 40) return false
        return profiles.none { (!rename || it !== profile) && it.getString("name").equals(name, true) }
    }

    private fun deleteProfile() {
        val current = profile ?: return
        AlertDialog.Builder(this)
            .setTitle("Delete " + current.getString("name") + "?")
            .setMessage("Permanently remove this profile, scans and labels.")
            .setNegativeButton("Keep", null)
            .setPositiveButton("Delete") { _, _ -> performDelete(current) }
            .show()
    }

    private fun performDelete(target: JSONObject) {
        if (db.delete("profiles", "id=?", arrayOf(target.getString("id"))) != 1) return
        profiles.remove(target)
        profile = profiles.firstOrNull()
        confirmedSession = ""
        go(0)
    }

    // ----------------------------------------------------------------- scans

    private fun confirmScan() {
        val current = readRadio()
        val target = profile ?: return editProfileName(rename = false) { confirmScan() }
        if (current.network == null) return notice("Connect to Wi-Fi first.")
        if (confirmedSession == current.session) {
            startScan(current, target)
            return
        }

        AlertDialog.Builder(this)
            .setTitle("Scan this Wi-Fi?")
            .setMessage(
                "Save this scan to " + target.getString("name") +
                    "? Choose a separate profile for each network."
            )
            .setNegativeButton("Cancel", null)
            .setNeutralButton("Profiles") { _, _ -> profilesMenu() }
            .setPositiveButton("Scan") { _, _ ->
                if (readRadio().session == current.session) {
                    confirmedSession = current.session
                    startScan(current, target)
                } else {
                    notice("Wi-Fi changed.")
                }
            }
            .show()
    }

    private fun startScan(current: Radio, target: JSONObject) {
        val network = current.network ?: return
        scanSession = current.session
        scanToken++
        val token = scanToken
        liveProbes = Probe.ALL.associateWith { LiveProbe(ProbePhase.PENDING) }
        sweepProgress = null
        lastAnnounceAt = 0L

        val listener = object : ScanListener {
            override fun onProbeStarted(id: String) {
                handler.post {
                    if (scan == null || token != scanToken) return@post
                    updateProbe(id, LiveProbe(ProbePhase.PROBING))
                }
            }

            override fun onProbeFinished(result: ProbeResult) {
                handler.post {
                    if (scan == null || token != scanToken) return@post
                    val live = if (result.state == ProbePhase.DONE) {
                        LiveProbe(ProbePhase.DONE, result.count)
                    } else {
                        LiveProbe(ProbePhase.SKIPPED, reason = result.reason)
                    }
                    updateProbe(result.id, live)
                }
            }

            override fun onSweepProgress(completed: Int, total: Int) {
                handler.post {
                    if (scan == null || token != scanToken) return@post
                    sweepProgress = completed to total
                    sweepCounterView?.text = sweepCounterText()
                }
            }
        }
        val conditions = ScanConditions(
            hasIpv4 = current.ip.contains('.'),
            captivePortal = current.status == "Sign-in required"
        )
        val discovery = Discovery(this, network, handler, listener, conditions) { items, error, diagnostics ->
            if (token == scanToken) {
                scan = null
                scanToken++
                val sameNetwork = visible && readRadio().session == scanSession
                if (items != null && sameNetwork && profile === target) {
                    val saved = Inventory.append(
                        target,
                        items,
                        System.currentTimeMillis(),
                        current.signal,
                        current.frequency,
                        diagnostics
                    )
                    if (persist(saved)) {
                        notice(scanSummary(saved))
                        go(0)
                    }
                } else if (visible) {
                    notice(error ?: "Wi-Fi changed. No scan saved.")
                }
                if (visible) render()
            }
        }
        scan = discovery
        render()
        discovery.start()
    }

    private fun scanSummary(saved: JSONObject): String {
        val count = saved.getJSONArray("scans").getJSONObject(0).getJSONArray("rows").length()
        return when (count) {
            0 -> "Scan saved. No devices answered."
            1 -> "Scan saved · 1 device."
            else -> "Scan saved · $count devices."
        }
    }

    private fun history() {
        val scans = profile?.getJSONArray("scans")?.objects().orEmpty()
        if (scans.isEmpty()) {
            label(content, "No saved scans.")
            return
        }
        scans.forEachIndexed { position, scan ->
            val warnings = ScanDiagnostics.scanWarnings(scan)
            val suffix = if (warnings.isNotEmpty()) " · check" else ""
            val summary = stamp(scan.getLong("at")) + "   ·   " +
                scan.getJSONArray("rows").length() + " visible" + suffix
            button(content, summary) { chooseComparison(scans, position) }
        }
    }

    private fun chooseComparison(scans: List<JSONObject>, selected: Int) {
        val choices = scans.drop(selected + 1).map { stamp(it.getLong("at")) } + "No comparison"
        AlertDialog.Builder(this)
            .setTitle("Compare with")
            .setItems(choices.toTypedArray()) { _, choice ->
                index = selected
                base = selected + 1 + choice
                tab = 1
                query = ""
                filter = "All"
                render()
            }
            .setNeutralButton("Diagnostics") { _, _ -> showScanDiagnostics(scans[selected]) }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showScanDiagnostics(scan: JSONObject) {
        val view = column().apply { setPadding(dp(22), dp(18), dp(22), dp(8)) }
        val heading = TextView(this).apply {
            text = "Scan diagnostics"
            textSize = 22f
            setTextColor(ink)
            setTypeface(null, Typeface.BOLD)
            isAccessibilityHeading = true
        }
        view.addView(heading)
        view.addView(TextView(this).apply {
            text = stamp(scan.getLong("at"))
            textSize = 13f
            setTextColor(muted)
            setPadding(0, dp(3), 0, 0)
        })

        val diagnostics = ScanDiagnostics.fromScan(scan)
        if (diagnostics == null) {
            view.addView(TextView(this).apply {
                text = "Diagnostics not recorded (saved by an older version)."
                textSize = 13f
                setTextColor(muted)
                setPadding(0, dp(14), 0, dp(6))
            })
        } else {
            val card = column().apply {
                background = panel(cardTint, 16)
                setPadding(dp(14), dp(7), dp(14), dp(7))
            }
            view.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })
            for (id in Probe.ALL) {
                val result = diagnostics.probe(id) ?: continue
                detailRow(card, Probe.shortTitle(id), result.summary())
            }
            val rowCount = scan.optJSONArray("rows")?.length() ?: 0
            val warnings = ScanDiagnostics.scanWarnings(scan).ifEmpty {
                diagnostics.warnings(rowCount)
            }
            detailRow(card, "Warnings", warnings.joinToString("\n").ifEmpty { "None" })
        }

        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        view.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(18) })
        lateinit var dialog: AlertDialog
        dialogButton(actions, "Close", accent = true) { dialog.dismiss() }
        dialog = AlertDialog.Builder(this).setView(view).create()
        styleDialog(dialog)
    }

    // --------------------------------------------------------------- devices

    private fun devices() {
        val current = profile
        if (current == null) {
            label(content, "Select a profile first.")
            return
        }
        val selected = current.getJSONArray("scans").optJSONObject(index)
        if (selected == null) {
            label(content, "No saved scans.")
            return
        }
        label(content, stamp(selected.getLong("at")))

        val search = EditText(this).apply {
            hint = "Search name or IP"
            setSingleLine()
            setText(query)
            setTextSize(15f)
            setTextColor(ink)
            setHintTextColor(muted)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = pill(Color.WHITE)
        }
        content.addView(search, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })

        val filters = listOf("All", "Visible", "New", "Returned", "Not seen", "Unconfirmed")
        button(content, "Filter · $filter", accent = filter != "All") {
            AlertDialog.Builder(this)
                .setItems(filters.toTypedArray()) { _, choice ->
                    filter = filters[choice]
                    render()
                }
                .show()
        }

        val list = column()
        content.addView(list)
        val rows = Inventory.compare(current, index, base)

        fun rebuild() = fillDeviceList(list, rows, current)
        search.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(text: Editable?) {
                query = text.toString()
                rebuild()
            }

            override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) {}
        })
        rebuild()
    }

    private fun fillDeviceList(list: LinearLayout, rows: List<ResultRow>, profileJson: JSONObject) {
        list.removeAllViews()
        for (result in rows) {
            val row = result.data
            val device = profileJson.getJSONObject("devices").getJSONObject(row.getString("id"))
            val name = device.optString("label").ifEmpty { row.getString("name") }
            val ip = row.optString("ip")
            if (!matchesFilter(result) || !matchesQuery(name, row.getString("name"), ip)) continue

            val kind = device.optString("icon").ifEmpty { row.optString("kind") }
            deviceRow(list, name, ip, icons[kind] ?: "◇", result.status, Evidence.ofRow(row)) {
                detail(profileJson, result)
            }
        }
        if (list.childCount == 0) label(list, "No matching devices.")
    }

    private fun matchesFilter(result: ResultRow): Boolean =
        Evidence.matchesFilter(result, filter)

    private fun matchesQuery(vararg values: String): Boolean =
        values.any { it.contains(query, ignoreCase = true) }

    private fun detail(profileJson: JSONObject, result: ResultRow) {
        val row = result.data
        val id = row.getString("id")
        val device = profileJson.getJSONObject("devices").getJSONObject(id)
        val name = device.optString("label").ifEmpty { row.getString("name") }
        val advertised = row.optString("name")
        val ip = row.optString("ip")
        val kind = device.optString("icon").ifEmpty { row.optString("kind") }
        val mac = WakeOnLan.normalizeMac(device.optString("mac")).orEmpty()
        val identity = DeviceIdentity.fromJson(device).fillMissing(DeviceIdentity.fromJson(row))
        val timeline = deviceTimeline(profileJson, id)

        val view = column().apply { setPadding(dp(22), dp(18), dp(22), dp(8)) }
        view.addView(detailHeader(name, ip, kind, result.status))

        val types = row.optJSONArray("types")
            ?.let { array -> (0 until array.length()).map { array.optString(it) } }
            .orEmpty()
        val sources = row.optJSONArray("sources")
            ?.let { array -> (0 until array.length()).map { array.optString(it) } }
            ?.filter { it.isNotEmpty() }
            .orEmpty()
        val services = types.filterNot { it.startsWith("_host") || it.startsWith("_ssdp") }

        val card = column().apply {
            background = panel(cardTint, 16)
            setPadding(dp(14), dp(7), dp(14), dp(7))
        }
        view.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) })

        if (advertised.isNotEmpty() && advertised != name) detailRow(card, "Advertised name", advertised)
        if (kind.isNotEmpty()) detailRow(card, "Type", kind)
        val vendor = device.optString("vendor")
        if (vendor.isNotEmpty()) detailRow(card, "Vendor", vendor)
        detailRow(card, "Source", sources.joinToString(", ").ifEmpty { "Not recorded" })
        val evidence = Evidence.ofRow(row)
        detailRow(card, "Evidence", Evidence.description(evidence))
        val lastConfirmed = device.optLong("lastConfirmedAt", 0L)
        detailRow(
            card,
            "Last confirmed live",
            if (lastConfirmed > 0L) stamp(lastConfirmed) else "Never directly confirmed"
        )
        if (evidence == Evidence.UNCONFIRMED) {
            card.addView(TextView(this).apply {
                text = "Listed from router records only. It may still be online behind a firewall."
                textSize = 13f
                setTextColor(muted)
                setLineSpacing(dp(2).toFloat(), 1f)
                setPadding(0, 0, 0, dp(6))
            })
        }
        detailRow(card, "Services", services.joinToString(", ").replace("\"", "").ifEmpty { "—" })
        detailRow(card, "First seen", stamp(device.getLong("first")))
        detailRow(card, "Last seen", stamp(device.getLong("last")))
        detailRow(card, "Availability", timeline.availabilityText())
        if (result.previousIp.isNotEmpty()) detailRow(card, "Previous IP", result.previousIp)
        detailRow(card, "MAC", mac.ifEmpty { "Not known — add in Edit" })

        val note = device.optString("note")
        if (note.isNotEmpty()) detailRow(card, "Notes", note)

        val identityCard = column().apply {
            background = panel(cardTint, 16)
            setPadding(dp(14), dp(7), dp(14), dp(7))
        }
        view.addView(identityCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        identityCard.addView(TextView(this).apply {
            text = "Device identity"
            textSize = 15f
            setTextColor(ink)
            setTypeface(null, Typeface.BOLD)
            isAccessibilityHeading = true
            setPadding(0, dp(2), 0, dp(4))
        })
        if (identity.isEmpty) {
            identityCard.addView(TextView(this).apply {
                text = "No manufacturer or model advertised — some devices share nothing."
                textSize = 13f
                setTextColor(muted)
                setLineSpacing(dp(2).toFloat(), 1f)
                setPadding(0, 0, 0, dp(4))
            })
        } else {
            if (identity.manufacturer.isNotEmpty()) detailRow(identityCard, "Manufacturer", identity.manufacturer)
            if (identity.model.isNotEmpty()) detailRow(identityCard, "Model", identity.model)
            if (identity.modelNumber.isNotEmpty()) detailRow(identityCard, "Model number", identity.modelNumber)
            if (identity.serial.isNotEmpty()) detailRow(identityCard, "Serial", identity.serial)
            if (identity.firmware.isNotEmpty()) detailRow(identityCard, "Firmware/software", identity.firmware)
            if (identity.presentationUrl.isNotEmpty()) {
                val urlView = detailRow(identityCard, "Presentation URL", identity.presentationUrl)
                urlView.maxLines = 1
                urlView.ellipsize = TextUtils.TruncateAt.END
                urlView.minimumHeight = dp(48)
                urlView.gravity = Gravity.CENTER_VERTICAL
                urlView.isClickable = true
                urlView.isFocusable = true
                urlView.contentDescription = "Presentation URL, ${identity.presentationUrl}"
                urlView.setOnClickListener { openWebInterface(ip, identity.presentationUrl) }
            }
        }

        val historyButton = button(view, "View history") {
            showHistory(profileJson, id, name)
        }
        historyButton.contentDescription = "View presence history for $name"

        label(view, "Quick actions", 13, green, bold = true).apply {
            setPadding(0, dp(12), 0, dp(4))
        }
        val canCopyIp = ip.isNotEmpty()
        val canUseMac = mac.isNotEmpty()
        val canOpenWeb = identity.presentationUrl.isNotEmpty() || canCopyIp
        val grid = column()
        view.addView(grid, LinearLayout.LayoutParams(-1, -2))
        val firstRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val secondRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        grid.addView(firstRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        grid.addView(secondRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        dialogButton(
            firstRow,
            "Copy IP",
            accent = false,
            enabled = canCopyIp,
            description = if (canCopyIp) "Copy IP address" else "Copy IP, unavailable (no IP address)"
        ) { copyText("IP address", ip, "IP copied.") }
        dialogButton(
            firstRow,
            "Copy MAC",
            accent = false,
            enabled = canUseMac,
            description = if (canUseMac) "Copy MAC address" else "Copy MAC, unavailable (no valid MAC)"
        ) { copyText("MAC address", mac, "MAC copied.") }
        dialogButton(
            secondRow,
            "Open web",
            accent = false,
            enabled = canOpenWeb,
            description = if (canOpenWeb) "Open web interface" else "Open web, unavailable (no web address)"
        ) { openWebInterface(ip, identity.presentationUrl) }
        dialogButton(
            secondRow,
            "Wake on LAN",
            accent = false,
            enabled = canUseMac,
            description = if (canUseMac) {
                "Send Wake-on-LAN packet to $mac"
            } else {
                "Wake on LAN, unavailable (no valid MAC)"
            }
        ) { sendWake(mac) }

        val helperText = buildList {
            if (!canCopyIp) add("No IP address to copy.")
            if (!canUseMac) add("Add a MAC in Edit to enable Wake on LAN.")
            if (!canOpenWeb) add("No presentation URL or IP for Open web.")
        }.joinToString(" ")
        if (helperText.isNotEmpty()) {
            view.addView(TextView(this).apply {
                text = helperText
                textSize = 13f
                setTextColor(muted)
                setLineSpacing(dp(2).toFloat(), 1f)
                setPadding(0, dp(6), 0, 0)
            })
        }

        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        view.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(18) })
        lateinit var dialog: AlertDialog
        dialogButton(actions, "Edit", accent = true) {
            dialog.dismiss()
            editDevice(profileJson, id)
        }
        dialogButton(actions, "Close", accent = false) { dialog.dismiss() }

        val scroll = ScrollView(this).apply { addView(view) }
        dialog = AlertDialog.Builder(this).setView(scroll).create()
        styleDialog(dialog)
    }

    private fun showHistory(profileJson: JSONObject, deviceId: String, deviceName: String) {
        val timeline = deviceTimeline(profileJson, deviceId)
        val view = column().apply { setPadding(dp(22), dp(18), dp(22), dp(8)) }
        view.addView(TextView(this).apply {
            text = "Presence history"
            textSize = 22f
            setTextColor(ink)
            setTypeface(null, Typeface.BOLD)
            isAccessibilityHeading = true
        })
        view.addView(TextView(this).apply {
            text = deviceName
            textSize = 13f
            setTextColor(muted)
            setPadding(0, dp(3), 0, 0)
        })

        if (timeline.totalScans == 0) {
            view.addView(TextView(this).apply {
                text = "No history yet — run a scan first."
                textSize = 13f
                setTextColor(muted)
                setPadding(0, dp(14), 0, dp(6))
            })
        } else {
            val (badgeColor, badgeTextColor) = statusPalette(timeline.availabilityStatus())
            val summaryCard = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = panel(cardTint, 16)
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            view.addView(summaryCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })
            summaryCard.addView(badge("${timeline.availability}%", badgeColor, badgeTextColor))
            val first = timeline.firstSeenAt?.let { stamp(it) } ?: "—"
            val last = timeline.lastSeenAt?.let { stamp(it) } ?: "—"
            val summary = TextView(this).apply {
                text = "Seen ${timeline.seenScans} of ${timeline.totalScans} scans · " +
                    "${timeline.availability}% · $first → $last"
                textSize = 13f
                setTextColor(ink)
                setLineSpacing(dp(2).toFloat(), 1f)
                setPadding(dp(10), 0, 0, 0)
            }
            summaryCard.addView(summary, LinearLayout.LayoutParams(0, -2, 1f))

            if (timeline.hasMissedScans) {
                view.addView(TextView(this).apply {
                    text = "Not seen means missed by this scan, not proof the device is off."
                    textSize = 13f
                    setTextColor(muted)
                    setLineSpacing(dp(2).toFloat(), 1f)
                    setPadding(0, dp(10), 0, 0)
                })
            }
            if (timeline.singleScan) {
                view.addView(TextView(this).apply {
                    text = "Only one scan retained — the timeline appears after the next scan."
                    textSize = 13f
                    setTextColor(muted)
                    setLineSpacing(dp(2).toFloat(), 1f)
                    setPadding(0, dp(8), 0, 0)
                })
            }

            val list = column()
            view.addView(list, LinearLayout.LayoutParams(-1, -2))
            for (entry in timeline.entries) {
                val (statusColor, statusTextColor) = statusPalette(entry.status)
                val whenText = stamp(entry.at)
                val ipText = entry.ip.ifEmpty { "—" }
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(10), dp(10), dp(10), dp(10))
                    background = panel(cardTint, 14)
                    isFocusable = true
                }
                row.addView(badge(entry.status, statusColor, statusTextColor))
                val texts = column().apply { setPadding(dp(10), 0, 0, 0) }
                texts.addView(TextView(this).apply {
                    text = whenText
                    textSize = 13f
                    setTextColor(muted)
                })
                texts.addView(TextView(this).apply {
                    text = ipText
                    textSize = 14f
                    setTextColor(if (entry.present) ink else muted)
                    setPadding(0, dp(2), 0, 0)
                })
                if (entry.previousIp.isNotEmpty()) {
                    texts.addView(TextView(this).apply {
                        text = "was ${entry.previousIp}"
                        textSize = 13f
                        setTextColor(muted)
                        setPadding(0, dp(2), 0, 0)
                    })
                }
                row.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
                val description = buildString {
                    append(entry.status)
                    append(", ")
                    append(whenText)
                    append(", ")
                    append(if (entry.ip.isEmpty()) "no address" else entry.ip)
                    if (entry.previousIp.isNotEmpty()) {
                        append(", was ")
                        append(entry.previousIp)
                    }
                }
                row.contentDescription = description
                list.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            }
        }

        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        view.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(18) })
        lateinit var dialog: AlertDialog
        dialogButton(actions, "Close", accent = true) { dialog.dismiss() }
        val scroll = ScrollView(this).apply { addView(view) }
        dialog = AlertDialog.Builder(this).setView(scroll).create()
        styleDialog(dialog)
    }

    private fun copyText(label: String, value: String, success: String) {
        if (value.isEmpty()) {
            notice("Could not copy — try again.")
            return
        }
        try {
            val manager = getSystemService(ClipboardManager::class.java)
            if (manager == null) {
                notice("Could not copy — try again.")
                return
            }
            manager.setPrimaryClip(ClipData.newPlainText(label, value))
            notice(success)
        } catch (e: Exception) {
            notice("Could not copy — try again.")
        }
    }

    private fun openWebInterface(ip: String, presentationUrl: String) {
        val target = presentationUrl.ifEmpty {
            when {
                ip.isEmpty() -> ""
                ip.contains(':') && !ip.startsWith("[") -> "http://[$ip]"
                else -> "http://$ip"
            }
        }
        if (target.isEmpty()) {
            notice("No web address available.")
            return
        }
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(target)))
        } catch (e: ActivityNotFoundException) {
            notice("No browser available.")
        } catch (e: Exception) {
            notice("No browser available.")
        }
    }

    private fun sendWake(mac: String) {
        val packet = WakeOnLan.magicPacket(mac)
        if (packet == null) {
            notice("Enter a valid MAC like AA:BB:CC:DD:EE:FF.")
            return
        }
        val current = readRadio()
        val network = current.network
        if (network == null || !visible) {
            notice("Could not send — check Wi-Fi connection.")
            return
        }
        val link = connectivity.getLinkProperties(network)
        Thread({
            val sent = WakeSender.send(
                packet,
                network,
                link,
                onOpen = { socket -> wakeSockets += socket },
                onClose = { socket -> wakeSockets -= socket }
            )
            handler.post {
                if (!visible) return@post
                notice(
                    if (sent) {
                        "Wake packet sent — delivery is not confirmable."
                    } else {
                        "Could not send — check Wi-Fi connection."
                    }
                )
            }
        }, "lanblik-wol").apply {
            isDaemon = true
            start()
        }
    }

    private fun detailHeader(name: String, ip: String, kind: String, status: String): LinearLayout {
        val (badgeColor, badgeText) = statusPalette(status)
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = icons[kind] ?: "◇"
            textSize = 26f
            setTextColor(ink)
            gravity = Gravity.CENTER
            background = panel(lime, 18)
        }, LinearLayout.LayoutParams(dp(56), dp(56)))

        val titles = column().apply { setPadding(dp(14), 0, dp(8), 0) }
        titles.addView(TextView(this).apply {
            text = name
            textSize = 21f
            setTextColor(ink)
            setTypeface(null, Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        })
        titles.addView(TextView(this).apply {
            text = ip.ifEmpty { "Address unavailable" }
            textSize = 14f
            setTextColor(muted)
            setPadding(0, dp(3), 0, 0)
        })
        header.addView(titles, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(badge(status, badgeColor, badgeText))
        return header
    }

    private fun editDevice(profileJson: JSONObject, id: String) {
        val updated = JSONObject(profileJson.toString())
        val device = updated.getJSONObject("devices").getJSONObject(id)

        val view = column().apply { setPadding(dp(22), dp(18), dp(22), dp(8)) }
        view.addView(TextView(this).apply {
            text = "Edit device"
            textSize = 22f
            setTextColor(ink)
            setTypeface(null, Typeface.BOLD)
        })
        view.addView(TextView(this).apply {
            text = "Changes are stored on this phone."
            textSize = 13f
            setTextColor(muted)
            setPadding(0, dp(3), 0, 0)
        })

        fun caption(value: String) {
            view.addView(TextView(this).apply {
                text = value
                textSize = 12f
                setTextColor(green)
                setTypeface(null, Typeface.BOLD)
                setPadding(0, dp(14), 0, dp(4))
            })
        }

        caption("Custom name")
        val name = EditText(this).apply {
            hint = "For example, Living room TV"
            setSingleLine()
            setText(device.optString("label"))
            setTextSize(15f)
        }
        view.addView(name, LinearLayout.LayoutParams(-1, -2))

        caption("Icon")
        val options = listOf("Automatic") + icons.keys
        val type = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                options
            )
            setSelection(options.indexOf(device.optString("icon")).coerceAtLeast(0))
        }
        view.addView(type, LinearLayout.LayoutParams(-1, -2))

        caption("Notes")
        val note = EditText(this).apply {
            hint = "Optional notes"
            setText(device.optString("note"))
            setTextSize(15f)
            setSingleLine(false)
            minLines = 2
        }
        view.addView(note, LinearLayout.LayoutParams(-1, -2))

        caption("MAC address")
        val mac = EditText(this).apply {
            hint = "AA:BB:CC:DD:EE:FF"
            setText(device.optString("mac"))
            setTextSize(15f)
            setSingleLine()
        }
        view.addView(mac, LinearLayout.LayoutParams(-1, -2))

        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        view.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(18) })
        lateinit var dialog: AlertDialog
        dialogButton(actions, "Cancel", accent = false) { dialog.dismiss() }
        dialogButton(actions, "Save", accent = true) {
            val rawMac = mac.text.toString().trim()
            val normalized = if (rawMac.isEmpty()) "" else WakeOnLan.normalizeMac(rawMac)
            if (normalized == null) {
                notice("Enter a valid MAC like AA:BB:CC:DD:EE:FF.")
                return@dialogButton
            }
            device
                .put("label", name.text.toString().trim().take(60))
                .put("note", note.text.toString().trim().take(300))
                .put("icon", if (type.selectedItemPosition == 0) "" else type.selectedItem.toString())
            if (normalized.isEmpty()) {
                device.remove("mac")
                device.remove("vendor")
            } else {
                device.put("mac", normalized)
                val vendor = Vendor.vendorOf(normalized)
                if (vendor != null) device.put("vendor", vendor) else device.remove("vendor")
            }
            if (persist(updated)) {
                dialog.dismiss()
                render()
            }
        }

        dialog = AlertDialog.Builder(this).setView(view).create()
        styleDialog(dialog)
    }

    private fun wifiScreen() {
        val rows = listOf(
            "Network" to radio.name,
            "Status" to radio.status,
            "Band" to radio.band,
            "Signal" to radio.signal?.let { "$it dBm" },
            "Frequency" to radio.frequency?.let { "$it MHz" },
            "Link speed" to radio.speed?.let { "$it Mbps" },
            "This phone" to radio.ip,
            "Gateway" to radio.gateway,
            "DNS" to radio.dns
        )
        val card = column().apply {
            background = panel(Color.WHITE, 16)
            setPadding(dp(16), dp(6), dp(16), dp(8))
        }
        content.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        rows.forEach { (title, value) ->
            label(card, title, 13, green, bold = true)
            label(card, value.orEmpty().ifEmpty { "Unavailable" }, 17)
        }

        if (radio.name.isEmpty() &&
            checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
        ) {
            button(content, "Allow Wi-Fi name access") {
                requestPermissions(
                    arrayOf(
                        Manifest.permission.ACCESS_COARSE_LOCATION,
                        Manifest.permission.ACCESS_FINE_LOCATION
                    ),
                    1
                )
            }
        }
        button(content, "Open Wi-Fi settings") { startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) }
    }

    // ------------------------------------------------------------ navigation

    private fun go(newTab: Int) {
        tab = newTab
        index = 0
        base = 1
        filter = "All"
        query = ""
        render()
    }

    private fun navItem(parent: LinearLayout, title: String, glyph: String, position: Int) {
        val active = tab == position
        val item = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(2), dp(8), dp(2), dp(6))
            isClickable = true
            isFocusable = true
            background = RippleDrawable(
                ColorStateList.valueOf(if (active) Color.argb(30, 16, 36, 46) else Color.argb(40, 255, 255, 255)),
                panel(if (active) lime else Color.TRANSPARENT, 18),
                null
            )
            setOnClickListener { if (!active) go(position) }
        }

        val foreground = if (active) ink else navIdle
        val icon = TextView(this).apply {
            text = glyph
            textSize = 19f
            setTextColor(foreground)
            gravity = Gravity.CENTER
            includeFontPadding = false
        }
        val caption = TextView(this).apply {
            text = title
            textSize = 11f
            setTextColor(foreground)
            gravity = Gravity.CENTER
            includeFontPadding = false
            setPadding(0, dp(3), 0, 0)
            if (active) setTypeface(null, Typeface.BOLD)
        }
        item.addView(icon, LinearLayout.LayoutParams(-1, -2))
        item.addView(caption, LinearLayout.LayoutParams(-1, -2))
        parent.addView(item, LinearLayout.LayoutParams(0, -2, 1f).apply {
            if (position > 0) leftMargin = dp(4)
        })
    }

    // ------------------------------------------------------------- utilities

    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun panel(color: Int, radius: Int = 16) = GradientDrawable().apply {
        cornerRadius = dp(radius).toFloat()
        setColor(color)
    }

    private fun pill(color: Int) = GradientDrawable().apply {
        cornerRadius = dp(14).toFloat()
        setColor(color)
        if (color == Color.WHITE) setStroke(dp(1), outline)
    }

    private fun label(
        parent: LinearLayout,
        value: String,
        size: Int = 15,
        color: Int = ink,
        bold: Boolean = false
    ): TextView {
        val view = TextView(this).apply {
            text = value
            textSize = size.toFloat()
            setTextColor(color)
            if (bold) setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(5), 0, dp(5))
        }
        parent.addView(view)
        return view
    }

    private fun button(parent: LinearLayout, title: String, accent: Boolean = false, action: () -> Unit): TextView {
        val view = TextView(this).apply {
            text = title
            textSize = 15f
            setTextColor(ink)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            gravity = Gravity.CENTER_VERTICAL
            setLineSpacing(dp(3).toFloat(), 1f)
            isClickable = true
            isFocusable = true
            minimumHeight = dp(48)
            background = RippleDrawable(
                ColorStateList.valueOf(Color.argb(30, 16, 36, 46)),
                pill(if (accent) lime else Color.WHITE),
                null
            )
            setOnClickListener { action() }
        }
        parent.addView(view, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(7) })
        return view
    }

    private fun statusPalette(status: String): Pair<Int, Int> = when (status) {
        "New" -> lime to ink
        "Returned" -> returnedBadge to returnedText
        "Not seen" -> absentBadge to absentText
        else -> seenBadge to green
    }

    private fun evidencePalette(evidence: String): Pair<Int, Int> = when (evidence) {
        Evidence.CONFIRMED -> seenBadge to green
        Evidence.UNCONFIRMED -> returnedBadge to returnedText
        else -> absentBadge to absentText
    }

    private fun deviceRow(
        parent: LinearLayout,
        name: String,
        ip: String,
        glyph: String,
        status: String,
        evidence: String,
        action: () -> Unit
    ) {
        val (badgeColor, badgeText) = statusPalette(status)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = RippleDrawable(
                ColorStateList.valueOf(Color.argb(24, 16, 36, 46)),
                pill(Color.WHITE),
                null
            )
            isClickable = true
            isFocusable = true
            setOnClickListener { action() }
        }

        row.addView(TextView(this).apply {
            text = glyph
            textSize = 22f
            setTextColor(ink)
            gravity = Gravity.CENTER
            background = panel(lime, 14)
        }, LinearLayout.LayoutParams(dp(44), dp(44)))

        val titles = column().apply { setPadding(dp(12), 0, dp(8), 0) }
        titles.addView(TextView(this).apply {
            text = name
            textSize = 16f
            setTextColor(ink)
            setTypeface(null, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        titles.addView(TextView(this).apply {
            text = ip.ifEmpty { "Address unavailable" }
            textSize = 13f
            setTextColor(muted)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, 0)
        })
        row.addView(titles, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(badge(status, badgeColor, badgeText))
        val (evidenceColor, evidenceTextColor) = evidencePalette(evidence)
        row.addView(
            badge(evidence, evidenceColor, evidenceTextColor),
            LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(4) }
        )
        row.contentDescription = "$name, ${ip.ifEmpty { "address unavailable" }}, $status, evidence $evidence"

        parent.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
    }

    private fun badge(text: String, backgroundColor: Int, textColor: Int): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 10f
            setTextColor(textColor)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(9), dp(5), dp(9), dp(5))
            background = panel(backgroundColor, 20)
        }

    private fun dialogButton(
        parent: LinearLayout,
        title: String,
        accent: Boolean,
        enabled: Boolean = true,
        description: String? = null,
        action: () -> Unit
    ): TextView {
        val view = TextView(this).apply {
            text = title
            textSize = 15f
            setTextColor(ink)
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = RippleDrawable(
                ColorStateList.valueOf(Color.argb(30, 16, 36, 46)),
                pill(if (accent) lime else Color.WHITE),
                null
            )
            isEnabled = enabled
            isClickable = enabled
            isFocusable = true
            alpha = if (enabled) 1f else 0.45f
            minimumHeight = dp(48)
            contentDescription = description ?: title
            if (enabled) setOnClickListener { action() }
        }
        parent.addView(view, LinearLayout.LayoutParams(0, -2, 1f).apply {
            if (parent.childCount > 0) leftMargin = dp(8)
        })
        return view
    }

    private fun styleDialog(dialog: AlertDialog) {
        dialog.setOnShowListener {
            dialog.window?.let { window ->
                window.setBackgroundDrawable(panel(Color.WHITE, 24))
                val width = minOf(resources.displayMetrics.widthPixels - dp(32), dp(460))
                    .coerceAtLeast(dp(280))
                window.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
                window.setDimAmount(0.45f)
            }
        }
        dialog.show()
    }

    private fun detailRow(parent: LinearLayout, key: String, value: String): TextView {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(7), 0, dp(7))
        }
        row.addView(TextView(this).apply {
            text = key
            textSize = 12f
            setTextColor(green)
            setTypeface(null, Typeface.BOLD)
        }, LinearLayout.LayoutParams(dp(108), -2))
        val valueView = TextView(this).apply {
            text = value
            textSize = 14f
            setTextColor(ink)
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        row.addView(valueView, LinearLayout.LayoutParams(0, -2, 1f))
        parent.addView(row)
        return valueView
    }

    private fun persist(updated: JSONObject): Boolean = try {
        val values = ContentValues().apply {
            put("id", updated.getString("id"))
            put("body", updated.toString())
        }
        check(db.insertWithOnConflict("profiles", null, values, SQLiteDatabase.CONFLICT_REPLACE) != -1L)

        val id = updated.getString("id")
        profiles.removeAll { it.getString("id") == id }
        profiles.add(0, updated)
        profile = updated
        true
    } catch (e: Exception) {
        notice("Could not save your changes.")
        false
    }

    private fun notice(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    private fun stamp(at: Long) =
        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM).format(Date(at))

    private companion object {
        /** How often the Wi-Fi card refreshes while the app is visible. */
        const val RADIO_REFRESH_MS = 2_000L

        /** Minimum gap between TalkBack probe state announcements. */
        const val ANNOUNCE_INTERVAL_MS = 1_000L
    }
}
