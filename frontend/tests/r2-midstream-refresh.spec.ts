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
import type { ChatMessage, MessagePart, ToolPart, AiRunCurrentEntry, UiSnapshotView } from '@/types/ai'
import { reopenRecoveredStreamPart } from '@/utils/parts'
import { compareSeq } from '@/types/sse'
import { mirrorStorageKey } from '@/utils/ai-identity'
import { installIdentityFixture } from './ai-identity-fixture'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  uiSnapshot: vi.fn(),
  reissueFrontendToolRequests: vi.fn(),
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
    coveredSeq: '5',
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
  api.reissueFrontendToolRequests.mockResolvedValue({reissued: []})
  api.reattachRun.mockImplementation(() => new Promise(() => {}))
  api.uiSnapshot.mockRejectedValue(new Error('snapshot unavailable'))
  api.runsCurrent.mockResolvedValue({
    found: false,
    runId: null,
    snapshotStatus: null,
    pendingEntries: [],
    unresolvedExternal: [],
    awaitingExternal: false,
    coveredSeq: null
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
            runId: 'run-2',
            streaming: true,
            done: false,
            parts: [{ kind: 'text', seg: 0, seq: '2', text: '第二答写到一半', streaming: true }]
          })
        ]
      })
    )
    api.history.mockResolvedValue(twoRoundsHistory())
    api.runsCurrent.mockResolvedValue(snapshotOf())
    // 现行协议：在途轮正文由权威快照恢复（coveredSeq 之后才走 live），不再靠 0 锚点重放。
    api.uiSnapshot.mockResolvedValue({
      runId: 'run-2',
      sessionId: SESSION,
      runEpoch: '1',
      snapshotVersion: '1',
      coveredSeq: '3',
      status: 'RUNNING',
      parts: [{kind: 'text', text: '第二答', seq: '3'}],
      pending: [],
      terminal: null
    })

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
  it('无镜像且空宿主：正文由快照整体恢复，锚点为 coveredSeq，完整且不重复', async () => {
    const store = await freshStore()
    store.sessionId = SESSION
    // 空宿主现场：历史只有前一轮 + 本轮 USER（流中转录不落 assistant 正文），镜像无 runSeq/appliedSeq。
    api.history.mockResolvedValue(twoRoundsHistory())
    api.runsCurrent.mockResolvedValue(snapshotOf({ coveredSeq: '5' }))
    api.uiSnapshot.mockResolvedValue({
      runId: 'run-2',
      sessionId: SESSION,
      runEpoch: '1',
      snapshotVersion: '1',
      coveredSeq: '5',
      status: 'RUNNING',
      parts: [{kind: 'text', text: '前半段。后半段。', seq: '3'}],
      pending: [],
      terminal: null
    })
    api.reattachRun.mockImplementation(() => new Promise(() => {}))

    await store.loadHistory()
    await flush()

    expect(api.reattachRun.mock.calls[0]?.[2]).toMatchObject({ lastSeq: '5' })
    const assistants = store.messages.filter((message) => message.role === 'assistant')
    const current = assistants.at(-1)
    expect(current?.content).toBe('前半段。后半段。')
    expect(current?.content.match(/前半段。/g)).toHaveLength(1)
  })

  it('空镜像 + 旧轮回答 + 服务器 pending：快照恢复当前轮完整正文，旧轮不变、工具不重复', async () => {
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
      coveredSeq: '5'
    }))
    api.uiSnapshot.mockResolvedValue({
      runId: 'run-2',
      sessionId: SESSION,
      runEpoch: '1',
      snapshotVersion: '1',
      coveredSeq: '5',
      status: 'SUSPENDED',
      parts: [
        {kind: 'text', text: '新轮完整正文。', seq: '2'},
        {
          kind: 'tool', toolCallId: 'tc-pending', seq: '5',
          tool: {name: 'start_export', kind: 'CONFIRM', args: '{}', status: 'PENDING', executed: false, result: null}
        }
      ],
      pending: [{
        batchIndex: 0, toolCallId: 'tc-pending', name: 'start_export', kind: 'CONFIRM',
        args: '{}', status: 'PENDING', req: true, executed: false, claimedAtMs: '0', claimedEpoch: '0'
      }],
      terminal: null
    })
    api.reattachRun.mockImplementation(() => new Promise(() => {}))

    await store.restoreSuspendedSnapshot(() => true)
    await flush()

    expect(api.reattachRun.mock.calls[0]?.[2]).toMatchObject({ lastSeq: '5' })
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
    // 现行协议：第 2 轮正文由权威快照恢复；history 只做展示，不再被当作恢复权威。
    api.uiSnapshot.mockResolvedValue({
      runId: 'run-2',
      sessionId: SESSION,
      runEpoch: '1',
      snapshotVersion: '1',
      coveredSeq: '3',
      status: 'RUNNING',
      parts: [{kind: 'text', text: '第二答', seq: '3'}],
      pending: [],
      terminal: null
    })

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
    // 现行协议：新宿主与正文都来自权威快照；镜像末条只有 user 时不再靠重放补本轮回答。
    api.uiSnapshot.mockResolvedValue({
      runId: 'run-2',
      sessionId: SESSION,
      runEpoch: '1',
      snapshotVersion: '1',
      coveredSeq: '3',
      status: 'RUNNING',
      parts: [{kind: 'text', text: '第二答', seq: '3'}],
      pending: [],
      terminal: null
    })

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
            runId: 'run-2',
            streaming: true,
            done: false,
            parts: [{ kind: 'text', seg: 0, seq: '2', text: '写到一半', streaming: true }]
          })
        ]
      })
    )
    api.history.mockResolvedValue({ sessionId: SESSION, count: 0, messages: [] })
    api.runsCurrent.mockResolvedValue(snapshotOf())
    // 现行协议：history 为空时，本轮的完整正文仍由权威快照恢复并复用镜像宿主（不新起气泡）。
    api.uiSnapshot.mockResolvedValue({
      runId: 'run-2',
      sessionId: SESSION,
      runEpoch: '1',
      snapshotVersion: '1',
      coveredSeq: '3',
      status: 'RUNNING',
      parts: [{kind: 'text', text: '第二答', seq: '3'}],
      pending: [],
      terminal: null
    })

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
    // 现行协议：快照覆盖到 2（思考段尚未物化），seq 3 的思考段作为 post-coveredSeq live 保留
    // （计时锚不被快照重写）；seq 8 的 live delta 续写同一段。
    api.uiSnapshot.mockResolvedValue({
      runId: 'run-2',
      sessionId: SESSION,
      runEpoch: '1',
      snapshotVersion: '1',
      coveredSeq: '2',
      status: 'RUNNING',
      parts: [],
      pending: [],
      terminal: null
    })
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
    // 现行协议：快照覆盖到 2（思考段未物化），seq 3 已封口思考段作为 post-coveredSeq live 保留；
    // seq 8 的 live delta 不重开已封口段，另起新段。
    api.uiSnapshot.mockResolvedValue({
      runId: 'run-2',
      sessionId: SESSION,
      runEpoch: '1',
      snapshotVersion: '1',
      coveredSeq: '2',
      status: 'RUNNING',
      parts: [],
      pending: [],
      terminal: null
    })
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
                seq: '5',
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
    // 现行协议：快照给出「思考段 + 工具段」；末尾是工具段时 live 思考另起新段（不跨业务边界）。
    api.uiSnapshot.mockResolvedValue({
      runId: 'run-2',
      sessionId: SESSION,
      runEpoch: '1',
      snapshotVersion: '1',
      coveredSeq: '5',
      status: 'SUSPENDED',
      parts: [
        {kind: 'reasoning', text: '刷新前思考', seq: '3', startedAt: 1000, lastFrameAt: 2000},
        {
          kind: 'tool', toolCallId: 'tc-c185', seq: '5',
          tool: {name: 'start_export', kind: 'CONFIRM', args: '{}', status: 'PENDING', executed: false, result: null}
        }
      ],
      pending: [{
        batchIndex: 0, toolCallId: 'tc-c185', name: 'start_export', kind: 'CONFIRM',
        args: '{}', status: 'PENDING', req: true, executed: false, claimedAtMs: '0', claimedEpoch: '0'
      }],
      terminal: null
    })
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
    // 现行协议：正文段来自权威快照；coveredSeq 之后的 live delta 续写同一段（不新起第二段）。
    api.uiSnapshot.mockResolvedValue({
      runId: 'run-2',
      sessionId: SESSION,
      runEpoch: '1',
      snapshotVersion: '1',
      coveredSeq: '5',
      status: 'RUNNING',
      parts: [{kind: 'text', text: '刷新前正文', seq: '3'}],
      pending: [],
      terminal: null
    })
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
    // 快照段使用局部展示下标（本快照 parts 下标 0）；seq 仍是帧号字符串，二者不混用。
    // 以局部序号钉定 seg=0；不再保留“待映射批”的临时说明。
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
describe('C193-2：重放锚点 = 调用方 coveredSeq（不与持久物化取大）', () => {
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

  it('重放锚点保持调用方 coveredSeq（不抬到持久物化 seq）：尾部只重放一次、不重复', async () => {
    const host = persistedHost()
    replayOnlyNewer([
      {type: 'delta', kind: 'reasoning', text: REPLAY_TAIL, seq: '67', atMs: 3000}
    ])

    const {store, lastSeq} = await resumeWith(host)

    // 现行契约：锚点只由调用方传入的 coveredSeq 决定，绝不与持久物化/已应用序号取大。
    expect(lastSeq).toBe('66')
    // 连接建立不预写 runSeq：只有真实正数帧落账才推进本端台账（本次应用了 seq 67）。
    expect(store.runSeq['run-2']).toBe('67')
    const reasoningParts = host.parts.filter((part) => part.kind === 'reasoning')
    // 旧思考段不被重复追加（仍是 536 字符）；seq 67 的尾部恰好出现一次（不丢、不重复）。
    expect(reasoningParts[0]).toMatchObject({kind: 'reasoning', seq: '3', text: PERSISTED_REASONING})
    expect(reasoningParts[0].text).toHaveLength(536)
    expect(reasoningParts.filter((part) => part.text === REPLAY_TAIL)).toHaveLength(1)
    // 工具段恰好一条、身份不被重放改写（本场景的既有保护，不因删除旧 0 锚点用例而减弱）。
    const toolParts = host.parts.filter((part) => part.kind === 'tool')
    expect(toolParts).toHaveLength(1)
    expect(toolParts[0]).toMatchObject({
      toolCallId: 'call_1',
      seq: '68',
      entryId: 'run-2:assistant:call_1'
    })
    // 尾部续写按接收序追加在工具段之后（不做乱序插入）。这是现行可观察结果，
    // 但不是唯一理想 UI 形态；如需把 67 插回工具前，应另立排序/合并设计，不得恢复锚点抬升。
    expect(host.parts.map((part) => part.kind)).toEqual(['reasoning', 'tool', 'reasoning'])
  }, 20_000)

  // 已删除：旧「0 锚点遇持久物化工具段 ⇒ 抬到 68」用例。它断言的正是现行契约禁止的
  // max(0 锚点, 物化 seq) 抬升（数据会跳过未被快照覆盖的帧），且无新的业务断言价值；
  // “锚点保持调用方 coveredSeq”由上方正例与下方持久物化守卫用例覆盖。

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

  it('合法 message_start seq 90 仍开第二段思考（锚点保持 coveredSeq）', async () => {
    const host = persistedHost()
    replayOnlyNewer([
      {type: 'message_start', kind: 'reasoning', seq: '90', atMs: 4000},
      {type: 'delta', kind: 'reasoning', text: '第二段思考', seq: '91', atMs: 4100}
    ])

    const {lastSeq} = await resumeWith(host)

    // 锚点保持调用方 coveredSeq；message_start 是显式新段边界，仍然开第二段思考。
    expect(lastSeq).toBe('66')
    const reasoningParts = host.parts.filter((part) => part.kind === 'reasoning')
    expect(reasoningParts).toHaveLength(2)
    expect(reasoningParts[0]).toMatchObject({seq: '3', text: PERSISTED_REASONING})
    expect(reasoningParts[1]).toMatchObject({text: '第二段思考'})
  }, 20_000)
})

