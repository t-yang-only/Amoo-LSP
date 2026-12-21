param(
    [string]$Schema = ""
)

# McpClient 形状测试：编译 harness 替身 + 真实 McpClient，喂真实 schema 跑 JSON-RPC 帧序列。
$ErrorActionPreference = "Stop"
$root = $PSScriptRoot
$mod = Split-Path $root -Parent
if (-not $Schema) { $Schema = Join-Path $mod "tools\ability-mcp-tools.json" }
$jdkBin = if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\javac.exe"))) { Join-Path $env:JAVA_HOME "bin" } else {
    $c = Get-Command javac -ErrorAction SilentlyContinue
    if ($c) { Split-Path $c.Source -Parent } else { (Get-ChildItem "C:\Program Files\Microsoft" -Directory -Filter "jdk-*" -ErrorAction SilentlyContinue | Sort-Object Name -Descending | Select-Object -First 1 | ForEach-Object { Join-Path $_.FullName "bin" }) }
}
$javac = Join-Path $jdkBin "javac.exe"
$java = Join-Path $jdkBin "java.exe"
foreach ($f in @($javac, $java)) { if (-not (Test-Path $f)) { Write-Output ("TOOL_MISSING " + $f); exit 2 } }
$client = Join-Path $mod "src\com\lead\amoo\McpClient.java"
if (-not (Test-Path $client)) { Write-Output "CLIENT_MISSING"; exit 2 }
if (-not (Test-Path $Schema)) { Write-Output ("SCHEMA_MISSING " + $Schema); exit 2 }

$work = Join-Path $env:TEMP "amoo_mcp_shape"
if (Test-Path $work) { Remove-Item $work -Recurse -Force }
New-Item -ItemType Directory -Path $work -Force | Out-Null
# 只编译本次要用的两个文件：形状测试不该被 harness-chat 里其余的 ChatGate 相关类牵连
New-Item -ItemType Directory -Path (Join-Path $work "com\lead\amoo") -Force | Out-Null
Copy-Item -Path (Join-Path $root "src\com\lead\amoo\McpHarness.java") -Destination (Join-Path $work "com\lead\amoo\McpHarness.java") -Force
$dst = Join-Path $work "com\lead\amoo\McpClient.java"
[System.IO.File]::WriteAllText($dst, (Get-Content $client -Encoding UTF8 -Raw), (New-Object System.Text.UTF8Encoding($false)))

$classes = Join-Path $work "classes"
New-Item -ItemType Directory -Path $classes -Force | Out-Null
$files = Get-ChildItem -Path $work -Recurse -Filter *.java | ForEach-Object { $_.FullName }
$jlog = Join-Path $work "javac.log"
& $javac -nowarn -encoding UTF-8 --release 8 -d $classes $files *> $jlog
if ($LASTEXITCODE -ne 0) {
    Write-Output "COMPILE_FAIL"
    Get-Content $jlog -Encoding UTF8 | Select-Object -First 20
    exit 1
}

$rlog = Join-Path $work "run.log"
& $java -cp $classes com.lead.amoo.McpHarness $Schema *> $rlog
$rc = $LASTEXITCODE
Get-Content $rlog -Encoding UTF8 | ForEach-Object { Write-Output $_ }
$out = Get-Content $rlog -Encoding UTF8 -Raw
$m = [regex]::Match([string]$out, "RESULT pass=(\d+) fail=(\d+)")
if ($rc -eq 0 -and $m.Success -and [int]$m.Groups[2].Value -eq 0) {
    Write-Output ("MCP_SHAPE = OK pass=" + $m.Groups[1].Value)
    exit 0
}
Write-Output ("MCP_SHAPE = FAIL rc=" + $rc)
exit 1
