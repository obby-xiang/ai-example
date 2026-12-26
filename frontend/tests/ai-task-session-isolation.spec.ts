/**
 * 任务级业务会话隔离（model-task-session-isolation）：
 * - startTaskSession：首次 null→A 保留刚建立的会话；A→B→C→A 各自独立且 A 可恢复自己的历史；
 * - create_task 保留当前会话；navigate_to/不同任务新建；离开任务保留；同任务重复绑定不新建；
 * - 刷新后无映射的已恢复会话不能证明归属时按新会话处理；
 * - 切回走 probeSessionLock 所有权验证 + loadHistory 恢复 pending/form；探活失败不恢复；
 * - adoptFreshSession({keepActiveStream:true}) 不 abort 旧传输、旧帧按守卫丢弃、新会话停止不触碰旧连接；
 * - 并发切换迟到的真实发号不得写进当前会话或映射。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { readFileSync } from 'node:fs'
import { createPinia, setActivePinia } from 'pinia'
import type { AiRunCurrent, AiRunCurrentEntry, ChatMessage } from '@/types/ai'
import type { SseFrame } from '@/types/sse'
import { useAiStore } from '@/stores/ai'
import { useWorkspaceStore } from '@/stores/workspace'
import { mirrorStorageKey, sessionIdStorageKey, writeAiIdentity } from '@/utils/ai-identity'
import { installIdentityFixture } from './ai-identity-fixture'
import { channels, FakeBroadcastChannel, FakeLockManager } from './tab-ownership-fixtures'
import { createFakeChat } from './ai-fake-transport'

const api = vi.hoisted(() => ({
  tenantUsers: vi.fn(),
  createSession: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  reattachRun: vi.fn(),
  chat: vi.fn(),
  cancel: vi.fn(),
  deleteHistory: vi.fn(),
  frontendToolResult: vi.fn(),
  confirm: vi.fn(),
  getContext: vi.fn(),
  sessionStatus: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))
vi.mock('@/router', () => ({
  default: { push: async () => undefined },
  ROUTE_NAMES: new Proxy({}, { get: (_target, key) => String(key) })
}))

const FORM_ARGS = JSON.stringify({
  form: {
    purpose: 'SELECT_DEFINITIONS',
    title: '选择配置项',
    fields: [{
      key: 'defCodes', label: '配置项', type: 'multi_select', required: true,
      options: [{ value: 'A', label: '甲' }, { value: 'B', label: '乙' }],
      defaultValue: ['A']
    }]
  }
})

function noSuspension(): AiRunCurrent {
  return {
    found: false,
    runId: null,
    snapshotStatus: null,
    pendingEntries: [],
    unresolvedExternal: [],
    awaitingExternal: false,
    archiveMaxSeq: '0'
  } as AiRunCurrent
}

function historyGenerativeRound(toolCallIds: string[]): Record<string, unknown> {
  const states: Record<string, unknown> = {}
  for (const id of toolCallIds) {
    states[id] = { status: 'PENDING', kind: 'FRONTEND' }
  }
  return {
    type: 'ASSISTANT',
    text: '请填写。',
    runId: 'run-1',
    entryId: 'entry-gf-run-1',
    segments: [
      { kind: 'text', text: '请填写。', seq: '1' },
      ...toolCallIds.map((id, index) => ({ kind: 'tool', toolCallId: id, seq: String(index + 2) }))
    ],
    toolCalls: toolCallIds.map((id) => ({ id, type: 'function', name: 'generative_form', arguments: FORM_ARGS })),
    toolCallStates: states
  }
}

function generativeEntry(toolCallId: string, entryStatus = 'PENDING', batchIndex = 0): AiRunCurrentEntry {
  return {
    toolCallId,
    entryStatus,
    kind: 'FRONTEND',
    name: 'generative_form',
    arguments: FORM_ARGS,
    req: true,
    batchIndex
  }
}

function suspendedGenerativeSnapshot(entries: AiRunCurrentEntry[]): AiRunCurrent {
  return {
    found: true,
    runId: 'run-1',
    snapshotStatus: 'SUSPENDED',
    pendingEntries: entries,
    unresolvedExternal: [],
    awaitingExternal: true,
    archiveMaxSeq: '3'
  } as AiRunCurrent
}

function setBinding(taskId: string | null): void {
  const workspace = useWorkspaceStore()
  workspace.enterPage({
    pageId: taskId === null ? 'tasks' : 'export',
    page: taskId === null ? 'tasks' : 'export',
    taskType: taskId === null ? null : 'EXPORT',
    step: taskId === null ? null : 'SELECT_DEFS',
    taskId
  })
}

function streamingMessage(): ChatMessage {
  return {
    id: 'a-1',
    role: 'assistant',
    content: '',
    parts: [],
    reasoning: '',
    toolRuns: [],
    pendingCall: null,
    streaming: true,
    done: false
  }
}

function historyWithText(text: string) {
  return { sessionId: 'x', count: 1, messages: [{ type: 'USER', text }] }
}

let locks: FakeLockManager
let fixture: ReturnType<typeof installIdentityFixture>
let issued: number

beforeEach(() => {
  sessionStorage.clear()
  localStorage.clear()
  channels.clear()
  writeAiIdentity(null)
  setActivePinia(createPinia())
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  issued = 2000
  api.createSession.mockImplementation(async () => String(++issued))
  api.history.mockResolvedValue({ sessionId: 'x', count: 0, messages: [] })
  api.runsCurrent.mockResolvedValue(noSuspension())
  api.getContext.mockResolvedValue({ source: 'none' })
  api.cancel.mockResolvedValue({})
  api.deleteHistory.mockResolvedValue({})
  api.reattachRun.mockImplementation(() => new Promise(() => undefined))
  api.chat.mockImplementation(() => new Promise(() => undefined))
  api.sessionStatus.mockResolvedValue('ALIVE')
  vi.stubGlobal('BroadcastChannel', FakeBroadcastChannel)
  locks = new FakeLockManager()
  Object.defineProperty(navigator, 'locks', { value: locks, configurable: true })
  fixture = installIdentityFixture({ tenantId: 1, userId: 101, sessionId: '' })
})

afterEach(() => {
  writeAiIdentity(null)
  vi.unstubAllGlobals()
  Object.defineProperty(navigator, 'locks', { value: undefined, configurable: true })
})

async function bindFirst(store: ReturnType<typeof useAiStore>, taskId = '501'): Promise<string> {
  setBinding(null)
  const ok = await store.startTaskSession(taskId)
  expect(ok).toBe(true)
  setBinding(taskId)
  return store.sessionId
}

describe('startTaskSession：绑定与状态迁移', () => {
  it('首次 null→A 保留/使用当前会话并映射；同 taskId 重复绑定不新建、不重读历史', async () => {
    const store = useAiStore()
    expect(store.sessionId).toBe('')
    const sessionA = await bindFirst(store, '501')
    expect(sessionA).toBe('2001')
    expect(api.createSession).toHaveBeenCalledTimes(1)

    api.history.mockClear()
    setBinding('501')
    expect(await store.startTaskSession('501')).toBe(true)
    expect(store.sessionId).toBe('2001')
    expect(api.createSession).toHaveBeenCalledTimes(1)
    expect(api.history).not.toHaveBeenCalled()
  })

  it('A→B→C→A：B/C 为空白新会话，A 经探活后恢复自己的 sessionId 与历史', async () => {
    const store = useAiStore()
    const sessionA = await bindFirst(store, '501')
    expect(sessionA).toBe('2001')
    api.history.mockImplementation(async (sid: string) => sid === sessionA ? historyWithText('A-history') : { sessionId: sid, count: 0, messages: [] })

    setBinding('501')
    expect(await store.startTaskSession('502')).toBe(true)
    const sessionB = store.sessionId
    expect(sessionB).toBe('2002')
    expect(store.messages).toEqual([])
    setBinding('502')

    expect(await store.startTaskSession('503')).toBe(true)
    const sessionC = store.sessionId
    expect(sessionC).toBe('2003')
    expect(store.messages).toEqual([])
    setBinding('503')

    expect(await store.startTaskSession('501')).toBe(true)
    expect(store.sessionId).toBe(sessionA)
    expect(api.createSession).toHaveBeenCalledTimes(3)
    expect(api.history).toHaveBeenCalledWith(sessionA, expect.anything())
    expect(store.messages.map((message) => message.content).join('\n')).toContain('A-history')
    expect(sessionB).not.toBe(sessionC)
    expect(sessionA).not.toBe(sessionB)
  })

  it('navigate_to 打开不同任务：新建真实会话，不删除旧会话历史/镜像', async () => {
    const store = useAiStore()
    const sessionA = await bindFirst(store, '501')
    sessionStorage.setItem(mirrorStorageKey(sessionA, fixture.identity), JSON.stringify({ v: 2, savedAt: 1, messages: [{ role: 'user' }] }))
    api.deleteHistory.mockClear()
    api.history.mockClear()

    setBinding('501')
    expect(await store.startTaskSession('502')).toBe(true)
    expect(store.sessionId).toBe('2002')
    expect(api.deleteHistory).not.toHaveBeenCalled()
    expect(sessionStorage.getItem(mirrorStorageKey(sessionA, fixture.identity))).not.toBeNull()
    expect(api.history).not.toHaveBeenCalled()
  })

  it('previous 默认不取当前已写入的目标 taskId：workspace 已是 B 时调用 startTaskSession(B) 仍按 A→B 新建', async () => {
    const store = useAiStore()
    const sessionA = await bindFirst(store, '501')
    expect(sessionA).toBe('2001')
    // 模拟视图先写目标绑定 / 跨页挂载后的现场：workspace 已是 B，当前会话仍映射到 A。
    setBinding('502')
    expect(await store.startTaskSession('502')).toBe(true)
    expect(store.sessionId).toBe('2002')
    expect(store.sessionId).not.toBe(sessionA)
    expect(Object.values(store.taskSessions)).toEqual(expect.arrayContaining([sessionA, '2002']))
    expect(store.taskSessions[`${Object.keys(store.taskSessions).find(k => store.taskSessions[k] === sessionA)}`]).toBe(sessionA)
  })

  it('离开任务 taskId→null 保留原会话与现场；随后打开 B 仍按不同任务新建，再回 A 可恢复', async () => {
    const store = useAiStore()
    const sessionA = await bindFirst(store, '501')
    const kept = streamingMessage()
    store.messages = [kept]
    api.history.mockImplementation(async (sid: string) => sid === sessionA ? historyWithText('A-restored') : { sessionId: sid, count: 0, messages: [] })

    setBinding(null)
    await Promise.resolve()
    expect(store.sessionId).toBe(sessionA)
    expect(store.messages).toEqual([kept])
    expect(api.createSession).toHaveBeenCalledTimes(1)

    expect(await store.startTaskSession('502')).toBe(true)
    expect(store.sessionId).toBe('2002')
    setBinding('502')

    expect(await store.startTaskSession('501')).toBe(true)
    expect(store.sessionId).toBe(sessionA)
    expect(store.messages.map((message) => message.content).join('\n')).toContain('A-restored')
  })

  it('create_task 保留当前会话承接创建流程，并把当前会话映射给新任务（旧任务映射不再共享该会话）', async () => {
    const store = useAiStore()
    const sessionA = await bindFirst(store, '501')
    api.history.mockClear()

    // 真实帧路径（当前轮宿主）：create_task 成功结果带 target.taskId，登记创建来源。
    store.appendAssistantMessage()
    store.handleFrame({
      type: 'tool_start', toolCallId: 'ct-1', name: 'create_task', kind: 'CONFIRM',
      args: '{"taskType":"EXPORT"}', runId: 'run-1', seq: '1'
    } as SseFrame)
    store.handleFrame({
      type: 'tool_result', toolCallId: 'ct-1', name: 'create_task', kind: 'CONFIRM', executed: true,
      outcome: 'ok', result: '已创建任务 #502', target: { taskId: '502' }, runId: 'run-1', seq: '2'
    } as SseFrame)

    setBinding('501')
    expect(await store.startTaskSession('502')).toBe(true)
    expect(store.sessionId).toBe(sessionA)
    expect(api.createSession).toHaveBeenCalledTimes(1)
    expect(api.history).not.toHaveBeenCalled()
    setBinding('502')

    // 旧任务 A 不再映射到这个已被 B 接管的会话：切回 A 必须新建。
    expect(await store.startTaskSession('501')).toBe(true)
    expect(store.sessionId).toBe('2002')
    expect(store.sessionId).not.toBe(sessionA)
  })

  it('刷新后恢复的会话无法证明归属：同任务刷新与无任务上下文打开 A 都按新会话处理', async () => {
    // 同任务刷新：workspace 已声明当前任务 A，但恢复出来的 1001 无映射证明归属 ⇒ 新会话。
    setActivePinia(createPinia())
    sessionStorage.clear()
    fixture = installIdentityFixture({ tenantId: 1, userId: 101, sessionId: '1001' })
    setBinding('501')
    const sameTaskStore = useAiStore()
    expect(sameTaskStore.sessionId).toBe('1001')
    expect(await sameTaskStore.startTaskSession('501')).toBe(true)
    expect(sameTaskStore.sessionId).toBe('2001')
    expect(api.createSession).toHaveBeenCalledTimes(1)
    expect(api.history).not.toHaveBeenCalledWith('1001', expect.anything())

    // 刷新落在任务中心（无当前任务）：恢复出来的 1001 无法证明属于 A ⇒ 打开 A 同样用新会话。
    setActivePinia(createPinia())
    sessionStorage.clear()
    fixture = installIdentityFixture({ tenantId: 1, userId: 101, sessionId: '1001' })
    setBinding(null)
    const taskCenterStore = useAiStore()
    expect(taskCenterStore.sessionId).toBe('1001')
    expect(await taskCenterStore.startTaskSession('501')).toBe(true)
    expect(taskCenterStore.sessionId).toBe('2002')
    expect(api.createSession).toHaveBeenCalledTimes(2)
  })
})

describe('startTaskSession：探活、恢复与失败', () => {
  it('切回探活失败（旧会话被其他页签持有）不恢复：新建会话且不读取旧历史', async () => {
    const store = useAiStore()
    const sessionA = await bindFirst(store, '501')
    expect(sessionA).toBe('2001')

    setBinding('501')
    expect(await store.startTaskSession('502')).toBe(true)
    expect(store.sessionId).toBe('2002')
    setBinding('502')

    locks.hold(fixture.lockName(sessionA))
    api.history.mockClear()
    expect(await store.startTaskSession('501')).toBe(true)
    expect(store.sessionId).toBe('2003')
    expect(api.history).not.toHaveBeenCalledWith(sessionA, expect.anything())
  })

  it('切回 A 经 loadHistory 恢复 pending 生成式表单', async () => {
    const store = useAiStore()
    const sessionA = await bindFirst(store, '501')
    setBinding('501')
    expect(await store.startTaskSession('502')).toBe(true)
    const sessionB = store.sessionId
    expect(sessionB).not.toBe(sessionA)
    setBinding('502')

    api.history.mockImplementation(async (sid: string) => sid === sessionA
      ? { sessionId: sessionA, count: 2, messages: [{ type: 'USER', text: '填一下' }, historyGenerativeRound(['gf-a'])] }
      : { sessionId: sid, count: 0, messages: [] })
    api.runsCurrent.mockImplementation(async (sid?: string) => sid === sessionA
      ? suspendedGenerativeSnapshot([generativeEntry('gf-a')])
      : noSuspension())

    expect(await store.startTaskSession('501')).toBe(true)
    expect(store.sessionId).toBe(sessionA)
    expect(store.activeForm).toMatchObject({ toolCallId: 'gf-a', status: 'filling' })
    expect(store.suspended).toBe(true)
  })

  it('ensureSession 真实发号失败：不写入新 taskId 映射、不回退旧会话，并给出失败态', async () => {
    const store = useAiStore()
    const sessionA = await bindFirst(store, '501')
    setBinding('501')
    api.createSession.mockRejectedValue(new Error('issue boom'))
    expect(await store.startTaskSession('502')).toBe(false)
    expect(store.sessionId).toBe('')
    expect(store.sessionIssueFailed).toBe(true)
    expect(store.sessionId).not.toBe(sessionA)
  })
})

describe('adoptFreshSession keepActiveStream 与旧帧/取消隔离', () => {
  it('keepActiveStream:true 不 abort 旧传输，旧帧被守卫丢弃，新会话 stop 不触碰旧连接', async () => {
    const store = useAiStore()
    const sessionA = await bindFirst(store, '501')
    const fakeChat = createFakeChat()
    api.chat.mockImplementation(fakeChat.impl)

    const sending = store.send('A 的任务问题')
    await vi.waitFor(() => expect(fakeChat.transports).toHaveLength(1))
    const oldTransport = fakeChat.last()
    oldTransport.emit({ type: 'start', runId: 'run-A', sessionId: sessionA, seq: '1' } as SseFrame)
    oldTransport.emit({ type: 'delta', text: 'A-OLD-TEXT', runId: 'run-A', seq: '2' } as SseFrame)
    expect(store.loading).toBe(true)
    expect(store.activeRunId).toBe('run-A')

    setBinding('501')
    expect(await store.startTaskSession('502')).toBe(true)
    expect(store.sessionId).toBe('2002')
    expect(oldTransport.aborted).toBe(false)
    expect(oldTransport.settled).toBe(false)
    expect(store.loading).toBe(false)
    expect(store.messages.map((message) => message.content).join('\n')).not.toContain('A-OLD-TEXT')

    oldTransport.emit({ type: 'delta', text: 'LATE-OLD-FRAME', runId: 'run-A', seq: '3' } as SseFrame)
    expect(store.messages.map((message) => message.content).join('\n')).not.toContain('LATE-OLD-FRAME')

    await store.stop()
    expect(oldTransport.aborted).toBe(false)
    oldTransport.close()
    await sending
    expect(store.sessionId).toBe('2002')
  })
})

describe('resetSession：旧会话任务映射清除与延迟/失败 purge', () => {
  async function bindAAndB(store: ReturnType<typeof useAiStore>) {
    const sessionA = await bindFirst(store, '501')
    expect(sessionA).toBe('2001')
    setBinding('501')
    expect(await store.startTaskSession('502')).toBe(true)
    const sessionB = store.sessionId
    expect(sessionB).toBe('2002')
    setBinding('502')
    return { sessionA, sessionB }
  }

  it('延迟 purge：同步清除旧会话映射，立即重开同任务使用新会话而非恢复旧会话；切回 A 仍可恢复', async () => {
    const store = useAiStore()
    const { sessionA, sessionB } = await bindAAndB(store)
    let releasePurge!: () => void
    const purgeGate = new Promise<Record<string, unknown>>((resolve) => {
      releasePurge = () => resolve({})
    })
    api.deleteHistory.mockReturnValue(purgeGate)

    await store.resetSession()
    const freshSession = store.sessionId
    expect(freshSession).toBe('2003')
    expect(api.deleteHistory).toHaveBeenCalledWith(sessionB, expect.anything())
    expect(Object.values(store.taskSessions)).not.toContain(sessionB)
    expect(Object.values(store.taskSessions)).toContain(sessionA)

    expect(await store.startTaskSession('502')).toBe(true)
    expect(store.sessionId).toBe(freshSession)
    expect(api.history).not.toHaveBeenCalledWith(sessionB, expect.anything())
    expect(Object.values(store.taskSessions)).toContain(freshSession)

    releasePurge()
    await Promise.resolve()
    await Promise.resolve()
    expect(Object.values(store.taskSessions)).not.toContain(sessionB)

    api.history.mockImplementation(async (sid: string) => sid === sessionA
      ? historyWithText('A-history')
      : { sessionId: sid, count: 0, messages: [] })
    setBinding('502')
    expect(await store.startTaskSession('501')).toBe(true)
    expect(store.sessionId).toBe(sessionA)
  })

  it('purge 失败：旧映射仍必须移除，重开同任务不回落到旧会话（旧服务端数据不冒充新会话）', async () => {
    const store = useAiStore()
    const { sessionA, sessionB } = await bindAAndB(store)
    api.deleteHistory.mockRejectedValue(new Error('purge failed'))

    await store.resetSession()
    const freshSession = store.sessionId
    expect(freshSession).toBe('2003')
    expect(Object.values(store.taskSessions)).not.toContain(sessionB)
    expect(Object.values(store.taskSessions)).toContain(sessionA)

    expect(await store.startTaskSession('502')).toBe(true)
    expect(store.sessionId).toBe(freshSession)
    expect(store.sessionId).not.toBe(sessionB)
    expect(api.history).not.toHaveBeenCalledWith(sessionB, expect.anything())
  })
})

describe('任务会话入口命名与注释契约', () => {
  const storeSource = readFileSync('src/stores/ai.ts', 'utf8')
  const exportSource = readFileSync('src/views/ExportWizardView.vue', 'utf8')
  const importSource = readFileSync('src/views/ImportWizardView.vue', 'utf8')

  it('公共入口使用批准名称 startTaskSession，内部布尔辅助方法使用规定前缀', () => {
    expect(storeSource).toMatch(/\basync startTaskSession\(/)
    for (const name of [
      'isCurrentSessionBoundToOtherTask',
      'getOrBindCurrentTaskSession',
      'getOrCreateFreshTaskSession',
      'getOrRestoreTaskSession'
    ]) {
      expect(storeSource).toMatch(new RegExp(`\\b${name}\\(`))
    }
  })

  it('keepActiveStream 与导出绑定注释描述当前真实行为', () => {
    expect(storeSource).not.toContain('在跑的轮次先中止 —— 否则 loading 不复位')
    expect(storeSource).toContain('keepActiveStream 任务切换例外')
    expect(exportSource).not.toContain('先同步绑 workspace')
    expect(exportSource).toContain('绑定代次在 applyTaskBinding 发起时')
    expect(exportSource).not.toContain('不新增序号守卫')
    expect(exportSource).toContain('预取详情前先占用绑定代次')
    expect(importSource).not.toContain('先同步绑定 workspace')
    expect(importSource).toContain('详情成功并校验有效 IMPORT 后，才由')
  })
})

describe('并发切换：迟到发号不得写入当前会话/映射', () => {
  it('A→B 与 A→C 并发：仅最后的 C 落地，B 迟到号不写回，B 未被映射', async () => {
    const store = useAiStore()
    const sessionA = await bindFirst(store, '501')
    expect(sessionA).toBe('2001')

    const pending: Array<(value: string) => void> = []
    api.createSession.mockImplementation(() => new Promise<string>((resolve) => {
      pending.push(resolve)
    }))
    setBinding('501')
    const first = store.startTaskSession('502')
    await vi.waitFor(() => expect(pending).toHaveLength(1))
    const second = store.startTaskSession('503')
    await vi.waitFor(() => expect(pending).toHaveLength(2))

    pending[1]?.('3002')
    expect(await second).toBe(true)
    expect(store.sessionId).toBe('3002')
    pending[0]?.('3001')
    expect(await first).toBe(false)
    expect(store.sessionId).toBe('3002')
    setBinding('503')

    api.createSession.mockImplementation(async () => '3003')
    expect(await store.startTaskSession('502')).toBe(true)
    expect(store.sessionId).toBe('3003')
    expect(sessionStorage.getItem(sessionIdStorageKey(fixture.identity))).toBe('3003')
  })
})
