/**
 * Task 4（文件保真）：导入向导第 1 步的**写回闸**。
 *
 * 三条真实入口都挂载真 `ImportWizardView`（子组件/API 全桩，SpreadGrid 用可编程假实现：
 * `toXlsxBlob()` 返回"当前表格里是什么字节"），断言的是**服务端调用面**，不是 mock 行为：
 *  ① A→B 换任务：A 的编辑区字节不得被 PUT 到 B（换任务后编辑区未载入 ⇒ 不得写）；
 *  ② 文件清单读取仅用于预检绑定刷新，不得因此触发下载或写回；
 *  ③ 编辑区未载入（下载失败）：不得把空工作簿 PUT 上去。
 *
 * 修复前的失败面（RED）见各用例注释。
 */
import { afterEach, describe, expect, it, vi, beforeEach } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'

const api = vi.hoisted(() => ({
  getTask: vi.fn(),
  getFiles: vi.fn(),
  downloadFile: vi.fn(),
  saveFile: vi.fn(),
  selectDefs: vi.fn(),
  goToStep: vi.fn(),
  uploadFile: vi.fn(),
  downloadTemplates: vi.fn(),
  setImportMode: vi.fn(),
  listJobs: vi.fn(),
  getIssues: vi.fn(),
  createJob: vi.fn(),
  cancelJob: vi.fn(),
  getDiff: vi.fn(),
  getDiffRows: vi.fn(),
  listDefinitions: vi.fn(),
  buildTemplate: vi.fn(),
  openTaskEvents: vi.fn(),
  getJob: vi.fn(),
  shouldConfirmPublishByMode: vi.fn()
}))

const review = vi.hoisted(() => ({
  listReviewers: vi.fn(),
  assignReviewer: vi.fn(),
  rejectReview: vi.fn(),
  approveReview: vi.fn()
}))

/**
 * 换任务在这页是**路由 query 变化**（同一条路由记录不重建组件）⇒ 假路由必须是 reactive，
 * 否则 watch(() => route.query.taskId) 永远不触发、A→B 场景空转。
 */
const routeHolder = vi.hoisted(() => ({ route: null as unknown as { query: { taskId: string } } }))

/**
 * 批次 1C：离页守卫（`onBeforeRouteLeave`）必须在**导航真正发生前**结算脏区。
 * 真守卫依赖 `<router-view>` 的路由记录注入，本 spec 只挂载视图本体 ⇒ 用桩接住注册，
 * 用例直接调用注册进来的守卫函数（返回值 = 放行/中止），与 vue-router 的调用契约一致。
 */
const routerMock = vi.hoisted(() => ({
  guards: [] as Array<() => unknown>,
  replace: vi.fn()
}))

vi.mock('vue-router', async (importOriginal) => {
  const actual = await importOriginal<typeof import('vue-router')>()
  const { reactive } = await import('vue')
  routeHolder.route = reactive({ query: { taskId: '1' } })
  return {
    ...actual,
    useRoute: () => routeHolder.route,
    useRouter: () => ({ push: vi.fn(), replace: routerMock.replace }),
    onBeforeRouteLeave: (guard: () => unknown) => {
      routerMock.guards.push(guard)
    }
  }
})

/** 批次 1C：视图的提示与确认都要能被断言（hoisted ⇒ 用例里可直接控制 resolve/reject）。 */
const msg = vi.hoisted(() => ({ error: vi.fn(), warning: vi.fn(), success: vi.fn(), info: vi.fn() }))
const box = vi.hoisted(() => ({ alert: vi.fn(), confirm: vi.fn() }))

vi.mock('element-plus', () => ({ ElMessage: msg, ElMessageBox: box }))

// 发布确认窗口（fix3）：把"用户确认"改成可控 Promise，才能确定性地把任务切换插进窗口里
vi.mock('@/utils/confirm-irreversible', async (importOriginal) => ({
  ...(await importOriginal<object>()) as object,
  shouldConfirmPublishByMode: api.shouldConfirmPublishByMode
}))

vi.mock('@/api/tasks', () => ({ tasksApi: api }))
vi.mock('@/api/jobs', () => ({ jobsApi: api }))
vi.mock('@/api/review', () => ({ reviewApi: review }))
// 作业跟踪改为直接轮询后不再有 SSE 构造面；"登记 watcher 抛错"由 spy 桩模拟。
vi.mock('@/utils/job-watch', { spy: true })
vi.mock('@/api/definitions', () => ({ definitionsApi: { listDefinitions: api.listDefinitions } }))
// 模板 JSON 走桩：本 spec 只关心"页面拿什么字节去 PUT"，SpreadJS 生成模板不在断言面内。
vi.mock('@/utils/excel', async (importOriginal) => ({
  ...(await importOriginal<object>()) as object,
  buildTemplateWorkbookJson: api.buildTemplate
}))

