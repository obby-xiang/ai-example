<#
.SYNOPSIS
  B23L1 双实例 harness（8081 / 8082 共享同一 Redis + 桩上游 18399）：新会话协议迁移版。

.DESCRIPTION
  只交付、不自动运行：脚本自己负责"起 / 等 / 收"，但**本批施工不执行它**——
  运行归核验阶段（核验者显式调用，并自行承担端口占用）。

  形态（设计稿 §5.2）：
    · 桩上游  scripts/ci/stub-upstream.mjs（18399，零密钥确定性）
    · 实例 A   java -jar config-mgr.jar --server.port=8081（独立 H2 文件，避免文件锁冲突）
    · 实例 B   java -jar config-mgr.jar --server.port=8082（同上）
    · 两者共享 spring.data.redis.*：会话事件 Stream（ai:v1:{c:<cid>}:events）、会话快照、
      会话槽 run 键族（{c:<cid>}:<runId>）与续跑租约都在 Redis 上。

  新协议口径：
    · 实时/重挂统一走 GET /api/ai/conversations/{cid}/stream?cursor=…（ConversationDelta：
      kind/eventSeq/version/runId/payload，响应头 X-High-Seq）；回放走
      GET /api/ai/conversations/{cid}/events?cursor=…（ReplayPage），快照走
      GET /api/ai/conversations/{cid}/snapshot（activeRunId/runStatus/pendingCards/coveredSeq）。
    · 确认统一走 v2 POST /api/ai/confirm：{conversationId,runId,cardId,decision,expectedVersion,reason}；
      响应 {outcome,code,conversationId,runId,newRunId,cardId,cardStatus}，APPROVED=202，
      REJECTED/CANCELLED/ALREADY_SETTLED=200，VERSION_MISMATCH/STALE_CARD/CLAIM_HELD=409。
    · 前端工具 claim/result 走 /api/ai/frontend-tool-claim 与 /api/ai/frontend-tool-result。

  用例面（默认 = 原批①②③迁移七条 + 取消 + 前端工具）：
    · reattach-full-replay   一轮在 A 跑完，B 侧从 cursor=0 全量回放得到同序连续 eventSeq
    · reattach-diff          B 侧用 cursor=$cut 只拿到差量，不重不漏
    · suspend-reattach-wake  A 挂起 → B 侧挂会话流 cursor=coveredSeq → 在 A 确认 v2 → 新 run 终态扇出到 B
    · suspend-decision       A 挂起 → 决策打 B → 续跑只发生一次，双实例都能重挂到终态
    · resource-lock          同 task 双 start_export 竞态：恰一个执行、恰一个 blocked/RESOURCE_LOCKED
                              未开 -SharedDb 时走 H3 确定性预置锁变体（不依赖共享 H2）
    · idempotency            同一卡二次决策 → ALREADY_SETTLED（200，或并发期 CLAIM_HELD/VERSION_MISMATCH），台账/执行仍恰一次
    · instance-kill          A 挂起后杀真 A → 决策打 B → 新会话流终态 + 台账/零重复证据
    · cancel-versioned       确认 v2 CANCEL：200 CANCELLED、终态落会话流、快照收敛、零执行
    · frontend-claim-result  前端工具请求 → claim（WON/LOST/STALE 契约分支）→ result 回灌 →
                              重复回灌 409 DUPLICATE → 会话流终态恰一次

  非默认可选用例（显式 -Cases 指定）：
    · suspend-decision-concurrent  同一 runId/cardId/expectedVersion 双路并发确认（恰一胜）
    · lease-scripts                新键族/事件流/meta.eventSeq/req 位/确认 v2 版本冲突/fence+RELEASE；
                                   会 kill instance-a，须排在最后或单独跑
    · controlled-rollout           受控生命周期编排：启动/优雅关闭/崩溃接管/滚动替换/扩缩容/配置金丝雀/回滚，
                                   每阶段写结构化证据到 $ArtifactDir/controlled-rollout-evidence.json；
                                   需 -SharedDb 且仅操作本脚本启动的隔离 PID。
                                   真实旧版本回滚必须同时显式提供 -OldJar 与 -OldJarSha256；
                                   仅当前 jar 时 rollback 阶段明确为 NOT_RUN，整个用例不计 PASS。

.PARAMETER SharedDb
  两实例共享同一 H2 文件（绝对路径 + AUTO_SERVER=TRUE + DB_CLOSE_DELAY=-1）：
  批③ resource-lock 的跨实例变体要求任务在两库都可见（L-12 边界）。
  未开时 resource-lock 走 H3 预置锁变体，仍可验证 blocked/RESOURCE_LOCKED。
  SharedDb 启动失败（H2 共享不可行）会直接 FAIL 并点名该边界，不回退到假绿。

.PARAMETER NoStart
  不自起服务：只用已就绪的 8081/8082（脚本仍做健康等待，不达标即整棒 FAIL）。

.PARAMETER KeepAlive
  用例跑完不杀进程（默认会收掉本脚本起来的全部子进程）。

.PARAMETER Cases
  逗号分隔的用例名；缺省会杀 A 的 instance-kill 排在最后。controlled-rollout 需显式指定且依赖 -SharedDb。

.PARAMETER WakeReadyTimeoutSec
  B 侧重挂长连接的"订阅就绪"等待上限（秒，默认 30）：后台作业建立连接后写哨兵
  `wake-B.ready.<runId>`，主线程轮询哨兵而不是硬等；超时判 FAIL（B 侧 SSE 订阅未就绪）。

.PARAMETER KillTakeoverTimeoutSec
  instance-kill / lease-scripts 里"杀 A 后 B 确认 v2 接管并等到新 run 终态"的预算（秒，默认 90）。

.PARAMETER OldJar
  controlled-rollout 真实回滚阶段要启动的旧版本 jar 路径；未提供时 rollback 阶段记录 NOT_RUN 且不计 PASS。

.PARAMETER OldJarSha256
  旧版本 jar 的期望 SHA-256（与 -OldJar 成对必填）；启动前校验实际哈希完全一致。

.EXAMPLE
  powershell.exe -NoProfile -ExecutionPolicy Bypass -File scripts/b23l1-dual-instance.ps1 `
      -Jar backend/target/config-mgr.jar -ArtifactDir backend/target/b23l1-artifacts
#>
[CmdletBinding()]
param(
    [string]$RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path,
    [string]$Jar = 'backend/target/config-mgr.jar',
    [int]$PortA = 8081,
    [int]$PortB = 8082,
    [int]$PortC = 8083,
    [int]$PortD = 8084,
    [int]$StubPort = 18399,
    [string]$RedisHost = '127.0.0.1',
    [int]$RedisPort = 6379,
    [string]$ArtifactDir = '',
    [string]$Cases = 'reattach-full-replay,reattach-diff,suspend-reattach-wake,suspend-decision,resource-lock,idempotency,cancel-versioned,frontend-claim-result,instance-kill',
    [int]$HealthTimeoutSec = 120,
    [int]$WakeReadyTimeoutSec = 30,
    [int]$KillTakeoverTimeoutSec = 90,
    [int]$GracefulShutdownTimeoutSec = 25,
    [string]$OldJar = '',
    [string]$OldJarSha256 = '',
    # 批③：两实例共享同一 H2 文件（AUTO_SERVER=TRUE），用于跨实例同 taskId 的资源锁用例。
    # 关（默认）时 resource-lock 走"确定性预置锁（H3）"变体，不依赖共享库。
    [switch]$SharedDb,
    [switch]$NoStart,
    [switch]$KeepAlive
)

$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
Add-Type -AssemblyName System.Net.Http

$RepoRoot = (Resolve-Path $RepoRoot).Path
if ([string]::IsNullOrWhiteSpace($ArtifactDir)) {
    $ArtifactDir = Join-Path $RepoRoot 'backend/target/b23l1-artifacts'
}
New-Item -ItemType Directory -Force -Path $ArtifactDir | Out-Null
# 统一成绝对路径：Start-Job 子进程的当前目录不是调用方目录（本机实测 = 用户文档目录），
# 相对路径的哨兵会被写到别处，且作业内 Set-Content 失败默认不终止 ⇒ 主线程只看到超时。
$ArtifactDir = (Resolve-Path -LiteralPath $ArtifactDir).Path
$BaseA = "http://127.0.0.1:$PortA"
$BaseB = "http://127.0.0.1:$PortB"
$StubBase = "http://127.0.0.1:$StubPort"

$script:passed = 0
$script:failed = 0
$script:skipped = 0
$script:children = New-Object System.Collections.ArrayList
$script:childrenCleaned = $false
$script:frameSamples = New-Object System.Collections.ArrayList
$script:http = New-Object System.Net.Http.HttpClient
$script:http.Timeout = [TimeSpan]::FromMinutes(3)

# ── 身份（租户/用户）：AI 对话数据面每个请求都带 X-Tenant-Id / X-User-Id ──────────
# 与后端 TenantIdentityFilter 同一分界：/api/ai 下的**对话数据面**缺头即 400；排除面只有
#   · 精确路径 health / tools / tenants（子路径不排除）
#   · 模型配置子树 providers / models / settings
# 会话快照/会话流/events/confirm/frontend-tool-* 均在数据面内（缺头 400），本脚本统一加身份头。
# 业务数据（/api/tasks、select-defs…）与模型配置**不做租户隔离**，本脚本也不给它们加身份头。
$script:AiTenantId = 1
$script:AiUserId = 101
$script:AiExcludedExactPaths = @('/api/ai/health', '/api/ai/tools', '/api/ai/tenants')
$script:AiConfigSubtrees = @('/api/ai/providers', '/api/ai/models', '/api/ai/settings')

function Test-AiDataPath([string]$path) {
    if ([string]::IsNullOrWhiteSpace($path)) { return $false }
    $p = $path.Split('?')[0]
    if ($p.Length -gt 1 -and $p.EndsWith('/')) { $p = $p.Substring(0, $p.Length - 1) }
    if (-not ($p -eq '/api/ai' -or $p.StartsWith('/api/ai/'))) { return $false }
    if ($script:AiExcludedExactPaths -contains $p) { return $false }
    foreach ($sub in $script:AiConfigSubtrees) {
        if ($p -eq $sub -or $p.StartsWith($sub + '/')) { return $false }
    }
    return $true
}

# 新协议：runId 自描述 `<conversationId>.<canonical-lowercase-uuid>`，会话槽 tag = `{c:<escaped-cid>}`。
# run 级键 = `<prefix>{c:<escaped-cid>}:<runId>`；会话事实/事件键 = `ai:v1:{c:<escaped-cid>}:...`。
# 转义与后端 SessionKeyCodec 一致：%→%25、{→%7B、}→%7D（顺序不可反）。
function Get-EscapedConversationId([string]$conversationId) {
    return $conversationId.Replace('%', '%25').Replace('{', '%7B').Replace('}', '%7D')
}

function Get-ConversationIdFromRunId([string]$runId) {
    $idx = $runId.LastIndexOf('.')
    if ($idx -le 0) { throw "runId 不是自描述形态 <conversationId>.<uuid>：$runId" }
    return $runId.Substring(0, $idx)
}

function Get-SessionTag([string]$conversationId) {
    return '{c:' + (Get-EscapedConversationId $conversationId) + '}'
}

function Get-SessionKeyBase([string]$conversationId) {
    return 'ai:v1:' + (Get-SessionTag $conversationId)
}

function Get-RunTag([string]$runId) {
    $cid = Get-ConversationIdFromRunId $runId
    return (Get-SessionTag $cid) + ':' + $runId
}

function Add-AiIdentityHeaders($req) {
    if (-not (Test-AiDataPath $req.RequestUri.AbsolutePath)) { return $req }
    $req.Headers.TryAddWithoutValidation('X-Tenant-Id', [string]$script:AiTenantId) | Out-Null
    $req.Headers.TryAddWithoutValidation('X-User-Id', [string]$script:AiUserId) | Out-Null
    return $req
}

# 会话号只由后端发（POST /api/ai/session）；读取字符串字段 data.sessionId（十进制字符串）。
# 不得本地造号：多实例/同毫秒唯一性与会话归属只有后端能保证。线上字段已是字符串，
# 正常 JSON 解析即可（不会被读成丢精度的 number）。
function Get-SessionId([string]$json) {
    if (-not $json) { return $null }
    try { $body = ConvertFrom-Json -InputObject $json } catch { return $null }
    $sid = $body.data.sessionId
    if ($sid -isnot [string]) { return $null }
    return $sid
}

# 会话号判据：十进制正整数且不超过 long 上限（`[long]::TryParse` 溢出即 false）。
# **不按位数**：当前发号器 = 13 位毫秒时间戳；"未超出 2^53 / 不足 16 位"这类断言会误拒它。
function Test-SessionId([string]$sid) {
    if ($sid -notmatch '^[0-9]+$') { return $false }
    $value = [long]0
    if (-not [long]::TryParse($sid, [ref]$value)) { return $false }
    return ($value -gt 0)
}

function New-AiSession($base, $tag) {
    $req = New-Object System.Net.Http.HttpRequestMessage([System.Net.Http.HttpMethod]::Post, ($base + '/api/ai/session'))
    Add-AiIdentityHeaders $req | Out-Null
    $resp = $script:http.SendAsync($req).Result
    if ($null -eq $resp) { throw "POST /api/ai/session（$tag）未取得响应（$base 不可达？）" }
    $text = $resp.Content.ReadAsStringAsync().Result
    if (-not $resp.IsSuccessStatusCode) { throw "POST /api/ai/session（$tag）=> HTTP $([int]$resp.StatusCode) $text" }
    $sid = Get-SessionId $text
    if (-not $sid) { throw "POST /api/ai/session（$tag）响应缺字符串 data.sessionId：$text" }
    if (-not (Test-SessionId $sid)) { throw "sessionId（$tag）= $sid 不是十进制正整数或超出 long 范围" }
    return $sid
}

function Say($msg) { Write-Host $msg }
function Ok($name) { $script:passed++; Write-Host ("  [PASS] " + $name) -ForegroundColor Green }
function No($name, $why) { $script:failed++; Write-Host ("  [FAIL] " + $name + " => " + $why) -ForegroundColor Red }
function Skip($name, $why) { $script:skipped++; Write-Host ("  [SKIP] " + $name + " => " + $why) -ForegroundColor Yellow }

# ── 进程管理（只动本脚本自己起的子进程） ─────────────────────────────────────

# 起进程前先确认端口空闲：否则"旧的、健康的实例"占着端口时，新 java 绑定失败但健康检查照样通过 ⇒ 假绿。
function Assert-PortFree($port, $what) {
    $client = New-Object System.Net.Sockets.TcpClient
    try {
        $task = $client.ConnectAsync('127.0.0.1', $port)
        if ($task.Wait(300) -and $client.Connected) {
            throw "$what 端口 $port 已被占用（拒绝在既有实例上产出假绿证据）"
        }
    } catch [System.Net.Sockets.SocketException] {
        return
    } catch [System.AggregateException] {
        return
    } finally {
        $client.Close()
    }
}

# 共享 Redis 是双实例的前提（会话事件 Stream / 会话快照 / 会话槽 run 键族 / 续跑租约都在 Redis 上）。
# harness 不自起 Redis：不可达就早 FAIL，而不是让两个实例各空转 120s 后报"实例未就绪"的误导文案。
function Assert-RedisReachable($hostName, $port) {
    $client = New-Object System.Net.Sockets.TcpClient
    $ok = $false
    try {
        $ok = $client.ConnectAsync($hostName, $port).Wait(1000) -and $client.Connected
    } catch {
        $ok = $false
    } finally {
        $client.Close()
    }
    if (-not $ok) {
        throw "Redis 不可达（${hostName}:${port}），harness 需要共享 Redis，请先启动"
    }
}

function Start-Child($name, $exe, $arguments, $workDir, [hashtable]$env) {
    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = $exe
    $psi.Arguments = $arguments
    $psi.WorkingDirectory = $workDir
    $psi.UseShellExecute = $false
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    if ($env) { foreach ($k in $env.Keys) { $psi.EnvironmentVariables[$k] = [string]$env[$k] } }
    $log = Join-Path $ArtifactDir "$name.log"
    $proc = New-Object System.Diagnostics.Process
    $proc.StartInfo = $psi
    $proc.Start() | Out-Null
    $writer = New-Object System.IO.StreamWriter($log, $true, [System.Text.Encoding]::UTF8)
    $writer.AutoFlush = $true
    $outSub = Register-ObjectEvent -InputObject $proc -EventName OutputDataReceived -Action {
        if ($EventArgs.Data) { $Event.MessageData.WriteLine($EventArgs.Data) }
    } -MessageData $writer
    $errSub = Register-ObjectEvent -InputObject $proc -EventName ErrorDataReceived -Action {
        if ($EventArgs.Data) { $Event.MessageData.WriteLine($EventArgs.Data) }
    } -MessageData $writer
    $proc.BeginOutputReadLine()
    $proc.BeginErrorReadLine()
    $script:children.Add(@{
        name = $name; proc = $proc; log = $log; writer = $writer; outSub = $outSub; errSub = $errSub
    }) | Out-Null
    return $proc
}

# 单个子进程的资源回收（事件订阅 / 日志写入器 / Process 句柄）；不影响其它子进程。
function Remove-ChildResources($child) {
    foreach ($sub in @($child.outSub, $child.errSub)) {
        try {
            if ($null -ne $sub) { Unregister-Event -SourceIdentifier $sub.Name -ErrorAction Stop }
        } catch { }
        try {
            if ($null -ne $sub) { Remove-Job -Id $sub.Id -Force -ErrorAction Stop }
        } catch { }
    }
    try { if ($child.writer) { $child.writer.Dispose() } } catch { }
    try { if ($child.proc) { $child.proc.Dispose() } } catch { }
}

function Stop-Children {
    # 幂等：finally 与 Ctrl-C 处理可能先后进来，第二次直接返回，避免重复 Kill / 重复释放。
    if ($script:childrenCleaned) { return }
    $script:childrenCleaned = $true
    foreach ($child in $script:children) {
        try {
            if ($child.proc -and -not $child.proc.HasExited) {
                Say ("  收尾：停止 " + $child.name + "（pid " + $child.proc.Id + "）")
                # .NET Framework 的 Process 没有 Kill(bool) 重载（Kill($true) 只会抛 MethodException
                # 并被 catch 吞掉 ⇒ 子进程存活、端口不释放）；Windows 上用 taskkill /T 连子孙一起收。
                & taskkill.exe /PID $child.proc.Id /T /F 2>$null | Out-Null
            }
        } catch { }
        try {
            if ($child.proc -and -not $child.proc.HasExited) { $child.proc.Kill() }
        } catch { }
        Remove-ChildResources $child
    }
    $script:children.Clear()
}

function Find-Child($name) {
    foreach ($child in $script:children) {
        if ($child.name -eq $name) { return $child }
    }
    return $null
}

function Remove-ChildFromList($target) {
    $remaining = New-Object System.Collections.ArrayList
    foreach ($child in $script:children) {
        if (-not [object]::ReferenceEquals($child, $target)) { $remaining.Add($child) | Out-Null }
    }
    $script:children = $remaining
}

# 按 name 精确杀单个子进程（instance-kill / lease-scripts / crash-takeover 用）：
# 只动本脚本 Start-Child 记录在册的 PID，并比对活进程 StartTime（PID 复用时不误杀无关进程）；
# 杀完从列表移除，finally 不再二次杀。
function Stop-Child($name) {
    $target = Find-Child $name
    if ($null -eq $target) {
        throw "Stop-Child：未找到名为 $name 的子进程（-NoStart 或已被收掉）"
    }
    $proc = $target.proc
    $pidValue = $null
    try {
        if ($proc) { $pidValue = $proc.Id }
        if ($proc -and -not $proc.HasExited) {
            $live = Get-Process -Id $proc.Id -ErrorAction SilentlyContinue
            if ($null -eq $live) {
                Say ("  跳过 " + $name + "（pid " + $proc.Id + "）：进程已退出")
            } elseif ($live.StartTime -ne $proc.StartTime) {
                Say ("  跳过 " + $name + "（pid " + $proc.Id + "）：PID 已被复用，拒绝误杀")
            } else {
                Say ("  按名强杀 " + $name + "（pid " + $proc.Id + "）")
                & taskkill.exe /PID $proc.Id /T /F 2>$null | Out-Null
                try { if (-not $proc.HasExited) { $proc.Kill() } } catch { }
            }
        }
    } catch { }
    Remove-ChildResources $target
    Remove-ChildFromList $target
}

# 受控优雅关闭：只对本脚本启动并记录在册的 PID 发送不带 /F 的 taskkill（让 JVM 走正常关闭路径），
# 等待进程自行退出；超时说明优雅关闭未成立，抛错由 finally 收尾（绝不改杀其它进程或放任假绿）。
function Stop-ChildGraceful($name, [int]$timeoutSec = 0) {
    if ($timeoutSec -le 0) { $timeoutSec = $GracefulShutdownTimeoutSec }
    $script:lastGracefulFailure = $null
    $target = Find-Child $name
    if ($null -eq $target) { throw "Stop-ChildGraceful：未找到名为 $name 的子进程" }
    $proc = $target.proc
    $result = @{
        name = $name; pid = $null; startTime = $null; port = $null; instanceId = $null
        action = 'graceful-shutdown'; graceful = $false; forced = $false; exitCode = $null
        requestSent = $false; requestExitCode = $null; requestedAtMs = $null
        startedAtMs = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds(); endedAtMs = $null; waitedMs = $null
    }
    if ($null -eq $proc) { throw "Stop-ChildGraceful：$name 缺少已登记进程句柄" }
    $result.pid = $proc.Id
    try { $result.startTime = $proc.StartTime.ToString('o') } catch { }
    $alreadyExited = $false
    try { $alreadyExited = $proc.HasExited } catch { $alreadyExited = $true }
    if ($alreadyExited) {
        $existingExit = $null
        try { $existingExit = $proc.ExitCode } catch { $existingExit = $null }
        $result.exitCode = $existingExit
        $script:lastGracefulFailure = $result
        throw "Stop-ChildGraceful：$name（pid=$($proc.Id)）在调用前已退出（ExitCode=$existingExit）；拒绝记为 graceful=true"
    }
    $live = Get-Process -Id $proc.Id -ErrorAction SilentlyContinue
    if ($null -eq $live) {
        $existingExit = $null
        try { $existingExit = $proc.ExitCode } catch { $existingExit = $null }
        $result.exitCode = $existingExit
        $script:lastGracefulFailure = $result
        throw "Stop-ChildGraceful：$name（pid=$($proc.Id)）在调用前已退出（ExitCode=$existingExit）；拒绝记为 graceful=true"
    }
    if ($live.StartTime -ne $proc.StartTime) {
        throw "Stop-ChildGraceful：$name 的 PID $($proc.Id) 已被复用，拒绝操作"
    }
    Say ("  优雅关闭 " + $name + "（pid " + $proc.Id + "，不带 /F）")
    $taskkillExit = $null
    try {
        & taskkill.exe /PID $proc.Id 2>$null | Out-Null
        $taskkillExit = $LASTEXITCODE
    } catch {
        throw "Stop-ChildGraceful：$name（pid=$($proc.Id)）优雅关闭请求发送失败：$($_.Exception.Message)"
    }
    if ($null -eq $taskkillExit -or [int]$taskkillExit -ne 0) {
        $result.requestExitCode = $taskkillExit
        $script:lastGracefulFailure = $result
        throw "Stop-ChildGraceful：$name（pid=$($proc.Id)）优雅关闭请求返回 taskkill exit=$taskkillExit；未确认请求已送达，拒绝记为 graceful=true"
    }
    $result.requestSent = $true
    $result.requestExitCode = [int]$taskkillExit
    $result.requestedAtMs = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
    $deadline = (Get-Date).AddSeconds($timeoutSec)
    while ((Get-Date) -lt $deadline) {
        try { if ($proc.HasExited) { break } } catch { }
        Start-Sleep -Milliseconds 200
    }
    $exited = $false
    try { $exited = $proc.HasExited } catch { $exited = $false }
    $result.endedAtMs = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
    $result.waitedMs = [int64]($result.endedAtMs - $result.startedAtMs)
    if (-not $exited) {
        $script:lastGracefulFailure = $result
        throw ("优雅关闭超时：$name（pid=$($proc.Id)）在 $timeoutSec 秒内未自行退出；" +
            "拒绝把强杀冒充满优雅关闭")
    }
    $result.graceful = $true
    try { $result.exitCode = $proc.ExitCode } catch { }
    Remove-ChildResources $target
    Remove-ChildFromList $target
    return $result
}

# 起一个后端实例（SharedDb 时两条实例的 H2 URL 相同；A 先起、健康后再起 B，
# 让 H2 AUTO_SERVER 的服务端先就绪，降低"两边同时初始化抢文件锁"的失败率）。
function Start-Instance($pair, $jarPath, [string[]]$extraArgs = @()) {
    $runDir = Join-Path $ArtifactDir $pair.name
    New-Item -ItemType Directory -Force -Path $runDir | Out-Null
    # SharedDb 时 URL 可能含空格：整体加引号（ProcessStartInfo.Arguments 是单串，靠引号保住一个 argv）。
    $dsArg = if ($SharedDb) {
        '--spring.datasource.url="' + $sharedDbUrl + '"'
    } else {
        "--spring.datasource.url=jdbc:h2:file:./data/b23l1_$($pair.name);DB_CLOSE_DELAY=-1"
    }
    $argList = @(
        '-jar', "`"$jarPath`"",
        "--server.port=$($pair.port)",
        "--spring.data.redis.host=$RedisHost",
        "--spring.data.redis.port=$RedisPort",
        $dsArg,
        '--app.job.batch-size=10'
    )
    if ($null -ne $extraArgs -and $extraArgs.Count -gt 0) { $argList += $extraArgs }
    $javaArgs = $argList -join ' '
    $env = @{
        'AI_API_KEY' = 'b23l1-stub-placeholder'
        'AI_BASE_URL' = $StubBase
        'AI_MODEL' = 'ci-stub'
        'LOGGING_LEVEL_COM_EXAMPLE_CONFIGMGR' = 'DEBUG'
    }
    $proc = Start-Child $pair.name 'java' $javaArgs $runDir $env
    return $proc
}

