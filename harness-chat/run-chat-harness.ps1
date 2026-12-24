$ErrorActionPreference = "Stop"

# ChatGate 离线判据：真实 ChatGate.java + Xposed 分派替身 + 四个目标替身。
# 另含两项元检查：① 替身 Store 的配置键与真实 Store.java 是否漂移；② 一条变异必须把判据打红。

$root  = $PSScriptRoot
$mod   = Split-Path $root -Parent
$jdkBin = if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\javac.exe"))) { Join-Path $env:JAVA_HOME "bin" } else {
    $c = Get-Command javac -ErrorAction SilentlyContinue
    if ($c) { Split-Path $c.Source -Parent } else { (Get-ChildItem "C:\Program Files\Microsoft" -Directory -Filter "jdk-*" -ErrorAction SilentlyContinue | Sort-Object Name -Descending | Select-Object -First 1 | ForEach-Object { Join-Path $_.FullName "bin" }) }
}
$javac = Join-Path $jdkBin "javac.exe"
$java  = Join-Path $jdkBin "java.exe"

if (-not (Test-Path $javac)) { Write-Output "JAVAC_MISSING"; exit 2 }

$realGate  = Join-Path $mod "src\com\lead\amoo\ChatGate.java"
$realStore = Join-Path $mod "src\com\lead\amoo\Store.java"
$stubStore = Join-Path $root "src\com\lead\amoo\Store.java"
foreach ($f in @($realGate, $realStore, $stubStore)) {
    if (-not (Test-Path $f)) { Write-Output ("SOURCE_MISSING " + $f); exit 2 }
}

# ---------- 元检查 1：配置键常量不得漂移 ----------
$keys = @("K_CHAT_ROUTE", "K_AGENT_TYPE", "K_COZE_BASE")
$drift = 0
foreach ($k in $keys) {
    $re = 'public static final String ' + $k + ' = "([^"]+)";'
    $a = [regex]::Match((Get-Content $realStore -Encoding UTF8 -Raw), $re)
    $b = [regex]::Match((Get-Content $stubStore -Encoding UTF8 -Raw), $re)
    if (-not $a.Success -or -not $b.Success) { Write-Output ("KEY_MISSING " + $k); $drift++; continue }
    if ($a.Groups[1].Value -ne $b.Groups[1].Value) {
        Write-Output ("KEY_DRIFT " + $k + " real=" + $a.Groups[1].Value + " stub=" + $b.Groups[1].Value)
        $drift++
    }
}
Write-Output ("KEY_CHECK drift=" + $drift)
if ($drift -gt 0) { exit 1 }

# ---------- 元检查 2：Coze base hook 必须唯一（RouteThinkGate 不得再挂第二个 after hook） ----------
# 回归背景：两个 after hook 同时改 CozeClient$a#b() 时，LSPosed 逆序执行会让先注册的
# ChatGate.hookCozeBase 最后运行并覆盖掉 /r/<token>/ 前缀，导致 VsServer 中继 403。
$realRoute = Join-Path $mod "src\com\lead\amoo\RouteThinkGate.java"
$routeSrc = Get-Content $realRoute -Encoding UTF8 -Raw
$routeCode = (($routeSrc -split "`r?`n") | Where-Object { $_ -notmatch '^\s*//' }) -join "`n"
if ($routeCode -match 'hookCozeBaseAuth' -or $routeCode -match 'CozeClient\$a') {
    Write-Output "DUAL_COZE_BASE_HOOK"
    exit 1
}
Write-Output "COZE_BASE_HOOK_UNIQUE ok"

$work = Join-Path $env:TEMP ("amoo_chat_" + (Get-Date -Format "yyyyMMdd_HHmmss"))
New-Item -ItemType Directory -Path $work -Force | Out-Null

