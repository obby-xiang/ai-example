/**
 * 真实导入页身份：打开 /import（无任务）时页面必须声明 import 身份，
 * 不得把上一页任务或 URL 里不存在的任务绑成当前任务。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia, type Pinia } from 'pinia'
import { defineComponent, reactive } from 'vue'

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
  saveBlob: vi.fn()
}))

const routeHolder = vi.hoisted(() => ({ route: null as unknown as { query: { taskId?: string } } }))

vi.mock('vue-router', async (importOriginal) => {
  const actual = await importOriginal<typeof import('vue-router')>()
  const { reactive: vueReactive } = await import('vue')
  routeHolder.route = vueReactive({ query: {} as { taskId?: string } })
  return {
    ...actual,
    useRoute: () => routeHolder.route,
    useRouter: () => ({ push: vi.fn(), replace: vi.fn() }),
    onBeforeRouteLeave: () => undefined
  }
})

vi.mock('element-plus', async (importOriginal) => {
  const actual = await importOriginal<typeof import('element-plus')>()
  return {
    ...actual,
    ElMessage: { success: vi.fn(), warning: vi.fn(), error: vi.fn(), info: vi.fn() },
    ElMessageBox: { confirm: vi.fn() }
  }
})

vi.mock('@/api/tasks', () => ({ tasksApi: api }))
vi.mock('@/api/jobs', () => ({ jobsApi: api }))
vi.mock('@/api/definitions', () => ({ definitionsApi: { listDefinitions: api.listDefinitions } }))
vi.mock('@/api/http', async (importOriginal) => ({
  ...(await importOriginal<object>()) as object,
  saveBlob: api.saveBlob
}))
vi.mock('@/utils/excel', async (importOriginal) => ({
  ...(await importOriginal<object>()) as object,
  buildTemplateWorkbookJson: vi.fn().mockResolvedValue('{"sheets":{}}'),
  downloadBlob: vi.fn(),
  xlsxFileName: (name: string) => name
}))

vi.mock('@/components/SpreadGrid.vue', () => ({
  default: defineComponent({
    name: 'SpreadGrid',
    props: { defCode: { type: String, default: '' } },
    methods: {
      loadFromXlsx: async () => ({ missingHeaders: [] }),
      loadFromJson: async () => undefined,
      loadData: () => undefined,
      collectRows: () => [],
      toXlsxBlob: async () => new Blob(['xlsx']),
      validateLocal: () => [],
      getSheetAdapter: () => ({}),
      whenLoaded: async () => undefined
    },
    render: () => null
  })
}))
vi.mock('@/components/JobProgress.vue', () => ({
  default: defineComponent({ name: 'JobProgress', setup: () => () => null })
}))
vi.mock('@/components/TaskWizard.vue', () => ({
  default: defineComponent({ name: 'TaskWizard', emits: ['next'], setup: () => () => null })
}))
vi.mock('@/components/wizard/DefSelector.vue', () => ({
  default: defineComponent({ name: 'DefSelector', emits: ['update:modelValue'], setup: () => () => null })
}))

import ImportWizardView from '@/views/ImportWizardView.vue'
import { useWorkspaceStore } from '@/stores/workspace'

let pinia: Pinia
const mounted: VueWrapper[] = []

function mountWizard(): VueWrapper {
  const wrapper = mount(ImportWizardView, { global: { plugins: [pinia] } })
  mounted.push(wrapper)
  return wrapper
}

function seedStaleExportTask(): void {
  useWorkspaceStore().enterPage({
    pageId: 'export',
    page: 'export',
    taskType: 'EXPORT',
    step: 'EXPORT',
    taskId: 903,
    taskStatus: 'COMPLETED'
  })
}

function deferred<T>(): { promise: Promise<T>; resolve: (value: T) => void; reject: (reason: unknown) => void } {
  let resolve!: (value: T) => void
  let reject!: (reason: unknown) => void
  const promise = new Promise<T>((res, rej) => {
    resolve = res
    reject = rej
  })
  return { promise, resolve, reject }
}

beforeEach(() => {
  pinia = createPinia()
  setActivePinia(pinia)
  vi.clearAllMocks()
  routeHolder.route = reactive({ query: {} })
  api.listDefinitions.mockResolvedValue([])
  api.getFiles.mockResolvedValue([])
  api.listJobs.mockResolvedValue([])
  api.getDiff.mockResolvedValue({ items: [] })
  api.getDiffRows.mockResolvedValue({
    content: [], totalElements: 0, totalPages: 0, number: 0, size: 50, numberOfElements: 0,
    first: true, last: true, empty: true
  })
})

afterEach(() => {
  while (mounted.length > 0) {
    mounted.pop()?.unmount()
  }
})

describe('真实导入页身份', () => {
  it('无 taskId：声明 import 身份并清空上一页任务，不拉任务', async () => {
    seedStaleExportTask()
    mountWizard()
    await flushPromises()
    const workspace = useWorkspaceStore()
    expect(workspace.pageId).toBe('import')
    expect(workspace.page).toBe('import')
    expect(workspace.taskId).toBeNull()
    expect(workspace.taskType).toBeNull()
    expect(workspace.step).toBeNull()
    expect(api.getTask).not.toHaveBeenCalled()
  })

  it('URL 指向不存在任务：读取失败后不保留该任务绑定', async () => {
    seedStaleExportTask()
    routeHolder.route = reactive({ query: { taskId: '999' } })
    api.getTask.mockRejectedValueOnce(new Error('not found'))
    mountWizard()
    await flushPromises()
    const workspace = useWorkspaceStore()
    expect(workspace.pageId).toBe('import')
    expect(workspace.taskId).toBeNull()
  })

  it('路由从有任务变为无任务：回到纯 import 身份', async () => {
    routeHolder.route = reactive({ query: { taskId: '7' } })
    api.getTask.mockResolvedValue({
      id: '7',
      type: 'IMPORT',
      status: 'ACTIVE',
      currentStep: 'UPLOAD',
      items: [],
      settingsJson: null
    })
    mountWizard()
    await flushPromises()
    const workspace = useWorkspaceStore()
    expect(workspace.taskId).toBe('7')

    routeHolder.route.query = {}
    await flushPromises()
    expect(workspace.taskId).toBeNull()
    expect(workspace.pageId).toBe('import')
  })

  it('同组件 A→无效 B：B 加载失败后回纯 import 并清空 A 的任务作用域', async () => {
    routeHolder.route = reactive({ query: { taskId: '7' } })
    api.getTask.mockResolvedValueOnce({
      id: '7',
      type: 'IMPORT',
      status: 'ACTIVE',
      currentStep: 'UPLOAD',
      items: [{ id: 1, defCode: 'CURRENCY' }],
      settingsJson: '{"importMode":"REPLACE"}'
    })
    mountWizard()
    await flushPromises()
    const workspace = useWorkspaceStore()
    expect(workspace.taskId).toBe('7')
    expect(workspace.taskType).toBe('IMPORT')
    expect(workspace.importMode).toBe('REPLACE')

    api.getTask.mockRejectedValueOnce(new Error('not found'))
    routeHolder.route.query = { taskId: '999' }
    await flushPromises()

    expect(workspace.pageId).toBe('import')
    expect(workspace.taskId).toBeNull()
    expect(workspace.taskType).toBeNull()
    expect(workspace.step).toBeNull()
    expect(workspace.selectedDefs).toEqual([])
    expect(workspace.importMode).toBeNull()
  })

  it('延迟响应期间清空 query：迟到详情不得写回任务绑定', async () => {
    const pending = deferred<Record<string, unknown>>()
    api.getTask.mockReturnValueOnce(pending.promise)
    routeHolder.route = reactive({ query: { taskId: '7' } })
    mountWizard()
    await flushPromises()
    const workspace = useWorkspaceStore()
    expect(workspace.taskId).toBeNull()

    routeHolder.route.query = {}
    await flushPromises()
    pending.resolve({
      id: '7',
      type: 'IMPORT',
      status: 'ACTIVE',
      currentStep: 'UPLOAD',
      items: [{ id: 1, defCode: 'CURRENCY' }],
      settingsJson: null
    })
    await flushPromises()

    expect(workspace.taskId).toBeNull()
    expect(workspace.taskType).toBeNull()
    expect(workspace.selectedDefs).toEqual([])
  })

  it('路由从有效 A 切到延迟 B：详情回来前不得提前绑定 B', async () => {
    routeHolder.route = reactive({ query: { taskId: '7' } })
    api.getTask.mockResolvedValueOnce({
      id: '7',
      type: 'IMPORT',
      status: 'ACTIVE',
      currentStep: 'UPLOAD',
      items: [],
      settingsJson: null
    })
    mountWizard()
    await flushPromises()
    const workspace = useWorkspaceStore()
    expect(workspace.taskId).toBe('7')

    const pending = deferred<Record<string, unknown>>()
    api.getTask.mockReturnValueOnce(pending.promise)
    routeHolder.route.query = { taskId: '8' }
    await flushPromises()

    // B 详情未回来前：页面回到纯 import 身份，不得把 B 提前写进工作区
    expect(workspace.pageId).toBe('import')
    expect(workspace.taskId).toBeNull()

    pending.resolve({
      id: '8',
      type: 'IMPORT',
      status: 'ACTIVE',
      currentStep: 'PRECHECK',
      items: [],
      settingsJson: null
    })
    await flushPromises()

    expect(workspace.taskId).toBe('8')
    expect(workspace.taskType).toBe('IMPORT')
    expect(workspace.step).toBe('PRECHECK')
  })
})