# Ctrl-C：先收干净子进程再退出（130 = 128 + SIGINT），不让 java/node 变成孤儿进程。
$script:cancelHandler = [ConsoleCancelEventHandler]{
    param($sender, $e)
    $e.Cancel = $true
    try { Stop-Children } catch { }
    exit 130
}
[Console]::add_CancelKeyPress($script:cancelHandler)

function GetJson($base, $path) {
    $req = New-Object System.Net.Http.HttpRequestMessage([System.Net.Http.HttpMethod]::Get, ($base + $path))
    Add-AiIdentityHeaders $req | Out-Null
    $resp = $script:http.SendAsync($req).Result
    # .NET Framework 在连不上/被取消时 .Result 会回 $null（不抛）——显式报"不可达"，避免空值方法调用。
    if ($null -eq $resp) { throw "GET $path 未取得响应（$base 不可达？）" }
    $text = $resp.Content.ReadAsStringAsync().Result
    if (-not $resp.IsSuccessStatusCode) { throw "GET $path => HTTP $([int]$resp.StatusCode) $text" }
    return ($text | ConvertFrom-Json)
}

function PostJson($base, $path, $body) {
    $json = if ($body -is [string]) { $body } else { $body | ConvertTo-Json -Depth 20 -Compress }
    $content = New-Object System.Net.Http.StringContent($json, [System.Text.Encoding]::UTF8, 'application/json')
    $req = New-Object System.Net.Http.HttpRequestMessage([System.Net.Http.HttpMethod]::Post, ($base + $path))
    $req.Content = $content
    Add-AiIdentityHeaders $req | Out-Null
    $resp = $null
    try {
        $resp = $script:http.SendAsync($req).Result
        if ($null -eq $resp) { throw "POST $path 未取得响应（$base 不可达？）" }
        $text = $resp.Content.ReadAsStringAsync().Result
        return @{ status = [int]$resp.StatusCode; text = $text; ok = $resp.IsSuccessStatusCode }
    } finally {
        if ($resp) { $resp.Dispose() }
        $req.Dispose()
        $content.Dispose()
    }
}

function Wait-Health($base, $what) {
    $deadline = (Get-Date).AddSeconds($HealthTimeoutSec)
    while ((Get-Date) -lt $deadline) {
        try {
            $resp = $script:http.GetAsync($base + '/api/ai/health').Result
            $text = $resp.Content.ReadAsStringAsync().Result
            # /api/ai/health 是**扁平体**（AiController#health：available / redis 与 code/model 同级，
            # 没有 data 包装、也没有 ai 子对象）；AI 不可用时该端点返回 503 但体形不变。
            if (-not [string]::IsNullOrWhiteSpace($text) -and $text.TrimStart().StartsWith('{')) {
                $body = $text | ConvertFrom-Json
                $aiAvailable = [bool]$body.available
                $redisAvailable = [bool]$body.redis.available
                if ($aiAvailable -and $redisAvailable) {
                    Say ("  就绪：" + $what + "（" + $base + "）")
                    return
                }
                Say ("  等待 " + $what + "：HTTP " + [int]$resp.StatusCode + " ai.available=" + $aiAvailable + " redis.available=" + $redisAvailable)
            }
        } catch { }
        Start-Sleep -Milliseconds 800
    }
    throw "$what 在 $HealthTimeoutSec 秒内未就绪（$base/api/ai/health）"
}

# ── SSE 读取（帧原文落盘，返回帧数组） ────────────────────────────────────────
# 仅用于 /api/ai/chat 的旧帧路径（type/seq）；会话流必须走严格版 Read-ConversationSse。
function Read-Sse($base, $path, $bodyObj, [string[]]$stopOn, [int]$timeoutMs = 120000, [string]$tag = '') {
    $req = New-Object System.Net.Http.HttpRequestMessage
    $req.RequestUri = New-Object System.Uri($base + $path)
    if ($null -ne $bodyObj) {
        $req.Method = [System.Net.Http.HttpMethod]::Post
        $json = $bodyObj | ConvertTo-Json -Depth 20 -Compress
        $req.Content = New-Object System.Net.Http.StringContent($json, [System.Text.Encoding]::UTF8, 'application/json')
    } else {
        $req.Method = [System.Net.Http.HttpMethod]::Get
    }
    Add-AiIdentityHeaders $req | Out-Null
    $cts = New-Object System.Threading.CancellationTokenSource
    $cts.CancelAfter($timeoutMs)
    $resp = $script:http.SendAsync($req, [System.Net.Http.HttpCompletionOption]::ResponseHeadersRead, $cts.Token).Result
    # 取消/超时时 .Result 会返回 $null（本机 .NET Framework 实测：请求在等响应头时被 CancelAfter 打断，
    # 不抛异常而是回 null）。此时按"没收到任何帧"收尾 —— 与本函数读取循环里的超时口径一致；
    # 若继续往下走，$resp.Content.ReadAsStringAsync() 就是空值方法调用。
    if ($null -eq $resp) {
        if ($tag) {
            [System.IO.File]::WriteAllText((Join-Path $ArtifactDir "$tag.sse.txt"), '', [System.Text.Encoding]::UTF8)
        }
        $cts.Dispose(); $req.Dispose()
        return , (New-Object System.Collections.ArrayList)
    }
    if (-not $resp.IsSuccessStatusCode) {
        $t = $resp.Content.ReadAsStringAsync().Result
        throw "SSE $path => HTTP $([int]$resp.StatusCode) $t"
    }
    $frames = New-Object System.Collections.ArrayList
    $raw = New-Object System.Collections.ArrayList
    $stream = $resp.Content.ReadAsStreamAsync().Result
    $reader = New-Object System.IO.StreamReader($stream, [System.Text.Encoding]::UTF8)
    try {
        while ($true) {
            $line = $reader.ReadLine()
            if ($null -eq $line) { break }
            $raw.Add($line) | Out-Null
            if ($line.StartsWith('data:')) {
                $data = $line.Substring(5).Trim()
                if ($data -and $data -ne '[DONE]') {
                    try { $frames.Add(($data | ConvertFrom-Json)) | Out-Null } catch { }
                    $last = if ($frames.Count -gt 0) { $frames[$frames.Count - 1].type } else { '' }
                    if ($stopOn -contains $last) { break }
                }
            }
        }
    } catch {
        # 超时/断开不视为用例失败：断言只看实际收到的帧
    } finally {
        if ($tag) { $raw | Set-Content -Path (Join-Path $ArtifactDir "$tag.sse.txt") -Encoding UTF8 }
        $reader.Dispose(); $resp.Dispose(); $cts.Dispose(); $req.Dispose()
    }
    return , $frames
}

function Convert-ToLong($value) {
    if ($null -eq $value) { return [int64]0 }
    try { return [int64]$value } catch { return [int64]0 }
}

function Convert-JsonOrNull([string]$text) {
    if ([string]::IsNullOrWhiteSpace($text)) { return $null }
    try { return ($text | ConvertFrom-Json) } catch { return $null }
}

function Get-DeltaSeq($delta) {
    if ($null -ne $delta.PSObject.Properties['eventSeq']) { return (Convert-ToLong $delta.eventSeq) }
    return [int64]0
}

function Seq-Of($frame) {
    return (Get-DeltaSeq $frame)
}

function Seq-List($frames) {
    $list = New-Object System.Collections.ArrayList
    foreach ($f in $frames) {
        if ($null -ne $f.PSObject.Properties['eventSeq'] -and $null -ne $f.eventSeq -and [string]$f.kind -ne 'heartbeat') {
            $list.Add((Convert-ToLong $f.eventSeq)) | Out-Null
        }
    }
    return , $list
}

function Assert-StrictlyIncreasing($seqs, $what) {
    for ($i = 1; $i -lt $seqs.Count; $i++) {
        if ([int64]$seqs[$i] -le [int64]$seqs[$i - 1]) {
            throw "$what：eventSeq 未严格递增（$($seqs[$i - 1]) → $($seqs[$i])）"
        }
    }
}

function Test-TerminalDelta($delta) {
    if ($null -eq $delta) { return $false }
    if ($null -eq $delta.PSObject.Properties['kind']) { return $false }
    return ([string]$delta.kind -eq 'terminal')
}

function Get-DeltaKind($delta) {
    if ($null -eq $delta) { return '' }
    if ($null -ne $delta.PSObject.Properties['kind']) { return [string]$delta.kind }
    return ''
}

function Get-DeltaPayloadValue($delta, [string]$name) {
    if ($null -eq $delta -or $null -eq $delta.PSObject.Properties['payload'] -or $null -eq $delta.payload) { return $null }
    if ($null -ne $delta.payload.PSObject.Properties[$name]) { return $delta.payload.$name }
    return $null
}

# 统计某类 ConversationDelta 的条数（可按 payload.toolCallId 过滤）。
function Count-Deltas($frames, $kind, $toolCallId) {
    $n = 0
    foreach ($f in $frames) {
        if ((Get-DeltaKind $f) -ne $kind) { continue }
        if ($null -eq $toolCallId) { $n++; continue }
        $tc = Get-DeltaPayloadValue $f 'toolCallId'
        if ([string]$tc -eq [string]$toolCallId) { $n++ }
    }
    return $n
}

function Wait-ConversationSnapshot($base, $conversationId, $predicate, [int]$timeoutSec, $what) {
    $deadline = (Get-Date).AddSeconds($timeoutSec)
    $lastErr = ''
    $lastSnap = $null
    while ((Get-Date) -lt $deadline) {
        try {
            $snap = GetJson $base ('/api/ai/conversations/' + [uri]::EscapeDataString($conversationId) + '/snapshot')
            $lastSnap = $snap
            if (& $predicate $snap) { return $snap }
        } catch {
            $lastErr = $_.Exception.Message
        }
        Start-Sleep -Milliseconds 250
    }
    $seen = if ($null -ne $lastSnap) { ($lastSnap | ConvertTo-Json -Depth 8 -Compress) } else { '(无快照)' }
    throw "等待会话快照超时（$what，${timeoutSec}s）：$seen $lastErr"
}

# 返回完整 HTTP 响应（状态/文本/JSON/响应头），用于读取 X-High-Seq 与 ReplayPage 状态。
function Invoke-ApiRequest([string]$method, $base, $path, $bodyObj = $null, [string]$tenantOverride = '', [string]$userOverride = '') {
    $req = New-Object System.Net.Http.HttpRequestMessage((New-Object System.Net.Http.HttpMethod($method)), ($base + $path))
    $content = $null
    if ($null -ne $bodyObj) {
        $json = if ($bodyObj -is [string]) { $bodyObj } else { $bodyObj | ConvertTo-Json -Depth 20 -Compress }
        $content = New-Object System.Net.Http.StringContent($json, [System.Text.Encoding]::UTF8, 'application/json')
        $req.Content = $content
    }
    if ([string]::IsNullOrWhiteSpace($tenantOverride) -and [string]::IsNullOrWhiteSpace($userOverride)) {
        Add-AiIdentityHeaders $req | Out-Null
    } elseif (Test-AiDataPath $req.RequestUri.AbsolutePath) {
        $req.Headers.TryAddWithoutValidation('X-Tenant-Id', $tenantOverride) | Out-Null
        $req.Headers.TryAddWithoutValidation('X-User-Id', $userOverride) | Out-Null
    }
    $resp = $null
    try {
        $resp = $script:http.SendAsync($req).Result
        if ($null -eq $resp) { throw "$method $path 未取得响应（$base 不可达？）" }
        $text = $resp.Content.ReadAsStringAsync().Result
        $highSeq = $null
        $values = $null
        if ($resp.Headers.TryGetValues('X-High-Seq', [ref]$values)) {
            $first = @($values) | Select-Object -First 1
            if ($null -ne $first) { $highSeq = Convert-ToLong $first }
        }
        $parsed = $null
        if (-not [string]::IsNullOrWhiteSpace($text)) {
            try { $parsed = $text | ConvertFrom-Json } catch { $parsed = $null }
        }
        return @{
            status = [int]$resp.StatusCode; text = $text; ok = $resp.IsSuccessStatusCode
            json = $parsed; highSeq = $highSeq
        }
    } finally {
        if ($resp) { $resp.Dispose() }
        if ($content) { $content.Dispose() }
        $req.Dispose()
    }
}

function Get-ConversationEventsPage($base, $conversationId, [int64]$cursor, [int]$limit = 100, [string]$expectedVersion = '', [string]$expectedRunId = '') {
    $path = '/api/ai/conversations/' + [uri]::EscapeDataString($conversationId) +
        '/events?cursor=' + $cursor + '&limit=' + $limit
    if (-not [string]::IsNullOrWhiteSpace($expectedVersion)) { $path += '&expectedVersion=' + [uri]::EscapeDataString($expectedVersion) }
    if (-not [string]::IsNullOrWhiteSpace($expectedRunId)) { $path += '&expectedRunId=' + [uri]::EscapeDataString($expectedRunId) }
    return Invoke-ApiRequest 'GET' $base $path
}

# 新会话 SSE 读取：严格校验 ConversationDelta 必填字段与连续性，仅明确超时返回 TimedOut=true。
# 终态只认 kind=terminal；旧 type/seq 解析仅保留在 /chat 的 Read-Sse 路径。
function Read-ConversationSse($base, $conversationId, [int64]$cursor, [int]$timeoutMs, $tag, [string]$expectedVersion = '', [string]$expectedRunId = '', [string]$stopRunId = '', [bool]$stopOnTerminal = $true) {
    $path = '/api/ai/conversations/' + [uri]::EscapeDataString($conversationId) + '/stream?cursor=' + $cursor
    if (-not [string]::IsNullOrWhiteSpace($expectedVersion)) { $path += '&expectedVersion=' + [uri]::EscapeDataString($expectedVersion) }
    if (-not [string]::IsNullOrWhiteSpace($expectedRunId)) { $path += '&expectedRunId=' + [uri]::EscapeDataString($expectedRunId) }
    $req = New-Object System.Net.Http.HttpRequestMessage([System.Net.Http.HttpMethod]::Get, ($base + $path))
    $req.Headers.TryAddWithoutValidation('Accept', 'text/event-stream') | Out-Null
    Add-AiIdentityHeaders $req | Out-Null
    $cts = New-Object System.Threading.CancellationTokenSource
    $cts.CancelAfter($timeoutMs)
    $frames = New-Object System.Collections.ArrayList
    $events = New-Object System.Collections.ArrayList
    $raw = New-Object System.Collections.ArrayList
    $highSeq = [int64]0
    $statusCode = 0
    $timedOut = $false
    $resp = $null
    $reader = $null
    try {
        try {
            $resp = $script:http.SendAsync($req, [System.Net.Http.HttpCompletionOption]::ResponseHeadersRead, $cts.Token).Result
        } catch {
            if ($cts.IsCancellationRequested) {
                $timedOut = $true
                return @{ Frames = $frames; Events = $events; HighSeq = $highSeq; StatusCode = 0; TimedOut = $true }
            }
            throw
        }
        if ($null -eq $resp) {
            if ($cts.IsCancellationRequested) {
                $timedOut = $true
                return @{ Frames = $frames; Events = $events; HighSeq = $highSeq; StatusCode = 0; TimedOut = $true }
            }
            throw "会话流 $path 未取得响应（$base 不可达？）"
        }
        $statusCode = [int]$resp.StatusCode
        if (-not $resp.IsSuccessStatusCode) {
            $errText = $resp.Content.ReadAsStringAsync().Result
            throw "会话流 $path => HTTP $statusCode $errText"
        }
        $values = $null
        if (-not $resp.Headers.TryGetValues('X-High-Seq', [ref]$values)) {
            throw "会话流 $path 缺少 X-High-Seq 响应头"
        }
        $firstHeader = @($values) | Select-Object -First 1
        if ($null -eq $firstHeader) { throw "会话流 $path 的 X-High-Seq 响应头为空" }
        $headerHigh = [int64]0
        if (-not [int64]::TryParse(([string]$firstHeader).Trim(), [ref]$headerHigh) -or $headerHigh -lt 0) {
            throw "会话流 $path 的 X-High-Seq 响应头非法：'$firstHeader'"
        }
        $highSeq = $headerHigh
        $stream = $resp.Content.ReadAsStreamAsync().Result
        $reader = New-Object System.IO.StreamReader($stream, [System.Text.Encoding]::UTF8)
        $deadline = [DateTime]::UtcNow.AddMilliseconds($timeoutMs)
        $expectedNext = $cursor + 1
        $lineTask = $null
        while ($true) {
            if ($null -eq $lineTask) { $lineTask = $reader.ReadLineAsync() }
            $remainingMs = [int][math]::Floor(($deadline - [DateTime]::UtcNow).TotalMilliseconds)
            if ($remainingMs -le 0) { $timedOut = $true; break }
            $sliceMs = [Math]::Min($remainingMs, 500)
            $completed = $false
            try {
                $completed = $lineTask.Wait($sliceMs)
            } catch {
                if ($cts.IsCancellationRequested -or [DateTime]::UtcNow -ge $deadline) { $timedOut = $true; break }
                throw
            }
            if (-not $completed) { continue }
            $line = $lineTask.Result
            $lineTask = $null
            if ($null -eq $line) { break }
            $raw.Add($line) | Out-Null
            $value = $line.Trim()
            $isDataLine = $false
            if ($value.StartsWith('data:')) {
                $value = $value.Substring(5).Trim()
                $isDataLine = $true
            }
            if (-not $isDataLine -and -not $value.StartsWith('{')) { continue }
            if (-not $value.StartsWith('{')) {
                throw "会话流 $path 的 data 行不是 JSON 对象：$value"
            }
            try {
                $parsed = $value | ConvertFrom-Json
            } catch {
                throw "会话流 $path 含非法 JSON：$value"
            }
            if ($null -eq $parsed -or $parsed -isnot [System.Management.Automation.PSCustomObject]) {
                throw "会话流 $path 的帧不是 JSON 对象：$value"
            }
            if ($null -eq $parsed.PSObject.Properties['kind'] -or [string]::IsNullOrWhiteSpace([string]$parsed.kind)) {
                throw "会话流 $path 的帧缺少必填字段 kind：$value"
            }
            $kind = [string]$parsed.kind
            if ($kind -eq 'heartbeat') {
                if ($null -ne $parsed.PSObject.Properties['eventSeq'] -and $null -ne $parsed.eventSeq) {
                    throw "会话流 $path 的 heartbeat 帧不得携带 eventSeq：$value"
                }
                $frames.Add($parsed) | Out-Null
                continue
            }
            foreach ($requiredField in @('conversationId', 'eventSeq', 'version', 'runId', 'kind', 'payload')) {
                if ($null -eq $parsed.PSObject.Properties[$requiredField]) {
                    throw "会话流 $path 的 $kind 帧缺少必填字段 $requiredField：$value"
                }
            }
            if ([string]::IsNullOrWhiteSpace([string]$parsed.conversationId) -or [string]$parsed.conversationId -ne [string]$conversationId) {
                throw "会话流 $path 的帧 conversationId 不匹配：期望 '$conversationId' 实得 '$($parsed.conversationId)'"
            }
            if ([string]::IsNullOrWhiteSpace([string]$parsed.runId)) {
                throw "会话流 $path 的 $kind 帧 runId 为空：$value"
            }
            if ($null -eq $parsed.payload -or ($parsed.payload -isnot [System.Management.Automation.PSCustomObject])) {
                throw "会话流 $path 的 $kind 帧 payload 不是 JSON 对象：$value"
            }
            $eventSeqVal = [int64]0
            if ($null -eq $parsed.eventSeq -or -not [int64]::TryParse(([string]$parsed.eventSeq).Trim(), [ref]$eventSeqVal) -or $eventSeqVal -le 0) {
                throw "会话流 $path 的 $kind 帧 eventSeq 非法：'$($parsed.eventSeq)'"
            }
            $versionVal = [int64]0
            if ($null -eq $parsed.version -or -not [int64]::TryParse(([string]$parsed.version).Trim(), [ref]$versionVal) -or $versionVal -le 0) {
                throw "会话流 $path 的 $kind 帧 version 非法：'$($parsed.version)'"
            }
            if ($eventSeqVal -ne $expectedNext) {
                throw "会话流 $path 的 eventSeq 不连续：期望 $expectedNext 实得 $eventSeqVal"
            }
            $expectedNext = $eventSeqVal + 1
            $frames.Add($parsed) | Out-Null
            $events.Add($parsed) | Out-Null
            if ($stopOnTerminal -and $kind -eq 'terminal') {
                if ([string]::IsNullOrWhiteSpace($stopRunId) -or [string]$parsed.runId -eq $stopRunId) { break }
            }
        }
    } finally {
        if ($reader) { try { $reader.Dispose() } catch { } }
        if ($resp) { try { $resp.Dispose() } catch { } }
        try { if ($tag) { $raw | Set-Content -Path (Join-Path $ArtifactDir "$tag.sse.txt") -Encoding UTF8 } } catch { }
        $cts.Dispose(); $req.Dispose()
    }
    return @{ Frames = $frames; Events = $events; HighSeq = $highSeq; StatusCode = $statusCode; TimedOut = $timedOut }
}