/** 假 SpreadGrid：`toXlsxBlob()` = 当前表格里的字节（没载入过 = 空工作簿）。 */
const grids = vi.hoisted(() => ({
  loaded: {} as Record<string, string>,
  loads: [] as string[],
  /** 批次 1C：按配置项留一份 `emit`，用例据此模拟用户手改（`data-changed` 与真组件同一条事件）。 */
  emits: {} as Record<string, (event: string) => void>
}))

vi.mock('@/components/SpreadGrid.vue', async () => {
  const { defineComponent, h } = await import('vue')
  return {
    default: defineComponent({
      name: 'SpreadGridStub',
      props: {
        defCode: { type: String, default: '' },
        sheetName: { type: String, default: '' },
        readOnly: { type: Boolean, default: false }
      },
      emits: ['data-changed', 'selection-changed'],
      setup(props, { expose, emit }) {
        grids.emits[props.defCode] = (event: string) => emit(event as 'data-changed')
        expose({
          loadFromXlsx: async (blob: Blob) => {
            grids.loaded[props.defCode] = await blob.text()
            grids.loads.push(`xlsx:${props.defCode}:${grids.loaded[props.defCode]}`)
            return { missingHeaders: [] }
          },
          loadFromJson: async (json: string) => {
            grids.loaded[props.defCode] = json
            grids.loads.push(`json:${props.defCode}`)
          },
          loadData: () => {
            grids.loaded[props.defCode] = ''
          },
          collectRows: () => [],
          toXlsxBlob: async () => new Blob([grids.loaded[props.defCode] ?? '<EMPTY-WORKBOOK>']),
          validateLocal: () => [],
          getSheetAdapter: () => ({}),
          whenLoaded: async () => {}
        })
        return () => h('div', { class: 'grid-stub', 'data-code': props.defCode })
      }
    })
  }
})

vi.mock('@/components/JobProgress.vue', async () => {
  const { defineComponent } = await import('vue')
  return { default: defineComponent({ name: 'JobProgress', setup: () => () => null }) }
})
vi.mock('@/components/TaskWizard.vue', async () => {
  const { defineComponent } = await import('vue')
  // TaskWizard 必须渲染默认插槽：整页四步都挂在它的 slot 里
  return { default: defineComponent({ name: 'TaskWizard', setup: (_props, { slots }) => () => slots.default?.() }) }
})
vi.mock('@/components/wizard/DefSelector.vue', async () => {
  const { defineComponent } = await import('vue')
  return {
    default: defineComponent({
      name: 'DefSelector',
      props: { modelValue: { type: Array, default: () => [] } },
      emits: ['update:modelValue', 'edit'],
      setup: () => () => null
    })
  }
})

import ImportWizardView from '@/views/ImportWizardView.vue'
import { watchJob } from '@/utils/job-watch'
import { useTaskStore } from '@/stores/task'
import { useWorkspaceStore } from '@/stores/workspace'

const CURRENCY_FIELD = {
  id: 1,
  defCode: 'CURRENCY',
  code: 'code',
  label: '币种编码',
  fieldType: 'STRING' as const,
  required: false,
  key: true,
  sortOrder: 1,
  optionsJson: null
}

const CURRENCY_DEF = { id: 1, code: 'CURRENCY', name: '币种', fields: [CURRENCY_FIELD] }

const COUNTRY_FIELD = {
  id: 2,
  defCode: 'COUNTRY',
  code: 'code',
  label: '国家编码',
  fieldType: 'STRING' as const,
  required: false,
  key: true,
  sortOrder: 1,
  optionsJson: null
}

const COUNTRY_DEF = { id: 2, code: 'COUNTRY', name: '国家', fields: [COUNTRY_FIELD] }

function task(id: number, defCodes: string[]) {
  return {
    id,
    type: 'IMPORT',
    status: 'IN_PROGRESS',
    currentStep: 'UPLOAD',
    title: `任务 ${id}`,
    items: defCodes.map((defCode, index) => ({ id: index + 1, defCode })),
    settingsJson: null
  }
}

