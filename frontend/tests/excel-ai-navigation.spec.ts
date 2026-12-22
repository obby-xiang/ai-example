import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { executeFrontendTool } from '@/utils/frontend-tools'
import { leaveExcelEditor, registerExcelAiTools, type ExcelAiHost } from '@/utils/excel-ai-tools'
import { useWorkspaceStore } from '@/stores/workspace'
import type { ActiveSheetRef, SheetTable } from '@/types/excel-ai'

vi.mock('@/router', () => ({
    default: { push: async () => undefined },
    ROUTE_NAMES: new Proxy({}, { get: (_target, key) => String(key) })
}))

const DEMO_TABLES: SheetTable[] = [
    {sheetName: 'Sheet1', sheetIndex: 0, headers: ['name'], rows: [['a']]},
    {sheetName: 'Sheet2', sheetIndex: 1, headers: ['name'], rows: [['b']]},
    {sheetName: '_Aux', sheetIndex: 2, headers: ['name'], rows: [['aux-secret']]}
]
const OTHER_TABLES: SheetTable[] = [
    {sheetName: 'OtherSheet', sheetIndex: 0, headers: ['name'], rows: [['c']]}
]

function cloneTables(tables: SheetTable[]): SheetTable[] {
    return tables.map((table) => ({
        ...table,
        headers: [...table.headers],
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
    const tablesOf = (workbookId = state.current): SheetTable[] =>
        workbookId === '7:DEMO' ? demoTables : otherTables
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
        tables: () => tablesOf(),
        activeDataTable: () => {
            const table = tablesOf().find((t) => t.sheetIndex === state.active.sheetIndex) ?? null
            return table && !table.sheetName.startsWith('_') ? table : null
        },
        preflightNavigation: async (target) => {
            state.preflightCalls.push(target.workbookId)
            const tables = target.workbookId === '7:DEMO' || target.workbookId === '7:OTHER'
                ? tablesOf(target.workbookId) : null
            if (!tables) {
                return false
            }
            const hasName = target.sheetName !== undefined && target.sheetName !== null
            const hasIndex = target.sheetIndex !== undefined && target.sheetIndex !== null
            const hit = (hasName || hasIndex)
                ? tables.find((table) => (!hasName || table.sheetName === target.sheetName)
                    && (!hasIndex || table.sheetIndex === target.sheetIndex)) ?? null
                : null
            if ((hasName || hasIndex) && !hit) {
                return false
            }
            if (target.range) {
                const rangeTable = hit ?? (target.workbookId === state.current
                    ? tables.find((table) => table.sheetIndex === state.active.sheetIndex) ?? null
                    : tables[0] ?? null)
                if (!rangeTable) {
                    return false
                }
                const dataSheet = tables.find((table) => !table.sheetName.startsWith('_')) ?? tables[0]
                if (!dataSheet || dataSheet.sheetName !== rangeTable.sheetName
                    || dataSheet.sheetIndex !== rangeTable.sheetIndex) {
                    return false
                }
                const maxCols = Math.max(rangeTable.headers.length,
                    ...rangeTable.rows.map((row) => row.length), 0)
                if (target.range.row + target.range.rowCount > rangeTable.rows.length
                    || target.range.col + target.range.colCount > maxCols) {
                    return false
                }
            }
            return true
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
            expect(session.store.query(queryId)).not.toBeNull()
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

    it('四个工具已登记为 page:excel-editor 前端工具并按 READ/WRITE 标风险', async () => {
        const {FRONTEND_TOOLS} = await import('@/types/tools')
        const excel = FRONTEND_TOOLS.filter((tool) => tool.name.startsWith('excel_'))
        expect(excel.map((tool) => tool.name).sort()).toEqual([
            'excel_find', 'excel_history', 'excel_navigate', 'excel_replace'
        ])
        for (const tool of excel) {
            expect(tool.scopePatterns).toEqual(['page:excel-editor'])
            expect(tool.channel).toBe('FRONTEND')
            expect(tool.riskLevel).toBe(tool.name === 'excel_replace' || tool.name === 'excel_history' ? 'WRITE' : 'READ')
        }
    })
})
