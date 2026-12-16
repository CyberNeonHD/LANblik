# LANblik 0.2.0 (release candidate)

LANblik is made by Kobibyte.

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

Devices can be marked as watched from the detail header star or the edit dialog. The Overview watchlist shows each watched device with its name, IP, present/absent badge and last seen time, tapping opens device details, and the Devices filter gains a Watched option. After a saved scan, a non-blocking Overview banner summarises watched devices that went missing, returned or were newly seen; the first scan is treated as a baseline and produces no alerts. Alerts are in-app only, with no background scanning, notifications or new permissions, and rely on the existing manual scans. The optional `watch` flag is additive, defaults to false for older profiles, and watched devices without other user data survive the 50-scan retention cleanup until unwatched.

A scan in History can be pinned as a known-good baseline with Pin/Unpin. Up to five scans can be pinned; pinned scans survive the 50-scan cap while the newest unpinned scans fill the remaining slots, and a device that appears only in a pinned scan is kept by cleanup. Overview shows an unexpected-device count and names relative to the newest pinned baseline (or a clear no-baseline state), and Overview/Devices default comparisons use the pinned scan when one is present while History still allows choosing another comparison. Unexpected devices are calculated directly against the baseline without a per-device ignore list. The `pinned` field is additive and optional, so legacy scans behave as unpinned; unpinning restores normal eviction and index mapping.

Device details also offer an on-demand Port inspector. Tapping Inspect open ports checks a curated list of common TCP ports on that single IPv4 device only, through the active Wi-Fi network, using bounded concurrency, short connect timeouts and cancellation on dialog dismiss or Activity stop. Results are grouped as Open, Closed and Filtered with service labels for known ports and show a last-inspected timestamp; results are saved as an optional `portInspection` object with the timestamp and open ports, and older profiles load without one. Routine scans never probe these ports and existing sweep behaviour is unchanged. Probing performs TCP connect checks only: it is best-effort, IPv4-only, does not grab banners or tunnel credentials/TLS, is not a security audit, and adds no permissions or dependencies.

Stored profiles are validated and normalized on load and save: missing legacy fields receive safe defaults, orphan scan rows keep a placeholder device entry, extra scans are trimmed to the existing 50-scan limit and non-monotonic timestamps are reordered. Pinned scans are retained among the 50 scans. Unreadable profile rows are set aside in a quarantine table and reported non-destructively instead of blocking startup. Before an existing profile is overwritten, its previous body is saved in a one-generation local backup table, and Restore previous version swaps it back atomically after confirmation (the current version is backed up first). Legacy v0.1.x profiles still load and compare unchanged.

The profiles menu can export the selected profile or all profiles as a versioned JSON backup, export the latest scan as RFC 4180-safe CSV, and import a JSON backup as new profiles. Imports are validated completely before any database write, capped at 10 MB with schema version 1 only, never overwrite existing profiles, regenerate colliding profile IDs and rename name collisions with an imported suffix. Export and import use the Android Storage Access Framework with no storage permissions. Files are plain text and include names, labels, notes, IPs and MACs; there is no encryption or cloud sync.

Overview and Devices also offer Share snapshot, which builds a readable plain-text device list and sends it through the system share sheet. IP and MAC addresses are hidden by default and only included when explicitly turned on in the preview dialog; no data is saved and no network or storage permission is used.

LANblik follows the Android system light/dark setting and updates immediately when it changes. The dark palette keeps the green/ink/lime character with contrast-checked text, badges and controls; light mode keeps the existing look. Interactive controls carry TalkBack labels and state descriptions, progress and status changes are announced, touch targets are at least 48dp, and dialogs scroll so larger system fonts and 200% scaling do not clip actions. The app still uses only programmatic Android Views with no new dependencies or permissions.

On a fresh install, Overview shows a dismissible three-step getting-started card covering local-only operation, choosing a profile for the current Wi-Fi and running a first scan. Dismissal is stored in SharedPreferences so it does not return after restart. Dead ends now use one reusable empty-state layout with an icon, title, explanation and 48dp action for no profile, no scans, no search results, Wi-Fi disconnected and zero devices found; zero-result and Wi-Fi states also include a short "Why am I seeing nothing?" explainer about guest Wi-Fi/client isolation, VPNs and AP isolation.

Overview and the Wi-Fi tab show a "This network" card with SSID, band, signal in dBm plus a plain-language rating (Excellent/Good/Weak/Very weak/Unavailable), gateway and DNS from the existing `Radio` snapshot, along with a static "If devices are missing" checklist. A custom sparkline draws signal values already stored with each retained scan, handling zero or one scan with "Scan twice to see trend." and missing values as gaps, and exposes a text summary such as "Signal trend, stable, latest -60 dBm" for TalkBack. The card adds no schema fields and requests no new permissions or location/Wi-Fi access.


## Updating

The supplied development APK uses the same application ID, debug certificate and local SQLite profile format as earlier LANblik APKs. Install it over the previous version to retain local scans and labels. Do not uninstall the existing version first. APKs signed with a different development key have a different update identity.

