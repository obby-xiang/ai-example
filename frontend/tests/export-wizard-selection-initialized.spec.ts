/**
 * #1 选择事实：默认全选不写库、显式空集恢复后不再全选、AI 改选必须先真实保存。
 * #2 作业返回后才进入 EXPORT，且不发步骤 PUT。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, shallowMount } from '@vue/test-utils'
import { defineComponent, h } from 'vue'
import { ElMessage } from 'element-plus'
import type { VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import ExportWizardView from '@/views/ExportWizardView.vue'
import { getPageHandler, useWorkspaceStore } from '@/stores/workspace'
import { useAiStore } from '@/stores/ai'
import type { ChatMessage } from '@/types/ai'
import { installIdentityFixture } from './ai-identity-fixture'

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
  const { defineComponent } = await import('vue')
  return { default: defineComponent({ name: 'SpreadGrid', setup: () => () => null }) }
})
vi.mock('@/components/JobProgress.vue', async () => {
  const { defineComponent } = await import('vue')
  return { default: defineComponent({ name: 'JobProgress', setup: () => () => null }) }
})
vi.mock('@/components/TaskWizard.vue', async () => {
  const { defineComponent } = await import('vue')
  return { default: defineComponent({ name: 'TaskWizard', setup: () => () => null }) }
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
  {code: 'DEF_B', name: '配置 B', level: 'GLOBAL', fields: []}
]

const mounted: VueWrapper[] = []

async function mountWizard(task: Record<string, unknown>, aiMessages: ChatMessage[] = []): Promise<VueWrapper> {
  api.getTask.mockResolvedValue(task)
  const pinia = createPinia()
  setActivePinia(pinia)
  useAiStore().messages = aiMessages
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
          props: {modelValue: {type: Array, default: () => []}},
          emits: ['update:modelValue'],
          setup: (_props, {emit}) => () => h('button', {
            class: 'def-selector-stub',
            onClick: () => emit('update:modelValue', [])
          })
        })
      }
    }
  })
  mounted.push(wrapper)
  await flushPromises()
  return wrapper
}

function exportTask(overrides: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    id: 7,
    type: 'EXPORT',
    title: '演示导出任务',
    status: 'ACTIVE',
    currentStep: 'SELECT_DEFS',
    items: [],
    settingsJson: null,
    ...overrides
  }
}

/** AI 已创建任务的工具段（候选只在未首次持久化时作页面默认值，不是权威）。 */
function createTaskMessage(defCodes: string[], taskId = '7'): ChatMessage {
  return {
    id: 'assistant-ai-create',
    role: 'assistant',
    content: '',
    reasoning: '',
    toolRuns: [],
    pendingCall: null,
    streaming: false,
    done: true,
    runId: 'run-ai-create',
    parts: [{
      kind: 'tool',
      seg: 0,
      toolCallId: 'call-create',
      name: 'create_task',
      kind2: 'CONFIRM',
      status: 'succeeded',
      args: JSON.stringify({type: 'EXPORT', defCodes, conditions: {}}),
      target: {taskId},
      requiresAction: false
    }]
  }
}

beforeEach(() => {
  setActivePinia(createPinia())
  routeHolder.route.query.taskId = '7'
  vi.resetAllMocks()
  installIdentityFixture({ sessionId: 7001 })
  api.getFiles.mockResolvedValue([])
  api.selectDefs.mockResolvedValue({})
  api.goToStep.mockResolvedValue(exportTask())
  api.downloadFile.mockResolvedValue(new Blob(['x']))
  api.listJobs.mockResolvedValue([])
  api.getIssues.mockResolvedValue({ content: [] })
  api.listDefinitions.mockResolvedValue(DEFS)
})

afterEach(() => {
  while (mounted.length > 0) {
    mounted.pop()?.unmount()
  }
})