/**
 * R2 修 3：权威快照 + post-coveredSeq live 段。快照只覆盖到 `coveredSeq`，
 * 该点之后本地已收到的 live 段必须按序保留；无法证明的顺序/身份一律失败关闭。
 */
describe('R2 修 3：coveredSeq 内整体替换，之后保留 live 增量（失败关闭）', () => {
  const RUN = 'run-2'

  function viewOf(parts: Array<Record<string, unknown>>, overrides: Record<string, unknown> = {}): UiSnapshotView {
    return {
      runId: RUN,
      sessionId: SESSION,
      runEpoch: '3',
      snapshotVersion: '9',
      coveredSeq: '5',
      status: 'RUNNING',
      parts,
      pending: [],
      terminal: null,
      ...overrides
    } as unknown as UiSnapshotView
  }

  async function restoreWith(view: UiSnapshotView, host: ChatMessage) {
    const store = await freshStore()
    store.sessionId = SESSION
    store.historyLoaded = true
    store.messages = [host]
    store.activeRunId = RUN
    api.uiSnapshot.mockResolvedValue(view)
    const ok = await store.restoreRunFromSnapshot(RUN, host.id)
    return {store, ok}
  }

  function liveHost(parts: MessagePart[]): ChatMessage {
    return assistantFixture(parts, {id: 'a-live-3', runId: RUN})
  }

  it('coveredSeq 内旧段被权威替换，coveredSeq 之后的 live 正文按十进制序号保留', async () => {
    const host = liveHost([
      {kind: 'text', seg: 0, text: '旧段（已被快照覆盖）', seq: '2', streaming: false},
      {kind: 'text', seg: 1, text: 'live 续写', seq: '123456789012345678901', streaming: true}
    ])

    const {ok} = await restoreWith(viewOf([{kind: 'text', text: '权威正文', seq: '5'}]), host)

    expect(ok).toBe(true)
    expect(host.parts.filter((part) => part.kind === 'text').map((part) => (part as {text: string}).text))
      .toEqual(['权威正文', 'live 续写'])
  })

  it('live 工具段与快照按 toolCallId 去重：快照回执不被旧段覆盖', async () => {
    const host = liveHost([
      {
        kind: 'tool', seg: 0, toolCallId: 'tc-x', name: 'list_tasks', args: '{}',
        status: 'running', executed: false, result: null, seq: '9'
      } as unknown as MessagePart
    ])

    const {ok} = await restoreWith(viewOf([{
      kind: 'tool',
      toolCallId: 'tc-x',
      seq: '4',
      tool: {name: 'list_tasks', kind: 'BACKEND', args: '{}', executed: true, result: '已完成', status: 'succeeded', outcome: 'ok'}
    }]), host)

    expect(ok).toBe(true)
    const tools = host.parts.filter((part) => part.kind === 'tool') as Array<{toolCallId: string; result: string | null}>
    expect(tools).toHaveLength(1)
    expect(tools[0]).toMatchObject({toolCallId: 'tc-x', result: '已完成'})
  })

  it('旧段无 seq：保留原现场与连接、标缺口、reissue/reattach 零推进', async () => {
    const original: MessagePart[] = [{kind: 'text', seg: 0, text: '无序号旧段', streaming: true}]
    const host = liveHost(original)

    const {ok, store} = await restoreWith(viewOf(
      [{kind: 'text', text: '权威正文', seq: '5'}],
      {pending: [{
        batchIndex: 0, toolCallId: 'tc-nav', name: 'navigate_to', kind: 'FRONTEND',
        args: '{"page":"export"}', status: 'PENDING', req: true, executed: false, claimedAtMs: '0', claimedEpoch: '0'
      }]}
    ), host)

    expect(ok).toBe(false)
    expect(host.parts).toBe(original)
    expect(host.recoveryGap).toBe(true)
    expect(store.recoveryGap?.reason).toBe('snapshot-unavailable')
    expect(api.reissueFrontendToolRequests).not.toHaveBeenCalled()
    expect(api.reattachRun).not.toHaveBeenCalled()
  })

  it('live 段序号乱序（seq 9 → 7）：失败关闭、原引用不变、标缺口、reissue/reattach 零推进', async () => {
    const original: MessagePart[] = [
      {kind: 'text', seg: 9, text: '后到的高号段', seq: '9', streaming: true},
      {kind: 'text', seg: 7, text: '先到的低号段', seq: '7', streaming: true}
    ]
    const host = liveHost(original)

    const {ok, store} = await restoreWith(viewOf([{kind: 'text', text: '权威正文', seq: '5'}]), host)

    expect(ok).toBe(false)
    expect(host.parts).toBe(original)
    expect(host.parts.map((part) => part.seq)).toEqual(['9', '7'])
    expect(host.recoveryGap).toBe(true)
    expect(store.recoveryGap?.reason).toBe('snapshot-unavailable')
    expect(api.reissueFrontendToolRequests).not.toHaveBeenCalled()
    expect(api.reattachRun).not.toHaveBeenCalled()
  })

  it('宿主属于别的 run（run-other）：不复用/不覆盖别的 run 的卡，本轮另建宿主按快照恢复', async () => {
    const otherParts: MessagePart[] = [{kind: 'text', seg: 9, text: '别的轮的活内容', seq: '9', streaming: true}]
    const other = assistantFixture(otherParts, {id: 'a-other-run', runId: 'run-other'})

    const {ok, store} = await restoreWith(viewOf([{kind: 'text', text: '权威正文', seq: '5'}]), other)

    // 别的 run 的宿主既不被复用、也不被改写：段引用 / runId / 缺口标记全部保持原样。
    expect(other.parts).toBe(otherParts)
    expect(other.runId).toBe('run-other')
    expect(other.recoveryGap).toBeUndefined()
    // 本轮按快照恢复（续写自己的宿主），不是把快照盖到别的 run 的卡上。
    expect(ok).toBe(true)
    const host = store.messages.find((message) => message.role === 'assistant' && message.runId === RUN) ?? null
    expect(host).not.toBeNull()
    expect(host?.id).not.toBe('a-other-run')
    // 本轮只拿快照权威段：别的 run 的 live 段不得被并进来。
    expect((host?.parts ?? []).map((part) => (part as {text: string}).text)).toEqual(['权威正文'])
    expect(store.messages.some((message) => message.id === 'a-other-run')).toBe(true)
    // 续收连接只为本 run 建立（resumeSnapshotStream 是 fire-and-forget，断言前让微任务落地）。
    await flush()
    expect(api.reattachRun).toHaveBeenCalledTimes(1)
    expect(api.reattachRun.mock.calls[0]?.[0]).toBe(RUN)
    expect((api.reattachRun.mock.calls[0]?.[2] as {lastSeq?: string})?.lastSeq).toBe('5')
  })

  it('同 kind+seq 而 text 不同：失败关闭，原现场与连接零推进', async () => {
    const original: MessagePart[] = [{kind: 'text', seg: 7, text: '本地冲突文本', seq: '7', streaming: true}]
    const host = liveHost(original)

    const {ok, store} = await restoreWith(viewOf([
      {kind: 'text', text: '权威正文', seq: '5'},
      {kind: 'text', text: '快照权威文本', seq: '7'}
    ]), host)

    expect(ok).toBe(false)
    expect(host.parts).toBe(original)
    expect(host.parts.map((part) => (part as {text: string}).text)).toEqual(['本地冲突文本'])
    expect(host.recoveryGap).toBe(true)
    expect(store.recoveryGap?.reason).toBe('snapshot-unavailable')
    expect(api.reissueFrontendToolRequests).not.toHaveBeenCalled()
    expect(api.reattachRun).not.toHaveBeenCalled()
  })

  it('coveredSeq=0：seq 1 的 reasoning 保留、seq 0 的旧段丢弃，且不回退 history', async () => {
    const original: MessagePart[] = [
      {kind: 'text', seg: 0, text: '快照已覆盖的旧正文', seq: '0', streaming: false},
      {kind: 'reasoning', seg: 1, text: '在途思考', seq: '1', streaming: true}
    ]
    const host = liveHost(original)

    const {ok} = await restoreWith(viewOf(
      [{kind: 'text', text: '权威正文', seq: '0'}],
      {coveredSeq: '0'}
    ), host)

    expect(ok).toBe(true)
    expect(host.parts.map((part) => ({kind: part.kind, seq: part.seq, text: (part as {text: string}).text})))
      .toEqual([
        {kind: 'text', seq: '0', text: '权威正文'},
        {kind: 'reasoning', seq: '1', text: '在途思考'}
      ])
    expect(api.history).not.toHaveBeenCalled()
  })
})

