import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { executeFrontendTool } from '@/utils/frontend-tools'
import { registerExcelAiTools } from '@/utils/excel-ai-tools'
import {
    FIND_DEFAULT_PAGE_SIZE,
    FIND_MAX_PAGE_SIZE,
    HISTORY_MAX_PLANS,
    HISTORY_MAX_PLAN_CELLS,
    HISTORY_MAX_TOTAL_CELLS,
    REPLACE_MAX_PLAN_CELLS
} from '@/utils/excel-ai-plans'
import { useWorkspaceStore } from '@/stores/workspace'
import type { FixtureSheet } from './excel-remediation-fixtures'
import { createExcelTestHost, createRealWorksheetExcelHost } from './excel-remediation-fixtures'

vi.mock('@/router', () => ({
    default: { push: async () => undefined },
    ROUTE_NAMES: new Proxy({}, { get: (_target, key) => String(key) })
}))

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

function dataRows(count: number, value: (row: number) => string): string[][] {
    return Array.from({length: count}, (_, row) => [value(row), `c-${row}`])
}

function matrixRows(
    dataCount: number,
    colCount: number,
    value: (row: number, col: number) => unknown
): unknown[][] {
    return Array.from({length: dataCount + 1}, (_, row) => {
        if (row === 0) {
            return Array.from({length: colCount}, (_, col) => `h-${col}`)
        }
        return Array.from({length: colCount}, (_, col) => value(row - 1, col))
    })
}

beforeEach(() => {
    setActivePinia(createPinia())
    useWorkspaceStore().enterPage({
        pageId: 'excel-editor', page: 'excel-editor', taskType: 'IMPORT', step: 'UPLOAD', taskId: 7
    })
})

