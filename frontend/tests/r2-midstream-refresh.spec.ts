/**
 * 批G · R2（真机回归）：流式中刷新「第 1 轮回答被吞 / 第 2 轮回答排到第 2 轮提问之前」的两条根治锁。
 *
 * <p>
 * 实证现象（老会话第 2 轮流式中刷新，对照「轮次结束后刷新」正常）：刷新后只剩
 * `[user1, assistant(第 2 轮内容), user2]` —— 第 1 轮回答被本轮帧覆盖，且回答落在提问之前。
 *
 * <p>
 * 两条根因（本文件各锁一条）：
 * <ol>
 * <li><b>启动期空镜像覆盖竞态</b>：`startMirror()` 装订阅后，`ensureTabOwnership()` 的**任何**
 *     state 变更（真机打点顺序 `SET n=0 → GET n=0 → SET n=3`）都会以此刻的 `messages=[]` 落盘，
 *     把上一页签留下的持久化镜像清空；随后 `loadHistory()` 的 `readMirror` 读到空镜像，
 *     G3 合并空转。</li>
 * <li><b>宿主回落抢上一轮</b>：`restoreInFlightRound` 在没有未收尾助手消息时回落到「最后一条
 *     助手消息」，清其段后 `lastSeq=0` 全量重放到它身上 —— 于是历史里上一轮的回答被本轮覆盖，
 *     消息位置留在上一轮提问之后、本轮提问之前。</li>
 * </ol>
 *
 * <p>
 * 断言口径都是**用户看到的形态**（消息角色/正文顺序），不锁实现细节：修 1 之后宿主必是本轮那条，
 * 修 2 之后"找不到本轮宿主"只允许新建（绝不触碰已收尾的上一轮）。
 */
import { describe, expect, it, vi, beforeEach, afterEach } from 'vitest'
import type { ChatMessage, MessagePart, ToolPart, AiRunCurrentEntry } from '@/types/ai'
import { reopenRecoveredStreamPart } from '@/utils/parts'
import { compareSeq } from '@/types/sse'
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
  deleteHistory: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))

/** 与 store 同源的镜像键（`mirrorStorageKey`；身份模式下带 `tenant:user` 指纹）。 */
const SESSION = 's-r2'

interface MirrorFixture {
  messages: Array<{ id: string; role: string; content: string }>
  inFlight?: boolean
  runSeq?: Record<string, number>
  lastRunId?: string | null
}

function mirrorOf(sessionId = SESSION): MirrorFixture | null {
  const raw = sessionStorage.getItem(mirrorStorageKey(sessionId))
  return raw ? (JSON.parse(raw) as MirrorFixture) : null
}

function textMessage(
  id: string,
  role: ChatMessage['role'],
  text: string,
  extra: Record<string, unknown> = {}
): Record<string, unknown> {
  return {
    id,
    role,
    content: text,
    parts: [{ kind: 'text', seg: 0, text, streaming: false }],
    reasoning: '',
    toolRuns: [],
    pendingCall: null,
    streaming: false,
    done: true,
    ...extra
  }
}

function assistantFixture(parts: MessagePart[], extra: Partial<ChatMessage> = {}): ChatMessage {
  return {
    id: 'a-fixture',
    role: 'assistant',
    content: '',
    parts,
    reasoning: '',
    toolRuns: [],
    pendingCall: null,
    streaming: true,
    done: false,
    ...extra
  }
}

function snapshotOf(overrides: Record<string, unknown> = {}) {
  return {
    found: true,
    runId: 'run-2',
    snapshotStatus: 'RUNNING',
    pendingEntries: [],
    unresolvedExternal: [],
    awaitingExternal: false,
    archiveMaxSeq: '5',
    ...overrides
  }
}

/** 静微任务队列：pinia 的 `$subscribe`（flush: pre）在微任务里跑，断言前必须让它落地。 */
function flush(): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, 0))
}

/**
 * 每例一个全新的 store（同 `rg-round-restore-stop` 体例）：`resetModules` 之后的 store 模块与
 * 静态 import 的 pinia 属于不同图，故在 reset 后的图里重建 pinia，并显式把轮次级状态归初值。
 */
