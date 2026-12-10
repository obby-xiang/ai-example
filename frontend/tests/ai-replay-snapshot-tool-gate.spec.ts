/**
 * 恢复后的工具执行闸门（快照 + claim 口径）。
 *
 * <h2>锁住</h2>
 * <ol>
 * <li>恢复以快照为准：本地仍 `running` 的段由快照回执直接落 `succeeded`，执行器零调用；</li>
 * <li>快照之后的新请求只有 claim=WON 执行；LOST/STALE/CANCELLED 不执行、不写 running、不回灌。</li>
 * </ol>
 * 旧的“按 pendingEntries 逐条对账 + navigate_to 白名单”口径已随恢复算法删除。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import type { AiRunCurrent, ChatMessage, ToolPart } from '@/types/ai'
import { useAiStore } from '@/stores/ai'
import { installIdentityFixture } from './ai-identity-fixture'
import { FakeLockManager } from './tab-ownership-fixtures'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  uiSnapshot: vi.fn(),
  reissueFrontendToolRequests: vi.fn(),
  frontendToolClaim: vi.fn(),
  reattachRun: vi.fn(),
  chat: vi.fn(),
  cancel: vi.fn(),
  deleteHistory: vi.fn(),
  frontendToolResult: vi.fn(),
  confirm: vi.fn(),
  feedbackSubmit: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))

const frontendTools = vi.hoisted(() => ({ executeFrontendTool: vi.fn() }))
vi.mock('@/utils/frontend-tools', async (importOriginal) => ({
  ...(await importOriginal<object>()) as object,
  executeFrontendTool: frontendTools.executeFrontendTool
}))

function toolPart(message: ChatMessage, toolCallId: string): ToolPart | undefined {
  return message.parts.find((item): item is ToolPart => item.kind === 'tool' && item.toolCallId === toolCallId)
}

function requestFrame(toolCallId: string, name: string, runId: string, seq = '41', executionToken = 'tok-gate') {
  return {
    type: 'frontend_tool_request' as const,
    toolCallId,
    name,
    args: '{"defCodes":["A"]}',
    timeoutSeconds: 120,
    runId,
    executionToken,
    seq
  }
}

function current(overrides: Partial<AiRunCurrent> = {}): AiRunCurrent {
  return {
    found: true,
    runId: 'run-gate',
    snapshotStatus: 'RUNNING',
    pendingEntries: [],
    unresolvedExternal: [],
    awaitingExternal: false,
    runEpoch: '1',
    snapshotVersion: '1',
    coveredSeq: '40',
    ...overrides
  }
}

function view(over: Record<string, unknown> = {}) {
  return {
    runId: 'run-gate',
    sessionId: 's-gate',
    runEpoch: '1',
    snapshotVersion: '1',
    coveredSeq: '40',
    status: 'RUNNING',
    parts: [{kind: 'text', text: '好', seq: '1'}],
    pending: [],
    terminal: null,
    ...over
  }
}

/** 造本轮宿主（用户提问 + 未收尾助手消息）。 */
function seedHost(store: ReturnType<typeof useAiStore>, runId: string): ChatMessage {
  const user: ChatMessage = {
    id: 'u-1',
    role: 'user',
    content: '把这一步推进下去',
    parts: [{ kind: 'text', seg: 0, text: '把这一步推进下去', seq: '1', streaming: false }],
    reasoning: '',
    toolRuns: [],
    pendingCall: null,
    streaming: false,
    done: true
  }
  store.messages.push(user)
  const host = store.appendAssistantMessage('')
  host.runId = runId
  host.parts = [{ kind: 'text', seg: 0, text: '好', seq: '1', streaming: true }]
  return host
}