describe('excel_find 分页、快照与零匹配（容量定稿）', () => {
    it('默认 50 条/页、硬上限 100，模型结果只含 completed + localQueryId，快照仅保留当前页与计数', async () => {
        const sheets: FixtureSheet[] = [{
            sheetName: 'Data', sheetIndex: 0, headers: ['name', 'code'],
            rows: dataRows(130, (row) => `hit-${row}`)
        }]
        const {host, state} = createExcelTestHost({sheets})
        const session = registerExcelAiTools(host)
        try {
            const {execution, parsed} = await run('excel_find', {workbookId: '7:DEMO', searchString: 'hit'})
            expect(parsed.status).toBe('completed')
            expect(Object.keys(parsed).sort()).toEqual(['localQueryId', 'status'])
            expect(execution.result).not.toContain('hit-')
            expect(execution.result).not.toContain('130')
            expect(session.store.queryCount()).toBe(1)
            const queryId = String(parsed.localQueryId)
            const snapshot = session.store.query(queryId)
            expect(snapshot?.page).toBe(1)
            expect(snapshot?.pageSize).toBe(FIND_DEFAULT_PAGE_SIZE)
            expect(snapshot?.totalMatches).toBe(130)
            expect(snapshot?.matches).toHaveLength(50)
            expect(snapshot?.matches[0]).toEqual({sheetName: 'Data', sheetIndex: 0, row: 0, col: 0})
            expect(snapshot?.cursor).not.toBeNull()
            expect(JSON.stringify(snapshot)).not.toContain('hit-')

            const page2 = session.showQueryPage(queryId, 2)
            expect(page2).toEqual({ok: true})
            expect(session.store.query(queryId)?.page).toBe(2)
            expect(session.store.query(queryId)?.matches).toHaveLength(50)
            expect(session.store.query(queryId)?.matches[0].row).toBe(50)
            expect(session.store.queryCount()).toBe(1)

            const page3 = session.showQueryPage(queryId, 3)
            expect(page3).toEqual({ok: true})
            expect(session.store.query(queryId)?.matches).toHaveLength(30)
            expect(session.store.query(queryId)?.matches[0].row).toBe(100)

            const page4 = session.showQueryPage(queryId, 4)
            expect(page4).toEqual({ok: true})
            expect(session.store.query(queryId)?.matches).toHaveLength(0)
            expect(session.store.query(queryId)?.totalMatches).toBe(130)
            expect(state.writes).toEqual([])
        } finally {
            session.dispose()
        }
    })

    it('页大小超过硬上限或非正整数拒绝且不生成/不修改快照；新查询替换旧快照', async () => {
        const sheets: FixtureSheet[] = [{
            sheetName: 'Data', sheetIndex: 0, headers: ['name'], rows: dataRows(130, (row) => `hit-${row}`)
        }]
        const {host} = createExcelTestHost({sheets})
        const session = registerExcelAiTools(host)
        try {
            const first = await run('excel_find', {workbookId: '7:DEMO', searchString: 'hit'})
            const queryId = String(first.parsed.localQueryId)
            const before = JSON.stringify(session.store.query(queryId))
            expect(session.showQueryPage(queryId, 2, FIND_MAX_PAGE_SIZE + 1)).toEqual({
                ok: false, code: 'EXCEL_FIND_PAGE_LIMIT_EXCEEDED'
            })
            expect(session.showQueryPage(queryId, 2, 0)).toEqual({
                ok: false, code: 'EXCEL_FIND_PAGE_LIMIT_EXCEEDED'
            })
            expect(session.showQueryPage(queryId, 2, -5)).toEqual({
                ok: false, code: 'EXCEL_FIND_PAGE_LIMIT_EXCEEDED'
            })
            expect(session.showQueryPage(queryId, 2, 2.5)).toEqual({
                ok: false, code: 'EXCEL_FIND_PAGE_LIMIT_EXCEEDED'
            })
            expect(JSON.stringify(session.store.query(queryId))).toBe(before)
            expect(session.store.queryCount()).toBe(1)

            const second = await run('excel_find', {workbookId: '7:DEMO', searchString: 'hit-0'})
            expect(second.parsed.status).toBe('completed')
            expect(second.parsed.localQueryId).not.toBe(queryId)
            expect(session.store.queryCount()).toBe(1)
            expect(session.store.query(queryId)).toBeNull()
            expect(session.store.query(String(second.parsed.localQueryId))?.totalMatches).toBe(1)
        } finally {
            session.dispose()
        }
    })

    it('扫描块 500 行、辅助/隐藏/水印表不参与候选，Range 按目标数据表校验', async () => {
        const sheets: FixtureSheet[] = [
            {sheetName: 'Evaluation Version', sheetIndex: 0, visible: true, headers: ['x'], rows: [['hit-watermark']]},
            {sheetName: '_meta', sheetIndex: 1, visible: false, headers: ['x'], rows: [['hit-meta']]},
            {sheetName: '_dict', sheetIndex: 2, visible: false, headers: ['x'], rows: [['hit-dict']]},
            {sheetName: 'AuxHidden', sheetIndex: 3, visible: false, headers: ['a', 'b', 'c', 'd'], rows: dataRows(5000, (row) => `hit-aux-${row}`)},
            {sheetName: 'Data', sheetIndex: 4, visible: true, headers: ['name', 'code'], rows: dataRows(1200, (row) => `hit-${row}`)}
        ]
        const {host, state} = createExcelTestHost({sheets, activeIndex: 4})
        const session = registerExcelAiTools(host)
        try {
            const {parsed: foundParsed} = await run('excel_find', {workbookId: '7:DEMO', searchString: 'hit'})
            expect(foundParsed.status).toBe('completed')
            const query = session.store.query(String(foundParsed.localQueryId))
            expect(query?.totalMatches).toBe(1200)
            expect(query?.matches.every((match) => match.sheetName === 'Data')).toBe(true)
            expect(state.reads.length).toBeGreaterThan(0)
            expect(state.reads.every((read) => read.range.rowCount <= 500)).toBe(true)
            expect(state.reads.some((read) => read.range.rowCount === 500)).toBe(true)

            const auxTarget = await run('excel_find', {
                workbookId: '7:DEMO', sheetName: 'AuxHidden', sheetIndex: 3, searchString: 'hit'
            })
            expect(auxTarget.parsed).toEqual({status: 'rejected'})
            const watermark = await run('excel_find', {
                workbookId: '7:DEMO', sheetName: 'Evaluation Version', sheetIndex: 0, searchString: 'hit'
            })
            expect(watermark.parsed).toEqual({status: 'rejected'})

            const tooBig = await run('excel_find', {
                workbookId: '7:DEMO', range: {row: 0, col: 0, rowCount: 1201, colCount: 1}, searchString: 'hit'
            })
            expect(tooBig.parsed).toEqual({status: 'rejected'})
            const fits = await run('excel_find', {
                workbookId: '7:DEMO', range: {row: 0, col: 0, rowCount: 1200, colCount: 1}, searchString: 'hit'
            })
            expect(fits.parsed.status).toBe('completed')

            state.activeIndex = 3
            const auxActive = await run('excel_find', {
                workbookId: '7:DEMO', range: {row: 0, col: 0, rowCount: 1, colCount: 1}, searchString: 'hit'
            })
            expect(auxActive.parsed).toEqual({status: 'rejected'})
        } finally {
            session.dispose()
        }
    })

    it('零匹配仍是 completed 且本地快照 totalMatches=0/matches=[]', async () => {
        const sheets: FixtureSheet[] = [{sheetName: 'Data', sheetIndex: 0, headers: ['name'], rows: [['nothing']]}]
        const {host} = createExcelTestHost({sheets})
        const session = registerExcelAiTools(host)
        try {
            const {parsed} = await run('excel_find', {workbookId: '7:DEMO', searchString: 'NoSuchText'})
            expect(parsed.status).toBe('completed')
            expect(Object.keys(parsed).sort()).toEqual(['localQueryId', 'status'])
            const snapshot = session.store.query(String(parsed.localQueryId))
            expect(snapshot?.totalMatches).toBe(0)
            expect(snapshot?.matches).toEqual([])
        } finally {
            session.dispose()
        }
    })

    it('单元格版本变化/活动 sheet/实例/代次变化后查询立即失效并通知订阅者', async () => {
        const sheets: FixtureSheet[] = [
            {sheetName: 'Data', sheetIndex: 0, headers: ['name'], rows: [['hit']]},
            {sheetName: 'Other', sheetIndex: 1, headers: ['name'], rows: [['hit']]}
        ]
        const {host, state} = createExcelTestHost({sheets})
        const session = registerExcelAiTools(host)
        const notifications: Array<string | null> = []
        const unsubscribe = session.subscribeQuery((snapshot) => notifications.push(snapshot?.localQueryId ?? null))
        try {
            const {parsed: foundParsed} = await run('excel_find', {workbookId: '7:DEMO', searchString: 'hit'})
            expect(foundParsed.status).toBe('completed')
            expect(session.store.queryCount()).toBe(1)
            state.version += 1
            session.invalidateQueries()
            expect(session.store.queryCount()).toBe(0)
            expect(notifications[notifications.length - 1]).toBeNull()

            const second = await run('excel_find', {workbookId: '7:DEMO', searchString: 'hit'})
            expect(second.parsed.status).toBe('completed')
            host.loadGeneration = () => 9
            session.invalidateQueries()
            expect(session.store.queryCount()).toBe(0)
            host.loadGeneration = () => 1

            const third = await run('excel_find', {workbookId: '7:DEMO', searchString: 'hit'})
            expect(third.parsed.status).toBe('completed')
            host.workbookInstanceId = () => 'wb-2'
            session.invalidateQueries()
            expect(session.store.queryCount()).toBe(0)
            host.workbookInstanceId = () => 'wb-1'

            const fourth = await run('excel_find', {workbookId: '7:DEMO', searchString: 'hit'})
            expect(fourth.parsed.status).toBe('completed')
            state.activeIndex = 1
            session.invalidateQueries()
            expect(session.store.queryCount()).toBe(0)
        } finally {
            unsubscribe()
            session.dispose()
        }
    })

    it('clearState 同时清理查询快照与历史计划并通知订阅者', async () => {
        const sheets: FixtureSheet[] = [{
            sheetName: 'Data', sheetIndex: 0, headers: ['name'], rows: [['Alpha']]
        }]
        const {host} = createExcelTestHost({sheets})
        const session = registerExcelAiTools(host)
        const notifications: Array<string | null> = []
        const unsubscribe = session.subscribeQuery((snapshot) => notifications.push(snapshot?.localQueryId ?? null))
        try {
            expect((await run('excel_find', {workbookId: '7:DEMO', searchString: 'Alpha'})).parsed.status).toBe('completed')
            expect((await run('excel_replace', {workbookId: '7:DEMO', searchString: 'Alpha', replacement: 'Beta'})).parsed.status)
                .toBe('succeeded')
            expect(session.store.queryCount()).toBe(1)
            expect(session.store.planCount()).toBe(1)
            session.clearState()
            expect(session.store.queryCount()).toBe(0)
            expect(session.store.planCount()).toBe(0)
            expect(session.store.canUndo()).toBe(false)
            expect(session.store.canRedo()).toBe(false)
            expect(notifications[notifications.length - 1]).toBeNull()
        } finally {
            unsubscribe()
            session.dispose()
        }
    })
})

