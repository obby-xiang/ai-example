/**
 * 批次4 集成返修 / 确认卡：`create_task` 的预检 target **没有任务号**。
 *
 * 事实源 = 后端 `ToolPreflightService#inspectCreate`：target 只有 `{type,title}`
 * （任务在**批准后**才存在，预检只判创建参数是否可用）。卡头若沿用「任务 #<id>」模板，
 * 会在真实数据上渲染出 `任务 #undefined` —— 这是可确证的卡面错误，本文件锁住「创建」句式：
 * 待决态 = `待你确认：创建<类型>任务『<标题>』`，只读态 = 同句去前缀。
 *
 * 只挂载面板（Element Plus 全 stub）。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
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

/** create_task 的预检载荷（target 只有 type/title，无 taskId/status）。 */
const CREATE_PREFLIGHT = {
  target: { type: 'EXPORT', title: '月报' },
  checks: [{ name: '创建类型合法', pass: true, detail: '' }],
  impact: '将创建 EXPORT 任务「月报」（创建≠执行，不启动作业）',
  conditionSummary: '无筛选条件（创建任务）',
  publishMode: null,
  reportHash: 'hash-create'
} as unknown as ToolPreflight

beforeEach(() => {
  sessionStorage.clear()
  setActivePinia(createPinia())
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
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
  api.history.mockResolvedValue({ sessionId: 'sess', count: 0, messages: [] })
  installIdentityFixture()
})

function hitlMessage(part: ToolPart): ChatMessage {
  return {
    id: 'a-create',
    role: 'assistant',
    content: '',
    parts: [part],
    reasoning: '',
    toolRuns: [],
    pendingCall: {
      toolCallId: part.toolCallId,
      name: 'create_task',
      kind: 'CONFIRM',
      args: { type: 'EXPORT', title: '月报' },
      rawArgs: '{"type":"EXPORT","title":"月报"}',
      timeoutSeconds: 120,
      status: 'pending'
    },
    streaming: false,
    done: false
  } as unknown as ChatMessage
}

async function mountPanel(messages: ChatMessage[]): Promise<ReturnType<typeof mount>> {
  const store = useAiStore()
  store.messages = messages
  store.historyLoaded = true
  const { default: AiPanel } = await import('@/components/AiPanel/AiPanel.vue')
  const wrapper = mount(AiPanel, { global: { stubs } })
  await wrapper.vm.$nextTick()
  return wrapper
}

