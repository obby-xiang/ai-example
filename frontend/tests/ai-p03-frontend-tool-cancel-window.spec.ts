/**
 * P03（前端工具卡）：执行结局必须**先回灌受理、再写最终状态**，且异常/超时不得留永久 running。
 *
 * <h2>缺陷</h2>
 * `runFrontendTool` 原先在 `submitFrontendToolResult` **之前**就把段写成 succeeded。回灌 POST
 * 是一段真实 await 窗口（最坏 60s）：用户在这段里点「停止」，`stop()` 的
 * `cancelRoundParts` 只收 pending/running 段 —— 已经写成 succeeded 的段不在收敛范围内，
 * 于是本轮被停止、卡却仍写「已成功」。结局未受理就先落终态，正是"停止窗口无法取消"。
 *
 * <h2>口径（本文件锁住）</h2>
 * <ol>
 * <li>先回灌受理（`submitFrontendToolResult`），**仍在同轮**才写最终状态；</li>
 * <li>停止/换轮之后不得覆盖 `cancelled`（本地已收口的现场优先）；</li>
 * <li>异常必须收敛（finally 式），段不得永久停在 running；</li>
 * <li>迟到结局（停止后才返回的执行器）零写、零回灌 —— 既有约束不变。</li>
 * </ol>
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import type { ChatMessage, ToolPart } from '@/types/ai'
import type { SseFrame } from '@/types/sse'
import { useAiStore } from './d21-wire-store-fixture'
import { installIdentityFixture } from './ai-identity-fixture'
import { FakeLockManager } from './tab-ownership-fixtures'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  reattachRun: vi.fn(),
  chat: vi.fn(),
  cancel: vi.fn(),
  deleteHistory: vi.fn(),
  frontendToolResult: vi.fn(),
  confirm: vi.fn(),
  feedbackSubmit: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))

vi.mock('@/router', () => ({
  default: { push: async () => undefined },
  ROUTE_NAMES: new Proxy({}, { get: (_target, key) => String(key) })
}))

/** 只替换执行器（其余前端工具面照旧真实：`deriveFrontendToolBudgetMs` / `parseToolArgs` 等）。 */
const frontendTools = vi.hoisted(() => ({ executeFrontendTool: vi.fn() }))
vi.mock('@/utils/frontend-tools', async (importOriginal) => ({
  ...(await importOriginal<object>()) as object,
  executeFrontendTool: frontendTools.executeFrontendTool
}))

type ToolRequestFrame = Extract<SseFrame, { type: 'frontend_tool_request' }>

function toolPart(message: ChatMessage, toolCallId: string): ToolPart {
  const part = message.parts.find((item) => item.kind === 'tool' && item.toolCallId === toolCallId)
  expect(part).toBeDefined()
  return part as ToolPart
}

/** 按 `frontend_tool_request` 帧的落段形态造宿主：段先 pending，执行器开跑才转 running。 */
function armTool(
  store: ReturnType<typeof useAiStore>,
  toolCallId = 'p1'
): { message: ChatMessage; frame: ToolRequestFrame } {
  const message = store.appendAssistantMessage('')
  store.upsertToolPart(message, {
    toolCallId,
    name: 'probe.tool',
    kind2: 'FRONTEND',
    status: 'pending',
    args: '{}',
    requiresAction: false
  })
  return {
    message,
    frame: {
      type: 'frontend_tool_request',
      tabId: null,
      conversationId: 'conv-p03',
      version: 1,
      toolCallId,
      name: 'probe.tool',
      args: '{}',
      timeoutSeconds: 120,
      runId: 'run-p03',
      seq: '2'
    }
  }
}

const SUCCESS = { ok: true, outcome: 'ok' as const, availability: 'ok' as const, result: '已执行' }

beforeEach(() => {
  sessionStorage.clear()
  setActivePinia(createPinia())
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.history.mockResolvedValue({ sessionId: 'x', count: 0, messages: [] })
  api.runsCurrent.mockResolvedValue({
    found: false, runId: null, snapshotStatus: null, pendingEntries: [],
    unresolvedExternal: [], awaitingExternal: false
  })
  api.frontendToolResult.mockResolvedValue({})
  api.cancel.mockResolvedValue({ cancelled: true, alreadyCancelled: false })
  api.deleteHistory.mockResolvedValue({})
  frontendTools.executeFrontendTool.mockReset()
  installIdentityFixture()
})

