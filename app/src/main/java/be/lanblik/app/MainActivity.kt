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
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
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

    private var quarantinedCount = 0
    private var selectedQuarantined = false
    private var pendingExport: PendingExport? = null
    private var importInProgress = false

    private data class PendingExport(
        val content: ByteArray,
        val mime: String,
        val success: String
    )

    private data class ExportRequest(
        val title: String,
        val subject: String,
        val contents: String,
        val fileName: String,
        val mime: String,
        val success: String,
        val produce: () -> String
    )

    private data class MenuAction(val label: String, val action: () -> Unit)

    /** 0 = Overview, 1 = Devices, 2 = History, 3 = Wi-Fi. */
    private var tab = 0
    private var index = 0
    private var base = 1
    private var baseManual = false
    private var query = ""
    private var filter = "All"

    private data class WatchNotice(val profileId: String, val changes: WatchChanges)
    private var watchNotice: WatchNotice? = null
    private var portProbe: PortProbe? = null
    private var portDialog: AlertDialog? = null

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

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQUEST_EXPORT -> {
                val pending = pendingExport
                pendingExport = null
                if (resultCode != RESULT_OK || pending == null) return
                val uri = data?.data ?: return
                writeExport(uri, pending)
            }
            REQUEST_IMPORT -> {
                if (resultCode != RESULT_OK) return
                val uri = data?.data ?: return
                readImport(uri)
            }
        }
    }

    override fun onStop() {
        visible = false
        handler.removeCallbacks(refresh)
        scan?.cancel()
        portProbe?.cancel()
        portProbe = null
        runCatching { portDialog?.dismiss() }
        portDialog = null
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
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS profile_backups " +
                "(profile_id TEXT PRIMARY KEY, body TEXT NOT NULL, saved_at INTEGER NOT NULL)"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS quarantined_profiles " +
                "(profile_id TEXT PRIMARY KEY, body TEXT NOT NULL, reason TEXT NOT NULL, quarantined_at INTEGER NOT NULL)"
        )
        profiles.clear()
        quarantinedCount = 0
        selectedQuarantined = false
        var firstRow = true
        val now = System.currentTimeMillis()
        db.rawQuery("SELECT id, body FROM profiles ORDER BY rowid DESC", null).use { cursor ->
            while (cursor.moveToNext()) {
                val rowId = cursor.getString(0).orEmpty()
                val body = cursor.getString(1).orEmpty()
                val check = ProfileSafety.parse(body)
                val parsed = check.profile
                if (parsed == null || parsed.optString("id") != rowId) {
                    quarantinedCount++
                    if (firstRow) selectedQuarantined = true
                    quarantineRow(rowId, body, if (parsed == null) "unreadable" else "profile_mismatch", now)
                } else {
                    profiles += parsed
                }
                firstRow = false
            }
        }
        profile = profiles.firstOrNull()
    }

    private fun quarantineRow(profileId: String, body: String, reason: String, now: Long) {
        runCatching {
            val values = ContentValues().apply {
                put("profile_id", profileId)
                put("body", body)
                put("reason", reason)
                put("quarantined_at", now)
            }
            db.insertWithOnConflict("quarantined_profiles", null, values, SQLiteDatabase.CONFLICT_REPLACE)
        }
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
        if (selectedQuarantined) recoveryBanner()
        if (scan != null) scanProgress()
        if (quarantinedCount > 0) attentionCard()

        val current = profile
        if (current == null) {
            if (quarantinedCount > 0 && profiles.isEmpty()) {
                label(content, "No readable profiles are available. You can create a new profile and start scanning again.")
                button(content, "Create profile", accent = true) { editProfileName(rename = false) }
            } else {
                label(content, "Choose a profile to save your first scan.")
            }
            shareSnapshotEntry(hasScan = false)
            return
        }
        val latest = current.optJSONArray("scans")?.optJSONObject(0)
        if (latest == null) {
            label(content, "Your first scan creates a baseline.")
            shareSnapshotEntry(hasScan = false)
            return
        }

        watchBanner(current)
        label(content, "Last scan", 20, ink, bold = true)
        label(content, stamp(latest.optLong("at", 0L)))
        val compareBase = comparisonBase(current, 0)
        stats(Inventory.compare(current, 0, compareBase))
        watchlistCard(current, compareBase)
        baselineCard(current)
        val deviceCount = latest.optJSONArray("rows")?.length() ?: 0
        diagnosticsCard(latest, deviceCount)
        shareSnapshotEntry(hasScan = true)

        if (deviceCount == 0) {
            label(
                content,
                "No devices were found in this scan. Guest Wi-Fi or client isolation can block device-to-device traffic. See Scan diagnostics in History for what each probe reported.",
                13,
                warning
            )
        }
    }

    private fun recoveryBanner() {
        val card = column().apply {
            background = panel(returnedBadge, 16)
            setPadding(dp(14), dp(10), dp(14), dp(4))
        }
        content.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        label(card, "LANblik recovered safely", 15, returnedText, bold = true).isAccessibilityHeading = true
        val countText = if (quarantinedCount == 1) {
            "1 profile could not be read and was set aside."
        } else {
            "$quarantinedCount profiles could not be read and were set aside."
        }
        label(card, countText, 13, ink)
        button(card, "Details") { showQuarantineDetails() }
    }

    private fun attentionCard() {
        val card = column().apply {
            background = panel(Color.WHITE, 16)
            setPadding(dp(14), dp(10), dp(14), dp(6))
        }
        content.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        val title = if (quarantinedCount == 1) "1 profile needs attention" else "$quarantinedCount profiles need attention"
        label(card, title, 15, ink, bold = true).isAccessibilityHeading = true
        val body = if (quarantinedCount == 1) {
            "We could not read this profile. Other profiles and scans are safe. Nothing was deleted."
        } else {
            "We could not read these profiles. Other profiles and scans are safe. Nothing was deleted."
        }
        label(card, body, 13, ink)
        button(card, "Review", accent = true) { showQuarantineDetails() }
    }

    private fun showQuarantineDetails() {
        val view = column().apply { setPadding(dp(22), dp(18), dp(22), dp(8)) }
        view.addView(TextView(this).apply {
            text = "Profile needs attention"
            textSize = 22f
            setTextColor(ink)
            setTypeface(null, Typeface.BOLD)
            isAccessibilityHeading = true
        })
        val countText = if (quarantinedCount == 1) {
            "One stored profile could not be read."
        } else {
            "$quarantinedCount stored profiles could not be read."
        }
        view.addView(TextView(this).apply {
            text = "$countText Each one was kept aside and not deleted. Other profiles and scans loaded normally. " +
                "Backups and exports include only readable profiles, so you can keep using LANblik safely."
            textSize = 14f
            setTextColor(ink)
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, dp(10), 0, 0)
        })
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        view.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(18) })
        lateinit var dialog: AlertDialog
        dialogButton(actions, "Close", accent = true) { dialog.dismiss() }
        val scroll = ScrollView(this).apply { addView(view) }
        dialog = AlertDialog.Builder(this).setView(scroll).create()
        styleDialog(dialog)
    }

    private fun shareSnapshotEntry(hasScan: Boolean) {
        val description = if (hasScan) "Share snapshot" else "Share snapshot, run a scan first"
        button(
            content,
            "Share snapshot",
            accent = false,
            enabled = hasScan,
            description = description
        ) {
            val current = profile ?: return@button
            if (tab == 1) {
                showShareDialog(current, index, base, filter, query)
            } else {
                showShareDialog(current, 0, comparisonBase(current, 0), "All", "")
            }
        }
        if (!hasScan) label(content, "Run a scan first to share a snapshot.", 13, muted)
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
        baseManual = false
        query = ""
        filter = state
        render()
    }

    private fun scansOf(profileJson: JSONObject): List<JSONObject> =
        profileJson.optJSONArray("scans")?.objects().orEmpty()

    private fun comparisonBase(profileJson: JSONObject, scanIndex: Int): Int {
        val scans = scansOf(profileJson)
        if (baseManual) return base
        val baseline = Baseline.defaultBaselineIndex(scans, scanIndex)
        return if (baseline >= 0) baseline else scans.size
    }

    private fun watchBanner(profileJson: JSONObject) {
        val pending = watchNotice ?: return
        if (pending.profileId != profileJson.optString("id") || !pending.changes.hasChanges) return
        val card = column().apply {
            background = panel(returnedBadge, 16)
            setPadding(dp(14), dp(10), dp(14), dp(8))
        }
        content.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        val title = label(card, pending.changes.summary(), 15, returnedText, bold = true)
        title.isAccessibilityHeading = true
        val body = label(card, "Watched device changes since the previous scan.", 13, ink)
        body.setLineSpacing(dp(2).toFloat(), 1f)
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        card.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        dialogButton(actions, "View watched", accent = true, description = "View watched devices") {
            watchNotice = null
            tab = 1
            index = 0
            base = 1
            baseManual = false
            query = ""
            filter = "Watched"
            render()
        }
        dialogButton(actions, "Dismiss", accent = false, description = "Dismiss watch changes") {
            watchNotice = null
            render()
        }
    }

    private fun watchlistCard(profileJson: JSONObject, compareBase: Int) {
        val entries = Watchlist.entries(profileJson, 0, compareBase)
        val card = column().apply {
            background = panel(Color.WHITE, 16)
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        content.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        val heading = label(card, "Watchlist (${entries.size})", 15, ink, bold = true)
        heading.isAccessibilityHeading = true
        if (entries.isEmpty()) {
            val hint = label(card, "No watched devices yet — tap ☆ on a device to pin it here.", 13, muted)
            hint.setLineSpacing(dp(2).toFloat(), 1f)
            return
        }
        for (entry in entries) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(48)
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = RippleDrawable(
                    ColorStateList.valueOf(Color.argb(24, 16, 36, 46)),
                    pill(cardTint),
                    null
                )
                isClickable = true
                isFocusable = true
            }
            row.addView(TextView(this).apply {
                text = icons[entry.kind] ?: "◇"
                textSize = 20f
                setTextColor(ink)
                gravity = Gravity.CENTER
                background = panel(lime, 12)
            }, LinearLayout.LayoutParams(dp(40), dp(40)))
            val titles = column().apply { setPadding(dp(10), 0, dp(8), 0) }
            titles.addView(TextView(this).apply {
                text = entry.name
                textSize = 15f
                setTextColor(ink)
                setTypeface(null, Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            val lastText = if (entry.lastSeenAt > 0L) stamp(entry.lastSeenAt) else ""
            val subtitle = if (entry.present) {
                val ipText = entry.ip.ifEmpty { "Address unavailable" }
                if (lastText.isNotEmpty()) "$ipText · Last seen $lastText" else "$ipText · Last seen unavailable"
            } else {
                if (lastText.isNotEmpty()) "Missing since $lastText" else "Not seen in the latest scan"
            }
            titles.addView(TextView(this).apply {
                text = subtitle
                textSize = 12f
                setTextColor(muted)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(2), 0, 0)
            })
            row.addView(titles, LinearLayout.LayoutParams(0, -2, 1f))
            val (statusColor, statusText) = statusPalette(entry.status)
            row.addView(badge(entry.status, statusColor, statusText))
            val presence = if (entry.present) "present" else "not seen"
            row.contentDescription = "${entry.name}, watched, $presence, ${entry.status}, $subtitle. " +
                "Double tap for details."
            row.setOnClickListener { openWatchDetail(profileJson, entry) }
            card.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        }
    }

    private fun openWatchDetail(profileJson: JSONObject, entry: WatchEntry) {
        val row = lastKnownRow(profileJson, entry.deviceId) ?: JSONObject()
            .put("id", entry.deviceId)
            .put("name", entry.name)
            .put("ip", entry.ip)
            .put("kind", entry.kind)
            .put("types", JSONArray())
            .put("sources", JSONArray())
        detail(profileJson, ResultRow(row, entry.status))
    }

    private fun lastKnownRow(profileJson: JSONObject, deviceId: String): JSONObject? {
        for (scan in scansOf(profileJson)) {
            val rows = scan.optJSONArray("rows") ?: continue
            for (position in 0 until rows.length()) {
                val row = rows.optJSONObject(position) ?: continue
                if (row.optString("id") == deviceId) return row
            }
        }
        return null
    }

    private fun baselineCard(profileJson: JSONObject) {
        val scans = scansOf(profileJson)
        val unexpected = Baseline.unexpectedDevices(profileJson, 0)
        val card = column().apply {
            background = panel(Color.WHITE, 16)
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        content.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        val heading = label(card, "Pinned baseline", 15, ink, bold = true)
        heading.isAccessibilityHeading = true
        if (!unexpected.hasBaseline) {
            val body = label(
                card,
                "No pinned baseline yet — pin a scan in History to compare against a known-good state.",
                13,
                muted
            )
            body.setLineSpacing(dp(2).toFloat(), 1f)
            button(card, "Open History", accent = false) { go(2) }
            return
        }
        val baselineScan = scans.getOrNull(unexpected.baselineIndex)
        val dateText = baselineScan?.let { stamp(it.optLong("at", 0L)) } ?: stamp(unexpected.baselineAt)
        val titleText = if (unexpected.count == 0) {
            "No unexpected devices"
        } else {
            "Unexpected devices: ${unexpected.count}"
        }
        val title = label(card, titleText, 15, ink, bold = true)
        title.contentDescription = "Unexpected devices, ${unexpected.count}, " +
            "compared with pinned baseline from $dateText"
        val note = label(card, "Compared with pinned baseline $dateText.", 13, muted)
        note.setLineSpacing(dp(2).toFloat(), 1f)
        if (unexpected.count > 0) {
            val shown = unexpected.devices.take(4).joinToString(", ") { device ->
                val address = if (device.ip.isNotEmpty()) " (${device.ip})" else ""
                device.name + address
            }
            val more = if (unexpected.count > 4) " and ${unexpected.count - 4} more" else ""
            val names = label(card, shown + more, 13, ink)
            names.setLineSpacing(dp(2).toFloat(), 1f)
        }
        button(
            card,
            "Compare devices",
            accent = unexpected.count > 0,
            description = "Compare latest scan with pinned baseline"
        ) {
            tab = 1
            index = 0
            base = 1
            baseManual = false
            query = ""
            filter = "All"
            render()
        }
    }

    // ------------------------------------------------------- port inspector

    private fun portStatusPalette(status: String): Pair<Int, Int> = when (status) {
        PortStatus.OPEN -> seenBadge to green
        PortStatus.FILTERED -> returnedBadge to returnedText
        else -> absentBadge to absentText
    }

    private fun portResultRow(port: Int, status: String, description: String): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(40)
            setPadding(dp(4), dp(6), dp(14), dp(6))
            isFocusable = true
        }
        row.addView(TextView(this).apply {
            text = PortInspector.rowTitle(port)
            textSize = 14f
            setTextColor(ink)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, -2, 1f))
        val known = status == PortStatus.OPEN || status == PortStatus.CLOSED || status == PortStatus.FILTERED
        val (backgroundColor, textColor) = if (known) {
            portStatusPalette(status)
        } else {
            cardTint to muted
        }
        row.addView(badge(status, backgroundColor, textColor))
        row.contentDescription = description
        return row
    }

    private fun startPortInspection(
        profileJson: JSONObject,
        deviceId: String,
        name: String,
        host: String
    ) {
        if (portProbe != null) {
            notice("An inspection is already running.")
            return
        }
        val current = readRadio()
        val network = current.network
        if (network == null) {
            val message = "Wi-Fi unavailable — connect to Wi-Fi to inspect ports."
            notice(message)
            announce(message)
            return
        }
        if (host.isBlank()) {
            val message = "No IP address for $name — port inspection needs an IPv4 address."
            notice(message)
            announce(message)
            return
        }
        if (!PortInspector.isValidIPv4(host)) {
            val message = "Port inspection works with IPv4 addresses only."
            notice(message)
            announce(message)
            return
        }

        val view = column().apply { setPadding(dp(22), dp(18), dp(22), dp(8)) }
        view.addView(TextView(this).apply {
            text = "Port inspector"
            textSize = 22f
            setTextColor(ink)
            setTypeface(null, Typeface.BOLD)
            isAccessibilityHeading = true
        })
        view.addView(TextView(this).apply {
            text = "$name · $host"
            textSize = 13f
            setTextColor(muted)
            setPadding(0, dp(3), 0, 0)
        })
        view.addView(TextView(this).apply {
            text = "On-demand only — routine scans never probe ports. " +
                "Inspection is local and read-only; nothing is changed on your network."
            textSize = 13f
            setTextColor(muted)
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, dp(8), 0, 0)
        })

        val progress = TextView(this).apply {
            text = "Checking ${PortInspector.PORTS.size} ports on this device…"
            textSize = 14f
            setTextColor(ink)
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(12), 0, dp(4))
        }
        view.addView(progress)
        val list = column()
        view.addView(list, LinearLayout.LayoutParams(-1, -2))

        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        view.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })

        var finished = false
        var activeProbe: PortProbe? = null
        val resultsByPort = mutableMapOf<Int, PortResult>()
        var lastAnnounce = 0L
        lateinit var dialog: AlertDialog

        fun renderRows(done: Boolean) {
            list.removeAllViews()
            if (done) {
                val ordered = PortInspector.PORTS.mapNotNull { resultsByPort[it.port] }
                for ((status, items) in PortInspector.grouped(ordered)) {
                    list.addView(TextView(this).apply {
                        text = "$status (${items.size})"
                        textSize = 13f
                        setTextColor(green)
                        setTypeface(null, Typeface.BOLD)
                        isAccessibilityHeading = true
                        setPadding(0, dp(8), 0, dp(2))
                    })
                    for (result in items) {
                        list.addView(portResultRow(
                            result.port,
                            result.status,
                            PortInspector.contentDescription(result.port, result.status)
                        ))
                    }
                }
                if (ordered.isEmpty()) label(list, "No ports were checked.", 13, muted)
            } else {
                for (spec in PortInspector.PORTS) {
                    val result = resultsByPort[spec.port]
                    val status = result?.status ?: "Checking…"
                    list.addView(portResultRow(
                        spec.port,
                        status,
                        PortInspector.rowTitle(spec.port) + ", " + status.lowercase()
                    ))
                }
            }
        }

        val cancelButton = dialogButton(
            actions,
            "Cancel",
            accent = false,
            description = "Cancel port inspection"
        ) {
            if (finished) {
                dialog.dismiss()
            } else {
                activeProbe?.cancel()
                activeProbe = null
                portProbe = null
                val message = "Inspection cancelled."
                dialog.dismiss()
                notice(message)
                announce(message)
            }
        }

        renderRows(done = false)

        val listener = object : PortProbeListener {
            override fun onPortProgress(completed: Int, total: Int, result: PortResult) {
                if (finished) return
                resultsByPort[result.port] = result
                progress.text = "Checking ports… $completed of $total"
                renderRows(done = false)
                val now = System.currentTimeMillis()
                if (now - lastAnnounce >= ANNOUNCE_INTERVAL_MS) {
                    lastAnnounce = now
                    announce("Port inspection, $completed of $total checked.")
                }
            }

            override fun onPortsFinished(results: List<PortResult>) {
                if (finished) return
                finished = true
                activeProbe = null
                portProbe = null
                resultsByPort.clear()
                for (result in results) resultsByPort[result.port] = result
                val summary = PortInspector.summary(results)
                progress.text = summary
                renderRows(done = true)
                cancelButton.text = "Close"
                cancelButton.contentDescription = "Close port inspection"
                announce(summary)
                val source = profile ?: profileJson
                val updated = PortInspector.merge(source, deviceId, System.currentTimeMillis(), results)
                if (updated != null && persist(updated)) {
                    notice("Inspection saved.")
                    render()
                } else {
                    notice("Could not save inspection result.")
                }
            }
        }

        val scroll = ScrollView(this).apply { addView(view) }
        dialog = AlertDialog.Builder(this).setView(scroll).create()
        dialog.setOnDismissListener {
            activeProbe?.cancel()
            activeProbe = null
            portProbe = null
            if (portDialog === dialog) portDialog = null
        }
        val probe = PortProbe(network, host, handler, listener)
        activeProbe = probe
        portProbe = probe
        portDialog = dialog
        styleDialog(dialog)
        probe.start()
    }

    // -------------------------------------------------------------- profiles

    private fun profilesMenu() {
        if (scan != null) return notice("Finish or cancel the scan first.")

        val actions = mutableListOf<MenuAction>()
        profiles.forEachIndexed { position, entry ->
            actions += MenuAction(entry.optString("name")) { selectProfile(position) }
        }
        actions += MenuAction("Create profile") { editProfileName(rename = false) }
        val current = profile
        if (current != null) {
            val id = current.optString("id")
            val restoreLabel = if (hasBackup(id)) {
                "Restore previous version"
            } else {
                "Restore previous version (no backup yet)"
            }
            actions += MenuAction("Rename selected profile") { editProfileName(rename = true) }
            actions += MenuAction("Delete selected profile") { deleteProfile() }
            actions += MenuAction(restoreLabel) { restorePrevious() }
            actions += MenuAction("Export selected profile") { exportSelectedProfile() }
        }
        if (profiles.isNotEmpty()) actions += MenuAction("Export all profiles") { exportAllProfiles() }
        if (current != null) actions += MenuAction("Export devices as CSV") { exportCsv() }
        actions += MenuAction("Import backup") { importBackup() }

        AlertDialog.Builder(this)
            .setTitle("Network profiles")
            .setItems(actions.map { it.label }.toTypedArray()) { _, position ->
                actions[position].action()
            }
            .show()
    }

    private fun selectProfile(position: Int) {
        profile = profiles.getOrNull(position) ?: return
        confirmedSession = ""
        watchNotice = null
        go(0)
    }

    private fun editProfileName(rename: Boolean, after: (() -> Unit)? = null) {
        val field = EditText(this).apply {
            setSingleLine()
            setText(if (rename) profile?.optString("name").orEmpty() else radio.name.ifEmpty { "Home" })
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
            val existing = profile
            val updated = if (rename && existing != null) {
                JSONObject(existing.toString()).put("name", name)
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
        return profiles.none { (!rename || it !== profile) && it.optString("name").equals(name, true) }
    }

    private fun deleteProfile() {
        val current = profile ?: return
        AlertDialog.Builder(this)
            .setTitle("Delete " + current.optString("name") + "?")
            .setMessage("Permanently remove this profile, scans and labels.")
            .setNegativeButton("Keep", null)
            .setPositiveButton("Delete") { _, _ -> performDelete(current) }
            .show()
    }

    private fun performDelete(target: JSONObject) {
        val id = target.optString("id")
        if (db.delete("profiles", "id=?", arrayOf(id)) != 1) return
        runCatching { db.delete("profile_backups", "profile_id=?", arrayOf(id)) }
        profiles.remove(target)
        profile = profiles.firstOrNull()
        confirmedSession = ""
        watchNotice = null
        go(0)
    }

    // ------------------------------------------------------- profile safety

    private fun hasBackup(profileId: String): Boolean = runCatching {
        db.rawQuery(
            "SELECT 1 FROM profile_backups WHERE profile_id=? LIMIT 1",
            arrayOf(profileId)
        ).use { cursor -> cursor.moveToFirst() }
    }.getOrDefault(false)

    private fun loadBackup(profileId: String): BackupRow? = runCatching {
        db.rawQuery(
            "SELECT body, saved_at FROM profile_backups WHERE profile_id=?",
            arrayOf(profileId)
        ).use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            BackupRow(profileId, cursor.getString(0).orEmpty(), cursor.getLong(1))
        }
    }.getOrNull()

    private fun restorePrevious() {
        if (scan != null) return notice("Finish or cancel the scan first.")
        val current = profile ?: return
        val id = current.optString("id")
        val backup = loadBackup(id)
        if (backup == null) {
            val message = "No backup yet."
            notice(message)
            announce(message)
            return
        }
        val restored = ProfileSafety.parse(backup.body).profile
        if (restored == null || restored.optString("id") != id) {
            val message = "Could not restore — current profile left unchanged."
            notice(message)
            announce(message)
            return
        }
        showRestoreDialog(current, backup, restored)
    }

    private fun showRestoreDialog(current: JSONObject, backup: BackupRow, parsed: JSONObject) {
        val view = column().apply { setPadding(dp(22), dp(18), dp(22), dp(8)) }
        view.addView(TextView(this).apply {
            text = "Restore previous version"
            textSize = 22f
            setTextColor(ink)
            setTypeface(null, Typeface.BOLD)
            isAccessibilityHeading = true
        })
        val dateText = stamp(backup.savedAt)
        val card = column().apply {
            background = panel(cardTint, 16)
            setPadding(dp(14), dp(7), dp(14), dp(7))
        }
        view.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })
        detailRow(card, "Profile", current.optString("name"))
        detailRow(card, "Backup date", dateText)
        detailRow(card, "Scans", (parsed.optJSONArray("scans")?.length() ?: 0).toString())
        view.addView(TextView(this).apply {
            text = "Replace current profile with version from $dateText. Current version is backed up first."
            textSize = 13f
            setTextColor(ink)
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, dp(12), 0, 0)
        })
        val errorView = TextView(this).apply {
            textSize = 13f
            setTextColor(muted)
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, dp(8), 0, 0)
            visibility = View.GONE
        }
        view.addView(errorView)

        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        view.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(18) })
        lateinit var dialog: AlertDialog
        dialogButton(actions, "Cancel", accent = false) { dialog.dismiss() }
        dialogButton(actions, "Restore", accent = true) {
            if (performRestore(current.optString("id"), backup, System.currentTimeMillis())) {
                dialog.dismiss()
                val message = "Previous version restored."
                notice(message)
                announce(message)
                confirmedSession = ""
                render()
            } else {
                val message = "Could not restore — current profile left unchanged."
                errorView.text = message
                errorView.visibility = View.VISIBLE
                notice(message)
                announce(message)
            }
        }
        val scroll = ScrollView(this).apply { addView(view) }
        dialog = AlertDialog.Builder(this).setView(scroll).create()
        styleDialog(dialog)
    }

    private fun performRestore(profileId: String, backup: BackupRow, now: Long): Boolean {
        val currentBody = runCatching {
            db.rawQuery("SELECT body FROM profiles WHERE id=?", arrayOf(profileId)).use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0).orEmpty() else null
            }
        }.getOrNull() ?: return false
        val plan = ProfileBackups.restorePlan(profileId, currentBody, backup.body) ?: return false
        return try {
            db.beginTransaction()
            try {
                if (plan.backupOfCurrent != null && plan.backupOfCurrent != plan.restoredBody) {
                    val backupValues = ContentValues().apply {
                        put("profile_id", profileId)
                        put("body", plan.backupOfCurrent)
                        put("saved_at", now)
                    }
                    check(
                        db.insertWithOnConflict(
                            "profile_backups",
                            null,
                            backupValues,
                            SQLiteDatabase.CONFLICT_REPLACE
                        ) != -1L
                    )
                }
                val values = ContentValues().apply {
                    put("id", profileId)
                    put("body", plan.restoredBody)
                }
                check(db.insertWithOnConflict("profiles", null, values, SQLiteDatabase.CONFLICT_REPLACE) != -1L)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            val restored = plan.restored
            val existing = profiles.indexOfFirst { it.optString("id") == profileId }
            if (existing >= 0) profiles[existing] = restored else profiles.add(0, restored)
            profile = restored
            true
        } catch (e: Exception) {
            false
        }
    }

    // ------------------------------------------------------ export/import

    private fun appVersion(): String = runCatching {
        packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
    }.getOrDefault("").ifEmpty { "0.1.7" }

    private fun fileStamp(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    private fun countLabel(count: Int, singular: String): String =
        if (count == 1) "1 $singular" else "$count ${singular}s"

    private fun exportSelectedProfile() {
        if (scan != null) return notice("Finish or cancel the scan first.")
        val current = profile ?: return
        val devices = current.optJSONObject("devices")?.length() ?: 0
        val scans = current.optJSONArray("scans")?.length() ?: 0
        showExportDialog(ExportRequest(
            title = "Export selected profile",
            subject = current.optString("name"),
            contents = countLabel(devices, "device") + " · " + countLabel(scans, "scan"),
            fileName = "lanblik-profile-" + fileStamp() + ".json",
            mime = BackupFormat.MIME_JSON,
            success = "Backup exported."
        ) {
            BackupFormat.serialize(listOf(current), System.currentTimeMillis(), appVersion())
        })
    }

    private fun exportAllProfiles() {
        if (scan != null) return notice("Finish or cancel the scan first.")
        if (profiles.isEmpty()) return notice("No profiles to export.")
        val devices = profiles.sumOf { it.optJSONObject("devices")?.length() ?: 0 }
        val scans = profiles.sumOf { it.optJSONArray("scans")?.length() ?: 0 }
        showExportDialog(ExportRequest(
            title = "Export all profiles",
            subject = "All profiles (" + profiles.size + ")",
            contents = countLabel(profiles.size, "profile") + " · " +
                countLabel(devices, "device") + " · " + countLabel(scans, "scan"),
            fileName = "lanblik-all-" + fileStamp() + ".json",
            mime = BackupFormat.MIME_JSON,
            success = "Backup exported."
        ) {
            BackupFormat.serialize(profiles, System.currentTimeMillis(), appVersion())
        })
    }

    private fun exportCsv() {
        if (scan != null) return notice("Finish or cancel the scan first.")
        val current = profile ?: return
        val rows = current.optJSONArray("scans")?.optJSONObject(0)?.optJSONArray("rows")?.length() ?: 0
        showExportDialog(ExportRequest(
            title = "Export devices as CSV",
            subject = current.optString("name"),
            contents = countLabel(rows, "device") + " from the latest scan",
            fileName = "lanblik-profile-" + fileStamp() + ".csv",
            mime = BackupFormat.MIME_CSV,
            success = "CSV exported."
        ) {
            InventoryCsv.export(current)
        })
    }

    private fun showExportDialog(request: ExportRequest) {
        val view = column().apply { setPadding(dp(22), dp(18), dp(22), dp(8)) }
        view.addView(TextView(this).apply {
            text = request.title
            textSize = 22f
            setTextColor(ink)
            setTypeface(null, Typeface.BOLD)
            isAccessibilityHeading = true
        })
        view.addView(TextView(this).apply {
            text = "Backup files are plain text and include names, labels, notes, IPs and MACs. Store them privately."
            textSize = 13f
            setTextColor(warning)
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, dp(8), 0, 0)
        })
        val card = column().apply {
            background = panel(cardTint, 16)
            setPadding(dp(14), dp(7), dp(14), dp(7))
        }
        view.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })
        detailRow(card, "Profile", request.subject)
        detailRow(card, "Contents", request.contents)
        detailRow(card, "Date", stamp(System.currentTimeMillis()))

        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        view.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(18) })
        lateinit var dialog: AlertDialog
        dialogButton(actions, "Cancel", accent = false) { dialog.dismiss() }
        dialogButton(actions, "Export", accent = true) {
            val content = runCatching { request.produce() }.getOrNull()
            if (content == null) {
                notice("Could not export.")
                return@dialogButton
            }
            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType(request.mime)
                .putExtra(Intent.EXTRA_TITLE, request.fileName)
            pendingExport = PendingExport(
                content.toByteArray(Charsets.UTF_8),
                request.mime,
                request.success
            )
            try {
                startActivityForResult(intent, REQUEST_EXPORT)
                dialog.dismiss()
            } catch (e: ActivityNotFoundException) {
                pendingExport = null
                notice("No file picker available.")
            } catch (e: Exception) {
                pendingExport = null
                notice("No file picker available.")
            }
        }
        val scroll = ScrollView(this).apply { addView(view) }
        dialog = AlertDialog.Builder(this).setView(scroll).create()
        styleDialog(dialog)
    }

    private fun writeExport(uri: Uri, pending: PendingExport) {
        try {
            val stream = contentResolver.openOutputStream(uri) ?: throw IllegalStateException("No output stream")
            stream.use { it.write(pending.content) }
            notice(pending.success)
            announce(pending.success)
        } catch (e: Exception) {
            notice("Could not export.")
        }
    }

    private fun importBackup() {
        if (scan != null) return notice("Finish or cancel the scan first.")
        if (importInProgress) return
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*")
            .putExtra(
                Intent.EXTRA_MIME_TYPES,
                arrayOf("application/json", "text/plain", "application/octet-stream")
            )
        try {
            startActivityForResult(intent, REQUEST_IMPORT)
        } catch (e: ActivityNotFoundException) {
            notice("No file picker available.")
        } catch (e: Exception) {
            notice("No file picker available.")
        }
    }

    private fun readImport(uri: Uri) {
        if (importInProgress) return
        importInProgress = true
        Thread({
            val result = runCatching { readBackupFile(uri) }
                .getOrElse { BackupParse.Failure(BackupError.MALFORMED, "Not a valid LANblik backup.") }
            handler.post {
                importInProgress = false
                if (isFinishing || isDestroyed) return@post
                handleImportResult(result)
            }
        }, "lanblik-import").apply {
            isDaemon = true
            start()
        }
    }

    private fun readBackupFile(uri: Uri): BackupParse {
        val descriptor = runCatching { contentResolver.openAssetFileDescriptor(uri, "r") }.getOrNull()
        val declared = descriptor?.length ?: -1L
        runCatching { descriptor?.close() }
        if (declared > BackupFormat.MAX_BYTES) {
            return BackupParse.Failure(BackupError.TOO_LARGE, "Backup file is too large (limit 10 MB).")
        }
        val input = contentResolver.openInputStream(uri)
            ?: return BackupParse.Failure(BackupError.MALFORMED, "Not a valid LANblik backup.")
        input.use { stream ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var total = 0
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                total += read
                if (total > BackupFormat.MAX_BYTES) {
                    return BackupParse.Failure(BackupError.TOO_LARGE, "Backup file is too large (limit 10 MB).")
                }
                out.write(buffer, 0, read)
            }
            return BackupFormat.parse(out.toByteArray())
        }
    }

    private fun handleImportResult(result: BackupParse) {
        when (result) {
            is BackupParse.Failure -> {
                AlertDialog.Builder(this)
                    .setTitle("Could not import")
                    .setMessage(result.message + "\n\nNothing was changed.")
                    .setPositiveButton("Close", null)
                    .show()
                notice(result.message)
                announce(result.message)
            }
            is BackupParse.Success -> {
                val plan = runCatching {
                    BackupImport.plan(result.profiles, profiles) { UUID.randomUUID().toString() }
                }.getOrNull()
                if (plan == null) {
                    AlertDialog.Builder(this)
                        .setTitle("Could not import")
                        .setMessage("Not a valid LANblik backup.\n\nNothing was changed.")
                        .setPositiveButton("Close", null)
                        .show()
                    notice("Not a valid LANblik backup.")
                    announce("Not a valid LANblik backup.")
                    return
                }
                showImportSummary(plan)
            }
        }
    }

    private fun showImportSummary(plan: ImportPlan) {
        val view = column().apply { setPadding(dp(22), dp(18), dp(22), dp(8)) }
        view.addView(TextView(this).apply {
            text = "Import backup"
            textSize = 22f
            setTextColor(ink)
            setTypeface(null, Typeface.BOLD)
            isAccessibilityHeading = true
        })
        view.addView(TextView(this).apply {
            text = "Review what will be added. Existing profiles are never deleted or overwritten."
            textSize = 13f
            setTextColor(muted)
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, dp(6), 0, 0)
        })
        val card = column().apply {
            background = panel(cardTint, 16)
            setPadding(dp(14), dp(7), dp(14), dp(7))
        }
        view.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })
        detailRow(card, "Profiles", plan.profileCount.toString())
        detailRow(card, "Devices", plan.deviceCount.toString())
        detailRow(card, "Scans", plan.scanCount.toString())
        if (plan.renamed.isNotEmpty()) {
            view.addView(TextView(this).apply {
                text = "Name collisions"
                textSize = 13f
                setTextColor(green)
                setTypeface(null, Typeface.BOLD)
                setPadding(0, dp(14), 0, dp(2))
            })
            for (change in plan.renamed) {
                view.addView(TextView(this).apply {
                    text = if (change.collided) {
                        change.original + " already exists, will import as " + change.imported + "."
                    } else {
                        change.original + " will import as " + change.imported + "."
                    }
                    textSize = 13f
                    setTextColor(ink)
                    setLineSpacing(dp(2).toFloat(), 1f)
                    setPadding(0, dp(3), 0, 0)
                })
            }
        }
        val note = if (plan.regeneratedIds > 0) {
            "Colliding profile IDs are regenerated so existing profiles stay untouched."
        } else {
            "Existing profiles stay untouched."
        }
        view.addView(TextView(this).apply {
            text = note
            textSize = 13f
            setTextColor(muted)
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, dp(10), 0, 0)
        })

        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        view.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(18) })
        lateinit var dialog: AlertDialog
        dialogButton(actions, "Cancel", accent = false) { dialog.dismiss() }
        dialogButton(actions, "Import", accent = true) {
            if (performImport(plan)) dialog.dismiss()
        }
        val scroll = ScrollView(this).apply { addView(view) }
        dialog = AlertDialog.Builder(this).setView(scroll).create()
        styleDialog(dialog)
    }

    private fun performImport(plan: ImportPlan): Boolean {
        try {
            db.beginTransaction()
            try {
                for (entry in plan.profiles.asReversed()) {
                    val values = ContentValues().apply {
                        put("id", entry.getString("id"))
                        put("body", entry.toString())
                    }
                    check(db.insertOrThrow("profiles", null, values) != -1L)
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        } catch (e: Exception) {
            val message = "Could not import. Nothing was changed."
            notice(message)
            announce(message)
            return false
        }
        profiles.addAll(0, plan.profiles)
        profile = plan.profiles.firstOrNull()
        confirmedSession = ""
        watchNotice = null
        val names = plan.profiles.joinToString(", ") { it.optString("name") }
        val prefix = if (plan.profileCount == 1) {
            "Imported 1 profile"
        } else {
            "Imported " + plan.profileCount + " profiles"
        }
        val message = "$prefix as $names."
        notice(message)
        announce(message)
        go(0)
        return true
    }

    // --------------------------------------------------------------- share

    private fun showShareDialog(
        profileJson: JSONObject,
        scanIndex: Int,
        baseline: Int,
        activeFilter: String,
        activeQuery: String
    ) {
        val scan = profileJson.optJSONArray("scans")?.optJSONObject(scanIndex)
        val scanLabel = scan?.let { stamp(it.optLong("at", 0L)) }.orEmpty()
        val devices = profileJson.optJSONObject("devices")
        val rows = if (scan == null) emptyList() else {
            Inventory.compare(profileJson, scanIndex, baseline).filter { result ->
                val row = result.data
                val device = devices?.optJSONObject(row.optString("id")) ?: JSONObject()
                val name = device.optString("label").ifEmpty { row.optString("name") }
                val ip = row.optString("ip")
                val queryMatch = activeQuery.isEmpty() ||
                    name.contains(activeQuery, ignoreCase = true) ||
                    row.optString("name").contains(activeQuery, ignoreCase = true) ||
                    ip.contains(activeQuery, ignoreCase = true)
                val filterMatch = if (activeFilter == "Watched") {
                    Watchlist.isWatched(device)
                } else {
                    Evidence.matchesFilter(result, activeFilter)
                }
                filterMatch && queryMatch
            }
        }
        var includeIp = false
        var includeMac = false

        val view = column().apply { setPadding(dp(22), dp(18), dp(22), dp(8)) }
        view.addView(TextView(this).apply {
            text = "Share snapshot"
            textSize = 22f
            setTextColor(ink)
            setTypeface(null, Typeface.BOLD)
            isAccessibilityHeading = true
        })
        view.addView(TextView(this).apply {
            text = "Shares a plain-text list of devices you are viewing. IP and MAC are hidden unless you turn them on. Review before sending — text leaves the app."
            textSize = 13f
            setTextColor(muted)
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, dp(6), 0, 0)
        })

        fun toggleRow(title: String): Pair<LinearLayout, TextView> {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(48)
                setPadding(dp(14), dp(8), dp(14), dp(8))
                background = RippleDrawable(
                    ColorStateList.valueOf(Color.argb(30, 16, 36, 46)),
                    pill(Color.WHITE),
                    null
                )
                isClickable = true
                isFocusable = true
            }
            row.addView(TextView(this).apply {
                text = title
                textSize = 15f
                setTextColor(ink)
            }, LinearLayout.LayoutParams(0, -2, 1f))
            val badgeView = badge("Hidden", absentBadge, absentText)
            row.addView(badgeView)
            view.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            return row to badgeView
        }

        val (ipRow, ipBadge) = toggleRow("Include IP")
        val (macRow, macBadge) = toggleRow("Include MAC")

        val preview = TextView(this).apply {
            textSize = 13f
            setTextColor(ink)
            typeface = Typeface.MONOSPACE
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        val previewCard = column().apply {
            background = panel(cardTint, 16)
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        previewCard.addView(preview)
        view.addView(previewCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })

        val helper = TextView(this).apply {
            textSize = 13f
            setTextColor(muted)
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, dp(8), 0, 0)
            visibility = View.GONE
        }
        view.addView(helper)

        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        view.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(18) })
        lateinit var dialog: AlertDialog
        dialogButton(actions, "Cancel", accent = false) { dialog.dismiss() }
        val shareButton = dialogButton(actions, "Share", accent = true, description = "Share snapshot") {
            val result = DeviceSnapshot.build(
                profileJson.optString("name"),
                scanLabel,
                devices,
                rows,
                SnapshotOptions(includeIp, includeMac),
                hasScan = scan != null
            )
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "LANblik snapshot")
                putExtra(Intent.EXTRA_TEXT, result.text)
            }
            dialog.dismiss()
            try {
                startActivity(Intent.createChooser(send, "Share snapshot"))
                notice("Opening share sheet.")
            } catch (e: ActivityNotFoundException) {
                notice("No share target available.")
            } catch (e: Exception) {
                notice("No share target available.")
            }
        }

        fun refresh() {
            ipBadge.text = if (includeIp) "Included" else "Hidden"
            ipBadge.setTextColor(if (includeIp) green else absentText)
            ipBadge.background = panel(if (includeIp) seenBadge else absentBadge, 20)
            ipRow.contentDescription = "Include IP addresses, " + (if (includeIp) "on" else "off") + ". Double tap to toggle."
            macBadge.text = if (includeMac) "Included" else "Hidden"
            macBadge.setTextColor(if (includeMac) green else absentText)
            macBadge.background = panel(if (includeMac) seenBadge else absentBadge, 20)
            macRow.contentDescription = "Include MAC addresses, " + (if (includeMac) "on" else "off") + ". Double tap to toggle."
            val previewValue = DeviceSnapshot.build(
                profileJson.optString("name"),
                scanLabel,
                devices,
                rows,
                SnapshotOptions(includeIp, includeMac),
                hasScan = scan != null
            ).text
            val lines = previewValue.lines()
            val shown = if (lines.size > 40) {
                lines.take(40).joinToString("\n") + "\n… and " + (lines.size - 40) + " more lines"
            } else {
                previewValue
            }
            preview.text = shown
            preview.contentDescription = "Snapshot preview. $shown"
            val canShare = rows.isNotEmpty()
            helper.text = if (canShare) "" else "No devices to share yet — run a scan first."
            helper.visibility = if (canShare) View.GONE else View.VISIBLE
            shareButton.isEnabled = canShare
            shareButton.isClickable = canShare
            shareButton.alpha = if (canShare) 1f else 0.45f
        }

        ipRow.setOnClickListener {
            includeIp = !includeIp
            refresh()
            ipRow.announceForAccessibility(if (includeIp) "IP addresses included." else "IP addresses hidden.")
        }
        macRow.setOnClickListener {
            includeMac = !includeMac
            refresh()
            macRow.announceForAccessibility(if (includeMac) "MAC addresses included." else "MAC addresses hidden.")
        }
        refresh()

        val scroll = ScrollView(this).apply { addView(view) }
        dialog = AlertDialog.Builder(this).setView(scroll).create()
        styleDialog(dialog)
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
        watchNotice = null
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
                        val changes = Watchlist.changes(saved, 0, 1)
                        if (!changes.baseline && changes.hasChanges) {
                            watchNotice = WatchNotice(saved.optString("id"), changes)
                            announce(changes.summary())
                        }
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
        val current = profile
        val scans = current?.optJSONArray("scans")?.objects().orEmpty()
        if (current == null || scans.isEmpty()) {
            label(content, "No saved scans.")
            return
        }
        val pinnedCount = scans.count { Baseline.isPinned(it) }
        if (pinnedCount > 0) {
            val text = if (pinnedCount == 1) {
                "1 pinned baseline. Default comparison uses the newest pinned scan."
            } else {
                "$pinnedCount pinned baselines. Default comparison uses the newest pinned scan."
            }
            label(content, text, 13, muted)
        } else {
            label(content, "Pin a scan as a known-good baseline so it survives the 50-scan limit.", 13, muted)
        }
        scans.forEachIndexed { position, scan ->
            historyRow(current, scans, position, scan)
        }
    }

    private fun historyRow(
        profileJson: JSONObject,
        scans: List<JSONObject>,
        position: Int,
        scan: JSONObject
    ) {
        val pinned = Baseline.isPinned(scan)
        val at = scan.optLong("at", 0L)
        val warnings = ScanDiagnostics.scanWarnings(scan)
        val suffix = if (warnings.isNotEmpty()) " · check" else ""
        val summary = stamp(at) + "   ·   " +
            (scan.optJSONArray("rows")?.length() ?: 0) + " visible" + suffix
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        content.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        val main = column().apply {
            background = RippleDrawable(
                ColorStateList.valueOf(Color.argb(24, 16, 36, 46)),
                pill(Color.WHITE),
                null
            )
            setPadding(dp(14), dp(10), dp(14), dp(10))
            minimumHeight = dp(48)
            isClickable = true
            isFocusable = true
            setOnClickListener { chooseComparison(scans, position) }
        }
        val titleLine = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleLine.addView(TextView(this).apply {
            text = summary
            textSize = 15f
            setTextColor(ink)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        if (pinned) {
            titleLine.addView(
                badge("Pinned", seenBadge, green),
                LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(8) }
            )
        }
        main.addView(titleLine)
        if (pinned) {
            main.addView(TextView(this).apply {
                text = "Pinned baseline · kept beyond the 50-scan limit"
                textSize = 12f
                setTextColor(green)
                setPadding(0, dp(2), 0, 0)
            })
        }
        main.contentDescription = "$summary" +
            (if (pinned) ", pinned baseline" else "") +
            ". Double tap to compare or view diagnostics."
        row.addView(main, LinearLayout.LayoutParams(0, -2, 1f))

        val pinButton = TextView(this).apply {
            text = if (pinned) "Unpin" else "Pin"
            textSize = 14f
            setTextColor(ink)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(12), dp(12), dp(12))
            minimumHeight = dp(48)
            minimumWidth = dp(56)
            isFocusable = true
            isClickable = true
            contentDescription = if (pinned) {
                "Unpin baseline scan from ${stamp(at)}"
            } else {
                "Pin scan from ${stamp(at)} as baseline"
            }
            background = RippleDrawable(
                ColorStateList.valueOf(Color.argb(30, 16, 36, 46)),
                pill(if (pinned) lime else Color.WHITE),
                null
            )
            setOnClickListener { togglePin(profileJson, scans, position) }
        }
        row.addView(pinButton, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(8) })
    }

    private fun togglePin(profileJson: JSONObject, scans: List<JSONObject>, position: Int) {
        val scan = scans.getOrNull(position) ?: return
        val at = scan.optLong("at", 0L)
        val pinned = Baseline.isPinned(scan)
        val result = Baseline.setPinned(profileJson, position, !pinned)
        if (!result.ok) {
            val message = result.error ?: "Could not update baseline."
            notice(message)
            announce(message)
            return
        }
        if (persist(result.profile)) {
            val message = if (pinned) {
                "Baseline cleared for scan from ${stamp(at)}."
            } else {
                "Pinned scan from ${stamp(at)} as baseline."
            }
            notice(message)
            announce(message)
            render()
        }
    }

    private fun chooseComparison(scans: List<JSONObject>, selected: Int) {
        val choices = scans.drop(selected + 1).map { stamp(it.getLong("at")) } + "No comparison"
        AlertDialog.Builder(this)
            .setTitle("Compare with")
            .setItems(choices.toTypedArray()) { _, choice ->
                index = selected
                base = selected + 1 + choice
                baseManual = true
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
            shareSnapshotEntry(hasScan = false)
            return
        }
        val selected = current.optJSONArray("scans")?.optJSONObject(index)
        if (selected == null) {
            label(content, "No saved scans.")
            shareSnapshotEntry(hasScan = false)
            return
        }
        base = comparisonBase(current, index)
        label(content, stamp(selected.optLong("at", 0L)))
        val scans = scansOf(current)
        if (!baseManual && Baseline.defaultBaselineIsPinned(scans, index)) {
            scans.getOrNull(base)?.let { pinned ->
                label(content, "Compared with pinned baseline ${stamp(pinned.optLong("at", 0L))}", 13, green)
            }
        }
        shareSnapshotEntry(hasScan = true)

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

        val filters = listOf("All", "Visible", "New", "Returned", "Not seen", "Unconfirmed", "Watched")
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
            if (!matchesFilter(result, profileJson) || !matchesQuery(name, row.getString("name"), ip)) continue

            val kind = device.optString("icon").ifEmpty { row.optString("kind") }
            deviceRow(list, name, ip, icons[kind] ?: "◇", result.status, Evidence.ofRow(row)) {
                detail(profileJson, result)
            }
        }
        if (list.childCount == 0) {
            val watched = Watchlist.watchedCount(profileJson)
            if (filter == "Watched" && watched == 0) {
                list.addView(TextView(this).apply {
                    text = "No watched devices yet — tap ☆ on a device to pin it here."
                    textSize = 13f
                    setTextColor(muted)
                    setLineSpacing(dp(2).toFloat(), 1f)
                    setPadding(0, dp(10), 0, dp(4))
                })
                button(list, "View all devices") {
                    filter = "All"
                    query = ""
                    render()
                }
            } else {
                label(list, "No matching devices.")
            }
        }
    }

    private fun matchesFilter(result: ResultRow, profileJson: JSONObject): Boolean {
        if (filter == "Watched") {
            val device = profileJson.optJSONObject("devices")?.optJSONObject(result.data.optString("id"))
            return Watchlist.isWatched(device)
        }
        return Evidence.matchesFilter(result, filter)
    }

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
        lateinit var dialog: AlertDialog
        var activeProfile = profileJson
        var watched = Watchlist.isWatched(device)
        val (header, star) = detailHeader(name, ip, kind, result.status, watched)
        view.addView(header)
        star.setOnClickListener {
            val next = !watched
            val updated = Watchlist.setWatched(activeProfile, id, next)
            if (persist(updated)) {
                activeProfile = updated
                watched = next
                applyWatchStar(star, name, watched)
                val message = if (watched) "Watching $name" else "Removed $name from watchlist"
                notice(message)
                announce(message)
                render()
            }
        }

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

        val inspection = PortInspector.parse(device)
        val inspectorCard = column().apply {
            background = panel(cardTint, 16)
            setPadding(dp(14), dp(7), dp(14), dp(7))
        }
        view.addView(inspectorCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        val inspectorTitle = TextView(this).apply {
            text = "Port inspector"
            textSize = 15f
            setTextColor(ink)
            setTypeface(null, Typeface.BOLD)
            isAccessibilityHeading = true
            setPadding(0, dp(2), 0, dp(4))
        }
        inspectorCard.addView(inspectorTitle)
        listOf(
            "On-demand only — routine scans never probe ports.",
            "Checks ${PortInspector.PORTS.size} common ports on this device only. " +
                "Nothing is changed on your network. Inspection is local and read-only."
        ).forEach { line ->
            inspectorCard.addView(TextView(this).apply {
                text = line
                textSize = 13f
                setTextColor(muted)
                setLineSpacing(dp(2).toFloat(), 1f)
                setPadding(0, dp(2), 0, dp(2))
            })
        }
        if (inspection == null) {
            detailRow(inspectorCard, "Last inspected", "Not inspected yet.")
        } else {
            detailRow(inspectorCard, "Last inspected", stamp(inspection.at))
            detailRow(inspectorCard, "Open ports", PortInspector.openSummary(inspection.open))
        }
        button(
            inspectorCard,
            "Inspect open ports",
            accent = true,
            description = "Inspect open ports on $name"
        ) {
            dialog.dismiss()
            startPortInspection(activeProfile, id, name, ip)
        }

        val historyButton = button(view, "View history") {
            showHistory(activeProfile, id, name)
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
        dialogButton(actions, "Edit", accent = true) {
            dialog.dismiss()
            editDevice(activeProfile, id)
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

    private fun detailHeader(
        name: String,
        ip: String,
        kind: String,
        status: String,
        watched: Boolean
    ): Pair<LinearLayout, TextView> {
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
        val star = TextView(this).apply {
            textSize = 24f
            gravity = Gravity.CENTER
            includeFontPadding = false
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            isClickable = true
            isFocusable = true
        }
        applyWatchStar(star, name, watched)
        header.addView(star, LinearLayout.LayoutParams(dp(48), dp(48)).apply { rightMargin = dp(4) })
        header.addView(badge(status, badgeColor, badgeText))
        return header to star
    }

    private fun applyWatchStar(star: TextView, name: String, watched: Boolean) {
        star.text = if (watched) "★" else "☆"
        star.setTextColor(if (watched) warning else muted)
        star.background = RippleDrawable(
            ColorStateList.valueOf(Color.argb(30, 16, 36, 46)),
            panel(if (watched) returnedBadge else cardTint, 24),
            null
        )
        star.contentDescription = "Watch $name, " +
            (if (watched) "watched" else "not watched") + ". Double tap to toggle."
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

        caption("Watchlist")
        var watched = Watchlist.isWatched(device)
        val watchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = RippleDrawable(
                ColorStateList.valueOf(Color.argb(30, 16, 36, 46)),
                pill(Color.WHITE),
                null
            )
            isClickable = true
            isFocusable = true
        }
        val watchStar = TextView(this).apply {
            textSize = 22f
            gravity = Gravity.CENTER
            includeFontPadding = false
        }
        val watchText = TextView(this).apply {
            textSize = 15f
            setTextColor(ink)
            setPadding(dp(8), 0, 0, 0)
        }
        watchRow.addView(watchStar, LinearLayout.LayoutParams(dp(36), dp(36)))
        watchRow.addView(watchText, LinearLayout.LayoutParams(0, -2, 1f))
        view.addView(watchRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })

        fun refreshWatchRow() {
            watchStar.text = if (watched) "★" else "☆"
            watchStar.setTextColor(if (watched) warning else muted)
            watchText.text = if (watched) "Watched" else "Not watched"
            watchRow.contentDescription = "Watch this device, " +
                (if (watched) "watched" else "not watched") + ". Double tap to toggle."
        }
        watchRow.setOnClickListener {
            watched = !watched
            refreshWatchRow()
            watchRow.announceForAccessibility(
                if (watched) "Watching this device." else "Removed from watchlist."
            )
        }
        refreshWatchRow()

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
            val saved = Watchlist.setWatched(updated, id, watched)
            if (persist(saved)) {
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
        baseManual = false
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

    private fun button(
        parent: LinearLayout,
        title: String,
        accent: Boolean = false,
        enabled: Boolean = true,
        description: String? = null,
        action: () -> Unit
    ): TextView {
        val view = TextView(this).apply {
            text = title
            textSize = 15f
            setTextColor(ink)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            gravity = Gravity.CENTER_VERTICAL
            setLineSpacing(dp(3).toFloat(), 1f)
            isEnabled = enabled
            isClickable = enabled
            isFocusable = true
            alpha = if (enabled) 1f else 0.45f
            minimumHeight = dp(48)
            contentDescription = description ?: title
            background = RippleDrawable(
                ColorStateList.valueOf(Color.argb(30, 16, 36, 46)),
                pill(if (accent) lime else Color.WHITE),
                null
            )
            if (enabled) setOnClickListener { action() }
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

    private fun persist(updated: JSONObject): Boolean {
        val normalized = ProfileSafety.normalize(updated).profile
        if (normalized == null) {
            notice("Could not save your changes.")
            return false
        }
        val id = normalized.optString("id")
        val newBody = normalized.toString()
        return try {
            db.beginTransaction()
            try {
                db.rawQuery("SELECT body FROM profiles WHERE id=?", arrayOf(id)).use { cursor ->
                    val existing = if (cursor.moveToFirst()) cursor.getString(0).orEmpty() else null
                    if (ProfileBackups.shouldStorePrevious(existing, newBody)) {
                        val backupValues = ContentValues().apply {
                            put("profile_id", id)
                            put("body", existing)
                            put("saved_at", System.currentTimeMillis())
                        }
                        check(
                            db.insertWithOnConflict(
                                "profile_backups",
                                null,
                                backupValues,
                                SQLiteDatabase.CONFLICT_REPLACE
                            ) != -1L
                        )
                    }
                }
                val values = ContentValues().apply {
                    put("id", id)
                    put("body", newBody)
                }
                check(db.insertWithOnConflict("profiles", null, values, SQLiteDatabase.CONFLICT_REPLACE) != -1L)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            profiles.removeAll { it.optString("id") == id }
            profiles.add(0, normalized)
            profile = normalized
            true
        } catch (e: Exception) {
            notice("Could not save your changes.")
            false
        }
    }

    private fun notice(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    private fun announce(message: String) {
        runCatching { root.announceForAccessibility(message) }
    }

    private fun stamp(at: Long) =
        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM).format(Date(at))

    private companion object {
        /** How often the Wi-Fi card refreshes while the app is visible. */
        const val RADIO_REFRESH_MS = 2_000L

        /** Minimum gap between TalkBack probe state announcements. */
        const val ANNOUNCE_INTERVAL_MS = 1_000L

        const val REQUEST_EXPORT = 1001
        const val REQUEST_IMPORT = 1002
    }
}
