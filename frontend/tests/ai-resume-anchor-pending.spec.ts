/**
 * 恢复锚点与交互待决卡回归锁：
 * 1) 正数已应用序号/持久物化边界 ⇒ 增量；真正的空宿主 ⇒ 从 0 重放；有现场无边界 ⇒ await-history；
 * 2) req=false 的 CONFIRM/GF 交互卡仍按权威 kind+args 重建；
 * 3) req=false 的自动 FRONTEND 工具仍不驱动；
 * 4) appliedSeq 优先、物化边界取大、迟到请求帧按 id 合并不重复。
 */
import { describe, expect, it, vi, beforeEach, afterEach } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { findLast } from 'lodash'
import type { ChatMessage, MessagePart } from '@/types/ai'
import { installIdentityFixture } from './ai-identity-fixture'
import { loadFormDraft, saveFormDraft } from '@/utils/form-draft'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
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
    archiveMaxSeq: '150',
    ...over
  }
}

function textPart(text: string, seg = 0): MessagePart {
  return { kind: 'text', seg, text, streaming: false }
}

function toolPart(over: Partial<Extract<MessagePart, { kind: 'tool' }>> & { toolCallId: string }): MessagePart {
  return {
    kind: 'tool',
    seg: 1,
    name: 'start_export',
    kind2: 'CONFIRM',
    status: 'pending',
    args: '{}',
    result: '',
    requiresAction: true,
    ...over
  } as MessagePart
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
  it('post-park 历史宿主：重放锚点用持久物化工具边界，不用 archiveMaxSeq', async () => {
    const store = await freshStore()
    await load(store, parkHistory(true), runCurrent())
    const call = lastReattach()
    expect(call).not.toBeNull()
    expect(call?.[2]?.lastSeq).toBe('100')
  })

  it('req=false 的 CONFIRM 交互卡仍按权威 kind+args 重建', async () => {
    const store = await freshStore()
    await load(store, {
      sessionId: 's', count: 1,
      messages: [{ type: 'USER', text: '待确认提问', runId: 'run-r' }]
    }, runCurrent({
      snapshotStatus: 'SUSPENDED', awaitingExternal: true, unresolvedExternal: ['tc-c'],
      pendingEntries: [{
        toolCallId: 'tc-c', name: 'start_export', kind: 'CONFIRM', entryStatus: 'PENDING',
        req: false, arguments: '{"taskId":"1"}'
      }]
    }))

    const part = store.messages
      .flatMap((message) => message.parts)
      .find((value) => value.kind === 'tool' && value.toolCallId === 'tc-c')
    expect(part?.kind === 'tool' ? part.requiresAction : null).toBe(true)
    expect(part?.kind === 'tool' ? part.name : null).toBe('start_export')
  })

  it('req=false 的自动 FRONTEND 工具仍不驱动、不伪造卡', async () => {
    const store = await freshStore()
    await load(store, {
      sessionId: 's', count: 1,
      messages: [{ type: 'USER', text: '自动工具提问', runId: 'run-r' }]
    }, runCurrent({
      snapshotStatus: 'SUSPENDED', awaitingExternal: true, unresolvedExternal: ['tc-auto'],
      pendingEntries: [{
        toolCallId: 'tc-auto', name: 'navigate_to', kind: 'FRONTEND', entryStatus: 'PENDING',
        req: false, arguments: '{"page":"tasks"}'
      }]
    }))

    expect(api.frontendToolResult).not.toHaveBeenCalled()
    const part = store.messages
      .flatMap((message) => message.parts)
      .find((value) => value.kind === 'tool' && value.toolCallId === 'tc-auto')
    expect(part).toBeUndefined()
  })

  it('appliedSeq 优先：本页已应用序号高于物化边界时以已应用为准', async () => {
    const store = await freshStore()
    store.runSeq = { 'run-r': '120' }
    await load(store, parkHistory(true), runCurrent())
    expect(lastReattach()?.[2]?.lastSeq).toBe('120')
  })

  it('持久物化取大：已应用序号低于物化边界时取物化边界', async () => {
    const store = await freshStore()
    store.runSeq = { 'run-r': '80' }
    await load(store, parkHistory(true), runCurrent())
    expect(lastReattach()?.[2]?.lastSeq).toBe('100')
  })

  it('迟到请求帧：重建后的同一 toolCallId 合并，不重复建卡', async () => {
    const store = await freshStore()
    await load(store, {
      sessionId: 's', count: 1,
      messages: [{ type: 'USER', text: '迟到请求提问', runId: 'run-r' }]
    }, runCurrent({
      snapshotStatus: 'SUSPENDED', awaitingExternal: true, unresolvedExternal: ['tc-c'],
      pendingEntries: [{
        toolCallId: 'tc-c', name: 'start_export', kind: 'CONFIRM', entryStatus: 'PENDING',
        req: false, arguments: '{"taskId":"1"}'
      }]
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

  it('非空文本宿主即使 runSeq=0 也不重连、正文不变、不标终态，重复恢复不重复', async () => {
    const store = await freshStore()
    store.runSeq = { 'run-r': '0' }
    const schedule = vi.spyOn(store, 'scheduleHistoryRecovery').mockReturnValue(false)
    await load(store, parkHistory(false), runCurrent())

    expect(lastReattach()).toBeNull()
    const host = store.messages.find((message) => message.role === 'assistant')
    expect(host?.content).toContain('park 回答')
    expect(host?.streaming).toBe(false)
    expect(host?.done).toBe(true)
    expect(host?.recoveryGap).toBe(true)
    expect(store.recoveryGap?.reason).toBe('history-unavailable')
    expect(store.loading).toBe(false)
    expect(schedule).toHaveBeenCalled()

    const beforeParts = host?.parts.length
    const beforeText = host?.content
    await load(store, parkHistory(false), runCurrent())
    expect(lastReattach()).toBeNull()
    expect(host?.content).toBe(beforeText)
    expect(host?.parts).toHaveLength(beforeParts ?? 0)
    expect(store.messages.filter((message) => message.role === 'assistant')).toHaveLength(1)
  })

  it('空宿主 replay-empty：首帧前 runSeq 不写 0，真实正数帧后才按锚点增量', async () => {
    const store = await freshStore()
    let handlers: Record<string, (...args: never[]) => void> = {}
    let endReattach: ((info?: unknown) => void) | undefined
    api.reattachRun.mockImplementation((_runId: string, hs: Record<string, (...args: never[]) => void>) => {
      handlers = hs
      return new Promise((resolve) => { endReattach = resolve })
    })
    api.history.mockResolvedValue({ sessionId: 's', count: 1, messages: [{ type: 'USER', text: '空宿主提问', runId: 'run-r' }] })
    api.runsCurrent.mockResolvedValue(runCurrent())
    store.sessionId = 's-anchor'
    await store.loadHistory()

    expect(lastReattach()?.[2]).toMatchObject({ lastSeq: '0' })
    expect(store.runSeq['run-r']).toBeUndefined()

    handlers.onFrame?.({ type: 'delta', runId: 'run-r', seq: '5', text: '首段正文' } as never)
    expect(store.runSeq['run-r']).toBe('5')
    handlers.onClose?.({ terminal: false } as never)
    endReattach?.({ terminal: false })
    await Promise.resolve()
    await Promise.resolve()
    store.forgetRunStreamDrive('run-r')
    await Promise.resolve()
    expect(store.runSeq['run-r']).toBe('5')

    // 重复恢复：有正数已应用序号 ⇒ 增量，不重复追加
    await store.loadHistory()
    expect(lastReattach()?.[2]).toMatchObject({ lastSeq: '5' })
    const host = findLast(store.messages, (message) => message.role === 'assistant')
    expect((host?.content.match(/首段正文/g) ?? [])).toHaveLength(1)
  })

  it('await-history 暂停分支：保留 decision/表单队列/req=false 卡，两次恢复卡唯一、零导航零 POST', async () => {
    const store = await freshStore()
    const decisionPart = toolPart({ toolCallId: 'tc-dec', name: 'start_export', kind2: 'CONFIRM', status: 'running', decision: 'approved', seq: '10' })
    const gfPart = toolPart({ toolCallId: 'tc-gf', name: 'generative_form', kind2: 'FRONTEND', status: 'pending', requiresAction: true, seq: '11' })
    const reqPart = toolPart({ toolCallId: 'tc-req', name: 'start_export', kind2: 'CONFIRM', status: 'pending', requiresAction: true, seq: '12' })
    const autoPart = toolPart({ toolCallId: 'tc-auto', name: 'navigate_to', kind2: 'FRONTEND', status: 'pending', requiresAction: false, seq: '13' })
    store.messages = [
      userMessage('u-h', '暂停提问', 'run-r'),
      assistantMessage('a-h', [textPart('暂停现场正文'), decisionPart, gfPart, reqPart, autoPart], 'run-r', true)
    ]
    store.sessionId = 's-anchor'
    store.loading = true
    store.activeRunId = 'run-r'
    store.writeMirrorNow()
    store.loading = false
    store.restoredPendingQueue = [{ toolCallId: 'tc-gf' } as never]
    saveFormDraft('tc-gf', { defCodes: ['A'] })
    vi.spyOn(store, 'scheduleHistoryRecovery').mockReturnValue(false as never)
    const queuedBefore = JSON.stringify(store.restoredPendingQueue)
    const draftBefore = JSON.stringify(loadFormDraft('tc-gf'))

    const current = runCurrent({
      snapshotStatus: 'SUSPENDED', awaitingExternal: true,
      unresolvedExternal: ['tc-gf', 'tc-req', 'tc-auto'],
      pendingEntries: [
        { toolCallId: 'tc-dec', name: 'start_export', kind: 'CONFIRM', entryStatus: 'APPROVED', req: true, arguments: '{}' },
        { toolCallId: 'tc-gf', name: 'generative_form', kind: 'FRONTEND', entryStatus: 'PENDING', req: true, arguments: '{}' },
        { toolCallId: 'tc-req', name: 'start_export', kind: 'CONFIRM', entryStatus: 'PENDING', req: false, arguments: '{}' },
        { toolCallId: 'tc-auto', name: 'navigate_to', kind: 'FRONTEND', entryStatus: 'PENDING', req: true, arguments: '{"page":"tasks"}' }
      ]
    })

    await load(store, {
      sessionId: 's', count: 2,
      messages: [
        { type: 'USER', text: '暂停提问', runId: 'run-r' },
        { type: 'ASSISTANT', text: '暂停现场正文', runId: 'run-r', segments: [{ kind: 'text', text: '暂停现场正文', seq: '1' }] }
      ]
    }, current)
    await load(store, {
      sessionId: 's', count: 2,
      messages: [
        { type: 'USER', text: '暂停提问', runId: 'run-r' },
        { type: 'ASSISTANT', text: '暂停现场正文', runId: 'run-r', segments: [{ kind: 'text', text: '暂停现场正文', seq: '1' }] }
      ]
    }, current)

    expect(lastReattach()).toBeNull()
    expect(api.frontendToolResult).not.toHaveBeenCalled()
    expect(JSON.stringify(store.restoredPendingQueue)).toBe(queuedBefore)
    expect(JSON.stringify(loadFormDraft('tc-gf'))).toBe(draftBefore)
    const toolIds = store.messages.flatMap((message) => message.parts)
      .filter((part) => part.kind === 'tool')
      .map((part) => part.kind === 'tool' ? part.toolCallId : '')
    expect(toolIds.filter((id) => id === 'tc-gf')).toHaveLength(1)
    expect(toolIds.filter((id) => id === 'tc-req')).toHaveLength(1)
    expect(toolIds.filter((id) => id === 'tc-dec')).toHaveLength(1)
  })

  it('history-only 无镜像：正文+PENDING 卡走 await-history，不建连、不重建卡、正文不重复、gap 保留', async () => {
    const store = await freshStore()
    store.sessionId = 's-history'
    const schedule = vi.spyOn(store, 'scheduleHistoryRecovery').mockReturnValue(false)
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
      unresolvedExternal: ['c1'],
      pendingEntries: [
        { toolCallId: 'c1', name: 'start_export', kind: 'CONFIRM', entryStatus: 'PENDING', req: true, arguments: '{}' }
      ]
    }))
    api.reattachRun.mockImplementation((_runId: string, handlers: Record<string, (...args: never[]) => void>) => {
      handlers.onFrame?.({ type: 'delta', runId: 'run-r', seq: '5', text: '历史正文' } as never)
      return new Promise(() => {})
    })

    await store.loadHistory()

    expect(lastReattach()).toBeNull()
    const assistants = store.messages.filter((message) => message.role === 'assistant')
    expect(assistants).toHaveLength(1)
    expect(assistants[0]?.content.match(/历史正文/g) ?? []).toHaveLength(1)
    const restoredCard = store.messages.flatMap((message) => message.parts)
      .filter((part) => part.kind === 'tool' && part.toolCallId === 'c1')
    expect(restoredCard).toHaveLength(0)
    expect(assistants[0]?.recoveryGap).toBe(true)
    expect(store.recoveryGap?.reason).toBe('history-unavailable')
    expect(store.suspended).toBe(false)
    expect(schedule).toHaveBeenCalled()
  })

  it('RUNNING history-only await：保留恢复队列与草稿，不建连', async () => {
    const store = await freshStore()
    store.sessionId = 's-running'
    vi.spyOn(store, 'scheduleHistoryRecovery').mockReturnValue(false)
    store.restoredPendingQueue = [{ toolCallId: 'gf-9' } as never]
    saveFormDraft('gf-9', { defCodes: ['A'] })
    const queueBefore = JSON.stringify(store.restoredPendingQueue)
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
      snapshotStatus: 'RUNNING', awaitingExternal: false, pendingEntries: []
    }))

    await store.loadHistory()

    expect(lastReattach()).toBeNull()
    expect(store.recoveryGap?.reason).toBe('history-unavailable')
    expect(JSON.stringify(store.restoredPendingQueue)).toBe(queueBefore)
    expect(JSON.stringify(loadFormDraft('gf-9'))).toBe(draftBefore)
  })

  it('await 卡用户 decision 后无可靠边界仍 await：不 0 重放、不建连、不驱动前端工具/POST', async () => {
    const store = await freshStore()
    store.sessionId = 's-decision'
    store.activeRunId = 'run-r'
    store.suspended = true
    const host = assistantMessage('a-d', [
      textPart('暂停正文'),
      toolPart({ toolCallId: 'c1', seq: '7' })
    ], 'run-r', true)
    store.messages = [host]
    const schedule = vi.spyOn(store, 'scheduleHistoryRecovery').mockReturnValue(false)

    await store.confirm(true, undefined, 'c1')

    expect(api.reattachRun).not.toHaveBeenCalled()
    expect(api.frontendToolResult).not.toHaveBeenCalled()
    expect(store.restoredPendingQueue).toHaveLength(0)
    expect(store.recoveryGap?.reason).toBe('history-unavailable')
    const part = host.parts.find((item) => item.kind === 'tool' && item.toolCallId === 'c1')
    expect(part?.kind === 'tool' ? part.status : null).toBe('running')
    expect(schedule).toHaveBeenCalled()
  })

  it('无边界暂停后 history 重试补齐物化边界 ⇒ 转 incremental；重试有界不无限', async () => {
    vi.useFakeTimers()
    const store = await freshStore()
    store.sessionId = 's-retry'
    const current = runCurrent({
      snapshotStatus: 'SUSPENDED', awaitingExternal: true,
      unresolvedExternal: ['c1'],
      pendingEntries: [
        { toolCallId: 'c1', name: 'start_export', kind: 'CONFIRM', entryStatus: 'PENDING', req: true, arguments: '{}' }
      ]
    })
    api.runsCurrent.mockResolvedValue(current)
    const userEntry = { type: 'USER', text: '重试提问', runId: 'run-r' }
    api.history.mockResolvedValue({
      sessionId: 's-retry', count: 2,
      messages: [
        userEntry,
        {
          type: 'ASSISTANT', text: '历史正文', runId: 'run-r', entryId: 'run-r',
          segments: [{ kind: 'text', text: '历史正文', seq: '5' }]
        }
      ]
    })

    await store.loadHistory()

    expect(lastReattach()).toBeNull()
    expect(store.recoveryGap?.reason).toBe('history-unavailable')

    api.history.mockResolvedValue({
      sessionId: 's-retry', count: 2,
      messages: [
        userEntry,
        {
          type: 'ASSISTANT', text: '历史正文', runId: 'run-r', entryId: 'run-r',
          segments: [
            { kind: 'text', text: '历史正文', seq: '5' },
            { kind: 'tool', toolCallId: 'tc-old', seq: '42' }
          ],
          toolCalls: [{ id: 'tc-old', name: 'list_tasks', arguments: '{}' }],
          toolCallStates: { 'tc-old': { status: 'EXECUTED' } }
        }
      ]
    })

    await vi.advanceTimersByTimeAsync(500)
    await Promise.resolve()
    await Promise.resolve()

    expect(api.reattachRun).toHaveBeenCalledTimes(1)
    expect(lastReattach()?.[2]).toMatchObject({ lastSeq: '42' })
    const host = findLast(store.messages, (message) => message.role === 'assistant')
    expect(host?.content.match(/历史正文/g) ?? []).toHaveLength(1)
    // 成功即清零预算；再推进时间也不得重复建连（无无限重试）
    expect(store.autoRecoveryUsed.history).toBe(0)
    await vi.advanceTimersByTimeAsync(1000)
    expect(api.reattachRun).toHaveBeenCalledTimes(1)
  })
})
