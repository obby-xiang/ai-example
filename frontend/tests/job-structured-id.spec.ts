import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import type { AiHistoryMessage, ChatMessage, ToolPart } from '@/types/ai'
import { useAiStore } from '@/stores/ai'
import { registerPageHandler, unregisterPageHandler } from '@/stores/workspace'
import { useTaskStore } from '@/stores/task'
import { jobIdOfToolResult } from '@/utils/parts'

const api = vi.hoisted(() => ({
  getTask: vi.fn(),
  getFiles: vi.fn(),
  selectDefs: vi.fn(),
  setCondition: vi.fn(),
  goToStep: vi.fn(),
  downloadFile: vi.fn(),
  listJobs: vi.fn(),
  getIssues: vi.fn(),
  getJob: vi.fn(),
  openTaskEvents: vi.fn(),
  listDefinitions: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn()
}))

vi.mock('@/api/tasks', () => ({ tasksApi: api }))
vi.mock('@/api/jobs', () => ({ jobsApi: api }))
vi.mock('@/api/definitions', () => ({ definitionsApi: api }))
vi.mock('@/api/ai', () => ({
  aiApi: {
    health: vi.fn(),
    history: api.history,
    runsCurrent: api.runsCurrent,
    getContext: vi.fn().mockResolvedValue({ source: 'none' }),
    chat: vi.fn(),
    frontendToolResult: vi.fn(),
    reattachRun: vi.fn(),
    feedbackSubmit: vi.fn(),
    confirm: vi.fn(),
    deleteHistory: vi.fn().mockResolvedValue({})
  }
}))
vi.mock('element-plus', () => ({
  ElMessage: { error: vi.fn(), warning: vi.fn(), success: vi.fn(), info: vi.fn() }
}))

type StartTool = 'start_export'

function streamingMessage(): ChatMessage {
  return {
    id: 'a-job',
    role: 'assistant',
    content: '',
    parts: [],
    reasoning: '',
    toolRuns: [],
    pendingCall: null,
    streaming: true,
    done: false
  }
}

function feedJobResult(
  store: ReturnType<typeof useAiStore>,
  name: StartTool,
  structured: Record<string, unknown>,
  seq = '1',
  result = '作业已启动（作业 #999），进度由页面展示'
): void {
  store.handleFrame({
    type: 'tool_start', toolCallId: `c-${seq}`, name, kind: 'CONFIRM', args: '{"taskId":"7"}', runId: 'run-job', seq
  })
  store.handleFrame({
    type: 'tool_result', toolCallId: `c-${seq}`, name, kind: 'CONFIRM', executed: true,
    outcome: 'ok', result, target: { taskId: '7', ...structured }, runId: 'run-job', seq: String(Number(seq) + 1)
  })
}

beforeEach(() => {
  sessionStorage.clear()
  setActivePinia(createPinia())
  vi.clearAllMocks()
  api.listJobs.mockResolvedValue([])
  api.getIssues.mockResolvedValue({ content: [] })
  api.openTaskEvents.mockReturnValue({ onopen: null, onerror: null, readyState: 1, close: vi.fn() })
})

describe('作业 ID 只走结构化事实', () => {
  it.each([
    ['start_export', 'export.syncJob', '12'],
    ['start_export', 'export.syncJob', '9007199254740993']
  ] as const)('%s 使用 target.jobId 而不是展示文本', (name, handlerName, jobId) => {
    const handler = vi.fn().mockResolvedValue('ok')
    registerPageHandler(handlerName, handler)
    vi.spyOn(useTaskStore(), 'watchPublishOutcome').mockReturnValue(() => {})
    const store = useAiStore()
    store.messages = [streamingMessage()]

    feedJobResult(store, name, { jobId })

    expect(handler).toHaveBeenCalledWith(expect.objectContaining({ taskId: '7', jobId }))
    unregisterPageHandler(handlerName)
  })

  it('旧回执没有结构化 jobId 时不从中文文本反解', () => {
    const handler = vi.fn()
    registerPageHandler('export.syncJob', handler)
    const store = useAiStore()
    store.messages = [streamingMessage()]

    feedJobResult(store, 'start_export', {}, '1', '导出作业已启动（作业 #12）')

    expect(handler).not.toHaveBeenCalled()
    expect(jobIdOfToolResult('导出作业已启动（作业 #12）', {})).toBeNull()
    unregisterPageHandler('export.syncJob')
  })

  it.each([null, 0, -1, 1.5, 'abc', Number.MAX_SAFE_INTEGER + 1])('非法 jobId=%s 时不回退文本或误关联', async (jobId) => {
    const handler = vi.fn()
    registerPageHandler('export.syncJob', handler)
    const store = useAiStore()
    store.messages = [streamingMessage()]

    feedJobResult(store, 'start_export', { jobId }, '1', '导出作业已启动（作业 #41）')
    await flushPromises()

    expect(handler).not.toHaveBeenCalled()
    unregisterPageHandler('export.syncJob')
  })

  it('重复和迟到回执不串到别的作业', () => {
    const handler = vi.fn().mockResolvedValue('ok')
    registerPageHandler('export.syncJob', handler)
    const store = useAiStore()
    store.messages = [streamingMessage()]

    feedJobResult(store, 'start_export', { jobId: '12' }, '1')
    feedJobResult(store, 'start_export', { jobId: '13' }, '3')
    feedJobResult(store, 'start_export', { jobId: '99' }, '1')
    feedJobResult(store, 'start_export', { jobId: '98' }, '2')

    expect(handler).toHaveBeenCalledTimes(2)
    expect(handler.mock.calls.map(([args]) => args.jobId)).toEqual(['12', '13'])
    unregisterPageHandler('export.syncJob')
  })

  it('history 投影保留结构化 target，旧 history 缺字段时不补造', () => {
    const store = useAiStore()
    const entry: AiHistoryMessage = {
      type: 'ASSISTANT',
      text: '',
      runId: 'run-history-job',
      segments: [{ kind: 'tool', toolCallId: 'c-history', seq: '0' }],
      toolCalls: [{ id: 'c-history', type: 'function', name: 'start_export', arguments: '{"taskId":"7"}' }],
      toolCallStates: {
        'c-history': {
          status: 'EXECUTED', outcome: 'ok', kind: 'CONFIRM',
          target: { taskId: '7', jobId: '41' }
        }
      }
    }
    const response: AiHistoryMessage = {
      type: 'TOOL', text: '',
      toolResponses: [{ id: 'c-history', name: 'start_export', responseData: '导出作业已启动（作业 #999）' }]
    }

    const messages = store.buildHistoryMessages([entry, response])
    const part = messages[0]?.parts.find((item): item is ToolPart => item.kind === 'tool')

    expect(part?.target).toEqual({ taskId: '7', jobId: '41' })
    expect(part?.result).toBe('导出作业已启动（作业 #999）')

    const legacy = store.buildHistoryMessages([{
      ...entry,
      toolCallStates: { 'c-history': { status: 'EXECUTED', outcome: 'ok', kind: 'CONFIRM' } }
    }, response])
    const legacyPart = legacy[0]?.parts.find((item): item is ToolPart => item.kind === 'tool')
    expect(legacyPart?.target).toBeUndefined()
  })

})
