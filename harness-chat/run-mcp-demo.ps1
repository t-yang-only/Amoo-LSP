$ErrorActionPreference = "Stop"

# McpAbility 会话层测试：只编译所需源集（真实 McpClient/McpAbility + AIDL 替身 + android 替身）。
$root = $PSScriptRoot
$mod = Split-Path $root -Parent
$jdkBin = if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\javac.exe"))) { Join-Path $env:JAVA_HOME "bin" } else {
    $c = Get-Command javac -ErrorAction SilentlyContinue
    if ($c) { Split-Path $c.Source -Parent } else { (Get-ChildItem "C:\Program Files\Microsoft" -Directory -Filter "jdk-*" -ErrorAction SilentlyContinue | Sort-Object Name -Descending | Select-Object -First 1 | ForEach-Object { Join-Path $_.FullName "bin" }) }
}
$javac = Join-Path $jdkBin "javac.exe"
$java = Join-Path $jdkBin "java.exe"
foreach ($f in @($javac, $java)) { if (-not (Test-Path $f)) { Write-Output ("TOOL_MISSING " + $f); exit 2 } }

$work = Join-Path $env:TEMP "amoo_mcp_demo"
if (Test-Path $work) { Remove-Item $work -Recurse -Force }
New-Item -ItemType Directory -Path $work -Force | Out-Null

$real = @("McpClient.java", "McpAbility.java", "McpArgs.java", "McpDemo.java") | ForEach-Object { Join-Path $mod ("src\com\lead\amoo\" + $_) }
$harness = @(
    "com\lead\amoo\Hook.java", "com\lead\amoo\HookBridge.java", "com\lead\amoo\Store.java", "com\lead\amoo\McpDemoHarness.java",
    "android\content\Context.java", "android\content\ComponentName.java",
    "android\content\Intent.java", "android\content\ServiceConnection.java",
    "android\os\IBinder.java", "android\os\Binder.java", "android\os\Parcel.java",
    "android\os\IllegalSecurityException.java",
    "com\stepos\mcp\sdk\IMCPBinderService.java", "com\stepos\mcp\sdk\IMCPBinderCallback.java", "com\stepos\mcp\sdk\EchoMcpService.java",
    "org\json\JSONObject.java", "android\content\SharedPreferences.java"
) | ForEach-Object { Join-Path $root ("src\" + $_) }

foreach ($f in ($real + $harness)) {
    if (-not (Test-Path $f)) { Write-Output ("SOURCE_MISSING " + $f); exit 2 }
    $rel = $f
    foreach ($base in @((Join-Path $mod "src"), (Join-Path $root "src"))) {
        if ($f.StartsWith($base)) { $rel = $f.Substring($base.Length).TrimStart('\') }
    }
    $dst = Join-Path $work $rel
    New-Item -ItemType Directory -Path (Split-Path $dst -Parent) -Force | Out-Null
    [System.IO.File]::WriteAllText($dst, (Get-Content $f -Encoding UTF8 -Raw), (New-Object System.Text.UTF8Encoding($false)))
}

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
$schemaPath = Join-Path $mod "tools\ability-mcp-tools.json"
& $java -cp $classes com.lead.amoo.McpDemoHarness $schemaPath *> $rlog
$rc = $LASTEXITCODE
Get-Content $rlog -Encoding UTF8 | ForEach-Object { Write-Output $_ }
$out = Get-Content $rlog -Encoding UTF8 -Raw
$m = [regex]::Match([string]$out, "RESULT pass=(\d+) fail=(\d+)")
if ($rc -eq 0 -and $m.Success -and [int]$m.Groups[2].Value -eq 0) {
    Write-Output ("MCP_DEMO = OK pass=" + $m.Groups[1].Value)
    exit 0
}
Write-Output ("MCP_DEMO = FAIL rc=" + $rc)
exit 1
