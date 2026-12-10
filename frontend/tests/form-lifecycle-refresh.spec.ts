/**
 * 生成式表单与确认卡全生命周期恢复：
 * - 筛选卡提交值必须落段并随镜像回放（不只改显示层）；
 * - 回包丢失不得立刻回到可重复提交，先有界权威对账；
 * - 已决条目刷新后保持只读，多卡只补第一张真正未决卡；
 * - GF 提交回包丢失保持「已提交、结果待确认」。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { flushPromises } from '@vue/test-utils'
import type { AiRunCurrent, AiRunCurrentEntry, ChatMessage, ToolPart, UiSnapshotView } from '@/types/ai'
import { useAiStore } from '@/stores/ai'
import { ApiError } from '@/api/http'
import { ErrorCode } from '@/types/api'
import { mirrorStorageKey } from '@/utils/ai-identity'
import { loadFormDraft } from '@/utils/form-draft'
import { installIdentityFixture } from './ai-identity-fixture'
import { registerFrontendToolExecutor, unregisterFrontendToolExecutor } from '@/utils/frontend-tools'
import { useWorkspaceStore } from '@/stores/workspace'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  uiSnapshot: vi.fn(),
  getContext: vi.fn(),
  reattachRun: vi.fn(),
  frontendToolResult: vi.fn(),
  chat: vi.fn(),
  feedbackSubmit: vi.fn(),
  confirm: vi.fn(),
  cancel: vi.fn(),
  deleteHistory: vi.fn()
}))
vi.mock('@/api/ai', () => ({aiApi: api}))

const tasksApiMock = vi.hoisted(() => ({
  getTask: vi.fn(),
  selectDefs: vi.fn()
}))
vi.mock('@/api/tasks', () => ({tasksApi: tasksApiMock}))

const SESSION = 'sess-form-lifecycle'
/** 自动前端工具用例专用的 run 标识：不与恢复类用例共用，避免它们的快照锚点（模块级、按 runId 记）串到本组。 */
const AUTO_TOOL_RUN_ID = 'run-auto-tool'
const INITIAL = [{defCode: 'CURRENCY', conditions: {code: 'USD'}}]
const FINAL = [{defCode: 'CURRENCY', conditions: {code: 'EUR'}}]
const FORM_ARGS = JSON.stringify({
  form: {
    purpose: 'SELECT_DEFINITIONS',
    title: '选择配置项',
    fields: [{
      key: 'defCodes', label: '配置项', type: 'multi_select', required: true,
      options: [{value: 'A', label: '甲'}, {value: 'B', label: '乙'}], defaultValue: ['A']
    }]
  }
})

function filterArgs(items: unknown = INITIAL): string {
  return JSON.stringify({
    taskId: '7',
    items,
    currentValues: items,
    schema: [{
      defCode: 'CURRENCY',
      defName: '币种',
      level: 'GLOBAL',
      fields: [{key: 'code', label: '币种编码', control: 'EXACT_TEXT', required: false}]
    }],
    revision: '4',
    fingerprint: 'fp-4'
  })
}

function findPart(store: ReturnType<typeof useAiStore>, toolCallId: string): ToolPart | null {
  const hit = store.messages
      .flatMap((message) => message.parts)
      .find((part): part is ToolPart => part.kind === 'tool' && part.toolCallId === toolCallId)
  return hit ?? null
}

function armFilterConfirm(store: ReturnType<typeof useAiStore>, toolCallId = 'filter-1'): ChatMessage {
  store.sessionId = SESSION
  store.handleFrame({type: 'start', runId: 'run-1', sessionId: SESSION, seq: '1'})
  const assistant = store.appendAssistantMessage()
  store.handleFrame({
    type: 'confirm_request',
    toolCallId,
    name: 'start_export',
    args: filterArgs(),
    runId: 'run-1',
    seq: '2'
  })
  return assistant
}

function armGenerativeForm(store: ReturnType<typeof useAiStore>, toolCallId = 'gf-1'): void {
  store.sessionId = SESSION
  store.handleFrame({type: 'start', runId: 'run-1', sessionId: SESSION, seq: '1'})
  store.appendAssistantMessage()
  store.handleFrame({
    type: 'frontend_tool_request',
    toolCallId,
    name: 'generative_form',
    args: FORM_ARGS,
    timeoutSeconds: 120,
    runId: 'run-1',
    seq: '2'
  })
}

/** GF 选择卡（唯一的 defCodes/multi_select 字段，options=A/B）。 */
const SELECTION_FORM_ARGS = JSON.stringify({
  form: {
    purpose: 'SELECT_DEFINITIONS',
    fields: [{
      key: 'defCodes',
      label: '配置项',
      type: 'multi_select',
      required: true,
      options: [{value: 'A', label: '甲'}, {value: 'B', label: '乙'}],
      defaultValue: ['A']
    }]
  }
})

function armSelectionForm(store: ReturnType<typeof useAiStore>, toolCallId = 'gf-sel-1', runId = 'run-1'): void {
  store.sessionId = SESSION
  store.handleFrame({type: 'start', runId, sessionId: SESSION, seq: '1'})
  store.appendAssistantMessage()
  store.handleFrame({
    type: 'frontend_tool_request',
    toolCallId,
    name: 'generative_form',
    args: SELECTION_FORM_ARGS,
    timeoutSeconds: 120,
    runId,
    seq: '2'
  })
}

function bindExportTask(taskId = '7', selectedDefs: string[] = ['A']): void {
  useWorkspaceStore().enterPage({
    pageId: 'export',
    page: 'export',
    taskType: 'EXPORT',
    step: 'SELECT_DEFS',
    taskId,
    selectedDefs,
    selectionInitialized: true
  })
}

function authoritativeTask(taskId: number, codes: string[]): Record<string, unknown> {
  return {
    id: taskId,
    type: 'EXPORT',
    status: 'ACTIVE',
    currentStep: 'SELECT_DEFS',
    items: codes.map((defCode) => ({defCode}))
  }
}

function submittedDefCodes(call: unknown): string[] {
  const body = call as {result?: unknown}
  const parsed = JSON.parse(String(body.result)) as {defCodes?: unknown}
  return Array.isArray(parsed.defCodes) ? parsed.defCodes.map((code) => String(code)) : []
}

function armTwoGenerativeForms(
    store: ReturnType<typeof useAiStore>,
    ids: [string, string] = ['gf-1', 'gf-2']
): void {
  store.sessionId = SESSION
  store.handleFrame({type: 'start', runId: 'run-1', sessionId: SESSION, seq: '1'})
  store.appendAssistantMessage()
  ids.forEach((toolCallId, index) => {
    store.handleFrame({
      type: 'frontend_tool_request',
      toolCallId,
      name: 'generative_form',
      args: FORM_ARGS,
      timeoutSeconds: 120,
      runId: 'run-1',
      seq: String(index + 2)
    })
  })
}

/** 同轮两张生成式表单的历史投影：历史尚未结算，两张都仍是 PENDING。 */
function historyGenerativeRound(toolCallIds: string[]): Record<string, unknown> {
  const states: Record<string, unknown> = {}
  for (const id of toolCallIds) {
    states[id] = {status: 'PENDING', kind: 'FRONTEND'}
  }
  return {
    type: 'ASSISTANT',
    text: '请填写。',
    runId: 'run-1',
    entryId: 'entry-gf-run-1',
    segments: [
      {kind: 'text', text: '请填写。', seq: '1'},
      ...toolCallIds.map((id, index) => ({kind: 'tool', toolCallId: id, seq: String(index + 2)}))
    ],
    toolCalls: toolCallIds.map((id) => ({
      id,
      type: 'function',
      name: 'generative_form',
      arguments: FORM_ARGS
    })),
    toolCallStates: states
  }
}

function generativeEntry(toolCallId: string, entryStatus: string, batchIndex: number): AiRunCurrentEntry {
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
    coveredSeq: '3'
  } as AiRunCurrent
}

/**
 * 与 {@link suspendedGenerativeSnapshot} 同源的权威 UI 快照（run-1/coveredSeq 3）。
 *
 * <p>取消/终态必须由快照条目投影（`FRONTEND_CANCELLED → cancelled`），不能用 runs/current 的非
 * PENDING 终态去改已物化卡 —— 那是未批准的“可选 C”路径。
 */
