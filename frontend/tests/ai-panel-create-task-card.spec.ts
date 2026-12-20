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

describe('create_task IMPORT 确认卡：复用通用确认卡 + 导入专用后果文案', () => {
  const IMPORT_PREFLIGHT = {
    target: {type: 'IMPORT', title: '导入任务'},
    checks: [{name: '创建类型合法', pass: true, detail: ''}],
    impact: '将创建 IMPORT 任务「导入任务」（创建≠执行，不启动作业）',
    publishMode: null,
    reportHash: 'hash-import'
  } as unknown as ToolPreflight

  it('通用确认卡渲染 IMPORT 后果文案，且不出现导出筛选两行占位', async () => {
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
    expect(wrapper.get('[data-testid="gate-consequence"]').text())
      .toBe('不会立即开始导入；创建后请先选择配置项并上传文件。')
    // 导入创建没有导出筛选 schema：不渲染「配置项 / 筛选条件」两行占位
    const rows = wrapper.get('[data-testid="gate-rows"]').text()
    expect(rows).not.toContain('筛选条件')
    expect(rows).not.toContain('暂未确定')
    expect(rows).toContain('导入配置')
    wrapper.unmount()
  })
})
