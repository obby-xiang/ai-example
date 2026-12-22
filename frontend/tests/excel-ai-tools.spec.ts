import { beforeEach, describe, expect, it } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import i18n from '@/locales'
import { useLocaleStore } from '@/stores/locale'
import { toolSummary } from '@/utils/tool-summaries'
import type { ToolPart } from '@/types/ai'

function part(name: string, args = '{}'): ToolPart {
    return {id: `tc-${name}`, name, args, status: 'running'} as unknown as ToolPart
}

function raw(locale: string, path: string): unknown {
    const message = i18n.global.getLocaleMessage(locale) as Record<string, unknown>
    return path.split('.').reduce<unknown>((node, key) =>
        node && typeof node === 'object' ? (node as Record<string, unknown>)[key] : undefined, message)
}

beforeEach(() => {
    setActivePinia(createPinia())
    useLocaleStore().setLocale('zh-CN')
})

describe('AI Excel 四工具中英文文案定稿', () => {
    it('工具卡 title/summary 逐字等于定稿', () => {
        const expected: Array<[string, string, string, string, string]> = [
            ['excel_navigate', '导航 Excel', '切换工作簿、工作表或选区', 'Navigate Excel', 'Switch workbook, worksheet, or selection'],
            ['excel_history', 'Excel 编辑历史', '按 AI 编辑计划撤销或恢复', 'Excel edit history', 'Undo or redo AI edit plans'],
            ['excel_find', '查找 Excel 内容', '在当前工作簿中查找', 'Find in Excel', 'Search the current workbook'],
            ['excel_replace', '替换 Excel 内容', '预览并确认替换', 'Replace in Excel', 'Preview and confirm replacement']
        ]
        for (const [name, zhTitle, zhSummary, enTitle, enSummary] of expected) {
            expect(i18n.global.t(`tool.${name}.title`)).toBe(zhTitle)
            expect(i18n.global.t(`tool.${name}.summary`)).toBe(zhSummary)
            expect(i18n.global.t(`tool.${name}.title`, {}, {locale: 'en-US'})).toBe(enTitle)
            expect(i18n.global.t(`tool.${name}.summary`, {}, {locale: 'en-US'})).toBe(enSummary)
            expect(toolSummary(part(name))).toBe(zhSummary)
            expect(toolSummary(part(name))).not.toBe(zhTitle)
        }
    })

    it('模态预览文案已废止，写入工具复用现有确认卡拒绝/批准按钮', () => {
        expect(raw('zh-CN', 'views.excelEditor.aiPreview')).toBeUndefined()
        expect(raw('en-US', 'views.excelEditor.aiPreview')).toBeUndefined()
        expect(raw('zh-CN', 'ai.panel.reject')).toBe('拒绝')
        expect(raw('zh-CN', 'ai.panel.approve')).toBe('批准')
        expect(i18n.global.t('ai.panel.reject')).toBe('拒绝')
        expect(i18n.global.t('ai.panel.approve')).toBe('批准')
    })
})
