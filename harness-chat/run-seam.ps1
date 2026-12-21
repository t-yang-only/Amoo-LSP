param(
    [int]$Port = 18082
)

# 接缝测试：真实 ChatGate 算出的 Coze base + 本地 shim 真实应答。
# 编译 harness-chat 的替身与 SeamProbe（真实 ChatGate 源码），起 shim，跑探针，收尾杀进程。

$ErrorActionPreference = "Stop"
$root = $PSScriptRoot
$mod = Split-Path $root -Parent
$jdkBin = if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\javac.exe"))) { Join-Path $env:JAVA_HOME "bin" } else {
    $c = Get-Command javac -ErrorAction SilentlyContinue
    if ($c) { Split-Path $c.Source -Parent } else { (Get-ChildItem "C:\Program Files\Microsoft" -Directory -Filter "jdk-*" -ErrorAction SilentlyContinue | Sort-Object Name -Descending | Select-Object -First 1 | ForEach-Object { Join-Path $_.FullName "bin" }) }
}
$javac = Join-Path $jdkBin "javac.exe"
$java = Join-Path $jdkBin "java.exe"
$py = ""
try {
    $resolved = (& python -c "import sys; print(sys.executable)" 2>$null | Select-Object -First 1)
    if ($resolved -and (Test-Path $resolved.Trim())) { $py = $resolved.Trim() }
} catch { }
if (-not $py) {
    $pyCmd = Get-Command python -ErrorAction SilentlyContinue
    if ($pyCmd) { $py = $pyCmd.Source }
}

foreach ($f in @($javac, $java, $py)) {
    if (-not (Test-Path $f)) { Write-Output ("TOOL_MISSING " + $f); exit 2 }
}
$shim = Join-Path $mod "tools\coze-shim.py"
$gate = Join-Path $mod "src\com\lead\amoo\ChatGate.java"
foreach ($f in @($shim, $gate)) {
    if (-not (Test-Path $f)) { Write-Output ("SOURCE_MISSING " + $f); exit 2 }
}

$work = Join-Path $env:TEMP ("amoo_seam_" + $Port)
if (Test-Path $work) { Remove-Item $work -Recurse -Force }
New-Item -ItemType Directory -Path $work -Force | Out-Null
Copy-Item -Path (Join-Path $root "src\*") -Destination $work -Recurse -Force
    # 本装置不测 MCP：把 McpHarness 从工作树移除，避免它牵连 McpClient
    Remove-Item (Join-Path ($work) "com\lead\amoo\McpHarness.java") -Force -ErrorAction SilentlyContinue
    Remove-Item (Join-Path ($work) "com\lead\amoo\McpAbilityHarness.java") -Force -ErrorAction SilentlyContinue
    Remove-Item (Join-Path ($work) "com\lead\amoo\McpDemoHarness.java") -Force -ErrorAction SilentlyContinue
$gateDst = Join-Path $work "com\lead\amoo\ChatGate.java"
[System.IO.File]::WriteAllText($gateDst, (Get-Content $gate -Encoding UTF8 -Raw), (New-Object System.Text.UTF8Encoding($false)))

$classes = Join-Path $work "classes"
New-Item -ItemType Directory -Path $classes -Force | Out-Null
$files = Get-ChildItem -Path $work -Recurse -Filter *.java | ForEach-Object { $_.FullName }
$jlog = Join-Path $work "javac.log"
& $javac -nowarn -encoding UTF-8 --release 8 -d $classes $files *> $jlog
if ($LASTEXITCODE -ne 0) {
    Write-Output "COMPILE_FAIL"
    Get-Content $jlog -Encoding UTF8 | Select-Object -First 20
    exit 1
}

$shimLog = Join-Path $work "shim.log"
$shimOut = Join-Path $work "shim.out"
$proc = Start-Process -FilePath $py -ArgumentList @($shim, [string]$Port) -PassThru -NoNewWindow `
    -RedirectStandardError $shimLog -RedirectStandardOutput $shimOut

$ready = $false
for ($i = 0; $i -lt 40; $i++) {
    Start-Sleep -Milliseconds 250
    try {
        $h = Invoke-WebRequest -Uri ("http://127.0.0.1:" + $Port + "/health") -TimeoutSec 2 -UseBasicParsing
        if ($h.StatusCode -eq 200) { $ready = $true; break }
    } catch { }
}

$rc = 3
try {
    if (-not $ready) {
        Write-Output "SHIM_NOT_READY"
        Get-Content $shimLog -Encoding UTF8 -ErrorAction SilentlyContinue | Select-Object -First 10
        exit 3
    }
    $base = "http://127.0.0.1:" + $Port + "/"
    $rlog = Join-Path $work "seam.log"
    & $java -cp $classes com.lead.amoo.SeamProbe $base *> $rlog
    $rc = $LASTEXITCODE
    Get-Content $rlog -Encoding UTF8 | ForEach-Object { Write-Output $_ }
} finally {
    if ($proc -and -not $proc.HasExited) { Stop-Process -Id $proc.Id -Force -ErrorAction SilentlyContinue }
}

$out = Get-Content $rlog -Encoding UTF8 -Raw -ErrorAction SilentlyContinue
$m = [regex]::Match([string]$out, "RESULT pass=(\d+) fail=(\d+)")
if ($rc -eq 0 -and $m.Success -and [int]$m.Groups[2].Value -eq 0) {
    Write-Output ("SEAM = OK pass=" + $m.Groups[1].Value)
    exit 0
}
Write-Output ("SEAM = FAIL rc=" + $rc)
exit 1
