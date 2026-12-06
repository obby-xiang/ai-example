import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, shallowMount } from '@vue/test-utils'
import type { VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { ElMessage } from 'element-plus'
import ExportWizardView from '@/views/ExportWizardView.vue'
import { executeFrontendTool } from '@/utils/frontend-tools'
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

function setupState(wrapper: VueWrapper): Record<string, unknown> {
  return (wrapper.vm as unknown as {$: {setupState: Record<string, unknown>}}).$.setupState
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

describe('人工步骤推进与配置选择', () => {
  it('人工下一步：先保存最新选择再打开筛选，且不发步骤 PUT', async () => {
    api.getTask.mockResolvedValue(selectedTask())
    const wrapper = await mountWizard()
    await clickNext(wrapper)

    expect(api.selectDefs).toHaveBeenCalledWith('7', ['DEMO'])
    expect(api.goToStep).not.toHaveBeenCalled()
    expect(wrapper.findComponent({name: 'ExportFilterLaunchDialog'}).exists()).toBe(true)
    expect(ElMessage.warning).not.toHaveBeenCalled()
  })

  it('人工下一步：显式空集不默认全选，空选中校验优先提示', async () => {
    api.getTask.mockResolvedValue({...TASK_7, settingsJson: '{"selectionInitialized":true}'})
    const wrapper = await mountWizard()
    await clickNext(wrapper)

    expect(ElMessage.warning).toHaveBeenCalledWith('请先选择至少一个配置项')
    expect(api.selectDefs).not.toHaveBeenCalled()
    expect(api.goToStep).not.toHaveBeenCalled()
  })

  it('人工步骤推进：从导出步返回选择步先落库再 PUT 步骤', async () => {
    const wrapper = await mountWizard()
    const workspace = useWorkspaceStore()
    workspace.setStep('EXPORT')
    await flushPromises()
    api.selectDefs.mockResolvedValue(selectedTask())

    wrapper.findComponent({name: 'TaskWizard'}).vm.$emit('prev')
    await flushPromises()

    expect(api.selectDefs).toHaveBeenCalledWith('7', ['DEMO'])
    expect(api.goToStep).toHaveBeenCalledWith('7', 'SELECT_DEFS')
    expect(workspace.step).toBe('SELECT_DEFS')
  })

  it('人工步骤推进：goToStep 服务端 5xx 时页面仍退回选择步，只弹同步失败 warning，不弹 error', async () => {
    const wrapper = await mountWizard()
    const workspace = useWorkspaceStore()
    workspace.setStep('EXPORT')
    await flushPromises()
    api.selectDefs.mockResolvedValue(selectedTask())
    api.goToStep.mockRejectedValue(new Error('goToStep 注入 5xx'))

    wrapper.findComponent({name: 'TaskWizard'}).vm.$emit('prev')
    await flushPromises()

    expect(api.selectDefs).toHaveBeenCalledWith('7', ['DEMO'])
    expect(api.goToStep).toHaveBeenCalledWith('7', 'SELECT_DEFS')
    // 服务端同步失败不阻断人工推进：页面实际停在选择步。
    expect(workspace.step).toBe('SELECT_DEFS')
    expect(ElMessage.warning).toHaveBeenCalledTimes(1)
    expect(String(vi.mocked(ElMessage.warning).mock.calls[0]?.[0] ?? '')).toContain('步骤已推进')
    expect(ElMessage.error).not.toHaveBeenCalled()

    // 模板 @prev 丢弃 goStep 返回值；直接复核同一人工路径的结构化 syncWarning 原文。
    vi.mocked(ElMessage.warning).mockClear()
    vi.mocked(ElMessage.error).mockClear()
    const setupState = (wrapper.vm as unknown as {
      $: { setupState: { goStep: (next: number) => Promise<{ syncWarning?: string }> } }
    }).$.setupState
    const outcome = await setupState.goStep(0)
    await flushPromises()

    expect(outcome.syncWarning).toContain('服务端步骤同步失败')
    expect(ElMessage.warning).toHaveBeenCalledTimes(1)
    expect(ElMessage.error).not.toHaveBeenCalled()
  })

  it('人工 selectDefs 能力保留：页面 handler 仍按页面选择保存到任务', async () => {
    await mountWizard()

    const reply = await getPageHandler('export.selectDefs')?.({defCodes: ['DEMO'], mode: 'REPLACE'})
    await flushPromises()

    expect(reply).not.toMatchObject({ok: false})
    expect(api.selectDefs).toHaveBeenCalledWith('7', ['DEMO'])
    expect(api.goToStep).not.toHaveBeenCalled()
  })

  it('confirm_step 与 select_definitions 不再是可执行 AI 前端工具', async () => {
    await mountWizard()

    for (const name of ['confirm_step', 'select_definitions']) {
      const execution = await executeFrontendTool({
        name,
        args: {step: 'EXPORT', codes: ['DEMO']},
        budgetMs: 5_000
      })
      expect(execution.outcome).toBe('failed')
      expect(execution.availability).toBe('unavailable')
      expect(String(execution.result)).toContain('未知前端工具')
    }
    expect(getPageHandler('export.nextStep')).toBeNull()
  })

  it('export.nextStep 页面能力已下线，人工下一步不依赖该名称', async () => {
    const wrapper = await mountWizard()
    expect(getPageHandler('export.nextStep')).toBeNull()

    await clickNext(wrapper)

    expect(api.selectDefs).toHaveBeenCalledWith('7', ['DEMO'])
    expect(wrapper.findComponent({name: 'ExportFilterLaunchDialog'}).exists()).toBe(true)
  })
})

describe('下载前只切只读结果视图，不推进权威步骤', () => {
  it('非只读任务下载前不 PUT EXPORT，下载仍发起，页面切到结果步', async () => {
    api.getFiles.mockResolvedValue([{ fileType: 'EXPORT', defCode: 'DEMO', fileName: 'DEMO.xlsx', rowCount: 1 }])
    const wrapper = await mountWizard()
    // 任务权威步骤仍是 SELECT_DEFS；工作区上下文按真实调用场景停在 EXPORT（download_export_files
    // 只在该步披露，否则工具在 scope 闸就被判 unavailable）。页面视图再用零写的 viewStep(0)
    // 退回到选择步 —— 这样下载前后 stepIndex 的 0→1 只能由下载自身的 viewStep 造成。
    useWorkspaceStore().enterPage({ pageId: 'export', page: 'export', taskType: 'EXPORT', step: 'EXPORT', taskId: 7 })
    await flushPromises()
    await (setupState(wrapper).viewStep as (index: number) => Promise<void>)(0)
    await flushPromises()
    expect((setupState(wrapper).stepIndex as number)).toBe(0)

    const execution = await executeFrontendTool({
      name: 'download_export_files',
      args: { taskId: 7, defCodes: ['DEMO'] },
      budgetMs: 5_000
    })
    await flushPromises()

    expect(execution.outcome).toBe('ok')
    expect(String(execution.result)).toContain('已发起下载')
    expect(api.goToStep).not.toHaveBeenCalled()
    expect(api.selectDefs).not.toHaveBeenCalled()
    expect(api.downloadBlob).toHaveBeenCalledTimes(1)
    expect((setupState(wrapper).stepIndex as number)).toBe(1)
  })
})

describe('下载在清单读取失败时 fail-closed', () => {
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