# 回放到终态：对"终态事件尚未落档 / 旧 run 终态先于新 run"窗口做短延迟重读；
# stopRunId 非空时必须等到该 run 的终态 delta（APPROVE 新 runId 或原 runId）。
function Read-ConversationToTerminal($base, $conversationId, [int64]$cursor, [string]$stopRunId, $tag, [int]$timeoutSec = 120) {
    $last = $null
    for ($attempt = 1; $attempt -le 6; $attempt++) {
        $res = Read-ConversationSse $base $conversationId $cursor ($timeoutSec * 1000) ("$tag-a$attempt") '' '' $stopRunId $true
        $last = $res
        foreach ($d in $res.Frames) {
            if (Test-TerminalDelta $d) {
                if ([string]::IsNullOrWhiteSpace($stopRunId) -or [string]$d.runId -eq $stopRunId) {
                    return , $res.Frames
                }
            }
        }
        Start-Sleep -Milliseconds 500
    }
    $seqs = Seq-List $last.Frames
    throw "会话流重试 6 次仍未收到期望终态（cid=$conversationId stopRunId=$stopRunId；已收 eventSeq：$($seqs -join ',')）"
}

# 等后台长连接的"订阅就绪"哨兵（作业在连接建立后写）。
# 除超时外还盯作业状态：作业提前 Failed/Stopped 时把错误流原文带回，避免只报"未就绪"掩盖真实原因。
function Wait-WakeReady($job, $readyFile, [int]$timeoutSec, $base, $conversationId, [int64]$cursor) {
    $deadline = (Get-Date).AddSeconds($timeoutSec)
    while (-not (Test-Path -LiteralPath $readyFile)) {
        $state = $null
        try { $state = (Get-Job -Id $job.Id -ErrorAction Stop).State } catch { }
        if ($state -and ($state.ToString() -in @('Completed', 'Failed', 'Stopped'))) {
            if (Test-Path -LiteralPath $readyFile) { break }
            $jobErr = @()
            try { Receive-Job -Job $job -ErrorAction SilentlyContinue -ErrorVariable jobErr | Out-Null } catch { }
            $detail = if ($jobErr.Count -gt 0) { ($jobErr | ForEach-Object { $_.Exception.Message }) -join ' | ' } else { '（作业无错误输出）' }
            try { Remove-Job $job -Force -ErrorAction SilentlyContinue } catch { }
            throw "B 侧会话流订阅未就绪：后台长连接作业已结束（state=$state）：$detail"
        }
        if ((Get-Date) -ge $deadline) {
            try { Stop-Job $job -ErrorAction SilentlyContinue } catch { }
            try { Remove-Job $job -Force -ErrorAction SilentlyContinue } catch { }
            throw "B 侧会话流订阅未就绪：$timeoutSec 秒内后台长连接未建立（$base/api/ai/conversations/$conversationId/stream?cursor=$cursor）"
        }
        Start-Sleep -Milliseconds 100
    }
    Remove-Item -LiteralPath $readyFile -Force -ErrorAction SilentlyContinue
}

# 最近秩百分位（样本少时 P50 = P95 = 唯一样本，调用方如实标注样本数）。
function Get-Percentile($values, [double]$p) {
    $sorted = @($values | Sort-Object)
    if ($sorted.Count -eq 0) { return $null }
    $rank = [int][math]::Ceiling(($p / 100.0) * $sorted.Count)
    if ($rank -lt 1) { $rank = 1 }
    if ($rank -gt $sorted.Count) { $rank = $sorted.Count }
    return $sorted[$rank - 1]
}