describe('create_task 确认卡：预检 target 无任务号 ⇒ 用「创建」句式', () => {
  it('待决卡头是「待你确认：创建导出配置任务『月报』」，不出现 undefined 任务号', async () => {
    const wrapper = await mountPanel([
      hitlMessage({
        kind: 'tool',
        seg: 0,
        toolCallId: 'c-create',
        name: 'create_task',
        kind2: 'CONFIRM',
        status: 'pending',
        args: '{"type":"EXPORT","title":"月报"}',
        timeoutSeconds: 120,
        requiresAction: true,
        preflight: CREATE_PREFLIGHT
      })
    ])

    const title = wrapper.find('[data-testid="card-title-c-create"]').text()
    expect(title).toBe('待你确认：创建导出配置任务『月报』')
    expect(title).not.toContain('undefined')
    expect(title).not.toContain('#')
    // 普通确认卡不展示知情摘要或额外三字段。
    expect(wrapper.find('[data-testid="gate-facts-toggle"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('已决只读卡头去掉「待你确认：」前缀，仍是创建句（不套任务号模板）', async () => {
    const wrapper = await mountPanel([
      hitlMessage({
        kind: 'tool',
        seg: 0,
        toolCallId: 'c-create-done',
        name: 'create_task',
        kind2: 'CONFIRM',
        status: 'succeeded',
        decision: 'approved',
        args: '{"type":"EXPORT","title":"月报"}',
        result: '已创建导出任务 #12',
        requiresAction: false,
        preflight: CREATE_PREFLIGHT
      })
    ])

    const title = wrapper.find('[data-testid="card-title-c-create-done"]').text()
    expect(title).toBe('创建导出配置任务『月报』')
    expect(title).not.toContain('undefined')
    wrapper.unmount()
  })

  it('创建卡用 configSummary/conditionSummary 覆盖裸 defCodes/conditions', async () => {
    const wrapper = await mountPanel([
      hitlMessage({
        kind: 'tool',
        seg: 0,
        toolCallId: 'c-create-summary',
        name: 'create_task',
        kind2: 'CONFIRM',
        status: 'pending',
        args: JSON.stringify({
          type: 'EXPORT',
          title: '月报',
          defCodes: ['MERP_HTAX_SS_140'],
          conditions: {fields: [{fieldCode: 'taxCalcCommunityCode', operator: 'IN', value: ['0021']}]}
        }),
        timeoutSeconds: 120,
        requiresAction: true,
        preflight: {
          ...CREATE_PREFLIGHT,
          configSummary: 'MERP_HTAX_SS_140（税则配置）',
          conditionSummary: '计税单元：0021'
        } as unknown as ToolPreflight
      })
    ])

    const rows = wrapper.get('[data-testid="gate-rows"]').text()
    expect(rows).toContain('MERP_HTAX_SS_140（税则配置）')
    expect(rows).toContain('计税单元：0021')
    expect(rows).not.toContain('fieldCode')
    expect(rows).not.toContain('taxCalcCommunityCode')
  })

  it('创建卡缺配置/条件摘要时两行仍显示「暂未确定」', async () => {
    const wrapper = await mountPanel([
      hitlMessage({
        kind: 'tool',
        seg: 0,
        toolCallId: 'c-create-empty-summary',
        name: 'create_task',
        kind2: 'CONFIRM',
        status: 'pending',
        args: '{"type":"EXPORT"}',
        timeoutSeconds: 120,
        requiresAction: true,
        preflight: {
          target: {type: 'EXPORT', title: '月报'},
          impact: '将创建 EXPORT 任务「月报」',
          publishMode: null
        } as unknown as ToolPreflight
      })
    ])

    const rows = wrapper.get('[data-testid="gate-rows"]').text()
    expect(rows).toContain('配置项')
    expect(rows).toContain('筛选条件')
    expect((rows.match(/暂未确定/g) ?? []).length).toBeGreaterThanOrEqual(2)
  })
})

describe('create_task 确认卡：任务类型单行与 IMPORT 摘要防御', () => {
  const IMPORT_PREFLIGHT = {
    target: {type: 'IMPORT', title: '导入任务'},
    checks: [{name: '创建类型合法', pass: true, detail: ''}],
    impact: '将创建 IMPORT 任务「导入任务」（创建≠执行，不启动作业）',
    conditionSummary: '不适用（导入任务不使用导出筛选条件）',
    configSummary: '暂未确定',
    publishMode: null,
    reportHash: 'hash-import'
  } as unknown as ToolPreflight

  it('IMPORT 通用确认卡：只显示一行工具 taskType，不渲染后果句与导出筛选占位', async () => {
    const wrapper = await mountPanel([
      hitlMessage({
        kind: 'tool',
        seg: 0,
        toolCallId: 'c-import',
        name: 'create_task',
        kind2: 'CONFIRM',
        status: 'pending',
        args: '{"taskType":"IMPORT","title":"导入任务"}',
        timeoutSeconds: 120,
        requiresAction: true,
        preflight: IMPORT_PREFLIGHT
      })
    ])

    // 复用通用确认卡：不新增第二套确认 UI
    expect(wrapper.find('[data-testid="hitl-gate"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="gate-consequence"]').exists()).toBe(false)
    const rows = wrapper.get('[data-testid="gate-rows"]').text()
    expect((rows.match(/任务类型/g) ?? []).length).toBe(1)
    expect(rows).toContain('导入配置')
    expect(rows).toContain('配置项')
    expect(rows).toContain('暂未确定')
    expect(rows).not.toContain('任务名称')
    expect(rows).not.toContain('导入任务')
    expect(rows).not.toContain('筛选条件')
    wrapper.unmount()
  })

  it('IMPORT 通用确认卡保留有意义的配置摘要，仍不渲染筛选条件', async () => {
    const wrapper = await mountPanel([
      hitlMessage({
        kind: 'tool',
        seg: 0,
        toolCallId: 'c-import-defs',
        name: 'create_task',
        kind2: 'CONFIRM',
        status: 'pending',
        args: '{"taskType":"IMPORT","title":"导入任务","defCodes":["COUNTRY"]}',
        timeoutSeconds: 120,
        requiresAction: true,
        preflight: {
          ...IMPORT_PREFLIGHT,
          configSummary: 'COUNTRY（国家）',
          conditionSummary: '不适用（导入任务不使用导出筛选条件）'
        } as unknown as ToolPreflight
      })
    ])

    const rows = wrapper.get('[data-testid="gate-rows"]').text()
    expect((rows.match(/任务类型/g) ?? []).length).toBe(1)
    expect(rows).toContain('配置项')
    expect(rows).toContain('COUNTRY（国家）')
    expect(rows).not.toContain('任务名称')
    expect(rows).not.toContain('导入任务')
    expect(rows).not.toContain('筛选条件')
    wrapper.unmount()
  })

  it('IMPORT 确认卡：旧载荷“当前：暂未确定”显示暂未确定配置行，真实候选与明确清空保留', async () => {
    const hidden = await mountPanel([
      hitlMessage({
        kind: 'tool',
        seg: 0,
        toolCallId: 'c-import-current-undetermined',
        name: 'create_task',
        kind2: 'CONFIRM',
        status: 'pending',
        args: '{"taskType":"IMPORT","title":"导入任务"}',
        timeoutSeconds: 120,
        requiresAction: true,
        preflight: {
          ...IMPORT_PREFLIGHT,
          configSummary: '当前：暂未确定'
        } as unknown as ToolPreflight
      })
    ])
    const hiddenRows = hidden.get('[data-testid="gate-rows"]').text()
    expect(hiddenRows).toContain('配置项')
    expect(hiddenRows).toContain('暂未确定')
    expect(hiddenRows).not.toContain('当前：暂未确定')
    expect(hiddenRows).not.toContain('任务名称')
    hidden.unmount()

    const candidate = await mountPanel([
      hitlMessage({
        kind: 'tool',
        seg: 0,
        toolCallId: 'c-import-current-candidate',
        name: 'create_task',
        kind2: 'CONFIRM',
        status: 'pending',
        args: '{"taskType":"IMPORT","title":"导入任务"}',
        timeoutSeconds: 120,
        requiresAction: true,
        preflight: {
          ...IMPORT_PREFLIGHT,
          configSummary: '当前：暂未确定；本次候选：COUNTRY'
        } as unknown as ToolPreflight
      })
    ])
    const candidateRows = candidate.get('[data-testid="gate-rows"]').text()
    expect(candidateRows).toContain('配置项')
    expect(candidateRows).toContain('当前：暂未确定；本次候选：COUNTRY')
    candidate.unmount()

    const cleared = await mountPanel([
      hitlMessage({
        kind: 'tool',
        seg: 0,
        toolCallId: 'c-import-current-empty',
        name: 'create_task',
        kind2: 'CONFIRM',
        status: 'pending',
        args: '{"taskType":"IMPORT","title":"导入任务"}',
        timeoutSeconds: 120,
        requiresAction: true,
        preflight: {
          ...IMPORT_PREFLIGHT,
          configSummary: '当前：暂未确定；本次候选：（空）'
        } as unknown as ToolPreflight
      })
    ])
    const clearedRows = cleared.get('[data-testid="gate-rows"]').text()
    expect(clearedRows).toContain('配置项')
    expect(clearedRows).toContain('当前：暂未确定；本次候选：（空）')
    cleared.unmount()
  })

  it('IMPORT 确认卡英文旧载荷：Current: Not determined 显示 Not determined，真实候选与 (empty) 保留', async () => {
    applyLocale('en-US')
    const hidden = await mountPanel([
      hitlMessage({
        kind: 'tool',
        seg: 0,
        toolCallId: 'c-import-current-undetermined-en',
        name: 'create_task',
        kind2: 'CONFIRM',
        status: 'pending',
        args: '{"taskType":"IMPORT","title":"导入任务"}',
        timeoutSeconds: 120,
        requiresAction: true,
        preflight: {
          ...IMPORT_PREFLIGHT,
          configSummary: 'Current: Not determined'
        } as unknown as ToolPreflight
      })
    ])
    const hiddenRows = hidden.get('[data-testid="gate-rows"]').text()
    expect(hiddenRows).toContain('Definitions')
    expect(hiddenRows).toContain('Not determined')
    expect(hiddenRows).not.toContain('Current: Not determined')
    expect(hiddenRows).not.toContain('Task name')
    hidden.unmount()

    const candidate = await mountPanel([
      hitlMessage({
        kind: 'tool',
        seg: 0,
        toolCallId: 'c-import-current-candidate-en',
        name: 'create_task',
        kind2: 'CONFIRM',
        status: 'pending',
        args: '{"taskType":"IMPORT","title":"导入任务"}',
        timeoutSeconds: 120,
        requiresAction: true,
        preflight: {
          ...IMPORT_PREFLIGHT,
          configSummary: 'Current: Not determined; this request: COUNTRY'
        } as unknown as ToolPreflight
      })
    ])
    const candidateRows = candidate.get('[data-testid="gate-rows"]').text()
    expect(candidateRows).toContain('Definitions')
    expect(candidateRows).toContain('Current: Not determined; this request: COUNTRY')
    candidate.unmount()

    const cleared = await mountPanel([
      hitlMessage({
        kind: 'tool',
        seg: 0,
        toolCallId: 'c-import-current-empty-en',
        name: 'create_task',
        kind2: 'CONFIRM',
        status: 'pending',
        args: '{"taskType":"IMPORT","title":"导入任务"}',
        timeoutSeconds: 120,
        requiresAction: true,
        preflight: {
          ...IMPORT_PREFLIGHT,
          configSummary: 'Current: Not determined; this request: (empty)'
        } as unknown as ToolPreflight
      })
    ])
    const clearedRows = cleared.get('[data-testid="gate-rows"]').text()
    expect(clearedRows).toContain('Definitions')
    expect(clearedRows).toContain('Current: Not determined; this request: (empty)')
    cleared.unmount()
    applyLocale('zh-CN')
  })

  it('IMPORT 未确定摘要与原始 defCodes 冲突时，pending 与结局帧都显示当前语言未确定', async () => {
    const cases = [
      {locale: 'zh-CN' as const, label: '配置项', expected: '暂未确定', summaries: ['暂未确定', '当前：暂未确定']},
      {locale: 'en-US' as const, label: 'Definitions', expected: 'Not determined', summaries: ['Not determined', 'Current: Not determined']}
    ]
    let seq = 0
    for (const item of cases) {
      applyLocale(item.locale)
      try {
        for (const configSummary of item.summaries) {
          const args = '{"taskType":"IMPORT","title":"导入任务","defCodes":["COUNTRY"]}'
          const preflight = {
            ...IMPORT_PREFLIGHT,
            configSummary
          } as unknown as ToolPreflight
          const pendingId = `c-import-conflict-pending-${seq++}`
          const pending = await mountPanel([
            hitlMessage({
              kind: 'tool',
              seg: 0,
              toolCallId: pendingId,
              name: 'create_task',
              kind2: 'CONFIRM',
              status: 'pending',
              args,
              timeoutSeconds: 120,
              requiresAction: true,
              preflight
            })
          ])
          const pendingRows = pending.get('[data-testid="gate-rows"]').text()
          expect(pendingRows, `${item.locale} ${configSummary} pending`).toContain(item.label)
          expect(pendingRows, `${item.locale} ${configSummary} pending`).toContain(item.expected)
          expect(pendingRows, `${item.locale} ${configSummary} pending`).not.toContain('COUNTRY')
          pending.unmount()

          for (const terminal of [
            {status: 'succeeded', decision: 'approved'},
            {status: 'failed', decision: 'approved'},
            {status: 'rejected', decision: 'rejected'},
            {status: 'expired', decision: undefined}
          ] as const) {
            const id = `c-import-conflict-${terminal.status}-${seq++}`
            const wrapper = await mountPanel([
              hitlMessage({
                kind: 'tool',
                seg: 0,
                toolCallId: id,
                name: 'create_task',
                kind2: 'CONFIRM',
                status: terminal.status,
                decision: terminal.decision,
                args,
                result: '已创建导入任务 #12',
                requiresAction: false,
                preflight
              } as ToolPart)
            ])
            const rows = wrapper.get(`[data-testid="ro-rows-${id}"]`).text()
            expect(rows, `${item.locale} ${configSummary} ${terminal.status}`).toContain(item.label)
            expect(rows, `${item.locale} ${configSummary} ${terminal.status}`).toContain(item.expected)
            expect(rows, `${item.locale} ${configSummary} ${terminal.status}`).not.toContain('COUNTRY')
            wrapper.unmount()
          }
        }
      } finally {
        applyLocale('zh-CN')
      }
    }
  })

  it('EXPORT 确认卡不套用 IMPORT 占位过滤：当前：暂未确定照常显示', async () => {
    const wrapper = await mountPanel([
      hitlMessage({
        kind: 'tool',
        seg: 0,
        toolCallId: 'c-export-current-undetermined',
        name: 'create_task',
        kind2: 'CONFIRM',
        status: 'pending',
        args: '{"taskType":"EXPORT","title":"月报"}',
        timeoutSeconds: 120,
        requiresAction: true,
        preflight: {
          ...CREATE_PREFLIGHT,
          target: {type: 'EXPORT', title: '月报'},
          configSummary: '当前：暂未确定',
          conditionSummary: '计税单元：0021'
        } as unknown as ToolPreflight
      })
    ])

    const rows = wrapper.get('[data-testid="gate-rows"]').text()
    expect(rows).toContain('配置项')
    expect(rows).toContain('当前：暂未确定')
    expect(rows).toContain('筛选条件')
    expect(rows).toContain('计税单元：0021')
    wrapper.unmount()
  })

  it('EXPORT 通用确认卡：以工具 taskType 为权威只显示一行，配置与条件摘要保留', async () => {
    const wrapper = await mountPanel([
      hitlMessage({
        kind: 'tool',
        seg: 0,
        toolCallId: 'c-export-tasktype',
        name: 'create_task',
        kind2: 'CONFIRM',
        status: 'pending',
        args: '{"taskType":"EXPORT","title":"月报","defCodes":["COUNTRY"],"conditions":{"fields":[{"fieldCode":"taxCalcCommunityCode","operator":"IN","value":["0021"]}]}}',
        timeoutSeconds: 120,
        requiresAction: true,
        preflight: {
          ...CREATE_PREFLIGHT,
          target: {type: 'EXPORT', title: '月报'},
          configSummary: 'COUNTRY（国家）',
          conditionSummary: '计税单元：0021'
        } as unknown as ToolPreflight
      })
    ])

    const rows = wrapper.get('[data-testid="gate-rows"]').text()
    expect((rows.match(/任务类型/g) ?? []).length).toBe(1)
    expect(rows).toContain('导出配置')
    expect(rows).toContain('配置项')
    expect(rows).toContain('COUNTRY（国家）')
    expect(rows).toContain('筛选条件')
    expect(rows).toContain('计税单元：0021')
    expect(rows).not.toContain('任务名称')
    expect(rows).not.toContain('月报')
    expect(wrapper.get('[data-testid="gate-consequence"]').text()).toBe('不会立即开始导出。')
    wrapper.unmount()
  })

  it('IMPORT/EXPORT 创建卡在有/无 preflight 的 pending、历史与结局帧均无任务名称且配置行常驻', async () => {
    const types = ['IMPORT', 'EXPORT'] as const
    const variants = ['none', 'undetermined', 'known'] as const
    const terminals = [
      {status: 'succeeded', decision: 'approved'},
      {status: 'failed', decision: 'approved'},
      {status: 'rejected', decision: 'rejected'},
      {status: 'expired', decision: undefined}
    ] as const
    let index = 0
    for (const type of types) {
      for (const variant of variants) {
        const title = type === 'IMPORT' ? '导入任务' : '月报'
        const args = JSON.stringify(type === 'IMPORT' ? {taskType: 'IMPORT', title} : {taskType: 'EXPORT', title})
        const preflight = variant === 'none'
            ? undefined
            : variant === 'undetermined'
                ? {
                    target: {type, title},
                    checks: [{name: '创建类型合法', pass: true, detail: ''}],
                    impact: `将创建 ${type} 任务「${title}」`,
                    configSummary: '暂未确定',
                    conditionSummary: type === 'EXPORT' ? '暂未确定' : '不适用（导入任务不使用导出筛选条件）',
                    publishMode: null,
                    reportHash: `hash-${type}-${variant}`
                  } as unknown as ToolPreflight
                : {
                    target: {type, title},
                    checks: [{name: '创建类型合法', pass: true, detail: ''}],
                    impact: `将创建 ${type} 任务「${title}」`,
                    configSummary: type === 'IMPORT' ? 'COUNTRY（国家）' : 'MERP_HTAX_SS_140（税则配置）',
                    conditionSummary: type === 'EXPORT' ? '计税单元：0021' : '不适用（导入任务不使用导出筛选条件）',
                    publishMode: null,
                    reportHash: `hash-${type}-${variant}`
                  } as unknown as ToolPreflight
        const expectedConfig = variant === 'known'
            ? (type === 'IMPORT' ? 'COUNTRY（国家）' : 'MERP_HTAX_SS_140（税则配置）')
            : '暂未确定'

        const pendingId = `c-matrix-${type}-${variant}-pending-${index++}`
        const pending = await mountPanel([
          hitlMessage({
            kind: 'tool',
            seg: 0,
            toolCallId: pendingId,
            name: 'create_task',
            kind2: 'CONFIRM',
            status: 'pending',
            args,
            timeoutSeconds: 120,
            requiresAction: true,
            preflight
          } as ToolPart)
        ])
        const pendingRows = pending.get('[data-testid="gate-rows"]').text()
        expect(pendingRows, pendingId).toContain('任务类型')
        expect(pendingRows, pendingId).toContain(type === 'IMPORT' ? '导入配置' : '导出配置')
        expect(pendingRows, pendingId).toContain('配置项')
        expect(pendingRows, pendingId).toContain(expectedConfig)
        expect(pendingRows, pendingId).not.toContain('任务名称')
        expect(pendingRows, pendingId).not.toContain(title)
        expect(pendingRows.includes('筛选条件'), pendingId).toBe(type === 'EXPORT')
        pending.unmount()

        for (const terminal of terminals) {
          const terminalId = `c-matrix-${type}-${variant}-${terminal.status}-${index++}`
          const wrapper = await mountPanel([
            hitlMessage({
              kind: 'tool',
              seg: 0,
              toolCallId: terminalId,
              name: 'create_task',
              kind2: 'CONFIRM',
              status: terminal.status,
              decision: terminal.decision,
              args,
              result: type === 'IMPORT' ? '已创建导入任务 #12' : '已创建导出任务 #12',
              requiresAction: false,
              preflight
            } as ToolPart)
          ])
          const rows = wrapper.get(`[data-testid="ro-rows-${terminalId}"]`).text()
          expect(rows, terminalId).toContain('任务类型')
          expect(rows, terminalId).toContain(type === 'IMPORT' ? '导入配置' : '导出配置')
          expect(rows, terminalId).toContain('配置项')
          expect(rows, terminalId).toContain(expectedConfig)
          expect(rows, terminalId).not.toContain('任务名称')
          expect(rows, terminalId).not.toContain(title)
          expect(rows.includes('筛选条件'), terminalId).toBe(type === 'EXPORT')
          wrapper.unmount()
        }
      }
    }
  })
})

describe('create_task 操作提示只读隐藏与业务影响对照', () => {
  const CONSEQUENCE = '不会立即开始导出。'
  const EXPORT_ARGS = '{"taskType":"EXPORT","title":"月报"}'
  const IMPORT_ARGS = '{"taskType":"IMPORT","title":"导入任务"}'
  const EXPORT_PREFLIGHT = {
    ...CREATE_PREFLIGHT,
    target: {type: 'EXPORT', title: '月报'},
    configSummary: 'MERP_HTAX_SS_140（税则配置）',
    conditionSummary: '计税单元：0021'
  } as unknown as ToolPreflight
  const IMPORT_PREFLIGHT = {
    ...CREATE_PREFLIGHT,
    target: {type: 'IMPORT', title: '导入任务'},
    impact: '将创建 IMPORT 任务「导入任务」（创建≠执行，不启动作业）',
    configSummary: 'COUNTRY（国家）',
    conditionSummary: '不适用（导入任务不使用导出筛选条件）'
  } as unknown as ToolPreflight

  it('pending 与 submitting 继续显示“不会立即开始导出。”且提交中按钮保持禁用', async () => {
    const pendingId = 'c-consequence-pending'
    const pending = await mountPanel([
      hitlMessage({
        kind: 'tool',
        seg: 0,
        toolCallId: pendingId,
        name: 'create_task',
        kind2: 'CONFIRM',
        status: 'pending',
        args: EXPORT_ARGS,
        timeoutSeconds: 120,
        requiresAction: true,
        preflight: EXPORT_PREFLIGHT
      })
    ])
    expect(pending.get('[data-testid="gate-consequence"]').text()).toBe(CONSEQUENCE)
    expect(pending.find('[data-testid="gate-syncing"]').exists()).toBe(false)
    expect(pending.get('[data-testid="gate-actions"]').text()).toContain('批准')
    expect(pending.get('[data-testid="gate-actions"]').text()).toContain('拒绝')
    pending.unmount()

    const submittingId = 'c-consequence-submitting'
    const store = useAiStore()
    store.gateSubmissions = {
      [submittingId]: {decision: 'approved', submittedAt: 1, syncing: false}
    }
    const submitting = await mountPanel([
      hitlMessage({
        kind: 'tool',
        seg: 0,
        toolCallId: submittingId,
        name: 'create_task',
        kind2: 'CONFIRM',
        status: 'pending',
        args: EXPORT_ARGS,
        timeoutSeconds: 120,
        requiresAction: true,
        preflight: EXPORT_PREFLIGHT
      })
    ])
    expect(submitting.get('[data-testid="gate-consequence"]').text()).toBe(CONSEQUENCE)
    expect(submitting.find('[data-testid="gate-syncing"]').exists()).toBe(true)
    const actions = submitting.get('[data-testid="gate-actions"]')
    expect(actions.text()).toContain('同步中…')
    for (const button of actions.findAll('button')) {
      expect(button.attributes('disabled')).toBeDefined()
    }
    submitting.unmount()
  })

  it('EXPORT approved/running/succeeded/failed/rejected/cancelled/stopped 只读均无 ro-consequence，保留权威结果、卡头状态与 ro-rows', async () => {
    const cases = [
      {name: 'approved', status: 'running', decision: 'approved', badge: '已批准', result: '已创建导出任务 #12', stopped: false},
      {name: 'running', status: 'running', decision: undefined, badge: '已批准', result: '已创建导出任务 #12', stopped: false},
      {name: 'succeeded', status: 'succeeded', decision: 'approved', badge: '已批准', result: '已创建导出任务 #12', stopped: false},
      {name: 'failed', status: 'failed', decision: 'approved', badge: '已批准', result: '创建任务失败', stopped: false},
      {name: 'rejected', status: 'rejected', decision: 'rejected', badge: '已拒绝', result: '未创建任务', stopped: false},
      {name: 'cancelled', status: 'cancelled', decision: 'cancel', badge: '已取消', result: '未创建任务', stopped: false},
      {name: 'stopped', status: 'cancelled', decision: 'cancel', badge: '已取消', result: '未创建任务', stopped: true}
    ] as const
    let index = 0
    for (const item of cases) {
      const id = `c-readonly-${item.name}-${index++}`
      const message = hitlMessage({
        kind: 'tool',
        seg: 0,
        toolCallId: id,
        name: 'create_task',
        kind2: 'CONFIRM',
        status: item.status,
        decision: item.decision,
        args: EXPORT_ARGS,
        result: item.result,
        requiresAction: false,
        preflight: EXPORT_PREFLIGHT
      } as ToolPart)
      if (item.stopped) {
        message.stopped = true
      }
      const wrapper = await mountPanel([message])
      const stored = useAiStore().messages[0]!.parts.find(
          (part): part is ToolPart => part.kind === 'tool' && part.toolCallId === id)
      expect(stored?.result, id).toBe(item.result)
      expect(wrapper.get(`[data-testid="ro-badge-${id}"]`).text(), id).toBe(item.badge)
      const rows = wrapper.get(`[data-testid="ro-rows-${id}"]`).text()
      expect(rows, id).toContain('导出配置')
      expect(rows, id).toContain('MERP_HTAX_SS_140（税则配置）')
      expect(rows, id).toContain('计税单元：0021')
      expect(wrapper.find(`[data-testid="ro-consequence-${id}"]`).exists(), id).toBe(false)
      expect(wrapper.find('[data-testid^="ro-consequence-"]').exists(), id).toBe(false)
      expect(wrapper.text(), id).not.toContain(CONSEQUENCE)
      wrapper.unmount()
    }
  })

  it('历史恢复的 create_task EXPORT 同样无 ro-consequence 且业务结果保留', async () => {
    const summaryPreflight = {
      target: {type: 'EXPORT', title: '月报'},
      impact: '将创建 EXPORT 任务「月报」',
      configSummary: 'MERP_HTAX_SS_140（税则配置）',
      conditionSummary: '计税单元：0021'
    } as unknown as ToolPreflight
    for (let round = 0; round < 2; round++) {
      const id = `c-history-readonly-${round}`
      const wrapper = await mountPanel([
        hitlMessage({
          kind: 'tool',
          seg: 0,
          toolCallId: id,
          name: 'create_task',
          kind2: 'CONFIRM',
          status: 'succeeded',
          decision: 'approved',
          args: EXPORT_ARGS,
          result: '已创建导出任务 #12',
          requiresAction: false,
          preflight: summaryPreflight
        } as ToolPart)
      ])
      expect(wrapper.get(`[data-testid="ro-badge-${id}"]`).text()).toBe('已批准')
      expect(wrapper.get(`[data-testid="ro-rows-${id}"]`).text()).toContain('MERP_HTAX_SS_140（税则配置）')
      expect(wrapper.find(`[data-testid="ro-consequence-${id}"]`).exists()).toBe(false)
      expect(wrapper.find('[data-testid^="ro-consequence-"]').exists()).toBe(false)
      expect(useAiStore().messages[0]!.parts.find(
          (part): part is ToolPart => part.kind === 'tool' && part.toolCallId === id)?.result)
          .toBe('已创建导出任务 #12')
      wrapper.unmount()
    }
  })

  it('IMPORT 创建卡只读无 ro-consequence；Excel 只读移除 preflight.impact 与影响提示', async () => {
    const importId = 'c-import-readonly-consequence'
    const importWrapper = await mountPanel([
      hitlMessage({
        kind: 'tool',
        seg: 0,
        toolCallId: importId,
        name: 'create_task',
        kind2: 'CONFIRM',
        status: 'succeeded',
        decision: 'approved',
        args: IMPORT_ARGS,
        result: '已创建导入任务 #12',
        requiresAction: false,
        preflight: IMPORT_PREFLIGHT
      } as ToolPart)
    ])
    expect(importWrapper.get(`[data-testid="ro-badge-${importId}"]`).text()).toBe('已批准')
    expect(importWrapper.get(`[data-testid="ro-rows-${importId}"]`).text()).toContain('COUNTRY（国家）')
    expect(importWrapper.find('[data-testid^="ro-consequence-"]').exists()).toBe(false)
    importWrapper.unmount()

    const excelCases = [
      {
        name: 'excel_edit',
        target: {workbookId: '7:DEMO', workbookName: '演示配置', sheetName: 'Sheet1', sheetIndex: 0},
        impact: '批准后将在当前 Workbook 按上述操作顺序编辑普通数据；执行前仍会复核公式、合并、实例与版本。'
      },
      {
        name: 'excel_replace',
        target: {workbookId: '7:DEMO', workbookName: '演示配置', sheetName: 'Sheet1', sheetIndex: 0},
        impact: '批准后将在当前 Workbook 按上述条件执行替换；执行前仍会复核记录与版本。'
      },
      {
        name: 'excel_history',
        target: {workbookId: '7:DEMO', workbookName: '演示配置', sheetName: 'Sheet1', sheetIndex: 0, action: 'UNDO', steps: 1},
        impact: '批准后将在当前 Workbook 按 AI 编辑计划撤销或恢复；执行前仍会核对计划前后状态。'
      }
    ]
    let index = 0
    for (const item of excelCases) {
      const id = `c-excel-consequence-${index++}`
      const wrapper = await mountPanel([
        hitlMessage({
          kind: 'tool',
          seg: 0,
          toolCallId: id,
          name: item.name,
          kind2: 'CONFIRM',
          status: 'succeeded',
          decision: 'approved',
          args: '{}',
          result: '已执行',
          requiresAction: false,
          preflight: {
            target: item.target,
            checks: [],
            impact: item.impact,
            conditionSummary: null,
            publishMode: null,
            reportHash: `hash-${id}`
          } as unknown as ToolPreflight
        } as ToolPart)
      ])
      expect(wrapper.get(`[data-testid="ro-badge-${id}"]`).text(), id).toBe('已批准')
      expect(wrapper.get(`[data-testid="ro-rows-${id}"]`).text(), id).toContain('演示配置 (7:DEMO)')
      expect(wrapper.find(`[data-testid="ro-consequence-${id}"]`).exists(), id).toBe(false)
      expect(wrapper.text(), id).not.toContain(item.impact)
      expect(wrapper.text(), id).not.toContain(CONSEQUENCE)
      wrapper.unmount()
    }
  })
})
