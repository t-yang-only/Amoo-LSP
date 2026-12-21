param(
    [int]$Port = 18081
)

# 启动 coze-shim.py，按客户端规则断言六个端点的形状与 SSE 内容，然后关掉服务。
$ErrorActionPreference = "Stop"
$py = ""
try {
    $resolved = (& python -c "import sys; print(sys.executable)" 2>$null | Select-Object -First 1)
    if ($resolved -and (Test-Path $resolved.Trim())) { $py = $resolved.Trim() }
} catch { }
if (-not $py) {
    $pyCmd = Get-Command python -ErrorAction SilentlyContinue
    if ($pyCmd) { $py = $pyCmd.Source }
}
$shim = Join-Path $PSScriptRoot "coze-shim.py"
if (-not (Test-Path $py)) { Write-Output "PYTHON_MISSING"; exit 2 }
if (-not (Test-Path $shim)) { Write-Output "SHIM_MISSING"; exit 2 }

$pass = 0; $fail = 0
function Check([string]$n, [bool]$c, [string]$d) {
    if ($c) { $script:pass++; Write-Output ("ASSERT " + $n + " PASS") }
    else { $script:fail++; Write-Output ("ASSERT " + $n + " FAIL  " + $d) }
}

$base = "http://127.0.0.1:$Port"
$log = Join-Path $env:TEMP ("coze-shim-" + $Port + ".log")
$proc = Start-Process -FilePath $py -ArgumentList @($shim, [string]$Port) -PassThru -RedirectStandardError $log -RedirectStandardOutput (Join-Path $env:TEMP ("coze-shim-" + $Port + ".out")) -NoNewWindow

$ready = $false
for ($i = 0; $i -lt 40; $i++) {
    Start-Sleep -Milliseconds 250
    try {
        $r = Invoke-WebRequest -Uri ($base + "/health") -TimeoutSec 2 -UseBasicParsing
        if ($r.StatusCode -eq 200) { $ready = $true; break }
    } catch { }
}
try {
    Check "server_boots" $ready ("health 未就绪；日志: " + (Get-Content $log -Encoding UTF8 -Raw -ErrorAction SilentlyContinue))

    if ($ready) {
        # 1) v3/chat：SSE 帧
        $body = '{"bot_id":"bot-local","user_id":"u1","stream":true,"additional_messages":[{"role":"user","content_type":"text","content":"hi"}]}'
        $sw = [System.Diagnostics.Stopwatch]::StartNew()
        $r = Invoke-WebRequest -Uri ($base + "/v3/chat") -Method Post -Body $body -ContentType "application/json" -TimeoutSec 10 -UseBasicParsing
        $sw.Stop()
        $te = [string]($r.Headers["Transfer-Encoding"])
        Check "chat_chunked" ($te -match "chunked") ("Transfer-Encoding=" + $te)
        Check "chat_stream_timing" ($sw.ElapsedMilliseconds -ge 250) ("elapsed=" + $sw.ElapsedMilliseconds + "ms")
        $ct = [string]($r.Headers["Content-Type"])
        Check "chat_content_type" ($ct -match "text/event-stream") ("Content-Type=" + $ct)
        $text = [string]$r.Content
        $names = [regex]::Matches($text, "event:\s*([a-z0-9._-]+)") | ForEach-Object { $_.Groups[1].Value }
        $known = @("conversation.chat.created","conversation.chat.in_progress","conversation.chat.requires_action","conversation.chat.completed","conversation.chat.failed","conversation.message.delta","conversation.message.completed")
        $unknown = @($names | Where-Object { $known -notcontains $_ })
        Check "chat_events_known" ($unknown.Count -eq 0) ("未知事件: " + ($unknown -join ","))
        Check "chat_event_seq" ($names.Count -eq 7 -and $names[0] -eq "conversation.chat.created" -and $names[6] -eq "conversation.chat.completed") ("names=" + ($names -join ","))
        $datas = [regex]::Matches($text, "data:\s*(\{.*?\})\s*$", "Multiline") | ForEach-Object { $_.Groups[1].Value }
        $jsonOk = $true
        foreach ($d in $datas) { try { $null = $d | ConvertFrom-Json } catch { $jsonOk = $false } }
        Check "chat_data_json" ($jsonOk -and $datas.Count -eq 7) ("count=" + $datas.Count)
        $delta = ""
        $completed = ""
        foreach ($d in $datas) {
            $o = $d | ConvertFrom-Json
            if ($o.type -eq "answer" -and $o.content) {
                if ($o.PSObject.Properties.Name -contains "content_type") { $completed = [string]$o.content }
                else { $delta += [string]$o.content }
            }
        }
        Check "chat_delta_concat" ($delta -eq "你好，我是本地 Coze 兼容端点。") ("concat=[" + $delta + "]")
        Check "chat_completed_matches" ($completed -eq $delta) ("completed=[" + $completed + "]")

        # 2) submit_tool_outputs
        $r2 = Invoke-WebRequest -Uri ($base + "/v3/chat/submit_tool_outputs") -Method Post -Body '{"conversation_id":"cv-local"}' -ContentType "application/json" -TimeoutSec 10 -UseBasicParsing
        $t2 = [string]$r2.Content
        Check "tool_outputs_sse" ([regex]::Matches($t2, "event:\s*conversation.chat.completed").Count -eq 1) ("未见到 chat.completed")

        # 3) conversation create
        $r3 = Invoke-WebRequest -Uri ($base + "/v1/conversation/create") -Method Post -Body '{}' -ContentType "application/json" -TimeoutSec 10 -UseBasicParsing
        $j3 = $r3.Content | ConvertFrom-Json
        Check "conversation_create" ([string]$j3.data.id -eq "cv-local") ("id=" + [string]$j3.data.id)

        # 4) bots
        $r4 = Invoke-WebRequest -Uri ($base + "/v1/bots/bot-local?is_published=true") -TimeoutSec 10 -UseBasicParsing
        $j4 = $r4.Content | ConvertFrom-Json
        Check "bot_detail" ([string]$j4.data.bot_id -eq "bot-local" -and [string]$j4.data.name.Length -gt 0) ("bot_id=" + [string]$j4.data.bot_id)

        # 5) feedback
        $r5 = Invoke-WebRequest -Uri ($base + "/v1/conversations/cv-local/messages/msg-1/feedback") -Method Post -Body '{"type":"like"}' -ContentType "application/json" -TimeoutSec 10 -UseBasicParsing
        Check "feedback_ok" (($r5.Content | ConvertFrom-Json).code -eq 0) ("body=" + [string]$r5.Content)

        # 6) upload（预期 501）
        try {
            $r6 = Invoke-WebRequest -Uri ($base + "/v1/files/upload") -Method Post -Body 'x' -ContentType "application/octet-stream" -TimeoutSec 10 -UseBasicParsing
            Check "upload_501" ($r6.StatusCode -eq 501) ("status=" + $r6.StatusCode)
        } catch {
            $code = $_.Exception.Response.StatusCode.value__
            Check "upload_501" ($code -eq 501) ("status=" + $code)
        }
    }
} finally {
    if ($proc -and -not $proc.HasExited) { Stop-Process -Id $proc.Id -Force -ErrorAction SilentlyContinue }
}

Write-Output ("COZE_SHIM pass=" + $pass + " fail=" + $fail)
if ($fail -gt 0) { exit 1 }
exit 0