describe('写前只读守卫', () => {
    it('writeGuard=true（只读投影）时 replace 与 history 均拒绝且零写入零计划', async () => {
        const sheets: FixtureSheet[] = [{
            sheetName: 'Data', sheetIndex: 0, headers: ['name', 'code'], rows: [['Alpha', 'A-1'], ['Beta', 'B-1']]
        }]
        let guard = false
        const {host, state} = createExcelTestHost({sheets, writeGuard: () => guard})
        const session = registerExcelAiTools(host)
        try {
            const first = await run('excel_replace', {workbookId: '7:DEMO', searchString: 'Alpha', replacement: 'Alpha2'})
            expect(first.parsed.status).toBe('succeeded')
            const writesBefore = state.writeCalls
            const versionBefore = state.version
            guard = true
            const blockedReplace = await run('excel_replace', {workbookId: '7:DEMO', searchString: 'Beta', replacement: 'Beta2'})
            expect(blockedReplace.parsed).toEqual({status: 'rejected'})
            expect(state.writeCalls).toBe(writesBefore)
            expect(state.version).toBe(versionBefore)
            expect(state.sheets[0].rows[1][0]).toBe('Beta')
            const blockedUndo = await run('excel_history', {action: 'UNDO'})
            expect(blockedUndo.parsed.status).toBe('rejected')
            expect(blockedUndo.parsed.appliedSteps).toBe(0)
            expect(state.writeCalls).toBe(writesBefore)
            expect(state.sheets[0].rows[0][0]).toBe('Alpha2')
            guard = false
            const allowedUndo = await run('excel_history', {action: 'UNDO'})
            expect(allowedUndo.parsed.status).toBe('undone')
            expect(state.sheets[0].rows[0][0]).toBe('Alpha')
        } finally {
            session.dispose()
        }
    })

    it('多步 history 中途 writeGuard 关闭后立即停止后续写入并返回真实 appliedSteps', async () => {
        const sheets: FixtureSheet[] = [{
            sheetName: 'Data', sheetIndex: 0, headers: ['name', 'code'], rows: [['Alpha', 'A-1'], ['Beta', 'B-1']]
        }]
        let guardCalls = 0
        let guardEnabled = false
        const {host, state} = createExcelTestHost({
            sheets,
            writeGuard: () => {
                if (!guardEnabled) {
                    return false
                }
                guardCalls += 1
                return guardCalls > 1
            }
        })
        const session = registerExcelAiTools(host)
        try {
            expect((await run('excel_replace', {workbookId: '7:DEMO', searchString: 'Alpha', replacement: 'Alpha2'})).parsed.status)
                .toBe('succeeded')
            expect((await run('excel_replace', {workbookId: '7:DEMO', searchString: 'Beta', replacement: 'Beta2'})).parsed.status)
                .toBe('succeeded')
            guardCalls = 0
            guardEnabled = true
            const undo = await run('excel_history', {action: 'UNDO', steps: 2})
            expect(undo.parsed.status).toBe('rejected')
            expect(undo.parsed.appliedSteps).toBe(1)
            expect(state.sheets[0].rows[1][0]).toBe('Beta')
            expect(state.sheets[0].rows[0][0]).toBe('Alpha2')
        } finally {
            guardEnabled = false
            session.dispose()
        }
    })
})

