# Offline build for Windows with JDK 21, Android SDK 36 and standard Android debug signing.
# -VerifyRelease performs local-only release verification and writes provenance; it never pushes, tags or publishes.
param([switch]$VerifyRelease)
$ErrorActionPreference='Stop'
if(!$env:JAVA_HOME){$env:JAVA_HOME='C:\Program Files\Android\Android Studio\jbr'}
if(!$env:ANDROID_HOME){$env:ANDROID_HOME="$env:USERPROFILE\AppData\Local\Android\Sdk"}
$bt="$env:ANDROID_HOME\build-tools\36.1.0"
$jar="$env:ANDROID_HOME\platforms\android-36\android.jar"
if(!(Test-Path "$env:USERPROFILE\.android\debug.keystore")){ throw 'Build a debug app in Android Studio first to generate your local Android debug key.' }
Push-Location $PSScriptRoot
$priorPath=$env:Path
try {
$env:Path="$env:JAVA_HOME\bin;$bt;"+$env:Path
$ErrorActionPreference='Stop'
function Check-Result {if($LASTEXITCODE -ne 0){throw "Build failed $LASTEXITCODE"}}

$config=@{}
foreach($line in (Get-Content -LiteralPath 'release\release.properties')){
  $trimmed=$line.Trim()
  if(!$trimmed -or $trimmed.StartsWith('#')){continue}
  $separator=$trimmed.IndexOf('=')
  if($separator -lt 1){continue}
  $config[$trimmed.Substring(0,$separator).Trim()]=$trimmed.Substring($separator+1).Trim()
}
$versionCode=$config['versionCode']
$versionName=$config['versionName']
$baselineVersionCode=[int]$config['baselineVersionCode']
$baselineVersionName=$config['baselineVersionName']
$expectedSigning=$config['certificateSha256']
$keyAlias=$config['keyAlias']
if($env:LANBLIK_EXPECTED_SIGNING_SHA256){$candidate=$env:LANBLIK_EXPECTED_SIGNING_SHA256.Trim(); if($candidate){$expectedSigning=$candidate}}

if($VerifyRelease){
  if([int]$versionCode -le $baselineVersionCode){throw "versionCode $versionCode was not bumped past baseline $baselineVersionCode"}
  if($versionName -eq $baselineVersionName){throw "versionName $versionName was not bumped past baseline $baselineVersionName"}
}

$src="app\src\main"
$out="build\sdk-"+[guid]::NewGuid().ToString("N")
New-Item -ItemType Directory -Force "$out\classes", "$out\dex", "build\apk" | Out-Null
$buildCommit='Unavailable'
try {
  $gitOutput = & git -C $PSScriptRoot rev-parse --short HEAD 2>$null
  if($LASTEXITCODE -eq 0 -and $gitOutput){ $first=@($gitOutput)[0]; if($first){ $buildCommit=$first.ToString().Trim() } }
} catch { $buildCommit='Unavailable' }
try { $buildCommitFull = & git -C $PSScriptRoot rev-parse HEAD 2>$null; if($LASTEXITCODE -ne 0){$buildCommitFull=$buildCommit} } catch { $buildCommitFull=$buildCommit }
$buildTimestamp='Unavailable'
try { $buildTimestamp=[DateTime]::UtcNow.ToString("yyyy-MM-dd'T'HH:mm:ss'Z'") } catch { $buildTimestamp='Unavailable' }
$generated="$out\generated\BuildConfig.kt"
New-Item -ItemType Directory -Force "$out\generated" | Out-Null
$escapedCommit=$buildCommit.Replace('\','\\').Replace('"','\"')
$escapedTimestamp=$buildTimestamp.Replace('\','\\').Replace('"','\"')
$escapedExpected=$expectedSigning.Replace('\','\\').Replace('"','\"')
$buildConfig = @"
package be.lanblik.app

object BuildConfig {
    const val BUILD_COMMIT = "$escapedCommit"
    const val BUILD_TIMESTAMP = "$escapedTimestamp"
    const val EXPECTED_SIGNING_SHA256 = "$escapedExpected"
}
"@
Set-Content -LiteralPath $generated -Value $buildConfig -Encoding utf8
(Get-Content "$src\AndroidManifest.xml" -Raw).Replace('<manifest xmlns','<manifest package="be.lanblik.app" xmlns') | Set-Content -LiteralPath "$out\manifest.xml" -Encoding utf8
aapt2 compile --dir "$src\res" -o "$out\res.zip";Check-Result
aapt2 link -I "$jar" --manifest "$out\manifest.xml" --min-sdk-version 33 --target-sdk-version 36 --version-code $versionCode --version-name $versionName -o "$out\base.apk" "$out\res.zip";Check-Result
$compiler=Join-Path $env:ProgramFiles "Android\Android Studio\plugins\Kotlin\kotlinc"
$sources = @((Get-ChildItem "$src\java" -Recurse -Filter *.kt).FullName) + @($generated)
& "$compiler\bin\kotlinc.bat" -jvm-target 17 -classpath "$jar" -d "$out\classes" $sources
Check-Result
jar cf "$out\code.jar" -C "$out\classes" .;Check-Result
d8.bat --min-api 33 --lib "$jar" --output "$out\dex" "$out\code.jar" "$compiler\lib\kotlin-stdlib.jar";Check-Result
jar uf "$out\base.apk" -C "$out\dex" classes.dex;Check-Result
zipalign -f 4 "$out\base.apk" "$out\aligned.apk";Check-Result
$apk="build\apk\LANblik-$versionName.apk"

if($VerifyRelease){
  $keystorePath=$env:LANBLIK_KEYSTORE_PATH
  $keystorePassword=$env:LANBLIK_KEYSTORE_PASSWORD
  $keystoreAlias=$env:LANBLIK_KEYSTORE_ALIAS
  if(!$keystoreAlias){$keystoreAlias=$keyAlias}
  if(!$keystorePath -or !(Test-Path -LiteralPath $keystorePath) -or !$keystorePassword -or !$keystoreAlias){throw 'No release signing configuration: set LANBLIK_KEYSTORE_PATH, LANBLIK_KEYSTORE_PASSWORD and LANBLIK_KEYSTORE_ALIAS outside the repository'}
  if(!$env:LANBLIK_KEYSTORE_KEY_PASSWORD){$env:LANBLIK_KEYSTORE_KEY_PASSWORD=$keystorePassword}
  $keytool=Join-Path $env:JAVA_HOME 'bin\keytool.exe'
  if(!(Test-Path -LiteralPath $keytool)){$keytool='keytool'}
  $keyOutput = & $keytool -list -v -storetype PKCS12 -keystore $keystorePath -storepass:env LANBLIK_KEYSTORE_PASSWORD -alias $keystoreAlias 2>$null
  Check-Result
  $match=[regex]::Match(($keyOutput -join "`n"),'SHA256:\s*([0-9A-Fa-f:]+)')
  if(!$match.Success){throw 'keytool did not report a SHA-256 certificate fingerprint'}
  $actualFingerprint=($match.Groups[1].Value -replace ':','').ToUpperInvariant()
  $expectedFingerprint=($expectedSigning -replace ':','').ToUpperInvariant()
  if($actualFingerprint -ne $expectedFingerprint){throw 'signing certificate SHA-256 does not match the expected fingerprint'}
  apksigner.bat sign --ks $keystorePath --ks-key-alias $keystoreAlias --ks-pass env:LANBLIK_KEYSTORE_PASSWORD --key-pass env:LANBLIK_KEYSTORE_KEY_PASSWORD --v4-signing-enabled false --out $apk "$out\aligned.apk";Check-Result
} else {
  apksigner.bat sign --ks "$env:USERPROFILE\.android\debug.keystore" --ks-key-alias androiddebugkey --ks-pass pass:android --key-pass pass:android --v4-signing-enabled false --out $apk "$out\aligned.apk";Check-Result
}
apksigner.bat verify --verbose $apk;Check-Result
aapt dump badging $apk | Select-Object -First 17

if($VerifyRelease){
  $releaseOut='build\release'
  New-Item -ItemType Directory -Force $releaseOut | Out-Null
  $apkHash=(Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash.ToLowerInvariant()
  $keystoreHash=(Get-FileHash -LiteralPath $keystorePath -Algorithm SHA256).Hash.ToLowerInvariant()

  $aabStatus='skipped_no_offline_bundle_tool'
  if(Get-Command bundle -ErrorAction SilentlyContinue){$aabStatus='skipped_no_offline_bundle_pipeline'}
  $gradleWrapper=Join-Path $PSScriptRoot 'gradlew.bat'
  if((Test-Path -LiteralPath $gradleWrapper) -and $env:JAVA_HOME){
    try {
      & $gradleWrapper --offline :app:bundleRelease | Out-Null
      if($LASTEXITCODE -eq 0 -and (Test-Path -LiteralPath 'build\outputs\bundle\release\app-release.aab')){$aabStatus='built'}
    } catch { $aabStatus='skipped_gradle_offline_unavailable' }
  }

  $manifest=[ordered]@{
    schema='lanblik.provenance.v1'
    generatedBy='build-sdk.ps1 -VerifyRelease'
    versionName=$versionName
    versionCode=[int]$versionCode
    baselineVersion=[ordered]@{versionCode=$baselineVersionCode;versionName=$baselineVersionName}
    commit=$buildCommitFull
    commitShort=$buildCommit
    certificateSha256=$expectedSigning
    keystoreSha256=$keystoreHash
    keyAlias=$keystoreAlias
    timestampUtc=$buildTimestamp
    verification=[ordered]@{apksigner='pass';certificate='match';aab=$aabStatus}
    artifacts=@(
      [ordered]@{type='apk';name=(Split-Path -Leaf $apk);sha256=$apkHash;sizeBytes=(Get-Item -LiteralPath $apk).Length;verified=$true}
    )
  }
  $manifest | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath "$releaseOut\provenance-manifest.json" -Encoding utf8

  $notes=Get-Content -LiteralPath 'docs\RELEASE_NOTES_TEMPLATE.md' -Raw
  $substitutions=[ordered]@{
    '{{VERSION_NAME}}'=$versionName
    '{{VERSION_CODE}}'=$versionCode
    '{{COMMIT}}'=$buildCommitFull
    '{{APK_SHA256}}'=$apkHash
    '{{CERT_SHA256}}'=$expectedSigning
    '{{TIMESTAMP}}'=$buildTimestamp
    '{{TEST_STATUS}}'='See task report'
    '{{KNOWN_LIMITATIONS}}'='None recorded by the tooling'
  }
  foreach($key in $substitutions.Keys){$notes=$notes.Replace($key,[string]$substitutions[$key])}
  Set-Content -LiteralPath "$releaseOut\release-notes.md" -Value $notes -Encoding utf8

  Write-Output "verifyRelease: version $versionName ($versionCode), commit $buildCommit"
  Write-Output 'verifyRelease: signing certificate SHA-256 matches expected fingerprint'
  Write-Output "verifyRelease: apksigner verify passed for $(Split-Path -Leaf $apk)"
  Write-Output "verifyRelease: AAB $aabStatus"
  Write-Output 'verifyRelease: local verification only; no push, tag, merge or publish was performed'
}
} finally {
$env:Path=$priorPath
Pop-Location
}