async function freshStore() {
  vi.resetModules()
  const pinia = await import('pinia')
  pinia.setActivePinia(pinia.createPinia())
  const mod = await import('@/stores/ai')
  const store = mod.useAiStore()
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

/** 第 2 轮在途：重放两帧（start + delta），连接保持挂着（不触发轮次复位）。 */
function replaySecondRound(text: string): void {
  api.reattachRun.mockImplementation(
    (runId: string, handlers: { onFrame: (incoming: unknown) => void }) => {
      handlers.onFrame({ type: 'start', runId, sessionId: SESSION, seq: '1' })
      handlers.onFrame({ type: 'delta', runId, text, seq: '2' })
      return new Promise(() => {})
    }
  )
}

/** 后端历史：老会话两轮，第 2 轮只落了用户消息（开轮即写 ChatMemory，实证口径）。 */
function twoRoundsHistory() {
  return {
    sessionId: SESSION,
    count: 3,
    messages: [
      { type: 'USER', text: '第一问' },
      { type: 'ASSISTANT', text: '第一答' },
      { type: 'USER', text: '第二问' }
    ]
  }
}

beforeEach(() => {
  sessionStorage.clear()
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.health.mockResolvedValue({ available: true, code: 'OK', model: 'm', baseUrl: 'b' })
  api.history.mockResolvedValue({ sessionId: SESSION, count: 0, messages: [] })
  api.feedbackSubmit.mockResolvedValue({ saved: true })
  api.cancel.mockResolvedValue({ cancelled: true, alreadyCancelled: false })
  api.deleteHistory.mockResolvedValue({})
  api.runsCurrent.mockResolvedValue({
    found: false,
    runId: null,
    snapshotStatus: null,
    pendingEntries: [],
    unresolvedExternal: [],
    awaitingExternal: false,
    archiveMaxSeq: '0'
  })
  installIdentityFixture()
})

afterEach(() => {
  vi.useRealTimers()
  vi.restoreAllMocks()
})

describe('R2 修 1：启动期不得用空态覆盖持久化镜像', () => {
  it('historyLoaded 之前的空 state 变更（如 ensureTabOwnership 写 tabOwnership）不落盘空镜像', async () => {
    const store = await freshStore()
    store.sessionId = SESSION
    sessionStorage.setItem(
      mirrorStorageKey(SESSION),
      JSON.stringify({
        v: 2,
        savedAt: 1,
        lastRunId: 'run-2',
        inFlight: true,
        runSeq: { 'run-2': '6' },
        messages: [
          textMessage('u-2', 'user', '第二问'),
          textMessage('a-2', 'assistant', '第二答写到一半', {
            streaming: true,
            done: false,
            parts: [{ kind: 'text', seg: 0, text: '第二答写到一半', streaming: true }]
          })
        ]
      })
    )

    // 真机 onMounted 次序：startMirror() → ensureTabOwnership()（state 变更）→ loadHistory()
    store.startMirror()
    store.tabOwnership = 'owner'
    await flush()

    const mirror = mirrorOf()
    expect(mirror?.messages.map((message) => message.id)).toEqual(['u-2', 'a-2'])
    expect(mirror?.inFlight).toBe(true)
    expect(mirror?.lastRunId).toBe('run-2')
  }, 20_000)

  it('镜像被保住之后，loadHistory 的 G3 合并拿得到在途轮（readMirror 读到非空）', async () => {
    const store = await freshStore()
    store.sessionId = SESSION
    sessionStorage.setItem(
      mirrorStorageKey(SESSION),
      JSON.stringify({
        v: 2,
        savedAt: 1,
        lastRunId: 'run-2',
        inFlight: true,
        runSeq: { 'run-2': '6' },
        messages: [
          textMessage('u-2', 'user', '第二问'),
          textMessage('a-2', 'assistant', '第二答写到一半', {
            streaming: true,
            done: false,
            parts: [{ kind: 'text', seg: 0, text: '第二答写到一半', streaming: true }]
          })
        ]
      })
    )
    api.history.mockResolvedValue(twoRoundsHistory())
    api.runsCurrent.mockResolvedValue(snapshotOf())
    replaySecondRound('第二答')

    store.startMirror()
    store.tabOwnership = 'owner'
    await flush()
    await store.loadHistory()
    await flush()

    // 两轮俱在、顺序正确，镜像那条被续写（无新气泡）
    expect(store.messages.map((message) => `${message.role}:${message.content}`)).toEqual([
      'user:第一问',
      'assistant:第一答',
      'user:第二问',
      'assistant:第二答'
    ])
  })
})

describe('R2 修 2：在途轮的宿主只认本轮，绝不回落上一轮', () => {
  it('无镜像且空宿主、archiveMaxSeq>0 时从 lastSeq=0 全量重放，正文完整且不重复', async () => {
    const store = await freshStore()
    store.sessionId = SESSION
    // 空宿主现场：历史只有前一轮 + 本轮 USER（流中转录不落 assistant 正文），镜像无 runSeq/appliedSeq。
    api.history.mockResolvedValue(twoRoundsHistory())
    api.runsCurrent.mockResolvedValue(snapshotOf({ archiveMaxSeq: '5' }))
    api.reattachRun.mockImplementation(
      (runId: string, handlers: { onFrame: (incoming: unknown) => void }, options?: { lastSeq?: string }) => {
        // 服务端差量桩：只有 lastSeq=0 才补全量；若错误地拿 archiveMaxSeq=5 作锚点，只补尾部。
        if (options?.lastSeq === '0') {
          handlers.onFrame({ type: 'start', runId, sessionId: SESSION, seq: '1' })
          handlers.onFrame({ type: 'delta', runId, text: '前半段。', seq: '2' })
          handlers.onFrame({ type: 'delta', runId, text: '后半段。', seq: '3' })
        } else {
          handlers.onFrame({ type: 'delta', runId, text: '后半段。', seq: '6' })
        }
        return new Promise(() => {})
      }
    )

    await store.loadHistory()
    await flush()

    expect(api.reattachRun.mock.calls[0]?.[2]).toMatchObject({ lastSeq: '0' })
    const assistants = store.messages.filter((message) => message.role === 'assistant')
    const current = assistants.at(-1)
    expect(current?.content).toBe('前半段。后半段。')
    expect(current?.content.match(/前半段。/g)).toHaveLength(1)
  })

  it('空镜像 + 旧轮回答 + 服务器 pending：从 0 恢复当前轮完整正文，旧轮不变、工具不重复', async () => {
    const store = await freshStore()
    store.sessionId = SESSION
    store.tabOwnership = 'owner'
    const oldUser = textMessage('u-old', 'user', '旧轮提问') as unknown as ChatMessage
    const oldAnswer = assistantFixture(
      [{ kind: 'text', seg: 0, text: '旧轮回答', streaming: false }],
      { id: 'a-old', content: '旧轮回答', runId: 'run-old', streaming: false, done: true }
    )
    const currentUser = textMessage('u-2', 'user', '新轮提问') as unknown as ChatMessage
    store.messages = [oldUser, oldAnswer, currentUser]
    const pending: AiRunCurrentEntry[] = [{
      toolCallId: 'tc-pending',
      entryStatus: 'PENDING',
      kind: 'CONFIRM',
      name: 'start_export',
      arguments: '{}',
      req: true
    }]
    api.runsCurrent.mockResolvedValue(snapshotOf({
      snapshotStatus: 'SUSPENDED',
      pendingEntries: pending,
      awaitingExternal: true,
      archiveMaxSeq: '5'
    }))
    api.reattachRun.mockImplementation(
      (runId: string, handlers: { onFrame: (incoming: unknown) => void }, options?: { lastSeq?: string }) => {
        if (options?.lastSeq === '0') {
          handlers.onFrame({ type: 'start', runId, sessionId: SESSION, seq: '1' })
          handlers.onFrame({ type: 'delta', runId, text: '新轮完整正文。', seq: '2', messageId: 'assistant-run-2' })
        } else {
          handlers.onFrame({ type: 'delta', runId, text: '正文。', seq: '6', messageId: 'assistant-run-2' })
        }
        return new Promise(() => {})
      }
    )

    await store.restoreSuspendedSnapshot(() => true)
    await flush()

    expect(api.reattachRun.mock.calls[0]?.[2]).toMatchObject({ lastSeq: '0' })
    // 旧轮回答原样保留（内容、runId、工具段都不得被当前轮改写）
    expect(oldAnswer.content).toBe('旧轮回答')
    expect(oldAnswer.runId).toBe('run-old')
    expect(oldAnswer.parts).toHaveLength(1)
    // 当前轮使用独立宿主，正文完整且不重复
    const currentAssistants = store.messages.filter((message) => message.role === 'assistant'
      && message.runId === 'run-2')
    expect(currentAssistants).toHaveLength(1)
    expect(currentAssistants[0]?.content).toBe('新轮完整正文。')
    expect(currentAssistants[0]?.content.match(/新轮完整正文。/g)).toHaveLength(1)
    // 待决卡只物化一次，工具不重复
    const pendingParts = store.messages.flatMap((message) => message.parts)
      .filter((part) => part.kind === 'tool' && part.toolCallId === 'tc-pending')
    expect(pendingParts).toHaveLength(1)
  })

  it('镜像被清空（老实现现场）时第 2 轮刷新：第 1 轮回答不被覆盖、回答排在第二问之后', async () => {
    const store = await freshStore()
    store.sessionId = SESSION
    // 报实现场：启动期空写把镜像清成空 / 读不到镜像
    api.history.mockResolvedValue(twoRoundsHistory())
    api.runsCurrent.mockResolvedValue(snapshotOf())
    replaySecondRound('第二答')

    await store.loadHistory()
    await flush()

    expect(store.messages.map((message) => `${message.role}:${message.content}`)).toEqual([
      'user:第一问',
      'assistant:第一答',
      'user:第二问',
      'assistant:第二答'
    ])
    const assistants = store.messages.filter((message) => message.role === 'assistant')
    expect(assistants).toHaveLength(2)
    expect(assistants[0]?.id).toBe('history-1') // 第 1 轮那条恒等未动
  })

  it('镜像在途但末条只有用户消息（第 2 轮刚开、助手正文尚未写出）：新起宿主，不拿上一轮顶替', async () => {
    const store = await freshStore()
    store.sessionId = SESSION
    // 真机形态：send() 一落用户气泡就写镜像（leading 立即写），此刻还没有助手消息
    sessionStorage.setItem(
      mirrorStorageKey(SESSION),
      JSON.stringify({
        v: 2,
        savedAt: 1,
        lastRunId: 'run-2',
        inFlight: true,
        runSeq: {},
        messages: [
          textMessage('u-1', 'user', '第一问'),
          textMessage('a-1', 'assistant', '第一答'),
          textMessage('u-2', 'user', '第二问')
        ]
      })
    )
    api.history.mockResolvedValue(twoRoundsHistory())
    api.runsCurrent.mockResolvedValue(snapshotOf())
    replaySecondRound('第二答')

    await store.loadHistory()
    await flush()

    expect(store.messages.map((message) => `${message.role}:${message.content}`)).toEqual([
      'user:第一问',
      'assistant:第一答',
      'user:第二问',
      'assistant:第二答'
    ])
    // 上一轮的宿主体必须原样保留（未被清段、未被重放覆盖）
    expect(store.messages[1]?.id).toBe('history-1')
    expect(store.messages[1]?.parts.some((part) => part.kind === 'text' && part.text === '第一答')).toBe(true)
  })

  it('历史整体为空但镜像有在途轮（后端重启/TTL 过期）：仍续写镜像那条，不新起重复气泡', async () => {
    const store = await freshStore()
    store.sessionId = SESSION
    sessionStorage.setItem(
      mirrorStorageKey(SESSION),
      JSON.stringify({
        v: 2,
        savedAt: 1,
        lastRunId: 'run-2',
        inFlight: true,
        runSeq: {},
        messages: [
          textMessage('u-2', 'user', '第二问'),
          textMessage('a-2', 'assistant', '写到一半', {
            streaming: true,
            done: false,
            parts: [{ kind: 'text', seg: 0, text: '写到一半', streaming: true }]
          })
        ]
      })
    )
    api.history.mockResolvedValue({ sessionId: SESSION, count: 0, messages: [] })
    api.runsCurrent.mockResolvedValue(snapshotOf())
    replaySecondRound('第二答')

    await store.loadHistory()
    await flush()

    expect(store.messages.map((message) => `${message.role}:${message.content}`)).toEqual([
      'user:第二问',
      'assistant:第二答'
    ])
    expect(store.messages[1]?.id).toBe('a-2')
  })
})

describe('C-185 #12：思考中刷新后续写同一张思考卡', () => {
  it('镜像思考段归一为非流式后，宿主恢复为在流时续写同一段（只有一张思考卡）', async () => {
    const store = await freshStore()
    store.sessionId = SESSION
    sessionStorage.setItem(
      mirrorStorageKey(SESSION),
      JSON.stringify({
        v: 2,
        savedAt: 2000,
        lastRunId: 'run-2',
        inFlight: true,
        runSeq: {'run-2': '6'},
        messages: [
          textMessage('u-2', 'user', '第二问', {runId: 'run-2'}),
          {
            id: 'a-2',
            role: 'assistant',
            runId: 'run-2',
            content: '',
            parts: [{
              kind: 'reasoning',
              seg: 0,
              text: '刷新前思考',
              streaming: true,
              startedAt: 1000,
              lastFrameAt: 2000,
              seq: '3'
            }],
            reasoning: '刷新前思考',
            toolRuns: [],
            pendingCall: null,
            streaming: true,
            done: false
          }
        ]
      })
    )
    api.history.mockResolvedValue(twoRoundsHistory())
    api.runsCurrent.mockResolvedValue(snapshotOf())
    api.reattachRun.mockImplementation(
      (runId: string, handlers: { onFrame: (incoming: unknown) => void }) => {
        handlers.onFrame({type: 'start', runId, sessionId: SESSION, seq: '7', atMs: 2500})
        handlers.onFrame({
          type: 'delta', runId, kind: 'reasoning', text: '继续想', atMs: 3000, seq: '8'
        })
        return new Promise(() => {})
      }
    )

    await store.loadHistory()
    await flush()

    const assistant = [...store.messages].reverse().find((message) => message.role === 'assistant')
    const reasoningParts = assistant?.parts.filter((part) => part.kind === 'reasoning') ?? []
    expect(reasoningParts).toHaveLength(1)
    expect(reasoningParts[0]).toMatchObject({
      kind: 'reasoning',
      seg: 0,
      seq: '3',
      startedAt: 1000,
      text: '刷新前思考继续想',
      streaming: true
    })
  }, 20_000)

  it('已有 endedAt 的思考段不重开：旧段保持封口，续写另起新段', async () => {
    const store = await freshStore()
    store.sessionId = SESSION
    sessionStorage.setItem(
      mirrorStorageKey(SESSION),
      JSON.stringify({
        v: 2,
        savedAt: 2000,
        lastRunId: 'run-2',
        inFlight: true,
        runSeq: {'run-2': '6'},
        messages: [
          textMessage('u-2', 'user', '第二问', {runId: 'run-2'}),
          {
            id: 'a-2',
            role: 'assistant',
            runId: 'run-2',
            content: '',
            parts: [{
              kind: 'reasoning',
              seg: 0,
              text: '刷新前思考',
              streaming: true,
              startedAt: 1000,
              lastFrameAt: 2000,
              endedAt: 2500,
              seq: '3'
            }],
            reasoning: '刷新前思考',
            toolRuns: [],
            pendingCall: null,
            streaming: true,
            done: false
          }
        ]
      })
    )
    api.history.mockResolvedValue(twoRoundsHistory())
    api.runsCurrent.mockResolvedValue(snapshotOf())
    api.reattachRun.mockImplementation(
      (runId: string, handlers: { onFrame: (incoming: unknown) => void }) => {
        handlers.onFrame({type: 'start', runId, sessionId: SESSION, seq: '7', atMs: 2500})
        handlers.onFrame({
          type: 'delta', runId, kind: 'reasoning', text: '继续想', atMs: 3000, seq: '8'
        })
        return new Promise(() => {})
      }
    )

    await store.loadHistory()
    await flush()

    const assistant = [...store.messages].reverse().find((message) => message.role === 'assistant')
    const reasoningParts = assistant?.parts.filter((part) => part.kind === 'reasoning') ?? []
    expect(reasoningParts).toHaveLength(2)
    expect(reasoningParts[0]).toMatchObject({
      text: '刷新前思考',
      streaming: false,
      endedAt: 2500
    })
    expect(reasoningParts[1]).toMatchObject({text: '继续想', streaming: true})
  }, 20_000)

  it('末尾是工具段时不跨越业务边界：旧思考段不重开，续写排在工具段之后', async () => {
    const store = await freshStore()
    store.sessionId = SESSION
    sessionStorage.setItem(
      mirrorStorageKey(SESSION),
      JSON.stringify({
        v: 2,
        savedAt: 2000,
        lastRunId: 'run-2',
        inFlight: true,
        runSeq: {'run-2': '6'},
        messages: [
          textMessage('u-2', 'user', '第二问', {runId: 'run-2'}),
          {
            id: 'a-2',
            role: 'assistant',
            runId: 'run-2',
            content: '',
            parts: [
              {
                kind: 'reasoning',
                seg: 0,
                text: '刷新前思考',
                streaming: true,
                startedAt: 1000,
                lastFrameAt: 2000,
                seq: '3'
              },
              {
                kind: 'tool',
                seg: 1,
                toolCallId: 'tc-c185',
                name: 'start_export',
                kind2: 'CONFIRM',
                status: 'pending',
                args: '{}',
                requiresAction: true
              }
            ],
            reasoning: '刷新前思考',
            toolRuns: [],
            pendingCall: null,
            streaming: true,
            done: false
          }
        ]
      })
    )
    api.history.mockResolvedValue(twoRoundsHistory())
    api.runsCurrent.mockResolvedValue(snapshotOf())
    api.reattachRun.mockImplementation(
      (runId: string, handlers: { onFrame: (incoming: unknown) => void }) => {
        handlers.onFrame({type: 'start', runId, sessionId: SESSION, seq: '7', atMs: 2500})
        handlers.onFrame({
          type: 'delta', runId, kind: 'reasoning', text: '继续想', atMs: 3000, seq: '8'
        })
        return new Promise(() => {})
      }
    )

    await store.loadHistory()
    await flush()

    const assistant = [...store.messages].reverse().find((message) => message.role === 'assistant')
    const reasoningParts = assistant?.parts.filter((part) => part.kind === 'reasoning') ?? []
    expect(reasoningParts).toHaveLength(2)
    expect(reasoningParts[0]).toMatchObject({text: '刷新前思考', streaming: false})
    expect(assistant?.parts.map((part) => part.kind)).toEqual(['reasoning', 'tool', 'reasoning'])
  }, 20_000)

  it('末尾是正文段时同样续写同一段（不新起第二段正文）', async () => {
    const store = await freshStore()
    store.sessionId = SESSION
    sessionStorage.setItem(
      mirrorStorageKey(SESSION),
      JSON.stringify({
        v: 2,
        savedAt: 2000,
        lastRunId: 'run-2',
        inFlight: true,
        runSeq: {'run-2': '6'},
        messages: [
          textMessage('u-2', 'user', '第二问', {runId: 'run-2'}),
          {
            id: 'a-2',
            role: 'assistant',
            runId: 'run-2',
            content: '刷新前正文',
            parts: [{
              kind: 'text',
              seg: 0,
              text: '刷新前正文',
              streaming: true,
              seq: '3'
            }],
            reasoning: '',
            toolRuns: [],
            pendingCall: null,
            streaming: true,
            done: false
          }
        ]
      })
    )
    api.history.mockResolvedValue(twoRoundsHistory())
    api.runsCurrent.mockResolvedValue(snapshotOf())
    api.reattachRun.mockImplementation(
      (runId: string, handlers: { onFrame: (incoming: unknown) => void }) => {
        handlers.onFrame({type: 'start', runId, sessionId: SESSION, seq: '7', atMs: 2500})
        handlers.onFrame({type: 'delta', runId, text: '继续写', atMs: 3000, seq: '8'})
        return new Promise(() => {})
      }
    )

    await store.loadHistory()
    await flush()

    const assistant = [...store.messages].reverse().find((message) => message.role === 'assistant')
    const textParts = assistant?.parts.filter((part) => part.kind === 'text') ?? []
    expect(textParts).toHaveLength(1)
    expect(textParts[0]).toMatchObject({seg: 0, seq: '3', text: '刷新前正文继续写', streaming: true})
  }, 20_000)

  it('非在途消息保持现状：streaming=false 或 done=true 都不重开末尾段', () => {
    const parts = (): MessagePart[] => [{
      kind: 'reasoning',
      seg: 0,
      text: '已收尾',
      streaming: false,
      startedAt: 1000,
      endedAt: 2000
    }]

    const idle = assistantFixture(parts(), {streaming: false, done: true})
    reopenRecoveredStreamPart(idle)
    expect(idle.parts[0]).toMatchObject({streaming: false, endedAt: 2000})

    const done = assistantFixture(parts(), {streaming: true, done: true})
    reopenRecoveredStreamPart(done)
    expect(done.parts[0]).toMatchObject({streaming: false, endedAt: 2000})

    // 空段数组保持空且不抛错（末尾段不存在的语义）。
    const empty = assistantFixture([])
    reopenRecoveredStreamPart(empty)
    expect(empty.parts).toEqual([])
  })

  it('重开是幂等的：只改 streaming，seg/seq/计时锚与文本全部保留', () => {
    const message = assistantFixture([{
      kind: 'reasoning',
      seg: 0,
      text: '刷新前思考',
      streaming: false,
      startedAt: 1000,
      lastFrameAt: 2000,
      lastFrameLocalAt: 1900,
      seq: '3'
    }])

    reopenRecoveredStreamPart(message)
    reopenRecoveredStreamPart(message)

    expect(message.parts[0]).toEqual({
      kind: 'reasoning',
      seg: 0,
      text: '刷新前思考',
      streaming: true,
      startedAt: 1000,
      lastFrameAt: 2000,
      lastFrameLocalAt: 1900,
      seq: '3'
    })
  })

  it('resumeSnapshotStream 并入已有连接时重开宿主末尾思考段（不另起新段）', async () => {
    const store = await freshStore()
    store.sessionId = SESSION
    store.tabOwnership = 'owner'
    const user: ChatMessage = {
      id: 'u-2',
      role: 'user',
      content: '第二问',
      parts: [{kind: 'text', seg: 0, text: '第二问', streaming: false}],
      reasoning: '',
      toolRuns: [],
      pendingCall: null,
      streaming: false,
      done: true,
      runId: 'run-2'
    }
    store.messages = [user]
    api.reattachRun.mockImplementation(() => new Promise(() => {}))

    // 另一恢复入口先建立这条 run 的活连接；随后的续收只能并入，不得另开连接。
    void store.reattachActive('run-2')
    expect(store.activeStreamRunId).toBe('run-2')

    const host = assistantFixture([{
      kind: 'reasoning',
      seg: 0,
      text: '刷新前思考',
      streaming: false,
      startedAt: 1000,
      lastFrameAt: 2000,
      seq: '3'
    }], {id: 'a-2', runId: 'run-2', streaming: false, done: false})
    store.messages.push(host)

    await store.resumeSnapshotStream('run-2', '6', 'a-2')

    expect(api.reattachRun).toHaveBeenCalledTimes(1)
    const reasoningParts = host.parts.filter((part) => part.kind === 'reasoning')
    expect(reasoningParts).toHaveLength(1)
    expect(reasoningParts[0]).toMatchObject({
      seg: 0,
      seq: '3',
      text: '刷新前思考',
      streaming: true
    })
    expect(host.streaming).toBe(true)
    expect(host.done).toBe(false)
  })

  it('reattachActive 直接接管（无 loadHistory/restoreInFlightRound 前置）时重开宿主末尾思考段', async () => {
    const store = await freshStore()
    store.sessionId = SESSION
    store.tabOwnership = 'owner'
    const host = assistantFixture([{
      kind: 'reasoning',
      seg: 0,
      text: '刷新前思考',
      streaming: false,
      startedAt: 1000,
      lastFrameAt: 2000,
      seq: '3'
    }], {id: 'a-2', runId: 'run-2', streaming: false, done: false})
    store.messages = [host]
    api.reattachRun.mockImplementation(
      (runId: string, handlers: { onFrame: (incoming: unknown) => void }) => {
        handlers.onFrame({type: 'start', runId, sessionId: SESSION, seq: '7', atMs: 2500})
        handlers.onFrame({
          type: 'delta', runId, kind: 'reasoning', text: '继续想', atMs: 3000, seq: '8'
        })
        return new Promise(() => {})
      }
    )

    void store.reattachActive('run-2', {hostMessageId: 'a-2', lastSeq: '6'})
    await flush()

    const reasoningParts = host.parts.filter((part) => part.kind === 'reasoning')
    expect(reasoningParts).toHaveLength(1)
    expect(reasoningParts[0]).toMatchObject({
      seg: 0,
      seq: '3',
      text: '刷新前思考继续想',
      streaming: true
    })
    expect(host.streaming).toBe(true)
    expect(host.done).toBe(false)
  })
})

/**
 * C193-2 窄方案：重放锚点 = 已应用 ∪ 持久历史完整物化。
 *
 * <p>现场：镜像 `runSeq=66`，但历史转录已在挂起写点整批落盘（`reasoning seq=3` 完整 536 字符 +
 * `tool seq=68`，工具段带持久 `entryId`）。旧实现以 66 重放，`delta(seq=67, 265 字符)` 到达时宿主
 * 末尾是工具段，`openStreamPart` 只续写末尾段 ⇒ 同一段思考被拆成第二张卡（536 + 265）。
 * 新实现把锚点抬到持久物化边界 68：delta 67 不再重放；合法的新段仍由 `message_start seq=90` 开启。
 *
 * <p>边界：`restoreInFlightRound` 不改（无快照补卡，宿主末尾仍是文本段时走既有续写口径），
 * 持久物化抬高只在 `resumeSnapshotStream` 生效；降级 / 截断 / 恢复缺口任一为真时保持原锚点。
 */
describe('C193-2：重放锚点 = 已应用 ∪ 持久历史完整物化', () => {
  /** 历史条目 [1] 的形态：完整 536 字符思考段 + seq=68 的持久工具段（同 `entryId`）。 */
  const PERSISTED_REASONING = '持久思考'.repeat(134)
  const REPLAY_TAIL = '重放尾巴'.repeat(67).slice(0, 265)

  function persistedHost(
    messageExtra: Partial<ChatMessage> = {},
    toolExtra: Partial<ToolPart> = {}
  ): ChatMessage {
    return assistantFixture([
      {
        kind: 'reasoning',
        seg: 0,
        text: PERSISTED_REASONING,
        streaming: false,
        seq: '3',
        entryId: 'run-2:assistant:call_1'
      },
      {
        kind: 'tool',
        seg: 1,
        toolCallId: 'call_1',
        name: 'create_task',
        kind2: 'CONFIRM',
        status: 'pending',
        args: '{}',
        requiresAction: true,
        seq: '68',
        entryId: 'run-2:assistant:call_1',
        ...toolExtra
      }
    ], {id: 'a-2', runId: 'run-2', streaming: true, done: false, ...messageExtra})
  }

  /** 服务端差量回放契约：只投 `seq > lastSeq` 的帧（与 SseChatEmitter 同口径）。 */
  function replayOnlyNewer(frames: Array<Record<string, unknown>>): void {
    api.reattachRun.mockImplementation(
      (runId: string, handlers: { onFrame: (incoming: unknown) => void },
        options?: { lastSeq?: string }) => {
        const anchor = options?.lastSeq ?? '0'
        for (const frame of frames) {
          if (compareSeq(String(frame.seq), anchor) > 0) {
            handlers.onFrame({...frame, runId, messageId: 'assistant-run-2'})
          }
        }
        return new Promise(() => {})
      }
    )
  }

  async function resumeWith(host: ChatMessage, anchor = '66'): Promise<{
    store: Awaited<ReturnType<typeof freshStore>>
    lastSeq: string | undefined
  }> {
    const store = await freshStore()
    store.sessionId = SESSION
    store.tabOwnership = 'owner'
    store.messages = [host]
    void store.resumeSnapshotStream('run-2', anchor, 'a-2')
    await flush()
    const options = api.reattachRun.mock.calls[0]?.[2] as {lastSeq?: string} | undefined
    return {store, lastSeq: options?.lastSeq}
  }

  it('重放锚点抬到持久工具段 seq：delta 67 不在 seq>lastSeq 里，思考卡唯一 536 字符', async () => {
    const host = persistedHost()
    replayOnlyNewer([
      {type: 'delta', kind: 'reasoning', text: REPLAY_TAIL, seq: '67', atMs: 3000}
    ])

    const {store, lastSeq} = await resumeWith(host)

    expect(lastSeq).toBe('68')
    // 连接建立不预写 runSeq：锚点只体现在本次请求参数上，等真实正数帧才记入本端台账。
    expect(store.runSeq['run-2']).toBeUndefined()
    const reasoningParts = host.parts.filter((part) => part.kind === 'reasoning')
    expect(reasoningParts).toHaveLength(1)
    expect(reasoningParts[0].text).toHaveLength(536)
    expect(reasoningParts[0]).toMatchObject({kind: 'reasoning', seq: '3', text: PERSISTED_REASONING})
    expect(host.parts.map((part) => part.kind)).toEqual(['reasoning', 'tool'])
  }, 20_000)

  it('0 锚点遇当前轮持久物化工具段：仍抬到 seq 68，段前正文与工具不重复', async () => {
    const host = persistedHost()
    replayOnlyNewer([
      {type: 'delta', kind: 'reasoning', text: REPLAY_TAIL, seq: '67', atMs: 3000}
    ])

    const {store, lastSeq} = await resumeWith(host, '0')

    expect(lastSeq).toBe('68')
    expect(store.runSeq['run-2']).toBeUndefined()
    const reasoningParts = host.parts.filter((part) => part.kind === 'reasoning')
    expect(reasoningParts).toHaveLength(1)
    expect(reasoningParts[0].text).toHaveLength(536)
    expect(reasoningParts[0].text).toBe(PERSISTED_REASONING)
    const toolParts = host.parts.filter((part) => part.kind === 'tool')
    expect(toolParts).toHaveLength(1)
    expect(toolParts[0]).toMatchObject({toolCallId: 'call_1', seq: '68', entryId: 'run-2:assistant:call_1'})
  }, 20_000)

  it('持久物化守卫：无 entryId / 降级 / 截断 / 缺口任一为真时保持原 lastSeq', async () => {
    const variants: Array<{name: string; message?: Partial<ChatMessage>; tool?: Partial<ToolPart>}> = [
      {name: '无 entryId', tool: {entryId: undefined}},
      {name: 'transcriptDegraded', message: {transcriptDegraded: true}},
      {name: 'truncated', message: {truncated: true}},
      {name: 'recoveryGap', message: {recoveryGap: true}}
    ]
    for (const variant of variants) {
      api.reattachRun.mockReset()
      replayOnlyNewer([])
      const {lastSeq} = await resumeWith(persistedHost(variant.message ?? {}, variant.tool ?? {}))
      expect(lastSeq, variant.name).toBe('66')
    }
  }, 30_000)

  it('合法 message_start seq 90 仍开第二段思考（锚点只挡已物化的重放尾巴）', async () => {
    const host = persistedHost()
    replayOnlyNewer([
      {type: 'message_start', kind: 'reasoning', seq: '90', atMs: 4000},
      {type: 'delta', kind: 'reasoning', text: '第二段思考', seq: '91', atMs: 4100}
    ])

    const {lastSeq} = await resumeWith(host)

    expect(lastSeq).toBe('68')
    const reasoningParts = host.parts.filter((part) => part.kind === 'reasoning')
    expect(reasoningParts).toHaveLength(2)
    expect(reasoningParts[0]).toMatchObject({seq: '3', text: PERSISTED_REASONING})
    expect(reasoningParts[1]).toMatchObject({text: '第二段思考'})
  }, 20_000)
})
