#requires -version 5.1
<#
    Build BydEvPlayer.apk (车外播放器) without Gradle, using only the Android SDK command line tools.

    aapt2 compile/link -> javac -> d8 -> add classes.dex + assets -> zipalign -> apksigner

    Usage:  .\build.ps1            (build + self-signed APK)
            .\build.ps1 -Clean     (wipe build\ first)

    Output: BydEvPlayer.apk next to this script, and the same file in dist\.
#>
param(
    [switch]$Clean
)

# Kept at "Continue" on purpose: Windows PowerShell promotes native stderr (javac notes) to
# ErrorRecords, which under "Stop" aborts the build even when the tool succeeded. Every native
# call below is followed by an explicit $LASTEXITCODE check instead.
$ErrorActionPreference = "Continue"
$ProgressPreference = "SilentlyContinue"

$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$app  = Join-Path $root "app"

# ---------------------------------------------------------------- toolchain
$sdk = $env:ANDROID_HOME
if (-not $sdk) { $sdk = "$env:LOCALAPPDATA\Android\Sdk" }
if (-not (Test-Path $sdk)) { $sdk = "C:\Users\$env:USERNAME\AppData\Local\Android\Sdk" }
if (-not (Test-Path $sdk)) { throw "Android SDK not found (set ANDROID_HOME)" }

# JDK: prefer what is on PATH, fall back to the known JDK 21 install.
$jdk = $null
$javacOnPath = Get-Command javac -ErrorAction SilentlyContinue
if ($javacOnPath) {
    $jdk = Split-Path -Parent $javacOnPath.Source
} else {
    foreach ($cand in @("C:\Program Files\Microsoft\jdk-21.0.9.10-hotspot\bin", "$env:JAVA_HOME\bin")) {
        if ($cand -and (Test-Path (Join-Path $cand "javac.exe"))) { $jdk = $cand; break }
    }
}
if (-not $jdk) { throw "JDK not found: put javac on PATH or set JAVA_HOME" }
$javac   = Join-Path $jdk "javac.exe"
$jar     = Join-Path $jdk "jar.exe"
$keytool = Join-Path $jdk "keytool.exe"
foreach ($t in @($javac, $jar, $keytool)) { if (-not (Test-Path $t)) { throw "missing JDK tool: $t" } }

# Platform jar: pin android-36.1 when present. Sorting by name would pick "android-37.0",
# which is a preview jar; a stable one is the safer compile target.
$platformJar = $null
foreach ($name in @("android-36.1", "android-35", "android-34")) {
    $cand = Join-Path $sdk "platforms\$name\android.jar"
    if (Test-Path $cand) { $platformJar = $cand; break }
}
if (-not $platformJar) {
    $platformJar = Get-ChildItem "$sdk\platforms" -Directory |
        ForEach-Object { Join-Path $_.FullName "android.jar" } |
        Where-Object { Test-Path $_ } | Select-Object -First 1
}
if (-not $platformJar) { throw "android.jar not found under $sdk\platforms" }

$bt = Get-ChildItem "$sdk\build-tools" -Directory | Sort-Object Name -Descending | Select-Object -First 1
if (-not $bt) { throw "build-tools not found under $sdk\build-tools" }
$btDir     = $bt.FullName
$aapt2     = Join-Path $btDir "aapt2.exe"
$zipalign  = Join-Path $btDir "zipalign.exe"
$apksigner = Join-Path $btDir "apksigner.bat"
$d8        = Join-Path $btDir "d8.bat"
foreach ($t in @($aapt2, $zipalign, $apksigner, $d8)) { if (-not (Test-Path $t)) { throw "missing tool: $t" } }

# ---------------------------------------------------------------- project layout
$manifest = Join-Path $app  "AndroidManifest.xml"
$res      = Join-Path $app  "res"
$assets   = Join-Path $app  "assets"
$javaSrc  = Join-Path $app  "java"
$build    = Join-Path $root "build"
$dist     = Join-Path $root "dist"
foreach ($p in @($manifest, $res, $javaSrc)) { if (-not (Test-Path $p)) { throw "missing project path: $p" } }

