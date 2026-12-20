/**
 * Task B：独立 Excel 编辑页（`/excel-editor?taskId=<id>&defCode=<code>`）。
 *
 * 加载链：Task → 已选 task_items → 定义/字段 → UPLOAD 文件 → SpreadGrid.loadFromXlsx；
 * 初次 UPLOAD 404 时下载模板并载入为 draft+dirty。
 * 读写只走 UPLOAD 专用路径 `/tasks/{id}/files/{defCode}/upload`，模板草稿创建走
 * `/tasks/{id}/files/upload`；不得调用 EXPORT 优先的旧 `downloadFile/saveFile`。
 * 切页顺序：validateLocal → toXlsxBlob → 保存（draft POST 创建 / ready PUT）成功才更新活动 defCode / 清 dirty。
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

const excelApi = vi.hoisted(() => ({downloadBlob: vi.fn()}))

vi.mock('@/utils/excel', async (importOriginal) => ({
  ...(await importOriginal<object>()) as object,
  downloadBlob: excelApi.downloadBlob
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
  templateErrors: {} as Record<string, unknown>,
  templateGates: {} as Record<string, Promise<void>>,
  taskErrors: {} as Record<string, unknown>,
  saveError: null as unknown,
  saveGate: null as Promise<void> | null,
  taskGate: null as Promise<unknown> | null,
  uploadPostError: null as unknown,
  uploadPostGate: null as Promise<void> | null,
  uploadedReadPayloads: {} as Record<string, string>,
  uploadPostCalls: [] as Array<{
    url: string; file: File; defCodes: string[]; config: unknown
  }>,
  taskReviewStatus: null as string | null,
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

function buttonByText(wrapper: VueWrapper, text: string) {
  const button = wrapper.findAll('button').find((item) => item.text().includes(text))
  expect(button, `页面上应存在「${text}」按钮`).toBeDefined()
  return button!
}

async function chooseUploadFile(wrapper: VueWrapper, file: File): Promise<void> {
  const input = wrapper.find('input[type="file"]')
  expect(input.exists(), '页面上应存在上传输入').toBe(true)
  Object.defineProperty(input.element, 'files', {value: [file], configurable: true})
  await input.trigger('change')
  await flushPromises()
}

async function runLeaveGuard(): Promise<unknown> {
  const guard = routerMock.guards.at(-1)
  expect(guard, '应注册 onBeforeRouteLeave 守卫').toBeDefined()
  return await guard!()
}

function setTaskReviewStatus(wrapper: VueWrapper, status: string | null): void {
  const state = (wrapper.vm as unknown as {
    $: {setupState: {task: {reviewStatus?: string | null}}}
  }).$.setupState
  state.task.reviewStatus = status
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
  control.templateErrors = {}
  control.templateGates = {}
  control.taskErrors = {}
  control.saveError = null
  control.saveGate = null
  control.taskGate = null
  control.uploadPostError = null
  control.uploadPostGate = null
  control.uploadedReadPayloads = {}
  control.uploadPostCalls = []
  control.taskReviewStatus = null
  control.saved = []
  excelApi.downloadBlob.mockReset()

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
      return control.taskReviewStatus === null
          ? task(id)
          : {...task(id), reviewStatus: control.taskReviewStatus}
    }
    if (url === '/definitions') {
      gridState.sequence.push('listDefinitions')
      return [CURRENCY_DEF, COUNTRY_DEF, EXTRA_DEF]
    }
    throw new Error(`unexpected GET ${url}`)
  })
  http.getBlob.mockImplementation(async (url: string) => {
    const templateMatch = /^\/definitions\/([^/]+)\/template$/.exec(url)
    if (templateMatch) {
      const templateCode = decodeURIComponent(templateMatch[1]!)
      gridState.sequence.push(`downloadTemplate:${templateCode}`)
      if (control.templateGates[templateCode] !== undefined) {
        await control.templateGates[templateCode]
      }
      if (control.templateErrors[templateCode] !== undefined) {
        throw control.templateErrors[templateCode]
      }
      return new Blob([`${templateCode}-template`])
    }
    const code = uploadCodeFromUrl(url)
    if (code) {
      gridState.sequence.push(`downloadUploadFile:${code}`)
      const gate = control.downloadGates[code]
      const uploadError = control.uploadErrors[code]
      const missing = control.missingUploads.has(code)
      const payload = control.uploadedReadPayloads[code] ?? `${code}-bytes`
      if (gate !== undefined) {
        await gate
      }
      if (uploadError !== undefined) {
        throw uploadError
      }
      if (missing) {
        throw new ApiError('UPLOAD missing', 404, 'NOT_FOUND', {})
      }
      return new Blob([payload])
    }
    gridState.sequence.push(`unexpectedGetBlob:${url}`)
    throw new Error(`unexpected GET blob ${url}`)
  })
  http.upload.mockImplementation(async (url: string, form: FormData, config: unknown) => {
    const file = form.get('file') as File
    const defCodes = form.getAll('defCodes').map((value) => String(value))
    gridState.sequence.push(`uploadFile:${defCodes.join(',')}`)
    control.uploadPostCalls.push({url, file, defCodes, config})
    if (control.uploadPostGate !== null) {
      await control.uploadPostGate
    }
    if (control.uploadPostError !== null) {
      throw control.uploadPostError
    }
    return {
      defCode: defCodes[0],
      fileName: file.name,
      matchedFiles: defCodes.map((defCode) => ({defCode, fileName: file.name})),
      unmatchedFiles: [],
      count: defCodes.length
    }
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

describe('ExcelEditorView · 缺 UPLOAD 加载模板草稿与保存创建', () => {
  it('初次 UPLOAD 404 自动下载模板并载入为 draft+dirty，不创建服务端文件也不走 EXPORT', async () => {
    control.missingUploads.add('CURRENCY')
    const wrapper = await mountEditor()

    expect(gridState.sequence.slice(0, 5)).toEqual([
      'getTask:7',
      'listDefinitions',
      'downloadUploadFile:CURRENCY',
      'downloadTemplate:CURRENCY',
      'loadFromXlsx:CURRENCY'
    ])
    expect(gridState.loaded.CURRENCY).toBe('CURRENCY-template')
    expect(wrapper.text()).toContain('已载入模板，保存后生成文件')
    expect(wrapper.find('.spread-stub').exists()).toBe(true)
    expect(gridReadOnly(wrapper)).toBe('false')
    expect(dispatchBeforeUnload().defaultPrevented).toBe(true)
    expect(buttonByText(wrapper, '保存草稿').attributes('disabled')).toBeUndefined()
    expect(http.upload).not.toHaveBeenCalled()
    expect(http.put).not.toHaveBeenCalled()
    expect(http.getBlob.mock.calls.map((call) => String(call[0]))).toEqual([
      '/tasks/7/files/CURRENCY/upload',
      '/definitions/CURRENCY/template'
    ])
    expect(http.getBlob.mock.calls[1]?.[1]).toEqual(expect.objectContaining({useTestIdentity: true}))
  })

  it('空白模板可保存：draft 用 POST 和 `${defCode}.xlsx` 创建 UPLOAD，成功转 ready；之后只能 PUT', async () => {
    control.missingUploads.add('CURRENCY')
    const wrapper = await mountEditor()

    await buttonByText(wrapper, '保存草稿').trigger('click')
    await flushPromises()
    await flushPromises()

    expect(http.upload).toHaveBeenCalledTimes(1)
    expect(http.put).not.toHaveBeenCalled()
    const post = control.uploadPostCalls[0]!
    expect(post.url).toBe('/tasks/7/files/upload')
    expect(post.defCodes).toEqual(['CURRENCY'])
    expect(post.file.name).toBe('CURRENCY.xlsx')
    expect(await post.file.text()).toBe('CURRENCY-template')
    expect(post.config).toEqual(expect.objectContaining({useTestIdentity: true}))
    expect(dispatchBeforeUnload().defaultPrevented).toBe(false)
    expect(wrapper.text()).not.toContain('已载入模板，保存后生成文件')
    expect(buttonByText(wrapper, '保存草稿').attributes('disabled')).toBeDefined()

    gridState.loaded.CURRENCY = 'EDITED-AFTER-READY'
    gridState.emitChange?.()
    await flushPromises()
    await buttonByText(wrapper, '保存草稿').trigger('click')
    await flushPromises()
    await flushPromises()

    expect(http.upload).toHaveBeenCalledTimes(1)
    expect(http.put).toHaveBeenCalledTimes(1)
    expect(control.saved[0]?.code).toBe('CURRENCY')
    expect(savedText(0)).toBe('EDITED-AFTER-READY')
  })

  it('draft POST 成功但保存期间内容变化：仍转 ready 并保留 dirty，下一次保存走 PUT', async () => {
    control.missingUploads.add('CURRENCY')
    const wrapper = await mountEditor()
    let releasePost!: () => void
    control.uploadPostGate = new Promise<void>((resolve) => {
      releasePost = resolve
    })

    await buttonByText(wrapper, '保存草稿').trigger('click')
    await flushPromises()
    expect(http.upload).toHaveBeenCalledTimes(1)
    expect(http.put).not.toHaveBeenCalled()

    gridState.loaded.CURRENCY = 'EDITED-DURING-POST'
    gridState.emitChange?.()
    await flushPromises()
    releasePost()
    await flushPromises()
    await flushPromises()

    expect(http.upload).toHaveBeenCalledTimes(1)
    expect(http.put).not.toHaveBeenCalled()
    expect(dispatchBeforeUnload().defaultPrevented).toBe(true)
    expect(wrapper.text()).not.toContain('已载入模板，保存后生成文件')
    expect(buttonByText(wrapper, '保存草稿').attributes('disabled')).toBeUndefined()

    control.uploadPostGate = null
    await buttonByText(wrapper, '保存草稿').trigger('click')
    await flushPromises()
    await flushPromises()

    expect(http.upload).toHaveBeenCalledTimes(1)
    expect(http.put).toHaveBeenCalledTimes(1)
    expect(savedText(0)).toBe('EDITED-DURING-POST')
  })

  it('模板下载失败进入可重试 error，不创建空文件、不伪保存、不触发 EXPORT', async () => {
    control.missingUploads.add('CURRENCY')
    control.templateErrors.CURRENCY = new ApiError('template failed', 500, 'INTERNAL', {})
    const wrapper = await mountEditor()

    expect(wrapper.text()).toContain('模板未能加载')
    expect(wrapper.find('.spread-stub').exists()).toBe(false)
    expect(buttonByText(wrapper, '保存草稿').attributes('disabled')).toBeDefined()
    expect(dispatchBeforeUnload().defaultPrevented).toBe(false)
    expect(http.upload).not.toHaveBeenCalled()
    expect(http.put).not.toHaveBeenCalled()
    expect(http.getBlob.mock.calls.map((call) => String(call[0]))).toEqual([
      '/tasks/7/files/CURRENCY/upload',
      '/definitions/CURRENCY/template'
    ])
    expect(gridState.loadCalls).toEqual([])

    delete control.templateErrors.CURRENCY
    await buttonByText(wrapper, '重试加载').trigger('click')
    await flushPromises()
    await flushPromises()

    expect(gridState.loaded.CURRENCY).toBe('CURRENCY-template')
    expect(wrapper.text()).toContain('已载入模板，保存后生成文件')
    expect(dispatchBeforeUnload().defaultPrevented).toBe(true)
  })

  it('模板解析失败进入 error 且不调用 rebind；重试成功后才成为 draft', async () => {
    control.missingUploads.add('CURRENCY')
    gridState.loadError = new Error('bad template')
    const wrapper = await mountEditor()

    expect(gridState.rebindCalls).toEqual([])
    expect(wrapper.text()).toContain('模板未能加载')
    expect(wrapper.find('.spread-stub').exists()).toBe(false)
    expect(dispatchBeforeUnload().defaultPrevented).toBe(false)
    expect(http.upload).not.toHaveBeenCalled()
    expect(http.put).not.toHaveBeenCalled()

    gridState.loadError = null
    await buttonByText(wrapper, '重试加载').trigger('click')
    await flushPromises()
    await flushPromises()

    expect(gridState.rebindCalls).toEqual(['CURRENCY'])
    expect(wrapper.text()).toContain('已载入模板，保存后生成文件')
    expect(dispatchBeforeUnload().defaultPrevented).toBe(true)
  })

  it('模板迟到跨 def：切到 COUNTRY 后旧 CURRENCY 模板回包不写入', async () => {
    control.missingUploads.add('CURRENCY')
    let releaseTemplate!: () => void
    control.templateGates.CURRENCY = new Promise<void>((resolve) => {
      releaseTemplate = resolve
    })
    const wrapper = await mountEditor()
    expect(gridState.sequence).toContain('downloadTemplate:CURRENCY')

    routeHolder.route.query.defCode = 'COUNTRY'
    await flushPromises()
    await flushPromises()
    releaseTemplate()
    await flushPromises()
    await flushPromises()

    expect(activeGridCode(wrapper)).toBe('COUNTRY')
    expect(gridState.loaded.COUNTRY).toBe('COUNTRY-bytes')
    expect(gridState.loaded.CURRENCY).toBeUndefined()
    expect(wrapper.text()).not.toContain('已载入模板')
  })

  it('模板迟到跨任务：切到任务 8 后旧任务模板回包不覆盖新任务内容', async () => {
    control.missingUploads.add('CURRENCY')
    let releaseTemplate!: () => void
    control.templateGates.CURRENCY = new Promise<void>((resolve) => {
      releaseTemplate = resolve
    })
    const wrapper = await mountEditor()
    expect(gridState.sequence).toContain('downloadTemplate:CURRENCY')

    control.missingUploads.delete('CURRENCY')
    routeHolder.route.query.taskId = '8'
    await flushPromises()
    await flushPromises()
    await flushPromises()
    expect(gridState.loaded.CURRENCY).toBe('CURRENCY-bytes')

    releaseTemplate()
    await flushPromises()
    await flushPromises()

    expect(gridState.loaded.CURRENCY).toBe('CURRENCY-bytes')
    expect(dispatchBeforeUnload().defaultPrevented).toBe(false)
    expect(wrapper.text()).not.toContain('已载入模板')
  })

  it('draft 切页自动保存走 POST；失败停留原项并保留 draft+dirty，重试成功后才切换', async () => {
    control.missingUploads.add('CURRENCY')
    const wrapper = await mountEditor()
    control.uploadPostError = new Error('post failed')

    await wrapper.get('[role="tab"][data-def-code="COUNTRY"]').trigger('click')
    await flushPromises()
    await flushPromises()

    expect(http.upload).toHaveBeenCalledTimes(1)
    expect(control.uploadPostCalls[0]?.defCodes).toEqual(['CURRENCY'])
    expect(http.put).not.toHaveBeenCalled()
    expect(activeGridCode(wrapper)).toBe('CURRENCY')
    expect(wrapper.text()).toContain('已载入模板，保存后生成文件')
    expect(dispatchBeforeUnload().defaultPrevented).toBe(true)

    control.uploadPostError = null
    await wrapper.get('[role="tab"][data-def-code="COUNTRY"]').trigger('click')
    await flushPromises()
    await flushPromises()
    await flushPromises()

    expect(http.upload).toHaveBeenCalledTimes(2)
    expect(http.put).not.toHaveBeenCalled()
    expect(activeGridCode(wrapper)).toBe('COUNTRY')
  })

  it('draft 离页自动保存走 POST；失败中止导航并保留 dirty，重试成功后才放行', async () => {
    control.missingUploads.add('CURRENCY')
    await mountEditor()
    control.uploadPostError = new Error('post failed')

    expect(await runLeaveGuard()).toBe(false)
    await flushPromises()
    expect(http.upload).toHaveBeenCalledTimes(1)
    expect(http.put).not.toHaveBeenCalled()
    expect(dispatchBeforeUnload().defaultPrevented).toBe(true)

    control.uploadPostError = null
    expect(await runLeaveGuard()).toBe(true)
    await flushPromises()
    expect(http.upload).toHaveBeenCalledTimes(2)
    expect(http.put).not.toHaveBeenCalled()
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

function editorSetupState(wrapper: VueWrapper): {
  saveDraft: () => Promise<void>
  uploadLocalFile: (file: File) => Promise<void>
} {
  return (wrapper.vm as unknown as {
    $: {setupState: {saveDraft: () => Promise<void>; uploadLocalFile: (file: File) => Promise<void>}}
  }).$.setupState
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

describe('ExcelEditorView · 下载模板按钮', () => {
  it('只下载当前配置模板并复用 downloadBlob/xlsxFileName，不改 grid/dirty/服务端文件', async () => {
    const wrapper = await mountEditor()
    gridState.emitChange?.()
    await flushPromises()
    gridState.sequence = []

    await buttonByText(wrapper, '下载模板').trigger('click')
    await flushPromises()

    const templateCall = http.getBlob.mock.calls.at(-1)
    expect(templateCall?.[0]).toBe('/definitions/CURRENCY/template')
    expect(templateCall?.[1]).toEqual(expect.objectContaining({useTestIdentity: true}))
    expect(excelApi.downloadBlob).toHaveBeenCalledTimes(1)
    expect(excelApi.downloadBlob.mock.calls[0]?.[1]).toBe('CURRENCY_币种.xlsx')
    expect(await (excelApi.downloadBlob.mock.calls[0]?.[0] as Blob).text()).toBe('CURRENCY-template')
    expect(gridState.sequence).toEqual(['downloadTemplate:CURRENCY'])
    expect(gridState.loadCalls).toEqual(['CURRENCY:1'])
    expect(gridState.rebindCalls).toEqual(['CURRENCY'])
    expect(gridState.loaded.CURRENCY).toBe('CURRENCY-bytes')
    expect(dispatchBeforeUnload().defaultPrevented).toBe(true)
    expect(http.upload).not.toHaveBeenCalled()
    expect(http.put).not.toHaveBeenCalled()
  })

  it('保存在途时禁用下载模板按钮', async () => {
    const wrapper = await mountEditor()
    gridState.emitChange?.()
    await flushPromises()
    let releaseSave!: () => void
    control.saveGate = new Promise<void>((resolve) => {
      releaseSave = resolve
    })
    await buttonByText(wrapper, '保存草稿').trigger('click')
    await flushPromises()
    expect(buttonByText(wrapper, '下载模板').attributes('disabled')).toBeDefined()
    releaseSave()
    await flushPromises()
    await flushPromises()
  })
})

describe('ExcelEditorView · 本地上传与专用权威回读', () => {
  async function runUploadWithDelayedReadFailure(
      wrapper: VueWrapper,
      applyFailure: () => void
  ): Promise<void> {
    let releasePost!: () => void
    control.uploadPostGate = new Promise<void>((resolve) => {
      releasePost = resolve
    })
    void chooseUploadFile(wrapper, new File(['local-xlsx'], 'local.xlsx'))
    await flushPromises()
    expect(http.upload).toHaveBeenCalledTimes(1)
    applyFailure()
    releasePost()
    await flushPromises()
    await flushPromises()
  }

  it('本地上传 xlsx：POST 使用 activeDefCode 文件名，成功后专用 GET 回读并载入服务端内容', async () => {
    const wrapper = await mountEditor()
    control.uploadedReadPayloads.CURRENCY = 'SERVER-AFTER-UPLOAD'

    await chooseUploadFile(wrapper, new File(['local-xlsx'], 'arbitrary-name.xlsx'))

    expect(control.uploadPostCalls).toHaveLength(1)
    const post = control.uploadPostCalls[0]!
    expect(post.url).toBe('/tasks/7/files/upload')
    expect(post.defCodes).toEqual(['CURRENCY'])
    expect(post.file.name).toBe('CURRENCY.xlsx')
    expect(await post.file.text()).toBe('local-xlsx')
    expect(post.config).toEqual(expect.objectContaining({useTestIdentity: true}))
    expect(http.getBlob.mock.calls.map((call) => String(call[0]))).toEqual([
      '/tasks/7/files/CURRENCY/upload',
      '/tasks/7/files/CURRENCY/upload'
    ])
    expect(gridState.loaded.CURRENCY).toBe('SERVER-AFTER-UPLOAD')
    expect(http.put).not.toHaveBeenCalled()
    expect(gridReadOnly(wrapper)).toBe('false')
    expect(dispatchBeforeUnload().defaultPrevented).toBe(false)
  })

  it('本地上传按当前 activeDefCode 包装文件名（COUNTRY 页上传任意名称 xlsx）', async () => {
    const wrapper = await mountEditor()
    await wrapper.get('[role="tab"][data-def-code="COUNTRY"]').trigger('click')
    await flushPromises()
    await flushPromises()

    await chooseUploadFile(wrapper, new File(['country-xlsx'], 'other-name.xlsx'))

    const post = control.uploadPostCalls[0]!
    expect(post.defCodes).toEqual(['COUNTRY'])
    expect(post.file.name).toBe('COUNTRY.xlsx')
    expect(await post.file.text()).toBe('country-xlsx')
  })

  it('本地上传硬拒绝 zip/非 xlsx，不发送 POST；accept 为 .xlsx', async () => {
    const wrapper = await mountEditor()
    expect(wrapper.find('input[type="file"]').attributes('accept')).toBe('.xlsx')

    await chooseUploadFile(wrapper, new File(['zip-bytes'], 'batch.zip'))
    await chooseUploadFile(wrapper, new File(['csv-bytes'], 'data.csv'))

    expect(http.upload).not.toHaveBeenCalled()
    expect(ElMessage.warning).toHaveBeenCalled()
    expect(gridState.loadCalls).toEqual(['CURRENCY:1'])
    expect(gridState.loaded.CURRENCY).toBe('CURRENCY-bytes')
  })

  it('dirty 时禁止本地上传覆盖未保存编辑，不发送 POST', async () => {
    const wrapper = await mountEditor()
    gridState.loaded.CURRENCY = 'EDITED-LOCAL'
    gridState.emitChange?.()
    await flushPromises()

    await chooseUploadFile(wrapper, new File(['new-bytes'], 'new.xlsx'))

    expect(http.upload).not.toHaveBeenCalled()
    expect(ElMessage.warning).toHaveBeenCalled()
    expect(gridState.loaded.CURRENCY).toBe('EDITED-LOCAL')
    expect(dispatchBeforeUnload().defaultPrevented).toBe(true)
  })

  it('本地上传全程单飞只读：保存/重复上传/切页/离页被阻断，完成后恢复', async () => {
    const wrapper = await mountEditor()
    let releasePost!: () => void
    control.uploadPostGate = new Promise<void>((resolve) => {
      releasePost = resolve
    })
    void chooseUploadFile(wrapper, new File(['first-bytes'], 'first.xlsx'))
    await flushPromises()

    expect(http.upload).toHaveBeenCalledTimes(1)
    expect(gridReadOnly(wrapper)).toBe('true')
    expect(buttonByText(wrapper, '保存草稿').attributes('disabled')).toBeDefined()
    expect(buttonByText(wrapper, '下载模板').attributes('disabled')).toBeDefined()
    expect(wrapper.find('input[type="file"]').attributes('disabled')).toBeDefined()
    expect(wrapper.get('[role="tab"][data-def-code="COUNTRY"]').attributes('disabled')).toBeDefined()
    expect(await runLeaveGuard()).toBe(false)
    expect(dispatchBeforeUnload().defaultPrevented).toBe(true)

    await editorSetupState(wrapper).uploadLocalFile(new File(['second-bytes'], 'second.xlsx'))
    await editorSetupState(wrapper).saveDraft()
    await flushPromises()
    expect(http.upload).toHaveBeenCalledTimes(1)
    expect(http.put).not.toHaveBeenCalled()

    releasePost()
    await flushPromises()
    await flushPromises()
    expect(http.getBlob.mock.calls.map((call) => String(call[0]))).toEqual([
      '/tasks/7/files/CURRENCY/upload',
      '/tasks/7/files/CURRENCY/upload'
    ])
    expect(gridReadOnly(wrapper)).toBe('false')
    expect(dispatchBeforeUnload().defaultPrevented).toBe(false)
  })

  it('本地上传 POST 失败保留原 ready/grid，不切普通 error 或回读错误，可再次上传', async () => {
    const wrapper = await mountEditor()
    control.uploadPostError = new Error('network timeout')

    await chooseUploadFile(wrapper, new File(['local-xlsx'], 'local.xlsx'))

    expect(http.upload).toHaveBeenCalledTimes(1)
    expect(http.put).not.toHaveBeenCalled()
    expect(wrapper.find('.spread-stub').exists()).toBe(true)
    expect(gridReadOnly(wrapper)).toBe('false')
    expect(gridState.loaded.CURRENCY).toBe('CURRENCY-bytes')
    expect(wrapper.text()).not.toContain('上传已成功，但回读失败')
    expect(wrapper.text()).not.toContain('已载入模板')
    expect(http.getBlob.mock.calls.map((call) => String(call[0]))).toEqual([
      '/tasks/7/files/CURRENCY/upload'
    ])
    expect(ElMessage.error).toHaveBeenCalled()

    control.uploadPostError = null
    control.uploadedReadPayloads.CURRENCY = 'RETRIED-SERVER-CONTENT'
    await chooseUploadFile(wrapper, new File(['retry-xlsx'], 'retry.xlsx'))
    expect(http.upload).toHaveBeenCalledTimes(2)
    expect(gridState.loaded.CURRENCY).toBe('RETRIED-SERVER-CONTENT')
  })

  it('POST 成功后回读 404：进入 uploadReadError，无模板/draft/二次 POST，仅重试读取', async () => {
    const wrapper = await mountEditor()
    await runUploadWithDelayedReadFailure(wrapper, () => {
      control.uploadErrors.CURRENCY = new ApiError('not found', 404, 'NOT_FOUND', {})
    })

    expect(wrapper.text()).toContain('上传已成功，但回读失败')
    expect(wrapper.text()).not.toContain('已载入模板')
    expect(http.upload).toHaveBeenCalledTimes(1)
    expect(http.getBlob.mock.calls.map((call) => String(call[0]))).toEqual([
      '/tasks/7/files/CURRENCY/upload',
      '/tasks/7/files/CURRENCY/upload'
    ])
    expect(http.getBlob.mock.calls.some((call) => String(call[0]).includes('/template'))).toBe(false)
    expect(gridReadOnly(wrapper)).toBe('true')
    expect(wrapper.find('.spread-stub').exists()).toBe(true)
    expect(wrapper.find('input[type="file"]').attributes('disabled')).toBeDefined()
    await editorSetupState(wrapper).uploadLocalFile(new File(['again'], 'again.xlsx'))
    await buttonByText(wrapper, '保存草稿').trigger('click')
    await flushPromises()
    expect(http.upload).toHaveBeenCalledTimes(1)
    expect(http.put).not.toHaveBeenCalled()

    control.uploadedReadPayloads.CURRENCY = 'SERVER-AFTER-RETRY'
    delete control.uploadErrors.CURRENCY
    await buttonByText(wrapper, '重试读取').trigger('click')
    await flushPromises()
    await flushPromises()

    expect(http.upload).toHaveBeenCalledTimes(1)
    expect(http.getBlob.mock.calls.map((call) => String(call[0]))).toEqual([
      '/tasks/7/files/CURRENCY/upload',
      '/tasks/7/files/CURRENCY/upload',
      '/tasks/7/files/CURRENCY/upload'
    ])
    expect(gridState.loaded.CURRENCY).toBe('SERVER-AFTER-RETRY')
    expect(wrapper.text()).not.toContain('上传已成功，但回读失败')
    expect(gridReadOnly(wrapper)).toBe('false')
  })

  it('POST 成功后回读 500：进入 uploadReadError，无模板/draft/二次 POST', async () => {
    const wrapper = await mountEditor()
    await runUploadWithDelayedReadFailure(wrapper, () => {
      control.uploadErrors.CURRENCY = new ApiError('server down', 500, 'INTERNAL', {})
    })

    expect(wrapper.text()).toContain('上传已成功，但回读失败')
    expect(wrapper.text()).not.toContain('已载入模板')
    expect(http.upload).toHaveBeenCalledTimes(1)
    expect(http.getBlob.mock.calls.some((call) => String(call[0]).includes('/template'))).toBe(false)
    expect(gridReadOnly(wrapper)).toBe('true')
    expect(wrapper.find('.spread-stub').exists()).toBe(true)

    control.uploadedReadPayloads.CURRENCY = 'SERVER-AFTER-RETRY'
    delete control.uploadErrors.CURRENCY
    await buttonByText(wrapper, '重试读取').trigger('click')
    await flushPromises()
    await flushPromises()

    expect(http.upload).toHaveBeenCalledTimes(1)
    expect(gridState.loaded.CURRENCY).toBe('SERVER-AFTER-RETRY')
    expect(wrapper.text()).not.toContain('上传已成功，但回读失败')
  })

  it('POST 成功后回读解析失败：进入 uploadReadError，无模板/draft/二次 POST，重试成功后恢复', async () => {
    const wrapper = await mountEditor()
    gridState.loadError = new Error('bad server xlsx')
    await runUploadWithDelayedReadFailure(wrapper, () => {
      // 回读 GET 成功但解析失败（不设置 HTTP 错误）
    })

    expect(wrapper.text()).toContain('上传已成功，但回读失败')
    expect(wrapper.text()).not.toContain('已载入模板')
    expect(http.upload).toHaveBeenCalledTimes(1)
    expect(http.getBlob.mock.calls.some((call) => String(call[0]).includes('/template'))).toBe(false)
    expect(gridReadOnly(wrapper)).toBe('true')
    expect(wrapper.find('.spread-stub').exists()).toBe(true)

    gridState.loadError = null
    control.uploadedReadPayloads.CURRENCY = 'SERVER-AFTER-PARSE-RETRY'
    await buttonByText(wrapper, '重试读取').trigger('click')
    await flushPromises()
    await flushPromises()

    expect(http.upload).toHaveBeenCalledTimes(1)
    expect(gridState.loaded.CURRENCY).toBe('SERVER-AFTER-PARSE-RETRY')
    expect(wrapper.text()).not.toContain('上传已成功，但回读失败')
    expect(gridReadOnly(wrapper)).toBe('false')
  })

  it('上传 POST 在途切换任务：旧任务 POST 成功不回读，不写入也不阻塞新任务', async () => {
    const wrapper = await mountEditor()
    let releasePost!: () => void
    control.uploadPostGate = new Promise<void>((resolve) => {
      releasePost = resolve
    })
    void chooseUploadFile(wrapper, new File(['stale-post'], 'stale.xlsx'))
    await flushPromises()
    expect(http.upload).toHaveBeenCalledTimes(1)

    routeHolder.route.query.taskId = '8'
    await flushPromises()
    await flushPromises()
    await flushPromises()
    expect(gridState.loaded.CURRENCY).toBe('CURRENCY-bytes')
    expect(gridReadOnly(wrapper)).toBe('false')

    releasePost()
    await flushPromises()
    await flushPromises()
    expect(gridState.loaded.CURRENCY).toBe('CURRENCY-bytes')
    const task7Gets = http.getBlob.mock.calls
        .filter((call) => String(call[0]) === '/tasks/7/files/CURRENCY/upload')
    expect(task7Gets).toHaveLength(1)
    expect(http.getBlob.mock.calls.some((call) => String(call[0]).includes('/template'))).toBe(false)
    expect(dispatchBeforeUnload().defaultPrevented).toBe(false)
  })

  it('上传成功后权威回读在途切换任务：旧回读迟到不覆盖新任务内容', async () => {
    const wrapper = await mountEditor()
    let releaseReadback!: () => void
    control.downloadGates.CURRENCY = new Promise<void>((resolve) => {
      releaseReadback = resolve
    })
    control.uploadedReadPayloads.CURRENCY = 'STALE-READBACK-CONTENT'
    void chooseUploadFile(wrapper, new File(['stale-read'], 'stale.xlsx'))
    await flushPromises()
    await flushPromises()
    expect(http.upload).toHaveBeenCalledTimes(1)
    expect(gridReadOnly(wrapper)).toBe('true')

    delete control.downloadGates.CURRENCY
    delete control.uploadedReadPayloads.CURRENCY
    routeHolder.route.query.taskId = '8'
    await flushPromises()
    await flushPromises()
    await flushPromises()
    expect(gridState.loaded.CURRENCY).toBe('CURRENCY-bytes')
    expect(gridReadOnly(wrapper)).toBe('false')

    releaseReadback()
    await flushPromises()
    await flushPromises()
    expect(gridState.loaded.CURRENCY).toBe('CURRENCY-bytes')
    expect(gridState.loadCalls.filter((call) => call === 'CURRENCY:1')).toHaveLength(2)
    expect(gridReadOnly(wrapper)).toBe('false')
  })
})

describe('ExcelEditorView · 复核锁与 REJECTED', () => {
  it('PENDING_REVIEW：grid 只读，保存/本地上传 fail-closed（含直接 handler），下载模板可用', async () => {
    control.taskReviewStatus = 'PENDING_REVIEW'
    const wrapper = await mountEditor()

    expect(gridReadOnly(wrapper)).toBe('true')
    expect(wrapper.find('input[type="file"]').attributes('disabled')).toBeDefined()
    expect(buttonByText(wrapper, '保存草稿').attributes('disabled')).toBeDefined()

    await editorSetupState(wrapper).uploadLocalFile(new File(['locked'], 'locked.xlsx'))
    expect(http.upload).not.toHaveBeenCalled()

    gridState.emitChange?.()
    await flushPromises()
    await editorSetupState(wrapper).saveDraft()
    await flushPromises()
    expect(http.upload).not.toHaveBeenCalled()
    expect(http.put).not.toHaveBeenCalled()
    expect(ElMessage.warning).toHaveBeenCalled()

    const templateButton = buttonByText(wrapper, '下载模板')
    expect(templateButton.attributes('disabled')).toBeUndefined()
    await templateButton.trigger('click')
    await flushPromises()
    expect(excelApi.downloadBlob).toHaveBeenCalledTimes(1)
    expect(http.getBlob.mock.calls.map((call) => String(call[0])).at(-1))
      .toBe('/definitions/CURRENCY/template')
  })

  it('APPROVED：grid 只读，保存与上传禁用且直接 handler 不发起 POST/PUT', async () => {
    control.taskReviewStatus = 'APPROVED'
    const wrapper = await mountEditor()

    expect(gridReadOnly(wrapper)).toBe('true')
    expect(wrapper.find('input[type="file"]').attributes('disabled')).toBeDefined()
    expect(buttonByText(wrapper, '保存草稿').attributes('disabled')).toBeDefined()
    await editorSetupState(wrapper).uploadLocalFile(new File(['locked'], 'locked.xlsx'))
    await chooseUploadFile(wrapper, new File(['locked-bytes'], 'locked.xlsx'))
    gridState.emitChange?.()
    await flushPromises()
    await editorSetupState(wrapper).saveDraft()
    await flushPromises()

    expect(http.upload).not.toHaveBeenCalled()
    expect(http.put).not.toHaveBeenCalled()
    expect(buttonByText(wrapper, '下载模板').attributes('disabled')).toBeUndefined()
  })

  it('REJECTED：恢复可编辑，保存走 PUT，本地上传 POST+回读可用', async () => {
    control.taskReviewStatus = 'REJECTED'
    const wrapper = await mountEditor()

    expect(gridReadOnly(wrapper)).toBe('false')
    gridState.loaded.CURRENCY = 'EDITED-REJECTED'
    gridState.emitChange?.()
    await flushPromises()
    await buttonByText(wrapper, '保存草稿').trigger('click')
    await flushPromises()
    await flushPromises()
    expect(http.put).toHaveBeenCalledTimes(1)
    expect(control.saved[0]?.code).toBe('CURRENCY')

    control.uploadedReadPayloads.CURRENCY = 'SERVER-VIA-UPLOAD'
    await chooseUploadFile(wrapper, new File(['rejected-xlsx'], 'rejected.xlsx'))
    expect(http.upload).toHaveBeenCalledTimes(1)
    expect(control.uploadPostCalls[0]?.file.name).toBe('CURRENCY.xlsx')
    expect(gridState.loaded.CURRENCY).toBe('SERVER-VIA-UPLOAD')
  })
})

describe('ExcelEditorView · 复核锁下 dirty draft 导航放行与解锁保留', () => {
  async function mountLockedDraft(status: string): Promise<VueWrapper> {
    control.taskReviewStatus = status
    control.missingUploads.add('CURRENCY')
    const wrapper = await mountEditor()
    expect(gridState.loaded.CURRENCY).toBe('CURRENCY-template')
    expect(wrapper.text()).toContain('已载入模板，保存后生成文件')
    expect(gridReadOnly(wrapper)).toBe('true')
    return wrapper
  }

  it('PENDING_REVIEW：dirty draft 不触发保存/不阻断离页/beforeunload；切页放行；解锁后 dirty 保留可 POST', async () => {
    const wrapper = await mountLockedDraft('PENDING_REVIEW')
    expect(dispatchBeforeUnload().defaultPrevented).toBe(false)
    expect(await runLeaveGuard()).toBe(true)
    await flushPromises()
    expect(http.upload).not.toHaveBeenCalled()
    expect(http.put).not.toHaveBeenCalled()

    await wrapper.get('[role="tab"][data-def-code="COUNTRY"]').trigger('click')
    await flushPromises()
    await flushPromises()
    expect(activeGridCode(wrapper)).toBe('COUNTRY')
    expect(http.upload).not.toHaveBeenCalled()
    expect(http.put).not.toHaveBeenCalled()

    await wrapper.get('[role="tab"][data-def-code="CURRENCY"]').trigger('click')
    await flushPromises()
    await flushPromises()
    expect(wrapper.text()).toContain('已载入模板，保存后生成文件')
    expect(dispatchBeforeUnload().defaultPrevented).toBe(false)

    setTaskReviewStatus(wrapper, 'REJECTED')
    await flushPromises()
    expect(dispatchBeforeUnload().defaultPrevented).toBe(true)
    expect(buttonByText(wrapper, '保存草稿').attributes('disabled')).toBeUndefined()
    await buttonByText(wrapper, '保存草稿').trigger('click')
    await flushPromises()
    await flushPromises()
    expect(http.upload).toHaveBeenCalledTimes(1)
    expect(control.uploadPostCalls[0]?.defCodes).toEqual(['CURRENCY'])
    expect(http.put).not.toHaveBeenCalled()
    expect(dispatchBeforeUnload().defaultPrevented).toBe(false)
  })

  it('APPROVED：dirty draft 离页放行且 beforeunload 不触发；解锁后 dirty 保留可保存', async () => {
    const wrapper = await mountLockedDraft('APPROVED')
    expect(dispatchBeforeUnload().defaultPrevented).toBe(false)
    expect(await runLeaveGuard()).toBe(true)
    await flushPromises()
    expect(http.upload).not.toHaveBeenCalled()
    expect(http.put).not.toHaveBeenCalled()

    setTaskReviewStatus(wrapper, 'REJECTED')
    await flushPromises()
    expect(dispatchBeforeUnload().defaultPrevented).toBe(true)
    expect(buttonByText(wrapper, '保存草稿').attributes('disabled')).toBeUndefined()
    await buttonByText(wrapper, '保存草稿').trigger('click')
    await flushPromises()
    await flushPromises()
    expect(http.upload).toHaveBeenCalledTimes(1)
    expect(dispatchBeforeUnload().defaultPrevented).toBe(false)
  })

  it('PENDING_REVIEW：路由 query 切到同任务另一 def 时只读放行，不触发 POST/PUT', async () => {
    const wrapper = await mountLockedDraft('PENDING_REVIEW')
    routeHolder.route.query.defCode = 'COUNTRY'
    await flushPromises()
    await flushPromises()
    await flushPromises()

    expect(activeGridCode(wrapper)).toBe('COUNTRY')
    expect(gridState.loaded.COUNTRY).toBe('COUNTRY-bytes')
    expect(http.upload).not.toHaveBeenCalled()
    expect(http.put).not.toHaveBeenCalled()
    expect(gridReadOnly(wrapper)).toBe('true')
    expect(dispatchBeforeUnload().defaultPrevented).toBe(false)
  })
})

describe('ExcelEditorView · draft POST 未知结局文案与路由 query 自动保存', () => {
  it('draft 创建 POST 失败使用结果未确认文案并保留 draft+dirty，可重试', async () => {
    control.missingUploads.add('CURRENCY')
    const wrapper = await mountEditor()
    control.uploadPostError = new Error('network timeout')

    await buttonByText(wrapper, '保存草稿').trigger('click')
    await flushPromises()
    await flushPromises()

    expect(http.upload).toHaveBeenCalledTimes(1)
    expect(http.put).not.toHaveBeenCalled()
    expect(wrapper.text()).toContain('已载入模板，保存后生成文件')
    expect(dispatchBeforeUnload().defaultPrevented).toBe(true)
    expect(ElMessage.error).toHaveBeenCalledWith(expect.stringContaining('结果未确认'))
    expect(ElMessage.error).not.toHaveBeenCalledWith(expect.stringContaining('未能保存'))

    control.uploadPostError = null
    await buttonByText(wrapper, '保存草稿').trigger('click')
    await flushPromises()
    await flushPromises()
    expect(http.upload).toHaveBeenCalledTimes(2)
    expect(http.put).not.toHaveBeenCalled()
    expect(wrapper.text()).not.toContain('已载入模板，保存后生成文件')
    expect(dispatchBeforeUnload().defaultPrevented).toBe(false)
  })

  it('路由 query 切到同任务另一 def：dirty draft 先自动 POST 创建，再加载新 def', async () => {
    control.missingUploads.add('CURRENCY')
    const wrapper = await mountEditor()
    expect(wrapper.text()).toContain('已载入模板，保存后生成文件')

    routeHolder.route.query.defCode = 'COUNTRY'
    await flushPromises()
    await flushPromises()
    await flushPromises()

    expect(http.upload).toHaveBeenCalledTimes(1)
    expect(http.put).not.toHaveBeenCalled()
    const post = control.uploadPostCalls[0]!
    expect(post.url).toBe('/tasks/7/files/upload')
    expect(post.defCodes).toEqual(['CURRENCY'])
    expect(post.file.name).toBe('CURRENCY.xlsx')
    expect(activeGridCode(wrapper)).toBe('COUNTRY')
    expect(gridState.loaded.COUNTRY).toBe('COUNTRY-bytes')
    expect(dispatchBeforeUnload().defaultPrevented).toBe(false)
  })

  it('路由 query 切到新任务：dirty draft 先自动 POST 创建旧任务 UPLOAD，再加载新任务', async () => {
    control.missingUploads.add('CURRENCY')
    const wrapper = await mountEditor()
    expect(wrapper.text()).toContain('已载入模板，保存后生成文件')

    control.missingUploads.delete('CURRENCY')
    routeHolder.route.query.taskId = '8'
    await flushPromises()
    await flushPromises()
    await flushPromises()

    expect(http.upload).toHaveBeenCalledTimes(1)
    expect(http.put).not.toHaveBeenCalled()
    const post = control.uploadPostCalls[0]!
    expect(post.url).toBe('/tasks/7/files/upload')
    expect(post.defCodes).toEqual(['CURRENCY'])
    expect(post.file.name).toBe('CURRENCY.xlsx')
    expect(http.get.mock.calls.map((call) => String(call[0]))).toContain('/tasks/8')
    expect(http.getBlob.mock.calls.map((call) => String(call[0])))
      .toContain('/tasks/8/files/CURRENCY/upload')
    expect(activeGridCode(wrapper)).toBe('CURRENCY')
    expect(gridState.loaded.CURRENCY).toBe('CURRENCY-bytes')
    expect(dispatchBeforeUnload().defaultPrevented).toBe(false)
  })
})

describe('ExcelEditorView · 同任务跨页签保留专用回读错误', () => {
  async function uploadAndFailReadback404(wrapper: VueWrapper): Promise<void> {
    let releasePost!: () => void
    control.uploadPostGate = new Promise<void>((resolve) => {
      releasePost = resolve
    })
    void chooseUploadFile(wrapper, new File(['local-xlsx'], 'local.xlsx'))
    await flushPromises()
    expect(http.upload).toHaveBeenCalledTimes(1)
    control.uploadErrors.CURRENCY = new ApiError('not found', 404, 'NOT_FOUND', {})
    releasePost()
    await flushPromises()
    await flushPromises()
    expect(wrapper.text()).toContain('上传已成功，但回读失败')
    expect(gridReadOnly(wrapper)).toBe('true')
  }

  it('POST 后回读 404 → 切 COUNTRY → 切回 CURRENCY 仍 404：保留专用错误且无模板/draft/dirty/新 POST，GET 成功才恢复 ready', async () => {
    const wrapper = await mountEditor()
    await uploadAndFailReadback404(wrapper)
    const getCountBeforeSwitch = http.getBlob.mock.calls.length

    await wrapper.get('[role="tab"][data-def-code="COUNTRY"]').trigger('click')
    await flushPromises()
    await flushPromises()
    expect(activeGridCode(wrapper)).toBe('COUNTRY')
    expect(gridState.loaded.COUNTRY).toBe('COUNTRY-bytes')

    await wrapper.get('[role="tab"][data-def-code="CURRENCY"]').trigger('click')
    await flushPromises()
    await flushPromises()
    await flushPromises()

    expect(activeGridCode(wrapper)).toBe('CURRENCY')
    expect(wrapper.text()).toContain('上传已成功，但回读失败')
    expect(wrapper.text()).not.toContain('已载入模板')
    expect(http.getBlob.mock.calls.slice(getCountBeforeSwitch).some((call) =>
      String(call[0]).includes('/template'))).toBe(false)
    expect(http.upload).toHaveBeenCalledTimes(1)
    expect(dispatchBeforeUnload().defaultPrevented).toBe(false)
    expect(gridReadOnly(wrapper)).toBe('true')
    expect(wrapper.find('.spread-stub').exists()).toBe(true)
    expect(buttonByText(wrapper, '保存草稿').attributes('disabled')).toBeDefined()
    expect(wrapper.find('input[type="file"]').attributes('disabled')).toBeDefined()

    control.uploadedReadPayloads.CURRENCY = 'SERVER-AFTER-RETURN-RETRY'
    delete control.uploadErrors.CURRENCY
    await buttonByText(wrapper, '重试读取').trigger('click')
    await flushPromises()
    await flushPromises()

    expect(http.upload).toHaveBeenCalledTimes(1)
    expect(http.getBlob.mock.calls.some((call) => String(call[0]).includes('/template'))).toBe(false)
    expect(wrapper.text()).not.toContain('上传已成功，但回读失败')
    expect(gridState.loaded.CURRENCY).toBe('SERVER-AFTER-RETURN-RETRY')
    expect(gridReadOnly(wrapper)).toBe('false')
    expect(dispatchBeforeUnload().defaultPrevented).toBe(false)
  })

  it('POST 后回读 404 → 切 COUNTRY → 切回 CURRENCY 返回 500：仍为专用错误，无模板/draft/dirty/新 POST', async () => {
    const wrapper = await mountEditor()
    await uploadAndFailReadback404(wrapper)

    await wrapper.get('[role="tab"][data-def-code="COUNTRY"]').trigger('click')
    await flushPromises()
    await flushPromises()
    control.uploadErrors.CURRENCY = new ApiError('server down', 500, 'INTERNAL', {})

    await wrapper.get('[role="tab"][data-def-code="CURRENCY"]').trigger('click')
    await flushPromises()
    await flushPromises()
    await flushPromises()

    expect(activeGridCode(wrapper)).toBe('CURRENCY')
    expect(wrapper.text()).toContain('上传已成功，但回读失败')
    expect(wrapper.text()).not.toContain('已载入模板')
    expect(wrapper.text()).not.toContain('UPLOAD 文件读取失败')
    expect(http.getBlob.mock.calls.some((call) => String(call[0]).includes('/template'))).toBe(false)
    expect(http.upload).toHaveBeenCalledTimes(1)
    expect(dispatchBeforeUnload().defaultPrevented).toBe(false)
    expect(gridReadOnly(wrapper)).toBe('true')
    expect(wrapper.find('.spread-stub').exists()).toBe(true)
  })

  it('POST 后回读 404 → 切 COUNTRY → 切回 CURRENCY 解析失败：仍为专用错误，无模板/draft/dirty/新 POST', async () => {
    const wrapper = await mountEditor()
    await uploadAndFailReadback404(wrapper)

    await wrapper.get('[role="tab"][data-def-code="COUNTRY"]').trigger('click')
    await flushPromises()
    await flushPromises()
    delete control.uploadErrors.CURRENCY
    gridState.loadError = new Error('bad xlsx after return')

    await wrapper.get('[role="tab"][data-def-code="CURRENCY"]').trigger('click')
    await flushPromises()
    await flushPromises()
    await flushPromises()

    expect(activeGridCode(wrapper)).toBe('CURRENCY')
    expect(wrapper.text()).toContain('上传已成功，但回读失败')
    expect(wrapper.text()).not.toContain('已载入模板')
    expect(wrapper.text()).not.toContain('编辑区未能加载')
    expect(http.getBlob.mock.calls.some((call) => String(call[0]).includes('/template'))).toBe(false)
    expect(http.upload).toHaveBeenCalledTimes(1)
    expect(dispatchBeforeUnload().defaultPrevented).toBe(false)
    expect(gridReadOnly(wrapper)).toBe('true')
    expect(wrapper.find('.spread-stub').exists()).toBe(true)
  })
})
