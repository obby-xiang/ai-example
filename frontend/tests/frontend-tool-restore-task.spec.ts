/**
 * 批次 5B（Task 8）：`restore_task` / 带任务号的 `navigate_to` **按服务端任务类型**导航。
 *
 * <h2>缺陷</h2>
 * `restore_task` 旧实现经别名落到 `navigate_to`：
 * - 只有 `taskId`（模型正是这么调的）⇒ 判"参数不完整（缺少 page）"，动作根本不可达；
 * - 带上 `page` ⇒ 目标页由**列表缓存**决定，未命中直接兜底 EXPORT
 *   ⇒ **导入任务被送进导出向导**（用户看到的标题/步骤全错，且模型收到的是"成功"）。
 *
 * <h2>口径（本文件锁住）</h2>
 * ① 类型取自 `GET /tasks/{id}`（`taskStore.ensureTaskType`），导入任务进导入向导；
 * ② 类型查不到 ⇒ **fail-closed 不导航**（不猜、不兜底 EXPORT），回执可行动；
 * ③ `navigate_to(page=export, taskId=导入任务)` 同样以服务端类型为准，并在回执里说明修正；
 * ④ 路由 push 结算即导航成功；页面 handler 未注册、任务详情仍在加载都不再改判失败，
 *    只有任务身份未落到目标值（绑定未完成）才真实失败。
 *
 * 本文件**只写不跑**（批次 5B 只跑 `task-center-view.spec.ts` 的一条聚焦用例）。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { createMemoryHistory, createRouter } from 'vue-router'
import { ApiError } from '@/api/http'
import { executeFrontendTool } from '@/utils/frontend-tools'
import { dispatchUiEvent, getPageHandler, registerPageHandler, unregisterPageHandler, useWorkspaceStore } from '@/stores/workspace'
import { useTaskStore } from '@/stores/task'
import type { RouteLocationRaw } from 'vue-router'

const api = vi.hoisted(() => ({
  getTask: vi.fn(),
  listTasks: vi.fn(),
  createTask: vi.fn(),
  deleteTask: vi.fn(),
  goToStep: vi.fn(),
  selectDefs: vi.fn(),
  setCondition: vi.fn(),
  setImportMode: vi.fn(),
  listJobs: vi.fn(),
  createJob: vi.fn(),
  cancelJob: vi.fn(),
  getIssues: vi.fn()
}))
const push = vi.hoisted(() => vi.fn())

vi.mock('@/router', () => ({
  default: { push },
  ROUTE_NAMES: new Proxy({}, { get: (_target, key) => String(key) })
}))
vi.mock('@/api/tasks', () => ({ tasksApi: api }))
vi.mock('@/api/jobs', () => ({ jobsApi: api }))
vi.mock('element-plus', () => ({
  ElMessage: { error: vi.fn(), warning: vi.fn(), success: vi.fn(), info: vi.fn() }
}))

/**
 * push 桩：模拟"目标页挂载"——页面 `onMounted` 会 `enterPage` 并注册能力 handler。
 * 导航成功以 push 结算为准；任务身份由 `enterPage` 写入后用于身份复核。
 */
function mountPageOnPush(): void {
  push.mockImplementation(async (target: RouteLocationRaw) => {
    const route = target as { name?: string; query?: Record<string, string> }
    const taskId = Number(route.query?.taskId ?? 0)
    const workspace = useWorkspaceStore()
    if (route.name === 'importWizard') {
      workspace.enterPage({ pageId: 'import', page: 'import', taskType: 'IMPORT', step: 'UPLOAD', taskId })
    } else if (route.name === 'exportWizard') {
      workspace.enterPage({ pageId: 'export', page: 'export', taskType: 'EXPORT', step: 'EXPORT', taskId })
    } else if (route.name === 'dataBrowser') {
      workspace.enterPage({ pageId: 'data', page: 'data', taskType: null, step: null, taskId: null })
    }
  })
}

