# APK 安装层不变量：zipalign 对齐、resources.arsc 不压缩、包身份与 SDK 下限。
# 只读；退出码 0 通过 / 1 不一致 / 2 缺工具或产物。
param(
    [string]$Apk = '',
    [string]$BuildTools = ''
)
$ErrorActionPreference = 'Stop'
$modRoot = Split-Path $PSScriptRoot -Parent
if (-not $Apk) { $Apk = Join-Path $modRoot 'build\AmooLsp.apk' }
function Find-BuildTools([string]$explicit) {
    if ($explicit -and (Test-Path $explicit)) { return $explicit }
    foreach ($sdk in @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT, (Join-Path $env:LOCALAPPDATA 'Android\Sdk'))) {
        if ($sdk -and (Test-Path (Join-Path $sdk 'build-tools'))) {
            $d = Get-ChildItem (Join-Path $sdk 'build-tools') -Directory | Sort-Object Name -Descending | Select-Object -First 1
            if ($d) { return $d.FullName }
        }
    }
    return ''
}
$bt = Find-BuildTools $BuildTools
if (-not $bt) { Write-Output 'BUILD_TOOLS_MISSING'; exit 2 }
$zipalign = Join-Path $bt 'zipalign.exe'
$aapt2 = Join-Path $bt 'aapt2.exe'
$baseline = Join-Path $PSScriptRoot 'baseline.json'
foreach ($f in @($Apk, $zipalign, $aapt2, $baseline)) {
    if (-not (Test-Path $f)) { Write-Output ('EVIDENCE_MISSING ' + $f); exit 2 }
}
$base = Get-Content $baseline -Raw -Encoding UTF8 | ConvertFrom-Json
$fails = 0
function Check([string]$name, [bool]$ok, [string]$detail) {
    if ($ok) { Write-Output ('PASS ' + $name) } else { $script:fails++; Write-Output ('FAIL ' + $name + '  ' + $detail) }
}

# 1) zipalign
$za = & $zipalign -c -v 4 $Apk 2>&1 | Out-String
Check 'zipalign' (($LASTEXITCODE -eq 0) -and $za.Contains('Verification successful')) 'zipalign 校验未通过'

# 2) resources.arsc 必须不压缩（Android 12+ 要求 stored + 对齐）
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::OpenRead($Apk)
try {
    $arsc = $zip.Entries | Where-Object { $_.FullName -eq 'resources.arsc' }
    $stored = $arsc -and ([int]$arsc.CompressedLength -eq [int]$arsc.Length)
    Check 'arsc_stored' ([bool]$stored) ('compressed=' + [int]$arsc.CompressedLength + ' raw=' + [int]$arsc.Length)
} finally { $zip.Dispose() }

# 3) 包身份与 SDk 下限（真源在 baseline.apk_package）
$badging = & $aapt2 dump badging $Apk 2>&1 | Out-String
$pkg = [regex]::Match($badging, "package: name='([^']+)'")
$ver = [regex]::Match($badging, "versionName='([^']+)'")
$min = [regex]::Match($badging, "minSdkVersion:'(\d+)'")
Check 'package_name' ($pkg.Success -and $pkg.Groups[1].Value -eq $base.apk_package.name) ('got=' + $pkg.Groups[1].Value + ' want=' + $base.apk_package.name)
Check 'version_name' ($ver.Success -and $ver.Groups[1].Value -eq $base.apk_package.version) ('got=' + $ver.Groups[1].Value + ' want=' + $base.apk_package.version)
Check 'min_sdk' ($min.Success -and ([int]$min.Groups[1].Value -ge [int]$base.apk_package.min_sdk)) ('got=' + $min.Groups[1].Value + ' want>=' + $base.apk_package.min_sdk)
Write-Output ('APK_PACKAGE = ' + $(if ($fails -eq 0) { 'OK' } else { 'FAIL' }) + ' checks=5 fails=' + $fails)
exit $(if ($fails -eq 0) { 0 } else { 1 })
