/**
 * R08：导出页旧结果/作业代次横幅与旧结果标签已按裁定整体清退（不是仅隐藏首轮）。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'

const api = vi.hoisted(() => ({
  getTask: vi.fn(),
  getFiles: vi.fn(),
  selectDefs: vi.fn(),
  setCondition: vi.fn(),
  goToStep: vi.fn(),
  downloadFile: vi.fn(),
  listJobs: vi.fn(),
  getIssues: vi.fn(),
  getJob: vi.fn(),
  listDefinitions: vi.fn(),
  saveBlob: vi.fn(),
  downloadBlob: vi.fn(),
  zipBlobs: vi.fn()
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
  ElMessage: { error: vi.fn(), warning: vi.fn(), success: vi.fn(), info: vi.fn() },
  ElMessageBox: { confirm: vi.fn() }
}))
vi.mock('@/api/tasks', () => ({ tasksApi: api }))
vi.mock('@/api/jobs', () => ({ jobsApi: { listJobs: api.listJobs, getIssues: api.getIssues, getJob: api.getJob } }))
vi.mock('@/api/definitions', () => ({ definitionsApi: { listDefinitions: api.listDefinitions } }))
vi.mock('@/api/http', async (importOriginal) => ({
  ...(await importOriginal<object>()) as object,
  saveBlob: api.saveBlob
}))
vi.mock('@/utils/excel', async (importOriginal) => ({
  ...(await importOriginal<object>()) as object,
  buildTemplateWorkbookJson: vi.fn().mockResolvedValue('{"sheets":{}}'),
  downloadBlob: api.downloadBlob,
  zipBlobs: api.zipBlobs
}))

import ExportWizardView from '@/views/ExportWizardView.vue'

const TASK_7 = {
  id: 7,
  type: 'EXPORT',
  status: 'IN_PROGRESS',
  items: [],
  currentStep: 'EXPORT'
}

const DEFS = [{
  code: 'DEMO',
  name: '演示配置',
  level: 'GLOBAL',
  fields: []
}]

const stubs = {
  'el-alert': { props: ['title'], template: '<div class="alert-stub">{{ title }}<slot /></div>' },
  'el-button': { template: '<button><slot /></button>' },
  'el-checkbox-group': { template: '<div><slot /></div>' },
  'el-checkbox': { template: '<label><slot /></label>' },
  'el-tabs': { template: '<div><slot /></div>' },
  'el-tab-pane': {
    props: ['label'],
    template: '<div class="tab-pane"><span class="tab-label">{{ label }}</span><slot /></div>'
  },
  'el-tag': { template: '<span><slot /></span>' },
  'el-steps': { template: '<div><slot /></div>' },
  'el-step': true,
  'el-empty': true,
  'el-progress': true,
  SpreadGrid: true,
  DefSelector: true,
  ConditionForm: true,
  JobProgress: {
    props: ['job'],
    template: '<div class="progress-stub">{{ job ? job.progress + " / " + job.total : "" }}</div>'
  }
}

function setupState(wrapper: ReturnType<typeof mount>): Record<string, unknown> {
  return (wrapper.vm as unknown as {$: {setupState: Record<string, unknown>}}).$.setupState
}

beforeEach(() => {
  sessionStorage.clear()
  setActivePinia(createPinia())
  vi.clearAllMocks()
  api.getTask.mockResolvedValue(TASK_7)
  api.getFiles.mockResolvedValue([])
  api.listJobs.mockResolvedValue([])
  api.getIssues.mockResolvedValue({ content: [] })
  api.listDefinitions.mockResolvedValue(DEFS)
  api.selectDefs.mockResolvedValue({})
  api.setCondition.mockResolvedValue({})
  api.goToStep.mockResolvedValue(TASK_7)
  api.saveBlob.mockResolvedValue(undefined)
  api.downloadBlob.mockResolvedValue(undefined)
  api.zipBlobs.mockResolvedValue(new Blob(['zip']))
})

describe('R08 · 旧结果横幅与旧结果标签清退', () => {
  it('首轮与再次导出都不出现旧结果横幅/旧结果标签，进度正常', async () => {
    const pinia = createPinia()
    const wrapper = mount(ExportWizardView, { attachTo: document.body, global: { plugins: [pinia], stubs } })
    await flushPromises()
    const state = setupState(wrapper)

    state.exportJob = {
      id: 88, taskId: 7, jobType: 'EXPORT', status: 'RUNNING',
      progress: 1, total: 2, errorCount: 0, warningCount: 0, items: []
    }
    state.resultsBatch = 1
    state.jobBatch = 2
    state.exportResults = []
    await flushPromises()

    // 首轮：作业在途、结果仍为空 —— 不再出现旧结果横幅/作业代次文案
    expect(wrapper.text()).not.toContain('旧结果')
    expect(wrapper.text()).not.toContain('第 2 次导出作业')
    expect(wrapper.find('.progress-stub').text()).toBe('1 / 2')

    // 再次导出：旧文件仍在展示 —— 同样不得出现旧结果横幅或标签后缀
    state.resultsBatch = 2
    state.jobBatch = 3
    state.exportResults = [{ defCode: 'DEMO', fileName: 'demo.xlsx', rowCount: 2 }]
    await flushPromises()

    expect(wrapper.text()).not.toContain('旧结果')
    expect(wrapper.text()).not.toContain('第 2 次')
    expect(wrapper.text()).toContain('演示配置（2 行）')
    expect(wrapper.find('.progress-stub').text()).toBe('1 / 2')
    wrapper.unmount()
  })
})
