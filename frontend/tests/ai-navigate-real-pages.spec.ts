/**
 * 真实页面导航（纯页面目标）：settings_ai / settings_ai_feedback / import 可导航且同页幂等；
 * 这些目标不带任务绑定，不读取设置表单。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { executeFrontendTool } from '@/utils/frontend-tools'
import { useWorkspaceStore } from '@/stores/workspace'
import { resetAiTestState } from './ai-fixtures'

const push = vi.hoisted(() => vi.fn(async () => undefined))

vi.mock('@/router', () => ({
  default: { push },
  ROUTE_NAMES: new Proxy({}, { get: (_target, key) => String(key) })
}))

beforeEach(() => {
  setActivePinia(createPinia())
  resetAiTestState()
  push.mockClear()
})

function enterTasks(): void {
  useWorkspaceStore().enterPage({ pageId: 'tasks', page: 'tasks', taskType: null, step: null, taskId: null })
}

function enterPage(pageId: 'settings_ai' | 'settings_ai_feedback' | 'import'): void {
  useWorkspaceStore().enterPage({ pageId, page: pageId, taskType: null, step: null, taskId: null })
}

describe('纯页面导航：真实设置/导入页', () => {
  it('navigate_to settings_ai：从任务中心 push aiSettings', async () => {
    enterTasks()
    const execution = await executeFrontendTool({
      name: 'navigate_to',
      args: { page: 'settings_ai' },
      runId: 'run-settings-ai',
      budgetMs: 5_000
    })
    expect(execution.outcome).toBe('ok')
    expect(execution.result).toBe('已打开目标页面')
    expect(push).toHaveBeenCalledWith({ name: 'aiSettings' })
  })

  it('navigate_to settings_ai_feedback：从任务中心 push aiFeedback', async () => {
    enterTasks()
    const execution = await executeFrontendTool({
      name: 'navigate_to',
      args: { page: 'settings_ai_feedback' },
      runId: 'run-settings-feedback',
      budgetMs: 5_000
    })
    expect(execution.outcome).toBe('ok')
    expect(execution.result).toBe('已打开目标页面')
    expect(push).toHaveBeenCalledWith({ name: 'aiFeedback' })
  })

  it('navigate_to import：纯页面导航且忽略 taskId（不绑定任务）', async () => {
    enterTasks()
    const execution = await executeFrontendTool({
      name: 'navigate_to',
      args: { page: 'import', taskId: 5 },
      runId: 'run-import-page',
      budgetMs: 5_000
    })
    expect(execution.outcome).toBe('ok')
    expect(execution.result).toBe('已打开目标页面')
    expect(push).toHaveBeenCalledWith({ name: 'importWizard' })
    expect(useWorkspaceStore().taskId).toBeNull()
  })

  it('同页幂等：settings_ai 已在该页 ⇒ push 0 次', async () => {
    enterPage('settings_ai')
    const execution = await executeFrontendTool({
      name: 'navigate_to',
      args: { page: 'settings_ai' },
      runId: 'run-same-settings-ai',
      budgetMs: 5_000
    })
    expect(execution.outcome).toBe('ok')
    expect(execution.result).toBe('已打开目标页面')
    expect(push).toHaveBeenCalledTimes(0)
  })

  it('同页幂等：settings_ai_feedback 已在该页 ⇒ push 0 次', async () => {
    enterPage('settings_ai_feedback')
    const execution = await executeFrontendTool({
      name: 'navigate_to',
      args: { page: 'settings_ai_feedback' },
      runId: 'run-same-settings-feedback',
      budgetMs: 5_000
    })
    expect(execution.outcome).toBe('ok')
    expect(execution.result).toBe('已打开目标页面')
    expect(push).toHaveBeenCalledTimes(0)
  })

  it('同页幂等：import 已在该页 ⇒ push 0 次', async () => {
    enterPage('import')
    const execution = await executeFrontendTool({
      name: 'navigate_to',
      args: { page: 'import' },
      runId: 'run-same-import',
      budgetMs: 5_000
    })
    expect(execution.outcome).toBe('ok')
    expect(execution.result).toBe('已打开目标页面')
    expect(push).toHaveBeenCalledTimes(0)
  })
})
