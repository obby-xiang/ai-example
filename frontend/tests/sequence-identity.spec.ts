/**
 * S5 · 帧序号身份（coveredSeq / lastSeq / seq）按十进制字符串全链透传。
 *
 * 行为组：
 * - URL：lastSeq 查询参数逐字透传（不 Number/Math.floor/Math.max）；
 * - frameSeq：只认十进制字符串身份，number 不再是帧序号；
 * - store 锚点：超 2^53 的更大序号可推进，较小序号不得推进锚点；
 * - 快照锚点：恢复游标恒为 coveredSeq（不与本地已应用序号取大）；快照缺失不得用 0 起收。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { SSE_PATHS } from '@/api/sse'
import { frameSeq } from '@/types/sse'
import { useAiStore } from '@/stores/ai'
import { installIdentityFixture } from './ai-identity-fixture'
import type { SseFrame } from '@/types/sse'
import type { AiRunCurrent } from '@/types/ai'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  uiSnapshot: vi.fn(),
  getContext: vi.fn(),
  chat: vi.fn(),
  cancel: vi.fn(),
  reattachRun: vi.fn(),
  confirm: vi.fn(),
  frontendToolResult: vi.fn(),
  deleteHistory: vi.fn(),
  feedbackSubmit: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))

function frame(value: Record<string, unknown>): SseFrame {
  return value as unknown as SseFrame
}

function runningSnapshot(coveredSeq: string): AiRunCurrent {
  return {
    found: true,
    runId: 'run-arc',
    snapshotStatus: 'RUNNING',
    pendingEntries: [],
    unresolvedExternal: [],
    awaitingExternal: false,
    coveredSeq
  }
}

function snapshotView(coveredSeq: string) {
  return {
    runId: 'run-arc',
    sessionId: 'sess-archive',
    runEpoch: '1',
    snapshotVersion: '1',
    coveredSeq,
    status: 'RUNNING',
    parts: [{kind: 'text', text: '正文', seq: coveredSeq}],
    pending: [],
    terminal: null
  }
}

beforeEach(() => {
  sessionStorage.clear()
  localStorage.clear()
  setActivePinia(createPinia())
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.health.mockResolvedValue({ available: true, code: 'OK' })
  api.runsCurrent.mockResolvedValue({ found: false })
  api.uiSnapshot.mockRejectedValue(new Error('snapshot unavailable'))
  api.getContext.mockResolvedValue({ source: 'none' })
  api.reattachRun.mockImplementation(() => new Promise(() => undefined))
  installIdentityFixture()
})

describe('S5 · 帧序号十进制字符串身份', () => {
  it('S5-URL：lastSeq 查询参数逐字透传，不折算', () => {
    expect(SSE_PATHS.events('run-x', '9007199254740995'))
      .toBe('/api/ai/events/run-x?lastSeq=9007199254740995')
    expect(SSE_PATHS.events('run-x', '00042'))
      .toBe('/api/ai/events/run-x?lastSeq=00042')
  })

  it('S5-frameSeq：只认十进制字符串身份，number 不再作为帧序号', () => {
    expect(frameSeq(frame({ type: 'delta', seq: '9007199254740995' }))).toBe('9007199254740995')
    expect(frameSeq(frame({ type: 'delta', seq: 9007199254740995 }))).toBeNull()
    expect(frameSeq(frame({ type: 'delta', seq: '12x' }))).toBeNull()
  })

  it('S5-anchor：超 2^53 的更大序号可推进，较小序号不得推进锚点', () => {
    const store = useAiStore()
    store.sessionId = 'sess-seq'
    const host = store.appendAssistantMessage('')

    store.handleFrame(frame({ type: 'start', runId: 'run-seq', sessionId: 'sess-seq', seq: '9007199254740994' }))
    store.handleFrame(frame({ type: 'delta', runId: 'run-seq', text: 'A', seq: '9007199254740995' }))
    store.handleFrame(frame({ type: 'delta', runId: 'run-seq', text: 'B', seq: '9007199254740996' }))
    store.handleFrame(frame({ type: 'delta', runId: 'run-seq', text: 'C', seq: '9007199254740993' }))

    expect(host.content).toBe('AB')
    expect(store.runSeq['run-seq']).toBe('9007199254740996')
  })

  it('S5-covered：coveredSeq 字符串是续收锚点，本地已应用序号不得抬高它', async () => {
    const store = useAiStore()
    store.sessionId = 'sess-archive'
    store.runSeq = { 'run-arc': '9007199254740995' }
    api.uiSnapshot.mockResolvedValue(snapshotView('9007199254740994'))

    void store.restoreInFlightRound(runningSnapshot('9007199254740994'))
    await vi.waitFor(() => expect(api.reattachRun).toHaveBeenCalled())

    expect(api.reattachRun).toHaveBeenCalledWith(
      'run-arc',
      expect.anything(),
      expect.objectContaining({ lastSeq: '9007199254740994' })
    )
    expect(store.runSeq['run-arc']).toBe('9007199254740994')
  })

  it('S5-covered-missing：快照缺失时保留现场、不建连，也不用 0 起收', async () => {
    const store = useAiStore()
    store.sessionId = 'sess-archive-zero'
    api.uiSnapshot.mockRejectedValue(new Error('snapshot down'))

    void store.restoreInFlightRound(runningSnapshot('9007199254740995'))
    await Promise.resolve()
    await Promise.resolve()

    expect(api.reattachRun).not.toHaveBeenCalled()
    expect(store.runSeq['run-arc']).toBeUndefined()
    expect(store.recoveryGap?.reason).toBe('snapshot-unavailable')
  })
})
