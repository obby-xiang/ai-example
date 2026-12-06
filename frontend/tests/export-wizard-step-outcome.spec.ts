import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, shallowMount } from '@vue/test-utils'
import type { VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { ElMessage } from 'element-plus'
import ExportWizardView from '@/views/ExportWizardView.vue'
import { executeFrontendTool, PAGE_HANDLER_OPEN_EXPORT_EDITOR } from '@/utils/frontend-tools'
import { getPageHandler, useWorkspaceStore } from '@/stores/workspace'

const routeHolder = vi.hoisted(() => ({ route: null as unknown as { query: { taskId: string } } }))
const api = vi.hoisted(() => ({
  getTask: vi.fn(),
  getFiles: vi.fn(),
  selectDefs: vi.fn(),
  goToStep: vi.fn(),
  downloadFile: vi.fn(),
  listJobs: vi.fn(),
  getIssues: vi.fn(),
  getJob: vi.fn(),
  listDefinitions: vi.fn(),
  saveBlob: vi.fn(),
  downloadBlob: vi.fn()
}))

vi.mock('vue-router', async (importOriginal) => {
  const actual = await importOriginal<typeof import('vue-router')>()
  const { reactive } = await import('vue')
  routeHolder.route = reactive({ query: { taskId: '7' } })
  return {
    ...actual,
    useRoute: () => routeHolder.route,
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
vi.mock('@/api/tasks', () => ({ tasksApi: api }))
vi.mock('@/api/jobs', () => ({ jobsApi: { listJobs: api.listJobs, getIssues: api.getIssues, getJob: api.getJob } }))
vi.mock('@/api/definitions', () => ({ definitionsApi: { listDefinitions: api.listDefinitions } }))
vi.mock('@/api/http', async (importOriginal) => ({
  ...(await importOriginal<object>()) as object,
  saveBlob: api.saveBlob
}))
vi.mock('@/utils/excel', async (importOriginal) => ({
  ...(await importOriginal<object>()) as object,
  downloadBlob: api.downloadBlob
}))

const TASK_7 = {
  id: 7,
  type: 'EXPORT',
  status: 'ACTIVE',
  items: [],
  currentStep: 'SELECT_DEFS'
}
const DEFS = [{
  code: 'DEMO',
  name: '演示配置',
  level: 'GLOBAL',
  fields: [{ defCode: 'DEMO', code: 'code', label: '编码', fieldType: 'STRING', required: false, key: true, sortOrder: 1 }]
}]
const mounted: ReturnType<typeof shallowMount>[] = []

function selectedTask() {
  return { ...TASK_7, items: [{ defCode: 'DEMO' }] }
}

async function mountWizard(): Promise<VueWrapper> {
  const pinia = createPinia()
  setActivePinia(pinia)
  const wrapper = shallowMount(ExportWizardView, { global: { plugins: [pinia] } })
  mounted.push(wrapper)
  await flushPromises()
  return wrapper
}

async function clickNext(wrapper: VueWrapper): Promise<void> {
  wrapper.findComponent({ name: 'TaskWizard' }).vm.$emit('next')
  await flushPromises()
}

beforeEach(() => {
  setActivePinia(createPinia())
  routeHolder.route.query.taskId = '7'
  vi.resetAllMocks()
  api.getTask.mockResolvedValue(TASK_7)
  api.getFiles.mockResolvedValue([])
  api.selectDefs.mockResolvedValue({})
  api.goToStep.mockResolvedValue(TASK_7)
  api.downloadFile.mockResolvedValue(new Blob(['x']))
  api.listJobs.mockResolvedValue([])
  api.getIssues.mockResolvedValue({ content: [] })
  api.listDefinitions.mockResolvedValue(DEFS)
})

afterEach(() => {
  for (const wrapper of mounted.splice(0)) {
    wrapper.unmount()
  }
})

describe('export.nextStep 当前步骤推进', () => {
  it('成功路径先保存选择再打开筛选，且不发步骤 PUT', async () => {
    api.getTask.mockResolvedValue(selectedTask())
    const wrapper = await mountWizard()
    await clickNext(wrapper)

    expect(api.selectDefs).toHaveBeenCalledWith('7', ['DEMO'])
    expect(api.goToStep).not.toHaveBeenCalled()
    expect(wrapper.findComponent({name: 'ExportFilterLaunchDialog'}).exists()).toBe(true)
    expect(ElMessage.warning).not.toHaveBeenCalled()
  })

  it('显式空集不默认全选，空选中校验优先提示', async () => {
    api.getTask.mockResolvedValue({...TASK_7, settingsJson: '{"selectionInitialized":true}'})
    const wrapper = await mountWizard()
    await clickNext(wrapper)

    expect(ElMessage.warning).toHaveBeenCalledWith('请先选择至少一个配置项')
    expect(api.selectDefs).not.toHaveBeenCalled()
    expect(api.goToStep).not.toHaveBeenCalled()
  })

  it('selectDefs reject ⇒ 回灌含筛选未打开与保存失败语义', async () => {
    await mountWizard()
    api.selectDefs.mockRejectedValue(new Error('selectDefs 注入失败'))

    const execution = await executeFrontendTool({ name: 'export.nextStep', args: {}, budgetMs: 5_000 })
    expect(execution.result).toContain('筛选未打开')
    expect(execution.result).toContain('操作未完成')
    expect(execution.outcome).toBe('failed')
  })

  it('目标步骤等于当前步 ⇒ ok 短事实（零 PUT，不称已推进）', async () => {
    await mountWizard()
    useWorkspaceStore().setStep('EXPORT')
    await flushPromises()
    api.goToStep.mockClear()

    const execution = await executeFrontendTool({
      name: 'export.nextStep',
      args: { step: 'EXPORT' },
      budgetMs: 5_000
    })

    expect(execution.outcome).toBe('ok')
    expect(execution.result).toContain('步骤未改变')
    expect(execution.result).not.toContain('已推进')
    expect(api.goToStep).not.toHaveBeenCalled()
  })

  it('goToStep reject ⇒ 回灌包含服务端步骤同步失败警告', async () => {
    await mountWizard()
    // 从执行步退回选择步：只在这一路径仍走 goStep，用于验证既有同步失败告警不回归。
    useWorkspaceStore().setStep('EXPORT')
    await flushPromises()
    api.goToStep.mockRejectedValue(new Error('goToStep 注入 5xx'))

    const execution = await executeFrontendTool({
      name: 'export.nextStep',
      args: { step: 'SELECT_DEFS' },
      budgetMs: 5_000
    })
    expect(execution.result).toContain('已推进')
    expect(execution.result).toContain('服务端步骤同步失败')
    expect(ElMessage.error).not.toHaveBeenCalled()
    expect(ElMessage.warning).toHaveBeenCalledTimes(1)
  })
})

describe('下载与编辑器在 persist 失败时 fail-closed', () => {
  it('goStep 被 persist 阻断 ⇒ 不发起下载', async () => {
    api.getFiles.mockImplementation((id: number | string) => Promise.resolve(
      String(id) === '8' ? [{ fileType: 'EXPORT', defCode: 'DEMO', fileName: 'DEMO.xlsx', rowCount: 1 }] : []
    ))
    await mountWizard()
    useWorkspaceStore().enterPage({ pageId: 'export', page: 'export', taskType: 'EXPORT', step: 'EXPORT', taskId: 7 })
    api.getTask.mockImplementation((id: number) => Promise.resolve({ ...TASK_7, id }))
    api.selectDefs.mockRejectedValue(new Error('selectDefs 注入失败'))

    const execution = await executeFrontendTool({
      name: 'download_export_files',
      args: { taskId: 8, defCodes: ['DEMO'] },
      budgetMs: 5_000
    })
    expect(execution.result).toContain('无法切换')
    expect(execution.outcome).not.toBe('ok')
    expect(api.downloadBlob).not.toHaveBeenCalled()
  })

  it('openEditor 被 persist 阻断 ⇒ 结局 failed', async () => {
    api.getFiles.mockResolvedValue([{ fileType: 'EXPORT', defCode: 'DEMO', fileName: 'DEMO.xlsx', rowCount: 1 }])
    await mountWizard()
    api.selectDefs.mockRejectedValue(new Error('selectDefs 注入失败'))

    const execution = await executeFrontendTool({
      name: PAGE_HANDLER_OPEN_EXPORT_EDITOR,
      args: { taskId: 7, defCode: 'DEMO' },
      budgetMs: 5_000
    })
    expect(execution.outcome).not.toBe('ok')
    expect(execution.result).toContain('操作未完成')
  })

  it('getFiles reject ⇒ 回执点名清单读取失败且零下载', async () => {
    api.getFiles.mockRejectedValue(new Error('GET /files 500'))
    await mountWizard()
    useWorkspaceStore().enterPage({ pageId: 'export', page: 'export', taskType: 'EXPORT', step: 'EXPORT', taskId: 7 })
    await flushPromises()

    const execution = await executeFrontendTool({
      name: 'download_export_files',
      args: { taskId: 7, defCodes: ['DEMO'] },
      budgetMs: 5_000
    })
    await flushPromises()

    expect(execution.outcome).not.toBe('ok')
    expect(String(execution.result)).toContain('导出文件清单读取失败')
    expect(String(execution.result)).toContain('未触发下载')
    expect(api.downloadBlob).not.toHaveBeenCalled()
  })
})

describe('export.syncJob 按权威任务详情同步步骤', () => {
  const completedJob = {
    id: 42,
    taskId: 7,
    jobType: 'EXPORT',
    status: 'COMPLETED',
    progress: 1,
    total: 1,
    errorCount: 0,
    warningCount: 0,
    items: []
  }

  it('作业详情与任务 currentStep 已推进时，页面同步到导出步', async () => {
    await mountWizard()
    useWorkspaceStore().enterPage({ pageId: 'export', page: 'export', taskType: 'EXPORT', step: 'SELECT_DEFS', taskId: 7 })
    api.getJob.mockResolvedValue(completedJob)
    api.getTask.mockResolvedValue({ ...TASK_7, currentStep: 'EXPORT' })

    const reply = await getPageHandler('export.syncJob')?.({ taskId: 7, jobId: 42 })
    await flushPromises()

    expect(typeof reply).toBe('string')
    expect(String(reply)).toContain('已同步导出作业 #42')
    expect(String(reply)).toContain('页面已同步到')
    expect(useWorkspaceStore().step).toBe('EXPORT')
    // 作业确实已绑进本页（canAttachJob 按作业拉问题清单），不是只换了步骤。
    expect(api.getIssues).toHaveBeenCalledWith(42)
  })

  it('任务详情校正失败时如实说明，不把已绑定作业说成失败', async () => {
    await mountWizard()
    api.getJob.mockResolvedValue(completedJob)
    api.getTask.mockRejectedValue(new Error('GET /tasks/7 500'))

    const reply = await getPageHandler('export.syncJob')?.({ taskId: 7, jobId: 42 })
    await flushPromises()

    expect(typeof reply).toBe('string')
    expect(String(reply)).toContain('已同步导出作业 #42')
    expect(String(reply)).toContain('页面步骤未能按任务详情校正')
  })

  it('作业归属不符时返回结构化失败，不静默成功', async () => {
    await mountWizard()
    api.getJob.mockResolvedValue({ ...completedJob, taskId: 8 })

    const reply = await getPageHandler('export.syncJob')?.({ taskId: 7, jobId: 42 })

    expect(reply).toMatchObject({ ok: false })
    expect(String((reply as { reason?: string }).reason ?? '')).toContain('未同步')
  })
})
