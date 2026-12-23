/**
 * F6 残留：刷新回放对"本地段仍 running / 进程内无占位 / 旁路无已决 id"的工具不得二次执行。
 *
 * <h2>用户实测缺陷链</h2>
 * 工具（`download_export_files` / `set_condition`）已经真的执行完，但回灌 POST 还在途、结果帧还没到 ——
 * 此刻刷新：
 * <ul>
 * <li>镜像里的段仍是 `running` ⇒ 不是"已决"，进不了回放保留的已决 id 旁路；</li>
 * <li>进程内 `frontendToolsInFlight` 是内存态，刷新即空；</li>
 * <li>`restoreInFlightRound` 清段 + `lastSeq=0` 全量重放 ⇒ 重放的 `frontend_tool_request`
 *   一路畅通 ⇒ **二次执行**（`download_export_files` 二次触发下载、`set_condition` 二次落库），
 *   而 409 只能拒绝回灌、撤不回已经发生的副作用。</li>
 * </ul>
 *
 * <h2>本文件锁住的口径</h2>
 * <ol>
 * <li>重放执行前用 `runs/current.pendingEntries` 对账：**按 toolCallId** 逐条判定，条目不存在的
 *   不牵连别的条目；已非 PENDING ⇒ 只补展示（重放的结果帧落段），不执行；</li>
 * <li>快照条目不可用（拿不到 pendingEntries）⇒ 有副作用工具保守不执行 + 可恢复提示，
 *   只读工具照旧执行（不能因为保守把无副作用的也停掉）。</li>
 * </ol>
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import type { AiRunCurrent, ChatMessage, ToolPart } from '@/types/ai'
import type { ToolPreflight } from '@/types/sse'
import { useAiStore } from '@/stores/ai'
import { isReadOnlyCard, isStartToolSubmitting } from '@/utils/blocks'
import { installIdentityFixture } from './ai-identity-fixture'
import { FakeLockManager } from './tab-ownership-fixtures'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  reattachRun: vi.fn(),
  chat: vi.fn(),
  cancel: vi.fn(),
  deleteHistory: vi.fn(),
  frontendToolResult: vi.fn(),
  confirm: vi.fn(),
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))

vi.mock('@/router', () => ({
  default: { push: async () => undefined },
  ROUTE_NAMES: new Proxy({}, { get: (_target, key) => String(key) })
}))

const frontendTools = vi.hoisted(() => ({ executeFrontendTool: vi.fn() }))
vi.mock('@/utils/frontend-tools', async (importOriginal) => ({
  ...(await importOriginal<object>()) as object,
  executeFrontendTool: frontendTools.executeFrontendTool
}))

const SUCCESS = { ok: true, outcome: 'ok' as const, availability: 'ok' as const, result: '已执行' }

function toolPart(message: ChatMessage, toolCallId: string): ToolPart | undefined {
  return message.parts.find((item): item is ToolPart => item.kind === 'tool' && item.toolCallId === toolCallId)
}

function requestFrame(
  toolCallId: string,
  name: string,
  runId: string,
  seq = '2',
  args = '{}'
) {
  return {
    type: 'frontend_tool_request' as const,
    toolCallId,
    name,
    args,
    timeoutSeconds: 120,
    runId,
    seq
  }
}

function resultFrame(toolCallId: string, name: string, runId: string, seq = '3') {
  return {
    type: 'frontend_tool_result' as const,
    toolCallId,
    name,
    executed: true,
    status: 'FRONTEND_RESULT',
    result: '已推进',
    runId,
    seq
  }
}

function snapshot(overrides: Partial<AiRunCurrent> = {}): AiRunCurrent {
  return {
    found: true,
    runId: 'run-gate',
    snapshotStatus: 'RUNNING',
    pendingEntries: [],
    unresolvedExternal: [],
    awaitingExternal: false,
    archiveMaxSeq: '0',
    ...overrides
  }
}

function entry(toolCallId: string, entryStatus: string, name = 'download_export_files') {
  return { toolCallId, entryStatus, kind: 'FRONTEND', name }
}

/** 造本轮宿主（用户提问 + 未收尾助手消息）。 */
function seedHost(store: ReturnType<typeof useAiStore>, runId: string): ChatMessage {
  const user: ChatMessage = {
    id: 'u-1',
    role: 'user',
    content: '把这一步推进下去',
    parts: [{ kind: 'text', seg: 0, text: '把这一步推进下去', streaming: false }],
    reasoning: '',
    toolRuns: [],
    pendingCall: null,
    streaming: false,
    done: true
  }
  store.messages.push(user)
  const host = store.appendAssistantMessage('')
  host.runId = runId
  host.parts = [{ kind: 'text', seg: 0, text: '好', streaming: true }]
  return host
}

