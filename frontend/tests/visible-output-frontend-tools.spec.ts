/**
 * 用户与模型可见输出整改 第9项：前端工具 catch 不再把异常原文回灌模型或直接通知用户。
 *
 * 三条路由（注册工具 / ui_event 工作区动作 / 页面 handler）分别通过真实
 * `executeFrontendTool` → `useAiStore.runFrontendTool` 驱动：断言回灌 POST 的 `result`
 * 不含异常原文，degraded/unavailable 通知走 `FRONTEND_EXECUTOR_FAILED` i18n 安全码；
 * 异常仍由 `logCaughtError` 输出到 console.error；正常工具结果保持原样。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import type { ChatMessage, ToolPart } from '@/types/ai'
import type { SseFrame } from '@/types/sse'
import { useAiStore } from '@/stores/ai'
import {
  registerPageHandler,
  unregisterPageHandler,
  useWorkspaceStore
} from '@/stores/workspace'
import {
  executeFrontendTool,
  makeExecution,
  registerFrontendToolExecutor,
  unregisterFrontendToolExecutor
} from '@/utils/frontend-tools'
import { findFrontendTool } from '@/types/tools'
import { installIdentityFixture } from './ai-identity-fixture'
import { FakeLockManager } from './tab-ownership-fixtures'

const dispatchMock = vi.hoisted(() => vi.fn())

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  reattachRun: vi.fn(),
  chat: vi.fn(),
  cancel: vi.fn(),
  deleteHistory: vi.fn(),
  frontendToolResult: vi.fn(),
  confirm: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))

vi.mock('@/router', () => ({
  default: { push: async () => undefined },
  ROUTE_NAMES: new Proxy({}, { get: (_target, key) => String(key) })
}))

vi.mock('@/stores/workspace', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/stores/workspace')>()
  return {
    ...actual,
    dispatchUiEvent: dispatchMock
  }
})

const SECRET = '内部异常原文-secret-stack-0xDEAD'

type ToolRequestFrame = Extract<SseFrame, { type: 'frontend_tool_request' }>

function toolPart(message: ChatMessage, toolCallId: string): ToolPart {
  const part = message.parts.find((item) => item.kind === 'tool' && item.toolCallId === toolCallId)
  expect(part).toBeDefined()
  return part as ToolPart
}

function armTool(
  store: ReturnType<typeof useAiStore>,
  toolCallId: string,
  name: string,
  args: Record<string, unknown>
): { message: ChatMessage; frame: ToolRequestFrame } {
  const message = store.appendAssistantMessage('')
  const rawArgs = JSON.stringify(args)
  store.upsertToolPart(message, {
    toolCallId,
    name,
    kind2: 'FRONTEND',
    status: 'pending',
    args: rawArgs,
    requiresAction: false
  })
  return {
    message,
    frame: {
      type: 'frontend_tool_request',
      toolCallId,
      name,
      args: rawArgs,
      timeoutSeconds: 120,
      runId: 'run-visible-output',
      seq: '2'
    }
  }
}

beforeEach(() => {
  sessionStorage.clear()
  setActivePinia(createPinia())
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.history.mockResolvedValue({ sessionId: 'x', count: 0, messages: [] })
  api.runsCurrent.mockResolvedValue({
    found: false, runId: null, snapshotStatus: null, pendingEntries: [],
    unresolvedExternal: [], awaitingExternal: false, archiveMaxSeq: '0'
  })
  api.frontendToolResult.mockResolvedValue({ accepted: true, duplicate: false })
  api.cancel.mockResolvedValue({ cancelled: true, alreadyCancelled: false })
  api.deleteHistory.mockResolvedValue({})
  dispatchMock.mockReset()
  vi.stubGlobal('navigator', { ...navigator, locks: new FakeLockManager() })
  installIdentityFixture()
})

afterEach(() => {
  useAiStore().adoptFreshSession()
  unregisterFrontendToolExecutor('download_export_files')
  unregisterPageHandler('visible.throw')
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
})

describe('前端镜像工具描述与下载前置条件一致', () => {
  it('download_export_files 描述明确先读工作区、仅满足条件才调用、否则不调用并说明状态', () => {
    const download = findFrontendTool('download_export_files')
    expect(download).not.toBeNull()
    const text = download?.description ?? ''
    expect(text).toContain('先读取 get_workspace_state')
    expect(text).toContain('当前任务为 EXPORT')
    expect(text).toContain('导出文件清单非空且包含全部请求 defCodes')
    expect(text).toContain('最近作业不是 PENDING/RUNNING')
    expect(text).toContain('任一条件不满足时不得调用')
    expect(text).not.toContain('预检会拒绝')
  })
})

describe('第9项：三路由异常 catch 回灌与通知', () => {
  it('路由1 注册工具：回灌 result 无异常原文、通知走 FRONTEND_EXECUTOR_FAILED、日志保留原文', async () => {
    const consoleSpy = vi.spyOn(console, 'error').mockImplementation(() => undefined)
    registerFrontendToolExecutor('download_export_files', () => {
      throw new Error(SECRET)
    })
    useWorkspaceStore().enterPage({ pageId: 'export', page: 'export', taskType: 'EXPORT', step: 'EXPORT', taskId: 7 })
    const store = useAiStore()
    store.activeRunId = 'run-visible-output'
    const { message, frame } = armTool(store, 'route-1', 'download_export_files', { taskId: 7, defCodes: ['DEMO'] })

    await store.runFrontendTool(message, frame)
    await flushPromises()

    const part = toolPart(message, 'route-1')
    expect(part.result).toContain('下载导出文件')
    expect(part.result).toContain('重试')
    expect(part.result).not.toContain(SECRET)
    expect(part.userTextCode).toBe('FRONTEND_EXECUTOR_FAILED')
    expect(api.frontendToolResult).toHaveBeenCalledWith(
      expect.objectContaining({
        toolCallId: 'route-1',
        result: expect.not.stringContaining(SECRET),
        outcome: 'failed'
      }),
      expect.anything()
    )
    expect(store.noticeCode).toBe('ai.panel.toolResult.FRONTEND_EXECUTOR_FAILED')
    expect(String(store.notice ?? '')).not.toContain(SECRET)
    expect(JSON.stringify(consoleSpy.mock.calls)).toContain(SECRET)
  })

  it('路由2 ui_event：回灌 result 无异常原文、带 FRONTEND_EXECUTOR_FAILED、通知不显示 raw notice', async () => {
    const consoleSpy = vi.spyOn(console, 'error').mockImplementation(() => undefined)
    dispatchMock.mockRejectedValue(new Error(SECRET))
    const store = useAiStore()
    store.activeRunId = 'run-visible-output'
    const { message, frame } = armTool(store, 'route-2', 'refresh_tasks', {})

    await store.runFrontendTool(message, frame)
    await flushPromises()

    const part = toolPart(message, 'route-2')
    expect(part.result).toContain('refresh_tasks')
    expect(part.result).toContain('重试')
    expect(part.result).not.toContain(SECRET)
    expect(part.userTextCode).toBe('FRONTEND_EXECUTOR_FAILED')
    expect(api.frontendToolResult).toHaveBeenCalledWith(
      expect.objectContaining({
        toolCallId: 'route-2',
        result: expect.not.stringContaining(SECRET),
        outcome: 'failed'
      }),
      expect.anything()
    )
    expect(store.noticeCode).toBe('ai.panel.toolResult.FRONTEND_EXECUTOR_FAILED')
    expect(String(store.notice ?? '')).not.toContain('工作区动作')
    expect(String(store.notice ?? '')).not.toContain(SECRET)
    expect(JSON.stringify(consoleSpy.mock.calls)).toContain(SECRET)
  })

  it('路由3 页面 handler：回灌 result 无异常原文、带 FRONTEND_EXECUTOR_FAILED、日志保留原文', async () => {
    const consoleSpy = vi.spyOn(console, 'error').mockImplementation(() => undefined)
    registerPageHandler('visible.throw', () => {
      throw new Error(SECRET)
    })
    const store = useAiStore()
    store.activeRunId = 'run-visible-output'
    const { message, frame } = armTool(store, 'route-3', 'visible.throw', {})

    await store.runFrontendTool(message, frame)
    await flushPromises()

    const part = toolPart(message, 'route-3')
    expect(part.result).toContain('visible.throw')
    expect(part.result).toContain('重试')
    expect(part.result).not.toContain(SECRET)
    expect(part.userTextCode).toBe('FRONTEND_EXECUTOR_FAILED')
    expect(api.frontendToolResult).toHaveBeenCalledWith(
      expect.objectContaining({
        toolCallId: 'route-3',
        result: expect.not.stringContaining(SECRET),
        outcome: 'failed'
      }),
      expect.anything()
    )
    expect(store.noticeCode).toBe('ai.panel.toolResult.FRONTEND_EXECUTOR_FAILED')
    expect(String(store.notice ?? '')).not.toContain(SECRET)
    expect(JSON.stringify(consoleSpy.mock.calls)).toContain(SECRET)
  })

  it('下载预检结构化失败：store 回灌 POST、ToolPart 与用户可见文本均保留同一 preflight.message，不走 FRONTEND_EXECUTOR_FAILED', async () => {
    const reason = '导出作业 #99 尚未完成，本次未触发下载；请等待完成后再试'
    registerFrontendToolExecutor('download_export_files', () => makeExecution({
      outcome: 'failed',
      availability: 'degraded',
      result: reason,
      code: 'UI_DOWNLOAD_PRECHECK_FAILED'
    }))
    useWorkspaceStore().enterPage({ pageId: 'export', page: 'export', taskType: 'EXPORT', step: 'EXPORT', taskId: 7 })
    const store = useAiStore()
    store.activeRunId = 'run-visible-output'
    const { message, frame } = armTool(store, 'route-preflight-failed', 'download_export_files',
      { taskId: 7, defCodes: ['DEMO'] })

    await store.runFrontendTool(message, frame)
    await flushPromises()

    const part = toolPart(message, 'route-preflight-failed')
    expect(part.result).toBe(reason)
    expect(part.userTextCode).toBeUndefined()
    expect(part.result).not.toContain('FRONTEND_EXECUTOR_FAILED')
    expect(api.frontendToolResult).toHaveBeenCalledWith(
      expect.objectContaining({
        toolCallId: 'route-preflight-failed',
        result: reason,
        outcome: 'failed',
        code: 'UI_DOWNLOAD_PRECHECK_FAILED'
      }),
      expect.anything()
    )
    expect(store.noticeCode).toBeNull()
    expect(store.notice).toBe(reason)
    expect(store.notice).not.toContain('FRONTEND_EXECUTOR_FAILED')
  })

  it('正常结果不变：三路由成功结果与 userTextCode 缺省保持原样', async () => {
    registerFrontendToolExecutor('download_export_files', () => '已发起下载')
    useWorkspaceStore().enterPage({ pageId: 'export', page: 'export', taskType: 'EXPORT', step: 'EXPORT', taskId: 7 })
    const route1 = await executeFrontendTool({
      name: 'download_export_files',
      args: { taskId: 7, defCodes: ['DEMO'] },
      budgetMs: 5_000
    })
    expect(route1).toMatchObject({ outcome: 'ok', availability: 'available', result: '已发起下载' })
    expect(route1.userTextCode).toBeUndefined()

    dispatchMock.mockResolvedValue({ handled: true, message: '任务列表已刷新' })
    const route2 = await executeFrontendTool({ name: 'refresh_tasks', args: {}, budgetMs: 5_000 })
    expect(route2).toMatchObject({ outcome: 'ok', availability: 'available', result: '任务列表已刷新' })
    expect(route2.userTextCode).toBeUndefined()

    registerPageHandler('visible.ok', () => '已完成某事')
    try {
      const route3 = await executeFrontendTool({ name: 'visible.ok', args: {}, budgetMs: 5_000 })
      expect(route3).toMatchObject({ outcome: 'ok', availability: 'available', result: '已完成某事' })
      expect(route3.userTextCode).toBeUndefined()
    } finally {
      unregisterPageHandler('visible.ok')
    }
  })
})
