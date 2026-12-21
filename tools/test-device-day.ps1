# device-day 的离线驱动：用假 adb 跑 4 个场景，验证 SKIP/OK/未安装/版本不一致 四种结论。
$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
$day = Join-Path $root 'device-day.ps1'
$fake = Join-Path $root 'fake-adb.ps1'
$pwsh = (Get-Process -Id $PID).Path
$pass = 0; $fail = 0; $skip = 0
function Check([string]$name, [bool]$cond, [string]$detail) {
    if ($cond) { $script:pass++; Write-Output ("ASSERT " + $name + " PASS") }
    else { $script:fail++; Write-Output ("ASSERT " + $name + " FAIL  " + $detail) }
}
function Skip([string]$name, [string]$why) { $script:skip++; Write-Output ("ASSERT " + $name + " SKIP " + $why) }
$modRoot = Split-Path $root -Parent
$apk = Join-Path $modRoot 'build\AmooLsp.apk'
$aapt2 = $null
foreach ($sdk in @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT, (Join-Path $env:LOCALAPPDATA 'Android\Sdk'))) {
    if ($sdk -and (Test-Path (Join-Path $sdk 'build-tools'))) {
        $bt = Get-ChildItem (Join-Path $sdk 'build-tools') -Directory | Sort-Object Name -Descending | Select-Object -First 1
        if ($bt -and (Test-Path (Join-Path $bt.FullName 'aapt2.exe'))) { $aapt2 = Join-Path $bt.FullName 'aapt2.exe'; break }
    }
}
$buildVer = $null
if ($aapt2 -and (Test-Path $apk)) {
    $badging = & $aapt2 dump badging $apk 2>&1 | Out-String
    if ($badging -match "versionName='([0-9A-Za-z._-]+)'") { $buildVer = $Matches[1] }
}
function Run-Day([string]$scenario, [string]$fakeVer) {
    $env:FAKE_SCENARIO = $scenario
    if ($fakeVer) { $env:FAKE_VERSION = $fakeVer } else { Remove-Item Env:FAKE_VERSION -ErrorAction SilentlyContinue }
    $out = & powershell -NoProfile -ExecutionPolicy Bypass -File $day -Adb $fake 2>&1 | Out-String
    return @{ rc = $LASTEXITCODE; out = $out }
}
# 1) 目标机不在线 → SKIP(2)，不冒充通过
$r1 = Run-Day 'offline' $null
Check 'offline_rc2' ($r1.rc -eq 2) ('rc=' + $r1.rc)
Check 'offline_skip_text' ($r1.out -match 'DEVICE_DAY = SKIP') $r1.out
# 2) 在线 + 版本与构建一致 → OK，并给出装包命令
$r2 = Run-Day 'good' $buildVer
Check 'good_rc0' ($r2.rc -eq 0) ('rc=' + $r2.rc)
Check 'good_ok_text' ($r2.out -match 'DEVICE_DAY = OK') $r2.out
Check 'good_install_cmd' ($r2.out -match 'install -r') $r2.out
Check 'good_installed' ($r2.out -match 'MODULE_INSTALLED = yes') $r2.out
if ($buildVer) { Check 'good_version_match' ($r2.out -match 'MATCH=yes') $r2.out }
else { Skip 'good_version_match' 'aapt2 不可用，无法得到构建版本号' }
# 3) 在线但模块未安装
$r3 = Run-Day 'noapk' $null
Check 'noapk_rc0' ($r3.rc -eq 0) ('rc=' + $r3.rc)
Check 'noapk_not_installed' ($r3.out -match 'MODULE_INSTALLED = no') $r3.out
# 4) 在线、已安装但版本与构建不一致
$r4 = Run-Day 'verold' $null
Check 'verold_rc0' ($r4.rc -eq 0) ('rc=' + $r4.rc)
Check 'verold_differs' ($r4.out -match 'MATCH=DIFFERS') $r4.out
# 5) 在线、包在但没有 versionName → unknown（保守，不当作 no）
$r5 = Run-Day 'nover' $null
Check 'unknown_rc0' ($r5.rc -eq 0) ('rc=' + $r5.rc)
Check 'unknown_state' ($r5.out -match 'MODULE_INSTALLED = unknown') $r5.out
# 6) scope 三态
$r6 = Run-Day 'noscope' $null
Check 'scope_absent' ($r6.out -match 'SCOPE_AMOO = absent') $r6.out
$r7 = Run-Day 'noscopefile' $null
Check 'scope_unreadable' ($r7.out -match 'SCOPE_AMOO = unreadable') $r7.out
$r8 = Run-Day 'good' $buildVer
Check 'scope_present' ($r8.out -match 'SCOPE_AMOO = present') $r8.out
# 7) 实验开关三态
$r9 = Run-Day 'good' $buildVer
Check 'lab_on' ($r9.out -match 'LAB_SWITCH = on') $r9.out
$r10 = Run-Day 'laboff' $null
Check 'lab_off' ($r10.out -match 'LAB_SWITCH = off') $r10.out
$r11 = Run-Day 'nolabfile' $null
Check 'lab_unreadable' ($r11.out -match 'LAB_SWITCH = unreadable') $r11.out
# 8) hook 日志三态
$r12 = Run-Day 'good' $buildVer
Check 'hook_found' ($r12.out -match 'HOOK_LOG = found') $r12.out
$r13 = Run-Day 'nohooklog' $null
Check 'hook_absent' ($r13.out -match 'HOOK_LOG = absent') $r13.out
$r14 = Run-Day 'logfail' $null
Check 'hook_unreadable' ($r14.out -match 'HOOK_LOG = unreadable') $r14.out
# 9) 两条 hook 线分开
$r15 = Run-Day 'good' $buildVer
Check 'chat_hook_found' ($r15.out -match 'HOOK_LOG_CHAT = found') $r15.out
Check 'ability_hook_absent' ($r15.out -match 'HOOK_LOG_ABILITY = absent') $r15.out
$r16 = Run-Day 'abilityonly' $null
Check 'ability_hook_only' (($r16.out -match 'HOOK_LOG_CHAT = absent') -and ($r16.out -match 'HOOK_LOG_ABILITY = found')) $r16.out
# 10) -Json 形状（结构化了才让 run-all 不必靠文本解析）
function Run-DayJson([string]$scenario, [string]$fakeVer) {
    $env:FAKE_SCENARIO = $scenario
    if ($fakeVer) { $env:FAKE_VERSION = $fakeVer } else { Remove-Item Env:FAKE_VERSION -ErrorAction SilentlyContinue }
    $out = & powershell -NoProfile -ExecutionPolicy Bypass -File $day -Adb $fake -Json 2>&1 | Out-String
    return @{ rc = $LASTEXITCODE; out = $out }
}
$rj = Run-DayJson 'good' $buildVer
$jsonPath = if ($rj.out -match 'DEVICE_DAY_JSON (.+)') { $Matches[1].Trim() } else { $null }
Check 'json_path_printed' ($null -ne $jsonPath) $rj.out
if ($jsonPath) {
    Check 'json_written' (Test-Path $jsonPath) $jsonPath
    $dj = Get-Content $jsonPath -Raw -Encoding UTF8 | ConvertFrom-Json
    $keys = @('device','module','match','scope','lab','hook','hook_chat','hook_ability')
    $missing = @($keys | Where-Object { -not ($dj.PSObject.Properties.Name -contains $_) })
    Check 'json_keys' ($missing.Count -eq 0) ('missing=' + ($missing -join ','))
    Check 'json_values' (($dj.device -eq 'OK') -and ($dj.module -eq 'yes') -and ($dj.scope -eq 'present') -and ($dj.lab -eq 'on')) ('device=' + $dj.device + ' module=' + $dj.module)
}
$roff = Run-DayJson 'offline' $null
$offJson = if ($roff.out -match 'DEVICE_DAY_JSON (.+)') { $Matches[1].Trim() } else { $null }
Check 'json_skip_rc2' ($roff.rc -eq 2) ('rc=' + $roff.rc)
if ($offJson -and (Test-Path $offJson)) {
    $dj2 = Get-Content $offJson -Raw -Encoding UTF8 | ConvertFrom-Json
    Check 'json_skip_device' ($dj2.device -eq 'SKIP') ('device=' + $dj2.device)
}
Remove-Item Env:FAKE_SCENARIO -ErrorAction SilentlyContinue
Remove-Item Env:FAKE_VERSION -ErrorAction SilentlyContinue
Write-Output ("DEVICE_DAY_TESTS = " + $(if ($fail -eq 0) { 'OK' } else { 'FAIL' }) + " pass=" + $pass + " fail=" + $fail + " skip=" + $skip)
exit $(if ($fail -eq 0) { 0 } else { 1 })
