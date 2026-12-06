/**
 * R-137（T5）前端任务作用域 ui_event 只读守卫。
 *
 * <p><b>只读守卫</b>：`dispatchUiEvent({type:'cancel_job'})` 在任务只读态（CANCELLED /
 * COMPLETED 且最终作业成功）下必须 fail，不触达 `taskStore.cancelJob`（与 F6 各写入口同构）。
 * 只读判据 = stores/workspace.ts 的 isCurrentTaskReadOnly：
 * - CANCELLED ⇒ 只读；
 * - COMPLETED ⇒ 核导出最终作业（EXPORT→EXPORT 的最新一条 COMPLETED）。
 *
 * <p><b>已删除协议</b>：模型代选/步骤推进事件已退出 `UiEvent` 白名单，运行时不再被受理。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'

const api = vi.hoisted(() => ({
  listJobs: vi.fn()
}))
const taskApi = vi.hoisted(() => ({
  cancelJob: vi.fn()
}))

vi.mock('@/api/tasks', () => ({ tasksApi: {} }))
vi.mock('@/api/jobs', () => ({ jobsApi: { listJobs: api.listJobs } }))
vi.mock('@/router', () => ({ default: { push: vi.fn() }, ROUTE_NAMES: { exportWizard: 'export', importWizard: 'import' } }))
vi.mock('@/stores/task', () => ({
  useTaskStore: () => ({
    resolveWizardRoute: () => ({ name: 'export' }),
    cancelJob: taskApi.cancelJob
  })
}))

import { dispatchUiEvent, useWorkspaceStore } from '@/stores/workspace'

function setTask(workspace: ReturnType<typeof useWorkspaceStore>, status: string, type: 'EXPORT' | 'IMPORT'): void {
  workspace.taskId = '1'
  workspace.taskType = type
  workspace.taskStatus = status as never
}

describe('R-137 · cancel_job 只读守卫（workspace.ts dispatchUiEvent）', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    api.listJobs.mockReset()
    api.listJobs.mockResolvedValue([])
    taskApi.cancelJob.mockReset()
    taskApi.cancelJob.mockResolvedValue({ handled: true, message: '已取消作业 #1' })
  })

  it('CANCELLED 任务：cancel_job 被 fail，不触达取消 API', async () => {
    const workspace = useWorkspaceStore()
    setTask(workspace, 'CANCELLED', 'EXPORT')

    const result = await dispatchUiEvent({ type: 'cancel_job', jobId: 1 })

    expect(result.handled).toBe(false)
    expect(result.message).toContain('任务已结束')
    expect(taskApi.cancelJob).not.toHaveBeenCalled()
  })

  it('COMPLETED + 最终作业成功（EXPORT/EXPORT COMPLETED）：cancel_job 被 fail', async () => {
    const workspace = useWorkspaceStore()
    setTask(workspace, 'COMPLETED', 'EXPORT')
    api.listJobs.mockResolvedValue([{ jobId: 1, jobType: 'EXPORT', status: 'COMPLETED' }])

    const result = await dispatchUiEvent({ type: 'cancel_job', jobId: 1 })

    expect(result.handled).toBe(false)
    expect(result.message).toContain('任务已结束')
    expect(taskApi.cancelJob).not.toHaveBeenCalled()
  })

  it('ACTIVE 任务：cancel_job 交给 taskStore（正控）', async () => {
    const workspace = useWorkspaceStore()
    setTask(workspace, 'ACTIVE', 'EXPORT')

    const result = await dispatchUiEvent({ type: 'cancel_job', jobId: 9 })

    expect(result.handled).toBe(true)
    expect(taskApi.cancelJob).toHaveBeenCalledWith(9)
  })
})

describe('已删除的模型代选/步骤推进事件不再被受理', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    api.listJobs.mockReset()
  })

  it('goto_step / select_defs 落到「未支持的 ui_event」，零业务写入', async () => {
    const workspace = useWorkspaceStore()
    setTask(workspace, 'ACTIVE', 'EXPORT')

    const stepResult = await dispatchUiEvent({ type: 'goto_step', step: 'EXPORT' } as never)
    const defsResult = await dispatchUiEvent({ type: 'select_defs', task: 'export', defCodes: ['A'] } as never)

    expect(stepResult.handled).toBe(false)
    expect(stepResult.message).toContain('未支持的 ui_event')
    expect(defsResult.handled).toBe(false)
    expect(defsResult.message).toContain('未支持的 ui_event')
    expect(workspace.step).toBeNull()
    expect(workspace.selectedDefs).toEqual([])
  })
})
