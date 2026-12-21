# Public repository privacy & portability guard (offline, read-only).
# Fails if any secret, hardcoded PIN, private LAN IP, hardcoded local user path, or
# a private/personal term from the local deny-list is found.
# The deny-list is deliberately NOT stored in this public repository: put private
# regexes (one per line, '#' comments allowed) in <repo>/.git/amoo-safety-private.txt
# or point -PrivateListPath / AMOO_SAFETY_PRIVATE_LIST at it. CI still runs the
# generic format checks without it.
param(
    [string]$Root = '',
    [string]$PrivateListPath = ''
)
$ErrorActionPreference = 'Stop'
if (-not $Root) { $Root = Split-Path $PSScriptRoot -Parent }

$rules = @(
    @{ Name = 'openai_sk';      Regex = 'sk-[A-Za-z0-9_-]{12,}' },
    @{ Name = 'tavily_key';     Regex = 'tvly-[A-Za-z0-9_-]{10,}' },
    @{ Name = 'github_token';   Regex = 'gh[pousr]_[A-Za-z0-9]{20,}' },
    @{ Name = 'hardcoded_pin';  Regex = 'input text \d{4,8}' },
    @{ Name = 'private_lan_ip'; Regex = '(?<![0-9])(?:10\.[0-9]{1,3}\.[0-9]{1,3}\.[0-9]{1,3}|192\.168\.[0-9]{1,3}\.[0-9]{1,3}|172\.(?:1[6-9]|2[0-9]|3[01])\.[0-9]{1,3}\.[0-9]{1,3})(?![0-9])' },
    @{ Name = 'hardcoded_user'; Regex = '(?i)(?<![A-Za-z0-9_])[A-Z]:[\\/]{1,2}(?:Users|Documents and Settings)[\\/]{1,2}[A-Za-z0-9._-]+' }
)

if (-not $PrivateListPath) {
    if ($env:AMOO_SAFETY_PRIVATE_LIST) { $PrivateListPath = $env:AMOO_SAFETY_PRIVATE_LIST }
    else { $PrivateListPath = Join-Path (Join-Path $Root '.git') 'amoo-safety-private.txt' }
}
$privateCount = 0
if ($PrivateListPath -and (Test-Path -LiteralPath $PrivateListPath)) {
    foreach ($rawLine in (Get-Content -LiteralPath $PrivateListPath -Encoding UTF8 -ErrorAction SilentlyContinue)) {
        $line = $rawLine.Trim()
        if (-not $line -or $line.StartsWith('#')) { continue }
        $privateCount++
        $rules += @{ Name = ('private_term_' + $privateCount); Regex = $line }
    }
}

$skipDirs = @('build', '.git', '__pycache__', '.gradle')
$skipExts = @('.png', '.jpg', '.jpeg', '.webp', '.jar', '.apk', '.dex', '.keystore', '.jks', '.pyc', '.zip', '.idsig')
$selfPath = [System.IO.Path]::GetFullPath($PSCommandPath)

$hits = New-Object System.Collections.ArrayList
$scanned = 0

function Scan-Dir([string]$dir) {
    foreach ($entry in (Get-ChildItem -LiteralPath $dir -Force -ErrorAction SilentlyContinue)) {
        if ($entry.PSIsContainer) {
            if ($skipDirs -contains $entry.Name) { continue }
            Scan-Dir $entry.FullName
        } else {
            if ($skipExts -contains $entry.Extension.ToLowerInvariant()) { continue }
            if ([System.IO.Path]::GetFullPath($entry.FullName) -eq $selfPath) { continue }
            if ($entry.Name -eq 'VS-SERVER.md') { continue } # internal workspace dev log (excluded from public repo)
            $script:scanned++
            $lines = Get-Content -LiteralPath $entry.FullName -Encoding UTF8 -ErrorAction SilentlyContinue
            if (-not $lines) { continue }
            $ln = 0
            foreach ($line in $lines) {
                $ln++
                foreach ($r in $rules) {
                    if ($line -match $r.Regex) {
                        $rel = $entry.FullName.Substring($Root.Length).TrimStart('\', '/')
                        [void]$hits.Add([pscustomobject]@{ Rule = $r.Name; File = $rel; Line = $ln })
                    }
                }
            }
        }
    }
}

Scan-Dir $Root

if ($hits.Count -gt 0) {
    foreach ($h in $hits) {
        Write-Output ("FAIL {0}  {1}:{2}" -f $h.Rule, $h.File, $h.Line)
    }
}
Write-Output ("PUBLIC_SAFETY = " + $(if ($hits.Count -eq 0) { 'OK' } else { 'FAIL' }) + " scanned=" + $scanned + " fails=" + $hits.Count + " private_rules=" + $privateCount)
exit $(if ($hits.Count -eq 0) { 0 } else { 1 })
