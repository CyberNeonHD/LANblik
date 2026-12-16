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

    // --- regression checks: diagnostics/evidence edge cases ---
    // Probe order is the fixed checklist order.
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

    println("Passed legacy profile, grouping, address change, labels, scan history, absence, return, identity, retention, DNS PTR, vendor, diagnostics, warning, evidence, filter, enrichment, UPnP policy, MAC, Wake-on-LAN, timeline and regression checks.")
}