function generativeSnapshotView(entries: AiRunCurrentEntry[]): UiSnapshotView {
  return {
    runId: 'run-1',
    sessionId: SESSION,
    runEpoch: '1',
    snapshotVersion: '1',
    coveredSeq: '3',
    status: 'SUSPENDED',
    parts: entries.map((entry, index) => ({
      kind: 'tool',
      toolCallId: entry.toolCallId,
      seq: String(index + 2),
      tool: {
        name: entry.name,
        kind: entry.kind,
        args: entry.arguments ?? '{}',
        status: entry.entryStatus,
        executed: false,
        result: null
      }
    })),
    pending: entries.map((entry, index) => ({
      batchIndex: entry.batchIndex ?? index,
      toolCallId: entry.toolCallId,
      name: entry.name,
      kind: entry.kind,
      args: entry.arguments ?? '{}',
      status: entry.entryStatus,
      req: true,
      executed: false,
      claimedAtMs: '0',
      claimedEpoch: '0'
    })),
    terminal: null
  } as UiSnapshotView
}

function historyConfirmRound(toolCallIds: string[]): Record<string, unknown> {
  const states: Record<string, unknown> = {}
  for (const id of toolCallIds) {
    states[id] = {status: 'PENDING', kind: 'CONFIRM'}
  }
  return {
    type: 'ASSISTANT',
    text: '请确认筛选条件。',
    runId: 'run-1',
    entryId: 'entry-run-1',
    segments: [
      {kind: 'text', text: '请确认筛选条件。', seq: '1'},
      ...toolCallIds.map((id, index) => ({kind: 'tool', toolCallId: id, seq: String(index + 2)}))
    ],
    toolCalls: toolCallIds.map((id) => ({
      id,
      type: 'function',
      name: 'start_export',
      arguments: filterArgs()
    })),
    toolCallStates: states
  }
}

beforeEach(() => {
  sessionStorage.clear()
  setActivePinia(createPinia())
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.health.mockResolvedValue({available: true, code: 'AI_AVAILABLE', model: 'm', baseUrl: 'b'})
  api.history.mockResolvedValue({sessionId: SESSION, count: 0, messages: []})
  api.runsCurrent.mockResolvedValue({
    found: false,
    runId: null,
    snapshotStatus: null,
    pendingEntries: [],
    unresolvedExternal: [],
    awaitingExternal: false,
    coveredSeq: null
  } as AiRunCurrent)
  api.getContext.mockResolvedValue({
    sessionId: SESSION,
    model: 'm',
    turnNo: 0,
    measuredAtMs: null,
    limitTokens: 128000,
    usedTokens: 0,
    percent: null,
    source: 'none',
    estimated: false,
    breakdown: [],
    compaction: {level: 'none', compactedTurns: 0, lostTokens: 0, lastAtMs: null, reason: null, circuit: 'closed', fuseFails: 0}
  })
  api.reattachRun.mockImplementation(() => new Promise(() => {}))
  api.frontendToolResult.mockResolvedValue({accepted: true})
  tasksApiMock.getTask.mockReset()
  tasksApiMock.selectDefs.mockReset()
  api.uiSnapshot.mockRejectedValue(new Error('snapshot unavailable'))
  installIdentityFixture()
})

afterEach(() => {
  vi.useRealTimers()
  sessionStorage.clear()
})

/**
 * 模块级恢复现场复位（逐 describe 使用）。
 *
 * <p>`completedSnapshotRestores`、在途连接登记（`activeStreamRunId`/`currentAbort`）与驱动所有权
 * 都是**模块级**变量，不随 `setActivePinia(createPinia())` 复位：前一个 it 留下的活连接会让
 * `restoreRunFromSnapshot` 在 `currentAbort !== abortAtEntry` 处丢弃本次快照（卡不建、历史不落）。
 * 用既有入口收尾旧传输并 forget 该 run 的恢复幂等键/驱动，使恢复类用例各自从初态起跑。
 */
function resetModuleRecoveryState(): void {
  const store = useAiStore()
  // 新 pinia 会把 store 里的 `activeStreamRunId` 置空，但模块级 `currentAbort` 仍是上一个 it 的传输；
  // 显式按“当前登记 run（可能为空）”收尾，才能同时覆盖这两种残留。
  store.invalidateRunConnection(store.activeStreamRunId ?? '')
  store.forgetRunStreamDrive()
}

describe('筛选卡提交值落段', () => {
  it('确认带筛选输入：提交值写入工具段（只读回放来源），决策同时落段', async () => {
    const store = useAiStore()
    armFilterConfirm(store)
    api.confirm.mockResolvedValue({})

    await store.confirm(true, undefined, 'filter-1', {
      taskId: '7',
      items: FINAL,
      revision: '5',
      fingerprint: 'fp-5'
    })

    const part = findPart(store, 'filter-1')
    expect(api.confirm).toHaveBeenCalledTimes(1)
    expect(part).toMatchObject({status: 'running', decision: 'approved', requiresAction: false})
    expect(part?.decidedAt).toEqual(expect.any(Number))
    expect(part?.submittedValues).toEqual({
      taskId: '7',
      items: FINAL,
      revision: '5',
      fingerprint: 'fp-5'
    })
  })
})

describe('确认 POST 回包丢失', () => {
  it('网络失败不立即回到可重复提交：进入有界对账，按权威快照落真实裁决', async () => {
    vi.useFakeTimers()
    try {
      const store = useAiStore()
      armFilterConfirm(store)
      api.confirm.mockRejectedValue(new ApiError('Network Error', 0, 'NETWORK_ERROR', null))
      api.runsCurrent.mockResolvedValue({
        found: true,
        runId: 'run-1',
        snapshotStatus: 'SUSPENDED',
        pendingEntries: [{
          toolCallId: 'filter-1',
          entryStatus: 'APPROVED',
          kind: 'CONFIRM',
          name: 'start_export',
          arguments: filterArgs(FINAL),
          req: true
        }],
        unresolvedExternal: [],
        awaitingExternal: true,
        coveredSeq: '2'
      } as AiRunCurrent)

      await store.confirm(true, undefined, 'filter-1', {
        taskId: '7',
        items: FINAL,
        revision: '5',
        fingerprint: 'fp-5'
      })

      // 不写乐观裁决、也不撤成可重试：段回待决 + 提交态 syncing（按钮禁用）。
      expect(findPart(store, 'filter-1')).toMatchObject({status: 'pending', requiresAction: true})
      expect(findPart(store, 'filter-1')?.submittedValues).toBeUndefined()
      expect(store.gateSubmissionOf('filter-1')?.syncing).toBe(true)
      expect(api.confirm).toHaveBeenCalledTimes(1)

      // 同 toolCallId 再点被源头防重短路（不回退成可重复提交）。
      await store.confirm(true, undefined, 'filter-1', {
        taskId: '7',
        items: FINAL,
        revision: '5',
        fingerprint: 'fp-5'
      })
      expect(api.confirm).toHaveBeenCalledTimes(1)

      await vi.advanceTimersByTimeAsync(3000)
      expect(api.runsCurrent).toHaveBeenCalledTimes(1)
      expect(findPart(store, 'filter-1')).toMatchObject({
        status: 'running',
        decision: 'approved',
        requiresAction: false
      })
      expect(store.gateSubmissionOf('filter-1')).toBeNull()
    } finally {
      vi.useRealTimers()
    }
  })
})

