/**
 * Task B：独立 Excel 编辑页（`/excel-editor?taskId=<id>&defCode=<code>`）。
 *
 * 加载链：Task → 已选 task_items → 定义/字段 → UPLOAD 文件 → SpreadGrid.loadFromXlsx。
 * 读写只走 UPLOAD 专用路径 `/tasks/{id}/files/{defCode}/upload`；不得调用 EXPORT 优先的
 * 旧 `downloadFile/saveFile`，缺 UPLOAD 时提示先上传并禁止伪保存。
 * 切页顺序：validateLocal → toXlsxBlob → saveUploadFile 成功才更新活动 defCode / 清 dirty。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { nextTick } from 'vue'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import ElementPlus from 'element-plus'
import type { ConfigDefinition } from '@/types/definition'

const http = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  put: vi.fn(),
  del: vi.fn(),
  getBlob: vi.fn(),
  upload: vi.fn(),
  saveBlob: vi.fn()
}))

vi.mock('@/api/http', async (importOriginal) => ({
  ...(await importOriginal<object>()) as object,
  get: http.get,
  post: http.post,
  put: http.put,
  del: http.del,
  getBlob: http.getBlob,
  upload: http.upload,
  saveBlob: http.saveBlob
}))

const gridState = vi.hoisted(() => ({
  sequence: [] as string[],
  loadCalls: [] as string[],
  rebindCalls: [] as string[],
  loaded: {} as Record<string, string>,
  contentVersion: 0,
  loadGates: {} as Record<string, Promise<void>>,
  validateIssues: [] as unknown[],
  toBlobError: null as unknown,
  loadError: null as unknown,
  emitChange: null as null | (() => void)
}))

vi.mock('@/components/SpreadGrid.vue', async () => {
  const {defineComponent, h} = await import('vue')
  return {
    default: defineComponent({
      name: 'SpreadGrid',
      props: {
        defCode: {type: String, default: ''},
        sheetName: {type: String, default: ''},
        readOnly: {type: Boolean, default: false}
      },
      emits: ['data-changed', 'ready', 'selection-changed'],
      setup(props, {expose, emit}) {
        gridState.emitChange = () => {
          gridState.contentVersion += 1
          emit('data-changed', 'user')
        }
        expose({
          loadFromXlsx: async (blob: Blob, fields: readonly unknown[]) => {
            gridState.sequence.push(`loadFromXlsx:${props.defCode}`)
            if (gridState.loadGates[props.defCode] !== undefined) {
              await gridState.loadGates[props.defCode]
            }
            if (gridState.loadError) {
              throw gridState.loadError
            }
            gridState.loadCalls.push(`${props.defCode}:${fields.length}`)
            gridState.loaded[props.defCode] = await blob.text()
            gridState.contentVersion += 1
            return {missingHeaders: []}
          },
          rebindActiveSheetEvents: () => {
            gridState.rebindCalls.push(props.defCode)
            gridState.sequence.push(`rebindActiveSheetEvents:${props.defCode}`)
          },
          toXlsxBlob: async () => {
            gridState.sequence.push('toXlsxBlob')
            if (gridState.toBlobError) {
              throw gridState.toBlobError
            }
            return new Blob([gridState.loaded[props.defCode] ?? ''])
          },
          validateLocal: () => {
            gridState.sequence.push('validateLocal')
            return gridState.validateIssues
          },
          collectRows: () => [],
          getSheetAdapter: () => ({contentVersion: () => gridState.contentVersion}),
          whenLoaded: async () => {}
        })
        return () => h('div', {
          class: 'spread-stub',
          'data-def-code': props.defCode,
          'data-readonly': props.readOnly ? 'true' : 'false'
        })
      }
    })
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

const routeHolder = vi.hoisted(() => ({
  route: null as unknown as {query: {taskId?: string; defCode?: string}}
}))
const routerMock = vi.hoisted(() => ({
  push: vi.fn(),
  replace: vi.fn(),
  resolve: vi.fn(),
  guards: [] as Array<() => unknown>
}))

vi.mock('vue-router', async (importOriginal) => {
  const actual = await importOriginal<typeof import('vue-router')>()
  const {reactive} = await import('vue')
  routeHolder.route = reactive({query: {taskId: '7', defCode: 'CURRENCY'}})
  return {
    ...actual,
    useRoute: () => routeHolder.route,
    useRouter: () => routerMock,
    onBeforeRouteLeave: (guard: () => unknown) => {
      routerMock.guards.push(guard)
    }
  }
})

import { ElMessage } from 'element-plus'
import { ApiError } from '@/api/http'
import ExcelEditorView from '@/views/ExcelEditorView.vue'

const CURRENCY_FIELDS = [
  {defCode: 'CURRENCY', code: 'code', label: '编码', fieldType: 'STRING' as const, required: true, key: true, sortOrder: 1}
]

const COUNTRY_FIELDS = [
  {defCode: 'COUNTRY', code: 'code', label: '国家编码', fieldType: 'STRING' as const, required: true, key: true, sortOrder: 1}
]

const CURRENCY_DEF: ConfigDefinition = {
  code: 'CURRENCY', name: '币种', level: 'GLOBAL', description: '', sortOrder: 1, fields: CURRENCY_FIELDS
}
const COUNTRY_DEF: ConfigDefinition = {
  code: 'COUNTRY', name: '国家', level: 'GLOBAL', description: '', sortOrder: 2, fields: COUNTRY_FIELDS
}
const EXTRA_DEF: ConfigDefinition = {
  code: 'EXTRA', name: '未选配置', level: 'GLOBAL', description: '', sortOrder: 3,
  fields: [{defCode: 'EXTRA', code: 'code', label: '编码', fieldType: 'STRING', required: true, key: true, sortOrder: 1}]
}

function task(id = 7, defCodes = ['CURRENCY', 'COUNTRY']) {
  return {
    id,
    type: 'IMPORT',
    title: `导入任务 ${id}`,
    status: 'ACTIVE',
    currentStep: 'UPLOAD',
    items: defCodes.map((defCode, index) => ({
      id: index + 1, taskId: id, defCode, sortOrder: index, status: 'PENDING'
    })),
    settingsJson: null
  }
}

function uploadCodeFromUrl(url: string): string | null {
  const match = /^\/tasks\/[^/]+\/files\/([^/]+)\/upload$/.exec(url)
  return match ? decodeURIComponent(match[1]) : null
}

const control = vi.hoisted(() => ({
  missingUploads: new Set<string>(),
  uploadErrors: {} as Record<string, unknown>,
  downloadGates: {} as Record<string, Promise<void>>,
  taskErrors: {} as Record<string, unknown>,
  saveError: null as unknown,
  saveGate: null as Promise<void> | null,
  taskGate: null as Promise<unknown> | null,
  saved: [] as Array<{code: string; body: unknown; config: unknown}>
}))

const FAILED_VALIDATION = [{
  kind: 'validation',
  rowIndex: 2,
  fieldCode: 'code',
  fieldLabel: '编码',
  value: '',
  code: 'REQUIRED',
  params: {fieldLabel: '编码'},
  reason: '必填字段 [编码] 不能为空'
}]

const mounted: VueWrapper[] = []

async function mountEditor(): Promise<VueWrapper> {
  const wrapper = mount(ExcelEditorView, {
    attachTo: document.body,
    global: {plugins: [createPinia(), ElementPlus]}
  })
  mounted.push(wrapper)
  await flushPromises()
  await nextTick()
  await flushPromises()
  return wrapper
}

function activeGridCode(wrapper: VueWrapper): string | null {
  const grid = wrapper.find('.spread-stub')
  return grid.exists() ? grid.attributes('data-def-code') ?? null : null
}

async function runLeaveGuard(): Promise<unknown> {
  const guard = routerMock.guards.at(-1)
  expect(guard, '应注册 onBeforeRouteLeave 守卫').toBeDefined()
  return await guard!()
}

function dispatchBeforeUnload(): Event {
  const event = new Event('beforeunload', {cancelable: true})
  Object.defineProperty(event, 'returnValue', {writable: true, value: true})
  window.dispatchEvent(event)
  return event
}

beforeEach(() => {
  setActivePinia(createPinia())
  vi.clearAllMocks()
  routerMock.replace.mockReset()
  routeHolder.route.query.taskId = '7'
  routeHolder.route.query.defCode = 'CURRENCY'
  routerMock.guards.length = 0
  gridState.sequence = []
  gridState.loadCalls = []
  gridState.rebindCalls = []
  gridState.loaded = {}
  gridState.contentVersion = 0
  gridState.loadGates = {}
  gridState.validateIssues = []
  gridState.toBlobError = null
  gridState.loadError = null
  gridState.emitChange = null
  control.missingUploads = new Set()
  control.uploadErrors = {}
  control.downloadGates = {}
  control.taskErrors = {}
  control.saveError = null
  control.saveGate = null
  control.taskGate = null
  control.saved = []

  http.get.mockImplementation(async (url: string) => {
    if (url.startsWith('/tasks/')) {
      const id = Number(url.slice('/tasks/'.length))
      gridState.sequence.push(`getTask:${id}`)
      if (control.taskErrors[id] !== undefined) {
        throw control.taskErrors[id]
      }
      if (control.taskGate !== null) {
        return await control.taskGate
      }
      return task(id)
    }
    if (url === '/definitions') {
      gridState.sequence.push('listDefinitions')
      return [CURRENCY_DEF, COUNTRY_DEF, EXTRA_DEF]
    }
    throw new Error(`unexpected GET ${url}`)
  })
  http.getBlob.mockImplementation(async (url: string) => {
    const code = uploadCodeFromUrl(url)
    if (code) {
      gridState.sequence.push(`downloadUploadFile:${code}`)
      if (control.downloadGates[code] !== undefined) {
        await control.downloadGates[code]
      }
      if (control.uploadErrors[code] !== undefined) {
        throw control.uploadErrors[code]
      }
      if (control.missingUploads.has(code)) {
        throw new ApiError('UPLOAD missing', 404, 'NOT_FOUND', {})
      }
      return new Blob([`${code}-bytes`])
    }
    gridState.sequence.push(`unexpectedGetBlob:${url}`)
    throw new Error(`unexpected GET blob ${url}`)
  })
  http.put.mockImplementation(async (url: string, body: unknown, config: unknown) => {
    const code = uploadCodeFromUrl(url)
    if (!code) {
      gridState.sequence.push(`unexpectedPut:${url}`)
      throw new Error(`unexpected PUT ${url}`)
    }
    gridState.sequence.push(`saveUploadFile:${code}`)
    if (control.saveGate !== null) {
      await control.saveGate
    }
    if (control.saveError !== null) {
      throw control.saveError
    }
    control.saved.push({code, body, config})
    return undefined
  })
})

afterEach(() => {
  while (mounted.length > 0) {
    mounted.pop()?.unmount()
  }
  document.body.innerHTML = ''
})

describe('ExcelEditorView · 加载链与左侧已选配置项页签', () => {
  it('按 Task→已选 task_items→定义/字段→UPLOAD 文件→loadFromXlsx 加载；左侧仅显示已选项', async () => {
    const wrapper = await mountEditor()

    expect(gridState.sequence.slice(0, 4)).toEqual([
      'getTask:7',
      'listDefinitions',
      'downloadUploadFile:CURRENCY',
      'loadFromXlsx:CURRENCY'
    ])
    expect(gridState.loaded.CURRENCY).toBe('CURRENCY-bytes')

    const tabs = wrapper.findAll('[role="tab"]')
    expect(tabs.map((tab) => tab.attributes('data-def-code'))).toEqual(['CURRENCY', 'COUNTRY'])
    expect(wrapper.text()).not.toContain('EXTRA')
    expect(wrapper.find('[role="tab"][data-def-code="CURRENCY"]').attributes('aria-selected')).toBe('true')
    expect(activeGridCode(wrapper)).toBe('CURRENCY')

    // 只走 UPLOAD 专用接口：无 EXPORT 优先的旧下载/保存调用。
    const blobUrls = http.getBlob.mock.calls.map((call) => String(call[0]))
    expect(blobUrls).toEqual(['/tasks/7/files/CURRENCY/upload'])
    expect(http.put).not.toHaveBeenCalled()
  })

  it('route query 的 defCode 指定初始编辑项（仍在 task_items 内）', async () => {
    routeHolder.route.query.defCode = 'COUNTRY'
    const wrapper = await mountEditor()

    expect(activeGridCode(wrapper)).toBe('COUNTRY')
    expect(wrapper.find('[role="tab"][data-def-code="COUNTRY"]').attributes('aria-selected')).toBe('true')
    expect(http.getBlob.mock.calls[0]?.[0]).toBe('/tasks/7/files/COUNTRY/upload')
  })

  it('loadFromXlsx 成功且仍为当前载入后调用一次 rebind，随后用户编辑置脏并允许保存（仍只走 UPLOAD）', async () => {
    const wrapper = await mountEditor()

    expect(gridState.rebindCalls).toEqual(['CURRENCY'])
    expect(gridState.sequence.indexOf('rebindActiveSheetEvents:CURRENCY')).toBeGreaterThan(
      gridState.sequence.indexOf('loadFromXlsx:CURRENCY')
    )
    expect(gridState.loaded.CURRENCY).toBe('CURRENCY-bytes')

    gridState.loaded.CURRENCY = 'EDITED-CURRENCY'
    gridState.emitChange?.()
    await flushPromises()

    const saveButton = wrapper.findAll('button').find((button) => button.text().includes('保存草稿'))!
    expect(saveButton.attributes('disabled')).toBeUndefined()
    await saveButton.trigger('click')
    await flushPromises()

    expect(control.saved).toHaveLength(1)
    expect(control.saved[0]?.code).toBe('CURRENCY')
    expect(savedText(0)).toBe('EDITED-CURRENCY')
    expect(http.put.mock.calls.every((call) => uploadCodeFromUrl(String(call[0])) === 'CURRENCY')).toBe(true)
  })

  it('loadFromXlsx 失败时不调用 rebind', async () => {
    gridState.loadError = new Error('bad xlsx')
    await mountEditor()

    expect(gridState.rebindCalls).toEqual([])
  })
})

describe('ExcelEditorView · 切页保存顺序与失败保留', () => {
  it('旧 defCode dirty 时依次 validateLocal→toXlsxBlob→saveUploadFile，成功后才切换并加载新项', async () => {
    const wrapper = await mountEditor()
    gridState.loaded.CURRENCY = 'EDITED-CURRENCY'
    gridState.emitChange?.()
    await flushPromises()
    gridState.sequence = []

    await wrapper.get('[role="tab"][data-def-code="COUNTRY"]').trigger('click')
    await flushPromises()
    await flushPromises()

    expect(gridState.sequence.slice(0, 5)).toEqual([
      'validateLocal',
      'toXlsxBlob',
      'saveUploadFile:CURRENCY',
      'downloadUploadFile:COUNTRY',
      'loadFromXlsx:COUNTRY'
    ])
    expect(control.saved).toHaveLength(1)
    expect(control.saved[0]!.code).toBe('CURRENCY')
    expect(control.saved[0]!.body).toBeInstanceOf(ArrayBuffer)
    expect(activeGridCode(wrapper)).toBe('COUNTRY')
    expect(wrapper.find('[role="tab"][data-def-code="COUNTRY"]').attributes('aria-selected')).toBe('true')
    expect(wrapper.find('[role="tab"][data-def-code="CURRENCY"]').attributes('aria-selected')).toBe('false')
    expect(http.put.mock.calls.every((call) => String(call[0]).endsWith('/upload'))).toBe(true)
  })

  it('validateLocal 失败：停留旧页并保留 dirty，修正后可再次保存切换', async () => {
    const wrapper = await mountEditor()
    gridState.emitChange?.()
    await flushPromises()
    gridState.validateIssues = FAILED_VALIDATION
    gridState.sequence = []

    await wrapper.get('[role="tab"][data-def-code="COUNTRY"]').trigger('click')
    await flushPromises()

    expect(gridState.sequence).not.toContain('toXlsxBlob')
    expect(control.saved).toHaveLength(0)
    expect(activeGridCode(wrapper)).toBe('CURRENCY')
    expect(wrapper.find('[role="tab"][data-def-code="CURRENCY"]').attributes('aria-selected')).toBe('true')
    expect(dispatchBeforeUnload().defaultPrevented).toBe(true)
    expect(vi.mocked(ElMessage.warning)).toHaveBeenCalled()

    // dirty 仍在：修复本地校验后再次切页会重新走保存并成功切换。
    gridState.validateIssues = []
    gridState.sequence = []
    await wrapper.get('[role="tab"][data-def-code="COUNTRY"]').trigger('click')
    await flushPromises()
    await flushPromises()

    expect(control.saved).toHaveLength(1)
    expect(activeGridCode(wrapper)).toBe('COUNTRY')
    expect(dispatchBeforeUnload().defaultPrevented).toBe(false)
  })

  it('toXlsxBlob 失败：停留旧页并保留 dirty', async () => {
    const wrapper = await mountEditor()
    gridState.emitChange?.()
    await flushPromises()
    gridState.toBlobError = new Error('export failed')

    await wrapper.get('[role="tab"][data-def-code="COUNTRY"]').trigger('click')
    await flushPromises()

    expect(control.saved).toHaveLength(0)
    expect(activeGridCode(wrapper)).toBe('CURRENCY')
    expect(dispatchBeforeUnload().defaultPrevented).toBe(true)
  })

  it('saveUploadFile 失败：停留旧页并保留 dirty，重试成功后才切换', async () => {
    const wrapper = await mountEditor()
    gridState.emitChange?.()
    await flushPromises()
    control.saveError = new Error('save failed')

    await wrapper.get('[role="tab"][data-def-code="COUNTRY"]').trigger('click')
    await flushPromises()

    expect(http.put).toHaveBeenCalledTimes(1)
    expect(activeGridCode(wrapper)).toBe('CURRENCY')
    expect(dispatchBeforeUnload().defaultPrevented).toBe(true)

    control.saveError = null
    await wrapper.get('[role="tab"][data-def-code="COUNTRY"]').trigger('click')
    await flushPromises()
    await flushPromises()

    expect(activeGridCode(wrapper)).toBe('COUNTRY')
    expect(control.saved).toHaveLength(1)
  })

  it('任务代次变化（保存在途时路由切任务）：旧切页不得更新活动项或清 dirty', async () => {
    const wrapper = await mountEditor()
    gridState.emitChange?.()
    await flushPromises()

    let releaseSave!: () => void
    control.saveGate = new Promise<void>((resolve) => {
      releaseSave = resolve
    })
    let releaseTaskLoad!: (value: unknown) => void
    control.taskGate = new Promise((resolve) => {
      releaseTaskLoad = resolve
    })

    await wrapper.get('[role="tab"][data-def-code="COUNTRY"]').trigger('click')
    await flushPromises()
    // 新一代路由（新任务加载被挂起，页面仍显示旧任务内容）
    routeHolder.route.query.taskId = '8'
    await flushPromises()

    releaseSave()
    await flushPromises()
    await flushPromises()

    // 旧代次的切页在保存返回后必须放弃：仍停留旧 defCode，dirty 保留。
    expect(activeGridCode(wrapper)).toBe('CURRENCY')
    expect(dispatchBeforeUnload().defaultPrevented).toBe(true)

    releaseTaskLoad(task(8, ['CURRENCY', 'COUNTRY']))
    await flushPromises()
    await flushPromises()
  })
})

describe('ExcelEditorView · 缺 UPLOAD 禁止伪保存与 EXPORT 回退', () => {
  it('无 UPLOAD 文件：提示先上传、不载入模板/表格、不调用旧保存接口', async () => {
    control.missingUploads.add('CURRENCY')
    const wrapper = await mountEditor()

    expect(wrapper.text()).toContain('UPLOAD')
    expect(wrapper.text()).toContain('请先')
    expect(wrapper.find('.spread-stub').exists()).toBe(false)
    expect(gridState.loadCalls).toEqual([])

    const saveButtons = wrapper.findAll('button').filter((button) => button.text().includes('保存草稿'))
    expect(saveButtons.length).toBeGreaterThan(0)
    expect(saveButtons[0]!.attributes('disabled')).toBeDefined()
    await saveButtons[0]!.trigger('click')
    await flushPromises()

    expect(http.put).not.toHaveBeenCalled()
    expect(http.getBlob.mock.calls.map((call) => String(call[0])))
      .toEqual(['/tasks/7/files/CURRENCY/upload'])
  })
})

describe('ExcelEditorView · 离页 flush 与 beforeunload', () => {
  it('路由离开复用 flush：先 validateLocal→toXlsxBlob→saveUploadFile，成功后放行', async () => {
    const wrapper = await mountEditor()
    gridState.emitChange?.()
    await flushPromises()
    gridState.sequence = []

    const allowed = await runLeaveGuard()
    await flushPromises()

    expect(allowed).toBe(true)
    expect(gridState.sequence.slice(0, 3)).toEqual([
      'validateLocal',
      'toXlsxBlob',
      'saveUploadFile:CURRENCY'
    ])
    expect(control.saved).toHaveLength(1)
    expect(wrapper.find('.spread-stub').exists()).toBe(true)
  })

  it('路由离开 flush 失败：中止导航并保留 dirty', async () => {
    await mountEditor()
    gridState.emitChange?.()
    await flushPromises()
    control.saveError = new Error('save failed')

    const allowed = await runLeaveGuard()

    expect(allowed).toBe(false)
    expect(http.put).toHaveBeenCalledTimes(1)
    expect(dispatchBeforeUnload().defaultPrevented).toBe(true)
  })

  it('beforeunload 仅在 dirty 时触发原生提示，不发起异步保存', async () => {
    await mountEditor()
    expect(dispatchBeforeUnload().defaultPrevented).toBe(false)

    gridState.emitChange?.()
    await flushPromises()
    const event = dispatchBeforeUnload()
    expect(event.defaultPrevented).toBe(true)
    expect(event.returnValue).toBe('')
    await flushPromises()
    expect(http.put).not.toHaveBeenCalled()
  })
})

describe('ExcelEditorView · 路由任务切换与保存隔离', () => {
  it('路由切到新任务且新任务加载在途：切页/保存禁用且不写新任务；就绪后先保存旧任务再切换', async () => {
    const wrapper = await mountEditor()
    gridState.loaded.CURRENCY = 'EDITED-CURRENCY'
    gridState.emitChange?.()
    await flushPromises()
    http.put.mockClear()
    gridState.sequence = []
    let releaseTask!: (value: unknown) => void
    control.taskGate = new Promise((resolve) => {
      releaseTask = resolve
    })

    routeHolder.route.query.taskId = '8'
    await flushPromises()

    const countryTab = wrapper.get('[role="tab"][data-def-code="COUNTRY"]')
    expect(countryTab.attributes('disabled')).toBeDefined()
    const saveButton = wrapper.findAll('button').find((button) => button.text().includes('保存草稿'))!
    expect(saveButton.attributes('disabled')).toBeDefined()
    await countryTab.trigger('click')
    await saveButton.trigger('click')
    await flushPromises()

    expect(http.put.mock.calls.map((call) => String(call[0]))).toEqual([])
    expect(activeGridCode(wrapper)).toBe('CURRENCY')
    expect(dispatchBeforeUnload().defaultPrevented).toBe(true)

    releaseTask(task(8, ['CURRENCY', 'COUNTRY']))
    await flushPromises()
    await flushPromises()
    await flushPromises()

    expect(http.put.mock.calls.map((call) => String(call[0]))).toEqual(['/tasks/7/files/CURRENCY/upload'])
    expect(control.saved).toHaveLength(1)
    expect(control.saved[0]!.body).toBeInstanceOf(ArrayBuffer)
    expect(http.getBlob.mock.calls.map((call) => String(call[0])).at(-1))
      .toBe('/tasks/8/files/CURRENCY/upload')
    expect(activeGridCode(wrapper)).toBe('CURRENCY')
  })

  it('新任务加载失败：保留旧任务与 dirty、不写新任务，之后保存仍写回旧任务', async () => {
    const wrapper = await mountEditor()
    gridState.loaded.CURRENCY = 'EDITED-CURRENCY'
    gridState.emitChange?.()
    await flushPromises()
    control.taskErrors[8] = new Error('task 8 load failed')
    routerMock.replace.mockClear()

    routeHolder.route.query.taskId = '8'
    await flushPromises()
    await flushPromises()

    expect(activeGridCode(wrapper)).toBe('CURRENCY')
    expect(dispatchBeforeUnload().defaultPrevented).toBe(true)
    expect(http.put).not.toHaveBeenCalled()
    expect(routerMock.replace).toHaveBeenCalledWith({
      name: 'excel-editor',
      query: {taskId: '7', defCode: 'CURRENCY'}
    })

    const saveButton = wrapper.findAll('button').find((button) => button.text().includes('保存草稿'))!
    await saveButton.trigger('click')
    await flushPromises()
    await flushPromises()

    expect(http.put.mock.calls.map((call) => String(call[0]))).toEqual(['/tasks/7/files/CURRENCY/upload'])
    expect(control.saved).toHaveLength(1)
  })

  it('路由切任务时旧任务保存失败：保留旧任务与 dirty，不切换也不写新任务', async () => {
    const wrapper = await mountEditor()
    gridState.emitChange?.()
    await flushPromises()
    control.saveError = new Error('save failed')
    http.put.mockClear()
    routerMock.replace.mockClear()

    routeHolder.route.query.taskId = '8'
    await flushPromises()
    await flushPromises()

    expect(activeGridCode(wrapper)).toBe('CURRENCY')
    expect(dispatchBeforeUnload().defaultPrevented).toBe(true)
    expect(http.put.mock.calls.map((call) => String(call[0]))).toEqual(['/tasks/7/files/CURRENCY/upload'])
    expect(control.saved).toHaveLength(0)
    expect(http.getBlob.mock.calls.map((call) => String(call[0]))).not.toContain('/tasks/8/files/CURRENCY/upload')
    expect(routerMock.replace).toHaveBeenCalledWith({
      name: 'excel-editor',
      query: {taskId: '7', defCode: 'CURRENCY'}
    })
  })

  it('路由 query 清空 taskId：旧任务与 dirty 保留，离页守卫真实写回旧任务而非以 taskId=null 放行', async () => {
    const wrapper = await mountEditor()
    gridState.emitChange?.()
    await flushPromises()
    http.put.mockClear()
    routerMock.replace.mockClear()

    routeHolder.route.query.taskId = undefined
    await flushPromises()

    expect(activeGridCode(wrapper)).toBe('CURRENCY')
    expect(dispatchBeforeUnload().defaultPrevented).toBe(true)
    expect(routerMock.replace).toHaveBeenCalledWith({
      name: 'excel-editor',
      query: {taskId: '7', defCode: 'CURRENCY'}
    })

    const allowed = await runLeaveGuard()
    await flushPromises()

    expect(allowed).toBe(true)
    expect(http.put.mock.calls.map((call) => String(call[0]))).toEqual(['/tasks/7/files/CURRENCY/upload'])
  })
})

describe('ExcelEditorView · 加载请求隔离与并发切页', () => {
  it('初次加载慢下载期间：切页被禁用，迟到请求不会把内容载入错误页签', async () => {
    let releaseDownload!: () => void
    control.downloadGates.CURRENCY = new Promise<void>((resolve) => {
      releaseDownload = resolve
    })
    const wrapper = await mountEditor()

    const countryTab = wrapper.get('[role="tab"][data-def-code="COUNTRY"]')
    expect(countryTab.attributes('disabled')).toBeDefined()
    await countryTab.trigger('click')
    await flushPromises()

    expect(http.getBlob.mock.calls.map((call) => String(call[0])))
      .toEqual(['/tasks/7/files/CURRENCY/upload'])
    expect(wrapper.find('[role="tab"][data-def-code="CURRENCY"]').attributes('aria-selected')).toBe('true')

    releaseDownload()
    await flushPromises()
    await flushPromises()

    expect(gridState.loaded.CURRENCY).toBe('CURRENCY-bytes')
    expect(gridState.loadCalls).toEqual(['CURRENCY:1'])
    expect(activeGridCode(wrapper)).toBe('CURRENCY')
  })

  it('非 404 下载失败：显示可重试错误，不误报未上传；重试成功后载入', async () => {
    control.uploadErrors.CURRENCY = new ApiError('server down', 500, 'INTERNAL', {})
    const wrapper = await mountEditor()

    expect(wrapper.text()).not.toContain('尚未上传')
    expect(wrapper.find('[data-testid="excel-editor-missing-upload"]').exists()).toBe(false)
    expect(wrapper.find('.spread-stub').exists()).toBe(false)
    const retry = wrapper.findAll('button').find((button) => button.text().includes('重试加载'))
    expect(retry).toBeDefined()

    delete control.uploadErrors.CURRENCY
    await retry!.trigger('click')
    await flushPromises()
    await flushPromises()

    expect(gridState.loaded.CURRENCY).toBe('CURRENCY-bytes')
    expect(activeGridCode(wrapper)).toBe('CURRENCY')
  })
})

function gridReadOnly(wrapper: VueWrapper): string | null {
  return wrapper.find('.spread-stub').attributes('data-readonly') ?? null
}

function editorSetupState(wrapper: VueWrapper): {saveDraft: () => Promise<void>} {
  return (wrapper.vm as unknown as {$: {setupState: {saveDraft: () => Promise<void>}}}).$.setupState
}

function savedText(index: number): string {
  return new TextDecoder().decode(control.saved[index]!.body as ArrayBuffer)
}

function syncRouteOnReplace(): void {
  routerMock.replace.mockImplementation((to: {query?: Record<string, unknown>}) => {
    const query = to?.query ?? {}
    routeHolder.route.query.taskId = typeof query.taskId === 'string' ? query.taskId : undefined
    routeHolder.route.query.defCode = typeof query.defCode === 'string' ? query.defCode : undefined
    return Promise.resolve()
  })
}

describe('ExcelEditorView · 保存单飞与编辑版本', () => {
  it('显式保存在途时再次保存/切页/离页均不并发第二个 PUT', async () => {
    const wrapper = await mountEditor()
    gridState.loaded.CURRENCY = 'EDITED-CURRENCY'
    gridState.emitChange?.()
    await flushPromises()
    let release!: () => void
    control.saveGate = new Promise<void>((resolve) => {
      release = resolve
    })
    const saveButton = wrapper.findAll('button').find((button) => button.text().includes('保存草稿'))!
    await saveButton.trigger('click')
    await flushPromises()
    expect(http.put).toHaveBeenCalledTimes(1)

    try {
      void editorSetupState(wrapper).saveDraft()
      await wrapper.get('[role="tab"][data-def-code="COUNTRY"]').trigger('click')
      const leavePromise = runLeaveGuard()
      await flushPromises()
      expect(http.put).toHaveBeenCalledTimes(1)
      expect(await leavePromise).toBe(false)
      expect(activeGridCode(wrapper)).toBe('CURRENCY')
      release()
      await flushPromises()
      await flushPromises()
    } finally {
      release()
    }
    expect(control.saved).toHaveLength(1)
  })

  it('切页保存在途时显式保存/再切页/离页不得并发第二个 PUT', async () => {
    const wrapper = await mountEditor()
    gridState.loaded.CURRENCY = 'EDITED-CURRENCY'
    gridState.emitChange?.()
    await flushPromises()
    let release!: () => void
    control.saveGate = new Promise<void>((resolve) => {
      release = resolve
    })
    const tabClick = wrapper.get('[role="tab"][data-def-code="COUNTRY"]').trigger('click')
    await flushPromises()
    expect(http.put).toHaveBeenCalledTimes(1)

    const draftPromise = editorSetupState(wrapper).saveDraft()
    const leavePromise = runLeaveGuard()
    await flushPromises()
    try {
      expect(http.put).toHaveBeenCalledTimes(1)
      expect(await leavePromise).toBe(false)
      release()
      await Promise.all([tabClick, draftPromise])
      await flushPromises()
    } finally {
      release()
    }
    expect(http.put).toHaveBeenCalledTimes(1)
    expect(activeGridCode(wrapper)).toBe('COUNTRY')
    expect(control.saved).toHaveLength(1)
  })

  it('PUT 在途继续编辑：成功后保留 dirty，下一次保存写入最新编辑', async () => {
    const wrapper = await mountEditor()
    gridState.loaded.CURRENCY = 'EDITED-V1'
    gridState.emitChange?.()
    await flushPromises()
    let release!: () => void
    control.saveGate = new Promise<void>((resolve) => {
      release = resolve
    })
    const saveButton = wrapper.findAll('button').find((button) => button.text().includes('保存草稿'))!
    await saveButton.trigger('click')
    await flushPromises()
    expect(http.put).toHaveBeenCalledTimes(1)

    gridState.loaded.CURRENCY = 'EDITED-V2'
    gridState.emitChange?.()
    await flushPromises()
    release()
    await flushPromises()
    await flushPromises()

    expect(control.saved).toHaveLength(1)
    expect(savedText(0)).toBe('EDITED-V1')
    expect(dispatchBeforeUnload().defaultPrevented).toBe(true)

    control.saveGate = null
    await saveButton.trigger('click')
    await flushPromises()
    await flushPromises()

    expect(http.put).toHaveBeenCalledTimes(2)
    expect(savedText(1)).toBe('EDITED-V2')
    expect(dispatchBeforeUnload().defaultPrevented).toBe(false)
  })
})

describe('ExcelEditorView · 加载期间只读与编辑保护', () => {
  it('初次加载慢下载期间 grid 只读，期间编辑事件不会被载入成功清除', async () => {
    let releaseDownload!: () => void
    control.downloadGates.CURRENCY = new Promise<void>((resolve) => {
      releaseDownload = resolve
    })
    const wrapper = await mountEditor()
    expect(gridReadOnly(wrapper)).toBe('true')

    gridState.emitChange?.()
    await flushPromises()
    releaseDownload()
    await flushPromises()
    await flushPromises()

    expect(gridReadOnly(wrapper)).toBe('false')
    expect(gridState.loaded.CURRENCY).toBe('CURRENCY-bytes')
    expect(dispatchBeforeUnload().defaultPrevented).toBe(true)
  })

  it('切页慢下载期间 grid 只读，未就绪不允许编辑', async () => {
    const wrapper = await mountEditor()
    let releaseDownload!: () => void
    control.downloadGates.COUNTRY = new Promise<void>((resolve) => {
      releaseDownload = resolve
    })

    await wrapper.get('[role="tab"][data-def-code="COUNTRY"]').trigger('click')
    await flushPromises()

    expect(activeGridCode(wrapper)).toBe('COUNTRY')
    expect(gridReadOnly(wrapper)).toBe('true')
    releaseDownload()
    await flushPromises()
    await flushPromises()
    expect(gridReadOnly(wrapper)).toBe('false')
    expect(gridState.loaded.COUNTRY).toBe('COUNTRY-bytes')
  })

  it('loadFromXlsx 在途期间 grid 只读，载入成功不得清除加载开始后产生的编辑', async () => {
    let releaseLoad!: () => void
    gridState.loadGates.CURRENCY = new Promise<void>((resolve) => {
      releaseLoad = resolve
    })
    const wrapper = await mountEditor()
    expect(gridReadOnly(wrapper)).toBe('true')

    gridState.emitChange?.()
    await flushPromises()
    releaseLoad()
    await flushPromises()
    await flushPromises()

    expect(gridState.loaded.CURRENCY).toBe('CURRENCY-bytes')
    expect(gridReadOnly(wrapper)).toBe('false')
    expect(dispatchBeforeUnload().defaultPrevented).toBe(true)
  })
})

describe('ExcelEditorView · 页签与路由同步', () => {
  it('点击页签成功后同步 route.query/requestedDefCode/activeDefCode，且不触发 watch 重复保存或加载', async () => {
    syncRouteOnReplace()
    const wrapper = await mountEditor()
    gridState.loaded.CURRENCY = 'EDITED-CURRENCY'
    gridState.emitChange?.()
    await flushPromises()

    await wrapper.get('[role="tab"][data-def-code="COUNTRY"]').trigger('click')
    await flushPromises()
    await flushPromises()

    expect(routerMock.replace).toHaveBeenCalledWith({
      name: 'excel-editor',
      query: {taskId: '7', defCode: 'COUNTRY'}
    })
    expect(routeHolder.route.query.defCode).toBe('COUNTRY')
    expect(http.put).toHaveBeenCalledTimes(1)
    expect(http.getBlob.mock.calls.map((call) => String(call[0]))).toEqual([
      '/tasks/7/files/CURRENCY/upload',
      '/tasks/7/files/COUNTRY/upload'
    ])
    expect(activeGridCode(wrapper)).toBe('COUNTRY')
  })

  it('点击页签后刷新（重新打开）使用当前活动项 COUNTRY', async () => {
    syncRouteOnReplace()
    const first = await mountEditor()
    await first.get('[role="tab"][data-def-code="COUNTRY"]').trigger('click')
    await flushPromises()
    await flushPromises()
    expect(routeHolder.route.query.defCode).toBe('COUNTRY')

    const index = mounted.indexOf(first)
    if (index >= 0) {
      mounted.splice(index, 1)
    }
    first.unmount()
    http.getBlob.mockClear()

    const reopened = await mountEditor()
    expect(activeGridCode(reopened)).toBe('COUNTRY')
    expect(http.getBlob.mock.calls[0]?.[0]).toBe('/tasks/7/files/COUNTRY/upload')
  })

  it('点击页签后切任务使用当前活动项 COUNTRY（新任务只选 COUNTRY 也可切换）', async () => {
    syncRouteOnReplace()
    const wrapper = await mountEditor()
    await wrapper.get('[role="tab"][data-def-code="COUNTRY"]').trigger('click')
    await flushPromises()
    await flushPromises()

    control.taskGate = Promise.resolve(task(8, ['COUNTRY']))
    routeHolder.route.query.taskId = '8'
    await flushPromises()
    await flushPromises()
    await flushPromises()

    expect(http.getBlob.mock.calls.map((call) => String(call[0])))
      .toContain('/tasks/8/files/COUNTRY/upload')
    expect(activeGridCode(wrapper)).toBe('COUNTRY')
  })

  it('点击页签后切任务加载失败：回退地址使用当前活动项 COUNTRY', async () => {
    syncRouteOnReplace()
    const wrapper = await mountEditor()
    await wrapper.get('[role="tab"][data-def-code="COUNTRY"]').trigger('click')
    await flushPromises()
    await flushPromises()
    routerMock.replace.mockClear()

    control.taskErrors[8] = new Error('task 8 load failed')
    routeHolder.route.query.taskId = '8'
    await flushPromises()
    await flushPromises()

    expect(routerMock.replace).toHaveBeenCalledWith({
      name: 'excel-editor',
      query: {taskId: '7', defCode: 'COUNTRY'}
    })
    expect(activeGridCode(wrapper)).toBe('COUNTRY')
  })
})

describe('ExcelEditorView · 测试身份 opt-in', () => {
  it('加载链与保存请求均显式携带 useTestIdentity=true', async () => {
    const wrapper = await mountEditor()
    const getTaskCall = http.get.mock.calls.find((call) => call[0] === '/tasks/7')
    expect(getTaskCall?.[1]).toEqual(expect.objectContaining({ useTestIdentity: true }))
    const definitionsCall = http.get.mock.calls.find((call) => call[0] === '/definitions')
    expect(definitionsCall?.[1]).toEqual(expect.objectContaining({ useTestIdentity: true }))
    const downloadCall = http.getBlob.mock.calls.find((call) => call[0] === '/tasks/7/files/CURRENCY/upload')
    expect(downloadCall?.[1]).toEqual(expect.objectContaining({ useTestIdentity: true }))

    gridState.emitChange?.()
    await flushPromises()
    await editorSetupState(wrapper).saveDraft()
    await flushPromises()

    const saveCall = http.put.mock.calls.find((call) => call[0] === '/tasks/7/files/CURRENCY/upload')
    expect(saveCall?.[2]).toEqual(expect.objectContaining({
      useTestIdentity: true,
      headers: expect.objectContaining({ 'Content-Type': 'application/octet-stream' })
    }))
  })
})
