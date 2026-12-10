/**
 * 治理 P0-1（`docs/research/调研-AI工具执行治理与互斥-2026-10-19.md` §6.4）：统一结果信封的前端消费锁。
 *
 * 契约（与后端已锁定）：
 * - `tool_result` 帧可选 `outcome`（ok|failed|rejected|blocked|timeout|cancelled|unknown|skipped）；
 * - 历史 `toolCallStates` 可选 `outcome` / `code`；
 * - 回灌 POST /api/ai/frontend-tool-result 请求体可选 `outcome`。
 *
 * 核心口径：**结局只认 outcome**；缺省时按 status 词表/失败真实降级。
 * 验收锚：业务失败（create_task 类型非法，后端发 outcome=failed）普通工具卡必须
 * 显示「失败」（现行 `ai.card.status.failed` 词表）——本文件第①例即帧级锁（status 派生失败，不依赖面板渲染）。
 *
 * 风格照抄 parts-reducer.spec.ts / frontend-tool-result-terminal.spec.ts：
 * 只驱动真实 store / 纯函数，不挂载面板。
 */
import { describe, expect, it, vi, beforeEach, afterEach } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import type { AiRunCurrent, ChatMessage, ToolPart } from '@/types/ai'
import { applyFrameToParts, deriveProjections, frontendResultStatus, historyToolCallStatus, outcomeStatus } from '@/utils/parts'
import { cardStatusOf } from '@/utils/blocks'
import { frameStatusToPendingStatus, useAiStore } from '@/stores/ai'
import { installIdentityFixture } from './ai-identity-fixture'