function uploadFile(taskId: number, defCode: string) {
  return { taskId, defCode, fileType: 'UPLOAD', fileName: `${defCode}.xlsx` }
}

/** mount 必须 attachTo：区域注册要求 root 已挂载在当前文档（detached 会被 assertRegionOptions 拒绝）。 */
const mounted: VueWrapper[] = []
/** 同一个 pinia 实例：`mount` 里再 createPinia 会让用例拿到的 store 与页面用的不是同一个。 */
let pinia = createPinia()

async function mountWizard(): Promise<void> {
  const wrapper = mount(ImportWizardView, { attachTo: document.body, global: { plugins: [pinia] } })
  mounted.push(wrapper)
  await flushPromises()
}

afterEach(() => {
  while (mounted.length > 0) {
    const wrapper = mounted.pop()
    wrapper?.unmount()
  }
})

/**
 * 直接取页面 `<script setup>` 的绑定（AI 页面 handler 已移除；这里驱动与用户点按钮
 * 完全相同的 `goStep` / `startJob` / `uploadOne` 手动实现）。
 */
function setupState(): Record<string, (...args: unknown[]) => unknown> {
  return (mounted.at(-1)!.vm as unknown as { $: { setupState: Record<string, (...args: unknown[]) => unknown> } })
    .$.setupState
}

/** 与 `DefSelector` 的 v-model / 用户手点勾选同一条链。 */
function setSelectedDefs(codes: string[]): void {
  const selector = mounted.at(-1)!.findComponent({ name: 'DefSelector' })
  selector.vm.$emit('update:modelValue', [...codes])
}

/** 走页面自己的能力入口（用户点「下一步」的同一条链）。 */
async function nextStep(): Promise<{ ok: boolean; result: string }> {
  const outcome = await setupState().goStep(1) as { ok: boolean; reason?: string }
  return { ok: outcome.ok, result: String(outcome.reason ?? '') }
}

/** 两个配置项都已选中。 */
async function mountTwoDefs(): Promise<void> {
  api.listDefinitions.mockResolvedValue([CURRENCY_DEF, COUNTRY_DEF])
  api.getTask.mockImplementation((id: number) => Promise.resolve(task(id, ['CURRENCY', 'COUNTRY'])))
  await mountWizard()
}

beforeEach(() => {
  pinia = createPinia()
  setActivePinia(pinia)
  vi.clearAllMocks()
  grids.loaded = {}
  grids.loads = []
  grids.emits = {}
  routerMock.guards = []
  routerMock.replace.mockReset()
  box.confirm.mockReset()
  box.confirm.mockResolvedValue('confirm')
  box.alert.mockReset()
  routeHolder.route.query.taskId = '1'
  api.getTask.mockImplementation((id: number) => Promise.resolve(task(id, ['CURRENCY'])))
  api.getFiles.mockResolvedValue([uploadFile(1, 'CURRENCY')])
  api.downloadFile.mockImplementation((_taskId: number, defCode: string) => Promise.resolve(new Blob([`${defCode}:A-BYTES`])))
  api.saveFile.mockResolvedValue({})
  api.selectDefs.mockResolvedValue({})
  api.goToStep.mockImplementation((id: number) => Promise.resolve(task(id, ['CURRENCY'])))
  api.listJobs.mockResolvedValue([])
  api.getIssues.mockResolvedValue({ content: [] })
  api.getDiff.mockResolvedValue({ items: [] })
  api.getDiffRows.mockResolvedValue({
    content: [], totalElements: 0, totalPages: 0, number: 0, size: 50, numberOfElements: 0,
    first: true, last: true, empty: true
  })
  // 作业跟踪（直接轮询作业快照）：默认返回一个不终态的作业
  api.getJob.mockResolvedValue({ id: 31, jobType: 'PRECHECK', status: 'RUNNING', progress: 0, total: 0 })
  api.shouldConfirmPublishByMode.mockResolvedValue(true)
  api.listDefinitions.mockResolvedValue([CURRENCY_DEF])
  api.buildTemplate.mockResolvedValue('{"template":"empty"}')
})

