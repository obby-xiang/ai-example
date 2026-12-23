/**
 * Excel 写入工具确认卡（AiPanel 挂载级）：
 * - 复用现有 CONFIRM 卡与拒绝/批准按钮，不调用 ElMessageBox；
 * - replace/history 只投影 D0/D2 白名单行，空 replacement 保留空值，D3/D4 不出现；
 * - 拒绝与批准都经同一 decide/store.confirm 提交。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import type { ChatMessage, ToolPart } from '@/types/ai'
import type { ToolPreflight } from '@/types/sse'
import { useAiStore } from '@/stores/ai'
import { applyLocale } from '@/locales'
import { installIdentityFixture } from './ai-identity-fixture'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  getContext: vi.fn(),
  runsCurrent: vi.fn(),
  runs: vi.fn(),
  run: vi.fn(),
  resume: vi.fn(),
  pending: vi.fn(),
  reattachRun: vi.fn(),
  chat: vi.fn(),
  cancel: vi.fn(),
  cancelStatus: vi.fn(),
  deleteHistory: vi.fn(),
  frontendToolResult: vi.fn(),
  confirm: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))

const confirmBoxMock = vi.hoisted(() => vi.fn())

vi.mock('element-plus', async (importOriginal) => {
  const actual = await importOriginal<typeof import('element-plus')>()
  return { ...actual, ElMessageBox: { ...actual.ElMessageBox, confirm: confirmBoxMock } }
})

const logCaughtMock = vi.hoisted(() => vi.fn())
vi.mock('@/utils/log-caught-error', () => ({ logCaughtError: logCaughtMock }))

const stubs = {
  'el-alert': true,
  'el-button': { template: '<button><slot /></button>' },
  'el-empty': true,
  'el-icon': { template: '<i><slot /></i>' },
  'el-input': true,
  'el-skeleton': true,
  'el-tag': { template: '<span class="tag"><slot /></span>' },
  FormRenderer: true
}

const REPLACE_ARGS = {
  workbookId: '7:DEMO',
  sheetName: 'Sheet1',
  sheetIndex: 0,
  range: {row: 0, col: 0, rowCount: 2, colCount: 2},
  searchString: 'Alpha',
  replacement: '',
  searchTarget: 'VALUE',
  searchOrder: 'ROW',
  matchCase: false,
  wholeCell: true,
  useWildcard: false
}

const D3_D4_DECOYS = {
  matches: [{row: 0, col: 0, before: 'DECOY-BEFORE', after: 'DECOY-AFTER'}],
  matchCount: 42,
  cells: ['DECOY-CELL'],
  before: [['DECOY-BEFORE']],
  after: [['DECOY-AFTER']],
  oldValue: 'DECOY-OLD',
  newValue: 'DECOY-NEW',
  contentVersion: 77,
  workbookInstanceId: 'DECOY-INSTANCE',
  loadGeneration: 88,
  localQueryId: 'DECOY-QUERY',
  snapshot: {rows: [['DECOY-SNAPSHOT']]},
  expectedContentVersion: 99
}

function preflight(target: Record<string, unknown>, extra: Record<string, unknown> = {}): ToolPreflight {
  return {
    target,
    checks: [{name: '页面', pass: true, detail: ''}],
    impact: '批准后将在当前 Workbook 按上述条件执行替换；执行前仍会复核记录与版本。',
    conditionSummary: null,
    publishMode: null,
    reportHash: 'hash-excel',
    ...extra
  } as unknown as ToolPreflight
}

function excelMessage(part: ToolPart): ChatMessage {
  let parsedArgs: Record<string, unknown> = {}
  try {
    const parsed: unknown = JSON.parse(part.args ?? '{}')
    if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
      parsedArgs = parsed as Record<string, unknown>
    }
  } catch {
    parsedArgs = {}
  }
  return {
    id: `a-${part.toolCallId}`,
    role: 'assistant',
    content: '',
    parts: [part],
    reasoning: '',
    toolRuns: [],
    pendingCall: {
      toolCallId: part.toolCallId,
      name: part.name,
      kind: 'CONFIRM',
      args: parsedArgs,
      rawArgs: part.args ?? '{}',
      timeoutSeconds: 120,
      status: 'pending'
    },
    streaming: false,
    done: false
  } as unknown as ChatMessage
}

function replacePart(toolCallId: string): ToolPart {
  return {
    kind: 'tool',
    seg: 0,
    toolCallId,
    name: 'excel_replace',
    kind2: 'CONFIRM',
    status: 'pending',
    args: JSON.stringify(REPLACE_ARGS),
    timeoutSeconds: 120,
    requiresAction: true,
    preflight: preflight({...REPLACE_ARGS, workbookName: '演示配置', ...D3_D4_DECOYS}, {configSummary: 'DECOY-SUMMARY'})
  }
}

function historyPart(toolCallId: string): ToolPart {
  return {
    kind: 'tool',
    seg: 0,
    toolCallId,
    name: 'excel_history',
    kind2: 'CONFIRM',
    status: 'pending',
    args: JSON.stringify({action: 'UNDO', steps: 2}),
    timeoutSeconds: 120,
    requiresAction: true,
    preflight: preflight({
      workbookId: '7:DEMO',
      workbookName: '演示配置',
      action: 'UNDO',
      steps: 2,
      ...D3_D4_DECOYS,
      planId: 'DECOY-PLAN'
    })
  }
}

function gateRows(wrapper: ReturnType<typeof mount>): Array<{label: string; value: string}> {
  const container = wrapper.get('[data-testid="gate-rows"]')
  return container.findAll('div').map((row) => {
    const spans = row.findAll('span')
    return {label: spans[0].text(), value: spans[1].text()}
  })
}

beforeEach(() => {
  sessionStorage.clear()
  setActivePinia(createPinia())
  applyLocale('zh-CN')
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  confirmBoxMock.mockReset()
  logCaughtMock.mockReset()
  api.health.mockResolvedValue({
    available: true,
    code: 'OK',
    model: 'm',
    baseUrl: 'b',
    sessionTtl: '1h',
    frontendToolTimeoutSeconds: 120,
    suspendPoolSize: 4,
    activeSuspendGates: 0,
    heldSessions: 0,
    sessionLockRenewals: 0,
    resumeOnStartup: false,
    instanceId: 'i',
    checkedAt: '2026-01-01T00:00:00Z'
  })
  api.history.mockResolvedValue({sessionId: 'sess', count: 0, messages: []})
  api.runsCurrent.mockResolvedValue({found: false, runId: null, awaitingExternal: false, pendingEntries: []})
  api.chat.mockResolvedValue(undefined)
  api.confirm.mockResolvedValue({})
  installIdentityFixture()
})

async function mountPanel(messages: ChatMessage[]): Promise<ReturnType<typeof mount>> {
  const store = useAiStore()
  store.messages = messages
  store.historyLoaded = true
  store.activeRunId = 'run-excel'
  const { default: AiPanel } = await import('@/components/AiPanel/AiPanel.vue')
  const wrapper = mount(AiPanel, { global: { stubs } })
  await wrapper.vm.$nextTick()
  await flushPromises()
  return wrapper
}

describe('excel_replace 确认卡：D0/D2 白名单与空 replacement', () => {
  it('只显示 D0/D2 行，空 replacement 保持为空，D3/D4 与 ElMessageBox 不出现', async () => {
    const wrapper = await mountPanel([excelMessage(replacePart('c-excel-replace'))])

    expect(wrapper.find('[data-testid="hitl-gate"]').exists()).toBe(true)
    expect(gateRows(wrapper)).toEqual([
      {label: '工作簿', value: '演示配置 (7:DEMO)'},
      {label: '工作表', value: 'Sheet1 (0)'},
      {label: '范围', value: 'row=0, col=0, rowCount=2, colCount=2'},
      {label: '查找内容', value: 'Alpha'},
      {label: '替换为', value: ''},
      {label: '查找目标', value: 'VALUE'},
      {label: '查找顺序', value: 'ROW'},
      {label: '区分大小写', value: 'false'},
      {label: '整格匹配', value: 'true'},
      {label: '使用通配符', value: 'false'}
    ])

    const gate = wrapper.get('[data-testid="hitl-gate"]')
    expect(gate.text()).toContain('批准后将在当前 Workbook 按上述条件执行替换')
    expect(gate.text()).not.toContain('未填写')
    expect(gate.text()).not.toContain('undefined')
    const gateHtml = gate.html()
    for (const forbidden of [
      'matches', 'matchCount', 'before', 'after', 'oldValue', 'newValue',
      'contentVersion', 'workbookInstanceId', 'loadGeneration', 'localQueryId',
      'snapshot', 'expectedContentVersion', 'planId', 'DECOY-'
    ]) {
      expect(gateHtml).not.toContain(forbidden)
    }
    const buttons = wrapper.get('[data-testid="gate-actions"]').findAll('button')
    expect(buttons).toHaveLength(2)
    expect(buttons[0].text()).toBe('拒绝')
    expect(buttons[1].text()).toBe('批准')
    expect(confirmBoxMock).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('未声明 sheet/range 时显示当前活动数据表/范围，布尔默认 false', async () => {
    const part: ToolPart = {
      kind: 'tool',
      seg: 0,
      toolCallId: 'c-excel-defaults',
      name: 'excel_replace',
      kind2: 'CONFIRM',
      status: 'pending',
      args: JSON.stringify({workbookId: '7:DEMO', searchString: 'Alpha', replacement: 'Beta'}),
      timeoutSeconds: 120,
      requiresAction: true,
      preflight: preflight({
        workbookId: '7:DEMO',
        workbookName: '演示配置',
        searchString: 'Alpha-target',
        replacement: 'Beta'
      })
    }
    const wrapper = await mountPanel([excelMessage(part)])

    expect(gateRows(wrapper)).toEqual([
      {label: '工作簿', value: '演示配置 (7:DEMO)'},
      {label: '工作表', value: '当前活动注册数据表'},
      {label: '范围', value: '当前活动数据范围'},
      {label: '查找内容', value: 'Alpha-target'},
      {label: '替换为', value: 'Beta'},
      {label: '查找目标', value: 'VALUE'},
      {label: '查找顺序', value: 'ROW'},
      {label: '区分大小写', value: 'false'},
      {label: '整格匹配', value: 'false'},
      {label: '使用通配符', value: 'false'}
    ])
    wrapper.unmount()
  })
})

describe('excel_history 确认卡：只显示 workbookId/action/steps', () => {
  it('历史确认卡不展开计划坐标或 before/after', async () => {
    const wrapper = await mountPanel([excelMessage(historyPart('c-excel-history'))])

    expect(gateRows(wrapper)).toEqual([
      {label: '工作簿', value: '演示配置 (7:DEMO)'},
      {label: '操作', value: 'UNDO'},
      {label: '步数', value: '2'}
    ])
    const gateHtml = wrapper.get('[data-testid="hitl-gate"]').html()
    for (const forbidden of ['searchString', 'replacement', 'before', 'after', 'planId', 'DECOY-', 'matches']) {
      expect(gateHtml).not.toContain(forbidden)
    }
    expect(confirmBoxMock).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('英文 locale 下 excel_replace 字段使用英文 label 映射', async () => {
    applyLocale('en-US')
    const wrapper = await mountPanel([excelMessage(replacePart('c-excel-replace-en'))])

    expect(gateRows(wrapper)).toEqual([
      {label: 'Workbook', value: '演示配置 (7:DEMO)'},
      {label: 'Sheet', value: 'Sheet1 (0)'},
      {label: 'Range', value: 'row=0, col=0, rowCount=2, colCount=2'},
      {label: 'Find', value: 'Alpha'},
      {label: 'Replace with', value: ''},
      {label: 'Search target', value: 'VALUE'},
      {label: 'Search order', value: 'ROW'},
      {label: 'Match case', value: 'false'},
      {label: 'Whole cell match', value: 'true'},
      {label: 'Use wildcard', value: 'false'}
    ])
    wrapper.unmount()
  })
})

describe('拒绝/批准按钮走同一 decide → ai.confirm', () => {
  it('点击拒绝：调用 ai.confirm(approved=false, reason=用户拒绝执行)，段落 rejected', async () => {
    const wrapper = await mountPanel([excelMessage(replacePart('c-excel-reject'))])
    await wrapper.get('[data-testid="gate-actions"]').findAll('button')[0].trigger('click')
    await flushPromises()

    expect(api.confirm).toHaveBeenCalledTimes(1)
    expect(api.confirm.mock.calls[0][0]).toMatchObject({
      runId: 'run-excel',
      toolCallId: 'c-excel-reject',
      approved: false,
      reason: '用户拒绝执行'
    })
    expect(api.chat).not.toHaveBeenCalled()
    expect(confirmBoxMock).not.toHaveBeenCalled()
    const store = useAiStore()
    const part = store.messages[0].parts.find((item) => item.kind === 'tool') as ToolPart
    expect(part.status).toBe('rejected')
    expect(part.decision).toBe('rejected')
    wrapper.unmount()
  })

  it('点击批准：调用 ai.confirm(approved=true, reason=null)', async () => {
    const wrapper = await mountPanel([excelMessage(replacePart('c-excel-approve'))])
    await wrapper.get('[data-testid="gate-actions"]').findAll('button')[1].trigger('click')
    await flushPromises()

    expect(api.confirm).toHaveBeenCalledTimes(1)
    expect(api.confirm.mock.calls[0][0]).toMatchObject({
      runId: 'run-excel',
      toolCallId: 'c-excel-approve',
      approved: true,
      reason: null
    })
    expect(api.chat).not.toHaveBeenCalled()
    expect(confirmBoxMock).not.toHaveBeenCalled()
    const store = useAiStore()
    const part = store.messages[0].parts.find((item) => item.kind === 'tool') as ToolPart
    expect(part.status).toBe('running')
    expect(part.decision).toBe('approved')
    wrapper.unmount()
  })
})


describe('excel_replace 英文默认值日志与失败关闭', () => {
  it('英文 locale 下默认 sheet/range 使用英文 i18n 文案', async () => {
    applyLocale('en-US')
    const part: ToolPart = {
      kind: 'tool',
      seg: 0,
      toolCallId: 'c-excel-defaults-en',
      name: 'excel_replace',
      kind2: 'CONFIRM',
      status: 'pending',
      args: JSON.stringify({workbookId: '7:DEMO', searchString: 'Alpha', replacement: 'Beta'}),
      timeoutSeconds: 120,
      requiresAction: true,
      preflight: preflight({
        workbookId: '7:DEMO',
        workbookName: '演示配置',
        searchString: 'Alpha',
        replacement: 'Beta'
      })
    }
    const wrapper = await mountPanel([excelMessage(part)])

    expect(gateRows(wrapper)).toEqual([
      {label: 'Workbook', value: '演示配置 (7:DEMO)'},
      {label: 'Sheet', value: 'Current registered data sheet'},
      {label: 'Range', value: 'Current data range'},
      {label: 'Find', value: 'Alpha'},
      {label: 'Replace with', value: 'Beta'},
      {label: 'Search target', value: 'VALUE'},
      {label: 'Search order', value: 'ROW'},
      {label: 'Match case', value: 'false'},
      {label: 'Whole cell match', value: 'false'},
      {label: 'Use wildcard', value: 'false'}
    ])
    wrapper.unmount()
  })

  it('非法 args JSON 通过 logCaughtError 记录上下文并按 preflight target 安全投影', async () => {
    const part = replacePart('c-excel-bad-args')
    part.args = '{not-json'
    const wrapper = await mountPanel([excelMessage(part)])

    expect(logCaughtMock).toHaveBeenCalledTimes(1)
    expect(logCaughtMock.mock.calls[0][0]).toBeInstanceOf(SyntaxError)
    expect(logCaughtMock.mock.calls[0][1]).toBe('components/AiPanel/AiPanel.vue:excelConfirmRows')
    expect(gateRows(wrapper)[0]).toEqual({label: '工作簿', value: '演示配置 (7:DEMO)'})
    expect(gateRows(wrapper)).toContainEqual({label: '查找内容', value: 'Alpha'})
    const gateHtml = wrapper.get('[data-testid="hitl-gate"]').html()
    for (const forbidden of ['DECOY-', 'matches', 'before', 'after', 'contentVersion', 'workbookInstanceId']) {
      expect(gateHtml).not.toContain(forbidden)
    }
    expect(api.confirm).not.toHaveBeenCalled()
    expect(confirmBoxMock).not.toHaveBeenCalled()
    wrapper.unmount()
  })
})

describe('excel_edit 确认卡：只展示操作类型、真实 Range 与影响规模', () => {
  it('不序列化 operations/values/prefix 等参数', async () => {
    const part: ToolPart = {
      kind: 'tool',
      seg: 0,
      toolCallId: 'c-excel-edit',
      name: 'excel_edit',
      kind2: 'CONFIRM',
      status: 'pending',
      args: JSON.stringify({
        workbookId: '7:DEMO',
        operations: [
          {action: 'SET_VALUES', range: {row: 1, col: 1, rowCount: 2, colCount: 2}, values: [['SECRET-VALUE']]},
          {action: 'COPY_RANGE', sourceRange: {row: 1, col: 1, rowCount: 1, colCount: 1}, targetRange: {row: 2, col: 1, rowCount: 1, colCount: 1}},
          {action: 'INSERT_ROWS', row: 2, count: 3}
        ],
        ...D3_D4_DECOYS
      }),
      timeoutSeconds: 120,
      requiresAction: true,
      preflight: preflight({
        workbookId: '7:DEMO',
        workbookName: '演示配置',
        sheetName: 'Sheet1',
        sheetIndex: 0,
        operationCount: 3,
        impactCells: 8,
        operations: [
          {action: 'SET_VALUES', range: {row: 1, col: 1, rowCount: 2, colCount: 2}},
          {action: 'COPY_RANGE', sourceRange: {row: 1, col: 1, rowCount: 1, colCount: 1}, targetRange: {row: 2, col: 1, rowCount: 1, colCount: 1}},
          {action: 'INSERT_ROWS', row: 2, count: 3}
        ],
        ...D3_D4_DECOYS
      })
    }
    const wrapper = await mountPanel([excelMessage(part)])

    expect(wrapper.find('[data-testid="hitl-gate"]').exists()).toBe(true)
    expect(gateRows(wrapper)).toEqual([
      {label: '工作簿', value: '演示配置 (7:DEMO)'},
      {label: '工作表', value: 'Sheet1 (0)'},
      {label: '操作', value: 'SET_VALUES(row=1, col=1, rowCount=2, colCount=2)；COPY_RANGE(row=1, col=1, rowCount=1, colCount=1 → row=2, col=1, rowCount=1, colCount=1)；INSERT_ROWS(row=2, count=3)'},
      {label: '影响规模', value: '3 个操作 · 影响 8 个单元格'}
    ])
    const gateHtml = wrapper.get('[data-testid="hitl-gate"]').html()
    for (const forbidden of ['SECRET-VALUE', 'values', 'DECOY-', 'before', 'after', 'contentVersion', 'planId']) {
      expect(gateHtml).not.toContain(forbidden)
    }
    expect(confirmBoxMock).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('英文 locale 下操作数/影响规模/append 使用英文 i18n 且不含中文', async () => {
    applyLocale('en-US')
    const part: ToolPart = {
      kind: 'tool',
      seg: 0,
      toolCallId: 'c-excel-edit-en',
      name: 'excel_edit',
      kind2: 'CONFIRM',
      status: 'pending',
      args: JSON.stringify({
        workbookId: '7:DEMO',
        operations: [
          {action: 'SET_VALUES', range: {row: 1, col: 1, rowCount: 1, colCount: 1}, values: [['SECRET-VALUE']]},
          {action: 'INSERT_ROWS', count: 2}
        ]
      }),
      timeoutSeconds: 120,
      requiresAction: true,
      preflight: preflight({
        workbookId: '7:DEMO',
        workbookName: '演示配置',
        sheetName: 'Sheet1',
        sheetIndex: 0,
        operationCount: 2,
        impactCells: 8,
        operations: [
          {action: 'SET_VALUES', range: {row: 1, col: 1, rowCount: 1, colCount: 1}},
          {action: 'INSERT_ROWS', count: 2}
        ]
      }, {impact: 'Approved impact'})
    }
    const wrapper = await mountPanel([excelMessage(part)])

    expect(gateRows(wrapper)).toEqual([
      {label: 'Workbook', value: '演示配置 (7:DEMO)'},
      {label: 'Sheet', value: 'Sheet1 (0)'},
      {label: 'Action', value: 'SET_VALUES(row=1, col=1, rowCount=1, colCount=1); INSERT_ROWS(row=append, count=2)'},
      {label: 'Impact', value: '2 operations · 8 cells affected'}
    ])
    const gateText = wrapper.get('[data-testid="hitl-gate"]').text()
    for (const chinese of ['个操作', '影响', '个单元格', '追加', '；', 'SECRET-VALUE']) {
      expect(gateText).not.toContain(chinese)
    }
    wrapper.unmount()
  })
})
