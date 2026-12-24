$ErrorActionPreference = "Stop"

# Offline loopback integration harness: local HTTP bridge simulator <-> real BotConnector/BotStore.
# Exercises /ping, /bot/events, /bot/send, /bot/ask_reply, /bot/chats, cursor dedupe, outbox echo merge.

$root = $PSScriptRoot
$mod = Split-Path $root -Parent
$jdkBin = if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\javac.exe"))) { Join-Path $env:JAVA_HOME "bin" } else {
    $c = Get-Command javac -ErrorAction SilentlyContinue
    if ($c) { Split-Path $c.Source -Parent } else { (Get-ChildItem "C:\Program Files\Microsoft" -Directory -Filter "jdk-*" -ErrorAction SilentlyContinue | Sort-Object Name -Descending | Select-Object -First 1 | ForEach-Object { Join-Path $_.FullName "bin" }) }
}
$javac = Join-Path $jdkBin "javac.exe"
$java = Join-Path $jdkBin "java.exe"
foreach ($f in @($javac, $java)) { if (-not (Test-Path $f)) { Write-Output ("TOOL_MISSING " + $f); exit 2 } }

$work = Join-Path $env:TEMP ("amoo_bot_bridge_" + (Get-Date -Format "yyyyMMdd_HHmmss"))
New-Item -ItemType Directory -Path $work -Force | Out-Null
$srcDir = Join-Path $work "src"
Copy-Item -Path (Join-Path $root "src") -Destination $srcDir -Recurse -Force

$realFiles = @(
    "Store.java", "RouteThinkGate.java", "ModelApi.java", "KbStore.java",
    "SuExec.java", "FsTools.java", "AuditStore.java", "AiReviewer.java", "VisionEye.java", "PermissionGate.java",
    "RealScreenPolicy.java", "UserWaitGate.java", "AskUserGate.java", "ExploreTracker.java",
    "VsUi.java", "VsCmd.java", "NetCapture.java", "ShopSearch.java", "ShopCompare.java", "AbilityGate.java", "AbilityBusBridge.java", "OfficialAutoBridge.java", "ChatRelay.java", "BotStore.java", "BotConnector.java",
    "BotText.java", "BotSidebar.java", "BotDisplayGate.java", "BotInbound.java", "BotNativeModel.java",
    "BotLaunch.java", "BotLauncher.java"
)
foreach ($rf in $realFiles) {
    $srcPath = Join-Path $mod ("src\com\lead\amoo\" + $rf)
    if (-not (Test-Path $srcPath)) { Write-Output ("SOURCE_MISSING " + $srcPath); exit 2 }
    $dstPath = Join-Path $srcDir ("com\lead\amoo\" + $rf)
    [System.IO.File]::WriteAllText($dstPath, (Get-Content $srcPath -Encoding UTF8 -Raw), (New-Object System.Text.UTF8Encoding($false)))
}

$classes = Join-Path $work "classes"
New-Item -ItemType Directory -Path $classes -Force | Out-Null
$files = Get-ChildItem -Path $srcDir -Recurse -Filter *.java | ForEach-Object { $_.FullName }
$jlog = Join-Path $work "javac.log"
& $javac -nowarn -encoding UTF-8 --release 8 -d $classes $files *> $jlog
if ($LASTEXITCODE -ne 0) {
    Write-Output "COMPILE_FAIL"
    Get-Content $jlog -Encoding UTF8 | Select-Object -First 40
    exit 1
}

$rlog = Join-Path $work "run.log"
& $java -cp $classes com.lead.amoo.BotBridgeLoopHarness *> $rlog
$rc = $LASTEXITCODE
Get-Content $rlog -Encoding UTF8 | ForEach-Object { Write-Output $_ }
$out = Get-Content $rlog -Encoding UTF8 -Raw
$m = [regex]::Match([string]$out, "RESULT pass=(\d+) fail=(\d+)")
Remove-Item $work -Recurse -Force -ErrorAction SilentlyContinue
if ($rc -eq 0 -and $m.Success -and [int]$m.Groups[2].Value -eq 0) {
    Write-Output ("BOT_BRIDGE_LOOP = OK pass=" + $m.Groups[1].Value)
    exit 0
}
Write-Output ("BOT_BRIDGE_LOOP = FAIL rc=" + $rc)
exit 1