describe('Task B：导入向导移除内嵌编辑区后不下载也不写回文件', () => {
  it('挂载后第 1 步不渲染内嵌表格、仅读取文件清单且不下载/写回文件；下一步只提交选择集', async () => {
    await mountWizard()

    const wrapper = mounted.at(-1)!
    expect(wrapper.find('.grid-stub').exists()).toBe(false)
    expect(api.getFiles).toHaveBeenCalledWith('1', expect.objectContaining({ useTestIdentity: true }))
    expect(api.downloadFile).not.toHaveBeenCalled()
    expect(api.saveFile).not.toHaveBeenCalled()

    const outcome = await nextStep()
    await flushPromises()

    expect(outcome.ok).toBe(true)
    expect(api.selectDefs).toHaveBeenCalledWith('1', ['CURRENCY'], expect.objectContaining({ useTestIdentity: true }))
    expect(api.goToStep).toHaveBeenCalledWith('1', 'PRECHECK', expect.objectContaining({ useTestIdentity: true }))
    expect(api.saveFile).not.toHaveBeenCalled()
    expect(api.downloadFile).not.toHaveBeenCalled()
  })

  it('A→B 换任务：向导只重置并加载 B 的详情，不把任何编辑字节写到 B', async () => {
    await mountWizard()
    routeHolder.route.query.taskId = '2'
    await flushPromises()
    await flushPromises()

    expect(api.getTask).toHaveBeenCalledWith('2', expect.objectContaining({ useTestIdentity: true }))
    expect(api.saveFile).not.toHaveBeenCalled()
    expect(api.downloadFile).not.toHaveBeenCalled()
    expect(box.confirm).not.toHaveBeenCalled()
    expect(mounted.at(-1)!.find('.grid-stub').exists()).toBe(false)
  })
})

// ══════════════════════════════════════════════════════════════════════════════
// Task 4 fix1：复核 C1 / I1 / I3 / I5 / I4（代次与"载入先于清单"的语义修复）
// ══════════════════════════════════════════════════════════════════════════════

/** 手动放行的挂起 Promise（确定性"晚到"时序：回调在指定时刻才落定）。 */
function deferred<T>(): {
  promise: Promise<T>
  resolve: (value: T) => void
  reject: (reason?: unknown) => void
} {
  let resolve!: (value: T) => void
  let reject!: (reason?: unknown) => void
  const promise = new Promise<T>((r, j) => {
    resolve = r
    reject = j
  })
  return { promise, resolve, reject }
}

describe('Task B：上传与保存草稿只走各自的服务端接口', () => {
  it('上传文件直接调用 uploadFile（携带草案选择集），不再弹脏编辑确认也不重载内嵌编辑区', async () => {
    api.getTask.mockResolvedValue(task(1, ['CURRENCY', 'COUNTRY']))
    api.uploadFile.mockResolvedValue({
      matchedFiles: [{ defCode: 'COUNTRY', fileName: 'COUNTRY.xlsx' }],
      unmatchedFiles: []
    })
    await mountWizard()

    const file = new File(['x'], 'COUNTRY.xlsx')
    const result = await setupState().uploadOne(file)
    await flushPromises()

    expect(api.uploadFile).toHaveBeenCalledWith('1', file, ['CURRENCY', 'COUNTRY'], expect.objectContaining({ useTestIdentity: true }))
    expect(box.confirm).not.toHaveBeenCalled()
    expect(api.downloadFile).not.toHaveBeenCalled()
    expect(api.saveFile).not.toHaveBeenCalled()
    expect(String(result)).toContain('已上传并匹配 1 个文件')
  })

  it('保存草稿只提交选择集，不读写任何 UPLOAD/EXPORT 文件', async () => {
    api.getTask.mockResolvedValue(task(1, ['CURRENCY', 'COUNTRY']))
    await mountWizard()

    await setupState().saveSelectionDraft()
    await flushPromises()

    expect(api.selectDefs).toHaveBeenCalledWith('1', ['CURRENCY', 'COUNTRY'], expect.objectContaining({ useTestIdentity: true }))
    expect(api.downloadFile).not.toHaveBeenCalled()
    expect(api.saveFile).not.toHaveBeenCalled()
    expect(box.confirm).not.toHaveBeenCalled()
  })
})

