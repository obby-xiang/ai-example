/**
 * 批G（刷新恢复 + 停止收敛）store 层回归锁 —— G2 / G3 / G4 / G6 / S1 / S2 / S3 / S4。
 *
 * <p>
 * 每条用例对应批G 施工前的两件实证报告（刷新 / 停止各一件，属会话内证据、不入库）
 * 里的一处实证缺陷；断言口径按用户裁决：
 * - 在途轮刷新 ⇒ **静默**续收（无横幅、无占位文案、无 runId）；
 * - 在途轮里发送 ⇒ 可输入、**零提示**、不发请求（仓内同源规格：`AiPanel.vue` 的
 *   `onComposerKeydown` 注释「流式中 preventDefault 后静默返回（不发送 / 不停止 / 不提示 / 不换行）」）；
 * - 停止 ⇒ 本地就地收敛（输入立刻解禁）、消息尾「已停止」、半截正文立即入镜像。
 */
import { describe, expect, it, vi, beforeEach, afterEach } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import type { ChatMessage } from '@/types/ai'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  frontendToolResult: vi.fn(),
  uiSnapshot: vi.fn(),
  reissueFrontendToolRequests: vi.fn(),
  frontendToolClaim: vi.fn(),
  reattachRun: vi.fn(),
  chat: vi.fn(),
  feedbackSubmit: vi.fn(),
  confirm: vi.fn(),
  cancel: vi.fn(),
  deleteHistory: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))

/** 与 store 同源的镜像键（`mirrorStorageKey`；身份模式下带 `tenant:user` 指纹）。 */
import { mirrorStorageKey } from '@/utils/ai-identity'
import { installIdentityFixture } from './ai-identity-fixture'

function mirrorOf(sessionId: string): {
  messages: Array<{ id: string; role: string; content: string; parts: unknown[]; stopped?: boolean }>
  inFlight?: boolean
  runSeq?: Record<string, string>
  lastRunId?: string | null
} | null {
  const raw = sessionStorage.getItem(mirrorStorageKey(sessionId))
  return raw ? JSON.parse(raw) : null
}

function textMessage(id: string, role: ChatMessage['role'], text: string): ChatMessage {
  return {
    id,
    role,
    content: text,
    parts: [{ kind: 'text', seg: 0, text, streaming: false }],
    reasoning: '',
    toolRuns: [],
    pendingCall: null,
    streaming: false,
    done: true
  }
}

/**
 * 用户可见文本 = 正文 + 文本段。
 *
 * <p>**内部 `runId` 不算可见内容**：消息上带着它是有意的合法实现（续跑/重挂归属靠它，
 * 见 `restoreInFlightRound` 的 `host.runId = runId` 与 `ChatMessage.runId` 的类型注），
 * 所以断言口径是"看不到"，不是"字段不存在" —— 序列化整条消息这种断言会把合法内部字段一起否掉。
 */
function visibleText(messages: ChatMessage[]): string {
  return messages
    .map((message) => [
      message.content,
      ...message.parts.flatMap((part) => (part.kind === 'text' ? [part.text] : []))
    ].join('\n'))
    .join('\n')
}

function snapshotOf(overrides: Record<string, unknown> = {}) {
  return {
    found: true,
    runId: 'run-g2',
    snapshotStatus: 'RUNNING',
    pendingEntries: [],
    unresolvedExternal: [],
    awaitingExternal: false,
    coveredSeq: '12',
    ...overrides
  }
}

/**
 * 每例一个全新的 store：`resetModules` 之后**同一模块图**里重建 pinia —— 静态 import 的
 * `pinia` 与 reset 后的 store 模块属于不同图，跨图 `setActivePinia` 不生效（会复用上一例的
 * store 实例，造成消息串味）。
 */
async function freshStore() {
  vi.resetModules()
  const pinia = await import('pinia')
  pinia.setActivePinia(pinia.createPinia())
  const mod = await import('@/stores/ai')
  const store = mod.useAiStore()
  // 显式清场：模块级镜像状态（mirrorStarted / mirrorTimer）不随 resetModules 复位，
  // 单靠新 pinia 不足以保证例间隔离 —— 这里把轮次级状态归一回初值。
  store.messages = []
  store.loading = false
  store.suspended = false
  store.stopping = false
  store.notice = null
  store.activeRunId = null
  store.runSeq = {}
  store.historyLoaded = false
  store.lastRoundOutcome = 'ok'
  return store
}

