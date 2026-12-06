/**
 * M-A（底座）：i18n 装配与键集契约。
 *
 * 证红证据（装包前）：`frontend/src` + `package.json` 对 `vue-i18n|useI18n|createI18n` 零命中、
 * `node_modules` 无任何 intlify 包 ⇒ 本文件 import 即失败（勘察 §1.3 实测）。
 */
import { describe, expect, it } from 'vitest'
import { defineComponent, h } from 'vue'
import { mount } from '@vue/test-utils'
import { useI18n } from 'vue-i18n'
import i18n, { DEFAULT_LOCALE, SUPPORTED_LOCALES } from '@/locales'
import zhCN from '@/locales/zh-CN.json'
import enUS from '@/locales/en-US.json'

type Dict = { [key: string]: string | Dict }

/** 拍平成 `a.b.c` → 叶子值。 */
function flatten(dict: Dict, prefix = ''): Record<string, string> {
  const out: Record<string, string> = {}
  for (const [key, value] of Object.entries(dict)) {
    const path = prefix ? `${prefix}.${key}` : key
    if (typeof value === 'string') {
      out[path] = value
    } else {
      Object.assign(out, flatten(value, path))
    }
  }
  return out
}

/** 取出消息里的 `{name}` 占位符集合（B3）。 */
function placeholders(message: string): string[] {
  return [...message.matchAll(/\{(\w+)\}/g)].map((m) => m[1]).sort()
}

describe('i18n 底座（A1/A2）', () => {
  it('A1 装配：默认 zh-CN，$t 可用', () => {
    expect(i18n.global.locale.value).toBe('zh-CN')
    expect(i18n.global.t('common.app.title')).toBe('配置管理平台')
  })

  it('A1b Composition 模式：组件内 useI18n 拿到同一实例', () => {
    const Probe = defineComponent({
      setup() {
        const { t } = useI18n()
        return () => h('span', t('common.app.title'))
      }
    })
    const wrapper = mount(Probe)
    expect(wrapper.text()).toBe('配置管理平台')
  })

  it('A2 不嗅探 navigator.language：伪造 en-US 仍为 zh-CN', () => {
    const original = Object.getOwnPropertyDescriptor(globalThis.navigator, 'language')
    Object.defineProperty(globalThis.navigator, 'language', { value: 'en-US', configurable: true })
    try {
      expect(DEFAULT_LOCALE).toBe('zh-CN')
      expect(i18n.global.locale.value).toBe('zh-CN')
    } finally {
      if (original) Object.defineProperty(globalThis.navigator, 'language', original)
    }
  })

  it('A2b 支持语言表恰好两枚（zh-CN / en-US）', () => {
    expect([...SUPPORTED_LOCALES]).toEqual(['zh-CN', 'en-US'])
  })
})

describe('键集与插值契约（B1/B3）', () => {
  const zh = flatten(zhCN as Dict)
  const en = flatten(enUS as Dict)

  it('B1 键集双向对齐（zh ⊆ en 且 en ⊆ zh）', () => {
    const zhKeys = Object.keys(zh).sort()
    const enKeys = Object.keys(en).sort()
    expect(enKeys.filter((k) => !(k in zh))).toEqual([])
    expect(zhKeys.filter((k) => !(k in en))).toEqual([])
  })

  it('B3 同一 key 的 {占位符} 两侧同名同数', () => {
    const mismatched = Object.keys(zh)
      .filter((key) => key in en)
      .filter((key) => placeholders(zh[key]).join(',') !== placeholders(en[key]).join(','))
      .map((key) => ({ key, zh: placeholders(zh[key]), en: placeholders(en[key]) }))
    expect(mismatched).toEqual([])
  })

  it('B4 导入预检失败文案不再承诺“可直接继续”，改为先修复并重跑预检（双语）', () => {
    const zhCopy = zh['views.import.precheckFailed']
    const enCopy = en['views.import.precheckFailed']
    expect(zhCopy).toContain('重新执行预检查')
    expect(zhCopy).not.toContain('直接继续')
    expect(enCopy).toContain('run the pre-check again')
    expect(enCopy).not.toMatch(/continue/i)
  })

  it('B2 缺 key：渲染 key 原文而非空白（不抛）', () => {
    expect(i18n.global.t('no.such.key.exists')).toBe('no.such.key.exists')
  })
})