afterEach(() => {
  useAiStore().adoptFreshSession()
  vi.unstubAllGlobals()
})

describe('P03：先回灌受理，仍在同轮才写最终状态', () => {
  it('停止落在回灌窗口内 ⇒ 卡保持 cancelled，不被写成 succeeded', async () => {
    frontendTools.executeFrontendTool.mockResolvedValue(SUCCESS)
    let releaseSubmit: (() => void) | null = null
    api.frontendToolResult.mockImplementation(() => new Promise<void>((resolve) => {
      releaseSubmit = () => resolve()
    }))

    const store = useAiStore()
    store.loading = true
    store.activeRunId = 'run-p03'
    const { message, frame } = armTool(store)

    const run = store.runFrontendTool(message, frame)
    await vi.waitFor(() => expect(api.frontendToolResult).toHaveBeenCalledTimes(1))
    // 回灌还没受理：段仍在 running（停止能收到它）
    expect(toolPart(message, 'p1').status).toBe('running')

    await store.stop()
    expect(toolPart(message, 'p1')).toMatchObject({ status: 'cancelled' })

    // 放行回灌应答（TS 的 CFA 看不到闭包内赋值，这里按仓内既有写法显式断言函数类型）
    const release = releaseSubmit as unknown as (() => void) | null
    release?.()
    await run

    // 停止已落地 ⇒ 迟到的"成功"不得把 cancelled 翻回去
    expect(toolPart(message, 'p1')).toMatchObject({ status: 'cancelled', decision: 'cancel' })
  })

  it('成功：回灌受理之后才写 succeeded，回灌体仍带执行器结局', async () => {
    frontendTools.executeFrontendTool.mockResolvedValue(SUCCESS)
    let statusAtSubmit: string | null = null
    const store = useAiStore()
    store.activeRunId = 'run-p03'
    const { message, frame } = armTool(store)
    api.frontendToolResult.mockImplementation(async () => {
      statusAtSubmit = toolPart(message, 'p1').status
      return {}
    })

    await store.runFrontendTool(message, frame)

    expect(statusAtSubmit).toBe('running')
    expect(toolPart(message, 'p1')).toMatchObject({
      status: 'succeeded',
      result: '已执行',
      requiresAction: false
    })
    expect(api.frontendToolResult).toHaveBeenCalledWith(
      expect.objectContaining({ runId: 'run-p03', toolCallId: 'p1', outcome: 'ok' }),
      expect.objectContaining({ headers: expect.any(Object) })
    )
  })

  it('迟到结局（停止后才返回的执行器）⇒ 零写、零回灌，段仍是 cancelled', async () => {
    let releaseExecution: (() => void) | null = null
    frontendTools.executeFrontendTool.mockImplementation(() => new Promise((resolve) => {
      releaseExecution = () => resolve(SUCCESS)
    }))

    const store = useAiStore()
    store.loading = true
    store.activeRunId = 'run-p03'
    const { message, frame } = armTool(store)

    const run = store.runFrontendTool(message, frame)
    await flushPromises()
    expect(toolPart(message, 'p1').status).toBe('running')

    await store.stop()
    const release = releaseExecution as unknown as (() => void) | null
    release?.()
    await run

    expect(toolPart(message, 'p1')).toMatchObject({ status: 'cancelled', decision: 'cancel' })
    expect(api.frontendToolResult).not.toHaveBeenCalled()
  })

  it('执行器异常 ⇒ finally 式收敛为 failed（不留永久 running）', async () => {
    vi.stubGlobal('navigator', { ...navigator, locks: new FakeLockManager() })
    frontendTools.executeFrontendTool.mockRejectedValue(new Error('执行器炸了'))

    const store = useAiStore()
    store.activeRunId = 'run-p03'
    const { message, frame } = armTool(store)

    await expect(store.runFrontendTool(message, frame)).resolves.toBeUndefined()

    expect(toolPart(message, 'p1').status).toBe('failed')
    expect(toolPart(message, 'p1').status).not.toBe('running')
    expect(toolPart(message, 'p1').requiresAction).toBe(false)
    expect(toolPart(message, 'p1').userTextCode).toBe('FRONTEND_EXECUTOR_FAILED')
    expect(toolPart(message, 'p1').result).toContain('前端工具执行异常')
  })

  it('执行器超时 ⇒ 段收敛为终态（不是永久 running），回灌带 outcome=timeout', async () => {
    frontendTools.executeFrontendTool.mockResolvedValue({
      ok: false,
      outcome: 'timeout',
      availability: 'degraded',
      result: '执行超时，本次未完成'
    })

    const store = useAiStore()
    store.activeRunId = 'run-p03'
    const { message, frame } = armTool(store)

    await store.runFrontendTool(message, frame)

    // 前端工具状态词表：timeout 落 failed（结局八态由回灌体承载，见 ui-receipt 的映射表）
    expect(toolPart(message, 'p1')).toMatchObject({ status: 'failed', result: '执行超时，本次未完成' })
    expect(api.frontendToolResult).toHaveBeenCalledWith(
      expect.objectContaining({ toolCallId: 'p1', outcome: 'timeout' }),
      expect.objectContaining({ headers: expect.any(Object) })
    )
  })
})


