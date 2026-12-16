param(
    [string[]]$Abi = @('arm64-v8a', 'x86_64'),
    [string]$NdkVersion = '28.2.13676358',
    [switch]$Clean
)

# Builds libtranslate_jni.so for each Android ABI from the vendored llama.cpp
# and copies it into app/src/main/jniLibs. build.ps1 calls this automatically
# when the .so files are missing or older than the native sources.

$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
Set-Location $root

function Fail($msg) { Write-Host "build-native: $msg" -ForegroundColor Red; exit 1 }

$sdk = $env:ANDROID_HOME
if (-not $sdk) { $sdk = $env:ANDROID_SDK_ROOT }
if (-not $sdk) { $sdk = Join-Path $env:LOCALAPPDATA 'Android\Sdk' }
if (-not (Test-Path $sdk)) { Fail "Android SDK not found at '$sdk'. Set ANDROID_HOME." }

$ndk = Join-Path $sdk "ndk\$NdkVersion"
if (-not (Test-Path $ndk)) {
    $found = Get-ChildItem (Join-Path $sdk 'ndk') -Directory -ErrorAction SilentlyContinue |
        Sort-Object Name -Descending | Select-Object -First 1
    if (-not $found) {
        Fail "Android NDK not installed. Run: sdkmanager `"ndk;$NdkVersion`""
    }
    $ndk = $found.FullName
    Write-Host "build-native: NDK $NdkVersion not found, using $(Split-Path $ndk -Leaf)"
}

$cmake = (Get-Command cmake -ErrorAction SilentlyContinue).Source
if (-not $cmake) { Fail "cmake is not on PATH. Install CMake 3.22 or newer." }
$ninja = (Get-Command ninja -ErrorAction SilentlyContinue).Source
if (-not $ninja) { Fail "ninja is not on PATH. Install Ninja." }

$source = Join-Path $root 'app\src\main\cpp'
$vendor = Join-Path $root 'third_party\llama.cpp\CMakeLists.txt'
if (-not (Test-Path $vendor)) { Fail "third_party/llama.cpp is missing from this checkout." }

$jobs = if ($env:NUMBER_OF_PROCESSORS) { [int]$env:NUMBER_OF_PROCESSORS } else { 4 }

foreach ($arch in $Abi) {
    $build = Join-Path $root "build\native\$arch"
    $out = Join-Path $root "app\src\main\jniLibs\$arch\libtranslate_jni.so"

    if ($Clean -and (Test-Path $build)) {
        Add-Type -AssemblyName Microsoft.VisualBasic
        [Microsoft.VisualBasic.FileIO.FileSystem]::DeleteDirectory($build, 'OnlyErrorDialogs', 'SendToRecycleBin')
    }

    $configure = @(
        '-S', $source, '-B', $build, '-G', 'Ninja',
        "-DCMAKE_TOOLCHAIN_FILE=$ndk\build\cmake\android.toolchain.cmake",
        "-DANDROID_ABI=$arch",
        '-DANDROID_PLATFORM=android-26',
        '-DCMAKE_BUILD_TYPE=Release',
        "-DCMAKE_MAKE_PROGRAM=$ninja"
    )
    if ($arch -eq 'arm64-v8a') {
        # Every arm64 phone this app runs on has ARMv8.2 dot-product (Cortex-A55
        # / A76 and newer). Without this the baseline armv8-a build has no
        # dot-product instructions, so llama.cpp's Q4_K repack and int8 GEMM
        # kernels are disabled and prompt prefill runs several times slower.
        $configure += '-DGGML_CPU_ARM_ARCH=armv8.2-a+dotprod+fp16'
    }
    Write-Host "build-native: configuring $arch"
    & $cmake @configure
    if ($LASTEXITCODE -ne 0) { Fail "cmake configure failed for $arch" }

    Write-Host "build-native: compiling $arch"
    & $cmake --build $build --target translate_jni -j $jobs
    if ($LASTEXITCODE -ne 0) { Fail "native build failed for $arch" }

    $built = Join-Path $build 'libtranslate_jni.so'
    if (-not (Test-Path $built)) { Fail "the build finished but $built was not produced" }
    New-Item -ItemType Directory -Force -Path (Split-Path $out -Parent) | Out-Null
    Copy-Item $built $out -Force

    # The unstripped library is about 60 MB per ABI; debug symbols are of no
    # use in an APK and stripping brings it down to single-digit megabytes.
    $strip = Join-Path $ndk 'toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-strip.exe'
    if (Test-Path $strip) {
        & $strip --strip-unneeded $out
        if ($LASTEXITCODE -ne 0) { Fail "could not strip $out" }
    }
    $mb = [math]::Round((Get-Item $out).Length / 1MB, 1)
    Write-Host "build-native: $out ($mb MB)" -ForegroundColor Green
}