// 预热 stores/ai 的首次 transform/eval：放在用例/钩子超时之外，避免高负载下首个 freshStore 的
// 动态 import（2–5s）吃掉 5s 用例预算；随后 resetModules，仍由各例 freshStore 重建隔离实例。
await import('@/stores/ai')
vi.resetModules()

beforeEach(() => {
  sessionStorage.clear()
  setActivePinia(createPinia())
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.health.mockResolvedValue({ available: true, code: 'OK', model: 'm', baseUrl: 'b' })
  api.history.mockResolvedValue({ sessionId: 'x', count: 0, messages: [] })
  api.feedbackSubmit.mockResolvedValue({ saved: true })
  api.cancel.mockResolvedValue({ cancelled: true, alreadyCancelled: false })
  api.deleteHistory.mockResolvedValue({})
  api.runsCurrent.mockResolvedValue({
    found: false, runId: null, snapshotStatus: null, pendingEntries: [], unresolvedExternal: [],
    awaitingExternal: false
  })
  api.uiSnapshot.mockRejectedValue(new Error('snapshot unavailable'))
  installIdentityFixture()
})

afterEach(() => {
  vi.useRealTimers()
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
})

describe('批G · G2：在途轮刷新 ⇒ 静默全量重放续收', () => {
  it('RUNNING 快照 + 镜像在途：复用宿主消息、清空其段、按快照 coveredSeq 续收，全程无提示', async () => {
    const store = await freshStore()
    store.sessionId = 's-g2'
    sessionStorage.setItem(mirrorStorageKey('s-g2'), JSON.stringify({
      v: 2,
      savedAt: 1,
      lastRunId: 'run-g2',
      inFlight: true,
      runSeq: { 'run-g2': '12' },
      messages: [
        { ...textMessage('u-1', 'user', '这个任务怎么导出'), stopped: undefined },
        { ...textMessage('a-1', 'assistant', '已经写了一部分的正文'), streaming: true }
      ]
    }))
    api.history.mockResolvedValue({
      sessionId: 's-g2',
      count: 1,
      messages: [{ type: 'USER', text: '这个任务怎么导出' }]
    })
    api.runsCurrent.mockResolvedValue(snapshotOf())
    api.uiSnapshot.mockResolvedValue({
      runId: 'run-g2',
      sessionId: 's-g2',
      runEpoch: '1',
      snapshotVersion: '1',
      coveredSeq: '12',
      status: 'RUNNING',
      parts: [{kind: 'text', text: '重放正文', seq: '12'}],
      pending: [],
      terminal: null
    })
    api.reattachRun.mockImplementation(() => new Promise(() => {}))

    await store.loadHistory()

    expect(api.reattachRun).toHaveBeenCalledTimes(1)
    expect(api.reattachRun.mock.calls[0]?.[0]).toBe('run-g2')
    // 全量重放：镜像正文本就滞后，增量续收必有缺口
    expect(api.reattachRun.mock.calls[0]?.[2]).toMatchObject({ lastSeq: '12' })

    const assistants = store.messages.filter((message) => message.role === 'assistant')
    expect(assistants).toHaveLength(1) // 不新起气泡（镜像在途宿主被复用）
    // 镜像 hydrate 会重建消息 id；产品判据是“复用同一条宿主”，由长度 1 + 正文整体替换证明。
    expect(assistants[0]?.runId).toBe('run-g2')
    expect(assistants[0]?.content).toBe('重放正文') // 快照整体替换，不与镜像拼接

    // 内部 runId 留在宿主上是**有意合法**的（续跑/重挂归属只认 message.runId），
    // 断言它存在，防止后人把"静默"误读成"连内部字段都不许有"。
    expect(assistants[0]?.runId).toBe('run-g2')

    // 用户看不到任何"重挂"概念：无横幅 / 无占位文案 / 正文里既无 runId 也无恢复类措辞。
    // 只看可见文本（正文 + 文本段），不对整条消息做序列化比对。
    expect(store.notice).toBeNull()
    const visible = visibleText(store.messages)
    expect(visible).not.toContain('run-g2')
    expect(visible).not.toContain('runId')
    for (const wording of ['重挂', '重连', '重新连接', '正在恢复', '恢复中', '正在准备', '请稍候']) {
      expect(visible).not.toContain(wording)
    }
    // 可见层面也不许偷偷插占位段：宿主只有一段重放正文
    expect(assistants[0]?.parts.filter((part) => part.kind === 'text').map((part) => part.text))
      .toEqual(['重放正文'])
    expect(store.loading).toBe(true)
    expect(store.suspended).toBe(false)
  })

  it('没有宿主消息时可新建一条宿主（唯一允许的新消息形态），仍无任何提示文案', async () => {
    const store = await freshStore()
    store.sessionId = 's-g2b'
    store.historyLoaded = true
    api.runsCurrent.mockResolvedValue(snapshotOf({ runId: 'run-g2b' }))
    api.uiSnapshot.mockResolvedValue({
      runId: 'run-g2b',
      sessionId: 's-g2b',
      runEpoch: '1',
      snapshotVersion: '1',
      coveredSeq: '12',
      status: 'RUNNING',
      parts: [{kind: 'text', text: '第一段', seq: '12'}],
      pending: [],
      terminal: null
    })
    api.reattachRun.mockImplementation(() => new Promise(() => {}))

    void store.restoreSuspendedSnapshot(() => true)
    await vi.waitFor(() => expect(store.messages).toHaveLength(1))

    expect(store.messages).toHaveLength(1)
    expect(store.messages[0]?.role).toBe('assistant')
    expect(store.messages[0]?.content).toBe('第一段')
    expect(store.notice).toBeNull()
  })
})

