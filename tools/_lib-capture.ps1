# 共享的子进程捕获库：check-all 与 run-all 共用，避免「同一套解析各写一份」。
# 用法：. (Join-Path $PSScriptRoot '_lib-capture.ps1')
# 返回 [pscustomobject]@{ Name; Rc; Marker; Text; TimedOut }；Marker 为全部命中行用 ' || ' 拼接。
# 超时约定：Rc=124 表示超时被杀（与 coreutils timeout 同义）。

function Invoke-ToolCaptured {
    param(
        [string]$name,
        [string]$file,
        [string[]]$argList,
        [string[]]$markers,
        [int]$TimeoutSec = 0
    )
    $log = Join-Path $env:TEMP ('cap_' + ($name -replace '[^A-Za-z0-9]', '_') + '.log')
    $err = $log + '.err'
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    $psi = Start-Process -FilePath $file -ArgumentList $argList -RedirectStandardOutput $log `
        -RedirectStandardError $err -PassThru -NoNewWindow
    # PS 5.1：先取 Handle，否则 WaitForExit 后 ExitCode 可能为空
    try { [void]$psi.Handle } catch { }
    $timedOut = $false
    if ($TimeoutSec -gt 0) {
        if (-not $psi.WaitForExit($TimeoutSec * 1000)) {
            $timedOut = $true
            try { $psi.Kill() } catch { }
            $psi.WaitForExit(5000) | Out-Null
        }
    } else {
        $psi.WaitForExit()
    }
    $text = ''
    foreach ($f in @($log, $err)) { if (Test-Path $f) { $text += (Get-Content $f -Raw -Encoding UTF8) } }
    $hits = @($text -split "`r?`n" | Where-Object { $m = $_; ($markers | Where-Object { $m -like ('*' + $_ + '*') }).Count -gt 0 })
    $marker = (($hits | ForEach-Object { $_.Trim() }) -join ' || ')
    if ($timedOut) { $marker = ('TIMEOUT(' + $TimeoutSec + 's) ' + $marker).Trim() }
    $sw.Stop()
    # PS 5.1：WaitForExit 之后 ExitCode 可能仍是空值，Refresh 一次再取
    try { $psi.Refresh() } catch { }
    $rc = if ($timedOut) { 124 } elseif ($null -ne $psi.ExitCode) { [int]$psi.ExitCode } else { 1 }
    return [pscustomobject]@{ Name = $name; Rc = $rc; Marker = [string]$marker; Text = $text; TimedOut = $timedOut; ElapsedMs = [int]$sw.ElapsedMilliseconds }
}
