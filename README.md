# LANblik 0.1.7

LANblik is a free, open-source network inventory app for Android 13+. It scans your Wi-Fi with mDNS, UPnP, a TCP sweep and router DNS, then saves each scan so you can see which devices appeared, returned or disappeared over time. Everything is stored locally on your phone.

## How a scan works

A scan runs four probes at the same time and combines their results by IP address:

- DNS-SD/mDNS for printers, media players, HomeKit, NAS and similar services.
- UPnP/SSDP for routers, TVs, consoles and storage devices.
- A bounded TCP sweep of the local `/24` for every powered-on host, including devices that advertise no services.
- Reverse DNS through the local resolver for the whole `/24`. Routers such as UniFi keep a PTR record for every DHCP client, which finds Windows laptops whose firewall silently drops mDNS, UPnP and TCP probes.

A probe that is unavailable does not cancel the scan. Guest Wi-Fi or client isolation can still hide devices. Router DNS may briefly keep a name for a device that has just disconnected.

While a scan runs, Overview shows a live four-row checklist for mDNS, UPnP/SSDP, the TCP address sweep and router DNS, including probe results and sweep progress. After a scan, each saved scan stores per-probe status, timing, counts and derived warnings in a `diagnostics` object; the Overview card and the History diagnostics dialog explain missing devices, unavailable mDNS, captive portals or missing IPv4. Scans saved by v0.1.4 still load and compare unchanged and show that diagnostics were not recorded.

Devices also carry an evidence confidence label derived from their recorded sources: live mDNS, UPnP or address-sweep answers are **Confirmed**, router DNS or ARP-cache entries are **Unconfirmed** (not necessarily offline), and rows without recognized sources are **Unknown**. The Devices filter can show only unconfirmed devices, and device details show when the device was last confirmed live. These fields are additive, so older profiles load unchanged.

Where Android still exposes the ARP table, the MAC address of a host is also read and turned into a vendor name in the device details.

Devices with mDNS TXT records or a reachable local UPnP description also show manufacturer, model, model number, serial, firmware/software hint and presentation URL in a separate Device identity card. UPnP description requests are limited to the scanned Wi-Fi subnet, use short timeouts and a response-size cap, and never follow redirects or contact external hosts. Devices that advertise nothing show a short fallback line; metadata fields are additive and optional, so profiles saved by older versions load unchanged.

Device details include quick actions: copy the IP or MAC address, open the presentation URL or device web address in the system browser, and send a Wake-on-LAN magic packet. A MAC address can be set or corrected in the edit dialog when Android hides the ARP table; it is validated, normalised to colon-separated uppercase and stored locally. Wake-on-LAN sends the standard 102-byte packet on UDP ports 9 and 7 through the active Wi-Fi network, off the main thread, and reports only that the packet was sent because delivery cannot be confirmed. It needs the same Wi-Fi network/VLAN, target hardware support and standby power; no new permissions or dependencies are added.

Device details also show an availability summary across retained scans, with a Presence history dialog listing each scan newest first as Seen, New, Returned or Not seen and noting IP changes. History is derived on demand from the existing 50 retained scans, so no storage format changes are needed; "Not seen" means the device was missed by that scan, not that it is powered off.

Stored profiles are validated and normalized on load and save: missing legacy fields receive safe defaults, orphan scan rows keep a placeholder device entry, extra scans are trimmed to the existing 50-scan limit and non-monotonic timestamps are reordered. Unreadable profile rows are set aside in a quarantine table and reported non-destructively instead of blocking startup. Before an existing profile is overwritten, its previous body is saved in a one-generation local backup table, and Restore previous version swaps it back atomically after confirmation (the current version is backed up first). Legacy v0.1.x profiles still load and compare unchanged.

The profiles menu can export the selected profile or all profiles as a versioned JSON backup, export the latest scan as RFC 4180-safe CSV, and import a JSON backup as new profiles. Imports are validated completely before any database write, capped at 10 MB with schema version 1 only, never overwrite existing profiles, regenerate colliding profile IDs and rename name collisions with an imported suffix. Export and import use the Android Storage Access Framework with no storage permissions. Files are plain text and include names, labels, notes, IPs and MACs; there is no encryption or cloud sync.