describe('Fix1 I5：旧任务的作业列表晚到 ⇒ 不得挂到新任务的作业面板/跟踪面', () => {
  it('A 的 listJobs 在换到 B 之后返回 ⇒ 不拉 A 的问题清单、不登记 A 的 watcher', async () => {
    const aJobs = deferred<unknown[]>()
    api.listJobs.mockImplementation((id: number) => (id === 1 ? aJobs.promise : Promise.resolve([])))
    await mountWizard()

    routeHolder.route.query.taskId = '2'
    await flushPromises()

    aJobs.resolve([{ id: 31, taskId: 1, jobType: 'PRECHECK', status: 'RUNNING', progress: 0, total: 0 }])
    await flushPromises()

    expect(api.getIssues.mock.calls.filter((call) => call[0] === 31)).toEqual([])
    // 旧 watcher 未登记：A 的作业不会被轮询（否则旧作业快照会写回新任务的展示位）
    expect(api.getJob.mock.calls.filter((call) => call[0] === '31' || call[0] === 31)).toEqual([])
  })
})

describe('Fix1 I4：新建任务走同一条"换任务"链路', () => {
  it('无任务页点「创建并进入」⇒ 复位并换代次、拉新任务详情；下一步只提交选择集、不写文件', async () => {
    routeHolder.route.query.taskId = ''
    api.getTask.mockImplementation((id: number) => Promise.resolve(task(id, ['CURRENCY'])))
    const store = useTaskStore()
    const createTask = vi.spyOn(store, 'createTask').mockResolvedValue(task(9, ['CURRENCY']) as never)

    await mountWizard()
    expect(api.getFiles).not.toHaveBeenCalled()

    const createButton = mounted[0]
      ?.findAll('el-button')
      .find((node) => node.text().includes('创建导入任务并进入'))
    expect(createButton).toBeTruthy()
    await createButton?.trigger('click')
    await flushPromises()

    expect(createTask).toHaveBeenCalledTimes(1)
    expect(api.getTask).toHaveBeenCalledWith('9', expect.objectContaining({ useTestIdentity: true }))
    expect(api.getFiles).toHaveBeenCalledWith('9', expect.objectContaining({ useTestIdentity: true }))
    expect(api.downloadFile).not.toHaveBeenCalled()

    await nextStep()
    await flushPromises()

    expect(api.selectDefs).toHaveBeenCalledWith('9', ['CURRENCY'], expect.objectContaining({ useTestIdentity: true }))
    expect(api.saveFile).not.toHaveBeenCalled()
  })
})

// ══════════════════════════════════════════════════════════════════════════════
// Task 4 fix2：复核 N1 / N2（任务切换后的 loading 标志与作业/快照归属）
// ══════════════════════════════════════════════════════════════════════════════

describe('Fix2 N1：操作在途换任务 ⇒ 新任务页面不得残留 loading（按钮永久转圈）', () => {
  it('保存草稿在途（selectDefs 悬挂）时换任务 ⇒ busy 必须归零', async () => {
    const hang = deferred<object>()
    api.selectDefs.mockImplementation(() => hang.promise)
    await mountWizard()
    const state = (mounted.at(-1)!.vm as unknown as {
      $: { setupState: { busy: unknown; saveSelectionDraft: () => Promise<void> } }
    }).$.setupState
    expect(state.busy).toBeNull()

    const running = state.saveSelectionDraft()
    await flushPromises()
    // 前提：提交在途 ⇒ 页面处于 flush busy
    expect(state.busy).toBe('flush')

    routeHolder.route.query.taskId = '2'
    await flushPromises()

    // 修复前（RED）：只在同代次才复位的 finally 被跳过 ⇒ busy 永远停在 'flush'
    expect(state.busy).toBeNull()

    hang.resolve({})
    await running
    await flushPromises()
  })
})

