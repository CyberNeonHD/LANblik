package be.lanblik.app

import org.json.JSONObject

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
    check(skippedDns.summary() == "Skipped — no IPv4 on this Wi-Fi")
    val errorProbe = ProbeResult(
        Probe.SSDP,
        ProbePhase.SKIPPED,
        error = "UPnP search is unavailable.",
        reason = SkipReason.PROBE_ERROR
    )
    check(errorProbe.summary() == "Skipped — probe error · UPnP search is unavailable.")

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
    check(Evidence.description(Evidence.CONFIRMED) == "Confirmed — a live service answered recently.")
    check(Evidence.description(Evidence.UNCONFIRMED) == "Unconfirmed — not directly confirmed.")
    check(Evidence.description(Evidence.UNKNOWN) == "Unknown — recorded by an older version.")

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

    // --- CYB-26 regression additions: diagnostics/evidence edge cases ---
    // Probe order is the fixed checklist order from the design brief.
    check(Probe.ALL == listOf("mdns", "ssdp", "sweep", "dns"))
    check(ProbeResult(Probe.SWEEP, ProbePhase.DONE, count = 0, durationMs = 0).summary() == "Done · 0 reachable · 0.0s")
    check(ProbeResult(Probe.MDNS, ProbePhase.DONE, count = 2, durationMs = -500).summary() == "Done · 2 found · 0.0s")
    check(doneMdns.copy(durationMs = 6199).summary() == "Done · 3 found · 6.2s")
    check(doneMdns.copy(durationMs = 6101).summary() == "Done · 3 found · 6.1s")
    // Errors are hidden for cancel/Wi-Fi-change/no-IPv4 skips and truncated to 80 chars otherwise.
    check(ProbeResult(Probe.SWEEP, ProbePhase.SKIPPED, error = "Scan cancelled. Your history is unchanged.", reason = SkipReason.CANCELLED).summary() == "Skipped — cancelled")
    check(ProbeResult(Probe.SWEEP, ProbePhase.SKIPPED, error = "Wi-Fi changed. No scan saved.", reason = SkipReason.WIFI_CHANGED).summary() == "Skipped — Wi-Fi changed")
    check(errorProbe.copy(error = "E".repeat(100)).summary() == "Skipped — probe error · " + "E".repeat(80))
    check(errorProbe.copy(error = "").summary() == "Skipped — probe error")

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

    // CYB-19 regression (expected to FAIL until Forge fixes Inventory.deviceRow):
    // an observation with no recorded source must stay Unknown and must not set
    // lastConfirmedAt. Currently Inventory maps an empty source to "mDNS".
    val sourceless = Inventory.append(Inventory.create("sourceless", "Sourceless"), listOf(
        Announcement("Mystery", "_http._tcp.", "192.0.2.43", identity = "ip/192.0.2.43")
    ), 103, null, null)
    val sourcelessRow = sourceless.getJSONArray("scans").getJSONObject(0).getJSONArray("rows").getJSONObject(0)
    val sourcelessDevice = sourceless.getJSONObject("devices").getJSONObject("d1")
    check(Evidence.ofRow(sourcelessRow) == Evidence.UNKNOWN && !sourcelessDevice.has("lastConfirmedAt")) {
        "CYB-19 regression: empty source became ${Evidence.ofRow(sourcelessRow)} with sources=" +
            sourcelessRow.optJSONArray("sources") + ", lastConfirmedAt=" +
            sourcelessDevice.optLong("lastConfirmedAt", -1)
    }

    println("Passed legacy profile, grouping, address change, labels, scan history, absence, return, identity, retention, DNS PTR, vendor, diagnostics, warning, evidence, filter and CYB-26 regression checks.")
}
