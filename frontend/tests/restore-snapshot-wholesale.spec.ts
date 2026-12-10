/**
 * 权威快照恢复（唯一算法）：
 * 旧连接/回调失效 → GET ui-snapshot → 整体替换当前 run 宿主 parts →
 * 游标重置为快照 coveredSeq → reissue → GET events?lastSeq=coveredSeq。
 *
 * 锁住：
 * 1) coveredSeq 内以快照为权威（旧本地段被替换/丢弃），coveredSeq 之后按 seq 有序保留 live 段；快照回执（decision/decidedAt/submittedValues/status/outcome/result）直接恢复；
 * 2) 恢复本身零副作用（不执行前端工具、不回灌）；
 * 3) 同一快照版本幂等（重复恢复不重复建段/建连）；
 * 4) 本地 runSeq 高于 coveredSeq 时不得抬高锚点（禁止 max(coveredSeq, appliedSeq)）。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import type { AiRunCurrent, ChatMessage, MessagePart } from '@/types/ai'
import { useAiStore } from '@/stores/ai'
import { installIdentityFixture } from './ai-identity-fixture'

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

const probe = vi.hoisted(() => ({probeReattach: vi.fn()}))
vi.mock('@/api/sse', async (importOriginal) => ({
  ...(await importOriginal<object>()) as object,
  probeReattach: probe.probeReattach
}))

const RUN = 'run-snap'

function runCurrent(over: Partial<AiRunCurrent> = {}): AiRunCurrent {
  return {
    found: true,
    runId: RUN,
    snapshotStatus: 'SUSPENDED',
    pendingEntries: [],
    unresolvedExternal: [],
    awaitingExternal: true,
    runEpoch: '3',
    snapshotVersion: '9',
    coveredSeq: '40',
    ...over
  }
}

function snapshotView(over: Record<string, unknown> = {}) {
  return {
    runId: RUN,
    sessionId: 's-snap',
    tenantId: '1',
    userId: '101',
    runEpoch: '3',
    snapshotVersion: '9',
    coveredSeq: '40',
    status: 'SUSPENDED',
    parts: [
      { kind: 'text', text: '权威正文', seq: '10' },
      {
        kind: 'tool',
        toolCallId: 'tc-confirm',
        seq: '11',
        tool: {
          name: 'start_export',
          kind: 'CONFIRM',
          args: '{"taskId":"7"}',
          result: '已批准并执行',
          executed: true,
          status: 'EXECUTED',
          outcome: 'ok',
          code: null
        }
      }
    ],
    pending: [
      {
        batchIndex: 0,
        toolCallId: 'tc-confirm',
        name: 'start_export',
        kind: 'CONFIRM',
        args: '{"taskId":"7"}',
        status: 'EXECUTED',
        req: true,
        decision: 'approved',
        decidedAt: '1796888000000',
        submittedValues: null,
        outcome: 'ok',
        code: null,
        result: '已批准并执行',
        executed: true,
        claimedAtMs: '0',
        claimedEpoch: '0'
      }
    ],
    terminal: null,
    materializedAtMs: '1796888000000',
    ...over
  }
}

/** 含自动前端工具（reissue 触发条件）的权威快照。 */
function autoViewOf(): Record<string, unknown> {
  return snapshotView({
    parts: [{
      kind: 'tool',
      toolCallId: 'tc-auto',
      seq: '40',
      tool: {name: 'navigate_to', kind: 'FRONTEND', args: '{"page":"export"}', status: 'PENDING', executed: false}
    }],
    pending: [{
      batchIndex: 0,
      toolCallId: 'tc-auto',
      name: 'navigate_to',
      kind: 'FRONTEND',
      args: '{"page":"export"}',
      status: 'PENDING',
      req: true,
      executed: false,
      claimedAtMs: '0',
      claimedEpoch: '0'
    }]
  })
}