beforeEach(() => {
  sessionStorage.clear()
  Object.defineProperty(navigator, 'locks', { value: new FakeLockManager(), configurable: true })
  setActivePinia(createPinia())
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.history.mockResolvedValue({ sessionId: 'x', count: 0, messages: [] })
  api.runsCurrent.mockResolvedValue(snapshot({ found: false, runId: null, snapshotStatus: null }))
  api.frontendToolResult.mockResolvedValue({})
  api.cancel.mockResolvedValue({ cancelled: true, alreadyCancelled: false })
  api.deleteHistory.mockResolvedValue({})
  api.reattachRun.mockImplementation(() => new Promise(() => {}))
  api.chat.mockImplementation(() => new Promise(() => {}))
  frontendTools.executeFrontendTool.mockReset()
  installIdentityFixture()
})

afterEach(() => {
  useAiStore().adoptFreshSession()
  Object.defineProperty(navigator, 'locks', { value: undefined, configurable: true })
})

describe('① 回放按 toolCallId 与快照对账：已非 PENDING 只补展示', () => {
  it('本地段仍 running + 快照 FRONTEND_RESULT ⇒ 零二次执行、零二次回灌，卡片由重放结果帧落成 succeeded', async () => {
    const store = useAiStore()
    store.sessionId = 's-gate'
    const host = seedHost(store, 'run-gate')
    // "执行完了但回灌 POST 在途" 的现场：段还是 running，旁路里没有它
    store.upsertToolPart(host, {
      toolCallId: 'tc-step',
      name: 'download_export_files',
      kind2: 'FRONTEND',
      status: 'running',
      args: '{"defCodes":["A"]}',
      requiresAction: false
    })

    api.reattachRun.mockImplementation((runId: string, handlers: { onFrame: (frame: unknown) => void }) => {
      handlers.onFrame({ type: 'start', runId, sessionId: 's-gate', seq: '1' })
      handlers.onFrame(requestFrame('tc-step', 'download_export_files', runId, '2', '{"defCodes":["A"]}'))
      // 结果帧让出给工具队列一拍：先让快照闸门读到「已决」并跳过执行，再由结果帧补展示。
      setTimeout(() => handlers.onFrame(resultFrame('tc-step', 'download_export_files', runId, '3')), 0)
      return new Promise(() => {})
    })

    void store.restoreInFlightRound(snapshot({
      pendingEntries: [entry('tc-step', 'FRONTEND_RESULT')]
    }))
    await flushPromises()
    await new Promise((resolve) => setTimeout(resolve, 20))

    // 零二次副作用：执行器一次都没被调用；也没有第二次回灌
    expect(frontendTools.executeFrontendTool).not.toHaveBeenCalled()
    expect(api.frontendToolResult).not.toHaveBeenCalled()
    // 展示面由重放的结果帧补齐（不是 running、也不留 pending 卡）
    expect(toolPart(host, 'tc-step')).toMatchObject({ status: 'succeeded' })
  })

  it('快照里只有一条已决、另一条不在快照里 ⇒ 只跳过已决那条，缺失的照常执行（逐条对账，不牵连）', async () => {
    const store = useAiStore()
    store.sessionId = 's-gate2'
    const host = seedHost(store, 'run-gate2')
    store.upsertToolPart(host, {
      toolCallId: 'tc-step',
      name: 'download_export_files',
      kind2: 'FRONTEND',
      status: 'running',
      args: '{"defCodes":["A"]}',
      requiresAction: false
    })
    store.upsertToolPart(host, {
      toolCallId: 'tc-cond',
      name: 'set_condition',
      kind2: 'FRONTEND',
      status: 'running',
      args: '{"defCode":"DEMO","conditions":{}}',
      requiresAction: false
    })
    frontendTools.executeFrontendTool.mockResolvedValue(SUCCESS)

    api.reattachRun.mockImplementation((runId: string, handlers: { onFrame: (frame: unknown) => void }) => {
      handlers.onFrame({ type: 'start', runId, sessionId: 's-gate2', seq: '1' })
      handlers.onFrame(requestFrame('tc-step', 'download_export_files', runId, '2', '{"defCodes":["A"]}'))
      handlers.onFrame(resultFrame('tc-step', 'download_export_files', runId, '3'))
      handlers.onFrame(requestFrame('tc-cond', 'set_condition', runId, '4', '{"defCode":"DEMO","conditions":{}}'))
      return new Promise(() => {})
    })

    void store.restoreInFlightRound(snapshot({
      runId: 'run-gate2',
      // 只给 tc-step：tc-cond 在这一版快照里"缺失"
      pendingEntries: [entry('tc-step', 'FRONTEND_RESULT')]
    }))
    await flushPromises()
    await vi.waitFor(() => expect(api.frontendToolResult).toHaveBeenCalledTimes(1))

    // 只有缺失的那条被执行（一次），已决那条零执行
    expect(frontendTools.executeFrontendTool).toHaveBeenCalledTimes(1)
    expect(frontendTools.executeFrontendTool.mock.calls[0]?.[0]).toMatchObject({ toolCallId: 'tc-cond' })
    expect(api.frontendToolResult).toHaveBeenCalledWith(
      expect.objectContaining({ toolCallId: 'tc-cond' }),
      expect.objectContaining({ headers: expect.any(Object) })
    )
  })
})

