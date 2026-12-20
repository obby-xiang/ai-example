/**
 * Task B：导入向导仍加载定义列表供 `DefSelector` 展示配置项；
 * Excel 编辑已移至独立编辑页，本页不再挂载内嵌 `SpreadGrid`、不再写回文件；文件清单仅用于
 * 预检绑定刷新，不触发下载或保存。
 * 首轮定义加载失败后换任务会补一次定义加载（否则新任务没有可选项）。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { defineComponent } from 'vue'
import type { ConfigDefinition } from '@/types/definition'

const api = vi.hoisted(() => ({
  getTask: vi.fn(),
  getFiles: vi.fn(),
  listJobs: vi.fn(),
  getIssues: vi.fn(),
  getDiff: vi.fn(),
  getDiffRows: vi.fn(),
  listDefinitions: vi.fn(),
  setImportMode: vi.fn(),
  selectDefs: vi.fn(),
  goToStep: vi.fn(),
  saveFile: vi.fn(),
  uploadFile: vi.fn(),
  downloadTemplates: vi.fn(),
  downloadFile: vi.fn(),
  createJob: vi.fn(),
  cancelJob: vi.fn(),
  getJob: vi.fn()
}))

const message = vi.hoisted(() => ({ success: vi.fn(), warning: vi.fn(), error: vi.fn(), info: vi.fn() }))

vi.mock('element-plus', async (importOriginal) => {
  const actual = await importOriginal<typeof import('element-plus')>()
  return {
    ...actual,
    ElMessage: message,
    ElMessageBox: { confirm: vi.fn(), alert: vi.fn() }
  }
})

const routeHolder = vi.hoisted(() => ({ route: null as unknown as { query: { taskId?: string } } }))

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

vi.mock('@/api/tasks', () => ({ tasksApi: api }))
vi.mock('@/api/jobs', () => ({ jobsApi: api }))
vi.mock('@/api/definitions', () => ({ definitionsApi: { listDefinitions: api.listDefinitions } }))
vi.mock('@/api/data', () => ({ dataApi: {} }))
vi.mock('@/components/JobProgress.vue', () => ({
  default: defineComponent({ name: 'JobProgress', setup: () => () => null })
}))
vi.mock('@/components/TaskWizard.vue', async () => {
  const { defineComponent: dc, h } = await import('vue')
  return {
    default: dc({
      name: 'TaskWizard',
      emits: ['next'],
      render(this: { $slots: { default?: () => unknown } }) {
        return h('div', [this.$slots.default?.()] as never)
      }
    })
  }
})
vi.mock('@/components/wizard/DefSelector.vue', () => ({
  default: defineComponent({
    name: 'DefSelector',
    props: {
      defs: { type: Array, default: () => [] },
      modelValue: { type: Array, default: () => [] },
      loading: { type: Boolean, default: false },
      disabled: { type: Boolean, default: false },
      showEditAction: { type: Boolean, default: false }
    },
    emits: ['update:modelValue', 'edit'],
    setup: () => () => null
  })
}))

import ImportWizardView from '@/views/ImportWizardView.vue'
import { useWorkspaceStore } from '@/stores/workspace'

const CURRENCY_DEF: ConfigDefinition = {
  code: 'CURRENCY',
  name: '币种',
  level: 'GLOBAL',
  description: '',
  sortOrder: 1,
  fields: [
    { defCode: 'CURRENCY', code: 'code', label: '编码', fieldType: 'STRING', required: true, key: true, sortOrder: 1 },
    { defCode: 'CURRENCY', code: 'amount', label: '金额', fieldType: 'NUMBER', required: false, key: false, sortOrder: 2 }
  ]
}

function task(id = 7) {
  return {
    id,
    type: 'IMPORT',
    status: 'ACTIVE',
    currentStep: 'UPLOAD',
    items: [{ id: 1, defCode: 'CURRENCY' }],
    settingsJson: null
  }
}

function deferred<T>(): { promise: Promise<T>; resolve: (value: T) => void } {
  let resolve!: (value: T) => void
  const promise = new Promise<T>((res) => {
    resolve = res
  })
  return { promise, resolve }
}

const mounted: VueWrapper[] = []

async function mountWizard(): Promise<VueWrapper> {
  const pinia = createPinia()
  setActivePinia(pinia)
  const wrapper = mount(ImportWizardView, { attachTo: document.body, global: { plugins: [pinia] } })
  mounted.push(wrapper)
  await flushPromises()
  return wrapper
}

function defSelector(wrapper: VueWrapper) {
  return wrapper.findComponent({ name: 'DefSelector' })
}

beforeEach(() => {
  vi.clearAllMocks()
  routeHolder.route.query.taskId = '7'
  api.getTask.mockImplementation((id: number) => Promise.resolve(task(id)))
  api.getFiles.mockResolvedValue([])
  api.listJobs.mockResolvedValue([])
  api.getIssues.mockResolvedValue({ content: [] })
  api.getDiff.mockResolvedValue({ items: [] })
  api.getDiffRows.mockResolvedValue({
    content: [], totalElements: 0, totalPages: 0, number: 0, size: 50, numberOfElements: 0,
    first: true, last: true, empty: true
  })
  api.listDefinitions.mockResolvedValue([CURRENCY_DEF])
  api.setImportMode.mockResolvedValue({})
  api.selectDefs.mockResolvedValue({})
  api.goToStep.mockImplementation((id: number) => Promise.resolve(task(id)))
  api.saveFile.mockResolvedValue(undefined)
  api.downloadFile.mockResolvedValue(new Blob(['x']))
})

afterEach(() => {
  while (mounted.length > 0) {
    mounted.pop()?.unmount()
  }
  document.body.innerHTML = ''
})

describe('Task B：导入向导的配置项选择与定义加载', () => {
  it('定义就绪 ⇒ DefSelector 收到定义列表；页面不挂载内嵌编辑区、不下载也不写回文件', async () => {
    const wrapper = await mountWizard()

    expect(defSelector(wrapper).props('showEditAction')).toBe(true)
    expect((defSelector(wrapper).props('defs') as ConfigDefinition[]).map((def) => def.code)).toEqual(['CURRENCY'])
    expect(wrapper.find('[role="tab"]').exists()).toBe(false)
    expect(wrapper.find('.spread-stub').exists()).toBe(false)
    expect(api.downloadFile).not.toHaveBeenCalled()
    expect(api.saveFile).not.toHaveBeenCalled()
  })

  it('定义加载失败 ⇒ 错误提示、DefSelector 收到空列表、零文件读写', async () => {
    api.listDefinitions.mockRejectedValue(new Error('GET /api/definitions 503'))

    const wrapper = await mountWizard()

    expect(message.error).toHaveBeenCalled()
    expect(defSelector(wrapper).props('defs')).toEqual([])
    expect(api.downloadFile).not.toHaveBeenCalled()
    expect(api.saveFile).not.toHaveBeenCalled()
  })

  it('定义在途时挂载 ⇒ 到达后填充 DefSelector；期间不构造内嵌表格', async () => {
    const gate = deferred<ConfigDefinition[]>()
    api.listDefinitions.mockReturnValue(gate.promise)

    const wrapper = await mountWizard()
    expect(defSelector(wrapper).props('defs')).toEqual([])

    gate.resolve([CURRENCY_DEF])
    await flushPromises()

    expect((defSelector(wrapper).props('defs') as ConfigDefinition[]).map((def) => def.code)).toEqual(['CURRENCY'])
    expect(api.downloadFile).not.toHaveBeenCalled()
    expect(api.saveFile).not.toHaveBeenCalled()
  })

  it('首轮定义失败后换任务 ⇒ 补一次定义加载并填充 DefSelector', async () => {
    api.listDefinitions.mockRejectedValueOnce(new Error('GET /api/definitions 503'))
    const wrapper = await mountWizard()
    expect(api.listDefinitions).toHaveBeenCalledTimes(1)

    api.listDefinitions.mockResolvedValue([CURRENCY_DEF])
    routeHolder.route.query.taskId = '8'
    await flushPromises()
    await flushPromises()

    expect(api.listDefinitions).toHaveBeenCalledTimes(2)
    expect((defSelector(wrapper).props('defs') as ConfigDefinition[]).map((def) => def.code)).toEqual(['CURRENCY'])
  })

  it('勾选变化只收敛工作区与选择集，不触发内嵌编辑载入或文件写回', async () => {
    const wrapper = await mountWizard()

    defSelector(wrapper).vm.$emit('update:modelValue', ['CURRENCY', 'COUNTRY'])
    await flushPromises()

    expect(useWorkspaceStore().selectedDefs).toEqual(['CURRENCY', 'COUNTRY'])
    expect(api.downloadFile).not.toHaveBeenCalled()
    expect(api.saveFile).not.toHaveBeenCalled()
  })
})
