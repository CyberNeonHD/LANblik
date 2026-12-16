# Offline build for Windows with JDK 21, Android SDK 36 and standard Android debug signing.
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
$src="app\src\main"
$out="build\sdk-"+[guid]::NewGuid().ToString("N")
New-Item -ItemType Directory -Force "$out\classes", "$out\dex", "build\apk" | Out-Null
$buildCommit='Unavailable'
try {
  $gitOutput = & git -C $PSScriptRoot rev-parse --short HEAD 2>$null
  if($LASTEXITCODE -eq 0 -and $gitOutput){ $first=@($gitOutput)[0]; if($first){ $buildCommit=$first.ToString().Trim() } }
} catch { $buildCommit='Unavailable' }
$buildTimestamp='Unavailable'
try { $buildTimestamp=[DateTime]::UtcNow.ToString("yyyy-MM-dd'T'HH:mm:ss'Z'") } catch { $buildTimestamp='Unavailable' }
$expectedSigning='05:6F:3A:4F:73:AD:67:EC:C5:A9:28:B9:C2:29:AA:B0:3D:EC:EB:2B:9E:DE:90:06:30:D7:73:D9:D2:59:CF:75'
if($env:LANBLIK_EXPECTED_SIGNING_SHA256){ $candidate=$env:LANBLIK_EXPECTED_SIGNING_SHA256.Trim(); if($candidate){ $expectedSigning=$candidate } }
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
aapt2 link -I "$jar" --manifest "$out\manifest.xml" --min-sdk-version 33 --target-sdk-version 36 --version-code 8 --version-name 0.1.7 -o "$out\base.apk" "$out\res.zip";Check-Result
$compiler=Join-Path $env:ProgramFiles "Android\Android Studio\plugins\Kotlin\kotlinc"
$sources = @((Get-ChildItem "$src\java" -Recurse -Filter *.kt).FullName) + @($generated)
& "$compiler\bin\kotlinc.bat" -jvm-target 17 -classpath "$jar" -d "$out\classes" $sources
Check-Result
jar cf "$out\code.jar" -C "$out\classes" .;Check-Result
d8.bat --min-api 33 --lib "$jar" --output "$out\dex" "$out\code.jar" "$compiler\lib\kotlin-stdlib.jar";Check-Result
jar uf "$out\base.apk" -C "$out\dex" classes.dex;Check-Result
zipalign -f 4 "$out\base.apk" "$out\aligned.apk";Check-Result
$apk='build\apk\LANblik-0.1.7.apk'
apksigner.bat sign --ks "$env:USERPROFILE\.android\debug.keystore" --ks-key-alias androiddebugkey --ks-pass pass:android --key-pass pass:android --v4-signing-enabled false --out $apk "$out\aligned.apk";Check-Result
apksigner.bat verify --verbose $apk;Check-Result
aapt dump badging $apk | Select-Object -First 17
} finally {
$env:Path=$priorPath
Pop-Location
}
