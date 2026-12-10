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
import { ApiError } from '@/api/http'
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

const RUN_BASE = 'run-claim'
let RUN = RUN_BASE
let runSerial = 0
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

function requestFrame(toolCallId: string, seq: string, executionToken: string | null = 'tok-frame') {
  return {
    type: 'frontend_tool_request' as const,
    runId: RUN,
    toolCallId,
    name: 'download_export_files',
    args: '{"defCodes":["A"]}',
    timeoutSeconds: 120,
    ...(executionToken === null ? {} : {executionToken}),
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
  api.reissueFrontendToolRequests.mockResolvedValue({reissued: []})
  await store.restoreSuspendedSnapshot(() => true)
  return store
}

beforeEach(() => {
  sessionStorage.clear()
  localStorage.clear()
  setActivePinia(createPinia())
  // 模块级快照锚点/回包令牌按 runId 常驻：每个用例用独立 runId，避免跨用例恢复/令牌串扰。
  runSerial += 1
  RUN = `${RUN_BASE}-${runSerial}`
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
    api.frontendToolClaim.mockResolvedValue({outcome: 'WON', won: true, runId: RUN, toolCallId: 'tc-auto'})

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
      .mockResolvedValueOnce({outcome: 'LOST', won: false, runId: RUN, toolCallId: 'tc-lost'})
      .mockResolvedValueOnce({outcome: 'STALE', won: false, runId: RUN, toolCallId: 'tc-stale'})
      .mockResolvedValueOnce({outcome: 'CANCELLED', won: false, runId: RUN, toolCallId: 'tc-cancelled'})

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
      api.reissueFrontendToolRequests.mockResolvedValue({reissued: []})
      await store.restoreSuspendedSnapshot(() => true)
    }

    const storeA = await freshStore()
    await prepare(storeA, '9', '40')
    api.frontendToolClaim.mockResolvedValueOnce({outcome: 'WON', won: true, runId: RUN, toolCallId: 'tc-auto'})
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
    api.frontendToolClaim.mockResolvedValueOnce({outcome: 'LOST', won: false, runId: RUN, toolCallId: 'tc-auto'})
    storeB.handleFrame(requestFrame('tc-auto', '51') as never)

    await vi.waitFor(() => expect(api.frontendToolClaim).toHaveBeenCalledTimes(2))
    await Promise.resolve()
    expect(api.frontendToolClaim.mock.calls[0]?.[0]?.claimantId).toBe(claimantA)
    expect(api.frontendToolClaim.mock.calls[1]?.[0]?.claimantId).toBe('claimant-B')
    // 同一请求帧的服务端令牌是同一事实：两个页签携带同一 token、不同 claimant，由服务端裁决唯一 WON。
    expect(api.frontendToolClaim.mock.calls[1]?.[0]?.executionToken)
      .toBe(api.frontendToolClaim.mock.calls[0]?.[0]?.executionToken)
    expect(frontendTools.executeFrontendTool).toHaveBeenCalledTimes(1)
    expect(api.frontendToolResult).toHaveBeenCalledTimes(1)
  })

  it('本地已有结果只重发不重复执行，并沿用原 executionToken', async () => {
    const store = await restoredStore()
    api.frontendToolClaim.mockResolvedValueOnce({outcome: 'WON', won: true, runId: RUN, toolCallId: 'tc-auto'})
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

/**
 * 恢复 claim 的服务端令牌与 ACK 契约（本批修复目标）：
 * - 令牌只能来自服务端交付的两个通道（帧 executionToken / reissue 回包 reissued[]）；
 * - ACK 只有 outcome==='WON' 且 won===true 才执行；
 * - 两处都没有令牌时失败关闭（零 claim / 零执行 / 零回灌），不得自造 token；
 * - 实时路径（无 snapshot anchor）不 claim，保持不变。
 */
describe('恢复 claim 的服务端令牌与 ACK 契约', () => {
  const wonAck = {outcome: 'WON', won: true, runId: RUN, toolCallId: 'tc-auto'}

  it('帧令牌：claim 请求与结果回灌都使用 frame.executionToken', async () => {
    const store = await restoredStore()
    api.frontendToolClaim.mockResolvedValue(wonAck)

    store.handleFrame({...requestFrame('tc-auto', '41'), executionToken: 'tok-1'} as never)

    await vi.waitFor(() => expect(api.frontendToolResult).toHaveBeenCalledTimes(1))
    expect(api.frontendToolClaim).toHaveBeenCalledTimes(1)
    expect(api.frontendToolClaim.mock.calls[0]?.[0]?.executionToken).toBe('tok-1')
    expect(frontendTools.executeFrontendTool).toHaveBeenCalledTimes(1)
    expect(api.frontendToolResult.mock.calls[0]?.[0]).toMatchObject({
      toolCallId: 'tc-auto',
      executionToken: 'tok-1'
    })
  })

  it('reissue 回包令牌：无帧令牌时按 toolCallId 使用 reissued[] 对应项', async () => {
    const store = useAiStore()
    store.sessionId = 's-claim'
    store.historyLoaded = true
    store.messages = [user()]
    api.runsCurrent.mockResolvedValue(runCurrent())
    api.uiSnapshot.mockResolvedValue(autoSnapshot())
    api.reissueFrontendToolRequests.mockResolvedValue({
      reissued: [{toolCallId: 'tc-auto', name: 'download_export_files', executionToken: 'tok-2'}]
    })
    await store.restoreSuspendedSnapshot(() => true)
    api.frontendToolClaim.mockResolvedValue(wonAck)

    // 该帧不带令牌：只能走 reissue 回包通道。
    store.handleFrame(requestFrame('tc-auto', '41', null) as never)

    await vi.waitFor(() => expect(api.frontendToolResult).toHaveBeenCalledTimes(1))
    expect(api.frontendToolClaim.mock.calls[0]?.[0]?.executionToken).toBe('tok-2')
    expect(api.frontendToolResult.mock.calls[0]?.[0]).toMatchObject({executionToken: 'tok-2'})
  })

  it('reissue 多候选不串令牌；skipped 项不提供任何执行权', async () => {
    const store = useAiStore()
    store.sessionId = 's-claim'
    store.historyLoaded = true
    store.messages = [user()]
    api.runsCurrent.mockResolvedValue(runCurrent())
    api.uiSnapshot.mockResolvedValue(autoSnapshot())
    api.reissueFrontendToolRequests.mockResolvedValue({
      reissued: [{toolCallId: 'tc-other', name: 'download_export_files', executionToken: 'tok-other'}],
      skipped: [{toolCallId: 'tc-auto', outcome: 'STALE'}]
    })
    await store.restoreSuspendedSnapshot(() => true)

    store.handleFrame(requestFrame('tc-auto', '41', null) as never)
    await Promise.resolve()
    await Promise.resolve()

    expect(api.frontendToolClaim).not.toHaveBeenCalled()
    expect(frontendTools.executeFrontendTool).not.toHaveBeenCalled()
    expect(api.frontendToolResult).not.toHaveBeenCalled()
  })

  it('ACK：仅 outcome===WON 且 won===true 执行，其余形状一律不执行', async () => {
    const store = await restoredStore()
    api.frontendToolClaim
      .mockResolvedValueOnce({outcome: 'WON', won: true, runId: RUN, toolCallId: 'tc-a'})
      .mockResolvedValueOnce({outcome: 'WON', won: false, runId: RUN, toolCallId: 'tc-b'})
      .mockResolvedValueOnce({outcome: 'WON', runId: RUN, toolCallId: 'tc-c'})
      .mockResolvedValueOnce({outcome: 'LOST', won: true, runId: RUN, toolCallId: 'tc-d'})
      .mockResolvedValueOnce({outcome: 'STALE', won: false, runId: RUN, toolCallId: 'tc-e'})

    for (const [id, seq] of [['tc-a', '41'], ['tc-b', '42'], ['tc-c', '43'], ['tc-d', '44'], ['tc-e', '45']]) {
      store.handleFrame({...requestFrame(id, seq), executionToken: 'tok-1'} as never)
    }

    await vi.waitFor(() => expect(api.frontendToolClaim).toHaveBeenCalledTimes(5))
    await vi.waitFor(() => expect(api.frontendToolResult).toHaveBeenCalledTimes(1))
    expect(frontendTools.executeFrontendTool).toHaveBeenCalledTimes(1)
    expect(frontendTools.executeFrontendTool.mock.calls[0]?.[0]).toMatchObject({toolCallId: 'tc-a'})
    expect(api.frontendToolResult.mock.calls[0]?.[0]).toMatchObject({toolCallId: 'tc-a'})
  })

  it('缺令牌：既无帧令牌也无 reissued 令牌 ⇒ 零 claim、零执行、零回灌', async () => {
    const store = useAiStore()
    store.sessionId = 's-claim'
    store.historyLoaded = true
    store.messages = [user()]
    api.runsCurrent.mockResolvedValue(runCurrent())
    api.uiSnapshot.mockResolvedValue(autoSnapshot())
    api.reissueFrontendToolRequests.mockResolvedValue({reissued: []})
    await store.restoreSuspendedSnapshot(() => true)

    store.handleFrame(requestFrame('tc-auto', '41', null) as never)
    await Promise.resolve()
    await Promise.resolve()
    await Promise.resolve()

    expect(api.frontendToolClaim).not.toHaveBeenCalled()
    expect(frontendTools.executeFrontendTool).not.toHaveBeenCalled()
    expect(api.frontendToolResult).not.toHaveBeenCalled()
  })

  it('实时无 anchor：直接执行且 claim 零调用（保持不变）', async () => {
    const store = useAiStore()
    store.sessionId = 's-live'
    store.historyLoaded = true
    store.messages = [user()]
    // 独立 runId：确保本用例没有任何历史恢复锚点（anchor 表按 runId 记忆）。
    store.activeRunId = 'run-live'

    store.handleFrame({...requestFrame('tc-live', '41'), runId: 'run-live'} as never)

    await vi.waitFor(() => expect(api.frontendToolResult).toHaveBeenCalledTimes(1))
    expect(api.frontendToolClaim).not.toHaveBeenCalled()
    expect(api.uiSnapshot).not.toHaveBeenCalled()
    expect(api.reissueFrontendToolRequests).not.toHaveBeenCalled()
    expect(frontendTools.executeFrontendTool).toHaveBeenCalledTimes(1)
  })

  it('run 收尾清理：该 run 的旧回包令牌失效，其他 run 的令牌仍可用', async () => {
    const restoreRun = async (store: ReturnType<typeof useAiStore>, runId: string) => {
      store.sessionId = 's-claim'
      store.historyLoaded = true
      store.messages = [user()]
      api.runsCurrent.mockResolvedValue({...runCurrent(), runId})
      api.uiSnapshot.mockResolvedValue({...autoSnapshot({snapshotVersion: '9', coveredSeq: '40'}), runId})
      api.reissueFrontendToolRequests.mockResolvedValue({
        reissued: [{toolCallId: 'tc-auto', name: 'download_export_files', executionToken: `tok-${runId}`}]
      })
      await store.restoreSuspendedSnapshot(() => true)
    }
    const frameFor = (runId: string) => ({...requestFrame('tc-auto', '41', null), runId} as never)

    const storeA = useAiStore()
    await restoreRun(storeA, 'run-A')
    // 该 run 正常收尾（与终帧/resetSession 共用的既有清理入口）。
    storeA.forgetRunStreamDrive('run-A')

    storeA.handleFrame(frameFor('run-A'))
    await Promise.resolve()
    await Promise.resolve()
    expect(api.frontendToolClaim).not.toHaveBeenCalled()
    expect(frontendTools.executeFrontendTool).not.toHaveBeenCalled()
    expect(api.frontendToolResult).not.toHaveBeenCalled()

    // 另一个 run 的回包令牌不受影响：无帧令牌仍可认领并执行。
    const storeB = useAiStore()
    await restoreRun(storeB, 'run-B')
    api.frontendToolClaim.mockResolvedValue({outcome: 'WON', won: true, runId: 'run-B', toolCallId: 'tc-auto'})
    storeB.handleFrame(frameFor('run-B'))

    await vi.waitFor(() => expect(api.frontendToolResult).toHaveBeenCalledTimes(1))
    expect(api.frontendToolClaim.mock.calls[0]?.[0]).toMatchObject({
      runId: 'run-B',
      executionToken: 'tok-run-B'
    })
    expect(frontendTools.executeFrontendTool).toHaveBeenCalledTimes(1)
  })

  it('会话级全量清理：多个旧 run 的回包令牌同时失效', async () => {
    const storeFor = (runId: string) => {
      // 新 pinia ⇒ 新 store 实例，但模块级令牌表共享（与真实"同页签多 run"一致）。
      setActivePinia(createPinia())
      const store = useAiStore()
      store.sessionId = 's-claim'
      store.historyLoaded = true
      store.messages = [user()]
      return {store, runId}
    }
    const restoreRun = async ({store, runId}: {store: ReturnType<typeof useAiStore>; runId: string}) => {
      api.runsCurrent.mockResolvedValue({...runCurrent(), runId})
      api.uiSnapshot.mockResolvedValue({...autoSnapshot({snapshotVersion: '9', coveredSeq: '40'}), runId})
      api.reissueFrontendToolRequests.mockResolvedValue({
        reissued: [{toolCallId: 'tc-auto', name: 'download_export_files', executionToken: `tok-${runId}`}]
      })
      await store.restoreSuspendedSnapshot(() => true)
    }

    const c = storeFor('run-C')
    await restoreRun(c)
    const d = storeFor('run-D')
    await restoreRun(d)

    // resetSession/adoptFreshSession 共用的全量清理入口（任一 store 调用的都是同一模块级表）。
    c.store.forgetRunStreamDrive()

    for (const {store, runId} of [c, d]) {
      store.handleFrame({...requestFrame('tc-auto', '41', null), runId} as never)
    }
    await Promise.resolve()
    await Promise.resolve()
    await Promise.resolve()

    expect(api.frontendToolClaim).not.toHaveBeenCalled()
    expect(frontendTools.executeFrontendTool).not.toHaveBeenCalled()
    expect(api.frontendToolResult).not.toHaveBeenCalled()
  })
})

/**
 * B2：恢复态下新产生的首请求没有 executionToken。
 *
 * <p>原 tokenless 帧永不执行/回灌；只按最新权威快照补一次 restore + reissue（同 run 单飞），
 * 之后由带服务端令牌的新帧走既有 claim WON 路径。实时 anchor=null 与 coveredSeq 内历史帧
 * 不触发任何额外恢复。每个用例使用独立 runId/session，避免模块级锚点与在飞状态互相污染。
 */
describe('B2 恢复态缺令牌首帧：重读权威快照 + reissue', () => {
  const B2_SESSION = 's-b2'
  const B2_PART = {name: 'download_export_files', kind: 'FRONTEND', args: '{"defCodes":["A"]}'}

  function b2RunCurrent(runId: string): AiRunCurrent {
    return {
      found: true,
      runId,
      snapshotStatus: 'SUSPENDED',
      pendingEntries: [],
      unresolvedExternal: [],
      awaitingExternal: true,
      runEpoch: '1',
      snapshotVersion: '9',
      coveredSeq: '40'
    }
  }

  function b2Snapshot(runId: string, toolCallId: string, over: Record<string, unknown> = {}): UiSnapshotView {
    return {
      runId,
      sessionId: B2_SESSION,
      runEpoch: '1',
      snapshotVersion: '9',
      coveredSeq: '40',
      status: 'SUSPENDED',
      parts: [
        {kind: 'text', text: '权威正文', seq: '10'},
        {
          kind: 'tool',
          toolCallId,
          seq: '11',
          tool: {...B2_PART, status: 'PENDING', executed: false, result: null}
        }
      ],
      pending: [{
        batchIndex: 0,
        toolCallId,
        ...B2_PART,
        status: 'PENDING',
        req: true,
        executed: false,
        claimedAtMs: '0',
        claimedEpoch: '0'
      }],
      terminal: null,
      ...over
    } as UiSnapshotView
  }

  function b2Frame(runId: string, toolCallId: string, seq: string, executionToken: string | null = null) {
    return {
      type: 'frontend_tool_request' as const,
      runId,
      toolCallId,
      name: 'download_export_files',
      args: '{"defCodes":["A"]}',
      timeoutSeconds: 120,
      ...(executionToken === null ? {} : {executionToken}),
      seq
    }
  }

  async function restoredFor(runId: string, toolCallId = 'tc-auto') {
    const store = useAiStore()
    store.sessionId = B2_SESSION
    store.historyLoaded = true
    store.messages = [user()]
    api.runsCurrent.mockResolvedValue(b2RunCurrent(runId))
    api.uiSnapshot.mockResolvedValue(b2Snapshot(runId, toolCallId))
    api.reissueFrontendToolRequests.mockResolvedValue({reissued: []})
    await store.restoreSuspendedSnapshot(() => true)
    return store
  }

  function gapHost(store: ReturnType<typeof useAiStore>): ChatMessage | undefined {
    return store.messages.find((message) => message.role === 'assistant' && message.recoveryGap === true)
  }

  it('tokenless 首帧：原帧零执行，恰好一次最新快照重读 + reissue', async () => {
    const store = await restoredFor('run-b2-trigger')
    expect(api.uiSnapshot).toHaveBeenCalledTimes(1)
    expect(api.reissueFrontendToolRequests).toHaveBeenCalledTimes(1)
    api.uiSnapshot.mockResolvedValue(b2Snapshot('run-b2-trigger', 'tc-auto', {snapshotVersion: '10'}))
    api.reissueFrontendToolRequests.mockResolvedValue({
      reissued: [{toolCallId: 'tc-auto', name: 'download_export_files', executionToken: 'tok-reissued'}]
    })

    store.handleFrame(b2Frame('run-b2-trigger', 'tc-auto', '41') as never)

    await vi.waitFor(() => expect(api.reissueFrontendToolRequests).toHaveBeenCalledTimes(2))
    expect(api.uiSnapshot).toHaveBeenCalledTimes(2)
    expect(api.frontendToolClaim).not.toHaveBeenCalled()
    expect(frontendTools.executeFrontendTool).not.toHaveBeenCalled()
    expect(api.frontendToolResult).not.toHaveBeenCalled()
    expect(store.recoveryGap).toBeNull()
  })

  it('reissue 后带令牌的新帧：claim WON 后恰好一次执行并回灌同令牌', async () => {
    const store = await restoredFor('run-b2-exec')
    api.uiSnapshot.mockResolvedValue(b2Snapshot('run-b2-exec', 'tc-auto', {snapshotVersion: '10'}))
    api.reissueFrontendToolRequests.mockResolvedValue({
      reissued: [{toolCallId: 'tc-auto', name: 'download_export_files', executionToken: 'tok-b2'}]
    })

    store.handleFrame(b2Frame('run-b2-exec', 'tc-auto', '41') as never)
    await vi.waitFor(() => expect(api.reissueFrontendToolRequests).toHaveBeenCalledTimes(2))
    expect(frontendTools.executeFrontendTool).not.toHaveBeenCalled()

    api.frontendToolClaim.mockResolvedValue({outcome: 'WON', won: true, runId: 'run-b2-exec', toolCallId: 'tc-auto'})
    store.handleFrame(b2Frame('run-b2-exec', 'tc-auto', '42', 'tok-b2') as never)

    await vi.waitFor(() => expect(api.frontendToolResult).toHaveBeenCalledTimes(1))
    expect(api.frontendToolClaim).toHaveBeenCalledTimes(1)
    expect(api.frontendToolClaim.mock.calls[0]?.[0]?.executionToken).toBe('tok-b2')
    expect(frontendTools.executeFrontendTool).toHaveBeenCalledTimes(1)
    expect(api.frontendToolResult.mock.calls[0]?.[0]).toMatchObject({
      toolCallId: 'tc-auto',
      executionToken: 'tok-b2'
    })
  })

  it('并发 tokenless 帧：恢复在途只触发一次快照重读 + reissue', async () => {
    const store = await restoredFor('run-b2-concurrent', 'tc-a')
    let releaseSnapshot!: (view: UiSnapshotView) => void
    api.uiSnapshot.mockImplementationOnce(() => new Promise<UiSnapshotView>((resolve) => {
      releaseSnapshot = resolve
    }))
    api.reissueFrontendToolRequests.mockResolvedValue({
      reissued: [
        {toolCallId: 'tc-a', name: 'download_export_files', executionToken: 'tok-a'},
        {toolCallId: 'tc-b', name: 'download_export_files', executionToken: 'tok-b'}
      ]
    })

    store.handleFrame(b2Frame('run-b2-concurrent', 'tc-a', '41') as never)
    store.handleFrame(b2Frame('run-b2-concurrent', 'tc-b', '42') as never)

    await vi.waitFor(() => expect(api.uiSnapshot).toHaveBeenCalledTimes(2))
    await Promise.resolve()
    await Promise.resolve()
    expect(api.uiSnapshot).toHaveBeenCalledTimes(2)

    releaseSnapshot(b2Snapshot('run-b2-concurrent', 'tc-a', {snapshotVersion: '10'}))
    await vi.waitFor(() => expect(api.reissueFrontendToolRequests).toHaveBeenCalledTimes(2))
    await Promise.resolve()
    await Promise.resolve()

    expect(api.uiSnapshot).toHaveBeenCalledTimes(2)
    expect(api.frontendToolClaim).not.toHaveBeenCalled()
    expect(frontendTools.executeFrontendTool).not.toHaveBeenCalled()
    expect(api.frontendToolResult).not.toHaveBeenCalled()
  })

  it('reissue skipped（STALE）且无令牌：零执行、缺口可观测', async () => {
    const store = await restoredFor('run-b2-skipped')
    api.uiSnapshot.mockResolvedValue(b2Snapshot('run-b2-skipped', 'tc-auto', {snapshotVersion: '10'}))
    api.reissueFrontendToolRequests.mockResolvedValue({
      reissued: [],
      skipped: [{toolCallId: 'tc-auto', outcome: 'STALE'}]
    })

    store.handleFrame(b2Frame('run-b2-skipped', 'tc-auto', '41') as never)

    await vi.waitFor(() => expect(api.reissueFrontendToolRequests).toHaveBeenCalledTimes(2))
    await vi.waitFor(() => expect(store.recoveryGap?.reason).toBe('snapshot-unavailable'))
    expect(gapHost(store)?.recoveryGap).toBe(true)
    expect(api.frontendToolClaim).not.toHaveBeenCalled()
    expect(frontendTools.executeFrontendTool).not.toHaveBeenCalled()
    expect(api.frontendToolResult).not.toHaveBeenCalled()
  })

  it('reissue 503：零执行、缺口可观测、保持失败关闭', async () => {
    const store = await restoredFor('run-b2-503')
    api.uiSnapshot.mockResolvedValue(b2Snapshot('run-b2-503', 'tc-auto', {snapshotVersion: '10'}))
    api.reissueFrontendToolRequests.mockRejectedValueOnce(
      new ApiError('service unavailable', 503, 'UNAVAILABLE', null)
    )

    store.handleFrame(b2Frame('run-b2-503', 'tc-auto', '41') as never)

    await vi.waitFor(() => expect(store.recoveryGap?.reason).toBe('snapshot-unavailable'))
    expect(api.reissueFrontendToolRequests).toHaveBeenCalledTimes(2)
    expect(gapHost(store)?.recoveryGap).toBe(true)
    expect(api.frontendToolClaim).not.toHaveBeenCalled()
    expect(frontendTools.executeFrontendTool).not.toHaveBeenCalled()
    expect(api.frontendToolResult).not.toHaveBeenCalled()
  })

  it('coveredSeq 内的历史 tokenless 帧：不触发恢复、不执行', async () => {
    const store = await restoredFor('run-b2-covered')
    api.uiSnapshot.mockClear()
    api.reissueFrontendToolRequests.mockClear()

    store.handleFrame(b2Frame('run-b2-covered', 'tc-auto', '40') as never)
    await Promise.resolve()
    await Promise.resolve()

    expect(api.uiSnapshot).not.toHaveBeenCalled()
    expect(api.reissueFrontendToolRequests).not.toHaveBeenCalled()
    expect(api.frontendToolClaim).not.toHaveBeenCalled()
    expect(frontendTools.executeFrontendTool).not.toHaveBeenCalled()
    expect(api.frontendToolResult).not.toHaveBeenCalled()
  })

  function deferred<T>() {
    let resolve!: (value: T) => void
    let reject!: (reason: unknown) => void
    const promise = new Promise<T>((res, rej) => {
      resolve = res
      reject = rej
    })
    return {promise, resolve, reject}
  }

  async function settle(): Promise<void> {
    await Promise.resolve()
    await Promise.resolve()
    await Promise.resolve()
    await Promise.resolve()
  }

  it('reissue 帧自带令牌：epoch 推进后 claim 使用最新快照 epoch', async () => {
    const store = await restoredFor('run-b2-reissue-frame')
    api.uiSnapshot.mockResolvedValue(b2Snapshot('run-b2-reissue-frame', 'tc-auto', {
      snapshotVersion: '10',
      runEpoch: '2'
    }))
    api.reissueFrontendToolRequests.mockResolvedValue({
      reissued: [{toolCallId: 'tc-auto', name: 'download_export_files', executionToken: 'tok-epoch2'}]
    })

    store.handleFrame(b2Frame('run-b2-reissue-frame', 'tc-auto', '41') as never)
    await vi.waitFor(() => expect(api.reissueFrontendToolRequests).toHaveBeenCalledTimes(2))

    api.frontendToolClaim.mockResolvedValue({outcome: 'WON', won: true, runId: 'run-b2-reissue-frame', toolCallId: 'tc-auto'})
    // 服务端 reissue 同时发出带同一令牌的新帧：帧自带 token 也必须用新鲜 epoch claim。
    store.handleFrame(b2Frame('run-b2-reissue-frame', 'tc-auto', '42', 'tok-epoch2') as never)

    await vi.waitFor(() => expect(api.frontendToolResult).toHaveBeenCalledTimes(1))
    expect(api.frontendToolClaim).toHaveBeenCalledTimes(1)
    expect(api.frontendToolClaim.mock.calls[0]?.[0]).toMatchObject({
      runEpoch: '2',
      executionToken: 'tok-epoch2'
    })
    expect(frontendTools.executeFrontendTool).toHaveBeenCalledTimes(1)
  })

  it('reissue 回包未返回时帧先到：仍用新鲜 epoch claim，不 STALE', async () => {
    const store = await restoredFor('run-b2-reissue-race')
    api.uiSnapshot.mockResolvedValue(b2Snapshot('run-b2-reissue-race', 'tc-auto', {
      snapshotVersion: '10',
      runEpoch: '2'
    }))
    const ack = deferred<{reissued: {toolCallId: string; name: string; executionToken: string}[]}>()
    api.reissueFrontendToolRequests.mockImplementationOnce(() => ack.promise)

    store.handleFrame(b2Frame('run-b2-reissue-race', 'tc-auto', '41') as never)
    await vi.waitFor(() => expect(api.reissueFrontendToolRequests).toHaveBeenCalledTimes(2))

    api.frontendToolClaim.mockResolvedValue({outcome: 'WON', won: true, runId: 'run-b2-reissue-race', toolCallId: 'tc-auto'})
    // 帧先于 HTTP 回包到达（服务端在 reissue 处理中同步发帧）。
    store.handleFrame(b2Frame('run-b2-reissue-race', 'tc-auto', '42', 'tok-epoch2') as never)

    await vi.waitFor(() => expect(api.frontendToolResult).toHaveBeenCalledTimes(1))
    expect(api.frontendToolClaim.mock.calls[0]?.[0]).toMatchObject({
      runEpoch: '2',
      executionToken: 'tok-epoch2'
    })
    expect(frontendTools.executeFrontendTool).toHaveBeenCalledTimes(1)

    ack.resolve({
      reissued: [{toolCallId: 'tc-auto', name: 'download_export_files', executionToken: 'tok-epoch2'}]
    })
    await settle()
  })

  it('终态 done 在飞：迟到的成功快照不再 reissue、不写缺口、零执行', async () => {
    const store = await restoredFor('run-b2-term-done')
    const snapshotCall = deferred<UiSnapshotView>()
    api.uiSnapshot.mockImplementationOnce(() => snapshotCall.promise)
    api.reissueFrontendToolRequests.mockResolvedValue({
      reissued: [{toolCallId: 'tc-auto', name: 'download_export_files', executionToken: 'tok-late'}]
    })

    store.handleFrame(b2Frame('run-b2-term-done', 'tc-auto', '41') as never)
    await vi.waitFor(() => expect(api.uiSnapshot).toHaveBeenCalledTimes(2))

    store.handleFrame({type: 'done', runId: 'run-b2-term-done', seq: '42'} as never)
    snapshotCall.resolve(b2Snapshot('run-b2-term-done', 'tc-auto', {snapshotVersion: '10'}))
    await settle()

    // 终态后不得再为旧轮 reissue/写回包令牌/打缺口。
    expect(api.reissueFrontendToolRequests).toHaveBeenCalledTimes(1)
    expect(store.recoveryGap).toBeNull()
    expect(gapHost(store)).toBeUndefined()
    expect(api.frontendToolClaim).not.toHaveBeenCalled()
    expect(frontendTools.executeFrontendTool).not.toHaveBeenCalled()
    expect(api.frontendToolResult).not.toHaveBeenCalled()
  })

  it('终态 error 在飞：迟到的 reissue 失败不写缺口、零执行', async () => {
    const store = await restoredFor('run-b2-term-error')
    const reissueCall = deferred<{reissued: never[]}>()
    api.uiSnapshot.mockResolvedValue(b2Snapshot('run-b2-term-error', 'tc-auto', {snapshotVersion: '10'}))
    api.reissueFrontendToolRequests.mockImplementationOnce(() => reissueCall.promise)

    store.handleFrame(b2Frame('run-b2-term-error', 'tc-auto', '41') as never)
    await vi.waitFor(() => expect(api.reissueFrontendToolRequests).toHaveBeenCalledTimes(2))

    store.handleFrame({type: 'error', runId: 'run-b2-term-error', code: 'RUN_FAILED', message: 'terminal', seq: '42'} as never)
    reissueCall.reject(new ApiError('service unavailable', 503, 'UNAVAILABLE', null))
    await settle()

    expect(store.recoveryGap).toBeNull()
    expect(gapHost(store)).toBeUndefined()
    expect(api.frontendToolClaim).not.toHaveBeenCalled()
    expect(frontendTools.executeFrontendTool).not.toHaveBeenCalled()
    expect(api.frontendToolResult).not.toHaveBeenCalled()
  })

  it('终态 done 在飞：迟到的 reissue 成功不写令牌（重投不可 claim）、不写缺口', async () => {
    const store = await restoredFor('run-b2-term-reissue-ok')
    const reissueCall = deferred<{reissued: {toolCallId: string; name: string; executionToken: string}[]}>()
    api.uiSnapshot.mockResolvedValue(b2Snapshot('run-b2-term-reissue-ok', 'tc-auto', {snapshotVersion: '10'}))
    api.reissueFrontendToolRequests.mockImplementationOnce(() => reissueCall.promise)

    store.handleFrame(b2Frame('run-b2-term-reissue-ok', 'tc-auto', '41') as never)
    await vi.waitFor(() => expect(api.reissueFrontendToolRequests).toHaveBeenCalledTimes(2))

    store.handleFrame({type: 'done', runId: 'run-b2-term-reissue-ok', seq: '42'} as never)
    reissueCall.resolve({
      reissued: [{toolCallId: 'tc-auto', name: 'download_export_files', executionToken: 'tok-late-ok'}]
    })
    await settle()

    expect(store.recoveryGap).toBeNull()
    expect(gapHost(store)).toBeUndefined()
    expect(api.frontendToolClaim).not.toHaveBeenCalled()
    expect(frontendTools.executeFrontendTool).not.toHaveBeenCalled()
    expect(api.frontendToolResult).not.toHaveBeenCalled()

    // 残留学验证：新 UI 现场重投同一 tokenless 帧；若迟到成功写回了令牌，这里会直接 claim。
    setActivePinia(createPinia())
    const probe = useAiStore()
    probe.sessionId = B2_SESSION
    probe.historyLoaded = true
    probe.messages = [user()]
    probe.activeRunId = 'run-b2-term-reissue-ok'
    probe.handleFrame(b2Frame('run-b2-term-reissue-ok', 'tc-auto', '41') as never)
    await settle()
    expect(api.frontendToolClaim).not.toHaveBeenCalled()
    expect(frontendTools.executeFrontendTool).not.toHaveBeenCalled()
  })

  it('resetSession 迟到回包：不写缺口、零执行', async () => {
    const store = await restoredFor('run-b2-reset')
    const snapshotCall = deferred<UiSnapshotView>()
    api.uiSnapshot.mockImplementationOnce(() => snapshotCall.promise)
    api.reissueFrontendToolRequests.mockResolvedValue({
      reissued: [{toolCallId: 'tc-auto', name: 'download_export_files', executionToken: 'tok-reset-late'}]
    })

    store.handleFrame(b2Frame('run-b2-reset', 'tc-auto', '41') as never)
    await vi.waitFor(() => expect(api.uiSnapshot).toHaveBeenCalledTimes(2))

    await store.resetSession()
    snapshotCall.resolve(b2Snapshot('run-b2-reset', 'tc-auto', {snapshotVersion: '10'}))
    await settle()

    expect(store.recoveryGap).toBeNull()
    expect(api.reissueFrontendToolRequests).toHaveBeenCalledTimes(1)
    expect(api.frontendToolClaim).not.toHaveBeenCalled()
    expect(frontendTools.executeFrontendTool).not.toHaveBeenCalled()
    expect(api.frontendToolResult).not.toHaveBeenCalled()
  })

  it('新 epoch：reissued 令牌的 claim 使用最新快照 epoch', async () => {
    const store = await restoredFor('run-b2-epoch')
    api.uiSnapshot.mockResolvedValue(b2Snapshot('run-b2-epoch', 'tc-auto', {
      snapshotVersion: '10',
      runEpoch: '2'
    }))
    api.reissueFrontendToolRequests.mockResolvedValue({
      reissued: [{toolCallId: 'tc-auto', name: 'download_export_files', executionToken: 'tok-epoch2'}]
    })

    store.handleFrame(b2Frame('run-b2-epoch', 'tc-auto', '41') as never)
    await vi.waitFor(() => expect(api.reissueFrontendToolRequests).toHaveBeenCalledTimes(2))

    api.frontendToolClaim.mockResolvedValue({outcome: 'WON', won: true, runId: 'run-b2-epoch', toolCallId: 'tc-auto'})
    // 无帧令牌 ⇒ 使用 reissue 回包令牌，claim 必须用新鲜 epoch=2。
    store.handleFrame(b2Frame('run-b2-epoch', 'tc-auto', '42') as never)

    await vi.waitFor(() => expect(api.frontendToolResult).toHaveBeenCalledTimes(1))
    expect(api.frontendToolClaim).toHaveBeenCalledTimes(1)
    expect(api.frontendToolClaim.mock.calls[0]?.[0]).toMatchObject({
      runEpoch: '2',
      executionToken: 'tok-epoch2'
    })
    expect(frontendTools.executeFrontendTool).toHaveBeenCalledTimes(1)
  })

  it('无 reissue 记录时：帧自带 token 回退 anchor epoch', async () => {
    const store = await restoredFor('run-b2-frame-token')
    api.frontendToolClaim.mockResolvedValue({outcome: 'WON', won: true, runId: 'run-b2-frame-token', toolCallId: 'tc-auto'})

    store.handleFrame(b2Frame('run-b2-frame-token', 'tc-auto', '41', 'tok-frame-epoch') as never)

    await vi.waitFor(() => expect(api.frontendToolResult).toHaveBeenCalledTimes(1))
    expect(api.frontendToolClaim.mock.calls[0]?.[0]).toMatchObject({
      runEpoch: '1',
      executionToken: 'tok-frame-epoch'
    })
    expect(frontendTools.executeFrontendTool).toHaveBeenCalledTimes(1)
  })
})
