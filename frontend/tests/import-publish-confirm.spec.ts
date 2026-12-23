/**
 * R-09（人工发布确认）· Task C 适配：发布唯一入口为指定复核人「通过并发布」→ `approveReview`。
 *
 * 锁两件事：
 * 1. **REPLACE 发布必须走复选框确认**（页面「通过并发布」按钮）：
 *    未勾选点「确定」不关框、零 `approveReview`；勾选后才真正发起 approve；
 * 2. **MERGE 发布维持免确认**（不弹对话框，行为与现状一致）。
 *
 * 对话框用桩（真组件在 jsdom 里走 teleport + 过渡），`beforeClose` 与复选框 VNode
 * 都按真实实现驱动 —— 与 `confirm-irreversible.spec.ts` 同一取证手法。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { defineComponent } from 'vue'
import type { VNode } from 'vue'

const confirmMock = vi.hoisted(() => vi.fn())
const gridState = vi.hoisted(() => ({ invalidDef: '' }))

vi.mock('element-plus', async (importOriginal) => {
  const actual = await importOriginal<typeof import('element-plus')>()
  return {
    ...actual,
    ElMessage: { success: vi.fn(), warning: vi.fn(), error: vi.fn(), info: vi.fn() },
    ElMessageBox: { confirm: confirmMock }
  }
})

const api = vi.hoisted(() => ({
  getTask: vi.fn(),
  getFiles: vi.fn(),
  listJobs: vi.fn(),
  getIssues: vi.fn(),
  getDiff: vi.fn(),
  getDiffRows: vi.fn(),
  listDefinitions: vi.fn(),
  setImportMode: vi.fn(),
  setCondition: vi.fn(),
  selectDefs: vi.fn(),
  goToStep: vi.fn(),
  saveFile: vi.fn(),
  uploadFile: vi.fn(),
  downloadTemplates: vi.fn(),
  downloadFile: vi.fn(),

  createJob: vi.fn(),
  cancelJob: vi.fn(),
  openTaskEvents: vi.fn(),
  getJob: vi.fn(),
  listReviewers: vi.fn(),
  assignReviewer: vi.fn(),
  rejectReview: vi.fn(),
  approveReview: vi.fn()
}))

vi.mock('vue-router', async (importOriginal) => {
  const actual = await importOriginal<typeof import('vue-router')>()
  return {
    ...actual,
    useRoute: () => ({ query: { taskId: '3' }, params: {} }),
    useRouter: () => ({ push: vi.fn(), replace: vi.fn() })
  }
})

vi.mock('@/api/tasks', () => ({ tasksApi: api }))
vi.mock('@/api/jobs', () => ({ jobsApi: api }))
vi.mock('@/api/definitions', () => ({ definitionsApi: { listDefinitions: api.listDefinitions } }))
vi.mock('@/api/review', () => ({
  reviewApi: {
    listReviewers: api.listReviewers,
    assignReviewer: api.assignReviewer,
    rejectReview: api.rejectReview,
    approveReview: api.approveReview
  }
}))
vi.mock('@/api/data', () => ({ dataApi: {} }))
vi.mock('@/utils/excel', async (importOriginal) => ({
  ...(await importOriginal<object>()) as object,
  buildTemplateWorkbookJson: vi.fn().mockResolvedValue('{"sheets":{}}')
}))

// 表格引擎不进 jsdom；暴露 flushEditors 真正调用到的方法（toXlsxBlob / validateLocal）。
// `gridState.invalidDef` 用来让某一个配置项的本地校验失败（覆盖 partialNote 分支）。
vi.mock('@/components/SpreadGrid.vue', () => ({
  default: defineComponent({
    name: 'SpreadGrid',
    props: { defCode: { type: String, default: '' } },
    methods: {
      loadFromXlsx: async () => ({ missingHeaders: [] }),
      loadFromJson: async () => {},
      loadData: () => {},
      collectRows: () => [],
      toXlsxBlob: async () => new Blob(['xlsx']),
      validateLocal(this: { defCode?: string }) {
        return this.defCode === gridState.invalidDef
          ? [{
              kind: 'validation',
              rowIndex: 1,
              fieldCode: 'code',
              fieldLabel: '编码',
              value: '',
              code: 'REQUIRED',
              params: {fieldLabel: '编码'},
              reason: '必填字段 [编码] 不能为空'
            }]
          : []
      },
      getSheetAdapter: () => ({}),
      whenLoaded: async () => {}
    },
    render: () => null
  })
}))

import ElementPlus, { ElMessage } from 'element-plus'
import ImportWizardView from '@/views/ImportWizardView.vue'
import { getPageHandler, useWorkspaceStore } from '@/stores/workspace'
import type { ConfigDefinition } from '@/types/definition'

const DEFS: ConfigDefinition[] = [
  {
    code: 'CURRENCY',
    name: '币种',
    level: 'GLOBAL',
    description: '',
    sortOrder: 1,
    fields: [
      { defCode: 'CURRENCY', code: 'code', label: '编码', fieldType: 'STRING', required: true, key: true, sortOrder: 1 },
      { defCode: 'CURRENCY', code: 'amount', label: '金额', fieldType: 'NUMBER', required: false, key: false, sortOrder: 2 }
    ]
  },
  {
    code: 'REGION',
    name: '地区',
    level: 'COUNTRY',
    description: '',
    sortOrder: 2,
    fields: [
      { defCode: 'REGION', code: 'code', label: '编码', fieldType: 'STRING', required: true, key: true, sortOrder: 1 }
    ]
  }
]

function importTask(overrides: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    id: 3,
    type: 'IMPORT',
    status: 'IN_PROGRESS',
    title: '导入任务',
    currentStep: 'PUBLISH',
    settingsJson: '{"importMode":"REPLACE"}',
    version: 1,
    items: [{ defCode: 'CURRENCY' }],
    ...overrides
  }
}

function reviewTask(overrides: Record<string, unknown> = {}): Record<string, unknown> {
  return importTask({
    currentStep: 'REVIEW',
    reviewStatus: 'PENDING_REVIEW',
    reviewerId: 101,
    reviewerName: '复核人01',
    submitterId: 102,
    ...overrides
  })
}

const PUBLISH_JOB = {
  id: 99,
  taskId: 3,
  jobType: 'PUBLISH',
  status: 'PENDING',
  progress: 0,
  total: 0,
  errorCount: 0,
  warningCount: 0,
  items: []
}

let wrapper: VueWrapper | null = null

async function mountView(task: Record<string, unknown> = importTask()): Promise<VueWrapper> {
  api.getTask.mockResolvedValue(task)
  const pinia = createPinia()
  setActivePinia(pinia)
  wrapper = mount(ImportWizardView, { global: { plugins: [pinia, ElementPlus] }, attachTo: document.body })
  await flushPromises()
  await flushPromises()
  return wrapper
}

function approveButton(view: VueWrapper): ReturnType<VueWrapper['find']> {
  const button = view.findAll('button').find((item) => item.text().includes('通过并发布'))
  expect(button, '页面上应存在「通过并发布」按钮').toBeDefined()
  return button!
}

interface CapturedDialog {
  message: VNode
  title: string
  options: { beforeClose?: (action: string, instance: unknown, done: () => void) => void }
}

function lastDialog(): CapturedDialog {
  const call = confirmMock.mock.calls.at(-1)
  expect(call, '应已打开确认对话框').toBeDefined()
  return {
    message: call![0] as VNode,
    title: call![1] as string,
    options: call![2] as CapturedDialog['options']
  }
}

beforeEach(() => {
  document.body.innerHTML = ''
  localStorage.clear()
  confirmMock.mockReset()
  gridState.invalidDef = ''
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  vi.mocked(ElMessage.error).mockClear()
  vi.mocked(ElMessage.success).mockClear()
  vi.mocked(ElMessage.warning).mockClear()
  vi.mocked(ElMessage.info).mockClear()
  api.getTask.mockResolvedValue(importTask())
  api.getFiles.mockResolvedValue([])
  api.listJobs.mockResolvedValue([])
  api.getIssues.mockResolvedValue({ content: [] })
  api.getDiff.mockResolvedValue({ items: [] })
  api.getDiffRows.mockResolvedValue({
    content: [], totalElements: 0, totalPages: 0, number: 0, size: 50, numberOfElements: 0,
    first: true, last: true, empty: true
  })
  api.listDefinitions.mockResolvedValue(DEFS)
  api.setImportMode.mockResolvedValue({})
  api.selectDefs.mockResolvedValue({})
  api.goToStep.mockResolvedValue(importTask({ currentStep: 'PRECHECK' }))
  api.saveFile.mockResolvedValue(undefined)
  api.createJob.mockResolvedValue(PUBLISH_JOB)
  api.getJob.mockResolvedValue(PUBLISH_JOB)
  api.listReviewers.mockResolvedValue([])
  api.approveReview.mockResolvedValue(PUBLISH_JOB)
})

afterEach(() => {
  wrapper?.unmount()
  wrapper = null
  document.body.innerHTML = ''
})

describe('R-09 REPLACE 发布：页面按钮复用复选框确认', () => {
  it('未勾选点「确定」⇒ 对话框不放行且零 approve；勾选后才发通过并发布', async () => {
    let resolveDialog: (() => void) | null = null
    confirmMock.mockImplementation(() => new Promise<void>((resolve) => {
      resolveDialog = resolve
    }))

    const view = await mountView(reviewTask({ settingsJson: '{"importMode":"REPLACE"}' }))
    await approveButton(view).trigger('click')
    await flushPromises()

    expect(confirmMock).toHaveBeenCalledTimes(1)
    const dialog = lastDialog()
    expect(dialog.title).toContain('整体替换')

    const done = vi.fn()
    dialog.options.beforeClose!('confirm', {}, done)
    expect(done).not.toHaveBeenCalled()
    await flushPromises()
    expect(api.approveReview).not.toHaveBeenCalled()

    // 勾选后才放行；文案必须明确“范围内旧数据会被删除”
    const dialogWrapper = mount({ render: () => dialog.message })
    expect(dialogWrapper.text()).toContain('旧行')
    expect(dialogWrapper.text()).toContain('删除')
    expect(dialogWrapper.text()).toContain('无法恢复')
    await dialogWrapper.find('[data-testid="irreversible-ack-box"]').setValue(true)

    dialog.options.beforeClose!('confirm', {}, () => {
      done()
      resolveDialog?.()
    })
    expect(done).toHaveBeenCalledTimes(1)
    await flushPromises()

    expect(api.approveReview).toHaveBeenCalledWith('3', expect.objectContaining({ useTestIdentity: true }))
    expect(api.createJob).not.toHaveBeenCalled()
    dialogWrapper.unmount()
  })

  it('用户取消确认 ⇒ 零 approve（按钮路径）', async () => {
    confirmMock.mockRejectedValueOnce('cancel')
    const view = await mountView(reviewTask({ settingsJson: '{"importMode":"REPLACE"}' }))
    await approveButton(view).trigger('click')
    await flushPromises()

    expect(confirmMock).toHaveBeenCalledTimes(1)
    expect(api.approveReview).not.toHaveBeenCalled()
    expect(api.createJob).not.toHaveBeenCalled()
  })
})

describe('R-09 发布模式以服务端权威值为准（fail-closed）', () => {
  it('本页显示 MERGE、服务端为 REPLACE ⇒ 发布前重新读取，仍弹确认', async () => {
    confirmMock.mockRejectedValueOnce('cancel')
    const view = await mountView(reviewTask({ settingsJson: '{"importMode":"MERGE"}' }))
    api.getTask.mockResolvedValueOnce(reviewTask({ settingsJson: '{"importMode":"REPLACE"}' }))

    await approveButton(view).trigger('click')
    await flushPromises()

    expect(api.getTask).toHaveBeenCalled()
    expect(confirmMock).toHaveBeenCalledTimes(1)
    expect(api.approveReview).not.toHaveBeenCalled()
    expect(api.createJob).not.toHaveBeenCalled()
  })

  it('本页显示 REPLACE、服务端为 MERGE ⇒ 发布前重新读取后免确认', async () => {
    const view = await mountView(reviewTask({ settingsJson: '{"importMode":"REPLACE"}' }))
    api.getTask.mockResolvedValueOnce(reviewTask({ settingsJson: '{"importMode":"MERGE"}' }))

    await approveButton(view).trigger('click')
    await flushPromises()

    expect(confirmMock).not.toHaveBeenCalled()
    expect(api.approveReview).toHaveBeenCalledWith('3', expect.objectContaining({ useTestIdentity: true }))
    expect(api.createJob).not.toHaveBeenCalled()
  })

  it('发布前读取服务端模式失败 ⇒ 明确失败、不弹确认、零 approve', async () => {
    const view = await mountView(reviewTask({ settingsJson: '{"importMode":"MERGE"}' }))
    api.getTask.mockRejectedValueOnce(new Error('network down'))

    await approveButton(view).trigger('click')
    await flushPromises()

    expect(confirmMock).not.toHaveBeenCalled()
    expect(api.approveReview).not.toHaveBeenCalled()
    expect(api.createJob).not.toHaveBeenCalled()
    const messages = vi.mocked(ElMessage.error).mock.calls.map((call) => String(call[0] ?? ''))
    expect(messages.some((text) => text.includes('读取失败') && text.includes('未启动'))).toBe(true)
  })

  it('模式切换写失败 ⇒ 本地单选回滚到服务端值（不能停在失败的 MERGE）', async () => {
    const view = await mountView(importTask({ settingsJson: '{"importMode":"REPLACE"}' }))
    api.setImportMode.mockRejectedValueOnce(new Error('500'))
    const mergeInput = view.find('input[type="radio"][value="MERGE"]')
    expect(mergeInput.exists(), '页面上应存在 MERGE 单选').toBe(true)

    await mergeInput.setValue(true)
    await flushPromises()

    expect(api.setImportMode).toHaveBeenCalledWith('3', 'MERGE', expect.objectContaining({ useTestIdentity: true }))
    const replaceInput = view.find('input[type="radio"][value="REPLACE"]')
    const mergeAfter = view.find('input[type="radio"][value="MERGE"]')
    expect(replaceInput.element.closest('label')?.getAttribute('aria-checked')).toBe('true')
    expect(mergeAfter.element.closest('label')?.getAttribute('aria-checked')).toBe('false')
  })

  it('权威模式解析成功后同步 workspace.importMode，且不记一条假“界面动作”', async () => {
    confirmMock.mockRejectedValueOnce('cancel')
    const view = await mountView(reviewTask({ settingsJson: '{"importMode":"MERGE"}' }))
    const workspace = useWorkspaceStore()
    workspace.importMode = 'MERGE'
    const before = workspace.recentActions.length

    api.getTask.mockResolvedValueOnce(reviewTask({ settingsJson: '{"importMode":"REPLACE"}' }))
    await approveButton(view).trigger('click')
    await flushPromises()

    expect(workspace.importMode).toBe('REPLACE')
    const appended = workspace.recentActions.slice(before)
    expect(appended.some((action) => action.summary.includes('导入模式'))).toBe(false)
  })
})

describe('R-09 MERGE 发布：维持免确认', () => {
  it('页面按钮不弹确认框，直接调用 approveReview', async () => {
    const view = await mountView(reviewTask({ settingsJson: '{"importMode":"MERGE"}' }))
    await approveButton(view).trigger('click')
    await flushPromises()

    expect(confirmMock).not.toHaveBeenCalled()
    expect(api.approveReview).toHaveBeenCalledWith('3', expect.objectContaining({ useTestIdentity: true }))
    expect(api.createJob).not.toHaveBeenCalled()
  })
})

describe('R-09 发布防双击：确认前进入 pending，finally 复位', () => {
  it('确认期间重复点击 ⇒ 只弹一个对话框；结束后可再次发起', async () => {
    let rejectFirst!: (reason?: unknown) => void
    confirmMock.mockImplementationOnce(() => new Promise<void>((_resolve, reject) => {
      rejectFirst = reject
    }))
    const view = await mountView(reviewTask({ settingsJson: '{"importMode":"REPLACE"}' }))
    const button = approveButton(view)

    await button.trigger('click')
    await flushPromises()
    expect(confirmMock).toHaveBeenCalledTimes(1)

    // 确认窗口仍挂着：第二次点击不得再弹一个对话框，也不得发起 approve
    await button.trigger('click')
    await flushPromises()
    expect(confirmMock).toHaveBeenCalledTimes(1)
    expect(api.approveReview).not.toHaveBeenCalled()

    rejectFirst('cancel')
    await flushPromises()

    // finally 已复位：下一次点击能重新进入确认
    confirmMock.mockRejectedValueOnce('cancel')
    await button.trigger('click')
    await flushPromises()
    expect(confirmMock).toHaveBeenCalledTimes(2)
    expect(api.approveReview).not.toHaveBeenCalled()
  })
})

describe('建作业成功后按权威任务详情同步步骤', () => {
  it('点「启动预检查」⇒ createJob 后按任务 currentStep 前进', async () => {
    const view = await mountView(importTask({ currentStep: 'UPLOAD' }))
    expect(useWorkspaceStore().step).toBe('UPLOAD')
    api.createJob.mockResolvedValue({
      ...PUBLISH_JOB,
      id: 99,
      jobType: 'PRECHECK',
      status: 'RUNNING'
    })
    api.getTask.mockResolvedValue(importTask({ currentStep: 'PRECHECK' }))

    const startButton = view.findAll('button').find((button) => button.text().includes('启动预检查'))
    expect(startButton, '页面上应存在「启动预检查」按钮').toBeDefined()
    await startButton!.trigger('click')
    await flushPromises()

    expect(api.createJob).toHaveBeenCalledWith('3', 'PRECHECK', expect.objectContaining({ useTestIdentity: true }))
    expect(useWorkspaceStore().step).toBe('PRECHECK')
  })
})

describe('R3-02 人工 goStep：同一步 / 回退 / 写回失败', () => {
  function goStep(view: VueWrapper, target: number): Promise<{ ok: boolean; reason?: string }> {
    return (view.vm as unknown as { $: { setupState: { goStep: (next: number) => Promise<{ ok: boolean; reason?: string }> } } })
      .$.setupState.goStep(target)
  }

  it('目标步骤早于当前步 ⇒ 回退并同步服务端步骤', async () => {
    const view = await mountView(importTask({ currentStep: 'PRECHECK' }))

    const outcome = await goStep(view, 0)

    expect(outcome.ok).toBe(true)
    expect(api.saveFile).not.toHaveBeenCalled()
    expect(api.goToStep).toHaveBeenCalledWith('3', 'UPLOAD', expect.objectContaining({ useTestIdentity: true }))
  })

  it('第 1 步选择集提交失败 ⇒ 不推进、不 PUT /step，并给出真实原因', async () => {
    api.selectDefs.mockRejectedValueOnce(new Error('磁盘写入失败'))
    const view = await mountView(importTask({ currentStep: 'UPLOAD' }))

    const outcome = await goStep(view, 1)

    expect(outcome.ok).toBe(false)
    expect(outcome.reason).toContain('配置项选择未能保存')
    expect(api.selectDefs).toHaveBeenCalledWith('3', ['CURRENCY'], expect.objectContaining({ useTestIdentity: true }))
    expect(api.saveFile).not.toHaveBeenCalled()
    expect(api.goToStep).not.toHaveBeenCalled()
  })

  it('第 1 步选择集提交成功 ⇒ 推进并 PUT /step，不调用旧文件写回', async () => {
    const view = await mountView(importTask({ currentStep: 'UPLOAD' }))

    const outcome = await goStep(view, 1)

    expect(outcome.ok).toBe(true)
    expect(api.selectDefs).toHaveBeenCalledWith('3', ['CURRENCY'], expect.objectContaining({ useTestIdentity: true }))
    expect(api.saveFile).not.toHaveBeenCalled()
    expect(api.downloadFile).not.toHaveBeenCalled()
    expect(api.goToStep).toHaveBeenCalledWith('3', 'PRECHECK', expect.objectContaining({ useTestIdentity: true }))
  })

  it('内嵌编辑区已移除：页面不暴露旧 flushEditors/flushDirtyDefs，也不读写文件', async () => {
    const view = await mountView(importTask({ currentStep: 'UPLOAD' }))
    const state = (view.vm as unknown as {
      $: { setupState: Record<string, unknown> }
    }).$.setupState

    expect(state.flushEditors).toBeUndefined()
    expect(state.flushDirtyDefs).toBeUndefined()
    expect(view.find('.spread-stub').exists()).toBe(false)
    expect(api.downloadFile).not.toHaveBeenCalled()
    expect(api.saveFile).not.toHaveBeenCalled()
  })
})

describe('R-09 发布取消不得清掉既有冲突提示', () => {
  it('取消确认后原发布冲突告警仍在（只在真正发起前清理）', async () => {
    api.listJobs.mockResolvedValue([{ ...PUBLISH_JOB, status: 'FAILED' }])
    api.getIssues.mockResolvedValue({
      content: [{ severity: 'ERROR', defCode: 'CURRENCY', rowKey: 'A', message: '冲突注入' }]
    })
    const view = await mountView(reviewTask({ settingsJson: '{"importMode":"REPLACE"}' }))
    expect(view.text()).toContain('发布冲突')
    expect(view.text()).toContain('冲突注入')

    confirmMock.mockRejectedValueOnce('cancel')
    await approveButton(view).trigger('click')
    await flushPromises()

    expect(api.approveReview).not.toHaveBeenCalled()
    expect(api.createJob).not.toHaveBeenCalled()
    expect(view.text()).toContain('发布冲突')
    expect(view.text()).toContain('冲突注入')
  })
})

describe('作业清单读取失败：保持未知、唯一重试、阻止重复建作业', () => {
  it('listJobs 失败 ⇒ 不显示“尚未启动作业”，出现唯一重试入口且启动按钮禁用', async () => {
    api.listJobs.mockRejectedValue(new Error('jobs down'))

    const view = await mountView()

    expect(view.find('[data-testid="import-jobs-unknown"]').exists()).toBe(true)
    expect(view.find('[data-testid="import-jobs-retry"]').exists()).toBe(true)
    expect(view.text()).not.toContain('尚未启动作业')
    const checkButton = view.findAll('button').find((item) => item.text().includes('启动预检查'))
    expect(checkButton).toBeDefined()
    expect(checkButton!.attributes('disabled')).toBeDefined()
  })

  it('重试成功 ⇒ 未知提示消失，作业恢复并解除启动禁用', async () => {
    api.listJobs.mockRejectedValueOnce(new Error('jobs down'))
    const view = await mountView()
    expect(view.find('[data-testid="import-jobs-unknown"]').exists()).toBe(true)

    api.listJobs.mockResolvedValue([{
      ...PUBLISH_JOB,
      id: 11,
      jobType: 'PRECHECK',
      status: 'RUNNING',
      progress: 0,
      total: 1
    }])
    await view.get('[data-testid="import-jobs-retry"]').trigger('click')
    await flushPromises()
    await flushPromises()

    expect(view.find('[data-testid="import-jobs-unknown"]').exists()).toBe(false)
    expect(api.getIssues).toHaveBeenCalledWith(11, 0, 200, expect.objectContaining({ useTestIdentity: true }))
  })
})

describe('作业清单三态：读取中也不得创建作业', () => {
  it('首次 listJobs 在途 ⇒ 启动预检查/启动导入按钮全部禁用', async () => {
    let resolveJobs!: (value: unknown[]) => void
    api.listJobs.mockReturnValue(new Promise((resolve) => {
      resolveJobs = resolve
    }))
    const view = await mountView()

    const labels = ['启动预检查']
    const startButtons = view.findAll('button').filter((button) =>
        labels.some((label) => button.text().includes(label))
    )
    expect(startButtons).toHaveLength(1)
    expect(startButtons.every((button) => button.attributes('disabled') !== undefined)).toBe(true)
    expect(view.find('[data-testid="import-jobs-unknown"]').exists()).toBe(false)

    resolveJobs([])
    await flushPromises()
    await flushPromises()
    expect(api.createJob).not.toHaveBeenCalled()
  })
})

describe('AI 导入能力已移除', () => {
  it('ImportWizardView 只保留 import.syncJob 宿主同步能力，不再注册其他旧 import.* / sheet.current 页面能力', async () => {
    await mountView(importTask({currentStep: 'UPLOAD'}))
    expect(getPageHandler('import.syncJob')).not.toBeNull()
    for (const name of [
      'import.taskDetailReady',
      'import.selectDefs',
      'import.nextStep',
      'import.startPrecheck',
      'import.startImport',
      'import.startPublish',
      'sheet.current'
    ]) {
      expect(getPageHandler(name), name).toBeNull()
    }
  })
})
