# MCP schema 守卫 v3：按工具逐项校验参数键与值形态（可替换路径、可自检）。
param(
    [string]$JsonPath = '',
    [string]$DemoPath = '',
    [string]$ArgsPath = '',
    [string]$DocPath = '',
    [switch]$SelfTest
)
$ErrorActionPreference = 'Stop'
$modRoot = Split-Path $PSScriptRoot -Parent
if (-not $JsonPath) { $JsonPath = Join-Path $PSScriptRoot 'ability-mcp-tools.json' }
if (-not $DemoPath) { $DemoPath = Join-Path $modRoot 'src\com\lead\amoo\McpDemo.java' }
if (-not $ArgsPath) { $ArgsPath = Join-Path $modRoot 'src\com\lead\amoo\McpArgs.java' }
if (-not $DocPath) {
    $localDoc = Join-Path $modRoot 'docs\MCP-CONTRACT.md'
    $legacyDoc = Join-Path (Split-Path (Split-Path $modRoot -Parent) -Parent) 'docs\AMOO-方案-虚拟屏_安装_API.md'
    $DocPath = if (Test-Path $localDoc) { $localDoc } else { $legacyDoc }
}

function Run-Guard([string]$jsonPath, [string]$demoPath, [string]$argsPath, [string]$docPath) {
    foreach ($f in @($jsonPath, $demoPath, $argsPath, $docPath)) {
        if (-not (Test-Path $f)) { Write-Output ("EVIDENCE_MISSING " + $f); return 2 }
    }
    $script:fails = 0
    function Check([string]$name, [bool]$ok, [string]$detail) {
        if ($ok) { Write-Output ("PASS " + $name) }
        else { $script:fails++; Write-Output ("FAIL " + $name + "  " + $detail) }
    }
    $tools = Get-Content $jsonPath -Raw -Encoding UTF8 | ConvertFrom-Json
    Check 'tool_count' ($tools.Count -eq 19) ("count=" + $tools.Count)

    $schemaNames = @{}
    $toolProps = @{}
    $allowedTypes = @('string', 'boolean', 'integer', 'number', 'array', 'object')
    foreach ($t in $tools) {
        $schemaNames[$t.name] = $true
        $is = $t.inputSchema
        if (-not $is -or $is.type -ne 'object') { Check ("schema_object:" + $t.name) $false ("type=" + $is.type) }
        $props = @($is.properties.PSObject.Properties.Name)
        $toolProps[$t.name] = $props
        foreach ($p in $props) {
            $pt = $is.properties.$p.type
            Check ("prop_type:" + $t.name + "." + $p) ($allowedTypes -contains $pt) ("type=" + $pt)
        }
        foreach ($r in @($is.required)) {
            if ($r -and -not ($props -contains $r)) { Check ("required_not_in_props:" + $t.name) $false ("missing=" + $r) }
        }
        if ($props.Count -eq 0) { Check ("has_props:" + $t.name) $false 'empty properties' }
    }

    # 模块实际调用：tool -> Args 方法
    $demoText = Get-Content $demoPath -Raw -Encoding UTF8
    $pairs = [regex]::Matches($demoText, 'call\("(mdi_[a-z_]+)"\s*,\s*McpArgs\.(\w+)\(')
    $calls = @()
    foreach ($mm in $pairs) {
        $calls += [pscustomobject]@{ Tool = $mm.Groups[1].Value; Method = $mm.Groups[2].Value }
    }
    Check 'call_sites_parsed' ($calls.Count -ge 3) ('calls=' + $calls.Count)

    # McpArgs 每个方法产出的键
    $argsText = Get-Content $argsPath -Raw -Encoding UTF8
    $methodKeys = @{}
    $methodBodies = @{}
    foreach ($mm in [regex]::Matches($argsText, 'static String (\w+)\s*\([^)]*\)\s*\{([\s\S]*?)\n    \}')) {
        $name = $mm.Groups[1].Value
        $body = $mm.Groups[2].Value
        $methodBodies[$name] = $body
        $methodKeys[$name] = @([regex]::Matches($body, '\\"([A-Za-z_]+)\\"\s*:') | ForEach-Object { $_.Groups[1].Value } | Sort-Object -Unique)
    }
    Check 'args_methods_parsed' ($methodBodies.Count -ge 3) ('methods=' + $methodBodies.Count)

    foreach ($c in $calls) {
        Check ("used_tool_in_schema:" + $c.Tool) ($schemaNames.ContainsKey($c.Tool)) 'not in schema'
        if (-not $methodKeys.ContainsKey($c.Method)) { Check ("args_method_known:" + $c.Method) $false 'unknown method'; continue }
        $keys = $methodKeys[$c.Method]
        foreach ($k in $keys) {
            Check ("per_tool_key:" + $c.Tool + "." + $k) ($toolProps[$c.Tool] -contains $k) ('keys=' + ($keys -join ','))
        }
        foreach ($r in @($tools | Where-Object { $_.name -eq $c.Tool } | ForEach-Object { $_.inputSchema.required })) {
            if ($r) { Check ("required_key_present:" + $c.Tool + "." + $r) ($keys -contains $r) ('keys=' + ($keys -join ',')) }
        }
        # 值形态：布尔键必须是 true/false 字面量；字符串键必须带引号
        foreach ($k in $keys) {
            $body = $methodBodies[$c.Method]
            $isBool = [regex]::IsMatch($body, '\\"' + [regex]::Escape($k) + '\\"\s*:\s*(true|false)')
            $isStr = [regex]::IsMatch($body, '\\"' + [regex]::Escape($k) + '\\"\s*:\s*\\"')
            if ($k -eq 'reuse') { Check ("value_bool:" + $c.Tool + "." + $k) $isBool 'reuse 不是布尔字面量' }
            elseif ($k -eq 'packageName' -or $k -eq 'taskName') { Check ("value_string:" + $c.Tool + "." + $k) $isStr '应为带引号字符串' }
        }
    }

    $docText = Get-Content $docPath -Raw -Encoding UTF8
    $docNames = [regex]::Matches($docText, 'mdi_[a-z_]+') | ForEach-Object { $_.Value } | Sort-Object -Unique
    Check 'doc_tool_names_known' (($docNames | Where-Object { -not $schemaNames.ContainsKey($_) }).Count -eq 0) ('doc names=' + $docNames.Count)
    Check 'doc_has_all_19' ($docNames.Count -ge 19) ('doc names=' + $docNames.Count)

    Write-Output ("MCP_SCHEMA_GUARD = " + $(if ($script:fails -eq 0) { 'OK' } else { 'FAIL' }) + " fails=" + $script:fails)
    return $(if ($script:fails -eq 0) { 0 } else { 1 })
}

