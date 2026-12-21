# APK signing guard: verifies apksigner status, v2/v3 scheme, signer DN, and (unless -AllowAnyCert) expected SHA-256 digest.
param(
    [string]$Apk = '',
    [string]$Apksigner = '',
    [string]$ExpectSha256 = '',
    [switch]$AllowAnyCert
)
$ErrorActionPreference = 'Stop'
$modRoot = Split-Path $PSScriptRoot -Parent
if (-not $Apk) { $Apk = Join-Path $modRoot 'build\AmooLsp.apk' }

function Find-Apksigner([string]$explicit) {
    if ($explicit -and (Test-Path $explicit)) { return $explicit }
    foreach ($sdk in @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT, (Join-Path $env:LOCALAPPDATA 'Android\Sdk'))) {
        if ($sdk -and (Test-Path (Join-Path $sdk 'build-tools'))) {
            $hit = Get-ChildItem (Join-Path $sdk 'build-tools') -Recurse -Filter 'apksigner.bat' -ErrorAction SilentlyContinue |
                Sort-Object FullName -Descending | Select-Object -First 1
            if ($hit) { return $hit.FullName }
        }
    }
    return $null
}

$signer = Find-Apksigner $Apksigner
if (-not $signer) { Write-Output 'APKSIGNER_MISSING'; exit 2 }
if (-not (Test-Path $Apk)) { Write-Output ('EVIDENCE_MISSING ' + $Apk); exit 2 }

if (-not $AllowAnyCert -and -not $ExpectSha256) {
    $baseline = Join-Path $PSScriptRoot 'baseline.json'
    if (-not (Test-Path $baseline)) { Write-Output ('EVIDENCE_MISSING ' + $baseline); exit 2 }
    $ExpectSha256 = (Get-Content $baseline -Raw -Encoding UTF8 | ConvertFrom-Json).apk_signer_sha256
}

$verifyOut = & $signer verify -v $Apk 2>&1 | Out-String
$certOut = & $signer verify --print-certs $Apk 2>&1 | Out-String

$fails = 0
$checks = 0
function Check([string]$name, [bool]$ok, [string]$detail) {
    $script:checks++
    if ($ok) { Write-Output ('PASS ' + $name) } else { $script:fails++; Write-Output ('FAIL ' + $name + '  ' + $detail) }
}
Check 'verifies' ($verifyOut -match 'Verifies') 'apksigner did not report Verifies'
Check 'scheme_v2_or_v3' (($verifyOut -match '(APK Signature Scheme v2\): true)') -or ($verifyOut -match '(APK Signature Scheme v3\): true)')) 'missing v2/v3 signing scheme'
$m = [regex]::Match($certOut, 'certificate SHA-256 digest:\s*([0-9a-fA-F]+)')
$got = if ($m.Success) { $m.Groups[1].Value.ToLowerInvariant() } else { '' }
if ($AllowAnyCert) {
    Check 'signer_digest_present' ($got.Length -eq 64) ('got=' + $got)
} else {
    Check 'signer_digest' ($got -eq $ExpectSha256.ToLowerInvariant()) ('got=' + $got + ' want=' + $ExpectSha256)
}
Check 'signer_dn' ($certOut -match 'CN=lead') 'certificate DN missing CN=lead'
Write-Output ('APK_SIGNER = ' + $(if ($fails -eq 0) { 'OK' } else { 'FAIL' }) + ' checks=' + $checks + ' fails=' + $fails)
exit $(if ($fails -eq 0) { 0 } else { 1 })
