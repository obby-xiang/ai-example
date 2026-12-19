/**
 * 批次1 阻断修复：#1 选择保存的串行链必须固定 task+代次+编码快照；
 * 写前复检代次，不能把新任务/后续编辑写成旧任务；已写入不得回报"未保存"。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, shallowMount } from '@vue/test-utils'
import type { VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { defineComponent, h } from 'vue'
import ExportWizardView from '@/views/ExportWizardView.vue'
import { getPageHandler, useWorkspaceStore } from '@/stores/workspace'
import { resetAiIdentityCache, writeAiIdentity } from '@/utils/ai-identity'
import { loadWizardDraft, isWizardDraftSaved } from '@/utils/wizard-drafts'

const routeHolder = vi.hoisted(() => ({ route: null as unknown as { query: { taskId: string } } }))
const api = vi.hoisted(() => ({
  getTask: vi.fn(),
  getFiles: vi.fn(),
  selectDefs: vi.fn(),
  goToStep: vi.fn(),
  downloadFile: vi.fn(),
  listJobs: vi.fn(),
  getIssues: vi.fn(),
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
  const { defineComponent: define } = await import('vue')
  return { default: define({ name: 'SpreadGrid', setup: () => () => null }) }
})
vi.mock('@/components/JobProgress.vue', async () => {
  const { defineComponent: define } = await import('vue')
  return { default: define({ name: 'JobProgress', setup: () => () => null }) }
})
vi.mock('@/api/tasks', () => ({ tasksApi: api }))
vi.mock('@/api/jobs', () => ({ jobsApi: { listJobs: api.listJobs, getIssues: api.getIssues } }))
vi.mock('@/api/definitions', () => ({ definitionsApi: { listDefinitions: api.listDefinitions } }))
vi.mock('@/api/http', async (importOriginal) => ({
  ...(await importOriginal<object>()) as object,
  saveBlob: api.saveBlob
}))
vi.mock('@/utils/excel', async (importOriginal) => ({
  ...(await importOriginal<object>()) as object,
  downloadBlob: api.downloadBlob
}))

const DEFS = [
  {code: 'DEF_A', name: '配置 A', level: 'GLOBAL', fields: []},
  {code: 'DEF_B', name: '配置 B', level: 'GLOBAL', fields: []},
  {code: 'DEF_C', name: '配置 C', level: 'GLOBAL', fields: []}
]

function task(id: string, items: string[]) {
  return {
    id,
    type: 'EXPORT',
    title: `任务 ${id}`,
    status: 'ACTIVE',
    currentStep: 'SELECT_DEFS',
    items: items.map((defCode) => ({defCode})),
    settingsJson: null
  }
}

const mounted: VueWrapper[] = []

async function mountWizard(): Promise<VueWrapper> {
  const pinia = createPinia()
  setActivePinia(pinia)
  const wrapper = shallowMount(ExportWizardView, {
    attachTo: document.body,
    global: {
      plugins: [pinia],
      stubs: {
        TaskWizard: defineComponent({
          name: 'TaskWizard',
          emits: ['next', 'prev', 'step-click'],
          setup: (_props, {slots}) => () => h('div', slots.default?.())
        }),
        DefSelector: defineComponent({
          name: 'DefSelector',
          props: {
            defs: {type: Array, default: () => []},
            modelValue: {type: Array, default: () => []},
            loading: {type: Boolean, default: false},
            disabled: {type: Boolean, default: false},
            showMeta: {type: Boolean, default: true},
            showIndex: {type: Boolean, default: false}
          },
          emits: ['update:modelValue'],
          setup: () => () => h('div', {class: 'def-selector-stub'})
        })
      }
    }
  })
  mounted.push(wrapper)
  await flushPromises()
  return wrapper
}

function deferred<T>(): { promise: Promise<T>; resolve: (value: T) => void } {
  let resolve!: (value: T) => void
  const promise = new Promise<T>((done) => {
    resolve = done
  })
  return {promise, resolve}
}

function selectSelection(wrapper: VueWrapper, codes: string[]): void {
  wrapper.findComponent({name: 'DefSelector'}).vm.$emit('update:modelValue', codes)
}

beforeEach(() => {
  setActivePinia(createPinia())
  routeHolder.route.query.taskId = '7'
  vi.resetAllMocks()
  api.getTask.mockImplementation((id: string) => Promise.resolve(task(String(id), ['DEF_A'])))
  api.getFiles.mockResolvedValue([])
  api.selectDefs.mockResolvedValue({})
  api.goToStep.mockResolvedValue(task('7', ['DEF_A']))
  api.downloadFile.mockResolvedValue(new Blob(['x']))
  api.listJobs.mockResolvedValue([])
  api.getIssues.mockResolvedValue({content: []})
  api.listDefinitions.mockResolvedValue(DEFS)
})

afterEach(() => {
  while (mounted.length > 0) {
    mounted.pop()?.unmount()
  }
  document.body.innerHTML = ''
  vi.useRealTimers()
})

describe('#1 选择保存串行链', () => {
  it('排队期间切换任务：旧任务的新快照不再发送，也不写到新任务', async () => {
    await mountWizard()
    vi.useFakeTimers()
    const firstSave = deferred<unknown>()
    api.selectDefs.mockImplementationOnce(() => firstSave.promise)

    // 用户改 B → 防抖保存开始，固定 task7+B
    selectSelection(wrapperFor(), ['DEF_B'])
    await vi.advanceTimersByTimeAsync(600)
    await flushPromises()
    expect(api.selectDefs).toHaveBeenCalledWith('7', ['DEF_B'])

    // 再改 C → 只排队，尚未发送
    selectSelection(wrapperFor(), ['DEF_C'])
    await vi.advanceTimersByTimeAsync(600)
    await flushPromises()
    expect(api.selectDefs).toHaveBeenCalledTimes(1)

    // 切任务到 8；排队中的 task7+C 必须被代次复检拦下
    routeHolder.route.query.taskId = '8'
    await flushPromises()

    firstSave.resolve({})
    await flushPromises()

    expect(api.selectDefs).toHaveBeenCalledTimes(1)
    expect(api.selectDefs).not.toHaveBeenCalledWith('7', ['DEF_C'])
    expect(api.selectDefs).not.toHaveBeenCalledWith('8', expect.anything())
  })

  it('写入成功但任务详情刷新失败：回报已保存，不谎称未写入', async () => {
    await mountWizard()
    api.getTask.mockImplementation((id: string) => id === '7'
      ? Promise.reject(new Error('refresh down'))
      : Promise.resolve(task(String(id), ['DEF_A'])))

    const reply = await getPageHandler('export.selectDefs')?.({defCodes: ['DEF_B'], mode: 'REPLACE'})

    expect(api.selectDefs).toHaveBeenCalledWith('7', ['DEF_B'])
    expect(typeof reply).toBe('string')
    expect(String(reply)).toContain('已选择配置项')
    expect(String(reply)).not.toContain('未保存')
    expect(String(reply)).not.toContain('未完成落库')
  })

  it('AI 选 B 与用户随后改 C 交错：B 固定保存，回报区分已保存 B 与未保存 C', async () => {
    const wrapper = await mountWizard()
    vi.useFakeTimers()
    const aiSave = deferred<unknown>()
    api.selectDefs.mockImplementationOnce(() => aiSave.promise)

    const pending = Promise.resolve(getPageHandler('export.selectDefs')?.({
      defCodes: ['DEF_B'],
      mode: 'REPLACE'
    }))
    await flushPromises()
    expect(api.selectDefs).toHaveBeenCalledWith('7', ['DEF_B'])

    // AI 保存仍在途，用户改为 C
    selectSelection(wrapper, ['DEF_C'])
    await flushPromises()
    expect(useWorkspaceStore().selectedDefs).toEqual(['DEF_C'])

    aiSave.resolve({})
    const reply = await pending
    expect(String(reply)).toContain('已保存配置项：DEF_B')
    expect(String(reply)).toContain('用户又改为：DEF_C')
    expect(String(reply)).toContain('尚未保存')
    expect(useWorkspaceStore().selectedDefs).toEqual(['DEF_C'])

    // 用户 C 的防抖保存在 AI B 之后串行落库
    await vi.advanceTimersByTimeAsync(600)
    await flushPromises()
    expect(api.selectDefs.mock.calls.map((call) => call[1])).toEqual([['DEF_B'], ['DEF_C']])
  })
})

function wrapperFor(): VueWrapper {
  return mounted[mounted.length - 1] as VueWrapper
}

function installDraftIdentity(): void {
  sessionStorage.clear()
  resetAiIdentityCache()
  writeAiIdentity({tenantId: 7, userId: 71})
}

function selectedModelValue(wrapper: VueWrapper): unknown {
  return wrapper.findComponent({name: 'DefSelector'}).props('modelValue')
}

describe('#4 选择 pending 镜像（500ms 防抖 / 在途请求期刷新）', () => {
  it('500ms 防抖窗口内刷新：未保存的选择从镜像恢复', async () => {
    installDraftIdentity()
    const first = await mountWizard()
    expect(selectedModelValue(first)).toEqual(['DEF_A'])

    selectSelection(first, ['DEF_A', 'DEF_B'])
    await flushPromises()
    expect(api.selectDefs).not.toHaveBeenCalled()

    first.unmount()
    const refreshed = await mountWizard()
    expect(api.selectDefs).not.toHaveBeenCalled()
    expect(selectedModelValue(refreshed)).toEqual(['DEF_A', 'DEF_B'])
  })

  it('保存请求在途期间刷新：仍恢复最新未确认选择', async () => {
    installDraftIdentity()
    const first = await mountWizard()
    vi.useFakeTimers()
    const inFlight = deferred<unknown>()
    api.selectDefs.mockImplementationOnce(() => inFlight.promise)

    selectSelection(first, ['DEF_A', 'DEF_B'])
    await flushPromises()
    await vi.advanceTimersByTimeAsync(600)
    await flushPromises()
    expect(api.selectDefs).toHaveBeenCalledWith('7', ['DEF_A', 'DEF_B'])

    first.unmount()
    vi.useRealTimers()
    const refreshed = await mountWizard()
    expect(selectedModelValue(refreshed)).toEqual(['DEF_A', 'DEF_B'])
  })

  it('刷新时服务端选择已变化：以服务端为准并丢弃镜像', async () => {
    installDraftIdentity()
    isWizardDraftSaved('export-selection', '7', {
      confirmed: ['DEF_A'],
      pending: ['DEF_A', 'DEF_B']
    })
    api.getTask.mockImplementation((id: string) => Promise.resolve(task(String(id), ['DEF_C'])))

    const refreshed = await mountWizard()
    expect(selectedModelValue(refreshed)).toEqual(['DEF_C'])
    expect(loadWizardDraft('export-selection', '7')).toBeNull()
  })

  it('保存确认后清镜像：刷新不再恢复已确认的旧 pending', async () => {
    installDraftIdentity()
    const first = await mountWizard()
    vi.useFakeTimers()
    selectSelection(first, ['DEF_A', 'DEF_B'])
    await flushPromises()
    // 确认前：镜像里明确留着未确认的选择。
    expect(loadWizardDraft('export-selection', '7')).not.toBeNull()

    await vi.advanceTimersByTimeAsync(600)
    await flushPromises()

    expect(api.selectDefs).toHaveBeenCalledWith('7', ['DEF_A', 'DEF_B'])
    expect(loadWizardDraft('export-selection', '7')).toBeNull()

    first.unmount()
    vi.useRealTimers()
    const refreshed = await mountWizard()
    expect(selectedModelValue(refreshed)).toEqual(['DEF_A'])
  })

  it('显式空集在防抖窗口内刷新后仍为空，不被默认全选覆盖', async () => {
    installDraftIdentity()
    const first = await mountWizard()
    selectSelection(first, [])
    await flushPromises()

    first.unmount()
    const refreshed = await mountWizard()
    expect(selectedModelValue(refreshed)).toEqual([])
    expect(api.selectDefs).not.toHaveBeenCalled()
  })
})

describe('#4 选择镜像：AI 权威同步（P1/P7）', () => {
  it('AI 权威同步后清除默认 pending 镜像，刷新按权威恢复', async () => {
    installDraftIdentity()
    api.getTask.mockImplementation((id: string) => Promise.resolve(task(String(id), [])))
    const first = await mountWizard()
    expect(selectedModelValue(first)).toEqual(['DEF_A', 'DEF_B', 'DEF_C'])
    const workspace = useWorkspaceStore()
    expect(workspace.selectionInitialized).toBe(false)

    workspace.selectedDefs = ['DEF_A']
    workspace.setSelectionInitialized(true)
    await flushPromises()

    expect(selectedModelValue(first)).toEqual(['DEF_A'])
    expect(loadWizardDraft('export-selection', '7')).toBeNull()

    first.unmount()
    api.getTask.mockImplementation((id: string) => Promise.resolve(task(String(id), ['DEF_A'])))
    const refreshed = await mountWizard()
    expect(selectedModelValue(refreshed)).toEqual(['DEF_A'])
  })
})
