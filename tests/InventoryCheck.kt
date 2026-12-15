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
    println("Passed legacy profile, grouping, address change, labels, scan history, absence, return, identity, retention, DNS PTR and vendor checks.")
}
