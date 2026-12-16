package be.lanblik.app

import org.json.JSONArray
import org.json.JSONObject
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.SocketTimeoutException

fun main() {
    // Fixture in the exact profile format written by 0.1.0, including a DNS-SD key.
    val old = JSONObject("""{"id":"home","name":"Home","sequence":1,"devices":{"d1":{"id":"d1","first":1,"last":1,"keys":["[\"_ipp._tcp\",\"Study\"]"],"label":"My printer","icon":"Printer","note":"Desk"}},"scans":[{"at":1,"rows":[{"id":"d1","name":"Study","ip":"192.168.10.2","types":["_ipp._tcp"],"kind":"Printer"}]}]}""")
    val moved=Announcement("Study","_ipp._tcp.","192.168.10.3")
    val current=Inventory.append(old,listOf(moved,moved.copy(type="_http._tcp.")),2,-52,5180)
    val matched=Inventory.compare(current,0,1).single()
    check(matched.data.getString("id")=="d1" && matched.status=="Seen")
    check(matched.previousIp=="192.168.10.2")
    check(current.getJSONObject("devices").getJSONObject("d1").getString("label")=="My printer")
    check(old.getJSONArray("scans").length()==1)
    val absent=Inventory.append(current,emptyList(),3,null,null)
    check(Inventory.compare(absent,0,1).single().status=="Not seen")
    val back=Inventory.append(absent,listOf(moved),4,null,null)
    check(Inventory.compare(back,0,1).single().status=="Returned")
    val replacement=Inventory.append(back,listOf(moved.copy(name="Different")),5,null,null)
    check(Inventory.compare(replacement,0,1).map { it.status }==listOf("New","Not seen"))
    var retained=replacement
    repeat(55){retained=Inventory.append(retained,emptyList(),6L+it,null,null)}
    check(retained.getJSONArray("scans").length()==50)
    check(retained.getJSONObject("devices").getJSONObject("d1").getString("note")=="Desk")
    val first=Inventory.append(Inventory.create("lan","LAN"),listOf(
        Announcement("Router","_ssdp._tcp.","192.168.1.1",kind="Router",source="UPnP",identity="uuid:abc"),
        Announcement("Device","_host._tcp.","192.168.1.1",source="Address sweep",identity="ip/192.168.1.1")
    ),10,-50,5180)
    val combined=first.getJSONArray("scans").getJSONObject(0).getJSONArray("rows")
    check(combined.length()==1)
    check(combined.getJSONObject(0).getString("kind")=="Router")
    check(combined.getJSONObject(0).getJSONArray("sources").toString().contains("Address sweep"))
    val sameId=combined.getJSONObject(0).getString("id")
    val relocated=Inventory.append(first,listOf(
        Announcement("Router","_ssdp._tcp.","192.168.1.20",kind="Router",source="UPnP",identity="uuid:abc")
    ),11,-50,5180)
    val movedRow=Inventory.compare(relocated,0,1).single()
    check(movedRow.data.getString("id")==sameId && movedRow.status=="Seen" && movedRow.previousIp=="192.168.1.1")
    // 192.0.2.0/24 and example.com are reserved for documentation, so no real host data is used.
    val question=DnsPacket.query("192.0.2.142",7)
    val hostname=byteArrayOf(14)+"LAPTOP-EXAMPLE".toByteArray()+byteArrayOf(7)+"example".toByteArray()+
        byteArrayOf(3)+"com".toByteArray()+byteArrayOf(0)
    val answer=byteArrayOf(0xC0.toByte(),0x0C,0,12,0,1,0,0,0,0,0,hostname.size.toByte())+hostname
    val reply=question+answer
    reply[2]=(reply[2].toInt() or 0x80).toByte()
    reply[6]=0
    reply[7]=1
    check(DnsPacket.parse(reply,reply.size,mapOf(7 to "192.0.2.142"))==Pair("192.0.2.142","LAPTOP-EXAMPLE"))
    // OUI vendors: 00:00:0C is Cisco; unknown and empty input must stay null.
    check(Vendor.vendorOf("00:00:0C:AA:BB:CC")=="Cisco Systems, Inc")
    // 28-bit and 36-bit blocks must be matched before the 24-bit prefix.
    check(Vendor.vendorOf("FC:61:79:0A:BB:CC")=="Zhuhai Anjubao Electronics Technology Co., Ltd.")
    check(Vendor.vendorOf("8C:1F:64:FF:B0:12")=="Taicang T&W Electronics")
    check(Vendor.vendorOf("")==null && Vendor.vendorOf(null)==null)
    val withMac=Inventory.append(Inventory.create("mac","MAC"),listOf(
        Announcement("Device","_host._tcp.","192.0.2.10",source="ARP cache",identity="ip/192.0.2.10",mac="00:00:0C:AA:BB:CC")
    ),12,null,null)
    val macRow=withMac.getJSONArray("scans").getJSONObject(0).getJSONArray("rows").getJSONObject(0)
    val macDevice=withMac.getJSONObject("devices").getJSONObject(macRow.getString("id"))
    check(macDevice.getString("mac")=="00:00:0C:AA:BB:CC" && macDevice.getString("vendor")=="Cisco Systems, Inc")
    // --- Diagnostics serialization, old-scan compatibility and warning derivation ---
    val doneMdns = ProbeResult(Probe.MDNS, ProbePhase.DONE, count = 3, durationMs = 4100)
    val doneSsdp = ProbeResult(Probe.SSDP, ProbePhase.DONE, count = 1, durationMs = 3800)
    val doneSweep = ProbeResult(Probe.SWEEP, ProbePhase.DONE, count = 5, durationMs = 6200)
    val skippedDns = ProbeResult(
        Probe.DNS,
        ProbePhase.SKIPPED,
        error = "Address sweep needs a Wi-Fi IPv4 address.",
        reason = SkipReason.NO_IPV4
    )
    check(doneMdns.summary() == "Done · 3 found · 4.1s")
    check(doneSweep.summary() == "Done · 5 reachable · 6.2s")
    check(skippedDns.summary() == "Skipped: no IPv4 on this Wi-Fi")
    val errorProbe = ProbeResult(
        Probe.SSDP,
        ProbePhase.SKIPPED,
        error = "UPnP search is unavailable.",
        reason = SkipReason.PROBE_ERROR
    )
    check(errorProbe.summary() == "Skipped: probe error · UPnP search is unavailable.")

    val cleanDiagnostics = ScanDiagnostics(
        probes = listOf(doneMdns, doneSsdp, doneSweep, ProbeResult(Probe.DNS, ProbePhase.DONE, count = 2, durationMs = 2300)),
        durationMs = 9000
    )
    check(cleanDiagnostics.warnings(8).isEmpty())
    check(cleanDiagnostics.warnings(0) == listOf(ScanDiagnostics.WARNING_ZERO))

    val diagProfile = Inventory.create("diag", "Diagnostics")
    val diagObservations = listOf(
        Announcement("Router", "_ssdp._tcp.", "192.0.2.1", kind = "Router", source = "UPnP", identity = "uuid:r")
    )
    val withDiagnostics = Inventory.append(diagProfile, diagObservations, 20, -50, 5180, cleanDiagnostics)
    val diagScan = withDiagnostics.getJSONArray("scans").getJSONObject(0)
    check(diagScan.has("diagnostics"))
    val roundTrip = ScanDiagnostics.fromScan(diagScan)
    check(roundTrip != null && roundTrip.probes.size == 4)
    check(roundTrip?.probe(Probe.MDNS)?.count == 3)
    check(roundTrip?.probe(Probe.MDNS)?.durationMs == 4100L)
    check(roundTrip?.durationMs == 9000L)
    check(ScanDiagnostics.scanWarnings(diagScan).isEmpty())
    check(diagScan.getJSONObject("diagnostics").getJSONObject("probes").getJSONObject("sweep").getString("status") == "done")

    val skippedSweep = ProbeResult(
        Probe.SWEEP,
        ProbePhase.SKIPPED,
        error = "Address sweep needs a Wi-Fi IPv4 address.",
        reason = SkipReason.NO_IPV4
    )
    val noIpv4Diagnostics = ScanDiagnostics(
        probes = listOf(doneMdns, doneSsdp, skippedSweep, skippedDns),
        hasIpv4 = false,
        durationMs = 9000
    )
    val noIpv4Warnings = noIpv4Diagnostics.warnings(2)
    check(noIpv4Warnings == listOf(ScanDiagnostics.WARNING_NO_IPV4))
    val captiveDiagnostics = cleanDiagnostics.copy(captivePortal = true)
    check(captiveDiagnostics.warnings(1).first() == ScanDiagnostics.WARNING_CAPTIVE)
    val mdnsDiagnostics = ScanDiagnostics(
        probes = listOf(
            ProbeResult(Probe.MDNS, ProbePhase.SKIPPED, error = "mDNS is unavailable on this device.", reason = SkipReason.MDNS_UNAVAILABLE),
            doneSsdp, doneSweep,
            ProbeResult(Probe.DNS, ProbePhase.DONE, count = 1, durationMs = 2000)
        )
    )
    check(mdnsDiagnostics.warnings(2) == listOf(ScanDiagnostics.WARNING_MDNS))
    val partialDiagnostics = ScanDiagnostics(
        probes = listOf(
            doneMdns,
            ProbeResult(Probe.SSDP, ProbePhase.SKIPPED, error = "UPnP search is unavailable.", reason = SkipReason.PROBE_ERROR),
            doneSweep,
            ProbeResult(Probe.DNS, ProbePhase.DONE, count = 1, durationMs = 2000)
        )
    )
    check(partialDiagnostics.warnings(2) == listOf(ScanDiagnostics.WARNING_PARTIAL))
    val allFailedDiagnostics = ScanDiagnostics(
        probes = Probe.ALL.map { ProbeResult(it, ProbePhase.SKIPPED, reason = SkipReason.PROBE_ERROR) }
    )
    check(allFailedDiagnostics.warnings(1).first() == ScanDiagnostics.WARNING_ALL_FAILED)
    check(ScanDiagnostics(cancelled = true).warnings(0) == listOf(ScanDiagnostics.WARNING_STOPPED))
    check(ScanDiagnostics(wifiChanged = true).warnings(3) == listOf(ScanDiagnostics.WARNING_STOPPED))

    // Old v0.1.4 scans have no diagnostics field and stay comparable/readable.
    val oldScan = old.getJSONArray("scans").getJSONObject(0)
    check(!oldScan.has("diagnostics"))
    check(ScanDiagnostics.fromScan(oldScan) == null)
    check(ScanDiagnostics.scanWarnings(oldScan).isEmpty())
    check(!Inventory.append(Inventory.create("plain", "Plain"), emptyList(), 30, null, null)
        .getJSONArray("scans").getJSONObject(0).has("diagnostics"))

    val withWarnings = Inventory.append(
        Inventory.create("warn", "Warn"),
        emptyList(),
        31,
        null,
        null,
        ScanDiagnostics(probes = Probe.ALL.map { ProbeResult(it, ProbePhase.DONE, count = 0) })
    )
    val warnScan = withWarnings.getJSONArray("scans").getJSONObject(0)
    check(ScanDiagnostics.scanWarnings(warnScan) == listOf(ScanDiagnostics.WARNING_ZERO))
    val warnRoundTrip = ScanDiagnostics.fromScan(warnScan)
    check(warnRoundTrip != null && warnRoundTrip.warnings(0) == listOf(ScanDiagnostics.WARNING_ZERO))

    // --- Evidence confidence mapping, filter and lastConfirmedAt transitions ---
    check(Evidence.ofSources(listOf("mDNS")) == Evidence.CONFIRMED)
    check(Evidence.ofSources(listOf("UPnP")) == Evidence.CONFIRMED)
    check(Evidence.ofSources(listOf("Address sweep")) == Evidence.CONFIRMED)
    check(Evidence.ofSources(listOf("Router DNS")) == Evidence.UNCONFIRMED)
    check(Evidence.ofSources(listOf("ARP cache")) == Evidence.UNCONFIRMED)
    check(Evidence.ofSources(listOf("Router DNS", "mDNS")) == Evidence.CONFIRMED)
    check(Evidence.ofSources(listOf("Router DNS", "Future probe")) == Evidence.UNCONFIRMED)
    check(Evidence.ofSources(listOf("Future probe")) == Evidence.UNKNOWN)
    check(Evidence.ofSources(listOf("")) == Evidence.UNKNOWN)
    check(Evidence.ofSources(emptyList()) == Evidence.UNKNOWN)
    check(Evidence.ofRow(JSONObject("""{"id":"d1","sources":[]}""")) == Evidence.UNKNOWN)
    check(Evidence.ofRow(JSONObject("""{"id":"d1"}""")) == Evidence.UNKNOWN)
    val legacyRow = oldScan.getJSONArray("rows").getJSONObject(0)
    check(Evidence.ofRow(legacyRow) == Evidence.UNKNOWN)
    check(Evidence.description(Evidence.CONFIRMED) == "Confirmed: a live service answered recently.")
    check(Evidence.description(Evidence.UNCONFIRMED) == "Unconfirmed: not directly confirmed.")
    check(Evidence.description(Evidence.UNKNOWN) == "Unknown: recorded by an older version.")

    val evidenceProfile = Inventory.create("evidence", "Evidence")
    val dnsOnly = Announcement("Laptop", "_host._tcp.", "192.0.2.20", source = "Router DNS", identity = "ip/192.0.2.20")
    val routerOnly = Inventory.append(evidenceProfile, listOf(dnsOnly), 40, null, null)
    val routerDevice = routerOnly.getJSONObject("devices").getJSONObject("d1")
    check(!routerDevice.has("lastConfirmedAt"))
    val routerRow = routerOnly.getJSONArray("scans").getJSONObject(0).getJSONArray("rows").getJSONObject(0)
    check(Evidence.ofRow(routerRow) == Evidence.UNCONFIRMED)
    check(Evidence.matchesFilter(ResultRow(routerRow, "Seen"), "Unconfirmed"))
    check(Evidence.matchesFilter(ResultRow(routerRow, "Not seen"), "Unconfirmed"))
    check(Evidence.matchesFilter(ResultRow(routerRow, "Visible"), "Visible"))
    check(!Evidence.matchesFilter(ResultRow(routerRow, "Not seen"), "Visible"))
    check(!Evidence.matchesFilter(ResultRow(routerRow, "Seen"), "New"))
    check(Evidence.matchesFilter(ResultRow(routerRow, "New"), "New"))

    val swept = Inventory.append(
        routerOnly,
        listOf(dnsOnly.copy(source = "Address sweep")),
        50,
        null,
        null
    )
    check(swept.getJSONObject("devices").getJSONObject("d1").getLong("lastConfirmedAt") == 50L)
    val mixed = Inventory.append(
        swept,
        listOf(
            dnsOnly.copy(source = "mDNS", type = "_smb._tcp."),
            dnsOnly
        ),
        60,
        null,
        null
    )
    check(mixed.getJSONObject("devices").getJSONObject("d1").getLong("lastConfirmedAt") == 60L)
    val staleAgain = Inventory.append(mixed, listOf(dnsOnly), 70, null, null)
    check(staleAgain.getJSONObject("devices").getJSONObject("d1").getLong("lastConfirmedAt") == 60L)
    check(Evidence.ofRow(staleAgain.getJSONArray("scans").getJSONObject(0).getJSONArray("rows").getJSONObject(0)) == Evidence.UNCONFIRMED)

    // --- regression checks: diagnostics/evidence edge cases ---
    // Probe order is the fixed checklist order.
    check(Probe.ALL == listOf("mdns", "ssdp", "sweep", "dns"))
    check(ProbeResult(Probe.SWEEP, ProbePhase.DONE, count = 0, durationMs = 0).summary() == "Done · 0 reachable · 0.0s")
    check(ProbeResult(Probe.MDNS, ProbePhase.DONE, count = 2, durationMs = -500).summary() == "Done · 2 found · 0.0s")
    check(doneMdns.copy(durationMs = 6199).summary() == "Done · 3 found · 6.2s")
    check(doneMdns.copy(durationMs = 6101).summary() == "Done · 3 found · 6.1s")
    // Errors are hidden for cancel/Wi-Fi-change/no-IPv4 skips and truncated to 80 chars otherwise.
    check(ProbeResult(Probe.SWEEP, ProbePhase.SKIPPED, error = "Scan cancelled. Your history is unchanged.", reason = SkipReason.CANCELLED).summary() == "Skipped: cancelled")
    check(ProbeResult(Probe.SWEEP, ProbePhase.SKIPPED, error = "Wi-Fi changed. No scan saved.", reason = SkipReason.WIFI_CHANGED).summary() == "Skipped: Wi-Fi changed")
    check(errorProbe.copy(error = "E".repeat(100)).summary() == "Skipped: probe error · " + "E".repeat(80))
    check(errorProbe.copy(error = "").summary() == "Skipped: probe error")

    // Warning combinations and ordering.
    check(cleanDiagnostics.copy(captivePortal = true, hasIpv4 = false).warnings(3) ==
        listOf(ScanDiagnostics.WARNING_CAPTIVE, ScanDiagnostics.WARNING_NO_IPV4))
    check(cleanDiagnostics.copy(captivePortal = true).warnings(0) ==
        listOf(ScanDiagnostics.WARNING_CAPTIVE, ScanDiagnostics.WARNING_ZERO))
    check(allFailedDiagnostics.warnings(2) == listOf(ScanDiagnostics.WARNING_ALL_FAILED))
    check(allFailedDiagnostics.warnings(0) ==
        listOf(ScanDiagnostics.WARNING_ALL_FAILED, ScanDiagnostics.WARNING_ZERO))
    val mdnsAndSsdpFailed = ScanDiagnostics(probes = listOf(
        ProbeResult(Probe.MDNS, ProbePhase.SKIPPED, reason = SkipReason.MDNS_UNAVAILABLE),
        ProbeResult(Probe.SSDP, ProbePhase.SKIPPED, reason = SkipReason.PROBE_ERROR),
        doneSweep,
        ProbeResult(Probe.DNS, ProbePhase.DONE, count = 1, durationMs = 2000)
    ))
    check(mdnsAndSsdpFailed.warnings(2) ==
        listOf(ScanDiagnostics.WARNING_MDNS, ScanDiagnostics.WARNING_PARTIAL))
    check(mdnsDiagnostics.warnings(0) ==
        listOf(ScanDiagnostics.WARNING_MDNS, ScanDiagnostics.WARNING_ZERO))
    // Cancelled/Wi-Fi-changed short-circuit every other warning.
    check(ScanDiagnostics(probes = cleanDiagnostics.probes, cancelled = true, captivePortal = true, hasIpv4 = false).warnings(0) ==
        listOf(ScanDiagnostics.WARNING_STOPPED))
    check(ScanDiagnostics(wifiChanged = true, captivePortal = true).warnings(0) ==
        listOf(ScanDiagnostics.WARNING_STOPPED))

    // Full diagnostics round-trip: flags, per-probe fields and stored warnings.
    val fullDiagnostics = ScanDiagnostics(
        probes = listOf(doneMdns, doneSsdp, doneSweep, skippedDns),
        captivePortal = true,
        hasIpv4 = false,
        durationMs = 1234
    )
    val fullJson = fullDiagnostics.toJson(0)
    check(fullJson.has("cancelled") && fullJson.has("wifiChanged") && fullJson.has("captivePortal") &&
        fullJson.has("hasIpv4") && fullJson.has("durationMs") && fullJson.has("probes") && fullJson.has("warnings"))
    val fullProbeJson = fullJson.getJSONObject("probes").getJSONObject("dns")
    check(fullProbeJson.has("status") && fullProbeJson.has("count") && fullProbeJson.has("durationMs") &&
        fullProbeJson.has("error") && fullProbeJson.has("reason"))
    check(fullJson.getJSONArray("warnings").toString().contains(ScanDiagnostics.WARNING_CAPTIVE))
    val fullRoundTrip = ScanDiagnostics.fromJson(fullJson)
    check(fullRoundTrip?.captivePortal == true && fullRoundTrip.hasIpv4 == false &&
        fullRoundTrip.cancelled == false && fullRoundTrip.wifiChanged == false && fullRoundTrip.durationMs == 1234L)
    check(fullRoundTrip?.probe(Probe.DNS)?.state == ProbePhase.SKIPPED &&
        fullRoundTrip.probe(Probe.DNS)?.reason == SkipReason.NO_IPV4 &&
        fullRoundTrip.probe(Probe.DNS)?.error == "Address sweep needs a Wi-Fi IPv4 address.")
    check(fullRoundTrip?.warnings(0) == fullDiagnostics.warnings(0))

    // Malformed/partial diagnostics JSON must not invent results.
    check(ScanDiagnostics.fromJson(null) == null)
    check(ScanDiagnostics.fromJson(JSONObject("""{"cancelled":true}""")) == null)
    val partialJson = ScanDiagnostics.fromJson(JSONObject(
        """{"probes":{"mdns":{"status":"done","count":1,"durationMs":9,"error":"","reason":""}}}"""
    ))
    check(partialJson != null && partialJson.probes.size == 1 && partialJson.probe(Probe.SSDP) == null)
    val missingStatus = ScanDiagnostics.fromJson(JSONObject(
        """{"probes":{"mdns":{"count":4}}}"""
    ))
    check(missingStatus?.probe(Probe.MDNS)?.state == ProbePhase.SKIPPED)

    // scanWarnings: stored warnings win; without them, derive from the stored rows.
    val storedWins = JSONObject("""{"at":91,"rows":[],"diagnostics":{"probes":{},"warnings":["Custom stored warning"]}}""")
    check(ScanDiagnostics.scanWarnings(storedWins) == listOf("Custom stored warning"))
    val storedEmpty = JSONObject("""{"at":91,"rows":[],"diagnostics":{"probes":{},"warnings":[]}}""")
    check(ScanDiagnostics.scanWarnings(storedEmpty).isEmpty())
    val storedBlankFiltered = JSONObject("""{"at":91,"rows":[],"diagnostics":{"probes":{},"warnings":["","Real warning"]}}""")
    check(ScanDiagnostics.scanWarnings(storedBlankFiltered) == listOf("Real warning"))
    val deriveFromRows = JSONObject("""{"at":92,"rows":[{},{}],"diagnostics":{"probes":{"mdns":{"status":"done","count":1,"durationMs":100,"error":"","reason":""},"ssdp":{"status":"done","count":1,"durationMs":100,"error":"","reason":""},"sweep":{"status":"skipped","count":0,"durationMs":0,"error":"boom","reason":"probe error"},"dns":{"status":"done","count":1,"durationMs":100,"error":"","reason":""}}}}""")
    check(ScanDiagnostics.scanWarnings(deriveFromRows) == listOf(ScanDiagnostics.WARNING_PARTIAL))
    val deriveFromRowsZero = JSONObject("""{"at":93,"rows":[],"diagnostics":{"probes":{"mdns":{"status":"done","count":1,"durationMs":100,"error":"","reason":""},"ssdp":{"status":"done","count":1,"durationMs":100,"error":"","reason":""},"sweep":{"status":"skipped","count":0,"durationMs":0,"error":"boom","reason":"probe error"},"dns":{"status":"done","count":1,"durationMs":100,"error":"","reason":""}}}}""")
    check(ScanDiagnostics.scanWarnings(deriveFromRowsZero) ==
        listOf(ScanDiagnostics.WARNING_PARTIAL, ScanDiagnostics.WARNING_ZERO))

    // Warnings are derived with the row count at save time.
    val partialSaved = Inventory.append(
        Inventory.create("partial", "Partial"),
        listOf(Announcement("Router", "_ssdp._tcp.", "192.0.2.1", kind = "Router", source = "UPnP", identity = "uuid:r")),
        94, null, null, partialDiagnostics
    )
    check(ScanDiagnostics.scanWarnings(partialSaved.getJSONArray("scans").getJSONObject(0)) ==
        listOf(ScanDiagnostics.WARNING_PARTIAL))
    val partialEmptySaved = Inventory.append(
        Inventory.create("partial0", "Partial0"), emptyList(), 95, null, null, partialDiagnostics
    )
    check(ScanDiagnostics.scanWarnings(partialEmptySaved.getJSONArray("scans").getJSONObject(0)) ==
        listOf(ScanDiagnostics.WARNING_PARTIAL, ScanDiagnostics.WARNING_ZERO))

    // Older scans stay diagnostics-free after newer diagnosed scans are appended.
    val oldPlusNew = Inventory.append(old, emptyList(), 96, null, null, cleanDiagnostics)
    check(oldPlusNew.getJSONArray("scans").length() == 2)
    check(oldPlusNew.getJSONArray("scans").getJSONObject(0).has("diagnostics"))
    check(!oldPlusNew.getJSONArray("scans").getJSONObject(1).has("diagnostics"))
    check(ScanDiagnostics.fromScan(oldPlusNew.getJSONArray("scans").getJSONObject(1)) == null)

    // Evidence: trimming, unknown+known mixes, exact labels and filter edges.
    check(Evidence.ofSources(listOf("  mDNS  ")) == Evidence.CONFIRMED)
    check(Evidence.ofSources(listOf(" Router DNS ")) == Evidence.UNCONFIRMED)
    check(Evidence.ofSources(listOf("  ")) == Evidence.UNKNOWN)
    check(Evidence.ofSources(listOf("Future probe", "UPnP")) == Evidence.CONFIRMED)
    check(Evidence.ofSources(listOf("", "Future probe", "ARP cache")) == Evidence.UNCONFIRMED)
    check(Evidence.ofSources(listOf("mdns")) == Evidence.UNKNOWN)
    check(Evidence.description("SomethingElse") == Evidence.description(Evidence.UNKNOWN))
    val confirmedRow = JSONObject("""{"id":"d1","sources":["mDNS"]}""")
    check(!Evidence.matchesFilter(ResultRow(confirmedRow, "Seen"), "Unconfirmed"))
    check(Evidence.matchesFilter(ResultRow(confirmedRow, "Baseline"), "Visible"))
    check(Evidence.matchesFilter(ResultRow(confirmedRow, "Not seen"), "All"))
    check(!Evidence.matchesFilter(ResultRow(legacyRow, "Seen"), "Unconfirmed"))
    check(Evidence.matchesFilter(ResultRow(legacyRow, "Seen"), "All"))
    check(Evidence.matchesFilter(ResultRow(routerRow, "Returned"), "Unconfirmed"))

    // A device that drops out keeps its Unconfirmed evidence on the Not seen row.
    val absentRouter = Inventory.append(routerOnly, emptyList(), 97, null, null)
    val notSeenRouter = Inventory.compare(absentRouter, 0, 1).single()
    check(notSeenRouter.status == "Not seen" && Evidence.ofResult(notSeenRouter) == Evidence.UNCONFIRMED)
    check(Evidence.matchesFilter(notSeenRouter, "Unconfirmed") && !Evidence.matchesFilter(notSeenRouter, "Visible"))

    // Source-specific lastConfirmedAt transitions through Inventory.append.
    val arpOnly = Inventory.append(Inventory.create("arp", "ARP"), listOf(
        Announcement("Device", "_host._tcp.", "192.0.2.40", source = "ARP cache", identity = "ip/192.0.2.40")
    ), 98, null, null)
    check(!arpOnly.getJSONObject("devices").getJSONObject("d1").has("lastConfirmedAt"))
    check(Evidence.ofRow(arpOnly.getJSONArray("scans").getJSONObject(0).getJSONArray("rows").getJSONObject(0)) == Evidence.UNCONFIRMED)
    val upnpOnly = Inventory.append(Inventory.create("upnp", "UPnP"), listOf(
        Announcement("Router", "_ssdp._tcp.", "192.0.2.41", kind = "Router", source = "UPnP", identity = "uuid:u")
    ), 99, null, null)
    check(upnpOnly.getJSONObject("devices").getJSONObject("d1").getLong("lastConfirmedAt") == 99L)
    val unknownSource = Inventory.append(Inventory.create("unknown", "Unknown"), listOf(
        Announcement("Mystery", "_host._tcp.", "192.0.2.42", source = "Future probe", identity = "ip/192.0.2.42")
    ), 100, null, null)
    val unknownRow = unknownSource.getJSONArray("scans").getJSONObject(0).getJSONArray("rows").getJSONObject(0)
    check(Evidence.ofRow(unknownRow) == Evidence.UNKNOWN)
    check(!unknownSource.getJSONObject("devices").getJSONObject("d1").has("lastConfirmedAt"))
    // Legacy device re-seen only via Router DNS must not gain lastConfirmedAt.
    val legacyUnconfirmed = Inventory.append(old, listOf(
        Announcement("Study", "_ipp._tcp.", "192.168.10.3", source = "Router DNS")
    ), 101, null, null)
    check(!legacyUnconfirmed.getJSONObject("devices").getJSONObject("d1").has("lastConfirmedAt"))
    check(Evidence.ofRow(legacyUnconfirmed.getJSONArray("scans").getJSONObject(0).getJSONArray("rows").getJSONObject(0)) == Evidence.UNCONFIRMED)
    // Unknown-source observation after a confirmed one preserves (not updates) lastConfirmedAt.
    val unknownAfterConfirmed = Inventory.append(swept, listOf(dnsOnly.copy(source = "Future probe")), 102, null, null)
    check(unknownAfterConfirmed.getJSONObject("devices").getJSONObject("d1").getLong("lastConfirmedAt") == 50L)
    check(Evidence.ofRow(unknownAfterConfirmed.getJSONArray("scans").getJSONObject(0).getJSONArray("rows").getJSONObject(0)) == Evidence.UNKNOWN)

    // Regression: an observation with no recorded source must stay Unknown and
    // must not set lastConfirmedAt; an empty source must not become "mDNS".
    val sourceless = Inventory.append(Inventory.create("sourceless", "Sourceless"), listOf(
        Announcement("Mystery", "_http._tcp.", "192.0.2.43", identity = "ip/192.0.2.43")
    ), 103, null, null)
    val sourcelessRow = sourceless.getJSONArray("scans").getJSONObject(0).getJSONArray("rows").getJSONObject(0)
    val sourcelessDevice = sourceless.getJSONObject("devices").getJSONObject("d1")
    check(Evidence.ofRow(sourcelessRow) == Evidence.UNKNOWN && !sourcelessDevice.has("lastConfirmedAt")) {
        "Empty source must stay Unknown: became ${Evidence.ofRow(sourcelessRow)} with sources=" +
            sourcelessRow.optJSONArray("sources") + ", lastConfirmedAt=" +
            sourcelessDevice.optLong("lastConfirmedAt", -1)
    }

    // --- v0.1.6 identity parsing, UPnP fetch policy and metadata merge ---
    val txtIdentity = TxtMetadata.parse(mapOf(
        "model" to "L2350DW".toByteArray(),
        "md" to "Ignored model".toByteArray(),
        "manufacturer" to "Brother".toByteArray(),
        "serialNumber" to "SN-123".toByteArray(),
        "fw" to "1.2.3".toByteArray(),
        "srcvers" to "9.9".toByteArray(),
        "presentationurl" to "http://192.168.1.20:8080/".toByteArray(),
        "ty" to "Ignored type".toByteArray()
    ))
    check(txtIdentity.manufacturer == "Brother")
    check(txtIdentity.model == "L2350DW")
    check(txtIdentity.serial == "SN-123")
    check(txtIdentity.firmware == "1.2.3")
    check(txtIdentity.presentationUrl == "http://192.168.1.20:8080/")
    val txtFallback = TxtMetadata.parse(mapOf(
        "MD" to "CastDevice".toByteArray(),
        "deviceid" to "AA:BB:CC:DD:EE:FF".toByteArray(),
        "srcvers" to "1.56".toByteArray(),
        "ty" to "Printer".toByteArray(),
        "modelnumber" to "MN-1".toByteArray(),
        "presentation_url" to byteArrayOf(0xC3.toByte(), 0x28)
    ))
    check(txtFallback.model == "CastDevice")
    check(txtFallback.serial == "AA:BB:CC:DD:EE:FF")
    check(txtFallback.firmware == "1.56")
    check(txtFallback.modelNumber == "MN-1")
    check(txtFallback.presentationUrl.isEmpty())
    check(TxtMetadata.parse(mapOf("ty" to "Brother Printer".toByteArray())).model == "Brother Printer")
    val txtSanitized = TxtMetadata.parse(mapOf(
        "manufacturer" to ("Acme\nCorp" + "x".repeat(500)).toByteArray(),
        "presentationurl" to "javascript:alert(1)".toByteArray()
    ))
    check(txtSanitized.manufacturer.startsWith("Acme Corp"))
    check(txtSanitized.manufacturer.length == 120)
    check(txtSanitized.presentationUrl.isEmpty())
    check(TxtMetadata.parse(null).isEmpty)
    check(TxtMetadata.parse(emptyMap()).isEmpty)

    val upnpXml = """
        <?xml version="1.0"?>
        <root xmlns="urn:schemas-upnp-org:device-1-0">
          <specVersion><major>1</major><minor>0</minor></specVersion>
          <device>
            <deviceType>urn:schemas-upnp-org:device:InternetGatewayDevice:1</deviceType>
            <friendlyName>Home Router &amp; AP</friendlyName>
            <manufacturer>Acme Networks</manufacturer>
            <modelName>Router X1</modelName>
            <modelNumber>RX-100</modelNumber>
            <serialNumber>SN--1</serialNumber>
            <softwareVersion>2.0</softwareVersion>
            <firmwareVersion>2.1</firmwareVersion>
            <presentationURL>admin/index.html</presentationURL>
            <deviceList><device><modelName>Embedded</modelName></device></deviceList>
          </device>
          <device><modelName>Second Device</modelName></device>
        </root>
    """.trimIndent()
    val upnp = UpnpDescription.parse(upnpXml, "http://192.168.1.1:5000/desc.xml")
    check(upnp.manufacturer == "Acme Networks")
    check(upnp.model == "Router X1")
    check(upnp.modelNumber == "RX-100")
    check(upnp.serial == "SN--1")
    check(upnp.firmware == "2.1")
    check(upnp.presentationUrl == "http://192.168.1.1:5000/admin/index.html")
    val softwareOnly = UpnpDescription.parse(
        "<root><device><softwareVersion>3.0</softwareVersion>" +
            "<presentationURL>https://192.168.1.2/</presentationURL></device></root>"
    )
    check(softwareOnly.firmware == "3.0")
    check(softwareOnly.presentationUrl == "https://192.168.1.2/")
    check(UpnpDescription.parse("<root><device><modelName>Broken").isEmpty)
    check(UpnpDescription.parse(
        "<!DOCTYPE x [<!ENTITY e SYSTEM 'file:///etc/passwd'>]>" +
            "<root><device><modelName>Bad</modelName></device></root>"
    ).isEmpty)
    check(UpnpDescription.parse(
        "<root><device><modelName>" + "x".repeat(200000) + "</modelName></device></root>"
    ).isEmpty)
    check(UpnpDescription.parse(null).isEmpty)
    val upnpPrefixed = UpnpDescription.parse(
        "<upnp:root xmlns:upnp=\"urn:schemas-upnp-org:device-1-0\">" +
            "<upnp:device><upnp:manufacturer>Maker</upnp:manufacturer>" +
            "<upnp:modelName>Model</upnp:modelName></upnp:device></upnp:root>"
    )
    check(upnpPrefixed.manufacturer == "Maker" && upnpPrefixed.model == "Model")

    check(HttpBody.extract("HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nhello".toByteArray()) == "hello")
    check(HttpBody.extract("HTTP/1.1 302 Found\r\nLocation: http://example.com/\r\n\r\n".toByteArray()) == null)
    check(HttpBody.extract("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n0\r\n\r\n".toByteArray()) == "hello")
    check(HttpBody.extract("HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\nhi".toByteArray()) == null)
    check(HttpBody.extract("garbage".toByteArray()) == null)

    val subnet = LocalSubnet("192.168.1.10", 24)
    check(subnet.isUsable && subnet.contains("192.168.1.1") && !subnet.contains("192.168.2.1"))
    check(!subnet.contains("8.8.8.8") && !subnet.contains("not-an-ip"))
    check(!LocalSubnet("8.8.8.10", 24).isUsable)
    check(UpnpLocations.allowed("http://192.168.1.1:5000/desc.xml", subnet)?.host == "192.168.1.1")
    check(UpnpLocations.allowed("https://192.168.1.1/desc.xml", subnet) == null)
    check(UpnpLocations.allowed("http://user:pass@192.168.1.1/desc.xml", subnet) == null)
    check(UpnpLocations.allowed("http://192.168.2.1/desc.xml", subnet) == null)
    check(UpnpLocations.allowed("http://example.com/desc.xml", subnet) == null)
    check(UpnpLocations.allowed("http://192.168.1.1/desc.xml\r\nX: y", subnet) == null)
    check(UpnpLocations.allowed("http://192.168.1.1/desc.xml", null) == null)

    val identityProfile = Inventory.create("identity", "Identity")
    val idObs = Announcement(
        "Printer",
        "_ipp._tcp.",
        "192.168.10.20",
        source = "mDNS",
        identity = "printer",
        manufacturer = "Brother",
        model = "L2350DW",
        presentationUrl = "http://192.168.10.20/"
    )
    val idScanned = Inventory.append(identityProfile, listOf(idObs), 110, null, null)
    val idRow = idScanned.getJSONArray("scans").getJSONObject(0).getJSONArray("rows").getJSONObject(0)
    val idDevice = idScanned.getJSONObject("devices").getJSONObject(idRow.getString("id"))
    check(idDevice.getString("manufacturer") == "Brother")
    check(idDevice.getString("model") == "L2350DW")
    check(idRow.getString("model") == "L2350DW")
    check(idRow.getString("presentationUrl") == "http://192.168.10.20/")
    val idScanned2 = Inventory.append(
        idScanned,
        listOf(idObs.copy(manufacturer = "Other", serial = "SER-9", firmware = "1.0")),
        111,
        null,
        null
    )
    val idDevice2 = idScanned2.getJSONObject("devices").getJSONObject(idRow.getString("id"))
    check(idDevice2.getString("manufacturer") == "Brother")
    check(idDevice2.getString("model") == "L2350DW")
    check(idDevice2.getString("serial") == "SER-9")
    check(idDevice2.getString("firmware") == "1.0")
    val idRow2 = idScanned2.getJSONArray("scans").getJSONObject(0).getJSONArray("rows").getJSONObject(0)
    check(idRow2.getString("serial") == "SER-9")

    val serverOnly = Inventory.append(
        Inventory.create("srv", "Srv"),
        listOf(
            Announcement(
                "Router",
                "_ssdp._tcp.",
                "192.168.10.1",
                kind = "Router",
                source = "UPnP",
                identity = "uuid:r",
                server = "Linux/5.0 UPnP/1.0"
            )
        ),
        112,
        null,
        null
    )
    check(serverOnly.getJSONObject("devices").getJSONObject("d1").getString("firmware") == "Linux/5.0 UPnP/1.0")
    check(DeviceIdentity.fromJson(old.getJSONObject("devices").getJSONObject("d1")).isEmpty)
    check(DeviceIdentity.KEYS.none { old.getJSONObject("devices").getJSONObject("d1").has(it) })
    check(DeviceIdentity.fromJson(JSONObject("""{"manufacturer":null,"model":null}""")).isEmpty)

    // --- v0.1.6 MAC validation and Wake-on-LAN magic packet ---
    check(WakeOnLan.normalizeMac("aa:bb:cc:dd:ee:ff") == "AA:BB:CC:DD:EE:FF")
    check(WakeOnLan.normalizeMac("aa-bb-cc-dd-ee-ff") == "AA:BB:CC:DD:EE:FF")
    check(WakeOnLan.normalizeMac("AABBCCDDEEFF") == "AA:BB:CC:DD:EE:FF")
    check(WakeOnLan.normalizeMac("") == null && WakeOnLan.normalizeMac(null) == null)
    check(WakeOnLan.normalizeMac("AA:BB:CC:DD:EE") == null)
    check(WakeOnLan.normalizeMac("GG:BB:CC:DD:EE:FF") == null)
    check(WakeOnLan.normalizeMac("AA:BB:CC:DD:EE:FF:00") == null)
    val magic = WakeOnLan.magicPacket("AA:BB:CC:DD:EE:FF")!!
    check(magic.size == 102)
    check((0 until 6).all { magic[it] == 0xFF.toByte() })
    val expectedMac = byteArrayOf(
        0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte()
    )
    for (copy in 0 until 16) {
        check((0 until 6).all { magic[6 + copy * 6 + it] == expectedMac[it] })
    }
    check(WakeOnLan.magicPacket("not-a-mac") == null)
    check(WakeOnLan.broadcastAddress("192.168.1.10", 24) == "192.168.1.255")
    check(WakeOnLan.broadcastAddress("192.168.1.10", 16) == "192.168.255.255")
    check(WakeOnLan.broadcastAddress("bad", 24) == null)

    // --- v0.1.6 presence timeline derivation ---
    val timelineProfile = Inventory.create("timeline", "Timeline")
    val printer = Announcement("Study", "_ipp._tcp.", "192.168.10.2", source = "mDNS", identity = "printer")
    var tl = Inventory.append(timelineProfile, listOf(printer), 100, null, null)
    tl = Inventory.append(tl, listOf(printer), 200, null, null)
    tl = Inventory.append(tl, listOf(printer.copy(ip = "192.168.10.3")), 300, null, null)
    tl = Inventory.append(tl, emptyList(), 400, null, null)
    tl = Inventory.append(tl, listOf(printer.copy(ip = "192.168.10.3")), 500, null, null)
    val history = deviceTimeline(tl, "d1")
    check(history.totalScans == 5 && history.seenScans == 4 && history.availability == 80)
    check(history.availabilityText() == "4/5 scans · 80%")
    check(history.availabilityStatus() == "Seen")
    check(history.entries.map { it.at } == listOf(500L, 400L, 300L, 200L, 100L))
    check(history.entries.map { it.status } == listOf("Returned", "Not seen", "Seen", "Seen", "Seen"))
    check(history.entries[2].previousIp == "192.168.10.2")
    check(history.entries[1].previousIp.isEmpty() && !history.entries[1].present)
    check(history.entries[0].previousIp.isEmpty())
    check(history.hasMissedScans)
    check(history.firstSeenAt == 100L && history.lastSeenAt == 500L)
    tl.getJSONObject("devices").getJSONObject("d1").put("label", "Renamed printer")
    val renamedRows = tl.getJSONArray("scans").getJSONObject(0).getJSONArray("rows")
    for (position in 0 until renamedRows.length()) {
        val row = renamedRows.getJSONObject(position)
        if (row.optString("id") == "d1") row.put("name", "Renamed")
    }
    check(deviceTimeline(tl, "d1") == history)

    val oldBefore = old.toString()
    val oldHistory = deviceTimeline(old, "d1")
    check(oldHistory.totalScans == 1 && oldHistory.singleScan && oldHistory.seenScans == 1)
    check(oldHistory.availabilityText() == "1/1" && oldHistory.availability == 100)
    check(oldHistory.entries.single().status == "Seen")
    check(oldHistory.entries.single().at == 1L)
    check(old.toString() == oldBefore)

    val newProfile = Inventory.append(
        tl,
        listOf(
            printer.copy(
                name = "Camera",
                type = "_http._tcp.",
                identity = "camera",
                ip = "192.168.10.4"
            )
        ),
        600,
        null,
        null
    )
    val cameraRow = newProfile.getJSONArray("scans").getJSONObject(0).getJSONArray("rows")
        .objects().first { it.optString("name") == "Camera" }
    val cameraHistory = deviceTimeline(newProfile, cameraRow.getString("id"))
    check(cameraHistory.entries.first().status == "New")
    check(cameraHistory.entries.drop(1).all { it.status == "Not seen" })
    check(cameraHistory.seenScans == 1 && cameraHistory.totalScans == 6)

    val emptyTimeline = deviceTimeline(Inventory.create("none", "None"), "d1")
    check(emptyTimeline.totalScans == 0 && emptyTimeline.entries.isEmpty() && emptyTimeline.availability == 0)
    check(emptyTimeline.availabilityText() == "No history yet")
    check(emptyTimeline.availabilityStatus() == "Not seen")
    check(emptyTimeline.firstSeenAt == null && emptyTimeline.lastSeenAt == null)
    val malformed = JSONObject("""{"devices":{},"scans":[{"at":20,"rows":[]},{"at":10}]}""")
    val malformedTimeline = deviceTimeline(malformed, "d1")
    check(malformedTimeline.totalScans == 2 && malformedTimeline.seenScans == 0)
    check(malformedTimeline.entries.map { it.status } == listOf("Not seen", "Not seen"))
    check(malformedTimeline.entries.map { it.at } == listOf(20L, 10L))
    check(DeviceTimeline(emptyList(), 10, 8, 80, null, null).availabilityStatus() == "Seen")
    check(DeviceTimeline(emptyList(), 10, 7, 70, null, null).availabilityStatus() == "Returned")
    check(DeviceTimeline(emptyList(), 10, 4, 40, null, null).availabilityStatus() == "Returned")
    check(DeviceTimeline(emptyList(), 10, 3, 30, null, null).availabilityStatus() == "Not seen")
    check(DeviceTimeline(emptyList(), 1, 1, 100, null, null).availabilityText() == "1/1")
    check(DeviceTimeline(emptyList(), 0, 0, 0, null, null).availabilityText() == "No history yet")

    // --- QA regression checks: policy edges, parser edges and timeline/grouping edges ---
    check(UpnpLocations.allowed("http://192.168.1.1./desc.xml", subnet) == null)
    check(UpnpLocations.allowed("http://[::ffff:c0a8:101]/desc.xml", subnet) == null)
    check(UpnpLocations.allowed("http://192.168.1.1:0/desc.xml", subnet) == null)
    check(UpnpLocations.allowed("http://@192.168.1.1/desc.xml", subnet) == null)
    check(UpnpLocations.allowed("http://192.168.1.1:65535/desc.xml", subnet)?.port == 65535)
    check(UpnpLocations.allowed("HTTP://192.168.1.1/desc.xml", subnet) != null)
    check(!LocalSubnet("100.64.1.10", 24).isUsable)
    check(HttpBody.extract("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n005\r\nhello\r\n0\r\n\r\n".toByteArray()) == "hello")
    check(HttpBody.extract("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\nA\r\n0123456789\r\n0\r\n\r\n".toByteArray()) == "0123456789")
    check(HttpBody.extract("HTTP/1.1 200\r\nContent-Length: 2\r\n\r\nhi".toByteArray()) == "hi")
    check(UpnpDescription.parse("<root><device><manufacturer>X</manufacturer>").isEmpty)
    check(UpnpDescription.parse("<root><device><manufacturer>Acme &amp; Co</manufacturer></device></root>").manufacturer == "Acme & Co")
    check(UpnpDescription.parse(
        "<root><device><presentationURL><![CDATA[http://192.168.1.1/a?x=1&y=2]]></presentationURL></device></root>"
    ).presentationUrl == "http://192.168.1.1/a?x=1&y=2")
    check(TxtMetadata.parse(mapOf(
        "model" to byteArrayOf(),
        "md" to "FallbackModel".toByteArray()
    )).model == "FallbackModel")
    check(WakeOnLan.normalizeMac("aa:bb-cc:dd-ee:ff") == "AA:BB:CC:DD:EE:FF")
    check(WakeOnLan.broadcastAddress("192.168.1.5", 30) == "192.168.1.7")
    check(WakeOnLan.broadcastAddress("10.0.0.5", 1) == "127.255.255.255")
    check(WakeOnLan.broadcastAddress("192.168.1.5", 31) == null)
    check(WakeOnLan.broadcastAddress("192.168.1.5", 32) == null)
    val groupedIdentity = Inventory.append(Inventory.create("grouped", "Grouped"), listOf(
        Announcement("Printer", "_ipp._tcp.", "192.168.1.7", source = "mDNS", identity = "a", model = "ModelX"),
        Announcement("Printer", "_http._tcp.", "192.168.1.7", source = "UPnP", identity = "b", manufacturer = "MakerY")
    ), 120, null, null)
    val groupedRow = groupedIdentity.getJSONArray("scans").getJSONObject(0).getJSONArray("rows").getJSONObject(0)
    check(groupedRow.optString("model") == "ModelX" && groupedRow.optString("manufacturer") == "MakerY")
    val badUrlProfile = Inventory.append(Inventory.create("badurl", "BadUrl"), listOf(
        Announcement("D", "_http._tcp.", "192.168.1.8", source = "mDNS", identity = "x", presentationUrl = "javascript:alert(1)")
    ), 121, null, null)
    check(!badUrlProfile.getJSONObject("devices").getJSONObject("d1").has("presentationUrl"))
    // A device first appearing in a middle retained scan is New at that scan.
    val midProfile = JSONObject("""{"devices":{"d1":{"id":"d1","first":200}},"scans":[{"at":300,"rows":[]},{"at":200,"rows":[{"id":"d1","ip":"192.168.1.2"}]},{"at":100,"rows":[]}]}""")
    val midHistory = deviceTimeline(midProfile, "d1")
    check(midHistory.entries.map { it.status } == listOf("Not seen", "New", "Not seen"))
    check(deviceTimeline(JSONObject("{}"), "d1").totalScans == 0)
    // Regression: an oversized chunked length must return null, not throw.
    val overflowResult = runCatching {
        HttpBody.extract("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n7fffffff\r\nhello\r\n0\r\n\r\n".toByteArray())
    }
    check(overflowResult.isSuccess && overflowResult.getOrNull() == null) { "chunked overflow must return null, not throw" }
    // Regression: presentation URLs up to the 300-char cap must survive parsing intact.
    val longPresentation = "http://192.168.1.1:8080/" + "a".repeat(150)
    check(longPresentation.length == 174)
    check(UpnpDescription.parse(
        "<root><device><presentationURL>$longPresentation</presentationURL></device></root>"
    ).presentationUrl == longPresentation) { "UPnP presentation URL truncated" }
    check(TxtMetadata.parse(mapOf(
        "presentationurl" to longPresentation.toByteArray()
    )).presentationUrl == longPresentation) { "TXT presentation URL truncated" }

    // --- v0.1.7 profile validation and normalization ---
    val legacyBefore = old.toString()
    val legacyCheck = ProfileSafety.normalize(old)
    check(legacyCheck.valid && legacyCheck.issues.isEmpty()) { "complete legacy profile must normalize without issues: ${legacyCheck.issues}" }
    check(old.toString() == legacyBefore)
    val legacyNormalized = legacyCheck.profile!!
    check(legacyNormalized.getJSONObject("devices").getJSONObject("d1").getString("note") == "Desk")
    check(legacyNormalized.getJSONObject("devices").getJSONObject("d1").getString("label") == "My printer")
    check(legacyNormalized.getJSONArray("scans").length() == 1)
    check(ProfileSafety.normalize(JSONObject("{}")).profile == null)
    check(ProfileSafety.normalize(JSONObject("""{"id":"x"}""")).profile == null)
    check(ProfileSafety.parse("not json").profile == null)
    check(ProfileSafety.parse("").profile == null)

    val minimal = JSONObject("""{"id":"minimal","name":"Minimal"}""")
    val minimalBefore = minimal.toString()
    val minimalCheck = ProfileSafety.normalize(minimal)
    check(minimalCheck.valid)
    check(minimal.toString() == minimalBefore)
    check(minimalCheck.profile!!.getInt("sequence") == 0)
    check(minimalCheck.profile.getJSONObject("devices").length() == 0)
    check(minimalCheck.profile.getJSONArray("scans").length() == 0)
    check(minimalCheck.issues.contains("missing_sequence"))

    val sparseDevice = JSONObject("""{"id":"sparse","name":"Sparse","devices":{"d1":{"id":"d1"}},"scans":[{"at":10,"rows":[]}]}""")
    val sparseCheck = ProfileSafety.normalize(sparseDevice)
    val sparseNormalized = sparseCheck.profile!!
    val sparseD1 = sparseNormalized.getJSONObject("devices").getJSONObject("d1")
    check(sparseCheck.valid && sparseCheck.issues.any { it.startsWith("missing_device") })
    check(sparseD1.getJSONArray("keys").length() == 0)
    check(sparseD1.getLong("first") == 0L && sparseD1.getLong("last") == 0L)
    check(sparseD1.getString("label") == "" && sparseD1.getString("icon") == "" && sparseD1.getString("note") == "")
    check(sparseNormalized.getInt("sequence") == 1)

    val orphanRaw = JSONObject("""{"id":"orphan","name":"Orphan","sequence":0,"devices":{},"scans":[{"at":30,"rows":[{"id":"d7","name":"Lost","ip":"192.0.2.7","types":[],"kind":"Device"}]},{"at":20,"rows":[]}]}""")
    val orphanBefore = orphanRaw.toString()
    val orphanCheck = ProfileSafety.normalize(orphanRaw)
    check(orphanRaw.toString() == orphanBefore)
    check(orphanCheck.valid && orphanCheck.issues.contains("orphan_row"))
    check(orphanCheck.profile!!.getJSONObject("devices").has("d7"))
    check(orphanCheck.profile.getInt("sequence") == 7)
    val orphanCompare = Inventory.compare(orphanCheck.profile, 0, 1)
    check(orphanCompare.size == 1 && orphanCompare[0].status == "New")
    val rawOrphanCompare = runCatching { Inventory.compare(orphanRaw, 0, 1) }
    check(rawOrphanCompare.isSuccess && rawOrphanCompare.getOrNull()!!.single().status == "Returned")

    val scans55 = JSONArray()
    for (i in 1..55) {
        scans55.put(JSONObject().put("at", i).put("rows", JSONArray()))
    }
    val unordered = JSONObject().put("id", "unordered").put("name", "Unordered")
        .put("devices", JSONObject()).put("scans", scans55).put("sequence", 0)
    val unorderedCheck = ProfileSafety.normalize(unordered)
    check(unorderedCheck.issues.contains("scan_order") && unorderedCheck.issues.contains("too_many_scans"))
    val normalizedScans = unorderedCheck.profile!!.getJSONArray("scans")
    check(normalizedScans.length() == 50)
    check(normalizedScans.getJSONObject(0).getLong("at") == 55L)
    check(normalizedScans.getJSONObject(49).getLong("at") == 6L)
    check(scans55.length() == 55)

    // --- v0.1.7 backup policy and restore planning ---
    val currentBody = JSONObject("""{"id":"p1","name":"Current","sequence":0,"devices":{},"scans":[]}""").toString()
    val previousBody = JSONObject("""{"id":"p1","name":"Previous","sequence":0,"devices":{},"scans":[]}""").toString()
    check(!ProfileBackups.shouldStorePrevious(null, currentBody))
    check(!ProfileBackups.shouldStorePrevious("", currentBody))
    check(!ProfileBackups.shouldStorePrevious(currentBody, currentBody))
    check(ProfileBackups.shouldStorePrevious(currentBody, previousBody))
    val decodeValid = ProfileBackups.decodeBackup("p1", currentBody, 123L)
    check(decodeValid != null && decodeValid.body == currentBody && decodeValid.savedAt == 123L)
    check(ProfileBackups.decodeBackup("p2", currentBody, 123L) == null)
    check(ProfileBackups.decodeBackup("p1", "bad", 123L) == null)
    check(ProfileBackups.decodeBackup("p1", currentBody, 0L) == null)
    val restore = ProfileBackups.restorePlan("p1", currentBody, previousBody)
    check(restore != null && restore.restored.getString("name") == "Previous")
    check(restore!!.backupOfCurrent == currentBody)
    check(ProfileBackups.restorePlan("p1", currentBody, currentBody.replace("p1", "p2")) == null)
    check(ProfileBackups.restorePlan("p1", currentBody, "broken") == null)
    val restoreFromInvalidCurrent = ProfileBackups.restorePlan("p1", null, previousBody)
    check(restoreFromInvalidCurrent != null && restoreFromInvalidCurrent.backupOfCurrent == null)

    // --- v0.1.7 backup envelope, import planning and CSV ---
    val richAnnouncement = Announcement(
        "Study Printer", "_ipp._tcp.", "192.0.2.55", kind = "Printer", source = "mDNS",
        identity = "printer-1", mac = "00:00:0C:AA:BB:CC", manufacturer = "Brother",
        model = "L2350DW", modelNumber = "MN-7", serial = "SER-7", firmware = "1.2.3",
        presentationUrl = "http://192.0.2.55/"
    )
    val richDiagnostics = ScanDiagnostics(
        probes = listOf(doneMdns, doneSsdp, doneSweep, ProbeResult(Probe.DNS, ProbePhase.DONE, count = 1, durationMs = 1000)),
        durationMs = 7000
    )
    var richProfile = Inventory.append(
        Inventory.create("rich-id", "Rich, \"Home\""),
        listOf(richAnnouncement),
        500,
        -48,
        5180,
        richDiagnostics
    )
    richProfile.getJSONObject("devices").getJSONObject("d1")
        .put("label", "Line 1, \"quoted\"\nLine 2")
        .put("icon", "Printer")
        .put("note", "Desk, \"near\" window\nrow 2")
        .put("customFuture", "keep-me")
    richProfile.put("customProfileField", "kept")
    val secondProfile = Inventory.append(
        Inventory.create("second-id", "Guest"),
        listOf(Announcement("Router", "_ssdp._tcp.", "192.0.2.1", kind = "Router", source = "UPnP", identity = "uuid:r")),
        501, -60, 2412
    )
    val serialized = BackupFormat.serialize(listOf(richProfile, secondProfile), 1700000000000L, "0.1.7")
    val envelope = JSONObject(serialized)
    check(envelope.getInt("schema") == 1)
    check(envelope.getLong("exportedAt") == 1700000000000L)
    check(envelope.getString("appVersion") == "0.1.7")
    check(envelope.getJSONArray("profiles").length() == 2)
    val parsed = BackupFormat.parse(serialized)
    check(parsed is BackupParse.Success)
    val parsedSuccess = parsed as BackupParse.Success
    check(parsedSuccess.profiles.size == 2 && parsedSuccess.exportedAt == 1700000000000L && parsedSuccess.appVersion == "0.1.7")
    val roundTripRich = parsedSuccess.profiles[0]
    val roundTripDevice = roundTripRich.getJSONObject("devices").getJSONObject("d1")
    check(roundTripRich.getString("name") == "Rich, \"Home\"")
    check(roundTripRich.getString("customProfileField") == "kept")
    check(roundTripDevice.getString("label") == "Line 1, \"quoted\"\nLine 2")
    check(roundTripDevice.getString("note") == "Desk, \"near\" window\nrow 2")
    check(roundTripDevice.getString("mac") == "00:00:0C:AA:BB:CC")
    check(roundTripDevice.getString("vendor") == "Cisco Systems, Inc")
    check(roundTripDevice.getString("manufacturer") == "Brother")
    check(roundTripDevice.getString("model") == "L2350DW")
    check(roundTripDevice.getString("modelNumber") == "MN-7")
    check(roundTripDevice.getString("serial") == "SER-7")
    check(roundTripDevice.getString("firmware") == "1.2.3")
    check(roundTripDevice.getString("presentationUrl") == "http://192.0.2.55/")
    check(roundTripDevice.getLong("lastConfirmedAt") == 500L)
    check(roundTripDevice.getString("customFuture") == "keep-me")
    val roundTripScan = roundTripRich.getJSONArray("scans").getJSONObject(0)
    check(roundTripScan.getInt("signal") == -48 && roundTripScan.getInt("band") == 5180)
    val roundTripDiagnostics = ScanDiagnostics.fromScan(roundTripScan)
    check(roundTripDiagnostics != null && roundTripDiagnostics.durationMs == 7000L)
    check(roundTripScan.getJSONArray("rows").getJSONObject(0).getString("serial") == "SER-7")

    val malformedBackup = BackupFormat.parse("not a backup")
    check(malformedBackup is BackupParse.Failure && malformedBackup.error == BackupError.MALFORMED)
    check((malformedBackup as BackupParse.Failure).message == "Not a valid LANblik backup.")
    check(BackupFormat.parse("").errorOrNull() == BackupError.MALFORMED)
    check(BackupFormat.parse("""{"schema":"1","profiles":[]}""").errorOrNull() == BackupError.MALFORMED)
    check(BackupFormat.parse("""{"schema":2,"profiles":[]}""").errorOrNull() == BackupError.UNKNOWN_SCHEMA)
    check(BackupFormat.parse("""{"schema":1}""").errorOrNull() == BackupError.MALFORMED)
    check(BackupFormat.parse("""{"schema":1,"profiles":[]}""").errorOrNull() == BackupError.EMPTY)
    check(BackupFormat.parse("""{"schema":1,"profiles":[{"id":"p"}]}""").errorOrNull() == BackupError.MALFORMED)
    check(BackupFormat.parse(ByteArray(BackupFormat.MAX_BYTES + 1)).errorOrNull() == BackupError.TOO_LARGE)
    val unknownSchema = BackupFormat.parse("""{"schema":9,"profiles":[]}""") as BackupParse.Failure
    check(unknownSchema.message.contains("newer LANblik version"))

    check(BackupImport.uniqueName("Home", listOf("Home")) == "Home (imported)")
    check(BackupImport.uniqueName("home", listOf("Home")) == "home (imported)")
    check(BackupImport.uniqueName("Home", listOf("Home", "Home (imported)")) == "Home (imported 2)")
    check(BackupImport.uniqueName("Work", listOf("Home")) == "Work")
    val longName = "N".repeat(40)
    val longImported = BackupImport.uniqueName(longName, listOf(longName))
    check(longImported.length <= 40 && longImported.endsWith(" (imported)"))

    var generated = 0
    val existingProfiles = listOf(
        Inventory.create("p1", "Home"),
        Inventory.create("p9", "Home (imported)")
    )
    val importSource = listOf(
        JSONObject(richProfile.toString()).put("id", "p1").put("name", "Home"),
        Inventory.create("p2", "home").put("custom", 5),
        Inventory.create("p1", "Work")
    )
    val plan = BackupImport.plan(importSource, existingProfiles) { "new-${++generated}" }
    check(plan.profileCount == 3)
    check(plan.deviceCount == 1 && plan.scanCount == 1)
    check(plan.profiles.map { it.getString("name") } == listOf("Home (imported 2)", "home (imported 3)", "Work"))
    check(plan.profiles[0].getString("id") == "new-1")
    check(plan.profiles[1].getString("id") == "p2" && plan.profiles[1].getInt("custom") == 5)
    check(plan.profiles[2].getString("id") == "new-2")
    check(plan.regeneratedIds == 2)
    check(plan.renamed.size == 2)
    check(existingProfiles.map { it.getString("id") } == listOf("p1", "p9"))
    check(plan.profiles[0].getJSONObject("devices").getJSONObject("d1").getString("customFuture") == "keep-me")

    check(InventoryCsv.escape("plain") == "plain")
    check(InventoryCsv.escape("a,b") == "\"a,b\"")
    check(InventoryCsv.escape("a\"b") == "\"a\"\"b\"")
    check(InventoryCsv.escape("a\nb") == "\"a\nb\"")
    check(InventoryCsv.escape("a\r\nb") == "\"a\r\nb\"")
    val csv = InventoryCsv.export(richProfile)
    check(csv.startsWith("Name,Type,Status,IP,MAC,Vendor,Manufacturer,Model,Notes\r\n"))
    check(csv.contains("\"Line 1, \"\"quoted\"\"\nLine 2\""))
    check(csv.contains("192.0.2.55"))
    check(csv.contains("00:00:0C:AA:BB:CC"))
    check(csv.contains("Cisco Systems, Inc"))
    check(csv.contains("Brother"))
    check(csv.contains("L2350DW"))
    check(csv.contains("\"Desk, \"\"near\"\" window\nrow 2\""))
    check(InventoryCsv.export(null) == "Name,Type,Status,IP,MAC,Vendor,Manufacturer,Model,Notes\r\n")
    check(InventoryCsv.export(Inventory.create("empty", "Empty")) == "Name,Type,Status,IP,MAC,Vendor,Manufacturer,Model,Notes\r\n")
    val latestOnlyProfile = Inventory.append(
        Inventory.append(
            Inventory.create("csv", "CSV"),
            listOf(Announcement("Old Device", "_ipp._tcp.", "192.0.2.70", source = "mDNS", identity = "old")),
            10, null, null
        ),
        listOf(Announcement("New Device", "_http._tcp.", "192.0.2.71", source = "mDNS", identity = "new")),
        20, null, null
    )
    val latestCsv = InventoryCsv.export(latestOnlyProfile)
    check(latestCsv.contains("New Device") && !latestCsv.contains("Old Device"))
    check(latestCsv.lines().filter { it.isNotEmpty() }.size == 2)

    // --- v0.1.7 redacted shareable snapshot ---
    val snapshotProfile = Inventory.append(
        Inventory.create("snap", "Home Network"),
        listOf(richAnnouncement.copy(name = "Study Printer", ip = "192.0.2.55")),
        1000, null, null
    )
    val redacted = DeviceSnapshot.build(snapshotProfile, 0, 1, SnapshotOptions(), "Today")
    check(redacted.hasDevices && redacted.deviceCount == 1 && redacted.hasScan)
    check(redacted.text.startsWith("LANblik snapshot\nProfile: Home Network\nScan: Today\n"))
    check(redacted.text.contains("1. Study Printer - Printer - Baseline"))
    check(redacted.text.contains("   Vendor: Cisco Systems, Inc"))
    check(redacted.text.contains("IP hidden") && redacted.text.contains("MAC hidden"))
    check(!redacted.text.contains("192.0.2.55") && !redacted.text.contains("00:00:0C:AA:BB:CC"))
    val withIp = DeviceSnapshot.build(snapshotProfile, 0, 1, SnapshotOptions(includeIp = true), "Today")
    check(withIp.text.contains("192.0.2.55") && withIp.text.contains("IP included"))
    check(!withIp.text.contains("00:00:0C:AA:BB:CC"))
    val snapshotMac = DeviceSnapshot.build(snapshotProfile, 0, 1, SnapshotOptions(includeMac = true), "Today")
    check(snapshotMac.text.contains("00:00:0C:AA:BB:CC") && snapshotMac.text.contains("MAC included"))
    check(!snapshotMac.text.contains("192.0.2.55"))
    val withBoth = DeviceSnapshot.build(snapshotProfile, 0, 1, SnapshotOptions(true, true), "Today")
    check(withBoth.text.contains("192.0.2.55") && withBoth.text.contains("00:00:0C:AA:BB:CC"))
    val noScan = DeviceSnapshot.build(Inventory.create("none", "None"), 0, 1, SnapshotOptions(), "")
    check(!noScan.hasDevices && !noScan.hasScan)
    check(noScan.text.contains("No devices to share yet. Run a scan first."))
    val zeroScan = DeviceSnapshot.build(
        Inventory.append(Inventory.create("zero", "Zero"), emptyList(), 5, null, null),
        0, 1, SnapshotOptions(), "Today"
    )
    check(zeroScan.hasScan && !zeroScan.hasDevices && zeroScan.text.contains("No devices were found in this view."))
    val singleLineName = JSONObject(
        """{"id":"snap2","name":"Snap","sequence":1,"devices":{"d1":{"id":"d1","first":1,"last":1,"keys":[],"label":"Bad\nName","icon":"","note":""}},"scans":[{"at":1,"rows":[{"id":"d1","name":"x","ip":"","kind":"Device","types":[],"sources":[]}]}]}"""
    )
    val cleanLine = DeviceSnapshot.build(singleLineName, 0, 1, SnapshotOptions(), "Now")
    check(cleanLine.text.contains("1. Bad Name - Device - Baseline"))
    val bigDevices = JSONObject()
    val bigRows = JSONArray()
    for (i in 0 until 300) {
        val id = "d$i"
        bigDevices.put(id, JSONObject().put("id", id).put("first", 1L).put("last", 1L)
            .put("keys", JSONArray()).put("label", "Device number $i with a moderately long name").put("icon", "").put("note", ""))
        bigRows.put(JSONObject().put("id", id).put("name", "name $i").put("ip", "10.0.0.${i % 250}")
            .put("kind", "Device").put("types", JSONArray()).put("sources", JSONArray()))
    }
    val bigProfile = JSONObject().put("id", "big").put("name", "Big").put("sequence", 300)
        .put("devices", bigDevices).put("scans", JSONArray().put(JSONObject().put("at", 1L).put("rows", bigRows)))
    val truncated = DeviceSnapshot.build(bigProfile, 0, 1, SnapshotOptions(), "Now")
    check(truncated.deviceCount == 300)
    check(truncated.text.length <= DeviceSnapshot.MAX_LENGTH)
    check(truncated.text.contains("snapshot shortened"))
    check(!redacted.text.contains("192.0.2.55") && !withBoth.text.contains("IP hidden"))

    // --- Watchlist state, compatibility and presence-change summary ---
    check(!Watchlist.isWatched(null))
    check(!Watchlist.isWatched(JSONObject()))
    val legacyDevice = JSONObject("""{"id":"d1","first":1,"last":1,"keys":[],"label":"Old","icon":"","note":""}""")
    check(!Watchlist.isWatched(legacyDevice))
    check(PortInspector.parse(legacyDevice) == null)
    val legacyProfile = testProfile(
        "legacy",
        JSONObject().put("d1", legacyDevice),
        testScan(10, testRow("d1", "Old", "192.0.2.9"))
    )
    check(Watchlist.watchedCount(legacyProfile) == 0)
    check(Watchlist.entries(legacyProfile, 0, 1).isEmpty())
    check(Baseline.pinnedCount(legacyProfile) == 0)
    val legacyScanList = legacyProfile.getJSONArray("scans").objects()
    check(Baseline.defaultBaselineIndex(legacyScanList, 0) == Baseline.NO_BASELINE)
    val legacyUnexpected = Baseline.unexpectedDevices(legacyProfile, 0)
    check(!legacyUnexpected.hasBaseline && legacyUnexpected.count == 0)
    check(legacyUnexpected.baselineIndex == Baseline.NO_BASELINE)

    val watchDevices = JSONObject()
        .put("d1", testDevice("d1", 10, 20, label = "NAS", icon = "Storage", watch = true))
        .put("d2", testDevice("d2", 10, 10, watch = true))
    val watchProfile = testProfile(
        "watch",
        watchDevices,
        testScan(20, testRow("d1", "NAS-renamed", "192.0.2.21", "Storage")),
        testScan(
            10,
            testRow("d1", "NAS", "192.0.2.20", "Storage"),
            testRow("d2", "Printer", "192.0.2.22", "Printer")
        )
    )
    check(Watchlist.watchedCount(watchProfile) == 2)
    val watchEntries = Watchlist.entries(watchProfile, 0, 1)
    check(watchEntries.map { it.deviceId } == listOf("d1", "d2"))
    val nasEntry = watchEntries[0]
    check(nasEntry.name == "NAS" && nasEntry.ip == "192.0.2.21" && nasEntry.kind == "Storage")
    check(nasEntry.present && nasEntry.status == "Seen" && nasEntry.lastSeenAt == 20L)
    val printerEntry = watchEntries[1]
    check(printerEntry.name == "Printer" && printerEntry.ip == "192.0.2.22" && printerEntry.kind == "Printer")
    check(!printerEntry.present && printerEntry.status == "Not seen" && printerEntry.lastSeenAt == 10L)

    val unwatchOne = Watchlist.setWatched(watchProfile, "d1", false)
    check(Watchlist.isWatched(watchProfile.getJSONObject("devices").getJSONObject("d1")))
    check(!Watchlist.isWatched(unwatchOne.getJSONObject("devices").getJSONObject("d1")))
    check(Watchlist.watchedCount(unwatchOne) == 1)
    check(Watchlist.setWatched(watchProfile, "missing", true).toString() == watchProfile.toString())
    val unwatchBoth = Watchlist.setWatched(
        Watchlist.setWatched(watchProfile, "d1", false),
        "d2",
        false
    )
    check(Watchlist.entries(unwatchBoth, 0, 1).isEmpty())

    val normalizedWatch = ProfileSafety.normalize(watchProfile).profile!!
    check(Watchlist.watchedCount(normalizedWatch) == 2)
    check(Watchlist.isWatched(normalizedWatch.getJSONObject("devices").getJSONObject("d1")))
    val normalizedLegacy = ProfileSafety.normalize(legacyProfile).profile!!
    check(Watchlist.watchedCount(normalizedLegacy) == 0)
    check(PortInspector.parse(normalizedLegacy.getJSONObject("devices").getJSONObject("d1")) == null)

    var watchedHistory = Inventory.append(
        Inventory.create("wr", "Watched retention"),
        listOf(Announcement("NAS", "_http._tcp.", "192.0.2.30", source = "mDNS", identity = "nas")),
        1, -50, 5180
    )
    val watchedId = watchedHistory.getJSONArray("scans").getJSONObject(0)
        .getJSONArray("rows").getJSONObject(0).getString("id")
    watchedHistory = Watchlist.setWatched(watchedHistory, watchedId, true)
    var watchedTime = 2L
    repeat(55) {
        watchedHistory = Inventory.append(watchedHistory, emptyList(), watchedTime, null, null)
        watchedTime++
    }
    check(watchedHistory.getJSONArray("scans").length() == 50)
    check(watchedHistory.getJSONObject("devices").has(watchedId))
    val staleEntries = Watchlist.entries(watchedHistory, 0, 1)
    check(staleEntries.size == 1 && !staleEntries.single().present)
    check(staleEntries.single().status == PresenceStatus.NOT_SEEN)
    val unwatchedHistory = Watchlist.setWatched(watchedHistory, watchedId, false)
    val prunedHistory = Inventory.append(unwatchedHistory, emptyList(), watchedTime, null, null)
    check(!prunedHistory.getJSONObject("devices").has(watchedId))

    val changesDevices = JSONObject()
        .put("d1", testDevice("d1", 1, 100, label = "Missing", watch = true))
        .put("d2", testDevice("d2", 1, 200, label = "Stable", watch = true))
        .put("d3", testDevice("d3", 50, 200, label = "Returned", watch = true))
        .put("d4", testDevice("d4", 200, 200, label = "New", watch = true))
        .put("d5", testDevice("d5", 1, 50, label = "Offline", watch = true))
        .put("d6", testDevice("d6", 200, 200, label = "Unwatched", watch = false))
        .put("d7", testDevice("d7", 200, 200, watch = true))
    val changesProfile = testProfile(
        "changes",
        changesDevices,
        testScan(
            200,
            testRow("d2", "Stable", "192.0.2.2"),
            testRow("d3", "Returned", "192.0.2.3"),
            testRow("d4", "New", "192.0.2.4"),
            testRow("d6", "Unwatched", "192.0.2.6"),
            testRow("d7", "Cam-New", "192.0.2.7", "Media")
        ),
        testScan(
            100,
            testRow("d1", "Missing", "192.0.2.1"),
            testRow("d2", "Stable", "192.0.2.2")
        )
    )
    val changes = Watchlist.changes(changesProfile, 0, 1)
    check(!changes.baseline && changes.hasChanges)
    check(changes.changes.map { it.deviceId to it.kind } == listOf(
        "d7" to WatchChangeKind.NEWLY_SEEN,
        "d1" to WatchChangeKind.MISSING,
        "d4" to WatchChangeKind.NEWLY_SEEN,
        "d3" to WatchChangeKind.RETURNED
    ))
    check(changes.changes.first { it.deviceId == "d7" }.name == "Cam-New")
    check(changes.summary() == "4 watched changes: Cam-New newly seen, Missing missing, New newly seen, Returned returned")

    val singleChange = Watchlist.changes(
        testProfile(
            "one",
            JSONObject().put("d1", testDevice("d1", 1, 100, label = "NAS", watch = true)),
            testScan(200),
            testScan(100, testRow("d1", "NAS"))
        ),
        0, 1
    )
    check(singleChange.summary() == "1 watched change: NAS missing")

    val firstScanOnly = testProfile(
        "first",
        JSONObject().put("d1", testDevice("d1", 10, 10, label = "NAS", watch = true)),
        testScan(10, testRow("d1", "NAS"))
    )
    val baselineChanges = Watchlist.changes(firstScanOnly, 0, 1)
    check(baselineChanges.baseline && !baselineChanges.hasChanges && baselineChanges.summary().isEmpty())
    val emptyChanges = Watchlist.changes(Inventory.create("empty", "Empty"), 0, 1)
    check(!emptyChanges.baseline && !emptyChanges.hasChanges && emptyChanges.summary().isEmpty())

    // --- Pinned baseline retention, comparison index and unexpected devices ---
    val capScans = (0 until 6).map { offset -> testScan(60L - offset * 10) }
    val capProfile = testProfile("cap", JSONObject(), *capScans.toTypedArray())
    var pinnedProfile = capProfile
    for (i in 0 until 5) {
        val result = Baseline.setPinned(pinnedProfile, i, true)
        check(result.ok && result.changed)
        pinnedProfile = result.profile
    }
    check(Baseline.pinnedCount(pinnedProfile) == 5)
    check(Baseline.pinnedCount(capProfile) == 0)
    val sixthPin = Baseline.setPinned(pinnedProfile, 5, true)
    check(!sixthPin.ok && !sixthPin.changed && sixthPin.error?.contains("max 5") == true)
    check(sixthPin.profile.toString() == pinnedProfile.toString())
    val unpinMiddle = Baseline.setPinned(pinnedProfile, 2, false)
    check(unpinMiddle.ok && Baseline.pinnedCount(unpinMiddle.profile) == 4)
    val sixthAfterUnpin = Baseline.setPinned(unpinMiddle.profile, 5, true)
    check(sixthAfterUnpin.ok && Baseline.pinnedCount(sixthAfterUnpin.profile) == 5)
    val missingPin = Baseline.setPinned(pinnedProfile, 99, true)
    check(!missingPin.ok && missingPin.error == "Scan not found.")
    val normalizedPins = ProfileSafety.normalize(pinnedProfile).profile!!
    check(Baseline.pinnedCount(normalizedPins) == 5)

    val sixtyScans = (1..60).map { time ->
        testScan(time.toLong()).put("pinned", time == 1 || time == 30)
    }
    val retainedSixty = Baseline.retainScans(sixtyScans, 50)
    check(retainedSixty.size == 50)
    check(retainedSixty.count { Baseline.isPinned(it) } == 2)
    check(retainedSixty.map { it.optLong("at") } == ((60 downTo 12).map { it.toLong() } + 1L))
    check(retainedSixty.none { it.optLong("at") == 2L })
    val retainedUnpinned = Baseline.retainScans((1..60).map { testScan(it.toLong()) }, 50)
    check(retainedUnpinned.size == 50)
    check(retainedUnpinned.map { it.optLong("at") } == (60 downTo 11).map { it.toLong() })

    var pinnedHistory = Inventory.append(
        Inventory.create("ph", "Pinned history"),
        listOf(Announcement("PinnedOnly", "_http._tcp.", "192.0.2.50", source = "mDNS", identity = "pinned-only")),
        1, -50, 5180
    )
    val pinnedOnlyId = pinnedHistory.getJSONArray("scans").getJSONObject(0)
        .getJSONArray("rows").getJSONObject(0).getString("id")
    val pinHistory = Baseline.setPinned(pinnedHistory, 0, true)
    check(pinHistory.ok)
    pinnedHistory = pinHistory.profile
    var pinnedTime = 2L
    repeat(55) {
        pinnedHistory = Inventory.append(pinnedHistory, emptyList(), pinnedTime, null, null)
        pinnedTime++
    }
    val keptPinnedScans = pinnedHistory.getJSONArray("scans")
    check(keptPinnedScans.length() == 50)
    check(Baseline.pinnedCount(pinnedHistory) == 1)
    check(keptPinnedScans.getJSONObject(0).optLong("at") == 56L)
    check(keptPinnedScans.getJSONObject(49).optLong("at") == 1L)
    check(Baseline.isPinned(keptPinnedScans.getJSONObject(49)))
    check(pinnedHistory.getJSONObject("devices").has(pinnedOnlyId))
    val clearedPin = Baseline.setPinned(pinnedHistory, 49, false)
    check(clearedPin.ok)
    val afterEviction = Inventory.append(clearedPin.profile, emptyList(), 57, null, null)
    val evictedScans = afterEviction.getJSONArray("scans")
    check(evictedScans.length() == 50 && Baseline.pinnedCount(afterEviction) == 0)
    check(evictedScans.getJSONObject(0).optLong("at") == 57L)
    check(evictedScans.getJSONObject(49).optLong("at") == 8L)
    check(!afterEviction.getJSONObject("devices").has(pinnedOnlyId))

    var baselineProfile = Inventory.append(
        Inventory.create("bp", "Baseline compare"),
        listOf(Announcement("Guest", "_http._tcp.", "192.0.2.40", source = "mDNS", identity = "guest")),
        5, -50, 5180
    )
    baselineProfile = Inventory.append(
        baselineProfile,
        listOf(Announcement("Router", "_ssdp._tcp.", "192.0.2.41", kind = "Router", source = "UPnP", identity = "router")),
        10, -50, 5180
    )
    val pinRouter = Baseline.setPinned(baselineProfile, 0, true)
    check(pinRouter.ok)
    baselineProfile = pinRouter.profile
    baselineProfile = Inventory.append(
        baselineProfile,
        listOf(
            Announcement("Router", "_ssdp._tcp.", "192.0.2.41", kind = "Router", source = "UPnP", identity = "router"),
            Announcement("Guest", "_http._tcp.", "192.0.2.40", source = "mDNS", identity = "guest"),
            Announcement("Camera", "_rtsp._tcp.", "192.0.2.42", source = "mDNS", identity = "camera")
        ),
        15, -50, 5180
    )
    val baselineScanList = baselineProfile.getJSONArray("scans").objects()
    check(baselineScanList.map { it.optLong("at") } == listOf(15L, 10L, 5L))
    check(Baseline.isPinned(baselineScanList[1]))
    check(Baseline.defaultBaselineIndex(baselineScanList, 0) == 1)
    check(Baseline.defaultBaselineIsPinned(baselineScanList, 0))
    check(Baseline.defaultBaselineIndex(baselineScanList, 1) == 2)
    check(!Baseline.defaultBaselineIsPinned(baselineScanList, 1))
    check(Baseline.defaultBaselineIndex(emptyList(), 0) == Baseline.NO_BASELINE)
    check(Baseline.defaultBaselineIndex(baselineScanList, 7) == Baseline.NO_BASELINE)
    val comparedPinned = Inventory.compare(baselineProfile, 0, 1)
    check(comparedPinned.associate { it.data.optString("name") to it.status } ==
        mapOf("Router" to "Seen", "Guest" to "Returned", "Camera" to "New"))
    val normalizedBaseline = ProfileSafety.normalize(baselineProfile).profile!!
    check(Baseline.pinnedCount(normalizedBaseline) == 1)
    val baselineUnexpected = Baseline.unexpectedDevices(normalizedBaseline, 0)
    check(baselineUnexpected.hasBaseline && baselineUnexpected.baselineIndex == 1)
    check(baselineUnexpected.baselineAt == 10L)

    val legacyTwo = Inventory.append(
        Inventory.append(
            Inventory.create("lu", "Legacy"),
            listOf(Announcement("A", "_http._tcp.", "192.0.2.60", source = "mDNS", identity = "a")),
            1, null, null
        ),
        listOf(Announcement("B", "_http._tcp.", "192.0.2.61", source = "mDNS", identity = "b")),
        2, null, null
    )
    check(Baseline.pinnedCount(legacyTwo) == 0)
    check(Baseline.defaultBaselineIndex(legacyTwo.getJSONArray("scans").objects(), 0) == 1)
    val legacyTwoUnexpected = Baseline.unexpectedDevices(legacyTwo, 0)
    check(!legacyTwoUnexpected.hasBaseline && legacyTwoUnexpected.devices.isEmpty())

    val unexpectedDevicesMap = JSONObject()
        .put("d1", testDevice("d1", 1, 20, label = "Known Router", icon = "Router"))
        .put("d2", testDevice("d2", 20, 20, label = "Mystery Cam", icon = "Camera"))
        .put("d3", testDevice("d3", 20, 20))
    val pinnedAt10 = testScan(10, testRow("d1", "Router-row", "192.0.2.1", "Router")).put("pinned", true)
    val latestAt20 = testScan(
        20,
        testRow("d1", "Router-row", "192.0.2.1", "Router"),
        testRow("d2", "Cam-row", "192.0.2.2", "Media"),
        testRow("d3", "Unknown-row", "192.0.2.3", "Device")
    )
    val unexpectedProfile = testProfile("unexpected", unexpectedDevicesMap, latestAt20, pinnedAt10)
    val unexpected = Baseline.unexpectedDevices(unexpectedProfile, 0)
    check(unexpected.hasBaseline && unexpected.baselineIndex == 1 && unexpected.baselineAt == 10L)
    check(unexpected.count == 2 && unexpected.devices.map { it.id } == listOf("d2", "d3"))
    val mystery = unexpected.devices[0]
    check(mystery.name == "Mystery Cam" && mystery.ip == "192.0.2.2" && mystery.kind == "Camera")
    val unknownUnexpected = unexpected.devices[1]
    check(unknownUnexpected.name == "Unknown-row" && unknownUnexpected.ip == "192.0.2.3")
    check(unknownUnexpected.kind == "Device")

    val pinnedLatestProfile = testProfile(
        "pinnedlatest",
        JSONObject().put("d1", testDevice("d1", 10, 10, label = "Router", icon = "Router")),
        testScan(10, testRow("d1", "Router", "192.0.2.1", "Router")).put("pinned", true)
    )
    val noUnexpected = Baseline.unexpectedDevices(pinnedLatestProfile, 0)
    check(noUnexpected.hasBaseline && noUnexpected.count == 0 && noUnexpected.baselineIndex == 0)
    val missingLatest = Baseline.unexpectedDevices(unexpectedProfile, 9)
    check(!missingLatest.hasBaseline && missingLatest.devices.isEmpty())

    val manyScans = JSONArray()
    for (time in 1..55) {
        manyScans.put(testScan(time.toLong()).put("pinned", time == 1))
    }
    val manyProfile = JSONObject().put("id", "many").put("name", "Many").put("sequence", 0)
        .put("devices", JSONObject()).put("scans", manyScans)
    val normalizedMany = ProfileSafety.normalize(manyProfile)
    check(normalizedMany.issues.contains("too_many_scans"))
    val keptMany = normalizedMany.profile!!.getJSONArray("scans")
    check(keptMany.length() == 50)
    check(keptMany.getJSONObject(0).optLong("at") == 55L)
    check(keptMany.getJSONObject(49).optLong("at") == 1L)
    check(Baseline.isPinned(keptMany.getJSONObject(49)))

    // --- Port inspector classification, formatting and persistence ---
    check(PortInspector.PORTS.size in 15..25)
    check(PortInspector.PORTS.map { it.port }.distinct().size == PortInspector.PORTS.size)
    check(PortInspector.label(80) == "HTTP web UI")
    check(PortInspector.label(22) == "SSH")
    check(PortInspector.label(8123) == "Home Assistant")
    check(PortInspector.isKnown(443) && !PortInspector.isKnown(9999))
    check(PortInspector.label(9999).isEmpty())
    check(PortInspector.isValidIPv4("192.168.1.1"))
    check(PortInspector.isValidIPv4("0.0.0.0") && PortInspector.isValidIPv4("255.255.255.255"))
    check(!PortInspector.isValidIPv4("192.168.1"))
    check(!PortInspector.isValidIPv4("192.168.1.256"))
    check(!PortInspector.isValidIPv4("192.168.1.01"))
    check(!PortInspector.isValidIPv4("192.168.1."))
    check(!PortInspector.isValidIPv4("::1"))
    check(!PortInspector.isValidIPv4("host"))
    check(!PortInspector.isValidIPv4(""))
    check(PortInspector.classify(null) == PortStatus.OPEN)
    check(PortInspector.classify(ConnectException("Connection refused")) == PortStatus.CLOSED)
    check(PortInspector.classify(ConnectException("ECONNREFUSED")) == PortStatus.CLOSED)
    check(PortInspector.classify(ConnectException("failed to connect")) == PortStatus.FILTERED)
    check(PortInspector.classify(SocketTimeoutException()) == PortStatus.FILTERED)
    check(PortInspector.classify(NoRouteToHostException()) == PortStatus.FILTERED)
    check(PortInspector.classify(PortUnreachableException()) == PortStatus.FILTERED)
    check(PortInspector.classify(RuntimeException("boom")) == PortStatus.FILTERED)

    check(PortInspector.rowTitle(22) == "22 · SSH")
    check(PortInspector.rowTitle(9999) == "9999")
    check(PortInspector.formatRow(80, PortStatus.OPEN) == "80 · HTTP web UI: Open")
    check(PortInspector.formatRow(9999, PortStatus.CLOSED) == "9999: Closed")
    check(PortInspector.contentDescription(80, PortStatus.OPEN) == "Port 80 HTTP web UI, open")
    check(PortInspector.contentDescription(9999, PortStatus.FILTERED) == "Port 9999, filtered")
    val portResults = listOf(
        PortResult(9999, PortStatus.FILTERED),
        PortResult(443, PortStatus.CLOSED),
        PortResult(80, PortStatus.OPEN),
        PortResult(22, PortStatus.CLOSED),
        PortResult(8123, PortStatus.OPEN)
    )
    check(PortInspector.summary(portResults) == "Inspection complete: 2 open, 2 closed, 1 filtered")
    check(PortInspector.summary(listOf(PortResult(80, PortStatus.OPEN))) == "Inspection complete: 1 open, 0 closed")
    check(PortInspector.summary(emptyList()) == "Inspection complete: 0 open, 0 closed")
    val groupedPorts = PortInspector.grouped(portResults)
    check(groupedPorts.map { it.first } == listOf(PortStatus.OPEN, PortStatus.CLOSED, PortStatus.FILTERED))
    check(groupedPorts[0].second.map { it.port } == listOf(80, 8123))
    check(groupedPorts[1].second.map { it.port } == listOf(22, 443))
    check(groupedPorts[2].second.map { it.port } == listOf(9999))
    check(PortInspector.grouped(listOf(PortResult(80, PortStatus.OPEN))).size == 1)
    check(PortInspector.openSummary(emptyList()) == "No open ports found")
    check(PortInspector.openSummary(listOf(443, 80, 80, 0, 70000)) == "80 · HTTP web UI, 443 · HTTPS web UI")
    check(PortInspector.openSummary(listOf(9999)) == "9999")

    val bareDevice = testDevice("d1", 1, 1, label = "NAS", icon = "Storage")
    val savedDevice = PortInspector.save(bareDevice, 500L, listOf(443, 80, 80, 0, 9999))
    check(!bareDevice.has(PortInspector.DEVICE_KEY))
    check(savedDevice.getJSONObject(PortInspector.DEVICE_KEY).getJSONArray("open").length() == 3)
    check(PortInspector.parse(savedDevice) == PortInspection(500L, listOf(80, 443, 9999)))
    check(PortInspector.parse(bareDevice) == null)
    check(PortInspector.parse(null) == null)
    check(PortInspector.parse(JSONObject().put(PortInspector.DEVICE_KEY, JSONObject().put("at", 0L))) == null)
    val malformedInspection = JSONObject().put(
        PortInspector.DEVICE_KEY,
        JSONObject().put("at", 600L).put("open", JSONArray().put(80).put(80).put(-1).put(70000))
    )
    check(PortInspector.parse(malformedInspection) == PortInspection(600L, listOf(80)))
    val inspectionWithoutOpen = JSONObject().put(
        PortInspector.DEVICE_KEY,
        JSONObject().put("at", 700L)
    )
    check(PortInspector.parse(inspectionWithoutOpen) == PortInspection(700L, emptyList()))

    val mergeProfile = testProfile(
        "inspect",
        JSONObject()
            .put("d1", bareDevice)
            .put("d2", testDevice("d2", 2, 2, label = "Router")),
        testScan(
            10,
            testRow("d1", "NAS", "192.0.2.10"),
            testRow("d2", "Router", "192.0.2.1")
        )
    )
    val merged = PortInspector.merge(mergeProfile, "d1", 800L, portResults)!!
    check(PortInspector.parse(mergeProfile.getJSONObject("devices").getJSONObject("d1")) == null)
    check(PortInspector.parse(merged.getJSONObject("devices").getJSONObject("d1")) ==
        PortInspection(800L, listOf(80, 8123)))
    check(PortInspector.parse(merged.getJSONObject("devices").getJSONObject("d2")) == null)
    check(PortInspector.merge(mergeProfile, "missing", 900L, portResults) == null)
    val normalizedMerge = ProfileSafety.normalize(merged).profile!!
    check(PortInspector.parse(normalizedMerge.getJSONObject("devices").getJSONObject("d1")) ==
        PortInspection(800L, listOf(80, 8123)))
    val normalizedLegacyMerge = ProfileSafety.normalize(mergeProfile).profile!!
    check(PortInspector.parse(normalizedLegacyMerge.getJSONObject("devices").getJSONObject("d1")) == null)

    // --- Theme palette, contrast math, onboarding, empty states and network health ---
    check(ThemePalette.forNight(false) == ThemePalette.LIGHT)
    check(ThemePalette.forNight(true) == ThemePalette.DARK)
    check(ThemePalette.LIGHT.background == 0xFFF3F7F5.toInt())
    check(ThemePalette.LIGHT.text == 0xFF10242E.toInt())
    check(ThemePalette.LIGHT.green == 0xFF00695D.toInt())
    check(ThemePalette.LIGHT.lime == 0xFFACF583.toInt())
    check(ThemeContrast.isNightMode(0x20))
    check(ThemeContrast.isNightMode(0x21))
    check(!ThemeContrast.isNightMode(0x10))
    check(!ThemeContrast.isNightMode(0))
    check(ThemeContrast.contrastRatio(0xFFFFFFFF.toInt(), 0xFF000000.toInt()) > 20.0)
    check(ThemeContrast.contrastRatio(0xFF10242E.toInt(), 0xFF10242E.toInt()) == 1.0)
    for (theme in listOf(ThemePalette.LIGHT, ThemePalette.DARK)) {
        check(ThemeContrast.meetsBodyText(theme.text, theme.background))
        check(ThemeContrast.meetsBodyText(theme.text, theme.surface))
        check(ThemeContrast.meetsBodyText(theme.text, theme.cardTint))
        check(ThemeContrast.meetsBodyText(theme.onChrome, theme.chrome))
        check(ThemeContrast.meetsBodyText(theme.green, theme.background))
        check(ThemeContrast.meetsBodyText(theme.green, theme.surface))
        check(ThemeContrast.meetsBodyText(theme.onAccent, theme.lime))
        check(ThemeContrast.meetsBodyText(theme.limeSecondaryText, theme.lime))
    }
    check(ThemeContrast.meetsBodyText(ThemePalette.DARK.muted, ThemePalette.DARK.background))
    check(ThemeContrast.meetsBodyText(ThemePalette.DARK.muted, ThemePalette.DARK.surface))
    check(ThemeContrast.meetsBodyText(ThemePalette.DARK.lime, ThemePalette.DARK.chrome))
    check(ThemeContrast.meetsBodyText(ThemePalette.DARK.seenText, ThemePalette.DARK.seenBadge))
    check(ThemeContrast.meetsBodyText(ThemePalette.DARK.returnedText, ThemePalette.DARK.returnedBadge))
    check(ThemeContrast.meetsBodyText(ThemePalette.DARK.absentText, ThemePalette.DARK.absentBadge))
    check(ThemeContrast.meetsBodyText(ThemePalette.DARK.warning, ThemePalette.DARK.surface))
    check(ThemePalette.DARK.background != ThemePalette.LIGHT.background)
    check(ThemePalette.DARK.surface != ThemePalette.DARK.background)

    check(!Onboarding.shouldShow(true))
    check(Onboarding.shouldShow(false))
    check(Onboarding.steps.size == 3)
    check(Onboarding.steps.map { it.number } == listOf(1, 2, 3))
    check(Onboarding.steps.all { it.text.isNotBlank() })
    check(Onboarding.contentDescription().startsWith("Getting started, 3 steps:"))
    check(Onboarding.contentDescription().contains(Onboarding.steps.first().text))
    check(Onboarding.steps.first().text.contains("this device"))

    val noProfile = EmptyStates.noProfile()
    val noScans = EmptyStates.noScans()
    val disconnected = EmptyStates.wifiDisconnected()
    val zero = EmptyStates.zeroDevices()
    val noResults = EmptyStates.noSearchResults(" printer ")
    val noHistory = EmptyStates.noHistory()
    val noWatched = EmptyStates.noWatchedDevices()
    check(EmptyStates.overview(false, false, true) == noProfile)
    check(EmptyStates.overview(true, false, true) == noScans)
    check(EmptyStates.overview(true, false, false) == disconnected)
    check(EmptyStates.overview(true, true, true) == null)
    check(EmptyStates.history(false, 4) == noProfile)
    check(EmptyStates.history(true, 0) == noHistory)
    check(EmptyStates.history(true, 2) == null)
    check(EmptyStates.devices(false, false, 0, "All", "", 0, true) == noProfile)
    check(EmptyStates.devices(true, false, 0, "All", "", 0, true) == noScans)
    check(EmptyStates.devices(true, false, 0, "All", "", 0, false) == disconnected)
    check(EmptyStates.devices(true, true, 0, "All", "", 0, true) == zero)
    check(EmptyStates.devices(true, true, 5, "All", "foo", 0, true) == EmptyStates.noSearchResults("foo"))
    check(EmptyStates.devices(true, true, 5, "Watched", "", 0, true) == noWatched)
    check(EmptyStates.devices(true, true, 5, "New", "", 0, true) == EmptyStates.noFilterMatches("New"))
    check(EmptyStates.devices(true, true, 5, "All", "", 0, true) == EmptyStates.noFilterMatches("All"))
    check(EmptyStates.devices(true, true, 5, "All", "", 1, true) == null)
    check(EmptyStates.wifi(false) == disconnected)
    check(EmptyStates.wifi(true) == null)
    for (state in listOf(noProfile, noScans, disconnected, noResults, zero, noHistory, noWatched)) {
        check(state.hasAction)
        check(!state.actionLabel.isNullOrBlank())
        check(state.action != EmptyAction.NONE)
        check(state.title.isNotBlank() && state.body.isNotBlank())
    }
    check(disconnected.hasAction && disconnected.action == EmptyAction.OPEN_WIFI_SETTINGS)
    check(noResults.action == EmptyAction.CLEAR_SEARCH && noResults.title.contains("' printer '"))
    check(noResults.actionLabel == "Clear search")
    check(zero.action == EmptyAction.RUN_SCAN)
    check(noHistory.action == EmptyAction.GO_OVERVIEW)
    check(noWatched.action == EmptyAction.VIEW_ALL_DEVICES)
    check(zero.showWhyExplainer && disconnected.showWhyExplainer)
    check(!noProfile.showWhyExplainer && !noScans.showWhyExplainer)
    check(EmptyStates.whyExplainer.size == 3)
    check(EmptyStates.whyExplainer.any { it.contains("isolation") })
    check(EmptyStates.whyExplainer.any { it.contains("VPN") })
    check(EmptyStates.whyExplainer.any { it.contains("AP isolation") })

    check(!SignalHealth.isValid(null))
    check(SignalHealth.isValid(-126))
    check(SignalHealth.isValid(-1))
    check(!SignalHealth.isValid(0))
    check(!SignalHealth.isValid(-127))
    check(SignalHealth.rating(null) == SignalRating.UNAVAILABLE)
    check(SignalHealth.rating(-55) == SignalRating.EXCELLENT)
    check(SignalHealth.rating(-56) == SignalRating.GOOD)
    check(SignalHealth.rating(-67) == SignalRating.GOOD)
    check(SignalHealth.rating(-68) == SignalRating.WEAK)
    check(SignalHealth.rating(-80) == SignalRating.WEAK)
    check(SignalHealth.rating(-81) == SignalRating.VERY_WEAK)
    check(SignalHealth.rating(0) == SignalRating.UNAVAILABLE)
    check(SignalHealth.format(-55) == "-55 dBm · Excellent")
    check(SignalHealth.format(null) == "Unavailable")

    val emptyTrend = SparklineData.fromSignals(emptyList())
    check(emptyTrend.validCount == 0 && emptyTrend.points.isEmpty() && emptyTrend.segments.isEmpty())
    check(emptyTrend.min == null && emptyTrend.max == null && emptyTrend.latest == null)
    check(emptyTrend.trend == SignalTrend.UNKNOWN && !emptyTrend.hasEnough)
    check(emptyTrend.summary.startsWith("Signal trend unavailable"))
    check(emptyTrend.summary.contains(SparklineData.NOT_ENOUGH))

    val oneTrend = SparklineData.fromSignals(listOf(-50))
    check(oneTrend.validCount == 1 && oneTrend.hasEnough.not())
    check(oneTrend.points.size == 1)
    check(oneTrend.points.single() == SparkPoint(0.5f, 0.5f))
    check(oneTrend.trend == SignalTrend.UNKNOWN)
    check(oneTrend.summary.contains(SparklineData.NOT_ENOUGH))

    val invalidTrend = SparklineData.fromSignals(listOf(null, 0, -127, 10))
    check(invalidTrend.validCount == 0 && invalidTrend.segments.isEmpty())
    check(invalidTrend.min == null && invalidTrend.trend == SignalTrend.UNKNOWN)

    val risingTrend = SparklineData.fromSignals(listOf(-60, -70))
    check(risingTrend.hasEnough)
    check(risingTrend.samples == listOf(-70, -60))
    check(risingTrend.latest == -60 && risingTrend.min == -70 && risingTrend.max == -60)
    check(risingTrend.trend == SignalTrend.RISING)
    check(risingTrend.summary == "Signal trend, rising, latest -60 dBm")
    check(risingTrend.points.map { it?.x } == listOf(0f, 1f))
    check(risingTrend.points.map { it?.y } == listOf(1f, 0f))
    check(!SignalTrendMath.isFlat(risingTrend))

    val fallingTrend = SparklineData.fromSignals(listOf(-70, -50))
    check(fallingTrend.trend == SignalTrend.FALLING)
    check(fallingTrend.latest == -70)
    check(fallingTrend.summary == "Signal trend, falling, latest -70 dBm")
    check(fallingTrend.points.map { it?.y } == listOf(0f, 1f))

    val stableTrend = SparklineData.fromSignals(listOf(-60, -61, -62))
    check(stableTrend.trend == SignalTrend.STABLE)
    check(SignalTrendMath.isFlat(stableTrend))
    check(SignalTrendMath.isFlat(SparklineData.fromSignals(listOf(-60, -60, -60))))

    val gapSignals = listOf(-50, null, -55, -60, -65, -70, -75, -80, -85, -90, -95, -100)
    val gapTrend = SparklineData.fromSignals(gapSignals)
    check(gapTrend.validCount == 11 && gapTrend.hasEnough)
    check(gapTrend.samples == gapSignals.reversed())
    check(gapTrend.points.size == 12 && gapTrend.points[10] == null)
    check(gapTrend.segments.size == 2)
    check(gapTrend.segments[0].size == 10)
    check(gapTrend.segments[1].size == 1)
    check(gapTrend.trend == SignalTrend.RISING)
    check(gapTrend.min == -100 && gapTrend.max == -50 && gapTrend.latest == -50)
    check(gapTrend.points.filterNotNull().all { it.x in 0f..1f && it.y in 0f..1f })
    check(SparklineData.fromSignals(listOf(-55, -55)).points.map { it?.y } == listOf(0.5f, 0.5f))

    // --- duplicate review detection and manual safe merge ---
    val dupBase = Inventory.create("dup", "Dup")
    check(Duplicates.hints(dupBase, 0).isEmpty())
    val cameraOld = Announcement(
        "Camera-Hub",
        "_http._tcp.",
        "192.0.2.10",
        source = "Router DNS",
        identity = "Camera-Hub",
        mac = "AA:BB:CC:DD:EE:01"
    )
    val dupOld = Inventory.append(dupBase, listOf(cameraOld), 100, null, null)
    check(Duplicates.hints(dupOld, 0).isEmpty())
    val officeCam = Announcement(
        "Office-Cam",
        "_http._tcp.",
        "192.0.2.10",
        source = "Router DNS",
        identity = "Office-Cam",
        mac = "AA:BB:CC:DD:EE:01"
    )
    val dupSplit = Inventory.append(dupOld, listOf(officeCam), 200, null, null)
    val splitHints = Duplicates.hints(dupSplit, 0)
    check(splitHints.size == 1)
    check(splitHints.single() == DuplicateHint("d2", "d1", Duplicates.REASON_IP_MAC))
    check(Duplicates.describe(Duplicates.REASON_IP_MAC) == "same IP and MAC")
    // Never auto-merged: both devices remain until the user chooses.
    check(dupSplit.getJSONObject("devices").has("d1") && dupSplit.getJSONObject("devices").has("d2"))
    val splitRows = Inventory.compare(dupSplit, 0, 1)
    check(splitRows.any { it.data.getString("id") == "d2" && it.status == "New" })
    check(splitRows.any { it.data.getString("id") == "d1" && it.status == "Not seen" })
    check(Duplicates.hints(dupSplit, 1).isEmpty())
    check(Duplicates.deviceName(dupSplit, "d2", 0) == "Office-Cam")
    check(Duplicates.deviceName(dupSplit, "d1", 0) == "Camera-Hub")

    // Weak/generic names and ordinary IP reuse must not raise hints.
    val genericOld = Inventory.append(
        Inventory.create("gen", "Gen"),
        listOf(Announcement("Device", "_http._tcp.", "192.0.2.30", source = "Router DNS", identity = "Device")),
        10,
        null,
        null
    )
    val genericNew = Inventory.append(
        genericOld,
        listOf(Announcement("Device", "_ipp._tcp.", "192.0.2.30", source = "Router DNS", identity = "Device")),
        20,
        null,
        null
    )
    check(Duplicates.hints(genericNew, 0).isEmpty())
    val routerOld = Inventory.append(
        Inventory.create("router", "Router"),
        listOf(Announcement("Router", "_http._tcp.", "192.0.2.31", source = "Router DNS", identity = "Router")),
        10,
        null,
        null
    )
    val routerNew = Inventory.append(
        routerOld,
        listOf(Announcement("Router", "_ipp._tcp.", "192.0.2.31", source = "Router DNS", identity = "Router")),
        20,
        null,
        null
    )
    check(Duplicates.hints(routerNew, 0).isEmpty())
    val reuseOld = Inventory.append(
        Inventory.create("reuse", "Reuse"),
        listOf(Announcement("Printer-A", "_http._tcp.", "192.0.2.40", source = "Router DNS", identity = "Printer-A")),
        10,
        null,
        null
    )
    val reuseNew = Inventory.append(
        reuseOld,
        listOf(Announcement("Laptop", "_http._tcp.", "192.0.2.40", source = "Router DNS", identity = "Laptop")),
        20,
        null,
        null
    )
    check(Duplicates.hints(reuseNew, 0).isEmpty())
    check(!Duplicates.isDistinctiveName("Device") && !Duplicates.isDistinctiveName("Router") &&
        !Duplicates.isDistinctiveName("  ") && !Duplicates.isDistinctiveName("media device"))
    check(Duplicates.isDistinctiveName("Camera-Hub"))

    // Ambiguous identity keys: two devices own the key, so a third observation creates a new device.
    val ambScan1 = Inventory.append(
        Inventory.create("amb", "Amb"),
        listOf(
            Announcement("SharedCam", "_http._tcp.", "192.0.2.51", source = "mDNS", identity = "SharedCam"),
            Announcement("SharedCam", "_http._tcp.", "192.0.2.52", source = "mDNS", identity = "SharedCam")
        ),
        100,
        null,
        null
    )
    check(ambScan1.getJSONObject("devices").length() == 2)
    val ambScan2 = Inventory.append(
        ambScan1,
        listOf(Announcement("SharedCam", "_http._tcp.", "192.0.2.53", source = "mDNS", identity = "SharedCam")),
        200,
        null,
        null
    )
    check(ambScan2.getJSONObject("devices").length() == 3)
    val ambHints = Duplicates.hints(ambScan2, 0)
    check(ambHints.size == 2)
    check(ambHints.all { it.newId == "d3" && it.reason == Duplicates.REASON_SHARED_KEY })
    check(ambHints.map { it.existingId }.toSet() == setOf("d1", "d2"))
    check(Duplicates.describe(Duplicates.REASON_SHARED_KEY) == "shared service key")

    // Keys evicted by the per-device identity cap are still recognized from older scan rows.
    var evictProfile = Inventory.create("evict", "Evict")
    for (round in 1..22) {
        evictProfile = Inventory.append(
            evictProfile,
            listOf(
                Announcement("Stable", "_http._tcp.", "192.0.2.60", source = "mDNS", identity = "Stable"),
                Announcement("Service$round", "_ipp._tcp.", "192.0.2.60", source = "mDNS", identity = "Service$round")
            ),
            100L + round,
            null,
            null
        )
    }
    val evictDevice = evictProfile.getJSONObject("devices").getJSONObject("d1")
    val evictKeys = evictDevice.getJSONArray("keys")
    check(evictKeys.length() == 20)
    check(!evictKeys.toString().contains("\"Service1\""))
    val evictedKeyBack = Inventory.append(
        evictProfile,
        listOf(Announcement("Service1", "_ipp._tcp.", "192.0.2.61", source = "mDNS", identity = "Service1")),
        300,
        null,
        null
    )
    check(evictedKeyBack.getJSONObject("devices").has("d2"))
    val evictHints = Duplicates.hints(evictedKeyBack, 0)
    check(evictHints.size == 1 && evictHints.single().newId == "d2" &&
        evictHints.single().existingId == "d1" && evictHints.single().reason == Duplicates.REASON_SHARED_KEY)

    // Legacy scan rows without stored keys fall back to type + name when detecting eviction.
    val legacyKeys = JSONArray()
    for (round in 1..20) legacyKeys.put("[\"_x._tcp\",\"k$round\"]")
    val legacyEvictDevice = testDevice("d1", 1, 1).put("keys", legacyKeys)
    val legacyEvictRow = testRow("d1", "OldPrinter", "192.0.2.70", "Printer")
        .put("types", JSONArray().put("_http._tcp"))
    val legacyEvictProfile = testProfile(
        "legacy-evict",
        JSONObject().put("d1", legacyEvictDevice),
        testScan(1, legacyEvictRow)
    )
    check(Duplicates.hints(legacyEvictProfile, 0).isEmpty())
    val legacyEvictNext = Inventory.append(
        legacyEvictProfile,
        listOf(Announcement("OldPrinter", "_http._tcp.", "192.0.2.71", source = "mDNS", identity = "OldPrinter")),
        2,
        null,
        null
    )
    val legacyEvictHints = Duplicates.hints(legacyEvictNext, 0)
    check(legacyEvictHints.size == 1 && legacyEvictHints.single().newId == "d2" &&
        legacyEvictHints.single().existingId == "d1" &&
        legacyEvictHints.single().reason == Duplicates.REASON_SHARED_KEY)

    // Dismissal is persistent, canonical and symmetric; hints never reappear for that pair.
    val dismissed = Duplicates.dismiss(dupSplit, "d2", "d1")
    check(Duplicates.hints(dismissed, 0).isEmpty())
    check(Duplicates.hints(dupSplit, 0).size == 1)
    check(dismissed.getJSONArray(Duplicates.DISMISSALS).length() == 1)
    check(dismissed.getJSONArray(Duplicates.DISMISSALS).getString(0) == "d1|d2")
    check(Duplicates.isDismissed(dismissed, "d1", "d2") && Duplicates.isDismissed(dismissed, "d2", "d1"))
    val reverseDismiss = Duplicates.dismiss(dupSplit, "d1", "d2")
    check(reverseDismiss.getJSONArray(Duplicates.DISMISSALS).getString(0) == "d1|d2")
    val afterDismissScan = Inventory.append(dismissed, listOf(officeCam), 250, null, null)
    check(afterDismissScan.getJSONArray(Duplicates.DISMISSALS).getString(0) == "d1|d2")
    check(Duplicates.hints(afterDismissScan, 0).isEmpty())
    check(Duplicates.hints(afterDismissScan, 1).isEmpty())

    // Manual merge keeps survivor fields, fills empty fields, unions keys and rewrites history rows.
    val mergeSource = JSONObject(dupSplit.toString())
    val mergeD1 = mergeSource.getJSONObject("devices").getJSONObject("d1")
    mergeD1.put("label", "Camera-Hub").put("note", "Hallway").put("first", 100L).put("last", 150L)
    val mergeD2 = mergeSource.getJSONObject("devices").getJSONObject("d2")
    mergeD2
        .put("icon", "Media")
        .put("note", "Back porch")
        .put("vendor", "Example Cam")
        .put("first", 200L)
        .put("last", 300L)
        .put("watch", true)
    val mergeForward = Duplicates.merge(mergeSource, "d1", "d2")
    val mergeBackward = Duplicates.merge(mergeSource, "d2", "d1")
    check(mergeForward.changed && mergeForward.survivorId == "d1" && mergeForward.absorbedId == "d2")
    check(mergeBackward.changed && mergeBackward.survivorId == "d1" && mergeBackward.absorbedId == "d2")
    check(mergeForward.profile.toString() == mergeBackward.profile.toString())
    check(mergeSource.getJSONObject("devices").has("d2"))
    check(mergeSource.getJSONArray("scans").getJSONObject(0).getJSONArray("rows").getJSONObject(0)
        .getString("id") == "d2")
    val mergedProfile = mergeForward.profile
    check(mergedProfile.getJSONObject("devices").length() == 1)
    val mergedDevice = mergedProfile.getJSONObject("devices").getJSONObject("d1")
    check(mergedDevice.getString("label") == "Camera-Hub")
    check(mergedDevice.getString("icon") == "Media")
    check(mergedDevice.getString("note") == "Hallway\nBack porch")
    check(mergedDevice.getString("mac") == "AA:BB:CC:DD:EE:01")
    check(mergedDevice.getString("vendor") == "Example Cam")
    check(mergedDevice.getLong("first") == 100L && mergedDevice.getLong("last") == 300L)
    check(mergedDevice.getBoolean("watch"))
    val mergedKeys = mergedDevice.getJSONArray("keys")
    check(mergedKeys.length() == 2)
    check(mergedKeys.toString().contains("Camera-Hub") && mergedKeys.toString().contains("Office-Cam"))
    val mergedCompare = Inventory.compare(mergedProfile, 0, 1)
    check(mergedCompare.size == 1)
    check(mergedCompare.single().data.getString("id") == "d1")
    check(mergedCompare.single().status == "Seen")
    check(Duplicates.hints(mergedProfile, 0).isEmpty())
    val mergedScans = mergedProfile.getJSONArray("scans")
    for (scanIndex in 0 until mergedScans.length()) {
        val rows = mergedScans.getJSONObject(scanIndex).getJSONArray("rows")
        for (rowIndex in 0 until rows.length()) {
            check(rows.getJSONObject(rowIndex).getString("id") == "d1")
        }
    }

    // Reverse/no-op cases: labelled newer device wins, repeated merges are idempotent.
    val labelledNew = JSONObject(dupSplit.toString())
    labelledNew.getJSONObject("devices").getJSONObject("d2").put("label", "Office-Cam")
    val labelledMerge = Duplicates.merge(labelledNew, "d1", "d2")
    check(labelledMerge.changed && labelledMerge.survivorId == "d2" && labelledMerge.absorbedId == "d1")
    check(labelledMerge.profile.getJSONObject("devices").getJSONObject("d2").getString("label") == "Office-Cam")
    check(labelledMerge.profile.getJSONObject("devices").length() == 1)
    val labelledCompare = Inventory.compare(labelledMerge.profile, 0, 1)
    check(labelledCompare.size == 1 && labelledCompare.single().status == "Seen")
    check(Duplicates.survivorId(labelledNew, "d1", "d2") == "d2")
    check(Duplicates.survivorId(labelledNew, "d2", "d1") == "d2")
    val repeatMerge = Duplicates.merge(mergedProfile, "d1", "d2")
    check(!repeatMerge.changed && repeatMerge.survivorId == "d1")
    check(repeatMerge.profile.toString() == mergedProfile.toString())
    val reversedRepeat = Duplicates.merge(mergedProfile, "d2", "d1")
    check(!reversedRepeat.changed && reversedRepeat.survivorId == "d1")
    val sameMerge = Duplicates.merge(mergedProfile, "d1", "d1")
    check(!sameMerge.changed && sameMerge.error != null)
    check(sameMerge.profile.toString() == mergedProfile.toString())
    val missingMerge = Duplicates.merge(mergedProfile, "d9", "d8")
    check(!missingMerge.changed && missingMerge.error != null)
    check(missingMerge.profile.toString() == mergedProfile.toString())

    // --- About this build metadata, fingerprints and update identity ---
    val expectedQa = "05:6F:3A:4F:73:AD:67:EC:C5:A9:28:B9:C2:29:AA:B0:3D:EC:EB:2B:9E:DE:90:06:30:D7:73:D9:D2:59:CF:75"
    check(BuildInfo.normalizeFingerprint(expectedQa) == expectedQa)
    check(BuildInfo.normalizeFingerprint(expectedQa.lowercase().replace(":", "")) == expectedQa)
    check(BuildInfo.normalizeFingerprint(" " + expectedQa.lowercase() + " ") == expectedQa)
    check(BuildInfo.normalizeFingerprint("") == "")
    check(BuildInfo.normalizeFingerprint(null) == "")
    check(BuildInfo.normalizeFingerprint("not-a-fingerprint") == "")
    check(BuildInfo.normalizeFingerprint("00:11") == "")
    check(BuildInfo.certificateFingerprint(ByteArray(0)) ==
        "E3:B0:C4:42:98:FC:1C:14:9A:FB:F4:C8:99:6F:B9:24:27:AE:41:E4:64:9B:93:4C:A4:95:99:1B:78:52:B8:55")
    check(BuildInfo.certificateFingerprint("abc".toByteArray(Charsets.UTF_8)) ==
        "BA:78:16:BF:8F:01:CF:EA:41:41:40:DE:5D:AE:22:23:B0:03:61:A3:96:17:7A:9C:B4:10:FF:61:F2:00:15:AD")
    check(BuildInfo.signingStatus(expectedQa, expectedQa.lowercase().replace(":", "")) == SigningStatus.VERIFIED)
    check(SigningStatus.VERIFIED.label == "Verified match")
    val otherFingerprint = "00".repeat(32).chunked(2).joinToString(":")
    check(BuildInfo.signingStatus(otherFingerprint, expectedQa) == SigningStatus.MISMATCH)
    check(SigningStatus.MISMATCH.label == "Different signature")
    check(BuildInfo.signingStatus(otherFingerprint, "") == SigningStatus.UNCONFIGURED)
    check(BuildInfo.signingStatus(otherFingerprint, null) == SigningStatus.UNCONFIGURED)
    check(BuildInfo.signingStatus(otherFingerprint, "malformed") == SigningStatus.UNCONFIGURED)
    check(SigningStatus.UNCONFIGURED.label == "Expected signature not set")
    check(BuildInfo.signingStatus("", expectedQa) == SigningStatus.UNAVAILABLE)
    check(BuildInfo.signingStatus(null, expectedQa) == SigningStatus.UNAVAILABLE)
    check(SigningStatus.UNAVAILABLE.label == "Signature unavailable")
    val aboutVerified = BuildInfo.about(
        "0.1.7",
        8L,
        "abc1234",
        "2026-12-16T12:00:00Z",
        expectedQa.lowercase(),
        expectedQa
    )
    check(aboutVerified.versionName == "0.1.7" && aboutVerified.versionCode == "8")
    check(aboutVerified.commit == "abc1234" && aboutVerified.timestamp == "2026-12-16T12:00:00Z")
    check(aboutVerified.installedSignature == expectedQa && aboutVerified.expectedSignature == expectedQa)
    check(aboutVerified.status == SigningStatus.VERIFIED)
    check(BuildInfo.MAKER_NAME == "Kobibyte")
    check(BuildInfo.MAKER_CREDIT == "Made by Kobibyte")
    check(BuildInfo.MAKER_CREDIT_DESCRIPTION == "LANblik is made by Kobibyte")
    check(aboutVerified.makerCredit == BuildInfo.MAKER_CREDIT)
    check(BuildInfo.statusDescription(SigningStatus.VERIFIED).contains("matches"))
    val aboutFallback = BuildInfo.about("", null, "", null, null, "")
    check(aboutFallback.versionName == BuildInfo.UNAVAILABLE)
    check(aboutFallback.versionCode == BuildInfo.UNAVAILABLE)
    check(aboutFallback.commit == BuildInfo.UNAVAILABLE && aboutFallback.timestamp == BuildInfo.UNAVAILABLE)
    check(aboutFallback.installedSignature == BuildInfo.UNAVAILABLE)
    check(aboutFallback.expectedSignature == BuildInfo.NOT_CONFIGURED)
    check(aboutFallback.status == SigningStatus.UNCONFIGURED)
    check(aboutFallback.makerCredit == BuildInfo.MAKER_CREDIT)
    val aboutMismatch = BuildInfo.about(
        "0.1.7",
        8L,
        "Unavailable",
        "Unavailable",
        otherFingerprint,
        expectedQa
    )
    check(aboutMismatch.status == SigningStatus.MISMATCH)
    check(aboutMismatch.installedSignature == otherFingerprint)
    check(BuildInfo.entryDescription("0.1.7") == "About this build, version 0.1.7")
    check(BuildInfo.entryDescription("") == "About this build")
    check(BuildInfo.UPDATE_IDENTITY_EXPLANATION.contains("different signature"))
    check(BuildInfo.UPDATE_IDENTITY_EXPLANATION.contains("no network or auto-update calls"))
    check(BuildInfo.SIGNING_CAVEAT.contains("does not prove authenticity"))

    // --- v0.2.0 QA edge and regression coverage ---
    // Design dark palette tokens and contrast on nested cards and status badges.
    check(ThemePalette.DARK.background == 0xFF0E1B21.toInt())
    check(ThemePalette.DARK.surface == 0xFF16282F.toInt())
    check(ThemePalette.DARK.text == 0xFFEDF4F0.toInt())
    check(ThemePalette.DARK.muted == 0xFFB9CFC6.toInt())
    check(ThemePalette.DARK.outline == 0xFF2A4048.toInt())
    check(ThemePalette.DARK.green == 0xFF7FD7C4.toInt())
    check(ThemePalette.DARK.lime == 0xFFACF583.toInt())
    check(ThemePalette.DARK.seenBadge == 0xFF0E3A32.toInt() && ThemePalette.DARK.seenText == 0xFF8FE3CF.toInt())
    check(ThemePalette.DARK.returnedBadge == 0xFF4A3600.toInt() && ThemePalette.DARK.returnedText == 0xFFFFD97A.toInt())
    check(ThemePalette.DARK.absentBadge == 0xFF24373D.toInt() && ThemePalette.DARK.absentText == 0xFFC4D4CC.toInt())
    check(ThemeContrast.meetsBodyText(ThemePalette.DARK.muted, ThemePalette.DARK.cardTint))
    check(ThemeContrast.meetsBodyText(ThemePalette.DARK.green, ThemePalette.DARK.cardTint))
    check(ThemeContrast.meetsBodyText(ThemePalette.DARK.lime, ThemePalette.DARK.chrome))
    check(ThemeContrast.meetsBodyText(ThemePalette.DARK.onChrome, ThemePalette.DARK.chrome))
    check(ThemeContrast.meetsBodyText(ThemePalette.DARK.warning, ThemePalette.DARK.surface))
    check(ThemeContrast.meetsBodyText(ThemePalette.DARK.text, ThemePalette.DARK.returnedBadge))
    check(ThemeContrast.meetsBodyText(ThemePalette.DARK.muted, ThemePalette.DARK.returnedBadge))

    // Stable watched device with an IP change is present in both scans: no alert.
    val stableWatchProfile = testProfile(
        "stable-watch",
        JSONObject().put("d1", testDevice("d1", 1, 200, label = "NAS", icon = "Storage", watch = true)),
        testScan(200, testRow("d1", "NAS", "192.0.2.22", "Storage")),
        testScan(100, testRow("d1", "NAS", "192.0.2.21", "Storage"))
    )
    val stableWatchChanges = Watchlist.changes(stableWatchProfile, 0, 1)
    check(!stableWatchChanges.hasChanges && !stableWatchChanges.baseline)
    check(Watchlist.entries(stableWatchProfile, 0, 1).single().ip == "192.0.2.22")

    // Multiple pinned baselines: the newest pinned scan anchors unexpected devices.
    val multiPinScans = listOf(
        testScan(40,
            testRow("d1", "Router", "192.0.2.1", "Router"),
            testRow("d2", "Mystery", "192.0.2.2", "Device")
        ),
        testScan(30, testRow("d1", "Router", "192.0.2.1", "Router")).put("pinned", true),
        testScan(20, testRow("d1", "Router", "192.0.2.1", "Router")).put("pinned", true),
        testScan(10, testRow("d1", "Router", "192.0.2.1", "Router"))
    )
    val multiPinDevices = JSONObject()
        .put("d1", testDevice("d1", 10, 40, label = "Router", icon = "Router"))
        .put("d2", testDevice("d2", 40, 40, label = "Mystery"))
    val multiPinProfile = testProfile("multipin", multiPinDevices, *multiPinScans.toTypedArray())
    val multiPinUnexpected = Baseline.unexpectedDevices(multiPinProfile, 0)
    check(multiPinUnexpected.hasBaseline && multiPinUnexpected.baselineIndex == 1)
    check(multiPinUnexpected.devices.map { it.id } == listOf("d2"))
    check(Baseline.defaultBaselineIndex(multiPinScans, 0) == 1)
    check(Baseline.defaultBaselineIndex(multiPinScans, 2) == 1)
    check(Baseline.defaultBaselineIndex(multiPinScans, 1) == 2)

    // Retain helper must not mutate its input list or scan objects.
    val retainInput = (1..6).map { testScan(it.toLong()).put("pinned", it == 1) }.toMutableList()
    val retainBefore = retainInput.joinToString { it.toString() }
    val retainSelected = Baseline.retainScans(retainInput, 3)
    check(retainInput.size == 6)
    check(retainInput.joinToString { it.toString() } == retainBefore)
    check(retainSelected.size == 3 && retainSelected.any { it.optLong("at") == 1L })

    // Profile normalization must still enforce the 50-scan and pinned soft caps.
    val overPinnedScans = JSONArray()
    for (time in 1..55) overPinnedScans.put(testScan(time.toLong()).put("pinned", true))
    val overPinnedProfile = JSONObject()
        .put("id", "overpin")
        .put("name", "Overpin")
        .put("sequence", 0)
        .put("devices", JSONObject())
        .put("scans", overPinnedScans)
    val overPinnedNormalized = ProfileSafety.normalize(overPinnedProfile)
    check(overPinnedNormalized.issues.contains("too_many_scans"))
    val overPinnedKept = overPinnedNormalized.profile!!.getJSONArray("scans")
    check(overPinnedKept.length() <= Inventory.MAX_SCANS)
    check(Baseline.pinnedCount(overPinnedNormalized.profile!!) <= Baseline.MAX_PINNED)
    check(overPinnedKept.length() == Inventory.MAX_SCANS)
    val overPinnedTimes = (0 until overPinnedKept.length()).map { overPinnedKept.getJSONObject(it).optLong("at") }
    check(overPinnedTimes == (55L downTo 6L).toList())
    val overPinnedPinnedTimes = (0 until overPinnedKept.length())
        .map { overPinnedKept.getJSONObject(it) }
        .filter { Baseline.isPinned(it) }
        .map { it.optLong("at") }
        .toSet()
    check(overPinnedPinnedTimes == setOf(51L, 52L, 53L, 54L, 55L))
    check((0 until overPinnedKept.length()).none { overPinnedKept.getJSONObject(it).has("pinned") && !Baseline.isPinned(overPinnedKept.getJSONObject(it)) })
    check(overPinnedScans.length() == 55 && overPinnedScans.getJSONObject(0).optBoolean("pinned"))

    // Port inspection merge keeps unrelated device fields and leaves the input profile untouched.
    val fieldDevice = testDevice("d1", 1, 1, label = "NAS", note = "Keep me", icon = "Storage")
    val fieldProfile = testProfile(
        "fields",
        JSONObject().put("d1", fieldDevice),
        testScan(10, testRow("d1", "NAS", "192.0.2.10"))
    )
    val fieldMerged = PortInspector.merge(fieldProfile, "d1", 1234L, portResults)!!
    val fieldMergedDevice = fieldMerged.getJSONObject("devices").getJSONObject("d1")
    check(fieldMergedDevice.getString("label") == "NAS")
    check(fieldMergedDevice.getString("note") == "Keep me")
    check(fieldMergedDevice.getString("icon") == "Storage")
    check(fieldMergedDevice.getLong("first") == 1L && fieldMergedDevice.getLong("last") == 1L)
    check(!fieldProfile.getJSONObject("devices").getJSONObject("d1").has(PortInspector.DEVICE_KEY))

    // Manual merge preserves inspection and confirmation metadata and clears absorbed hints in every scan.
    val mergeExtrasSource = JSONObject(dupSplit.toString())
    mergeExtrasSource.getJSONObject("devices").getJSONObject("d1").put("lastConfirmedAt", 150L)
    val mergeExtrasD2 = mergeExtrasSource.getJSONObject("devices").getJSONObject("d2")
    mergeExtrasD2.put("lastConfirmedAt", 250L)
    mergeExtrasD2.put(PortInspector.DEVICE_KEY, JSONObject().put("at", 333L).put("open", JSONArray().put(443)))
    mergeExtrasSource.getJSONArray("scans").getJSONObject(1)
        .put(Duplicates.SCAN_HINTS, JSONArray().put(JSONObject().put("newId", "d2").put("existingId", "d1").put("reason", "shared-ip-mac")))
    val mergeExtras = Duplicates.merge(mergeExtrasSource, "d1", "d2")
    check(mergeExtras.changed && mergeExtras.survivorId == "d1")
    val mergeExtrasSurvivor = mergeExtras.profile.getJSONObject("devices").getJSONObject("d1")
    check(mergeExtrasSurvivor.getLong("lastConfirmedAt") == 250L)
    check(PortInspector.parse(mergeExtrasSurvivor) == PortInspection(333L, listOf(443)))
    check(PortInspector.parse(mergeExtrasSource.getJSONObject("devices").getJSONObject("d2")) ==
        PortInspection(333L, listOf(443)))
    for (scanIndex in 0 until mergeExtras.profile.getJSONArray("scans").length()) {
        val scan = mergeExtras.profile.getJSONArray("scans").getJSONObject(scanIndex)
        val hints = scan.optJSONArray(Duplicates.SCAN_HINTS)
        if (hints != null) {
            for (hintIndex in 0 until hints.length()) {
                val hint = hints.getJSONObject(hintIndex)
                check(hint.optString("newId") != "d2" && hint.optString("existingId") != "d2")
            }
        }
    }

    // New duplicate/dismissal metadata survives profile normalization and backup round-trips.
    val dupNormalized = ProfileSafety.normalize(dupSplit).profile!!
    check(Duplicates.hints(dupNormalized, 0).size == 1)
    val dismissalNormalized = ProfileSafety.normalize(dismissed).profile!!
    check(Duplicates.isDismissed(dismissalNormalized, "d1", "d2"))
    check(Duplicates.hints(dismissalNormalized, 0).isEmpty())
    val backupRoundTrip = BackupFormat.parse(BackupFormat.serialize(listOf(dupSplit), 1L, "test")) as? BackupParse.Success
    check(backupRoundTrip != null)
    check(backupRoundTrip?.let { Duplicates.hints(it.profiles.single(), 0).size } == 1)

    // About falls back honestly when the compiled expected fingerprint is malformed.
    val aboutMalformedExpected = BuildInfo.about(
        "0.2.0",
        9L,
        "abc1234",
        "2026-12-16T12:00:00Z",
        expectedQa,
        "not-a-fingerprint"
    )
    check(aboutMalformedExpected.status == SigningStatus.UNCONFIGURED)
    check(aboutMalformedExpected.expectedSignature == BuildInfo.NOT_CONFIGURED)
    check(aboutMalformedExpected.installedSignature == expectedQa)

    // Dialogs must be styled and explicitly centered before show so the first frame does not jump.
    val mainSourceFile = listOf(
        java.io.File("app/src/main/java/be/lanblik/app/MainActivity.kt"),
        java.io.File("../app/src/main/java/be/lanblik/app/MainActivity.kt")
    ).firstOrNull { it.isFile } ?: error("MainActivity.kt not found")
    val styleDialogSource = mainSourceFile.readText()
        .substringAfter("private fun styleDialog(dialog: AlertDialog) {")
        .substringBefore("\n    }\n")
    val gravityIndex = styleDialogSource.indexOf("window.setGravity(Gravity.CENTER)")
    val layoutIndex = styleDialogSource.indexOf("window.setLayout(")
    val showIndex = styleDialogSource.indexOf("dialog.show()")
    check("setOnShowListener" !in styleDialogSource)
    check(gravityIndex >= 0 && layoutIndex >= 0 && showIndex >= 0)
    check(gravityIndex < showIndex && layoutIndex < showIndex)

    println("Passed legacy profile, grouping, address change, labels, scan history, absence, return, identity, retention, DNS PTR, vendor, diagnostics, warning, evidence, filter, enrichment, UPnP policy, MAC, Wake-on-LAN, timeline, regression, watchlist, pinned baseline, port inspector, profile safety, backup, restore, envelope, CSV, snapshot, theme, accessibility, onboarding, empty-state, signal-health, duplicate-review, manual-merge, About-build, dialog-layout and QA-edge checks.")
}

