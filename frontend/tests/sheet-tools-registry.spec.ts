/**
 * Task 3：AI 在线编辑器与九个表格工具从 AI 面退场。
 *
 * <p>断言两件事：十个工具不再出现在前端工具注册/披露、也没有浏览器侧执行器；
 * 人工下载（`download_export_files`）与上传交接扩展点（`UI_HANDOFF_TOOLS`）仍在。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { FRONTEND_TOOLS, UI_HANDOFF_TOOLS, findFrontendTool } from '@/types/tools'
import { executeFrontendTool } from '@/utils/frontend-tools'
import { useWorkspaceStore } from '@/stores/workspace'

vi.mock('@/router', () => ({
  default: { push: async () => undefined },
  ROUTE_NAMES: new Proxy({}, { get: (_target, key) => String(key) })
}))

const RETIRED_AI_EXPORT_TOOLS = [
  'open_export_file_editor',
  'read_sheet_summary',
  'aggregate_sheet',
  'inspect_columns',
  'review_cells',
  'find_rows',
  'normalize_column',
  'replace_values',
  'update_rows',
  'undo_last_sheet_edit'
] as const

beforeEach(() => {
  setActivePinia(createPinia())
  useWorkspaceStore().enterPage({
    pageId: 'export',
    page: 'export',
    taskType: 'EXPORT',
    step: 'EXPORT',
    taskId: 7
  })
})

describe('Task 3 十个工具退场', () => {
  it('前端工具注册表只剩人工下载，十个工具均无描述', () => {
    expect(FRONTEND_TOOLS.map((tool) => tool.name)).toEqual(['download_export_files', 'excel_navigate', 'excel_state', 'excel_edit', 'excel_history', 'excel_find', 'excel_replace'])
    expect(RETIRED_AI_EXPORT_TOOLS.map((name) => findFrontendTool(name)))
        .toEqual(RETIRED_AI_EXPORT_TOOLS.map(() => null))
  })

  it('退场的表格工具经执行入口一律不可用，且明确说明没有浏览器侧执行器', async () => {
    const execution = await executeFrontendTool({
      name: 'replace_values',
      args: {defCode: 'DEMO', columnCodes: ['code'], search: 'A', replace: 'B'},
      budgetMs: 5_000
    })
    expect(execution.outcome).toBe('failed')
    expect(execution.availability).toBe('unavailable')
    expect(execution.result).toContain('未知前端工具')
  })

  it('退场的在线编辑器经执行入口不可用（不再有页面 handler 兜底）', async () => {
    const execution = await executeFrontendTool({
      name: 'open_export_file_editor',
      args: {taskId: 7, defCode: 'DEMO'},
      budgetMs: 5_000
    })
    expect(execution.outcome).toBe('failed')
    expect(execution.availability).toBe('unavailable')
    expect(execution.result).toContain('未知前端工具')
  })
})

describe('Task 3 人工能力保留', () => {
  it('人工下载仍登记为前端工具（scope 与风险不变）', () => {
    const descriptor = findFrontendTool('download_export_files')
    expect(descriptor?.riskLevel).toBe('READ')
    expect(descriptor?.scopePatterns).toEqual(['task:EXPORT/EXPORT'])
  })

  it('上传交接扩展点保留：UI_HANDOFF_TOOLS 仍含 ui_request_upload', () => {
    expect(UI_HANDOFF_TOOLS.has('ui_request_upload')).toBe(true)
  })
})