if ($SelfTest) {
    $tmp = Join-Path $env:TEMP 'msg3_selftest'
    if (Test-Path $tmp) { Remove-Item $tmp -Recurse -Force }
    New-Item -ItemType Directory -Path $tmp -Force | Out-Null
    $badJson = Join-Path $tmp 'tools.json'
    $badDemo = Join-Path $tmp 'demo.java'
    $badArgs = Join-Path $tmp 'args.java'
    $badDoc = Join-Path $tmp 'doc.md'
    @'
[{"name":"mdi_only","description":"d","inputSchema":{"type":"object","properties":{"a":{"type":"string"}},"required":["b"]}}]
'@ | Set-Content $badJson -Encoding UTF8
    'call("mdi_not_in_schema", McpArgs.taskCreate("x"));' | Set-Content $badDemo -Encoding UTF8
    @'
final class McpArgs {
    static String taskCreate(String name) {
        return "{\"taskName\":\"" + name + "\",\"reuse\":true,\"bogus\":1}";
    }
}
'@ | Set-Content $badArgs -Encoding UTF8
    'no tools here' | Set-Content $badDoc -Encoding UTF8
    $out = & powershell -NoProfile -ExecutionPolicy Bypass -File $PSCommandPath -JsonPath $badJson -DemoPath $badDemo -ArgsPath $badArgs -DocPath $badDoc 2>&1 | Out-String
    $rc = $LASTEXITCODE
    Remove-Item $tmp -Recurse -Force
    $need = @('FAIL tool_count', 'FAIL required_not_in_props', 'FAIL used_tool_in_schema', 'FAIL per_tool_key', 'FAIL doc_has_all_19')
    $hits = 0
    foreach ($n in $need) { if ($out -like ('*' + $n + '*')) { $hits++ } }
    if ($rc -eq 1 -and $hits -eq $need.Count) { Write-Output ('MCP_SCHEMA_SELFTEST = OK mutations=5 detected=' + $hits); exit 0 }
    Write-Output ('MCP_SCHEMA_SELFTEST = FAIL rc=' + $rc + ' hits=' + $hits)
    exit 1
}

$out = @(Run-Guard $JsonPath $DemoPath $ArgsPath $DocPath)
$rc = [int]$out[-1]
if ($out.Count -gt 1) { $out[0..($out.Count - 2)] | ForEach-Object { Write-Output $_ } }
exit $rc
