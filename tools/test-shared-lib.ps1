# Guard: single subprocess capture implementation (tools/_lib-capture.ps1) with timeout enforcement.
$ErrorActionPreference = 'Stop'
$tools = $PSScriptRoot
$lib = Join-Path $tools '_lib-capture.ps1'
$verify = Join-Path $tools 'verify.ps1'
foreach ($f in @($lib, $verify)) {
    if (-not (Test-Path $f)) { Write-Output ('EVIDENCE_MISSING ' + $f); exit 2 }
}
$fails = 0
$checks = 0
function Check([string]$name, [bool]$ok, [string]$detail) {
    $script:checks++
    if ($ok) { Write-Output ('PASS ' + $name) } else { $script:fails++; Write-Output ('FAIL ' + $name + '  ' + $detail) }
}
$libText = Get-Content $lib -Raw -Encoding UTF8
Check 'lib_defines_function' ($libText.Contains('function Invoke-ToolCaptured')) 'missing Invoke-ToolCaptured'
Check 'lib_marker_joins' ($libText.Contains("-join ' || '")) 'lib missing multi-line marker join'
Check 'lib_has_timeout' ($libText.Contains('[int]$TimeoutSec')) 'lib missing TimeoutSec param'
Check 'lib_kills_on_timeout' ($libText.Contains('WaitForExit($TimeoutSec * 1000)') -and $libText.Contains('$psi.Kill()')) 'lib missing timeout kill'
$dot = ". (Join-Path " + '$PSScriptRoot' + " '_lib-capture.ps1')"
$t = Get-Content $verify -Raw -Encoding UTF8
Check 'verify.ps1:dot_source' ($t.Contains($dot)) 'missing dot-source of _lib-capture.ps1'
Check 'verify.ps1:uses_lib_fn' ($t.Contains('Invoke-ToolCaptured -name')) 'not calling Invoke-ToolCaptured'
Check 'verify.ps1:no_local_capture' (-not $t.Contains('Start-Process -FilePath')) 'contains local Start-Process duplication'

# Dynamic timeout kill probe
$sleeper = Join-Path $env:TEMP ('amoo_sleeper_' + [guid]::NewGuid().ToString('N') + '.ps1')
'Start-Sleep -Seconds 6' | Set-Content $sleeper -Encoding UTF8
. $lib
$sw = [System.Diagnostics.Stopwatch]::StartNew()
$tr = Invoke-ToolCaptured -name 'timeout-probe' -file 'powershell' -argList @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', $sleeper) -markers @('SLEEP_DONE') -TimeoutSec 2
$sw.Stop()
Remove-Item $sleeper -Force -ErrorAction SilentlyContinue
Check 'timeout_kill' (($tr.Rc -eq 124) -and $tr.TimedOut) ('rc=' + $tr.Rc + ' timedOut=' + $tr.TimedOut)
Check 'timeout_fast' ($sw.Elapsed.TotalSeconds -lt 8) ('elapsed=' + [math]::Round($sw.Elapsed.TotalSeconds, 1))

# Default TimeoutSec=0 waits for normal completion
$sleeper2 = Join-Path $env:TEMP ('amoo_sleeper2_' + [guid]::NewGuid().ToString('N') + '.ps1')
'Start-Sleep -Seconds 3; Write-Output "SLEEP_DONE"' | Set-Content $sleeper2 -Encoding UTF8
$sw2 = [System.Diagnostics.Stopwatch]::StartNew()
$tr2 = Invoke-ToolCaptured -name 'no-timeout-probe' -file 'powershell' -argList @('-NoProfile','-ExecutionPolicy','Bypass','-File',$sleeper2) -markers @('SLEEP_DONE') -TimeoutSec 0
$sw2.Stop()
Remove-Item $sleeper2 -Force -ErrorAction SilentlyContinue
Check 'no_timeout_waits' (($tr2.Rc -eq 0) -and (-not $tr2.TimedOut)) ('rc=' + $tr2.Rc + ' timedOut=' + $tr2.TimedOut)
Check 'no_timeout_completed' ($sw2.Elapsed.TotalSeconds -ge 3) ('elapsed=' + [math]::Round($sw2.Elapsed.TotalSeconds, 1))

Write-Output ('SHARED_LIB = ' + $(if ($fails -eq 0) { 'OK' } else { 'FAIL' }) + ' checks=' + $checks + ' fails=' + $fails)
exit $(if ($fails -eq 0) { 0 } else { 1 })
