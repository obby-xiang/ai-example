/**
 * AI 可视可操作专项 · 注册表防漂移（设计稿 §4.3 / T-42）。
 *
 * 上传交接已退出活动注册：{@code ui_request_upload} 不再有 `FRONTEND_TOOLS` 描述符，
 * 仅保留 `UI_HANDOFF_TOOLS` 作为帧路由扩展点（当前无生产者）。
 */
import { describe, expect, it } from 'vitest'
import { FRONTEND_TOOLS, UI_HANDOFF_TOOLS, findFrontendTool } from '@/types/tools'

describe('T-42：前端登记表与权威名册一致', () => {
  it('上传交接已退出活动注册，仅保留帧路由集合', () => {
    expect([...UI_HANDOFF_TOOLS]).toEqual(['ui_request_upload'])
    expect(findFrontendTool('ui_request_upload')).toBeNull()
  })

  it('既有前端工具登记不受影响', () => {
    const names = FRONTEND_TOOLS.map((tool) => tool.name)
    for (const name of ['open_export_file_editor', 'download_export_files', 'read_sheet_summary',
      'aggregate_sheet', 'inspect_columns', 'review_cells', 'find_rows', 'normalize_column', 'replace_values',
      'update_rows', 'undo_last_sheet_edit']) {
      expect(names).toContain(name)
    }
  })
})