/** 指定 run/版本/coveredSeq 的自动前端工具快照（reissue 契约用例）。 */
function autoView(runId: string, sessionId: string, version: string, covered: string): Record<string, unknown> {
  return snapshotView({
    runId,
    sessionId,
    snapshotVersion: version,
    coveredSeq: covered,
    parts: [
      {kind: 'text', text: '权威正文', seq: '10'},
      {
        kind: 'tool',
        toolCallId: 'tc-auto',
        seq: covered,
        tool: {name: 'navigate_to', kind: 'FRONTEND', args: '{"page":"export"}', status: 'PENDING', executed: false}
      }
    ],
    pending: [{
      batchIndex: 0,
      toolCallId: 'tc-auto',
      name: 'navigate_to',
      kind: 'FRONTEND',
      args: '{"page":"export"}',
      status: 'PENDING',
      req: true,
      executed: false,
      claimedAtMs: '0',
      claimedEpoch: '0'
    }]
  })
}

/**
 * 队列卡快照：q-1 为第一张待人卡，q-2 是队列中的第二张；tc-auto 为自动前端工具（触发 reissue）。
 * `includeSecondPart=false` 人为构造“pending 有卡、parts 无段”的非生产形状（Q1 边界）。
 */
function queuedView(runId: string, sessionId: string, includeSecondPart: boolean): Record<string, unknown> {
  return snapshotView({
    runId,
    sessionId,
    parts: [
      {kind: 'text', text: '权威正文', seq: '10'},
      {
        kind: 'tool',
        toolCallId: 'q-1',
        seq: '11',
        tool: {name: 'create_task', kind: 'CONFIRM', args: '{"type":"EXPORT"}', status: 'PENDING', executed: false}
      },
      ...(includeSecondPart
        ? [{
            kind: 'tool',
            toolCallId: 'q-2',
            seq: '12',
            tool: {name: 'create_task', kind: 'CONFIRM', args: '{"step":2}', status: 'PENDING', executed: false}
          }]
        : []),
      {
        kind: 'tool',
        toolCallId: 'tc-auto',
        seq: '40',
        tool: {name: 'navigate_to', kind: 'FRONTEND', args: '{"page":"export"}', status: 'PENDING', executed: false}
      }
    ],
    pending: [
      {
        batchIndex: 0,
        toolCallId: 'q-1',
        name: 'create_task',
        kind: 'CONFIRM',
        args: '{"type":"EXPORT"}',
        status: 'PENDING',
        req: true,
        executed: false,
        claimedAtMs: '0',
        claimedEpoch: '0'
      },
      {
        batchIndex: 1,
        toolCallId: 'q-2',
        name: 'create_task',
        kind: 'CONFIRM',
        args: '{"step":2}',
        status: 'PENDING',
        req: true,
        executed: false,
        claimedAtMs: '0',
        claimedEpoch: '0'
      },
      {
        batchIndex: 2,
        toolCallId: 'tc-auto',
        name: 'navigate_to',
        kind: 'FRONTEND',
        args: '{"page":"export"}',
        status: 'PENDING',
        req: true,
        executed: false,
        claimedAtMs: '0',
        claimedEpoch: '0'
      }
    ]
  })
}

/** 指定 run 的本地旧宿主（合并时全部旧段都在 coveredSeq 内或被替换）。 */
function staleHostFor(runId: string): ChatMessage {
  return {...staleHost(), runId}
}

function textPart(text: string): MessagePart {
  return { kind: 'text', seg: 0, text, streaming: false }
}

function staleHost(): ChatMessage {
  return {
    id: 'a-snap',
    role: 'assistant',
    content: '本地旧正文',
    parts: [
      {...textPart('本地旧正文'), seq: '1'},
      {
        kind: 'tool',
        seg: 1,
        toolCallId: 'tc-stale',
        name: 'list_tasks',
        kind2: 'BACKEND',
        status: 'succeeded',
        args: '{}',
        result: '旧结果',
        requiresAction: false,
        seq: '11'
      }
    ],
    reasoning: '',
    toolRuns: [],
    pendingCall: null,
    streaming: false,
    done: false,
    runId: RUN
  }
}

beforeEach(() => {
  sessionStorage.clear()
  localStorage.clear()
  setActivePinia(createPinia())
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.history.mockResolvedValue({ sessionId: 's-snap', count: 0, messages: [] })
  api.runsCurrent.mockResolvedValue(runCurrent())
  api.uiSnapshot.mockResolvedValue(snapshotView())
  api.reissueFrontendToolRequests.mockResolvedValue({ reissued: [] })
  api.reattachRun.mockImplementation(() => new Promise(() => {}))
  probe.probeReattach.mockReset()
  probe.probeReattach.mockResolvedValue({status: 200, snapshotStatus: 'SUSPENDED', runStatus: 'SUSPENDED'})
  installIdentityFixture()
})

