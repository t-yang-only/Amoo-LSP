param(
    [string]$JdkBin = "",
    [string]$AndroidSdk = "",
    [string]$Keystore = ""
)

$ErrorActionPreference = "Stop"
$root = $PSScriptRoot

function Resolve-JdkBin([string]$explicit) {
    if ($explicit -and (Test-Path (Join-Path $explicit "javac.exe"))) { return $explicit }
    if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\javac.exe"))) { return (Join-Path $env:JAVA_HOME "bin") }
    $cmd = Get-Command javac -ErrorAction SilentlyContinue
    if ($cmd) { return (Split-Path $cmd.Source -Parent) }
    $msJdk = Get-ChildItem "C:\Program Files\Microsoft" -Directory -Filter "jdk-*" -ErrorAction SilentlyContinue |
        Sort-Object Name -Descending | Select-Object -First 1
    if ($msJdk -and (Test-Path (Join-Path $msJdk.FullName "bin\javac.exe"))) { return (Join-Path $msJdk.FullName "bin") }
    throw "JDK not found. Set JAVA_HOME or pass -JdkBin."
}

function Resolve-AndroidSdk([string]$explicit) {
    $candidates = @($explicit, $env:ANDROID_HOME, $env:ANDROID_SDK_ROOT, (Join-Path $env:LOCALAPPDATA "Android\Sdk"))
    foreach ($c in $candidates) {
        if ($c -and (Test-Path (Join-Path $c "build-tools")) -and (Test-Path (Join-Path $c "platforms"))) { return $c }
    }
    throw "Android SDK not found. Set ANDROID_HOME / ANDROID_SDK_ROOT or pass -AndroidSdk."
}

$jdk = Resolve-JdkBin $JdkBin
$sdk = Resolve-AndroidSdk $AndroidSdk

$btDir = Get-ChildItem (Join-Path $sdk "build-tools") -Directory | Sort-Object Name -Descending | Select-Object -First 1
if (-not $btDir) { throw "No Android build-tools found under $sdk\build-tools" }
$bt = $btDir.FullName

$aj = Join-Path $sdk "platforms\android-36\android.jar"
if (-not (Test-Path $aj)) {
    $plat = Get-ChildItem (Join-Path $sdk "platforms") -Directory -Filter "android-*" |
        Sort-Object { [int]($_.Name -replace '[^0-9]', '') } -Descending | Select-Object -First 1
    if (-not $plat) { throw "No Android platform jar found under $sdk\platforms" }
    $aj = Join-Path $plat.FullName "android.jar"
}

$b = Join-Path $root "build"
if (Test-Path $b) { Remove-Item $b -Recurse -Force }
New-Item -ItemType Directory -Path $b | Out-Null
New-Item -ItemType Directory -Path (Join-Path $b "classes") | Out-Null

Write-Output "=== javac ==="
$srcs = Get-ChildItem (Join-Path $root "src") -Recurse -Filter *.java | ForEach-Object { $_.FullName }
& (Join-Path $jdk "javac.exe") -nowarn -encoding UTF-8 --release 8 -cp $aj -d (Join-Path $b "classes") $srcs
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

Write-Output "=== jar (module classes only) ==="
Push-Location (Join-Path $b "classes")
& (Join-Path $jdk "jar.exe") --create --file (Join-Path $b "module.jar") -C . "com"
Pop-Location
if ($LASTEXITCODE -ne 0) { throw "jar failed" }

Write-Output "=== d8 ==="
New-Item -ItemType Directory -Path (Join-Path $b "dex") -Force | Out-Null
$ErrorActionPreference = "Continue"
& (Join-Path $bt "d8.bat") --release --min-api 30 --lib $aj --output (Join-Path $b "dex") (Join-Path $b "module.jar") 2>&1 | Out-String | Write-Output
if (-not (Test-Path (Join-Path $b "dex\classes.dex"))) { throw "d8 produced no classes.dex" }

Write-Output "=== aapt2 compile ==="
$resDir = Join-Path $root "res"
$resZip = Join-Path $b "res.zip"
if (Test-Path $resDir) {
    & (Join-Path $bt "aapt2.exe") compile --dir $resDir -o $resZip 2>&1 | Out-String | Write-Output
    if (-not (Test-Path $resZip)) { throw "aapt2 compile failed" }
}

Write-Output "=== aapt2 link ==="
$linkArgs = @("link", "-o", (Join-Path $b "base.apk"), "--manifest", (Join-Path $root "AndroidManifest.xml"), "-I", $aj, "-A", (Join-Path $root "assets"), "--min-sdk-version", "30", "--target-sdk-version", "36")
if (Test-Path $resZip) { $linkArgs += $resZip }
& (Join-Path $bt "aapt2.exe") @linkArgs 2>&1 | Out-String | Write-Output
if (-not (Test-Path (Join-Path $b "base.apk"))) { throw "aapt2 link failed" }

Write-Output "=== add classes.dex ==="
Add-Type -AssemblyName System.IO.Compression.FileSystem
Add-Type -AssemblyName System.IO.Compression
$zipPath = Join-Path $b "base.apk"
$zip = [System.IO.Compression.ZipFile]::Open($zipPath, 'Update')
[System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, (Join-Path $b "dex\classes.dex"), "classes.dex", [System.IO.Compression.CompressionLevel]::Optimal) | Out-Null
$zip.Dispose()

Write-Output "=== zipalign ==="
& (Join-Path $bt "zipalign.exe") -f 4 $zipPath (Join-Path $b "aligned.apk")
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

$ks = if ($Keystore) { $Keystore } elseif ($env:AMOO_KEYSTORE) { $env:AMOO_KEYSTORE } else { Join-Path $root "debug.keystore" }
$ksPass = if ($env:AMOO_KS_PASS) { $env:AMOO_KS_PASS } else { "android" }
$keyPass = if ($env:AMOO_KEY_PASS) { $env:AMOO_KEY_PASS } else { "android" }
if (-not (Test-Path $ks)) {
    Write-Output "=== generating local debug.keystore ==="
    & (Join-Path $jdk "keytool.exe") -genkeypair -v -keystore $ks -storepass $ksPass -alias androiddebugkey -keypass $keyPass -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=lead,O=amoo-lsp,C=US" 2>&1 | Out-String | Write-Output
    if (-not (Test-Path $ks)) { throw "failed to generate debug.keystore" }
}

Write-Output "=== apksigner sign ==="
& (Join-Path $bt "apksigner.bat") sign --ks $ks --ks-pass ("pass:" + $ksPass) --key-pass ("pass:" + $keyPass) --min-sdk-version 30 --out (Join-Path $b "AmooLsp.apk") (Join-Path $b "aligned.apk") 2>&1 | Out-String | Write-Output
if (-not (Test-Path (Join-Path $b "AmooLsp.apk"))) { throw "sign failed" }

Write-Output "=== verify ==="
& (Join-Path $bt "apksigner.bat") verify --verbose (Join-Path $b "AmooLsp.apk") 2>&1 | Out-String | Write-Output
$f = Get-Item (Join-Path $b "AmooLsp.apk")
$sha = [System.BitConverter]::ToString([System.Security.Cryptography.SHA256]::Create().ComputeHash([System.IO.File]::ReadAllBytes($f.FullName))).Replace("-", "")
Write-Output ("APK = {0} bytes" -f $f.Length)
Write-Output ("SHA256 = " + $sha)
