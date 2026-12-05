/**
 * AI 可视可操作专项 · 注册表防漂移（设计稿 §4.3 / T-42）。
 *
 * 通用界面原语删除后只保留上传交接：前端 `FRONTEND_TOOLS` 必须登记
 * `ui_request_upload`，且其风险/scope 与权威名册一致。
 */
import { describe, expect, it } from 'vitest'
import {
  FRONTEND_TOOLS,
  UI_HANDOFF_TOOLS,
  UI_TOOL_NAMES,
  UI_TOOL_SCOPE_PATTERNS,
  findFrontendTool
} from '@/types/tools'
import { matchesScope } from '@/utils/frontend-tools'

/** 唯一留存的交接工具名（与后端 `@Tool(name=...)` 严格同名）。 */
const UI_TOOLS = ['ui_request_upload'] as const

describe('T-42：前端登记表与权威名册一致', () => {
  it('上传交接工具已登记，displayName/description/args 齐全', () => {
    expect([...UI_TOOL_NAMES]).toEqual([...UI_TOOLS])
    for (const name of UI_TOOLS) {
      const descriptor = findFrontendTool(name)
      expect(descriptor, `${name} 未登记`).not.toBeNull()
      expect(descriptor?.channel).toBe('FRONTEND')
      expect(descriptor?.displayName.length).toBeGreaterThan(0)
      expect(descriptor?.description.length).toBeGreaterThan(0)
      expect(descriptor?.args.length).toBeGreaterThan(0)
      expect(descriptor?.riskLevel).toBe('WRITE')
      expect(descriptor?.scopePatterns).toEqual([...UI_TOOL_SCOPE_PATTERNS])
    }
  })

  it('既有前端工具登记不受影响', () => {
    const names = FRONTEND_TOOLS.map((tool) => tool.name)
    for (const name of ['open_export_file_editor', 'download_export_files', 'read_sheet_summary',
      'aggregate_sheet', 'inspect_columns', 'review_cells', 'find_rows', 'normalize_column', 'replace_values',
      'update_rows', 'undo_last_sheet_edit']) {
      expect(names).toContain(name)
    }
  })

  it('交接工具集合只含 ui_request_upload（人围栏唯一入口）', () => {
    expect([...UI_HANDOFF_TOOLS]).toEqual(['ui_request_upload'])
  })

  it('scope 按区域存在性披露（ui:on）：有区域 / 显式 0 / 缺失三分支', () => {
    // 判据只用于收窄、永不用于授权；缺失（旧客户端 / E2E 桩）必须 fail-open —— 把缺失当 0
    // 会让旧客户端的工具静默消失（最难查的故障形态）。
    expect([...UI_TOOL_SCOPE_PATTERNS]).toEqual(['ui:on'])

    // 显式 0 ⇒ 不披露（页面没有可操作区域）
    expect(matchesScope(UI_TOOL_SCOPE_PATTERNS, {
      page: 'definitions',
      taskType: null,
      step: null,
      uiRegionCount: 0
    })).toBe(false)

    // 有区域 ⇒ 披露
    expect(matchesScope(UI_TOOL_SCOPE_PATTERNS, {
      page: 'import',
      taskType: 'IMPORT',
      step: 'UPLOAD',
      uiRegionCount: 2
    })).toBe(true)

    // 缺失 ⇒ 披露（fail-open）
    expect(matchesScope(UI_TOOL_SCOPE_PATTERNS, {
      page: 'definitions',
      taskType: null,
      step: null
    })).toBe(true)
  })
})
