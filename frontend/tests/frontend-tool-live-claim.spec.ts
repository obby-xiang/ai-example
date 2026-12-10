/**
 * 自动前端工具的 live 认领协议：
 * 1) 快照覆盖范围内（seq <= coveredSeq）的重投帧零执行；
 * 2) 快照之后的新请求只有 claim=WON 执行，LOST/STALE/CANCELLED 一律不执行；
 * 3) 本地已有结果只重发、不重复执行，回灌携带同一 executionToken。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import type { AiRunCurrent, ChatMessage, UiSnapshotView } from '@/types/ai'
import { useAiStore } from '@/stores/ai'
import { installIdentityFixture } from './ai-identity-fixture'

const api = vi.hoisted(() => ({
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
  getContext: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))

const frontendTools = vi.hoisted(() => ({ executeFrontendTool: vi.fn() }))
vi.mock('@/utils/frontend-tools', async (importOriginal) => ({
  ...(await importOriginal<object>()) as object,
  executeFrontendTool: frontendTools.executeFrontendTool
}))

const RUN = 'run-claim'
const SUCCESS = {ok: true, outcome: 'ok' as const, availability: 'ok' as const, result: '已执行'}

function runCurrent(): AiRunCurrent {
  return {
    found: true,
    runId: RUN,
    snapshotStatus: 'SUSPENDED',
    pendingEntries: [],
    unresolvedExternal: [],
    awaitingExternal: true,
    runEpoch: '3',
    snapshotVersion: '9',
    coveredSeq: '40'
  }
}

function snapshot(over: Record<string, unknown> = {}): UiSnapshotView {
  return {
    runId: RUN,
    sessionId: 's-claim',
    runEpoch: '3',
    snapshotVersion: '9',
    coveredSeq: '40',
    status: 'SUSPENDED',
    parts: [{kind: 'text', text: '权威正文', seq: '10'}],
    pending: [],
    terminal: null,
    ...over
  } as UiSnapshotView
}

function autoSnapshot(over: Record<string, unknown> = {}): UiSnapshotView {
  return snapshot({
    parts: [
      {kind: 'text', text: '权威正文', seq: '10'},
      {
        kind: 'tool',
        toolCallId: 'tc-auto',
        seq: '11',
        tool: {
          name: 'download_export_files',
          kind: 'FRONTEND',
          args: '{"defCodes":["A"]}',
          status: 'PENDING',
          executed: false,
          result: null
        }
      }
    ],
    pending: [{
      batchIndex: 0,
      toolCallId: 'tc-auto',
      name: 'download_export_files',
      kind: 'FRONTEND',
      args: '{"defCodes":["A"]}',
      status: 'PENDING',
      req: true,
      executed: false,
      claimedAtMs: '0',
      claimedEpoch: '0'
    }],
    ...over
  })
}

function requestFrame(toolCallId: string, seq: string) {
  return {
    type: 'frontend_tool_request' as const,
    runId: RUN,
    toolCallId,
    name: 'download_export_files',
    args: '{"defCodes":["A"]}',
    timeoutSeconds: 120,
    seq
  }
}

function user(): ChatMessage {
  return {
    id: 'u-claim',
    role: 'user',
    content: '继续',
    parts: [{kind: 'text', seg: 0, text: '继续', streaming: false}],
    reasoning: '',
    toolRuns: [],
    pendingCall: null,
    streaming: false,
    done: true
  }
}

async function restoredStore() {
  const store = useAiStore()
  store.sessionId = 's-claim'
  store.historyLoaded = true
  store.messages = [user()]
  api.runsCurrent.mockResolvedValue(runCurrent())
  api.uiSnapshot.mockResolvedValue(autoSnapshot())
  api.reissueFrontendToolRequests.mockResolvedValue({reissued: 1})
  await store.restoreSuspendedSnapshot(() => true)
  return store
}

beforeEach(() => {
  sessionStorage.clear()
  localStorage.clear()
  setActivePinia(createPinia())
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.history.mockResolvedValue({sessionId: 's-claim', count: 0, messages: []})
  api.reattachRun.mockImplementation(() => new Promise(() => {}))
  api.frontendToolResult.mockResolvedValue({accepted: true, duplicate: false, executed: true})
  frontendTools.executeFrontendTool.mockReset()
  frontendTools.executeFrontendTool.mockResolvedValue(SUCCESS)
  installIdentityFixture()
})

describe('自动前端工具 live 认领', () => {
  it('seq <= coveredSeq 的请求帧零执行、零认领', async () => {
    const store = await restoredStore()
    store.handleFrame(requestFrame('tc-auto', '40') as never)
    await Promise.resolve()
    await Promise.resolve()

    expect(api.frontendToolClaim).not.toHaveBeenCalled()
    expect(frontendTools.executeFrontendTool).not.toHaveBeenCalled()
    expect(api.frontendToolResult).not.toHaveBeenCalled()
  })

  it('快照之后的新请求：claim WON 才执行，回灌携带同一 executionToken', async () => {
    const store = await restoredStore()
    api.frontendToolClaim.mockResolvedValue({result: 'WON', runId: RUN, toolCallId: 'tc-auto'})

    store.handleFrame(requestFrame('tc-auto', '41') as never)

    await vi.waitFor(() => expect(api.frontendToolResult).toHaveBeenCalledTimes(1))
    expect(api.frontendToolClaim).toHaveBeenCalledWith(expect.objectContaining({
      runId: RUN,
      runEpoch: '3',
      toolCallId: 'tc-auto'
    }))
    expect(frontendTools.executeFrontendTool).toHaveBeenCalledTimes(1)
    const claimToken = api.frontendToolClaim.mock.calls[0]?.[0]?.executionToken
    expect(typeof claimToken).toBe('string')
    expect(api.frontendToolResult).toHaveBeenCalledWith(
      expect.objectContaining({toolCallId: 'tc-auto', executionToken: claimToken}),
      expect.objectContaining({headers: expect.any(Object)})
    )
  })

  it('claim LOST/STALE/CANCELLED 一律不执行、不回灌', async () => {
    const store = await restoredStore()
    api.frontendToolClaim
      .mockResolvedValueOnce({result: 'LOST', runId: RUN, toolCallId: 'tc-lost'})
      .mockResolvedValueOnce({result: 'STALE', runId: RUN, toolCallId: 'tc-stale'})
      .mockResolvedValueOnce({result: 'CANCELLED', runId: RUN, toolCallId: 'tc-cancelled'})

    store.handleFrame({...requestFrame('tc-lost', '41')} as never)
    store.handleFrame({...requestFrame('tc-stale', '42')} as never)
    store.handleFrame({...requestFrame('tc-cancelled', '43')} as never)

    await vi.waitFor(() => expect(api.frontendToolClaim).toHaveBeenCalledTimes(3))
    await Promise.resolve()
    expect(frontendTools.executeFrontendTool).not.toHaveBeenCalled()
    expect(api.frontendToolResult).not.toHaveBeenCalled()
  })

  it('同 token 不同 claimant：仅 claim WON 的页签执行并回灌', async () => {
    const freshStore = async () => {
      vi.resetModules()
      const pinia = await import('pinia')
      pinia.setActivePinia(pinia.createPinia())
      const mod = await import('@/stores/ai')
      return mod.useAiStore()
    }
    const prepare = async (store: ReturnType<typeof useAiStore>, version: string, covered: string) => {
      store.sessionId = 's-claim'
      store.historyLoaded = true
      store.messages = [user()]
      api.runsCurrent.mockResolvedValue(runCurrent())
      api.uiSnapshot.mockResolvedValue(autoSnapshot({snapshotVersion: version, coveredSeq: covered}))
      api.reissueFrontendToolRequests.mockResolvedValue({reissued: 1})
      await store.restoreSuspendedSnapshot(() => true)
    }

    const storeA = await freshStore()
    await prepare(storeA, '9', '40')
    api.frontendToolClaim.mockResolvedValueOnce({result: 'WON', runId: RUN, toolCallId: 'tc-auto'})
    storeA.handleFrame(requestFrame('tc-auto', '41') as never)
    await vi.waitFor(() => expect(api.frontendToolResult).toHaveBeenCalledTimes(1))
    const claimantA = sessionStorage.getItem('ai-claimant-id')
    expect(typeof claimantA).toBe('string')
    expect(api.frontendToolResult.mock.calls[0]?.[0]).toMatchObject({claimantId: claimantA})

    // 另一页签：清掉本页的已完成台账（不同页签不共享结果），用不同 claimant 认领同一 token。
    localStorage.clear()
    sessionStorage.clear()
    installIdentityFixture()
    sessionStorage.setItem('ai-claimant-id', 'claimant-B')
    const storeB = await freshStore()
    await prepare(storeB, '10', '50')
    api.frontendToolClaim.mockResolvedValueOnce({result: 'LOST', runId: RUN, toolCallId: 'tc-auto'})
    storeB.handleFrame(requestFrame('tc-auto', '51') as never)

    await vi.waitFor(() => expect(api.frontendToolClaim).toHaveBeenCalledTimes(2))
    await Promise.resolve()
    expect(api.frontendToolClaim.mock.calls[0]?.[0]?.claimantId).toBe(claimantA)
    expect(api.frontendToolClaim.mock.calls[1]?.[0]?.claimantId).toBe('claimant-B')
    expect(api.frontendToolClaim.mock.calls[1]?.[0]?.executionToken)
      .not.toBe(api.frontendToolClaim.mock.calls[0]?.[0]?.executionToken)
    expect(frontendTools.executeFrontendTool).toHaveBeenCalledTimes(1)
    expect(api.frontendToolResult).toHaveBeenCalledTimes(1)
  })

  it('本地已有结果只重发不重复执行，并沿用原 executionToken', async () => {
    const store = await restoredStore()
    api.frontendToolClaim.mockResolvedValueOnce({result: 'WON', runId: RUN, toolCallId: 'tc-auto'})
    store.handleFrame(requestFrame('tc-auto', '41') as never)
    await vi.waitFor(() => expect(api.frontendToolResult).toHaveBeenCalledTimes(1))
    const firstToken = api.frontendToolResult.mock.calls[0]?.[0]?.executionToken
    expect(frontendTools.executeFrontendTool).toHaveBeenCalledTimes(1)

    // 服务端快照仍落后（parts 仍 PENDING），本地 journal 已有结局：重新恢复后重投同一条。
    api.uiSnapshot.mockResolvedValue(autoSnapshot({snapshotVersion: '10', coveredSeq: '50'}))
    await store.restoreSuspendedSnapshot(() => true)
    store.handleFrame(requestFrame('tc-auto', '51') as never)

    await vi.waitFor(() => expect(api.frontendToolResult).toHaveBeenCalledTimes(2))
    expect(frontendTools.executeFrontendTool).toHaveBeenCalledTimes(1)
    expect(api.frontendToolClaim).toHaveBeenCalledTimes(1)
    expect(api.frontendToolResult.mock.calls[1]?.[0]).toMatchObject({
      toolCallId: 'tc-auto',
      executionToken: firstToken
    })
  })
})
