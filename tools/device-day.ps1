# 设备日入口：目标机在的时候一条命令做完只读预检 + 给出下一步。
# 无设备时明确返回 SKIP（不是 FAIL，也不冒充通过）。
# 退出码：0 预检全绿；1 预检有失败；2 目标机不在线（SKIP）；3 参数/工具问题。
param(
    [string]$Serial = 'DEMO-DEVICE-0001',
    [string]$Adb = 'adb',
    [switch]$Json
)
$script:Day = [ordered]@{ adb = $Adb; serial = $Serial; device = 'UNKNOWN' }
function Emit-DayJson {
    if (-not $Json) { return }
    $out = Join-Path $env:TEMP ('device_day_' + (Get-Date -Format 'yyyyMMdd_HHmmss') + '.json')
    [System.IO.File]::WriteAllText($out, ($script:Day | ConvertTo-Json -Depth 4), (New-Object System.Text.UTF8Encoding($false)))
    Write-Output ('DEVICE_DAY_JSON ' + $out)
}
$ErrorActionPreference = 'Continue'
if ($Adb -ne 'adb' -and -not (Test-Path $Adb)) { $script:Day.device = 'SKIP_ADB'; Write-Output ('DEVICE_DAY = SKIP (adb not found: ' + $Adb + ')'); Emit-DayJson; exit 3 }
$devices = & $Adb devices 2>&1 | Out-String
if ($devices -notmatch [regex]::Escape($Serial)) {
    Write-Output ('DEVICE_DAY = SKIP (target ' + $Serial + ' not in adb devices)')
    Write-Output '  下一步：接上目标机（USB 调试）后重跑本脚本。'
    $script:Day.device = 'SKIP'
    Emit-DayJson
    exit 2
}
$check = Join-Path $PSScriptRoot 'amoo-dev-check.ps1'
if (-not (Test-Path $check)) { $script:Day.device = 'SKIP_CHECK'; Write-Output 'DEVICE_DAY = SKIP (amoo-dev-check.ps1 missing)'; Emit-DayJson; exit 3 }
$out = & powershell -NoProfile -ExecutionPolicy Bypass -File $check -Serial $Serial -Adb $Adb 2>&1 | Out-String
$rc = $LASTEXITCODE
Write-Output $out.TrimEnd()
if ($rc -ne 0) { $script:Day.device = 'FAIL'; $script:Day.dev_check_rc = $rc; Write-Output ('DEVICE_DAY = FAIL (DEV_CHECK rc=' + $rc + ')'); Emit-DayJson; exit 1 }
$script:Day.device = 'OK'
Write-Output 'DEVICE_DAY = OK'
# 模块是否已装、版本是否与构建一致（只读）
$dump = & $Adb -s $Serial shell 'dumpsys package com.lead.amoo' 2>&1 | Out-String
if ($dump -match 'Unable to find package') {
    $script:Day.module = 'no'
    Write-Output 'MODULE_INSTALLED = no'
} else {
    $installed = if ($dump -match 'versionName=([0-9A-Za-z._-]+)') { $Matches[1] } else { $null }
    $modRoot = Split-Path $PSScriptRoot -Parent
    $apk = Join-Path $modRoot 'build\AmooLsp.apk'
    $buildVer = $null
    $aapt2 = $null
    foreach ($sdk in @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT, (Join-Path $env:LOCALAPPDATA 'Android\Sdk'))) {
        if ($sdk -and (Test-Path (Join-Path $sdk 'build-tools'))) {
            $bt = Get-ChildItem (Join-Path $sdk 'build-tools') -Directory | Sort-Object Name -Descending | Select-Object -First 1
            if ($bt -and (Test-Path (Join-Path $bt.FullName 'aapt2.exe'))) { $aapt2 = Join-Path $bt.FullName 'aapt2.exe'; break }
        }
    }
    if ($aapt2 -and (Test-Path $apk)) {
        $badging = & $aapt2 dump badging $apk 2>&1 | Out-String
        if ($badging -match "versionName='([0-9A-Za-z._-]+)'") { $buildVer = $Matches[1] }
    }
    if ($null -eq $installed) { $script:Day.module = 'unknown'; Write-Output 'MODULE_INSTALLED = unknown' }
    else {
        $script:Day.module = 'yes'; $script:Day.installed = $installed
        Write-Output ('MODULE_INSTALLED = yes version=' + $installed)
        $script:Day.build = if ($null -eq $buildVer) { 'unknown' } else { $buildVer }
        if ($null -eq $buildVer) { $script:Day.match = 'unknown'; Write-Output ('MODULE_VERSION installed=' + $installed + ' build=unknown MATCH=unknown') }
        elseif ($installed -eq $buildVer) { $script:Day.match = 'yes'; Write-Output ('MODULE_VERSION installed=' + $installed + ' build=' + $buildVer + ' MATCH=yes') }
        else { $script:Day.match = 'DIFFERS'; Write-Output ('MODULE_VERSION installed=' + $installed + ' build=' + $buildVer + ' MATCH=DIFFERS') }
    }
}
# scope 是否包含 Amoo（只读；读不到就明确 unknown，不猜）
$scopeOut = & $Adb -s $Serial shell 'su -c "grep -c com.stepos.ailauncher /data/adb/lspd/config/modules_config.db"' 2>&1 | Out-String
if ($scopeOut -match '^\s*(\d+)') {
    if ([int]$Matches[1] -gt 0) { $script:Day.scope = 'present'; Write-Output 'SCOPE_AMOO = present' } else { $script:Day.scope = 'absent'; Write-Output 'SCOPE_AMOO = absent' }
} elseif ($scopeOut -match 'Permission denied|No such file|not found|inaccessible') {
    $script:Day.scope = 'unreadable'
    Write-Output 'SCOPE_AMOO = unreadable'
} else {
    $script:Day.scope = 'unknown'
    Write-Output 'SCOPE_AMOO = unknown'
}
# 实验开关（vd_lab）是否已开（只读 prefs；读不到就 unknown）
$prefs = & $Adb -s $Serial shell 'su -c "cat /data/data/com.stepos.ailauncher/shared_prefs/amoo_cfg.xml"' 2>&1 | Out-String
if ($prefs -match 'name="vd_lab"[^>]*>true<') { $script:Day.lab = 'on'; Write-Output 'LAB_SWITCH = on' }
elseif ($prefs -match 'name="vd_lab"') { $script:Day.lab = 'off'; Write-Output 'LAB_SWITCH = off' }
elseif ($prefs -match 'Permission denied|No such file|not found|inaccessible') { $script:Day.lab = 'unreadable'; Write-Output 'LAB_SWITCH = unreadable' }
else { $script:Day.lab = 'unknown'; Write-Output 'LAB_SWITCH = unknown' }
# hook 是否真的打印（只读 logcat 最近若干行）
$log = & $Adb -s $Serial logcat -d -t 500 2>&1 | Out-String
if ($log -match 'Permission denied|not found|inaccessible') {
    $script:Day.hook = 'unreadable'
    Write-Output 'HOOK_LOG = unreadable'
} else {
    $chatHook = ($log -match 'AmooLsp: chatgate hooked')
    $abilHook = ($log -match 'AmooLsp: (ability gate|ability hook)')
    $script:Day.hook_chat = if ($chatHook) { 'found' } else { 'absent' }
    Write-Output ('HOOK_LOG_CHAT = ' + $(if ($chatHook) { 'found' } else { 'absent' }))
    $script:Day.hook_ability = if ($abilHook) { 'found' } else { 'absent' }
    Write-Output ('HOOK_LOG_ABILITY = ' + $(if ($abilHook) { 'found' } else { 'absent' }))
    $script:Day.hook = if ($chatHook -or $abilHook) { 'found' } else { 'absent' }
    Write-Output ('HOOK_LOG = ' + $(if ($chatHook -or $abilHook) { 'found' } else { 'absent' }))
}
Write-Output '  下一步（按 docs §42.4）：'
Write-Output ('   1) ' + $Adb + ' -s ' + $Serial + ' install -r ' + (Join-Path (Split-Path $PSScriptRoot -Parent) 'build\AmooLsp.apk'))
Write-Output '   2) 在模块设置页打开「Ability 投屏试验」→ 重进 Amoo'
Write-Output '   3) 长按输入框胶囊 → 点「MCP 建任务」→ 看状态栏与 logcat 三行判据（§37.5）'
Emit-DayJson
exit 0