private fun BackupParse.errorOrNull(): BackupError? = (this as? BackupParse.Failure)?.error

private fun testScan(at: Long, vararg rows: JSONObject): JSONObject {
    val array = JSONArray()
    rows.forEach { array.put(it) }
    return JSONObject().put("at", at).put("rows", array)
}

private fun testRow(
    id: String,
    name: String,
    ip: String = "192.0.2.1",
    kind: String = "Device"
): JSONObject = JSONObject()
    .put("id", id)
    .put("name", name)
    .put("ip", ip)
    .put("types", JSONArray())
    .put("kind", kind)
    .put("sources", JSONArray())

private fun testDevice(
    id: String,
    first: Long,
    last: Long,
    label: String = "",
    icon: String = "",
    note: String = "",
    watch: Boolean? = null
): JSONObject {
    val device = JSONObject()
        .put("id", id)
        .put("first", first)
        .put("last", last)
        .put("keys", JSONArray())
        .put("label", label)
        .put("icon", icon)
        .put("note", note)
    if (watch != null) device.put("watch", watch)
    return device
}

private fun testProfile(id: String, devices: JSONObject, vararg scans: JSONObject): JSONObject {
    val array = JSONArray()
    scans.forEach { array.put(it) }
    return JSONObject()
        .put("id", id)
        .put("name", id)
        .put("sequence", devices.length())
        .put("devices", devices)
        .put("scans", array)
}