describe('Fix2 N2：建作业在途换任务 ⇒ A 的作业不得挂到 B 的面板/跟踪面', () => {
  it('createJob 在途时切到任务 2 ⇒ 不拉 A 的 issues、不为 A 登记 watcher、回执按原任务说明', async () => {
    const created = deferred<unknown>()
    api.createJob.mockImplementation(() => created.promise)
    await mountWizard()

    const running = setupState().startJob('check') as Promise<{
      job: { id?: number } | null
      taskId: string | null
      detached: boolean
    }>
    await flushPromises()

    routeHolder.route.query.taskId = '2'
    await flushPromises()

    created.resolve({ id: 99, taskId: 1, jobType: 'PRECHECK', status: 'RUNNING', progress: 0, total: 0 })
    const execution = await running
    await flushPromises()

    // 修复前（RED）：attachJob/beginWatchJob 用默认代次 ⇒ getIssues(99) + openTaskEvents(2)
    expect(api.getIssues.mock.calls.filter((call) => call[0] === 99)).toEqual([])
    expect(api.openTaskEvents).not.toHaveBeenCalled()
    // 作业**已建**（在任务 1 上）：结局必须保留真实作业号与归属，并标记 detached
    expect(execution.job?.id).toBe(99)
    expect(execution.taskId).toBe('1')
    expect(execution.detached).toBe(true)
  })

  it('步骤同步在途换任务 ⇒ A 的步骤响应不得覆盖 B 的任务快照（只读态不得被带偏）', async () => {
    const stepSync = deferred<unknown>()
    api.goToStep.mockImplementation(() => stepSync.promise)
    await mountWizard()

    const running = setupState().goStep(1) as Promise<unknown>
    await flushPromises()

    routeHolder.route.query.taskId = '2'
    await flushPromises()

    // A 的步骤响应回来了，且它说 A 已被取消（若被采用，B 的页面会变成只读、上传区消失）
    stepSync.resolve({ ...task(1, ['CURRENCY']), status: 'CANCELLED' })
    await running
    await flushPromises()

    // 修复前（RED）：实时读 taskId 的回写把 A 的 CANCELLED 快照挂到 B 上 ⇒ 上传区按钮消失
    expect(mounted[0]?.findAll('el-button').some((button) => button.text().includes('保存草稿'))).toBe(true)
    // 步骤同步始终按入口捕获的任务号发出（不得把 B 的步骤写回/写错任务）
    expect(api.goToStep.mock.calls.every((call) => call[0] === '1')).toBe(true)
  })
})

// ══════════════════════════════════════════════════════════════════════════════
// Task 4 fix3：复核 ① 回执真实性 / ③ 发布确认窗口的代次
// ══════════════════════════════════════════════════════════════════════════════

describe('Fix3 ③：REPLACE 确认窗口在途换任务 ⇒ A 的确认不得 approve/创建 PUBLISH', () => {
  it('REPLACE 确认悬挂时切任务，旧确认不得 approve/创建 PUBLISH', async () => {
    const confirm = deferred<boolean>()
    api.shouldConfirmPublishByMode.mockImplementation(() => confirm.promise)
    api.getTask.mockImplementation((id: number) => Promise.resolve({
      ...task(id, id === 1 ? ['CURRENCY'] : ['COUNTRY']),
      currentStep: 'REVIEW',
      reviewStatus: 'PENDING_REVIEW',
      reviewerId: '101',
      reviewerName: '复核人01',
      submitterId: '102',
      settingsJson: '{"importMode":"REPLACE"}'
    }))
    review.approveReview.mockResolvedValue({ id: 999, taskId: 2, jobType: 'PUBLISH', status: 'RUNNING', progress: 0, total: 0 })
    await mountWizard()

    const running = setupState().approveAndPublish() as Promise<void>
    await flushPromises()

    // 前置状态必须真实进入 REPLACE 确认，排除提前返回导致的零调用假阳性
    expect(api.shouldConfirmPublishByMode).toHaveBeenCalledWith('REPLACE')
    expect(api.shouldConfirmPublishByMode).toHaveBeenCalledTimes(1)
    expect(review.approveReview).not.toHaveBeenCalled()
    expect(api.createJob).not.toHaveBeenCalled()

    routeHolder.route.query.taskId = '2'
    await flushPromises()

    // 用户对**任务 1**点了"确认"：这不能变成任务 2 的 approve/PUBLISH 作业（REPLACE 会删 B 的行）
    confirm.resolve(true)
    await running
    await flushPromises()

    expect(review.approveReview).not.toHaveBeenCalled()
    expect(api.createJob).not.toHaveBeenCalled()
  })
})

describe('Fix3 ①：作业已建但本页挂接抛错 ⇒ 回执不得说"未启动"', () => {
  it('createJob 成功、登记 watcher 抛错 ⇒ 成功形回执 + 作业号 + 请勿重复发起', async () => {
    api.createJob.mockResolvedValue({ id: 77, taskId: 1, jobType: 'PRECHECK', status: 'RUNNING', progress: 0, total: 0 })
    vi.mocked(watchJob).mockImplementationOnce(() => {
      throw new Error('watcher 挂接失败')
    })
    await mountWizard()

    const execution = await setupState().startJob('check') as {
      job: { id?: number } | null
      attachError?: string
      displayError?: string
    }
    await flushPromises()

    // 修复前（RED）：外层 catch 把"已建作业 + 挂接失败"折成 {job:null} ⇒ 回执"预检查未启动"（诱使重发）
    expect(api.createJob).toHaveBeenCalledTimes(1)
    expect(execution.job?.id).toBe(77)
    // 挂接失败被跟踪器吞掉也不得把"已建作业"折成 job=null（不得说"未启动"）
    expect(execution.attachError).toBe('预检查作业已创建，但本页未能跟踪，请勿重复发起')
  })
})

