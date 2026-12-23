import { afterEach, describe, expect, it, vi } from 'vitest'
import JSZip from 'jszip'
import {findDataSheet} from '@/utils/excel'
import {
    isRegisteredDataSheetEntry,
    isRegisteredDataSheetName,
    preflightWorkbookStructure
} from '@/utils/excel-data-sheets'
import { readWorkbookStructure } from '@/utils/excel-ooxml-structure'
import { loadWorkbookStructureOnly } from '@/utils/excel-workbook-preflight'
import {
    RANGE_READ_BLOCK_ROWS,
    readRegisteredRange,
    structureOfWorkbook,
    worksheetVisible,
    type WorkbookLike,
    type WorksheetLike
} from '@/utils/excel-worksheet-read'

interface OoxmlSheetSpec {
    name: string
    state?: 'hidden' | 'veryHidden'
    dimension?: string
    sheetDataXml?: string
}

async function buildOoxmlWorkbook(sheets: OoxmlSheetSpec[], activeTab = 0): Promise<ArrayBuffer> {
    const zip = new JSZip()
    const sheetEntries = sheets.map((sheet, index) => {
        const state = sheet.state ? ` state="${sheet.state}"` : ''
        return `<sheet name="${sheet.name}" sheetId="${index + 1}"${state} r:id="rId${index + 1}"/>`
    }).join('')
    const rels = sheets.map((_, index) =>
        `<Relationship Id="rId${index + 1}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet${index + 1}.xml"/>`
    ).join('')
    const workbookXml = `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>`
        + `<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">`
        + `<bookViews><workbookView activeTab="${activeTab}"/></bookViews>`
        + `<sheets>${sheetEntries}</sheets></workbook>`
    const relsXml = `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>`
        + `<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">${rels}</Relationships>`
    zip.file('xl/workbook.xml', workbookXml)
    zip.file('xl/_rels/workbook.xml.rels', relsXml)
    sheets.forEach((sheet, index) => {
        const dimension = sheet.dimension ? `<dimension ref="${sheet.dimension}"/>` : ''
        const sheetData = sheet.sheetDataXml ?? '<sheetData><row r="1"><c r="A1" t="inlineStr"><is><t>SECRET-CELL-XML-NOT-FOR-STRUCTURE</t></is></c></row></sheetData>'
        zip.file(`xl/worksheets/sheet${index + 1}.xml`,
            `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>`
            + `<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">${dimension}${sheetData}</worksheet>`)
    })
    return await zip.generateAsync({type: 'arraybuffer'})
}

function realFixtureSpecs(): OoxmlSheetSpec[] {
    return [
        {name: 'Evaluation Version', dimension: 'A1:T20'},
        {name: '_meta', state: 'hidden', dimension: 'A1:C2'},
        {name: '_dict', state: 'hidden', dimension: 'A1:C2'},
        {name: 'AuxHidden', state: 'hidden', dimension: 'A1:D200'},
        {name: 'Data', dimension: 'A1:L3001'}
    ]
}

interface LiveCellCall {
    row: number
    col: number
    rowCount: number
    colCount: number
    getFormula: boolean
}

interface LiveSheetSpec {
    name: string
    rows: unknown[][]
    formulas?: unknown[][]
    visible?: boolean | number
    calls?: LiveCellCall[]
}

function liveWorksheet(spec: LiveSheetSpec): WorksheetLike {
    const colCount = Math.max(0, ...spec.rows.map((row) => row.length))
    return {
        name: () => spec.name,
        visible: () => spec.visible ?? true,
        getRowCount: () => spec.rows.length,
        getColumnCount: () => colCount,
        getArray: (row, col, rowCount, colCountArg, getFormula = false) => {
            spec.calls?.push({row, col, rowCount, colCount: colCountArg, getFormula})
            const matrix: unknown[][] = []
            for (let r = 0; r < rowCount; r += 1) {
                const line: unknown[] = []
                for (let c = 0; c < colCountArg; c += 1) {
                    if (getFormula) {
                        const formula = spec.formulas?.[row + r]?.[col + c]
                        line.push(formula !== undefined && formula !== '' ? formula : null)
                    } else {
                        line.push(spec.rows[row + r]?.[col + c])
                    }
                }
                matrix.push(line)
            }
            return matrix
        }
    }
}

