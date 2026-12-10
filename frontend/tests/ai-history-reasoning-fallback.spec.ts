/**
 * AR-12：无 `segments` 的 legacy 历史必须保留所有非空 reasoning/text 段。
 *
 * <p>生产缺陷（修复前）：`buildHistoryMessages` 的 fallback 只取**一个** text-like 段，
 * 因此“正文存在 + reasoningContent 存在”时思考段被丢弃，违反“历史思考有则展示”。
 *
 * <p>本文件只锁 AR-12 的无 segments fallback 矩阵与有 segments 的零影响对照；
 * 不改 `ai-panel-parts-render.spec.ts`（其 AR-12 断言由该文件 owner 收口）。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import type { AiHistoryMessage, ChatMessage, MessagePart } from '@/types/ai'
import { useAiStore } from '@/stores/ai'
import { installIdentityFixture } from './ai-identity-fixture'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  frontendToolResult: vi.fn(),
  reattachRun: vi.fn(),
  chat: vi.fn(),
  feedbackSubmit: vi.fn(),
  confirm: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))

const toolCall = { id: 'call-1', type: 'function', name: 'list_tasks', arguments: '{}' }

function partsOf(entry: AiHistoryMessage): MessagePart[] {
  const store = useAiStore()
  return store.buildHistoryMessages([entry])[0]!.parts
}

function textOf(part: MessagePart): string {
  return part.kind === 'text' || part.kind === 'reasoning' ? part.text : ''
}

beforeEach(() => {
  sessionStorage.clear()
  setActivePinia(createPinia())
  api.health.mockReset()
  api.history.mockReset()
  api.runsCurrent.mockReset()
  api.frontendToolResult.mockReset()
  api.reattachRun.mockReset()
  api.chat.mockReset()
  api.feedbackSubmit.mockReset()
  api.confirm.mockReset()
  api.health.mockResolvedValue({ available: false, code: 'AI_UNAVAILABLE', checkedAt: '2026-01-01T00:00:00Z' })
  api.history.mockResolvedValue({ sessionId: 's-1', messages: [] })
  api.runsCurrent.mockResolvedValue({ found: false })
  installIdentityFixture()
})

describe('AR-12 无 segments fallback：保留所有非空 reasoning/text', () => {
  it('非空 reasoningContent + 非空 text ⇒ reasoning → text，原文与投影均保留', () => {
    const message = useAiStore().buildHistoryMessages([{
      entryId: 'ar12-both', type: 'ASSISTANT', text: '历史答案', reasoningContent: '历史思考'
    }])[0]!

    expect(message.parts.map((part) => part.kind)).toEqual(['reasoning', 'text'])
    expect(message.parts.map((part) => textOf(part))).toEqual(['历史思考', '历史答案'])
    expect(message.parts.map((part) => part.seg)).toEqual([0, 1])
    expect(message.content).toBe('历史答案')
    expect(message.reasoning).toBe('历史思考')
  })

  it('两条 text-like 段均无计时、无 seq、streaming=false（历史已完成轮）', () => {
    const parts = partsOf({
      entryId: 'ar12-no-time', type: 'ASSISTANT', text: '历史答案', reasoningContent: '历史思考', timestamp: 1_790_000_000_000
    })

    for (const part of parts) {
      expect(part).not.toHaveProperty('startedAt')
      expect(part).not.toHaveProperty('endedAt')
      expect(part).not.toHaveProperty('lastFrameAt')
      expect(part).not.toHaveProperty('seq')
      expect(part.kind === 'text' || part.kind === 'reasoning' ? part.streaming : undefined).toBe(false)
    }
  })

  it('只有非空 text ⇒ 仅 text，不创建空 reasoning 卡', () => {
    const parts = partsOf({ entryId: 'ar12-text', type: 'ASSISTANT', text: '只有正文' })

    expect(parts.map((part) => part.kind)).toEqual(['text'])
    expect(textOf(parts[0]!)).toBe('只有正文')
  })

  it('非空 reasoningContent + 空 text ⇒ 只保留 reasoning，不因空正文丢思考', () => {
    const parts = partsOf({ entryId: 'ar12-reasoning', type: 'ASSISTANT', text: '', reasoningContent: '停前思考' })

    expect(parts.map((part) => part.kind)).toEqual(['reasoning'])
    expect(textOf(parts[0]!)).toBe('停前思考')
  })

  it('非空 reasoningContent + 纯空白 text ⇒ 空白正文不算段，仍只保留 reasoning', () => {
    const parts = partsOf({ entryId: 'ar12-blank', type: 'ASSISTANT', text: '   ', reasoningContent: '停前思考' })

    expect(parts.map((part) => part.kind)).toEqual(['reasoning'])
  })

  it('空 text、无 reasoning、无工具（空回复停止态）⇒ 保留一个空 text 占位', () => {
    const message = useAiStore().buildHistoryMessages([{
      entryId: 'ar12-stop',
      type: 'ASSISTANT',
      text: '',
      stopped: true,
      outcome: 'CANCELLED',
      errorCode: 'EMPTY_REPLY',
      errorMessage: '模型没有返回内容。'
    }])[0]!

    expect(message.parts.map((part) => part.kind)).toEqual(['text'])
    expect(textOf(message.parts[0]!)).toBe('')
    expect(message.stopped).toBe(true)
    expect(message.code).toBe('EMPTY_REPLY')
    expect(message.errorCard).not.toBeNull()
  })

  it('reasoning + text + tools ⇒ text-like 段按原顺序在前，工具段依次追加', () => {
    const parts = partsOf({
      entryId: 'ar12-tools',
      type: 'ASSISTANT',
      text: '工具前正文',
      reasoningContent: '工具前思考',
      toolCalls: [toolCall],
      toolCallStates: { 'call-1': { status: 'EXECUTED', outcome: 'ok', kind: 'BACKEND' } }
    })

    expect(parts.map((part) => part.kind)).toEqual(['reasoning', 'text', 'tool'])
    expect(parts.map((part) => part.seg)).toEqual([0, 1, 2])
    expect(parts[2]).toMatchObject({ kind: 'tool', toolCallId: 'call-1', name: 'list_tasks' })
  })

  it('reasoning-only + tools ⇒ reasoning 在前、工具追加，不补空 text', () => {
    const parts = partsOf({
      entryId: 'ar12-reasoning-tool',
      type: 'ASSISTANT',
      text: '',
      reasoningContent: '工具前思考',
      toolCalls: [toolCall],
      toolCallStates: { 'call-1': { status: 'EXECUTED', outcome: 'ok', kind: 'BACKEND' } }
    })

    expect(parts.map((part) => part.kind)).toEqual(['reasoning', 'tool'])
    expect(parts.map((part) => part.seg)).toEqual([0, 1])
  })

  it('有 segments ⇒ segments 段序与真实计时优先，本修复零影响', () => {
    const message = useAiStore().buildHistoryMessages([{
      entryId: 'ar12-segments',
      type: 'ASSISTANT',
      text: '聚合正文',
      reasoningContent: '聚合思考',
      segments: [
        { kind: 'text', text: '段正文', seq: '1' },
        { kind: 'reasoning', text: '段思考', seq: '2', startedAt: '1000', endedAt: '3000', lastFrameAt: '2500' }
      ]
    }])[0]!

    expect(message.parts.map((part) => part.kind)).toEqual(['text', 'reasoning'])
    expect(message.parts.map((part) => textOf(part))).toEqual(['段正文', '段思考'])
    expect(message.parts[1]).toMatchObject({ startedAt: 1_000, endedAt: 3_000, lastFrameAt: 2_500 })
    expect(message.parts.filter((part) => part.kind === 'reasoning')).toHaveLength(1)
  })

  it('不泄露 metadata / runId / reasoningContent 键名或技术说明', () => {
    const message = useAiStore().buildHistoryMessages([{
      entryId: 'ar12-privacy',
      type: 'ASSISTANT',
      text: '历史答案',
      reasoningContent: '历史思考',
      runId: 'run-42',
      metadata: { secret: 'x' }
    } as AiHistoryMessage])[0]!

    const serialized = JSON.stringify(message.parts)
    expect(serialized).not.toContain('reasoningContent')
    expect(serialized).not.toContain('run-42')
    expect(serialized).not.toContain('metadata')
    expect(message.content).toBe('历史答案')
    expect(message.reasoning).toBe('历史思考')
  })
})

describe('AR-12 loadHistory 展示路径', () => {
  it('无 segments 的旧历史同时展示思考与正文，且不触发额外恢复请求', async () => {
    const store = useAiStore()
    api.history.mockResolvedValue({
      sessionId: store.sessionId,
      count: 1,
      messages: [{ type: 'ASSISTANT', text: '历史答案', reasoningContent: '历史思考' }]
    })

    await store.loadHistory()

    const message = store.messages[0] as ChatMessage
    expect(message.parts.map((part) => part.kind)).toEqual(['reasoning', 'text'])
    expect(message.content).toBe('历史答案')
    expect(message.reasoning).toBe('历史思考')
    expect(api.history).toHaveBeenCalledTimes(1)
    expect(api.reattachRun).not.toHaveBeenCalled()
  })
})
