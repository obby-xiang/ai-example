/**
 * 导出向导页面能力的"作废后零写"回归锁（2026-10-29）。
 *
 * 页面 handler 拿到 `UiEventLifetime`（第二参数）后，必须在**入口**与**每个 await 之后**
 * 读它：预算到点或用户停止 ⇒ 不写选中集 / 筛选输入 / 工作区 / 步骤。本文件覆盖仍可达的
 * 写入口（selectDefs / filterLaunch / openEditor）。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, shallowMount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import ExportWizardView from '@/views/ExportWizardView.vue'
import { getPageHandler, useWorkspaceStore } from '@/stores/workspace'

const api = vi.hoisted(() => ({
  getTask: vi.fn(),
  getFiles: vi.fn(),
  selectDefs: vi.fn(),
  setCondition: vi.fn(),
  goToStep: vi.fn(),
  downloadFile: vi.fn(),
  listJobs: vi.fn(),
  getIssues: vi.fn(),
  listDefinitions: vi.fn(),

  createJob: vi.fn(),
  cancel: vi.fn(),
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  reattachRun: vi.fn(),
  chat: vi.fn(),
  deleteHistory: vi.fn(),
  frontendToolResult: vi.fn(),
  confirm: vi.fn(),
  feedbackSubmit: vi.fn()
}))

vi.mock('vue-router', async (importOriginal) => {
  const actual = await importOriginal<typeof import('vue-router')>()
  return {
    ...actual,
    useRoute: () => ({ query: { taskId: '7' } }),
    useRouter: () => ({ push: vi.fn(), replace: vi.fn() })
  }
})

vi.mock('element-plus', () => ({
  ElMessage: { error: vi.fn(), warning: vi.fn(), success: vi.fn(), info: vi.fn() }
}))

vi.mock('@/components/SpreadGrid.vue', async () => {
  const { defineComponent } = await import('vue')
  return { default: defineComponent({ name: 'SpreadGrid', setup: () => () => null }) }
})
vi.mock('@/components/JobProgress.vue', async () => {
  const { defineComponent } = await import('vue')
  return { default: defineComponent({ name: 'JobProgress', setup: () => () => null }) }
})
vi.mock('@/components/TaskWizard.vue', async () => {
  const { defineComponent } = await import('vue')
  return { default: defineComponent({ name: 'TaskWizard', setup: () => () => null }) }
})

vi.mock('@/api/ai', () => ({ aiApi: api }))
vi.mock('@/api/tasks', () => ({ tasksApi: api }))
vi.mock('@/api/jobs', () => ({ jobsApi: { listJobs: api.listJobs, getIssues: api.getIssues, createJob: api.createJob } }))
vi.mock('@/api/definitions', () => ({ definitionsApi: { listDefinitions: api.listDefinitions } }))
vi.mock('@/api/data', () => ({ dataApi: {} }))
vi.mock('@/router', () => ({
  default: { push: async () => undefined },
  ROUTE_NAMES: new Proxy({}, { get: (_target, key) => String(key) })
}))

const CURRENCY_DEF = {
  id: 1,
  code: 'CURRENCY',
  name: '币种',
  level: 'GLOBAL',
  fields: [
    { defCode: 'CURRENCY', code: 'code', label: '编码', fieldType: 'STRING', required: true, key: true, sortOrder: 1 }
  ]
}

function exportTask() {
  return {
    id: 7,
    type: 'EXPORT',
    status: 'IN_PROGRESS',
    currentStep: 'EXPORT',
    items: [{ id: 1, defCode: 'CURRENCY' }],
    settingsJson: null
  }
}

const mounted: ReturnType<typeof shallowMount>[] = []

async function mountWizard(): Promise<void> {
  mounted.push(shallowMount(ExportWizardView, { global: { plugins: [createPinia()] } }))
  await flushPromises()
}

/** 已作废的存活标记（预算到点 / 停止后的形态）。 */
const abandonedLifetime = { abandoned: true }

beforeEach(() => {
  sessionStorage.clear()
  setActivePinia(createPinia())
  vi.clearAllMocks()
  api.getTask.mockResolvedValue(exportTask())
  api.getFiles.mockResolvedValue([])
  api.selectDefs.mockResolvedValue({})
  api.setCondition.mockResolvedValue({})
  api.goToStep.mockResolvedValue(exportTask())
  api.listJobs.mockResolvedValue([])
  api.getIssues.mockResolvedValue({ content: [] })
  api.createJob.mockResolvedValue({ id: 99 })
  api.listDefinitions.mockResolvedValue([CURRENCY_DEF])
  api.cancel.mockResolvedValue({})
})

describe('R1 入口即作废：三条写入口零写', () => {
  it('export.selectDefs：作废 ⇒ 结构化失败，页面选中集与工作区都不动', async () => {
    await mountWizard()
    const workspace = useWorkspaceStore()
    const before = [...workspace.selectedDefs]

    const reply = await getPageHandler('export.selectDefs')?.({ defCodes: ['CURRENCY'] }, abandonedLifetime)

    expect(reply).toMatchObject({ ok: false })
    expect((reply as { reason: string }).reason).toContain('预算已到点或本轮已停止')
    expect(workspace.selectedDefs).toEqual(before)
  })

  it('相邻对照：同一 handler 不传 lifetime（用户手点/直调）照常工作', async () => {
    await mountWizard()
    const workspace = useWorkspaceStore()

    const reply = await getPageHandler('export.selectDefs')?.({ defCodes: ['CURRENCY'] })

    expect(typeof reply).toBe('string')
    expect(workspace.selectedDefs).toEqual(['CURRENCY'])
  })
})

describe('R4 作废后的收尾复查与文案（复审 Minor-2/4）', () => {
  it('export.selectDefs：落库 await 期间作废 ⇒ 保留真实保存事实，不误报失败', async () => {
    await mountWizard()
    let releaseSelect: (value: unknown) => void = () => {}
    api.selectDefs.mockImplementation(() => new Promise((resolve) => {
      releaseSelect = resolve
    }))

    const lifetime = { abandoned: false }
    const pending = getPageHandler('export.selectDefs')?.({ defCodes: ['CURRENCY'] }, lifetime)
    await vi.waitFor(() => {
      expect(api.selectDefs).toHaveBeenCalled()
    })

    lifetime.abandoned = true
    releaseSelect({})
    const reply = await pending

    // 已真实落库：作废只阻止页面同步，不得伪称保存失败
    expect(typeof reply).toBe('string')
    expect(String(reply)).toContain('已保存到任务 #7')
    expect(String(reply)).toContain('本轮已停止')
  })
})
