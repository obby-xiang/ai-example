/**
 * Task B：配置项选择表格操作列 + 选中行编辑入口。
 *
 * 口径：
 * - 操作列仅在显式启用时渲染（不影响导出向导 / AI 只读选择卡）；
 * - 行内「编辑」只在当前行已选中且组件未禁用时可用；未选中行按钮禁用；
 * - 点击编辑只发出 edit 事件（由页面打开新页签 `/excel-editor?taskId=…&defCode=…`）。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { nextTick } from 'vue'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import ElementPlus, { ElMessage } from 'element-plus'
import DefSelector from '@/components/wizard/DefSelector.vue'
import type { ConfigDefinition } from '@/types/definition'

const DEFS: ConfigDefinition[] = [
  {
    code: 'CURRENCY',
    name: '币种',
    level: 'GLOBAL',
    description: '币种字典',
    sortOrder: 1,
    fields: []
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

async function mountSelector(extraProps: Record<string, unknown> = {}) {
  const wrapper = mount(DefSelector, {
    attachTo: document.body,
    props: {defs: DEFS, modelValue: [], ...extraProps},
    global: {plugins: [ElementPlus]}
  })
  await flushPromises()
  await nextTick()
  await flushPromises()
  return wrapper
}

describe('DefSelector 操作列与行内编辑', () => {
  it('未启用操作列时不渲染操作列与编辑按钮（其他使用方零变化）', async () => {
    const wrapper = await mountSelector()

    expect(wrapper.get('.el-table__header').text()).not.toContain('操作')
    expect(wrapper.findAll('.def-edit-action')).toHaveLength(0)
  })

  it('启用操作列：选中行编辑按钮可用并发出 edit，未选中行禁用且不发出', async () => {
    const wrapper = await mountSelector({showEditAction: true, modelValue: ['CURRENCY']})

    expect(wrapper.get('.el-table__header').text()).toContain('操作')
    const editButtons = wrapper.findAll('.def-edit-action')
    expect(editButtons).toHaveLength(2)

    const currency = editButtons.find((item) => item.attributes('data-def-code') === 'CURRENCY')!
    const country = editButtons.find((item) => item.attributes('data-def-code') === 'COUNTRY')!
    expect(currency.attributes('disabled')).toBeUndefined()
    expect(country.attributes('disabled')).toBeDefined()

    await currency.trigger('click')
    expect(wrapper.emitted('edit')).toEqual([['CURRENCY']])

    await country.trigger('click')
    expect(wrapper.emitted('edit')).toEqual([['CURRENCY']])
  })

  it('disabled 时所有行编辑按钮均禁用（只读查看不可打开编辑）', async () => {
    const wrapper = await mountSelector({showEditAction: true, modelValue: ['CURRENCY'], disabled: true})

    const editButtons = wrapper.findAll('.def-edit-action')
    expect(editButtons).toHaveLength(2)
    expect(editButtons.every((item) => item.attributes('disabled') !== undefined)).toBe(true)

    await editButtons[0]!.trigger('click')
    expect(wrapper.emitted('edit')).toBeUndefined()
  })
})

// ── ImportWizard 集成：点击选中行编辑按钮打开新页签 URL ──────────────────────────

const api = vi.hoisted(() => ({
  getTask: vi.fn(),
  getFiles: vi.fn(),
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
  getIssues: vi.fn(),
  getDiff: vi.fn(),
  getDiffRows: vi.fn(),
  listJobs: vi.fn(),
  openTaskEvents: vi.fn(),
  getJob: vi.fn(),
  saveBlob: vi.fn()
}))

const routeHolder = vi.hoisted(() => ({route: null as unknown as {query: {taskId?: string}}}))
const routerMock = vi.hoisted(() => ({
  push: vi.fn(),
  replace: vi.fn(),
  resolve: vi.fn()
}))

vi.mock('vue-router', async (importOriginal) => {
  const actual = await importOriginal<typeof import('vue-router')>()
  const {reactive} = await import('vue')
  routeHolder.route = reactive({query: {taskId: '7'}})
  return {
    ...actual,
    useRoute: () => routeHolder.route,
    useRouter: () => routerMock,
    onBeforeRouteLeave: vi.fn()
  }
})

vi.mock('element-plus', async (importOriginal) => {
  const actual = await importOriginal<typeof import('element-plus')>()
  return {
    ...actual,
    ElMessage: {success: vi.fn(), warning: vi.fn(), error: vi.fn(), info: vi.fn()},
    ElMessageBox: {confirm: vi.fn(), alert: vi.fn()}
  }
})

vi.mock('@/api/tasks', () => ({tasksApi: api}))
vi.mock('@/api/jobs', () => ({jobsApi: api}))
vi.mock('@/api/definitions', () => ({definitionsApi: {listDefinitions: api.listDefinitions}}))
vi.mock('@/api/data', () => ({dataApi: {}}))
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
vi.mock('@/components/SpreadGrid.vue', async () => {
  const {defineComponent, h} = await import('vue')
  return {
    default: defineComponent({
      name: 'SpreadGrid',
      setup: () => () => h('div', {class: 'embedded-grid-marker'})
    })
  }
})
vi.mock('@/components/JobProgress.vue', () => ({
  default: {name: 'JobProgress', template: '<div />'}
}))
vi.mock('@/components/TaskWizard.vue', async () => {
  const {defineComponent, h} = await import('vue')
  return {
    default: defineComponent({
      name: 'TaskWizard',
      emits: ['next'],
      render(this: {$slots: {default?: () => unknown}; $emit: (event: string) => void}) {
        return h('div', [this.$slots.default?.(), h('button', {class: 'test-next'})] as never)
      }
    })
  }
})

import ImportWizardView from '@/views/ImportWizardView.vue'

const WIZARD_DEFS: ConfigDefinition[] = [
  {
    code: 'CURRENCY',
    name: '币种',
    level: 'GLOBAL',
    description: '',
    sortOrder: 1,
    fields: [
      {defCode: 'CURRENCY', code: 'code', label: '编码', fieldType: 'STRING', required: true, key: true, sortOrder: 1}
    ]
  },
  {
    code: 'COUNTRY',
    name: '国家',
    level: 'GLOBAL',
    description: '',
    sortOrder: 2,
    fields: [
      {defCode: 'COUNTRY', code: 'code', label: '编码', fieldType: 'STRING', required: true, key: true, sortOrder: 1}
    ]
  }
]

function importTask() {
  return {
    id: 7,
    type: 'IMPORT',
    title: '导入任务',
    status: 'ACTIVE',
    currentStep: 'UPLOAD',
    items: [{id: 1, taskId: 7, defCode: 'CURRENCY', sortOrder: 0, status: 'PENDING'}],
    settingsJson: null
  }
}

const mounted: VueWrapper[] = []

async function mountWizard(): Promise<VueWrapper> {
  const wrapper = mount(ImportWizardView, {
    attachTo: document.body,
    global: {plugins: [createPinia(), ElementPlus]}
  })
  mounted.push(wrapper)
  await flushPromises()
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  setActivePinia(createPinia())
  vi.clearAllMocks()
  routeHolder.route.query.taskId = '7'
  api.getTask.mockResolvedValue(importTask())
  api.getFiles.mockResolvedValue([])
  api.listJobs.mockResolvedValue([])
  api.getIssues.mockResolvedValue({content: []})
  api.getDiff.mockResolvedValue({ items: [] })
  api.getDiffRows.mockResolvedValue({
    content: [], totalElements: 0, totalPages: 0, number: 0, size: 50, numberOfElements: 0,
    first: true, last: true, empty: true
  })
  api.listDefinitions.mockResolvedValue(WIZARD_DEFS)
  api.setImportMode.mockResolvedValue({})
  api.selectDefs.mockResolvedValue({})
  api.goToStep.mockResolvedValue(importTask())
  api.saveFile.mockResolvedValue(undefined)
  api.downloadFile.mockResolvedValue(new Blob(['x']))
  api.downloadTemplates.mockResolvedValue(new Blob(['tpl']))
  api.uploadFile.mockResolvedValue({matchedFiles: [], unmatchedFiles: [], count: 0})
  api.createJob.mockResolvedValue({id: 31, jobType: 'PRECHECK', status: 'PENDING', progress: 0, total: 0})
  api.cancelJob.mockResolvedValue({})
  api.getJob.mockResolvedValue({id: 31, jobType: 'PRECHECK', status: 'RUNNING', progress: 0, total: 0})
  routerMock.resolve.mockImplementation((to: {query?: {taskId?: string; defCode?: string}}) => ({
    href: `/excel-editor?taskId=${to.query?.taskId ?? ''}&defCode=${to.query?.defCode ?? ''}`
  }))
})

afterEach(() => {
  while (mounted.length > 0) {
    mounted.pop()?.unmount()
  }
  document.body.innerHTML = ''
})

interface ReservedWindowStub {
  opener: Window | null
  location: { href: string }
  close: ReturnType<typeof vi.fn>
}

function reservedWindow(): ReservedWindowStub {
  return {opener: window, location: {href: ''}, close: vi.fn()}
}

describe('ImportWizard 操作列编辑入口', () => {
  it('只对已选行打开新页签 excel-editor?taskId=…&defCode=…；内嵌 grid 已移除', async () => {
    const reserved = reservedWindow()
    const openSpy = vi.spyOn(window, 'open').mockImplementation(() => reserved as unknown as Window)
    try {
      const wrapper = await mountWizard()

      // 内嵌编辑区已拆除：向导中不再渲染 SpreadGrid。
      expect(wrapper.find('.embedded-grid-marker').exists()).toBe(false)

      const editButtons = wrapper.findAll('.def-edit-action')
      expect(editButtons).toHaveLength(2)
      const currency = editButtons.find((item) => item.attributes('data-def-code') === 'CURRENCY')!
      const country = editButtons.find((item) => item.attributes('data-def-code') === 'COUNTRY')!
      expect(currency.attributes('disabled')).toBeUndefined()
      expect(country.attributes('disabled')).toBeDefined()

      await currency.trigger('click')
      await flushPromises()
      expect(api.selectDefs).toHaveBeenCalledWith('7', ['CURRENCY'], expect.objectContaining({ useTestIdentity: true }))
      expect(routerMock.resolve).toHaveBeenCalledWith({
        name: 'excel-editor',
        query: {taskId: '7', defCode: 'CURRENCY'}
      })
      expect(openSpy).toHaveBeenCalledTimes(1)
      expect(openSpy.mock.calls[0]?.[0]).toBe('')
      expect(openSpy.mock.calls[0]?.[1]).toBe('_blank')
      expect(reserved.opener).toBeNull()
      expect(reserved.location.href).toBe('/excel-editor?taskId=7&defCode=CURRENCY')
      expect(reserved.close).not.toHaveBeenCalled()

      await country.trigger('click')
      await flushPromises()
      expect(openSpy).toHaveBeenCalledTimes(1)
    } finally {
      openSpy.mockRestore()
    }
  })

  it('新勾选但未提交的配置项：点击编辑先同步预留页签再提交选择集，成功后写入目标 URL', async () => {
    const reserved = reservedWindow()
    const openSpy = vi.spyOn(window, 'open').mockImplementation(() => reserved as unknown as Window)
    try {
      const wrapper = await mountWizard()
      wrapper.findComponent({name: 'DefSelector'}).vm.$emit('update:modelValue', ['CURRENCY', 'COUNTRY'])
      await flushPromises()

      const calls: string[] = []
      api.selectDefs.mockImplementation(async () => {
        calls.push('selectDefs')
        return {}
      })
      openSpy.mockImplementation(() => {
        calls.push('open')
        return reserved as unknown as Window
      })

      const country = wrapper.findAll('.def-edit-action')
        .find((item) => item.attributes('data-def-code') === 'COUNTRY')!
      expect(country.attributes('disabled')).toBeUndefined()
      await country.trigger('click')
      await flushPromises()

      expect(openSpy).toHaveBeenCalledTimes(1)
      expect(api.selectDefs).toHaveBeenCalledWith('7', ['CURRENCY', 'COUNTRY'], expect.objectContaining({ useTestIdentity: true }))
      expect(calls).toEqual(['open', 'selectDefs'])
      expect(reserved.location.href).toBe('/excel-editor?taskId=7&defCode=COUNTRY')
      expect(reserved.close).not.toHaveBeenCalled()
    } finally {
      openSpy.mockRestore()
    }
  })

  it('提交选择集失败：关闭预留页签、保留当前页并提示错误', async () => {
    const reserved = reservedWindow()
    const openSpy = vi.spyOn(window, 'open').mockImplementation(() => reserved as unknown as Window)
    try {
      const wrapper = await mountWizard()
      wrapper.findComponent({name: 'DefSelector'}).vm.$emit('update:modelValue', ['CURRENCY', 'COUNTRY'])
      await flushPromises()
      api.selectDefs.mockRejectedValueOnce(new Error('save selection failed'))

      const country = wrapper.findAll('.def-edit-action')
        .find((item) => item.attributes('data-def-code') === 'COUNTRY')!
      await country.trigger('click')
      await flushPromises()

      expect(api.selectDefs).toHaveBeenCalledWith('7', ['CURRENCY', 'COUNTRY'], expect.objectContaining({ useTestIdentity: true }))
      expect(openSpy).toHaveBeenCalledTimes(1)
      expect(openSpy.mock.calls[0]?.[0]).toBe('')
      expect(reserved.close).toHaveBeenCalledTimes(1)
      expect(reserved.location.href).toBe('')
      expect(vi.mocked(ElMessage.error)).toHaveBeenCalled()
    } finally {
      openSpy.mockRestore()
    }
  })

  it('旧任务提交选择集迟到失败：切换任务后只关闭预留页签，不在新任务提示错误', async () => {
    const reserved = reservedWindow()
    const openSpy = vi.spyOn(window, 'open').mockImplementation(() => reserved as unknown as Window)
    try {
      api.getTask.mockImplementation((id: number) => Promise.resolve({
        ...importTask(),
        id,
        items: [{id: 1, taskId: id, defCode: 'CURRENCY', sortOrder: 0, status: 'PENDING'}]
      }))
      const wrapper = await mountWizard()
      wrapper.findComponent({name: 'DefSelector'}).vm.$emit('update:modelValue', ['CURRENCY', 'COUNTRY'])
      await flushPromises()
      let rejectSelection!: (reason: Error) => void
      const pending = new Promise<object>((_resolve, reject) => {
        rejectSelection = reject
      })
      api.selectDefs.mockImplementation(() => pending)

      const country = wrapper.findAll('.def-edit-action')
        .find((item) => item.attributes('data-def-code') === 'COUNTRY')!
      await country.trigger('click')
      await flushPromises()
      expect(openSpy).toHaveBeenCalledTimes(1)
      expect(api.selectDefs).toHaveBeenCalledWith('7', ['CURRENCY', 'COUNTRY'], expect.objectContaining({ useTestIdentity: true }))

      routeHolder.route.query.taskId = '8'
      await flushPromises()
      await flushPromises()
      expect(api.getTask).toHaveBeenCalledWith('8', expect.objectContaining({ useTestIdentity: true }))

      rejectSelection(new Error('task A select failed'))
      await flushPromises()
      await flushPromises()

      expect(reserved.close).toHaveBeenCalledTimes(1)
      expect(reserved.location.href).toBe('')
      expect(vi.mocked(ElMessage.error)).not.toHaveBeenCalled()
    } finally {
      openSpy.mockRestore()
    }
  })

  it('浏览器拦截新页签：提示被拦截且不继续提交选择集', async () => {
    const openSpy = vi.spyOn(window, 'open').mockImplementation(() => null)
    try {
      const wrapper = await mountWizard()
      wrapper.findComponent({name: 'DefSelector'}).vm.$emit('update:modelValue', ['CURRENCY', 'COUNTRY'])
      await flushPromises()

      const country = wrapper.findAll('.def-edit-action')
        .find((item) => item.attributes('data-def-code') === 'COUNTRY')!
      await country.trigger('click')
      await flushPromises()

      expect(openSpy).toHaveBeenCalledTimes(1)
      expect(api.selectDefs).not.toHaveBeenCalled()
      expect(vi.mocked(ElMessage.warning)).toHaveBeenCalledWith('浏览器已拦截新页签，请允许弹窗后重试')
    } finally {
      openSpy.mockRestore()
    }
  })

  it('打开在途防重复点击：只预留一个页签并只提交一次选择集', async () => {
    const reserved = reservedWindow()
    const openSpy = vi.spyOn(window, 'open').mockImplementation(() => reserved as unknown as Window)
    try {
      const wrapper = await mountWizard()
      wrapper.findComponent({name: 'DefSelector'}).vm.$emit('update:modelValue', ['CURRENCY', 'COUNTRY'])
      await flushPromises()
      let releaseSelection!: () => void
      const gate = new Promise<void>((resolve) => {
        releaseSelection = resolve
      })
      api.selectDefs.mockImplementation(async () => {
        await gate
        return {}
      })

      const country = wrapper.findAll('.def-edit-action')
        .find((item) => item.attributes('data-def-code') === 'COUNTRY')!
      await country.trigger('click')
      await country.trigger('click')
      await flushPromises()

      expect(openSpy).toHaveBeenCalledTimes(1)
      expect(api.selectDefs).toHaveBeenCalledTimes(1)
      releaseSelection()
      await flushPromises()
      expect(reserved.location.href).toBe('/excel-editor?taskId=7&defCode=COUNTRY')
    } finally {
      openSpy.mockRestore()
    }
  })
})