describe('作业未创建时回执必须是失败', () => {
  it('createJob 拒绝 ⇒ ok:false 且保留真实失败原因', async () => {
    api.createJob.mockRejectedValue(new Error('创建作业连接失败'))
    await mountWizard()

    const execution = await setupState().startJob('check') as {
      job: unknown
      displayError?: string
    }

    expect(api.createJob).toHaveBeenCalledTimes(1)
    expect(execution.job).toBeNull()
    // 底层错误只进日志；用户/模型看到安全文案，但必须是"未启动"而不是成功
    expect(execution.displayError).toContain('作业未能启动')
  })
})

// ══════════════════════════════════════════════════════════════════════════════
// Task B：第 1 步内嵌编辑区与脏区保护已迁出导入向导
//
// 独立 Excel 编辑页负责 UPLOAD 专用读写、切页/离页 flush 与 beforeunload 提示；
// 导入向导只保留选择集提交、上传与任务切换保护，不再挂载内嵌表格或注册脏区守卫。
// ══════════════════════════════════════════════════════════════════════════════

describe('Task B：内嵌编辑的脏区保护已迁出导入向导', () => {
  it('第 1 步不渲染内嵌表格、不下载文件，也不再注册旧 onBeforeRouteLeave 脏区守卫', async () => {
    await mountTwoDefs()
    const wrapper = mounted.at(-1)!

    expect(wrapper.find('.grid-stub').exists()).toBe(false)
    expect(routerMock.guards).toHaveLength(0)
    expect(api.downloadFile).not.toHaveBeenCalled()
    expect(api.saveFile).not.toHaveBeenCalled()
  })

  it('换任务不写回也不弹确认：向导只切换任务，编辑由独立编辑页按 UPLOAD 结算', async () => {
    await mountTwoDefs()

    routeHolder.route.query.taskId = '2'
    await flushPromises()
    await flushPromises()

    expect(api.getTask).toHaveBeenCalledWith('2', expect.objectContaining({ useTestIdentity: true }))
    expect(api.saveFile).not.toHaveBeenCalled()
    expect(box.confirm).not.toHaveBeenCalled()
  })

  it('取消勾选不触发写回/确认：向导只同步选择集与工作区', async () => {
    await mountTwoDefs()

    setSelectedDefs(['COUNTRY'])
    await flushPromises()

    expect(api.saveFile).not.toHaveBeenCalled()
    expect(box.confirm).not.toHaveBeenCalled()
    expect(useWorkspaceStore().selectedDefs).toEqual(['COUNTRY'])
  })

  it('上传不弹脏编辑确认，直接携带草案选择集调用 uploadFile', async () => {
    await mountTwoDefs()
    api.uploadFile.mockResolvedValue({ matchedFiles: [], unmatchedFiles: [] })

    await setupState().uploadOne(new File(['x'], 'COUNTRY.xlsx'))
    await flushPromises()

    expect(box.confirm).not.toHaveBeenCalled()
    expect(api.uploadFile).toHaveBeenCalledTimes(1)
    expect(api.uploadFile.mock.calls[0]?.[2]).toEqual(['CURRENCY', 'COUNTRY'])
    expect(api.saveFile).not.toHaveBeenCalled()
  })
})

