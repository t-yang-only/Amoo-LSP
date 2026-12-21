$ErrorActionPreference = "Stop"

# 离线驱动：用假 adb 验证 amoo-dev-check.ps1 的判定逻辑，并检查该脚本不含任何改状态命令。
# 场景全部只影响假 adb 的输出，不触碰真实设备。

$root  = $PSScriptRoot
$check = Join-Path $root "amoo-dev-check.ps1"
$fake  = Join-Path $root "fake-adb.ps1"
$pwsh  = (Get-Process -Id $PID).Path

$pass = 0; $fail = 0

function Check([string]$name, [bool]$cond, [string]$detail) {
    if ($cond) { $script:pass++; Write-Output ("ASSERT " + $name + " PASS") }
    else { $script:fail++; Write-Output ("ASSERT " + $name + " FAIL  " + $detail) }
}

function Run-Check([string]$scenario) {
    $env:FAKE_SCENARIO = $scenario
    $log = Join-Path $env:TEMP ("devcheck_" + $scenario + ".log")
    $out = & $pwsh -NoProfile -ExecutionPolicy Bypass -File $check -Adb $fake 2>&1 | Out-String
    $rc = $LASTEXITCODE
    return @{ rc = $rc; out = $out }
}

# ---------- 静态闸：脚本里不得出现改状态的命令 ----------
$srcAll = Get-Content $check -Encoding UTF8 -Raw
$srcLines = (Get-Content $check -Encoding UTF8 | Where-Object { -not $_.Trim().StartsWith("#") }) -join "`n"
$forbidden = @("setprop", "am start", "pm install", "pm uninstall", "input tap", "input swipe", "am force-stop", "reboot", "svc wifi")
$hits = @()
foreach ($f in $forbidden) { if ($srcLines.Contains($f)) { $hits += $f } }
Check "static_no_mutation" ($hits.Count -eq 0) ("命中: " + ($hits -join ","))

# 变异：往副本里塞一条 setprop，静态闸必须抓到
$mutPath = Join-Path $env:TEMP "amoo-dev-check-mut.ps1"
$mutSrc = $src + "`n& `$Adb @('-s', `$Serial, 'shell', 'setprop persist.stepx.guiagent 1') | Out-Null`n"
[System.IO.File]::WriteAllText($mutPath, $mutSrc, (New-Object System.Text.UTF8Encoding($true)))
$mutHits = @()
foreach ($f in $forbidden) { if ((Get-Content $mutPath -Encoding UTF8 -Raw).Contains($f)) { $mutHits += $f } }
Check "static_mutation_detected" ($mutHits.Count -gt 0) ("变异未被抓到")
Remove-Item $mutPath -Force -ErrorAction SilentlyContinue

# ---------- 全绿 ----------
$r = Run-Check "good"
Check "good_rc0" ($r.rc -eq 0) ("rc=" + $r.rc)
Check "good_summary" ($r.out -match "DEV_CHECK ok=7 fail=0 skip=1") ("未见全绿汇总")
# ---------- 各失败场景 ----------
$cases = @(
    @{ s = "offline";   id = "device_online";           rc = 1 },
    @{ s = "noroot";    id = "root";                    rc = 1 },
    @{ s = "prop0";     id = "prop_guiagent";           rc = 1 },
    @{ s = "nopkg";     id = "packages";                rc = 1 },
    @{ s = "noperm";    id = "ipc_permission";          rc = 1 },
    @{ s = "nohook";    id = "ability_hook";            rc = 1 },
    @{ s = "installfail"; id = "ability_hook";          rc = 1 },
    @{ s = "noreceiver"; id = "operate_phone_activity"; rc = 1 }
)
foreach ($c in $cases) {
    $r = Run-Check $c.s
    Check ($c.s + "_rc") ($r.rc -eq $c.rc) ("rc=" + $r.rc + " 期望 " + $c.rc)
    $line = "\[FAIL\] " + $c.id
    Check ($c.s + "_marked") ($r.out -match $line) ("未见 [" + "FAIL] " + $c.id)
}

Write-Output ("DEV_CHECK_TESTS pass=" + $pass + " fail=" + $fail + " scenarios=" + ($cases.Count + 1))
if ($fail -gt 0) { exit 1 }
exit 0
