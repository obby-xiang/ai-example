import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'

const post = vi.hoisted(() => vi.fn(async () => ({ accepted: true })))

vi.mock('@/api/http', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/api/http')>()
  return { ...actual, post }
})

import { confirm, frontendToolResult } from '@/api/ai'
import { registerPageHandler, useWorkspaceStore } from '@/stores/workspace'

describe('HITL 提交通道始终尝试携带当前工作区上下文', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    post.mockClear()
    registerPageHandler('export.taskDetailReady', () => true)
  })

  it('同任务 confirm 请求体带 context（页面/步骤/勾选/selectionSynced）', async () => {
    const workspace = useWorkspaceStore()
    workspace.enterPage({
      pageId: 'export',
      page: 'export',
      taskType: 'EXPORT',
      step: 'EXPORT',
      taskId: 42,
      selectedDefs: []
    })

    await confirm({ runId: 'r-1', toolCallId: 'c-1', approved: true }, { headers: { 'X-Tenant-Id': 't-1' } })

    const [path, body, config] = post.mock.calls[0] as unknown as [
      string,
      Record<string, unknown>,
      Record<string, unknown>
    ]
    expect(path).toBe('/ai/confirm')
    expect(config).toEqual({ headers: { 'X-Tenant-Id': 't-1' } })
    expect(body.runId).toBe('r-1')
    const context = body.context as Record<string, unknown>
    expect(context).toBeTruthy()
    expect(context.step).toBe('EXPORT')
    expect(context.taskId).toBe('42')
    expect((context.extra as Record<string, unknown>).selectedDefs).toEqual([])
    expect((context.extra as Record<string, unknown>).selectionSynced).toBe(true)
  })

  it('同任务 frontendToolResult 请求体同样带 context', async () => {
    const workspace = useWorkspaceStore()
    workspace.enterPage({ pageId: 'import', page: 'import', taskType: 'IMPORT', step: 'PRECHECK', taskId: 7 })

    await frontendToolResult({ runId: 'r-2', toolCallId: 'c-2', result: 'ok' })

    const [path, body] = post.mock.calls[0] as unknown as [string, Record<string, unknown>]
    expect(path).toBe('/ai/frontend-tool-result')
    const context = body.context as Record<string, unknown>
    expect(context.step).toBe('PRECHECK')
    expect((context.extra as Record<string, unknown>).selectionSynced).toBe(false)
  })

  it('A 卡所属任务与当前 B 工作区不一致时 confirm 仍携带 B context 作为拒绝证据', async () => {
    const workspace = useWorkspaceStore()
    workspace.enterPage({ pageId: 'import', page: 'import', taskType: 'IMPORT', step: 'PRECHECK', taskId: 7 })

    await confirm({ runId: 'r-a', toolCallId: 'c-a', approved: true })

    const [, body] = post.mock.calls[0] as unknown as [string, Record<string, unknown>]
    const context = body.context as Record<string, unknown>
    expect(context).toBeTruthy()
    expect(context.page).toBe('import')
    expect(context.step).toBe('PRECHECK')
    expect(context.taskId).toBe('7')
    expect(Object.keys(body).filter((key) => key === 'context')).toHaveLength(1)
  })

  it('A 卡所属任务与当前 B 工作区不一致时 frontendToolResult 仍携带 B context 作为拒绝证据', async () => {
    const workspace = useWorkspaceStore()
    workspace.enterPage({ pageId: 'import', page: 'import', taskType: 'IMPORT', step: 'PRECHECK', taskId: 7 })

    await frontendToolResult({ runId: 'r-a', toolCallId: 'c-a', result: 'ok' })

    const [, body] = post.mock.calls[0] as unknown as [string, Record<string, unknown>]
    const context = body.context as Record<string, unknown>
    expect(context).toBeTruthy()
    expect(context.step).toBe('PRECHECK')
    expect(context.taskId).toBe('7')
    expect(Object.keys(body).filter((key) => key === 'context')).toHaveLength(1)
  })

  it('取消回灌（cancelled=true）同样携带当前工作区 context', async () => {
    const workspace = useWorkspaceStore()
    workspace.enterPage({ pageId: 'import', page: 'import', taskType: 'IMPORT', step: 'PRECHECK', taskId: 7 })

    await frontendToolResult({ runId: 'r-c', toolCallId: 'c-c', cancelled: true, source: 'host-cancel' })

    const [, body] = post.mock.calls[0] as unknown as [string, Record<string, unknown>]
    expect(body.cancelled).toBe(true)
    expect((body.context as Record<string, unknown>).taskId).toBe('7')
  })

  it('任务中心无任务页面 confirm 仍携带当前 context（taskId 为 null）', async () => {
    const workspace = useWorkspaceStore()
    workspace.enterPage({ pageId: 'tasks', page: 'tasks', taskType: null, step: null, taskId: null })

    await confirm({ runId: 'r-t', toolCallId: 'c-t', approved: true })

    const [, body] = post.mock.calls[0] as unknown as [string, Record<string, unknown>]
    const context = body.context as Record<string, unknown>
    expect(context.page).toBe('tasks')
    expect(context.taskId).toBeNull()
  })

  it('任务中心无任务页面 frontendToolResult 仍携带当前 context（taskId 为 null）', async () => {
    const workspace = useWorkspaceStore()
    workspace.enterPage({ pageId: 'tasks', page: 'tasks', taskType: null, step: null, taskId: null })

    await frontendToolResult({ runId: 'r-t', toolCallId: 'c-t', result: 'ok' })

    const [, body] = post.mock.calls[0] as unknown as [string, Record<string, unknown>]
    const context = body.context as Record<string, unknown>
    expect(context.page).toBe('tasks')
    expect(context.taskId).toBeNull()
  })

  it('原 taskId=null 的创建前场景仍携带当前 context', async () => {
    const workspace = useWorkspaceStore()
    workspace.enterPage({ pageId: 'export', page: 'export', taskType: 'EXPORT', step: 'SELECT_DEFS', taskId: 42 })

    await confirm({ runId: 'r-create', toolCallId: 'c-create', approved: true })

    const [, body] = post.mock.calls[0] as unknown as [string, Record<string, unknown>]
    expect((body.context as Record<string, unknown>).taskId).toBe('42')
  })

  it('无活动 pinia 时 confirm 不伪造 context 且请求正常发出', async () => {
    setActivePinia(undefined as unknown as ReturnType<typeof createPinia>)

    await confirm({ runId: 'r-no-pinia', toolCallId: 'c-no-pinia', approved: true })

    const [path, body] = post.mock.calls[0] as unknown as [string, Record<string, unknown>]
    expect(path).toBe('/ai/confirm')
    expect(body.runId).toBe('r-no-pinia')
    expect(Object.keys(body)).not.toContain('context')
  })

  it('无活动 pinia 时 frontendToolResult 不伪造 context 且请求正常发出', async () => {
    setActivePinia(undefined as unknown as ReturnType<typeof createPinia>)

    await frontendToolResult({ runId: 'r-no-pinia', toolCallId: 'c-no-pinia', result: 'ok' })

    const [path, body] = post.mock.calls[0] as unknown as [string, Record<string, unknown>]
    expect(path).toBe('/ai/frontend-tool-result')
    expect(body.runId).toBe('r-no-pinia')
    expect(Object.keys(body)).not.toContain('context')
  })
})