describe('权威快照整体恢复', () => {
  it('整体替换 parts 并直接恢复快照回执，游标与续收锚点均为 coveredSeq', async () => {
    const store = useAiStore()
    store.sessionId = 's-snap'
    store.historyLoaded = true
    const host = staleHost()
    store.messages = [host]
    store.runSeq = { [RUN]: '45' }

    await store.restoreSuspendedSnapshot(() => true)

    const toolIds = host.parts.flatMap((part) => part.kind === 'tool' ? [part.toolCallId] : [])
    expect(toolIds).toEqual(['tc-confirm'])
    expect(host.content).toBe('权威正文')
    const confirm = host.parts.find((part) => part.kind === 'tool' && part.toolCallId === 'tc-confirm')
    expect(confirm).toMatchObject({
      decision: 'approved',
      decidedAt: 1796888000000,
      status: 'succeeded',
      result: '已批准并执行',
      requiresAction: false
    })
    expect(store.runSeq[RUN]).toBe('40')
    expect(api.reattachRun).toHaveBeenCalledTimes(1)
    expect(api.reattachRun.mock.calls[0]?.[2]).toMatchObject({ lastSeq: '40' })
  })

  it('快照恢复本身零副作用：不执行前端工具、不回灌', async () => {
    const store = useAiStore()
    store.sessionId = 's-snap'
    store.historyLoaded = true
    store.messages = [staleHost()]
    api.uiSnapshot.mockResolvedValue(snapshotView({
      // 与前一 it 的 [session,run,version,coveredSeq] 不同：模块级完成键不得跨 it 命中。
      coveredSeq: '41',
      parts: [
        { kind: 'text', text: '权威正文', seq: '10' },
        {
          kind: 'tool',
          toolCallId: 'tc-auto',
          seq: '11',
          tool: {name: 'navigate_to', kind: 'FRONTEND', args: '{"page":"export"}', status: 'PENDING', executed: false}
        }
      ],
      pending: [{
        batchIndex: 0, toolCallId: 'tc-auto', name: 'navigate_to', kind: 'FRONTEND',
        args: '{"page":"export"}', status: 'PENDING', req: true, executed: false,
        claimedAtMs: '0', claimedEpoch: '0'
      }]
    }))
    api.reissueFrontendToolRequests.mockResolvedValue({ reissued: [] })

    await store.restoreSuspendedSnapshot(() => true)

    expect(api.frontendToolClaim).not.toHaveBeenCalled()
    expect(api.frontendToolResult).not.toHaveBeenCalled()
    expect(api.reissueFrontendToolRequests).toHaveBeenCalledWith(RUN, {runEpoch: '3', snapshotVersion: '9'})
  })

  it('同一快照版本幂等：两次恢复只建一条宿主、一套段、一条连接', async () => {
    const store = useAiStore()
    store.sessionId = 's-snap'
    store.historyLoaded = true
    store.messages = [staleHost()]

    await store.restoreSuspendedSnapshot(() => true)
    await store.restoreSuspendedSnapshot(() => true)

    expect(store.messages.filter((message) => message.role === 'assistant')).toHaveLength(1)
    const host = store.messages.find((message) => message.role === 'assistant')
    expect(host?.parts.flatMap((part) => part.kind === 'tool' ? [part.toolCallId] : [])).toEqual(['tc-confirm'])
    expect(api.reattachRun).toHaveBeenCalledTimes(1)
  })

  it('409 重复轮接管且无本连接游标：交棒快照 coveredSeq，不从 0 灌旧帧', async () => {
    const store = useAiStore()
    store.sessionId = 's-snap'
    store.historyLoaded = true
    const host = store.appendAssistantMessage('')
    host.runId = RUN
    store.messages = [host]
    store.activeRunId = RUN

    const adopted = store.canAdoptDuplicateClientRequest(RUN, host.id)
    expect(adopted).not.toBeNull()

    await vi.waitFor(() => expect(api.reattachRun).toHaveBeenCalledTimes(1))
    expect(api.reattachRun.mock.calls[0]?.[2]).toMatchObject({lastSeq: '40'})
    expect(host.parts.flatMap((part) => part.kind === 'tool' ? [part.toolCallId] : [])).toEqual(['tc-confirm'])
    expect(store.runSeq[RUN]).toBe('40')
  })

  it('同版本重复恢复不中止已建立续收连接，版本变化才替换', async () => {
    const store = useAiStore()
    store.sessionId = 's-snap'
    store.historyLoaded = true
    store.messages = [staleHost()]

    await store.restoreSuspendedSnapshot(() => true)
    expect(store.hasLiveRunStream(RUN)).toBe(true)
    expect(api.reattachRun).toHaveBeenCalledTimes(1)

    await store.restoreSuspendedSnapshot(() => true)
    expect(store.hasLiveRunStream(RUN)).toBe(true)
    expect(api.reattachRun).toHaveBeenCalledTimes(1)
    expect(store.runSeq[RUN]).toBe('40')
    const host = store.messages.find((message) => message.runId === RUN)
    expect(host?.parts.flatMap((part) => part.kind === 'tool' ? [part.toolCallId] : [])).toEqual(['tc-confirm'])

    // 版本变化：旧连接被替换，锚点推进到新 coveredSeq。
    api.uiSnapshot.mockResolvedValue(snapshotView({snapshotVersion: '10', coveredSeq: '41'}))
    await store.restoreSuspendedSnapshot(() => true)
    expect(api.reattachRun).toHaveBeenCalledTimes(2)
    expect(store.runSeq[RUN]).toBe('41')
    expect(store.hasLiveRunStream(RUN)).toBe(true)
  })

  it('代次变化后身份不符快照不写旧缺口', async () => {
    const store = useAiStore()
    store.sessionId = 's-snap'
    store.historyLoaded = true
    store.messages = [staleHost()]
    const gate: {release: (() => void) | null} = {release: null}
    api.uiSnapshot.mockImplementation(() => new Promise((resolve) => {
      gate.release = () => resolve(snapshotView({runId: 'run-other'}))
    }))
    api.chat.mockImplementation(() => new Promise(() => {}))
    const noteGap = vi.spyOn(store, 'noteSnapshotRestoreGap')

    const restoring = store.restoreSuspendedSnapshot(() => true)
    await Promise.resolve()
    void store.send('新轮提问')
    await vi.waitFor(() => expect(store.messages.some(
      (item) => item.role === 'user' && item.content === '新轮提问')).toBe(true))
    gate.release?.()
    await restoring

    expect(noteGap).not.toHaveBeenCalled()
    expect(store.recoveryGap).toBeNull()
    expect(store.messages.some((item) => item.role === 'user' && item.content === '新轮提问')).toBe(true)
  })

  it('代次变化后 reissue 迟到失败不写旧缺口', async () => {
    const store = useAiStore()
    store.sessionId = 's-snap'
    store.historyLoaded = true
    store.messages = [staleHost()]
    api.uiSnapshot.mockResolvedValue(autoViewOf())
    const gate: {reject: ((error: Error) => void) | null} = {reject: null}
    api.reissueFrontendToolRequests.mockImplementation(() => new Promise((_resolve, reject) => {
      gate.reject = (error: Error) => reject(error)
    }))
    api.chat.mockImplementation(() => new Promise(() => {}))
    const noteGap = vi.spyOn(store, 'noteSnapshotRestoreGap')

    const restoring = store.restoreSuspendedSnapshot(() => true)
    await vi.waitFor(() => expect(api.reissueFrontendToolRequests).toHaveBeenCalledTimes(1))
    void store.send('新轮提问')
    await vi.waitFor(() => expect(store.messages.some(
      (item) => item.role === 'user' && item.content === '新轮提问')).toBe(true))
    gate.reject?.(new Error('late reissue failure'))
    await restoring

    expect(noteGap).not.toHaveBeenCalled()
    expect(store.recoveryGap).toBeNull()
    expect(store.messages.some((item) => item.role === 'user' && item.content === '新轮提问')).toBe(true)
  })

  it('同轮旧视图过滤限定 runId：异 run 消息保留；代次变化时旧恢复不写回', async () => {
    const store = useAiStore()
    store.sessionId = 's-snap'
    store.historyLoaded = true
    const oldRun: ChatMessage = {
      id: 'a-old',
      role: 'assistant',
      content: '旧轮回答',
      parts: [textPart('旧轮回答'), {kind: 'tool', seg: 1, toolCallId: 'tc-old', name: 'list_tasks',
        kind2: 'BACKEND', status: 'succeeded', args: '{}', result: 'ok', requiresAction: false}],
      reasoning: '',
      toolRuns: [],
      pendingCall: null,
      streaming: false,
      done: true,
      runId: 'run-old'
    }
    const stale = staleHost()
    store.messages = [oldRun, stale]
    const gate: {release: (() => void) | null} = {release: null}
    api.uiSnapshot.mockImplementation(() => new Promise((resolve) => {
      gate.release = () => resolve(snapshotView())
    }))
    api.chat.mockImplementation(() => new Promise(() => {}))

    const restoring = store.restoreSuspendedSnapshot(() => true)
    await Promise.resolve()
    // 等快照期间起新轮（roundEpoch 递增）：旧恢复不得再写回。
    void store.send('下一轮提问')
    await Promise.resolve()
    await Promise.resolve()
    gate.release?.()
    await restoring

    const kept = store.messages.find((item) => item.runId === 'run-old')
    expect(kept?.content).toBe('旧轮回答')
    expect(kept?.parts).toHaveLength(2)
    // 旧 run 的宿主未被快照改写（仍保留原段），也未新建同名权威宿主。
    const current = store.messages.filter((item) => item.runId === RUN)
    expect(current.some((item) => item.parts.some(
      (part) => part.kind === 'tool' && part.toolCallId === 'tc-stale'))).toBe(true)
  })

  it('409 无游标交接后不再进入准备中链：只恢复一次、无二次 probe/连接', async () => {
    const store = useAiStore()
    store.sessionId = 's-snap'
    store.historyLoaded = true
    const host = store.appendAssistantMessage('')
    host.runId = RUN
    store.messages = [host]
    store.activeRunId = RUN

    store.canAdoptDuplicateClientRequest(RUN, host.id)
    await vi.waitFor(() => expect(api.reattachRun).toHaveBeenCalledTimes(1))
    // 越过 AUTO_RECOVERY_DELAY_MS（400ms）：若误入 readiness 链，会再次 probe/恢复。
    await new Promise((resolve) => setTimeout(resolve, 600))

    expect(probe.probeReattach).toHaveBeenCalledTimes(1)
    expect(api.uiSnapshot).toHaveBeenCalledTimes(1)
    expect(api.reattachRun).toHaveBeenCalledTimes(1)
    expect(store.preparingRun).toBeNull()
  })

  it('重复轮准备中重试就绪：同样走快照 coveredSeq，不出现 0 锚点', async () => {
    const store = useAiStore()
    store.sessionId = 's-snap'
    store.historyLoaded = true
    const host = store.appendAssistantMessage('')
    host.runId = RUN
    store.messages = [host]
    store.activeRunId = RUN
    probe.probeReattach
      .mockResolvedValueOnce({status: 202, snapshotStatus: null, runStatus: null, preparing: null})
      .mockResolvedValue({status: 200, snapshotStatus: 'SUSPENDED', runStatus: 'SUSPENDED'})

    store.canAdoptDuplicateClientRequest(RUN, host.id)

    await vi.waitFor(() => expect(api.reattachRun).toHaveBeenCalledTimes(1), {timeout: 8000})
    expect(api.reattachRun.mock.calls[0]?.[2]).toMatchObject({lastSeq: '40'})
    expect(api.reattachRun.mock.calls.every((call) => call[2]?.lastSeq !== '0')).toBe(true)
  })

  it('有活连接时旧快照版本再次恢复必须重新 reissue：完成标记随连接失效清空', async () => {
    const runId = 'run-wholesale-live'
    const store = useAiStore()
    store.sessionId = 's-wholesale-live'
    api.runsCurrent.mockResolvedValue(runCurrent({runId}))
    store.historyLoaded = true
    store.messages = [staleHostFor(runId)]
    // 活连接（reattach 永不结算）持续在场：每次更换版本都会使旧连接失效并清掉该 run 的完成标记。
    api.reattachRun.mockImplementation(() => new Promise(() => {}))

    for (let version = 1; version <= 9; version += 1) {
      api.uiSnapshot.mockResolvedValue(autoView(runId, 's-wholesale-live', String(version), String(40 + version)))
      await store.restoreSuspendedSnapshot(() => true)
    }
    expect(api.reissueFrontendToolRequests).toHaveBeenCalledTimes(9)
    expect(store.hasLiveRunStream(runId)).toBe(true)

    // v1 的完成标记已被连接失效清掉：旧版本再次恢复必须重新 reissue（第 10 次），锚点回到 v1 的 coveredSeq。
    api.uiSnapshot.mockResolvedValue(autoView(runId, 's-wholesale-live', '1', '41'))
    await store.restoreSuspendedSnapshot(() => true)
    expect(api.reissueFrontendToolRequests).toHaveBeenCalledTimes(10)
    expect(store.runSeq[runId]).toBe('41')

    // v9 的完成标记同样在 v1 这次恢复的连接失效中被清掉：再次恢复必须重新 reissue（第 11 次），不得跳过。
    api.uiSnapshot.mockResolvedValue(autoView(runId, 's-wholesale-live', '9', '49'))
    await store.restoreSuspendedSnapshot(() => true)
    expect(api.reissueFrontendToolRequests).toHaveBeenCalledTimes(11)
    expect(store.runSeq[runId]).toBe('49')

    const calls = api.reissueFrontendToolRequests.mock.calls
    expect(calls[9]).toEqual([runId, {runEpoch: '3', snapshotVersion: '1'}])
    expect(calls[10]).toEqual([runId, {runEpoch: '3', snapshotVersion: '9'}])
  })

  it('无连接失效时完成缓存为 8 项 LRU：最旧版本淘汰、窗口内同版本幂等', async () => {
    const runId = 'run-wholesale-lru'
    const store = useAiStore()
    store.sessionId = 's-wholesale-lru'
    api.runsCurrent.mockResolvedValue(runCurrent({runId}))
    store.historyLoaded = true
    store.messages = [staleHostFor(runId)]
    // 连接立即结算：每次恢复后活动连接都已清理，invalidateRunConnection 早退，完成缓存不被清空。
    api.reattachRun.mockResolvedValue(undefined)
    const restoreSettled = async (version: string, covered: string): Promise<void> => {
      api.uiSnapshot.mockResolvedValue(autoView(runId, 's-wholesale-lru', version, covered))
      await store.restoreSuspendedSnapshot(() => true)
      await vi.waitFor(() => expect(store.hasLiveRunStream(runId)).toBe(false))
    }

    for (let version = 1; version <= 9; version += 1) {
      await restoreSettled(String(version), String(40 + version))
    }
    expect(api.reissueFrontendToolRequests).toHaveBeenCalledTimes(9)

    // v1 已被 8 项窗口淘汰：再次恢复走 reissue（第 10 次）。
    await restoreSettled('1', '41')
    expect(api.reissueFrontendToolRequests).toHaveBeenCalledTimes(10)

    // v9 仍在窗口内（同版本同 coveredSeq）：精确键幂等跳过，不重复 reissue。
    await restoreSettled('9', '49')
    expect(api.reissueFrontendToolRequests).toHaveBeenCalledTimes(10)
    expect(store.recoveryGap).toBeNull()
    expect(store.runSeq[runId]).toBe('49')
  })

  it('非法快照形状：pending 无 part 且无 seq 时二次恢复失败关闭、零推进', async () => {
    const runId = 'run-q1'
    const store = useAiStore()
    store.sessionId = 's-q1'
    api.runsCurrent.mockResolvedValue(runCurrent({runId}))
    store.historyLoaded = true
    const host = staleHostFor(runId)
    store.messages = [host]
    // 连接立即结算，第二次恢复才能走到 merge（有活连接会按同键幂等早退，测不到合并失败）。
    api.reattachRun.mockResolvedValue(undefined)
    api.uiSnapshot.mockResolvedValue(queuedView(runId, 's-q1', false))
    await store.restoreSuspendedSnapshot(() => true)
    await vi.waitFor(() => expect(store.hasLiveRunStream(runId)).toBe(false))
    expect(store.restoredPendingQueue.map((entry) => entry.toolCallId)).toEqual(['q-2'])

    // 人为构造**非生产快照形状**：pending 有第二张卡、parts 却没有它的段。
    // 展开队列卡会经 upsertToolPart 建出无 seq 段；正常后端帧总会同源建段，这里只锁失败关闭边界。
    store.revealNextRestoredPendingCard(runId)
    const revealed = host.parts.find((part) => part.kind === 'tool' && part.toolCallId === 'q-2')
    expect(revealed).toBeDefined()
    expect(revealed?.kind === 'tool' ? revealed.seq : 'unexpected').toBeUndefined()

    const runSeqBefore = store.runSeq[runId]
    const reissueBefore = api.reissueFrontendToolRequests.mock.calls.length
    const reattachBefore = api.reattachRun.mock.calls.length
    const historyBefore = api.history.mock.calls.length

    await store.restoreSuspendedSnapshot(() => true)

    expect(store.recoveryGap?.reason).toBe('snapshot-unavailable')
    expect(store.runSeq[runId]).toBe(runSeqBefore)
    expect(api.reissueFrontendToolRequests).toHaveBeenCalledTimes(reissueBefore)
    expect(api.reattachRun).toHaveBeenCalledTimes(reattachBefore)
    expect(api.history).toHaveBeenCalledTimes(historyBefore)
    expect(host.parts.filter((part) => part.kind === 'tool' && part.toolCallId === 'q-2')).toHaveLength(1)
  })

  it('合法快照：队列卡带 part 与 seq 时展开并二次恢复成功、无 gap 无重复', async () => {
    const runId = 'run-q2'
    const store = useAiStore()
    store.sessionId = 's-q2'
    api.runsCurrent.mockResolvedValue(runCurrent({runId}))
    store.historyLoaded = true
    const host = staleHostFor(runId)
    store.messages = [host]
    api.reattachRun.mockResolvedValue(undefined)
    api.uiSnapshot.mockResolvedValue(queuedView(runId, 's-q2', true))
    await store.restoreSuspendedSnapshot(() => true)
    await vi.waitFor(() => expect(store.hasLiveRunStream(runId)).toBe(false))
    expect(store.restoredPendingQueue.map((entry) => entry.toolCallId)).toEqual(['q-2'])

    store.revealNextRestoredPendingCard(runId)
    const toolIds = (): string[] => host.parts.flatMap((part) => part.kind === 'tool' ? [part.toolCallId] : [])
    expect(toolIds()).toEqual(['q-1', 'q-2', 'tc-auto'])
    expect(store.runSeq[runId]).toBe('40')
    expect(api.reissueFrontendToolRequests).toHaveBeenCalledTimes(1)

    // 同页再次恢复同一快照：段都带可证明 seq，合并不失败、不重复建段；完成键已存在不再 reissue。
    await store.restoreSuspendedSnapshot(() => true)
    await vi.waitFor(() => expect(store.hasLiveRunStream(runId)).toBe(false))

    expect(store.recoveryGap).toBeNull()
    expect(host.recoveryGap).not.toBe(true)
    expect(toolIds()).toEqual(['q-1', 'q-2', 'tc-auto'])
    const queuedCard = host.parts.find((part) => part.kind === 'tool' && part.toolCallId === 'q-2')
    expect(queuedCard?.kind === 'tool' ? queuedCard.args : undefined).toBe('{"step":2}')
    expect(store.runSeq[runId]).toBe('40')
    expect(api.reissueFrontendToolRequests).toHaveBeenCalledTimes(1)
    expect(api.reattachRun).toHaveBeenCalledTimes(2)
  })

  it('本地已应用序号高于 coveredSeq 时仍从 coveredSeq 重放，不取最大值', async () => {
    const store = useAiStore()
    store.sessionId = 's-snap'
    store.historyLoaded = true
    store.messages = [staleHost()]
    store.runSeq = { [RUN]: '99' }

    await store.restoreSuspendedSnapshot(() => true)

    expect(api.reattachRun.mock.calls[0]?.[2]).toMatchObject({ lastSeq: '40'})
    expect(store.runSeq[RUN]).toBe('40')
  })
})