describe('③ 快照条目不可用：有副作用工具保守不执行 + 可恢复提示', () => {
  it('拿不到 pendingEntries ⇒ 写工具不执行并收敛为 unknown + 提示；只读工具照常执行', async () => {
    frontendTools.executeFrontendTool.mockResolvedValue(SUCCESS)

    const store = useAiStore()
    store.sessionId = 's-untrusted'
    const host = seedHost(store, 'run-u')
    store.upsertToolPart(host, {
      toolCallId: 'tc-write',
      name: 'set_condition',
      kind2: 'FRONTEND',
      status: 'running',
      args: '{"defCode":"DEMO","conditions":{}}',
      requiresAction: false
    })
    store.upsertToolPart(host, {
      toolCallId: 'tc-read',
      name: 'navigate_to',
      kind2: 'FRONTEND',
      status: 'running',
      args: '{"page":"export"}',
      requiresAction: false
    })

    api.reattachRun.mockImplementation((runId: string, handlers: { onFrame: (frame: unknown) => void }) => {
      handlers.onFrame({ type: 'start', runId, sessionId: 's-untrusted', seq: '1' })
      handlers.onFrame(requestFrame('tc-write', 'set_condition', runId, '2', '{"defCode":"DEMO","conditions":{}}'))
      handlers.onFrame(requestFrame('tc-read', 'navigate_to', runId, '4', '{"page":"export"}'))
      return new Promise(() => {})
    })

    // 快照条目清单不可用（读不到 / 形状不可信）
    void store.restoreInFlightRound(snapshot({
      runId: 'run-u',
      pendingEntries: undefined as unknown as AiRunCurrent['pendingEntries']
    }))
    await flushPromises()
    await vi.waitFor(() => expect(api.frontendToolResult).toHaveBeenCalledTimes(2))

    // 写工具零执行、段收敛（不留 running），并给出可恢复提示
    expect(frontendTools.executeFrontendTool).toHaveBeenCalledTimes(1)
    expect(frontendTools.executeFrontendTool.mock.calls[0]?.[0]).toMatchObject({ toolCallId: 'tc-read' })
    expect(toolPart(host, 'tc-write')?.status).toBe('unknown')
    expect(store.notice).not.toBeNull()
    expect(store.notice ?? '').toContain('刷新')
    // 只读工具照常执行并回灌
    expect(api.frontendToolResult).toHaveBeenCalledWith(
      expect.objectContaining({ toolCallId: 'tc-read' }),
      expect.objectContaining({ headers: expect.any(Object) })
    )
  })
})