function liveWorkbook(sheets: WorksheetLike[], activeIndex = 0): WorkbookLike {
    return {
        getSheetCount: () => sheets.length,
        getSheet: (index) => sheets[index] ?? null,
        getActiveSheetIndex: () => activeIndex
    }
}

afterEach(() => {
    vi.restoreAllMocks()
})

describe('统一数据表身份 helper', () => {
    it('排除 Evaluation Version、_meta/_dict、隐藏辅助表与下划线前缀，只认可见注册数据表', () => {
        expect(isRegisteredDataSheetName('Data')).toBe(true)
        expect(isRegisteredDataSheetName('Evaluation Version')).toBe(false)
        expect(isRegisteredDataSheetName('_meta')).toBe(false)
        expect(isRegisteredDataSheetName('_dict')).toBe(false)
        expect(isRegisteredDataSheetName('_Aux')).toBe(false)
        expect(isRegisteredDataSheetEntry({sheetName: 'Data', visible: true})).toBe(true)
        expect(isRegisteredDataSheetEntry({sheetName: 'AuxHidden', visible: false})).toBe(false)
        expect(isRegisteredDataSheetEntry({sheetName: 'Evaluation Version', visible: true})).toBe(false)
    })

    it('SpreadJS visible() 枚举 0/1/2 正确判定隐藏（hidden=0、veryHidden=2 不可见）', () => {
        const sheetWith = (value: boolean | number) => ({
            name: () => 'S', visible: () => value, getRowCount: () => 1, getColumnCount: () => 1,
            getArray: () => []
        })
        expect(worksheetVisible(sheetWith(0))).toBe(false)
        expect(worksheetVisible(sheetWith(1))).toBe(true)
        expect(worksheetVisible(sheetWith(2))).toBe(false)
        expect(worksheetVisible(sheetWith(false))).toBe(false)
        expect(worksheetVisible(sheetWith(true))).toBe(true)
    })

    it('findDataSheet 跳过水印、隐藏表和 _meta/_dict，不回退首个/水印表', () => {
        const sheet = (name: string, visible: boolean): Record<string, unknown> => ({
            name: () => name,
            visible: () => visible
        })
        const sheets = [
            sheet('Evaluation Version', true),
            sheet('_meta', false),
            sheet('_dict', false),
            sheet('AuxHidden', false),
            sheet('Data', true)
        ]
        const workbook = {
            getSheetCount: () => sheets.length,
            getSheet: (index: number) => sheets[index]
        } as unknown as Parameters<typeof findDataSheet>[0]
        expect(findDataSheet(workbook)).toBe(sheets[4])

        const onlyReserved = [
            sheet('Evaluation Version', true),
            sheet('_meta', false)
        ]
        const reservedWorkbook = {
            getSheetCount: () => onlyReserved.length,
            getSheet: (index: number) => onlyReserved[index]
        } as unknown as Parameters<typeof findDataSheet>[0]
        expect(findDataSheet(reservedWorkbook)).toBeNull()
    })
})