/**
 * 真实等待用例的单例超时。
 *
 * `PAGE_READY_TIMEOUT_MS`（frontend-tools.ts）已升到 8s，而"到点仍不满足 ⇒ 降级/失败"这类
 * 判据必须**等满上界**才能观测到结局，必然超过 Vitest 默认的 5s。只给这些真等满上界的用例
 * 单独放宽超时，等待上界与断言口径一字不动。
 */
const REAL_WAIT_TEST_TIMEOUT_MS = 15_000

/**
 * 造一个真实的 Vue Router `NavigationFailure`（workspace 用真实 `isNavigationFailure` 判定）。
 * - `aborted`：守卫返回 false（浏览器/守卫真实中止）；
 * - `duplicated`：目标已一致，重复导航（幂等成功面）。
 */
async function realNavigationFailure(kind: 'aborted' | 'duplicated'): Promise<unknown> {
  const testRouter = createRouter({
    history: createMemoryHistory(),
    routes: [
      {path: '/', name: 'home', component: {template: '<div/>'}},
      {path: '/export', name: 'exportWizard', component: {template: '<div/>'}},
      {path: '/tasks', name: 'tasks', component: {template: '<div/>'}}
    ]
  })
  if (kind === 'aborted') {
    testRouter.beforeEach(() => false)
    return await testRouter.push({name: 'exportWizard', query: {taskId: '7'}})
  }
  await testRouter.push({name: 'exportWizard', query: {taskId: '7'}})
  return await testRouter.push({name: 'exportWizard', query: {taskId: '7'}})
}

beforeEach(() => {
  setActivePinia(createPinia())
  vi.clearAllMocks()
  mountPageOnPush()
  registerPageHandler('export.nextStep', async () => 'ok')
  registerPageHandler('export.taskDetailReady', () => true)
})

describe('restore_task：类型以服务端为准（IMPORT 任务进导入向导）', () => {
  it('导入任务 ⇒ 导航到导入向导并绑定任务号', async () => {
    api.getTask.mockResolvedValue({ id: 7, type: 'IMPORT', status: 'IN_PROGRESS', items: [], currentStep: 'UPLOAD' })

    const execution = await executeFrontendTool({ name: 'restore_task', args: { taskId: 7 }, budgetMs: 8_000 })

    expect(api.getTask).toHaveBeenCalledWith('7')
    expect(push).toHaveBeenCalledWith({ name: 'importWizard', query: { taskId: '7' } })
    expect(execution.outcome).toBe('ok')
    expect(execution.result).toBe('已打开任务 #7。')
    expect(useWorkspaceStore().pageId).toBe('import')
    expect(useWorkspaceStore().taskId).toBe('7')
  })

  it('类型查不到 ⇒ fail-closed：不导航 + 可行动回执（不兜底 EXPORT）', async () => {
    api.getTask.mockRejectedValue(new Error('任务不存在'))

    const execution = await executeFrontendTool({ name: 'restore_task', args: { taskId: 8 }, budgetMs: 8_000 })

    expect(push).not.toHaveBeenCalled()
    expect(execution.outcome).toBe('failed')
    expect(execution.result).toBe('无法确认任务 #8 的类型，本次未导航；请用 list_tasks 核对任务号，或由用户在任务中心打开。')
  })

  it('restoreWizard：类型未知 ⇒ 返回 null，不生成 EXPORT 路由', async () => {
    api.getTask.mockRejectedValue(new ApiError('任务不存在', 404, 'RESOURCE_NOT_FOUND', null))

    const target = await useTaskStore().restoreWizard(80)

    expect(target).toBeNull()
    expect(push).not.toHaveBeenCalled()
  })

  it('缺 taskId ⇒ unavailable 且指名缺参（不回显参数对象）', async () => {
    const execution = await executeFrontendTool({ name: 'restore_task', args: {}, budgetMs: 5_000 })

    expect(execution.outcome).toBe('failed')
    expect(execution.availability).toBe('unavailable')
    expect(execution.result).toContain('taskId')
    expect(execution.result).not.toContain('{')
  })
})