describe('replace 容量、分块与计划', () => {
    it('有效范围超过 5000 cells 在任何读取/写入前结构化拒绝', async () => {
        const rows = Array.from({length: 100}, (_, row) =>
            Array.from({length: 60}, (_, col) => row === 0 && col === 0 ? 'Alpha' : `v-${row}-${col}`))
        const sheets: FixtureSheet[] = [{sheetName: 'Data', sheetIndex: 0, headers: ['c'], rows}]
        const {host, state} = createExcelTestHost({sheets})
        const session = registerExcelAiTools(host)
        try {
            const result = await run('excel_replace', {workbookId: '7:DEMO', searchString: 'Alpha', replacement: 'Beta'})
            expect(result.parsed).toEqual({status: 'rejected', code: 'EXCEL_REPLACE_CELL_LIMIT_EXCEEDED'})
            expect(state.reads).toEqual([])
            expect(state.writeCalls).toBe(0)
            expect(session.store.planCount()).toBe(0)
        } finally {
            session.dispose()
        }
    })

    it('updates 超过 1000 在写入与淘汰历史前结构化拒绝', async () => {
        const rows = Array.from({length: 1001}, (_, row) => [`A-${row}`])
        const sheets: FixtureSheet[] = [{sheetName: 'Data', sheetIndex: 0, headers: ['name'], rows}]
        const {host, state} = createExcelTestHost({sheets})
        const session = registerExcelAiTools(host)
        try {
            const result = await run('excel_replace', {workbookId: '7:DEMO', searchString: 'A-', replacement: 'B-'})
            expect(result.parsed).toEqual({status: 'rejected', code: 'EXCEL_REPLACE_UPDATE_LIMIT_EXCEEDED'})
            expect(state.writeCalls).toBe(0)
            expect(session.store.planCount()).toBe(0)
            expect(state.sheets[0].rows[0][0]).toBe('A-0')
        } finally {
            session.dispose()
        }
    })

    it('500 行/块扫描与写入计划，5000 cells 边界可成功', async () => {
        const rows = Array.from({length: 1200}, (_, row) => row === 1100 ? ['Alpha'] : [`v-${row}`])
        const sheets: FixtureSheet[] = [{sheetName: 'Data', sheetIndex: 0, headers: ['name'], rows}]
        const {host, state} = createExcelTestHost({sheets})
        const session = registerExcelAiTools(host)
        try {
            const result = await run('excel_replace', {workbookId: '7:DEMO', searchString: 'Alpha', replacement: 'Beta'})
            expect(result.parsed.status).toBe('succeeded')
            expect(state.reads.every((read) => read.range.rowCount <= 500)).toBe(true)
            expect(state.reads.some((read) => read.range.rowCount === 500)).toBe(true)
            expect(state.writeCalls).toBe(1)
            expect(state.sheets[0].rows[1100][0]).toBe('Beta')
            expect(session.store.planCount()).toBe(1)
        } finally {
            session.dispose()
        }
    })

    it('有效范围恰为 5000 cells 允许，超出 1 cell 拒绝', async () => {
        const rows = Array.from({length: 1000}, (_, row) =>
            Array.from({length: 5}, (_, col) => row === 999 && col === 4 ? 'Alpha' : `v-${row}-${col}`))
        const sheets: FixtureSheet[] = [{sheetName: 'Data', sheetIndex: 0, headers: ['c'], rows}]
        const {host, state} = createExcelTestHost({sheets})
        const session = registerExcelAiTools(host)
        try {
            const ok = await run('excel_replace', {workbookId: '7:DEMO', searchString: 'Alpha', replacement: 'Beta'})
            expect(ok.parsed.status).toBe('succeeded')
            expect(rows.length * 5).toBe(REPLACE_MAX_PLAN_CELLS)
            expect(state.sheets[0].rows[999][4]).toBe('Beta')
            const over = await run('excel_replace', {
                workbookId: '7:DEMO', range: {row: 0, col: 0, rowCount: 1001, colCount: 5}, searchString: 'v-', replacement: 'x'
            })
            expect(over.parsed).toEqual({status: 'rejected', code: 'EXCEL_REPLACE_CELL_LIMIT_EXCEEDED'})
        } finally {
            session.dispose()
        }
    })
})