const T4_IMPORT_SUBMISSION = {
  mode: 'EXCEL',
  defCodes: ['CURRENCY'],
  files: [{
    uploadFileId: 'upload-1',
    fileName: 'CURRENCY.xlsx',
    size: 12,
    type: 'UPLOAD',
    coveredDefCodes: ['CURRENCY']
  }],
  serverFiles: [{
    defCode: 'CURRENCY',
    fileName: 'CURRENCY.xlsx',
    fileType: 'UPLOAD',
    storageKey: 'storage-1'
  }]
}

function t4Preflight(submission?: unknown): ToolPreflight {
  return {
    target: {type: 'IMPORT'},
    impact: '开始导入预检',
    checks: [],
    reportHash: 'hash-t4',
    ...(submission !== undefined ? {submission} : {})
  }
}

describe('Task 4 · 历史 outcome 边界与 runs/current 提交快照恢复', () => {
  it('buildHistoryMessages 仅对两个启动工具补回 state.outcome，非启动工具不补', () => {
    const store = useAiStore()
    const built = store.buildHistoryMessages([{
      type: 'ASSISTANT',
      text: '',
      runId: 'run-history-outcome',
      toolCalls: [
        {id: 'exp-hist', type: 'function', name: 'start_export', arguments: '{"taskId":"7"}'},
        {id: 'pre-hist', type: 'function', name: 'start_precheck', arguments: '{"taskId":"7"}'},
        {id: 'task-hist', type: 'function', name: 'create_task', arguments: '{}'}
      ],
      toolCallStates: {
        'exp-hist': {
          status: 'EXECUTED',
          outcome: 'ok',
          kind: 'CONFIRM',
          decision: 'approved',
          submittedValues: JSON.stringify({
            taskId: '7',
            items: [{defCode: 'CURRENCY', conditions: {}}],
            revision: '4',
            fingerprint: 'fp-4'
          })
        },
        'pre-hist': {
          status: 'EXECUTED',
          outcome: 'ok',
          kind: 'CONFIRM',
          decision: 'approved',
          submittedValues: JSON.stringify(T4_IMPORT_SUBMISSION)
        },
        'task-hist': {
          status: 'EXECUTED',
          outcome: 'ok',
          kind: 'CONFIRM',
          decision: 'approved'
        }
      },
      segments: [
        {kind: 'tool', toolCallId: 'exp-hist', seq: '1'},
        {kind: 'tool', toolCallId: 'pre-hist', seq: '2'},
        {kind: 'tool', toolCallId: 'task-hist', seq: '3'}
      ]
    }] as never)

    const parts = built[0]?.parts.filter((part): part is ToolPart => part.kind === 'tool') ?? []
    const exportPart = parts.find((part) => part.toolCallId === 'exp-hist')
    const precheckPart = parts.find((part) => part.toolCallId === 'pre-hist')
    const taskPart = parts.find((part) => part.toolCallId === 'task-hist')
    expect(exportPart?.outcome).toBe('ok')
    expect(precheckPart?.outcome).toBe('ok')
    expect(taskPart?.outcome).toBeUndefined()
    expect(exportPart?.submittedValues).toMatchObject({taskId: '7', revision: '4', fingerprint: 'fp-4'})
    expect(precheckPart?.submittedValues).toEqual(T4_IMPORT_SUBMISSION)
  })

  it('runs/current APPROVED + 完整 preflight submission：合法 submission 写回快照并切只读，非法保持提交中', async () => {
    const store = useAiStore()
    store.sessionId = 's-task4-import'
    const host = seedHost(store, 'run-t4-import')
    store.upsertToolPart(host, {
      toolCallId: 'tc-precheck',
      name: 'start_precheck',
      kind2: 'CONFIRM',
      status: 'running',
      args: '{"taskId":"7"}',
      decision: 'approved',
      requiresAction: false
    })
    api.runsCurrent.mockResolvedValue(snapshot({
      runId: 'run-t4-import',
      pendingEntries: [{
        toolCallId: 'tc-precheck',
        entryStatus: 'APPROVED',
        kind: 'CONFIRM',
        name: 'start_precheck',
        arguments: '{"taskId":"7"}',
        preflight: t4Preflight(T4_IMPORT_SUBMISSION)
      }]
    }))
    await store.syncGateFromAuthority('tc-precheck')

    const accepted = toolPart(host, 'tc-precheck')
    expect(accepted?.submittedValues).toEqual(T4_IMPORT_SUBMISSION)
    expect(accepted?.preflight).toMatchObject({reportHash: 'hash-t4', submission: T4_IMPORT_SUBMISSION})
    expect(isStartToolSubmitting(accepted as ToolPart)).toBe(false)
    expect(isReadOnlyCard(accepted as ToolPart)).toBe(true)

    store.upsertToolPart(host, {
      toolCallId: 'tc-precheck-bad',
      name: 'start_precheck',
      kind2: 'CONFIRM',
      status: 'running',
      args: '{"taskId":"7"}',
      decision: 'approved',
      requiresAction: false
    })
    api.runsCurrent.mockResolvedValue(snapshot({
      runId: 'run-t4-import',
      pendingEntries: [{
        toolCallId: 'tc-precheck-bad',
        entryStatus: 'APPROVED',
        kind: 'CONFIRM',
        name: 'start_precheck',
        arguments: '{"taskId":"7"}',
        preflight: t4Preflight({mode: 'EXCEL'})
      }]
    }))
    await store.syncGateFromAuthority('tc-precheck-bad')

    const rejectedSnapshot = toolPart(host, 'tc-precheck-bad')
    expect(rejectedSnapshot?.submittedValues).toBeUndefined()
    expect(isStartToolSubmitting(rejectedSnapshot as ToolPart)).toBe(true)
    expect(isReadOnlyCard(rejectedSnapshot as ToolPart)).toBe(false)
  })

  it('runs/current APPROVED + confirmed arguments：EXPORT 从权威参数恢复快照并只读', async () => {
    const store = useAiStore()
    store.sessionId = 's-task4-export'
    const host = seedHost(store, 'run-t4-export')
    const confirmedItems = [{defCode: 'MERP_HTAX_SS_040', conditions: {taxRegimeCode: 'R2'}}]
    const confirmedArgs = JSON.stringify({
      taskId: '7',
      items: confirmedItems,
      currentValues: confirmedItems,
      schema: [],
      revision: '5',
      fingerprint: 'fp-5'
    })
    store.upsertToolPart(host, {
      toolCallId: 'tc-export',
      name: 'start_export',
      kind2: 'CONFIRM',
      status: 'running',
      args: JSON.stringify({
        taskId: '7',
        items: [{defCode: 'MERP_HTAX_SS_040', conditions: {taxRegimeCode: 'R1'}}],
        currentValues: [{defCode: 'MERP_HTAX_SS_040', conditions: {taxRegimeCode: 'R1'}}],
        schema: [],
        revision: '4',
        fingerprint: 'fp-4'
      }),
      decision: 'approved',
      requiresAction: false
    })
    api.runsCurrent.mockResolvedValue(snapshot({
      runId: 'run-t4-export',
      pendingEntries: [{
        toolCallId: 'tc-export',
        entryStatus: 'APPROVED',
        kind: 'CONFIRM',
        name: 'start_export',
        arguments: confirmedArgs
      }]
    }))
    await store.syncGateFromAuthority('tc-export')

    const accepted = toolPart(host, 'tc-export')
    expect(accepted?.args).toBe(confirmedArgs)
    expect(accepted?.submittedValues).toMatchObject({
      taskId: '7',
      items: confirmedItems,
      revision: '5',
      fingerprint: 'fp-5'
    })
    expect(isStartToolSubmitting(accepted as ToolPart)).toBe(false)
    expect(isReadOnlyCard(accepted as ToolPart)).toBe(true)
  })

  it('rebuildPendingCard 恢复 IMPORT preflight submission 并保持只读', () => {
    const store = useAiStore()
    const host = store.rebuildPendingCard({
      toolCallId: 'tc-rebuilt',
      entryStatus: 'PENDING',
      kind: 'CONFIRM',
      name: 'start_precheck',
      arguments: '{"taskId":"7"}',
      preflight: t4Preflight(T4_IMPORT_SUBMISSION)
    } as never, 'run-t4-rebuild')

    const part = toolPart(host, 'tc-rebuilt')
    expect(part?.submittedValues).toEqual(T4_IMPORT_SUBMISSION)
    expect(part?.preflight).toMatchObject({submission: T4_IMPORT_SUBMISSION})
    expect(part?.requiresAction).toBe(false)
    expect(isReadOnlyCard(part as ToolPart)).toBe(true)
  })
})