describe('navigate_to(page, taskId)：已知任务类型优先于模型写的页面', () => {
  it('模型写 page=export 而任务是导入任务 ⇒ 进导入向导并说明修正', async () => {
    api.getTask.mockResolvedValue({ id: 7, type: 'IMPORT', status: 'IN_PROGRESS', items: [], currentStep: 'UPLOAD' })
    // 类型"已知"的来源可以是任务中心列表 / 之前 restore_task 的权威查询（这里走后者的同一条缓存）
    await useTaskStore().ensureTaskType(7)

    const execution = await executeFrontendTool({
      name: 'navigate_to',
      args: { page: 'export', taskId: 7 },
      budgetMs: 8_000
    })

    expect(push).toHaveBeenCalledWith({ name: 'importWizard', query: { taskId: '7' } })
    expect(execution.outcome).toBe('ok')
    expect(execution.result).toBe('已打开任务 #7（该任务为 IMPORT，已按服务端类型进入对应向导）。')
    expect(useWorkspaceStore().pageId).toBe('import')
    expect(useWorkspaceStore().taskId).toBe('7')
  })

  it('navigate_to(page=import, taskId) ⇒ 绑定并恢复该 IMPORT 任务', async () => {
    api.getTask.mockResolvedValue({ id: 17, type: 'IMPORT', status: 'ACTIVE', items: [], currentStep: 'UPLOAD' })

    const execution = await executeFrontendTool({
      name: 'navigate_to',
      args: { page: 'import', taskId: 17 },
      budgetMs: 8_000
    })

    expect(push).toHaveBeenCalledWith({ name: 'importWizard', query: { taskId: '17' } })
    expect(execution.outcome).toBe('ok')
    expect(execution.result).toBe('已打开任务 #17。')
    expect(useWorkspaceStore().pageId).toBe('import')
    expect(useWorkspaceStore().taskId).toBe('17')
  })

  it('裸 import（无 taskId）只打开纯页面：不发类型查询、不绑定任务', async () => {
    const execution = await executeFrontendTool({
      name: 'navigate_to',
      args: { page: 'import' },
      budgetMs: 5_000
    })

    expect(api.getTask).not.toHaveBeenCalled()
    expect(push).toHaveBeenCalledWith({ name: 'importWizard' })
    expect(execution.outcome).toBe('ok')
    expect(execution.result).toBe('已打开目标页面。')
  })

  it('无 taskId 的纯切页不发类型查询（GET 0 次）', async () => {
    const execution = await executeFrontendTool({
      name: 'navigate_to',
      args: { page: 'data' },
      budgetMs: 5_000
    })

    expect(api.getTask).not.toHaveBeenCalled()
    expect(push).toHaveBeenCalledWith({ name: 'dataBrowser' })
    expect(execution.outcome).toBe('ok')
  })

  it('已在目标页且任务已绑定 ⇒ 幂等直返，不再 push', async () => {
    useWorkspaceStore().enterPage({ pageId: 'export', page: 'export', taskType: 'EXPORT', step: 'EXPORT', taskId: 9 })
    api.getTask.mockResolvedValue({ id: 9, type: 'EXPORT', status: 'IN_PROGRESS', items: [], currentStep: 'EXPORT' })

    const execution = await executeFrontendTool({
      name: 'navigate_to',
      args: { page: 'export', taskId: 9 },
      budgetMs: 5_000
    })

    expect(push).not.toHaveBeenCalled()
    expect(execution.outcome).toBe('ok')
    expect(execution.result).toContain('已打开任务 #9')
    expect(execution.result).not.toContain('已绑定')
  })
})