beforeEach(() => {
  sessionStorage.clear()
  Object.defineProperty(navigator, 'locks', { value: new FakeLockManager(), configurable: true })
  setActivePinia(createPinia())
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.history.mockResolvedValue({ sessionId: 'x', count: 0, messages: [] })
  api.runsCurrent.mockResolvedValue(current())
  api.uiSnapshot.mockResolvedValue(view())
  api.reissueFrontendToolRequests.mockResolvedValue({reissued: []})
  api.frontendToolResult.mockResolvedValue({})
  api.cancel.mockResolvedValue({ cancelled: true, alreadyCancelled: false })
  api.deleteHistory.mockResolvedValue({})
  api.reattachRun.mockImplementation(() => new Promise(() => {}))
  api.chat.mockImplementation(() => new Promise(() => {}))
  frontendTools.executeFrontendTool.mockReset()
  installIdentityFixture()
})

afterEach(() => {
  useAiStore().adoptFreshSession()
  Object.defineProperty(navigator, 'locks', { value: undefined, configurable: true })
})

describe('恢复后的工具执行闸门', () => {
  it('本地段仍 running + 快照已执行 ⇒ 段由快照落 succeeded，执行器零调用、零回灌', async () => {
    const store = useAiStore()
    store.sessionId = 's-gate'
    const host = seedHost(store, 'run-gate')
    store.upsertToolPart(host, {
      toolCallId: 'tc-step',
      name: 'download_export_files',
      kind2: 'FRONTEND',
      status: 'running',
      args: '{"defCodes":["A"]}',
      requiresAction: false
    })
    const localTool = toolPart(host, 'tc-step')
    if (localTool) {
      localTool.seq = '2'
    }

    api.uiSnapshot.mockResolvedValue(view({
      parts: [
        {kind: 'text', text: '好', seq: '1'},
        {
          kind: 'tool',
          toolCallId: 'tc-step',
          seq: '2',
          tool: {
            name: 'download_export_files',
            kind: 'FRONTEND',
            args: '{"defCodes":["A"]}',
            status: 'FRONTEND_RESULT',
            outcome: 'ok',
            executed: true,
            result: '已推进'
          }
        }
      ],
      pending: [{
        batchIndex: 0,
        toolCallId: 'tc-step',
        name: 'download_export_files',
        kind: 'FRONTEND',
        args: '{"defCodes":["A"]}',
        status: 'FRONTEND_RESULT',
        outcome: 'ok',
        result: '已推进',
        executed: true,
        req: true,
        claimedAtMs: '0',
        claimedEpoch: '0'
      }]
    }))

    await store.restoreSuspendedSnapshot(() => true)

    expect(frontendTools.executeFrontendTool).not.toHaveBeenCalled()
    expect(api.frontendToolResult).not.toHaveBeenCalled()
    expect(toolPart(host, 'tc-step')).toMatchObject({status: 'succeeded', result: '已推进'})
  })

  it('快照之后的新请求 claim LOST ⇒ 不执行、不写 running、不回灌', async () => {
    const store = useAiStore()
    store.sessionId = 's-gate'
    const host = seedHost(store, 'run-gate')
    api.uiSnapshot.mockResolvedValue(view({
      parts: [
        {kind: 'text', text: '好', seq: '1'},
        {
          kind: 'tool',
          toolCallId: 'tc-cond',
          seq: '2',
          tool: {name: 'download_export_files', kind: 'FRONTEND', args: '{"defCodes":["A"]}', status: 'PENDING', executed: false}
        }
      ],
      pending: [{
        batchIndex: 0,
        toolCallId: 'tc-cond',
        name: 'download_export_files',
        kind: 'FRONTEND',
        args: '{"defCodes":["A"]}',
        status: 'PENDING',
        req: true,
        executed: false,
        claimedAtMs: '0',
        claimedEpoch: '0'
      }]
    }))
    await store.restoreSuspendedSnapshot(() => true)
    api.frontendToolClaim.mockResolvedValue({outcome: 'LOST', won: false, runId: 'run-gate', toolCallId: 'tc-cond'})

    store.handleFrame(requestFrame('tc-cond', 'download_export_files', 'run-gate', '41') as never)

    await vi.waitFor(() => expect(api.frontendToolClaim).toHaveBeenCalledTimes(1))
    await Promise.resolve()
    expect(frontendTools.executeFrontendTool).not.toHaveBeenCalled()
    expect(api.frontendToolResult).not.toHaveBeenCalled()
    expect(toolPart(host, 'tc-cond')?.status).toBe('pending')
  })
})
