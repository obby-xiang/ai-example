/**
 * 恢复失败时的被动锚点：
 * - 快照读取失败 / 缺段 / 身份不符：保留现场并明确 `snapshot-unavailable` 缺口；
 * - 不建连、不回退 history、不用 `0` 当锚点；
 * - reissue 失败同样保留现场与缺口，不建立续收连接。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { ApiError } from '@/api/http'
import type { AiRunCurrent, ChatMessage, MessagePart } from '@/types/ai'
import { useAiStore } from '@/stores/ai'
import { installIdentityFixture } from './ai-identity-fixture'

const api = vi.hoisted(() => ({
  history: vi.fn(),
  runsCurrent: vi.fn(),
  uiSnapshot: vi.fn(),
  reissueFrontendToolRequests: vi.fn(),
  frontendToolClaim: vi.fn(),
  reattachRun: vi.fn(),
  chat: vi.fn(),
  cancel: vi.fn(),
  deleteHistory: vi.fn(),
  frontendToolResult: vi.fn(),
  confirm: vi.fn(),
  getContext: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))

const RUN = 'run-passive'

function runCurrent(over: Partial<AiRunCurrent> = {}): AiRunCurrent {
  return {
    found: true,
    runId: RUN,
    snapshotStatus: 'SUSPENDED',
    pendingEntries: [],
    unresolvedExternal: [],
    awaitingExternal: true,
    runEpoch: null,
    snapshotVersion: null,
    coveredSeq: null,
    ...over
  }
}

function snapshotView(over: Record<string, unknown> = {}) {
  return {
    runId: RUN,
    sessionId: 's-passive',
    runEpoch: '1',
    snapshotVersion: '2',
    coveredSeq: '7',
    status: 'SUSPENDED',
    parts: [{ kind: 'text', text: '权威正文', seq: '6' }],
    pending: [],
    terminal: null,
    ...over
  }
}

function textPart(text: string): MessagePart {
  return { kind: 'text', seg: 0, text, streaming: false }
}

function host(): ChatMessage {
  return {
    id: 'a-passive',
    role: 'assistant',
    content: '本地现场',
    parts: [textPart('本地现场')],
    reasoning: '',
    toolRuns: [],
    pendingCall: null,
    streaming: false,
    done: false,
    runId: RUN
  }
}

beforeEach(() => {
  sessionStorage.clear()
  localStorage.clear()
  setActivePinia(createPinia())
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.history.mockResolvedValue({ sessionId: 's-passive', count: 0, messages: [] })
  api.runsCurrent.mockResolvedValue(runCurrent())
  api.reattachRun.mockImplementation(() => new Promise(() => {}))
  installIdentityFixture()
})

describe('恢复失败的被动锚点', () => {
  it('coveredSeq 为 null 且快照读取失败：保留正文与游标，标记缺口，不建连也不回退 history', async () => {
    const store = useAiStore()
    store.sessionId = 's-passive'
    store.historyLoaded = true
    const local = host()
    local.streaming = true
    store.messages = [local]
    store.loading = true
    api.uiSnapshot.mockRejectedValue(new ApiError('snapshot down', 503, 'AI_SNAPSHOT_UNAVAILABLE', null))

    await store.restoreSuspendedSnapshot(() => true)

    expect(local.content).toBe('本地现场')
    expect(local.streaming).toBe(false)
    expect(store.loading).toBe(false)
    expect(local.recoveryGap).toBe(true)
    expect(store.recoveryGap?.reason).toBe('snapshot-unavailable')
    expect(store.runSeq[RUN]).toBeUndefined()
    expect(api.reattachRun).not.toHaveBeenCalled()
    expect(api.history).not.toHaveBeenCalled()
    expect(api.frontendToolResult).not.toHaveBeenCalled()
  })

  it('快照身份不符（另行 sessionId）：拒绝写入并保留现场', async () => {
    const store = useAiStore()
    store.sessionId = 's-passive'
    store.historyLoaded = true
    const local = host()
    store.messages = [local]
    api.uiSnapshot.mockResolvedValue(snapshotView({sessionId: 's-other'}))

    await store.restoreSuspendedSnapshot(() => true)

    expect(local.content).toBe('本地现场')
    expect(local.recoveryGap).toBe(true)
    expect(store.recoveryGap?.reason).toBe('snapshot-unavailable')
    expect(api.reattachRun).not.toHaveBeenCalled()
  })

  it('reissue 失败：快照可读也不建连，保留缺口等待重试', async () => {
    const store = useAiStore()
    store.sessionId = 's-passive'
    store.historyLoaded = true
    store.messages = [host()]
    api.uiSnapshot.mockResolvedValue(snapshotView({
      pending: [{
        batchIndex: 0,
        toolCallId: 'tc-auto',
        name: 'navigate_to',
        kind: 'FRONTEND',
        args: '{"page":"tasks"}',
        status: 'PENDING',
        req: true,
        executed: false,
        claimedAtMs: '0',
        claimedEpoch: '0'
      }]
    }))
    api.reissueFrontendToolRequests.mockRejectedValue(new ApiError('reissue down', 503, 'AI_SNAPSHOT_UNAVAILABLE', null))

    await store.restoreSuspendedSnapshot(() => true)

    expect(store.recoveryGap?.reason).toBe('snapshot-unavailable')
    expect(api.reattachRun).not.toHaveBeenCalled()
    expect(api.frontendToolResult).not.toHaveBeenCalled()
  })
})