describe('导航后等目标页就绪', () => {
  it('目标页 handler 未注册 ⇒ 路由已结算即 ok（不谎报失败）', async () => {
    // push 不模拟挂载：页面 handler 始终没有注册。新规：路由已成功即工具成功。
    push.mockResolvedValue(undefined)
    unregisterPageHandler('export.nextStep')

    const execution = await executeFrontendTool({
      name: 'navigate_to',
      args: { page: 'export' },
      budgetMs: 10_000
    })

    expect(execution.outcome).toBe('ok')
    expect(execution.result).toBe('已打开目标页面。')
    expect(execution.code).not.toBe('UI_PAGE_NOT_READY')
  })

  it('restore_task 后页面就绪但任务未绑定 ⇒ degraded（区分"还在加载"与"绑不上"）', async () => {
    api.getTask.mockResolvedValue({ id: 7, type: 'EXPORT', status: 'IN_PROGRESS', items: [], currentStep: 'EXPORT' })
    // 页面挂上了，但绑定的是别的任务
    push.mockImplementation(async () => {
      useWorkspaceStore().enterPage({ pageId: 'export', page: 'export', taskType: 'EXPORT', step: 'EXPORT', taskId: 99 })
    })
    expect(getPageHandler('export.nextStep')).not.toBeNull()

    const execution = await executeFrontendTool({ name: 'restore_task', args: { taskId: 7 }, budgetMs: 10_000 })

    expect(execution.outcome).toBe('failed')
    expect(execution.result).toBe('导航已提交，但任务 #7 的身份绑定未完成；请核对任务是否存在，或由用户手动打开。不要重复提交同一导航。')
  }, REAL_WAIT_TEST_TIMEOUT_MS)
})

describe('冷缓存：类型缓存优先、未命中查一次、查不到不导航', () => {
  it('navigate_to(page=export) 而缓存为空 ⇒ 发一次 GET，按服务端类型进导入向导', async () => {
    api.getTask.mockResolvedValue({ id: 41, type: 'IMPORT', status: 'IN_PROGRESS', items: [], currentStep: 'UPLOAD' })

    const execution = await executeFrontendTool({
      name: 'navigate_to',
      args: { page: 'export', taskId: 41 },
      budgetMs: 8_000
    })

    expect(api.getTask).toHaveBeenCalledTimes(1)
    expect(push).toHaveBeenCalledWith({ name: 'importWizard', query: { taskId: '41' } })
    expect(execution.outcome).toBe('ok')
    expect(execution.result).toBe('已打开任务 #41（该任务为 IMPORT，已按服务端类型进入对应向导）。')
  })

  it('类型查不到 ⇒ navigate_to 也 fail-closed（push 0 次）', async () => {
    api.getTask.mockRejectedValue(new Error('任务不存在'))

    const execution = await executeFrontendTool({
      name: 'navigate_to',
      args: { page: 'export', taskId: 42 },
      budgetMs: 8_000
    })

    expect(push).not.toHaveBeenCalled()
    expect(execution.outcome).toBe('failed')
    expect(execution.result).toBe('无法确认任务 #42 的类型，本次未导航；请用 list_tasks 核对任务号，或由用户在任务中心打开。')
  })

  it('契约层 restore_task 未带 taskType ⇒ 当场用 ensureTaskType 定页（不按列表兜底）', async () => {
    api.getTask.mockResolvedValue({ id: 43, type: 'EXPORT', status: 'IN_PROGRESS', items: [], currentStep: 'EXPORT' })

    const result = await dispatchUiEvent({ type: 'restore_task', taskId: 43 })

    expect(result.handled).toBe(true)
    expect(push).toHaveBeenCalledWith({ name: 'exportWizard', query: { taskId: '43' } })
  })

  it('契约层 restore_task 未带 taskType 且任务为 IMPORT ⇒ 路由到导入向导（复用既有绑定）', async () => {
    api.getTask.mockResolvedValue({ id: 44, type: 'IMPORT', status: 'ACTIVE', items: [], currentStep: 'UPLOAD' })

    const result = await dispatchUiEvent({ type: 'restore_task', taskId: 44 })

    expect(result.handled).toBe(true)
    expect(result.message).toContain('导入')
    expect(push).toHaveBeenCalledWith({ name: 'importWizard', query: { taskId: '44' } })
  })
})

