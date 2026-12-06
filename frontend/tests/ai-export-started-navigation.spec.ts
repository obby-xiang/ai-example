/**
 * #2 成功导航：`start_export` 真实成功取得作业号后，只导航一次；成功静默，
 * 导航失败只说“作业已启动，但页面未能打开”。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { ElMessage } from 'element-plus'
import { applyLocale } from '@/locales'

const routerMock = vi.hoisted(() => ({
    currentRoute: {value: {name: 'tasks', query: {} as Record<string, unknown>}},
    push: vi.fn(async (): Promise<unknown> => undefined)
}))

vi.mock('@/router', () => ({
    default: routerMock,
    ROUTE_NAMES: {exportWizard: 'export-wizard'}
}))
vi.mock('element-plus', () => ({
    ElMessage: {error: vi.fn(), warning: vi.fn(), success: vi.fn(), info: vi.fn()}
}))

import { useAiStore } from '@/stores/ai'

beforeEach(() => {
    setActivePinia(createPinia())
    vi.clearAllMocks()
    routerMock.currentRoute.value = {name: 'tasks', query: {}}
    routerMock.push.mockResolvedValue(undefined)
})

describe('export_started 导航去重', () => {
    it('同一 toolCallId 只导航一次，成功静默', async () => {
        const store = useAiStore()

        store.navigateExportStartedOnce('call-a1', '7')
        store.navigateExportStartedOnce('call-a1', '7')
        await flushPromises()

        expect(routerMock.push).toHaveBeenCalledTimes(1)
        expect(routerMock.push).toHaveBeenCalledWith({name: 'export-wizard', query: {taskId: '7'}})
        expect(ElMessage.warning).not.toHaveBeenCalled()
    })

    it('不同 toolCallId 各自导航一次', async () => {
        const store = useAiStore()

        store.navigateExportStartedOnce('call-b1', '7')
        store.navigateExportStartedOnce('call-b2', '7')
        await flushPromises()

        expect(routerMock.push).toHaveBeenCalledTimes(2)
    })

    it('已停在同一任务时不再重复导航', async () => {
        routerMock.currentRoute.value = {name: 'export-wizard', query: {taskId: '7'}}
        const store = useAiStore()

        store.navigateExportStartedOnce('call-c1', '7')
        await flushPromises()

        expect(routerMock.push).not.toHaveBeenCalled()
    })

    it('导航失败只提示“作业已启动，但页面未能打开”', async () => {
        routerMock.push.mockResolvedValue({type: 16})
        const store = useAiStore()

        store.navigateExportStartedOnce('call-d1', '7')
        await flushPromises()

        expect(ElMessage.warning).toHaveBeenCalledWith('作业已启动，但页面未能打开')
    })

    it('英文环境使用英文失败文案', async () => {
        applyLocale('en-US')
        routerMock.push.mockResolvedValue({type: 16})
        const store = useAiStore()

        store.navigateExportStartedOnce('call-e1', '7')
        await flushPromises()

        expect(ElMessage.warning).toHaveBeenCalledWith('The job has started, but the page could not be opened')
    })
})