describe('刷新恢复已决确认卡', () => {
  beforeEach(resetModuleRecoveryState)
  it('快照已批准 + 历史仍是待决：卡落只读已批准，未决的第二张才重建为可操作', async () => {
    const store = useAiStore()
    store.sessionId = SESSION
    api.history.mockResolvedValue({
      sessionId: SESSION,
      count: 2,
      messages: [
        {type: 'USER', text: '按币种导出'},
        historyConfirmRound(['c1', 'c2'])
      ]
    })
    sessionStorage.setItem(mirrorStorageKey(SESSION), JSON.stringify({
      v: 2,
      savedAt: 1,
      lastRunId: 'run-1',
      inFlight: true,
      messages: [
        {
          id: 'u-1',
          role: 'user',
          content: '按币种导出',
          parts: [{kind: 'text', seg: 0, text: '按币种导出', streaming: false}],
          reasoning: '',
          toolRuns: [],
          pendingCall: null,
          streaming: false,
          done: true
        },
        {
          id: 'a-1',
          role: 'assistant',
          runId: 'run-1',
          content: '请确认筛选条件。',
          parts: [
            {kind: 'text', seg: 0, seq: '1', text: '请确认筛选条件。', streaming: false},
            {
              kind: 'tool',
              seg: 1,
              seq: '2',
              toolCallId: 'c1',
              name: 'start_export',
              kind2: 'CONFIRM',
              status: 'running',
              args: filterArgs(),
              result: '',
              decision: 'approved',
              decidedAt: 1_700_000_000_000,
              requiresAction: false
            },
            {
              kind: 'tool',
              seg: 2,
              seq: '3',
              toolCallId: 'c2',
              name: 'start_export',
              kind2: 'CONFIRM',
              status: 'pending',
              args: filterArgs(),
              result: '',
              requiresAction: true
            }
          ],
          reasoning: '',
          toolRuns: [],
          pendingCall: null,
          streaming: true,
          done: false
        }
      ]
    }))
    api.runsCurrent.mockResolvedValue({
      found: true,
      runId: 'run-1',
      snapshotStatus: 'SUSPENDED',
      pendingEntries: [
        {
          toolCallId: 'c1',
          entryStatus: 'APPROVED',
          kind: 'CONFIRM',
          name: 'start_export',
          arguments: filterArgs(FINAL),
          req: true,
          batchIndex: 0
        },
        {
          toolCallId: 'c2',
          entryStatus: 'PENDING',
          kind: 'CONFIRM',
          name: 'start_export',
          arguments: filterArgs(),
          req: true,
          batchIndex: 1
        }
      ],
      unresolvedExternal: [],
      awaitingExternal: true,
      coveredSeq: '3'
    } as AiRunCurrent)
    api.uiSnapshot.mockResolvedValue({
      runId: 'run-1',
      sessionId: SESSION,
      runEpoch: '1',
      snapshotVersion: '1',
      coveredSeq: '3',
      status: 'SUSPENDED',
      parts: [
        {kind: 'text', text: '请确认筛选条件。', seq: '1'},
        {
          kind: 'tool',
          toolCallId: 'c1',
          seq: '2',
          tool: {
            name: 'start_export',
            kind: 'CONFIRM',
            args: filterArgs(FINAL),
            status: 'APPROVED',
            executed: false,
            result: ''
          }
        },
        {
          kind: 'tool',
          toolCallId: 'c2',
          seq: '3',
          tool: {
            name: 'start_export',
            kind: 'CONFIRM',
            args: filterArgs(),
            status: 'PENDING',
            executed: false,
            result: ''
          }
        }
      ],
      pending: [
        {
          batchIndex: 0,
          toolCallId: 'c1',
          name: 'start_export',
          kind: 'CONFIRM',
          args: filterArgs(FINAL),
          status: 'APPROVED',
          decision: 'approved',
          decidedAt: '1700000000000',
          req: true,
          executed: false,
          claimedAtMs: '0',
          claimedEpoch: '0'
        },
        {
          batchIndex: 1,
          toolCallId: 'c2',
          name: 'start_export',
          kind: 'CONFIRM',
          args: filterArgs(),
          status: 'PENDING',
          req: true,
          executed: false,
          claimedAtMs: '0',
          claimedEpoch: '0'
        }
      ],
      terminal: null
    })

    await store.loadHistory()

    expect(findPart(store, 'c1')).toMatchObject({
      status: 'running',
      decision: 'approved',
      decidedAt: 1_700_000_000_000,
      requiresAction: false
    })
    expect(findPart(store, 'c1')?.args).toBe(filterArgs(FINAL))
    expect(findPart(store, 'c2')).toMatchObject({status: 'pending', requiresAction: true})
    expect(store.pendingConfirms.map((part) => part.toolCallId)).toEqual(['c2'])
  })
})

describe('生成式表单提交回包丢失', () => {
  beforeEach(resetModuleRecoveryState)
  it('网络失败保持只读已提交，不回到可编辑，也不重复发送', async () => {
    const store = useAiStore()
    armGenerativeForm(store)
    api.frontendToolResult.mockRejectedValue(new ApiError('Network Error', 0, 'NETWORK_ERROR', null))

    await store.submitGenerativeForm({defCodes: ['B']})

    const part = findPart(store, 'gf-1')
    expect(store.activeForm?.status).toBe('submitted')
    expect(part).toMatchObject({status: 'pending', requiresAction: false})
    expect(part?.submittedValues).toEqual({defCodes: ['B']})
    expect(part?.reason).toBeTruthy()
    expect(api.frontendToolResult).toHaveBeenCalledTimes(1)

    await store.submitGenerativeForm({defCodes: ['B']})
    expect(api.frontendToolResult).toHaveBeenCalledTimes(1)
  })
})

