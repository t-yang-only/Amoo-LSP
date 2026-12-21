param(
    [string]$Fixture = (Join-Path $PSScriptRoot "coze-sse-fixture.txt")
)

# 契约测试：按客户端侧的规则（SSE event 名路由 + data.type 语义）解析 fixture，
# 断言事件集、增量拼接、完成态与顺序。fixture 本身是将来自建端点的输出模板。

$ErrorActionPreference = "Stop"
$pass = 0; $fail = 0
function Check([string]$n, [bool]$c, [string]$d) {
    if ($c) { $script:pass++; Write-Output ("ASSERT " + $n + " PASS") }
    else { $script:fail++; Write-Output ("ASSERT " + $n + " FAIL  " + $d) }
}

if (-not (Test-Path $Fixture)) { Write-Output "FIXTURE_MISSING"; exit 2 }

$known = @(
    "conversation.chat.created",
    "conversation.chat.in_progress",
    "conversation.chat.requires_action",
    "conversation.chat.completed",
    "conversation.chat.failed",
    "conversation.message.delta",
    "conversation.message.completed"
)

$raw = Get-Content $Fixture -Encoding UTF8
$events = @()
$curEvent = $null
$curData = @()
foreach ($line in $raw) {
    if ($line -match '^event:\s*(.+)$') {
        if ($curEvent -ne $null) {
            $events += @{ event = $curEvent; data = ($curData -join "`n") }
        }
        $curEvent = $Matches[1].Trim()
        $curData = @()
        continue
    }
    if ($line -match '^data:\s*(.*)$') { $curData += $Matches[1]; continue }
    if ($line.Trim().Length -eq 0 -and $curEvent -ne $null) {
        $events += @{ event = $curEvent; data = ($curData -join "`n") }
        $curEvent = $null
        $curData = @()
    }
}
if ($curEvent -ne $null) { $events += @{ event = $curEvent; data = ($curData -join "`n") } }

Check "events_parsed" ($events.Count -eq 7) ("count=" + $events.Count)

$bad = @()
foreach ($e in $events) { if ($known -notcontains $e.event) { $bad += $e.event } }
Check "events_known" ($bad.Count -eq 0) ("未知事件: " + ($bad -join ","))

$badJson = @()
foreach ($e in $events) {
    try { $null = $e.data | ConvertFrom-Json } catch { $badJson += $e.event }
}
Check "data_json_valid" ($badJson.Count -eq 0) ("坏 JSON: " + ($badJson -join ","))

Check "first_is_created" ($events[0].event -eq "conversation.chat.created") ("first=" + $events[0].event)
Check "last_is_chat_completed" ($events[-1].event -eq "conversation.chat.completed") ("last=" + $events[-1].event)

$answerType = 0
$deltaText = ""
$completedText = ""
foreach ($e in $events) {
    $o = $e.data | ConvertFrom-Json
    if ($e.event -eq "conversation.message.delta") {
        if ($o.PSObject.Properties.Name -contains "type" -and $o.type -eq "answer") { $answerType++ }
        $deltaText += [string]$o.content
    }
    if ($e.event -eq "conversation.message.completed") { $completedText = [string]$o.content }
}

Check "delta_all_answer" ($answerType -eq 3) ("answer 增量条数=" + $answerType)
Check "delta_concat" ($deltaText -eq "你好，我是本地 Coze 兼容端点。") ("concat=[" + $deltaText + "]")
Check "completed_matches" ($completedText -eq $deltaText) ("completed=[" + $completedText + "]")

# require_action 形态（工具回调）只做形状说明：fixture 不含，断言类型存在即可
Check "known_covers_tools" (($known -contains "conversation.chat.requires_action") -and ($known -contains "conversation.chat.failed")) "known 列表缺少工具/失败事件"

Write-Output ("COZE_SSE pass=" + $pass + " fail=" + $fail)
if ($fail -gt 0) { exit 1 }
exit 0
