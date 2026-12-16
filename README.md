# LANblik

LANblik is a local Wi-Fi inventory app for Android 13 and later. Scan your network to see which devices respond, then compare saved scans to spot new devices, returning devices, and devices a scan missed. Scans, labels, and notes stay on your phone.

**[Download LANblik 0.2.0 beta](https://github.com/Kobibyte/LANblik/releases/download/Beta-V0.2.0/LANblik-0.2.0.apk)** · [Release notes and all versions](https://github.com/Kobibyte/LANblik/releases)

## Get started

1. Open the downloaded APK on your phone. If Android prompts you, allow installation from the app you used to open it.
2. Join a Wi-Fi network you manage or have permission to scan.
3. In LANblik, open **Network profiles** and create or select a profile for that network.
4. On **Overview**, tap **Scan network**. Open **Devices** for device details or **History** to compare scans. In History, tap **Pin** on a scan you want to keep as a baseline.

**Updating an existing install:** Android requires a matching signing certificate to update in place. If you’re switching between builds signed with different keys, export a JSON backup from **Network profiles** before uninstalling. Import it after installing the new build. **About this build** shows the installed version and signing fingerprint.

## What you can do

- **Track changes.** Keep up to 50 scans per profile, including up to five pinned baselines. Compare against a baseline to see unexpected devices, or star devices to see when they appear or go missing after a manual scan.
- **Organize devices.** Add custom names, icons, and notes. View advertised manufacturer and model, discovery sources, IP changes, and presence history. Review and merge duplicate entries when they refer to the same device.
- **Work with individual devices.** Copy an IP or MAC address, open a device’s web interface, run an on-demand check of common TCP ports on that device, or send a Wake-on-LAN packet to compatible hardware.
- **Check Wi-Fi and scan health.** See signal strength, band, gateway, and DNS details. Scan diagnostics show which discovery methods ran and flag issues such as missing IPv4 or a captive portal.
- **Export or share.** Export one or all profiles as JSON, export the latest scan as CSV, or share a text snapshot with IP and MAC addresses hidden by default. JSON imports create new profiles. Exported files are plain text and may contain device details and notes.

## How discovery works

LANblik looks for mDNS/DNS-SD and UPnP/SSDP announcements, checks reachability on the local IPv4 subnet, and asks the network’s DNS resolver for device names. The address sweep covers up to a `/24` around the phone on larger networks. MAC addresses and vendor names depend on the information Android makes available or a MAC address you add yourself.

| Device evidence | What it means |
| --- | --- |
| **Confirmed** | A device responded to mDNS, UPnP, or the TCP address sweep. |
| **Unconfirmed** | The device appeared in router DNS or Android’s ARP cache. Those records can outlast a connection. |
| **Unknown** | The saved result has no recognized discovery source. |

If devices are missing, select the scan in **History** and open **Diagnostics**. Guest Wi-Fi, access-point isolation, VPN routing, and device firewalls can limit discovery. A device marked **Not seen** may still be online. If the Wi-Fi name is missing, use **Allow Wi-Fi name access** in the **Wi-Fi** tab.

## Build from source

### Windows SDK build

The [Windows build script](build-sdk.ps1) uses JDK 21, Android SDK Platform 36, Build Tools 36.1.0, Android Studio’s bundled Kotlin compiler, and your local Android debug keystore. With those tools installed, run from the repository root in PowerShell:

```powershell
.\build-sdk.ps1
```

The script writes `build/apk/LANblik-<version>.apk`.

### Gradle build

Use JDK 17, Android SDK Platform 36, and a standalone Gradle 8.14.3 installation on your `PATH`. The checked-in Gradle 9.7.1 wrapper fails during initialization with Android Gradle Plugin 8.13.0. [Android Gradle Plugin compatibility](https://developer.android.com/build/releases/agp-8-13-0-release-notes)

```sh
gradle :app:assembleDebug
```

Gradle writes `app/build/outputs/apk/debug/app-debug.apk`.

## Run the checks

Run the release-tooling checks with Python 3:

```sh
python tests/release_tooling_check.py
```

The [JVM inventory suite](tests/InventoryCheck.kt) covers scan history, legacy profiles, device matching, diagnostics, baseline retention, backup and import, and release edge cases. Run it with Kotlin 2.1.21 and JDK 17 or later. [org.json 20250517 JAR](https://repo.maven.apache.org/maven2/org/json/json/20250517/json-20250517.jar)

<details>
<summary>JVM test commands</summary>

Save `json-20250517.jar` in the repository’s `build/` directory, then run in Bash:

```bash
src=app/src/main/java/be/lanblik/app
kotlinc -jvm-target 17 -include-runtime -classpath build/json-20250517.jar \
  -d build/inventory-check.jar tests/InventoryCheck.kt \
  "$src/Inventory.kt" "$src/DnsPacket.kt" "$src/Diagnostics.kt" "$src/Vendor.kt" \
  "$src/DeviceIdentity.kt" "$src/UpnpPolicy.kt" "$src/WakeOnLan.kt" \
  "$src/ProfileSafety.kt" "$src/ProfileBackups.kt" "$src/BackupFiles.kt" \
  "$src/DeviceSnapshot.kt" "$src/PortInspector.kt" "$src/Experience.kt" \
  "$src/NetworkHealth.kt" "$src/Theme.kt" "$src/DeviceDuplicates.kt" "$src/BuildInfo.kt"
java -cp "build/inventory-check.jar:build/json-20250517.jar" be.lanblik.app.InventoryCheckKt
```

On Windows, use `;` as the Java classpath separator, as in `java -cp "build/inventory-check.jar;build/json-20250517.jar" be.lanblik.app.InventoryCheckKt`.

</details>

## Verify a release build

[Release configuration](release/release.properties) records the current version, the baseline version, and the expected signing certificate fingerprint. Verification checks the version bump, verifies the APK signature and certificate, and writes `provenance-manifest.json` and `release-notes.md` locally.

Set `LANBLIK_KEYSTORE_PATH` and `LANBLIK_KEYSTORE_PASSWORD` for the release keystore. Set `LANBLIK_KEYSTORE_ALIAS` to override the configured alias, and set `LANBLIK_KEYSTORE_KEY_PASSWORD` if the key password differs from the keystore password.

- **Windows SDK** runs in PowerShell. Use `.\build-sdk.ps1 -VerifyRelease`. Find the reports in `build/release/`.
- **Gradle** uses the setup above. Run `gradle :app:verifyRelease`. Add `:app:bundleRelease` before `:app:verifyRelease` to build an Android App Bundle. Find the reports in `app/build/release/`.

Built by [Kobibyte](https://github.com/Kobibyte).
