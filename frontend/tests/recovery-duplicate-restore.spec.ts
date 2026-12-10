import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { useAiStore } from '@/stores/ai'
import { installIdentityFixture } from './ai-identity-fixture'
import { loadFormDraft, saveFormDraft } from '@/utils/form-draft'
import type { AiRunCurrent, AiRunCurrentEntry, UiSnapshotView } from '@/types/ai'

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
    pendingEntries: [pendingEntry()],
    unresolvedExternal: [],
    runEpoch: '1',
    snapshotVersion: '1',
    coveredSeq: '7'
  }
}

function view(entries: AiRunCurrentEntry[] = [pendingEntry()],
              over: Record<string, unknown> = {}): UiSnapshotView {
  return {
    runId: RUN_ID,
    sessionId: 'sess-c163',
    runEpoch: '1',
    snapshotVersion: '1',
    coveredSeq: '7',
    status: 'SUSPENDED',
    parts: [
      {kind: 'text', text: '现场正文', seq: '1'},
      ...entries.map((entry, index) => ({
        kind: 'tool',
        toolCallId: entry.toolCallId,
        seq: String(2 + index),
        tool: {
          name: entry.name,
          kind: entry.kind,
          args: entry.arguments ?? '{}',
          status: 'PENDING',
          executed: false,
          result: null
        }
      }))
    ],
    pending: entries.map((entry, index) => ({
      batchIndex: index,
      toolCallId: entry.toolCallId,
      name: entry.name,
      kind: entry.kind,
      args: entry.arguments ?? '{}',
      status: 'PENDING',
      req: entry.req,
      executed: false,
      claimedAtMs: '0',
      claimedEpoch: '0'
    })),
    terminal: null,
    ...over
  } as UiSnapshotView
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
  api.uiSnapshot.mockImplementation(() => Promise.resolve(view()))
  api.reissueFrontendToolRequests.mockResolvedValue({reissued: []})
  api.reattachRun.mockImplementation((_runId: string, handlers: { onClose: (info: { terminal: boolean; suspended: boolean }) => void }) => {
    handlers.onClose({ terminal: false, suspended: true })
    return Promise.resolve()
  })
  installIdentityFixture()
})

describe('C-163 · park 收流后的重复快照恢复', () => {
  it('同一快照版本只恢复一次；快照版本/coveredSeq 变化仍允许新连接', async () => {
    const store = useAiStore()
    store.sessionId = 'sess-c163'
    const businessAttempts = vi.spyOn(store, 'canRunFrontendToolAttempt').mockResolvedValue(true)

    await store.restoreSuspendedSnapshot(() => true)
    await store.restoreSuspendedSnapshot(() => true)

    const evidence = {
      lastSeq: api.reattachRun.mock.calls.map((call) => call[2]?.lastSeq),
      resumeSnapshotStreamCount: api.reattachRun.mock.calls.length,
      businessAttemptCount: businessAttempts.mock.calls.length
    }
    expect(evidence).toEqual({
      lastSeq: ['7'],
      resumeSnapshotStreamCount: 1,
      businessAttemptCount: 0
    })

    api.uiSnapshot.mockImplementation(() => Promise.resolve(view([], {
      snapshotVersion: '2',
      coveredSeq: '30',
      status: 'RUNNING'
    })))
    await store.restoreSuspendedSnapshot(() => true)
    expect(api.reattachRun.mock.calls.map((call) => call[2]?.lastSeq)).toEqual(['7', '30'])
  })

  it('同快照二次恢复不清第二张等待卡、队列与草稿', async () => {
    const store = useAiStore()
    store.sessionId = 'sess-c163'
    const twoForms = [formEntry('gf-1'), formEntry('gf-2')]
    api.uiSnapshot.mockImplementation(() => Promise.resolve(view(twoForms)))
    saveFormDraft('gf-2', { defCodes: ['A'] })

    await store.restoreSuspendedSnapshot(() => true)
    expect(store.restoredPendingQueue.map((entry) => entry.toolCallId)).toEqual(['gf-2'])

    await store.restoreSuspendedSnapshot(() => true)
    expect(store.restoredPendingQueue.map((entry) => entry.toolCallId)).toEqual(['gf-2'])
    expect(store.queuedForms.map((entry) => entry.toolCallId)).toEqual(['gf-2'])
    expect(loadFormDraft('gf-2')).toEqual({ defCodes: ['A'] })
  })

  it('快照变化时整体替换段与队列，但不清既有草稿', async () => {
    const store = useAiStore()
    store.sessionId = 'sess-c163'
    api.uiSnapshot.mockImplementation(() => Promise.resolve(view([formEntry('gf-1'), formEntry('gf-2')])))
    saveFormDraft('gf-2', { defCodes: ['A'] })

    await store.restoreSuspendedSnapshot(() => true)
    expect(store.restoredPendingQueue.map((entry) => entry.toolCallId)).toEqual(['gf-2'])

    api.uiSnapshot.mockImplementation(() => Promise.resolve(view([formEntry('gf-1'), formEntry('gf-3')], {
      snapshotVersion: '2',
      coveredSeq: '9'
    })))
    await store.restoreSuspendedSnapshot(() => true)

    expect(store.restoredPendingQueue.map((entry) => entry.toolCallId)).toEqual(['gf-3'])
    expect(store.messages.flatMap((message) => message.parts)
      .filter((part) => part.kind === 'tool')
      .map((part) => part.kind === 'tool' ? part.toolCallId : ''))
      .toEqual(['gf-1', 'gf-3'])
    // 整体替换不清 sessionStorage 草稿（取消/过期仍可回退）
    expect(loadFormDraft('gf-2')).toEqual({ defCodes: ['A'] })
  })

  it('第二张等待卡只在决策推进时补一次', async () => {
    const store = useAiStore()
    store.sessionId = 'sess-c163'
    api.uiSnapshot.mockImplementation(() => Promise.resolve(view([formEntry('gf-1'), formEntry('gf-2')])))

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
    expect(businessAttempts).toHaveBeenCalledTimes(0)
  })
})
