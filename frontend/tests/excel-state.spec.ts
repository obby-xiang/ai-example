import { beforeEach, describe, expect, it } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { executeFrontendTool } from '@/utils/frontend-tools'
import { registerExcelAiTools, type ExcelAiHost } from '@/utils/excel-ai-tools'
import { useWorkspaceStore } from '@/stores/workspace'
import type { ActiveSheetRef, WorkbookStructure } from '@/types/excel-ai'
import {
    EXCEL_STATE_LIMIT_EXCEEDED,
    MAX_CELL_TEXT,
    MAX_SAMPLE_CELLS,
    MAX_SAMPLE_COLS,
    MAX_SAMPLE_ROWS,
    readWorksheetRangeDirect,
    trustedTemplateHeaderMetadata,
    worksheetSpansDirect
} from '@/utils/excel-state'
import { isRegisteredDataSheetEntry } from '@/utils/excel-data-sheets'

interface TestSheet {
    sheetName: string
    sheetIndex: number
    visible: boolean
    cells: string[][]
    spans?: {row: number; col: number; rowCount: number; colCount: number}[]
    headerRows: number[] | null
    conflict?: boolean
}

function structureOf(sheets: TestSheet[], activeIndex: number): WorkbookStructure {
    return {
        source: 'live',
        activeSheetIndex: activeIndex,
        sheets: sheets.map((sheet) => ({
            sheetName: sheet.sheetName,
            sheetIndex: sheet.sheetIndex,
            visible: sheet.visible,
            dataRowCount: Math.max(0, sheet.cells.length - (sheet.headerRows?.length ?? 0)),
            colCount: Math.max(0, ...sheet.cells.map((row) => row.length)),
            registered: isRegisteredDataSheetEntry({sheetName: sheet.sheetName, visible: sheet.visible})
        }))
    }
}

function makeHost(sheets: TestSheet[], activeIndex = 0) {
    const state = { writes: 0, reads: [] as Array<{range: unknown; target: string}> }
    const active = (): ActiveSheetRef => {
        const sheet = sheets[activeIndex]
        return {sheetName: sheet.sheetName, sheetIndex: sheet.sheetIndex}
    }
    const find = (ref: ActiveSheetRef) => sheets.find((sheet) =>
        sheet.sheetName === ref.sheetName && sheet.sheetIndex === ref.sheetIndex) ?? null
    const host: ExcelAiHost = {
        workbooks: () => [{workbookId: '7:DEMO', defCode: 'DEMO', name: '演示配置'}],
        currentWorkbookId: () => '7:DEMO',
        workbookName: () => '演示配置',
        workbookInstanceId: () => 'wb-1',
        loadGeneration: () => 1,
        contentVersion: () => 1,
        activeSheet: active,
        structure: () => structureOf(sheets, activeIndex),
        headerMetadata: (ref) => {
            const sheet = find(ref)
            return sheet ? {headerRows: sheet.headerRows, conflict: sheet.conflict === true} : null
        },
        worksheetSpans: (ref) => {
            const sheet = find(ref)
            return sheet ? (sheet.spans ?? []) : null
        },
        worksheetDimensions: (ref) => {
            const sheet = find(ref)
            if (!sheet || !isRegisteredDataSheetEntry({sheetName: sheet.sheetName, visible: sheet.visible})) {
                return null
            }
            return {
                rowCount: sheet.cells.length,
                colCount: Math.max(0, ...sheet.cells.map((row) => row.length))
            }
        },
        readWorksheetRange: (ref, range, target) => {
            state.reads.push({range: {...range}, target})
            const sheet = find(ref)
            if (!sheet || !isRegisteredDataSheetEntry({sheetName: sheet.sheetName, visible: sheet.visible})) {
                return null
            }
            if (range.row < 0 || range.col < 0 || range.rowCount < 1 || range.colCount < 1
                || range.row + range.rowCount > sheet.cells.length
                || range.col + range.colCount > Math.max(0, ...sheet.cells.map((row) => row.length))) {
                return null
            }
            const rows: string[][] = []
            for (let r = 0; r < range.rowCount; r += 1) {
                const line: string[] = []
                for (let c = 0; c < range.colCount; c += 1) {
                    line.push(String(sheet.cells[range.row + r]?.[range.col + c] ?? ''))
                }
                rows.push(line)
            }
            return rows
        },
        navigateToWorkbook: async () => undefined,
        selectSheet: async () => false,
        selectRange: () => false,
        writeCells: () => {
            state.writes += 1
            return {applied: []}
        },
        readRange: () => null
    }
    return {host, state}
}