## Build

Open the project in Android Studio with JDK 17 or later and platform SDK 36. The Gradle project uses Android Gradle Plugin 8.13.0 and Kotlin 2.1.21. Gradle sync needs access to its dependencies.

The delivered APK was built with build-sdk.ps1 using the offline SDK tools, Kotlin 2.1.21 bundled with Android Studio, build-tools 36.1.0, JDK 21, and an existing Android debug keystore. The source archive contains no signing keys.

## Release verification

`release/release.properties` is the single source of truth for the version code, version name, baseline version and the public signing-certificate SHA-256 fingerprint. It contains no secrets. The v0.2.0 build gate bumps `versionCode`/`versionName` there; verification refuses to run until they are strictly newer than the baseline.

Run `./gradlew verifyRelease` (or `gradlew.bat verifyRelease`) for the cross-platform Gradle path, or `powershell -File build-sdk.ps1 -VerifyRelease` for the Windows offline SDK path. Both build a release APK, verify it with `apksigner verify`, check the signing certificate fingerprint with `keytool`, and write `build/release/provenance-manifest.json` and `build/release/release-notes.md`.

The Gradle path runs a `preflightRelease` gate before any build task, so an unbumped version or missing/mismatched signing configuration fails without producing artifacts. AAB generation is optional: include `:app:bundleRelease` in the invocation (for example `./gradlew :app:bundleRelease :app:verifyRelease`) to build one, and `verifyRelease` records it in the manifest when output is present. A missing or unavailable AAB toolchain is recorded as `skipped_no_aab_output` and never prevents the verified APK manifest from being written. The offline PowerShell path attempts its optional AAB inside a try/catch with the same fallback.

Signing inputs are read only from `LANBLIK_KEYSTORE_PATH`, `LANBLIK_KEYSTORE_PASSWORD`, `LANBLIK_KEYSTORE_ALIAS` and optional `LANBLIK_KEYSTORE_KEY_PASSWORD` in the environment (or matching `lanblik*` Gradle properties). The keystore stays outside the repository; no keystore, password or private key is committed or printed. The manifest records the public certificate fingerprint and a hash of the keystore file only.

These tasks are strictly local: they never push, tag, merge, publish or modify `main`. Publishing still requires separate explicit approval.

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
- watchlist toggling, legacy defaults, present/absent entries, retention cleanup, presence-change kinds and summaries, first-scan baseline and zero-watch states
- pinned-baseline pin/unpin, soft cap, scan retention, device retention, comparison index mapping, unpin eviction, pinned comparison statuses and unexpected-device calculation
- port catalog labels, IPv4 validation, status classification, row/summary formatting, grouped results, JSON save/parse/merge and old-profile compatibility
- profile validation/normalization, orphan rows, scan limits, timestamp ordering and legacy compatibility
- backup policy, restore planning, JSON envelope parse/serialize, import ID/name collision handling and CSV escaping
- snapshot default redaction, opt-in IP/MAC, empty/no-scan states, line formatting and length cap
- light/dark palette selection, night-mode detection and body-text/badge contrast checks
- onboarding step content and dismissal state, empty-state selection and action mapping, signal rating thresholds, and sparkline trend/gap/bounds handling for 0, 1, 2 and many scans
- duplicate review hints, ambiguous keys, identity-cap eviction, dismissal and manual merge preservation/idempotency
- About build metadata fallbacks, signing-certificate SHA-256 normalization and verified/mismatch/unconfigured statuses

The suite uses `Inventory.kt`, `DnsPacket.kt`, `Vendor.kt`, `Diagnostics.kt`, `DeviceIdentity.kt`, `UpnpPolicy.kt`, `WakeOnLan.kt`, `ProfileSafety.kt`, `ProfileBackups.kt`, `BackupFiles.kt`, `DeviceSnapshot.kt`, `PortInspector.kt`, `Experience.kt`, `NetworkHealth.kt`, `Theme.kt`, `DeviceDuplicates.kt` and `BuildInfo.kt`, so compile those files together, with an `org.json` library on the classpath (`org.json:json:20250517`), and run the `be.lanblik.app.InventoryCheckKt` main class:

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
  app/src/main/java/be/lanblik/app/DeviceSnapshot.kt \
  app/src/main/java/be/lanblik/app/PortInspector.kt \
  app/src/main/java/be/lanblik/app/Experience.kt \
  app/src/main/java/be/lanblik/app/NetworkHealth.kt \
  app/src/main/java/be/lanblik/app/Theme.kt \
  app/src/main/java/be/lanblik/app/DeviceDuplicates.kt \
  app/src/main/java/be/lanblik/app/BuildInfo.kt

java -cp "test.jar:json-20250517.jar" be.lanblik.app.InventoryCheckKt
```

Scanning real devices requires an authorized Wi-Fi network. Discovery is best-effort, since guest Wi-Fi and client isolation can hide devices. A host that ignores mDNS, UPnP and TCP probes and has no router DNS record cannot be found. (I think, need to research this further).