describe('批次 #11 文案：改写精确值 / 保留键快照', () => {
  const zh = flatten(zhCN as Dict)
  const en = flatten(enUS as Dict)

  it('#11 思考与通用错误卡文案', () => {
    expect(zh['ai.panel.thinkingLive']).toBe('思考中…')
    expect(en['ai.panel.thinkingLive']).toBe('Thinking…')
    expect(zh['ai.card.error.generic.title']).toBe('本轮未完成')
    expect(en['ai.card.error.generic.title']).toBe('This round did not finish')
    expect(zh['ai.card.error.summary.generic']).toBe('本轮未能完成，请重试。')
    expect(en['ai.card.error.summary.generic']).toBe('This round could not be completed. Please try again.')
  })

  it('#11 创建任务与导出筛选文案', () => {
    expect(zh['ai.panel.toolResult.CREATE_TASK_SUCCESS']).toBe('任务 #{id} 已创建，可以继续配置')
    expect(en['ai.panel.toolResult.CREATE_TASK_SUCCESS']).toBe('Task #{id} was created. You can configure it next.')
    expect(zh['ai.panel.toolResult.CREATE_TASK_CREATE_ONLY']).toBe('任务 #{id} 已创建，可以稍后配置')
    expect(en['ai.panel.toolResult.CREATE_TASK_CREATE_ONLY']).toBe('Task #{id} was created. You can configure it later.')
    expect(zh['exportFilter.allDataHint']).toBe('未填写条件时，导出全部数据。')
    expect(en['exportFilter.allDataHint']).toBe('When no conditions are filled in, all data is exported.')
    expect(zh['exportFilter.commonFilters']).toBe('通用条件')
    expect(en['exportFilter.commonFilters']).toBe('Common conditions')
    expect(zh['exportFilter.launchTitle']).toBe('确认条件并开始导出')
    expect(en['exportFilter.launchTitle']).toBe('Confirm conditions and start export')
    expect(zh['exportFilter.schemaLoadFailed']).toBe('筛选配置未能加载，已填内容保留，请重试。')
    expect(en['exportFilter.schemaLoadFailed'])
      .toBe('The filter configuration could not be loaded. Your input was preserved. Please try again.')
    expect(zh['views.export.msg.serverRowsZero']).toBe('没有符合条件的数据（0 行）')
    expect(en['views.export.msg.serverRowsZero']).toBe('No data matches the conditions (0 rows)')
  })

  it('#11 恢复与身份提示去掉实现词', () => {
    expect(zh['ai.panel.recoveryGap']).toBe('部分内容缺失')
    expect(en['ai.panel.recoveryGap']).toBe('Some content is missing')
    expect(zh['ai.panel.recoveryGapHint']).toBe('更早的部分内容已无法显示，你仍可继续提问。')
    expect(en['ai.panel.recoveryGapHint'])
      .toBe('Some earlier content can no longer be shown. You can keep asking questions.')
    expect(zh['ai.panel.historyLoadFailed']).toBe('更早的对话未能加载')
    expect(en['ai.panel.historyLoadFailed']).toBe('Earlier messages could not be loaded')
    expect(zh['ai.panel.recoveryFailed']).toBe('对话未能继续')
    expect(en['ai.panel.recoveryFailed']).toBe('The conversation could not continue')
    expect(zh['ai.panel.identityNotReady']).toBe('连接尚未准备好，发送已暂停')
    expect(en['ai.panel.identityNotReady']).toBe('The connection is not ready yet. Sending is paused.')
  })

  it('#11 保留键快照：本批不得顺手改动', () => {
    const preserved = [
      'views.export.selectedSummary',
      'ai.hitl.createTaskConsequence.EXPORT',
      'ai.hitl.createTaskConsequence.IMPORT',
      'ai.gf.multiSelect.selectAll',
      'ai.gf.multiSelect.selectedCount',
      'wizard.defs.fieldCount',
      'wizard.defs.dependencies',
      'views.export.msg.noResults',
      'exportFilter.optionsError',
      'ai.panel.args',
      'ai.panel.output',
      'ai.round.stopped',
      'ai.card.status.cancelled',
      'ai.card.readonly.cancelled',
      'ai.card.error.timeout.title',
      'ai.panel.turnUnconfirmed'
    ]
    const pick = (dict: Record<string, string>): Record<string, string> =>
      Object.fromEntries(preserved.map((key) => [key, dict[key]]))
    expect(pick(zh)).toEqual({
      'views.export.selectedSummary': '已选 {count} 个配置项；存在依赖关系的配置项将按依赖顺序导出。',
      'ai.hitl.createTaskConsequence.EXPORT': '仅创建任务，不会立即开始导出。',
      'ai.hitl.createTaskConsequence.IMPORT': '仅创建任务，不会立即开始导入。',
      'ai.gf.multiSelect.selectAll': '全选',
      'ai.gf.multiSelect.selectedCount': '已选 {selected}/{total}',
      'wizard.defs.fieldCount': '字段数',
      'wizard.defs.dependencies': '依赖',
      'views.export.msg.noResults': '尚无导出结果',
      'exportFilter.optionsError': '选项未能加载，已填写的内容保留。',
      'ai.panel.args': '参数',
      'ai.panel.output': '结果',
      'ai.round.stopped': '已停止',
      'ai.card.status.cancelled': '已取消',
      'ai.card.readonly.cancelled': '已取消',
      'ai.card.error.timeout.title': 'AI 响应超时',
      'ai.panel.turnUnconfirmed': '本轮结果未能确认'
    })
    expect(pick(en)).toEqual({
      'views.export.selectedSummary': '{count} definitions selected; definitions with dependencies are exported in dependency order.',
      'ai.hitl.createTaskConsequence.EXPORT': 'This only creates the task; exporting does not start yet.',
      'ai.hitl.createTaskConsequence.IMPORT': 'This only creates the task; importing does not start yet.',
      'ai.gf.multiSelect.selectAll': 'Select all',
      'ai.gf.multiSelect.selectedCount': '{selected}/{total} selected',
      'wizard.defs.fieldCount': 'Fields',
      'wizard.defs.dependencies': 'Depends on',
      'views.export.msg.noResults': 'No export results yet',
      'exportFilter.optionsError': 'Options could not be loaded. Your entries are preserved.',
      'ai.panel.args': 'Arguments',
      'ai.panel.output': 'Result',
      'ai.round.stopped': 'Stopped',
      'ai.card.status.cancelled': 'Cancelled',
      'ai.card.readonly.cancelled': 'Cancelled',
      'ai.card.error.timeout.title': 'The AI response timed out',
      'ai.panel.turnUnconfirmed': 'The result of this turn could not be confirmed'
    })
  })
})
