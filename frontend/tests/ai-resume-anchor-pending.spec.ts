/**
 * 恢复锚点与交互待决卡（权威快照口径）：
 * 1) 恢复锚点恒为快照 coveredSeq（含显式 0），本地已应用序号不抬高；
 * 2) 快照 parts 是唯一现场：正文/工具/待决卡整体替换，不回退 history、不拼接镜像；
 * 3) 快照待决条目按权威 kind+args 恢复：CONFIRM/表单建卡，自动前端工具不弹卡、不执行；
 * 4) 快照失败保留现场并明确缺口，不建连、不用 0 冒充锚点。
 */
import { describe, expect, it, vi, beforeEach, afterEach } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { findLast } from 'lodash'
import type { ChatMessage, MessagePart, UiSnapshotView } from '@/types/ai'
import { installIdentityFixture } from './ai-identity-fixture'
import { loadFormDraft, saveFormDraft } from '@/utils/form-draft'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  uiSnapshot: vi.fn(),
  reissueFrontendToolRequests: vi.fn(),
  frontendToolClaim: vi.fn(),
  frontendToolResult: vi.fn(),
  reattachRun: vi.fn(),
  chat: vi.fn(),
  feedbackSubmit: vi.fn(),
  confirm: vi.fn(),
  cancel: vi.fn(),
  deleteHistory: vi.fn(),
  getContext: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))

async function freshStore() {
  vi.resetModules()
  const pinia = await import('pinia')
  pinia.setActivePinia(pinia.createPinia())
  const mod = await import('@/stores/ai')
  const store = mod.useAiStore()
  store.sessionId = ''
  store.messages = []
  store.loading = false
  store.suspended = false
  store.activeRunId = null
  store.runSeq = {}
  store.historyLoaded = false
  return store
}

function runCurrent(over: Record<string, unknown> = {}) {
  return {
    found: true,
    runId: 'run-r',
    snapshotStatus: 'RUNNING',
    pendingEntries: [],
    unresolvedExternal: [],
    awaitingExternal: false,
    runEpoch: '1',
    snapshotVersion: '1',
    coveredSeq: '150',
    ...over
  }
}

function snapshot(over: Record<string, unknown> = {}): UiSnapshotView {
  return {
    runId: 'run-r',
    sessionId: 's-anchor',
    runEpoch: '1',
    snapshotVersion: '1',
    coveredSeq: '150',
    status: 'RUNNING',
    parts: [{kind: 'text', text: '权威正文', seq: '1'}],
    pending: [],
    terminal: null,
    ...over
  } as UiSnapshotView
}

function pendingOf(over: Record<string, unknown>) {
  return {
    batchIndex: 0,
    toolCallId: 'tc-c',
    name: 'start_export',
    kind: 'CONFIRM',
    args: '{}',
    status: 'PENDING',
    req: true,
    executed: false,
    claimedAtMs: '0',
    claimedEpoch: '0',
    ...over
  }
}

function toolSnapshotPart(toolCallId: string, name: string, kind: string, args: string, seq: string) {
  return {
    kind: 'tool',
    toolCallId,
    seq,
    tool: {name, kind, args, status: 'PENDING', executed: false, result: null}
  }
}

function textPart(text: string, seg = 0): MessagePart {
  return { kind: 'text', seg, text, seq: '1', streaming: false }
}

function userMessage(id: string, text: string, runId = 'run-r'): ChatMessage {
  return {
    id, role: 'user', content: text, parts: [textPart(text)], reasoning: '',
    toolRuns: [], pendingCall: null, streaming: false, done: true, runId
  }
}

function assistantMessage(id: string, parts: MessagePart[], runId = 'run-r', streaming = false): ChatMessage {
  return {
    id, role: 'assistant', content: parts.filter((part) => part.kind === 'text').map((part) => part.text).join(''),
    parts, reasoning: '', toolRuns: [], pendingCall: null, streaming, done: !streaming,
    runId, messageId: `assistant-${runId}`
  }
}

