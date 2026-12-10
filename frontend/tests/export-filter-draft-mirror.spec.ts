/**
 * #6：未提交的筛选草稿写在 `part.exportFilterDraft`，历史/镜像对账必须保留它；
 * 服务端 pending args 不被未提交编辑改写。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import type { ChatMessage, ToolPart } from '@/types/ai'
import { resetSessionMirrorForTests, useAiStore } from '@/stores/ai'
import { installIdentityFixture } from './ai-identity-fixture'
import { mirrorStorageKey } from '@/utils/ai-identity'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  uiSnapshot: vi.fn(),
  getContext: vi.fn(),
  reattachRun: vi.fn(),
  frontendToolResult: vi.fn(),
  chat: vi.fn(),
  feedbackSubmit: vi.fn(),
  confirm: vi.fn(),
  cancel: vi.fn(),
  deleteHistory: vi.fn()
}))
vi.mock('@/api/ai', () => ({aiApi: api}))

const SESSION = 'sess-export-filter-draft'

/** 服务端 pending args：任务 7、初始条件为空。 */
const PENDING_ARGS = JSON.stringify({
  taskId: '7',
  items: [{defCode: 'CURRENCY', conditions: {}}],
  currentValues: [{defCode: 'CURRENCY', conditions: {}}],
  revision: '0',
  fingerprint: 'fp-0',
  schema: [{defCode: 'CURRENCY', defName: '币种', level: 'GLOBAL', fields: []}]
})

/** 用户未提交的本地编辑。 */
const DRAFT = [{defCode: 'CURRENCY', conditions: {code: 'USD'}}]

function draftPart(): ToolPart {
  return {
    kind: 'tool',
    seg: 1,
    seq: '2',
    toolCallId: 'filter-1',
    name: 'start_export',
    kind2: 'CONFIRM',
    status: 'pending',
    args: PENDING_ARGS,
    result: '',
    requiresAction: true,
    exportFilterDraft: DRAFT
  }
}

function mirrorMessages(): ChatMessage[] {
  return [
    {
      id: 'u-1',
      role: 'user',
      content: '导出币种',
      parts: [{kind: 'text', seg: 0, text: '导出币种', streaming: false}],
      reasoning: '',
      toolRuns: [],
      pendingCall: null,
      streaming: false,
      done: true
    },
    {
      id: 'a-1',
      role: 'assistant',
      runId: 'run-1',
      content: '请确认筛选条件（本地未提交编辑）',
      parts: [{kind: 'text', seg: 0, text: '请确认筛选条件（本地未提交编辑）', streaming: false}, draftPart()],
      reasoning: '',
      toolRuns: [],
      pendingCall: null,
      streaming: false,
      done: true
    }
  ]
}

function writeMirror(): void {
  sessionStorage.setItem(mirrorStorageKey(SESSION), JSON.stringify({
    v: 2,
    savedAt: 1,
    lastRunId: 'run-1',
    inFlight: true,
    messages: mirrorMessages()
  }))
}

