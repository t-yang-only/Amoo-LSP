param(
    [string]$Serial = "DEMO-DEVICE-0001",
    [string]$Adb = "adb",
    [switch]$Json
)


# 只读脚本：不改任何状态（无 setprop / 无 am start / 无安装 / 无 scope 操作）
$ErrorActionPreference = "Continue"
$results = @()
$ok = 0; $bad = 0; $skip = 0

function Invoke-Adb {
    param([string[]]$Args2)
    try {
        $out = & $Adb @Args2 2>&1 | Out-String
        return $out
    } catch {
        return ""
    }
}

function Add-Result {
    param([string]$Id, [string]$Status, [string]$Detail)
    $script:results += @{ id = $Id; status = $Status; detail = $Detail }
    switch ($Status) {
        "PASS" { $script:ok++ }
        "FAIL" { $script:bad++ }
        "SKIP" { $script:skip++ }
    }
    if (-not $Json) { Write-Output ("[" + $Status + "] " + $Id + "  " + $Detail) }
}

# 0. adb 可用
$ver = Invoke-Adb @("version")
if ($ver -notmatch "Android Debug Bridge") {
    Add-Result "adb" "FAIL" "adb 不可用（拿不到 version 输出）"
    if ($Json) { Write-Output (ConvertTo-Json $results -Depth 4) }
    Write-Output "DEV_CHECK ok=0 fail=1 skip=0"
    exit 2
}

# 1. 设备在线
$dev = Invoke-Adb @("devices")
if ($dev -match [regex]::Escape($Serial) + "\s+device") {
    Add-Result "device_online" "PASS" $Serial
} else {
    Add-Result "device_online" "FAIL" "adb devices 里没有 $Serial 的 device 行"
    if ($Json) { Write-Output (ConvertTo-Json $results -Depth 4) }
    Write-Output ("DEV_CHECK ok=0 fail=1 skip=0")
    exit 1
}

# 2. root
$id = Invoke-Adb @("-s", $Serial, "shell", "su -c id")
if ($id -match "uid=0") {
    Add-Result "root" "PASS" ($id.Trim() -replace "`r?`n", " ")
} else {
    Add-Result "root" "FAIL" "su -c id 未返回 uid=0"
}

# 3. 能力旁路开关
$prop = (Invoke-Adb @("-s", $Serial, "shell", "getprop persist.stepx.guiagent")).Trim()
if ($prop -eq "1") {
    Add-Result "prop_guiagent" "PASS" "persist.stepx.guiagent=1"
} else {
    Add-Result "prop_guiagent" "FAIL" ("persist.stepx.guiagent=" + $prop + "（应为 1）")
}

# 4. 关键包
$pkgs = Invoke-Adb @("-s", $Serial, "shell", "pm list packages")
$need = @("com.stepos.appplatform", "com.stepos.ability", "com.stepos.appstore")
$missing = @()
foreach ($p in $need) { if ($pkgs -notmatch [regex]::Escape($p)) { $missing += $p } }
if ($missing.Count -eq 0) {
    Add-Result "packages" "PASS" ($need -join ",")
} else {
    Add-Result "packages" "FAIL" ("缺少: " + ($missing -join ","))
}

# 5. 静默安装通道权限
$d = Invoke-Adb @("-s", $Serial, "shell", "dumpsys package com.stepos.ailauncher")
if ($d -match "com\.stepos\.appplatform\.permission\.ACCESS_IPC_SERVICE: granted=true") {
    Add-Result "ipc_permission" "PASS" "ACCESS_IPC_SERVICE granted=true"
} else {
    Add-Result "ipc_permission" "FAIL" "未看到 ACCESS_IPC_SERVICE granted=true（A2 不可用）"
}

# 6. ability 注入判据（scope 是否生效）
$hook = Invoke-Adb @("-s", $Serial, "shell", "su -c 'grep -h rejectIfDisabled /data/adb/lspd/log/modules_*.log | tail -5'")
if ($hook -match "hooked .*rejectIfDisabled") {
    Add-Result "ability_hook" "PASS" "日志出现 hooked …#rejectIfDisabled"
} elseif ($hook -match "ability gate install") {
    Add-Result "ability_hook" "FAIL" "出现 ability gate install（ABI/反射失败，需看异常行）"
} elseif ($hook.Trim().Length -eq 0) {
    Add-Result "ability_hook" "FAIL" "日志里没有任何 rejectIfDisabled 行（ability 未被注入）"
} else {
    Add-Result "ability_hook" "FAIL" ("未命中 hooked（原始输出：" + ($hook.Trim() -replace "`r?`n", " ") + "）")
}

# 6b. DELETE_PACKAGES 是否已授予（决定卸载能否免 root）
$del = Invoke-Adb @("-s", $Serial, "shell", "dumpsys package com.stepos.ailauncher")
if ($del -match "android\.permission\.DELETE_PACKAGES: granted=true") {
    Add-Result "delete_packages" "PASS" "DELETE_PACKAGES granted=true（可免 root 卸载）"
} else {
    Add-Result "delete_packages" "SKIP" "DELETE_PACKAGES 未授予或不匹配（卸载仍需 root/用户确认）"
}

# 7. 总开关承载页
$resolve = Invoke-Adb @("-s", $Serial, "shell", "cmd package resolve-activity --brief -a stepos.intent.action.AGENT_OPERATE_PHONE")
$resolve = $resolve.Trim()
if ($resolve.Length -gt 0 -and $resolve -notmatch "No activity found") {
    Add-Result "operate_phone_activity" "PASS" ($resolve -replace "`r?`n", " ")
} else {
    Add-Result "operate_phone_activity" "FAIL" "没有应用声明 stepos.intent.action.AGENT_OPERATE_PHONE"
}

if ($Json) { Write-Output (ConvertTo-Json $results -Depth 4) }
Write-Output ("DEV_CHECK ok=" + $ok + " fail=" + $bad + " skip=" + $skip)
if ($bad -gt 0) { exit 1 }
exit 0
$ErrorActionPreference = "Continue"