describe('OOXML 结构-only 读取', () => {
    it('真实 OOXML 往返结构：识别 5 张表、可见性、注册数据表与行列上界，且不含单元格 XML', async () => {
        const xml = await buildOoxmlWorkbook(realFixtureSpecs(), 4)
        const structure = await readWorkbookStructure(xml)
        expect(structure.source).toBe('ooxml')
        expect(structure.activeSheetIndex).toBe(4)
        expect(structure.sheets).toEqual([
            {sheetName: 'Evaluation Version', sheetIndex: 0, visible: true, dataRowCount: 19, colCount: 20, registered: false},
            {sheetName: '_meta', sheetIndex: 1, visible: false, dataRowCount: 1, colCount: 3, registered: false},
            {sheetName: '_dict', sheetIndex: 2, visible: false, dataRowCount: 1, colCount: 3, registered: false},
            {sheetName: 'AuxHidden', sheetIndex: 3, visible: false, dataRowCount: 199, colCount: 4, registered: false},
            {sheetName: 'Data', sheetIndex: 4, visible: true, dataRowCount: 3000, colCount: 12, registered: true}
        ])
        expect(JSON.stringify(structure)).not.toContain('SECRET-CELL-XML')
        expect(JSON.stringify(structure)).not.toContain('rows')
        expect(JSON.stringify(structure)).not.toContain('texts')
    })

    it('缺 dimension、缺 workbook.xml 或结构不可验证时 fail-closed', async () => {
        const noDimension = await buildOoxmlWorkbook([
            {name: '_meta', state: 'hidden', dimension: 'A1:C2'},
            {name: 'Data'}
        ])
        await expect(readWorkbookStructure(noDimension)).rejects.toThrow()
        const noWorkbook = new JSZip()
        noWorkbook.file('xl/worksheets/sheet1.xml', '<worksheet/>')
        const broken = await noWorkbook.generateAsync({type: 'arraybuffer'})
        await expect(readWorkbookStructure(broken)).rejects.toThrow()
    })

    it('只流式读取工作表头部：巨大 sheetData 不会展开，结构仍成功', async () => {
        const bigSheetData = '<sheetData>' + '<row r="1"><c r="A1"><v>123</v></c></row>'.repeat(4000) + '</sheetData>'
        const xml = await buildOoxmlWorkbook([
            {name: '_meta', state: 'hidden', dimension: 'A1:C2'},
            {name: 'Data', dimension: 'A1:L3001', sheetDataXml: bigSheetData}
        ], 1)
        const structure = await readWorkbookStructure(xml)
        const data = structure.sheets.find((sheet) => sheet.sheetName === 'Data')
        expect(data).toEqual({sheetName: 'Data', sheetIndex: 1, visible: true, dataRowCount: 3000, colCount: 12, registered: true})
    })

    it('结构预检：Range 仅对目标注册数据表校验，辅助表/水印表/越界均拒绝', async () => {
        const structure = await readWorkbookStructure(await buildOoxmlWorkbook(realFixtureSpecs(), 4))
        const active = {sheetName: 'Data', sheetIndex: 4}
        expect(preflightWorkbookStructure(structure, active, {
            workbookId: '7:DEMO', range: {row: 0, col: 0, rowCount: 3000, colCount: 12}
        })).toBe(true)
        expect(preflightWorkbookStructure(structure, active, {
            workbookId: '7:DEMO', sheetName: 'Data', sheetIndex: 4, range: {row: 2999, col: 11, rowCount: 1, colCount: 1}
        })).toBe(true)
        expect(preflightWorkbookStructure(structure, active, {
            workbookId: '7:DEMO', range: {row: 3000, col: 0, rowCount: 1, colCount: 1}
        })).toBe(false)
        expect(preflightWorkbookStructure(structure, active, {
            workbookId: '7:DEMO', sheetName: '_meta', sheetIndex: 1, range: {row: 0, col: 0, rowCount: 1, colCount: 1}
        })).toBe(false)
        expect(preflightWorkbookStructure(structure, active, {
            workbookId: '7:DEMO', sheetName: 'AuxHidden', sheetIndex: 3, range: {row: 0, col: 0, rowCount: 1, colCount: 1}
        })).toBe(false)
        expect(preflightWorkbookStructure(structure, active, {
            workbookId: '7:DEMO', sheetName: 'Evaluation Version', sheetIndex: 0, range: {row: 0, col: 0, rowCount: 1, colCount: 1}
        })).toBe(false)
        expect(preflightWorkbookStructure(structure, {sheetName: 'AuxHidden', sheetIndex: 3}, {
            workbookId: '7:DEMO', range: {row: 0, col: 0, rowCount: 1, colCount: 1}
        })).toBe(false)
        const noData = await readWorkbookStructure(await buildOoxmlWorkbook([
            {name: 'Evaluation Version', dimension: 'A1:T20'},
            {name: 'Data', state: 'hidden', dimension: 'A1:L3001'}
        ], 0))
        expect(preflightWorkbookStructure(noData, null, {
            workbookId: '7:DEMO', sheetName: 'Evaluation Version', sheetIndex: 0
        })).toBe(false)
    })

    it('显式 sheet 无 Range 也必须命中注册数据表；未指定 sheet 的既有路径不变', async () => {
        const structure = await readWorkbookStructure(await buildOoxmlWorkbook(realFixtureSpecs(), 4))
        const active = {sheetName: 'Data', sheetIndex: 4}
        const explicitAuxTargets = [
            {sheetName: 'Evaluation Version', sheetIndex: 0},
            {sheetName: '_meta', sheetIndex: 1},
            {sheetName: '_dict', sheetIndex: 2},
            {sheetName: 'AuxHidden', sheetIndex: 3}
        ]
        for (const target of explicitAuxTargets) {
            expect(preflightWorkbookStructure(structure, active, {
                workbookId: '7:DEMO', ...target
            }), target.sheetName).toBe(false)
        }
        expect(preflightWorkbookStructure(structure, active, {
            workbookId: '7:DEMO', sheetName: 'Data', sheetIndex: 4
        })).toBe(true)
        expect(preflightWorkbookStructure(structure, active, {
            workbookId: '7:DEMO'
        })).toBe(true)
        expect(preflightWorkbookStructure(structure, active, {
            workbookId: '7:DEMO', range: {row: 0, col: 0, rowCount: 1, colCount: 1}
        })).toBe(true)
        expect(preflightWorkbookStructure(structure, active, {
            workbookId: '7:DEMO',
            sheetName: '_meta',
            sheetIndex: 1,
            range: {row: 0, col: 0, rowCount: 1, colCount: 1}
        })).toBe(false)
    })
})

