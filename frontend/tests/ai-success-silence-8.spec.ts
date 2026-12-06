/**
 * 轨道E #8：成功静默的回执面。
 *
 * 打开/恢复成功后模型的工具结果只保留短业务事实「已打开任务 #N」；
 * 不再复述页面已就绪 / 已绑定 / 详情已加载 / 可继续执行本页动作 / 无需重复导航。
 * 部分完成（页面已打开但详情仍在加载）保持非成功并给可执行提示。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { executeFrontendTool } from '@/utils/frontend-tools'
import { registerPageHandler, unregisterPageHandler, useWorkspaceStore } from '@/stores/workspace'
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

const BANNED_SUCCESS_SUFFIXES = [
    '页面已就绪',
    '已绑定',
    '详情已加载',
    '可继续执行本页动作',
    '无需重复导航'
]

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

beforeEach(() => {
    setActivePinia(createPinia())
    vi.clearAllMocks()
    mountPageOnPush()
    registerPageHandler('import.nextStep', async () => 'ok')
    registerPageHandler('export.nextStep', async () => 'ok')
    registerPageHandler('import.taskDetailReady', () => true)
    registerPageHandler('export.taskDetailReady', () => true)
})

afterEach(() => {
    unregisterPageHandler('import.nextStep')
    unregisterPageHandler('export.nextStep')
    unregisterPageHandler('import.taskDetailReady')
    unregisterPageHandler('export.taskDetailReady')
})

describe('#8 成功静默', () => {
    it('restore_task 成功只回「已打开任务 #N」', async () => {
        api.getTask.mockResolvedValue({ id: 7, type: 'IMPORT', status: 'IN_PROGRESS', items: [], currentStep: 'UPLOAD' })

        const execution = await executeFrontendTool({ name: 'restore_task', args: { taskId: 7 }, budgetMs: 8_000 })

        expect(execution.outcome).toBe('ok')
        expect(execution.result).toBe('已打开任务 #7')
        for (const suffix of BANNED_SUCCESS_SUFFIXES) {
            expect(execution.result).not.toContain(suffix)
        }
    })

    it('同页 navigate_to 成功同样只回短事实', async () => {
        useWorkspaceStore().enterPage({
            pageId: 'export', page: 'export', taskType: 'EXPORT', step: 'EXPORT', taskId: 9
        })
        api.getTask.mockResolvedValue({ id: 9, type: 'EXPORT', status: 'IN_PROGRESS', items: [], currentStep: 'EXPORT' })

        const execution = await executeFrontendTool({
            name: 'navigate_to', args: { page: 'export', taskId: 9 }, budgetMs: 5_000
        })

        expect(execution.outcome).toBe('ok')
        expect(execution.result).toBe('已打开任务 #9')
        expect(push).not.toHaveBeenCalled()
        for (const suffix of BANNED_SUCCESS_SUFFIXES) {
            expect(execution.result).not.toContain(suffix)
        }
    })

    it('无 taskId 的纯切页成功只回「已打开目标页面」', async () => {
        const execution = await executeFrontendTool({
            name: 'navigate_to', args: { page: 'data' }, budgetMs: 5_000
        })

        expect(execution.outcome).toBe('ok')
        expect(execution.result).toBe('已打开目标页面')
        expect(push).toHaveBeenCalledWith({ name: 'dataBrowser' })
        for (const suffix of BANNED_SUCCESS_SUFFIXES) {
            expect(execution.result).not.toContain(suffix)
        }
    })

    it('详情未就绪保持非成功，只说已打开但详情仍加载', async () => {
        api.getTask.mockResolvedValue({ id: 51, type: 'EXPORT', status: 'IN_PROGRESS', items: [], currentStep: 'EXPORT' })
        registerPageHandler('export.taskDetailReady', () => false)

        const execution = await executeFrontendTool({
            name: 'navigate_to', args: { page: 'export', taskId: 51 }, budgetMs: 10_000
        })

        expect(execution.outcome).toBe('failed')
        expect(execution.availability).toBe('degraded')
        expect(execution.code).toBe('UI_PAGE_NOT_READY')
        expect(execution.result).toContain('已打开任务 #51')
        expect(execution.result).toContain('详情仍在加载')
        expect(execution.result).not.toContain('页面已就绪')
        expect(execution.result).not.toContain('已绑定')
        expect(execution.result).not.toContain('未导航')
        expect(execution.result).not.toContain('未跳转')
    }, 15_000)
})