describe('history 版本链、重叠 Range 与稀疏中间态', () => {
    it('同 Range A→B→C 连续计划 UNDO/REDO 多步恢复正确中间值', async () => {
        const sheets: FixtureSheet[] = [{sheetName: 'Data', sheetIndex: 0, headers: ['name'], rows: [['Alpha']]}]
        const {host, state} = createExcelTestHost({sheets})
        const session = registerExcelAiTools(host)
        try {
            expect((await run('excel_replace', {workbookId: '7:DEMO', searchString: 'Alpha', replacement: 'Beta'})).parsed.status).toBe('succeeded')
            expect((await run('excel_replace', {workbookId: '7:DEMO', searchString: 'Beta', replacement: 'Gamma'})).parsed.status).toBe('succeeded')
            const undoOne = await run('excel_history', {action: 'UNDO'})
            expect(undoOne.parsed.status).toBe('undone')
            expect(undoOne.parsed.appliedSteps).toBe(1)
            expect(state.sheets[0].rows[0][0]).toBe('Beta')
            const redoOne = await run('excel_history', {action: 'REDO'})
            expect(redoOne.parsed.status).toBe('redone')
            expect(state.sheets[0].rows[0][0]).toBe('Gamma')

            const undoTwo = await run('excel_history', {action: 'UNDO', steps: 2})
            expect(undoTwo.parsed.status).toBe('undone')
            expect(undoTwo.parsed.appliedSteps).toBe(2)
            expect(state.sheets[0].rows[0][0]).toBe('Alpha')
            expect(undoTwo.parsed.canUndo).toBe(false)
            expect(undoTwo.parsed.canRedo).toBe(true)

            const redoTwo = await run('excel_history', {action: 'REDO', steps: 2})
            expect(redoTwo.parsed.status).toBe('redone')
            expect(redoTwo.parsed.appliedSteps).toBe(2)
            expect(state.sheets[0].rows[0][0]).toBe('Gamma')
        } finally {
            session.dispose()
        }
    })

    it('不同 Range/部分重叠计划链式预检，中间值断言与 Range 外值保持不变', async () => {
        const sheets: FixtureSheet[] = [{
            sheetName: 'Data', sheetIndex: 0, headers: ['a', 'b'],
            rows: [['aa', 'bb'], ['cc', 'dd']]
        }]
        const {host, state} = createExcelTestHost({sheets})
        const session = registerExcelAiTools(host)
        const range = {row: 0, col: 0, rowCount: 1, colCount: 2}
        try {
            expect((await run('excel_replace', {workbookId: '7:DEMO', range, searchString: 'a', replacement: 'A'})).parsed.status).toBe('succeeded')
            expect((await run('excel_replace', {workbookId: '7:DEMO', range, searchString: 'bb', replacement: 'BB'})).parsed.status).toBe('succeeded')
            expect((await run('excel_replace', {workbookId: '7:DEMO', range, searchString: 'AA', replacement: 'AAA'})).parsed.status).toBe('succeeded')
            expect(state.sheets[0].rows[0]).toEqual(['AAA', 'BB'])
            expect(state.sheets[0].rows[1]).toEqual(['cc', 'dd'])

            const undoTwo = await run('excel_history', {action: 'UNDO', steps: 2})
            expect(undoTwo.parsed.status).toBe('undone')
            expect(undoTwo.parsed.appliedSteps).toBe(2)
            expect(state.sheets[0].rows[0]).toEqual(['AA', 'bb'])
            expect(state.sheets[0].rows[1]).toEqual(['cc', 'dd'])

            const redoTwo = await run('excel_history', {action: 'REDO', steps: 2})
            expect(redoTwo.parsed.status).toBe('redone')
            expect(redoTwo.parsed.appliedSteps).toBe(2)
            expect(state.sheets[0].rows[0]).toEqual(['AAA', 'BB'])
            expect(state.sheets[0].rows[1]).toEqual(['cc', 'dd'])
        } finally {
            session.dispose()
        }
    })

    it('目标计划后发生 Range 外编辑时整组拒绝且零写入', async () => {
        const sheets: FixtureSheet[] = [{
            sheetName: 'Data', sheetIndex: 0, headers: ['a', 'b'],
            rows: [['Alpha', 'keep'], ['x', 'y']]
        }]
        const {host, state} = createExcelTestHost({sheets})
        const session = registerExcelAiTools(host)
        try {
            expect((await run('excel_replace', {
                workbookId: '7:DEMO', range: {row: 0, col: 0, rowCount: 1, colCount: 1},
                searchString: 'Alpha', replacement: 'Beta'
            })).parsed.status).toBe('succeeded')
            const writesBefore = state.writeCalls
            state.sheets[0].rows[1][1] = 'ManualEdit'
            state.version += 1
            const undo = await run('excel_history', {action: 'UNDO'})
            expect(undo.parsed.status).toBe('rejected')
            expect(undo.parsed.appliedSteps).toBe(0)
            expect(state.writeCalls).toBe(writesBefore)
            expect(state.sheets[0].rows[0][0]).toBe('Beta')
            expect(state.sheets[0].rows[1][1]).toBe('ManualEdit')
        } finally {
            session.dispose()
        }
    })

    it('空 updates 不调用写入且不递增 contentVersion，状态链仍可传递', async () => {
        const sheets: FixtureSheet[] = [{sheetName: 'Data', sheetIndex: 0, headers: ['name'], rows: [['same']]}]
        const {host, state} = createExcelTestHost({sheets})
        const session = registerExcelAiTools(host)
        try {
            session.store.addPlan({
                workbookId: '7:DEMO',
                workbookInstanceId: 'wb-1',
                loadGeneration: 1,
                sheetName: 'Data',
                sheetIndex: 0,
                range: {row: 0, col: 0, rowCount: 1, colCount: 1},
                before: [['same']],
                after: [['same']],
                beforeContentVersion: state.version,
                afterContentVersion: state.version,
                status: 'applied'
            })
            const undo = await run('excel_history', {action: 'UNDO'})
            expect(undo.parsed.status).toBe('undone')
            expect(undo.parsed.appliedSteps).toBe(1)
            expect(undo.parsed.contentVersion).toBe(1)
            expect(state.writeCalls).toBe(0)
            expect(state.version).toBe(1)
            const redo = await run('excel_history', {action: 'REDO'})
            expect(redo.parsed.status).toBe('redone')
            expect(redo.parsed.appliedSteps).toBe(1)
            expect(redo.parsed.contentVersion).toBe(1)
            expect(state.writeCalls).toBe(0)
        } finally {
            session.dispose()
        }
    })
})