describe('GF 选择卡提交后的只读同步', () => {
  it('提交卡片最终集合后只读刷新任务，不再调用 select-defs 二次保存', async () => {
    const store = useAiStore()
    bindExportTask('7', ['A'])
    tasksApiMock.getTask.mockResolvedValue(authoritativeTask(7, ['B']))
    armSelectionForm(store)

    await store.submitGenerativeForm({defCodes: ['B']})
    await flushPromises()

    expect(api.frontendToolResult).toHaveBeenCalledTimes(1)
    expect(submittedDefCodes(api.frontendToolResult.mock.calls[0]?.[0])).toEqual(['B'])
    expect(tasksApiMock.selectDefs).not.toHaveBeenCalled()
    expect(tasksApiMock.getTask).toHaveBeenCalledWith('7')
    expect(useWorkspaceStore().selectedDefs).toEqual(['B'])
    expect(useWorkspaceStore().selectionInitialized).toBe(true)
    expect(store.activeForm?.status).toBe('submitted')
    const segments = store.messages.flatMap((message) => message.parts)
    expect(segments.some((part) => part.kind === 'tool'
        && (part.name.startsWith('host-def-select') || part.toolCallId.startsWith('host-def-select-')))).toBe(false)
  })

  it('保存已成功但权威刷新失败：不误报保存失败、不重复写库', async () => {
    const store = useAiStore()
    bindExportTask('7', ['A'])
    tasksApiMock.getTask.mockRejectedValue(new Error('GET /tasks/7 500'))
    armSelectionForm(store)

    await store.submitGenerativeForm({defCodes: ['B']})
    await flushPromises()

    expect(api.frontendToolResult).toHaveBeenCalledTimes(1)
    expect(tasksApiMock.getTask).toHaveBeenCalledWith('7')
    expect(tasksApiMock.selectDefs).not.toHaveBeenCalled()
    expect(store.activeForm?.status).toBe('submitted')
    expect(store.activeForm?.error).toBeNull()
    expect(String(store.notice ?? '')).not.toContain('保存失败')
  })

  it('任务切换后迟到的权威任务响应不写入新任务', async () => {
    const store = useAiStore()
    bindExportTask('7', ['A'])
    let resolveTask!: (value: Record<string, unknown>) => void
    tasksApiMock.getTask.mockImplementation(() => new Promise((resolve) => {
      resolveTask = resolve
    }))
    armSelectionForm(store)

    await store.submitGenerativeForm({defCodes: ['B']})
    await flushPromises()
    expect(tasksApiMock.getTask).toHaveBeenCalledWith('7')

    bindExportTask('8', ['A'])
    resolveTask(authoritativeTask(7, ['B']))
    await flushPromises()

    expect(useWorkspaceStore().taskId).toBe('8')
    expect(useWorkspaceStore().selectedDefs).toEqual(['A'])
  })

  it('权威任务仍是旧集合时不回写镜像，避免覆盖刚提交的选择', async () => {
    const store = useAiStore()
    bindExportTask('7', ['A'])
    tasksApiMock.getTask.mockResolvedValue(authoritativeTask(7, ['A']))
    armSelectionForm(store)

    await store.submitGenerativeForm({defCodes: ['B']})
    await new Promise((resolve) => setTimeout(resolve, 700))
    await flushPromises()

    expect(api.frontendToolResult).toHaveBeenCalledTimes(1)
    expect(tasksApiMock.selectDefs).not.toHaveBeenCalled()
    expect(tasksApiMock.getTask.mock.calls.length).toBeGreaterThan(1)
    expect(useWorkspaceStore().selectedDefs).toEqual(['A'])
  })

  it('结算晚于回包：有界刷新读到新集合后同步镜像', async () => {
    const store = useAiStore()
    bindExportTask('7', ['A'])
    tasksApiMock.getTask
        .mockResolvedValueOnce(authoritativeTask(7, ['A']))
        .mockResolvedValue(authoritativeTask(7, ['B']))
    armSelectionForm(store)

    await store.submitGenerativeForm({defCodes: ['B']})
    await new Promise((resolve) => setTimeout(resolve, 700))
    await flushPromises()

    expect(tasksApiMock.selectDefs).not.toHaveBeenCalled()
    expect(useWorkspaceStore().selectedDefs).toEqual(['B'])
  })

  it('同任务两次提交乱序：旧同步响应不覆盖新选择', async () => {
    const store = useAiStore()
    bindExportTask('7', ['A'])
    let resolveOld!: (value: Record<string, unknown>) => void
    tasksApiMock.getTask
        .mockImplementationOnce(() => new Promise((resolve) => {
          resolveOld = resolve
        }))
        .mockResolvedValue(authoritativeTask(7, ['A', 'B']))

    armSelectionForm(store, 'gf-sel-1')
    await store.submitGenerativeForm({defCodes: ['B']})
    await flushPromises()
    expect(tasksApiMock.getTask).toHaveBeenCalledTimes(1)

    armSelectionForm(store, 'gf-sel-2', 'run-2')
    await store.submitGenerativeForm({defCodes: ['A', 'B']})
    await flushPromises()
    expect(useWorkspaceStore().selectedDefs).toEqual(['A', 'B'])

    resolveOld(authoritativeTask(7, ['B']))
    await flushPromises()

    expect(useWorkspaceStore().selectedDefs).toEqual(['A', 'B'])
    expect(tasksApiMock.selectDefs).not.toHaveBeenCalled()
  })

  it('A 任务同步在途时 B 任务提交：A 仍完成镜像且互不写串', async () => {
    const store = useAiStore()
    bindExportTask('7', ['A'])
    let resolveA!: (value: Record<string, unknown>) => void
    tasksApiMock.getTask.mockImplementation((id: string) => (
      id === '7'
        ? new Promise((resolve) => {
          resolveA = resolve
        })
        : Promise.resolve(authoritativeTask(8, ['B']))
    ))

    armSelectionForm(store, 'gf-sel-a', 'run-a')
    await store.submitGenerativeForm({defCodes: ['A', 'B']})
    await flushPromises()
    expect(tasksApiMock.getTask).toHaveBeenCalledTimes(1)

    // B 任务的提交只作废 B 自己的旧同步，不得取消 A 仍为最新的同步
    bindExportTask('8', ['B'])
    armSelectionForm(store, 'gf-sel-b', 'run-b')
    await store.submitGenerativeForm({defCodes: ['B']})
    await flushPromises()
    expect(useWorkspaceStore().selectedDefs).toEqual(['B'])

    // 回到 A：A 的只读 GET 仍在途，迟到返回必须能完成 A 的镜像
    bindExportTask('7', ['A'])
    resolveA(authoritativeTask(7, ['A', 'B']))
    await flushPromises()

    expect(useWorkspaceStore().selectedDefs).toEqual(['A', 'B'])
    expect(tasksApiMock.selectDefs).not.toHaveBeenCalled()
  })

  it('会话切换清理选择同步代次：旧会话的迟到响应不再写工作区', async () => {
    const store = useAiStore()
    bindExportTask('7', ['A'])
    let resolveA!: (value: Record<string, unknown>) => void
    tasksApiMock.getTask.mockImplementation(() => new Promise((resolve) => {
      resolveA = resolve
    }))

    armSelectionForm(store, 'gf-sel-a', 'run-a')
    await store.submitGenerativeForm({defCodes: ['A', 'B']})
    await flushPromises()

    // 可真实构造的会话切换边界（单例 store 不并存两个 session）
    store.adoptFreshSession()
    resolveA(authoritativeTask(7, ['A', 'B']))
    await flushPromises()

    expect(useWorkspaceStore().selectedDefs).toEqual(['A'])
    expect(tasksApiMock.selectDefs).not.toHaveBeenCalled()
  })

  it('提交被 400 拒绝时保留可编辑卡，不刷新任务也不二次保存', async () => {
    const store = useAiStore()
    bindExportTask('7', ['A'])
    armSelectionForm(store)
    api.frontendToolResult.mockRejectedValue(new ApiError(
        'rejected', 400, ErrorCode.FORM_RESULT_REJECTED, {reasons: ['defCodes 非法'], issues: []}
    ))

    await store.submitGenerativeForm({defCodes: ['B']})
    await flushPromises()

    expect(store.activeForm?.status).toBe('filling')
    expect(tasksApiMock.getTask).not.toHaveBeenCalled()
    expect(tasksApiMock.selectDefs).not.toHaveBeenCalled()
    expect(store.messages.flatMap((message) => message.parts)
        .some((part) => part.kind === 'tool' && part.name === 'start_export')).toBe(false)
  })
})