describe('导航成功前等"任务详情已应用"（防页面动作空写）', () => {
  it('新规：push 成功、任务已绑定但详情探针未应用 ⇒ ok（路由已成功，不伪报失败）', async () => {
    api.getTask.mockResolvedValue({ id: 55, type: 'EXPORT', status: 'IN_PROGRESS', items: [], currentStep: 'EXPORT' })
    registerPageHandler('export.taskDetailReady', () => false)
    try {
      const execution = await executeFrontendTool({ name: 'restore_task', args: { taskId: 55 }, budgetMs: 10_000 })

      expect(push).toHaveBeenCalledTimes(1)
      expect(useWorkspaceStore().taskId).toBe('55')
      expect(execution.outcome).toBe('ok')
      expect(execution.result).toBe('已打开任务 #55。')
    } finally {
      unregisterPageHandler('export.taskDetailReady')
    }
  }, REAL_WAIT_TEST_TIMEOUT_MS)

  it('详情未应用 ⇒ ok + 短事实（路由已成功，详情不参与成败）', async () => {
    api.getTask.mockResolvedValue({ id: 51, type: 'EXPORT', status: 'IN_PROGRESS', items: [], currentStep: 'EXPORT' })
    registerPageHandler('export.taskDetailReady', () => false)
    try {
      const execution = await executeFrontendTool({
        name: 'navigate_to',
        args: { page: 'export', taskId: 51 },
        budgetMs: 10_000
      })

      expect(execution.outcome).toBe('ok')
      expect(execution.availability).toBe('available')
      expect(execution.result).toBe('已打开任务 #51。')
      expect(execution.code).not.toBe('UI_PAGE_NOT_READY')
      expect(execution.result).not.toContain('详情')
      expect(execution.result).not.toContain('不要再设置条件或推进步骤')
    } finally {
      unregisterPageHandler('export.taskDetailReady')
    }
  })

  it('restore_task：push 已成功、页与任务都在位但详情未就绪 ⇒ ok + 短事实，不改路由', async () => {
    api.getTask.mockResolvedValue({ id: 54, type: 'EXPORT', status: 'IN_PROGRESS', items: [], currentStep: 'EXPORT' })
    registerPageHandler('export.taskDetailReady', () => false)
    try {
      const execution = await executeFrontendTool({
        name: 'restore_task',
        args: { taskId: 54 },
        budgetMs: 10_000
      })

      // 路由确实执行过：一次 push，页与任务都已落位
      expect(push).toHaveBeenCalledTimes(1)
      expect(useWorkspaceStore().pageId).toBe('export')
      expect(useWorkspaceStore().taskId).toBe('54')
      expect(execution.outcome).toBe('ok')
      expect(execution.availability).toBe('available')
      expect(execution.result).toBe('已打开任务 #54。')
      expect(execution.code).not.toBe('UI_PAGE_NOT_READY')
      expect(execution.result).not.toContain('详情')
      expect(execution.result).not.toContain('未导航')
      expect(execution.result).not.toContain('未跳转')
    } finally {
      unregisterPageHandler('export.taskDetailReady')
    }
  })

  it('详情已应用 ⇒ ok，回执只给已打开任务', async () => {
    api.getTask.mockResolvedValue({ id: 52, type: 'EXPORT', status: 'IN_PROGRESS', items: [], currentStep: 'EXPORT' })
    registerPageHandler('export.taskDetailReady', () => true)
    try {
      const execution = await executeFrontendTool({
        name: 'navigate_to',
        args: { page: 'export', taskId: 52 },
        budgetMs: 6_000
      })

      expect(execution.outcome).toBe('ok')
      expect(execution.result).toContain('已打开任务 #52')
      expect(execution.result).not.toContain('已绑定')
    } finally {
      unregisterPageHandler('export.taskDetailReady')
    }
  })

  it('同页同参幂等早退：详情未应用也回 UI_ALREADY_ON_PAGE（成功 no-op）', async () => {
    useWorkspaceStore().enterPage({ pageId: 'export', page: 'export', taskType: 'EXPORT', step: 'EXPORT', taskId: 53 })
    api.getTask.mockResolvedValue({ id: 53, type: 'EXPORT', status: 'IN_PROGRESS', items: [], currentStep: 'EXPORT' })
    registerPageHandler('export.taskDetailReady', () => false)
    try {
      const execution = await executeFrontendTool({
        name: 'navigate_to',
        args: { page: 'export', taskId: 53 },
        budgetMs: 10_000
      })

      expect(execution.outcome).toBe('ok')
      expect(execution.code).toBe('UI_ALREADY_ON_PAGE')
      expect(execution.result).toBe('已打开任务 #53。')
      expect(push).not.toHaveBeenCalled()
    } finally {
      unregisterPageHandler('export.taskDetailReady')
    }
  })

  it('详情探针不参与成败：false 也立即 ok，不等到 8s 上界', async () => {
    vi.useFakeTimers()
    registerPageHandler('export.taskDetailReady', () => false)
    try {
      api.getTask.mockResolvedValue({ id: 72, type: 'EXPORT', status: 'ACTIVE', items: [], currentStep: 'EXPORT' })
      const pending = executeFrontendTool({
        name: 'navigate_to',
        args: { page: 'export', taskId: 72 },
        budgetMs: 20_000
      })
      await vi.advanceTimersByTimeAsync(50)
      const execution = await pending
      expect(execution.outcome).toBe('ok')
      expect(execution.result).toBe('已打开任务 #72。')
      expect(execution.code).not.toBe('UI_PAGE_NOT_READY')
    } finally {
      vi.useRealTimers()
      unregisterPageHandler('export.taskDetailReady')
    }
  })
})

