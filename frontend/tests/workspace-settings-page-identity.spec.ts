/**
 * 真实设置页身份（P5 前端半）：AI 设置 / AI 反馈必须声明真实 pageId，
 * 且进入时清空上一页残留的任务态。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'

const api = vi.hoisted(() => ({
  feedbackList: vi.fn(),
  health: vi.fn(),
  listProviders: vi.fn(),
  getDefaults: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: { feedbackList: api.feedbackList, health: api.health } }))
vi.mock('@/api/aiConfig', () => ({
  aiConfigApi: {
    listProviders: api.listProviders,
    getDefaults: api.getDefaults,
    updateProvider: vi.fn(),
    createProvider: vi.fn(),
    deleteProvider: vi.fn(),
    testProvider: vi.fn(),
    fetchModels: vi.fn(),
    addModel: vi.fn(),
    updateModel: vi.fn(),
    deleteModel: vi.fn(),
    updateDefaults: vi.fn()
  }
}))
vi.mock('element-plus', async (importOriginal) => {
  const actual = await importOriginal<typeof import('element-plus')>()
  return {
    ...actual,
    ElMessage: { success: vi.fn(), warning: vi.fn(), error: vi.fn() },
    ElMessageBox: { confirm: vi.fn() }
  }
})

import { useWorkspaceStore } from '@/stores/workspace'
import AiSettingsView from '@/views/AiSettingsView.vue'
import AiFeedbackView from '@/views/AiFeedbackView.vue'

function seedStaleExportTask(): void {
  useWorkspaceStore().enterPage({
    pageId: 'export',
    page: 'export',
    taskType: 'EXPORT',
    step: 'EXPORT',
    taskId: 903,
    taskStatus: 'COMPLETED',
    selectedDefs: ['MERP_HTAX_SS_040']
  })
}

beforeEach(() => {
  setActivePinia(createPinia())
  vi.clearAllMocks()
  api.health.mockResolvedValue({ available: true, providers: [], models: [], code: 'AI_AVAILABLE' })
  api.listProviders.mockResolvedValue([])
  api.getDefaults.mockResolvedValue({ providerId: null, modelId: null })
  api.feedbackList.mockResolvedValue([])
})

describe('真实设置页身份', () => {
  it('AI 设置：pageId=settings_ai 且清空任务态', async () => {
    seedStaleExportTask()
    const wrapper = mount(AiSettingsView)
    await flushPromises()
    const workspace = useWorkspaceStore()
    expect(workspace.pageId).toBe('settings_ai')
    expect(workspace.page).toBe('settings_ai')
    expect(workspace.taskId).toBeNull()
    expect(workspace.taskType).toBeNull()
    expect(workspace.step).toBeNull()
    expect(workspace.taskStatus ?? null).toBeNull()
    wrapper.unmount()
  })

  it('AI 反馈：pageId=settings_ai_feedback 且清空任务态', async () => {
    seedStaleExportTask()
    const wrapper = mount(AiFeedbackView)
    await flushPromises()
    const workspace = useWorkspaceStore()
    expect(workspace.pageId).toBe('settings_ai_feedback')
    expect(workspace.page).toBe('settings_ai_feedback')
    expect(workspace.taskId).toBeNull()
    expect(workspace.taskType).toBeNull()
    expect(workspace.step).toBeNull()
    expect(workspace.taskStatus ?? null).toBeNull()
    wrapper.unmount()
  })
})
