/**
 * 刷新恢复统一合并链回归锁：镜像完成轮 vs 滞后 history、状态/字段旧值、无 segments 工具段、
 * name/args 优先级、带本地事实的 seq=null 工具段。
 *
 * <p>每个用例都走真实 `loadHistory` → `mergeMirrorInFlightRound` 链，只 mock HTTP；镜像用真实
 * `writeMirrorNow` 落盘，因此断言的是生产合并结果，而不是手工调用内部函数。
 */
import { describe, expect, it, vi, beforeEach, afterEach } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import type { ChatMessage, MessagePart } from '@/types/ai'
import { mirrorStorageKey } from '@/utils/ai-identity'
import { installIdentityFixture } from './ai-identity-fixture'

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

interface MirrorShape {
  inFlight?: boolean
  lastRunId?: string | null
  messages: Array<Record<string, unknown>>
}

function mirrorOf(sessionId: string): MirrorShape | null {
  const raw = sessionStorage.getItem(mirrorStorageKey(sessionId))
  return raw ? (JSON.parse(raw) as MirrorShape) : null
}

function textPart(text: string, seg = 0): MessagePart {
  return { kind: 'text', seg, text, streaming: false }
}

function toolPart(over: Partial<Extract<MessagePart, { kind: 'tool' }>> & { toolCallId: string }): MessagePart {
  return {
    kind: 'tool',
    seg: 1,
    name: 'list_tasks',
    kind2: 'BACKEND',
    status: 'succeeded',
    args: '{}',
    result: 'ok',
    requiresAction: false,
    ...over
  } as MessagePart
}

function userMessage(id: string, text: string, runId = 'run-x'): ChatMessage {
  return {
    id, role: 'user', content: text, parts: [textPart(text)], reasoning: '',
    toolRuns: [], pendingCall: null, streaming: false, done: true, runId
  }
}

function assistantMessage(id: string, parts: MessagePart[], runId = 'run-x', streaming = false): ChatMessage {
  return {
    id, role: 'assistant', content: parts.filter((part) => part.kind === 'text').map((part) => part.text).join(''),
    parts, reasoning: '', toolRuns: [], pendingCall: null, streaming, done: !streaming,
    runId, messageId: `assistant-${runId}`
  }
}

async function freshStore() {
  vi.resetModules()
  const pinia = await import('pinia')
  pinia.setActivePinia(pinia.createPinia())
  const mod = await import('@/stores/ai')
  const store = mod.useAiStore()
  store.messages = []
  store.loading = false
  store.suspended = false
  store.activeRunId = null
  store.runSeq = {}
  store.historyLoaded = false
  return store
}

async function writeMirror(
  sessionId: string,
  messages: ChatMessage[],
  options: { inFlight: boolean; runId: string }
): Promise<void> {
  const writer = await freshStore()
  writer.sessionId = sessionId
  writer.historyLoaded = true
  writer.messages = messages
  writer.loading = options.inFlight
  writer.activeRunId = options.runId
  writer.writeMirrorNow()
}

async function reload(sessionId: string, history: unknown, current: unknown = null) {
  const store = await freshStore()
  store.sessionId = sessionId
  api.history.mockResolvedValue(history)
  api.runsCurrent.mockResolvedValue(current ?? {
    found: false, runId: null, snapshotStatus: null, pendingEntries: [], unresolvedExternal: [],
    awaitingExternal: false, archiveMaxSeq: '0'
  })
  await store.loadHistory()
  return store
}

beforeEach(() => {
  sessionStorage.clear()
  setActivePinia(createPinia())
  // 恢复探测走裸 fetch：jsdom 无同源服务器，缺桩会抛 TypeError 噪声（并非产品异常）。
  vi.stubGlobal('fetch', vi.fn(() => Promise.resolve({
    status: 404,
    headers: { get: () => 'application/json' },
    json: async () => ({}),
    body: { cancel: async () => undefined }
  } as never)))
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.health.mockResolvedValue({ available: true, code: 'OK', model: 'm', baseUrl: 'b' })
  api.feedbackSubmit.mockResolvedValue({ saved: true })
  api.cancel.mockResolvedValue({ cancelled: true, alreadyCancelled: false })
  api.deleteHistory.mockResolvedValue({})
  api.getContext.mockResolvedValue({
    sessionId: 'x', model: null, turnNo: 0, measuredAtMs: null, limitTokens: null,
    usedTokens: 0, percent: null, source: 'none', estimated: false,
    compaction: { active: false }
  } as never)
  api.reattachRun.mockImplementation(() => new Promise(() => {}))
  installIdentityFixture()
})