describe('定稿：前端工具用户投影与模型回执分离', () => {
  it('真实执行入口保留模型 result，卡段与通知使用结构化用户摘要', async () => {
    vi.stubGlobal('navigator', { ...navigator, locks: new FakeLockManager() })
    frontendTools.executeFrontendTool.mockResolvedValue({
      outcome: 'failed',
      availability: 'degraded',
      result: '界面写入：结论：未写入。下一步：重新核对页面',
      userTextCode: 'UI_HIGHLIGHTED'
    })
    const store = useAiStore()
    store.activeRunId = 'run-p03'
    const { message, frame } = armTool(store)
    await store.runFrontendTool(message, frame)
    expect(toolPart(message, 'p1')).toMatchObject({
      result: '界面写入：结论：未写入。下一步：重新核对页面',
      userTextCode: 'UI_HIGHLIGHTED'
    })
    expect(store.noticeCode).toBe('ai.panel.toolResult.UI_HIGHLIGHTED')
    expect(api.frontendToolResult).toHaveBeenCalledWith(
      expect.objectContaining({ result: '界面写入：结论：未写入。下一步：重新核对页面' }),
      expect.anything()
    )
  })
})


describe('定稿：恢复执行事实未知的用户投影', () => {
  it('completed/unknown 台账重放：不重复执行、段 unknown、回执不伪造成功', async () => {
    // 执行事实未知的恢复由本地 completed 台账重放承接；旧的 UNCERTAIN_RECOVERY 固定技术摘要已退场，
    // 用户核对现由权威恢复/manualRecovery 出口承接。
    const unknownResult = '页面动作执行结果未知'
    frontendTools.executeFrontendTool.mockResolvedValue({
      ok: false,
      outcome: 'unknown',
      availability: 'available',
      result: unknownResult
    })
    const store = useAiStore()
    store.activeRunId = 'run-p03'
    const { message, frame } = armTool(store, 'uncertain-copy')

    // 首次执行把 completed/unknown 写进本地台账（执行器必须给出真实结局，不得返回 undefined）。
    await store.runFrontendTool(message, frame)
    expect(frontendTools.executeFrontendTool).toHaveBeenCalledTimes(1)
    frontendTools.executeFrontendTool.mockClear()

    // 恢复/重投：新页签读同一份 completed/unknown 台账 ⇒ 只重放，不再执行。
    setActivePinia(createPinia())
    const recovered = useAiStore()
    recovered.activeRunId = 'run-p03'
    const replay = armTool(recovered, 'uncertain-copy')
    await recovered.runFrontendTool(replay.message, replay.frame)

    expect(frontendTools.executeFrontendTool).not.toHaveBeenCalled()
    const part = toolPart(replay.message, 'uncertain-copy')
    expect(part.status).toBe('unknown')
    expect(part.result).toBe(unknownResult)
    // 旧固定技术摘要与 userTextCode 已退场，不再把技术提示塞进用户投影。
    expect(part.userTextCode).toBeUndefined()
    expect(part.result).not.toContain('恢复时无法确认此前是否已执行')
    // 模型收到 completed/unknown 的结果重放，不伪造成功。
    expect(api.frontendToolResult).toHaveBeenLastCalledWith(
      expect.objectContaining({
        runId: 'run-p03',
        toolCallId: 'uncertain-copy',
        outcome: 'unknown',
        result: unknownResult
      }),
      expect.objectContaining({ headers: expect.any(Object) })
    )
  })
})