async function run(name: string, args: Record<string, unknown>) {
    const execution = await executeFrontendTool({name, args, budgetMs: 5_000})
    let parsed: Record<string, unknown> = {}
    try {
        parsed = JSON.parse(execution.result) as Record<string, unknown>
    } catch {
        parsed = {}
    }
    return {execution, parsed}
}

function baseSheet(overrides: Partial<TestSheet> = {}): TestSheet {
    const sheet: TestSheet = {
        sheetName: '税码配置',
        sheetIndex: 0,
        visible: true,
        cells: [
            ['编码', '名称', '说明'],
            ['0021', '甲', '一月'],
            ['0031', '乙', '二月']
        ],
        spans: [],
        headerRows: [0],
        ...overrides
    }
    return sheet
}

beforeEach(() => {
    setActivePinia(createPinia())
    useWorkspaceStore().enterPage({
        pageId: 'excel-editor',
        page: 'excel-editor',
        taskType: 'IMPORT',
        step: 'UPLOAD',
        taskId: 7,
        workbookId: '7:DEMO',
        workbooks: [{workbookId: '7:DEMO', defCode: 'DEMO', name: '演示配置'}]
    })
})

describe('excel_state 结构与少量样本', () => {
    it('单行表头返回 0 基列、字母、叶子列名、headerPath 与真实结构', async () => {
        const {host, state} = makeHost([baseSheet()])
        const session = registerExcelAiTools(host)
        try {
            const {parsed} = await run('excel_state', {workbookId: '7:DEMO'})
            expect(parsed.status).toBe('succeeded')
            expect(parsed.workbookId).toBe('7:DEMO')
            expect(parsed.activeSheet).toEqual({sheetName: '税码配置', sheetIndex: 0})
            expect(parsed.headerRows).toEqual([0])
            expect(parsed.dataStartRow).toBe(1)
            expect(parsed.headerStatus).toBe('RESOLVED')
            expect(parsed.dataRowCount).toBe(2)
            expect(parsed.colCount).toBe(3)
            expect(parsed.columns).toEqual([
                {col: 0, letter: 'A', name: '编码', headerPath: ['编码']},
                {col: 1, letter: 'B', name: '名称', headerPath: ['名称']},
                {col: 2, letter: 'C', name: '说明', headerPath: ['说明']}
            ])
            expect(parsed.mergedRegions).toEqual([])
            expect(parsed).not.toHaveProperty('sample')
            expect(state.writes).toBe(0)
        } finally {
            session.dispose()
        }
    })

    it('多行表头按跨列合并向下继承，不同父级下同名叶子保留', async () => {
        const sheets = [baseSheet({
            cells: [
                ['编码', '基本信息', '', '名称'],
                ['', '名称', '规格', ''],
                ['1', '甲', 'A', '乙']
            ],
            spans: [
                {row: 0, col: 1, rowCount: 1, colCount: 2},
                {row: 0, col: 3, rowCount: 2, colCount: 1}
            ],
            headerRows: [0, 1]
        })]
        const {host} = makeHost(sheets)
        const session = registerExcelAiTools(host)
        try {
            const {parsed} = await run('excel_state', {workbookId: '7:DEMO'})
            expect(parsed.status).toBe('succeeded')
            expect(parsed.headerStatus).toBe('RESOLVED')
            expect(parsed.headerRows).toEqual([0, 1])
            expect(parsed.dataStartRow).toBe(2)
            expect(parsed.columns).toEqual([
                {col: 0, letter: 'A', name: '编码', headerPath: ['编码']},
                {col: 1, letter: 'B', name: '名称', headerPath: ['基本信息', '名称']},
                {col: 2, letter: 'C', name: '规格', headerPath: ['基本信息', '规格']},
                {col: 3, letter: 'D', name: '名称', headerPath: ['名称']}
            ])
            expect(parsed.mergedRegions).toEqual([
                {row: 0, col: 1, rowCount: 1, colCount: 2, text: '基本信息'},
                {row: 0, col: 3, rowCount: 2, colCount: 1, text: '名称'}
            ])
        } finally {
            session.dispose()
        }
    })

    it('跨行跨列同时合并按左上锚点只贡献一次，不重复制造同名层级', async () => {
        const sheets = [baseSheet({
            cells: [
                ['组', '', '类别'],
                ['', '', ''],
                ['1', '2', '3']
            ],
            spans: [{row: 0, col: 0, rowCount: 2, colCount: 2}],
            headerRows: [0, 1]
        })]
        const {host} = makeHost(sheets)
        const session = registerExcelAiTools(host)
        try {
            const {parsed} = await run('excel_state', {workbookId: '7:DEMO'})
            expect(parsed.status).toBe('succeeded')
            expect(parsed.headerStatus).toBe('RESOLVED')
            expect((parsed.columns as Array<Record<string, unknown>>).slice(0, 2)).toEqual([
                {col: 0, letter: 'A', name: '组', headerPath: ['组']},
                {col: 1, letter: 'B', name: '组', headerPath: ['组']}
            ])
            expect(parsed.mergedRegions).toEqual([
                {row: 0, col: 0, rowCount: 2, colCount: 2, text: '组'}
            ])
        } finally {
            session.dispose()
        }
    })

    it('空锚点不制造名称，标记 UNRESOLVED', async () => {
        const sheets = [baseSheet({
            cells: [
                ['', '', '说明'],
                ['1', '2', '3']
            ],
            spans: [{row: 0, col: 0, rowCount: 1, colCount: 2}],
            headerRows: [0]
        })]
        const {host} = makeHost(sheets)
        const session = registerExcelAiTools(host)
        try {
            const {parsed} = await run('excel_state', {workbookId: '7:DEMO'})
            expect(parsed.status).toBe('succeeded')
            expect(parsed.headerStatus).toBe('UNRESOLVED')
            expect((parsed.columns as Array<Record<string, unknown>>)[0]).toEqual({
                col: 0, letter: 'A', name: '', headerPath: []
            })
            expect(parsed.mergedRegions).toEqual([
                {row: 0, col: 0, rowCount: 1, colCount: 2, text: ''}
            ])
        } finally {
            session.dispose()
        }
    })

    it('空白表头按 trim 判空，非空表头原文不改写', async () => {
        const sheets = [baseSheet({
            cells: [
                ['   ', ' 名称 ', '编码'],
                ['1', '2', '3']
            ],
            headerRows: [0]
        })]
        const {host} = makeHost(sheets)
        const session = registerExcelAiTools(host)
        try {
            const {parsed} = await run('excel_state', {workbookId: '7:DEMO'})
            expect(parsed.status).toBe('succeeded')
            expect(parsed.headerStatus).toBe('UNRESOLVED')
            expect(parsed.columns).toEqual([
                {col: 0, letter: 'A', name: '', headerPath: []},
                {col: 1, letter: 'B', name: ' 名称 ', headerPath: [' 名称 ']},
                {col: 2, letter: 'C', name: '编码', headerPath: ['编码']}
            ])
        } finally {
            session.dispose()
        }
    })

    it('元数据缺失、冲突或合并跨越 dataStartRow 时返回 UNRESOLVED，不猜列名', async () => {
        for (const sheet of [
            baseSheet({headerRows: null}),
            baseSheet({headerRows: [0], conflict: true}),
            baseSheet({headerRows: [0], spans: [{row: 0, col: 0, rowCount: 2, colCount: 1}]})
        ]) {
            const {host} = makeHost([sheet])
            const session = registerExcelAiTools(host)
            try {
                const {parsed} = await run('excel_state', {workbookId: '7:DEMO'})
                expect(parsed.status).toBe('succeeded')
                expect(parsed.headerStatus).toBe('UNRESOLVED')
                expect(parsed.columns).toEqual([])
                expect(parsed.mergedRegions).toEqual([])
            } finally {
                session.dispose()
            }
        }
    })

    it('隐藏、下划线辅助、_meta/_dict 与 Evaluation Version 不返回名称和元数据', async () => {
        const sheets = [
            baseSheet(),
            baseSheet({sheetName: '_meta', sheetIndex: 1, visible: false}),
            baseSheet({sheetName: '_dict', sheetIndex: 2, visible: false}),
            baseSheet({sheetName: '_Aux', sheetIndex: 3, visible: false}),
            baseSheet({sheetName: 'HiddenData', sheetIndex: 4, visible: false}),
            baseSheet({sheetName: 'Evaluation Version', sheetIndex: 5, visible: true})
        ]
        const {host} = makeHost(sheets)
        const session = registerExcelAiTools(host)
        try {
            const {execution, parsed} = await run('excel_state', {workbookId: '7:DEMO'})
            expect(parsed.status).toBe('succeeded')
            const text = execution.result
            expect(text).not.toContain('_meta')
            expect(text).not.toContain('_dict')
            expect(text).not.toContain('_Aux')
            expect(text).not.toContain('HiddenData')
            expect(text).not.toContain('Evaluation Version')
            expect(parsed.sheets).toEqual([
                {sheetName: '税码配置', sheetIndex: 0, dataRowCount: 2, colCount: 3, registered: true}
            ])
        } finally {
            session.dispose()
        }
    })

    it('sheetName/sheetIndex 必须共同匹配当前活动注册数据 sheet，错误 workbook/未知参数拒绝', async () => {
        const {host} = makeHost([baseSheet()])
        const session = registerExcelAiTools(host)
        try {
            expect((await run('excel_state', {workbookId: '7:DEMO', sheetName: '税码配置', sheetIndex: 0})).parsed.status)
                .toBe('succeeded')
            expect((await run('excel_state', {workbookId: '7:DEMO', sheetName: '税码配置'})).parsed)
                .toEqual({status: 'rejected'})
            expect((await run('excel_state', {workbookId: '7:DEMO', sheetIndex: 0})).parsed)
                .toEqual({status: 'rejected'})
            expect((await run('excel_state', {workbookId: '7:DEMO', sheetName: '其他表', sheetIndex: 0})).parsed)
                .toEqual({status: 'rejected'})
            expect((await run('excel_state', {workbookId: '7:OTHER'})).parsed).toEqual({status: 'rejected'})
            expect((await run('excel_state', {workbookId: '7:DEMO', expectedContentVersion: 1})).execution.outcome)
                .toBe('failed')
            expect((await run('excel_state', {workbookId: '7:DEMO', target: 'BAD'})).parsed)
                .toEqual({status: 'rejected'})
            expect((await run('excel_state', {workbookId: '7:DEMO', maxRows: 21})).parsed)
                .toEqual({status: 'rejected', code: EXCEL_STATE_LIMIT_EXCEEDED})
        } finally {
            session.dispose()
        }
    })

    it('样本使用真实 0 基坐标（含表头）、target 透传且只读，maxRows 0/1/10/20 与裁剪', async () => {
        const rows: string[][] = [['编码', '名称']]
        for (let i = 1; i <= 30; i += 1) {
            rows.push([`c${i}`, `n${i}`])
        }
        const {host, state} = makeHost([baseSheet({cells: rows, headerRows: [0]})])
        const session = registerExcelAiTools(host)
        try {
            const zero = await run('excel_state', {
                workbookId: '7:DEMO', range: {row: 0, col: 0, rowCount: 5, colCount: 2}, maxRows: 0
            })
            expect(zero.parsed.status).toBe('succeeded')
            expect((zero.parsed.sample as Record<string, unknown>).range)
                .toEqual({row: 0, col: 0, rowCount: 0, colCount: 2})
            expect((zero.parsed.sample as Record<string, unknown>).rows).toEqual([])
            expect((zero.parsed.sample as Record<string, unknown>).truncated).toBe(true)
            expect(state.reads).toHaveLength(1)

            const one = await run('excel_state', {
                workbookId: '7:DEMO', range: {row: 1, col: 0, rowCount: 3, colCount: 2}, target: 'TEXT', maxRows: 1
            })
            expect(one.parsed.sample).toEqual({
                range: {row: 1, col: 0, rowCount: 1, colCount: 2},
                target: 'TEXT',
                rows: [['c1', 'n1']],
                truncated: true
            })
            expect(state.reads.find((read) => read.target === 'TEXT'))
                .toEqual({range: {row: 1, col: 0, rowCount: 1, colCount: 2}, target: 'TEXT'})

            const full = await run('excel_state', {
                workbookId: '7:DEMO', range: {row: 0, col: 0, rowCount: 20, colCount: 2}, target: 'FORMULA', maxRows: 20
            })
            expect((full.parsed.sample as Record<string, unknown>).rows).toHaveLength(20)
            expect((full.parsed.sample as Record<string, unknown>).target).toBe('FORMULA')
            expect(state.writes).toBe(0)
        } finally {
            session.dispose()
        }
    })

    it('样本 0/1/10/20 合法、超过 20、列数、总单元格超限拒绝', async () => {
        const rows: string[][] = [['编码', '名称']]
        for (let i = 1; i <= 25; i += 1) {
            rows.push([`c${i}`, `n${i}`])
        }
        const wide = Array.from({length: 3}, (_, r) => Array.from({length: MAX_SAMPLE_COLS + 1}, (_, c) => `${r}-${c}`))
        for (const [sheet, args, expected] of [
            [baseSheet({cells: rows}), {range: {row: 0, col: 0, rowCount: 10, colCount: 2}}, 'succeeded'],
            [baseSheet({cells: rows}), {range: {row: 0, col: 0, rowCount: 20, colCount: 2}, maxRows: 20}, 'succeeded'],
            [baseSheet({cells: rows}), {range: {row: 0, col: 0, rowCount: 1, colCount: 2}, maxRows: MAX_SAMPLE_ROWS + 1}, 'rejected'],
            [baseSheet({cells: wide}), {range: {row: 0, col: 0, rowCount: 1, colCount: MAX_SAMPLE_COLS + 1}}, 'rejected'],
            [baseSheet({cells: Array.from({length: 21}, () => Array.from({length: 50}, () => 'x'))}), {
                range: {row: 0, col: 0, rowCount: 20, colCount: 50}, maxRows: 20
            }, 'rejected']
        ] as Array<[TestSheet, Record<string, unknown>, string]>) {
            const {host} = makeHost([sheet])
            const session = registerExcelAiTools(host)
            try {
                const {parsed} = await run('excel_state', {workbookId: '7:DEMO', ...args})
                expect(parsed.status).toBe(expected)
                if (expected === 'rejected') {
                    expect(parsed.code).toBe(EXCEL_STATE_LIMIT_EXCEEDED)
                }
            } finally {
                session.dispose()
            }
        }
        expect(MAX_SAMPLE_CELLS).toBeGreaterThan(0)
    })

    it('样本总单元格按 colCount * min(rowCount, max(1, maxRows)) 计算，rowCount 小于 maxRows 不误拒', async () => {
        const row = Array.from({length: MAX_SAMPLE_COLS}, (_, c) => `h${c}`)
        const {host} = makeHost([baseSheet({cells: [row], headerRows: null})])
        const session = registerExcelAiTools(host)
        try {
            const {parsed} = await run('excel_state', {
                workbookId: '7:DEMO', range: {row: 0, col: 0, rowCount: 1, colCount: MAX_SAMPLE_COLS}, maxRows: 20
            })
            expect(parsed.status).toBe('succeeded')
            expect((parsed.sample as Record<string, unknown>).range)
                .toEqual({row: 0, col: 0, rowCount: 1, colCount: MAX_SAMPLE_COLS})
            expect(((parsed.sample as Record<string, unknown>).rows as string[][])[0]).toHaveLength(MAX_SAMPLE_COLS)
        } finally {
            session.dispose()
        }
        const rows12 = Array.from({length: 12}, () => Array.from({length: MAX_SAMPLE_COLS}, () => 'x'))
        const ok = makeHost([baseSheet({cells: rows12, headerRows: null})])
        const okSession = registerExcelAiTools(ok.host)
        try {
            const {parsed} = await run('excel_state', {
                workbookId: '7:DEMO', range: {row: 0, col: 0, rowCount: 12, colCount: MAX_SAMPLE_COLS}, maxRows: 20
            })
            expect(parsed.status).toBe('succeeded')
        } finally {
            okSession.dispose()
        }
        const rows13 = Array.from({length: 13}, () => Array.from({length: MAX_SAMPLE_COLS}, () => 'x'))
        const over = makeHost([baseSheet({cells: rows13, headerRows: null})])
        const overSession = registerExcelAiTools(over.host)
        try {
            const {parsed} = await run('excel_state', {
                workbookId: '7:DEMO', range: {row: 0, col: 0, rowCount: 13, colCount: MAX_SAMPLE_COLS}, maxRows: 20
            })
            expect(parsed.status).toBe('rejected')
            expect(parsed.code).toBe(EXCEL_STATE_LIMIT_EXCEEDED)
        } finally {
            overSession.dispose()
        }
    })

    it('完整请求 Range 在裁剪与 maxRows=0 前按真实工作表边界拒绝行尾/列尾越界，合法最后单元格通过', async () => {
        const sheet = baseSheet()
        const invalidCases: Array<[string, {row: number; col: number; rowCount: number; colCount: number}, number]> = [
            ['行尾越界 maxRows=0', {row: 1, col: 0, rowCount: 3, colCount: 1}, 0],
            ['行尾越界 普通裁剪', {row: 1, col: 0, rowCount: 3, colCount: 1}, 1],
            ['行尾越界 maxRows=20', {row: 1, col: 0, rowCount: 3, colCount: 1}, 20],
            ['列尾越界 maxRows=0', {row: 0, col: 1, rowCount: 1, colCount: 3}, 0],
            ['列尾越界 普通裁剪', {row: 0, col: 1, rowCount: 1, colCount: 3}, 1],
            ['列尾越界 maxRows=20', {row: 0, col: 1, rowCount: 1, colCount: 3}, 20]
        ]
        for (const [label, range, maxRows] of invalidCases) {
            const {host, state} = makeHost([sheet])
            const session = registerExcelAiTools(host)
            try {
                const {parsed} = await run('excel_state', {workbookId: '7:DEMO', range, maxRows})
                expect(parsed, label).toEqual({status: 'rejected'})
                expect(state.reads, label).toHaveLength(0)
            } finally {
                session.dispose()
            }
        }
        const lastCell = {row: 2, col: 2, rowCount: 1, colCount: 1}
        const lastCellHost = makeHost([sheet])
        const lastCellSession = registerExcelAiTools(lastCellHost.host)
        try {
            const {parsed} = await run('excel_state', {
                workbookId: '7:DEMO', range: lastCell, maxRows: 20
            })
            expect(parsed.status).toBe('succeeded')
            expect((parsed.sample as Record<string, unknown>).range).toEqual(lastCell)
            expect((parsed.sample as Record<string, unknown>).rows).toEqual([['二月']])
        } finally {
            lastCellSession.dispose()
        }
        const boundaryRange = {row: 1, col: 1, rowCount: 2, colCount: 2}
        for (const maxRows of [0, 20]) {
            const {host} = makeHost([sheet])
            const session = registerExcelAiTools(host)
            try {
                const {parsed} = await run('excel_state', {
                    workbookId: '7:DEMO', range: boundaryRange, maxRows
                })
                expect(parsed.status, `合法边界 maxRows=${maxRows}`).toBe('succeeded')
                if (maxRows === 0) {
                    expect((parsed.sample as Record<string, unknown>).range)
                        .toEqual({...boundaryRange, rowCount: 0})
                    expect((parsed.sample as Record<string, unknown>).rows).toEqual([])
                } else {
                    expect((parsed.sample as Record<string, unknown>).range).toEqual(boundaryRange)
                    expect((parsed.sample as Record<string, unknown>).rows).toEqual([['甲', '一月'], ['乙', '二月']])
                }
            } finally {
                session.dispose()
            }
        }
    })

    it('_meta 单行模板元数据仅在结构、列数、字段编码与表头可信匹配时返回 [0]', () => {
        const metaSheet = (rows: unknown[][]) => ({
            getColumnCount: () => Math.max(...rows.map((row) => row.length)),
            getValue: (row: number, col: number) => rows[row]?.[col]
        })
        const dataSheet = (headers: string[]) => ({
            getColumnCount: () => headers.length,
            getValue: (row: number, col: number) => row === 0 ? headers[col] : undefined
        })
        const validMeta = metaSheet([
            ['def_code', '编码', '名称'],
            ['DEMO', 'code', 'name']
        ])
        expect(trustedTemplateHeaderMetadata(validMeta, dataSheet(['*编码', '名称']), 'DEMO'))
            .toEqual({headerRows: [0], conflict: false})
        expect(trustedTemplateHeaderMetadata(null, dataSheet(['编码']), 'DEMO')).toBeNull()
        expect(trustedTemplateHeaderMetadata(validMeta, dataSheet(['编码', '名称']), '')).toBeNull()
        const conflicts: Array<[ReturnType<typeof metaSheet>, ReturnType<typeof dataSheet>, string]> = [
            [metaSheet([['not_def_code', '编码'], ['DEMO', 'code']]), dataSheet(['编码']), 'DEMO'],
            [metaSheet([['def_code', '编码'], ['OTHER', 'code']]), dataSheet(['编码']), 'DEMO'],
            [metaSheet([['def_code', '编码', '名称'], ['DEMO', 'code', 'name']]), dataSheet(['编码']), 'DEMO'],
            [metaSheet([['def_code', '编码'], ['DEMO', '']]), dataSheet(['编码']), 'DEMO'],
            [metaSheet([['def_code', '编码'], ['DEMO', 'code']]), dataSheet(['不同']), 'DEMO']
        ]
        for (const [meta, sheet, defCode] of conflicts) {
            expect(trustedTemplateHeaderMetadata(meta, sheet, defCode))
                .toEqual({headerRows: null, conflict: true})
        }
    })

    it('单格文本按 grapheme 截断并显式标记 truncated，结果超限拒绝而不截断 JSON', async () => {
        const long = '𠮷'.repeat(MAX_CELL_TEXT + 5)
        const {host} = makeHost([baseSheet({
            cells: [['编码', '长文本'], [long, 'x']],
            headerRows: [0]
        })])
        const session = registerExcelAiTools(host)
        try {
            const {parsed} = await run('excel_state', {
                workbookId: '7:DEMO', range: {row: 0, col: 0, rowCount: 2, colCount: 2}
            })
            expect(parsed.status).toBe('succeeded')
            expect(parsed.truncated).toBe(true)
            const sample = parsed.sample as {rows: string[][]; truncated: boolean}
            expect(sample.truncated).toBe(true)
            expect(sample.rows[1][0]).toBe('𠮷'.repeat(Math.floor(MAX_CELL_TEXT / 2)))
        } finally {
            session.dispose()
        }
        const huge = baseSheet({
            cells: Array.from({length: 21}, (_, r) => Array.from({length: 50}, () => String(r).padEnd(400, 'x'))),
            headerRows: [0]
        })
        const big = makeHost([huge])
        const bigSession = registerExcelAiTools(big.host)
        try {
            const {parsed} = await run('excel_state', {
                workbookId: '7:DEMO', range: {row: 0, col: 0, rowCount: 21, colCount: 50}, maxRows: 20
            })
            expect(parsed).toEqual({status: 'rejected', code: EXCEL_STATE_LIMIT_EXCEEDED})
        } finally {
            bigSession.dispose()
        }
    })

    it('worker 辅助直接读取真实 0 基坐标并调用有界 getSpans(range, viewport)，不调用 getSpan', () => {
        const calls: unknown[] = []
        const sheet = {
            name: () => '税码配置',
            visible: () => true,
            getRowCount: () => 10,
            getColumnCount: () => 5,
            getArray: (row: number, col: number, rowCount: number, colCount: number) => {
                calls.push({row, col, rowCount, colCount})
                return [[`r${row}c${col}`]]
            },
            getText: (row: number, col: number) => `r${row}c${col}`,
            getSpans: (range: unknown, area: unknown) => {
                calls.push({range, area})
                return [{row: 0, col: 0, rowCount: 1, colCount: 2}]
            }
        }
        const direct = readWorksheetRangeDirect(sheet, {row: 0, col: 0, rowCount: 1, colCount: 1}, 'VALUE')
        expect(direct).toEqual([['r0c0']])
        expect(calls[0]).toEqual({row: 0, col: 0, rowCount: 1, colCount: 1})
        const spans = worksheetSpansDirect(sheet, {row: 0, col: 0, rowCount: 1, colCount: 5}, 1)
        expect(spans).toEqual([{row: 0, col: 0, rowCount: 1, colCount: 2}])
        expect(calls[1]).toEqual({range: {row: 0, col: 0, rowCount: 1, colCount: 5}, area: 1})
        expect(sheet).not.toHaveProperty('getSpan')
    })

    it('非 excel-editor 页面不注册执行器（fail-closed）', async () => {
        const {host} = makeHost([baseSheet()])
        const session = registerExcelAiTools(host)
        try {
            useWorkspaceStore().enterPage({pageId: 'tasks', page: 'tasks'})
            const execution = await executeFrontendTool({name: 'excel_state', args: {workbookId: '7:DEMO'}, budgetMs: 5_000})
            expect(execution.outcome).toBe('failed')
            expect(execution.availability).toBe('unavailable')
            expect(session.store).toBeDefined()
        } finally {
            session.dispose()
        }
    })
})