describe('history 容量预留、淘汰与 partially_applied 保护', () => {
    function oneCellPlan(index: number, status: 'applied' | 'undone' | 'partially_applied' = 'applied',
                         cells = 1) {
        return {
            workbookId: '7:DEMO',
            workbookInstanceId: 'wb-1',
            loadGeneration: 1,
            sheetName: 'Data',
            sheetIndex: 0,
            range: {row: index, col: 0, rowCount: cells, colCount: 1},
            before: [['a']],
            after: [['b']],
            beforeContentVersion: 1,
            afterContentVersion: 2,
            status
        }
    }

    it('计划数达到 50 时预留淘汰最旧 applied/undone 并同步 undo/redo 栈', () => {
        const sheets: FixtureSheet[] = [{sheetName: 'Data', sheetIndex: 0, headers: ['name'], rows: [['a']]}]
        const {host} = createExcelTestHost({sheets})
        const session = registerExcelAiTools(host)
        try {
            const ids: string[] = []
            for (let i = 0; i < HISTORY_MAX_PLANS; i += 1) {
                ids.push(session.store.addPlan(oneCellPlan(i)).planId)
            }
            expect(session.store.planCount()).toBe(HISTORY_MAX_PLANS)
            const reserved = session.store.reserveHistoryCapacity(1)
            expect(reserved).toEqual({ok: true})
            expect(session.store.plan(ids[0])).toBeNull()
            expect(session.store.undoPlanIds(50)).not.toContain(ids[0])
            session.store.addPlan(oneCellPlan(100))
            expect(session.store.planCount()).toBe(HISTORY_MAX_PLANS)
            expect(session.store.plan(ids[1])).not.toBeNull()
        } finally {
            session.dispose()
        }
    })

    it('总容量 100000 cells 优先约束并最多保留 20 个满额计划', () => {
        const sheets: FixtureSheet[] = [{sheetName: 'Data', sheetIndex: 0, headers: ['name'], rows: [['a']]}]
        const {host} = createExcelTestHost({sheets})
        const session = registerExcelAiTools(host)
        try {
            const ids: string[] = []
            for (let i = 0; i < 20; i += 1) {
                ids.push(session.store.addPlan(oneCellPlan(i, 'applied', HISTORY_MAX_PLAN_CELLS)).planId)
            }
            expect(session.store.planCount()).toBe(20)
            expect(session.store.usedCells()).toBe(HISTORY_MAX_TOTAL_CELLS)
            const reserved = session.store.reserveHistoryCapacity(HISTORY_MAX_PLAN_CELLS)
            expect(reserved).toEqual({ok: true})
            expect(session.store.plan(ids[0])).toBeNull()
            expect(session.store.usedCells()).toBe(19 * HISTORY_MAX_PLAN_CELLS)
            session.store.addPlan(oneCellPlan(99, 'applied', HISTORY_MAX_PLAN_CELLS))
            expect(session.store.planCount()).toBe(20)
            expect(session.store.usedCells()).toBe(HISTORY_MAX_TOTAL_CELLS)
        } finally {
            session.dispose()
        }
    })

    it('partially_applied 永不自动淘汰；仅部分失败占满时写前拒绝 EXCEL_HISTORY_CAPACITY_EXHAUSTED', async () => {
        const sheets: FixtureSheet[] = [{sheetName: 'Data', sheetIndex: 0, headers: ['name'], rows: [['Alpha']]}]
        const {host, state} = createExcelTestHost({sheets})
        const session = registerExcelAiTools(host)
        try {
            const partialIds: string[] = []
            for (let i = 0; i < 20; i += 1) {
                partialIds.push(session.store.addPlan(
                    oneCellPlan(i, 'partially_applied', HISTORY_MAX_PLAN_CELLS)).planId)
            }
            expect(session.store.usedCells()).toBe(HISTORY_MAX_TOTAL_CELLS)
            const rejected = await run('excel_replace', {workbookId: '7:DEMO', searchString: 'Alpha', replacement: 'Beta'})
            expect(rejected.parsed).toEqual({status: 'rejected', code: 'EXCEL_HISTORY_CAPACITY_EXHAUSTED'})
            expect(state.writeCalls).toBe(0)
            expect(state.sheets[0].rows[0][0]).toBe('Alpha')
            expect(session.store.planCount()).toBe(20)
            for (const id of partialIds) {
                expect(session.store.plan(id)?.status).toBe('partially_applied')
            }
        } finally {
            session.dispose()
        }
    })

    it('淘汰跳过最旧 partially_applied，改为淘汰其后较旧 applied', async () => {
        const sheets: FixtureSheet[] = [{sheetName: 'Data', sheetIndex: 0, headers: ['name'], rows: [['a']]}]
        const {host} = createExcelTestHost({sheets})
        const session = registerExcelAiTools(host)
        try {
            const partial = session.store.addPlan(oneCellPlan(0, 'partially_applied', HISTORY_MAX_PLAN_CELLS)).planId
            const oldestApplied = session.store.addPlan(oneCellPlan(1, 'applied', HISTORY_MAX_PLAN_CELLS)).planId
            for (let i = 2; i < 20; i += 1) {
                session.store.addPlan(oneCellPlan(i, 'applied', HISTORY_MAX_PLAN_CELLS))
            }
            expect(session.store.usedCells()).toBe(HISTORY_MAX_TOTAL_CELLS)
            const reserved = session.store.reserveHistoryCapacity(HISTORY_MAX_PLAN_CELLS)
            expect(reserved).toEqual({ok: true})
            expect(session.store.plan(partial)?.status).toBe('partially_applied')
            expect(session.store.plan(oldestApplied)).toBeNull()
        } finally {
            session.dispose()
        }
    })

    it('replace 成功写入前执行容量预留并淘汰，写入失败不回捞旧计划', async () => {
        const sheets: FixtureSheet[] = [{sheetName: 'Data', sheetIndex: 0, headers: ['name'], rows: [['Alpha']]}]
        const {host, state} = createExcelTestHost({sheets})
        const session = registerExcelAiTools(host)
        try {
            const ids: string[] = []
            for (let i = 0; i < HISTORY_MAX_PLANS; i += 1) {
                ids.push(session.store.addPlan(oneCellPlan(i)).planId)
            }
            const beforeSize = session.store.planCount()
            expect(beforeSize).toBe(HISTORY_MAX_PLANS)
            const result = await run('excel_replace', {workbookId: '7:DEMO', searchString: 'Alpha', replacement: 'Beta'})
            expect(result.parsed.status).toBe('succeeded')
            expect(state.sheets[0].rows[0][0]).toBe('Beta')
            expect(session.store.plan(ids[0])).toBeNull()
            expect(session.store.planCount()).toBe(HISTORY_MAX_PLANS)
        } finally {
            session.dispose()
        }
    })

    it('history steps 超过真实可用计划数整组拒绝且零写入', async () => {
        const sheets: FixtureSheet[] = [{sheetName: 'Data', sheetIndex: 0, headers: ['name'], rows: [['Alpha']]}]
        const {host, state} = createExcelTestHost({sheets})
        const session = registerExcelAiTools(host)
        try {
            expect((await run('excel_replace', {workbookId: '7:DEMO', searchString: 'Alpha', replacement: 'Beta'})).parsed.status).toBe('succeeded')
            const writesBefore = state.writeCalls
            const tooMany = await run('excel_history', {action: 'UNDO', steps: 2})
            expect(tooMany.parsed.status).toBe('rejected')
            expect(tooMany.parsed.appliedSteps).toBe(0)
            expect(state.writeCalls).toBe(writesBefore)
            expect(state.sheets[0].rows[0][0]).toBe('Beta')
        } finally {
            session.dispose()
        }
    })
})

