/**
 * B2 投递闭环：reissue 成功后，带 token 的帧必须经一条真实重挂回放抵达页面。
 *
 * <p>本文件只用捕获 `reattachRun` handlers/options 的假传输驱动真实生命周期：
 * `onFrame`/`onClose`/`finally` 都走 store 实现；**禁止**对 token 帧调用
 * `store.handleFrame(...)` 直投，否则会绕过本批要修的"连接已 park 关闭后无人重挂"。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import type { ChatMessage, UiSnapshotView } from '@/types/ai'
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
  confirm: vi.fn(),
  cancel: vi.fn(),
  deleteHistory: vi.fn(),
  frontendToolResult: vi.fn()
}))

vi.mock('@/api/ai', () => ({aiApi: api}))

const frontendTools = vi.hoisted(() => ({executeFrontendTool: vi.fn()}))
vi.mock('@/utils/frontend-tools', async (importOriginal) => ({
  ...(await importOriginal<object>()) as object,
  executeFrontendTool: frontendTools.executeFrontendTool
}))

const SESSION = 's-delivery'
const RUN = 'run-delivery'
const TOOL = 'tc-delivery'
const TOKEN = 'tok-delivery-1'

interface FakeTransport {
  handlers: {
    onFrame?: (frame: unknown) => void
    onClose?: (info: {terminal?: boolean; suspended?: boolean; reason?: string}) => void
  }
  options: {lastSeq?: string; awaitingInput?: boolean}
  settled: boolean
  emit: (frame: unknown) => void
  close: (info?: {terminal?: boolean; suspended?: boolean}) => void
}

const transports: FakeTransport[] = []

function requestFrame(seq: string, executionToken: string | null = null) {
  return {
    type: 'frontend_tool_request',
    runId: RUN,
    toolCallId: TOOL,
    name: 'download_export_files',
    args: '{"defCodes":["A"]}',
    timeoutSeconds: 120,
    ...(executionToken === null ? {} : {executionToken}),
    seq
  }
}

function runCurrent(coveredSeq = '57') {
  return {
    found: true,
    runId: RUN,
    snapshotStatus: 'SUSPENDED',
    pendingEntries: [],
    unresolvedExternal: [],
    awaitingExternal: false,
    runEpoch: '1',
    snapshotVersion: '84',
    coveredSeq
  }
}

function snapshot(over: Record<string, unknown> = {}): UiSnapshotView {
  return {
    runId: RUN,
    sessionId: SESSION,
    runEpoch: '1',
    snapshotVersion: '84',
    coveredSeq: '57',
    status: 'SUSPENDED',
    parts: [],
    pending: [],
    terminal: null,
    ...over,
    // 恢复后重读的权威快照：reissue 使用新版本/新代次。
  } as UiSnapshotView
}

function user(): ChatMessage {
  return {
    id: 'u-delivery',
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

function deferred<T>() {
  let resolve!: (value: T) => void
  let reject!: (reason: unknown) => void
  const promise = new Promise<T>((res, rej) => {
    resolve = res
    reject = rej
  })
  return {promise, resolve, reject}
}

async function restoredStore() {
  const store = useAiStore()
  store.sessionId = SESSION
  store.historyLoaded = true
  store.messages = [user()]
  api.runsCurrent.mockResolvedValue(runCurrent())
  api.uiSnapshot.mockResolvedValue(snapshot())
  await store.restoreSuspendedSnapshot(() => true)
  expect(transports).toHaveLength(1)
  return store
}

async function emitTokenless() {
  transports[0]?.emit(requestFrame('58'))
  await new Promise((resolve) => setTimeout(resolve, 0))
  await vi.waitFor(() => expect(api.reissueFrontendToolRequests).toHaveBeenCalledTimes(1))
}

beforeEach(() => {
  sessionStorage.clear()
  localStorage.clear()
  setActivePinia(createPinia())
  transports.length = 0
  // 模块级锚点/回包令牌/投递登记按 runId 常驻：每例先释放，避免跨用例串令牌。
  useAiStore().forgetRunStreamDrive()
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.history.mockResolvedValue({sessionId: SESSION, count: 0, messages: []})
  api.reissueFrontendToolRequests.mockResolvedValue({reissued: []})
  api.frontendToolResult.mockResolvedValue({accepted: true, duplicate: false, executed: true})
  api.frontendToolClaim.mockResolvedValue({outcome: 'WON', won: true, runId: RUN, toolCallId: TOOL})
  api.reattachRun.mockImplementation(
    (_runId: string, handlers: FakeTransport['handlers'], options: FakeTransport['options']) =>
      new Promise<void>((resolve) => {
        const transport: FakeTransport = {
          handlers,
          options,
          settled: false,
          emit: (frame) => {
            if (!transport.settled) {
              handlers.onFrame?.(frame)
            }
          },
          close: (info = {}) => {
            if (transport.settled) {
              return
            }
            transport.settled = true
            handlers.onClose?.({terminal: info.terminal ?? false, suspended: info.suspended})
            resolve()
          }
        }
        transports.push(transport)
      })
  )
  frontendTools.executeFrontendTool.mockReset()
  frontendTools.executeFrontendTool.mockResolvedValue({ok: true, outcome: 'ok', availability: 'ok', result: '已执行'})
  installIdentityFixture()
})

describe('reissue 帧投递：重挂回放', () => {
  it('先关后回包：关闭后 reissue 成功 ⇒ 恰一次重挂，lastSeq=58/awaitingInput=true，回放 token 帧 claim 一次', async () => {
    const store = await restoredStore()
    api.uiSnapshot.mockResolvedValue(snapshot({snapshotVersion: '85', coveredSeq: '58'}))
    const ack = deferred<{reissued: Array<{toolCallId: string; name: string; executionToken: string}>}>()
    api.reissueFrontendToolRequests.mockImplementationOnce(() => ack.promise)

    await emitTokenless()
    transports[0]?.close({suspended: true})
    ack.resolve({reissued: [{toolCallId: TOOL, name: 'download_export_files', executionToken: TOKEN}]})

    await vi.waitFor(() => expect(transports).toHaveLength(2))
    expect(transports[1]?.options.lastSeq).toBe('58')
    expect(transports[1]?.options.awaitingInput).toBe(true)
    expect(api.reattachRun).toHaveBeenCalledTimes(2)
    expect(api.frontendToolClaim).not.toHaveBeenCalled()

    transports[1]?.emit(requestFrame('59', TOKEN))
    await vi.waitFor(() => expect(api.frontendToolResult).toHaveBeenCalledTimes(1))
    expect(api.frontendToolClaim).toHaveBeenCalledTimes(1)
    expect(api.frontendToolClaim.mock.calls[0]?.[0]).toMatchObject({
      executionToken: TOKEN,
      runEpoch: '1'
    })
    expect(frontendTools.executeFrontendTool).toHaveBeenCalledTimes(1)
    expect(api.frontendToolResult.mock.calls[0]?.[0]).toMatchObject({executionToken: TOKEN})
    expect(api.reissueFrontendToolRequests).toHaveBeenCalledTimes(1)

    transports[1]?.close({suspended: true})
    await vi.waitFor(() => expect(store.loading).toBe(false))
    expect(transports).toHaveLength(2)
  })

  it('先回包后关：回包时活连接仍 live ⇒ 不当场新建，关闭后 finally 恰补一次', async () => {
    await restoredStore()
    api.uiSnapshot.mockResolvedValue(snapshot({snapshotVersion: '85', coveredSeq: '58'}))
    const ack = deferred<{reissued: Array<{toolCallId: string; name: string; executionToken: string}>}>()
    api.reissueFrontendToolRequests.mockImplementationOnce(() => ack.promise)

    await emitTokenless()
    ack.resolve({reissued: [{toolCallId: TOOL, name: 'download_export_files', executionToken: TOKEN}]})
    await Promise.resolve()
    await Promise.resolve()
    expect(transports).toHaveLength(1)
    expect(api.reattachRun).toHaveBeenCalledTimes(1)

    transports[0]?.close({suspended: true})
    await vi.waitFor(() => expect(transports).toHaveLength(2))
    expect(transports[1]?.options.lastSeq).toBe('58')
    expect(transports[1]?.options.awaitingInput).toBe(true)
    expect(api.reattachRun).toHaveBeenCalledTimes(2)
  })

  it('形态 A：活连接交付 token 帧并 claim ⇒ 不重挂，关闭后也不补挂', async () => {
    await restoredStore()
    api.uiSnapshot.mockResolvedValue(snapshot({snapshotVersion: '85', coveredSeq: '58'}))
    const ack = deferred<{reissued: Array<{toolCallId: string; name: string; executionToken: string}>}>()
    api.reissueFrontendToolRequests.mockImplementationOnce(() => ack.promise)

    await emitTokenless()
    ack.resolve({reissued: [{toolCallId: TOOL, name: 'download_export_files', executionToken: TOKEN}]})
    await Promise.resolve()
    transports[0]?.emit(requestFrame('59', TOKEN))

    await vi.waitFor(() => expect(api.frontendToolResult).toHaveBeenCalledTimes(1))
    expect(api.frontendToolClaim).toHaveBeenCalledTimes(1)
    expect(frontendTools.executeFrontendTool).toHaveBeenCalledTimes(1)

    transports[0]?.close({suspended: true})
    await Promise.resolve()
    await Promise.resolve()
    expect(transports).toHaveLength(1)
    expect(api.reattachRun).toHaveBeenCalledTimes(1)
  })

  it('重复投递同号 token 帧：claim/执行/回灌各一次', async () => {
    await restoredStore()
    api.uiSnapshot.mockResolvedValue(snapshot({snapshotVersion: '85', coveredSeq: '58'}))
    const ack = deferred<{reissued: Array<{toolCallId: string; name: string; executionToken: string}>}>()
    api.reissueFrontendToolRequests.mockImplementationOnce(() => ack.promise)

    await emitTokenless()
    transports[0]?.close({suspended: true})
    ack.resolve({reissued: [{toolCallId: TOOL, name: 'download_export_files', executionToken: TOKEN}]})
    await vi.waitFor(() => expect(transports).toHaveLength(2))

    transports[1]?.emit(requestFrame('59', TOKEN))
    transports[1]?.emit(requestFrame('59', TOKEN))
    await vi.waitFor(() => expect(api.frontendToolResult).toHaveBeenCalledTimes(1))
    await Promise.resolve()

    expect(api.frontendToolClaim).toHaveBeenCalledTimes(1)
    expect(frontendTools.executeFrontendTool).toHaveBeenCalledTimes(1)
    expect(api.frontendToolResult).toHaveBeenCalledTimes(1)
    expect(api.reissueFrontendToolRequests).toHaveBeenCalledTimes(1)
  })

  it('回放帧先于 reissue 回包并已 claim：登记不残留、不补挂', async () => {
    await restoredStore()
    api.uiSnapshot.mockResolvedValue(snapshot({snapshotVersion: '85', coveredSeq: '58'}))
    const ack = deferred<{reissued: Array<{toolCallId: string; name: string; executionToken: string}>}>()
    api.reissueFrontendToolRequests.mockImplementationOnce(() => ack.promise)

    await emitTokenless()
    // 服务端在 reissue 处理中同步发帧：回包尚未 resolve，帧先由活连接送达并 claim。
    transports[0]?.emit(requestFrame('59', TOKEN))
    await vi.waitFor(() => expect(api.frontendToolResult).toHaveBeenCalledTimes(1))
    expect(api.frontendToolClaim).toHaveBeenCalledTimes(1)

    ack.resolve({reissued: [{toolCallId: TOOL, name: 'download_export_files', executionToken: TOKEN}]})
    await Promise.resolve()
    transports[0]?.close({suspended: true})
    await Promise.resolve()
    await Promise.resolve()

    expect(transports).toHaveLength(1)
    expect(api.reattachRun).toHaveBeenCalledTimes(1)
    expect(frontendTools.executeFrontendTool).toHaveBeenCalledTimes(1)
  })

  it('done 迟到：不重挂、不写 token、零执行', async () => {
    await restoredStore()
    api.uiSnapshot.mockResolvedValue(snapshot({snapshotVersion: '85', coveredSeq: '58'}))
    const ack = deferred<{reissued: Array<{toolCallId: string; name: string; executionToken: string}>}>()
    api.reissueFrontendToolRequests.mockImplementationOnce(() => ack.promise)

    await emitTokenless()
    transports[0]?.emit({type: 'done', runId: RUN, seq: '59'})
    transports[0]?.close({suspended: true})
    ack.resolve({reissued: [{toolCallId: TOOL, name: 'download_export_files', executionToken: TOKEN}]})
    await Promise.resolve()
    await Promise.resolve()

    expect(transports).toHaveLength(1)
    expect(api.frontendToolClaim).not.toHaveBeenCalled()
    expect(frontendTools.executeFrontendTool).not.toHaveBeenCalled()
    expect(api.frontendToolResult).not.toHaveBeenCalled()
  })

  it('stop 迟到：不重挂、零执行', async () => {
    const store = await restoredStore()
    api.uiSnapshot.mockResolvedValue(snapshot({snapshotVersion: '85', coveredSeq: '58'}))
    const ack = deferred<{reissued: Array<{toolCallId: string; name: string; executionToken: string}>}>()
    api.reissueFrontendToolRequests.mockImplementationOnce(() => ack.promise)

    await emitTokenless()
    await store.stop()
    ack.resolve({reissued: [{toolCallId: TOOL, name: 'download_export_files', executionToken: TOKEN}]})
    await Promise.resolve()
    await Promise.resolve()

    expect(transports).toHaveLength(1)
    expect(api.frontendToolClaim).not.toHaveBeenCalled()
    expect(frontendTools.executeFrontendTool).not.toHaveBeenCalled()
  })

  it('resetSession 迟到：不重挂、零执行', async () => {
    const store = await restoredStore()
    api.uiSnapshot.mockResolvedValue(snapshot({snapshotVersion: '85', coveredSeq: '58'}))
    const ack = deferred<{reissued: Array<{toolCallId: string; name: string; executionToken: string}>}>()
    api.reissueFrontendToolRequests.mockImplementationOnce(() => ack.promise)

    await emitTokenless()
    await store.resetSession()
    ack.resolve({reissued: [{toolCallId: TOOL, name: 'download_export_files', executionToken: TOKEN}]})
    await Promise.resolve()
    await Promise.resolve()

    expect(transports).toHaveLength(1)
    expect(api.frontendToolClaim).not.toHaveBeenCalled()
    expect(frontendTools.executeFrontendTool).not.toHaveBeenCalled()
  })

  it('无 runSeq 锚点：不重挂、不 restore、缺口可观测、零执行', async () => {
    const store = await restoredStore()
    api.uiSnapshot.mockResolvedValue(snapshot({snapshotVersion: '85', coveredSeq: '58'}))
    const ack = deferred<{reissued: Array<{toolCallId: string; name: string; executionToken: string}>}>()
    api.reissueFrontendToolRequests.mockImplementationOnce(() => ack.promise)

    await emitTokenless()
    delete store.runSeq[RUN]
    transports[0]?.close({suspended: true})
    ack.resolve({reissued: [{toolCallId: TOOL, name: 'download_export_files', executionToken: TOKEN}]})
    await vi.waitFor(() => expect(store.recoveryGap?.reason).toBe('snapshot-unavailable'))

    expect(transports).toHaveLength(1)
    expect(api.frontendToolClaim).not.toHaveBeenCalled()
    expect(frontendTools.executeFrontendTool).not.toHaveBeenCalled()
  })

  it('重挂网络失败：不自动第二次重挂，缺口可观测、零执行', async () => {
    const store = await restoredStore()
    api.uiSnapshot.mockResolvedValue(snapshot({snapshotVersion: '85', coveredSeq: '58'}))
    const ack = deferred<{reissued: Array<{toolCallId: string; name: string; executionToken: string}>}>()
    api.reissueFrontendToolRequests.mockImplementationOnce(() => ack.promise)

    await emitTokenless()
    transports[0]?.close({suspended: true})
    api.reattachRun.mockRejectedValueOnce(new Error('delivery network down'))
    ack.resolve({reissued: [{toolCallId: TOOL, name: 'download_export_files', executionToken: TOKEN}]})
    await vi.waitFor(() => expect(api.reattachRun).toHaveBeenCalledTimes(2))
    await vi.waitFor(() => expect(store.recoveryGap?.reason).toBe('snapshot-unavailable'))
    await Promise.resolve()
    await Promise.resolve()

    expect(api.reattachRun).toHaveBeenCalledTimes(2)
    expect(transports).toHaveLength(1)
    expect(api.frontendToolClaim).not.toHaveBeenCalled()
    expect(frontendTools.executeFrontendTool).not.toHaveBeenCalled()
  })
})
