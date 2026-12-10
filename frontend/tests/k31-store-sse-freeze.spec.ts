import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { useAiStore } from '@/stores/ai'
import type { AiRunCurrent, AiRunCurrentEntry, ChatMessage, ToolPart } from '@/types/ai'
import { resetAiIdentityCache } from '@/utils/ai-identity'
import { installIdentityFixture } from './ai-identity-fixture'
import { FakeBroadcastChannel, FakeLockManager } from './tab-ownership-fixtures'

const api = vi.hoisted(() => ({
  history: vi.fn(),
  runsCurrent: vi.fn(),
  uiSnapshot: vi.fn(),
  frontendToolClaim: vi.fn(),
  reissueFrontendToolRequests: vi.fn(),
  frontendToolResult: vi.fn(),
  reattachRun: vi.fn(),
  createSession: vi.fn(),
  chat: vi.fn(),
  cancel: vi.fn(),
  deleteHistory: vi.fn(),
  confirm: vi.fn(),
  feedbackSubmit: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))
vi.mock('@/router', () => ({
  default: { push: async () => undefined },
  ROUTE_NAMES: new Proxy({}, { get: (_target, key) => String(key) })
}))

const frontendTools = vi.hoisted(() => ({ executeFrontendTool: vi.fn() }))
vi.mock('@/utils/frontend-tools', async (importOriginal) => ({
  ...(await importOriginal<object>()) as object,
  executeFrontendTool: frontendTools.executeFrontendTool
}))

const OK_EXECUTION = { ok: true, outcome: 'ok' as const, availability: 'available' as const, result: '已执行' }

function current(entries: AiRunCurrentEntry[], overrides: Partial<AiRunCurrent> = {}): AiRunCurrent {
  return {
    found: true,
    runId: 'run-freeze',
    snapshotStatus: 'SUSPENDED',
    pendingEntries: entries,
    unresolvedExternal: entries.filter((entry) => entry.entryStatus === 'PENDING').map((entry) => entry.toolCallId),
    awaitingExternal: entries.some((entry) => entry.entryStatus === 'PENDING'),
    coveredSeq: '4',
    ...overrides
  }
}

function automaticEntry(toolCallId = 'tool-auto'): AiRunCurrentEntry {
  return {
    toolCallId,
    entryStatus: 'PENDING',
    kind: 'FRONTEND',
    name: 'navigate_to',
    arguments: '{"page":"export"}',
    req: true
  }
}

function seedTool(
    store: ReturnType<typeof useAiStore>,
    toolCallId: string,
    status: ToolPart['status'] = 'pending',
    runId = 'run-freeze'
): ChatMessage {
  const host = store.appendAssistantMessage('')
  host.runId = runId
  store.upsertToolPart(host, {
    toolCallId,
    name: 'navigate_to',
    kind2: 'FRONTEND',
    status,
    args: '{"page":"export"}',
    requiresAction: false
  })
  store.activeRunId = runId
  return host
}

function requestFrame(toolCallId: string, runId = 'run-freeze') {
  return {
    type: 'frontend_tool_request' as const,
    toolCallId,
    name: 'navigate_to',
    args: '{"page":"export"}',
    runId
  }
}

function toolPart(message: ChatMessage, toolCallId: string): ToolPart | undefined {
  return message.parts.find((part): part is ToolPart => part.kind === 'tool' && part.toolCallId === toolCallId)
}

class GatedLockManager {
  private readonly grants: Array<() => void> = []

  get pending(): number {
    return this.grants.length
  }

  request(_name: string, _options: { ifAvailable?: boolean }, callback: (lock: { name: string } | null) => unknown): Promise<unknown> {
    return new Promise((resolve) => {
      this.grants.push(() => {
        void Promise.resolve(callback({ name: _name })).then(() => resolve(undefined), () => resolve(undefined))
      })
    })
  }

  grant(): void {
    this.grants.shift()?.()
  }
}

beforeEach(() => {
  sessionStorage.clear()
  localStorage.clear()
  resetAiIdentityCache()
  setActivePinia(createPinia())
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  frontendTools.executeFrontendTool.mockReset()
  frontendTools.executeFrontendTool.mockResolvedValue(OK_EXECUTION)
  Object.defineProperty(navigator, 'locks', { value: new FakeLockManager(), configurable: true })
  vi.stubGlobal('BroadcastChannel', FakeBroadcastChannel)
  api.history.mockResolvedValue({ sessionId: 'x', count: 0, messages: [] })
  api.runsCurrent.mockResolvedValue(current([], { found: false, runId: null, snapshotStatus: null, awaitingExternal: false }))
  api.frontendToolResult.mockResolvedValue({})
  api.reattachRun.mockImplementation(() => new Promise(() => {}))
  api.createSession.mockResolvedValue('session-new')
  api.cancel.mockResolvedValue({})
  api.deleteHistory.mockResolvedValue({})
  api.uiSnapshot.mockRejectedValue(new Error('snapshot unavailable'))
  api.frontendToolClaim.mockResolvedValue({outcome: 'WON', won: true})
  api.reissueFrontendToolRequests.mockResolvedValue({reissued: []})
  installIdentityFixture()
})

afterEach(() => {
  useAiStore().adoptFreshSession()
  resetAiIdentityCache()
  vi.unstubAllGlobals()
  Object.defineProperty(navigator, 'locks', { value: undefined, configurable: true })
})

describe('K3.1 store/SSE 冻结回归', () => {
  it('自动工具-only 快照恢复：零执行建连；快照后新请求由 claim 胜者执行并续收', async () => {
    const store = useAiStore()
    store.sessionId = 'session-auto-only'
    const entry = automaticEntry()
    api.runsCurrent.mockResolvedValue(current([entry]))
    api.uiSnapshot.mockResolvedValue({
      runId: 'run-freeze',
      sessionId: 'session-auto-only',
      runEpoch: '1',
      snapshotVersion: '1',
      coveredSeq: '8',
      status: 'SUSPENDED',
      parts: [{
        kind: 'tool',
        toolCallId: entry.toolCallId,
        seq: '8',
        tool: {
          name: entry.name,
          kind: 'FRONTEND',
          args: entry.arguments ?? '{}',
          status: 'PENDING',
          executed: false,
          result: null
        }
      }],
      pending: [{
        batchIndex: 0,
        toolCallId: entry.toolCallId,
        name: entry.name,
        kind: 'FRONTEND',
        args: entry.arguments ?? '{}',
        status: 'PENDING',
        req: true,
        executed: false,
        claimedAtMs: '0',
        claimedEpoch: '0'
      }],
      terminal: null
    })
    const reconnect = vi.spyOn(store, 'reconnectSuspendedRun')

    await store.restoreSuspendedSnapshot(() => true)

    // 恢复零副作用：不执行、不回灌；自动工具-only 仍建立续收连接。
    expect(api.frontendToolResult).not.toHaveBeenCalled()
    expect(frontendTools.executeFrontendTool).not.toHaveBeenCalled()
    expect(store.suspended).toBe(false)
    await vi.waitFor(() => expect(api.reattachRun).toHaveBeenCalledTimes(1))
    expect(api.reattachRun.mock.calls[0]?.[2]).toMatchObject({awaitingInput: false})

    // 快照之后的新请求（seq > coveredSeq）只有 claim 胜者执行并回灌。
    store.handleFrame({
      type: 'frontend_tool_request',
      runId: 'run-freeze',
      toolCallId: entry.toolCallId,
      name: entry.name,
      args: entry.arguments ?? '{}',
      timeoutSeconds: 120,
      // 恢复期的请求帧由 reissue 铸造令牌并随帧下发；没有服务端令牌时前端不得认领。
      executionToken: 'tok-freeze',
      seq: '9'
    } as never)
    await vi.waitFor(() => expect(api.frontendToolResult).toHaveBeenCalledTimes(1))
    expect(frontendTools.executeFrontendTool).toHaveBeenCalledTimes(1)
    expect(reconnect).toHaveBeenCalledWith('run-freeze', entry.toolCallId, expect.any(Boolean), expect.any(Number))
    // 单飞：已有活连接时续收并入它，不重复建连；仍在跑的连接保持 awaitingInput=false。
    expect(api.reattachRun.mock.calls.length).toBeGreaterThanOrEqual(1)
    expect(api.reattachRun.mock.calls.at(-1)?.[2]).toMatchObject({awaitingInput: false})
  })

  it('无 Web Locks：实时无快照锚的 navigate_to 允许页面令牌安全重放，恰好执行一次并回灌真实 ok', async () => {
    Object.defineProperty(navigator, 'locks', { value: undefined, configurable: true })
    const store = useAiStore()
    store.sessionId = 'session-no-locks'
    const host = seedTool(store, 'tool-no-locks', 'pending', 'run-nolocks')

    await store.runFrontendTool(host, requestFrame('tool-no-locks', 'run-nolocks'))

    // 唯一出口（K3 终审）：本用例是实时无 snapshot anchor 的幂等 navigate_to，指南明确允许在
    // 锁能力不可用时用页面令牌安全重放以取得真实结局；不进入恢复 claim、不 reissue、不伪造 unknown。
    expect(frontendTools.executeFrontendTool).toHaveBeenCalledTimes(1)
    expect(api.frontendToolResult).toHaveBeenCalledTimes(1)
    expect(api.frontendToolResult.mock.calls[0]?.[0]).toMatchObject({
      toolCallId: 'tool-no-locks',
      outcome: 'ok',
      result: '已执行'
    })
    expect(toolPart(host, 'tool-no-locks')?.status).toBe('succeeded')
    expect(api.frontendToolClaim).not.toHaveBeenCalled()
    expect(api.reissueFrontendToolRequests).not.toHaveBeenCalled()
  })

  it('工具锁竞争失败时只等待持锁方权威结果：不执行、不回灌 unknown、不本地结算', async () => {
    Object.defineProperty(navigator, 'locks', {
      value: { request: vi.fn(async (_name, _options, callback) => callback(null)) },
      configurable: true
    })
    const store = useAiStore()
    store.sessionId = 'session-contended'
    const host = seedTool(store, 'tool-contended')

    await store.runFrontendTool(host, requestFrame('tool-contended'))

    expect(frontendTools.executeFrontendTool).not.toHaveBeenCalled()
    expect(api.frontendToolResult).not.toHaveBeenCalled()
    expect(toolPart(host, 'tool-contended')).toMatchObject({ status: 'pending', requiresAction: false })
  })

  it('历史占位 unknown 遇真实 PENDING 快照时翻回 pending 可操作卡', async () => {
    const store = useAiStore()
    store.sessionId = 'session-placeholder'
    api.history.mockResolvedValue({
      sessionId: 'session-placeholder',
      count: 2,
      messages: [
        { type: 'USER', text: '继续' },
        {
          type: 'ASSISTANT',
          text: '',
          runId: 'run-placeholder',
          entryId: 'entry-placeholder',
          segments: [{ kind: 'tool', toolCallId: 'tool-placeholder', seq: '4' }],
          toolCalls: [{ id: 'tool-placeholder', name: 'start_export', arguments: '{"taskId":7}' }]
        }
      ]
    })
    api.runsCurrent.mockResolvedValue(current([{
      toolCallId: 'tool-placeholder',
      entryStatus: 'PENDING',
      kind: 'CONFIRM',
      name: 'start_export',
      arguments: '{"taskId":7}',
      req: true
    }], {runId: 'run-placeholder'}))
    // 卡的权威来源是 ui-snapshot（不是 runs/current 的条目）：PENDING 条目据此重建可操作卡。
    api.uiSnapshot.mockResolvedValue({
      runId: 'run-placeholder',
      sessionId: 'session-placeholder',
      runEpoch: '1',
      snapshotVersion: '1',
      coveredSeq: '4',
      status: 'SUSPENDED',
      parts: [{
        kind: 'tool',
        toolCallId: 'tool-placeholder',
        seq: '4',
        tool: {
          name: 'start_export',
          kind: 'CONFIRM',
          args: '{"taskId":7}',
          status: 'PENDING',
          executed: false,
          result: null
        }
      }],
      pending: [{
        batchIndex: 0,
        toolCallId: 'tool-placeholder',
        name: 'start_export',
        kind: 'CONFIRM',
        args: '{"taskId":7}',
        status: 'PENDING',
        req: true,
        executed: false,
        claimedAtMs: '0'
      }]
    })

    await store.loadHistory()

    const host = store.messages.find((message) => message.role === 'assistant') as ChatMessage
    expect(toolPart(host, 'tool-placeholder')).toMatchObject({ status: 'pending', requiresAction: true })
    expect(host.pendingCall).toMatchObject({ toolCallId: 'tool-placeholder', status: 'pending' })
  })

  it('runs/current 的条目 outcome=skipped 按同一结局词表消费', async () => {
    const store = useAiStore()
    store.sessionId = 'session-outcome'
    api.runsCurrent.mockResolvedValue(current([{
      toolCallId: 'tool-skipped',
      entryStatus: 'SKIPPED',
      kind: 'FRONTEND',
      name: 'navigate_to',
      outcome: 'skipped'
    } as AiRunCurrentEntry], { runId: 'run-skipped', awaitingExternal: false, unresolvedExternal: [] }))
    // 结局词表由权威快照的条目状态消费：SKIPPED 不得折成 failed/succeeded。
    api.uiSnapshot.mockResolvedValue({
      runId: 'run-skipped',
      sessionId: 'session-outcome',
      runEpoch: '1',
      snapshotVersion: '1',
      coveredSeq: '4',
      status: 'SUSPENDED',
      parts: [{
        kind: 'tool',
        toolCallId: 'tool-skipped',
        seq: '4',
        tool: {
          name: 'navigate_to',
          kind: 'FRONTEND',
          args: '{"page":"export"}',
          status: 'SKIPPED',
          outcome: 'skipped',
          executed: false,
          result: null
        }
      }],
      pending: [{
        batchIndex: 0,
        toolCallId: 'tool-skipped',
        name: 'navigate_to',
        kind: 'FRONTEND',
        args: '{"page":"export"}',
        status: 'SKIPPED',
        outcome: 'skipped',
        req: false,
        executed: false,
        claimedAtMs: '0'
      }]
    })

    await store.restoreSuspendedSnapshot(() => true)

    const restored = store.messages.find((message) => toolPart(message, 'tool-skipped') !== undefined) as ChatMessage
    expect(toolPart(restored, 'tool-skipped')).toMatchObject({ status: 'skipped', requiresAction: false })
  })

  it('换会话后不复用旧 ownershipProbe，新会话完成新代次认领', async () => {
    installIdentityFixture({ sessionId: '9401' })
    const gated = new GatedLockManager()
    Object.defineProperty(navigator, 'locks', { value: gated, configurable: true })
    api.createSession.mockResolvedValue('9402')
    const store = useAiStore()

    const old = store.ensureSession()
    await flushPromises()
    expect(gated.pending).toBe(1)

    store.adoptFreshSession()
    const fresh = store.ensureSession()
    await flushPromises()
    expect(api.createSession).toHaveBeenCalledTimes(1)
    expect(store.sessionId).toBe('9402')
    expect(store.tabOwnership).toBe('unknown')
    expect(gated.pending).toBe(2)

    gated.grant()
    await expect(old).resolves.toBe('')
    gated.grant()
    await expect(fresh).resolves.toBe('9402')
    expect(store.tabOwnership).toBe('owner')
  })

  it('前端工具收到 409 后，生成式表单的本地 unknown 必须让位后端成功终态', async () => {
    const { ApiError } = await import('@/api/http')
    const store = useAiStore()
    store.sessionId = 'session-duplicate-form'
    const host = seedTool(store, 'tool-duplicate-form', 'unknown')
    store.upsertToolPart(host, {
      toolCallId: 'tool-duplicate-form',
      name: 'generative_form',
      kind2: 'FRONTEND',
      status: 'unknown',
      requiresAction: false
    })
    api.frontendToolResult.mockRejectedValue(new ApiError(
      '该工具调用已有裁决',
      409,
      'DUPLICATE_TOOL_CALL_ID',
      { status: 'FRONTEND_RESULT' }
    ))

    await store.submitFrontendToolResult(
      'tool-duplicate-form',
      '本地未知结局',
      'frontend-executor',
      false,
      'run-freeze',
      'unknown'
    )

    expect(toolPart(host, 'tool-duplicate-form')).toMatchObject({ status: 'succeeded', requiresAction: false })
  })

  it('409 后的权威快照可纠正本地 unknown，而不是被 first-wins 挡住', () => {
    const store = useAiStore()
    store.sessionId = 'session-gate-authority'
    const host = seedTool(store, 'tool-gate-authority', 'unknown')

    store.applyGateReceipt('tool-gate-authority', { decision: 'approved', status: 'succeeded' })

    expect(toolPart(host, 'tool-gate-authority')).toMatchObject({
      status: 'succeeded',
      decision: 'approved',
      requiresAction: false
    })
  })

  it('历史空白失败条目恢复 code 与 errorCard，不被空白清理丢弃', () => {
    const store = useAiStore()

    const messages = store.buildHistoryMessages([{
      type: 'ASSISTANT',
      text: '   ',
      errorCode: 'UPSTREAM_STREAM_ERROR',
      errorMessage: '上游连接失败'
    }])

    expect(messages).toHaveLength(1)
    expect(messages[0]).toMatchObject({
      role: 'assistant',
      code: 'UPSTREAM_STREAM_ERROR',
      done: true,
      errorCard: { code: 'UPSTREAM_STREAM_ERROR', detail: '上游连接失败' }
    })
  })

  it('同轮 assistant 合并时保留后续空白失败条目的错误事实', () => {
    const store = useAiStore()

    const messages = store.buildHistoryMessages([
      { type: 'ASSISTANT', text: '已生成的半截正文', runId: 'run-merge-error' },
      {
        type: 'ASSISTANT',
        text: '',
        runId: 'run-merge-error',
        errorCode: 'UPSTREAM_STREAM_INCOMPLETE_AFTER_PARTIAL',
        errorMessage: '缺少终帧'
      }
    ])

    expect(messages).toHaveLength(1)
    expect(messages[0]?.content).toBe('已生成的半截正文')
    expect(messages[0]).toMatchObject({
      code: 'UPSTREAM_STREAM_INCOMPLETE_AFTER_PARTIAL',
      errorCard: { code: 'UPSTREAM_STREAM_INCOMPLETE_AFTER_PARTIAL', detail: '缺少终帧' }
    })
  })

  it('未知活性出口收到 409 后不再用本地 unknown 覆盖后端成功结局', async () => {
    const { ApiError } = await import('@/api/http')
    Object.defineProperty(navigator, 'locks', { value: undefined, configurable: true })
    const store = useAiStore()
    store.sessionId = 'session-uncertain-duplicate'
    const host = seedTool(store, 'tool-uncertain-duplicate', 'pending', 'run-dup409')
    api.frontendToolResult.mockRejectedValue(new ApiError(
      '该工具调用已有裁决',
      409,
      'DUPLICATE_TOOL_CALL_ID',
      { status: 'FRONTEND_RESULT' }
    ))

    await store.runFrontendTool(host, requestFrame('tool-uncertain-duplicate', 'run-dup409'))

    expect(toolPart(host, 'tool-uncertain-duplicate')).toMatchObject({
      status: 'succeeded',
      requiresAction: false
    })
  })
})