describe('刷新收敛未受理的本地尝试', () => {
  beforeEach(resetModuleRecoveryState)
  it('GF 提交回包丢失：权威仍 PENDING 且本地已有提交证据 ⇒ 刷新后保持只读待确认，证据不被改写', async () => {
    const store = useAiStore()
    store.sessionId = SESSION
    api.history.mockResolvedValue({
      sessionId: SESSION,
      count: 2,
      messages: [
        {type: 'USER', text: '填一下'},
        {
          type: 'ASSISTANT',
          text: '请填写。',
          runId: 'run-1',
          entryId: 'entry-gf',
          segments: [
            {kind: 'text', text: '请填写。', seq: '1'},
            {kind: 'tool', toolCallId: 'gf-1', seq: '2'}
          ],
          toolCalls: [{id: 'gf-1', type: 'function', name: 'generative_form', arguments: FORM_ARGS}],
          toolCallStates: {['gf-1']: {status: 'PENDING', kind: 'FRONTEND'}}
        }
      ]
    })
    sessionStorage.setItem(mirrorStorageKey(SESSION), JSON.stringify({
      v: 2,
      savedAt: 1,
      lastRunId: 'run-1',
      inFlight: true,
      messages: [
        {
          id: 'u-1',
          role: 'user',
          content: '填一下',
          parts: [{kind: 'text', seg: 0, text: '填一下', streaming: false}],
          reasoning: '',
          toolRuns: [],
          pendingCall: null,
          streaming: false,
          done: true
        },
        {
          id: 'a-1',
          role: 'assistant',
          runId: 'run-1',
          content: '请填写。',
          parts: [
            {kind: 'text', seg: 0, seq: '1', text: '请填写。', streaming: false},
            {
              kind: 'tool',
              seg: 1,
              seq: '2',
              toolCallId: 'gf-1',
              name: 'generative_form',
              kind2: 'FRONTEND',
              status: 'pending',
              args: FORM_ARGS,
              result: '',
              submittedValues: {defCodes: ['B']},
              decidedAt: 1_700_000_000_000,
              requiresAction: false
            }
          ],
          reasoning: '',
          toolRuns: [],
          pendingCall: null,
          streaming: true,
          done: false
        }
      ]
    }))
    api.runsCurrent.mockResolvedValue({
      found: true,
      runId: 'run-1',
      snapshotStatus: 'SUSPENDED',
      pendingEntries: [{
        toolCallId: 'gf-1',
        entryStatus: 'PENDING',
        kind: 'FRONTEND',
        name: 'generative_form',
        arguments: FORM_ARGS,
        req: true,
        batchIndex: 0
      }],
      unresolvedExternal: [],
      awaitingExternal: true,
      coveredSeq: '2'
    } as AiRunCurrent)

    await store.loadHistory()

    const part = findPart(store, 'gf-1')
    // 未知提交 = 只读待确认：不得因权威仍 PENDING 而重新开放编辑、清除提交证据或重造草稿。
    expect(part).toMatchObject({status: 'pending', requiresAction: false})
    expect(part?.submittedValues).toEqual({defCodes: ['B']})
    expect(part?.decidedAt).toBe(1_700_000_000_000)
    expect(store.activeForm).toBeNull()
    expect(loadFormDraft('gf-1')).toBeNull()

    // 刷新写回的镜像同样保持只读提交事实与证据。
    store.writeMirrorNow()
    const mirror = JSON.parse(sessionStorage.getItem(mirrorStorageKey(SESSION)) ?? '{}') as {
      messages?: Array<{parts?: Array<Record<string, unknown>>}>
    }
    const mirrored = mirror.messages
      ?.flatMap((message) => message.parts ?? [])
      .find((candidate) => candidate.kind === 'tool' && candidate.toolCallId === 'gf-1')
    expect(mirrored?.submittedValues).toEqual({defCodes: ['B']})
    expect(mirrored?.requiresAction).toBe(false)

    await store.loadHistory()
    expect(store.activeForm).toBeNull()
    expect(findPart(store, 'gf-1')?.submittedValues).toEqual({defCodes: ['B']})
    expect(findPart(store, 'gf-1')?.decidedAt).toBe(1_700_000_000_000)
  })

  it('筛选确认回包丢失：权威仍 PENDING + 本地有提交证据 ⇒ 保持只读待确认，不回退可重复提交', async () => {
    const store = useAiStore()
    store.sessionId = SESSION
    api.history.mockResolvedValue({
      sessionId: SESSION,
      count: 2,
      messages: [
        {type: 'USER', text: '按币种导出'},
        {
          type: 'ASSISTANT',
          text: '请确认筛选条件。',
          runId: 'run-1',
          entryId: 'entry-filter-pending',
          segments: [
            {kind: 'text', text: '请确认筛选条件。', seq: '1'},
            {kind: 'tool', toolCallId: 'filter-1', seq: '2'}
          ],
          toolCalls: [{id: 'filter-1', type: 'function', name: 'start_export', arguments: filterArgs()}],
          toolCallStates: {['filter-1']: {status: 'PENDING', kind: 'CONFIRM'}}
        }
      ]
    })
    sessionStorage.setItem(mirrorStorageKey(SESSION), JSON.stringify({
      v: 2,
      savedAt: 1,
      lastRunId: 'run-1',
      inFlight: true,
      messages: [
        {
          id: 'u-1',
          role: 'user',
          content: '按币种导出',
          parts: [{kind: 'text', seg: 0, text: '按币种导出', streaming: false}],
          reasoning: '',
          toolRuns: [],
          pendingCall: null,
          streaming: false,
          done: true
        },
        {
          id: 'a-1',
          role: 'assistant',
          runId: 'run-1',
          content: '请确认筛选条件。',
          parts: [
            {kind: 'text', seg: 0, seq: '1', text: '请确认筛选条件。', streaming: false},
            {
              kind: 'tool',
              seg: 1,
              seq: '2',
              toolCallId: 'filter-1',
              name: 'start_export',
              kind2: 'CONFIRM',
              status: 'running',
              args: filterArgs(),
              result: '',
              decision: 'approved',
              decidedAt: 1_700_000_000_000,
              submittedValues: {taskId: '7', items: FINAL, revision: '5', fingerprint: 'fp-5'},
              exportFilterDraft: FINAL,
              requiresAction: false
            }
          ],
          reasoning: '',
          toolRuns: [],
          pendingCall: null,
          streaming: true,
          done: false
        }
      ]
    }))
    api.runsCurrent.mockResolvedValue({
      found: true,
      runId: 'run-1',
      snapshotStatus: 'SUSPENDED',
      pendingEntries: [{
        toolCallId: 'filter-1',
        entryStatus: 'PENDING',
        kind: 'CONFIRM',
        name: 'start_export',
        arguments: filterArgs(),
        req: true
      }],
      unresolvedExternal: [],
      awaitingExternal: true,
      coveredSeq: '2'
    } as AiRunCurrent)

    await store.loadHistory()

    // F 契约（已批准）：权威 PENDING + 本地已有提交证据 ⇒ 结果未知，保持只读待确认；
    // 不得回退成可重复提交，也不得清除 decision/submittedValues 证据。
    expect(findPart(store, 'filter-1')).toMatchObject({
      status: 'running',
      requiresAction: false,
      decision: 'approved',
      decidedAt: 1_700_000_000_000
    })
    expect(findPart(store, 'filter-1')?.submittedValues).toEqual({
      taskId: '7',
      items: FINAL,
      revision: '5',
      fingerprint: 'fp-5'
    })
    expect(findPart(store, 'filter-1')?.exportFilterDraft).toEqual(FINAL)
    // 屏上不得出现可再次提交的确认入口。
    expect(store.pendingConfirms.map((pending) => pending.toolCallId)).toEqual([])
  })
})

describe('确认 409 / 确定失效的权威校正', () => {
  it('他端 A / 本端 B 撞 409：不保留 B，按权威入参 A 落只读', async () => {
    vi.useFakeTimers()
    try {
      const store = useAiStore()
      armFilterConfirm(store)
      const submitted = findPart(store, 'filter-1')
      if (!submitted) {
        throw new Error('filter part missing')
      }
      // 模拟旧实现/任何路径已把"本端 B"写成提交快照：409 后必须被权威 A 覆盖并清掉。
      submitted.submittedValues = {
        taskId: '7',
        items: FINAL,
        revision: '5',
        fingerprint: 'fp-5'
      }
      api.confirm.mockRejectedValue(new ApiError(
        'Conflict', 409, ErrorCode.DUPLICATE_TOOL_CALL_ID, null
      ))
      api.runsCurrent.mockResolvedValue({
        found: true,
        runId: 'run-1',
        snapshotStatus: 'SUSPENDED',
        pendingEntries: [{
          toolCallId: 'filter-1',
          entryStatus: 'EXECUTED',
          kind: 'CONFIRM',
          name: 'start_export',
          arguments: filterArgs(INITIAL),
          req: true
        }],
        unresolvedExternal: [],
        awaitingExternal: true,
        coveredSeq: '2'
      } as AiRunCurrent)

      await store.confirm(true, undefined, 'filter-1', {
        taskId: '7',
        items: FINAL,
        revision: '5',
        fingerprint: 'fp-5'
      })

      expect(findPart(store, 'filter-1')?.submittedValues).toBeUndefined()
      await vi.advanceTimersByTimeAsync(3000)

      const part = findPart(store, 'filter-1')
      expect(part).toMatchObject({status: 'succeeded', decision: 'approved', requiresAction: false})
      expect(part?.args).toBe(filterArgs(INITIAL))
      expect(part?.submittedValues).toBeUndefined()
    } finally {
      vi.useRealTimers()
    }
  })

  it('409 实时：B 草稿与提交快照都被权威 A 校正', async () => {
    vi.useFakeTimers()
    try {
      const store = useAiStore()
      armFilterConfirm(store)
      const submitted = findPart(store, 'filter-1')
      if (!submitted) {
        throw new Error('filter part missing')
      }
      // 真实编辑会同时留下草稿 B 与提交快照 B；权威已按 A 裁决时两者都不得继续展示。
      submitted.exportFilterDraft = FINAL
      submitted.submittedValues = {
        taskId: '7',
        items: FINAL,
        revision: '5',
        fingerprint: 'fp-5'
      }
      api.confirm.mockRejectedValue(new ApiError(
        'Conflict', 409, ErrorCode.DUPLICATE_TOOL_CALL_ID, null
      ))
      api.runsCurrent.mockResolvedValue({
        found: true,
        runId: 'run-1',
        snapshotStatus: 'SUSPENDED',
        pendingEntries: [{
          toolCallId: 'filter-1',
          entryStatus: 'EXECUTED',
          kind: 'CONFIRM',
          name: 'start_export',
          arguments: filterArgs(INITIAL),
          req: true
        }],
        unresolvedExternal: [],
        awaitingExternal: true,
        coveredSeq: '2'
      } as AiRunCurrent)

      await store.confirm(true, undefined, 'filter-1', {
        taskId: '7',
        items: FINAL,
        revision: '5',
        fingerprint: 'fp-5'
      })

      // 409 刚到时只清提交快照；草稿是用户输入，等权威裁决回来再随只读态收口。
      expect(findPart(store, 'filter-1')?.submittedValues).toBeUndefined()
      await vi.advanceTimersByTimeAsync(3000)

      const part = findPart(store, 'filter-1')
      expect(part).toMatchObject({status: 'succeeded', decision: 'approved', requiresAction: false})
      expect(part?.args).toBe(filterArgs(INITIAL))
      expect(part?.submittedValues).toBeUndefined()
      expect(part?.exportFilterDraft).toBeUndefined()
    } finally {
      vi.useRealTimers()
    }
  })

  it('UNKNOWN_TOOL_CALL：清除提交前可能残留的提交快照', async () => {
    const store = useAiStore()
    armFilterConfirm(store)
    const part = findPart(store, 'filter-1')
    if (!part) {
      throw new Error('filter part missing')
    }
    part.submittedValues = {
      taskId: '7',
      items: FINAL,
      revision: '5',
      fingerprint: 'fp-5'
    }
    api.confirm.mockRejectedValue(new ApiError('Gone', 404, ErrorCode.UNKNOWN_TOOL_CALL, null))

    await store.confirm(true, undefined, 'filter-1', {
      taskId: '7',
      items: FINAL,
      revision: '5',
      fingerprint: 'fp-5'
    })

    expect(findPart(store, 'filter-1')).toMatchObject({status: 'expired', requiresAction: false})
    expect(findPart(store, 'filter-1')?.submittedValues).toBeUndefined()
  })
})