describe('默认全选与显式空集', () => {
  it('未初始化且条目为空时默认全选，且不写库、不置已初始化', async () => {
    await mountWizard(exportTask())
    const workspace = useWorkspaceStore()

    expect(workspace.selectedDefs).toEqual(['DEF_A', 'DEF_B'])
    expect(workspace.selectionInitialized).toBe(false)
    expect(api.selectDefs).not.toHaveBeenCalled()
  })

  it('未首次持久化时按 create_task 非空候选精确预选（不是全选）', async () => {
    await mountWizard(exportTask(), [createTaskMessage(['DEF_A'])])
    const workspace = useWorkspaceStore()

    expect(workspace.selectedDefs).toEqual(['DEF_A'])
    expect(workspace.selectionInitialized).toBe(false)
    expect(api.selectDefs).not.toHaveBeenCalled()
  })

  it('create_task 显式空候选仍默认全选（未指定 = 未初始化）', async () => {
    await mountWizard(exportTask(), [createTaskMessage([])])
    const workspace = useWorkspaceStore()

    expect(workspace.selectedDefs).toEqual(['DEF_A', 'DEF_B'])
    expect(workspace.selectionInitialized).toBe(false)
  })

  it('显式空集权威不被 create_task 候选覆盖', async () => {
    await mountWizard(exportTask({settingsJson: '{"selectionInitialized":true}'}), [createTaskMessage(['DEF_A'])])
    const workspace = useWorkspaceStore()

    expect(workspace.selectedDefs).toEqual([])
    expect(workspace.selectionInitialized).toBe(true)
    expect(api.selectDefs).not.toHaveBeenCalled()
  })

  it('已持久化选择权威不被 create_task 候选覆盖', async () => {
    await mountWizard(exportTask({items: [{defCode: 'DEF_B'}]}), [createTaskMessage(['DEF_A'])])
    const workspace = useWorkspaceStore()

    expect(workspace.selectedDefs).toEqual(['DEF_B'])
    expect(workspace.selectionInitialized).toBe(true)
  })

  it('已持久化的显式空集恢复后保持为空，不再默认全选', async () => {
    await mountWizard(exportTask({settingsJson: '{"selectionInitialized":true}'}))
    const workspace = useWorkspaceStore()

    expect(workspace.selectedDefs).toEqual([])
    expect(workspace.selectionInitialized).toBe(true)
    expect(api.selectDefs).not.toHaveBeenCalled()
  })

  it('已有非空条目按草稿恢复并视为已初始化', async () => {
    await mountWizard(exportTask({items: [{defCode: 'DEF_A'}]}))
    const workspace = useWorkspaceStore()

    expect(workspace.selectedDefs).toEqual(['DEF_A'])
    expect(workspace.selectionInitialized).toBe(true)
  })

  it('用户取消最后一项时形成显式空集且不发送空自动保存', async () => {
    const wrapper = await mountWizard(exportTask({items: [{defCode: 'DEF_A'}]}))
    const workspace = useWorkspaceStore()
    const selector = wrapper.findComponent({name: 'DefSelector'})
    expect(selector.props('modelValue')).toEqual(['DEF_A'])
    expect(workspace.selectedDefs).toEqual(['DEF_A'])
    const warningsBefore = vi.mocked(ElMessage.warning).mock.calls.length
    const errorsBefore = vi.mocked(ElMessage.error).mock.calls.length
    vi.useFakeTimers()
    try {
      await wrapper.get('.def-selector-stub').trigger('click')
      await flushPromises()
      await vi.advanceTimersByTimeAsync(600)
      await flushPromises()
    } finally {
      vi.useRealTimers()
    }

    // 显式空集是用户真实选择：不自动回填，也不发空自动保存。
    expect(selector.props('modelValue')).toEqual([])
    expect(workspace.selectedDefs).toEqual([])
    expect(workspace.selectionInitialized).toBe(true)
    expect(api.selectDefs).not.toHaveBeenCalled()
    expect(vi.mocked(ElMessage.warning).mock.calls.length).toBe(warningsBefore)
    expect(vi.mocked(ElMessage.error).mock.calls.length).toBe(errorsBefore)
  })
})

