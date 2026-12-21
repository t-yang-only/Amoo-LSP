$ErrorActionPreference = "Stop"

# AbilityGate 离线判据（不碰设备）：
#   把模块里真实的 AbilityGate.java 编译进一个 JVM 装置，配一个与真机可观测契约一致的
#   TaskRobotManagerImpl 替身，验证 hook 绑定 / 只在属性=1 时短路 / 其余情况原厂行为不变。
#   随后用 4 条变异验证这套判据真的会红（每条变异都先断言锚点命中数，避免"跑的是未改副本"）。

$root   = $PSScriptRoot
$modSrc = Join-Path (Split-Path $root -Parent) "src\com\lead\amoo\AbilityGate.java"
$jdkBin = if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\javac.exe"))) { Join-Path $env:JAVA_HOME "bin" } else {
    $c = Get-Command javac -ErrorAction SilentlyContinue
    if ($c) { Split-Path $c.Source -Parent } else { (Get-ChildItem "C:\Program Files\Microsoft" -Directory -Filter "jdk-*" -ErrorAction SilentlyContinue | Sort-Object Name -Descending | Select-Object -First 1 | ForEach-Object { Join-Path $_.FullName "bin" }) }
}
$javac  = Join-Path $jdkBin "javac.exe"
$java   = Join-Path $jdkBin "java.exe"

if (-not (Test-Path $javac)) { Write-Output "JAVAC_MISSING $javac"; exit 2 }
if (-not (Test-Path $modSrc)) { Write-Output "SOURCE_MISSING $modSrc"; exit 2 }

$work = Join-Path $env:TEMP ("amoo_gate_" + (Get-Date -Format "yyyyMMdd_HHmmss"))

function Assert-Count($text, $needle, $expect) {
    $n = ([regex]::Matches($text, [regex]::Escape($needle))).Count
    if ($n -ne $expect) { throw "ANCHOR_MISMATCH needle=$needle expect=$expect got=$n" }
    return $text
}

function Build-And-Run($dir, $abilitySrc) {
    $srcDst = Join-Path $dir "src"
    if (Test-Path $srcDst) { Remove-Item $srcDst -Recurse -Force }
    Copy-Item -Path (Join-Path $root "src") -Destination $srcDst -Recurse
    $gateDst = Join-Path $srcDst "com\lead\amoo\AbilityGate.java"
    [System.IO.File]::WriteAllText($gateDst, $abilitySrc, (New-Object System.Text.UTF8Encoding($false)))

    $classes = Join-Path $dir "classes"
    if (Test-Path $classes) { Remove-Item $classes -Recurse -Force }
    New-Item -ItemType Directory -Path $classes | Out-Null

    $files = Get-ChildItem -Path $srcDst -Recurse -Filter *.java | ForEach-Object { $_.FullName }
    $log = Join-Path $dir "javac.log"
    & $javac -nowarn -encoding UTF-8 --release 8 -d $classes $files *> $log
    if ($LASTEXITCODE -ne 0) {
        Write-Output ("COMPILE_FAIL " + $dir)
        Get-Content $log -Encoding UTF8 | Select-Object -First 30
        return $null
    }

    $runLog = Join-Path $dir "run.log"
    & $java -cp $classes com.lead.amoo.GateHarness *> $runLog
    $rc = $LASTEXITCODE
    $out = Get-Content $runLog -Encoding UTF8 -Raw
    return @{ rc = $rc; out = $out }
}

function Parse-Result($out) {
    $m = [regex]::Match($out, "RESULT pass=(\d+) fail=(\d+)")
    if (-not $m.Success) { return @{ pass = -1; fail = -1 } }
    return @{ pass = [int]$m.Groups[1].Value; fail = [int]$m.Groups[2].Value }
}

function Fails-In($out) {
    $list = @()
    foreach ($line in ($out -split "`r?`n")) {
        $m = [regex]::Match($line, "^ASSERT (.+) FAIL$")
        if ($m.Success) { $list += $m.Groups[1].Value }
    }
    return $list
}

New-Item -ItemType Directory -Path $work | Out-Null
$src = Get-Content -Path $modSrc -Encoding UTF8 -Raw

# ---------- 基线 ----------
$base = Build-And-Run (Join-Path $work "base") $src
if ($base -eq $null) { exit 1 }
$r = Parse-Result $base.out
$baseFails = Fails-In $base.out
Write-Output ("BASELINE rc=" + $base.rc + " pass=" + $r.pass + " fail=" + $r.fail)
if ($base.rc -ne 0 -or $r.fail -ne 0 -or $r.pass -lt 20) {
    Write-Output "BASELINE_NOT_GREEN"
    Write-Output $base.out
    exit 1
}

# ---------- 变异 ----------
$mutations = @(
    @{ id = "M1_prop_literal"
       old = 'if ("1".equals(prop(PROP, "0"))) {'
       new = 'if ("0".equals(prop(PROP, "0"))) {'
       want = "prop=1:rejected" },
    @{ id = "M2_drop_setresult"
       old = "p.setResult(Boolean.FALSE);"
       new = ""
       want = "prop=1:rejected" },
    @{ id = "M3_wrong_method_name"
       old = 'c.getDeclaredMethod("rejectIfDisabled"'
       new = 'c.getDeclaredMethod("rejectIfDisabledX"'
       want = "install_hooked" },
    @{ id = "M4_prop_key"
       old = 'private static final String PROP = "persist.stepx.guiagent";'
       new = 'private static final String PROP = "persist.stepx.guiagentX";'
       want = "prop=1:rejected" }
)

$red = 0
$bad = 0
foreach ($m in $mutations) {
    try { $null = Assert-Count $src $m.old 1 } catch {
        Write-Output ("MUTATION_INVALID " + $m.id + " " + $_.Exception.Message)
        $bad++
        continue
    }
    $mutSrc = $src.Replace($m.old, $m.new)
    $dir = Join-Path $work $m.id
    $res = Build-And-Run $dir $mutSrc
    if ($res -eq $null) {
        Write-Output ("MUTATION_INVALID " + $m.id + " COMPILE_FAIL")
        $bad++
        continue
    }
    $rr = Parse-Result $res.out
    $mf = Fails-In $res.out
    $hit = @($mf | Where-Object { $_ -eq $m.want }).Count -gt 0
    $delta = $mf.Count - $baseFails.Count
    if ($rr.fail -gt 0 -and $hit) {
        $red++
        Write-Output ("MUTATION_RED " + $m.id + " fail=" + $rr.fail + " want=" + $m.want)
    } else {
        $bad++
        Write-Output ("MUTATION_NOT_RED " + $m.id + " fail=" + $rr.fail + " want=" + $m.want + " fails=[" + ($mf -join "; ") + "]")
    }
}

Write-Output ("GATE_HARNESS baseline=OK cases=" + $r.pass + " mutations=" + $mutations.Count + " red=" + $red + " invalid=" + $bad)
if ($bad -gt 0) { exit 1 }
exit 0