Overview and Devices also offer Share snapshot, which builds a readable plain-text device list and sends it through the system share sheet. IP and MAC addresses are hidden by default and only included when explicitly turned on in the preview dialog; no data is saved and no network or storage permission is used.


## Updating

The supplied development APK uses the same application ID, debug certificate and local SQLite profile format as earlier LANblik APKs. Install it over the previous version to retain local scans and labels. Do not uninstall the existing version first. APKs signed with a different development key have a different update identity.

## Build

Open the project in Android Studio with JDK 17 or later and platform SDK 36. The Gradle project uses Android Gradle Plugin 8.13.0 and Kotlin 2.1.21. Gradle sync needs access to its dependencies.

The delivered APK was built with build-sdk.ps1 using the offline SDK tools, Kotlin 2.1.21 bundled with Android Studio, build-tools 36.1.0, JDK 21, and an existing Android debug keystore. The source archive contains no signing keys.

## Verification

`tests/InventoryCheck.kt` is a small JVM test suite for the inventory code. It checks:

- opening profiles saved by older LANblik versions
- keeping a device's entry when its IP address changes
- the New, Seen, Returned and Not seen statuses
- how many scans are kept in history
- parsing DNS PTR replies
- vendor lookup from a MAC address
- diagnostics serialization, old-scan compatibility and warning derivation
- evidence confidence mapping, the Unconfirmed filter and `lastConfirmedAt` transitions
- mDNS TXT and UPnP description parsing, local-only fetch policy and metadata merge/backward compatibility
- MAC validation, Wake-on-LAN magic-packet bytes and subnet broadcast derivation
- presence timeline statuses, availability summary, IP changes, rename and empty/malformed history
- profile validation/normalization, orphan rows, scan limits, timestamp ordering and legacy compatibility
- backup policy, restore planning, JSON envelope parse/serialize, import ID/name collision handling and CSV escaping
- snapshot default redaction, opt-in IP/MAC, empty/no-scan states, line formatting and length cap

The suite uses `Inventory.kt`, `DnsPacket.kt`, `Vendor.kt`, `Diagnostics.kt`, `DeviceIdentity.kt`, `UpnpPolicy.kt`, `WakeOnLan.kt`, `ProfileSafety.kt`, `ProfileBackups.kt`, `BackupFiles.kt` and `DeviceSnapshot.kt`, so compile those files together, with an `org.json` library on the classpath (`org.json:json:20250517`), and run the `be.lanblik.app.InventoryCheckKt` main class:

Example:
```sh
kotlinc -jvm-target 17 -include-runtime -classpath json-20250517.jar \
  -d test.jar tests/InventoryCheck.kt \
  app/src/main/java/be/lanblik/app/Inventory.kt \
  app/src/main/java/be/lanblik/app/DnsPacket.kt \
  app/src/main/java/be/lanblik/app/Diagnostics.kt \
  app/src/main/java/be/lanblik/app/Vendor.kt \
  app/src/main/java/be/lanblik/app/DeviceIdentity.kt \
  app/src/main/java/be/lanblik/app/UpnpPolicy.kt \
  app/src/main/java/be/lanblik/app/WakeOnLan.kt \
  app/src/main/java/be/lanblik/app/ProfileSafety.kt \
  app/src/main/java/be/lanblik/app/ProfileBackups.kt \
  app/src/main/java/be/lanblik/app/BackupFiles.kt \
  app/src/main/java/be/lanblik/app/DeviceSnapshot.kt

java -cp "test.jar:json-20250517.jar" be.lanblik.app.InventoryCheckKt
```

Scanning real devices requires an authorized Wi-Fi network. Discovery is best-effort, since guest Wi-Fi and client isolation can hide devices. A host that ignores mDNS, UPnP and TCP probes and has no router DNS record cannot be found. (I think, need to research this further).
