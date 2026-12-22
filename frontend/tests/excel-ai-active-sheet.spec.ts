import { describe, expect, it } from 'vitest'
import { findDataSheet, isRegisteredDataSheet } from '@/utils/excel'

type SpreadSheet = NonNullable<ReturnType<typeof findDataSheet>>

function sheet(name: string): SpreadSheet {
    return {name: () => name} as unknown as SpreadSheet
}

function workbook(sheets: SpreadSheet[]): Parameters<typeof findDataSheet>[0] {
    return {
        getSheetCount: () => sheets.length,
        getSheet: (index: number) => sheets[index]
    } as unknown as Parameters<typeof findDataSheet>[0]
}

describe('当前活动注册数据 sheet 身份', () => {
    it('findDataSheet 选择首个非 _ 前缀数据表；辅助表不算注册数据 sheet', () => {
        const data = sheet('DataSheet')
        const aux = sheet('_Aux')
        const wb = workbook([aux, data])
        expect(findDataSheet(wb)).toBe(data)
        expect(isRegisteredDataSheet(wb, data)).toBe(true)
        expect(isRegisteredDataSheet(wb, aux)).toBe(false)
    })
})