beforeEach(() => {
  // 模块级镜像订阅随首个 store 独占；每个用例先复位，确保自己的 store 能 startMirror。
  resetSessionMirrorForTests()
  sessionStorage.clear()
  setActivePinia(createPinia())
  installIdentityFixture()
  api.uiSnapshot.mockRejectedValue(new Error('snapshot unavailable'))
  api.health.mockResolvedValue({
    available: true,
    code: 'AI_AVAILABLE',
    model: 'm',
    baseUrl: 'b',
    memoryBackend: 'redis',
    sessionTtl: '1h',
    frontendToolTimeoutSeconds: 120,
    suspendPoolSize: 4,
    activeSuspendGates: 0,
    heldSessions: 0,
    sessionLockRenewals: 0,
    resumeOnStartup: false,
    instanceId: 'i',
    checkedAt: '2026-01-01T00:00:00Z'
  })
  api.history.mockResolvedValue({
    sessionId: SESSION,
    count: 2,
    total: 2,
    messages: [
      {type: 'USER', text: '导出币种'},
      {
        type: 'ASSISTANT',
        text: '请确认筛选条件',
        runId: 'run-1',
        entryId: 'entry-filter-draft',
        segments: [
          {kind: 'text', text: '请确认筛选条件', seq: '1'},
          {kind: 'tool', toolCallId: 'filter-1', seq: '2'}
        ],
        toolCalls: [{id: 'filter-1', type: 'function', name: 'start_export', arguments: PENDING_ARGS}],
        toolCallStates: {['filter-1']: {status: 'PENDING', kind: 'CONFIRM'}}
      }
    ]
  })
  api.runsCurrent.mockResolvedValue({
    found: true,
    runId: 'run-1',
    snapshotStatus: 'SUSPENDED',
    pendingEntries: [{
      toolCallId: 'filter-1',
      entryStatus: 'PENDING',
      kind: 'CONFIRM',
      name: 'start_export',
      arguments: PENDING_ARGS,
      req: true
    }],
    unresolvedExternal: [],
    awaitingExternal: true,
    coveredSeq: '2'
  })
  api.getContext.mockResolvedValue({
    sessionId: SESSION,
    model: 'm',
    turnNo: 0,
    measuredAtMs: null,
    limitTokens: 128000,
    usedTokens: 0,
    percent: null,
    source: 'none',
    estimated: false,
    breakdown: [],
    compaction: {level: 'none', compactedTurns: 0, lostTokens: 0, lastAtMs: null, reason: null, circuit: 'closed', fuseFails: 0}
  })
})

afterEach(() => {
  sessionStorage.clear()
})

