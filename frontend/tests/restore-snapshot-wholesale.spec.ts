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

  it('已完成快照去重有界：超过上限后最旧版本被淘汰，可重新恢复', async () => {
    const store = useAiStore()
    store.sessionId = 's-snap'
    store.historyLoaded = true
    store.messages = [staleHost()]
    const autoView = (version: string, covered: string) => snapshotView({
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
        batchIndex: 0, toolCallId: 'tc-auto', name: 'navigate_to', kind: 'FRONTEND',
        args: '{"page":"export"}', status: 'PENDING', req: true, executed: false,
        claimedAtMs: '0', claimedEpoch: '0'
      }]
    })

    api.uiSnapshot.mockResolvedValue(autoView('1', '41'))
    await store.restoreSuspendedSnapshot(() => true)
    api.uiSnapshot.mockResolvedValue(autoView('2', '42'))
    await store.restoreSuspendedSnapshot(() => true)
    api.uiSnapshot.mockResolvedValue(autoView('3', '43'))
    await store.restoreSuspendedSnapshot(() => true)
    api.uiSnapshot.mockResolvedValue(autoView('4', '44'))
    await store.restoreSuspendedSnapshot(() => true)
    api.uiSnapshot.mockResolvedValue(autoView('5', '45'))
    await store.restoreSuspendedSnapshot(() => true)
    api.uiSnapshot.mockResolvedValue(autoView('6', '46'))
    await store.restoreSuspendedSnapshot(() => true)
    api.uiSnapshot.mockResolvedValue(autoView('7', '47'))
    await store.restoreSuspendedSnapshot(() => true)
    api.uiSnapshot.mockResolvedValue(autoView('8', '48'))
    await store.restoreSuspendedSnapshot(() => true)
    api.uiSnapshot.mockResolvedValue(autoView('9', '49'))
    await store.restoreSuspendedSnapshot(() => true)
    expect(api.reissueFrontendToolRequests).toHaveBeenCalledTimes(9)

    // v1 已被上限淘汰：恢复它会重新走 reissue；v9 仍在最近窗口内：同版本幂等跳过。
    api.uiSnapshot.mockResolvedValue(autoView('1', '41'))
    await store.restoreSuspendedSnapshot(() => true)
    expect(api.reissueFrontendToolRequests).toHaveBeenCalledTimes(10)
    api.uiSnapshot.mockResolvedValue(autoView('9', '49'))
    await store.restoreSuspendedSnapshot(() => true)
    expect(api.reissueFrontendToolRequests).toHaveBeenCalledTimes(10)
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