function Build-Run($tag, $gateSource) {
    $dir = Join-Path $work $tag
    $srcDir = Join-Path $dir "src"
    New-Item -ItemType Directory -Path $srcDir -Force | Out-Null
    Copy-Item -Path (Join-Path $root "src\*") -Destination $srcDir -Recurse -Force
    # 本装置不测 MCP：把 McpHarness 从工作树移除，避免它牵连 McpClient
    Remove-Item (Join-Path ($srcDir) "com\lead\amoo\McpHarness.java") -Force -ErrorAction SilentlyContinue
    Remove-Item (Join-Path ($srcDir) "com\lead\amoo\McpAbilityHarness.java") -Force -ErrorAction SilentlyContinue
    Remove-Item (Join-Path ($srcDir) "com\lead\amoo\McpDemoHarness.java") -Force -ErrorAction SilentlyContinue
    $gateDst = Join-Path $srcDir "com\lead\amoo\ChatGate.java"
    [System.IO.File]::WriteAllText($gateDst, $gateSource, (New-Object System.Text.UTF8Encoding($false)))

    $classes = Join-Path $dir "classes"
    New-Item -ItemType Directory -Path $classes -Force | Out-Null
    $files = Get-ChildItem -Path $srcDir -Recurse -Filter *.java | ForEach-Object { $_.FullName }
    $jlog = Join-Path $dir "javac.log"
    & $javac -nowarn -encoding UTF-8 --release 8 -d $classes $files *> $jlog
    if ($LASTEXITCODE -ne 0) {
        Write-Output ("COMPILE_FAIL " + $tag)
        Get-Content $jlog -Encoding UTF8 | Select-Object -First 20
        return $null
    }
    $rlog = Join-Path $dir "run.log"
    & $java -cp $classes com.lead.amoo.ChatHarness *> $rlog
    $rc = $LASTEXITCODE
    return @{ rc = $rc; out = (Get-Content $rlog -Encoding UTF8 -Raw) }
}

function Parse-Result($out) {
    $m = [regex]::Match($out, "RESULT pass=(\d+) fail=(\d+)")
    if (-not $m.Success) { return @{ pass = -1; fail = -1 } }
    return @{ pass = [int]$m.Groups[1].Value; fail = [int]$m.Groups[2].Value }
}

function Fails-In($out) {
    $l = @()
    foreach ($line in ($out -split "`r?`n")) {
        $m = [regex]::Match($line, "^ASSERT (.+) FAIL$")
        if ($m.Success) { $l += $m.Groups[1].Value }
    }
    return $l
}

# ---------- 基线 ----------
$gate = Get-Content $realGate -Encoding UTF8 -Raw
$base = Build-Run "base" $gate
if ($base -eq $null) { exit 1 }
$r = Parse-Result $base.out
Write-Output ("BASELINE rc=" + $base.rc + " pass=" + $r.pass + " fail=" + $r.fail)
if ($base.rc -ne 0 -or $r.fail -ne 0 -or $r.pass -lt 11) {
    Write-Output "BASELINE_NOT_GREEN"
    Write-Output $base.out
    exit 1
}

# ---------- 变异：去掉 agentType 改写 ----------
$mut = $gate.Replace("                    p.args[0] = want;", "                    // MUT: arg rewrite removed")
if ($mut -eq $gate) { Write-Output "MUTATION_ANCHOR_MISSING"; exit 1 }
$res = Build-Run "mut" $mut
if ($res -eq $null) { Write-Output "MUTATION_COMPILE_FAIL"; exit 1 }
$rr = Parse-Result $res.out
$mf = Fails-In $res.out
$hit = @($mf | Where-Object { $_ -eq "B_agentType_forced" }).Count -gt 0
if ($rr.fail -gt 0 -and $hit) {
    Write-Output ("MUTATION_RED fail=" + $rr.fail + " want=B_agentType_forced fails=[" + ($mf -join "; ") + "]")
    $red = 1
} else {
    Write-Output ("MUTATION_NOT_RED fail=" + $rr.fail + " fails=[" + ($mf -join "; ") + "]")
    Write-Output ("CHAT_HARNESS baseline=OK cases=" + $r.pass + " mutations=1 red=0")
    exit 1
}

Write-Output ("CHAT_HARNESS baseline=OK cases=" + $r.pass + " mutations=1 red=" + $red)
exit 0
