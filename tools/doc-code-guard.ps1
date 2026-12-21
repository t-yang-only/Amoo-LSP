# 文档/代码数字漂移守卫（可换根、可自检）。
param(
    [string]$Root = '',
    [switch]$SelfTest
)
$ErrorActionPreference = 'Stop'
if (-not $Root) { $Root = Split-Path $PSScriptRoot -Parent }

function Run-Guard([string]$root) {
    $json = Join-Path $root 'tools\ability-mcp-tools.json'
    $chat = Join-Path $root 'src\com\lead\amoo\ChatGate.java'
    $lab = Join-Path $root 'src\com\lead\amoo\AbilityLab.java'
    $client = Join-Path $root 'src\com\lead\amoo\McpClient.java'
    foreach ($f in @($json, $chat, $lab, $client)) {
        if (-not (Test-Path $f)) { Write-Output ("EVIDENCE_MISSING " + $f); return 2 }
    }
    $script:fails = 0
    function Assert-Equal([string]$name, $got, $want) {
        if ($got -eq $want) { Write-Output ("PASS " + $name + "=" + $got) }
        else { $script:fails++; Write-Output ("FAIL " + $name + " got=" + $got + " want=" + $want) }
    }
    $schema = Get-Content $json -Raw -Encoding UTF8
    Assert-Equal 'mcp_tools' ([regex]::Matches($schema, '"name"\s*:\s*"mdi_[a-z_]+"')).Count 19

    $chatText = Get-Content $chat -Raw -Encoding UTF8
    Assert-Equal 'chatgate_hooks' ([regex]::Matches($chatText, 'hook\(cl,')).Count 3
    Assert-Equal 'chatgate_runtime_gate' ([regex]::Matches($chatText, 'if \(!on\(\)\) return;')).Count 3
    if ($chatText -match 'installed') { Write-Output 'PASS chatgate_idempotent=1' }
    else { $script:fails++; Write-Output 'FAIL chatgate_idempotent got=0 want=1' }

    $labText = Get-Content $lab -Raw -Encoding UTF8
    Assert-Equal 'abilitylab_reflection' (([regex]::Matches($labText, '\.getMethod\(')).Count +
        ([regex]::Matches($labText, '\.getConstructor\(')).Count) 7

    $clientText = Get-Content $client -Raw -Encoding UTF8
    Assert-Equal 'mcp_onready' ([regex]::Matches($clientText, 'void onReady\(\)').Count) 1
    Assert-Equal 'mcp_textof' ([regex]::Matches($clientText, 'static String textOf').Count) 1

    Write-Output ("DOC_CODE_GUARD = " + $(if ($script:fails -eq 0) { 'OK' } else { 'FAIL' }) + " checks=7 fails=" + $script:fails)
    return $(if ($script:fails -eq 0) { 0 } else { 1 })
}

if ($SelfTest) {
    $tmp = Join-Path $env:TEMP 'dcg_selftest'
    if (Test-Path $tmp) { Remove-Item $tmp -Recurse -Force }
    foreach ($d in @('tools', 'src\com\lead\amoo')) { New-Item -ItemType Directory -Path (Join-Path $tmp $d) -Force | Out-Null }
    Copy-Item (Join-Path $Root 'tools\ability-mcp-tools.json') (Join-Path $tmp 'tools') -Force
    foreach ($f in @('ChatGate.java', 'AbilityLab.java', 'McpClient.java')) {
        Copy-Item (Join-Path $Root ('src\com\lead\amoo\' + $f)) (Join-Path $tmp 'src\com\lead\amoo') -Force
    }
    $cf = Join-Path $tmp 'src\com\lead\amoo\ChatGate.java'
    $ct = Get-Content $cf -Raw -Encoding UTF8
    $idx = $ct.IndexOf('hook(cl,')
    if ($idx -ge 0) {
        $lineStart = $ct.LastIndexOf("`n", $idx) + 1
        $lineEnd = $ct.IndexOf("`n", $idx)
        if ($lineEnd -gt $lineStart) { $ct = $ct.Remove($lineStart, $lineEnd - $lineStart + 1) }
    }
    [System.IO.File]::WriteAllText($cf, $ct, (New-Object System.Text.UTF8Encoding($false)))
    $out = & powershell -NoProfile -ExecutionPolicy Bypass -File $PSCommandPath -Root $tmp 2>&1 | Out-String
    $rc = $LASTEXITCODE
    Remove-Item $tmp -Recurse -Force
    $hit = ([regex]::Matches($out, 'FAIL chatgate_hooks')).Count
    if ($rc -eq 1 -and $hit -ge 1) { Write-Output 'DOC_CODE_SELFTEST = OK mutation=drop_hook detected=chatgate_hooks'; exit 0 }
    Write-Output ('DOC_CODE_SELFTEST = FAIL rc=' + $rc + ' hits=' + $hit)
    exit 1
}

$out = @(Run-Guard $Root)
$rc = [int]$out[-1]
if ($out.Count -gt 1) { $out[0..($out.Count - 2)] | ForEach-Object { Write-Output $_ } }
exit $rc
