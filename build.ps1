param(
    [switch]$KeepVersion,
    [string]$Version,
    [switch]$RebuildNative,
    [switch]$NativeOnly
)

# Builds TranslateServer in one command, from a clean clone, ending with the
# APK path.
#
#   build.ps1                  bump the version, run tests, build the APK
#   build.ps1 -KeepVersion     build the version already in version.txt
#   build.ps1 -Version 1.0     build as 1.0 and remember that
#   build.ps1 -RebuildNative   force a rebuild of libtranslate_jni.so
#
# The native library is compiled from third_party/llama.cpp with the Android
# NDK when it is missing or older than the native sources. With
# keystore.properties this builds the release APK; without it, a debug-signed
# test APK named TranslateServer_v<version>-debug.apk.

$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
Set-Location $root

function Fail($msg) { Write-Host "build: $msg" -ForegroundColor Red; exit 1 }

# --- prerequisites ----------------------------------------------------------

if (-not $env:JAVA_HOME) {
    $candidate = Join-Path $env:LOCALAPPDATA 'Programs\jdk21'
    if (Test-Path (Join-Path $candidate 'bin\java.exe')) { $env:JAVA_HOME = $candidate }
}
if (-not $env:JAVA_HOME -or -not (Test-Path (Join-Path $env:JAVA_HOME 'bin\java.exe'))) {
    Fail "JDK 21 not found. Install it and set JAVA_HOME."
}
$env:PATH = (Join-Path $env:JAVA_HOME 'bin') + ';' + $env:PATH

if (-not $env:ANDROID_HOME) {
    $candidate = Join-Path $env:LOCALAPPDATA 'Android\Sdk'
    if (Test-Path $candidate) { $env:ANDROID_HOME = $candidate }
}
if (-not $env:ANDROID_HOME -or -not (Test-Path (Join-Path $env:ANDROID_HOME 'platform-tools\adb.exe'))) {
    Fail "Android SDK not found. Set ANDROID_HOME (or ANDROID_SDK_ROOT)."
}
$env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
if (-not (Test-Path 'local.properties')) {
    $sdkForProps = $env:ANDROID_HOME -replace '\\', '/'
    Set-Content -Path 'local.properties' -Value "sdk.dir=$sdkForProps" -NoNewline
}

# --- version ----------------------------------------------------------------

function Bump([string]$v) {
    $p = $v.Split('.')
    if ($p.Count -ge 3) { return "$($p[0]).$($p[1]).$([int]$p[2] + 1)" }
    if ($p.Count -eq 2) { return "$($p[0]).$([int]$p[1] + 1)" }
    return "1.0"
}

$vfile = Join-Path $root 'version.txt'
$oldVersion = if (Test-Path $vfile) { (Get-Content $vfile -Raw).Trim() } else { $null }
if ($Version) {
    $appVersion = $Version.Trim()
} elseif ($null -ne $oldVersion) {
    $appVersion = if ($KeepVersion) { $oldVersion } else { Bump $oldVersion }
} else {
    $appVersion = '1.0'
}
Set-Content -Path $vfile -Value $appVersion -NoNewline

Write-Host "TranslateServer v$appVersion"

# --- native library ---------------------------------------------------------

function Native-Stale {
    $jni = 'app\src\main\cpp\llama_jni.cpp'
    $sources = @($jni, 'app\src\main\cpp\CMakeLists.txt', 'tools\build-native.ps1')
    foreach ($abi in 'arm64-v8a', 'x86_64') {
        $so = "app\src\main\jniLibs\$abi\libtranslate_jni.so"
        if (-not (Test-Path $so)) { return $true }
        $built = (Get-Item $so).LastWriteTimeUtc
        foreach ($src in $sources) {
            if ((Get-Item $src).LastWriteTimeUtc -gt $built) { return $true }
        }
    }
    return $false
}

if ($RebuildNative -or (Native-Stale)) {
    & (Join-Path $root 'tools\build-native.ps1')
    if ($LASTEXITCODE -ne 0) { Fail 'native build failed' }
}
if ($NativeOnly) {
    Write-Host "native libraries are up to date." -ForegroundColor Green
    exit 0
}

# --- Android build ----------------------------------------------------------

$release = $false
if (Test-Path 'keystore.properties') {
    $props = Get-Content 'keystore.properties' -Raw
    if ($props -match 'storeFile\s*=' -and $props -match 'keyAlias\s*=' -and $props -match 'storePassword\s*=' -and $props -match 'keyPassword\s*=') {
        $release = $true
    }
}

if (-not $release) {
    Write-Host "build: keystore.properties is missing; building a DEBUG-signed test APK." -ForegroundColor Yellow
    & .\gradlew.bat --no-daemon :app:testDebugUnitTest :app:assembleDebug
    $apk = 'app\build\outputs\apk\debug\app-debug.apk'
    $name = "TranslateServer_v$appVersion-debug.apk"
} else {
    & .\gradlew.bat --no-daemon :app:testDebugUnitTest :app:assembleRelease
    $apk = 'app\build\outputs\apk\release\app-release.apk'
    $name = "TranslateServer_v$appVersion.apk"
}

if ($LASTEXITCODE -ne 0) {
    # Put the previous number back so a failed build does not consume a version.
    if ($null -ne $oldVersion) {
        Set-Content -Path $vfile -Value $oldVersion -NoNewline
        Fail "Gradle build failed; version.txt is back at $oldVersion."
    } else {
        if (Test-Path $vfile) { Remove-Item $vfile -Force }
        Fail 'Gradle build failed; version.txt was removed (there was none before).'
    }
}

if (-not (Test-Path $apk)) { Fail "the build finished but $apk was not produced" }
if (-not (Test-Path 'build')) { New-Item -ItemType Directory -Path 'build' | Out-Null }
$out = Join-Path $root "build\$name"
Copy-Item $apk $out -Force
$size = [math]::Round((Get-Item $out).Length / 1MB, 1)
Write-Host ""
Write-Host "built: $out ($size MB)" -ForegroundColor Green
Write-Host $out
