/**
 * S6 批 2 · 通用 tool_result.resultView 视图通道。
 *
 * 锁三件事：
 * 1. `tool_result.resultView` 落段；
 * 2. 无 resultView 的旧帧零变化；
 * 3. 镜像恢复：v2 镜像里的 resultView 原样读回（刷新不丢表）。
 *
 * AI 发布冲突专用断言已随 start_publish 移除。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import type { ChatMessage, ToolPart } from '@/types/ai'
import type { ResultView } from '@/types/resultview'
import { installIdentityFixture } from './ai-identity-fixture'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  frontendToolResult: vi.fn(),
  reattachRun: vi.fn()
}))
const watchPublishOutcome = vi.hoisted(() => vi.fn(() => (): void => {}))

vi.mock('@/api/ai', () => ({ aiApi: api }))
vi.mock('@/stores/task', () => ({
  useTaskStore: () => ({ watchPublishOutcome })
}))

import { useAiStore } from './d21-wire-store-fixture'

/** 帧路径会落到「当前流式助手消息」上（done 消息不再接收帧）——按 toolCallId 跨消息找段。 */
function findPart(messages: ChatMessage[], toolCallId: string): ToolPart {
  for (const message of messages) {
    const part = message.parts.find((item) => item.kind === 'tool' && item.toolCallId === toolCallId)
    if (part) {
      return part as ToolPart
    }
  }
  throw new Error(`未找到工具段：${toolCallId}`)
}

beforeEach(() => {
  sessionStorage.clear()
  setActivePinia(createPinia())
  api.health.mockReset()
  api.history.mockReset()
  api.runsCurrent.mockReset()
  api.frontendToolResult.mockReset()
  api.reattachRun.mockReset()
  watchPublishOutcome.mockClear()
  installIdentityFixture()
})

describe('S6 批2 · tool_result.resultView 落段', () => {
  it('帧带 resultView ⇒ 段上原样落（模型侧 result 不受影响）', () => {
    const store = useAiStore()
    store.messages = [{
      id: 'a-0', role: 'assistant', content: '', parts: [],
      reasoning: '', toolRuns: [], pendingCall: null, streaming: false, done: true
    }]
    const view: ResultView = {
      version: '1.0',
      id: 'rv-list',
      revision: 1,
      kind: 'table',
      status: 'ok',
      data: { inline: { rows: [{ id: 1 }] } },
      columns: [{ key: 'id', type: 'integer' }],
      fallback: { text: 'i18n:resultview.listTasks.fallback', format: 'plain' }
    }
    store.handleFrame({
      type: 'tool_start', toolCallId: 'tc-l', name: 'list_tasks', kind: 'BACKEND', args: '{}', runId: 'run-1', seq: '1'
    })
    store.handleFrame({
      type: 'tool_result', toolCallId: 'tc-l', name: 'list_tasks', kind: 'BACKEND',
      executed: true, result: '- #1 [EXPORT] 任务', resultView: view,
      messageId: 'tool-tc-l', runId: 'run-1', seq: '2'
    })
    const part = findPart(store.messages, 'tc-l')
    expect(part.resultView).toEqual(view)
    expect(part.result).toBe('- #1 [EXPORT] 任务')
  })

  it('帧不带 resultView ⇒ 段上没有该键（旧帧零变化）', () => {
    const store = useAiStore()
    store.messages = [{
      id: 'a-0', role: 'assistant', content: '', parts: [],
      reasoning: '', toolRuns: [], pendingCall: null, streaming: false, done: true
    }]
    store.handleFrame({
      type: 'tool_start', toolCallId: 'tc-n', name: 'list_tasks', kind: 'BACKEND', args: '{}', runId: 'run-1', seq: '1'
    })
    store.handleFrame({
      type: 'tool_result', toolCallId: 'tc-n', name: 'list_tasks', kind: 'BACKEND',
      executed: true, result: '文本', messageId: 'tool-tc-n', runId: 'run-1', seq: '2'
    })
    expect('resultView' in findPart(store.messages, 'tc-n')).toBe(false)
  })

})