describe('活实例真实数据边界（structureOfWorkbook / readRegisteredRange）', () => {
    it('200 行 padding 不再误放行，live 与 OOXML 同一真实数据区一致', async () => {
        const calls: LiveCellCall[] = []
        const rows: unknown[][] = [['name', 'code'], ['Alpha', 'A-1']]
        for (let index = 0; index < 200; index += 1) {
            rows.push([null, null])
        }
        const sheet = liveWorksheet({name: 'Data', rows, calls})
        const workbook = liveWorkbook([sheet])
        const live = structureOfWorkbook(workbook)
        expect(live.sheets[0]).toMatchObject({
            sheetName: 'Data', sheetIndex: 0, visible: true, dataRowCount: 1, colCount: 2, registered: true
        })
        expect(readRegisteredRange(workbook, 'Data', 0, {row: 0, col: 0, rowCount: 1, colCount: 2}, 'VALUE'))
            .toEqual([['Alpha', 'A-1']])
        expect(readRegisteredRange(workbook, 'Data', 0, {row: 0, col: 0, rowCount: 2, colCount: 2}, 'VALUE'))
            .toBeNull()
        const ooxml = await readWorkbookStructure(await buildOoxmlWorkbook([
            {name: 'Data', dimension: 'A1:B2'}
        ], 0))
        expect(ooxml.sheets[0]).toMatchObject({
            sheetName: 'Data', dataRowCount: 1, colCount: 2, registered: true
        })
        expect(live.sheets[0].dataRowCount).toBe(ooxml.sheets[0].dataRowCount)
        expect(live.sheets[0].colCount).toBe(ooxml.sheets[0].colCount)
        expect(calls.every((call) => call.rowCount <= RANGE_READ_BLOCK_ROWS)).toBe(true)
    })

    it('未知类型矩阵：中间空行、0/false/空白字符串、null/undefined/空串尾值与末尾公式缓存为空', () => {
        const mixed = liveWorksheet({
            name: 'Mixed',
            rows: [['h'], ['v1'], [null], ['v3'], [null], [undefined], ['']]
        })
        const zero = liveWorksheet({name: 'Zero', rows: [['h'], [null], [0]]})
        const falseSheet = liveWorksheet({name: 'False', rows: [['h'], [null], [false]]})
        const blank = liveWorksheet({name: 'Blank', rows: [['h'], [null], ['   ']]})
        const formulaCalls: LiveCellCall[] = []
        const formula = liveWorksheet({
            name: 'Formula',
            rows: [['h'], [null], ['']],
            formulas: [[], [], ['=SUM(A1:A2)']],
            calls: formulaCalls
        })
        const workbook = liveWorkbook([mixed, zero, falseSheet, blank, formula])
        const structure = structureOfWorkbook(workbook)
        expect(structure.sheets.map((sheet) => [sheet.sheetName, sheet.dataRowCount])).toEqual([
            ['Mixed', 3],
            ['Zero', 2],
            ['False', 2],
            ['Blank', 2],
            ['Formula', 2]
        ])
        expect(formulaCalls.some((call) => call.getFormula)).toBe(true)
        expect(readRegisteredRange(workbook, 'Mixed', 0, {row: 0, col: 0, rowCount: 3, colCount: 1}, 'VALUE'))
            .toEqual([['v1'], [''], ['v3']])
        expect(readRegisteredRange(workbook, 'Zero', 1, {row: 0, col: 0, rowCount: 2, colCount: 1}, 'VALUE'))
            .toEqual([[''], ['0']])
        expect(readRegisteredRange(workbook, 'False', 2, {row: 0, col: 0, rowCount: 2, colCount: 1}, 'VALUE'))
            .toEqual([[''], ['false']])
        expect(readRegisteredRange(workbook, 'Blank', 3, {row: 0, col: 0, rowCount: 2, colCount: 1}, 'VALUE'))
            .toEqual([[''], ['   ']])
        expect(readRegisteredRange(workbook, 'Formula', 4, {row: 0, col: 0, rowCount: 2, colCount: 1}, 'FORMULA'))
            .toEqual([[''], ['=SUM(A1:A2)']])
    })

    it('3000 行反向分块边界：只按 500 行块扫描，不一次读取整表', () => {
        const tailRows: unknown[][] = [['h'], ['first']]
        for (let index = 0; index < 2999; index += 1) {
            tailRows.push([])
        }
        const tailCalls: LiveCellCall[] = []
        const tail = liveWorksheet({name: 'Tail', rows: tailRows, calls: tailCalls})
        expect(structureOfWorkbook(liveWorkbook([tail])).sheets[0].dataRowCount).toBe(1)
        expect(tailCalls.every((call) => call.rowCount <= RANGE_READ_BLOCK_ROWS)).toBe(true)
        expect(tailCalls.filter((call) => !call.getFormula).map((call) => [call.row, call.rowCount])).toEqual([
            [2501, 500], [2001, 500], [1501, 500], [1001, 500], [501, 500], [1, 500]
        ])
        expect(tailCalls.filter((call) => call.getFormula).length).toBeGreaterThanOrEqual(6)

        const deepRows = Array.from({length: 3001}, (_, index) =>
            index === 0 ? ['h'] : index === 3000 ? ['last'] : [])
        const deepCalls: LiveCellCall[] = []
        const deep = liveWorksheet({name: 'Deep', rows: deepRows, calls: deepCalls})
        expect(structureOfWorkbook(liveWorkbook([deep])).sheets[0].dataRowCount).toBe(3000)
        expect(deepCalls).toEqual([
            {row: 2501, col: 0, rowCount: 500, colCount: 1, getFormula: false}
        ])
    })
})

