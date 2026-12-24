/**
 * 导航就绪第三维：向导页自报"任务详情已应用"（`export.taskDetailReady` 探针）。
 *
 * 真实挂载 `ExportWizardView`（子组件 / 路由 / API 全桩），锁住探针的两端：
 * ① 挂载后探针立即可用（与 `export.nextStep` 同一处注册），`GET /tasks/{id}` 未回时是 **false**；
 * ② 详情应用完（选中集/条件/步骤/状态已恢复并 `enterPage`）⇒ **true**，且不必等作业/结果文件。
 *
 * 这一维是"导航成功前等详情"的判据来源（见 `utils/frontend-tools.ts` 的
 * `TASK_DETAIL_READY_PROBES` / `waitForTaskBound`）。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, shallowMount } from '@vue/test-utils'
import type { VueWrapper } from '@vue/test-utils'
import { createPinia } from 'pinia'
import { ElMessage } from 'element-plus'
import ExportWizardView from '@/views/ExportWizardView.vue'
import { getPageHandler } from '@/stores/workspace'
import { currentAiIdentity, writeAiIdentity } from '@/utils/ai-identity'

const aiApiMock = vi.hoisted(() => ({
  tenantUsers: vi.fn(),
  createSession: vi.fn()
}))

const api = vi.hoisted(() => ({
  getTask: vi.fn(),
  getFiles: vi.fn(),
  selectDefs: vi.fn(),
  setCondition: vi.fn(),
  goToStep: vi.fn(),
  listJobs: vi.fn(async () => []),
  getIssues: vi.fn(async () => ({ content: [] })),
  listDefinitions: vi.fn(async () => [])
}))

vi.mock('vue-router', async (importOriginal) => {
  const actual = await importOriginal<typeof import('vue-router')>()
  return {
    ...actual,
    useRoute: () => ({ query: { taskId: '7' } }),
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

vi.mock('@/api/ai', () => ({ aiApi: aiApiMock }))
vi.mock('@/api/tasks', () => ({ tasksApi: api }))
vi.mock('@/api/jobs', () => ({ jobsApi: { listJobs: api.listJobs, getIssues: api.getIssues } }))
vi.mock('@/api/definitions', () => ({ definitionsApi: { listDefinitions: api.listDefinitions } }))

const TASK_7 = {
  id: 7,
  type: 'EXPORT',
  title: '演示导出任务',
  status: 'ACTIVE',
  items: [{ defCode: 'DEMO' }],
  currentStep: 'EXPORT'
}

/** 手动控制的 promise：让"详情在路上"这个窗口可观测。 */
function deferred<T>(): { promise: Promise<T>; resolve: (value: T) => void } {
  let resolve!: (value: T) => void
  const promise = new Promise<T>((done) => {
    resolve = done
  })
  return { promise, resolve }
}

let wrapper: VueWrapper | null = null

beforeEach(() => {
  vi.clearAllMocks()
  writeAiIdentity(null)
  sessionStorage.clear()
  localStorage.clear()
  aiApiMock.tenantUsers.mockReset()
  aiApiMock.createSession.mockReset()
  aiApiMock.tenantUsers.mockResolvedValue([{ tenantId: 7, users: [{ userId: 71, displayName: '甲' }] }])
  aiApiMock.createSession.mockResolvedValue('1001')
})

afterEach(() => {
  wrapper?.unmount()
  wrapper = null
})

describe('export.taskDetailReady：详情未应用 ⇒ false；应用完 ⇒ true', () => {
  it('GET 在途时是 false，回来后是 true（不等作业与结果文件）', async () => {
    const pending = deferred<typeof TASK_7>()
    api.getTask.mockReturnValue(pending.promise)

    wrapper = shallowMount(ExportWizardView, { global: { plugins: [createPinia()] } })
    // 探针与 export.nextStep 同一处注册：挂载即存在（页面就绪维度的前提）
    const probe = getPageHandler('export.taskDetailReady')
    expect(probe).not.toBeNull()
    // 详情还在路上：选中集/条件/步骤都没恢复 ⇒ 不得对外的"已应用"作背书
    expect(probe!({})).toBe(false)

    pending.resolve(TASK_7)
    await flushPromises()

    expect(probe!({})).toBe(true)
    expect(ElMessage.error).not.toHaveBeenCalled()
  })

  it('详情读取失败 ⇒ 保持 false（不给"已应用"的假背书）', async () => {
    api.getTask.mockRejectedValue(new Error('任务不存在'))

    wrapper = shallowMount(ExportWizardView, { global: { plugins: [createPinia()] } })
    await flushPromises()

    expect(getPageHandler('export.taskDetailReady')!({})).toBe(false)
  })
})

describe('ExportWizard 冷启动：身份目录就绪后才加载任务', () => {
  it('目录延迟期间不调用 getTask，目录成功后带统一身份调用', async () => {
    const directory = deferred<Array<{ tenantId: number; users: Array<{ userId: number; displayName: string }> }>>()
    aiApiMock.tenantUsers.mockReturnValue(directory.promise)
    let seenIdentity: unknown = null
    api.getTask.mockImplementation(async () => {
      seenIdentity = currentAiIdentity()
      return TASK_7
    })

    wrapper = shallowMount(ExportWizardView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    expect(api.getTask).not.toHaveBeenCalled()

    directory.resolve([{ tenantId: 7, users: [{ userId: 71, displayName: '甲' }] }])
    await flushPromises()
    await flushPromises()

    expect(api.getTask).toHaveBeenCalledTimes(1)
    expect(seenIdentity).toEqual({ tenantId: '7', userId: '71' })
    expect(getPageHandler('export.taskDetailReady')!({})).toBe(true)
  })

  it('目录失败且无身份时 getTask 始终不调用', async () => {
    aiApiMock.tenantUsers.mockRejectedValue(new Error('目录失败'))
    api.getTask.mockResolvedValue(TASK_7)

    wrapper = shallowMount(ExportWizardView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    await flushPromises()

    expect(currentAiIdentity()).toBeNull()
    expect(api.getTask).not.toHaveBeenCalled()
    expect(ElMessage.error).not.toHaveBeenCalled()
  })

  it('身份已就绪但发号失败仍允许带完整身份头加载任务', async () => {
    aiApiMock.createSession.mockRejectedValue(new Error('发号失败'))
    let seenIdentity: unknown = null
    api.getTask.mockImplementation(async () => {
      seenIdentity = currentAiIdentity()
      return TASK_7
    })

    wrapper = shallowMount(ExportWizardView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    await flushPromises()

    expect(seenIdentity).toEqual({ tenantId: '7', userId: '71' })
    expect(api.getTask).toHaveBeenCalledTimes(1)
  })
})
