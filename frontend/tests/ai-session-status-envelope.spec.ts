/**
 * sessionStatus 信封解析 + 发送前拦截（修复：`{success,data:{state}}` 被当作裸三态）。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { installIdentityFixture } from './ai-identity-fixture'

const http = vi.hoisted(() => ({ get: vi.fn(), post: vi.fn(), del: vi.fn(), put: vi.fn() }))

vi.mock('@/api/http', () => ({
    ...http,
    ApiError: class ApiError extends Error {},
    getBlob: vi.fn(),
    FRONTEND_ERROR_CODES: { NETWORK_ERROR: 'NETWORK_ERROR', UNKNOWN_ERROR: 'UNKNOWN_ERROR' }
}))

const api = vi.hoisted(() => ({
    health: vi.fn(),
    tenantUsers: vi.fn(),
    history: vi.fn(),
    runsCurrent: vi.fn(),
    getContext: vi.fn(),
    chat: vi.fn(),
    createSession: vi.fn(),
    deleteHistory: vi.fn(),
    frontendToolResult: vi.fn(),
    confirm: vi.fn(),
    feedbackSubmit: vi.fn(),
    conversationSnapshot: vi.fn(),
    conversationEvents: vi.fn(),
    conversationFeedback: vi.fn(),
    conversationStream: vi.fn()
}))

vi.mock('@/api/ai', async (importOriginal) => {
    const actual = await importOriginal<typeof import('@/api/ai')>()
    return { ...actual, aiApi: { ...actual.aiApi, ...api } }
})

const confirmMock = vi.hoisted(() => vi.fn())

vi.mock('element-plus', async (importOriginal) => {
    const actual = await importOriginal<typeof import('element-plus')>()
    return { ...actual, ElMessageBox: { confirm: confirmMock } }
})

const stubs = {
    'el-alert': true,
    'el-button': { template: '<button><slot /></button>' },
    'el-empty': true,
    'el-icon': { template: '<i><slot /></i>' },
    'el-input': true,
    'el-skeleton': true,
    'el-tag': { template: '<span class="tag"><slot /></span>' },
    FormRenderer: true
}

beforeEach(() => {
    sessionStorage.clear()
    localStorage.clear()
    setActivePinia(createPinia())
    for (const fn of Object.values(api)) {
        fn.mockReset()
    }
    confirmMock.mockReset()
    http.get.mockReset()
    http.post.mockReset()
    http.del.mockReset()
    http.put.mockReset()
    installIdentityFixture({ sessionId: 7001 })
    api.tenantUsers.mockResolvedValue([{ tenantId: 7, users: [{ userId: 71, displayName: 'u' }] }])
    api.conversationSnapshot.mockImplementation(async (conversationId: string) => ({
        tabId: null,
        conversationId,
        version: 1,
        coveredSeq: 0,
        activeRunId: null,
        runStatus: 'IDLE',
        messages: [],
        pendingCards: []
    }))
    api.conversationFeedback.mockResolvedValue({})
    api.conversationEvents.mockResolvedValue({ status: 'OK', events: [], highSeq: 0, lowSeq: 1 })
    api.conversationStream.mockImplementation(() => new Promise(() => {}))
})

describe('sessionStatus 信封', () => {
    it('envelope EXPIRED 解析为三态而非原始信封', async () => {
        const { sessionStatus } = await import('@/api/ai')
        http.get.mockResolvedValue({ success: true, data: { state: 'EXPIRED' } })

        await expect(sessionStatus('7001')).resolves.toBe('EXPIRED')

        http.get.mockResolvedValue({ success: true, data: { state: 'bogus' } })
        await expect(sessionStatus('7001')).resolves.toBe('UNKNOWN')
    })

    it('信封 EXPIRED 时发送被拦截：不调用 chat、输入保留', async () => {
        const { default: AiPanel } = await import('@/components/AiPanel/AiPanel.vue')
        api.health.mockResolvedValue({
            available: true, code: 'OK', model: 'm', baseUrl: 'b', memoryBackend: 'redis', sessionTtl: '1h',
            frontendToolTimeoutSeconds: 120, suspendPoolSize: 4, heldSessions: 0,
            sessionLockRenewals: 0, instanceId: 'i', checkedAt: '2026-01-01T00:00:00Z'
        })
        api.history.mockResolvedValue({ sessionId: '7001', count: 0, messages: [] })
        api.runsCurrent.mockResolvedValue({ found: false, runId: null, awaitingExternal: false, pendingEntries: [] })
        api.getContext.mockRejectedValue(new Error('no context'))
        let statusCalls = 0
        http.get.mockImplementation((url: string) => {
            if (url.includes('/session/')) {
                statusCalls += 1
                // 挂载期先 ALIVE（允许发送按钮可用）；发送前检查再返回 EXPIRED（信封）。
                return Promise.resolve({
                    success: true,
                    data: { state: statusCalls === 1 ? 'ALIVE' : 'EXPIRED' }
                })
            }
            return Promise.resolve({})
        })
        confirmMock.mockRejectedValueOnce('cancel')

        const wrapper = mount(AiPanel, { global: { stubs } })
        await flushPromises()
        const { useAiStore } = await import('@/stores/ai')
        const messagesBefore = useAiStore().messages.length
        // 模拟本地状态尚未得知过期（被动检查已过一次）：发送前守卫必须自己再查一次。
        useAiStore().clearSessionExpiryState()
        await flushPromises()
        await wrapper.find('[data-testid="composer-input"]').setValue('不应发出的草稿')
        await wrapper.find('[data-testid="send-btn"]').trigger('click')
        await flushPromises()

        expect(confirmMock).toHaveBeenCalledTimes(1)
        expect(useAiStore().messages.length).toBe(messagesBefore)
        expect(useAiStore().sessionExpiryState).toBe('expired')
        expect(api.chat).not.toHaveBeenCalled()
        expect(http.post).not.toHaveBeenCalledWith(expect.stringContaining('/ai/chat'), expect.anything(), expect.anything())
        expect((wrapper.find('[data-testid="composer-input"]').element as HTMLTextAreaElement).value)
            .toBe('不应发出的草稿')
        wrapper.unmount()
    })

    it('裸 EXPIRED 字符串/非法载荷 → UNKNOWN', async () => {
        const { sessionStatus } = await import('@/api/ai')

        http.get.mockResolvedValue('EXPIRED')
        await expect(sessionStatus('7001')).resolves.toBe('UNKNOWN')

        http.get.mockResolvedValue({ success: true, data: { state: 123 } })
        await expect(sessionStatus('7001')).resolves.toBe('UNKNOWN')
    })
})