describe('批G · G3：历史 + 未被历史覆盖的镜像在途轮合并', () => {
  it('历史只有 USER（开轮即写入记忆）时，镜像里在途的助手正文与卡不被整替抹掉', async () => {
    const store = await freshStore()
    store.sessionId = 's-g3'
    sessionStorage.setItem(mirrorStorageKey('s-g3'), JSON.stringify({
      v: 2,
      savedAt: 1,
      lastRunId: 'run-g3',
      inFlight: true,
      runSeq: {},
      messages: [
        { ...textMessage('u-1', 'user', '统计行数'), runId: 'run-g3', stopped: undefined },
        {
          id: 'a-1',
          role: 'assistant',
          runId: 'run-g3',
          content: '正在统计',
          parts: [
            { kind: 'text', seg: 0, text: '正在统计', streaming: true },
            { kind: 'tool', seg: 1, toolCallId: 'tc-9', name: 'get_row_count', kind2: 'BACKEND', status: 'succeeded', args: '{}', requiresAction: false }
          ],
          reasoning: '',
          toolRuns: [],
          pendingCall: null
        }
      ]
    }))
    api.history.mockResolvedValue({
      sessionId: 's-g3',
      count: 1,
      messages: [{ type: 'USER', text: '统计行数' }]
    })
    // 后端已无在途轮（例如轮次刚被后端收尾）：重挂探针 404 ⇒ 就地封口镜像里的那一轮。
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(new Response(null, { status: 404 })))
    // 后端已无在途轮（例如轮次刚被后端收尾）：合并结果仍要保住镜像那一轮，随后封口
    api.runsCurrent.mockResolvedValue({ found: false, runId: null, snapshotStatus: null, pendingEntries: [], unresolvedExternal: [], awaitingExternal: false })

    await store.loadHistory()

    expect(store.messages.map((message) => message.role)).toEqual(['user', 'assistant'])
    const assistant = store.messages[1] as ChatMessage
    expect(assistant.content).toContain('正在统计')
    expect(assistant.parts.some((part) => part.kind === 'tool' && part.toolCallId === 'tc-9')).toBe(true)
    expect(assistant.done).toBe(true) // 已无在途轮 ⇒ 封口，光标不停在流
    expect(store.loading).toBe(false)
  })

  it('历史已收下这一轮回答 ⇒ 不补镜像（防双份）', async () => {
    const store = await freshStore()
    store.sessionId = 's-g3b'
    sessionStorage.setItem(mirrorStorageKey('s-g3b'), JSON.stringify({
      v: 2,
      savedAt: 1,
      lastRunId: 'run-g3b',
      inFlight: true,
      runSeq: {},
      messages: [
        { ...textMessage('u-1', 'user', '问题'), stopped: undefined },
        { ...textMessage('a-1', 'assistant', '镜像版本的回答') }
      ]
    }))
    api.history.mockResolvedValue({
      sessionId: 's-g3b',
      count: 2,
      messages: [
        { type: 'USER', text: '问题' },
        { type: 'ASSISTANT', text: '历史版本的回答' }
      ]
    })

    await store.loadHistory()

    expect(store.messages.map((message) => message.role)).toEqual(['user', 'assistant'])
    expect(store.messages[1]?.content).toBe('历史版本的回答')
    expect(store.messages.some((message) => message.content.includes('镜像版本'))).toBe(false)
  })
})

