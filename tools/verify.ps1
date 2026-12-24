# Unified standalone offline verification runner for Amoo-LSP (no device or network required).
param(
    [switch]$SelfTest,
    [switch]$AllowAnyCert
)
$ErrorActionPreference = 'Continue'
$root = Split-Path $PSScriptRoot -Parent
$tools = $PSScriptRoot
. (Join-Path $PSScriptRoot '_lib-capture.ps1')

$cases = New-Object System.Collections.ArrayList
function Add-Case([string]$name, [string]$scriptPath, [string[]]$extraArgs, [string[]]$markers, [int]$timeoutSec = 60) {
    [void]$cases.Add([pscustomobject]@{ Name = $name; Path = $scriptPath; Args = $extraArgs; Markers = $markers; Timeout = $timeoutSec })
}

if ($SelfTest) {
    Add-Case 'selftest-doc-code'        (Join-Path $tools 'doc-code-guard.ps1')        @('-SelfTest') @('SELFTEST =') 20
    Add-Case 'selftest-mcp-schema'      (Join-Path $tools 'mcp-schema-guard.ps1')      @('-SelfTest') @('SELFTEST =') 20
    Add-Case 'selftest-xposed-manifest' (Join-Path $tools 'xposed-manifest-guard.ps1') @('-SelfTest') @('SELFTEST =') 20
}

Add-Case 'public-safety-guard'   (Join-Path $tools 'public-safety-guard.ps1')   @() @('PUBLIC_SAFETY =') 20
Add-Case 'doc-code-guard'        (Join-Path $tools 'doc-code-guard.ps1')        @() @('DOC_CODE_GUARD =') 20
Add-Case 'mcp-schema-guard'      (Join-Path $tools 'mcp-schema-guard.ps1')      @() @('MCP_SCHEMA_GUARD =') 20
Add-Case 'xposed-manifest-guard' (Join-Path $tools 'xposed-manifest-guard.ps1') @() @('XPOSED_MANIFEST =') 20
Add-Case 'apk-package-guard'     (Join-Path $tools 'apk-package-guard.ps1')     @() @('APK_PACKAGE =') 20
$signerArgs = if ($AllowAnyCert) { @('-AllowAnyCert') } else { @() }
Add-Case 'apk-signer-guard'      (Join-Path $tools 'apk-signer-guard.ps1')      $signerArgs @('APK_SIGNER =') 20
Add-Case 'test-coze-shim'        (Join-Path $tools 'test-coze-shim.ps1')        @() @('COZE_SHIM ') 30
Add-Case 'test-coze-sse'         (Join-Path $tools 'test-coze-sse.ps1')         @() @('COZE_SSE ') 20
Add-Case 'test-dev-check'        (Join-Path $tools 'test-dev-check.ps1')        @() @('DEV_CHECK_TESTS ') 30
Add-Case 'test-device-day'       (Join-Path $tools 'test-device-day.ps1')       @() @('DEVICE_DAY_TESTS =') 90
Add-Case 'test-shared-lib'       (Join-Path $tools 'test-shared-lib.ps1')       @() @('SHARED_LIB =') 45
Add-Case 'harness-ability-gate'  (Join-Path $root 'harness\run-gate-harness.ps1')       @() @('GATE_HARNESS ') 60
Add-Case 'harness-chat-gate'     (Join-Path $root 'harness-chat\run-chat-harness.ps1')  @() @('CHAT_HARNESS ') 60
Add-Case 'harness-coze-seam'     (Join-Path $root 'harness-chat\run-seam.ps1')          @() @('SEAM =') 60
Add-Case 'harness-mcp-shape'     (Join-Path $root 'harness-chat\run-mcp-shape.ps1')     @() @('MCP_SHAPE =') 150
Add-Case 'harness-mcp-ability'   (Join-Path $root 'harness-chat\run-mcp-ability.ps1')   @() @('MCP_ABILITY =') 60
Add-Case 'harness-mcp-demo'      (Join-Path $root 'harness-chat\run-mcp-demo.ps1')      @() @('MCP_DEMO =') 60
Add-Case 'harness-v03-core'      (Join-Path $root 'harness-v03\run-v03-core.ps1')       @() @('V03_CORE =') 60
Add-Case 'harness-bot-bridge'    (Join-Path $root 'harness-v03\run-bot-bridge.ps1')     @() @('BOT_BRIDGE_LOOP =') 60

$pass = 0
$fail = 0
foreach ($c in $cases) {
    $argList = @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', $c.Path)
    if ($c.Args -and $c.Args.Count -gt 0) {
        $argList += @($c.Args | Where-Object { $null -ne $_ -and $_ -ne '' })
    }
    $r = Invoke-ToolCaptured -name $c.Name -file 'powershell' -argList $argList -markers $c.Markers -TimeoutSec $c.Timeout
    if ($r.Rc -eq 0) { $pass++ } else { $fail++ }
    Write-Output ("[{0,-25}] rc={1} ms={2,-5} {3}" -f $r.Name, $r.Rc, $r.ElapsedMs, $r.Marker)
    if ($r.Rc -ne 0) {
        Write-Output "---- FAIL OUTPUT ($($r.Name)) ----"
        Write-Output ($r.Text.Trim())
    }
}

Write-Output ("VERIFY_ALL = " + $(if ($fail -eq 0) { 'OK' } else { 'FAIL' }) + " pass=" + $pass + " fail=" + $fail + " total=" + $cases.Count)
exit $(if ($fail -eq 0) { 0 } else { 1 })