describe('路由 push 返回 NavigationFailure：中止/取消是真实失败，duplicated 幂等成功', () => {
  it('restore_task：push 被中止且 taskId 未变 ⇒ failed（取消不被身份掩盖）', async () => {
    api.getTask.mockResolvedValue({ id: 7, type: 'EXPORT', status: 'IN_PROGRESS', items: [], currentStep: 'EXPORT' })
    useWorkspaceStore().enterPage({ pageId: 'tasks', page: 'tasks', taskType: null, step: null, taskId: 7 })
    push.mockResolvedValueOnce(await realNavigationFailure('aborted'))

    const execution = await executeFrontendTool({ name: 'restore_task', args: { taskId: 7 }, budgetMs: 5_000 })

    expect(push).toHaveBeenCalledTimes(1)
    expect(execution.outcome).toBe('failed')
    expect(execution.result).toContain('中止')
    expect(execution.result).toContain('导航未被页面受理（')
    expect(execution.result).toContain('请由用户在界面手动打开目标。')
  })

  it('navigate_to：push 被中止且 taskId 未变 ⇒ failed', async () => {
    useWorkspaceStore().enterPage({ pageId: 'tasks', page: 'tasks', taskType: null, step: null, taskId: 7 })
    useTaskStore().knownTaskTypes[7] = 'EXPORT'
    push.mockResolvedValueOnce(await realNavigationFailure('aborted'))

    const execution = await executeFrontendTool({
      name: 'navigate_to',
      args: { page: 'export', taskId: 7 },
      budgetMs: 5_000
    })

    expect(push).toHaveBeenCalledTimes(1)
    expect(execution.outcome).toBe('failed')
    expect(execution.result).toContain('中止')
    expect(execution.result).toContain('导航未被页面受理（')
    expect(execution.result).toContain('请由用户在界面手动打开目标。')
  })

  it('uiEvent open_page：push 被中止且 taskId 未变 ⇒ handled=false', async () => {
    useWorkspaceStore().enterPage({ pageId: 'tasks', page: 'tasks', taskType: null, step: null, taskId: 7 })
    push.mockResolvedValueOnce(await realNavigationFailure('aborted'))

    const result = await dispatchUiEvent({ type: 'open_page', page: 'export' })

    expect(result.handled).toBe(false)
  })

  it('uiEvent open_page：duplicated ⇒ handled=true（目标已一致，幂等成功）', async () => {
    push.mockResolvedValueOnce(await realNavigationFailure('duplicated'))

    const result = await dispatchUiEvent({ type: 'open_page', page: 'export' })

    expect(result.handled).toBe(true)
  })
})

/**
 * `ensureTaskType` 的有限退避：首发 + 200ms + 400ms 共 3 次，只重试**瞬时**读取失败。
 * 判据两端都要锁：瞬时失败要能跨过去（否则一次抖动就 fail-closed 不导航）；
 * 确定不存在不许重试（否则"任务不存在"会变成三次无谓请求）。
 */
