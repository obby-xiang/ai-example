/**
 * M7（工具用户侧 i18n）+ M-C（语义等价）：四份重复源收口后的契约。
 *
 * 证红证据（施工前）：`TOOL_LABELS` 是 `AiPanel.vue` 内的字面量 map、`tool-summaries.ts`
 * 模板是中文裸串 ⇒ 本文件的 `t('tool.<name>.title')` 全为 key 原文（缺键）、切 en 后摘要不变。
 */
import { beforeEach, describe, expect, it } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import i18n from '@/locales'
import { useLocaleStore } from '@/stores/locale'
import { toolSummary, toolStatusWord, toolStatusWords } from '@/utils/tool-summaries'
import type { ToolPart } from '@/types/ai'

/** 迁移前 `AiPanel.vue#TOOL_LABELS` 的 zh 快照（逐字，S2 收口后必须仍相等）。 */
const LEGACY_TITLES: Record<string, string> = {
  list_config_defs: '列出配置定义',
  get_workspace_state: '读取工作区状态',
  start_export: '启动导出作业',
  download_export_files: '下载导出文件',
  navigate_to: '跳转页面',
  generative_form: '生成式表单',
  download_templates: '下载模板'
}

/** 迁移前 `tool-summaries.ts#summaryFor` 的 zh 快照（逐字）。 */
const LEGACY_SUMMARIES: Array<[string, string, string]> = [
  ['list_config_defs', '{}', '列出配置定义'],
  ['list_config_defs', '{"level":"GLOBAL"}', '列出配置定义（GLOBAL 层）'],
  ['get_workspace_state', '{}', '读取工作区状态'],
  ['create_task', '{"type":"EXPORT","title":"月报"}', '创建导出任务「月报」'],
  ['create_task', '{"type":"IMPORT"}', '创建导入任务'],
  ['start_export', '{"taskId":7}', '启动导出作业（任务 #7）'],
  ['start_export', '{}', '启动导出作业'],
  ['navigate_to', '{"page":"data"}', '跳转页面（data）'],
  ['open_page', '{"page":"data"}', '跳转页面（data）'],
  ['restore_task', '{"taskId":9}', '恢复任务 #9'],
  ['download_export_files', '{"defCodes":["A","B"]}', '下载导出文件（2 个配置项）'],
  ['download', '{"filename":"a.xlsx"}', '下载文件 a.xlsx'],
  ['generative_form', '{}', '生成式表单（待填写）'],
  ['cancel_job', '{"jobId":8}', '取消作业 #8'],
  ['refresh_tasks', '{}', '刷新任务列表']
]

function part(name: string, args: string, status: ToolPart['status'] = 'running'): ToolPart {
  return { id: `tc-${name}-${args}`, name, args, status } as unknown as ToolPart
}

describe('工具文案 i18n（M7-1/M7-2）', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    useLocaleStore().setLocale('zh-CN')
  })

  it('M7-1 zh 标题逐字等于迁移前 TOOL_LABELS 快照', () => {
    for (const [name, expected] of Object.entries(LEGACY_TITLES)) {
      expect(i18n.global.t(`tool.${name}.title`), name).toBe(expected)
    }
  })

  it('M7-1b en 标题全部存在且与 zh 不同（中文名保留的 langZh 除外）', () => {
    for (const name of Object.keys(LEGACY_TITLES)) {
      const en = i18n.global.t(`tool.${name}.title`, {}, { locale: 'en-US' })
      expect(en, name).not.toBe(`tool.${name}.title`)
    }
  })

  it('M7-2 未登记工具摘要为空，中英文不再有 unknown/fallback 文案', () => {
    const missing = i18n.global.t('tool.mystery_tool.title')
    expect(missing).toBe('tool.mystery_tool.title')
    expect(toolSummary(part('mystery_tool', '{}', 'failed'))).toBe('')
    for (const locale of ['zh-CN', 'en-US'] as const) {
      const messages = i18n.global.getLocaleMessage(locale) as { tool?: Record<string, unknown> }
      expect(messages.tool, locale).not.toHaveProperty('unknown')
      expect(messages.tool, locale).not.toHaveProperty('fallback')
    }
  })

  it('已删除三工具与 ResultView 文案无残留，摘要为空', () => {
    const removed = ['get_config_def', 'list_tasks', 'check_job_status'] as const
    for (const name of removed) {
      expect(i18n.global.t(`tool.${name}.title`)).toBe(`tool.${name}.title`)
      expect(toolSummary(part(name, '{}'))).toBe('')
    }
    for (const locale of ['zh-CN', 'en-US'] as const) {
      const messages = i18n.global.getLocaleMessage(locale) as {
        tool?: Record<string, unknown>
        resultview?: unknown
      }
      for (const name of removed) {
        expect(messages.tool, `${locale}.${name}`).not.toHaveProperty(name)
      }
      expect(messages, locale).not.toHaveProperty('resultview')
    }
  })

  it('状态词随语言切换，且 zh 与迁移前一致', () => {
    expect(toolStatusWord('pending')).toBe('待确认')
    expect(toolStatusWords().has('已跳过')).toBe(true)
    useLocaleStore().setLocale('en-US')
    expect(toolStatusWord('pending')).toBe('pending')
    expect(toolStatusWords().has('pending')).toBe(true)
  })

  it('F1 tool.status 四个 Excel 状态中英文键完整', () => {
    const expected = {
      'zh-CN': {
        undone: '已撤销',
        redone: '已重做',
        stale: '已过期',
        partially_applied: '部分生效'
      },
      'en-US': {
        undone: 'Undone',
        redone: 'Redone',
        stale: 'Stale',
        partially_applied: 'Partially applied'
      }
    } as const
    for (const locale of ['zh-CN', 'en-US'] as const) {
      const messages = i18n.global.getLocaleMessage(locale) as { tool?: { status?: Record<string, string> } }
      expect(messages.tool?.status, locale).toMatchObject(expected[locale])
      for (const [status, label] of Object.entries(expected[locale])) {
        expect(i18n.global.t(`tool.status.${status}`, {}, { locale }), `${locale} ${status}`).toBe(label)
      }
    }
  })

  it('en 下的摘要不是中文（模板已外置）', () => {
    useLocaleStore().setLocale('en-US')
    expect(toolSummary(part('start_export', '{"taskId":7}'))).toBe('Start export job (task #7)')
    expect(toolSummary(part('mystery_tool', '{}', 'failed'))).toBe('')
  })
})

describe('工具摘要 zh 逐字快照（C1）', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    useLocaleStore().setLocale('zh-CN')
  })

  it.each(LEGACY_SUMMARIES)('%s %s → %s', (name, args, expected) => {
    expect(toolSummary(part(name, args))).toBe(expected)
  })
})

describe('批C 新增工具文案：zh/en 摘要不落原始工具名', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    useLocaleStore().setLocale('zh-CN')
  })

  it('zh 标题与摘要', () => {
    expect(i18n.global.t('tool.download_export_files.title')).toBe('下载导出文件')
    expect(toolSummary(part('download_export_files', '{"defCodes":["A"]}'))).toBe('下载导出文件（1 个配置项）')
    expect(toolSummary(part('download_export_files', '{}'))).toBe('下载导出文件')
  })

  it('en 标题与摘要', () => {
    useLocaleStore().setLocale('en-US')
    expect(i18n.global.t('tool.download_export_files.title', {}, { locale: 'en-US' })).toBe('Download export files')
    expect(toolSummary(part('download_export_files', '{"defCodes":["A","B"]}'))).toBe('Download export files (2 definitions)')
  })
})