afterEach(() => {
  vi.useRealTimers()
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
})

describe('刷新恢复统一合并链', () => {
  it('D1：完成轮镜像在 history 尚未追上时仍保留正文，不被整条丢弃', async () => {
    const sessionId = 's-d1'
    await writeMirror(sessionId, [
      userMessage('u-d1', 'D1 提问', 'run-d1'),
      assistantMessage('a-d1', [textPart('D1 已完成回答正文')], 'run-d1')
    ], { inFlight: false, runId: 'run-d1' })
    expect(mirrorOf(sessionId)?.messages).toHaveLength(2)

    const store = await reload(sessionId, {
      sessionId, count: 1, messages: [{ type: 'USER', text: 'D1 提问', runId: 'run-d1' }]
    })

    const assistants = store.messages.filter((message) => message.role === 'assistant')
    expect(assistants).toHaveLength(1)
    expect(assistants[0]?.content).toContain('D1 已完成回答正文')
  })

  it('D2：history 的 pending/旧值不得压过镜像的 succeeded/新结果', async () => {
    const sessionId = 's-d2'
    await writeMirror(sessionId, [
      userMessage('u-d2', 'D2 提问', 'run-d2'),
      assistantMessage('a-d2', [
        textPart('D2 处理中'),
        toolPart({ toolCallId: 'tc-d2', name: 'list_tasks', status: 'succeeded', args: '{"new":true}', result: 'new-result' })
      ], 'run-d2', true)
    ], { inFlight: true, runId: 'run-d2' })

    const store = await reload(sessionId, {
      sessionId, count: 2,
      messages: [
        { type: 'USER', text: 'D2 提问', runId: 'run-d2' },
        {
          type: 'ASSISTANT', text: 'D2 处理中', runId: 'run-d2',
          segments: [{ kind: 'text', text: 'D2 处理中', seq: '1' }, { kind: 'tool', toolCallId: 'tc-d2', seq: '2' }],
          toolCalls: [{ id: 'tc-d2', name: 'list_tasks', arguments: '{"old":true}' }],
          toolCallStates: { 'tc-d2': { status: 'PENDING' } }
        }
      ]
    })

    const tool = store.messages
      .flatMap((message) => message.parts)
      .find((part) => part.kind === 'tool' && part.toolCallId === 'tc-d2')
    expect(tool?.kind === 'tool' ? tool.status : null).toBe('succeeded')
    expect(tool?.kind === 'tool' ? tool.args : null).toBe('{"new":true}')
    expect(tool?.kind === 'tool' ? tool.result : null).toBe('new-result')
  })

  it('D3：history 无 segments 时不得丢掉已构造的工具段', async () => {
    const sessionId = 's-d3'
    const store = await reload(sessionId, {
      sessionId, count: 2,
      messages: [
        { type: 'USER', text: 'D3 提问', runId: 'run-d3' },
        {
          type: 'ASSISTANT', text: 'D3 正文', runId: 'run-d3',
          toolCalls: [{ id: 'tc-d3', name: 'list_tasks', arguments: '{"q":1}' }],
          toolCallStates: { 'tc-d3': { status: 'EXECUTED', outcome: 'ok' } }
        }
      ]
    })

    const assistant = store.messages.find((message) => message.role === 'assistant')
    expect(assistant?.content).toBe('D3 正文')
    const tool = assistant?.parts.find((part) => part.kind === 'tool' && part.toolCallId === 'tc-d3')
    expect(tool?.kind === 'tool' ? tool.status : null).toBe('succeeded')
    expect(assistant?.recoveryGap).toBe(true)
  })

  it('D4：合并后 name 不再停留在占位，args 跟随状态胜者（镜像）', async () => {
    const sessionId = 's-d4'
    await writeMirror(sessionId, [
      userMessage('u-d4', 'D4 提问', 'run-d4'),
      assistantMessage('a-d4', [
        textPart('D4 处理中'),
        toolPart({
          toolCallId: 'tc-d4', name: 'get_workspace_state', kind2: 'BACKEND', status: 'succeeded',
          args: '{"page":"export"}', result: 'ok', decision: 'approved'
        })
      ], 'run-d4', true)
    ], { inFlight: true, runId: 'run-d4' })

    const store = await reload(sessionId, {
      sessionId, count: 2,
      messages: [
        { type: 'USER', text: 'D4 提问', runId: 'run-d4' },
        {
          type: 'ASSISTANT', text: 'D4 处理中', runId: 'run-d4',
          segments: [{ kind: 'text', text: 'D4 处理中', seq: '1' }, { kind: 'tool', toolCallId: 'tc-d4', seq: '2' }],
          toolCalls: [{ id: 'tc-d4', arguments: '{"old":true}' }],
          toolCallStates: { 'tc-d4': { status: 'PENDING' } }
        }
      ]
    })

    const tool = store.messages
      .flatMap((message) => message.parts)
      .find((part) => part.kind === 'tool' && part.toolCallId === 'tc-d4')
    expect(tool?.kind === 'tool' ? tool.name : null).toBe('get_workspace_state')
    expect(tool?.kind === 'tool' ? tool.args : null).toBe('{"page":"export"}')
  })

  it('D5：镜像独有的 seq=null 筛选段带本地草稿时必须保留', async () => {
    const sessionId = 's-d5'
    const draft = [{ defCode: 'MERP_HTAX_SS_140', taxUnitCodes: ['0001'] }]
    await writeMirror(sessionId, [
      userMessage('u-d5', 'D5 提问', 'run-d5'),
      assistantMessage('a-d5', [
        textPart('D5 筛选准备'),
        toolPart({
          toolCallId: 'tc-d5', name: 'start_export', kind2: 'CONFIRM', status: 'pending',
          args: '{}', result: null, requiresAction: true, exportFilterDraft: draft as never
        })
      ], 'run-d5', true)
    ], { inFlight: true, runId: 'run-d5' })

    const store = await reload(sessionId, {
      sessionId, count: 2,
      messages: [
        { type: 'USER', text: 'D5 提问', runId: 'run-d5' },
        { type: 'ASSISTANT', text: 'D5 筛选准备', runId: 'run-d5', segments: [{ kind: 'text', text: 'D5 筛选准备', seq: '1' }] }
      ]
    })

    const tool = store.messages
      .flatMap((message) => message.parts)
      .find((part) => part.kind === 'tool' && part.toolCallId === 'tc-d5')
    expect(tool?.kind === 'tool' ? tool.exportFilterDraft : null).toEqual(draft)
  })

  it('完整 history 权威：同轮内容已完整时不得克隆镜像或覆盖历史', async () => {
    const sessionId = 's-full'
    await writeMirror(sessionId, [
      userMessage('u-full', '完整提问', 'run-full'),
      assistantMessage('a-full', [textPart('完整回答')], 'run-full')
    ], { inFlight: false, runId: 'run-full' })

    const store = await reload(sessionId, {
      sessionId, count: 2,
      messages: [
        { type: 'USER', text: '完整提问', runId: 'run-full' },
        { type: 'ASSISTANT', text: '完整回答', runId: 'run-full', segments: [{ kind: 'text', text: '完整回答', seq: '1' }] }
      ]
    })

    const assistants = store.messages.filter((message) => message.role === 'assistant')
    expect(assistants).toHaveLength(1)
    expect(assistants[0]?.content).toBe('完整回答')
  })

  it('toolCallId 去重：同一工具段不重复，且不复活已终态的 requiresAction', async () => {
    const sessionId = 's-dedupe'
    await writeMirror(sessionId, [
      userMessage('u-dedupe', '去重提问', 'run-dedupe'),
      assistantMessage('a-dedupe', [
        textPart('去重回答'),
        toolPart({ toolCallId: 'tc-dup', status: 'pending', requiresAction: true, args: '{"mirror":true}' })
      ], 'run-dedupe', true)
    ], { inFlight: true, runId: 'run-dedupe' })

    const store = await reload(sessionId, {
      sessionId, count: 2,
      messages: [
        { type: 'USER', text: '去重提问', runId: 'run-dedupe' },
        {
          type: 'ASSISTANT', text: '去重回答', runId: 'run-dedupe',
          segments: [{ kind: 'text', text: '去重回答', seq: '1' }, { kind: 'tool', toolCallId: 'tc-dup', seq: '2' }],
          toolCalls: [{ id: 'tc-dup', name: 'list_tasks', arguments: '{"history":true}' }],
          toolCallStates: { 'tc-dup': { status: 'EXECUTED', outcome: 'ok' } }
        }
      ]
    })

    const tools = store.messages
      .flatMap((message) => message.parts)
      .filter((part) => part.kind === 'tool' && part.toolCallId === 'tc-dup')
    expect(tools).toHaveLength(1)
    expect(tools[0]?.kind === 'tool' ? tools[0].status : null).toBe('succeeded')
    expect(tools[0]?.kind === 'tool' ? tools[0].requiresAction : null).toBe(false)
  })

  it('完整 history 权威（工具段）：同轮工具段完整时不重复、不反写', async () => {
    const sessionId = 's-auth-tool'
    await writeMirror(sessionId, [
      userMessage('u-auth-tool', '权威工具提问', 'run-auth-tool'),
      assistantMessage('a-auth-tool', [
        textPart('权威工具回答'),
        toolPart({ toolCallId: 'tc-auth', name: 'list_tasks', status: 'succeeded', args: '{"mirror":true}', result: 'mirror-result', resultView: { kind: 'mirror' } as never })
      ], 'run-auth-tool')
    ], { inFlight: false, runId: 'run-auth-tool' })

    const store = await reload(sessionId, {
      sessionId, count: 3,
      messages: [
        { type: 'USER', text: '权威工具提问', runId: 'run-auth-tool' },
        {
          type: 'ASSISTANT', text: '权威工具回答', runId: 'run-auth-tool',
          segments: [{ kind: 'text', text: '权威工具回答', seq: '1' }, { kind: 'tool', toolCallId: 'tc-auth', seq: '2' }],
          toolCalls: [{ id: 'tc-auth', name: 'list_tasks', arguments: '{"history":true}' }],
          toolCallStates: { 'tc-auth': { status: 'EXECUTED', outcome: 'ok' } }
        },
        {
          type: 'TOOL', text: '', runId: 'run-auth-tool',
          toolResponses: [{ id: 'tc-auth', name: 'list_tasks', responseData: 'history-result', resultView: { kind: 'table' } }]
        }
      ]
    })

    const assistants = store.messages.filter((message) => message.role === 'assistant')
    expect(assistants).toHaveLength(1)
    const tools = assistants.flatMap((message) => message.parts)
      .filter((part) => part.kind === 'tool' && part.toolCallId === 'tc-auth')
    expect(tools).toHaveLength(1)
    expect(tools[0]?.kind === 'tool' ? tools[0].status : null).toBe('succeeded')
    expect(tools[0]?.kind === 'tool' ? tools[0].args : null).toBe('{"history":true}')
    expect(tools[0]?.kind === 'tool' ? tools[0].result : null).toBe('history-result')
    expect(tools[0]?.kind === 'tool' ? (tools[0].resultView as { kind?: string } | undefined)?.kind : null).toBe('table')
    expect(tools[0]?.kind === 'tool' ? tools[0].requiresAction : null).toBe(false)
  })

  it('D1（工具段）：完成轮 history 滞后时正文与已成功工具卡都保留', async () => {
    const sessionId = 's-d1-tool'
    await writeMirror(sessionId, [
      userMessage('u-d1-tool', 'D1 工具提问', 'run-d1-tool'),
      assistantMessage('a-d1-tool', [
        textPart('D1 工具回答'),
        toolPart({ toolCallId: 'tc-d1', name: 'list_tasks', status: 'succeeded', args: '{"q":2}', result: 'ok' })
      ], 'run-d1-tool')
    ], { inFlight: false, runId: 'run-d1-tool' })

    const store = await reload(sessionId, {
      sessionId, count: 1,
      messages: [{ type: 'USER', text: 'D1 工具提问', runId: 'run-d1-tool' }]
    })

    const assistants = store.messages.filter((message) => message.role === 'assistant')
    expect(assistants).toHaveLength(1)
    expect(assistants[0]?.content).toContain('D1 工具回答')
    const tools = assistants[0]?.parts.filter((part) => part.kind === 'tool' && part.toolCallId === 'tc-d1') ?? []
    expect(tools).toHaveLength(1)
    expect(tools[0]?.kind === 'tool' ? tools[0].status : null).toBe('succeeded')
    expect(tools[0]?.kind === 'tool' ? tools[0].args : null).toBe('{"q":2}')
  })

  it('占位不回写：镜像胜出但 name/args 是占位时保留历史真实值', async () => {
    const sessionId = 's-placeholder'
    await writeMirror(sessionId, [
      userMessage('u-ph', '占位提问', 'run-ph'),
      assistantMessage('a-ph', [
        textPart('占位回答'),
        toolPart({
          toolCallId: 'tc-ph', name: '  未知工具  ', args: '  ', status: 'succeeded',
          result: 'ok', kind2: 'BACKEND'
        })
      ], 'run-ph', true)
    ], { inFlight: true, runId: 'run-ph' })

    const store = await reload(sessionId, {
      sessionId, count: 2,
      messages: [
        { type: 'USER', text: '占位提问', runId: 'run-ph' },
        {
          type: 'ASSISTANT', text: '占位回答', runId: 'run-ph',
          segments: [{ kind: 'text', text: '占位回答', seq: '1' }, { kind: 'tool', toolCallId: 'tc-ph', seq: '2' }],
          toolCalls: [{ id: 'tc-ph', name: 'get_workspace_state', arguments: '{"real":true}' }],
          toolCallStates: { 'tc-ph': { status: 'PENDING' } }
        }
      ]
    })

    const tool = store.messages
      .flatMap((message) => message.parts)
      .find((part) => part.kind === 'tool' && part.toolCallId === 'tc-ph')
    expect(tool?.kind === 'tool' ? tool.status : null).toBe('succeeded')
    expect(tool?.kind === 'tool' ? tool.name : null).toBe('get_workspace_state')
    expect(tool?.kind === 'tool' ? tool.args : null).toBe('{"real":true}')
  })

  it('在途轮 pre-transcript：当前轮 USER 尚未进 history 时仍补镜像用户气泡与宿主', async () => {
    const sessionId = 's-pre-transcript'
    await writeMirror(sessionId, [
      userMessage('u-cur', '当前轮提问', 'run-cur'),
      assistantMessage('a-cur', [textPart('当前轮回答')], 'run-cur', true)
    ], { inFlight: true, runId: 'run-cur' })

    const store = await reload(sessionId, {
      sessionId, count: 2,
      messages: [
        { type: 'USER', text: '上一轮提问', runId: 'run-prev' },
        { type: 'ASSISTANT', text: '上一轮回答', runId: 'run-prev', segments: [{ kind: 'text', text: '上一轮回答', seq: '1' }] }
      ]
    })

    expect(store.messages).toHaveLength(4)
    expect(store.messages.map((message) => message.content)).toEqual([
      '上一轮提问', '上一轮回答', '当前轮提问', '当前轮回答'
    ])
  })

  it('旧轮不追加：history 已有更新轮时不得把旧镜像轮复活到末尾', async () => {
    const sessionId = 's-stale-append'
    await writeMirror(sessionId, [
      userMessage('u-old', '旧提问', 'run-old'),
      assistantMessage('a-old', [textPart('旧回答')], 'run-old')
    ], { inFlight: false, runId: 'run-old' })

    const store = await reload(sessionId, {
      sessionId, count: 2,
      messages: [
        { type: 'USER', text: '新提问', runId: 'run-new' },
        { type: 'ASSISTANT', text: '新回答', runId: 'run-new', segments: [{ kind: 'text', text: '新回答', seq: '1' }] }
      ]
    })

    expect(store.messages).toHaveLength(2)
    expect(store.messages.map((message) => message.content)).toEqual(['新提问', '新回答'])
    expect(store.messages.some((message) => message.content.includes('旧回答'))).toBe(false)
  })
})