describe('查找定位复用 selectRange', () => {
    it('locateQueryMatch 定位当前页坐标并通过 selectSheet/selectRange 选中', async () => {
        const sheets: FixtureSheet[] = [
            {sheetName: 'Data', sheetIndex: 0, headers: ['name'], rows: dataRows(3, () => 'other')},
            {sheetName: 'Other', sheetIndex: 1, headers: ['name'], rows: dataRows(3, (row) => row === 2 ? 'hit-target' : 'x')}
        ]
        const {host, state} = createExcelTestHost({sheets, activeIndex: 0})
        const session = registerExcelAiTools(host)
        try {
            const found = await run('excel_find', {workbookId: '7:DEMO', searchString: 'hit-target'})
            const queryId = String(found.parsed.localQueryId)
            const located = await session.locateQueryMatch(queryId, 0)
            expect(located).toBe(true)
            expect(state.selectSheetCalls).toEqual(['Other'])
            expect(state.rangeSelections).toEqual([{row: 2, col: 0, rowCount: 1, colCount: 1}])
            expect(session.store.queryCount()).toBe(0)
        } finally {
            session.dispose()
        }
    })
})

describe('真实 readRegisteredRange 性能透传与数据边界', () => {
    it('3000 行多列 COLUMN 查找：结构计算后单列读取块不再触发全宽反向扫描', async () => {
        const rows = matrixRows(3000, 4, (row, col) =>
            row === 2999 && col === 3 ? 'needle' : `v-${row}-${col}`)
        const {host, state} = createRealWorksheetExcelHost([
            {workbookId: '7:DEMO', defCode: 'DEMO', name: '演示配置', sheets: [{name: 'Data', rows}]}
        ])
        const session = registerExcelAiTools(host)
        try {
            const {parsed} = await run('excel_find', {
                workbookId: '7:DEMO', searchString: 'needle', searchOrder: 'COLUMN'
            })
            expect(parsed.status).toBe('completed')
            expect(session.store.query(String(parsed.localQueryId))?.totalMatches).toBe(1)
            expect(state.structureCalls).toBe(1)
            expect(state.readCalls).toHaveLength(24)
            expect(state.readCalls.every((call) => call.range.rowCount <= 500)).toBe(true)
            expect(state.readCalls.every((call) => call.range.colCount === 1)).toBe(true)
            const bottomFullWidthScans = state.getArrayCalls.filter((call) =>
                call.col === 0 && call.colCount === 4 && call.row === 2501 && call.rowCount === 500)
            expect(bottomFullWidthScans).toHaveLength(state.structureCalls)
            expect(state.getArrayCalls).toHaveLength(state.structureCalls + state.readCalls.length)
        } finally {
            session.dispose()
        }
    })

    it('replace VALUE/FORMULA 读取复用当次结构边界，不重复反向扫描', async () => {
        const rows = matrixRows(1200, 4, (row, col) =>
            row === 100 && col === 0 ? 'Alpha' : `v-${row}-${col}`)
        const {host, state} = createRealWorksheetExcelHost([
            {workbookId: '7:DEMO', defCode: 'DEMO', name: '演示配置', sheets: [{name: 'Data', rows}]}
        ])
        const session = registerExcelAiTools(host)
        try {
            const {parsed} = await run('excel_replace', {
                workbookId: '7:DEMO', searchString: 'Alpha', replacement: 'Beta'
            })
            expect(parsed.status).toBe('succeeded')
            expect(state.writes).toHaveLength(1)
            expect(rows[101][0]).toBe('Beta')
            expect(state.structureCalls).toBeGreaterThan(0)
            expect(state.readCalls.some((call) => call.target === 'VALUE')).toBe(true)
            expect(state.readCalls.some((call) => call.target === 'FORMULA')).toBe(true)
            const bottomFullWidthScans = state.getArrayCalls.filter((call) =>
                call.col === 0 && call.colCount === 4 && call.row === 701 && call.rowCount === 500)
            expect(bottomFullWidthScans).toHaveLength(state.structureCalls)
            expect(state.getArrayCalls).toHaveLength(state.structureCalls + state.readCalls.length)
        } finally {
            session.dispose()
        }
    })

    it('replace FORMULA 读取复用当次结构边界并保持公式冲突拒绝', async () => {
        const rows = matrixRows(1200, 4, (row, col) =>
            row === 100 && col === 1 ? '' : `v-${row}-${col}`)
        const formulas = rows.map((row) => row.map(() => ''))
        formulas[101][1] = '=SUM(A1:A2)'
        const {host, state} = createRealWorksheetExcelHost([
            {workbookId: '7:DEMO', defCode: 'DEMO', name: '演示配置', sheets: [{name: 'Data', rows, formulas}]}
        ])
        const session = registerExcelAiTools(host)
        try {
            const {parsed} = await run('excel_replace', {
                workbookId: '7:DEMO', searchString: 'SUM(', searchTarget: 'FORMULA', replacement: 'X'
            })
            expect(parsed).toEqual({status: 'rejected'})
            expect(state.writes).toEqual([])
            expect(state.structureCalls).toBe(1)
            expect(state.readCalls.some((call) => call.target === 'FORMULA')).toBe(true)
            const bottomFullWidthScans = state.getArrayCalls.filter((call) =>
                call.col === 0 && call.colCount === 4 && call.row === 701 && call.rowCount === 500)
            expect(bottomFullWidthScans).toHaveLength(state.structureCalls)
            expect(state.getArrayCalls).toHaveLength(state.structureCalls + state.readCalls.length)
        } finally {
            session.dispose()
        }
    })

    it('200 行 padding 不参与 find/replace，两行 Range 在读取与写入前拒绝', async () => {
        const rows: unknown[][] = [['name', 'code'], ['Alpha', 'A-1']]
        for (let index = 0; index < 200; index += 1) {
            rows.push([])
        }
        const {host, state} = createRealWorksheetExcelHost([
            {workbookId: '7:DEMO', defCode: 'DEMO', name: '演示配置', sheets: [{name: 'Data', rows}]}
        ])
        const session = registerExcelAiTools(host)
        try {
            const found = await run('excel_find', {workbookId: '7:DEMO', searchString: 'Alpha'})
            expect(found.parsed.status).toBe('completed')
            expect(session.store.query(String(found.parsed.localQueryId))?.totalMatches).toBe(1)
            expect(state.readCalls.length).toBeGreaterThan(0)
            expect(state.readCalls.every((call) => call.range.rowCount === 1)).toBe(true)
            const overFind = await run('excel_find', {
                workbookId: '7:DEMO', range: {row: 0, col: 0, rowCount: 2, colCount: 1}, searchString: 'Alpha'
            })
            expect(overFind.parsed).toEqual({status: 'rejected'})
            const overReplace = await run('excel_replace', {
                workbookId: '7:DEMO', range: {row: 0, col: 0, rowCount: 2, colCount: 1},
                searchString: 'Alpha', replacement: 'Beta'
            })
            expect(overReplace.parsed).toEqual({status: 'rejected'})
            expect(state.writes).toEqual([])
        } finally {
            session.dispose()
        }
    })
})