describe('AI 改选必须真实保存后才回灌成功', () => {
  it('保存成功前不返回成功，保存后任务选择刷新', async () => {
    await mountWizard(exportTask({items: [{defCode: 'DEF_A'}]}))
    let release: (value: unknown) => void = () => {}
    api.selectDefs.mockImplementation(() => new Promise((resolve) => {
      release = resolve
    }))
    const handler = getPageHandler('export.selectDefs')

    let settled = false
    const pending = Promise.resolve(handler?.({defCodes: ['DEF_B'], mode: 'REPLACE'}))
        .finally(() => {
          settled = true
        })
    await flushPromises()

    expect(api.selectDefs).toHaveBeenCalledWith('7', ['DEF_B'])
    expect(settled).toBe(false)

    release({})
    const reply = await pending
    expect(typeof reply).toBe('string')
    expect(String(reply)).toContain('已选择配置项')
  })

  it('保存失败返回结构化失败且保留未保存编辑', async () => {
    await mountWizard(exportTask({items: [{defCode: 'DEF_A'}]}))
    api.selectDefs.mockRejectedValue(new Error('保存失败'))

    const reply = await getPageHandler('export.selectDefs')?.({defCodes: ['DEF_B'], mode: 'REPLACE'})
    await flushPromises()

    expect(reply).toMatchObject({ok: false})
    expect(useWorkspaceStore().selectedDefs).toEqual(['DEF_B'])
  })
})

describe('筛选真实作业返回后才进入 EXPORT', () => {
  it('作业创建前停留在 SELECT_DEFS；返回后切步且不发步骤 PUT', async () => {
    const wrapper = await mountWizard(exportTask({items: [{defCode: 'DEF_A'}]}))
    const workspace = useWorkspaceStore()
    wrapper.findComponent({name: 'TaskWizard'}).vm.$emit('next')
    await flushPromises()
    expect(workspace.step).toBe('SELECT_DEFS')
    expect(api.goToStep).not.toHaveBeenCalled()

    const dialog = wrapper.findComponent({name: 'ExportFilterLaunchDialog'})
    expect(dialog.exists()).toBe(true)
    api.getTask.mockResolvedValue(exportTask({currentStep: 'EXPORT', items: [{defCode: 'DEF_A'}]}))
    dialog.vm.$emit('launched', {
      id: 19,
      taskId: '7',
      jobType: 'EXPORT',
      status: 'COMPLETED',
      progress: 1,
      total: 1,
      errorCount: 0,
      warningCount: 0,
      items: []
    })
    await flushPromises()

    expect(workspace.step).toBe('EXPORT')
    expect(api.goToStep).not.toHaveBeenCalled()
  })
})

describe('AI 权威集合同步（P1/P7）', () => {
  function pageCodes(wrapper: VueWrapper): string[] {
    return wrapper.findComponent({name: 'DefSelector'}).props('modelValue') as string[]
  }

  it('AI 权威同步优先于 create_task 默认候选（系统默认不算用户编辑）', async () => {
    const wrapper = await mountWizard(exportTask(), [createTaskMessage(['DEF_A'])])
    const workspace = useWorkspaceStore()
    expect(pageCodes(wrapper)).toEqual(['DEF_A'])
    expect(workspace.selectionInitialized).toBe(false)

    workspace.selectedDefs = ['DEF_B']
    workspace.setSelectionInitialized(true)
    await flushPromises()

    expect(pageCodes(wrapper)).toEqual(['DEF_B'])
    expect(api.selectDefs).not.toHaveBeenCalled()
  })

  it('AI 权威同步优先于默认全选', async () => {
    const wrapper = await mountWizard(exportTask())
    const workspace = useWorkspaceStore()
    expect(pageCodes(wrapper)).toEqual(['DEF_A', 'DEF_B'])
    expect(workspace.selectionInitialized).toBe(false)

    workspace.selectedDefs = ['DEF_A']
    workspace.setSelectionInitialized(true)
    await flushPromises()

    expect(pageCodes(wrapper)).toEqual(['DEF_A'])
    expect(api.selectDefs).not.toHaveBeenCalled()
  })

  it('用户真实未保存编辑不被 AI 权威同步覆盖', async () => {
    const wrapper = await mountWizard(exportTask({items: [{defCode: 'DEF_A'}]}))
    const workspace = useWorkspaceStore()
    wrapper.findComponent({name: 'DefSelector'}).vm.$emit('update:modelValue', ['DEF_A', 'DEF_B'])
    await flushPromises()
    expect(pageCodes(wrapper)).toEqual(['DEF_A', 'DEF_B'])

    workspace.selectedDefs = ['DEF_A']
    workspace.setSelectionInitialized(true)
    await flushPromises()

    expect(pageCodes(wrapper)).toEqual(['DEF_A', 'DEF_B'])
  })
})