function parkHistory(includeTool = true) {
  const messages: Array<Record<string, unknown>> = [
    { type: 'USER', text: 'park 提问', runId: 'run-r', entryId: 'run-r' }
  ]
  messages.push({
    type: 'ASSISTANT', text: 'park 回答', runId: 'run-r', entryId: 'run-r',
    segments: includeTool
      ? [{ kind: 'text', text: 'park 回答', seq: '90' }, { kind: 'tool', toolCallId: 'tc-park', seq: '100' }]
      : [{ kind: 'text', text: 'park 回答', seq: '90' }],
    ...(includeTool ? {
      toolCalls: [{ id: 'tc-park', name: 'start_export', arguments: '{}' }],
      toolCallStates: { 'tc-park': { status: 'APPROVED' } }
    } : {})
  })
  return { sessionId: 's', count: messages.length, messages }
}

function lastReattach() {
  const calls = api.reattachRun.mock.calls
  return calls.length === 0 ? null : calls[calls.length - 1]
}

async function load(store: Awaited<ReturnType<typeof freshStore>>, history: unknown, current: unknown) {
  store.sessionId = 's-anchor'
  api.history.mockResolvedValue(history)
  api.runsCurrent.mockResolvedValue(current)
  await store.loadHistory()
}

beforeEach(() => {
  sessionStorage.clear()
  setActivePinia(createPinia())
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.health.mockResolvedValue({ available: true, code: 'OK', model: 'm', baseUrl: 'b' })
  api.feedbackSubmit.mockResolvedValue({ saved: true })
  api.cancel.mockResolvedValue({ cancelled: true, alreadyCancelled: false })
  api.deleteHistory.mockResolvedValue({})
  api.getContext.mockResolvedValue({
    sessionId: 'x', model: null, turnNo: 0, measuredAtMs: null, limitTokens: null,
    usedTokens: 0, percent: null, source: 'none', estimated: false, compaction: { active: false }
  } as never)
  api.reattachRun.mockResolvedValue({})
  api.frontendToolResult.mockResolvedValue({})
  api.confirm.mockResolvedValue(undefined)
  api.uiSnapshot.mockResolvedValue(snapshot())
  api.reissueFrontendToolRequests.mockResolvedValue({reissued: []})
  vi.stubGlobal('fetch', vi.fn(() => Promise.resolve({
    status: 404, headers: { get: () => 'application/json' }, json: async () => ({}),
    body: { cancel: async () => undefined }
  } as never)))
  installIdentityFixture()
})

afterEach(() => {
  vi.useRealTimers()
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
})