const api = vi.hoisted(() => ({
  history: vi.fn(),
  runsCurrent: vi.fn(),
  frontendToolResult: vi.fn(),
  confirm: vi.fn(),
  chat: vi.fn(),
  cancel: vi.fn(),
  deleteHistory: vi.fn(),
  reattachRun: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))

const frontendTools = vi.hoisted(() => ({ executeFrontendTool: vi.fn() }))
vi.mock('@/utils/frontend-tools', async (importOriginal) => ({
  ...(await importOriginal<object>()) as object,
  executeFrontendTool: frontendTools.executeFrontendTool
}))

beforeEach(() => {
  sessionStorage.clear()
  setActivePinia(createPinia())
  api.history.mockReset()
  api.runsCurrent.mockReset()
  api.frontendToolResult.mockReset()
  api.confirm.mockReset()
  api.chat.mockReset()
  api.cancel.mockReset()
  api.deleteHistory.mockReset()
  api.reattachRun.mockReset()
  api.frontendToolResult.mockResolvedValue({})
  api.chat.mockImplementation(() => new Promise(() => {}))
  api.reattachRun.mockImplementation(() => new Promise(() => {}))
  frontendTools.executeFrontendTool.mockReset()
  installIdentityFixture()
})

/**
 * 跨用例收尾：本文件的 `chat`/`reattachRun` 桩永不结算 ⇒ 模块级在途连接（`currentAbort`）
 * 不会自行清空，`setActivePinia` 只换 store 不碰它。不清则下一个用例的 `loadHistory()` 会按
 * "本端已有在途轮"跳过镜像与历史两条分支。丢弃本页签轮次 = 每个用例一张新页面。
 */
afterEach(() => {
  useAiStore().adoptFreshSession()
})

function noSuspension(): AiRunCurrent {
  return {
    found: false,
    runId: null,
    snapshotStatus: null,
    pendingEntries: [],
    unresolvedExternal: [],
    awaitingExternal: false,
    coveredSeq: null
  }
}

/** 生产同形的助手消息（以流式空文本段起头）。 */
function makeMessage(): ChatMessage {
  return {
    id: 'a-1',
    role: 'assistant',
    content: '',
    parts: [{ kind: 'text', seg: 0, text: '', streaming: true }],
    reasoning: '',
    toolRuns: [],
    pendingCall: null,
    streaming: true,
    done: false
  }
}

function toolPart(message: ChatMessage, toolCallId: string): ToolPart {
  const part = message.parts.find((item) => item.kind === 'tool' && item.toolCallId === toolCallId)
  expect(part).toBeDefined()
  return part as ToolPart
}

describe('治理 P0-1 ①：tool_result 帧 outcome 优先（业务失败不被布尔成功位掩盖）', () => {
  it('outcome=failed（异常处理器吞文本的新协议形态）⇒ 段状态 failed', () => {
    const message = makeMessage()
    applyFrameToParts(message, { type: 'tool_start', toolCallId: 'c1', name: 'create_task', kind: 'BACKEND', args: '{}' })
    applyFrameToParts(message, {
      type: 'tool_result',
      toolCallId: 'c1',
      name: 'create_task',
      kind: 'BACKEND',
      executed: true,
      status: 'EXECUTED',
      result: '任务类型非法：CREATE',
      outcome: 'failed',
      code: 'INVALID_ARGUMENT',
      retryable: false,
      target: { taskId: 7 }
    })

    // 帧级验收锚：卡头据此显示「失败」（面板按 status 派生文案，本次不改卡面）
    expect(toolPart(message, 'c1')).toMatchObject({
      status: 'failed',
      result: '任务类型非法：CREATE',
      outcome: 'failed',
      requiresAction: false
    })
    deriveProjections(message)
    expect(message.toolRuns[0]).toMatchObject({ status: 'failed' })
    // 卡头文案链（blocks.ts 状态机，不改卡面）：普通工具卡 failed ⇒「失败」，绝非「已成功」
    expect(cardStatusOf(toolPart(message, 'c1')).label).toBe('失败')
  })

  it('outcome=ok ⇒ succeeded（常规成功路）', () => {
    const message = makeMessage()
    applyFrameToParts(message, { type: 'tool_start', toolCallId: 'c2', name: 'probe_tool', kind: 'BACKEND', args: '{}' })
    applyFrameToParts(message, {
      type: 'tool_result',
      toolCallId: 'c2',
      name: 'probe_tool',
      kind: 'BACKEND',
      executed: true,
      result: 'ok',
      outcome: 'ok',
      retryable: false,
      target: null
    })
    expect(toolPart(message, 'c2')).toMatchObject({ status: 'succeeded', outcome: 'ok' })
  })

  it('outcome 八态映射表（timeout→expired / cancelled→cancelled / unknown→unknown / skipped→skipped）', () => {
    expect(outcomeStatus('ok')).toBe('succeeded')
    expect(outcomeStatus('failed')).toBe('failed')
    expect(outcomeStatus('rejected')).toBe('rejected')
    expect(outcomeStatus('blocked')).toBe('blocked')
    expect(outcomeStatus('timeout')).toBe('expired')
    expect(outcomeStatus('cancelled')).toBe('cancelled')
    // unknown 是一等状态：内部准确落 unknown（卡面由面板不显示状态标签），不得全局映射成 failed。
    expect(outcomeStatus('unknown')).toBe('unknown')
    expect(outcomeStatus('UNKNOWN')).toBe('unknown')
    expect(outcomeStatus('skipped')).toBe('skipped')
    // 缺失 / 域外值 ⇒ null（调用方回落旧口径）
    expect(outcomeStatus(undefined)).toBeNull()
    expect(outcomeStatus('bogus')).toBeNull()
  })

  it('BLOCKED 优先级仍最高：status=BLOCKED + outcome=ok ⇒ blocked；outcome=blocked 单独也落阻断口径', () => {
    const viaStatus = makeMessage()
    applyFrameToParts(viaStatus, { type: 'tool_start', toolCallId: 'b1', name: 'probe_tool', kind: 'BACKEND', args: '{}' })
    applyFrameToParts(viaStatus, {
      type: 'tool_result',
      toolCallId: 'b1',
      name: 'probe_tool',
      kind: 'BACKEND',
      executed: false,
      status: 'BLOCKED',
      outcome: 'ok'
    })
    expect(toolPart(viaStatus, 'b1')).toMatchObject({
      status: 'blocked',
      reason: '该工具不在当前工作区上下文的披露范围内，未执行'
    })

    const viaOutcome = makeMessage()
    applyFrameToParts(viaOutcome, { type: 'tool_start', toolCallId: 'b2', name: 'probe_tool', kind: 'BACKEND', args: '{}' })
    applyFrameToParts(viaOutcome, {
      type: 'tool_result',
      toolCallId: 'b2',
      name: 'probe_tool',
      kind: 'BACKEND',
      executed: false,
      outcome: 'blocked'
    })
    expect(toolPart(viaOutcome, 'b2')).toMatchObject({
      status: 'blocked',
      reason: '该工具不在当前工作区上下文的披露范围内，未执行'
    })
  })
})

describe('治理 P0-1 ③：缺 outcome 即按失败降级（回归锁）', () => {
  it('缺 outcome 时 status=EXECUTED 仍按 failed（无成功证据，不产生 outcome 键）', () => {
    const okFrame = makeMessage()
    applyFrameToParts(okFrame, { type: 'tool_start', toolCallId: 'l1', name: 'probe_tool', kind: 'BACKEND', args: '{}' })
    applyFrameToParts(okFrame, {
      type: 'tool_result',
      toolCallId: 'l1',
      name: 'probe_tool',
      kind: 'BACKEND',
      executed: true,
      status: 'EXECUTED',
      result: 'ok'
    })
    // 没有 outcome 就没有成功证据：status=EXECUTED 也不足以判成功，按真实失败降级。
    const okPart = toolPart(okFrame, 'l1')
    expect(okPart.status).toBe('failed')
    expect('outcome' in okPart).toBe(false)

    const failFrame = makeMessage()
    applyFrameToParts(failFrame, { type: 'tool_start', toolCallId: 'l2', name: 'probe_tool', kind: 'BACKEND', args: '{}' })
    applyFrameToParts(failFrame, {
      type: 'tool_result',
      toolCallId: 'l2',
      name: 'probe_tool',
      kind: 'BACKEND',
      executed: false,
      status: 'FAILED'
    })
    const failPart = toolPart(failFrame, 'l2')
    expect(failPart.status).toBe('failed')
    expect('outcome' in failPart).toBe(false)
  })
})

describe('治理 P0-1 ④：历史 toolCallStates.outcome 优先、缺省回落 status 旧表', () => {
  it('outcome=failed（status=EXECUTED 同帧）⇒ 刷新后段状态 failed；无 outcome ⇒ status 词表照旧', async () => {
    const store = useAiStore()
    const sid = store.sessionId
    api.history.mockResolvedValue({
      sessionId: sid,
      count: 2,
      messages: [
        {
          type: 'ASSISTANT',
          text: '历史工具轮',
          toolCalls: [
            { id: 'h1', type: 'function', name: 'create_task', arguments: '{}' },
            { id: 'h2', type: 'function', name: 'danger_tool', arguments: '{}' }
          ],
          toolCallStates: {
            h1: { status: 'EXECUTED', kind: 'BACKEND', outcome: 'failed', code: 'INVALID_ARGUMENT' },
            h2: { status: 'REJECTED', kind: 'CONFIRM' }
          }
        }
      ]
    })
    api.runsCurrent.mockResolvedValue(noSuspension())

    await store.loadHistory()

    const message = store.messages[0] as ChatMessage
    expect(toolPart(message, 'h1')).toMatchObject({ status: 'failed', kind2: 'BACKEND', requiresAction: false })
    // 无 outcome 的条目回落 status 旧表（REJECTED → rejected），旧载荷行为不变
    expect(toolPart(message, 'h2')).toMatchObject({ status: 'rejected', kind2: 'CONFIRM' })
  })
})

describe('治理 P0-1 ⑤：回灌 POST 请求体携带前端执行器 outcome', () => {
  it('submitFrontendToolResult 带 outcome 时请求体含该字段；不带时旧形态无该键', async () => {
    const store = useAiStore()

    await store.submitFrontendToolResult('t1', '结果文本', 'frontend-executor', false, 'run-1', 'failed')
    expect(api.frontendToolResult).toHaveBeenCalledWith({
      runId: 'run-1',
      toolCallId: 't1',
      result: '结果文本',
      source: 'frontend-executor',
      outcome: 'failed'
    }, expect.objectContaining({ headers: expect.any(Object) }))

    api.frontendToolResult.mockClear()
    await store.submitFrontendToolResult('t2', '结果文本', 'frontend-executor', false, 'run-1')
    const payload = api.frontendToolResult.mock.calls[0]?.[0] as Record<string, unknown>
    expect(payload).toEqual({ runId: 'run-1', toolCallId: 't2', result: '结果文本', source: 'frontend-executor' })
    expect('outcome' in payload).toBe(false)
  })

  it('runFrontendTool 集成：执行器 outcome=failed ⇒ 段 failed 且回灌 POST 带 outcome=failed', async () => {
    frontendTools.executeFrontendTool.mockResolvedValue({
      ok: false,
      outcome: 'failed',
      availability: 'degraded',
      result: '页面动作失败'
    })
    const store = useAiStore()
    store.handleFrame({ type: 'start', runId: 'run-1', sessionId: store.sessionId, seq: '1' })
    const assistant = store.appendAssistantMessage()
    store.handleFrame({
      type: 'frontend_tool_request',
      toolCallId: 'r1',
      name: 'probe.tool',
      args: '{}',
      timeoutSeconds: 120,
      runId: 'run-1',
      seq: '2'
    })

    await vi.waitFor(() => expect(api.frontendToolResult).toHaveBeenCalledWith(
      expect.objectContaining({ runId: 'run-1', toolCallId: 'r1', outcome: 'failed' }),
      expect.objectContaining({ headers: expect.any(Object) })
    ))
    expect(toolPart(assistant, 'r1')).toMatchObject({ status: 'failed', requiresAction: false })
  })
})

describe('治理 P0-1 I1：frontend_tool_result 帧带 outcome 时 outcome 优先', () => {
  it('outcome=failed + status=FRONTEND_RESULT ⇒ 段状态 failed（旧表不再盖成 succeeded）', () => {
    const message = makeMessage()
    applyFrameToParts(message, {
      type: 'frontend_tool_request',
      toolCallId: 'f1',
      name: 'probe.tool',
      args: '{}',
      timeoutSeconds: 120
    })
    applyFrameToParts(message, {
      type: 'frontend_tool_result',
      toolCallId: 'f1',
      name: 'probe.tool',
      executed: false,
      status: 'FRONTEND_RESULT',
      result: '页面动作失败',
      outcome: 'failed',
      code: 'EXECUTOR_FAILED',
      retryable: true,
      target: null
    })
    expect(toolPart(message, 'f1')).toMatchObject({
      status: 'failed',
      result: '页面动作失败',
      requiresAction: false
    })
    deriveProjections(message)
    expect(message.toolRuns[0]).toMatchObject({ status: 'failed' })
  })

  it('缺 outcome 时只按 status 词表：status=FRONTEND_RESULT ⇒ succeeded、status 缺失 ⇒ failed', () => {
    const legacy = makeMessage()
    applyFrameToParts(legacy, {
      type: 'frontend_tool_result',
      toolCallId: 'f2',
      name: 'probe.tool',
      executed: true,
      status: 'FRONTEND_RESULT',
      result: 'ok'
    })
    expect(toolPart(legacy, 'f2')).toMatchObject({ status: 'succeeded' })

    const fallback = makeMessage()
    applyFrameToParts(fallback, {
      type: 'frontend_tool_result',
      toolCallId: 'f3',
      name: 'probe.tool',
      executed: false
    })
    expect(toolPart(fallback, 'f3')).toMatchObject({ status: 'failed' })
  })
})

describe('治理 P0-1 M1：历史非终态条目不被 outcome=unknown 覆写', () => {
  it('status=PENDING ⇒ 保持 pending；status=APPROVED ⇒ 恢复 running + approved（不落 unknown/failed）', async () => {
    const store = useAiStore()
    const sid = store.sessionId
    api.history.mockResolvedValue({
      sessionId: sid,
      count: 2,
      messages: [
        {
          type: 'ASSISTANT',
          text: '等待人工的历史轮',
          toolCalls: [
            { id: 'm1', type: 'function', name: 'danger_tool', arguments: '{}' },
            { id: 'm2', type: 'function', name: 'danger_tool', arguments: '{}' }
          ],
          toolCallStates: {
            m1: { status: 'PENDING', kind: 'CONFIRM', outcome: 'unknown' },
            // 真实载荷的 APPROVED 条目带 decision=approved（后端由条目态派生），历史面必须一并还原。
            m2: { status: 'APPROVED', kind: 'CONFIRM', outcome: 'unknown', decision: 'approved' }
          }
        }
      ]
    })
    api.runsCurrent.mockResolvedValue(noSuspension())

    await store.loadHistory()

    const message = store.messages[0] as ChatMessage
    expect(toolPart(message, 'm1')).toMatchObject({ status: 'pending', kind2: 'CONFIRM' })
    // 已批准 = 执行中（running + approved 决策事实），不是等待人工，也不是 unknown/failed。
    expect(toolPart(message, 'm2')).toMatchObject({
      status: 'running',
      kind2: 'CONFIRM',
      decision: 'approved'
    })
  })
})

describe('契约增量：SKIPPED 一等状态（上游确定性失败 ⇒ 本工具未执行）', () => {
  it('tool_result outcome=skipped（真实后端序列：无 tool_start）⇒ 仅凭帧建段、只落「输出」、reason 不存在（不双显）', () => {
    const TEXT = '未执行：上游 start_export 失败（PRECHECK_NOT_PASSED），本调用已跳过'
    const message = makeMessage()
    // 真实序列：批次停走时该调用**从未执行**，后端只发 tool_result（不发 tool_start）。
    applyFrameToParts(message, {
      type: 'tool_result',
      toolCallId: 's1',
      name: 'start_import',
      kind: 'BACKEND',
      executed: false,
      status: 'SKIPPED',
      outcome: 'skipped',
      code: 'UPSTREAM_FAILED',
      result: TEXT
    })

    // 仅凭 tool_result 建段（不依赖先行 tool_start）
    expect(message.parts.filter((part) => part.kind === 'tool')).toHaveLength(1)
    const part = toolPart(message, 's1')
    expect(part).toMatchObject({
      status: 'skipped',
      result: TEXT,
      outcome: 'skipped',
      requiresAction: false
    })
    deriveProjections(message)
    expect(message.toolRuns[0]).toMatchObject({ status: 'skipped' })
    // 卡面状态词表：skipped ⇒「已跳过」（中性灰族），不是「执行失败」也不是「已超时」
    expect(cardStatusOf(part)).toEqual({ key: 'skipped', label: '已跳过', tone: 'neutral' })

    // F1 收口 I-3（裁决）：reason 键根本不写 ⇒ AiPanel 红色「原因」行（`!isBlankText(part.reason)`）
    // 自然不渲染，同一句文案只在「输出」出现一次（卡面同文双显清零）。
    expect(Object.prototype.hasOwnProperty.call(part, 'reason')).toBe(false)
    expect(part.reason).toBeUndefined()
    const carrying = [part.result, part.reason].filter((text) => typeof text === 'string' && text.includes(TEXT))
    expect(carrying).toHaveLength(1)
  })

  it('旧帧只带 envelope message（缺 result）⇒ 现行协议不升格为输出：无输出、无 reason（不双显）', () => {
    const TEXT = '未执行：上游 start_export 失败，本工具未执行'
    const message = makeMessage()
    applyFrameToParts(message, {
      type: 'tool_result',
      toolCallId: 's2',
      name: 'start_import',
      kind: 'BACKEND',
      executed: false,
      status: 'SKIPPED',
      outcome: 'skipped',
      code: 'UPSTREAM_FAILED',
      message: TEXT,
      result: null
    })
    const part = toolPart(message, 's2')
    expect(part).toMatchObject({ status: 'skipped', requiresAction: false })
    // 现行协议只认帧 result：缺 result 即无输出，不为仅 message 的旧信封新增兼容回退。
    expect(part.result).toBeNull()
    // 不双显：同一句文案在 result/reason 两处都不出现（reason 键根本不写）。
    expect(Object.prototype.hasOwnProperty.call(part, 'reason')).toBe(false)
    expect([part.result, part.reason].filter((text) => typeof text === 'string' && text.includes(TEXT)))
      .toHaveLength(0)
    // skipped 默认隐藏：无决策、无需操作 ⇒ 面板按 shouldShowToolPart 判隐藏。
    expect(part.decision).toBeUndefined()
  })

  it('历史 toolCallStates 的 SKIPPED status / outcome=skipped ⇒ 刷新后段状态 skipped', async () => {
    const store = useAiStore()
    const sid = store.sessionId
    api.history.mockResolvedValue({
      sessionId: sid,
      count: 2,
      messages: [
        {
          type: 'ASSISTANT',
          text: '上游失败批次',
          toolCalls: [
            { id: 's1', type: 'function', name: 'start_import', arguments: '{}' },
            { id: 's2', type: 'function', name: 'start_publish', arguments: '{}' }
          ],
          toolCallStates: {
            s1: { status: 'SKIPPED', kind: 'BACKEND' },
            s2: { status: 'EXECUTED', kind: 'BACKEND', outcome: 'skipped', code: 'UPSTREAM_FAILED' }
          }
        }
      ]
    })
    api.runsCurrent.mockResolvedValue(noSuspension())

    await store.loadHistory()

    const message = store.messages[0] as ChatMessage
    expect(toolPart(message, 's1')).toMatchObject({ status: 'skipped', kind2: 'BACKEND', requiresAction: false })
    expect(toolPart(message, 's2')).toMatchObject({ status: 'skipped', kind2: 'BACKEND', requiresAction: false })
    expect(cardStatusOf(toolPart(message, 's1')).label).toBe('已跳过')
  })
})

describe('契约增量：PRECHECK_FAILED 历史终态（outcome 缺失时不得误显示成功）', () => {
  it('历史 toolCallStates 的 PRECHECK_FAILED（无 outcome）⇒ 刷新后段状态 failed，而非占位 succeeded', async () => {
    const store = useAiStore()
    api.history.mockResolvedValue({
      sessionId: store.sessionId,
      count: 2,
      messages: [
        {
          type: 'ASSISTANT',
          text: '预检未通过，本次未进入确认门',
          toolCalls: [
            { id: 'pf1', type: 'function', name: 'start_publish', arguments: '{"taskId":5}' }
          ],
          // 真实载荷可能不带 outcome（旧写入 / 回灌重建）—— 只有 status 可依
          toolCallStates: {
            pf1: { status: 'PRECHECK_FAILED', kind: 'CONFIRM' }
          }
        }
      ]
    })
    api.runsCurrent.mockResolvedValue(noSuspension())

    await store.loadHistory()

    const message = store.messages[0] as ChatMessage
    expect(toolPart(message, 'pf1')).toMatchObject({ status: 'failed', kind2: 'CONFIRM', requiresAction: false })
    // 现行契约：PRECHECK_FAILED 归普通 failed 词表（「失败」）；从未批准、未进确认门，
    // 不显示任何批准态文案（如「已批准 · 执行失败」）。
    expect(cardStatusOf(toolPart(message, 'pf1')).label).toBe('失败')
  })
})

describe('治理 P0-1 M2：blocked 卡面 reason 按 code 选择', () => {
  it('TOOL_ALREADY_CLAIMED ⇒ 互斥抢占文案；SCOPE_NOT_DISCLOSED / 缺省 ⇒ 原文案', () => {
    const claimed = makeMessage()
    applyFrameToParts(claimed, {
      type: 'tool_result',
      toolCallId: 'k1',
      name: 'probe_tool',
      kind: 'BACKEND',
      executed: false,
      status: 'BLOCKED',
      outcome: 'blocked',
      code: 'TOOL_ALREADY_CLAIMED'
    })
    expect(toolPart(claimed, 'k1')).toMatchObject({
      status: 'blocked',
      reason: '该操作已由另一实例执行，本次未重复执行'
    })

    const scope = makeMessage()
    applyFrameToParts(scope, {
      type: 'tool_result',
      toolCallId: 'k2',
      name: 'probe_tool',
      kind: 'BACKEND',
      executed: false,
      status: 'BLOCKED',
      outcome: 'blocked',
      code: 'SCOPE_NOT_DISCLOSED'
    })
    expect(toolPart(scope, 'k2')).toMatchObject({
      status: 'blocked',
      reason: '该工具不在当前工作区上下文的披露范围内，未执行'
    })

    const noCode = makeMessage()
    applyFrameToParts(noCode, {
      type: 'tool_result',
      toolCallId: 'k3',
      name: 'probe_tool',
      kind: 'BACKEND',
      executed: false,
      status: 'BLOCKED',
      outcome: 'blocked'
    })
    expect(toolPart(noCode, 'k3')).toMatchObject({
      status: 'blocked',
      reason: '该工具不在当前工作区上下文的披露范围内，未执行'
    })
  })

  // B23L1 批③b：资源锁冲突 / 目标资源不成立 —— 与"未披露"分开说，且只增不改（既有两支保持原样）
  it('RESOURCE_LOCKED / TARGET_INVALID ⇒ 各自的阻断文案（status 仍是 blocked，不被降级）', () => {
    const locked = makeMessage()
    applyFrameToParts(locked, {
      type: 'tool_result',
      toolCallId: 'k4',
      name: 'start_import',
      kind: 'CONFIRM',
      executed: false,
      status: 'BLOCKED',
      outcome: 'blocked',
      code: 'RESOURCE_LOCKED',
      retryable: true
    })
    expect(toolPart(locked, 'k4')).toMatchObject({
      status: 'blocked',
      reason: '该任务已有作业在执行，本次未执行'
    })

    const invalid = makeMessage()
    applyFrameToParts(invalid, {
      type: 'tool_result',
      toolCallId: 'k5',
      name: 'start_import',
      kind: 'CONFIRM',
      executed: false,
      status: 'BLOCKED',
      outcome: 'blocked',
      code: 'TARGET_INVALID',
      retryable: false
    })
    expect(toolPart(invalid, 'k5')).toMatchObject({
      status: 'blocked',
      reason: '目标资源不存在或不在当前任务内，本次未执行'
    })

    // 只升不降：两支都仍是阻断口径（不是 failed/succeeded），且既有两支在上面那例原样通过
    expect(outcomeStatus('blocked')).toBe('blocked')
  })

  // 批次6A 返修（6C 建议，不扩散）：错入口是"走错通道"，不是"越出披露范围"——
  // 用户原因改准为一句可行动的人话，不带内部码 / 回灌路径 / 「当前页面 / 披露范围」机器话术。
  it('TOOL_KIND_MISMATCH ⇒ 人话「这一步没有执行」，不冒充披露范围拦截', () => {
    const mismatch = makeMessage()
    applyFrameToParts(mismatch, {
      type: 'tool_result',
      toolCallId: 'k6',
      name: 'probe.tool',
      kind: 'FRONTEND',
      executed: false,
      status: 'BLOCKED',
      outcome: 'blocked',
      code: 'TOOL_KIND_MISMATCH'
    })
    const part = toolPart(mismatch, 'k6')
    expect(part.status).toBe('blocked')
    expect(part.reason).toContain('这一步没有执行')
    expect(part.reason).not.toContain('披露范围')
    expect(part.reason).not.toContain('当前页面')
    expect(part.reason).not.toContain('/api/ai/frontend-tool-result')
    expect(part.reason).not.toContain('TOOL_KIND_MISMATCH')
  })
})

describe('旧状态映射已删除（零生产者，不保留旧协议）', () => {
  it('SUCCEEDED / SHEET_DISABLED 不再映射为成功或失败；现行相邻状态不变', () => {
    const REMOVED: Array<[string, () => unknown]> = [
      ['frontendResultStatus(SUCCEEDED)', () => frontendResultStatus('SUCCEEDED')],
      ['frameStatusToPendingStatus(SUCCEEDED)', () => frameStatusToPendingStatus('SUCCEEDED')],
      ['historyToolCallStatus(SHEET_DISABLED)', () => historyToolCallStatus('SHEET_DISABLED')]
    ]
    for (const [name, read] of REMOVED) {
      expect(read(), name).toBeNull()
    }

    expect(historyToolCallStatus('PRECHECK_FAILED')).toBe('failed')
    expect(historyToolCallStatus('BLOCKED')).toBe('blocked')
    expect(historyToolCallStatus('EXECUTED')).toBe('succeeded')
    expect(frontendResultStatus('FRONTEND_RESULT')).toBe('succeeded')
    expect(frameStatusToPendingStatus('FRONTEND_RESULT')).toBe('succeeded')
  })
})
