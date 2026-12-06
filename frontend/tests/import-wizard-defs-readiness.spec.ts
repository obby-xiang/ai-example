/**
 * R2 返修 · 导入侧"定义慢加载"窗口：编辑区必须等定义就绪后自动载入（失败仍 fail-closed）。
 *
 * 现场（reviewer）：挂载时 `loadDefinitions()` 与 `loadTask()` 并行；`loadTask` 赋
 * `selectedDefs` 触发 watch → `loadEditors()`，此刻 `defs` 可能还是空数组 ⇒ `editorDefs`
 * 为空 ⇒ 一次什么都没载入就结束；`onMounted` 末尾那次 `loadEditors()` 若也落在定义到达之前，
 * 之后**没有任何人重试** ⇒ 第 1 步编辑区一直空白（用户只能刷新整页）。
 *
 * 收口口径（与导出侧同族）：
 * - `loadDefinitions` 单飞 + `awaitDefinitionsReady`（有界）；
 * - `loadEditorsNow` 在"选中项的定义还没到且定义在途"时先等，再按真实定义算 targets；
 * - 定义到达后 `recoverEditorsAfterDefinitions` 自动补载未载入的编辑区；
 * - 定义加载失败 / 到点仍无定义 ⇒ 保持 fail-closed（不按 0 字段载入、零 `saveFile`）。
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

/** 编辑区表格桩：记录真实载入（`code:列数`）。 */
const grids = vi.hoisted(() => ({
  loadCalls: [] as string[],
  /** 按 code 挂起载入，模拟"旧批次还在处理时点了新标签"。 */
  gates: {} as Record<string, Promise<void>>
}))