describe('恢复锚点与交互待决卡', () => {
  it('post-park 历史宿主：重放锚点用快照 coveredSeq，不用本地已应用序号', async () => {
    const store = await freshStore()
    store.runSeq = {'run-r': '999'}
    await load(store, parkHistory(true), runCurrent())
    const call = lastReattach()
    expect(call).not.toBeNull()
    expect(call?.[2]?.lastSeq).toBe('150')
    expect(store.runSeq['run-r']).toBe('150')
  })

  it('快照显式 coveredSeq=0（尚无业务帧）也是合法锚点，不当作未知', async () => {
    const store = await freshStore()
    api.uiSnapshot.mockResolvedValue(snapshot({coveredSeq: '0', parts: []}))
    await load(store, parkHistory(false), runCurrent({coveredSeq: '0'}))
    expect(lastReattach()?.[2]?.lastSeq).toBe('0')
  })

  it('req=false 的 CONFIRM 交互卡仍按快照 kind+args 重建', async () => {
    const store = await freshStore()
    api.uiSnapshot.mockResolvedValue(snapshot({
      status: 'SUSPENDED',
      parts: [
        {kind: 'text', text: '权威正文', seq: '1'},
        toolSnapshotPart('tc-c', 'start_export', 'CONFIRM', '{"taskId":"1"}', '2')
      ],
      pending: [pendingOf({req: false, args: '{"taskId":"1"}'})]
    }))
    await load(store, {
      sessionId: 's', count: 1,
      messages: [{ type: 'USER', text: '待确认提问', runId: 'run-r' }]
    }, runCurrent({
      snapshotStatus: 'SUSPENDED', awaitingExternal: true, unresolvedExternal: ['tc-c'],
      pendingEntries: [{toolCallId: 'tc-c', name: 'start_export', kind: 'CONFIRM', entryStatus: 'PENDING', req: false, arguments: '{"taskId":"1"}'}]
    }))

    const part = store.messages
      .flatMap((message) => message.parts)
      .find((value) => value.kind === 'tool' && value.toolCallId === 'tc-c')
    expect(part?.kind === 'tool' ? part.requiresAction : null).toBe(true)
    expect(part?.kind === 'tool' ? part.name : null).toBe('start_export')
  })

  it('req=false 的自动 FRONTEND 工具不弹卡、不执行', async () => {
    const store = await freshStore()
    api.uiSnapshot.mockResolvedValue(snapshot({
      status: 'SUSPENDED',
      parts: [
        {kind: 'text', text: '权威正文', seq: '1'},
        toolSnapshotPart('tc-auto', 'navigate_to', 'FRONTEND', '{"page":"tasks"}', '2')
      ],
      pending: [pendingOf({
        toolCallId: 'tc-auto', name: 'navigate_to', kind: 'FRONTEND',
        args: '{"page":"tasks"}', req: false
      })]
    }))
    await load(store, {
      sessionId: 's', count: 1,
      messages: [{ type: 'USER', text: '自动工具提问', runId: 'run-r' }]
    }, runCurrent({
      snapshotStatus: 'SUSPENDED', awaitingExternal: true, unresolvedExternal: ['tc-auto'],
      pendingEntries: [{toolCallId: 'tc-auto', name: 'navigate_to', kind: 'FRONTEND', entryStatus: 'PENDING', req: false, arguments: '{"page":"tasks"}'}]
    }))

    expect(api.frontendToolResult).not.toHaveBeenCalled()
    expect(api.frontendToolClaim).not.toHaveBeenCalled()
    const part = store.messages
      .flatMap((message) => message.parts)
      .find((value) => value.kind === 'tool' && value.toolCallId === 'tc-auto')
    expect(part?.kind === 'tool' ? part.requiresAction : null).toBe(false)
  })

  it('迟到请求帧：快照恢复后的同一 toolCallId 合并，不重复建卡', async () => {
    const store = await freshStore()
    api.uiSnapshot.mockResolvedValue(snapshot({
      status: 'SUSPENDED',
      parts: [
        {kind: 'text', text: '权威正文', seq: '1'},
        toolSnapshotPart('tc-c', 'start_export', 'CONFIRM', '{"taskId":"1"}', '2')
      ],
      pending: [pendingOf({req: false, args: '{"taskId":"1"}'})]
    }))
    await load(store, {
      sessionId: 's', count: 1,
      messages: [{ type: 'USER', text: '迟到请求提问', runId: 'run-r' }]
    }, runCurrent({
      snapshotStatus: 'SUSPENDED', awaitingExternal: true, unresolvedExternal: ['tc-c'],
      pendingEntries: [{toolCallId: 'tc-c', name: 'start_export', kind: 'CONFIRM', entryStatus: 'PENDING', req: false, arguments: '{"taskId":"1"}'}]
    }))
    store.activeRunId = 'run-r'
    store.handleFrame({
      type: 'confirm_request', runId: 'run-r', toolCallId: 'tc-c', name: 'start_export',
      args: '{"taskId":"2"}', seq: '160'
    } as never)

    const parts = store.messages
      .flatMap((message) => message.parts)
      .filter((value) => value.kind === 'tool' && value.toolCallId === 'tc-c')
    expect(parts).toHaveLength(1)
    expect(parts[0]?.kind === 'tool' ? parts[0].requiresAction : null).toBe(true)
    expect(parts[0]?.kind === 'tool' ? parts[0].args : null).toBe('{"taskId":"2"}')
  })

  it('快照失败：保留本文与游标，不重连、不写 0，明确缺口', async () => {
    const store = await freshStore()
    const schedule = vi.spyOn(store, 'scheduleHistoryRecovery').mockReturnValue(false)
    api.uiSnapshot.mockRejectedValue(new Error('snapshot down'))
    await load(store, parkHistory(false), runCurrent())

    expect(lastReattach()).toBeNull()
    const host = store.messages.find((message) => message.role === 'assistant')
    expect(host?.content).toContain('park 回答')
    expect(host?.recoveryGap).toBe(true)
    expect(store.recoveryGap?.reason).toBe('snapshot-unavailable')
    expect(store.runSeq['run-r']).toBeUndefined()
    expect(store.loading).toBe(false)
    expect(schedule).not.toHaveBeenCalled()
  })

  it('空宿主也从快照 coveredSeq 增量，不写 0', async () => {
    const store = await freshStore()
    let handlers: Record<string, (...args: never[]) => void> = {}
    api.reattachRun.mockImplementation((_runId: string, hs: Record<string, (...args: never[]) => void>) => {
      handlers = hs
      return new Promise(() => {})
    })
    api.uiSnapshot.mockResolvedValue(snapshot({coveredSeq: '5', parts: [{kind: 'text', text: '首段正文', seq: '5'}]}))
    api.history.mockResolvedValue({ sessionId: 's', count: 1, messages: [{ type: 'USER', text: '空宿主提问', runId: 'run-r' }] })
    api.runsCurrent.mockResolvedValue(runCurrent({coveredSeq: '5', snapshotVersion: '1'}))
    store.sessionId = 's-anchor'
    await store.loadHistory()

    expect(lastReattach()?.[2]).toMatchObject({ lastSeq: '5' })
    expect(store.runSeq['run-r']).toBe('5')

    handlers.onFrame?.({ type: 'delta', runId: 'run-r', seq: '6', text: '首段正文续' } as never)
    expect(store.runSeq['run-r']).toBe('6')
    const host = findLast(store.messages, (message) => message.role === 'assistant')
    expect(host?.content).toContain('首段正文')
  })

  it('快照整体替换保留 decision/表单队列/草稿，两次恢复卡唯一、零导航零 POST', async () => {
    const store = await freshStore()
    const decisionPart = {
      kind: 'tool', seg: 1, toolCallId: 'tc-dec', name: 'start_export', kind2: 'CONFIRM',
      status: 'running', decision: 'approved', decidedAt: 1796888000000,
      args: '{}', result: '已批准', requiresAction: false, seq: '10'
    } as MessagePart
    const gfPart = {
      kind: 'tool', seg: 2, toolCallId: 'tc-gf', name: 'generative_form', kind2: 'FRONTEND',
      status: 'pending', requiresAction: true, args: '{}', result: '', seq: '11'
    } as MessagePart
    store.messages = [
      userMessage('u-h', '暂停提问', 'run-r'),
      assistantMessage('a-h', [textPart('暂停现场正文'), decisionPart, gfPart], 'run-r', true)
    ]
    store.sessionId = 's-anchor'
    store.loading = true
    store.activeRunId = 'run-r'
    store.writeMirrorNow()
    store.loading = false
    store.restoredPendingQueue = [{ toolCallId: 'tc-gf' } as never]
    saveFormDraft('tc-gf', { defCodes: ['A'] })
    const draftBefore = JSON.stringify(loadFormDraft('tc-gf'))

    const current = runCurrent({
      snapshotStatus: 'SUSPENDED', awaitingExternal: true,
      unresolvedExternal: ['tc-gf', 'tc-req', 'tc-auto'],
      runEpoch: '2', snapshotVersion: '3', coveredSeq: '12'
    })
    api.runsCurrent.mockResolvedValue(current)
    api.uiSnapshot.mockResolvedValue(snapshot({
      status: 'SUSPENDED',
      runEpoch: '2', snapshotVersion: '3', coveredSeq: '12',
      parts: [
        {kind: 'text', text: '暂停现场正文', seq: '1'},
        {
          kind: 'tool', toolCallId: 'tc-dec', seq: '10',
          tool: {name: 'start_export', kind: 'CONFIRM', args: '{}', status: 'APPROVED', executed: false}
        },
        toolSnapshotPart('tc-gf', 'generative_form', 'FRONTEND', '{}', '11'),
        toolSnapshotPart('tc-req', 'start_export', 'CONFIRM', '{}', '12'),
        toolSnapshotPart('tc-auto', 'navigate_to', 'FRONTEND', '{"page":"tasks"}', '13')
      ],
      pending: [
        pendingOf({toolCallId: 'tc-dec', name: 'start_export', kind: 'CONFIRM', status: 'APPROVED', decision: 'approved', decidedAt: '1796888000000'}),
        pendingOf({toolCallId: 'tc-gf', name: 'generative_form', kind: 'FRONTEND', args: '{}'}),
        pendingOf({toolCallId: 'tc-req', name: 'start_export', kind: 'CONFIRM', req: false, args: '{}'}),
        pendingOf({toolCallId: 'tc-auto', name: 'navigate_to', kind: 'FRONTEND', args: '{"page":"tasks"}'})
      ]
    }))

    const history = {
      sessionId: 's', count: 2,
      messages: [
        { type: 'USER', text: '暂停提问', runId: 'run-r' },
        { type: 'ASSISTANT', text: '暂停现场正文', runId: 'run-r', segments: [{ kind: 'text', text: '暂停现场正文', seq: '1' }] }
      ]
    }
    await load(store, history, current)
    await load(store, history, current)

    expect(api.frontendToolResult).not.toHaveBeenCalled()
    expect(api.frontendToolClaim).not.toHaveBeenCalled()
    expect(JSON.stringify(loadFormDraft('tc-gf'))).toBe(draftBefore)
    const toolIds = store.messages.flatMap((message) => message.parts)
      .filter((part) => part.kind === 'tool')
      .map((part) => part.kind === 'tool' ? part.toolCallId : '')
    expect(toolIds.filter((id) => id === 'tc-gf')).toHaveLength(1)
    expect(toolIds.filter((id) => id === 'tc-req')).toHaveLength(1)
    expect(toolIds.filter((id) => id === 'tc-dec')).toHaveLength(1)
    const decision = store.messages.flatMap((message) => message.parts)
      .find((part) => part.kind === 'tool' && part.toolCallId === 'tc-dec')
    expect(decision?.kind === 'tool' ? decision.decision : null).toBe('approved')
  })

  it('history-only 无镜像：正文由快照提供，不重复、不重建额外卡', async () => {
    const store = await freshStore()
    store.sessionId = 's-history'
    api.history.mockResolvedValue({
      sessionId: 's-history', count: 2,
      messages: [
        { type: 'USER', text: '无镜像提问', runId: 'run-r' },
        {
          type: 'ASSISTANT', text: '历史正文', runId: 'run-r', entryId: 'run-r',
          segments: [{ kind: 'text', text: '历史正文', seq: '5' }]
        }
      ]
    })
    api.runsCurrent.mockResolvedValue(runCurrent({
      snapshotStatus: 'SUSPENDED', awaitingExternal: true,
      unresolvedExternal: ['c1'], coveredSeq: '5'
    }))
    api.uiSnapshot.mockResolvedValue(snapshot({
      sessionId: 's-history', status: 'SUSPENDED', coveredSeq: '5',
      parts: [
        {kind: 'text', text: '历史正文', seq: '5'},
        toolSnapshotPart('c1', 'start_export', 'CONFIRM', '{}', '6')
      ],
      pending: [pendingOf({toolCallId: 'c1'})]
    }))
    api.reattachRun.mockImplementation(() => new Promise(() => {}))

    await store.loadHistory()

    const assistants = store.messages.filter((message) => message.role === 'assistant')
    expect(assistants).toHaveLength(1)
    expect(assistants[0]?.content.match(/历史正文/g) ?? []).toHaveLength(1)
    const restoredCard = store.messages.flatMap((message) => message.parts)
      .filter((part) => part.kind === 'tool' && part.toolCallId === 'c1')
    expect(restoredCard).toHaveLength(1)
    expect(restoredCard[0]?.kind === 'tool' ? restoredCard[0].requiresAction : null).toBe(true)
    expect(store.suspended).toBe(true)
  })

  it('RUNNING 快照不建待人卡，保留恢复队列与草稿', async () => {
    const store = await freshStore()
    store.sessionId = 's-running'
    store.restoredPendingQueue = [{ toolCallId: 'gf-9' } as never]
    saveFormDraft('gf-9', { defCodes: ['A'] })
    const draftBefore = JSON.stringify(loadFormDraft('gf-9'))
    api.history.mockResolvedValue({
      sessionId: 's-running', count: 2,
      messages: [
        { type: 'USER', text: '运行中提问', runId: 'run-r' },
        {
          type: 'ASSISTANT', text: '运行中正文', runId: 'run-r', entryId: 'run-r',
          segments: [{ kind: 'text', text: '运行中正文', seq: '5' }]
        }
      ]
    })
    api.runsCurrent.mockResolvedValue(runCurrent({
      snapshotStatus: 'RUNNING', awaitingExternal: false, pendingEntries: [], coveredSeq: '5'
    }))
    api.uiSnapshot.mockResolvedValue(snapshot({
      sessionId: 's-running', status: 'RUNNING', coveredSeq: '5',
      parts: [{kind: 'text', text: '运行中正文', seq: '5'}]
    }))

    await store.loadHistory()

    expect(JSON.stringify(loadFormDraft('gf-9'))).toBe(draftBefore)
    // 快照没有待决条目 ⇒ 队列整体替换为空；草稿仍保留（sessionStorage 只存草稿）。
    expect(store.restoredPendingQueue).toEqual([])
    expect(store.suspended).toBe(false)
    expect(lastReattach()?.[2]?.lastSeq).toBe('5')
  })

  it('决策后同连接续跑：用本连接 runSeq 续收，不取快照、不 0、不 max', async () => {
    const store = await freshStore()
    store.sessionId = 's-decision-live'
    store.activeRunId = 'run-r'
    store.suspended = true
    store.runSeq = {'run-r': '21'}
    const host = assistantMessage('a-live', [
      textPart('进行中正文'),
      {
        kind: 'tool', seg: 1, toolCallId: 'c1', name: 'start_export', kind2: 'CONFIRM',
        status: 'pending', requiresAction: true, args: '{}', result: '', seq: '21'
      }
    ], 'run-r', true)
    store.messages = [host]

    await store.confirm(true, undefined, 'c1')
    await vi.waitFor(() => expect(api.reattachRun).toHaveBeenCalled())
    expect(lastReattach()?.[2]?.lastSeq).toBe('21')
    expect(api.uiSnapshot).not.toHaveBeenCalled()
    expect(api.frontendToolResult).not.toHaveBeenCalled()
    expect(store.runSeq['run-r']).toBe('21')
  })

  it('决策后无本连接游标：按快照 coveredSeq 重建，不用 0 重放', async () => {
    const store = await freshStore()
    store.sessionId = 's-decision'
    store.activeRunId = 'run-r'
    store.suspended = true
    const host = assistantMessage('a-d', [
      textPart('暂停正文'),
      {
        kind: 'tool', seg: 1, toolCallId: 'c1', name: 'start_export', kind2: 'CONFIRM',
        status: 'pending', requiresAction: true, args: '{}', result: '', seq: '7'
      }
    ], 'run-r', true)
    store.messages = [host]
    api.uiSnapshot.mockResolvedValue(snapshot({
      sessionId: 's-decision', status: 'SUSPENDED', coveredSeq: '7',
      parts: [
        {kind: 'text', text: '暂停正文', seq: '1'},
        toolSnapshotPart('c1', 'start_export', 'CONFIRM', '{}', '7')
      ],
      pending: [pendingOf({toolCallId: 'c1'})]
    }))

    await store.confirm(true, undefined, 'c1')
    await vi.waitFor(() => expect(api.reattachRun).toHaveBeenCalled())
    expect(lastReattach()?.[2]?.lastSeq).toBe('7')
    expect(api.frontendToolResult).not.toHaveBeenCalled()
  })
})
