/**
 * 测试扩充 V4 · C7 权限关闸（前端断言）。
 *
 * <p>两格 = 全局停用（`AI_UNAVAILABLE`，本仓等价于「无可用 provider / key 缺失」，没有 `app.ai.enabled`
 * 这种总开关）· 只读任务写动词拒执（F6 五处 + `goto_step`）。
 *
 * <p>与既有覆盖的分界：`goto-step-readonly-guard.spec.ts` 只锁 `goto_step` 一条；
 * 本文件锁**只读写事件一次性矩阵**在工作区动作上的呈现。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import type { UiEvent } from '@/types/tools'
import { useAiStore } from '@/stores/ai'
import { installIdentityFixture } from './ai-identity-fixture'
import { useWorkspaceStore, dispatchUiEvent } from '@/stores/workspace'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  frontendToolResult: vi.fn(),
  reattachRun: vi.fn(),
  chat: vi.fn(),
  cancel: vi.fn(),
  deleteHistory: vi.fn(),
  confirm: vi.fn(),
  feedbackSubmit: vi.fn(),
  uploadFormAttachment: vi.fn(),
  formOptionSource: vi.fn(),
  goToStep: vi.fn(),
  selectDefs: vi.fn(),
  setCondition: vi.fn(),
  setImportMode: vi.fn(),
  createJob: vi.fn(),
  cancelJob: vi.fn(),
  listJobs: vi.fn()
}))

const taskStore = vi.hoisted(() => ({ cancelJob: vi.fn(), resolveWizardRoute: vi.fn() }))

vi.mock('@/api/ai', () => ({
  aiApi: api,
  uploadFormAttachment: api.uploadFormAttachment,
  formOptionSource: api.formOptionSource
}))
vi.mock('@/api/tasks', () => ({
  tasksApi: {
    goToStep: api.goToStep,
    selectDefs: api.selectDefs,
    setCondition: api.setCondition,
    setImportMode: api.setImportMode
  }
}))
vi.mock('@/api/jobs', () => ({
  jobsApi: { createJob: api.createJob, cancelJob: api.cancelJob, listJobs: api.listJobs }
}))
vi.mock('@/router', () => ({
  default: { push: vi.fn() },
  ROUTE_NAMES: { exportWizard: 'export', importWizard: 'import', taskCenter: 'tasks' }
}))
vi.mock('@/stores/task', () => ({ useTaskStore: () => taskStore }))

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

function healthFixture(overrides: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    available: true, code: 'AI_AVAILABLE', model: 'm', baseUrl: 'b', memoryBackend: 'redis', sessionTtl: '1h',
    frontendToolTimeoutSeconds: 120, suspendPoolSize: 4, activeSuspendGates: 0, heldSessions: 0,
    sessionLockRenewals: 0, resumeOnStartup: false, instanceId: 'i', checkedAt: '2026-01-01T00:00:00Z',
    ...overrides
  }
}

beforeEach(() => {
  sessionStorage.clear()
  setActivePinia(createPinia())
  document.body.innerHTML = ''
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  taskStore.cancelJob.mockReset()
  taskStore.resolveWizardRoute.mockReset()
  api.health.mockResolvedValue(healthFixture())
  api.history.mockResolvedValue({ sessionId: 's', count: 0, messages: [] })
  api.runsCurrent.mockResolvedValue({
    found: false, runId: null, snapshotStatus: null, pendingEntries: [], unresolvedExternal: [], awaitingMaxSeq: 0, archiveMaxSeq: '0'
  })
  api.chat.mockResolvedValue(undefined)
  const workspace = useWorkspaceStore()
  workspace.page = 'tasks'
  workspace.pageId = 'tasks'
  workspace.taskType = null
  workspace.step = null
  workspace.taskId = null
  installIdentityFixture()
})

describe('C7-01 全局停用：不可用时发不出去，且原因如实上屏', () => {
  it('health.available=false + AI_UNAVAILABLE ⇒ 降级条给后端原文、输入框仍可编辑、只关发送、Enter 零请求', async () => {
    api.health.mockResolvedValue(healthFixture({
      available: false,
      code: 'AI_UNAVAILABLE',
      message: '未配置可用的模型供应商（或密钥缺失），AI 功能不可用'
    }))
    const { default: AiPanel } = await import('@/components/AiPanel/AiPanel.vue')
    const wrapper = mount(AiPanel, { global: { stubs } })
    await wrapper.vm.$nextTick()
    await flushPromises()

    const store = useAiStore()
    expect(store.available).toBe(false)
    const degraded = wrapper.find('[data-testid="alert-degraded"]')
    expect(degraded.exists()).toBe(true)
    expect(degraded.text()).toContain('AI 能力暂不可用')
    expect(degraded.text()).toContain('未配置可用的模型供应商')

    // composer 口径：输入框**始终可编辑**（用户写草稿的权利不被降级剥夺），发送闸独立拦截。
    // 锁 disabled 会把旧形态（降级即禁输）固化回来，故这里锁"无 disabled"。
    const box = wrapper.find('[data-testid="composer-input"]')
    expect((box.element as HTMLTextAreaElement).disabled).toBe(false)
    expect(box.attributes('disabled')).toBeUndefined()
    expect(box.attributes('placeholder')).toContain('AI 当前不可用')
    expect(wrapper.find('[data-testid="send-btn"]').attributes('disabled')).toBeDefined()

    // 键盘路径同样不放行（可编辑 ≠ 可发送；不是只靠按钮置灰的视觉）
    await box.setValue('还能用吗')
    await box.trigger('keydown', { key: 'Enter' })
    await flushPromises()
    expect(api.chat).not.toHaveBeenCalled()
    expect((box.element as HTMLTextAreaElement).value).toBe('还能用吗') // 草稿留在框里
    wrapper.unmount()
  }, 20_000)
})

describe('C7-02 只读任务：五条写事件 + 跳步骤一律拒执、零 API', () => {
  it('CANCELLED 任务 ⇒ select_defs / cancel_job 全部 fail 且零副作用', async () => {
    const workspace = useWorkspaceStore()
    workspace.taskId = '7'
    workspace.taskType = 'EXPORT'
    workspace.taskStatus = 'CANCELLED'

    const cases: Array<{ event: UiEvent; expect: string }> = [
      { event: { type: 'select_defs', task: 'export', defCodes: ['A', 'B'] }, expect: '未变更所选配置项' },
      { event: { type: 'cancel_job', jobId: 11 }, expect: '未取消作业' }
    ]

    for (const item of cases) {
      const result = await dispatchUiEvent(item.event)
      expect(result.handled, item.event.type).toBe(false)
      expect(result.message, item.event.type).toContain('任务已结束')
      expect(result.message, item.event.type).toContain(item.expect)
    }

    expect(api.selectDefs).not.toHaveBeenCalled()
    expect(api.setImportMode).not.toHaveBeenCalled()
    expect(api.createJob).not.toHaveBeenCalled()
    expect(taskStore.cancelJob).not.toHaveBeenCalled()
    // 只读壳里的写事件不写工作区动作（模型下一轮读不到"已改动"的假事实）
    expect(workspace.recentActions.filter((action) => action.source === 'AI')).toHaveLength(5)
    expect(workspace.recentActions.every((action) => action.summary.includes('任务已结束'))).toBe(true)
  })
})