describe('ensureTaskType：有限退避（200ms / 400ms，共 3 次）', () => {
  it('瞬时读取失败两次 ⇒ 第 3 次成功，导航照常完成', async () => {
    api.getTask
      .mockRejectedValueOnce(new ApiError('网关错误', 502, '502', null))
      .mockRejectedValueOnce(new ApiError('网络不可达', 0, 'NETWORK_ERROR', null))
      .mockResolvedValueOnce({ id: 61, type: 'EXPORT', status: 'IN_PROGRESS', items: [], currentStep: 'EXPORT' })

    const execution = await executeFrontendTool({ name: 'restore_task', args: { taskId: 61 }, budgetMs: 8_000 })

    expect(api.getTask).toHaveBeenCalledTimes(3)
    expect(push).toHaveBeenCalledWith({ name: 'exportWizard', query: { taskId: '61' } })
    expect(execution.outcome).toBe('ok')
    expect(execution.result).toBe('已打开任务 #61。')
    expect(useTaskStore().knownTaskTypes[61]).toBe('EXPORT')
  })

  it('确定不存在（404）⇒ 只查 1 次、不导航、不兜底 EXPORT', async () => {
    api.getTask.mockRejectedValue(new ApiError('任务不存在', 404, 'RESOURCE_NOT_FOUND', null))

    const execution = await executeFrontendTool({ name: 'restore_task', args: { taskId: 62 }, budgetMs: 8_000 })

    expect(api.getTask).toHaveBeenCalledTimes(1)
    expect(push).not.toHaveBeenCalled()
    expect(execution.outcome).toBe('failed')
    expect(execution.result).toBe('无法确认任务 #62 的类型，本次未导航；请用 list_tasks 核对任务号，或由用户在任务中心打开。')
    expect(useTaskStore().knownTaskTypes[62]).toBeUndefined()
  })

  it('缓存命中 ⇒ 一次请求都不发（退避不改变缓存优先）', async () => {
    useTaskStore().knownTaskTypes[63] = 'EXPORT'

    const type = await useTaskStore().ensureTaskType(63)

    expect(type).toBe('EXPORT')
    expect(api.getTask).not.toHaveBeenCalled()
  })
})

describe('navigate_to / open_page(page=import)：纯页面导航', () => {
  it.each([
    ['navigate_to', { page: 'import' }],
    ['open_page', { page: 'import' }]
  ] as const)('%s 无 taskId ⇒ ok、push 导入向导、不发任务查询', async (name, args) => {
    const execution = await executeFrontendTool({ name, args, budgetMs: 5_000 })

    expect(execution.outcome).toBe('ok')
    expect(execution.result).toBe('已打开目标页面。')
    expect(push).toHaveBeenCalledWith({ name: 'importWizard' })
    expect(api.getTask).not.toHaveBeenCalled()
  })

  it.each([
    ['navigate_to', { page: 'import', taskId: 7 }],
    ['open_page', { page: 'import', taskId: 7 }]
  ] as const)('%s 带导入 taskId ⇒ 绑定并恢复该 IMPORT 任务', async (name, args) => {
    api.getTask.mockResolvedValue({ id: 7, type: 'IMPORT', status: 'IN_PROGRESS', items: [], currentStep: 'UPLOAD' })

    const execution = await executeFrontendTool({ name, args, budgetMs: 8_000 })

    expect(execution.outcome).toBe('ok')
    expect(execution.result).toBe('已打开任务 #7。')
    expect(push).toHaveBeenCalledWith({ name: 'importWizard', query: { taskId: '7' } })
    expect(api.getTask).toHaveBeenCalledTimes(1)
  })

  it('人工路由不受影响：契约层 open_page(import) 仍按路由进入导入向导', async () => {
    const result = await dispatchUiEvent({ type: 'open_page', page: 'import' })

    expect(result.handled).toBe(true)
    expect(push).toHaveBeenCalledWith({ name: 'importWizard' })
  })
})