$appName    = "BydEvPlayer"
$minSdk     = 28
# targetSdk must stay 30: same configuration that was verified on the car
# (addTag is a maxTargetSdk=R hidden API; READ_EXTERNAL_STORAGE is useless at target 33+).
$targetSdk  = 30
$versionCode = 1
$versionName = "1.0"

$ks      = Join-Path $root "evplayer.jks"
$ksPass  = "evplayer123"
$ksAlias = "evplayer"

Write-Host "SDK        : $sdk"
Write-Host "JDK        : $jdk"
Write-Host "android.jar: $platformJar"
Write-Host "build-tools: $btDir"
Write-Host ""

if ($Clean -and (Test-Path $build)) { Remove-Item -Recurse -Force $build }
foreach ($d in @("gen", "classes", "dex")) {
    $p = Join-Path $build $d
    if (-not (Test-Path $p)) { New-Item -ItemType Directory -Path $p -Force | Out-Null }
}
if (-not (Test-Path $dist)) { New-Item -ItemType Directory -Path $dist -Force | Out-Null }

# ---------------------------------------------------------------- 1. resources
Write-Host "[1/7] aapt2 compile"
$resZip = Join-Path $build "res.zip"
if (Test-Path $resZip) { Remove-Item -Force $resZip }
& $aapt2 compile --dir $res -o $resZip
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed" }

Write-Host "[2/7] aapt2 link"
$baseApk = Join-Path $build "base.apk"
if (Test-Path $baseApk) { Remove-Item -Force $baseApk }
$genDir = Join-Path $build "gen"
$linkArgs = @(
    "link",
    "-o", $baseApk,
    "-I", $platformJar,
    "--manifest", $manifest,
    "--java", $genDir,
    "--min-sdk-version", "$minSdk",
    "--target-sdk-version", "$targetSdk",
    "--no-version-vectors",
    $resZip
)
& $aapt2 @linkArgs
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

# ---------------------------------------------------------------- 2. javac
Write-Host "[3/7] javac"
$classes = Join-Path $build "classes"
Get-ChildItem $classes -Recurse -File -ErrorAction SilentlyContinue | Remove-Item -Force
$srcs = @()
$srcs += Get-ChildItem $javaSrc -Recurse -Filter *.java | ForEach-Object { $_.FullName }
$srcs += Get-ChildItem $genDir  -Recurse -Filter *.java | ForEach-Object { $_.FullName }
Write-Host ("      {0} source files" -f $srcs.Count)
$listFile = Join-Path $build "sources.txt"
$utf8 = New-Object System.Text.UTF8Encoding($false)
[System.IO.File]::WriteAllLines($listFile, $srcs, $utf8)

# Arguments go through an array so tokens like -Xlint:-options reach javac verbatim.
$javacArgs = @(
    "-source", "11", "-target", "11",
    "-encoding", "UTF-8",
    "-nowarn", "-Xlint:-options",
    "-cp", $platformJar,
    "-d", $classes,
    "@$listFile"
)
# javac diagnostics go to stderr; echo them so a failed build shows why instead of just "failed".
& $javac @javacArgs 2>&1 | ForEach-Object { Write-Host "      $_" }
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

# ---------------------------------------------------------------- 3. d8
Write-Host "[4/7] d8"
$jarFile = Join-Path $build "classes.jar"
if (Test-Path $jarFile) { Remove-Item -Force $jarFile }
& $jar cf $jarFile -C $classes .
if ($LASTEXITCODE -ne 0) { throw "jar failed" }

$dexDir = Join-Path $build "dex"
Get-ChildItem $dexDir -File -ErrorAction SilentlyContinue | Remove-Item -Force
$d8Args = @("--lib", $platformJar, "--min-api", "$minSdk", "--output", $dexDir, $jarFile)
& $d8 @d8Args
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }
$dex = Join-Path $dexDir "classes.dex"
if (-not (Test-Path $dex)) { throw "classes.dex not produced" }
Write-Host ("      classes.dex {0:N0} bytes" -f (Get-Item $dex).Length)