describe('批G · G4：镜像节流（leading + trailing）与离开页面立即落盘', () => {
  it('连续出帧不再饿死写盘：首帧立即写、窗口内合并、窗口末尾补写', async () => {
    vi.useFakeTimers()
    vi.setSystemTime(1_000_000_000)
    // trailing 落盘排到浏览器空闲期；单测把 idle 回调置为同步执行（生产语义不变）。
    vi.stubGlobal('requestIdleCallback', (callback: () => void) => {
      callback()
      return 1
    })
    vi.stubGlobal('cancelIdleCallback', () => {})
    const store = await freshStore()
    store.sessionId = 's-g4'
    store.startMirror()

    store.messages.push(textMessage('u-1', 'user', '问题'))
    await Promise.resolve()
    expect(mirrorOf('s-g4')?.messages).toHaveLength(1) // leading：立即落盘

    vi.setSystemTime(1_000_000_100)
    store.messages.push(textMessage('a-1', 'assistant', '增量'))
    await Promise.resolve()
    expect(mirrorOf('s-g4')?.messages).toHaveLength(1) // 窗口内：先不写

    await vi.advanceTimersByTimeAsync(400) // 越过 300ms 窗口末尾（含 idle 调度）
    await Promise.resolve()
    expect(mirrorOf('s-g4')?.messages).toHaveLength(2) // trailing：补写最新快照
  })

  it('pagehide 立即 flush（关页/切后台那一刻的正文不丢），runSeq 一并入镜像', async () => {
    vi.useFakeTimers()
    vi.setSystemTime(2_000_000_000)
    const store = await freshStore()
    store.sessionId = 's-g4b'
    store.startMirror()

    store.messages.push(textMessage('u-1', 'user', '问题'))
    await Promise.resolve()
    vi.setSystemTime(2_000_000_050)
    store.runSeq = { 'run-g4': '7' }
    store.messages.push(textMessage('a-1', 'assistant', '还没写进去的半截'))
    await Promise.resolve()
    expect(mirrorOf('s-g4b')?.messages).toHaveLength(1)

    window.dispatchEvent(new Event('pagehide'))

    const mirror = mirrorOf('s-g4b')
    expect(mirror?.messages).toHaveLength(2)
    expect(mirror?.runSeq).toMatchObject({ 'run-g4': '7' })
  })
})

