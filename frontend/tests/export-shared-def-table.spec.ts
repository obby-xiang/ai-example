import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { defineComponent } from 'vue'
import ElementPlus from 'element-plus'
import type { ConfigDefinition } from '@/types/definition'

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
  saveFile: vi.fn()
}))

vi.mock('element-plus', async (importOriginal) => {
  const actual = await importOriginal<typeof import('element-plus')>()
  return {
    ...actual,
    ElMessage: {success: vi.fn(), warning: vi.fn(), error: vi.fn(), info: vi.fn()},
    ElMessageBox: {confirm: vi.fn()}
  }
})

vi.mock('vue-router', async (importOriginal) => {
  const actual = await importOriginal<typeof import('vue-router')>()
  const {reactive} = await import('vue')
  const route = reactive({query: {taskId: '7'}})
  return {
    ...actual,
    useRoute: () => route,
    useRouter: () => ({push: vi.fn(), replace: vi.fn()})
  }
})

vi.mock('@/api/tasks', () => ({tasksApi: api}))
vi.mock('@/api/jobs', () => ({jobsApi: {listJobs: api.listJobs, getIssues: api.getIssues}}))
vi.mock('@/api/definitions', () => ({definitionsApi: {listDefinitions: api.listDefinitions}}))
vi.mock('@/api/data', () => ({dataApi: {}}))
vi.mock('@/utils/excel', async (importOriginal) => ({
  ...(await importOriginal<object>()) as object,
  downloadBlob: vi.fn()
}))
vi.mock('@/components/SpreadGrid.vue', () => ({
  default: defineComponent({
    name: 'SpreadGrid',
    props: {defCode: {type: String, default: ''}},
    template: '<div class="spread-stub" />'
  })
}))
vi.mock('@/components/JobProgress.vue', () => ({
  default: defineComponent({name: 'JobProgress', setup: () => () => null})
}))
vi.mock('@/components/TaskWizard.vue', () => ({
  default: defineComponent({
    name: 'TaskWizard',
    emits: ['next', 'prev', 'step-click'],
    setup: (_props: unknown, {slots}: {slots: {default?: () => unknown}}) => () => slots.default?.()
  })
}))
vi.mock('@/components/wizard/ConditionForm.vue', () => ({
  default: defineComponent({name: 'ConditionForm', setup: () => () => null})
}))

import ExportWizardView from '@/views/ExportWizardView.vue'

const DEFS: ConfigDefinition[] = [
  {
    code: 'CURRENCY',
    name: '币种',
    level: 'GLOBAL',
    description: '币种字典',
    sortOrder: 1,
    fields: [
      {defCode: 'CURRENCY', code: 'code', label: '编码', fieldType: 'STRING', required: true, key: true, sortOrder: 1}
    ]
  },
  {
    code: 'COUNTRY',
    name: '国家',
    level: 'COUNTRY',
    description: '国家字典',
    sortOrder: 2,
    fields: []
  }
]

function exportTask() {
  return {
    id: 7,
    type: 'EXPORT',
    title: '导出任务',
    status: 'ACTIVE',
    currentStep: 'SELECT_DEFS',
    items: [{id: 1, defCode: 'CURRENCY'}],
    settingsJson: null
  }
}

interface WizardState extends Record<string, unknown> {
  stepIndex: number
  viewStep: (index: number) => Promise<void>
}

function stateOf(wrapper: VueWrapper): WizardState {
  return (wrapper.vm as unknown as {$: {setupState: WizardState}}).$.setupState
}

const mounted: VueWrapper[] = []

async function mountExport(): Promise<VueWrapper> {
  const pinia = createPinia()
  setActivePinia(pinia)
  const wrapper = mount(ExportWizardView, {
    attachTo: document.body,
    global: {plugins: [pinia, ElementPlus]}
  })
  mounted.push(wrapper)
  await flushPromises()
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  document.body.innerHTML = ''
  setActivePinia(createPinia())
  vi.clearAllMocks()
  api.getTask.mockResolvedValue(exportTask())
  api.getFiles.mockResolvedValue([])
  api.selectDefs.mockResolvedValue({})
  api.setCondition.mockResolvedValue({})
  api.goToStep.mockResolvedValue(exportTask())
  api.downloadFile.mockResolvedValue(new Blob(['x']))
  api.listJobs.mockResolvedValue([])
  api.getIssues.mockResolvedValue({content: []})
  api.listDefinitions.mockResolvedValue(DEFS)
  api.saveFile.mockResolvedValue(undefined)
})

afterEach(() => {
  while (mounted.length > 0) {
    mounted.pop()?.unmount()
  }
  document.body.innerHTML = ''
})

describe('导出复用共享 DefSelector：单实例且关闭导入专属编辑/状态/展开', () => {
  it('选择步到结果步保持同一实例，无编辑操作列、无状态列与展开列', async () => {
    const wrapper = await mountExport()
    const state = stateOf(wrapper)
    expect(state.stepIndex).toBe(0)

    const selectors = wrapper.findAllComponents({name: 'DefSelector'})
    expect(selectors).toHaveLength(1)
    const selector = selectors[0]!
    const uid = selector.vm.$.uid
    expect(selector.props('showEditAction')).toBe(false)
    expect(selector.props('showStatus')).toBe(false)
    expect(selector.props('showExpand')).toBe(false)
    expect(selector.findAll('.def-edit-action')).toHaveLength(0)
    expect(selector.get('.el-table__header').text()).not.toContain('状态')
    expect(selector.find('.el-table__expand-icon').exists()).toBe(false)

    await state.viewStep(1)
    await flushPromises()
    await flushPromises()
    expect(state.stepIndex).toBe(1)
    const after = wrapper.findAllComponents({name: 'DefSelector'})
    expect(after).toHaveLength(1)
    expect(after[0]!.vm.$.uid).toBe(uid)
    expect(after[0]!.props('showEditAction')).toBe(false)
    expect(after[0]!.findAll('.def-edit-action')).toHaveLength(0)
  })
})