# ---------------------------------------------------------------- 4. package
Write-Host "[5/7] package"
$unaligned = Join-Path $build "unaligned.apk"
Copy-Item -Force $baseApk $unaligned
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open($unaligned, [System.IO.Compression.ZipArchiveMode]::Update)
try {
    $existing = $zip.GetEntry("classes.dex")
    if ($existing) { $existing.Delete() }
    $entry = $zip.CreateEntry("classes.dex", [System.IO.Compression.CompressionLevel]::NoCompression)
    $es = $entry.Open()
    try {
        $fs = [System.IO.File]::OpenRead($dex)
        try { $fs.CopyTo($es) } finally { $fs.Dispose() }
    } finally { $es.Dispose() }

    # Assets go in by hand: entry names must use forward slashes, and a WAV should be stored
    # uncompressed (MediaPlayer reads it through AssetFileDescriptor, which needs it STORED
    # so the offset/length describe raw bytes).
    if (Test-Path $assets) {
        $assetsRoot = (Resolve-Path $assets).Path
        $assetFiles = Get-ChildItem $assetsRoot -Recurse -File
        foreach ($af in $assetFiles) {
            $rel = $af.FullName.Substring($assetsRoot.Length).TrimStart('\', '/') -replace '\\', '/'
            $name = "assets/$rel"
            $old = $zip.GetEntry($name)
            if ($old) { $old.Delete() }
            $lvl = if ($rel -match '\.(wav|ogg|mp3|flac|m4a|aac)$') {
                [System.IO.Compression.CompressionLevel]::NoCompression
            } else {
                [System.IO.Compression.CompressionLevel]::Optimal
            }
            $e = $zip.CreateEntry($name, $lvl)
            $os = $e.Open()
            try {
                $ins = [System.IO.File]::OpenRead($af.FullName)
                try { $ins.CopyTo($os) } finally { $ins.Dispose() }
            } finally { $os.Dispose() }
        }
        Write-Host ("      + classes.dex and {0} asset file(s)" -f $assetFiles.Count)
    }
} finally { $zip.Dispose() }

$aligned = Join-Path $build "aligned.apk"
if (Test-Path $aligned) { Remove-Item -Force $aligned }
& $zipalign -f -p 4 $unaligned $aligned
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

# ---------------------------------------------------------------- 5. sign
Write-Host "[6/7] keystore"
if (-not (Test-Path $ks)) {
    $ktArgs = @(
        "-genkeypair", "-keystore", $ks, "-storepass", $ksPass, "-keypass", $ksPass,
        "-alias", $ksAlias, "-dname", "CN=Byd EvPlayer,O=evb-player,C=CN",
        "-keyalg", "RSA", "-keysize", "2048", "-validity", "10000"
    )
    & $keytool @ktArgs
    if ($LASTEXITCODE -ne 0) { throw "keytool failed" }
}

Write-Host "[7/7] apksigner"
$final = Join-Path $dist "$appName.apk"
if (Test-Path $final) { Remove-Item -Force $final }
$signArgs = @(
    "sign",
    "--ks", $ks, "--ks-pass", "pass:$ksPass", "--key-pass", "pass:$ksPass",
    "--v1-signing-enabled", "true", "--v2-signing-enabled", "true", "--v3-signing-enabled", "true",
    "--out", $final, $aligned
)
& $apksigner @signArgs
if ($LASTEXITCODE -ne 0) { throw "apksigner failed" }

# Keep the APK next to the sources as well, so the deliverable is easy to find.
$mirror = Join-Path $root "$appName.apk"
Copy-Item -Force $final $mirror

Write-Host ""
& $apksigner verify --verbose --print-certs $final
if ($LASTEXITCODE -ne 0) { throw "apksigner verify failed" }
Write-Host ""
# capture first, then trim: truncating the pipe early makes aapt2 exit with an error code
(& $aapt2 dump badging $final) | Select-Object -First 8
Write-Host ""
Write-Host "APK    : $mirror"
Write-Host ("size   : {0:N0} bytes" -f (Get-Item $final).Length)