describe('批G · G6：在途轮发送零响应 / 409 乐观气泡回收', () => {
  it('loading 中 send：不发请求、不写任何提示（零提示），草稿由调用方保留', async () => {
    const store = await freshStore()
    store.sessionId = 's-g6'
    store.loading = true

    const result = await store.send('这条不该发出去')

    expect(result).toEqual({ outcome: 'not-sent', userMessageId: null })
    expect(api.chat).not.toHaveBeenCalled()
    expect(store.notice).toBeNull()
    expect(store.messages).toHaveLength(0)
  })

  it('409 SESSION_BUSY：撤回乐观用户气泡与空气泡，提示不含 runId / 重挂等实现词', async () => {
    const store = await freshStore()
    store.sessionId = 's-g6b'
    // 用同一模块图里的 ApiError（本 spec 逐例 resetModules：跨图 instanceof 不成立）
    const { ApiError: FreshApiError } = await import('@/api/http')
    api.chat.mockRejectedValue(new FreshApiError('该会话已有一轮对话在进行中', 409, 'SESSION_BUSY', {
      code: 'SESSION_BUSY',
      runId: 'run-busy'
    }))

    const result = await store.send('再发一条')

    expect(result.outcome).toBe('error')
    expect(store.messages).toHaveLength(0) // 幻影双份的根：旧的会留下用户气泡 + 假助手气泡
    expect(store.notice ?? '').not.toContain('run-busy')
    expect(store.notice ?? '').not.toContain('重挂')
    expect(store.notice ?? '').not.toContain('runId')
    expect(store.notice).toBe('这条消息没有发出去，请稍后再试。')
  })
})

describe('批G · S1：停止即本地收敛（HITL 挂起不再锁死）', () => {
  it('确认卡挂起中 stop：段转 cancelled、挂起投影清空、输入立刻可发', async () => {
    const store = await freshStore()
    store.sessionId = 's-s1'
    store.historyLoaded = true
    const message: ChatMessage = {
      id: 'a-s1',
      role: 'assistant',
      content: '请确认',
      parts: [
        { kind: 'text', seg: 0, text: '请确认', streaming: false },
        {
          kind: 'tool', seg: 1, toolCallId: 'c1', name: 'start_export', kind2: 'CONFIRM',
          status: 'pending', args: '{"taskId":1}', requiresAction: true
        }
      ],
      reasoning: '',
      toolRuns: [],
      pendingCall: { toolCallId: 'c1', name: 'start_export', kind: 'CONFIRM', args: { taskId: 1 }, rawArgs: '{"taskId":1}', status: 'pending' },
      streaming: false,
      done: false
    }
    store.messages = [message]
    store.suspended = true
    store.activeRunId = 'run-s1'

    await store.stop()

    const part = message.parts.find((item) => item.kind === 'tool')
    expect(part).toMatchObject({ status: 'cancelled', requiresAction: false })
    expect(store.pendingToolCall).toBeNull()
    expect(store.pendingConfirms).toHaveLength(0)
    expect(store.suspended).toBe(false)
    expect(store.loading).toBe(false)
    expect(store.canSend).toBe(true) // 输入框解禁 = 会话不再锁死
    // Task 3：cancel 现在显式携带身份头（第二参），本用例只关心停止收敛对的是哪一轮。
    expect(api.cancel.mock.calls[0]?.[0]).toBe('run-s1')
  })

  it('执行中的工具段（running）同样收敛为 cancelled（不再永久「调用中…」）', async () => {
    const store = await freshStore()
    store.sessionId = 's-s1b'
    const message: ChatMessage = {
      id: 'a-s1b',
      role: 'assistant',
      content: '查一下',
      parts: [
        { kind: 'text', seg: 0, text: '查一下', streaming: false },
        { kind: 'tool', seg: 1, toolCallId: 'c2', name: 'get_row_count', kind2: 'BACKEND', status: 'running', args: '{}', requiresAction: false }
      ],
      reasoning: '',
      toolRuns: [],
      pendingCall: null,
      streaming: true,
      done: false
    }
    store.messages = [message]
    store.loading = true
    store.activeRunId = 'run-s1b'
    api.cancel.mockResolvedValue({ cancelled: true, alreadyCancelled: false })

    await store.stop()

    expect(message.parts.find((item) => item.kind === 'tool')).toMatchObject({ status: 'cancelled' })
    expect(message.streaming).toBe(false)
    expect(message.done).toBe(true)
  })
})

describe('批G · S2：停止防重（stopping 态 + 幂等）', () => {
  it('停止在途连点两次只发一次 cancel，stopping 复位后再次停止需要新一轮', async () => {
    const store = await freshStore()
    store.sessionId = 's-s2'
    store.loading = true
    store.activeRunId = 'run-s2'
    const deferred: { resolve: ((value: unknown) => void) | null } = { resolve: null }
    api.cancel.mockImplementation(() => new Promise((resolve) => {
      deferred.resolve = resolve
    }))

    const first = store.stop()
    expect(store.stopping).toBe(true)

    await store.stop() // 在途重复点击：直接返回
    expect(api.cancel).toHaveBeenCalledTimes(1)

    deferred.resolve?.({ cancelled: true, alreadyCancelled: false })
    await first
    expect(store.stopping).toBe(false)

    // 幂等：没有在途轮/挂起时再停是空操作
    await store.stop()
    expect(api.cancel).toHaveBeenCalledTimes(1)
  })
})

