import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { executeFrontendTool } from '@/utils/frontend-tools'
import { leaveExcelEditor, registerExcelAiTools, type ExcelAiHost } from '@/utils/excel-ai-tools'
import { useWorkspaceStore } from '@/stores/workspace'
import type { ActiveSheetRef } from '@/types/excel-ai'
import { preflightWorkbookStructure } from '@/utils/excel-data-sheets'
import type { FixtureSheet } from './excel-remediation-fixtures'
import { buildStructure, createRealWorksheetExcelHost, readTableRange, sheetColCount } from './excel-remediation-fixtures'

vi.mock('@/router', () => ({
    default: { push: async () => undefined },
    ROUTE_NAMES: new Proxy({}, { get: (_target, key) => String(key) })
}))

const DEMO_TABLES: FixtureSheet[] = [
    {sheetName: 'Sheet1', sheetIndex: 0, headers: ['name'], rows: [['a']]},
    {sheetName: 'Sheet2', sheetIndex: 1, headers: ['name'], rows: [['b']]},
    {sheetName: '_Aux', sheetIndex: 2, visible: false, headers: ['name'], rows: [['aux-secret']]}
]
const OTHER_TABLES: FixtureSheet[] = [
    {sheetName: 'OtherSheet', sheetIndex: 0, headers: ['name'], rows: [['c']]},
    {sheetName: '_OtherAux', sheetIndex: 1, visible: false, headers: ['name'], rows: [['other-aux-secret']]}
]

function cloneTables(tables: FixtureSheet[]): FixtureSheet[] {
    return tables.map((table) => ({
        ...table,
        headers: table.headers ? [...table.headers] : undefined,
        rows: table.rows.map((row) => [...row])
    }))
}