describe('快照段映射：seq/seg、计时与 messageBoundary（coveredSeq 已覆盖）', () => {
  async function restoreWith(
    store: Awaited<ReturnType<typeof freshStore>>,
    parts: Array<Record<string, unknown>>,
    options: {coveredSeq: string; status?: string}
  ): Promise<ChatMessage> {
    store.sessionId = SESSION
    store.historyLoaded = true
    store.messages = [textMessage('u-r2-snap', 'user', '问', {runId: 'run-2'}) as never]
    api.runsCurrent.mockResolvedValue(snapshotOf({coveredSeq: options.coveredSeq, snapshotStatus: options.status ?? 'RUNNING'}))
    api.uiSnapshot.mockResolvedValue({
      runId: 'run-2',
      sessionId: SESSION,
      runEpoch: '1',
      snapshotVersion: '1',
      coveredSeq: options.coveredSeq,
      status: options.status ?? 'RUNNING',
      parts,
      pending: [],
      terminal: null
    })
    await store.restoreSuspendedSnapshot(() => true)
    await flush()
    const assistant = store.messages.find((message) => message.role === 'assistant')
    expect(assistant).toBeDefined()
    return assistant as ChatMessage
  }

  it('已完成思考：coveredSeq 内保留三时间值、局部 seg，后续 delta 另起新段', async () => {
    const store = await freshStore()
    const assistant = await restoreWith(store, [
      {kind: 'text', text: '正文', seq: '1'},
      {
        kind: 'reasoning',
        text: '想完',
        seq: '3',
        startedAt: 1000,
        endedAt: 2500,
        lastFrameAt: 2000,
        messageBoundary: true
      }
    ], {coveredSeq: '3'})

    const first = assistant.parts.filter((part) => part.kind === 'reasoning')
    expect(first).toHaveLength(1)
    expect(first[0]).toMatchObject({
      kind: 'reasoning',
      seg: 1,
      seq: '3',
      startedAt: 1000,
      endedAt: 2500,
      lastFrameAt: 2000,
      streaming: false
    })

    store.handleFrame({type: 'delta', runId: 'run-2', kind: 'reasoning', text: '新想', atMs: 3000, seq: '4'} as never)
    await flush()
    const parts = assistant.parts.filter((part) => part.kind === 'reasoning')
    expect(parts).toHaveLength(2)
    expect(parts[0]).toMatchObject({seg: 1, seq: '3', text: '想完', streaming: false})
    expect(parts[1]).toMatchObject({kind: 'reasoning', text: '新想', streaming: true})
  })

  it('在途思考：最后一个 RUNNING 无 endedAt/无 boundary 段可续写，计时与 seg 保真', async () => {
    const store = await freshStore()
    const assistant = await restoreWith(store, [
      {kind: 'text', text: '正文', seq: '1'},
      {
        kind: 'reasoning',
        text: '想',
        seq: '3',
        startedAt: 1000,
        lastFrameAt: 2000,
        messageBoundary: false
      }
    ], {coveredSeq: '3'})

    const reasoning = assistant.parts.filter((part) => part.kind === 'reasoning')
    expect(reasoning).toHaveLength(1)
    expect(reasoning[0]).toMatchObject({
      seg: 1,
      seq: '3',
      startedAt: 1000,
      lastFrameAt: 2000,
      streaming: true
    })
    expect(reasoning[0]).not.toHaveProperty('lastFrameLocalAt')

    store.handleFrame({type: 'delta', runId: 'run-2', kind: 'reasoning', text: '续想', atMs: 3000, seq: '4'} as never)
    await flush()
    const after = assistant.parts.filter((part) => part.kind === 'reasoning')
    expect(after).toHaveLength(1)
    expect(after[0]).toMatchObject({
      seg: 1,
      seq: '3',
      text: '想续想',
      startedAt: 1000,
      lastFrameAt: 3000,
      streaming: true
    })
  })

  it('messageBoundary 且无 endedAt：不得重开续写，后续 delta 另起新段', async () => {
    const store = await freshStore()
    const assistant = await restoreWith(store, [
      {kind: 'text', text: '正文', seq: '1'},
      {
        kind: 'reasoning',
        text: '已封口',
        seq: '3',
        startedAt: 1000,
        lastFrameAt: 2000,
        messageBoundary: true
      }
    ], {coveredSeq: '3'})

    const reasoning = assistant.parts.filter((part) => part.kind === 'reasoning')
    expect(reasoning).toHaveLength(1)
    expect(reasoning[0]).toMatchObject({
      seg: 1,
      startedAt: 1000,
      lastFrameAt: 2000,
      streaming: false
    })

    store.handleFrame({type: 'delta', runId: 'run-2', kind: 'reasoning', text: '边界后', atMs: 3000, seq: '4'} as never)
    await flush()
    const parts = assistant.parts.filter((part) => part.kind === 'reasoning')
    expect(parts).toHaveLength(2)
    expect(parts[0]).toMatchObject({seq: '3', text: '已封口', streaming: false})
    expect(parts[1]).toMatchObject({text: '边界后', streaming: true})
  })

  it('大序号：seq 字符串逐字保留，seg 仍为局部下标，末段可续写', async () => {
    const store = await freshStore()
    const bigSeq = '9007199254740993'
    const assistant = await restoreWith(store, [
      {kind: 'text', text: '大号正文', seq: bigSeq},
      {
        kind: 'reasoning',
        text: '大号思考',
        seq: '9007199254740994',
        startedAt: 1000,
        lastFrameAt: 2000
      }
    ], {coveredSeq: '9007199254740994'})

    const text = assistant.parts.filter((part) => part.kind === 'text')
    const reasoning = assistant.parts.filter((part) => part.kind === 'reasoning')
    expect(text[0]).toMatchObject({seg: 0, seq: bigSeq})
    expect(reasoning[0]).toMatchObject({seg: 1, seq: '9007199254740994', streaming: true})
  })

  it('工具段使用局部 seg；SUSPENDED 快照所有段 streaming=false', async () => {
    const store = await freshStore()
    const assistant = await restoreWith(store, [
      {kind: 'text', text: '前文', seq: '5'},
      {
        kind: 'tool',
        toolCallId: 'tc-snap',
        seq: '6',
        tool: {name: 'navigate_to', kind: 'FRONTEND', args: '{}', status: 'PENDING', executed: false, result: null}
      }
    ], {coveredSeq: '6', status: 'SUSPENDED'})

    const text = assistant.parts.filter((part) => part.kind === 'text')
    const tool = assistant.parts.filter((part) => part.kind === 'tool') as ToolPart[]
    expect(text[0]).toMatchObject({seg: 0, seq: '5', streaming: false})
    expect(tool[0]).toMatchObject({seg: 1, seq: '6', toolCallId: 'tc-snap'})
  })

  it('endedAt 非法但存在：按原始 presence 封口，不因归一失败当缺失', async () => {
    const store = await freshStore()
    const assistant = await restoreWith(store, [
      {kind: 'text', text: '正文', seq: '1'},
      {
        kind: 'reasoning',
        text: '已封口',
        seq: '3',
        startedAt: 1000,
        endedAt: 'not-a-time',
        lastFrameAt: 2000
      }
    ], {coveredSeq: '3'})

    const reasoning = assistant.parts.filter((part) => part.kind === 'reasoning')
    expect(reasoning).toHaveLength(1)
    expect(reasoning[0]).toMatchObject({seg: 1, streaming: false, startedAt: 1000, lastFrameAt: 2000})
    // 非法值只不写数值，不得当作“endedAt 缺失”重开。
    expect(reasoning[0]).not.toHaveProperty('endedAt')

    store.handleFrame({type: 'delta', runId: 'run-2', kind: 'reasoning', text: '新段', atMs: 3000, seq: '4'} as never)
    await flush()
    const parts = assistant.parts.filter((part) => part.kind === 'reasoning')
    expect(parts).toHaveLength(2)
    expect(parts[0]).toMatchObject({seq: '3', text: '已封口', streaming: false})
    expect(parts[1]).toMatchObject({text: '新段', streaming: true})
  })

  it('RUNNING 下 reasoning 后面还有 tool：非 parts 末段不得 streaming', async () => {
    const store = await freshStore()
    const assistant = await restoreWith(store, [
      {kind: 'reasoning', text: '想', seq: '3', startedAt: 1000, lastFrameAt: 2000},
      {
        kind: 'tool',
        toolCallId: 'tc-after',
        seq: '4',
        tool: {name: 'navigate_to', kind: 'FRONTEND', args: '{}', status: 'PENDING', executed: false, result: null}
      }
    ], {coveredSeq: '4'})

    const reasoning = assistant.parts.filter((part) => part.kind === 'reasoning')
    const tool = assistant.parts.filter((part) => part.kind === 'tool') as ToolPart[]
    expect(reasoning[0]).toMatchObject({seg: 0, seq: '3', streaming: false})
    expect(tool[0]).toMatchObject({seg: 1, seq: '4', toolCallId: 'tc-after'})
  })

  it('快照可流段后接 live 段：快照段封口，delta 只续写实际末段', async () => {
    const store = await freshStore()
    store.sessionId = SESSION
    store.historyLoaded = true
    const live: MessagePart = {
      kind: 'reasoning',
      seg: 0,
      text: '已有续写',
      streaming: true,
      startedAt: 2500,
      lastFrameAt: 3000,
      seq: '4'
    }
    store.messages = [
      textMessage('u-live', 'user', '问', {runId: 'run-2'}) as never,
      assistantFixture([live], {id: 'a-live', runId: 'run-2'})
    ]
    api.runsCurrent.mockResolvedValue(snapshotOf({coveredSeq: '3'}))
    api.uiSnapshot.mockResolvedValue({
      runId: 'run-2',
      sessionId: SESSION,
      runEpoch: '1',
      snapshotVersion: '1',
      coveredSeq: '3',
      status: 'RUNNING',
      parts: [{kind: 'reasoning', text: '快照想', seq: '3', startedAt: 1000, lastFrameAt: 2000}],
      pending: [],
      terminal: null
    })

    await store.restoreSuspendedSnapshot(() => true)
    await flush()

    const assistant = store.messages.find((message) => message.id === 'a-live')
    expect(assistant).toBeDefined()
    const reasoning = assistant?.parts.filter((part) => part.kind === 'reasoning') ?? []
    expect(reasoning).toHaveLength(2)
    // 快照段后面还有 live 段 ⇒ 它不是 mergedParts 实际末段，必须封口，不能与 live 双在流。
    expect(reasoning[0]).toMatchObject({seg: 0, seq: '3', text: '快照想', streaming: false})
    expect(reasoning[1]).toMatchObject({seq: '4', text: '已有续写', streaming: true})
    expect(reasoning.filter((part) => part.streaming)).toHaveLength(1)

    store.handleFrame({type: 'delta', runId: 'run-2', kind: 'reasoning', text: '接着', atMs: 3500, seq: '5'} as never)
    await flush()
    const after = assistant?.parts.filter((part) => part.kind === 'reasoning') ?? []
    expect(after).toHaveLength(2)
    expect(after[0]).toMatchObject({seq: '3', text: '快照想', streaming: false})
    expect(after[1]).toMatchObject({seq: '4', text: '已有续写接着', streaming: true})
    expect(after.filter((part) => part.streaming)).toHaveLength(1)
  })
})