describe('批G · S3/S4：停止可见 + 半截正文立即入镜像', () => {
  it('stop 立刻写镜像（stopped 标记 + 半截正文 + inFlight=false），刷新后仍可见', async () => {
    const store = await freshStore()
    store.sessionId = 's-s4'
    store.historyLoaded = true
    const message: ChatMessage = {
      id: 'a-s4',
      role: 'assistant',
      content: '半截正文到',
      parts: [{ kind: 'text', seg: 0, text: '半截正文到', streaming: true }],
      reasoning: '',
      toolRuns: [],
      pendingCall: null,
      streaming: true,
      done: false
    }
    store.messages = [textMessage('u-s4', 'user', '讲一下配置'), { ...message, done: false, streaming: true }]
    store.loading = true
    store.activeRunId = 'run-s4'

    await store.stop()

    expect(store.messages[1]?.stopped).toBe(true)
    expect(store.messages[1]?.done).toBe(true)
    const mirror = mirrorOf('s-s4')
    expect(mirror?.inFlight).toBe(false)
    expect(mirror?.messages[1]?.stopped).toBe(true)
    expect(mirror?.messages[1]?.content).toContain('半截正文到')

    // 刷新：历史为空（后端尚未落记忆）也照样看得见「已停止」的半截正文
    const reloaded = await freshStore()
    reloaded.sessionId = 's-s4'
    await reloaded.loadHistory()
    const assistant = reloaded.messages.find((item) => item.role === 'assistant')
    expect(assistant?.content).toContain('半截正文到')
    expect(assistant?.stopped).toBe(true)
    expect(assistant?.done).toBe(true)
  })

  it('后端 history 的 stopped 标记透到消息上（S4 后端半截正文）', async () => {
    const store = await freshStore()
    store.sessionId = 's-s4b'
    api.history.mockResolvedValue({
      sessionId: 's-s4b',
      count: 2,
      messages: [
        { type: 'USER', text: '讲一下配置' },
        { type: 'ASSISTANT', text: '半截正文', stopped: true }
      ]
    })

    await store.loadHistory()

    const assistant = store.messages.find((item) => item.role === 'assistant')
    expect(assistant?.stopped).toBe(true)
  })

  it('HITL 拒绝的 CANCELLED 历史不推断 stopped，刷新后只显示已拒绝', async () => {
    const store = await freshStore()
    store.sessionId = 's-rejected-history'
    api.history.mockResolvedValue({
      sessionId: 's-rejected-history',
      count: 3,
      messages: [
        { type: 'USER', text: '创建导出任务' },
        {
          type: 'ASSISTANT',
          text: '请确认创建',
          runId: 'run-rejected-history',
          outcome: 'CANCELLED',
          stopped: false,
          toolCalls: [{ id: 'tc-rejected-history', type: 'function', name: 'create_task', arguments: '{}' }],
          toolCallStates: {
            'tc-rejected-history': { status: 'REJECTED', kind: 'CONFIRM', decision: 'rejected' }
          },
          segments: [
            { kind: 'text', text: '请确认创建', seq: '0' },
            { kind: 'tool', toolCallId: 'tc-rejected-history', seq: '1' }
          ]
        },
        {
          type: 'TOOL',
          text: '',
          toolResponses: [{ id: 'tc-rejected-history', name: 'create_task', responseData: '已拒绝' }]
        }
      ]
    })

    await store.loadHistory()

    const assistant = store.messages.find((item) => item.role === 'assistant')
    expect(assistant?.stopped).not.toBe(true)
    expect(assistant?.parts.find((part) => part.kind === 'tool')).toMatchObject({
      status: 'rejected',
      decision: 'rejected'
    })
  })
})