describe('GF 取消回包未知', () => {
  it('活动表单取消网络失败：保持结果待确认与草稿，未收敛前不再发送', async () => {
    const store = useAiStore()
    armGenerativeForm(store)
    store.updateFormDraft({currency: 'EUR'})
    api.frontendToolResult.mockRejectedValue(new ApiError('Network Error', 0, 'NETWORK_ERROR', null))

    await store.cancelGenerativeForm()

    expect(store.activeForm).toMatchObject({toolCallId: 'gf-1', status: 'submitting'})
    expect(store.activeForm?.values).toEqual({currency: 'EUR'})
    expect(String(store.activeForm?.error ?? '')).toContain('取消结果尚未确认')
    const part = findPart(store, 'gf-1')
    expect(part).toMatchObject({status: 'pending', requiresAction: true})
    expect(part?.decision).toBeUndefined()
    expect(part?.decidedAt).toBeUndefined()
    expect(loadFormDraft('gf-1')).toEqual({currency: 'EUR'})

    // 未收敛前不得重复发送（提交/取消入口都被现有在途态拦截）。
    api.frontendToolResult.mockClear()
    await store.cancelGenerativeForm()
    await store.submitGenerativeForm({currency: 'EUR'})
    expect(api.frontendToolResult).not.toHaveBeenCalled()
  })

  it('排队表单取消：回灌在途不重复发送，未知结局保持锁定与排队', async () => {
    const store = useAiStore()
    armTwoGenerativeForms(store)
    let reject!: (reason: unknown) => void
    api.frontendToolResult.mockImplementationOnce(() => new Promise((_resolve, fail) => {
      reject = fail
    }))

    const first = store.cancelGenerativeForm('gf-2')
    const second = store.cancelGenerativeForm('gf-2')
    expect(api.frontendToolResult).toHaveBeenCalledTimes(1)

    reject(new ApiError('Network Error', 0, 'NETWORK_ERROR', null))
    await first
    await second

    expect(store.queuedForms.map((entry) => entry.toolCallId)).toEqual(['gf-2'])
    expect(store.activeForm?.toolCallId).toBe('gf-1')
    const part = findPart(store, 'gf-2')
    expect(part).toMatchObject({status: 'pending', requiresAction: true})
    expect(part?.decidedAt).toBeUndefined()
    expect(part?.reason).toBeTruthy()

    // 未收敛前再次取消：不得重发。
    await store.cancelGenerativeForm('gf-2')
    expect(api.frontendToolResult).toHaveBeenCalledTimes(1)
  })
})

describe('刷新校正：权威已取消且同轮其他卡仍待填', () => {
  beforeEach(resetModuleRecoveryState)
  it('活动卡取消未知后刷新：权威已取消 ⇒ 原卡落只读取消，排队那张接成唯一可操作卡', async () => {
    const store = useAiStore()
    store.sessionId = SESSION
    armTwoGenerativeForms(store, ['gf-a', 'gf-b'])
    store.updateFormDraft({currency: 'EUR'})
    api.frontendToolResult.mockRejectedValue(new ApiError('Network Error', 0, 'NETWORK_ERROR', null))

    await store.cancelGenerativeForm()
    expect(store.activeForm).toMatchObject({toolCallId: 'gf-a', status: 'submitting'})
    store.writeMirrorNow()

    api.history.mockResolvedValue({
      sessionId: SESSION,
      count: 2,
      messages: [{type: 'USER', text: '填一下'}, historyGenerativeRound(['gf-a', 'gf-b'])]
    })
    const entries = [
      generativeEntry('gf-a', 'FRONTEND_CANCELLED', 0),
      generativeEntry('gf-b', 'PENDING', 1)
    ]
    api.runsCurrent.mockResolvedValue(suspendedGenerativeSnapshot(entries))
    api.uiSnapshot.mockResolvedValue(generativeSnapshotView(entries))

    // 真实刷新 = 新 store：镜像只带段落事实（pending + requiresAction），权威快照负责纠正。
    setActivePinia(createPinia())
    const reloaded = useAiStore()
    reloaded.sessionId = SESSION
    await reloaded.loadHistory()

    expect(findPart(reloaded, 'gf-a')).toMatchObject({status: 'cancelled', requiresAction: false})
    // 取消保留未提交值：只读回退可读，刷新不清存储
    expect(loadFormDraft('gf-a')).toEqual({currency: 'EUR'})
    expect(reloaded.activeForm).toMatchObject({toolCallId: 'gf-b', status: 'filling'})
    expect(reloaded.queuedForms).toEqual([])
    expect(reloaded.hasOtherPendingCards('gf-b')).toBe(false)
    expect(reloaded.suspended).toBe(true)

    // 再次载入不复活：段已落权威终态、权威仍报取消。
    await reloaded.loadHistory()
    expect(findPart(reloaded, 'gf-a')).toMatchObject({status: 'cancelled', requiresAction: false})
  })

  it('排队卡取消未知后刷新：权威已取消 ⇒ 该卡收口，活动那张不受影响也不再被它拖住', async () => {
    const store = useAiStore()
    store.sessionId = SESSION
    armTwoGenerativeForms(store, ['gf-c', 'gf-d'])
    api.frontendToolResult.mockRejectedValue(new ApiError('Network Error', 0, 'NETWORK_ERROR', null))

    await store.cancelGenerativeForm('gf-d')
    expect(findPart(store, 'gf-d')).toMatchObject({status: 'pending', requiresAction: true})
    store.writeMirrorNow()

    api.history.mockResolvedValue({
      sessionId: SESSION,
      count: 2,
      messages: [{type: 'USER', text: '填一下'}, historyGenerativeRound(['gf-c', 'gf-d'])]
    })
    const entries = [
      generativeEntry('gf-c', 'PENDING', 0),
      generativeEntry('gf-d', 'FRONTEND_CANCELLED', 1)
    ]
    api.runsCurrent.mockResolvedValue(suspendedGenerativeSnapshot(entries))
    api.uiSnapshot.mockResolvedValue(generativeSnapshotView(entries))

    setActivePinia(createPinia())
    const reloaded = useAiStore()
    reloaded.sessionId = SESSION
    await reloaded.loadHistory()

    expect(findPart(reloaded, 'gf-d')).toMatchObject({status: 'cancelled', requiresAction: false})
    expect(findPart(reloaded, 'gf-c')).toMatchObject({status: 'pending', requiresAction: true})
    expect(reloaded.activeForm).toMatchObject({toolCallId: 'gf-c', status: 'filling'})
    expect(reloaded.hasOtherPendingCards('gf-c')).toBe(false)
    expect(reloaded.suspended).toBe(true)
  })

  it('权威仍 PENDING：本地取消未知保持只读待确认，不重开可填卡', async () => {
    const store = useAiStore()
    store.sessionId = SESSION
    armGenerativeForm(store, 'gf-e')
    store.updateFormDraft({currency: 'EUR'})
    api.frontendToolResult.mockRejectedValue(new ApiError('Network Error', 0, 'NETWORK_ERROR', null))

    await store.cancelGenerativeForm()
    store.writeMirrorNow()

    api.history.mockResolvedValue({
      sessionId: SESSION,
      count: 2,
      messages: [{type: 'USER', text: '填一下'}, historyGenerativeRound(['gf-e'])]
    })
    api.runsCurrent.mockResolvedValue(suspendedGenerativeSnapshot([generativeEntry('gf-e', 'PENDING', 0)]))

    setActivePinia(createPinia())
    const reloaded = useAiStore()
    reloaded.sessionId = SESSION
    await reloaded.loadHistory()

    // F 契约：本地取消回包未知 = 结果未知 ⇒ 保持只读待确认，不伪记取消，也不重开可编辑。
    expect(findPart(reloaded, 'gf-e')).toMatchObject({status: 'pending', requiresAction: false})
    // 未收到裁决：不得伪记 decision/decidedAt。
    expect(findPart(reloaded, 'gf-e')?.decision).toBeUndefined()
    expect(findPart(reloaded, 'gf-e')?.decidedAt).toBeUndefined()
    // 不重开 filling；草稿仍在既有键里（保留用户输入，但不自动重发取消/提交）。
    expect(reloaded.activeForm).toBeNull()
    expect(loadFormDraft('gf-e')).toEqual({currency: 'EUR'})
  })
})