vi.mock('element-plus', async (importOriginal) => {
  const actual = await importOriginal<typeof import('element-plus')>()
  return {
    ...actual,
    ElMessage: { success: vi.fn(), warning: vi.fn(), error: vi.fn(), info: vi.fn() },
    ElMessageBox: { confirm: vi.fn() }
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
vi.mock('@/api/http', async (importOriginal) => ({
  ...(await importOriginal<object>()) as object,
  saveBlob: api.saveBlob
}))
vi.mock('@/utils/excel', async (importOriginal) => ({
  ...(await importOriginal<object>()) as object,
  buildTemplateWorkbookJson: vi.fn().mockResolvedValue('{"sheets":{}}'),
  downloadBlob: vi.fn(),
  zipBlobs: vi.fn(async () => new Blob(['zip']))
}))

vi.mock('@/components/SpreadGrid.vue', () => ({
  default: defineComponent({
    name: 'SpreadGrid',
    props: { defCode: { type: String, default: '' } },
    methods: {
      async loadFromXlsx(this: { defCode: string }, _blob: Blob, fields: readonly unknown[]) {
        await grids.gates[this.defCode]
        grids.loadCalls.push(`${this.defCode}:${fields.length}`)
        return { missingHeaders: [] }
      },
      async loadFromJson(this: { defCode: string }, _json: string, fields: readonly unknown[]) {
        await grids.gates[this.defCode]
        grids.loadCalls.push(`${this.defCode}:${fields.length}`)
      },
      loadData: () => {},
      collectRows: () => [],
      toXlsxBlob: async () => new Blob(['xlsx']),
      validateLocal: () => [],
      getSheetAdapter: () => ({}),
      whenLoaded: async () => {}
    },
    render: () => null
  })
}))
vi.mock('@/components/JobProgress.vue', () => ({
  default: defineComponent({ name: 'JobProgress', setup: () => () => null })
}))
vi.mock('@/components/TaskWizard.vue', async () => {
  const { defineComponent, h } = await import('vue')
  return {
    default: defineComponent({
      name: 'TaskWizard',
      emits: ['next'],
      render(this: { $slots: { default?: () => unknown }; $emit: (event: string) => void }) {
        return h('div', [
          this.$slots.default?.(),
          h('button', { class: 'test-next', onClick: () => this.$emit('next') })
        ] as never)
      }
    })
  }
})
vi.mock('@/components/wizard/DefSelector.vue', () => ({
  default: defineComponent({ name: 'DefSelector', setup: () => () => null })
}))

import ImportWizardView from '@/views/ImportWizardView.vue'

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

const COUNTRY_DEF: ConfigDefinition = {
  code: 'COUNTRY',
  name: '国家',
  level: 'GLOBAL',
  description: '',
  sortOrder: 2,
  fields: [
    { defCode: 'COUNTRY', code: 'code', label: '编码', fieldType: 'STRING', required: true, key: true, sortOrder: 1 }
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

function deferred<T>(): { promise: Promise<T>; resolve: (value: T) => void; reject: (reason: unknown) => void } {
  let resolve!: (value: T) => void
  let reject!: (reason: unknown) => void
  const promise = new Promise<T>((res, rej) => {
    resolve = res
    reject = rej
  })
  return { promise, resolve, reject }
}

const mounted: VueWrapper[] = []

async function mountWizard(): Promise<VueWrapper> {
  const wrapper = mount(ImportWizardView, { attachTo: document.body, global: { plugins: [createPinia()] } })
  mounted.push(wrapper)
  await flushPromises()
  return wrapper
}

/** 与 `DefSelector` 的 v-model / 用户手点勾选同一条链。 */
function selectDefs(codes: string[]): void {
  mounted.at(-1)!.findComponent({ name: 'DefSelector' }).vm.$emit('update:modelValue', [...codes])
}

/** 页面的 `<script setup>` 绑定（驱动人工标签切换）。 */
function onEditorTabChange(code: string): void {
  const state = (mounted.at(-1)!.vm as unknown as {
    $: { setupState: { onEditorTabChange: (name: string) => void } }
  }).$.setupState
  state.onEditorTabChange(code)
}

beforeEach(() => {
  setActivePinia(createPinia())
  vi.clearAllMocks()
  grids.loadCalls = []
  grids.gates = {}
  routeHolder.route.query.taskId = '7'
  api.getTask.mockImplementation((id: number) => Promise.resolve(task(id)))
  api.getFiles.mockResolvedValue([])
  api.listJobs.mockResolvedValue([])
  api.getIssues.mockResolvedValue({ content: [] })
  api.getDiff.mockResolvedValue({ added: 0, changed: 0, removed: 0 })
  api.listDefinitions.mockResolvedValue([CURRENCY_DEF])
  api.setImportMode.mockResolvedValue({})
  api.setCondition.mockResolvedValue({})
  api.selectDefs.mockResolvedValue({})
  api.goToStep.mockImplementation((id: number) => Promise.resolve(task(id)))
  api.saveFile.mockResolvedValue(undefined)
  api.downloadFile.mockResolvedValue(new Blob(['x']))

  api.createJob.mockResolvedValue({ id: 31, jobType: 'PRECHECK', status: 'PENDING', progress: 0, total: 0 })
  api.cancelJob.mockResolvedValue({})
  api.openTaskEvents.mockReturnValue({ onopen: null, onerror: null, readyState: 1, close: vi.fn() })
  api.getJob.mockResolvedValue({ id: 31, jobType: 'PRECHECK', status: 'RUNNING', progress: 0, total: 0 })
})

afterEach(() => {
  while (mounted.length > 0) {
    mounted.pop()?.unmount()
  }
  document.body.innerHTML = ''
})

describe('导入编辑区：定义慢加载时等待就绪并自动载入（不再一直空白）', () => {
  it('定义在途时 selectedDefs watch 先触发 ⇒ 定义到达后自动载入 2 列', async () => {
    const gate = deferred<ConfigDefinition[]>()
    api.listDefinitions.mockReturnValue(gate.promise)

    await mountWizard()
    // 任务/文件已到、定义还在路上：此时不得按 0 字段载入
    expect(grids.loadCalls).toEqual([])

    gate.resolve([CURRENCY_DEF])
    await flushPromises()

    // 修复前（RED）：watch 那次 loadEditors 以空 editorDefs 结束，定义到达后无人重试
    expect(grids.loadCalls).toEqual(['CURRENCY:2'])
  })

  it('定义加载失败 ⇒ fail-closed：不按 0 字段载入、零 saveFile（不产出空文件）', async () => {
    api.listDefinitions.mockRejectedValue(new Error('GET /api/definitions 503'))

    await mountWizard()
    expect(grids.loadCalls).toEqual([])

    await mounted.at(-1)!.find('button.test-next').trigger('click')
    await flushPromises()

    // 没有可写回的编辑区（定义不可用 ⇒ 编辑区从未载入）⇒ 不得 PUT 任何文件
    expect(api.saveFile).not.toHaveBeenCalled()
    expect(grids.loadCalls).toEqual([])
  })

  it('定义就绪（相邻正向）⇒ 照常载入 2 列', async () => {
    await mountWizard()
    expect(grids.loadCalls).toEqual(['CURRENCY:2'])
  })

  it('冷却期内显式换任务可重置 ⇒ 重新尝试定义并自动载入', async () => {
    api.listDefinitions.mockRejectedValue(new Error('GET /api/definitions 503'))
    await mountWizard()
    expect(api.listDefinitions).toHaveBeenCalledTimes(1)

    api.listDefinitions.mockResolvedValue([CURRENCY_DEF])
    routeHolder.route.query.taskId = '8'
    await flushPromises()

    expect(api.listDefinitions).toHaveBeenCalledTimes(2)
    expect(grids.loadCalls).toEqual(['CURRENCY:2'])
  })

  it('首轮定义失败后换任务 ⇒ 编辑区载入时补一次定义并自动载入（不再永久空白）', async () => {
    api.listDefinitions.mockRejectedValue(new Error('GET /api/definitions 503'))
    await mountWizard()
    expect(grids.loadCalls).toEqual([])

    // 定义服务恢复：换到任务 8（同一组件、路由 query 变化 ⇒ bindTask → loadTask → watch → loadEditors）
    api.listDefinitions.mockResolvedValue([CURRENCY_DEF])
    routeHolder.route.query.taskId = '8'
    await flushPromises()

    // 修复前（RED）：defs 一直是空数组、无任何重试 ⇒ 新任务的编辑区永远不载入
    expect(grids.loadCalls).toEqual(['CURRENCY:2'])
  })
})

describe('人工标签切换：旧批次在途时点击新标签仍会补载', () => {
  it('等待在途载入后按点击 code 复核并补载', async () => {
    const gate = deferred<void>()
    grids.gates.CURRENCY = gate.promise
    api.listDefinitions.mockResolvedValue([CURRENCY_DEF, COUNTRY_DEF])
    api.getTask.mockResolvedValue({
      ...task(7),
      items: [{ id: 1, defCode: 'CURRENCY' }]
    })
    await mountWizard()

    // 旧批次正在载入 CURRENCY；用户此时又勾选 COUNTRY 并点了它的标签
    selectDefs(['CURRENCY', 'COUNTRY'])
    await flushPromises()
    onEditorTabChange('COUNTRY')
    await flushPromises()

    gate.resolve()
    await flushPromises()
    await flushPromises()

    expect(grids.loadCalls).toContain('CURRENCY:2')
    expect(grids.loadCalls).toContain('COUNTRY:1')
  })
})