describe('Task B · A→B→B 新操作→A 迟到结局不污染新任务', () => {
  function wizardState(): {
    busy: unknown
    saveSelectionDraft: () => Promise<void>
  } {
    return (mounted.at(-1)!.vm as unknown as {
      $: { setupState: { busy: unknown; saveSelectionDraft: () => Promise<void> } }
    }).$.setupState
  }

  function mockTasks(): void {
    api.getTask.mockImplementation((id: number) =>
        Promise.resolve(id === 1 ? task(1, ['CURRENCY', 'COUNTRY']) : task(2, ['COUNTRY'])))
  }

  async function switchToTask2(): Promise<void> {
    routeHolder.route.query.taskId = '2'
    await flushPromises()
    await flushPromises()
  }

  it('A 保存草稿迟到成功：不弹提示、不同步工作区、不清 B 的 busy', async () => {
    const saveA = deferred<object>()
    const saveB = deferred<object>()
    mockTasks()
    api.selectDefs.mockImplementation((id: number) => String(id) === '1' ? saveA.promise : saveB.promise)
    await mountWizard()
    const state = wizardState()
    const workspace = useWorkspaceStore()

    const runningA = state.saveSelectionDraft()
    await flushPromises()
    expect(state.busy).toBe('flush')
    await switchToTask2()
    expect(state.busy).toBeNull()
    workspace.selectedDefs = []

    const runningB = state.saveSelectionDraft()
    await flushPromises()
    expect(state.busy).toBe('flush')

    saveA.resolve({})
    await runningA
    await flushPromises()
    expect(msg.success).not.toHaveBeenCalled()
    expect(workspace.selectedDefs).toEqual([])
    expect(state.busy).toBe('flush')

    saveB.resolve({})
    await runningB
    await flushPromises()
    expect(msg.success).toHaveBeenCalledTimes(1)
    expect(state.busy).toBeNull()
  })

  it('A 保存草稿迟到失败：不弹旧错误、不清 B 的 busy', async () => {
    const saveA = deferred<object>()
    const saveB = deferred<object>()
    mockTasks()
    api.selectDefs.mockImplementation((id: number) => String(id) === '1' ? saveA.promise : saveB.promise)
    await mountWizard()
    const state = wizardState()

    const runningA = state.saveSelectionDraft()
    await flushPromises()
    await switchToTask2()
    expect(state.busy).toBeNull()
    const runningB = state.saveSelectionDraft()
    await flushPromises()
    expect(state.busy).toBe('flush')

    saveA.reject(new Error('task A select failed'))
    await runningA
    await flushPromises()
    expect(msg.error).not.toHaveBeenCalled()
    expect(state.busy).toBe('flush')

    saveB.resolve({})
    await runningB
    await flushPromises()
    expect(msg.success).toHaveBeenCalledTimes(1)
    expect(state.busy).toBeNull()
  })

  it('A 上传迟到成功：不弹提示、不清 B 的 busy', async () => {
    const uploadA = deferred<object>()
    const uploadB = deferred<object>()
    mockTasks()
    api.uploadFile.mockImplementation((id: number) => String(id) === '1' ? uploadA.promise : uploadB.promise)
    await mountWizard()
    const state = wizardState()

    const runningA = setupState().uploadOne(new File(['a'], 'CURRENCY.xlsx'))
    await flushPromises()
    expect(state.busy).toBe('upload')
    await switchToTask2()
    expect(state.busy).toBeNull()

    const runningB = setupState().uploadOne(new File(['b'], 'COUNTRY.xlsx'))
    await flushPromises()
    expect(state.busy).toBe('upload')

    uploadA.resolve({matchedFiles: [], unmatchedFiles: []})
    await runningA
    await flushPromises()
    expect(msg.success).not.toHaveBeenCalled()
    expect(msg.error).not.toHaveBeenCalled()
    expect(state.busy).toBe('upload')

    uploadB.resolve({matchedFiles: [{defCode: 'COUNTRY', fileName: 'COUNTRY.xlsx'}], unmatchedFiles: []})
    await runningB
    await flushPromises()
    expect(msg.success).toHaveBeenCalledTimes(1)
    expect(state.busy).toBeNull()
  })

  it('A 上传迟到失败：不弹旧错误、不清 B 的 busy', async () => {
    const uploadA = deferred<object>()
    const uploadB = deferred<object>()
    mockTasks()
    api.uploadFile.mockImplementation((id: number) => String(id) === '1' ? uploadA.promise : uploadB.promise)
    await mountWizard()
    const state = wizardState()

    const runningA = setupState().uploadOne(new File(['a'], 'CURRENCY.xlsx'))
    await flushPromises()
    await switchToTask2()
    expect(state.busy).toBeNull()
    const runningB = setupState().uploadOne(new File(['b'], 'COUNTRY.xlsx'))
    await flushPromises()
    expect(state.busy).toBe('upload')

    uploadA.reject(new Error('task A upload failed'))
    await runningA
    await flushPromises()
    expect(msg.error).not.toHaveBeenCalled()
    expect(state.busy).toBe('upload')

    uploadB.resolve({matchedFiles: [], unmatchedFiles: []})
    await runningB
    await flushPromises()
    expect(msg.success).toHaveBeenCalledTimes(1)
    expect(state.busy).toBeNull()
  })
})