# 在独立作业里发一次 POST（并发用例用）：作业不可见主进程函数，故块内自包含。
function Start-PostJob($base, $path, $bodyObj, [int64]$fireAtMs = 0) {
    $json = if ($null -eq $bodyObj) { '{}' } else { $bodyObj | ConvertTo-Json -Depth 10 -Compress }
    # 作业进程看不到主进程的函数，身份头与"哪些路径算 AI 数据面"的判据一起传进去。
    # 并发用例打的是 /api/ai/confirm（对话数据面）⇒ 缺头即 400，双路并发会退化成"两路都 400"。
    $tenantId = [string]$script:AiTenantId
    $userId = [string]$script:AiUserId
    return Start-Job -ArgumentList $base, $path, $json, $fireAtMs, $tenantId, $userId -ScriptBlock {
        param($base, $path, $json, $fireAtMs, $tenantId, $userId)
        $ErrorActionPreference = 'Stop'
        Add-Type -AssemblyName System.Net.Http
        $http = New-Object System.Net.Http.HttpClient
        $http.Timeout = [TimeSpan]::FromSeconds(60)
        $content = New-Object System.Net.Http.StringContent($json, [System.Text.Encoding]::UTF8, 'application/json')
        $req = New-Object System.Net.Http.HttpRequestMessage([System.Net.Http.HttpMethod]::Post, ($base + $path))
        $req.Content = $content
        $p = $path.Split('?')[0]
        # 与 Test-AiDataPath 同一分界：精确排除只有 health/tools/tenants；其余 /api/ai/* 数据面都带身份头
        $isAiData = ($p -eq '/api/ai' -or $p.StartsWith('/api/ai/')) -and
            -not (@('/api/ai/health', '/api/ai/tools', '/api/ai/tenants') -contains $p) -and
            -not ($p.StartsWith('/api/ai/providers') -or $p.StartsWith('/api/ai/models') -or $p.StartsWith('/api/ai/settings'))
        if ($isAiData) {
            $req.Headers.TryAddWithoutValidation('X-Tenant-Id', $tenantId) | Out-Null
            $req.Headers.TryAddWithoutValidation('X-User-Id', $userId) | Out-Null
        }
        # 并发用例用同一个墙钟时刻做"发令枪"：作业启动耗时不均，不校准就变成先后两枪。
        if ($fireAtMs -gt 0) {
            $waitMs = $fireAtMs - [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
            if ($waitMs -gt 0) { Start-Sleep -Milliseconds $waitMs }
        }
        $resp = $null
        try {
            $resp = $http.SendAsync($req).Result
            if ($null -eq $resp) { throw "POST $path 未取得响应（$base 不可达？）" }
            $status = [int]$resp.StatusCode
            $text = $resp.Content.ReadAsStringAsync().Result
            return @{ status = $status; text = $text }
        } finally {
            if ($resp) { $resp.Dispose() }
            $req.Dispose()
            $content.Dispose()
            $http.Dispose()
        }
    }
}

# 极简 RESP 单命令读（只读，仅 lease-scripts 取证）：GET / PTTL；任何失败静默返回 $null，绝不写键。
function Invoke-RedisCommand([string[]]$parts) {
    $client = New-Object System.Net.Sockets.TcpClient
    try {
        $client.Connect($RedisHost, $RedisPort)
        $client.ReceiveTimeout = 2000
        $stream = $client.GetStream()
        $sb = New-Object System.Text.StringBuilder
        [void]$sb.Append("*$($parts.Count)`r`n")
        foreach ($part in $parts) { [void]$sb.Append("`$$($part.Length)`r`n$part`r`n") }
        $bytes = [System.Text.Encoding]::UTF8.GetBytes($sb.ToString())
        $stream.Write($bytes, 0, $bytes.Length)
        $stream.Flush()
        $reader = New-Object System.IO.StreamReader($stream, [System.Text.Encoding]::UTF8)
        $head = $reader.ReadLine()
        if ($null -eq $head -or $head -eq '$-1') { return $null }
        if ($head.StartsWith('$')) { return $reader.ReadLine() }
        if ($head.StartsWith(':')) { return [int64]$head.Substring(1) }
        return $head
    } catch {
        return $null
    } finally {
        $client.Close()
    }
}

# 测试预置/清理专用（批③ H3 变体）——仅允许：
#   SET <key> <value> PX <ms>（必须带 TTL，避免留下无主测试键）
#   DEL <key>
# 作用域固定为 harness 自己的 $RedisHost:$RedisPort；判定路径仍只用只读 Invoke-RedisCommand。
function Invoke-RedisWrite([string[]]$parts) {
    if ($null -eq $parts -or $parts.Count -lt 2) { throw 'Invoke-RedisWrite：至少需要命令与键' }
    $cmd = ([string]$parts[0]).ToUpperInvariant()
    if ($cmd -eq 'SET') {
        if ($parts.Count -ne 5 -or ([string]$parts[3]).ToUpperInvariant() -ne 'PX') {
            throw 'Invoke-RedisWrite 的 SET 只允许 SET <key> <value> PX <ms>（禁止无 TTL 写）'
        }
        $ttl = 0
        if (-not [int]::TryParse([string]$parts[4], [ref]$ttl) -or $ttl -le 0) {
            throw "Invoke-RedisWrite 的 PX 必须是正整数毫秒（当前 = $($parts[4])）"
        }
    } elseif ($cmd -eq 'DEL') {
        if ($parts.Count -ne 2) { throw 'Invoke-RedisWrite 的 DEL 只允许单键：DEL <key>' }
    } else {
        throw "Invoke-RedisWrite 只允许 SET(key value PX ms) / DEL(key)，收到：$cmd"
    }
    $result = Invoke-RedisCommand $parts
    if ($null -eq $result) { throw "Invoke-RedisWrite 执行失败：$cmd $($parts[1])（Redis 不可达或命令被拒）" }
    return $result
}

# 等一个 Redis 键消失（只读轮询）：资源锁"终态释放"的取证用，避免与释放时点抢跑。
function Wait-RedisKeyGone($key, [int]$timeoutSec = 10) {
    $deadline = (Get-Date).AddSeconds($timeoutSec)
    while ((Get-Date) -lt $deadline) {
        if ($null -eq (Invoke-RedisCommand @('GET', $key))) { return $true }
        Start-Sleep -Milliseconds 300
    }
    return ($null -eq (Invoke-RedisCommand @('GET', $key)))
}

# hash tag 内容（与 Redis 规范一致：第一个 `{` 与其后的第一个 `}` 之间非空才算 tag）。
function Get-RedisHashTag([string]$key) {
    $open = $key.IndexOf('{')
    if ($open -lt 0) { return $key }
    $close = $key.IndexOf('}', $open + 1)
    if ($close -le ($open + 1)) { return $key }
    return $key.Substring($open + 1, $close - $open - 1)
}

# 键的槽号（CRC16-XMODEM mod 16384，cluster 口径；自检：foo=12182 / bar=5061 / hello=866）。
# 为什么 harness 要自己算：单节点 Redis 不判槽，跨槽的 DEL/EVAL 在这里永远绿 ——
# 只有把槽算出来，才能证明"会话槽 {c:<cid>} 下的事件/run 键族同槽"不是靠单机侥幸。
function Get-RedisSlot([string]$key) {
    $bytes = [System.Text.Encoding]::UTF8.GetBytes((Get-RedisHashTag $key))
    $crc = 0
    foreach ($b in $bytes) {
        $crc = $crc -bxor (([int]$b -band 0xFF) -shl 8)
        for ($i = 0; $i -lt 8; $i++) {
            if (($crc -band 0x8000) -ne 0) { $crc = (($crc -shl 1) -bxor 0x1021) } else { $crc = $crc -shl 1 }
            $crc = $crc -band 0xFFFF
        }
    }
    return ($crc -band 0x3FFF)
}

# 单次确认 v2 请求体（卡维度：conversationId/runId/cardId/decision/expectedVersion）。
function New-ConfirmV2Body($run, [string]$decision, [string]$reason = '') {
    $body = @{
        conversationId = [string]$run.sessionId
        runId = [string]$run.runId
        cardId = [string]$run.cardId
        decision = $decision
        expectedVersion = [int]$run.cardVersion
    }
    if (-not [string]::IsNullOrWhiteSpace($reason)) { $body.reason = $reason }
    return $body
}

# 挂起骨架（wake / suspend-decision / instance-kill / lease-scripts / 资源锁 / 取消共用）：
# 建真实 EXPORT 任务（或复用 -TaskId）→ select-defs → 带 context 发 start_export → 读到 confirm_request 为止，
# 然后从 GET /api/ai/conversations/{cid}/snapshot 取 pendingCards 的 cardId/toolCallId/version 与 coveredSeq。
# -Base 缺省 A；SharedDb 资源锁用例的第二条必须在 B 侧发起（run 的挂起者 = 该实例）。
# -MessageSuffix：桩的会话指纹 = 首条 user 消息文本；共享库变体两侧必须给互异后缀，
#   否则同一 taskId + 同一句话会被桩视为同一会话（bucket.used 已占 TC16-EXPORT → 退化为文本轮）。
# 返回 @{ sessionId; taskId; runId; toolCallId; cardId; cardVersion; coveredSeq; snapshotVersion; runStatus }。
function New-SuspendedExportRun($prefix, $tag, [int64]$TaskId = 0, $Base = '', [string]$MessageSuffix = '') {
    if ([string]::IsNullOrWhiteSpace($Base)) { $Base = $BaseA }
    $sideLabel = if ($Base -eq $BaseA) { 'A 侧' } else { 'B 侧' }
    $sessionId = New-AiSession $Base ($prefix + 'sid')
    if ($TaskId -gt 0) {
        # SharedDb / 资源锁用例：复用已存在（且两侧可见）的任务，不再建新任务。
        $taskId = $TaskId
    } else {
        # 确认门的两道脚本侧前提：
        #   ① start_export 只在 page:tasks / task:EXPORT/EXPORT 上下文披露（否则桩的 requiresTools 硬闸不过）；
        #   ② 确认门前的只读预检要求任务真实存在（任务不存在会被 block，不出确认卡）。
        $taskTitle = $prefix + [guid]::NewGuid().ToString('N').Substring(0, 8)
        $taskResp = PostJson $BaseA '/api/tasks' @{ type = 'EXPORT'; title = $taskTitle }
        $taskText = if ($null -ne $taskResp) { [string]$taskResp.text } else { '' }
        if ($null -eq $taskResp -or -not $taskResp.ok) {
            throw "创建导出任务失败：HTTP $($taskResp.status) $($taskText)"
        }
        $taskBody = $null
        try { $taskBody = $taskText | ConvertFrom-Json } catch { $taskBody = $null }
        $taskId = $null
        if ($null -ne $taskBody -and $null -ne $taskBody.data -and $null -ne $taskBody.data.id) {
            $taskId = [int64]$taskBody.data.id
        }
        if ($null -eq $taskId -or $taskId -le 0) {
            $snippet = if ($taskText.Length -gt 400) { $taskText.Substring(0, 400) } else { $taskText }
            throw "创建导出任务响应缺少 data.id：HTTP $($taskResp.status) 体=$snippet"
        }
        $defsResp = PostJson $BaseA ("/api/tasks/" + $taskId + "/select-defs") @{ defCodes = @('CURRENCY') }
        if ($null -eq $defsResp -or -not $defsResp.ok) {
            throw "选择导出定义失败：HTTP $($defsResp.status) $($defsResp.text)"
        }
    }

    $context = @{ page = 'tasks'; taskType = 'EXPORT'; step = 'EXPORT'; taskId = $taskId }
    $message = 'start_export 帮我导出 taskId=' + $taskId + $MessageSuffix
    $framesA = Read-Sse $Base '/api/ai/chat' @{ sessionId = $sessionId; message = $message; context = $context } @('confirm_request', 'frontend_tool_request', 'error', 'done') 120000 $tag
    $runId = $null
    $toolCallId = $null
    $cardId = $null
    $cardVersion = 0
    foreach ($f in $framesA) {
        if ($f.type -eq 'start' -or -not [string]::IsNullOrWhiteSpace([string]$f.runId)) { $runId = [string]$f.runId }
        if ($f.type -eq 'confirm_request') {
            $toolCallId = [string]$f.toolCallId
            if ($null -ne $f.PSObject.Properties['cardId'] -and -not [string]::IsNullOrWhiteSpace([string]$f.cardId)) { $cardId = [string]$f.cardId }
            if ($null -ne $f.PSObject.Properties['cardVersion'] -and $null -ne $f.cardVersion) { $cardVersion = [int]$f.cardVersion }
        }
    }
    if (-not $runId) { throw "${sideLabel}未收到 start 帧（runId 缺失）" }
    if (-not $toolCallId) {
        $seen = @($framesA | ForEach-Object { $_.type }) -join ','
        throw "${sideLabel}未出现确认卡（桩路由 start_export 未触发；已收帧: $seen；消息: $message）"
    }

    # 权威挂起事实改从会话快照读取（不再用 /chat 的 seq 当归档游标）。
    $snapshot = Wait-ConversationSnapshot $Base $sessionId {
        param($s)
        if ([string]$s.activeRunId -ne $runId) { return $false }
        if ([string]$s.runStatus -ne 'SUSPENDED') { return $false }
        if ((Convert-ToLong $s.coveredSeq) -le 0) { return $false }
        $cards = @($s.pendingCards)
        return ($cards.Count -gt 0)
    } 30 ("${sideLabel}挂起快照 runId=$runId")
    $cards = @($snapshot.pendingCards)
    $card = $null
    foreach ($candidate in $cards) {
        if ([string]$candidate.toolCallId -eq $toolCallId) { $card = $candidate; break }
    }
    if ($null -eq $card) {
        foreach ($candidate in $cards) {
            if ([string]$candidate.runId -eq $runId) { $card = $candidate; break }
        }
    }
    if ($null -eq $card) {
        throw "${sideLabel}会话快照 pendingCards 未包含挂起卡（runId=$runId，toolCallId=$toolCallId）：$(($cards | ConvertTo-Json -Depth 6 -Compress))"
    }
    if ([string]::IsNullOrWhiteSpace($cardId)) { $cardId = [string]$card.cardId }
    if ([string]::IsNullOrWhiteSpace($cardId)) { throw "${sideLabel}挂起卡缺少 cardId" }
    if ($cardVersion -le 0) { $cardVersion = [int]$card.version }
    if ($cardVersion -le 0) { throw "${sideLabel}挂起卡缺少正数 version（cardId=$cardId）" }
    if ([string]::IsNullOrWhiteSpace($toolCallId)) { $toolCallId = [string]$card.toolCallId }
    return @{
        sessionId = $sessionId; taskId = $taskId; runId = $runId; toolCallId = $toolCallId
        cardId = $cardId; cardVersion = $cardVersion
        coveredSeq = (Convert-ToLong $snapshot.coveredSeq)
        snapshotVersion = (Convert-ToLong $snapshot.version)
        runStatus = [string]$snapshot.runStatus
    }
}

# ── 用例 ────────────────────────────────────────────────────────────────────

function Case-Reattach-Full-Replay {
    $name = 'reattach-full-replay（新协议：B 侧 cursor=0 全量回放 A 轮次，eventSeq 同序连续）'
    $sessionId = New-AiSession $BaseA 'b23l1-full'
    $framesA = Read-Sse $BaseA '/api/ai/chat' @{ sessionId = $sessionId; message = 'scenario=PLAIN 你好' } @('done', 'error') 120000 'full-A'
    $runId = $null
    foreach ($f in $framesA) { if ($f.type -eq 'start') { $runId = [string]$f.runId } }
    if (-not $runId) { throw 'A 侧未收到 start 帧（runId 缺失）' }

    $resA = Read-ConversationSse $BaseA $sessionId 0 120000 'full-A-conv' '' '' $runId $true
    $seqsA = Seq-List $resA.Frames
    if ($seqsA.Count -lt 1) { throw 'A 侧会话流没有任何 ConversationDelta' }
    Assert-StrictlyIncreasing $seqsA 'A 侧会话流'
    if ($null -eq (@($resA.Frames | Where-Object { (Test-TerminalDelta $_) -and [string]$_.runId -eq $runId }) | Select-Object -First 1)) {
        throw "A 侧会话流未包含 runId=$runId 的 terminal delta"
    }
    if ($resA.HighSeq -le 0) { throw "A 侧会话流缺少 X-High-Seq 头（$($resA.HighSeq)）" }

    # B 侧 ReplayPage 全量：状态 OK、highSeq 与响应头一致、events 同序不断号。
    $pageB = Get-ConversationEventsPage $BaseB $sessionId 0 500
    if ($pageB.status -ne 200 -or $null -eq $pageB.json) { throw "B 侧 events 回放失败：HTTP $($pageB.status) $($pageB.text)" }
    if ([string]$pageB.json.status -ne 'OK') { throw "B 侧 ReplayPage 状态期望 OK，实得 '$($pageB.json.status)'：$($pageB.text)" }
    if ($pageB.highSeq -ne (Convert-ToLong $pageB.json.highSeq)) {
        throw "B 侧 ReplayPage highSeq 与 X-High-Seq 不一致：header=$($pageB.highSeq) body=$($pageB.json.highSeq)"
    }
    $pageSeqs = @($pageB.json.events | ForEach-Object { Convert-ToLong $_.eventSeq })
    $pageEventList = New-Object System.Collections.ArrayList
    foreach ($s in $pageSeqs) { $pageEventList.Add([int64]$s) | Out-Null }
    Assert-StrictlyIncreasing $pageEventList 'B 侧 events 回放'

    $resB = Read-ConversationSse $BaseB $sessionId 0 120000 'full-B-conv' '' '' $runId $true
    $seqsB = Seq-List $resB.Frames
    Assert-StrictlyIncreasing $seqsB 'B 侧会话流回放'
    if (($seqsB -join ',') -ne ($seqsA -join ',')) {
        throw "B 侧会话流回放与 A 侧不同号不同序：A=$($seqsA -join ',') B=$($seqsB -join ',')"
    }
    if (($pageEventList -join ',') -ne ($seqsB -join ',')) {
        throw "B 侧 ReplayPage 与 stream 回放不一致：page=$($pageEventList -join ',') stream=$($seqsB -join ',')"
    }
    Ok $name
}

function Case-Reattach-Diff {
    $name = 'reattach-diff（新协议：cursor=$cut 差量重挂，不重不漏）'
    $sessionId = New-AiSession $BaseA 'b23l1-diff'
    $framesA = Read-Sse $BaseA '/api/ai/chat' @{ sessionId = $sessionId; message = 'scenario=PLAIN 你好' } @('done', 'error') 120000 'diff-A'
    $runId = $null
    foreach ($f in $framesA) { if ($f.type -eq 'start') { $runId = [string]$f.runId } }
    if (-not $runId) { throw 'A 侧未收到 start 帧（runId 缺失）' }

    $fullA = Read-ConversationToTerminal $BaseA $sessionId 0 $runId 'diff-A-conv' 120
    $seqsA = Seq-List $fullA
    if ($seqsA.Count -lt 3) { throw "ConversationDelta 数不足以验证差量：$($seqsA.Count)" }
    Assert-StrictlyIncreasing $seqsA 'A 侧全量会话流'
    $cut = [int64]$seqsA[[int]($seqsA.Count / 2)]

    $resB = Read-ConversationSse $BaseB $sessionId $cut 120000 'diff-B-conv' '' '' $runId $true
    $seqsB = Seq-List $resB.Frames
    Assert-StrictlyIncreasing $seqsB 'B 侧差量会话流'
    $expected = New-Object System.Collections.ArrayList
    foreach ($s in $seqsA) { if ([int64]$s -gt $cut) { $expected.Add([int64]$s) | Out-Null } }
    if (($seqsB -join ',') -ne ($expected -join ',')) {
        throw "cursor=$cut 差量不匹配：期望 $($expected -join ',') 实得 $($seqsB -join ',')"
    }
    $pageB = Get-ConversationEventsPage $BaseB $sessionId $cut 500
    if ($pageB.status -ne 200 -or $null -eq $pageB.json -or [string]$pageB.json.status -ne 'OK') {
        throw "B 侧 events cursor=$cut 回放失败：HTTP $($pageB.status) $($pageB.text)"
    }
    $pageSeqs = @($pageB.json.events | ForEach-Object { Convert-ToLong $_.eventSeq }) -join ','
    if ($pageSeqs -ne ($expected -join ',')) {
        throw "ReplayPage cursor=$cut 差量不匹配：期望 $($expected -join ',') 实得 $pageSeqs"
    }
    Ok $name
}

function Case-Suspend-Reattach-Wake {
    $name = 'suspend-reattach-wake（新协议：续跑经会话流/Redis 扇出到另一实例连接）'
    $run = New-SuspendedExportRun 'b23l1-wake-' 'wake-A'
    $runId = $run.runId
    $cursor = [int64]$run.coveredSeq

    # B 侧先取一次会话事件页（证明回放可用且不落后于快照）。
    $pageB = Get-ConversationEventsPage $BaseB $run.sessionId $cursor 100
    if ($pageB.status -ne 200 -or $null -eq $pageB.json -or [string]$pageB.json.status -ne 'OK') {
        throw "B 侧 events 挂点回放失败：HTTP $($pageB.status) $($pageB.text)"
    }
    $snapshot = Read-ConversationSse $BaseB $run.sessionId $cursor 1500 'wake-B-snapshot' '' '' '' $true

    # 长连接在后台作业里读（主线程去 A 批准确认）；只挂会话流 cursor=coveredSeq。
    $readyFile = Join-Path $ArtifactDir ('wake-B.ready.' + $runId)
    Remove-Item -LiteralPath $readyFile -Force -ErrorAction SilentlyContinue
    $cid = [string]$run.sessionId
    $job = Start-Job -ArgumentList $BaseB, $cid, $cursor, $readyFile, $runId, ([string]$script:AiTenantId), ([string]$script:AiUserId) -ScriptBlock {
        param($base, $cid, $cursor, $readyFile, $oldRunId, $tenantId, $userId)
        $ErrorActionPreference = 'Stop'
        Add-Type -AssemblyName System.Net.Http
        $http = New-Object System.Net.Http.HttpClient
        $http.Timeout = [TimeSpan]::FromMinutes(2)
        $uri = New-Object System.Uri($base + '/api/ai/conversations/' + [uri]::EscapeDataString($cid) + '/stream?cursor=' + $cursor)
        $req = New-Object System.Net.Http.HttpRequestMessage([System.Net.Http.HttpMethod]::Get, $uri)
        $req.Headers.TryAddWithoutValidation('Accept', 'text/event-stream') | Out-Null
        $req.Headers.TryAddWithoutValidation('X-Tenant-Id', $tenantId) | Out-Null
        $req.Headers.TryAddWithoutValidation('X-User-Id', $userId) | Out-Null
        $task = $http.SendAsync($req, [System.Net.Http.HttpCompletionOption]::ResponseHeadersRead)
        $ready = $false
        try {
            if ($task.Wait(1500)) { $ready = $true }
        } catch {
            $ready = $false
        }
        if (-not $ready) {
            $probe = New-Object System.Net.Sockets.TcpClient
            try {
                $ready = $probe.ConnectAsync($uri.Host, $uri.Port).Wait(1000) -and $probe.Connected
            } catch {
                $ready = $false
            } finally {
                $probe.Close()
            }
        }
        if ($ready) { Set-Content -LiteralPath $readyFile -Value 'ready' -Encoding UTF8 }
        $resp = $task.Result
        if ($null -eq $resp) { throw "B 侧会话流长连接未取得响应（$uri）" }
        if (-not $resp.IsSuccessStatusCode) {
            throw "B 侧会话流长连接 HTTP $([int]$resp.StatusCode) $($resp.Content.ReadAsStringAsync().Result)"
        }
        $highValues = $null
        if (-not $resp.Headers.TryGetValues('X-High-Seq', [ref]$highValues)) {
            throw "B 侧会话流缺少 X-High-Seq 响应头（$uri）"
        }
        $highFirst = @($highValues) | Select-Object -First 1
        $highParsed = [int64]0
        if ($null -eq $highFirst -or -not [int64]::TryParse(([string]$highFirst).Trim(), [ref]$highParsed) -or $highParsed -lt 0) {
            throw "B 侧会话流 X-High-Seq 响应头非法：'$highFirst'"
        }
        $reader = New-Object System.IO.StreamReader($resp.Content.ReadAsStreamAsync().Result, [System.Text.Encoding]::UTF8)
        $out = New-Object System.Collections.ArrayList
        $deadline = (Get-Date).AddSeconds(90)
        $expectedNext = [int64]$cursor + 1
        while ((Get-Date) -lt $deadline) {
            $line = $reader.ReadLine()
            if ($null -eq $line) { break }
            $value = $line.Trim()
            $isDataLine = $false
            if ($value.StartsWith('data:')) {
                $value = $value.Substring(5).Trim()
                $isDataLine = $true
            }
            if (-not $isDataLine -and -not $value.StartsWith('{')) { continue }
            if (-not $value.StartsWith('{')) {
                throw "B 侧会话流 data 行不是 JSON 对象：$value"
            }
            try {
                $frame = $value | ConvertFrom-Json
            } catch {
                throw "B 侧会话流含非法 JSON：$value"
            }
            if ($null -eq $frame -or $frame -isnot [System.Management.Automation.PSCustomObject]) {
                throw "B 侧会话流帧不是 JSON 对象：$value"
            }
            if ($null -eq $frame.PSObject.Properties['kind'] -or [string]::IsNullOrWhiteSpace([string]$frame.kind)) {
                throw "B 侧会话流帧缺少必填字段 kind：$value"
            }
            $kind = [string]$frame.kind
            $frame | Add-Member -NotePropertyName _recvAtMs -NotePropertyValue ([DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()) -Force
            if ($kind -eq 'heartbeat') {
                if ($null -ne $frame.PSObject.Properties['eventSeq'] -and $null -ne $frame.eventSeq) {
                    throw "B 侧会话流 heartbeat 帧不得携带 eventSeq：$value"
                }
                $out.Add($frame) | Out-Null
                continue
            }
            foreach ($requiredField in @('conversationId', 'eventSeq', 'version', 'runId', 'kind', 'payload')) {
                if ($null -eq $frame.PSObject.Properties[$requiredField]) {
                    throw "B 侧会话流 $kind 帧缺少必填字段 $requiredField：$value"
                }
            }
            if ([string]::IsNullOrWhiteSpace([string]$frame.conversationId) -or [string]$frame.conversationId -ne [string]$cid) {
                throw "B 侧会话流帧 conversationId 不匹配：期望 '$cid' 实得 '$($frame.conversationId)'"
            }
            if ([string]::IsNullOrWhiteSpace([string]$frame.runId)) {
                throw "B 侧会话流 $kind 帧 runId 为空：$value"
            }
            if ($null -eq $frame.payload -or $frame.payload -isnot [System.Management.Automation.PSCustomObject]) {
                throw "B 侧会话流 $kind 帧 payload 不是 JSON 对象：$value"
            }
            $eventSeqVal = [int64]0
            if ($null -eq $frame.eventSeq -or -not [int64]::TryParse(([string]$frame.eventSeq).Trim(), [ref]$eventSeqVal) -or $eventSeqVal -le 0) {
                throw "B 侧会话流 $kind 帧 eventSeq 非法：'$($frame.eventSeq)'"
            }
            $versionVal = [int64]0
            if ($null -eq $frame.version -or -not [int64]::TryParse(([string]$frame.version).Trim(), [ref]$versionVal) -or $versionVal -le 0) {
                throw "B 侧会话流 $kind 帧 version 非法：'$($frame.version)'"
            }
            if ($eventSeqVal -ne $expectedNext) {
                throw "B 侧会话流 eventSeq 不连续：期望 $expectedNext 实得 $eventSeqVal"
            }
            $expectedNext = $eventSeqVal + 1
            $out.Add($frame) | Out-Null
            if ($kind -eq 'terminal' -and [string]$frame.runId -ne [string]$oldRunId) { break }
        }
        $reader.Dispose(); $resp.Dispose(); $http.Dispose()
        return @($out)
    }

    Wait-WakeReady $job $readyFile $WakeReadyTimeoutSec $BaseB $cid $cursor

    $approve = PostJson $BaseA '/api/ai/confirm' (New-ConfirmV2Body $run 'APPROVE' 'b23l1 harness')
    if ($null -eq $approve -or [int]$approve.status -ne 202) {
        throw "A 侧确认 v2 期望 HTTP 202，实得 status=$($approve.status) body=$($approve.text)"
    }
    $approveBody = $null
    try { $approveBody = $approve.text | ConvertFrom-Json } catch { $approveBody = $null }
    if ($null -eq $approveBody -or [string]$approveBody.outcome -ne 'APPROVED') {
        throw "A 侧确认 v2 期望 outcome=APPROVED，实得 '$($approveBody.outcome)'：$($approve.text)"
    }
    $newRunId = [string]$approveBody.newRunId
    if ([string]::IsNullOrWhiteSpace($newRunId)) { throw "APPROVED 响应缺少 newRunId：$($approve.text)" }
    $approveAtMs = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()

    $woke = $null
    if (-not (Wait-Job $job -Timeout 90)) { Stop-Job $job }
    $jobState = $job.State
    $jobErr = @()
    $woke = Receive-Job $job -ErrorAction SilentlyContinue -ErrorVariable jobErr
    Remove-Job $job -Force
    if (@($jobErr).Count -gt 0 -or $jobState.ToString() -eq 'Failed') {
        $msg = if (@($jobErr).Count -gt 0) { ($jobErr | ForEach-Object { $_.Exception.Message }) -join ' | ' } else { '（作业无错误输出）' }
        throw "B 侧会话流后台作业失败（state=$($jobState.ToString())）：$msg"
    }

    $framesB = @($woke | Where-Object { $null -ne $_ })
    $firstFrame = $framesB | Where-Object { $null -ne $_.PSObject.Properties['_recvAtMs'] } | Select-Object -First 1
    if ($null -ne $firstFrame) {
        $sample = [double]([int64]$firstFrame._recvAtMs - [int64]$approveAtMs)
        $script:frameSamples.Add($sample) | Out-Null
        Say ("  wake 帧延迟（confirm→B 首事件）：" + [int64]$sample + "ms")
    }
    $seqsB = Seq-List $framesB
    Assert-StrictlyIncreasing $seqsB 'B 侧会话流唤醒帧'
    foreach ($s in $seqsB) { if ([int64]$s -le $cursor) { throw "B 侧事件未推进：eventSeq=$s cursor=$cursor" } }
    $done = @($framesB | Where-Object { (Test-TerminalDelta $_) -and [string]$_.runId -eq $newRunId }) | Select-Object -First 1
    if ($null -eq $done) {
        $seen = @($framesB | ForEach-Object { "$($_.kind)/$($_.runId)" }) -join ','
        throw "B 侧未收到新 run 终态 delta（newRunId=$newRunId；已收 kind/runId：$seen；事件页快照帧数=$($snapshot.Frames.Count)）"
    }
    if ((Seq-Of $done) -le $cursor) { throw "终态 eventSeq 未推进：$(Seq-Of $done) cursor=$cursor" }
    Ok $name
}

function Case-Suspend-Decision {
    $name = 'suspend-decision（新协议：确认 v2 打 B，续跑恰一次，双实例可重挂到终态）'
    $run = New-SuspendedExportRun 'b23l1-dec-' 'dec-A'
    $runId = $run.runId
    $toolCallId = $run.toolCallId
    $cursor = [int64]$run.coveredSeq

    $resp = PostJson $BaseB '/api/ai/confirm' (New-ConfirmV2Body $run 'APPROVE' 'b23l1 decision on B')
    if ($null -eq $resp -or [int]$resp.status -ne 202) {
        throw "B 侧确认 v2 期望 HTTP 202，实得 status=$($resp.status) body=$($resp.text)"
    }
    $body = $null
    try { $body = $resp.text | ConvertFrom-Json } catch { $body = $null }
    if ($null -eq $body -or [string]$body.outcome -ne 'APPROVED') {
        throw "B 侧确认未被接受：outcome='$($body.outcome)' body=$($resp.text)"
    }
    $newRunId = [string]$body.newRunId
    if ([string]::IsNullOrWhiteSpace($newRunId)) { throw "B 侧 APPROVED 响应缺少 newRunId：$($resp.text)" }

    # 全量会话流等新 run 终态，并做"恰一次"计数：tool_start/tool_result 用 payload.toolCallId 过滤。
    $framesB = Read-ConversationToTerminal $BaseB $run.sessionId 0 $newRunId 'dec-B' 120
    $seqsB = Seq-List $framesB
    Assert-StrictlyIncreasing $seqsB 'B 侧会话流'
    $starts = Count-Deltas $framesB 'tool_start' $toolCallId
    if ($starts -ne 1) { throw "续跑 tool_start 期望恰 1 个 delta，实得 $starts（toolCallId=$toolCallId）" }
    $results = Count-Deltas $framesB 'tool_result' $toolCallId
    if ($results -ne 1) { throw "续跑 tool_result 期望恰 1 个 delta，实得 $results（toolCallId=$toolCallId）" }
    $newTerminals = @($framesB | Where-Object { (Test-TerminalDelta $_) -and [string]$_.runId -eq $newRunId })
    if ($newTerminals.Count -ne 1) { throw "新 run 终态 delta 期望恰 1 个，实得 $($newTerminals.Count)" }

    # 双实例 reattach 都能收到终态：A 侧从挂起快照 coveredSeq 再挂一次。
    $framesA = Read-ConversationToTerminal $BaseA $run.sessionId $cursor $newRunId 'dec-A-done' 120
    $seqsA = Seq-List $framesA
    Assert-StrictlyIncreasing $seqsA 'A 侧重挂会话流'
    foreach ($s in $seqsA) { if ([int64]$s -le $cursor) { throw "A 侧重挂事件未推进：eventSeq=$s cursor=$cursor" } }
    $expectedTail = @($seqsB | Where-Object { [int64]$_ -gt $cursor }) -join ','
    if (($seqsA -join ',') -ne $expectedTail) {
        throw "A 侧从 cursor=$cursor 重挂差量与 B 全量尾部不一致：A=$($seqsA -join ',') 期望=$expectedTail"
    }
    Ok $name
}

function Case-Suspend-Decision-Concurrent {
    $name = 'suspend-decision-concurrent（新协议：同卡同版本双路并发确认，恰一胜）'
    $run = New-SuspendedExportRun 'b23l1-conc-' 'conc-A'
    $bodyObj = New-ConfirmV2Body $run 'APPROVE' 'b23l1 concurrent decision'
    $fireAt = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds() + 2000
    $jobA = Start-PostJob $BaseA '/api/ai/confirm' $bodyObj $fireAt
    $jobB = Start-PostJob $BaseB '/api/ai/confirm' $bodyObj $fireAt
    $null = Wait-Job -Job @($jobA, $jobB) -Timeout 60
    $errA = @()
    $errB = @()
    $rA = Receive-Job $jobA -ErrorAction SilentlyContinue -ErrorVariable errA
    $rB = Receive-Job $jobB -ErrorAction SilentlyContinue -ErrorVariable errB
    Remove-Job $jobA, $jobB -Force -ErrorAction SilentlyContinue

    $all = @($rA, $rB) | Where-Object { $null -ne $_ }
    $winners = @()
    $losers = @()
    foreach ($item in $all) {
        $b = $null
        try { $b = $item.text | ConvertFrom-Json } catch { $b = $null }
        $outcome = if ($null -ne $b) { [string]$b.outcome } else { '' }
        if ([int]$item.status -eq 202 -and $outcome -eq 'APPROVED') { $winners += $item; continue }
        if (([int]$item.status -eq 200 -and $outcome -eq 'ALREADY_SETTLED') -or
            ([int]$item.status -eq 409 -and @('CLAIM_HELD', 'VERSION_MISMATCH', 'STALE_CARD', 'CONFLICT') -contains $outcome)) {
            $losers += $item; continue
        }
        $errText = (@($errA) + @($errB)) | ForEach-Object { $_.Exception.Message }
        throw ("并发确认出现非预期状态/结局：HTTP $($item.status) outcome='$outcome' body=$($item.text)；" +
            "作业错误：" + ($errText -join ' || '))
    }
    if ($winners.Count -ne 1 -or $losers.Count -ne 1) {
        throw ("并发确认期望恰一胜（202 APPROVED）一败（409 CLAIM_HELD/VERSION_MISMATCH/STALE_CARD 或 200 ALREADY_SETTLED），" +
            "实得状态 [" + (($all | ForEach-Object { $_.status }) -join ',') + "]，体：" + (($all | ForEach-Object { $_.text }) -join ' || ') + "）")
    }
    $winBody = $winners[0].text | ConvertFrom-Json
    $newRunId = [string]$winBody.newRunId
    if ([string]::IsNullOrWhiteSpace($newRunId)) { throw "并发胜方缺少 newRunId：$($winners[0].text)" }

    $framesB = Read-ConversationToTerminal $BaseB $run.sessionId 0 $newRunId 'conc-B' 120
    $seqs = Seq-List $framesB
    Assert-StrictlyIncreasing $seqs '并发后会话流'
    $starts = Count-Deltas $framesB 'tool_start' $run.toolCallId
    if ($starts -ne 1) { throw "tool_start 期望恰 1 个 delta，实得 $starts" }
    $results = Count-Deltas $framesB 'tool_result' $run.toolCallId
    if ($results -ne 1) { throw "tool_result 期望恰 1 个 delta，实得 $results" }
    $newTerminals = @($framesB | Where-Object { (Test-TerminalDelta $_) -and [string]$_.runId -eq $newRunId })
    if ($newTerminals.Count -ne 1) { throw "并发胜方新 run 终态 delta 期望恰 1 个，实得 $($newTerminals.Count)" }
    Ok $name
}

function Convert-ConfirmResponse($resp) {
    $body = $null
    if ($null -ne $resp -and -not [string]::IsNullOrWhiteSpace([string]$resp.text)) {
        try { $body = $resp.text | ConvertFrom-Json } catch { $body = $null }
    }
    return @{
        status = if ($null -ne $resp) { [int]$resp.status } else { 0 }
        ok = if ($null -ne $resp) { [bool]$resp.ok } else { $false }
        text = if ($null -ne $resp) { [string]$resp.text } else { '' }
        body = $body
        outcome = if ($null -ne $body) { [string]$body.outcome } else { '' }
        code = if ($null -ne $body) { [string]$body.code } else { '' }
        newRunId = if ($null -ne $body) { [string]$body.newRunId } else { '' }
        cardStatus = if ($null -ne $body) { [string]$body.cardStatus } else { '' }
    }
}

# 全量会话流（cursor=0）到指定 run 终态；finalRunId 缺省 = 原 runId。
function Read-RunFullToTerminal($base, $runId, $tag, [int]$timeoutSec = 120, [string]$finalRunId = '') {
    $cid = Get-ConversationIdFromRunId $runId
    $stop = if ([string]::IsNullOrWhiteSpace($finalRunId)) { $runId } else { $finalRunId }
    $deltas = Read-ConversationToTerminal $base $cid 0 $stop $tag $timeoutSec
    return $deltas
}

# 审批一轮挂起（确认 v2）并等新 run 终态；返回全量 ConversationDelta 数组与新 runId。
function Approve-SuspendedRun($base, $run, $tag, $reason) {
    $approve = PostJson $base '/api/ai/confirm' (New-ConfirmV2Body $run 'APPROVE' $reason)
    $parsed = Convert-ConfirmResponse $approve
    if ($parsed.status -ne 202 -or $parsed.outcome -ne 'APPROVED') {
        throw "确认 v2 被拒：HTTP $($parsed.status) outcome='$($parsed.outcome)' body=$($parsed.text)"
    }
    $finalRunId = if ([string]::IsNullOrWhiteSpace($parsed.newRunId)) { $run.runId } else { $parsed.newRunId }
    $full = Read-ConversationToTerminal $base $run.sessionId 0 $finalRunId $tag 120
    if ($null -eq (@($full | Where-Object { (Test-TerminalDelta $_) -and [string]$_.runId -eq $finalRunId }) | Select-Object -First 1)) {
        throw "未收到新 run 终态（expected=$finalRunId）"
    }
    return , $full
}

# 单轮竞态判定（ConversationDelta 口径）：命中 = 恰一个 RESOURCE_LOCKED
# （payload.status=BLOCKED / payload.outcome=blocked / executed=false）
# + 恰一个真实执行 + 两轮台账合计 1 + 作业数 1。否则返回 Hit=false（竞态窗口没重叠，不是系统错）。
function Test-ResourceLockRound($fullA, $fullB, $detailA, $detailB, $jobsCount) {
    $all = @($fullA) + @($fullB)
    $locked = @($all | Where-Object {
        (Get-DeltaKind $_) -eq 'tool_result' -and [string](Get-DeltaPayloadValue $_ 'code') -eq 'RESOURCE_LOCKED'
    })
    $executed = @($all | Where-Object {
        (Get-DeltaKind $_) -eq 'tool_result' -and [bool](Get-DeltaPayloadValue $_ 'executed')
    })
    $sum = [int]$detailA.ledgerCounts.start_export + [int]$detailB.ledgerCounts.start_export
    $lockShapeOk = $false
    $lockShown = '-'
    if ($locked.Count -eq 1) {
        $lf = $locked[0]
        $lStatus = [string](Get-DeltaPayloadValue $lf 'status')
        $lOutcome = [string](Get-DeltaPayloadValue $lf 'outcome')
        $lExecuted = [bool](Get-DeltaPayloadValue $lf 'executed')
        $lockShapeOk = ($lStatus -eq 'BLOCKED' -and $lOutcome -eq 'blocked' -and -not $lExecuted)
        $lockShown = "status=$lStatus/outcome=$lOutcome/executed=$lExecuted"
    }
    $hit = ($locked.Count -eq 1 -and $lockShapeOk -and $executed.Count -eq 1 -and $sum -eq 1 -and [int]$jobsCount -eq 1)
    return @{
        Hit = $hit
        Shape = ("locked=$($locked.Count)[$lockShown] executed=$($executed.Count) ledgerSum=$sum jobs=$jobsCount")
    }
}

# 竞态重试编排（I-2）：最多 $maxRounds 轮；任一命中即 PASS，全未命中 → SKIP（行为可能完全正确）。
# $roundRunner 是无参/单参脚本块，返回 Test-ResourceLockRound 的结果（@{Hit;Shape}）。
function Invoke-ResourceLockRace($roundRunner, [int]$maxRounds = 3) {
    $shapes = @()
    for ($i = 1; $i -le $maxRounds; $i++) {
        $r = & $roundRunner $i
        $shapes += ("R$i[" + [string]$r.Shape + "]")
        if ([bool]$r.Hit) {
            return @{ Result = 'PASS'; Rounds = $i; Shapes = $shapes }
        }
    }
    return @{ Result = 'SKIP'; Rounds = $maxRounds; Shapes = $shapes }
}

function Case-Resource-Lock {
    $name = 'resource-lock（批③：同 task 双 start_export 恰一个执行、恰一个 RESOURCE_LOCKED）'
    if ($SharedDb) {
        Say '  resource-lock：-SharedDb 已开 ⇒ 跨实例共享库变体（最多 3 轮，命中即 PASS；3 轮均未命中判 SKIP）'
        $race = Case-Resource-Lock-Shared
        if ($race -eq 'SKIP') {
            Skip $name '竞态窗口未命中（3/3），跨实例资源互斥证据以 H3 确定性变体为准'
            return
        }
    } else {
        Say '  resource-lock：未开 -SharedDb ⇒ 走 H3 确定性预置锁变体（跨实例共享库版需 -SharedDb）'
        Case-Resource-Lock-Preset
    }
    Ok $name
}

# H3：真 Redis 预置 ai:lock:job:<taskId>:EXPORT，单侧发起 start_export 必得 blocked/RESOURCE_LOCKED；
# DEL 后同一任务重跑成功。不依赖 SharedDb（任务/执行都在 A 侧）。
function Case-Resource-Lock-Preset {
    $run = New-SuspendedExportRun 'b23l1-lock-' 'lock-A'
    $lockKey = 'ai:lock:job:' + $run.taskId + ':EXPORT'
    Say ("  H3：预置资源锁 " + $lockKey + " = 1|other-instance（PX 60000）")
    Invoke-RedisWrite @('SET', $lockKey, '1|other-instance', 'PX', '60000') | Out-Null
    try {
        $blockedFrames = Approve-SuspendedRun $BaseA $run 'lock-A-blocked' 'b23l1 resource-lock preset'
        $tr = @($blockedFrames | Where-Object {
            (Get-DeltaKind $_) -eq 'tool_result' -and [string](Get-DeltaPayloadValue $_ 'toolCallId') -eq $run.toolCallId
        })
        if ($tr.Count -ne 1) { throw "预置锁场景 tool_result delta 期望 1 个，实得 $($tr.Count)" }
        $f = $tr[0]
        $fCode = [string](Get-DeltaPayloadValue $f 'code')
        $fStatus = [string](Get-DeltaPayloadValue $f 'status')
        $fOutcome = [string](Get-DeltaPayloadValue $f 'outcome')
        $fExecuted = [bool](Get-DeltaPayloadValue $f 'executed')
        $fRetryable = [bool](Get-DeltaPayloadValue $f 'retryable')
        if ($fCode -ne 'RESOURCE_LOCKED') {
            throw "预置锁场景期望 code=RESOURCE_LOCKED，实得 '$fCode'（status=$fStatus outcome=$fOutcome）"
        }
        if ($fStatus -ne 'BLOCKED') { throw "预置锁场景 status 期望 BLOCKED，实得 '$fStatus'" }
        if ($fOutcome -ne 'blocked') { throw "预置锁场景 outcome 期望 blocked，实得 '$fOutcome'" }
        if ($fExecuted) { throw 'RESOURCE_LOCKED delta 不应 executed=true（被锁=未执行）' }
        if (-not $fRetryable) { throw 'RESOURCE_LOCKED 应 retryable=true（等锁可重试）' }

        $detail = (GetJson $BaseA ('/api/ai/runs/' + $run.runId)).data
        if ([int]$detail.ledgerCounts.start_export -ne 0) {
            throw "被锁调用不应进执行台账：ledgerCounts.start_export=$($detail.ledgerCounts.start_export)"
        }
        $jobsBlocked = @((GetJson $BaseA ('/api/tasks/' + $run.taskId + '/jobs')).data)
        if ($jobsBlocked.Count -ne 0) { throw "被锁调用不应创建作业：jobs=$($jobsBlocked.Count)" }

        Invoke-RedisWrite @('DEL', $lockKey) | Out-Null
        Say '  已删除预置锁，同一任务重跑 start_export'
        $run2 = New-SuspendedExportRun 'b23l1-lock-' 'lock-A-ok' $run.taskId
        $okFrames = Approve-SuspendedRun $BaseA $run2 'lock-A-ok-done' 'b23l1 resource-lock rerun'
        $tr2 = @($okFrames | Where-Object {
            (Get-DeltaKind $_) -eq 'tool_result' -and [string](Get-DeltaPayloadValue $_ 'toolCallId') -eq $run2.toolCallId
        })
        if ($tr2.Count -ne 1) { throw "解锁后 tool_result delta 期望 1 个，实得 $($tr2.Count)" }
        $okDelta = $tr2[0]
        $okExecuted = [bool](Get-DeltaPayloadValue $okDelta 'executed')
        $okCode = [string](Get-DeltaPayloadValue $okDelta 'code')
        $okOutcome = [string](Get-DeltaPayloadValue $okDelta 'outcome')
        if (-not $okExecuted) {
            throw "解锁后工具应真实执行（executed=true），实得 code=$okCode outcome=$okOutcome"
        }
        if ($okOutcome -ne 'ok') { throw "解锁后 outcome 期望 ok，实得 '$okOutcome'" }
        $detail2 = (GetJson $BaseA ('/api/ai/runs/' + $run2.runId)).data
        if ([int]$detail2.ledgerCounts.start_export -ne 1) {
            throw "解锁后台账 start_export 期望 1，实得 $($detail2.ledgerCounts.start_export)"
        }
        $jobsOk = @((GetJson $BaseA ('/api/tasks/' + $run.taskId + '/jobs')).data)
        if ($jobsOk.Count -ne 1) { throw "解锁后作业数期望 1，实得 $($jobsOk.Count)" }
        if (-not (Wait-RedisKeyGone $lockKey 10)) {
            throw "执行完成后资源锁未释放：$lockKey=$(Invoke-RedisCommand @('GET', $lockKey))"
        }
    } finally {
        # 预置锁清理（成败都清；幂等）
        try { Invoke-RedisWrite @('DEL', $lockKey) | Out-Null } catch { }
    }
}

# SharedDb 每轮新建一个共享任务（新任务 = 干净的 jobs=1 判据，不被上一轮的作业污染），
# 并先在 B 侧确认可见（看不到 = SharedDb 未生效，立即点名 L-12 边界）。
function New-SharedExportTask($prefix) {
    $taskTitle = $prefix + [guid]::NewGuid().ToString('N').Substring(0, 8)
    $taskResp = PostJson $BaseA '/api/tasks' @{ type = 'EXPORT'; title = $taskTitle }
    $taskText = if ($null -ne $taskResp) { [string]$taskResp.text } else { '' }
    if ($null -eq $taskResp -or -not $taskResp.ok) { throw "SharedDb：创建共享任务失败 HTTP $($taskResp.status) $taskText" }
    $taskBody = $null
    try { $taskBody = $taskText | ConvertFrom-Json } catch { $taskBody = $null }
    $taskId = $null
    if ($null -ne $taskBody -and $null -ne $taskBody.data -and $null -ne $taskBody.data.id) { $taskId = [int64]$taskBody.data.id }
    if ($null -eq $taskId -or $taskId -le 0) { throw "SharedDb：创建共享任务响应缺少 data.id：$taskText" }
    $defsResp = PostJson $BaseA ("/api/tasks/" + $taskId + "/select-defs") @{ defCodes = @('CURRENCY') }
    if ($null -eq $defsResp -or -not $defsResp.ok) { throw "SharedDb：select-defs 失败 HTTP $($defsResp.status) $($defsResp.text)" }
    try { $null = GetJson $BaseB ('/api/tasks/' + $taskId) } catch {
        throw ("SharedDb 未生效：B 侧看不到任务 #$taskId（" + $_.Exception.Message +
            "）。请确认 -SharedDb（H2 AUTO_SERVER、绝对路径）或改用 H3 变体（不加 -SharedDb）。")
    }
    return $taskId
}

# 跨实例单轮：每轮新任务 + A/B 各一个新 run，同刻发令 → 锁竞态；返回 Test-ResourceLockRound 结果。
# 基础设施错误（批准非 200 / 缺终帧 / 锁不释放）直接抛；"窗口没重叠"只算 miss，不抛。
function Invoke-ResourceLockSharedRound($round) {
    $taskId = New-SharedExportTask ("b23l1-lock-shared-r$round-")
    # 同 taskId 的两条消息必须互异（桩的会话指纹 = 首条 user 消息文本）：加后缀但不引入前置数字，
    # extractTaskId 仍取到同一个 taskId；否则后到的一条会因 bucket.used 已占 TC16-EXPORT 退化为文本轮。
    $runA = New-SuspendedExportRun ("b23l1-lockA$round-") ("lock-shared-A$round") $taskId $BaseA '（共享库并发 A 侧）'
    $runB = New-SuspendedExportRun ("b23l1-lockB$round-") ("lock-shared-B$round") $taskId $BaseB '（共享库并发 B 侧）'
    Say ("  第 $round 轮：task=#$taskId；A run=" + $runA.runId + "；B run=" + $runB.runId)

    $fireAt = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds() + 2000
    $jobA = Start-PostJob $BaseA '/api/ai/confirm' (New-ConfirmV2Body $runA 'APPROVE' "b23l1 shared lock r$round A") $fireAt
    $jobB = Start-PostJob $BaseB '/api/ai/confirm' (New-ConfirmV2Body $runB 'APPROVE' "b23l1 shared lock r$round B") $fireAt
    $null = Wait-Job -Job @($jobA, $jobB) -Timeout 60
    $errA = @(); $errB = @()
    $rA = Receive-Job $jobA -ErrorAction SilentlyContinue -ErrorVariable errA
    $rB = Receive-Job $jobB -ErrorAction SilentlyContinue -ErrorVariable errB
    Remove-Job $jobA, $jobB -Force -ErrorAction SilentlyContinue
    $finalRunA = ''
    $finalRunB = ''
    foreach ($side in @(@{ r = $rA; e = $errA; s = 'A' }, @{ r = $rB; e = $errB; s = 'B' })) {
        $parsed = Convert-ConfirmResponse $side.r
        if ($null -eq $side.r -or $parsed.status -ne 202 -or $parsed.outcome -ne 'APPROVED') {
            $msg = if (@($side.e).Count -gt 0) { ($side.e | ForEach-Object { $_.Exception.Message }) -join ' | ' } else { '（无作业错误）' }
            throw ("Shared 资源锁（第 $round 轮）：$($side.s) 侧确认失败：HTTP $($parsed.status) outcome='$($parsed.outcome)' body=$($parsed.text) $msg")
        }
        if ([string]$side.s -eq 'A') { $finalRunA = $parsed.newRunId } else { $finalRunB = $parsed.newRunId }
        if ([string]::IsNullOrWhiteSpace($parsed.newRunId)) { throw "Shared 资源锁（第 $round 轮）：$($side.s) 侧 APPROVED 缺少 newRunId" }
    }

    $fullA = Read-RunFullToTerminal $BaseA $runA.runId ("lock-shared-A-r$round") 120 $finalRunA
    $fullB = Read-RunFullToTerminal $BaseB $runB.runId ("lock-shared-B-r$round") 120 $finalRunB
    if ($null -eq (@($fullA | Where-Object { (Test-TerminalDelta $_) -and [string]$_.runId -eq $finalRunA }) | Select-Object -First 1)) {
        throw "Shared 资源锁（第 $round 轮）：A 侧未收到新 run 终态（finalRunId=$finalRunA）"
    }
    if ($null -eq (@($fullB | Where-Object { (Test-TerminalDelta $_) -and [string]$_.runId -eq $finalRunB }) | Select-Object -First 1)) {
        throw "Shared 资源锁（第 $round 轮）：B 侧未收到新 run 终态（finalRunId=$finalRunB）"
    }

    $dA = (GetJson $BaseA ('/api/ai/runs/' + $runA.runId)).data
    $dB = (GetJson $BaseB ('/api/ai/runs/' + $runB.runId)).data
    $jobs = @((GetJson $BaseA ('/api/tasks/' + $taskId + '/jobs')).data)
    $result = Test-ResourceLockRound $fullA $fullB $dA $dB $jobs.Count

    if ([bool]$result.Hit) {
        $lockKey = 'ai:lock:job:' + $taskId + ':EXPORT'
        if (-not (Wait-RedisKeyGone $lockKey 10)) {
            throw "执行完成后资源锁未释放：$lockKey=$(Invoke-RedisCommand @('GET', $lockKey))"
        }
    }
    return $result
}

# 跨实例变体（-SharedDb）：I-2 裁决 —— 两段临界区都是毫秒级，可能不重叠 ⇒ 最多重试 3 轮；
# 任一命中即 PASS，3 轮全未命中判 SKIP（不等于系统错，证据以 H3 确定性变体为准）。
function Case-Resource-Lock-Shared {
    $race = Invoke-ResourceLockRace { param($i) Invoke-ResourceLockSharedRound $i } 3
    foreach ($shape in $race.Shapes) { Say ('  竞态观察：' + $shape) }
    if ($race.Result -eq 'PASS') {
        Say ('  Shared 竞态命中：第 ' + $race.Rounds + ' 轮')
        return 'PASS'
    }
    return 'SKIP'
}

function Case-Idempotency {
    $name = 'idempotency（新协议：同卡二次确认 v2 → 200 ALREADY_SETTLED，执行/台账仍恰一次）'
    $run = New-SuspendedExportRun 'b23l1-idem-' 'idem-A'
    $full = Approve-SuspendedRun $BaseA $run 'idem-A' 'b23l1 idempotency first'
    $tr = @($full | Where-Object {
        (Get-DeltaKind $_) -eq 'tool_result' -and [string](Get-DeltaPayloadValue $_ 'toolCallId') -eq $run.toolCallId
    })
    if ($tr.Count -ne 1) { throw "首次决策 tool_result delta 期望 1 个，实得 $($tr.Count)" }
    $firstTr = $tr[0]
    if (-not [bool](Get-DeltaPayloadValue $firstTr 'executed')) {
        throw "首次决策应真实执行（executed=true），实得 code=$(Get-DeltaPayloadValue $firstTr 'code')"
    }
    $detail1 = (GetJson $BaseA ('/api/ai/runs/' + $run.runId)).data
    if ([int]$detail1.ledgerCounts.start_export -ne 1) {
        throw "首次执行后台账 start_export 期望 1，实得 $($detail1.ledgerCounts.start_export)"
    }
    $jobs1 = @((GetJson $BaseA ('/api/tasks/' + $run.taskId + '/jobs')).data)
    if ($jobs1.Count -ne 1) { throw "首次执行后作业数期望 1，实得 $($jobs1.Count)" }

    # 第二次：同一 runId/cardId/expectedVersion 打 B（卡已结算，不触碰任务库/不派发新 run）。
    $dup = PostJson $BaseB '/api/ai/confirm' (New-ConfirmV2Body $run 'APPROVE' 'b23l1 idempotency duplicate')
    $dupParsed = Convert-ConfirmResponse $dup
    if ($dupParsed.status -ne 200 -or $dupParsed.outcome -ne 'ALREADY_SETTLED') {
        throw "二次确认期望 HTTP 200 outcome=ALREADY_SETTLED，实得 status=$($dupParsed.status) outcome='$($dupParsed.outcome)' body=$($dupParsed.text)"
    }
    $finalRunId = $dupParsed.newRunId
    if ([string]::IsNullOrWhiteSpace($finalRunId)) { throw "ALREADY_SETTLED 响应缺少 newRunId：$($dupParsed.text)" }

    $detail2 = (GetJson $BaseA ('/api/ai/runs/' + $run.runId)).data
    if ([int]$detail2.ledgerCounts.start_export -ne 1) {
        throw "二次决策后台账 start_export 仍应 1，实得 $($detail2.ledgerCounts.start_export)"
    }
    $jobs2 = @((GetJson $BaseA ('/api/tasks/' + $run.taskId + '/jobs')).data)
    if ($jobs2.Count -ne 1) { throw "二次决策后作业数仍应 1，实得 $($jobs2.Count)" }

    $full2 = Read-ConversationToTerminal $BaseA $run.sessionId 0 $finalRunId 'idem-A-after' 60
    $starts = Count-Deltas $full2 'tool_start' $run.toolCallId
    if ($starts -ne 1) { throw "二次决策后 tool_start 仍应恰 1，实得 $starts" }
    $results = Count-Deltas $full2 'tool_result' $run.toolCallId
    if ($results -ne 1) { throw "二次决策后 tool_result 仍应恰 1，实得 $results" }

    # 新协议幂等索引只读取证：ai:idem:{c:<cid>}:<runId>，field = <runId>:<toolCallId>，
    # 与台账键同会话槽；否则 IDEM_PUSH 在 Cluster 上 CROSSSLOT（炸点在副作用已执行之后）。
    $idemField = $run.runId + ':' + $run.toolCallId
    $idemKey = 'ai:idem:' + (Get-RunTag $run.runId)
    $idemVal = Invoke-RedisCommand @('HGET', $idemKey, $idemField)
    if ([string]::IsNullOrWhiteSpace([string]$idemVal)) {
        throw "幂等索引缺失：HGET $idemKey $idemField 为空"
    }
    Ok $name
}

# instance-kill 的「恰一次」中间证据（批③ TARGET_INVALID 前置拦截后新增形态乙）：
#   形态甲（共享库/生产形态）：台账恰 1 条且 executedBy=接管实例；
#   形态乙（H2 隔离，L-12 边界）：台账 0 条 + 全量回放里该 toolCallId 有 TARGET_INVALID 帧
#     （status=BLOCKED、executed=false）—— 证明是设计内前置拦截，不是丢消息/没执行。
# 返回 'A' / 'B'；其它组合抛错并带实得细节。抽成函数是为了离线用伪造帧序列验两形态。
function Assert-KillTakeoverEvidence($ledger, $full, $toolCallId, $bInstanceId, $ledgerCount) {
    $entries = @($ledger)
    if ($entries.Count -gt 1) {
        throw "台账该 toolCallId 期望 0 或 1 条（形态乙/甲），实得 $($entries.Count)"
    }
    if ($entries.Count -eq 1) {
        if ([string]$entries[0].executedBy -ne $bInstanceId) {
            throw "台账形态甲要求 executedBy=接管实例 $bInstanceId，实得 $($entries[0].executedBy)"
        }
        if ([int]$ledgerCount -ne 1) {
            throw "台账形态甲要求 ledgerCounts.start_export=1，实得 $ledgerCount"
        }
        return 'A'
    }
    $blocked = @($full | Where-Object {
        (Get-DeltaKind $_) -eq 'tool_result' -and
        [string](Get-DeltaPayloadValue $_ 'toolCallId') -eq $toolCallId -and
        [string](Get-DeltaPayloadValue $_ 'code') -eq 'TARGET_INVALID'
    })
    if ($blocked.Count -ne 1) {
        $seen = @($full | Where-Object { (Get-DeltaKind $_) -eq 'tool_result' } | ForEach-Object {
            "code=$(Get-DeltaPayloadValue $_ 'code')/status=$(Get-DeltaPayloadValue $_ 'status')/executed=$(Get-DeltaPayloadValue $_ 'executed')"
        })
        throw ("台账 0 条但未找到恰 1 个 TARGET_INVALID 拦截（实得 tool_result：" + ($seen -join '; ') + "）")
    }
    $bf = $blocked[0]
    $bfStatus = [string](Get-DeltaPayloadValue $bf 'status')
    if ($bfStatus -ne 'BLOCKED') {
        throw "TARGET_INVALID delta status 期望 BLOCKED，实得 '$bfStatus'"
    }
    if ([bool](Get-DeltaPayloadValue $bf 'executed')) {
        throw 'TARGET_INVALID delta 不应 executed=true（前置拦截 = 未执行）'
    }
    return 'B'
}

function Case-Instance-Kill {
    $name = 'instance-kill（新协议：杀真 A 后 B 从会话快照确认并接管续跑；中间证据两形态）'
    if ($NoStart) {
        Skip $name '-NoStart：实例不是本脚本起的，无法按名字精确 kill（Stop-Child 只动自己的子进程）'
        return
    }
    try { $null = GetJson $BaseA '/api/ai/health' } catch {
        Skip $name ('instance-a 不可达（可能已被前序终止性用例杀掉）：' + $_.Exception.Message)
        return
    }
    $run = New-SuspendedExportRun 'b23l1-kill-' 'kill-A'
    $runId = $run.runId
    $toolCallId = $run.toolCallId
    $cursor = [int64]$run.coveredSeq

    $healthB = GetJson $BaseB '/api/ai/health'
    $bInstanceId = [string]$healthB.instanceId
    if ([string]::IsNullOrWhiteSpace($bInstanceId)) { throw 'B 侧 /health 缺少 instanceId' }

    Stop-Child 'instance-a'
    Say ('  已强杀 instance-a（脚本隔离 PID）；B 侧 instanceId=' + $bInstanceId)

    # 杀 A 后 B 从 Redis 会话快照/待决事实重建挂起轮（旧 /runs/current 已删除）。
    $snapshot = Wait-ConversationSnapshot $BaseB $run.sessionId {
        param($s)
        if ([string]$s.activeRunId -ne $runId) { return $false }
        if ([string]$s.runStatus -ne 'SUSPENDED') { return $false }
        foreach ($c in @($s.pendingCards)) {
            if ([string]$c.toolCallId -eq $toolCallId) { return $true }
        }
        return $false
    } 15 ("B 侧杀 A 后快照 runId=$runId")
    $card = @($snapshot.pendingCards | Where-Object { [string]$_.toolCallId -eq $toolCallId }) | Select-Object -First 1
    if ($null -eq $card) { throw "B 侧快照 pendingCards 未列出 toolCallId=$toolCallId" }
    if ((Convert-ToLong $snapshot.coveredSeq) -le 0) { throw "B 侧快照 coveredSeq 非正：$($snapshot.coveredSeq)" }
    $pendingResp = Invoke-ApiRequest 'GET' $BaseB ('/api/ai/pending/' + $runId)
    if ($pendingResp.status -ne 200 -or $null -eq $pendingResp.json) {
        throw "B 侧 /api/ai/pending/$runId 读取失败：HTTP $($pendingResp.status) $($pendingResp.text)"
    }
    $pendingItems = @($pendingResp.json.data)
    if (@($pendingItems | Where-Object { [string]$_.toolCallId -eq $toolCallId }).Count -lt 1) {
        throw "B 侧 /pending/$runId 未列出待决条目 $toolCallId"
    }

    $resp = PostJson $BaseB '/api/ai/confirm' (New-ConfirmV2Body $run 'APPROVE' 'b23l1 instance-kill')
    $parsed = Convert-ConfirmResponse $resp
    if ($parsed.status -ne 202 -or $parsed.outcome -ne 'APPROVED') {
        throw "B 侧确认 v2 期望 HTTP 202 APPROVED，实得 status=$($parsed.status) outcome='$($parsed.outcome)' body=$($parsed.text)"
    }
    $newRunId = $parsed.newRunId
    if ([string]::IsNullOrWhiteSpace($newRunId)) { throw "B 侧 APPROVED 响应缺少 newRunId：$($parsed.text)" }

    $tail = Read-ConversationToTerminal $BaseB $run.sessionId $cursor $newRunId 'kill-B' $KillTakeoverTimeoutSec
    $tailSeqs = Seq-List $tail
    Assert-StrictlyIncreasing $tailSeqs 'B 侧接管会话流'
    if ($tailSeqs.Count -gt 0 -and [int64]$tailSeqs[0] -le $cursor) { throw "接管增量起点未超过 cursor：first=$($tailSeqs[0]) cursor=$cursor" }
    $full = Read-ConversationToTerminal $BaseB $run.sessionId 0 $newRunId 'kill-B-full' 60
    $starts = Count-Deltas $full 'tool_start' $toolCallId
    if ($starts -ne 1) { throw "接管续跑 tool_start 期望恰 1 个 delta（全量），实得 $starts" }
    $results = Count-Deltas $full 'tool_result' $toolCallId
    if ($results -ne 1) { throw "接管续跑 tool_result 期望恰 1 个 delta（全量），实得 $results" }

    # 「恰一次」的中间证据两形态（批③ ToolTargetResolver 前置拦截后新增形态乙）：
    #   甲：台账恰 1 条且 executedBy=B（共享库/生产形态）；
    #   乙：台账 0 条 + 全量回放里该 toolCallId 有 TARGET_INVALID / status=BLOCKED / executed=false
    #       （L-12 H2 隔离：B 库无此任务，设计内拦截 = 闭环证据，不占 claim/不写台账/不执行）。
    # 字段依据：SseChatEmitter#toolResult（code/status/executed）、ToolOutcome.CODE_TARGET_INVALID、
    # ResumeService#describe（ledger/ledgerCounts）与 RunStore#appendLedger（executedBy）。
    $detail = (GetJson $BaseB ('/api/ai/runs/' + $runId)).data
    if ($null -eq $detail) { throw "B 侧 /runs/$runId 返回空" }
    $ledger = @($detail.ledger | Where-Object { $_.toolCallId -eq $toolCallId })
    $form = Assert-KillTakeoverEvidence $ledger $full $toolCallId $bInstanceId ([int]$detail.ledgerCounts.start_export)
    if ($form -eq 'A') {
        Say ('  台账形态甲（执行落账）：1 条，executedBy=B（' + $bInstanceId + '）')
    } else {
        Say ('  台账形态乙（L-12 边界：B 库无任务，ToolTargetResolver 前置拦截即闭环证据）：TARGET_INVALID/status=BLOCKED/executed=false，台账 0 条')
    }
    Ok $name
}

function Case-Lease-Scripts {
    $name = 'lease-scripts（新协议：会话槽键族/事件流/req/确认 v2 版本冲突/fence+RELEASE 取证）'
    if ($NoStart) {
        Skip $name '-NoStart：无法 kill 实例制造接管真空'
        return
    }
    try { $null = GetJson $BaseA '/api/ai/health' } catch {
        Skip $name ('instance-a 不可达（可能已被前序终止性用例杀掉）：' + $_.Exception.Message)
        return
    }
    $hA = GetJson $BaseA '/api/ai/health'
    $hB = GetJson $BaseB '/api/ai/health'
    if (-not [bool]$hA.leaseOk) { throw 'A 侧 /health leaseOk=false（真 Redis 租约设施不可用）' }
    if (-not [bool]$hB.leaseOk) { throw 'B 侧 /health leaseOk=false（真 Redis 租约设施不可用）' }
    $bInstanceId = [string]$hB.instanceId

    $run = New-SuspendedExportRun 'b23l1-lease-' 'lease-A'
    $runId = $run.runId
    $toolCallId = $run.toolCallId
    $cursor = [int64]$run.coveredSeq

    # 新键族：会话事实/事件键 = ai:v1:{c:<cid>}:...；run 槽键 = <prefix>{c:<cid>}:<runId>，
    # 两类键因同一 hash tag `{c:<cid>}` 落同槽（跨键脚本合法）。
    $tag = Get-RunTag $runId
    $sessionTag = Get-SessionTag $run.sessionId
    $sessionBase = Get-SessionKeyBase $run.sessionId
    $keyRun = 'ai:run:' + $tag
    $keyRunState = 'ai:runstate:' + $tag
    $keyPending = 'ai:pending:' + $tag
    $keyClaim = 'ai:claim:' + $tag
    $keyLedger = 'ai:ledger:' + $tag
    $keyIdem = 'ai:idem:' + $tag
    $keyReq = 'ai:req:' + $tag
    $keyDecided = 'ai:decided:' + $tag
    $keyLease = 'ai:lease:run:' + $tag
    $keyFence = 'ai:fence:run:' + $tag
    $keyEpoch = 'ai:lease:epoch:' + $tag
    $keyCancel = 'ai:cancel:' + $tag
    $keyEvents = $sessionBase + ':events'
    $keyMeta = $sessionBase + ':meta'
    $keySnapshot = $sessionBase + ':snapshot'
    $keyTrim = $sessionBase + ':eventTrim'
    $keyAck = $sessionBase + ':ack:' + $runId
    $keyAttempt = $sessionBase + ':terminalAttempt:' + $runId
    $keyReceipt = $sessionBase + ':terminalReceipt:' + $runId
    $keySessionClaim = $sessionBase + ':claim'
    $keySessionClaimFence = $sessionBase + ':claim:fence'
    $keyClaimEpoch = 'ai:lease:epoch:' + $sessionTag + ':claim'
    $family = @(
        $keyRun, $keyRunState, $keyPending, $keyClaim, $keyLedger, $keyIdem, $keyReq, $keyDecided,
        $keyLease, $keyFence, $keyEpoch, $keyCancel, $keyEvents, $keyMeta, $keySnapshot, $keyTrim,
        $keyAck, $keyAttempt, $keyReceipt, $keySessionClaim, $keySessionClaimFence, $keyClaimEpoch
    )

    if ((Get-RedisSlot 'foo') -ne 12182 -or (Get-RedisSlot 'bar') -ne 5061) {
        throw ("slot 自检失败：foo/bar 期望 12182/5061，实得 " + (Get-RedisSlot 'foo') + "/" + (Get-RedisSlot 'bar') + "（CRC16 或 hash tag 实现不对，后续同槽判定不可信）")
    }
    $slots = @($family | ForEach-Object { Get-RedisSlot $_ } | Sort-Object -Unique)
    if ($slots.Count -ne 1) {
        $detailLines = ($family | ForEach-Object { "    $_ -> slot " + (Get-RedisSlot $_) }) -join "`n"
        throw ("新键族不同槽（期望同槽，实得 $($slots.Count) 个槽）：`n" + $detailLines)
    }
    $detail = (GetJson $BaseA ('/api/ai/runs/' + $runId)).data
    $leaseKey = [string]$detail.keys.lease
    if ([string]::IsNullOrWhiteSpace($leaseKey)) { throw 'A 侧 /runs 未给出续跑租约键（keys.lease）' }
    if ($leaseKey -ne $keyLease) {
        throw ("租约键形不符（服务端 keys.lease=$leaseKey，期望 $keyLease）：写新删旧/写旧删新会让续跑与回收落空")
    }
    if ([string]$detail.keys.fence -ne $keyFence) {
        throw ("fence 键形不符（服务端 keys.fence=$($detail.keys.fence)，期望 $keyFence）")
    }
    Say ("  新键族同槽证据：slot=" + $slots[0] + "（" + $family.Count + " 键：会话事件/快照/元数据 + run 槽 12 键）")

    # 真实写读：会话事件 Stream、meta.eventSeq、req 帧位都在新键形的 tagged 键上。
    $xlen = Invoke-RedisCommand @('XLEN', $keyEvents)
    if ($null -eq $xlen -or [int64]$xlen -lt 1) {
        throw ("会话事件 Stream 未落在 tagged 键：" + $keyEvents + " XLEN=" + $xlen)
    }
    $eventSeqRaw = Invoke-RedisCommand @('HGET', $keyMeta, 'eventSeq')
    if ([string]::IsNullOrWhiteSpace([string]$eventSeqRaw) -or [int64]$eventSeqRaw -le 0) {
        throw ("meta.eventSeq 未落在 tagged 键：" + $keyMeta + " eventSeq='" + $eventSeqRaw + "'")
    }
    $reqRaw = Invoke-RedisCommand @('HGET', $keyReq, $toolCallId)
    if ([string]::IsNullOrWhiteSpace([string]$reqRaw)) {
        throw ("请求帧位缺失：HGET " + $keyReq + " " + $toolCallId + " 为空")
    }
    Say ("  写读证据：XLEN " + $keyEvents + "=" + $xlen + "，meta.eventSeq=" + $eventSeqRaw + "，req(" + $keyReq + ") 位已置位")

    # 新协议：挂起期间不依赖"等待方持租"；先杀 A，再由 B 做确认 v2。
    Stop-Child 'instance-a'
    Say '  已强杀 instance-a（脚本隔离 PID；lease-scripts 为终止性用例）'

    # 版本冲突出口取证：expectedVersion+1 ⇒ 409 VERSION_MISMATCH，且不落决策/不执行。
    $badBody = New-ConfirmV2Body $run 'APPROVE' 'b23l1 lease-scripts stale version'
    $badBody.expectedVersion = [int]$run.cardVersion + 1
    $badResp = PostJson $BaseB '/api/ai/confirm' $badBody
    $badParsed = Convert-ConfirmResponse $badResp
    if ($badParsed.status -ne 409 -or $badParsed.outcome -ne 'VERSION_MISMATCH') {
        throw "错误版本确认期望 HTTP 409 VERSION_MISMATCH，实得 status=$($badParsed.status) outcome='$($badParsed.outcome)' body=$($badParsed.text)"
    }
    $decidedAfterBad = Invoke-RedisCommand @('HGET', $keyDecided, $toolCallId)
    if ($null -ne $decidedAfterBad -and -not [string]::IsNullOrWhiteSpace([string]$decidedAfterBad)) {
        throw "VERSION_MISMATCH 不应写 decided guard，实得 '$decidedAfterBad'"
    }

    $resp = PostJson $BaseB '/api/ai/confirm' (New-ConfirmV2Body $run 'APPROVE' 'b23l1 lease-scripts')
    $parsed = Convert-ConfirmResponse $resp
    if ($parsed.status -ne 202 -or $parsed.outcome -ne 'APPROVED') {
        throw "B 侧确认 v2 期望 HTTP 202 APPROVED，实得 status=$($parsed.status) outcome='$($parsed.outcome)' body=$($parsed.text)"
    }
    $newRunId = $parsed.newRunId
    if ([string]::IsNullOrWhiteSpace($newRunId)) { throw "B 侧 APPROVED 响应缺少 newRunId：$($parsed.text)" }

    $framesB = Read-ConversationToTerminal $BaseB $run.sessionId $cursor $newRunId 'lease-B' $KillTakeoverTimeoutSec
    $tailSeqs = Seq-List $framesB
    Assert-StrictlyIncreasing $tailSeqs 'B 侧接管会话流'
    if ($tailSeqs.Count -gt 0 -and [int64]$tailSeqs[0] -le $cursor) { throw "接管增量起点未超过 cursor：first=$($tailSeqs[0]) cursor=$cursor" }
    $full = Read-ConversationToTerminal $BaseB $run.sessionId 0 $newRunId 'lease-B-full' 60
    $starts = Count-Deltas $full 'tool_start' $toolCallId
    if ($starts -ne 1) { throw "接管续跑 tool_start 期望恰 1 个 delta（全量），实得 $starts" }
    $results = Count-Deltas $full 'tool_result' $toolCallId
    if ($results -ne 1) { throw "接管续跑 tool_result 期望恰 1 个 delta（全量），实得 $results" }

    $final = (GetJson $BaseB ('/api/ai/runs/' + $runId)).data
    $ledger = @($final.ledger | Where-Object { $_.toolCallId -eq $toolCallId })
    $form = Assert-KillTakeoverEvidence $ledger $full $toolCallId $bInstanceId ([int]$final.ledgerCounts.start_export)

    # FENCED-SET / 取号证据：fence 与 runEpoch 必须已落库且为正；台账实际执行时另需 ledger.epoch>0。
    $runEpoch = [int64]$final.snapshot.runEpoch
    $fenceKey = [string]$final.keys.fence
    $fenceVal = Invoke-RedisCommand @('GET', $fenceKey)
    $fenceShown = if ($null -eq $fenceVal) { '(nil)' } else { [string]$fenceVal }
    if ($runEpoch -le 0 -or $null -eq $fenceVal -or [int64]$fenceVal -le 0) {
        throw ("FENCED-SET 证据缺失：snapshot.runEpoch=$runEpoch、Redis $fenceKey=$fenceShown")
    }
    $ledgerEpoch = 0
    if ($form -eq 'A') {
        if ([string]$ledger[0].executedBy -ne $bInstanceId) { throw "台账 executedBy 期望 B 实例 $bInstanceId，实得 $($ledger[0].executedBy)" }
        $ledgerEpoch = [int64]$ledger[0].epoch
        if ($ledgerEpoch -le 0) { throw "台账形态甲要求 ledger.epoch>0，实得 $ledgerEpoch" }
        $idemField = $runId + ':' + $toolCallId
        $idemVal = Invoke-RedisCommand @('HGET', $keyIdem, $idemField)
        if ([string]::IsNullOrWhiteSpace([string]$idemVal)) {
            throw "幂等索引缺失：HGET $keyIdem $idemField 为空"
        }
    }

    # RELEASE：终态后租约键必须消失。
    $after = Invoke-RedisCommand @('GET', $leaseKey)
    if ($null -ne $after) { throw "RELEASE 未生效：终态后 Redis 仍存在 $leaseKey = $after" }

    $decidedRaw = Invoke-RedisCommand @('HGET', $keyDecided, $toolCallId)
    if ([string]::IsNullOrWhiteSpace([string]$decidedRaw)) {
        throw ("决策 guard 缺失：HGET " + $keyDecided + " " + $toolCallId + " 为空")
    }
    Say ("  键族写读删证据：decided=" + $decidedRaw + "、租约键已删、fence=" + $fenceShown + "、runEpoch=" + $runEpoch + "、ledgerEpoch=" + $ledgerEpoch + "、形态=" + $form)
    Ok $name
}

function Case-Cancel-Versioned {
    $name = 'cancel-versioned（新协议：确认 v2 CANCEL=200 CANCELLED，终态落会话流且零执行）'
    $run = New-SuspendedExportRun 'b23l1-cancel-' 'cancel-A'
    $runId = $run.runId
    $toolCallId = $run.toolCallId
    $cursor = [int64]$run.coveredSeq

    $resp = PostJson $BaseB '/api/ai/confirm' (New-ConfirmV2Body $run 'CANCEL' 'b23l1 cancel case')
    $parsed = Convert-ConfirmResponse $resp
    if ($parsed.status -ne 200 -or $parsed.outcome -ne 'CANCELLED') {
        throw "取消确认期望 HTTP 200 outcome=CANCELLED，实得 status=$($parsed.status) outcome='$($parsed.outcome)' body=$($parsed.text)"
    }
    if ($parsed.cardStatus -notin @('CANCELLED', '')) {
        throw "取消确认 cardStatus 期望 CANCELLED，实得 '$($parsed.cardStatus)'"
    }
    if (-not [string]::IsNullOrWhiteSpace($parsed.newRunId)) {
        throw "CANCEL 不应创建 newRunId，实得 '$($parsed.newRunId)'"
    }

    $tail = Read-ConversationToTerminal $BaseB $run.sessionId $cursor $runId 'cancel-B' 60
    $tailSeqs = Seq-List $tail
    Assert-StrictlyIncreasing $tailSeqs '取消后会话流'
    if ($tailSeqs.Count -eq 0) { throw '取消后未收到任何新的 ConversationDelta' }
    if ([int64]$tailSeqs[0] -le $cursor) { throw "取消增量起点未超过 cursor：first=$($tailSeqs[0]) cursor=$cursor" }
    $terminal = @($tail | Where-Object { (Test-TerminalDelta $_) -and [string]$_.runId -eq $runId }) | Select-Object -First 1
    if ($null -eq $terminal) { throw '取消后未收到该 run 的 terminal delta' }
    $terminalSeq = Convert-ToLong $terminal.eventSeq

    # 另一实例（A）读快照：覆盖序号推进、待决卡消失、终态 CANCELLED。
    $snapshot = Wait-ConversationSnapshot $BaseA $run.sessionId {
        param($s)
        if ((Convert-ToLong $s.coveredSeq) -lt $terminalSeq) { return $false }
        foreach ($c in @($s.pendingCards)) { if ([string]$c.toolCallId -eq $toolCallId) { return $false } }
        return ($true)
    } 20 ("取消后 A 侧快照 cid=$($run.sessionId)")
    foreach ($c in @($snapshot.pendingCards)) {
        if ([string]$c.toolCallId -eq $toolCallId) { throw "取消后待决卡仍存在：$($c.cardId)" }
    }
    $detail = (GetJson $BaseA ('/api/ai/runs/' + $runId)).data
    if ([string]$detail.snapshot.status -ne 'CANCELLED') {
        throw "取消后 run 快照状态期望 CANCELLED，实得 '$($detail.snapshot.status)'"
    }
    if ([int]$detail.ledgerCounts.start_export -ne 0) {
        throw "取消后不应有执行台账，实得 start_export=$($detail.ledgerCounts.start_export)"
    }
    $execResults = @($tail | Where-Object {
        (Get-DeltaKind $_) -eq 'tool_result' -and [bool](Get-DeltaPayloadValue $_ 'executed')
    })
    if ($execResults.Count -ne 0) { throw "取消后出现 executed=true 的 tool_result：$($execResults.Count)" }
    $jobs = @((GetJson $BaseA ('/api/tasks/' + $run.taskId + '/jobs')).data)
    if ($jobs.Count -ne 0) { throw "取消后不应创建作业，实得 jobs=$($jobs.Count)" }

    # 已取消卡再次 CANCEL：200 ALREADY_SETTLED，不派发新 run。
    $again = PostJson $BaseB '/api/ai/confirm' (New-ConfirmV2Body $run 'CANCEL' 'b23l1 cancel duplicate')
    $againParsed = Convert-ConfirmResponse $again
    if ($againParsed.status -ne 200 -or $againParsed.outcome -ne 'ALREADY_SETTLED') {
        throw "重复取消期望 HTTP 200 ALREADY_SETTLED，实得 status=$($againParsed.status) outcome='$($againParsed.outcome)' body=$($againParsed.text)"
    }
    Ok $name
}

# 前端工具挂起骨架（TC16-NAVIGATE -> navigate_to）：走真实 /chat 建 session/task/context，
# 等 frontend_tool_request 并按新协议从会话快照取 coveredSeq/version/card，从 run 详情取 runEpoch。
function New-SuspendedFrontendRun($prefix, $tag) {
    $sessionId = New-AiSession $BaseA ($prefix + 'sid')
    $taskTitle = $prefix + [guid]::NewGuid().ToString('N').Substring(0, 8)
    $taskResp = PostJson $BaseA '/api/tasks' @{ type = 'EXPORT'; title = $taskTitle }
    if ($null -eq $taskResp -or -not $taskResp.ok) { throw "前端用例创建导出任务失败：HTTP $($taskResp.status) $($taskResp.text)" }
    $taskBody = $null
    try { $taskBody = $taskResp.text | ConvertFrom-Json } catch { $taskBody = $null }
    $taskId = if ($null -ne $taskBody -and $null -ne $taskBody.data -and $null -ne $taskBody.data.id) { [int64]$taskBody.data.id } else { 0 }
    if ($taskId -le 0) { throw "前端用例创建任务响应缺少 data.id：$($taskResp.text)" }
    $defsResp = PostJson $BaseA ("/api/tasks/" + $taskId + "/select-defs") @{ defCodes = @('CURRENCY') }
    if ($null -eq $defsResp -or -not $defsResp.ok) { throw "前端用例 select-defs 失败：HTTP $($defsResp.status) $($defsResp.text)" }

    $context = @{ page = 'tasks'; taskType = 'EXPORT'; step = 'EXPORT'; taskId = $taskId }
    $message = '打开导出向导 taskId=' + $taskId
    $frames = Read-Sse $BaseA '/api/ai/chat' @{ sessionId = $sessionId; message = $message; context = $context } @('frontend_tool_request', 'confirm_request', 'done', 'error') 120000 $tag
    $runId = $null
    $toolCallId = $null
    $executionToken = $null
    foreach ($f in $frames) {
        if ($f.type -eq 'start') { $runId = [string]$f.runId }
        if (-not [string]::IsNullOrWhiteSpace([string]$f.runId)) { $runId = [string]$f.runId }
        if ($f.type -eq 'frontend_tool_request') {
            $toolCallId = [string]$f.toolCallId
            if ($null -ne $f.PSObject.Properties['executionToken'] -and -not [string]::IsNullOrWhiteSpace([string]$f.executionToken)) {
                $executionToken = [string]$f.executionToken
            }
        }
    }
    if (-not $runId) { throw '前端用例未收到 start/runId 帧' }
    if (-not $toolCallId) {
        $seen = @($frames | ForEach-Object { $_.type }) -join ','
        throw "前端用例未收到 frontend_tool_request（已收帧：$seen）"
    }
    $snapshot = Wait-ConversationSnapshot $BaseA $sessionId {
        param($s)
        if ([string]$s.activeRunId -ne $runId) { return $false }
        if ([string]$s.runStatus -ne 'SUSPENDED') { return $false }
        if ((Convert-ToLong $s.coveredSeq) -le 0) { return $false }
        foreach ($c in @($s.pendingCards)) { if ([string]$c.toolCallId -eq $toolCallId) { return $true } }
        return $false
    } 30 ("前端工具挂起快照 runId=$runId")
    $card = @($snapshot.pendingCards | Where-Object { [string]$_.toolCallId -eq $toolCallId }) | Select-Object -First 1
    if ($null -eq $card) { throw "前端工具挂起快照 pendingCards 缺少 toolCallId=$toolCallId" }
    $detail = (GetJson $BaseA ('/api/ai/runs/' + $runId)).data
    if ($null -eq $detail) { throw "前端工具 run 详情缺失：$runId" }
    $runEpoch = Convert-ToLong $detail.snapshot.runEpoch
    if ($runEpoch -le 0) { throw "前端工具 run 详情缺少正数 snapshot.runEpoch：$($detail.snapshot.runEpoch)" }
    if ([string]::IsNullOrWhiteSpace($executionToken)) {
        # 当前服务端可能尚未对首次请求签发令牌；同时探会话流/详情，若出现则使用。
        $page = Get-ConversationEventsPage $BaseA $sessionId 0 200
        if ($page.status -eq 200 -and $null -ne $page.json) {
            foreach ($ev in @($page.json.events)) {
                if ([string]$ev.kind -eq 'frontend_tool_request' -and [string]$ev.payload.toolCallId -eq $toolCallId -and
                    $null -ne $ev.payload.PSObject.Properties['executionToken']) {
                    $executionToken = [string]$ev.payload.executionToken
                    break
                }
            }
        }
    }
    return @{
        sessionId = $sessionId; taskId = $taskId; runId = $runId; toolCallId = $toolCallId
        cardId = [string]$card.cardId; cardVersion = [int]$card.version
        coveredSeq = (Convert-ToLong $snapshot.coveredSeq); snapshotVersion = (Convert-ToLong $snapshot.version)
        runEpoch = $runEpoch; executionToken = $executionToken
    }
}

function Assert-CrossIdentityIsolation($base, $run) {
    $wrongTenant = [string]([int]$script:AiTenantId + 1)
    $wrongUser = [string]([int]$script:AiUserId + 1)
    $snap = Invoke-ApiRequest 'GET' $base ('/api/ai/conversations/' + [uri]::EscapeDataString($run.sessionId) + '/snapshot') $null $wrongTenant $wrongUser
    if ($snap.status -ne 404) { throw "跨身份读取会话快照期望 404，实得 HTTP $($snap.status) $($snap.text)" }
    $events = Invoke-ApiRequest 'GET' $base ('/api/ai/conversations/' + [uri]::EscapeDataString($run.sessionId) + '/events?cursor=0') $null $wrongTenant $wrongUser
    if ($events.status -ne 404) { throw "跨身份读取会话事件期望 404，实得 HTTP $($events.status) $($events.text)" }
    $pending = Invoke-ApiRequest 'GET' $base ('/api/ai/pending/' + [uri]::EscapeDataString($run.runId)) $null $wrongTenant $wrongUser
    if ($pending.status -ne 404) { throw "跨身份读取待决条目期望 404，实得 HTTP $($pending.status) $($pending.text)" }
}

function Case-Frontend-Claim-Result {
    $name = 'frontend-claim-result（新协议：claim 认领契约 + result 回灌 + 重复回灌 409 + 会话流终态恰一次 + 跨身份隔离）'
    $run = New-SuspendedFrontendRun 'b23l1-fe-' 'fe-A'
    $runId = $run.runId
    $toolCallId = $run.toolCallId
    $cursor = [int64]$run.coveredSeq
    Assert-CrossIdentityIsolation $BaseB $run
    $claimant = 'b23l1-tab-a'
    $claimant2 = 'b23l1-tab-b'
    $tokenText = if ([string]::IsNullOrWhiteSpace($run.executionToken)) { 'b23l1-probe-token' } else { [string]$run.executionToken }
    $tokenIssued = -not [string]::IsNullOrWhiteSpace($run.executionToken)

    $claimBody = @{
        runId = $runId; runEpoch = $run.runEpoch; toolCallId = $toolCallId
        executionToken = $tokenText; claimantId = $claimant
    }
    $claimResp = PostJson $BaseB '/api/ai/frontend-tool-claim' $claimBody
    $claimJson = if ($null -ne $claimResp) { Convert-JsonOrNull ([string]$claimResp.text) } else { $null }
    if ($null -eq $claimResp -or [int]$claimResp.status -ne 200 -or $null -eq $claimJson) {
        throw "frontend-tool-claim 请求失败：HTTP $($claimResp.status) $($claimResp.text)"
    }
    if ($tokenIssued) {
        if ([string]$claimJson.outcome -ne 'WON' -or -not [bool]$claimJson.won) {
            throw "已签发令牌时首次 claim 期望 WON/won=true，实得 outcome='$($claimJson.outcome)' won=$($claimJson.won)：$($claimResp.text)"
        }
        $loseBody = @{
            runId = $runId; runEpoch = $run.runEpoch; toolCallId = $toolCallId
            executionToken = $tokenText; claimantId = $claimant2
        }
        $loseResp = PostJson $BaseB '/api/ai/frontend-tool-claim' $loseBody
        $loseJson = if ($null -ne $loseResp) { Convert-JsonOrNull ([string]$loseResp.text) } else { $null }
        if ($null -eq $loseResp -or [int]$loseResp.status -ne 200 -or $null -eq $loseJson -or
            [string]$loseJson.outcome -ne 'LOST' -or [bool]$loseJson.won) {
            throw "第二页签同令牌 claim 期望 outcome=LOST/won=false，实得 HTTP $($loseResp.status) body=$($loseResp.text)"
        }
        # 错误令牌只读拒绝：STALE，不夺权。
        $staleBody = @{
            runId = $runId; runEpoch = $run.runEpoch; toolCallId = $toolCallId
            executionToken = 'b23l1-wrong-token'; claimantId = 'b23l1-tab-c'
        }
        $staleResp = PostJson $BaseA '/api/ai/frontend-tool-claim' $staleBody
        $staleJson = if ($null -ne $staleResp) { Convert-JsonOrNull ([string]$staleResp.text) } else { $null }
        if ($null -eq $staleResp -or [int]$staleResp.status -ne 200 -or $null -eq $staleJson -or
            @('STALE', 'LOST') -notcontains [string]$staleJson.outcome -or [bool]$staleJson.won) {
            throw "错误令牌 claim 期望 STALE/LOST 且 won=false，实得 HTTP $($staleResp.status) body=$($staleResp.text)"
        }
        $resultBody = @{
            runId = $runId; toolCallId = $toolCallId; result = '{"ok":true,"page":"export"}'
            source = 'b23l1-harness'; outcome = 'ok'; executionToken = $tokenText; claimantId = $claimant
        }
    } else {
        # 未签发令牌：claim 契约仍须只读返回 STALE/won=false（不越权执行）。
        if ([string]$claimJson.outcome -ne 'STALE' -or [bool]$claimJson.won) {
            throw "未签发令牌时 claim 期望 STALE/won=false，实得 outcome='$($claimJson.outcome)' won=$($claimJson.won)：$($claimResp.text)"
        }
        $resultBody = @{
            runId = $runId; toolCallId = $toolCallId; result = '{"ok":true,"page":"export"}'
            source = 'b23l1-harness'; outcome = 'ok'
        }
    }

    $resultResp = PostJson $BaseA '/api/ai/frontend-tool-result' $resultBody
    $resultJson = if ($null -ne $resultResp) { Convert-JsonOrNull ([string]$resultResp.text) } else { $null }
    if ($null -eq $resultResp -or [int]$resultResp.status -ne 200 -or $null -eq $resultJson) {
        throw "frontend-tool-result 失败：HTTP $($resultResp.status) $($resultResp.text)"
    }
    if (-not [bool]$resultJson.accepted -or [bool]$resultJson.duplicate) {
        throw "frontend-tool-result 期望 accepted=true duplicate=false，实得：$($resultResp.text)"
    }
    if ([string]$resultJson.toolCallId -ne $toolCallId) {
        throw "frontend-tool-result toolCallId 不符：$($resultJson.toolCallId) vs $toolCallId"
    }

    # 重复回灌：409 DUPLICATE_TOOL_CALL_ID，不产生第二次结果事件/副作用。
    $dupResp = PostJson $BaseB '/api/ai/frontend-tool-result' $resultBody
    $dupJson = if ($null -ne $dupResp) { Convert-JsonOrNull ([string]$dupResp.text) } else { $null }
    if ($null -eq $dupResp -or [int]$dupResp.status -ne 409 -or $null -eq $dupJson -or [string]$dupJson.code -ne 'DUPLICATE_TOOL_CALL_ID') {
        throw "重复回灌期望 HTTP 409 code=DUPLICATE_TOOL_CALL_ID，实得 HTTP $($dupResp.status) body=$($dupResp.text)"
    }

    # 会话流：result 驱动续跑，等该 run 终态；frontend_tool_result/frontend_tool_request 恰各一次。
    $tail = Read-ConversationToTerminal $BaseB $run.sessionId $cursor $runId 'fe-B-done' 90
    $tailSeqs = Seq-List $tail
    Assert-StrictlyIncreasing $tailSeqs '前端结果后续跑会话流'
    if ($tailSeqs.Count -eq 0) { throw '前端结果后无新事件' }
    if ([int64]$tailSeqs[0] -le $cursor) { throw "前端结果增量起点未超过 cursor：first=$($tailSeqs[0]) cursor=$cursor" }
    $full = Read-ConversationToTerminal $BaseA $run.sessionId 0 $runId 'fe-A-full' 60
    $reqCount = Count-Deltas $full 'frontend_tool_request' $toolCallId
    if ($reqCount -ne 1) { throw "frontend_tool_request 期望恰 1 个 delta，实得 $reqCount" }
    $resCount = Count-Deltas $full 'frontend_tool_result' $toolCallId
    if ($resCount -ne 1) { throw "frontend_tool_result 期望恰 1 个 delta（重复回灌不得多记），实得 $resCount" }
    $startCount = Count-Deltas $full 'tool_start' $toolCallId
    if ($startCount -ne 1) { throw "前端工具 tool_start 期望恰 1 个 delta，实得 $startCount" }

    $detail = (GetJson $BaseB ('/api/ai/runs/' + $runId)).data
    if ([string]$detail.snapshot.status -ne 'DONE') {
        throw "前端结果后续跑终态期望 DONE，实得 '$($detail.snapshot.status)'"
    }
    $pendingItem = @($detail.pending | Where-Object { [string]$_.toolCallId -eq $toolCallId }) | Select-Object -First 1
    if ($null -eq $pendingItem -or [string]$pendingItem.status -ne 'FRONTEND_RESULT') {
        throw "前端工具待决条目终态期望 FRONTEND_RESULT，实得 '$($pendingItem.status)'"
    }
    Ok $name
}

# ── 受控生命周期编排：启动 / 扩容 / 优雅关闭 / 滚动替换 / 崩溃接管 / 缩容 / 回滚 ──────
# 只操作本脚本 Start-Child 记录在册的隔离 PID（Stop-Child/Stop-ChildGraceful 均校验 StartTime）；
# 阶段证据写入 $ArtifactDir/controlled-rollout-evidence.json，不以稳态双实例代替滚动验收。
function Get-ChildEvidence($name, [int]$port) {
    $child = Find-Child $name
    $pidValue = $null
    $start = $null
    $inst = ''
    if ($null -ne $child -and $null -ne $child.proc) {
        try {
            $pidValue = $child.proc.Id
            $start = $child.proc.StartTime.ToString('o')
        } catch { }
    }
    try {
        $h = GetJson ('http://127.0.0.1:' + $port) '/api/ai/health'
        if ($null -ne $h -and $null -ne $h.PSObject.Properties['instanceId']) { $inst = [string]$h.instanceId }
    } catch { }
    return @{ instance = $name; port = $port; pid = $pidValue; startTime = $start; instanceId = $inst }
}

function New-RolloutPhase([string]$phase) {
    return [ordered]@{
        phase = $phase
        atMs = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
        instance = $null
        instanceId = $null
        pid = $null
        startTime = $null
        port = $null
        action = $null
        graceful = $null
        forced = $null
        replacementOf = $null
        replacement = $null
        configOverride = $null
        oldJarPath = $null
        oldJarSha256 = $null
        currentJarPath = $null
        currentJarSha256 = $null
        notRunReason = $null
        activeRunId = $null
        runId = $null
        newRunId = $null
        runVersion = $null
        eventSeq = $null
        highSeq = $null
        coveredSeq = $null
        leaseEpoch = $null
        fence = $null
        recovery = $null
        recoveryEvidence = $null
        verified = $false
        result = 'PENDING'
        evidence = @()
    }
}

function Save-RolloutEvidence($evidence) {
    $evidence.finishedAtMs = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
    $path = Join-Path $ArtifactDir 'controlled-rollout-evidence.json'
    $evidence | ConvertTo-Json -Depth 14 | Set-Content -Path $path -Encoding UTF8
    Say ('  受控滚动证据：' + $path)
    return $path
}

function Get-RunFenceAndEpoch($base, $runId) {
    $fenceKey = 'ai:fence:run:' + (Get-RunTag $runId)
    $fenceVal = Invoke-RedisCommand @('GET', $fenceKey)
    $detail = (GetJson $base ('/api/ai/runs/' + $runId)).data
    $maxEpoch = [int64]0
    foreach ($entry in @($detail.ledger)) {
        $ep = Convert-ToLong $entry.epoch
        if ($ep -gt $maxEpoch) { $maxEpoch = $ep }
    }
    return @{
        fence = $(if ($null -eq $fenceVal) { $null } else { [int64]$fenceVal })
        leaseEpoch = $maxEpoch
        detail = $detail
    }
}

function Case-Controlled-Rollout {
    $name = 'controlled-rollout（受控启动/扩容/优雅关闭/滚动替换/崩溃接管/缩容/回滚 + 证据）'
    if ($NoStart) {
        Skip $name '-NoStart：实例不是本脚本启动的，受控生命周期只能操作脚本自己的隔离 PID'
        return
    }
    if (-not $SharedDb) {
        Skip $name 'controlled-rollout 需 -SharedDb（共享 H2）：跨替换/接管需任务事实对所有实例可见'
        return
    }
    if ($null -eq (Find-Child 'instance-a') -or $null -eq (Find-Child 'instance-b')) {
        Skip $name 'controlled-rollout 需在独立棒次显式运行（instance-a/instance-b 必须由本脚本启动且仍存活）'
        return
    }
    $jarPath = $script:JarPath
    if ([string]::IsNullOrWhiteSpace($jarPath)) {
        $jarPath = if ([System.IO.Path]::IsPathRooted($Jar)) { $Jar } else { Join-Path $RepoRoot $Jar }
    }
    $baseC = 'http://127.0.0.1:' + $PortC
    $baseD = 'http://127.0.0.1:' + $PortD
    $currentJarPath = (Resolve-Path -LiteralPath $jarPath).Path
    $currentJarHash = (Get-FileHash -Algorithm SHA256 -LiteralPath $currentJarPath).Hash.ToLowerInvariant()
    $evidence = @{
        scenario = 'controlled-rollout'
        note = 'only script-owned isolated PIDs; config-canary is separate from explicit old-jar rollback'
        currentJarPath = $currentJarPath
        currentJarSha256 = $currentJarHash
        startedAtMs = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
        finishedAtMs = $null
        result = 'RUNNING'
        error = $null
        gracefulFailure = $null
        phases = New-Object System.Collections.ArrayList
    }
    try {
        # ① 受控启动基线
        $p = New-RolloutPhase 'controlled-startup'
        $evA = Get-ChildEvidence 'instance-a' $PortA
        $evB = Get-ChildEvidence 'instance-b' $PortB
        if ([string]::IsNullOrWhiteSpace($evA.instanceId) -or [string]::IsNullOrWhiteSpace($evB.instanceId)) {
            throw '受控启动阶段：A/B 健康检查缺 instanceId'
        }
        $p.instance = 'instance-a,instance-b'
        $p.instanceId = $evA.instanceId + ',' + $evB.instanceId
        $p.pid = [string]$evA.pid + ',' + [string]$evB.pid
        $p.port = "$PortA,$PortB"
        $p.action = 'verify-startup-health-and-isolation'
        $p.verified = $true
        $p.result = 'PASS'
        $p.evidence = @((Join-Path $ArtifactDir 'instance-a.log'), (Join-Path $ArtifactDir 'instance-b.log'))
        $evidence.phases.Add($p) | Out-Null

        # ② 扩容：启动隔离实例 C，验证跨实例会话快照可见
        $p = New-RolloutPhase 'scale-out'
        Assert-PortFree $PortC '实例 C（受控扩容）'
        Start-Instance @{ name = 'instance-c'; port = $PortC } $jarPath | Out-Null
        Wait-Health $baseC '实例 C（受控扩容）'
        $evC = Get-ChildEvidence 'instance-c' $PortC
        if ([string]::IsNullOrWhiteSpace($evC.instanceId)) { throw '扩容阶段：实例 C 健康检查缺 instanceId' }
        $run1 = New-SuspendedExportRun 'b23l1-roll1-' 'roll-scale' 0 $BaseB
        $snapC = Wait-ConversationSnapshot $baseC $run1.sessionId {
            param($s)
            return ([string]$s.activeRunId -eq $run1.runId -and [string]$s.runStatus -eq 'SUSPENDED')
        } 20 '扩容后 C 侧会话快照'
        $p.instance = 'instance-c'; $p.instanceId = $evC.instanceId; $p.pid = $evC.pid; $p.startTime = $evC.startTime; $p.port = $PortC
        $p.action = 'start-replacement-and-verify-cross-instance-snapshot'
        $p.activeRunId = $run1.runId; $p.runVersion = Convert-ToLong $snapC.version; $p.coveredSeq = Convert-ToLong $snapC.coveredSeq
        $p.verified = $true; $p.result = 'PASS'
        $p.evidence = @((Join-Path $ArtifactDir 'instance-c.log'))
        $evidence.phases.Add($p) | Out-Null

        # ③ 优雅关闭 B：确认 A/C 仍可见挂起事实，并在 C 确认 v2 完成续跑（恰一次副作用）
        $p = New-RolloutPhase 'graceful-shutdown'
        $grace = Stop-ChildGraceful 'instance-b' $GracefulShutdownTimeoutSec
        $snapC2 = Wait-ConversationSnapshot $baseC $run1.sessionId {
            param($s)
            return ([string]$s.activeRunId -eq $run1.runId -and [string]$s.runStatus -eq 'SUSPENDED')
        } 15 '优雅关闭 B 后 C 侧快照'
        $conf = PostJson $baseC '/api/ai/confirm' (New-ConfirmV2Body $run1 'APPROVE' 'b23l1 controlled graceful shutdown')
        $confParsed = Convert-ConfirmResponse $conf
        if ($confParsed.status -ne 202 -or $confParsed.outcome -ne 'APPROVED') {
            throw "优雅关闭阶段确认失败：HTTP $($confParsed.status) outcome='$($confParsed.outcome)' body=$($confParsed.text)"
        }
        $newRun1 = $confParsed.newRunId
        if ([string]::IsNullOrWhiteSpace($newRun1)) { throw '优雅关闭阶段 APPROVED 缺 newRunId' }
        $tail1 = Read-ConversationToTerminal $baseC $run1.sessionId $run1.coveredSeq $newRun1 'roll-graceful' 90
        $full1 = Read-ConversationToTerminal $BaseA $run1.sessionId 0 $newRun1 'roll-graceful-full' 60
        if ((Count-Deltas $full1 'tool_result' $run1.toolCallId) -ne 1) { throw '优雅关闭阶段 tool_result 期望恰 1' }
        $fe1 = Get-RunFenceAndEpoch $baseC $run1.runId
        $led1 = @($fe1.detail.ledger | Where-Object { [string]$_.toolCallId -eq $run1.toolCallId })
        $form1 = Assert-KillTakeoverEvidence $led1 $full1 $run1.toolCallId $evC.instanceId ([int]$fe1.detail.ledgerCounts.start_export)
        if ($form1 -ne 'A') { throw "优雅关闭阶段期望共享库执行形态 A（executedBy=C），实得 $form1" }
        $p.instance = 'instance-b'; $p.instanceId = $evB.instanceId; $p.pid = $grace.pid; $p.startTime = $grace.startTime; $p.port = $PortB
        $p.action = 'graceful-stop-owned-instance-b'; $p.graceful = $true; $p.forced = $false
        $p.activeRunId = $run1.runId; $p.newRunId = $newRun1; $p.runVersion = Convert-ToLong $snapC2.version; $p.coveredSeq = Convert-ToLong $snapC2.coveredSeq
        $p.eventSeq = if ($tail1.Count -gt 0) { Convert-ToLong $tail1[$tail1.Count - 1].eventSeq } else { $null }
        $p.highSeq = $p.eventSeq; $p.leaseEpoch = $fe1.leaseEpoch; $p.fence = $fe1.fence
        $p.recovery = 'instance-c'; $p.recoveryEvidence = "ledgerCount=$($led1.Count);executedBy=$($led1[0].executedBy);toolCallId=$($run1.toolCallId)"
        $p.verified = $true; $p.result = 'PASS'
        $p.evidence = @((Join-Path $ArtifactDir 'instance-b.log'), (Join-Path $ArtifactDir 'roll-graceful.sse.txt'))
        $evidence.phases.Add($p) | Out-Null

        # ④ 滚动替换：启动 D，创建 C 上挂起轮并优雅停 C，由 D 确认接续（跨实例无粘滞）
        $p = New-RolloutPhase 'rolling-replace'
        Assert-PortFree $PortD '实例 D（滚动替换）'
        Start-Instance @{ name = 'instance-d'; port = $PortD } $jarPath | Out-Null
        Wait-Health $baseD '实例 D（滚动替换）'
        $evD = Get-ChildEvidence 'instance-d' $PortD
        if ([string]::IsNullOrWhiteSpace($evD.instanceId)) { throw '滚动替换阶段：实例 D 健康检查缺 instanceId' }
        $run2 = New-SuspendedExportRun 'b23l1-roll2-' 'roll-replace' 0 $baseC
        $snapD = Wait-ConversationSnapshot $baseD $run2.sessionId {
            param($s)
            return ([string]$s.activeRunId -eq $run2.runId -and [string]$s.runStatus -eq 'SUSPENDED')
        } 15 '启动 D 后 D 侧会话快照'
        $graceC = Stop-ChildGraceful 'instance-c' $GracefulShutdownTimeoutSec
        $snapD2 = Wait-ConversationSnapshot $baseD $run2.sessionId {
            param($s)
            return ([string]$s.activeRunId -eq $run2.runId -and [string]$s.runStatus -eq 'SUSPENDED')
        } 15 '优雅关闭 C 后 D 侧快照'
        $conf2 = PostJson $baseD '/api/ai/confirm' (New-ConfirmV2Body $run2 'APPROVE' 'b23l1 controlled rolling replace')
        $conf2Parsed = Convert-ConfirmResponse $conf2
        if ($conf2Parsed.status -ne 202 -or $conf2Parsed.outcome -ne 'APPROVED') {
            throw "滚动替换阶段确认失败：HTTP $($conf2Parsed.status) outcome='$($conf2Parsed.outcome)' body=$($conf2Parsed.text)"
        }
        $newRun2 = $conf2Parsed.newRunId
        if ([string]::IsNullOrWhiteSpace($newRun2)) { throw '滚动替换阶段 APPROVED 缺 newRunId' }
        $tail2 = Read-ConversationToTerminal $baseD $run2.sessionId $run2.coveredSeq $newRun2 'roll-replace' 90
        $full2 = Read-ConversationToTerminal $BaseA $run2.sessionId 0 $newRun2 'roll-replace-full' 60
        if ((Count-Deltas $full2 'tool_result' $run2.toolCallId) -ne 1) { throw '滚动替换阶段 tool_result 期望恰 1' }
        $fe2 = Get-RunFenceAndEpoch $baseD $run2.runId
        $led2 = @($fe2.detail.ledger | Where-Object { [string]$_.toolCallId -eq $run2.toolCallId })
        $form2 = Assert-KillTakeoverEvidence $led2 $full2 $run2.toolCallId $evD.instanceId ([int]$fe2.detail.ledgerCounts.start_export)
        if ($form2 -ne 'A') { throw "滚动替换阶段期望执行形态 A（executedBy=D），实得 $form2" }
        $p.instance = 'instance-c,instance-d'; $p.instanceId = $evC.instanceId + ',' + $evD.instanceId
        $p.pid = [string]$graceC.pid + ',' + [string]$evD.pid; $p.startTime = $graceC.startTime; $p.port = "$PortC,$PortD"
        $p.action = 'start-d-verify-snapshot-graceful-stop-c-confirm-on-d'
        $p.graceful = $true; $p.forced = $false; $p.replacementOf = 'instance-c'; $p.replacement = 'instance-d'
        $p.activeRunId = $run2.runId; $p.newRunId = $newRun2; $p.runVersion = Convert-ToLong $snapD2.version; $p.coveredSeq = Convert-ToLong $snapD2.coveredSeq
        $p.eventSeq = if ($tail2.Count -gt 0) { Convert-ToLong $tail2[$tail2.Count - 1].eventSeq } else { $null }
        $p.highSeq = $p.eventSeq; $p.leaseEpoch = $fe2.leaseEpoch; $p.fence = $fe2.fence
        $p.recovery = 'instance-d'; $p.recoveryEvidence = "ledgerCount=$($led2.Count);executedBy=$($led2[0].executedBy);snapshotDVersion=$($snapD.version)"
        $p.verified = $true; $p.result = 'PASS'
        $p.evidence = @((Join-Path $ArtifactDir 'instance-c.log'), (Join-Path $ArtifactDir 'instance-d.log'), (Join-Path $ArtifactDir 'roll-replace.sse.txt'))
        $evidence.phases.Add($p) | Out-Null

        # ⑤ 崩溃接管：强杀本脚本启动的 D（隔离 PID），A 从 Redis 快照恢复并确认 v2
        $p = New-RolloutPhase 'crash-takeover'
        $run3 = New-SuspendedExportRun 'b23l1-roll3-' 'roll-crash' 0 $baseD
        $evDBefore = Get-ChildEvidence 'instance-d' $PortD
        Stop-Child 'instance-d'
        Say ('  已强杀 instance-d（pid ' + $evDBefore.pid + '，受控崩溃）；A 侧接管')
        $snapA3 = Wait-ConversationSnapshot $BaseA $run3.sessionId {
            param($s)
            return ([string]$s.activeRunId -eq $run3.runId -and [string]$s.runStatus -eq 'SUSPENDED')
        } 20 '崩溃 D 后 A 侧会话快照'
        $conf3 = PostJson $BaseA '/api/ai/confirm' (New-ConfirmV2Body $run3 'APPROVE' 'b23l1 controlled crash takeover')
        $conf3Parsed = Convert-ConfirmResponse $conf3
        if ($conf3Parsed.status -ne 202 -or $conf3Parsed.outcome -ne 'APPROVED') {
            throw "崩溃接管阶段确认失败：HTTP $($conf3Parsed.status) outcome='$($conf3Parsed.outcome)' body=$($conf3Parsed.text)"
        }
        $newRun3 = $conf3Parsed.newRunId
        if ([string]::IsNullOrWhiteSpace($newRun3)) { throw '崩溃接管阶段 APPROVED 缺 newRunId' }
        $tail3 = Read-ConversationToTerminal $BaseA $run3.sessionId $run3.coveredSeq $newRun3 'roll-crash' 90
        $full3 = Read-ConversationToTerminal $BaseA $run3.sessionId 0 $newRun3 'roll-crash-full' 60
        if ((Count-Deltas $full3 'tool_result' $run3.toolCallId) -ne 1) { throw '崩溃接管阶段 tool_result 期望恰 1' }
        $fe3 = Get-RunFenceAndEpoch $BaseA $run3.runId
        $led3 = @($fe3.detail.ledger | Where-Object { [string]$_.toolCallId -eq $run3.toolCallId })
        $form3 = Assert-KillTakeoverEvidence $led3 $full3 $run3.toolCallId $evA.instanceId ([int]$fe3.detail.ledgerCounts.start_export)
        if ($form3 -ne 'A') { throw "崩溃接管阶段期望执行形态 A（executedBy=A），实得 $form3" }
        $p.instance = 'instance-d'; $p.instanceId = $evDBefore.instanceId; $p.pid = $evDBefore.pid; $p.startTime = $evDBefore.startTime; $p.port = $PortD
        $p.action = 'forced-crash-owned-instance-d-takeover-on-a'
        $p.graceful = $false; $p.forced = $true
        $p.activeRunId = $run3.runId; $p.newRunId = $newRun3; $p.runVersion = Convert-ToLong $snapA3.version; $p.coveredSeq = Convert-ToLong $snapA3.coveredSeq
        $p.eventSeq = if ($tail3.Count -gt 0) { Convert-ToLong $tail3[$tail3.Count - 1].eventSeq } else { $null }
        $p.highSeq = $p.eventSeq; $p.leaseEpoch = $fe3.leaseEpoch; $p.fence = $fe3.fence
        $p.recovery = 'instance-a'; $p.recoveryEvidence = "ledgerCount=$($led3.Count);executedBy=$($led3[0].executedBy);toolCallId=$($run3.toolCallId)"
        $p.verified = $true; $p.result = 'PASS'
        $p.evidence = @((Join-Path $ArtifactDir 'instance-d.log'), (Join-Path $ArtifactDir 'roll-crash.sse.txt'))
        $evidence.phases.Add($p) | Out-Null

        # ⑥ 缩容：仅剩 A 时验证会话快照/事件回放/终态仍完整（无孤儿/无丢帧）
        $p = New-RolloutPhase 'scale-in'
        $snapAfter = GetJson $BaseA ('/api/ai/conversations/' + [uri]::EscapeDataString($run3.sessionId) + '/snapshot')
        $pageAfter = Get-ConversationEventsPage $BaseA $run3.sessionId 0 500
        if ($pageAfter.status -ne 200 -or $null -eq $pageAfter.json -or [string]$pageAfter.json.status -ne 'OK') {
            throw "缩容阶段 A 侧事件回放失败：HTTP $($pageAfter.status) $($pageAfter.text)"
        }
        $termSeq = Convert-ToLong $pageAfter.highSeq
        if ((Convert-ToLong $snapAfter.coveredSeq) -lt $termSeq) {
            throw "缩容阶段快照 coveredSeq=$($snapAfter.coveredSeq) 落后 highSeq=$termSeq"
        }
        $p.instance = 'instance-a'; $p.instanceId = $evA.instanceId; $p.pid = $evA.pid; $p.port = $PortA
        $p.action = 'scale-in-verify-single-instance-replay-and-snapshot'
        $p.activeRunId = [string]$snapAfter.activeRunId; $p.runId = $run3.runId; $p.newRunId = $newRun3
        $p.runVersion = Convert-ToLong $snapAfter.version; $p.coveredSeq = Convert-ToLong $snapAfter.coveredSeq
        $p.eventSeq = $termSeq; $p.highSeq = $termSeq
        $p.verified = $true; $p.result = 'PASS'
        $p.evidence = @((Join-Path $ArtifactDir 'instance-a.log'), (Join-Path $ArtifactDir 'full-A-conv.sse.txt'))
        $evidence.phases.Add($p) | Out-Null

        # ⑦ 配置金丝雀（单独命名，明确不是旧版本二进制回滚）
        $p = New-RolloutPhase 'config-canary'
        Assert-PortFree $PortB '实例 B 配置金丝雀'
        Start-Instance @{ name = 'instance-b'; port = $PortB } $jarPath @('--app.ai.resume.orphan-sweep-enabled=false') | Out-Null
        Wait-Health $BaseB '实例 B 配置金丝雀（orphan-sweep=false）'
        $evCanary = Get-ChildEvidence 'instance-b' $PortB
        if ([string]::IsNullOrWhiteSpace($evCanary.instanceId)) { throw '配置金丝雀阶段：健康检查缺 instanceId' }
        $canarySnap = GetJson $BaseB ('/api/ai/conversations/' + [uri]::EscapeDataString($run3.sessionId) + '/snapshot')
        $canaryPage = Get-ConversationEventsPage $BaseB $run3.sessionId 0 500
        if ($canaryPage.status -ne 200 -or $null -eq $canaryPage.json -or [string]$canaryPage.json.status -ne 'OK') {
            throw "配置金丝雀事件回放失败：HTTP $($canaryPage.status) $($canaryPage.text)"
        }
        if ((Convert-ToLong $canarySnap.coveredSeq) -lt (Convert-ToLong $canaryPage.json.highSeq)) {
            throw "配置金丝雀快照 coveredSeq 落后 highSeq"
        }
        $canaryGrace = Stop-ChildGraceful 'instance-b' $GracefulShutdownTimeoutSec
        $afterCanary = GetJson $BaseA ('/api/ai/conversations/' + [uri]::EscapeDataString($run3.sessionId) + '/snapshot')
        if ((Convert-ToLong $afterCanary.coveredSeq) -lt (Convert-ToLong $canaryPage.json.highSeq)) {
            throw "配置金丝雀关闭后稳定实例快照 coveredSeq 回退"
        }
        $p.instance = 'instance-b'; $p.instanceId = $evCanary.instanceId; $p.pid = $canaryGrace.pid; $p.port = $PortB
        $p.action = 'start-config-canary-verify-retained-facts-graceful-stop'
        $p.graceful = $true; $p.forced = $false; $p.replacementOf = 'instance-c/instance-d'
        $p.configOverride = 'app.ai.resume.orphan-sweep-enabled=false'
        $p.currentJarPath = $currentJarPath; $p.currentJarSha256 = $currentJarHash
        $p.activeRunId = [string]$canarySnap.activeRunId; $p.runId = $run3.runId
        $p.runVersion = Convert-ToLong $canarySnap.version; $p.coveredSeq = Convert-ToLong $canarySnap.coveredSeq
        $p.eventSeq = Convert-ToLong $canaryPage.json.highSeq; $p.highSeq = $p.eventSeq
        $p.recovery = 'instance-a'; $p.recoveryEvidence = 'kind=config-canary;notBinaryRollback=true;retainedFacts=true'
        $p.verified = $true; $p.result = 'PASS'
        $p.evidence = @((Join-Path $ArtifactDir 'instance-b.log'), (Join-Path $ArtifactDir 'controlled-rollout-evidence.json'))
        $evidence.phases.Add($p) | Out-Null

        # ⑧ 真实旧版本二进制回滚：必须显式 -OldJar + -OldJarSha256；只有当前 jar 时 NOT_RUN 且不计 PASS
        $p = New-RolloutPhase 'rollback'
        $p.currentJarPath = $currentJarPath
        $p.currentJarSha256 = $currentJarHash
        $oldJarInput = [string]$OldJar
        $oldHashInput = [string]$OldJarSha256
        if ([string]::IsNullOrWhiteSpace($oldJarInput) -or [string]::IsNullOrWhiteSpace($oldHashInput)) {
            $p.oldJarPath = $(if ([string]::IsNullOrWhiteSpace($oldJarInput)) { $null } else { $oldJarInput })
            $p.oldJarSha256 = $(if ([string]::IsNullOrWhiteSpace($oldHashInput)) { $null } else { $oldHashInput })
            $p.action = 'rollback-not-run-missing-old-jar-or-sha256'
            $p.notRunReason = '只有当前 jar（未同时显式提供 -OldJar 路径与 -OldJarSha256），真实旧版本回滚未执行'
            $p.result = 'NOT_RUN'; $p.verified = $false
            $evidence.phases.Add($p) | Out-Null
            $evidence.result = 'NOT_RUN'
            $null = Save-RolloutEvidence $evidence
            Skip $name ('旧版本回滚 NOT_RUN：需同时提供 -OldJar 与 -OldJarSha256；config-canary 不等同二进制回滚，controlled-rollout 不计 PASS（证据 ' +
                (Join-Path $ArtifactDir 'controlled-rollout-evidence.json') + '）')
            return
        }
        try {
            $oldJarPath = if ([System.IO.Path]::IsPathRooted($oldJarInput)) { $oldJarInput } else { Join-Path $RepoRoot $oldJarInput }
            $p.oldJarPath = $oldJarPath
            $p.oldJarSha256 = $oldHashInput.Trim().ToLowerInvariant()
            if (-not (Test-Path -LiteralPath $oldJarPath -PathType Leaf)) { throw "旧版本 jar 不存在：$oldJarPath" }
            $oldJarResolved = (Resolve-Path -LiteralPath $oldJarPath).Path
            $p.oldJarPath = $oldJarResolved
            $actualOldHash = (Get-FileHash -Algorithm SHA256 -LiteralPath $oldJarResolved).Hash.ToLowerInvariant()
            if ($actualOldHash -ne $p.oldJarSha256) {
                throw "旧 jar SHA-256 不匹配：期望 $($p.oldJarSha256) 实得 $actualOldHash"
            }
            if ($oldJarResolved -eq $currentJarPath -or $actualOldHash -eq $currentJarHash) {
                throw "回滚阶段要求真实旧版本 jar：-OldJar 与当前 jar 相同（path=$oldJarResolved hash=$actualOldHash）"
            }
            Assert-PortFree $PortB '旧版本回滚实例'
            Start-Instance @{ name = 'instance-rollback'; port = $PortB } $oldJarResolved | Out-Null
            Wait-Health $BaseB '旧版本回滚实例 instance-rollback'
            $evOld = Get-ChildEvidence 'instance-rollback' $PortB
            if ([string]::IsNullOrWhiteSpace($evOld.instanceId)) { throw '旧版本回滚阶段：健康检查缺 instanceId' }
            $oldSnap = GetJson $BaseB ('/api/ai/conversations/' + [uri]::EscapeDataString($run3.sessionId) + '/snapshot')
            $oldPage = Get-ConversationEventsPage $BaseB $run3.sessionId 0 500
            if ($oldPage.status -ne 200 -or $null -eq $oldPage.json -or [string]$oldPage.json.status -ne 'OK') {
                throw "旧版本实例事件回放失败：HTTP $($oldPage.status) $($oldPage.text)"
            }
            $oldPageHigh = Convert-ToLong $oldPage.json.highSeq
            if ((Convert-ToLong $oldSnap.coveredSeq) -lt $oldPageHigh) {
                throw "旧版本实例快照 coveredSeq=$($oldSnap.coveredSeq) 落后 highSeq=$oldPageHigh"
            }
            $oldTerminals = @($oldPage.json.events | Where-Object { [string]$_.kind -eq 'terminal' })
            if ($oldTerminals.Count -lt 1) { throw '旧版本实例回放缺少 terminal 事件（事实保留验证失败）' }

            # 旧版本接管：在稳定实例 A 创建挂起轮，旧版本实例 B 读取并确认 v2，核对恰一次副作用
            $runRb = New-SuspendedExportRun 'b23l1-rollback-' 'roll-real' 0 $BaseA
            $oldSnapWait = Wait-ConversationSnapshot $BaseB $runRb.sessionId {
                param($s)
                return ([string]$s.activeRunId -eq $runRb.runId -and [string]$s.runStatus -eq 'SUSPENDED')
            } 20 '旧版本实例接管前快照'
            $rbConfirm = PostJson $BaseB '/api/ai/confirm' (New-ConfirmV2Body $runRb 'APPROVE' 'b23l1 explicit old-jar rollback takeover')
            $rbParsed = Convert-ConfirmResponse $rbConfirm
            if ($rbParsed.status -ne 202 -or $rbParsed.outcome -ne 'APPROVED') {
                throw "旧版本实例确认 v2 期望 HTTP 202 APPROVED，实得 status=$($rbParsed.status) outcome='$($rbParsed.outcome)' body=$($rbParsed.text)"
            }
            $rbNewRun = $rbParsed.newRunId
            if ([string]::IsNullOrWhiteSpace($rbNewRun)) { throw '旧版本实例 APPROVED 响应缺少 newRunId' }
            $rbTail = Read-ConversationToTerminal $BaseB $runRb.sessionId $runRb.coveredSeq $rbNewRun 'roll-old-jar' 90
            $rbFull = Read-ConversationToTerminal $BaseA $runRb.sessionId 0 $rbNewRun 'roll-old-jar-full' 60
            if ((Count-Deltas $rbFull 'tool_result' $runRb.toolCallId) -ne 1) {
                throw '旧版本回滚接管阶段 tool_result 期望恰 1 个 delta'
            }
            $feRb = Get-RunFenceAndEpoch $BaseB $runRb.runId
            $ledRb = @($feRb.detail.ledger | Where-Object { [string]$_.toolCallId -eq $runRb.toolCallId })
            $formRb = Assert-KillTakeoverEvidence $ledRb $rbFull $runRb.toolCallId $evOld.instanceId ([int]$feRb.detail.ledgerCounts.start_export)
            if ($formRb -ne 'A') { throw "旧版本回滚接管期望执行形态 A（executedBy=旧实例），实得 $formRb" }
            $oldGrace = Stop-ChildGraceful 'instance-rollback' $GracefulShutdownTimeoutSec
            $afterOld = GetJson $BaseA ('/api/ai/conversations/' + [uri]::EscapeDataString($run3.sessionId) + '/snapshot')
            if ((Convert-ToLong $afterOld.coveredSeq) -lt $oldPageHigh) {
                throw '旧版本实例关闭后稳定实例快照 coveredSeq 回退（事实保留失败）'
            }
            $p.instance = 'instance-rollback'; $p.instanceId = $evOld.instanceId; $p.pid = $oldGrace.pid; $p.startTime = $oldGrace.startTime; $p.port = $PortB
            $p.action = 'start-explicit-old-jar-verify-takeover-and-facts-graceful-stop'
            $p.graceful = $true; $p.forced = $false; $p.replacementOf = 'instance-a/current-jar'
            $p.activeRunId = $runRb.runId; $p.newRunId = $rbNewRun
            $p.runVersion = Convert-ToLong $oldSnapWait.version; $p.coveredSeq = Convert-ToLong $oldSnapWait.coveredSeq
            $p.eventSeq = if ($rbTail.Count -gt 0) { Convert-ToLong $rbTail[$rbTail.Count - 1].eventSeq } else { $null }
            $p.highSeq = $p.eventSeq; $p.leaseEpoch = $feRb.leaseEpoch; $p.fence = $feRb.fence
            $p.recovery = 'instance-rollback'
            $p.recoveryEvidence = "oldJarPath=$oldJarResolved;oldJarSha256=$actualOldHash;currentJarSha256=$currentJarHash;ledgerExecutedBy=$($ledRb[0].executedBy);retainedFactsHighSeq=$oldPageHigh"
            $p.verified = $true; $p.result = 'PASS'
            $p.evidence = @((Join-Path $ArtifactDir 'instance-rollback.log'), (Join-Path $ArtifactDir 'roll-old-jar.sse.txt'), (Join-Path $ArtifactDir 'controlled-rollout-evidence.json'))
            $evidence.phases.Add($p) | Out-Null
        } catch {
            $p.result = 'FAIL'; $p.verified = $false
            $p.notRunReason = $_.Exception.Message
            $evidence.phases.Add($p) | Out-Null
            throw
        }

        $evidence.result = 'PASS'
        $null = Save-RolloutEvidence $evidence
        Ok $name
    } catch {
        $evidence.result = 'FAIL'
        $evidence.error = $_.Exception.Message
        if ($null -ne $script:lastGracefulFailure) { $evidence.gracefulFailure = $script:lastGracefulFailure }
        try { $null = Save-RolloutEvidence $evidence } catch { }
        throw
    }
}

# ── 主流程 ──────────────────────────────────────────────────────────────────

$pendingCases = @{
    # 新协议默认用例均已实作；保留空表给未知条目（switch 的 default 仍按此表给 Skip 文案）。
}

# 批③ SharedDb：两实例共享同一 H2 文件（绝对路径 + AUTO_SERVER=TRUE）。
# AUTO_SERVER 让第一个 JVM 兼作 H2 服务端，第二个 JVM 通过本机 TCP 连同一文件；
# 这是跨实例同 taskId 用例（L-12）的前提。未开时 resource-lock 走 H3 预置锁变体。
$sharedDbUrl = $null
if ($SharedDb) {
    $sharedDbDir = Join-Path $ArtifactDir 'h2'
    New-Item -ItemType Directory -Force -Path $sharedDbDir | Out-Null
    $sharedDbPath = (Join-Path $sharedDbDir 'b23l1_shared').Replace('\', '/')
    $sharedDbUrl = 'jdbc:h2:file:' + $sharedDbPath + ';AUTO_SERVER=TRUE;DB_CLOSE_DELAY=-1'
    Say ('  SharedDb：两实例共享 H2 → ' + $sharedDbUrl)
}

try {
    # 守卫（不是警告）：-SharedDb 时 A 兼作 H2 AUTO_SERVER 服务端，杀 A 会断开 B 的共享库连接 ——
    # 与 instance-kill/lease-scripts 同棒必然半路崩，提前 FAIL 点名（两棒分开跑）。
    if ($SharedDb -and ($Cases -match 'instance-kill|lease-scripts')) {
        throw ('-SharedDb 不能与 instance-kill/lease-scripts 同棒：杀 A 会断开 B 的 H2 AUTO_SERVER 连接。' +
            '请分两棒：① -SharedDb -Cases resource-lock（跨实例锁）② 不加 -SharedDb 跑 instance-kill/lease-scripts。')
    }
    if (-not $NoStart) {
        $jarPath = if ([System.IO.Path]::IsPathRooted($Jar)) { $Jar } else { Join-Path $RepoRoot $Jar }
        $script:JarPath = $jarPath
        if (-not (Test-Path $jarPath)) { throw "找不到后端 jar：$jarPath（先跑 mvn -DskipTests package）" }

        Assert-PortFree $PortA '实例 A'
        Assert-PortFree $PortB '实例 B'
        Assert-PortFree $StubPort '上游桩'
        # Redis 是双实例的事件日志/唤醒面：harness 不自起，反向预检不通就立刻 FAIL（文案点名 host:port）。
        Assert-RedisReachable $RedisHost $RedisPort

        $stubLogDir = Join-Path $ArtifactDir 'stub'
        New-Item -ItemType Directory -Force -Path $stubLogDir | Out-Null
        Start-Child 'stub' 'node' ("scripts/ci/stub-upstream.mjs --port " + $StubPort + " --dir `"" + $stubLogDir + "`"") $RepoRoot $null | Out-Null

        $pairs = @(@{ name = 'instance-a'; port = $PortA }, @{ name = 'instance-b'; port = $PortB })
        if ($SharedDb) {
            # 交错启动：A 先起并等健康（H2 AUTO_SERVER 服务端就绪），再起 B 连接同一文件。
            Start-Instance $pairs[0] $jarPath
            try { Wait-Health $BaseA '实例 A' } catch {
                throw ("SharedDb 启动失败（H2 AUTO_SERVER 共享不可行）：" + $_.Exception.Message +
                    "。可用 resource-lock 的 H3 预置锁变体（不加 -SharedDb）继续验证 RESOURCE_LOCKED。")
            }
            Start-Instance $pairs[1] $jarPath
            try { Wait-Health $BaseB '实例 B' } catch {
                throw ("SharedDb 启动失败（H2 AUTO_SERVER 共享不可行）：实例 B 连不上 A 打开的共享库 —— " + $_.Exception.Message +
                    "。可用 resource-lock 的 H3 预置锁变体（不加 -SharedDb）继续验证 RESOURCE_LOCKED。")
            }
        } else {
            foreach ($pair in $pairs) { Start-Instance $pair $jarPath }
            Wait-Health $BaseA '实例 A'
            Wait-Health $BaseB '实例 B'
        }
    } else {
        Wait-Health $BaseA '实例 A（-NoStart）'
        Wait-Health $BaseB '实例 B（-NoStart）'
    }

    Say ''
    Say ('用例：' + $Cases)
    foreach ($case in ($Cases -split ',')) {
        $c = $case.Trim()
        if ([string]::IsNullOrWhiteSpace($c)) { continue }
        try {
            switch ($c) {
                'reattach-full-replay' { Case-Reattach-Full-Replay }
                'reattach-diff' { Case-Reattach-Diff }
                'suspend-reattach-wake' { Case-Suspend-Reattach-Wake }
                'suspend-decision' { Case-Suspend-Decision }
                'suspend-decision-concurrent' { Case-Suspend-Decision-Concurrent }
                'resource-lock' { Case-Resource-Lock }
                'idempotency' { Case-Idempotency }
                'instance-kill' { Case-Instance-Kill }
                'lease-scripts' { Case-Lease-Scripts }
                'cancel-versioned' { Case-Cancel-Versioned }
                'frontend-claim-result' { Case-Frontend-Claim-Result }
                'controlled-rollout' { Case-Controlled-Rollout }
                default {
                    if ($pendingCases.ContainsKey($c)) { Skip $c $pendingCases[$c] }
                    else { No $c '未知用例名' }
                }
            }
        } catch {
            No $c $_.Exception.Message
        }
    }
} catch {
    No 'harness' $_.Exception.Message
} finally {
    Say ''
    # L-5 挂账取证：confirm v2 POST 完成 → B 首会话事件帧的客户端墙钟延迟（默认用例集里只有 wake 产出样本）。
    if ($script:frameSamples.Count -gt 0) {
        $p50 = Get-Percentile $script:frameSamples 50
        $p95 = Get-Percentile $script:frameSamples 95
        Say ("帧延迟（A confirm 完成 → B 首续跑帧）：P50=" + [int64]$p50 + "ms P95=" + [int64]$p95 + "ms 样本=" + $script:frameSamples.Count + "（样本少时 P50=P95=单值）")
    }
    Say ("摘要：PASS=" + $script:passed + " FAIL=" + $script:failed + " SKIP=" + $script:skipped)
    if (Test-Path -LiteralPath (Join-Path $ArtifactDir 'controlled-rollout-evidence.json')) {
        Say ("受控滚动证据：" + (Join-Path $ArtifactDir 'controlled-rollout-evidence.json'))
    }
    Say ("证据目录：" + $ArtifactDir)
    if (-not $KeepAlive) { Stop-Children }
    try { [Console]::remove_CancelKeyPress($script:cancelHandler) } catch { }
    try { $script:http.Dispose() } catch { }
}

if ($script:failed -gt 0) { exit 1 }
exit 0
