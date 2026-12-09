/**
 * S5 · 帧序号身份（archiveMaxSeq / lastSeq / seq）按十进制字符串全链透传。
 *
 * 行为组：
 * - URL：lastSeq 查询参数逐字透传（不 Number/Math.floor/Math.max）；
 * - frameSeq：只认十进制字符串身份，number 不再是帧序号；
 * - store 锚点：超 2^53 的更大序号可推进，较小序号不得推进锚点；
 * - archive：archiveMaxSeq 字符串作为续收锚点，较小归档号不回退已收序号。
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

function runningSnapshot(archiveMaxSeq: string): AiRunCurrent {
  return {
    found: true,
    runId: 'run-arc',
    snapshotStatus: 'RUNNING',
    pendingEntries: [],
    unresolvedExternal: [],
    awaitingExternal: false,
    archiveMaxSeq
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

  it('S5-archive：archiveMaxSeq 字符串作为续收锚点，较小归档号不回退已收序号', async () => {
    const store = useAiStore()
    store.sessionId = 'sess-archive'
    store.runSeq = { 'run-arc': '9007199254740995' }

    void store.restoreInFlightRound(runningSnapshot('9007199254740994'))
    await Promise.resolve()

    expect(api.reattachRun).toHaveBeenCalledWith(
      'run-arc',
      expect.anything(),
      expect.objectContaining({ lastSeq: '9007199254740995' })
    )
    expect(store.runSeq['run-arc']).toBe('9007199254740995')
  })

  it('S5-archive-zero：空宿主从 0 重放，archiveMaxSeq 不冒充本端已收序号', async () => {
    const store = useAiStore()
    store.sessionId = 'sess-archive-zero'

    void store.restoreInFlightRound(runningSnapshot('9007199254740995'))
    await Promise.resolve()

    expect(api.reattachRun).toHaveBeenCalledWith(
      'run-arc',
      expect.anything(),
      expect.objectContaining({ lastSeq: '0' })
    )
    // 连接建立不预写 runSeq；归档序号只是服务端窗口，不是本端已应用事实。
    expect(store.runSeq['run-arc']).toBeUndefined()
  })
})
