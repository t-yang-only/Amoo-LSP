# Xposed 部署关键项守卫：包名 / xposedmodule / xposedminversion / assets/xposed_init。
# 只读 + 可选自检（自检会造一份改坏的 APK 副本，跑完删除）。
param(
    [string]$Apk = '',
    [string]$Aapt2 = '',
    [switch]$SelfTest
)
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.IO.Compression.FileSystem | Out-Null
$modRoot = Split-Path $PSScriptRoot -Parent
if (-not $Apk) { $Apk = Join-Path $modRoot 'build\AmooLsp.apk' }

function Find-Aapt2 {
    param([string]$explicit)
    if ($explicit -and (Test-Path $explicit)) { return $explicit }
    foreach ($sdk in @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT, (Join-Path $env:LOCALAPPDATA 'Android\Sdk'))) {
        if ($sdk -and (Test-Path (Join-Path $sdk 'build-tools'))) {
            $hit = Get-ChildItem (Join-Path $sdk 'build-tools') -Recurse -Filter 'aapt2.exe' -ErrorAction SilentlyContinue |
                Sort-Object FullName -Descending | Select-Object -First 1
            if ($hit) { return $hit.FullName }
        }
    }
    $cmd = Get-Command aapt2 -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    return $null
}

function Run-Guard([string]$apk, [string]$aapt2) {
    if (-not (Test-Path $apk)) { Write-Output ('EVIDENCE_MISSING ' + $apk); return 2 }
    if (-not $aapt2 -or -not (Test-Path $aapt2)) { Write-Output 'AAPT2_MISSING'; return 2 }
    $fails = 0
    $tree = & $aapt2 dump xmltree --file AndroidManifest.xml $apk 2>&1 | Out-String
    if ($tree -match 'package="com\.lead\.amoo"') { Write-Output 'PASS package' } else { $fails++; Write-Output 'FAIL package' }
    if ($tree -match 'name\(0x01010003\)="xposedmodule"[\s\S]{0,200}?value\(0x01010024\)=true') { Write-Output 'PASS xposedmodule' } else { $fails++; Write-Output 'FAIL xposedmodule' }
    if ($tree -match 'name\(0x01010003\)="xposedminversion"[\s\S]{0,200}?value\(0x01010024\)=(\d+)') {
        $min = [int]$Matches[1]
        if ($min -ge 82) { Write-Output ('PASS xposedminversion=' + $min) } else { $fails++; Write-Output ('FAIL xposedminversion=' + $min) }
    } else { $fails++; Write-Output 'FAIL xposedminversion' }
    $zip = [System.IO.Compression.ZipFile]::OpenRead($apk)
    try {
        $entry = $zip.Entries | Where-Object { $_.FullName -eq 'assets/xposed_init' }
        if ($entry) {
            $reader = New-Object System.IO.StreamReader($entry.Open())
            $content = $reader.ReadToEnd().Trim()
            $reader.Close()
            if ($content -eq 'com.lead.amoo.Hook') { Write-Output ('PASS xposed_init=' + $content) } else { $fails++; Write-Output ('FAIL xposed_init=' + $content) }
        } else { $fails++; Write-Output 'FAIL xposed_init=missing' }
    } finally { $zip.Dispose() }
    Write-Output ('XPOSED_MANIFEST = ' + $(if ($fails -eq 0) { 'OK' } else { 'FAIL' }) + ' checks=4 fails=' + $fails)
    return $(if ($fails -eq 0) { 0 } else { 1 })
}

if ($SelfTest) {
    $aapt2 = Find-Aapt2 $Aapt2
    if (-not $aapt2) { Write-Output 'XPOSED_MANIFEST_SELFTEST = SKIP (aapt2 missing)'; exit 2 }
    $tmp = Join-Path $env:TEMP 'amoo_manifest_bad.apk'
    Copy-Item $Apk $tmp -Force
    $zip = [System.IO.Compression.ZipFile]::Open($tmp, 'Update')
    $entry = $zip.GetEntry('assets/xposed_init')
    $stream = $entry.Open()
    $writer = New-Object System.IO.StreamWriter($stream)
    $writer.Write('com.other.Hook')
    $writer.Close(); $stream.Close(); $zip.Dispose()
    $out = & powershell -NoProfile -ExecutionPolicy Bypass -File $PSCommandPath -Apk $tmp -Aapt2 $aapt2 2>&1 | Out-String
    $rc = $LASTEXITCODE
    Remove-Item $tmp -Force
    if ($rc -eq 1 -and $out -match 'FAIL xposed_init') { Write-Output ('XPOSED_MANIFEST_SELFTEST = OK mutation=bad_init detected=xposed_init'); exit 0 }
    Write-Output ('XPOSED_MANIFEST_SELFTEST = FAIL rc=' + $rc)
    exit 1
}

$a = Find-Aapt2 $Aapt2
$r = @(Run-Guard $Apk $a)
$rc = [int]$r[-1]
if ($r.Count -gt 1) { $r[0..($r.Count - 2)] | ForEach-Object { Write-Output $_ } }
exit $rc