describe('未挂载目标结构加载（既有上传/模板获取链）', () => {
    it('上传文件缺失 404 时回退模板下载并解析结构；非 404 不下载模板；代次变化 fail-closed', async () => {
        const xml = await buildOoxmlWorkbook(realFixtureSpecs(), 4)
        const blob = new Blob([xml])
        const downloadUploadFile = vi.fn(async () => {
            const error = new Error('missing')
            ;(error as Error & {status?: number}).status = 404
            throw error
        })
        const downloadTemplate = vi.fn(async () => blob)
        const structure = await loadWorkbookStructureOnly('7:DEMO', {
            generation: () => 3,
            downloadUploadFile,
            downloadTemplate,
            isMissingUploadError: (error) => (error as {status?: number}).status === 404,
            logError: vi.fn()
        })
        expect(structure?.sheets.find((sheet) => sheet.sheetName === 'Data')).toMatchObject({
            dataRowCount: 3000, colCount: 12, registered: true
        })
        expect(downloadTemplate).toHaveBeenCalledTimes(1)

        const serverError = Object.assign(new Error('boom'), {status: 500})
        const templateOnFailure = vi.fn(async () => blob)
        const failed = await loadWorkbookStructureOnly('7:DEMO', {
            generation: () => 3,
            downloadUploadFile: async () => {
                throw serverError
            },
            downloadTemplate: templateOnFailure,
            isMissingUploadError: (error) => (error as {status?: number}).status === 404,
            logError: vi.fn()
        })
        expect(failed).toBeNull()
        expect(templateOnFailure).not.toHaveBeenCalled()

        let generation = 1
        const changed = await loadWorkbookStructureOnly('7:DEMO', {
            generation: () => generation,
            downloadUploadFile: async () => {
                generation = 2
                return blob
            },
            downloadTemplate: vi.fn(async () => blob),
            isMissingUploadError: () => false,
            logError: vi.fn()
        })
        expect(changed).toBeNull()
    })
})
