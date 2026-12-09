import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { useAiStore } from '@/stores/ai'
import { installIdentityFixture } from './ai-identity-fixture'
import { loadFormDraft, saveFormDraft } from '@/utils/form-draft'
import type { AiRunCurrent, AiRunCurrentEntry } from '@/types/ai'

const api = vi.hoisted(() => ({
  history: vi.fn(),
  runsCurrent: vi.fn(),
  reattachRun: vi.fn(),
  chat: vi.fn(),
  cancel: vi.fn(),
  deleteHistory: vi.fn(),
  frontendToolResult: vi.fn(),
  confirm: vi.fn(),
  getContext: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))

const RUN_ID = 'run-c163'

function pendingEntry(): AiRunCurrentEntry {
  return {
    toolCallId: 'nav-c163',
    name: 'navigate_to',
    kind: 'FRONTEND',
    entryStatus: 'PENDING',
    req: true,
    arguments: '{"page":"export"}'
  }
}

function formEntry(toolCallId: string): AiRunCurrentEntry {
  return {
    toolCallId,
    name: 'generative_form',
    kind: 'FRONTEND',
    entryStatus: 'PENDING',
    req: true,
    arguments: JSON.stringify({
      form: {
        purpose: 'SELECT_DEFINITIONS',
        fields: [{
          key: 'defCodes',
          label: '配置项',
          type: 'multi_select',
          required: true,
          options: [{ value: 'A', label: '甲' }]
        }]
      }
    })
  }
}

function snapshot(): AiRunCurrent {
  return {
    found: true,
    runId: RUN_ID,
    snapshotStatus: 'SUSPENDED',
    awaitingExternal: true,
    archiveMaxSeq: '7',
    pendingEntries: [pendingEntry()],
    unresolvedExternal: []
  }
}

beforeEach(() => {
  sessionStorage.clear()
  localStorage.clear()
  setActivePinia(createPinia())
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.history.mockResolvedValue({ sessionId: 'sess-c163', count: 0, messages: [] })
  api.runsCurrent.mockImplementation(() => Promise.resolve(snapshot()))
  api.reattachRun.mockImplementation((_runId: string, handlers: { onClose: (info: { terminal: boolean; suspended: boolean }) => void }) => {
    handlers.onClose({ terminal: false, suspended: true })
    return Promise.resolve()
  })
  installIdentityFixture()
})

describe('C-163 · park 收流后的重复快照恢复', () => {
  it('同 session/run/anchor/pending 签名只恢复一次；anchor 与决策变化仍允许新连接', async () => {
    const store = useAiStore()
    store.sessionId = 'sess-c163'
    const reattachActive = vi.spyOn(store, 'reattachActive').mockResolvedValue(undefined)
    const businessAttempts = vi.spyOn(store, 'canRunFrontendToolAttempt').mockResolvedValue(true)
    const current = snapshot()
    api.runsCurrent.mockImplementation(() => Promise.resolve(current))

    await store.restoreSuspendedSnapshot(() => true)
    await store.restoreSuspendedSnapshot(() => true)

    const evidence = {
      lastSeq: api.reattachRun.mock.calls.map((call) => call[2]?.lastSeq),
      probeCount: api.runsCurrent.mock.calls.length,
      resumeSnapshotStreamCount: api.reattachRun.mock.calls.length,
      reattachActiveCount: reattachActive.mock.calls.length,
      awaitingInput: api.reattachRun.mock.calls.map((call) => call[2]?.awaitingInput),
      businessAttemptCount: businessAttempts.mock.calls.length
    }
    expect(evidence).toEqual({
      lastSeq: ['7'],
      probeCount: 2,
      resumeSnapshotStreamCount: 1,
      reattachActiveCount: 0,
      awaitingInput: [true],
      businessAttemptCount: 1
    })

    current.archiveMaxSeq = '8'
    store.runSeq[RUN_ID] = '8'
    await store.restoreSuspendedSnapshot(() => true)
    expect(api.reattachRun.mock.calls.map((call) => call[2]?.lastSeq)).toEqual(['7', '8'])
    expect(businessAttempts).toHaveBeenCalledTimes(2)

    current.pendingEntries = []
    current.awaitingExternal = false
    await store.restoreSuspendedSnapshot(() => true)
    expect(reattachActive).toHaveBeenCalledTimes(1)
    expect(reattachActive.mock.calls[0]?.[1]).toMatchObject({ lastSeq: '8' })
  })

  it('同快照二次恢复不清第二张等待卡、队列与草稿', async () => {
    const store = useAiStore()
    store.sessionId = 'sess-c163'
    const twoForms: AiRunCurrent = {
      found: true,
      runId: RUN_ID,
      snapshotStatus: 'SUSPENDED',
      awaitingExternal: true,
      archiveMaxSeq: '7',
      pendingEntries: [formEntry('gf-1'), formEntry('gf-2')],
      unresolvedExternal: []
    }
    api.runsCurrent.mockImplementation(() => Promise.resolve(twoForms))
    saveFormDraft('gf-2', { defCodes: ['A'] })

    await store.restoreSuspendedSnapshot(() => true)
    expect(store.restoredPendingQueue.map((entry) => entry.toolCallId)).toEqual(['gf-2'])
    expect(store.queuedForms.map((entry) => entry.toolCallId)).toEqual(['gf-2'])

    await store.restoreSuspendedSnapshot(() => true)
    expect(store.restoredPendingQueue.map((entry) => entry.toolCallId)).toEqual(['gf-2'])
    expect(store.queuedForms.map((entry) => entry.toolCallId)).toEqual(['gf-2'])
    expect(loadFormDraft('gf-2')).toEqual({ defCodes: ['A'] })
  })

  it('变化签名仍清理旧的第二张等待卡与草稿', async () => {
    const store = useAiStore()
    store.sessionId = 'sess-c163'
    const twoForms: AiRunCurrent = {
      found: true,
      runId: RUN_ID,
      snapshotStatus: 'SUSPENDED',
      awaitingExternal: true,
      archiveMaxSeq: '7',
      pendingEntries: [formEntry('gf-1'), formEntry('gf-2')],
      unresolvedExternal: []
    }
    api.runsCurrent.mockImplementation(() => Promise.resolve(twoForms))
    saveFormDraft('gf-2', { defCodes: ['A'] })

    await store.restoreSuspendedSnapshot(() => true)
    expect(store.restoredPendingQueue.map((entry) => entry.toolCallId)).toEqual(['gf-2'])

    twoForms.pendingEntries = [formEntry('gf-1'), formEntry('gf-3')]
    await store.restoreSuspendedSnapshot(() => true)

    expect(store.restoredPendingQueue.map((entry) => entry.toolCallId)).toEqual(['gf-3'])
    expect(store.queuedForms.map((entry) => entry.toolCallId)).toEqual(['gf-3'])
    expect(loadFormDraft('gf-2')).toBeNull()
  })

  it('第二张等待卡只在决策推进时补一次', async () => {
    const store = useAiStore()
    store.sessionId = 'sess-c163'
    const twoForms: AiRunCurrent = {
      found: true,
      runId: RUN_ID,
      snapshotStatus: 'SUSPENDED',
      awaitingExternal: true,
      archiveMaxSeq: '7',
      pendingEntries: [formEntry('gf-1'), formEntry('gf-2')],
      unresolvedExternal: []
    }
    api.runsCurrent.mockImplementation(() => Promise.resolve(twoForms))

    await store.restoreSuspendedSnapshot(() => true)
    store.advanceRestoredDecision(RUN_ID, 'gf-1')
    store.advanceRestoredDecision(RUN_ID, 'gf-1')

    const cards = store.messages
      .flatMap((message) => message.parts)
      .filter((part) => part.kind === 'tool' && part.toolCallId === 'gf-2')
    expect(cards).toHaveLength(1)
    expect(store.restoredPendingQueue).toEqual([])
  })

  it('显式用户动作清空同快照去重，允许重新接管', async () => {
    const store = useAiStore()
    store.sessionId = 'sess-c163'
    const businessAttempts = vi.spyOn(store, 'canRunFrontendToolAttempt').mockResolvedValue(true)

    await store.restoreSuspendedSnapshot(() => true)
    store.restartRunStreamDrive(RUN_ID)
    await store.restoreSuspendedSnapshot(() => true)

    expect(api.reattachRun).toHaveBeenCalledTimes(2)
    expect(businessAttempts).toHaveBeenCalledTimes(1)
  })
})