describe('同 store 权威仍 PENDING 的再对账', () => {
  beforeEach(resetModuleRecoveryState)
  it('未知提交后同 store 再次载入仍 PENDING：保持只读待确认，不清证据也不重复提交', async () => {
    const store = useAiStore()
    store.sessionId = SESSION
    armGenerativeForm(store, 'gf-r1')
    store.updateFormDraft({defCodes: ['B']})
    api.frontendToolResult.mockRejectedValueOnce(new ApiError('Network Error', 0, 'NETWORK_ERROR', null))

    await store.submitGenerativeForm({defCodes: ['B']})
    expect(store.activeForm).toMatchObject({toolCallId: 'gf-r1', status: 'submitted'})
    expect(findPart(store, 'gf-r1')).toMatchObject({status: 'pending', requiresAction: false})
    expect(findPart(store, 'gf-r1')?.submittedValues).toEqual({defCodes: ['B']})

    api.history.mockResolvedValue({
      sessionId: SESSION,
      count: 2,
      messages: [{type: 'USER', text: '填一下'}, historyGenerativeRound(['gf-r1'])]
    })
    api.runsCurrent.mockResolvedValue(suspendedGenerativeSnapshot([generativeEntry('gf-r1', 'PENDING', 0)]))

    await store.loadHistory()

    // 权威 PENDING + 本地已有提交证据：结局仍未知 ⇒ 保持只读待确认，证据不得被清、入口不得重开。
    expect(store.activeForm).toMatchObject({toolCallId: 'gf-r1', status: 'submitted'})
    expect(store.activeForm?.values).toEqual({defCodes: ['B']})
    expect(store.activeForm?.error).toBeNull()
    expect(findPart(store, 'gf-r1')).toMatchObject({status: 'pending', requiresAction: false})
    expect(findPart(store, 'gf-r1')?.submittedValues).toEqual({defCodes: ['B']})
    expect(findPart(store, 'gf-r1')?.decidedAt).toEqual(expect.any(Number))
    expect(loadFormDraft('gf-r1')).toEqual({defCodes: ['B']})

    // 未收敛前不得自动重发：提交入口被现有只读态拦截。
    api.frontendToolResult.mockResolvedValueOnce({accepted: true})
    await store.submitGenerativeForm({defCodes: ['B']})
    expect(api.frontendToolResult).toHaveBeenCalledTimes(1)
  })

  it('未知取消后同 store 再次载入仍 PENDING：保持结果待确认，不复位可填也不重发取消', async () => {
    const store = useAiStore()
    store.sessionId = SESSION
    armGenerativeForm(store, 'gf-r2')
    store.updateFormDraft({defCodes: ['B']})
    api.frontendToolResult.mockRejectedValueOnce(new ApiError('Network Error', 0, 'NETWORK_ERROR', null))

    await store.cancelGenerativeForm()
    expect(store.activeForm).toMatchObject({toolCallId: 'gf-r2', status: 'submitting'})

    api.history.mockResolvedValue({
      sessionId: SESSION,
      count: 2,
      messages: [{type: 'USER', text: '填一下'}, historyGenerativeRound(['gf-r2'])]
    })
    api.runsCurrent.mockResolvedValue(suspendedGenerativeSnapshot([generativeEntry('gf-r2', 'PENDING', 0)]))

    await store.loadHistory()

    // 取消结局未知同样是本地终局请求：不得复位成可编辑草稿，也不得重发取消。
    expect(store.activeForm).toMatchObject({toolCallId: 'gf-r2', status: 'submitting'})
    expect(store.activeForm?.values).toEqual({defCodes: ['B']})
    expect(String(store.activeForm?.error ?? '')).toContain('取消结果尚未确认')
    expect(findPart(store, 'gf-r2')).toMatchObject({status: 'pending', requiresAction: true})
    expect(findPart(store, 'gf-r2')?.decision).toBeUndefined()
    expect(findPart(store, 'gf-r2')?.decidedAt).toBeUndefined()
    expect(findPart(store, 'gf-r2')?.reason).toBeTruthy()
    expect(loadFormDraft('gf-r2')).toEqual({defCodes: ['B']})

    api.frontendToolResult.mockResolvedValueOnce({accepted: true})
    await store.cancelGenerativeForm()
    expect(api.frontendToolResult).toHaveBeenCalledTimes(1)
  })

  it('排队卡未知取消后同 store 再次载入仍 PENDING：保留未知在途锁，不重发取消', async () => {
    const store = useAiStore()
    store.sessionId = SESSION
    armTwoGenerativeForms(store, ['gf-r3', 'gf-r4'])
    api.frontendToolResult.mockRejectedValueOnce(new ApiError('Network Error', 0, 'NETWORK_ERROR', null))

    await store.cancelGenerativeForm('gf-r4')
    expect(store.queuedForms.map((entry) => entry.toolCallId)).toContain('gf-r4')
    // 未知结局保留在途锁：再次取消被短路，不重发。
    await store.cancelGenerativeForm('gf-r4')
    expect(api.frontendToolResult).toHaveBeenCalledTimes(1)

    api.history.mockResolvedValue({
      sessionId: SESSION,
      count: 2,
      messages: [{type: 'USER', text: '填一下'}, historyGenerativeRound(['gf-r3', 'gf-r4'])]
    })
    api.runsCurrent.mockResolvedValue(suspendedGenerativeSnapshot([
      generativeEntry('gf-r3', 'PENDING', 0),
      generativeEntry('gf-r4', 'PENDING', 1)
    ]))

    await store.loadHistory()

    // 未知取消是本地终局请求：锁必须保持，排队与待确认语义不因再次载入而复位。
    expect(store.activeForm).toMatchObject({toolCallId: 'gf-r3', status: 'filling'})
    expect(store.queuedForms.map((entry) => entry.toolCallId)).toContain('gf-r4')
    expect(findPart(store, 'gf-r4')).toMatchObject({status: 'pending', requiresAction: true})
    expect(findPart(store, 'gf-r4')?.decision).toBeUndefined()
    expect(findPart(store, 'gf-r4')?.reason).toBeTruthy()

    api.frontendToolResult.mockResolvedValueOnce({accepted: true})
    await store.cancelGenerativeForm('gf-r4')
    expect(api.frontendToolResult).toHaveBeenCalledTimes(1)
  })

  it('权威 PENDING 且本地无提交事实：属于未决草稿，仍恢复可填并保留草稿', async () => {
    const store = useAiStore()
    store.sessionId = SESSION
    armGenerativeForm(store, 'gf-r6')
    store.updateFormDraft({defCodes: ['A']})

    api.history.mockResolvedValue({
      sessionId: SESSION,
      count: 2,
      messages: [{type: 'USER', text: '填一下'}, historyGenerativeRound(['gf-r6'])]
    })
    api.runsCurrent.mockResolvedValue(suspendedGenerativeSnapshot([generativeEntry('gf-r6', 'PENDING', 0)]))

    await store.loadHistory()

    // 纯未决草稿不得被锁成 submitted：可继续编辑，证据字段保持为空。
    expect(store.activeForm).toMatchObject({toolCallId: 'gf-r6', status: 'filling'})
    expect(store.activeForm?.values).toEqual({defCodes: ['A']})
    expect(findPart(store, 'gf-r6')).toMatchObject({status: 'pending', requiresAction: true})
    expect(findPart(store, 'gf-r6')?.submittedValues).toBeUndefined()
    expect(findPart(store, 'gf-r6')?.decidedAt).toBeUndefined()
    expect(loadFormDraft('gf-r6')).toEqual({defCodes: ['A']})

    api.frontendToolResult.mockResolvedValueOnce({accepted: true})
    await store.submitGenerativeForm({defCodes: ['A']})
    expect(api.frontendToolResult).toHaveBeenCalledTimes(1)
  })

  it('权威非 PENDING（已取消）时同 store 再载入不改写表单单例：不伪造可填', async () => {
    const store = useAiStore()
    store.sessionId = SESSION
    armGenerativeForm(store, 'gf-r5')
    store.updateFormDraft({defCodes: ['B']})
    api.frontendToolResult.mockRejectedValueOnce(new ApiError('Network Error', 0, 'NETWORK_ERROR', null))

    await store.submitGenerativeForm({defCodes: ['B']})
    expect(store.activeForm).toMatchObject({toolCallId: 'gf-r5', status: 'submitted'})

    api.history.mockResolvedValue({
      sessionId: SESSION,
      count: 2,
      messages: [{type: 'USER', text: '填一下'}, historyGenerativeRound(['gf-r5'])]
    })
    api.runsCurrent.mockResolvedValue(suspendedGenerativeSnapshot([
      generativeEntry('gf-r5', 'FRONTEND_CANCELLED', 0)
    ]))

    await store.loadHistory()

    expect(store.activeForm).toMatchObject({toolCallId: 'gf-r5', status: 'submitted'})
    expect(findPart(store, 'gf-r5')?.submittedValues).toEqual({defCodes: ['B']})
  })
})

