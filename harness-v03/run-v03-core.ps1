$ErrorActionPreference = "Stop"

# v0.3 Core offline JVM unit harness: compiles REAL Store / RouteThinkGate / ModelApi / KbStore / ChatRelay
# against lightweight pure-Java stubs and executes all assertions without device or network.

$root = $PSScriptRoot
$mod = Split-Path $root -Parent
$jdkBin = if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\javac.exe"))) { Join-Path $env:JAVA_HOME "bin" } else {
    $c = Get-Command javac -ErrorAction SilentlyContinue
    if ($c) { Split-Path $c.Source -Parent } else { (Get-ChildItem "C:\Program Files\Microsoft" -Directory -Filter "jdk-*" -ErrorAction SilentlyContinue | Sort-Object Name -Descending | Select-Object -First 1 | ForEach-Object { Join-Path $_.FullName "bin" }) }
}
$javac = Join-Path $jdkBin "javac.exe"
$java = Join-Path $jdkBin "java.exe"
foreach ($f in @($javac, $java)) { if (-not (Test-Path $f)) { Write-Output ("TOOL_MISSING " + $f); exit 2 } }

$work = Join-Path $env:TEMP ("amoo_v03_core_" + (Get-Date -Format "yyyyMMdd_HHmmss"))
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

# ---- Static boundary guard: Bot integration is ONLY a remote message connection ----
# Forbids local command/tool/agent/model symbols in the Bot code path (comments are skipped).
$botFiles = @("BotConnector.java", "BotStore.java", "BotText.java", "BotInbound.java", "BotNativeModel.java", "BotNativeSession.java", "BotSidebar.java", "BotNotifier.java", "BotChatActivity.java", "BotLaunch.java", "BotLauncher.java")
$forbidden = @(
    'CfgClient\.set',
    'Store\.K_MODEL', 'Store\.K_CHAT_ROUTE', 'Store\.K_AGENT_TYPE', 'Store\.K_COZE_BASE',
    'VsCmd\b', 'VsScreen\b', 'ChatRelay\b', 'McpClient\b', 'AbilityLab\b', 'AbilityGate\b', 'AbilityBusBridge\b',
    'PermissionGate\b', 'SuExec\b', 'FsTools\b', 'TaskPushEngine\b', 'OfficialAutoBridge\b', 'AgentDispatcher\b',
    'RouteThinkGate\b', 'ChatGate\b', 'Runtime\.getRuntime', 'ProcessBuilder'
)
$boundaryHits = New-Object System.Collections.ArrayList
foreach ($bf in $botFiles) {
    $bp = Join-Path $mod ("src\com\lead\amoo\" + $bf)
    if (-not (Test-Path $bp)) { [void]$boundaryHits.Add($bf + ":MISSING"); continue }
    $ln = 0
    foreach ($line in (Get-Content -LiteralPath $bp -Encoding UTF8)) {
        $ln++
        $t = $line.Trim()
        if ($t.StartsWith('*') -or $t.StartsWith('/*') -or $t.StartsWith('//')) { continue }
        foreach ($pat in $forbidden) {
            if ($line -match $pat) { [void]$boundaryHits.Add($bf + ":" + $ln + ":" + $pat) }
        }
    }
}
function Get-CodeText([string]$name) {
    $p = Join-Path $mod ("src\com\lead\amoo\" + $name)
    if (-not (Test-Path $p)) { return "" }
    return (((Get-Content -LiteralPath $p -Encoding UTF8) | Where-Object { $t = $_.Trim(); -not ($t.StartsWith('*') -or $t.StartsWith('/*') -or $t.StartsWith('//')) }) -join "`n")
}
$sbCode = Get-CodeText "BotSidebar.java"
if ($sbCode -match 'startActivity\s*\(') { [void]$boundaryHits.Add("BotSidebar:startActivity") }
if ($sbCode -notmatch 'BotNativeSession\.open\s*\(') { [void]$boundaryHits.Add("BotSidebar:missing-native-open") }

# ---- Main-path guard: notification tap / Settings button open the native session, not BotChatActivity ----
$mainPath = @("BotNotifier.java", "SettingsActivity.java", "BotSidebar.java", "InputUi.java", "BotNativeSession.java", "BotLauncher.java", "BotLaunch.java", "BotConnector.java")
foreach ($mf in $mainPath) {
    $mc = Get-CodeText $mf
    if ($mc -match 'BotChatActivity') { [void]$boundaryHits.Add($mf + ":references-BotChatActivity") }
}
$notifierCode = Get-CodeText "BotNotifier.java"
if ($notifierCode -notmatch 'BotLauncher\.intentWithTokenInStore\s*\(') { [void]$boundaryHits.Add("BotNotifier:missing-trampoline-intent") }
if ($notifierCode -notmatch 'BotLauncher\.issuePersistedIntent\s*\(') { [void]$boundaryHits.Add("BotNotifier:missing-test-intent") }
$settingsCode = Get-CodeText "SettingsActivity.java"
if ($settingsCode -notmatch 'BotLauncher\.openNative\s*\(') { [void]$boundaryHits.Add("SettingsActivity:missing-native-open") }
$nativeCode = Get-CodeText "BotNativeSession.java"
if ($nativeCode -notmatch 'TestSpaceDeepLinkActivity') { [void]$boundaryHits.Add("BotNativeSession:missing-trampoline") }
if ($nativeCode -notmatch 'BotLaunch\.PROVIDER_METHOD') { [void]$boundaryHits.Add("BotNativeSession:missing-token-consume") }
if ($nativeCode -notmatch 'blockHistoryPaging\s*\(\s*layout\s*\)') { [void]$boundaryHits.Add("BotNativeSession:missing-history-paging-block") }
if ($nativeCode -notmatch 'unmarkVirtual\s*\(\s*getChatLayout\s*\(\s*p\.thisObject\s*\)\s*\)') { [void]$boundaryHits.Add("BotNativeSession:R1-must-unmark-own-layout") }
if ($nativeCode -notmatch 'unmarkVirtual\s*\(\s*fragmentLayout\s*\(\s*p\.thisObject\s*\)\s*\)') { [void]$boundaryHits.Add("BotNativeSession:d1-must-unmark-own-layout") }
if ($nativeCode -match 'unmarkAll\s*\(') { [void]$boundaryHits.Add("BotNativeSession:unmarkAll-forbidden") }
$launcherCode = Get-CodeText "BotLauncher.java"
if ($launcherCode -notmatch 'BotLaunch\.TRAMPOLINE_CLS' -or $launcherCode -notmatch 'BotLaunch\.ACTION') { [void]$boundaryHits.Add("BotLauncher:not-fixed-target") }
if ($launcherCode -notmatch 'putExtra\s*\(\s*BotLaunch\.EXTRA_TOKEN') { [void]$boundaryHits.Add("BotLauncher:missing-token-extra") }
if ($launcherCode -match 'putExtra\s*\(\s*"') { [void]$boundaryHits.Add("BotLauncher:literal-extra") }
if ($launcherCode -match 'setData\s*\(') { [void]$boundaryHits.Add("BotLauncher:setData") }
$manifestText = Get-Content -LiteralPath (Join-Path $mod "AndroidManifest.xml") -Encoding UTF8 -Raw
if ($manifestText -notmatch '(?s)android:name="com\.lead\.amoo\.BotChatActivity"[^>]*android:exported="false"') { [void]$boundaryHits.Add("manifest:BotChatActivity-not-unexported") }
if (-not (Test-Path (Join-Path $mod "src\com\lead\amoo\BotChatActivity.java"))) { [void]$boundaryHits.Add("BotChatActivity.java:MISSING") }
$inputCode = Get-CodeText "InputUi.java"
if ($inputCode -notmatch '(?s)d\.dismiss\(\).{0,240}openBotChat\s*\(\s*fctx\s*,\s*cid\s*\)') { [void]$boundaryHits.Add("InputUi:bot-entry-not-dismissing-sheet") }
$cfgCode = Get-CodeText "ConfigProvider.java"
if ($cfgCode -notmatch 'totalUnread\s*\(\s*st\s*\)\s*==\s*0' -or $cfgCode -notmatch 'cancelAll\s*\(\s*app\s*,\s*st\s*\)') { [void]$boundaryHits.Add("ConfigProvider:mark-read-summary-not-canceled") }

if ($boundaryHits.Count -gt 0) {
    Write-Output "BOT_BOUNDARY = FAIL"
    $boundaryHits | ForEach-Object { Write-Output ("  " + $_) }
    exit 1
}
Write-Output ("BOT_BOUNDARY = OK files=" + $botFiles.Count + " rules=" + $forbidden.Count + " main_path=" + $mainPath.Count)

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
& $java -cp $classes com.lead.amoo.V03CoreHarness *> $rlog
$rc = $LASTEXITCODE
Get-Content $rlog -Encoding UTF8 | ForEach-Object { Write-Output $_ }
$out = Get-Content $rlog -Encoding UTF8 -Raw
$m = [regex]::Match([string]$out, "RESULT pass=(\d+) fail=(\d+)")
Remove-Item $work -Recurse -Force -ErrorAction SilentlyContinue
if ($rc -eq 0 -and $m.Success -and [int]$m.Groups[2].Value -eq 0) {
    Write-Output ("V03_CORE = OK pass=" + $m.Groups[1].Value)
    exit 0
}
Write-Output ("V03_CORE = FAIL rc=" + $rc)
exit 1