function makeHost() {
    const demoTables = cloneTables(DEMO_TABLES)
    const otherTables = cloneTables(OTHER_TABLES)
    const state = {
        current: '7:DEMO',
        instance: 'wb-1',
        generation: 1,
        version: 1,
        active: {sheetName: 'Sheet1', sheetIndex: 0} as ActiveSheetRef,
        routeDefCode: 'DEMO',
        switchSequence: 1,
        navigateCalls: [] as string[],
        preflightCalls: [] as string[],
        selectSheetCalls: [] as string[],
        loadedWaits: 0,
        rangeSelected: null as null | {row: number; col: number; rowCount: number; colCount: number},
        writes: 0
    }
    const tablesOf = (workbookId = state.current): FixtureSheet[] =>
        workbookId === '7:DEMO' ? demoTables : otherTables
    const activeOf = (workbookId = state.current): ActiveSheetRef => {
        if (workbookId === state.current) {
            return state.active
        }
        const first = tablesOf(workbookId)[0]
        return first ? {sheetName: first.sheetName, sheetIndex: first.sheetIndex} : {sheetName: '', sheetIndex: -1}
    }
    const host: ExcelAiHost = {
        workbooks: () => [
            {workbookId: '7:DEMO', defCode: 'DEMO', name: '演示配置'},
            {workbookId: '7:OTHER', defCode: 'OTHER', name: '另一配置'}
        ],
        currentWorkbookId: () => state.current,
        workbookName: (defCode) => defCode,
        workbookInstanceId: () => state.instance,
        loadGeneration: () => state.generation,
        contentVersion: () => state.version,
        activeSheet: () => state.active,
        structure: () => buildStructure(tablesOf(), activeOf().sheetIndex),
        readRange: (sheetRef, range, target) => {
            const sheet = tablesOf().find((item) =>
                item.sheetName === sheetRef.sheetName && item.sheetIndex === sheetRef.sheetIndex)
            if (!sheet) {
                return null
            }
            const visible = sheet.visible !== false
            if (!visible || sheet.sheetName.startsWith('_')) {
                return null
            }
            if (range.row < 0 || range.col < 0 || range.rowCount < 1 || range.colCount < 1
                || range.row + range.rowCount > sheet.rows.length
                || range.col + range.colCount > sheetColCount(sheet)) {
                return null
            }
            return readTableRange(sheet, range, target)
        },
        preflightNavigation: async (target) => {
            state.preflightCalls.push(target.workbookId)
            if (target.workbookId !== '7:DEMO' && target.workbookId !== '7:OTHER') {
                return false
            }
            const tables = tablesOf(target.workbookId)
            const active = activeOf(target.workbookId)
            return preflightWorkbookStructure(buildStructure(tables, active.sheetIndex), active, target)
        },
        navigateToWorkbook: async (defCode) => {
            state.navigateCalls.push(defCode)
            state.routeDefCode = defCode
            state.loadedWaits += 1
            // 真实宿主重挂语义：每次重挂生成新实例与代次，旧实例身份不可恢复
            state.switchSequence += 1
            state.instance = `wb-${state.switchSequence}`
            state.generation = state.switchSequence
            if (defCode === 'OTHER') {
                state.current = '7:OTHER'
                state.active = {sheetName: 'OtherSheet', sheetIndex: 0}
            } else if (state.current !== '7:DEMO') {
                state.current = '7:DEMO'
                state.active = {sheetName: 'Sheet1', sheetIndex: 0}
            }
        },
        selectSheet: async (ref) => {
            state.selectSheetCalls.push(ref.sheetName)
            const hit = tablesOf().find((t) => t.sheetName === ref.sheetName && t.sheetIndex === ref.sheetIndex)
            if (!hit) {
                return false
            }
            state.active = {...ref}
            return true
        },
        selectRange: (range) => {
            state.rangeSelected = range
            return true
        },
        writeCells: (updates) => {
            state.writes += 1
            const table = tablesOf().find((t) => t.sheetIndex === state.active.sheetIndex)
            if (!table) {
                return {applied: [], error: new Error('no active data table')}
            }
            const applied: typeof updates = []
            for (const update of updates) {
                const row = table.rows[update.row] ?? []
                row[update.col] = String(update.value)
                table.rows[update.row] = row
                applied.push(update)
            }
            if (applied.length > 0) {
                state.version += 1
            }
            return {applied}
        }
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

beforeEach(() => {
    setActivePinia(createPinia())
    useWorkspaceStore().enterPage({
        pageId: 'excel-editor',
        page: 'excel-editor',
        taskType: 'IMPORT',
        step: 'UPLOAD',
        taskId: 7,
        workbookId: '7:DEMO',
        workbooks: [
            {workbookId: '7:DEMO', defCode: 'DEMO', name: '演示配置'},
            {workbookId: '7:OTHER', defCode: 'OTHER', name: '另一配置'}
        ]
    })
})

describe('AI Excel 导航与 D0 上下文', () => {
    it('D0 只含当前 workbookId 与完整任务条目，且只在 excel-editor 页面上报', () => {
        const workspace = useWorkspaceStore()
        const context = workspace.buildContext()
        expect(context.extra!.workbookId).toBe('7:DEMO')
        expect(context.extra!.workbooks).toEqual([
            {workbookId: '7:DEMO', defCode: 'DEMO', name: '演示配置'},
            {workbookId: '7:OTHER', defCode: 'OTHER', name: '另一配置'}
        ])
        workspace.enterPage({pageId: 'tasks', page: 'tasks'})
        expect(workspace.buildContext().extra).not.toHaveProperty('workbookId')
        expect(workspace.buildContext().extra).not.toHaveProperty('workbooks')
    })

    it('navigate 跨 switchTo 重挂后等待 whenLoaded 并返回新上下文，不增加内容版本', async () => {
        const {host, state} = makeHost()
        const session = registerExcelAiTools(host)
        try {
            const {execution, parsed} = await run('excel_navigate', {
                workbookId: '7:OTHER',
                sheetName: 'OtherSheet',
                sheetIndex: 0,
                range: {row: 0, col: 0, rowCount: 1, colCount: 1}
            })
            expect(execution.outcome).toBe('ok')
            expect(parsed).toEqual({
                status: 'succeeded',
                workbookId: '7:OTHER',
                workbookInstanceId: 'wb-2',
                loadGeneration: 2,
                activeSheet: {sheetName: 'OtherSheet', sheetIndex: 0}
            })
            expect(state.navigateCalls).toEqual(['OTHER'])
            expect(state.loadedWaits).toBe(1)
            expect(state.rangeSelected).toEqual({row: 0, col: 0, rowCount: 1, colCount: 1})
            expect(state.version).toBe(1)
            expect(state.writes).toBe(0)
        } finally {
            session.dispose()
        }
    })

    it('单 sheetName 按名称、单 sheetIndex 按索引、双参数共同匹配', async () => {
        const {host, state} = makeHost()
        const session = registerExcelAiTools(host)
        try {
            const byName = await run('excel_navigate', {workbookId: '7:DEMO', sheetName: 'Sheet2'})
            expect(byName.parsed.status).toBe('succeeded')
            expect(byName.parsed.activeSheet).toEqual({sheetName: 'Sheet2', sheetIndex: 1})
            expect(state.active).toEqual({sheetName: 'Sheet2', sheetIndex: 1})

            const byIndex = await run('excel_navigate', {workbookId: '7:DEMO', sheetIndex: 0})
            expect(byIndex.parsed.status).toBe('succeeded')
            expect(byIndex.parsed.activeSheet).toEqual({sheetName: 'Sheet1', sheetIndex: 0})

            const both = await run('excel_navigate', {workbookId: '7:DEMO', sheetName: 'Sheet2', sheetIndex: 1})
            expect(both.parsed.status).toBe('succeeded')
            expect(both.parsed.activeSheet).toEqual({sheetName: 'Sheet2', sheetIndex: 1})

            const mismatch = await run('excel_navigate', {workbookId: '7:DEMO', sheetName: 'Sheet1', sheetIndex: 1})
            expect(mismatch.parsed).toEqual({status: 'rejected'})
            const missingName = await run('excel_navigate', {workbookId: '7:DEMO', sheetName: 'NoSuchSheet'})
            expect(missingName.parsed).toEqual({status: 'rejected'})
            const missingIndex = await run('excel_navigate', {workbookId: '7:DEMO', sheetIndex: 9})
            expect(missingIndex.parsed).toEqual({status: 'rejected'})
            expect(state.active).toEqual({sheetName: 'Sheet2', sheetIndex: 1})
        } finally {
            session.dispose()
        }
    })

    it('错误 workbookId、不匹配的 sheet 或越界 Range 均拒绝且无副作用', async () => {
        const {host, state} = makeHost()
        const session = registerExcelAiTools(host)
        try {
            expect((await run('excel_navigate', {workbookId: '7:UNKNOWN'})).parsed).toEqual({status: 'rejected'})
            expect((await run('excel_navigate', {workbookId: '7:DEMO', sheetName: 'Sheet1', sheetIndex: 1})).parsed)
                .toEqual({status: 'rejected'})
            expect((await run('excel_navigate', {
                workbookId: '7:DEMO', range: {row: 0, col: 0, rowCount: 99, colCount: 1}
            })).parsed).toEqual({status: 'rejected'})
            expect(state.navigateCalls).toEqual([])
            expect(state.writes).toBe(0)
        } finally {
            session.dispose()
        }
    })

    it('expectedContentVersion 等未知字段在前端被拒绝', async () => {
        const {host} = makeHost()
        const session = registerExcelAiTools(host)
        try {
            const {execution} = await run('excel_navigate', {workbookId: '7:DEMO', expectedContentVersion: 3})
            expect(execution.outcome).toBe('failed')
            expect(execution.result).toContain('expectedContentVersion')
        } finally {
            session.dispose()
        }
    })

    it('非 excel-editor 页面直接调用被拒绝，卸载后执行器失效（fail-closed）', async () => {
        const {host} = makeHost()
        const session = registerExcelAiTools(host)
        useWorkspaceStore().enterPage({pageId: 'tasks', page: 'tasks'})
        const outside = await run('excel_navigate', {workbookId: '7:DEMO'})
        expect(outside.execution.outcome).toBe('failed')
        expect(outside.execution.availability).toBe('unavailable')
        session.dispose()
        useWorkspaceStore().enterPage({pageId: 'excel-editor', page: 'excel-editor', taskId: 7})
        const afterDispose = await run('excel_navigate', {workbookId: '7:DEMO'})
        expect(afterDispose.execution.outcome).toBe('failed')
        expect(afterDispose.execution.availability).toBe('degraded')
    })

    it('跨 Workbook 非法 sheet/Range 先验证失败：零导航/视图路由store不变/历史可用', async () => {
        const {host, state} = makeHost()
        const session = registerExcelAiTools(host)
        try {
            const found = await run('excel_find', {workbookId: '7:DEMO', searchString: 'a'})
            expect(found.parsed.status).toBe('completed')
            const queryId = String(found.parsed.localQueryId)
            const replaced = await run('excel_replace', {
                workbookId: '7:DEMO', searchString: 'a', replacement: 'b'
            })
            expect(replaced.parsed.status).toBe('succeeded')
            expect(session.store.canUndo()).toBe(true)
            const writesBeforeNavigate = state.writes
            const versionBeforeNavigate = state.version

            const badSheet = await run('excel_navigate', {
                workbookId: '7:OTHER', sheetName: 'MissingSheet', sheetIndex: 0
            })
            expect(badSheet.parsed).toEqual({status: 'rejected'})
            expect(state.current).toBe('7:DEMO')
            expect(state.routeDefCode).toBe('DEMO')
            expect(state.active).toEqual({sheetName: 'Sheet1', sheetIndex: 0})
            expect(state.instance).toBe('wb-1')
            expect(state.generation).toBe(1)
            expect(state.navigateCalls).toEqual([])
            expect(state.preflightCalls).toEqual(['7:OTHER'])
            expect(state.writes).toBe(writesBeforeNavigate)
            expect(state.version).toBe(versionBeforeNavigate)
            expect(session.store.queryCount()).toBe(1)
            expect(session.store.query(queryId)).not.toBeNull()
            expect(session.store.canUndo()).toBe(true)

            const badRange = await run('excel_navigate', {
                workbookId: '7:OTHER', range: {row: 99, col: 0, rowCount: 1, colCount: 1}
            })
            expect(badRange.parsed).toEqual({status: 'rejected'})
            expect(state.current).toBe('7:DEMO')
            expect(state.routeDefCode).toBe('DEMO')
            expect(state.active).toEqual({sheetName: 'Sheet1', sheetIndex: 0})
            expect(state.navigateCalls).toEqual([])
            expect(state.rangeSelected).toBeNull()
            expect(state.writes).toBe(writesBeforeNavigate)
            expect(state.version).toBe(versionBeforeNavigate)
            expect(session.store.queryCount()).toBe(1)
            expect(session.store.canUndo()).toBe(true)

            const undo = await run('excel_history', {action: 'UNDO'})
            expect(undo.parsed.status).toBe('undone')
            expect(undo.parsed.appliedSteps).toBe(1)
        } finally {
            session.dispose()
        }
    })

    it('同 Workbook 导航 Range 验证失败时零切换原活动 sheet', async () => {
        const {host, state} = makeHost()
        const session = registerExcelAiTools(host)
        try {
            const result = await run('excel_navigate', {
                workbookId: '7:DEMO',
                sheetName: 'Sheet2',
                sheetIndex: 1,
                range: {row: 99, col: 0, rowCount: 1, colCount: 1}
            })
            expect(result.parsed).toEqual({status: 'rejected'})
            expect(state.active).toEqual({sheetName: 'Sheet1', sheetIndex: 0})
            expect(state.selectSheetCalls).toEqual([])
            expect(state.routeDefCode).toBe('DEMO')
            expect(state.rangeSelected).toBeNull()
            expect(state.writes).toBe(0)
        } finally {
            session.dispose()
        }
    })

    it('dispose 后旧 navigate 续体不再触碰宿主（预检挂起后迟到放行）', async () => {
        const {host, state} = makeHost()
        const session = registerExcelAiTools(host)
        try {
            let release: (value: boolean) => void = () => undefined
            let startedResolve: () => void = () => undefined
            const started = new Promise<void>((resolve) => {
                startedResolve = resolve
            })
            host.preflightNavigation = () => new Promise<boolean>((resolve) => {
                state.preflightCalls.push('7:OTHER')
                release = resolve
                startedResolve()
            })
            const pending = run('excel_navigate', {
                workbookId: '7:OTHER', sheetName: 'OtherSheet', sheetIndex: 0
            })
            await Promise.race([started, new Promise<void>((resolve) => setTimeout(resolve, 30))])
            session.dispose()
            release(true)
            const result = await pending
            expect(result.parsed).toEqual({status: 'rejected'})
            expect(state.navigateCalls).toEqual([])
            expect(state.selectSheetCalls).toEqual([])
            expect(state.rangeSelected).toBeNull()
            expect(state.writes).toBe(0)
            expect(state.current).toBe('7:DEMO')
            expect(state.routeDefCode).toBe('DEMO')
        } finally {
            session.dispose()
        }
    })

    it('离页取消时保持执行器注册仍可用，确定离页才 dispose', async () => {
        const {host} = makeHost()
        const session = registerExcelAiTools(host)
        try {
            let disposed = 0
            const dispose = (): void => {
                disposed += 1
                session.dispose()
            }
            const blocked = await leaveExcelEditor(
                {uploading: true, locked: false, dirty: false, busy: false, save: async () => true}, dispose)
            expect(blocked).toBe(false)
            expect(disposed).toBe(0)
            const afterUpload = await run('excel_navigate', {workbookId: '7:DEMO'})
            expect(afterUpload.execution.outcome).toBe('ok')

            const saveFailed = await leaveExcelEditor(
                {uploading: false, locked: false, dirty: true, busy: false, save: async () => false}, dispose)
            expect(saveFailed).toBe(false)
            expect(disposed).toBe(0)
            const afterSaveFail = await run('excel_find', {workbookId: '7:DEMO', searchString: 'a'})
            expect(afterSaveFail.parsed.status).toBe('completed')

            const left = await leaveExcelEditor(
                {uploading: false, locked: true, dirty: true, busy: false, save: async () => true}, dispose)
            expect(left).toBe(true)
            expect(disposed).toBe(1)
            const afterLeave = await run('excel_navigate', {workbookId: '7:DEMO'})
            expect(afterLeave.execution.outcome).toBe('failed')
        } finally {
            session.dispose()
        }
    })

    it('replace 后同 Workbook 导航（选区/切 sheet）不清空查询与历史，UNDO 成功', async () => {
        const {host, state} = makeHost()
        const session = registerExcelAiTools(host)
        try {
            const found = await run('excel_find', {workbookId: '7:DEMO', searchString: 'a'})
            expect(found.parsed.status).toBe('completed')
            const queryId = String(found.parsed.localQueryId)
            const replaced = await run('excel_replace', {workbookId: '7:DEMO', searchString: 'a', replacement: 'b'})
            expect(replaced.parsed.status).toBe('succeeded')
            expect(session.store.canUndo()).toBe(true)

            const navRange = await run('excel_navigate', {
                workbookId: '7:DEMO', range: {row: 0, col: 0, rowCount: 1, colCount: 1}
            })
            expect(navRange.parsed.status).toBe('succeeded')
            expect(state.navigateCalls).toEqual([])
            expect(state.routeDefCode).toBe('DEMO')
            expect(session.store.queryCount()).toBe(1)
            expect(session.store.query(queryId)).not.toBeNull()
            expect(session.store.canUndo()).toBe(true)
            const undoRange = await run('excel_history', {action: 'UNDO'})
            expect(undoRange.parsed.status).toBe('undone')
            expect(undoRange.parsed.appliedSteps).toBe(1)

            const replacedAgain = await run('excel_replace', {
                workbookId: '7:DEMO', searchString: 'a', replacement: 'c'
            })
            expect(replacedAgain.parsed.status).toBe('succeeded')
            const navSheet = await run('excel_navigate', {workbookId: '7:DEMO', sheetName: 'Sheet2', sheetIndex: 1})
            expect(navSheet.parsed.status).toBe('succeeded')
            expect(session.store.canUndo()).toBe(true)
            // 活动 sheet 变化使查询快照立即失效，历史保留
            expect(session.store.query(queryId)).toBeNull()
            const navBack = await run('excel_navigate', {workbookId: '7:DEMO', sheetName: 'Sheet1', sheetIndex: 0})
            expect(navBack.parsed.status).toBe('succeeded')
            const undoSheet = await run('excel_history', {action: 'UNDO'})
            expect(undoSheet.parsed.status).toBe('undone')
            expect(undoSheet.parsed.appliedSteps).toBe(1)
            expect(state.navigateCalls).toEqual([])
        } finally {
            session.dispose()
        }
    })

    it('跨 Workbook 仅 workbookId 首次导航正常返回新上下文', async () => {
        const {host, state} = makeHost()
        const session = registerExcelAiTools(host)
        try {
            const result = await run('excel_navigate', {workbookId: '7:OTHER'})
            expect(result.parsed).toEqual({
                status: 'succeeded',
                workbookId: '7:OTHER',
                workbookInstanceId: 'wb-2',
                loadGeneration: 2,
                activeSheet: {sheetName: 'OtherSheet', sheetIndex: 0}
            })
            expect(state.navigateCalls).toEqual(['OTHER'])
            expect(state.loadedWaits).toBe(1)
            expect(state.preflightCalls).toEqual([])
            expect(state.current).toBe('7:OTHER')
            expect(state.routeDefCode).toBe('OTHER')
            expect(state.writes).toBe(0)
        } finally {
            session.dispose()
        }
    })

    it('同 Workbook 辅助 sheet + Range 必须在 selectSheet 前预检拒绝，零副作用', async () => {
        const {host, state} = makeHost()
        const session = registerExcelAiTools(host)
        try {
            const found = await run('excel_find', {workbookId: '7:DEMO', searchString: 'a'})
            expect(found.parsed.status).toBe('completed')
            const before = state.preflightCalls.length
            const result = await run('excel_navigate', {
                workbookId: '7:DEMO',
                sheetName: '_Aux',
                sheetIndex: 2,
                range: {row: 0, col: 0, rowCount: 1, colCount: 1}
            })
            expect(result.parsed).toEqual({status: 'rejected'})
            expect(state.preflightCalls.length).toBe(before + 1)
            expect(state.selectSheetCalls).toEqual([])
            expect(state.navigateCalls).toEqual([])
            expect(state.active).toEqual({sheetName: 'Sheet1', sheetIndex: 0})
            expect(state.routeDefCode).toBe('DEMO')
            expect(state.rangeSelected).toBeNull()
            expect(state.writes).toBe(0)
            expect(session.store.queryCount()).toBe(1)
        } finally {
            session.dispose()
        }
    })

    it('显式辅助表无 Range 在切换前拒绝，同/跨 Workbook 零副作用并保留查询与历史', async () => {
        const {host, state} = makeHost()
        const session = registerExcelAiTools(host)
        try {
            const found = await run('excel_find', {workbookId: '7:DEMO', searchString: 'a'})
            expect(found.parsed.status).toBe('completed')
            const queryId = String(found.parsed.localQueryId)
            const replaced = await run('excel_replace', {workbookId: '7:DEMO', searchString: 'a', replacement: 'b'})
            expect(replaced.parsed.status).toBe('succeeded')
            const writesBefore = state.writes
            const versionBefore = state.version

            const same = await run('excel_navigate', {
                workbookId: '7:DEMO', sheetName: '_Aux', sheetIndex: 2
            })
            expect(same.parsed).toEqual({status: 'rejected'})
            expect(state.preflightCalls).toEqual(['7:DEMO'])
            expect(state.navigateCalls).toEqual([])
            expect(state.selectSheetCalls).toEqual([])
            expect(state.active).toEqual({sheetName: 'Sheet1', sheetIndex: 0})
            expect(state.rangeSelected).toBeNull()
            expect(state.writes).toBe(writesBefore)
            expect(state.version).toBe(versionBefore)
            expect(session.store.query(queryId)).not.toBeNull()
            expect(session.store.canUndo()).toBe(true)

            const cross = await run('excel_navigate', {
                workbookId: '7:OTHER', sheetName: '_OtherAux', sheetIndex: 1
            })
            expect(cross.parsed).toEqual({status: 'rejected'})
            expect(state.preflightCalls).toEqual(['7:DEMO', '7:OTHER'])
            expect(state.navigateCalls).toEqual([])
            expect(state.selectSheetCalls).toEqual([])
            expect(state.current).toBe('7:DEMO')
            expect(state.routeDefCode).toBe('DEMO')
            expect(state.instance).toBe('wb-1')
            expect(state.generation).toBe(1)
            expect(state.active).toEqual({sheetName: 'Sheet1', sheetIndex: 0})
            expect(state.rangeSelected).toBeNull()
            expect(state.writes).toBe(writesBefore)
            expect(state.version).toBe(versionBefore)
            expect(session.store.query(queryId)).not.toBeNull()
            expect(session.store.canUndo()).toBe(true)
        } finally {
            session.dispose()
        }
    })

    it('合法注册数据表导航成功：同 Workbook 保留历史，跨 Workbook 清理历史', async () => {
        const {host, state} = makeHost()
        const session = registerExcelAiTools(host)
        try {
            const found = await run('excel_find', {workbookId: '7:DEMO', searchString: 'a'})
            expect(found.parsed.status).toBe('completed')
            const queryId = String(found.parsed.localQueryId)
            const replaced = await run('excel_replace', {workbookId: '7:DEMO', searchString: 'a', replacement: 'b'})
            expect(replaced.parsed.status).toBe('succeeded')
            expect(session.store.canUndo()).toBe(true)

            const same = await run('excel_navigate', {
                workbookId: '7:DEMO', sheetName: 'Sheet2', sheetIndex: 1
            })
            expect(same.parsed.status).toBe('succeeded')
            expect(same.parsed.activeSheet).toEqual({sheetName: 'Sheet2', sheetIndex: 1})
            expect(state.active).toEqual({sheetName: 'Sheet2', sheetIndex: 1})
            expect(state.navigateCalls).toEqual([])
            expect(session.store.query(queryId)).toBeNull()
            expect(session.store.canUndo()).toBe(true)

            const cross = await run('excel_navigate', {
                workbookId: '7:OTHER', sheetName: 'OtherSheet', sheetIndex: 0
            })
            expect(cross.parsed.status).toBe('succeeded')
            expect(cross.parsed.activeSheet).toEqual({sheetName: 'OtherSheet', sheetIndex: 0})
            expect(state.navigateCalls).toEqual(['OTHER'])
            expect(state.current).toBe('7:OTHER')
            expect(state.active).toEqual({sheetName: 'OtherSheet', sheetIndex: 0})
            expect(session.store.canUndo()).toBe(false)
        } finally {
            session.dispose()
        }
    })

    it('selectSheet 返回成功但最终 active 与 hit 不一致时 rejected', async () => {
        const {host, state} = makeHost()
        const session = registerExcelAiTools(host)
        try {
            host.selectSheet = async (ref) => {
                state.selectSheetCalls.push(ref.sheetName)
                return true
            }
            const result = await run('excel_navigate', {
                workbookId: '7:DEMO', sheetName: 'Sheet2', sheetIndex: 1
            })
            expect(result.parsed).toEqual({status: 'rejected'})
            expect(state.selectSheetCalls).toEqual(['Sheet2'])
            expect(state.navigateCalls).toEqual([])
            expect(state.active).toEqual({sheetName: 'Sheet1', sheetIndex: 0})
            expect(state.rangeSelected).toBeNull()
            expect(state.writes).toBe(0)
        } finally {
            session.dispose()
        }
    })

    it('执行器层再次拒绝未注册 hit（即使预检误放行），selectSheet 前拒绝', async () => {
        const {host, state} = makeHost()
        const session = registerExcelAiTools(host)
        try {
            host.preflightNavigation = async (target) => {
                state.preflightCalls.push(target.workbookId)
                return true
            }
            const result = await run('excel_navigate', {
                workbookId: '7:DEMO', sheetName: '_Aux', sheetIndex: 2
            })
            expect(result.parsed).toEqual({status: 'rejected'})
            expect(state.preflightCalls).toEqual(['7:DEMO'])
            expect(state.selectSheetCalls).toEqual([])
            expect(state.navigateCalls).toEqual([])
            expect(state.active).toEqual({sheetName: 'Sheet1', sheetIndex: 0})
        } finally {
            session.dispose()
        }
    })

    it('未指定 sheet 的导航路径与既有 Range 校验不回归', async () => {
        const {host, state} = makeHost()
        const session = registerExcelAiTools(host)
        try {
            const unspecified = await run('excel_navigate', {workbookId: '7:DEMO'})
            expect(unspecified.parsed.status).toBe('succeeded')
            expect(state.selectSheetCalls).toEqual([])
            expect(state.rangeSelected).toBeNull()

            const validRange = await run('excel_navigate', {
                workbookId: '7:DEMO', range: {row: 0, col: 0, rowCount: 1, colCount: 1}
            })
            expect(validRange.parsed.status).toBe('succeeded')
            expect(state.rangeSelected).toEqual({row: 0, col: 0, rowCount: 1, colCount: 1})

            state.rangeSelected = null
            const badRange = await run('excel_navigate', {
                workbookId: '7:DEMO', range: {row: 99, col: 0, rowCount: 1, colCount: 1}
            })
            expect(badRange.parsed).toEqual({status: 'rejected'})
            expect(state.rangeSelected).toBeNull()
            expect(state.navigateCalls).toEqual([])
        } finally {
            session.dispose()
        }
    })

    it('真实仅一行数据时一行 Range 同/跨 Workbook 成功，两行 Range 均在切换前拒绝', async () => {
        const padded = (value: string): unknown[][] => {
            const rows: unknown[][] = [['name'], [value]]
            for (let index = 0; index < 200; index += 1) {
                rows.push([null])
            }
            return rows
        }
        const {host, state} = createRealWorksheetExcelHost([
            {
                workbookId: '7:DEMO',
                defCode: 'DEMO',
                name: '演示配置',
                sheets: [{name: 'Data', rows: padded('Alpha')}]
            },
            {
                workbookId: '7:OTHER',
                defCode: 'OTHER',
                name: '另一配置',
                sheets: [{name: 'Data', rows: padded('Beta')}]
            }
        ])
        const session = registerExcelAiTools(host)
        try {
            const crossTooBig = await run('excel_navigate', {
                workbookId: '7:OTHER', range: {row: 0, col: 0, rowCount: 2, colCount: 1}
            })
            expect(crossTooBig.parsed).toEqual({status: 'rejected'})
            expect(state.navigateCalls).toEqual([])
            expect(state.currentWorkbookId).toBe('7:DEMO')
            expect(state.rangeSelections).toEqual([])

            const sameTooBig = await run('excel_navigate', {
                workbookId: '7:DEMO', range: {row: 0, col: 0, rowCount: 2, colCount: 1}
            })
            expect(sameTooBig.parsed).toEqual({status: 'rejected'})
            expect(state.rangeSelections).toEqual([])
            expect(state.navigateCalls).toEqual([])

            const sameOk = await run('excel_navigate', {
                workbookId: '7:DEMO', range: {row: 0, col: 0, rowCount: 1, colCount: 1}
            })
            expect(sameOk.parsed.status).toBe('succeeded')
            expect(state.rangeSelections).toEqual([{row: 0, col: 0, rowCount: 1, colCount: 1}])

            const crossOk = await run('excel_navigate', {
                workbookId: '7:OTHER', range: {row: 0, col: 0, rowCount: 1, colCount: 1}
            })
            expect(crossOk.parsed.status).toBe('succeeded')
            expect(state.navigateCalls).toEqual(['OTHER'])
            expect(state.currentWorkbookId).toBe('7:OTHER')
            expect(state.rangeSelections).toEqual([
                {row: 0, col: 0, rowCount: 1, colCount: 1},
                {row: 0, col: 0, rowCount: 1, colCount: 1}
            ])
        } finally {
            session.dispose()
        }
    })

    it('Excel 工具已登记为 page:excel-editor 前端工具并按 READ/WRITE 标风险', async () => {
        const {FRONTEND_TOOLS} = await import('@/types/tools')
        const excel = FRONTEND_TOOLS.filter((tool) => tool.name.startsWith('excel_'))
        expect(excel.map((tool) => tool.name).sort()).toEqual([
            'excel_edit', 'excel_find', 'excel_history', 'excel_navigate', 'excel_replace', 'excel_state'
        ])
        for (const tool of excel) {
            expect(tool.scopePatterns).toEqual(['page:excel-editor'])
            expect(tool.channel).toBe('FRONTEND')
            expect(tool.riskLevel).toBe(tool.name === 'excel_replace'
                || tool.name === 'excel_edit' || tool.name === 'excel_history' ? 'WRITE' : 'READ')
        }
    })
})