/** 自动前端工具（非 GF）的历史投影：权威仍 PENDING。 */
function historyAutoFrontendRound(toolCallId: string, name: string, args: string): Record<string, unknown> {
  return {
    type: 'ASSISTANT',
    text: '执行中。',
    runId: 'run-1',
    entryId: 'entry-auto-run-1',
    segments: [
      {kind: 'text', text: '执行中。', seq: '1'},
      {kind: 'tool', toolCallId, seq: '2'}
    ],
    toolCalls: [{id: toolCallId, type: 'function', name, arguments: args}],
    toolCallStates: {[toolCallId]: {status: 'PENDING', kind: 'FRONTEND'}}
  }
}

/**
 * 自动前端工具执行前的硬互斥（`navigator.locks`）。测试环境没有该能力时执行器一律
 * fail-closed 走"未知结局"，无法构造"持锁在途"现场；这里只在本文件内装一个最小桩。
 */
function installNavigatorLocks(): () => void {
  const original = (navigator as unknown as {locks?: unknown}).locks
  Object.defineProperty(navigator, 'locks', {
    configurable: true,
    value: {
      request: async (
        name: string,
        _options: unknown,
        callback: (lock: unknown) => Promise<unknown>
      ): Promise<unknown> => callback({name, mode: 'exclusive'})
    }
  })
  return () => {
    if (original === undefined) {
      delete (navigator as unknown as {locks?: unknown}).locks
      return
    }
    Object.defineProperty(navigator, 'locks', {configurable: true, value: original})
  }
}

function enterExportWorkspace(): void {
  useWorkspaceStore().enterPage({
    pageId: 'export',
    page: 'export',
    taskType: 'EXPORT',
    step: 'EXPORT',
    taskId: 7
  })
}

function armAutoFrontendTool(store: ReturnType<typeof useAiStore>, toolCallId: string): void {
  enterExportWorkspace()
  store.sessionId = SESSION
  store.handleFrame({type: 'start', runId: AUTO_TOOL_RUN_ID, sessionId: SESSION, seq: '1'})
  store.appendAssistantMessage()
  store.handleFrame({
    type: 'frontend_tool_request',
    toolCallId,
    name: 'download_export_files',
    args: '{"taskId":7,"defCodes":["A"]}',
    timeoutSeconds: 120,
    runId: AUTO_TOOL_RUN_ID,
    seq: '2'
  })
}

function duplicateAutoFrontendFrame(toolCallId: string): Parameters<ReturnType<typeof useAiStore>['handleFrame']>[0] {
  return {
    type: 'frontend_tool_request',
    toolCallId,
    name: 'download_export_files',
    args: '{"taskId":7,"defCodes":["A"]}',
    timeoutSeconds: 120,
    runId: AUTO_TOOL_RUN_ID,
    seq: '3'
  }
}

describe('自动前端工具：PENDING 对账不得碰单飞锁与在途段', () => {
  it('持锁且权威仍 PENDING：通用对账不改段、不清锁，重复请求帧不二次执行', async () => {
    const restoreLocks = installNavigatorLocks()
    let runs = 0
    registerFrontendToolExecutor('download_export_files', () => {
      runs += 1
      return new Promise(() => {})
    })
    try {
      const store = useAiStore()
      armAutoFrontendTool(store, 'auto-1')
      await vi.waitFor(() => expect(runs).toBe(1))
      expect(findPart(store, 'auto-1')).toMatchObject({status: 'running', requiresAction: false})

      store.reconcileUnconfirmedPendingEntry('auto-1')

      expect(findPart(store, 'auto-1')).toMatchObject({status: 'running', requiresAction: false})
      store.handleFrame(duplicateAutoFrontendFrame('auto-1'))
      await Promise.resolve()
      await Promise.resolve()
      expect(runs).toBe(1)
    } finally {
      unregisterFrontendToolExecutor('download_export_files')
      restoreLocks()
    }
  })

  it('持锁时同 store 载入快照仍 PENDING：锁保持、不重复执行、段不被打回待人态', async () => {
    const restoreLocks = installNavigatorLocks()
    let runs = 0
    registerFrontendToolExecutor('download_export_files', () => {
      runs += 1
      return new Promise(() => {})
    })
    try {
      const store = useAiStore()
      armAutoFrontendTool(store, 'auto-2')
      await vi.waitFor(() => expect(runs).toBe(1))
      // 自动工具-only 的 park 不保持 suspended（产品口径）；复位后进入公共 PENDING 对账循环。
      store.clearSuspendedIfNoOtherConfirms('auto-2')
      expect(store.suspended).toBe(false)

      api.history.mockResolvedValue({
        sessionId: SESSION,
        count: 2,
        messages: [
          {type: 'USER', text: '下载导出文件'},
          historyAutoFrontendRound('auto-2', 'download_export_files', '{"taskId":7,"defCodes":["A"]}')
        ]
      })
      api.runsCurrent.mockResolvedValue(suspendedGenerativeSnapshot([{
        toolCallId: 'auto-2',
        entryStatus: 'PENDING',
        kind: 'FRONTEND',
        name: 'download_export_files',
        arguments: '{"taskId":7,"defCodes":["A"]}',
        req: true,
        batchIndex: 0
      }]))

      await store.loadHistory()

      // 锁保持 ⇒ 不会被恢复通道重新排成"未知结局、本页签未执行"；段仍按权威 PENDING 待人。
      expect(findPart(store, 'auto-2')).toMatchObject({status: 'pending', requiresAction: false})
      expect(findPart(store, 'auto-2')?.userTextCode).toBeUndefined()
      store.handleFrame(duplicateAutoFrontendFrame('auto-2'))
      await Promise.resolve()
      await Promise.resolve()
      expect(runs).toBe(1)
    } finally {
      unregisterFrontendToolExecutor('download_export_files')
      restoreLocks()
    }
  })
})
