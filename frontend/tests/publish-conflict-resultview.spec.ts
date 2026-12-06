/**
 * S6 批 2 · 通用 tool_result.resultView 视图通道。
 *
 * 锁三件事：
 * 1. `tool_result.resultView` 落段；
 * 2. 无 resultView 的旧帧零变化；
 * 3. 镜像恢复：v2 镜像里的 resultView 原样读回（刷新不丢表）。
 *
 * AI 发布冲突专用断言已随 start_publish 移除；`buildPublishConflictView` 仅保留为通用结果视图构造器。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import type { ChatMessage, ToolPart } from '@/types/ai'
import type { ResultView } from '@/types/resultview'
import { mirrorStorageKey } from '@/utils/ai-identity'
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

import { useAiStore } from '@/stores/ai'

const ISSUES = [
  { jobId: 42, defCode: 'CURRENCY', rowKey: 'GLOBAL', severity: 'ERROR' as const, message: '币种精度与主数据不一致' },
  { jobId: 42, defCode: 'TAX_RULE', rowKey: 'PRJ-07', severity: 'ERROR' as const, message: '税率区间重叠' }
]

function buildMessage(toolCallId = 'tc-1'): ChatMessage {
  return {
    id: 'a-1',
    role: 'assistant',
    content: '',
    parts: [
      { kind: 'text', seg: 0, text: '', streaming: false },
      {
        kind: 'tool', seg: 1, toolCallId, name: 'start_export', kind2: 'BACKEND',
        status: 'failed', args: '{"taskId":3}', result: '发布作业已启动（作业 #42）', requiresAction: false
      }
    ],
    reasoning: '',
    toolRuns: [],
    pendingCall: null,
    streaming: false,
    done: true
  }
}

function toolPart(message: ChatMessage, toolCallId: string): ToolPart {
  const part = message.parts.find((item) => item.kind === 'tool' && item.toolCallId === toolCallId)
  expect(part).toBeDefined()
  return part as ToolPart
}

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

  it('镜像恢复：v2 镜像里的 resultView 原样读回（刷新不丢表）', async () => {
    const store = useAiStore()
    const sid = store.sessionId
    const view: ResultView = {
      version: '1.0', id: 'rv-pub', revision: 1, kind: 'table', status: 'ok',
      data: { inline: { rows: ISSUES } },
      columns: [{ key: 'defCode', type: 'string' }, { key: 'rowKey', type: 'string' }, { key: 'message', type: 'string' }],
      fallback: { text: 'i18n:resultview.publishConflict.fallback', format: 'plain' }
    }
    sessionStorage.setItem(mirrorStorageKey(sid), JSON.stringify({
      v: 2,
      savedAt: Date.now(),
      lastRunId: null,
      messages: [{
        ...buildMessage('tc-m'),
        parts: [
          { kind: 'text', seg: 0, text: '', streaming: false },
          {
            kind: 'tool', seg: 1, toolCallId: 'tc-m', name: 'start_export', kind2: 'BACKEND',
            status: 'failed', args: '{"taskId":3}', result: '已启动', reason: '导出作业冲突明细',
            requiresAction: false, resultView: view
          }
        ]
      }]
    }))
    api.history.mockResolvedValue({ sessionId: sid, count: 0, messages: [] })
    api.runsCurrent.mockResolvedValue({
      found: false, runId: null, snapshotStatus: null, pendingEntries: [],
      unresolvedExternal: [], awaitingExternal: false, archiveMaxSeq: '0'
    })

    await store.loadHistory()
    expect(toolPart(store.messages[0] as ChatMessage, 'tc-m').resultView).toEqual(view)
  })
})