describe('未提交筛选草稿的镜像恢复', () => {
  it('历史对账保留镜像里的 exportFilterDraft，且不改写 pending args', async () => {
    writeMirror()
    const store = useAiStore()
    store.sessionId = SESSION

    await store.loadHistory()

    const part = store.messages
        .flatMap((message) => message.parts)
        .find((candidate): candidate is ToolPart => candidate.kind === 'tool' && candidate.toolCallId === 'filter-1')
    expect(part).toBeDefined()
    expect(part?.exportFilterDraft).toEqual(DRAFT)
    expect(part?.args).toBe(PENDING_ARGS)
  })

  it('生产形状镜像（正文与段序都带身份）：已决/提交值与草稿仍随镜像保留', async () => {
    // 本用例只验证镜像覆盖判据：快照明确无在途轮，本地事实不存在"权威仍 PENDING"的收敛前提。
    api.runsCurrent.mockResolvedValue({
      found: false,
      runId: null,
      snapshotStatus: null,
      pendingEntries: [],
      unresolvedExternal: [],
      awaitingExternal: false,
      coveredSeq: null
    })
    const decidedAt = 1_700_000_000_123
    const submitted = {taskId: '7', items: DRAFT, revision: '1', fingerprint: 'fp-1'}
    const mirrorPart = {
      kind: 'tool',
      seg: 1,
      seq: '2',
      toolCallId: 'filter-1',
      name: 'start_export',
      kind2: 'CONFIRM',
      status: 'running',
      args: PENDING_ARGS,
      result: '',
      decision: 'approved',
      decidedAt,
      submittedValues: submitted,
      requiresAction: false,
      exportFilterDraft: DRAFT
    }
    sessionStorage.setItem(mirrorStorageKey(SESSION), JSON.stringify({
      v: 2,
      savedAt: 1,
      lastRunId: 'run-1',
      inFlight: true,
      messages: [
        {
          id: 'u-1',
          role: 'user',
          content: '导出币种',
          parts: [{kind: 'text', seg: 0, text: '导出币种', streaming: false}],
          reasoning: '',
          toolRuns: [],
          pendingCall: null,
          streaming: false,
          done: true
        },
        {
          id: 'a-1',
          role: 'assistant',
          runId: 'run-1',
          content: '请确认筛选条件',
          parts: [
            {kind: 'text', seg: 0, seq: '1', text: '请确认筛选条件', streaming: false},
            mirrorPart
          ],
          reasoning: '',
          toolRuns: [],
          pendingCall: null,
          streaming: false,
          done: true
        }
      ]
    }))
    const store = useAiStore()
    store.sessionId = SESSION

    await store.loadHistory()

    const part = store.messages
        .flatMap((message) => message.parts)
        .find((candidate): candidate is ToolPart => candidate.kind === 'tool' && candidate.toolCallId === 'filter-1')
    expect(part?.exportFilterDraft).toEqual(DRAFT)
    expect(part?.submittedValues).toEqual(submitted)
    expect(part?.decision).toBe('approved')
    expect(part?.decidedAt).toBe(decidedAt)
    expect(part?.requiresAction).toBe(false)
    expect(part?.args).toBe(PENDING_ARGS)
  })

  it('镜像里的 B 草稿不覆盖权威已决 A：刷新与再次刷新都回落到 A', async () => {
    const AUTHORITY_ARGS = JSON.stringify({
      taskId: '7',
      items: [{defCode: 'CURRENCY', conditions: {}}],
      currentValues: [{defCode: 'CURRENCY', conditions: {}}],
      revision: '1',
      fingerprint: 'fp-1',
      schema: [{defCode: 'CURRENCY', defName: '币种', level: 'GLOBAL', fields: []}]
    })
    writeMirror()
    api.runsCurrent.mockResolvedValue({
      found: true,
      runId: 'run-1',
      snapshotStatus: 'SUSPENDED',
      pendingEntries: [{
        toolCallId: 'filter-1',
        entryStatus: 'EXECUTED',
        kind: 'CONFIRM',
        name: 'start_export',
        arguments: AUTHORITY_ARGS,
        req: true
      }],
      unresolvedExternal: [],
      awaitingExternal: true,
      coveredSeq: '2'
    })
    api.uiSnapshot.mockResolvedValue({
      runId: 'run-1',
      sessionId: SESSION,
      runEpoch: '1',
      snapshotVersion: '1',
      coveredSeq: '2',
      status: 'SUSPENDED',
      parts: [{
        kind: 'tool',
        toolCallId: 'filter-1',
        seq: '2',
        tool: {
          name: 'start_export',
          kind: 'CONFIRM',
          args: AUTHORITY_ARGS,
          status: 'EXECUTED',
          executed: true,
          result: ''
        }
      }],
      pending: [{
        batchIndex: 0,
        toolCallId: 'filter-1',
        name: 'start_export',
        kind: 'CONFIRM',
        args: AUTHORITY_ARGS,
        status: 'EXECUTED',
        decision: 'approved',
        decidedAt: '1796890000000',
        req: true,
        executed: true,
        claimedAtMs: '0',
        claimedEpoch: '0'
      }],
      terminal: null
    })
    const store = useAiStore()
    store.sessionId = SESSION

    await store.loadHistory()
    const first = store.messages
        .flatMap((message) => message.parts)
        .find((candidate): candidate is ToolPart => candidate.kind === 'tool' && candidate.toolCallId === 'filter-1')
    expect(first?.args).toBe(AUTHORITY_ARGS)
    expect(first?.exportFilterDraft).toBeUndefined()
    expect(first?.submittedValues).toBeUndefined()
    expect(first?.decision).toBe('approved')

    // 镜像仍在：再次刷新不得把 B 草稿复活成显示值。
    await store.loadHistory()
    const second = store.messages
        .flatMap((message) => message.parts)
        .find((candidate): candidate is ToolPart => candidate.kind === 'tool' && candidate.toolCallId === 'filter-1')
    expect(second?.args).toBe(AUTHORITY_ARGS)
    expect(second?.exportFilterDraft).toBeUndefined()
    expect(second?.submittedValues).toBeUndefined()
  })

  it('清镜像后回退初始值，不伪造草稿', async () => {
    const store = useAiStore()
    store.sessionId = SESSION

    await store.loadHistory()

    const part = store.messages
        .flatMap((message) => message.parts)
        .find((candidate): candidate is ToolPart => candidate.kind === 'tool' && candidate.toolCallId === 'filter-1')
    expect(part?.exportFilterDraft).toBeUndefined()
    expect(part?.args).toBe(PENDING_ARGS)
  })

  it('编辑写进 part.exportFilterDraft 后，镜像落盘包含该字段（刷新可恢复）', async () => {
    writeMirror()
    const store = useAiStore()
    store.sessionId = SESSION
    await store.loadHistory()
    const part = store.messages
        .flatMap((message) => message.parts)
        .find((candidate): candidate is ToolPart => candidate.kind === 'tool' && candidate.toolCallId === 'filter-1')
    expect(part).toBeDefined()

    // 与 AiPanel 的编辑入口同一条链：`@update:model-value="part.exportFilterDraft = $event"`。
    const edited = [{defCode: 'CURRENCY', conditions: {code: 'EUR'}}]
    part!.exportFilterDraft = edited
    await new Promise((resolve) => setTimeout(resolve, 400))

    const raw = sessionStorage.getItem(mirrorStorageKey(SESSION))
    expect(raw).not.toBeNull()
    const mirror = JSON.parse(raw as string) as {messages: ChatMessage[]}
    const mirrored = mirror.messages
        .flatMap((message) => message.parts)
        .find((candidate): candidate is ToolPart => candidate.kind === 'tool' && candidate.toolCallId === 'filter-1')
    expect(mirrored?.exportFilterDraft).toEqual(edited)
    expect(mirrored?.args).toBe(PENDING_ARGS)
  })

  it('镜像段带生产 seq、历史结构已覆盖同一轮时，未提交草稿仍要合并', async () => {
    api.history.mockResolvedValue({
      sessionId: SESSION,
      count: 2,
      total: 2,
      messages: [
        {type: 'USER', text: '导出币种'},
        {
          type: 'ASSISTANT',
          text: '请确认筛选条件',
          runId: 'run-1',
          entryId: 'run-1:assistant:filter-1',
          segments: [
            {kind: 'text', text: '请确认筛选条件', seq: '1'},
            {kind: 'tool', toolCallId: 'filter-1', seq: '2'}
          ],
          toolCalls: [{id: 'filter-1', type: 'function', name: 'start_export', arguments: PENDING_ARGS}],
          toolCallStates: {['filter-1']: {status: 'PENDING', kind: 'CONFIRM'}}
        }
      ]
    })
    sessionStorage.setItem(mirrorStorageKey(SESSION), JSON.stringify({
      v: 2,
      savedAt: 1,
      lastRunId: 'run-1',
      inFlight: true,
      messages: [
        {
          id: 'u-1',
          role: 'user',
          content: '导出币种',
          parts: [{kind: 'text', seg: 0, text: '导出币种', streaming: false}],
          reasoning: '',
          toolRuns: [],
          pendingCall: null,
          streaming: false,
          done: true
        },
        {
          id: 'a-1',
          role: 'assistant',
          runId: 'run-1',
          content: '请确认筛选条件',
          parts: [
            {kind: 'text', seg: 0, text: '请确认筛选条件', streaming: false, seq: '1'},
            draftPart()
          ],
          reasoning: '',
          toolRuns: [],
          pendingCall: null,
          streaming: false,
          done: true
        }
      ]
    }))
    const store = useAiStore()
    store.sessionId = SESSION
    await store.loadHistory()

    const part = store.messages
        .flatMap((message) => message.parts)
        .find((candidate): candidate is ToolPart => candidate.kind === 'tool' && candidate.toolCallId === 'filter-1')
    expect(part?.exportFilterDraft).toEqual(DRAFT)
    expect(part?.args).toBe(PENDING_ARGS)
  })
})
