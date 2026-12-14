import { beforeEach, describe, expect, it, vi } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { createPinia, setActivePinia } from 'pinia'

import { applyFrameToParts } from '@/utils/parts'
import { useAiStore } from '@/stores/ai'
import type { ChatMessage } from '@/types/ai'
import { aiApi } from '../src/api/ai'

const api = vi.hoisted(() => ({
    confirm: vi.fn(),
    // 决策成功后 store 会尝试重连收流；桩件保持"在跑"，避免测试等待真实 SSE。
    reattachRun: vi.fn(() => new Promise(() => {}))
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))

beforeEach(() => {
    sessionStorage.clear()
    setActivePinia(createPinia())
    api.confirm.mockReset()
    api.reattachRun.mockClear()
})

const source = (path: string) => readFileSync(resolve(process.cwd(), path), 'utf8')

describe('B3d-g1 版本化确认与旧恢复入口退出', () => {
    it('legacy resume endpoint and client are removed', () => {
        expect(Object.prototype.hasOwnProperty.call(aiApi, 'resumeRun')).toBe(false)
        expect(source('src/api/ai.ts')).not.toContain('resumeRun')
        expect(source('src/api/ai.ts')).not.toContain('/resume')
        expect(source('src/stores/ai.ts')).not.toContain('aiApi.resumeRun')
    })

    it('store sends the versioned confirm contract from real card facts', () => {
        const store = source('src/stores/ai.ts')
        expect(store).toContain('conversationId: this.sessionId')
        expect(store).toContain('targetPart?.cardId ?? recoveryCard?.cardId')
        expect(store).toContain('targetPart?.cardVersion ?? recoveryCard?.cardVersion')
        expect(store).toContain("decision: approved ? 'APPROVE' : 'REJECT'")
        expect(store).not.toContain('expectedVersion: 1')
    })
})

describe('B3d-g2 实时首张确认卡的 cardId/cardVersion 全链传递', () => {
    function makeMessage(): ChatMessage {
        return {
            id: 'a-live',
            role: 'assistant',
            content: '',
            parts: [{ kind: 'text', seg: 0, text: '', streaming: true }],
            reasoning: '',
            toolRuns: [],
            pendingCall: null,
            streaming: true,
            done: false
        }
    }

    it('sse confirm_request 类型声明 cardId 与 cardVersion', () => {
        const sse = source('src/types/sse.ts')
        expect(sse).toMatch(/cardId\??:\s*string/)
        expect(sse).toMatch(/cardVersion\??:\s*number/)
    })

    it('confirm_request 帧把真实 cardId/cardVersion 写入 ToolPart', () => {
        const message = makeMessage()
        applyFrameToParts(message, {
            type: 'confirm_request',
            toolCallId: 'call-live',
            name: 'start_export',
            args: '{"taskId":7}',
            cardId: 'tool:call-live',
            cardVersion: 7
        } as never)

        const part = message.parts.find(
            (item) => item.kind === 'tool' && item.toolCallId === 'call-live'
        )
        expect(part).toBeDefined()
        const tool = part as Extract<ChatMessage['parts'][number], { kind: 'tool' }>
        expect(tool.status).toBe('pending')
        expect(tool.cardId).toBe('tool:call-live')
        expect(tool.cardVersion).toBe(7)
    })

    it('无 recoveryEntriesByRun 条目时仍以实时帧的真实版本提交', async () => {
        api.confirm.mockResolvedValue({})
        const store = useAiStore()
        store.sessionId = 'sess-live'
        store.handleFrame({
            type: 'start',
            runId: 'run-live',
            sessionId: 'sess-live',
            seq: '1'
        } as never)
        store.appendAssistantMessage()
        store.handleFrame({
            type: 'confirm_request',
            toolCallId: 'call-live',
            name: 'start_export',
            args: '{"taskId":7}',
            cardId: 'tool:call-live',
            cardVersion: 7,
            seq: '2'
        } as never)

        await store.confirm(true, undefined, 'call-live')

        expect(api.confirm).toHaveBeenCalledTimes(1)
        const payload = api.confirm.mock.calls[0]?.[0] as {
            cardId?: string
            expectedVersion?: number
        }
        expect(payload.cardId).toBe('tool:call-live')
        expect(payload.expectedVersion).toBe(7)
    })
})
