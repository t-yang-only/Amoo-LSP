# 假 adb：按 FAKE_SCENARIO 返回固定输出，用于离线验证 amoo-dev-check.ps1 的判定逻辑。
# 只被 test-dev-check.ps1 调用，不对真实设备做任何事。

$scenario = $env:FAKE_SCENARIO
if (-not $scenario) { $scenario = "good" }

$joined = ($args -join " ")

function Emit([string]$text) { Write-Output $text }

if ($joined -match "version") { Emit "Android Debug Bridge version 1.0.41"; exit 0 }

if ($joined -match "devices") {
    if ($scenario -eq "offline") {
        Emit "List of devices attached"
        exit 0
    }
    Emit "List of devices attached"
    Emit "DEMO-DEVICE-0001`tdevice"
    exit 0
}

if ($joined -match "su -c id") {
    if ($scenario -eq "noroot") { Emit "uid=2000(shell) context=u:r:shell:s0"; exit 0 }
    Emit "uid=0(root) context=u:r:ksu:s0"
    exit 0
}

if ($joined -match "getprop persist\.stepx\.guiagent") {
    if ($scenario -eq "prop0") { Emit "0" } else { Emit "1" }
    exit 0
}

if ($joined -match "pm list packages") {
    Emit "package:com.stepos.ability"
    Emit "package:com.stepos.appstore"
    if ($scenario -ne "nopkg") { Emit "package:com.stepos.appplatform" }
    exit 0
}

if ($joined -match "dumpsys package com\.lead\.amoo") {
    if ($scenario -eq "noapk") { Emit "Unable to find package: com.lead.amoo"; exit 0 }
    if ($scenario -eq "nover") { Emit "Packages:"; exit 0 }
    $ver = $env:FAKE_VERSION
    if (-not $ver) { $ver = "0.3" }
    if ($scenario -eq "verold") { $ver = "0.0.1" }
    Emit ("    versionName=" + $ver)
    exit 0
}
if ($joined -match "logcat") {
    if ($scenario -eq "logfail") { Emit "logcat: read: Permission denied"; exit 0 }
    if ($scenario -eq "nohooklog") { Emit "I/Other: unrelated line"; exit 0 }
    if ($scenario -eq "abilityonly") { Emit "I/AmooLsp: ability gate hooked rejectIfDisabled"; exit 0 }
    Emit "I/AmooLsp: chatgate hooked com.stepos.agentframework.chatcore.Configuration`$a#a"
    exit 0
}
if ($joined -match "amoo_cfg\.xml") {
    if ($scenario -eq "laboff") { Emit '<string name="vd_lab">false</string>'; exit 0 }
    if ($scenario -eq "nolabfile") { Emit "cat: /data/data/com.stepos.ailauncher/shared_prefs/amoo_cfg.xml: Permission denied"; exit 0 }
    Emit '<string name="vd_lab">true</string>'
    exit 0
}
if ($joined -match "modules_config\.db") {
    if ($scenario -eq "noscope") { Emit "0"; exit 0 }
    if ($scenario -eq "noscopefile") { Emit "grep: /data/adb/lspd/config/modules_config.db: Permission denied"; exit 0 }
    Emit "1"
    exit 0
}
if ($joined -match "dumpsys package com\.stepos\.ailauncher") {
    Emit "  granted=true"
    Emit "  android.permission.REQUEST_INSTALL_PACKAGES: granted=true"
    if ($scenario -ne "noperm") {
        Emit "  com.stepos.appplatform.permission.ACCESS_IPC_SERVICE: granted=true"
    }
    exit 0
}

if ($joined -match "rejectIfDisabled") {
    if ($scenario -eq "nohook") { exit 0 }
    if ($scenario -eq "installfail") {
        Emit "AmooLsp: ability gate install java.lang.NoSuchMethodError: hookMethod"
        exit 0
    }
    Emit "AmooLsp: hooked com.stepos.taskrobot.service.TaskRobotManagerImpl#rejectIfDisabled"
    exit 0
}

if ($joined -match "resolve-activity") {
    if ($scenario -eq "noreceiver") {
        Emit "No activity found"
    } else {
        Emit "priority=0 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=true"
        Emit "com.stepos.agentsafetycenter/.OperatePhoneSettingsActivity"
    }
    exit 0
}

exit 0
