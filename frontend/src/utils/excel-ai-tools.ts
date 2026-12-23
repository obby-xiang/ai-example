/**
 * AI Excel 工具的浏览器侧执行器。
 *
 * <p>只在 excel-editor 页面注册；执行器属于页面代次，取消/超时/切换/卸载后旧续体不得落笔。
 * 匹配内容、坐标、数量、旧值与 before/after 只在本地处理，不进入模型结果或日志。
 * Range 读写全部按块读取，不做整表 rows/texts/formulas 物化，也不以整表 JSON.stringify 比较。
 */
import { registerFrontendToolExecutor, unregisterFrontendToolExecutor, type FrontendToolCall } from '@/utils/frontend-tools'
import type { UiEventLifetime } from '@/stores/workspace'
import type {
    ActiveSheetRef,
    ExcelFindConditions,
    ExcelRange,
    ExcelSpanRect,
    ExcelWorksheetCellKind,
    ExcelWorksheetCellUpdate,
    ExcelWorksheetRange,
    ExcelWorksheetRowsOutcome,
    ExcelWorksheetWriteOutcome,
    SheetCellUpdate,
    SheetWriteOutcome,
    TrustedHeaderMetadata,
    WorkbookContext,
    WorkbookRef,
    WorkbookStructure
} from '@/types/excel-ai'
import { runExcelState } from '@/utils/excel-state'
import { executeExcelEditHistoryPlans, runExcelEdit } from '@/utils/excel-edit'
import {
    EXCEL_FIND_PAGE_LIMIT_EXCEEDED,
    EXCEL_REPLACE_CELL_LIMIT_EXCEEDED,
    EXCEL_REPLACE_UPDATE_LIMIT_EXCEEDED,
    ExcelAiLocalStore,
    FIND_DEFAULT_PAGE_SIZE,
    FIND_MAX_PAGE_SIZE,
    REPLACE_MAX_PLAN_CELLS,
    type LocalEditPlan,
    type QueryIdentity,
    type QueryListener
} from '@/utils/excel-ai-plans'
import {
    findSheetStructure,
    rangeFitsStructure,
    registeredDataSheets
} from '@/utils/excel-data-sheets'
import {
    readRangeBlocks,
    scanFindPage,
    scanReplaceMatches,
    type RangeReadSource,
    type ScanSheet
} from '@/utils/excel-range-reader'
import { replaceSpreadValue } from '@/utils/excel-search'
import { logCaughtError } from '@/utils/log-caught-error'

export interface ExcelAiHost {
    workbooks(): WorkbookRef[]
    currentWorkbookId(): string | null
    workbookName(defCode: string): string
    workbookInstanceId(): string
    loadGeneration(): number
    contentVersion(): number
    activeSheet(): ActiveSheetRef | null
    /** 已挂载 SpreadJS 实例的当前结构事实源（仅结构、不含单元格内容）。 */
    structure(): WorkbookStructure | null
    /** 切换 Workbook（复用现有 switchTo，等待新 grid whenLoaded）。 */
    navigateToWorkbook(defCode: string): Promise<void>
    /**
     * 切换前的目标结构预检（已挂载实例或既有上传/模板获取链 + OOXML 结构-only 读取）：
     * 验证目标 sheet/Range 成立才允许调用 navigateToWorkbook；缺失则视为无法验证（失败关闭）。
     */
    preflightNavigation?(target: {
        workbookId: string
        sheetName?: string
        sheetIndex?: number
        range?: ExcelRange
    }): Promise<boolean>
    selectSheet(ref: ActiveSheetRef): Promise<boolean>
    selectRange(range: ExcelRange): boolean
    writeCells(updates: SheetCellUpdate[]): SheetWriteOutcome
    /** 读取已挂载 Workbook 某注册数据 sheet 的目标 Range（按块读取，原始值/显示文本/公式）。 */
    readRange(
        sheet: ActiveSheetRef,
        range: ExcelRange,
        target: 'VALUE' | 'TEXT' | 'FORMULA',
        dataRowCount?: number
    ): string[][] | null
    /** excel_state 可信表头元数据（来自模板/注册 sheet 结构元数据，不猜深度）。 */
    headerMetadata?(sheet: ActiveSheetRef): TrustedHeaderMetadata | null
    /** excel_state 表头块有界 getSpans(range, SheetArea.viewport) 结果。 */
    worksheetSpans?(sheet: ActiveSheetRef, range: ExcelWorksheetRange): ExcelSpanRect[] | null
    /** excel_state 当前活动真实 worksheet 的只读行列维度（含表头行）。 */
    worksheetDimensions?(sheet: ActiveSheetRef): {rowCount: number; colCount: number} | null
    /** excel_state 独立真实坐标只读 Range（包含表头，0 基），不复用含 row+1 的 readRange。 */
    readWorksheetRange?(
        sheet: ActiveSheetRef,
        range: ExcelWorksheetRange,
        target: 'VALUE' | 'TEXT' | 'FORMULA'
    ): string[][] | null
    /** excel_edit 有界只读单元格类型（仅 PAD/UPPER/LOWER 所需 Range）。 */
    worksheetCellKinds?(sheet: ActiveSheetRef, range: ExcelWorksheetRange): ExcelWorksheetCellKind[][] | null
    /** excel_edit 独立真实坐标写入（包含表头，0 基），不复用含 row+1 的 writeCells。 */
    writeWorksheetCells?(sheet: ActiveSheetRef,
                         updates: readonly ExcelWorksheetCellUpdate[]): ExcelWorksheetWriteOutcome | null
    /** excel_edit 插删数据行；真实行坐标在宿主适配器单一转换。 */
    applyWorksheetRows?(sheet: ActiveSheetRef, action: 'INSERT_ROWS' | 'DELETE_ROWS',
                        row: number, count: number): ExcelWorksheetRowsOutcome | null
    /** 直接投影 ExcelEditorView 现有只读/锁定/保存/加载/切换/上传状态；true = 禁止写入。 */
    writeGuard?(): boolean
}

export type FindPageOutcome = {ok: true} | {ok: false; code?: string}

export interface ExcelAiSession {
    store: ExcelAiLocalStore
    dispose(): void
    /** 按当前身份立即失效不匹配的查询快照。 */
    invalidateQueries(): void
    /** 清理本地查询与历史计划（手动切换/重载/上传回读/实例重建/换任务时调用）。 */
    clearState(): void
    showQueryPage(localQueryId: string, page: number, pageSize?: number): FindPageOutcome
    locateQueryMatch(localQueryId: string, matchIndex: number): Promise<boolean>
    subscribeQuery(listener: QueryListener): () => void
}

export function randomId(prefix: string): string {
    const cryptoApi = globalThis.crypto
    const token = cryptoApi && typeof cryptoApi.randomUUID === 'function'
        ? cryptoApi.randomUUID()
        : `${Date.now().toString(36)}-${Math.random().toString(36).slice(2)}`
    return `${prefix}-${token}`
}

const FIND_KEYS = new Set(['workbookId', 'sheetName', 'sheetIndex', 'range', 'searchString', 'matchCase',
    'wholeCell', 'useWildcard', 'searchTarget', 'searchOrder'])
const REPLACE_KEYS = new Set([...FIND_KEYS, 'replacement'])
const NAVIGATE_KEYS = new Set(['workbookId', 'sheetName', 'sheetIndex', 'range'])
const HISTORY_KEYS = new Set(['action', 'steps'])
const RANGE_KEYS = new Set(['row', 'col', 'rowCount', 'colCount'])

export function registerExcelAiTools(host: ExcelAiHost): ExcelAiSession {
    const store = new ExcelAiLocalStore()
    let active = true
    const isActive = (): boolean => active
    const executors: Record<string, (call: FrontendToolCall, lifetime?: UiEventLifetime) => Promise<unknown>> = {
        excel_navigate: (call, lifetime) => runNavigate(host, store, call.args, lifetime, isActive),
        excel_state: (call, lifetime) => runExcelState(host, call.args, lifetime, isActive),
        excel_edit: (call, lifetime) => runExcelEdit(host, store, call.args, lifetime, isActive),
        excel_find: (call, lifetime) => runFind(host, store, call.args, lifetime, isActive),
        excel_replace: (call, lifetime) => runReplace(host, store, call.args, lifetime, isActive),
        excel_history: (call, lifetime) => runHistory(host, store, call.args, lifetime, isActive)
    }
    for (const [name, executor] of Object.entries(executors)) {
        registerFrontendToolExecutor(name, (call, lifetime) => executor(call, lifetime) as never)
    }
    return {
        store,
        dispose(): void {
            active = false
            for (const name of Object.keys(executors)) {
                unregisterFrontendToolExecutor(name)
            }
            store.clear()
        },
        invalidateQueries(): void {
            invalidateQueriesForHost(host, store)
        },
        clearState(): void {
            store.clear()
        },
        showQueryPage(localQueryId: string, page: number, pageSize?: number): FindPageOutcome {
            return showQueryPageForHost(host, store, localQueryId, page, pageSize)
        },
        locateQueryMatch(localQueryId: string, matchIndex: number): Promise<boolean> {
            return locateQueryMatchForHost(host, store, localQueryId, matchIndex)
        },
        subscribeQuery(listener: QueryListener): () => void {
            return store.subscribeQuery(listener)
        }
    }
}

/**
 * 离页守卫：只有确定离页（返回 true）时才 dispose；取消/失败返回 false 时保持当前页注册与执行器可用。
 */
export async function leaveExcelEditor(state: {
    uploading: boolean
    locked: boolean
    dirty: boolean
    busy: boolean
    save: () => Promise<boolean>
}, dispose: () => void): Promise<boolean> {
    if (state.uploading) {
        return false
    }
    if (state.locked || !state.dirty) {
        dispose()
        return true
    }
    if (state.busy) {
        return false
    }
    const saved = await state.save()
    if (saved) {
        dispose()
    }
    return saved
}

function alive(lifetime?: UiEventLifetime, isActive: () => boolean = () => true): boolean {
    return !(lifetime && lifetime.abandoned) && isActive()
}

function resultText(value: Record<string, unknown>): string {
    return JSON.stringify(value)
}

function isObject(value: unknown): value is Record<string, unknown> {
    return value !== null && typeof value === 'object' && !Array.isArray(value)
}

function hasOnlyKeys(args: Record<string, unknown>, allowed: Set<string>): boolean {
    return Object.keys(args).every((key) => allowed.has(key))
}

function asRange(value: unknown): ExcelRange | null {
    if (!isObject(value)) {
        return null
    }
    const keys = Object.keys(value)
    if (keys.some((key) => !RANGE_KEYS.has(key)) || keys.length !== 4) {
        return null
    }
    const {row, col, rowCount, colCount} = value
    if (![row, col, rowCount, colCount].every((item) => typeof item === 'number' && Number.isInteger(item))) {
        return null
    }
    if ((row as number) < 0 || (col as number) < 0 || (rowCount as number) < 1 || (colCount as number) < 1) {
        return null
    }
    return {row: row as number, col: col as number, rowCount: rowCount as number, colCount: colCount as number}
}

function requireText(value: unknown): string | null {
    return typeof value === 'string' && value.trim() !== '' ? value : null
}

function optionalBoolean(value: unknown): boolean | null {
    if (value === undefined || value === null) {
        return false
    }
    return typeof value === 'boolean' ? value : null
}

function parseFindConditions(args: Record<string, unknown>, allowReplacement: boolean): ExcelFindConditions | null {
    if (!hasOnlyKeys(args, allowReplacement ? REPLACE_KEYS : FIND_KEYS)) {
        return null
    }
    const workbookId = requireText(args.workbookId)
    const searchString = requireText(args.searchString)
    if (!workbookId || !searchString) {
        return null
    }
    const hasSheetName = args.sheetName !== undefined && args.sheetName !== null
    const hasSheetIndex = args.sheetIndex !== undefined && args.sheetIndex !== null
    if (hasSheetName !== hasSheetIndex) {
        return null
    }
    if (hasSheetName && (typeof args.sheetName !== 'string' || (args.sheetName as string).trim() === '')) {
        return null
    }
    if (hasSheetIndex && (typeof args.sheetIndex !== 'number' || !Number.isInteger(args.sheetIndex) || args.sheetIndex < 0)) {
        return null
    }
    let range: ExcelRange | undefined
    if (args.range !== undefined && args.range !== null) {
        const parsed = asRange(args.range)
        if (!parsed) {
            return null
        }
        range = parsed
    }
    const matchCase = optionalBoolean(args.matchCase)
    const wholeCell = optionalBoolean(args.wholeCell)
    const useWildcard = optionalBoolean(args.useWildcard)
    if (matchCase === null || wholeCell === null || useWildcard === null) {
        return null
    }
    const searchTarget = args.searchTarget === undefined || args.searchTarget === null ? 'VALUE' : args.searchTarget
    if (searchTarget !== 'VALUE' && searchTarget !== 'TEXT' && searchTarget !== 'FORMULA') {
        return null
    }
    const searchOrder = args.searchOrder === undefined || args.searchOrder === null ? 'ROW' : args.searchOrder
    if (searchOrder !== 'ROW' && searchOrder !== 'COLUMN') {
        return null
    }
    return {
        workbookId,
        sheetName: hasSheetName ? args.sheetName as string : undefined,
        sheetIndex: hasSheetIndex ? args.sheetIndex as number : undefined,
        range,
        searchString,
        matchCase,
        wholeCell,
        useWildcard,
        searchTarget: searchTarget as ExcelFindConditions['searchTarget'],
        searchOrder: searchOrder as ExcelFindConditions['searchOrder']
    }
}

interface DynamicIdentity {
    workbookId: string
    workbookInstanceId: string
    loadGeneration: number
    contentVersion: number
    activeSheet?: ActiveSheetRef
}

function currentIdentity(host: ExcelAiHost, workbookId: string): DynamicIdentity {
    const active = host.activeSheet()
    return {
        workbookId,
        workbookInstanceId: host.workbookInstanceId(),
        loadGeneration: host.loadGeneration(),
        contentVersion: host.contentVersion(),
        activeSheet: active ?? undefined
    }
}

function sameDynamicIdentity(a: DynamicIdentity, b: DynamicIdentity): boolean {
    return a.workbookId === b.workbookId
        && a.workbookInstanceId === b.workbookInstanceId
        && a.loadGeneration === b.loadGeneration
        && a.contentVersion === b.contentVersion
        && (a.activeSheet?.sheetName ?? null) === (b.activeSheet?.sheetName ?? null)
        && (a.activeSheet?.sheetIndex ?? -1) === (b.activeSheet?.sheetIndex ?? -1)
}

function invalidateQueriesForHost(host: ExcelAiHost, store: ExcelAiLocalStore): void {
    const workbookId = host.currentWorkbookId()
    const active = host.activeSheet()
    if (!workbookId || !active) {
        store.clearQueries()
        return
    }
    const identity: QueryIdentity = {
        ...currentIdentity(host, workbookId),
        activeSheet: active
    }
    store.invalidateQueries(identity)
}

function scanSheetOf(sheet: {sheetName: string; sheetIndex: number; dataRowCount: number; colCount: number}): ScanSheet {
    return {
        sheetName: sheet.sheetName,
        sheetIndex: sheet.sheetIndex,
        dataRowCount: sheet.dataRowCount,
        colCount: sheet.colCount
    }
}

interface FindContext {
    targets: ScanSheet[]
    querySheet?: ActiveSheetRef
}

function resolveFindContext(host: ExcelAiHost, conditions: ExcelFindConditions): FindContext | null {
    const structure = host.structure()
    if (!structure) {
        return null
    }
    const hasSheet = (conditions.sheetName !== undefined && conditions.sheetName !== null)
        || (conditions.sheetIndex !== undefined && conditions.sheetIndex !== null)
    if (hasSheet) {
        const hit = findSheetStructure(structure, conditions)
        if (!hit || !hit.registered) {
            return null
        }
        if (conditions.range && !rangeFitsStructure(hit, conditions.range)) {
            return null
        }
        return {
            targets: [scanSheetOf(hit)],
            querySheet: {sheetName: hit.sheetName, sheetIndex: hit.sheetIndex}
        }
    }
    if (conditions.range) {
        const active = host.activeSheet()
        if (!active) {
            return null
        }
        const hit = findSheetStructure(structure, active)
        if (!hit || !hit.registered || !rangeFitsStructure(hit, conditions.range)) {
            return null
        }
        return {targets: [scanSheetOf(hit)]}
    }
    const targets = registeredDataSheets(structure).map(scanSheetOf)
    if (targets.length === 0) {
        return null
    }
    return {targets}
}

function showQueryPageForHost(
    host: ExcelAiHost,
    store: ExcelAiLocalStore,
    localQueryId: string,
    page: number,
    pageSize?: number
): FindPageOutcome {
    const snapshot = store.query(localQueryId)
    if (!snapshot) {
        return {ok: false}
    }
    const effectiveSize = pageSize === undefined ? snapshot.pageSize : pageSize
    if (!Number.isInteger(effectiveSize) || effectiveSize < 1 || effectiveSize > FIND_MAX_PAGE_SIZE) {
        return {ok: false, code: EXCEL_FIND_PAGE_LIMIT_EXCEEDED}
    }
    if (!Number.isInteger(page) || page < 1) {
        return {ok: false}
    }
    invalidateQueriesForHost(host, store)
    if (!store.query(localQueryId)) {
        return {ok: false}
    }
    const context = resolveFindContext(host, snapshot.conditions)
    if (!context) {
        return {ok: false}
    }
    const result = scanFindPage(host as RangeReadSource, context.targets, snapshot.conditions, page, effectiveSize)
    if (!result) {
        return {ok: false}
    }
    store.updateQueryPage(localQueryId, page, effectiveSize, result.totalMatches, result.matches, result.cursor)
    return {ok: true}
}

async function locateQueryMatchForHost(
    host: ExcelAiHost,
    store: ExcelAiLocalStore,
    localQueryId: string,
    matchIndex: number
): Promise<boolean> {
    const snapshot = store.query(localQueryId)
    if (!snapshot) {
        return false
    }
    const hit = snapshot.matches[matchIndex]
    if (!hit) {
        return false
    }
    const active = host.activeSheet()
    if (!active || active.sheetName !== hit.sheetName || active.sheetIndex !== hit.sheetIndex) {
        const selected = await host.selectSheet({sheetName: hit.sheetName, sheetIndex: hit.sheetIndex})
        if (!selected) {
            return false
        }
        invalidateQueriesForHost(host, store)
    }
    return host.selectRange({row: hit.row, col: hit.col, rowCount: 1, colCount: 1})
}

async function runNavigate(host: ExcelAiHost, store: ExcelAiLocalStore, args: Record<string, unknown>,
                           lifetime?: UiEventLifetime, isActive: () => boolean = () => true): Promise<string> {
    if (!alive(lifetime, isActive) || !hasOnlyKeys(args, NAVIGATE_KEYS)) {
        return resultText({status: 'rejected'})
    }
    const workbookId = requireText(args.workbookId)
    if (!workbookId || !host.workbooks().some((item) => item.workbookId === workbookId)) {
        return resultText({status: 'rejected'})
    }
    const hasSheetName = args.sheetName !== undefined && args.sheetName !== null
    const hasSheetIndex = args.sheetIndex !== undefined && args.sheetIndex !== null
    if (hasSheetName && (typeof args.sheetName !== 'string' || (args.sheetName as string).trim() === '')) {
        return resultText({status: 'rejected'})
    }
    if (hasSheetIndex && (typeof args.sheetIndex !== 'number' || !Number.isInteger(args.sheetIndex) || args.sheetIndex < 0)) {
        return resultText({status: 'rejected'})
    }
    let range: ExcelRange | undefined
    if (args.range !== undefined && args.range !== null) {
        const parsed = asRange(args.range)
        if (!parsed) {
            return resultText({status: 'rejected'})
        }
        range = parsed
    }
    const target = host.workbooks().find((item) => item.workbookId === workbookId)
    if (!target) {
        return resultText({status: 'rejected'})
    }
    const switched = host.currentWorkbookId() !== workbookId
    const needsTargetStructure = hasSheetName || hasSheetIndex || range !== undefined
    // 先验证目标再提交导航（同 Workbook 与跨 Workbook 均适用）：未验证成功时不得调用
    // navigateToWorkbook/selectSheet，不触碰视图/路由/store；辅助 sheet + Range 在预检即拒绝
    if (needsTargetStructure) {
        if (!host.preflightNavigation) {
            return resultText({status: 'rejected'})
        }
        let valid = false
        try {
            valid = await host.preflightNavigation({
                workbookId,
                sheetName: hasSheetName ? args.sheetName as string : undefined,
                sheetIndex: hasSheetIndex ? args.sheetIndex as number : undefined,
                range
            })
        } catch (error) {
            logCaughtError(error, 'utils/excel-ai-tools.ts:preflightNavigation')
            valid = false
        }
        if (!valid || !alive(lifetime, isActive)) {
            return resultText({status: 'rejected'})
        }
    }
    if (switched) {
        if (!alive(lifetime, isActive)) {
            return resultText({status: 'rejected'})
        }
        try {
            await host.navigateToWorkbook(target.defCode)
        } catch (error) {
            logCaughtError(error, 'utils/excel-ai-tools.ts:navigateToWorkbook')
            return resultText({status: 'rejected'})
        }
        if (!alive(lifetime, isActive) || host.currentWorkbookId() !== workbookId) {
            return resultText({status: 'rejected'})
        }
    }
    const structure = host.structure()
    if (!structure) {
        return resultText({status: 'rejected'})
    }
    const hasSheet = hasSheetName || hasSheetIndex
    const hit = hasSheet
        ? findSheetStructure(structure, {
            sheetName: hasSheetName ? args.sheetName as string : undefined,
            sheetIndex: hasSheetIndex ? args.sheetIndex as number : undefined
        })
        : null
    if (hasSheet && (!hit || !hit.registered)) {
        return resultText({status: 'rejected'})
    }
    if (range) {
        const active = host.activeSheet()
        const rangeSheet = hit ?? (active ? findSheetStructure(structure, active) : null)
        if (!rangeSheet || !rangeSheet.registered || !rangeFitsStructure(rangeSheet, range)) {
            return resultText({status: 'rejected'})
        }
    }
    if (hit) {
        if (!alive(lifetime, isActive)) {
            return resultText({status: 'rejected'})
        }
        const selected = await host.selectSheet({sheetName: hit.sheetName, sheetIndex: hit.sheetIndex})
        if (!selected || !alive(lifetime, isActive)) {
            return resultText({status: 'rejected'})
        }
        const activeAfterSelect = host.activeSheet()
        if (!activeAfterSelect
            || activeAfterSelect.sheetName !== hit.sheetName
            || activeAfterSelect.sheetIndex !== hit.sheetIndex) {
            return resultText({status: 'rejected'})
        }
        invalidateQueriesForHost(host, store)
    }
    if (range) {
        if (!alive(lifetime, isActive)) {
            return resultText({status: 'rejected'})
        }
        const active = host.activeSheet()
        const activeEntry = active ? findSheetStructure(structure, active) : null
        if (!activeEntry || !activeEntry.registered || !rangeFitsStructure(activeEntry, range)
            || !host.selectRange(range) || !alive(lifetime, isActive)) {
            return resultText({status: 'rejected'})
        }
    }
    const active = host.activeSheet()
    if (!active || !alive(lifetime, isActive)) {
        return resultText({status: 'rejected'})
    }
    // 仅跨 Workbook 切换且验证/定位全部成功后，才清理旧 Workbook 的本地查询/历史资格；
    // 同 Workbook 导航（选区或切 sheet）保留撤销历史（查询按活动 sheet 变化即时失效）。
    if (switched) {
        store.clear()
    }
    const context: WorkbookContext = {
        workbookId,
        workbookInstanceId: host.workbookInstanceId(),
        loadGeneration: host.loadGeneration(),
        activeSheet: active
    }
    return resultText({status: 'succeeded', ...context})
}

async function runFind(host: ExcelAiHost, store: ExcelAiLocalStore, args: Record<string, unknown>,
                       lifetime?: UiEventLifetime, isActive: () => boolean = () => true): Promise<string> {
    if (!alive(lifetime, isActive)) {
        return resultText({status: 'stale'})
    }
    const conditions = parseFindConditions(args, false)
    if (!conditions) {
        return resultText({status: 'rejected'})
    }
    if (conditions.workbookId !== host.currentWorkbookId()) {
        return resultText({status: 'rejected'})
    }
    const context = resolveFindContext(host, conditions)
    if (!context) {
        return resultText({status: 'rejected'})
    }
    const scan = scanFindPage(host as RangeReadSource, context.targets, conditions, 1, FIND_DEFAULT_PAGE_SIZE)
    if (!scan) {
        return resultText({status: 'rejected'})
    }
    if (!alive(lifetime, isActive)) {
        return resultText({status: 'stale'})
    }
    const identity = currentIdentity(host, conditions.workbookId)
    const snapshot = store.addQuery({
        ...identity,
        querySheet: context.querySheet,
        range: conditions.range,
        conditions,
        page: 1,
        pageSize: FIND_DEFAULT_PAGE_SIZE,
        totalMatches: scan.totalMatches,
        matches: scan.matches,
        cursor: scan.cursor
    })
    return resultText({status: 'completed', localQueryId: snapshot.localQueryId})
}

function activeDataEntry(host: ExcelAiHost): {
    sheet: ActiveSheetRef
    entry: {sheetName: string; sheetIndex: number; dataRowCount: number; colCount: number; registered: boolean}
} | null {
    const structure = host.structure()
    const active = host.activeSheet()
    if (!structure || !active) {
        return null
    }
    const entry = findSheetStructure(structure, active)
    if (!entry || !entry.registered) {
        return null
    }
    return {sheet: {sheetName: entry.sheetName, sheetIndex: entry.sheetIndex}, entry}
}

interface BuiltPlan {
    updates: SheetCellUpdate[]
    before: string[][]
    after: string[][]
    planRange: ExcelRange
}

interface PlanBuildOutcome {
    plan?: BuiltPlan
    code?: string
}

function buildReplacePlan(
    host: ExcelAiHost,
    sheetEntry: {sheetName: string; sheetIndex: number; dataRowCount: number; colCount: number},
    range: ExcelRange,
    conditions: ExcelFindConditions,
    replacement: string
): PlanBuildOutcome {
    const scanSheet = scanSheetOf(sheetEntry)
    const scan = scanReplaceMatches(host as RangeReadSource, scanSheet, range, conditions)
    if (!scan) {
        return {}
    }
    if (scan.exceeded) {
        return {code: EXCEL_REPLACE_UPDATE_LIMIT_EXCEEDED}
    }
    if (scan.formulaConflict || scan.matches.length === 0) {
        return {}
    }
    const rows = scan.matches.map((match) => match.row)
    const cols = scan.matches.map((match) => match.col)
    const minRow = Math.min(...rows)
    const maxRow = Math.max(...rows)
    const minCol = Math.min(...cols)
    const maxCol = Math.max(...cols)
    const planRange: ExcelRange = {
        row: minRow,
        col: minCol,
        rowCount: maxRow - minRow + 1,
        colCount: maxCol - minCol + 1
    }
    if (planRange.rowCount * planRange.colCount > REPLACE_MAX_PLAN_CELLS) {
        return {code: EXCEL_REPLACE_CELL_LIMIT_EXCEEDED}
    }
    const before = readRangeBlocks(host as RangeReadSource, scanSheet, planRange, 'VALUE')
    if (!before) {
        return {}
    }
    const after = before.map((row) => [...row])
    const updates: SheetCellUpdate[] = []
    for (const match of scan.matches) {
        const relRow = match.row - minRow
        const relCol = match.col - minCol
        const beforeValue = before[relRow]?.[relCol] ?? ''
        const next = replaceSpreadValue(beforeValue, conditions.searchString, replacement, {
            matchCase: conditions.matchCase === true,
            wholeCell: conditions.wholeCell === true,
            useWildcard: conditions.useWildcard === true
        })
        if (next.startsWith('=')) {
            return {}
        }
        updates.push({row: match.row, col: match.col, value: next})
        after[relRow][relCol] = next
    }
    // 替换前后逐记录非空：只按匹配行读取整行（分块），不复制整表。
    const matchedRows = [...new Set(scan.matches.map((match) => match.row))].sort((a, b) => a - b)
    const rowValues = new Map<number, string[]>()
    let index = 0
    while (index < matchedRows.length) {
        let end = index
        while (end + 1 < matchedRows.length && matchedRows[end + 1] === matchedRows[end] + 1) {
            end += 1
        }
        const spanStart = matchedRows[index]
        const spanEnd = matchedRows[end]
        const span = readRangeBlocks(host as RangeReadSource, scanSheet, {
            row: spanStart, col: 0, rowCount: spanEnd - spanStart + 1, colCount: sheetEntry.colCount
        }, 'VALUE')
        if (!span) {
            return {}
        }
        for (let rowOffset = 0; rowOffset <= spanEnd - spanStart; rowOffset += 1) {
            rowValues.set(spanStart + rowOffset, span[rowOffset])
        }
        index = end + 1
    }
    const updatesByRow = new Map<number, Map<number, string>>()
    for (const update of updates) {
        const bucket = updatesByRow.get(update.row) ?? new Map<number, string>()
        bucket.set(update.col, String(update.value))
        updatesByRow.set(update.row, bucket)
    }
    for (const row of matchedRows) {
        const merged = [...(rowValues.get(row) ?? [])]
        for (const [col, value] of updatesByRow.get(row) ?? []) {
            merged[col] = value
        }
        if (merged.every((value) => value === '')) {
            return {}
        }
    }
    return {plan: {updates, before, after, planRange}}
}

function applyActualAfter(
    built: {before: string[][]; planRange: ExcelRange},
    applied: readonly SheetCellUpdate[]
): string[][] {
    const after = built.before.map((row) => [...row])
    for (const update of applied) {
        const r = update.row - built.planRange.row
        const c = update.col - built.planRange.col
        if (r >= 0 && r < after.length && c >= 0 && c < (after[r]?.length ?? 0)) {
            after[r][c] = String(update.value)
        }
    }
    return after
}

function matricesEqual(a: string[][] | null, b: string[][]): boolean {
    if (!a || a.length !== b.length) {
        return false
    }
    for (let r = 0; r < b.length; r += 1) {
        if (!a[r] || a[r].length !== b[r].length) {
            return false
        }
        for (let c = 0; c < b[r].length; c += 1) {
            if (a[r][c] !== b[r][c]) {
                return false
            }
        }
    }
    return true
}

async function runReplace(host: ExcelAiHost, store: ExcelAiLocalStore, args: Record<string, unknown>,
                          lifetime?: UiEventLifetime, isActive: () => boolean = () => true): Promise<string> {
    if (!alive(lifetime, isActive)) {
        return resultText({status: 'stale'})
    }
    const conditions = parseFindConditions(args, true)
    if (!conditions || typeof args.replacement !== 'string') {
        return resultText({status: 'rejected'})
    }
    const replacement = args.replacement
    if (conditions.workbookId !== host.currentWorkbookId()) {
        return resultText({status: 'rejected'})
    }
    const active = activeDataEntry(host)
    if (!active) {
        return resultText({status: 'rejected'})
    }
    if (conditions.sheetName !== undefined
        && (conditions.sheetName !== active.entry.sheetName || conditions.sheetIndex !== active.entry.sheetIndex)) {
        return resultText({status: 'rejected'})
    }
    const effective: ExcelRange = conditions.range ?? {
        row: 0, col: 0, rowCount: active.entry.dataRowCount, colCount: active.entry.colCount
    }
    if (effective.rowCount * effective.colCount > REPLACE_MAX_PLAN_CELLS) {
        return resultText({status: 'rejected', code: EXCEL_REPLACE_CELL_LIMIT_EXCEEDED})
    }
    if (!rangeFitsStructure(active.entry, effective)) {
        return resultText({status: 'rejected'})
    }
    if (replacement.startsWith('=')) {
        return resultText({status: 'rejected'})
    }
    const identity = currentIdentity(host, conditions.workbookId)
    if (!alive(lifetime, isActive)) {
        return resultText({status: 'rejected'})
    }
    const built = buildReplacePlan(host, active.entry, effective, conditions, replacement)
    if (built.code) {
        return resultText({status: 'rejected', code: built.code})
    }
    if (!built.plan) {
        return resultText({status: 'rejected'})
    }
    const plan = built.plan
    if (!alive(lifetime, isActive)) {
        return resultText({status: 'stale'})
    }
    const currentBeforeWrite = activeDataEntry(host)
    const identityNow = currentIdentity(host, conditions.workbookId)
    if (!currentBeforeWrite || currentBeforeWrite.entry.sheetName !== active.sheet.sheetName
        || currentBeforeWrite.entry.sheetIndex !== active.sheet.sheetIndex
        || !sameDynamicIdentity(identity, identityNow)) {
        return resultText({status: 'stale'})
    }
    const currentScanSheet = scanSheetOf(currentBeforeWrite.entry)
    const liveBefore = readRangeBlocks(host as RangeReadSource, currentScanSheet, plan.planRange, 'VALUE')
    if (!matricesEqual(liveBefore, plan.before)) {
        return resultText({status: 'stale'})
    }
    if (!alive(lifetime, isActive)) {
        return resultText({status: 'rejected'})
    }
    if (host.writeGuard && host.writeGuard()) {
        return resultText({status: 'rejected'})
    }
    const reserve = store.reserveHistoryCapacity(plan.planRange.rowCount * plan.planRange.colCount)
    if (!reserve.ok) {
        return resultText({status: 'rejected', code: reserve.code})
    }
    const outcome = host.writeCells(plan.updates)
    const appliedCount = outcome.applied.length
    const contentVersion = host.contentVersion()
    if (appliedCount === 0) {
        return resultText({status: 'rejected'})
    }
    const planIdentity = {
        workbookId: identity.workbookId,
        workbookInstanceId: identity.workbookInstanceId,
        loadGeneration: identity.loadGeneration,
        sheetName: active.sheet.sheetName,
        sheetIndex: active.sheet.sheetIndex,
        range: plan.planRange,
        before: plan.before,
        beforeContentVersion: identity.contentVersion,
        afterContentVersion: contentVersion
    }
    if (outcome.error !== undefined || appliedCount < plan.updates.length) {
        const actualAfter = applyActualAfter(plan, outcome.applied)
        const partial = store.addPlan({...planIdentity, after: actualAfter, status: 'partially_applied'})
        return resultText({status: 'partially_applied', planId: partial.planId, contentVersion})
    }
    const tableAfter = readRangeBlocks(host as RangeReadSource, currentScanSheet, plan.planRange, 'VALUE')
    if (!matricesEqual(tableAfter, plan.after)) {
        const actualAfter = tableAfter ?? applyActualAfter(plan, outcome.applied)
        const partial = store.addPlan({...planIdentity, after: actualAfter, status: 'partially_applied'})
        return resultText({status: 'partially_applied', planId: partial.planId, contentVersion})
    }
    const saved = store.addPlan({...planIdentity, after: plan.after, status: 'applied'})
    return resultText({status: 'succeeded', planId: saved.planId, contentVersion})
}

function planCellKey(sheetIndex: number, row: number, col: number): string {
    return `${sheetIndex}:${row}:${col}`
}

type ReplaceHistoryOutcome = 'done' | 'partial' | 'rejected' | 'stale'

async function executeReplaceHistoryPlan(
    host: ExcelAiHost,
    store: ExcelAiLocalStore,
    plan: LocalEditPlan,
    action: 'UNDO' | 'REDO',
    aliveFn: () => boolean
): Promise<ReplaceHistoryOutcome> {
    if (!aliveFn()) {
        return 'stale'
    }
    if (host.writeGuard && host.writeGuard()) {
        return 'rejected'
    }
    const activeData = activeDataEntry(host)
    if (!activeData || activeData.sheet.sheetName !== plan.sheetName
        || activeData.sheet.sheetIndex !== plan.sheetIndex) {
        return 'rejected'
    }
    const activeScanSheet = scanSheetOf(activeData.entry)
    const source = action === 'UNDO' ? plan.after : plan.before
    const target = action === 'UNDO' ? plan.before : plan.after
    const live = readRangeBlocks(host as RangeReadSource, activeScanSheet, plan.range, 'VALUE')
    if (!live || !matricesEqual(live, source)) {
        return 'rejected'
    }
    const updates: SheetCellUpdate[] = []
    source.forEach((row, r) => row.forEach((value, c) => {
        if (target[r]?.[c] !== value) {
            updates.push({row: plan.range.row + r, col: plan.range.col + c, value: target[r]?.[c] ?? ''})
        }
    }))
    if (updates.length > 0) {
        const outcome = host.writeCells(updates)
        const table = readRangeBlocks(host as RangeReadSource, activeScanSheet, plan.range, 'VALUE')
        const verified = outcome.applied.length === updates.length && outcome.error === undefined
            && matricesEqual(table, target)
        if (!verified) {
            const wrote = outcome.applied.length > 0
                || (table !== null && !matricesEqual(table, source))
            return wrote ? 'partial' : 'rejected'
        }
    }
    const afterVersion = host.contentVersion()
    if (action === 'UNDO') {
        store.markUndone(plan.planId)
        plan.beforeContentVersion = afterVersion
        const next = store.peekUndo()
        if (next) {
            next.afterContentVersion = afterVersion
        }
    } else {
        store.markRedone(plan.planId)
        plan.afterContentVersion = afterVersion
        const next = store.peekRedo()
        if (next) {
            next.beforeContentVersion = afterVersion
        }
    }
    return 'done'
}

function overlayCellValue(
    overlay: Map<string, string>,
    sheetIndex: number,
    row: number,
    col: number,
    live: string[][],
    range: ExcelRange
): string {
    const key = planCellKey(sheetIndex, row, col)
    const overlaid = overlay.get(key)
    if (overlaid !== undefined) {
        return overlaid
    }
    return live[row - range.row]?.[col - range.col] ?? ''
}

async function runHistory(host: ExcelAiHost, store: ExcelAiLocalStore, args: Record<string, unknown>,
                          lifetime?: UiEventLifetime, isActive: () => boolean = () => true): Promise<string> {
    const currentVersion = host.contentVersion()
    const base = (status: string, appliedSteps: number) => resultText({
        status,
        appliedSteps,
        contentVersion: host.contentVersion(),
        canUndo: store.canUndo(),
        canRedo: store.canRedo()
    })
    if (!alive(lifetime, isActive)) {
        return base('stale', 0)
    }
    if (!hasOnlyKeys(args, HISTORY_KEYS)) {
        return base('rejected', 0)
    }
    const action = args.action
    const rawSteps = args.steps === undefined || args.steps === null ? 1 : args.steps
    if ((action !== 'UNDO' && action !== 'REDO') || typeof rawSteps !== 'number'
        || !Number.isInteger(rawSteps) || rawSteps < 1) {
        return base('rejected', 0)
    }
    const steps = rawSteps
    const ids = action === 'UNDO' ? store.undoPlanIds(steps) : store.redoPlanIds(steps)
    if (ids.length !== steps) {
        return base('rejected', 0)
    }
    const plans = ids.map((id) => store.plan(id)).filter((plan): plan is NonNullable<typeof plan> => plan !== null)
    if (plans.length !== steps) {
        return base('rejected', 0)
    }
    const activeData = activeDataEntry(host)
    const identity = host.currentWorkbookId() === null
        ? null
        : currentIdentity(host, host.currentWorkbookId() as string)
    if (!activeData || !identity) {
        return base('rejected', 0)
    }
    const active = activeData.sheet
    const activeEntry = activeData.entry
    const activeScanSheet = scanSheetOf(activeEntry)
    const aligned = plans.every((plan) =>
        plan.workbookId === identity.workbookId
        && plan.workbookInstanceId === identity.workbookInstanceId
        && plan.loadGeneration === identity.loadGeneration
        && plan.sheetName === active.sheetName && plan.sheetIndex === active.sheetIndex
        && plan.sheetName === activeEntry.sheetName && plan.sheetIndex === activeEntry.sheetIndex
        && (plan.planKind === 'edit' || rangeFitsStructure(activeEntry, plan.range)))
    if (!aligned) {
        return base('rejected', 0)
    }
    const versionChainOk = action === 'UNDO'
        ? plans[0].afterContentVersion === currentVersion
            && plans.every((plan, index) => index === 0
                || plan.afterContentVersion === plans[index - 1].beforeContentVersion)
        : plans[0].beforeContentVersion === currentVersion
            && plans.every((plan, index) => index === 0
                || plan.beforeContentVersion === plans[index - 1].afterContentVersion)
    if (!versionChainOk) {
        return base('rejected', 0)
    }
    if (plans.some((plan) => plan.planKind === 'edit')) {
        if (plans.every((plan) => plan.planKind === 'edit')) {
            const outcome = await executeExcelEditHistoryPlans(host, store, action, plans,
                () => alive(lifetime, isActive))
            return resultText({
                status: outcome.status,
                appliedSteps: outcome.appliedSteps,
                contentVersion: host.contentVersion(),
                canUndo: store.canUndo(),
                canRedo: store.canRedo()
            })
        }
        let mixedApplied = 0
        const mixedResult = (status: string): string => resultText({
            status,
            appliedSteps: mixedApplied,
            contentVersion: host.contentVersion(),
            canUndo: store.canUndo(),
            canRedo: store.canRedo()
        })
        for (const plan of plans) {
            if (!alive(lifetime, isActive)) {
                return mixedResult(mixedApplied > 0 ? 'partially_applied' : 'stale')
            }
            if (plan.planKind === 'edit') {
                const outcome = await executeExcelEditHistoryPlans(host, store, action, [plan],
                    () => alive(lifetime, isActive))
                if (outcome.status === 'undone' || outcome.status === 'redone') {
                    mixedApplied += outcome.appliedSteps
                    continue
                }
                mixedApplied += outcome.appliedSteps
                if (outcome.status === 'partially_applied' || mixedApplied > 0) {
                    return mixedResult('partially_applied')
                }
                return mixedResult(outcome.status === 'stale' ? 'stale' : 'rejected')
            }
            const outcome = await executeReplaceHistoryPlan(host, store, plan, action,
                () => alive(lifetime, isActive))
            if (outcome === 'done') {
                mixedApplied += 1
                continue
            }
            if (outcome === 'partial' || mixedApplied > 0) {
                return mixedResult('partially_applied')
            }
            return mixedResult(outcome === 'stale' ? 'stale' : 'rejected')
        }
        return mixedResult(action === 'UNDO' ? 'undone' : 'redone')
    }
    // 链式稀疏中间态预检：UNDO 以较新计划 before、REDO 以较旧计划 after 组成中间态，
    // 再核对目标计划 after/before；Range 外值以 live Range 读取保持不变。
    const overlay = new Map<string, string>()
    for (const plan of plans) {
        const live = readRangeBlocks(host as RangeReadSource, activeScanSheet, plan.range, 'VALUE')
        if (!live) {
            return base('rejected', 0)
        }
        const expected = action === 'UNDO' ? plan.after : plan.before
        for (let r = 0; r < plan.range.rowCount; r += 1) {
            for (let c = 0; c < plan.range.colCount; c += 1) {
                const row = plan.range.row + r
                const col = plan.range.col + c
                const actual = overlayCellValue(overlay, plan.sheetIndex, row, col, live, plan.range)
                if (actual !== (expected[r]?.[c] ?? '')) {
                    return base('rejected', 0)
                }
            }
        }
        const nextState = action === 'UNDO' ? plan.before : plan.after
        for (let r = 0; r < plan.range.rowCount; r += 1) {
            for (let c = 0; c < plan.range.colCount; c += 1) {
                overlay.set(planCellKey(plan.sheetIndex, plan.range.row + r, plan.range.col + c),
                    nextState[r]?.[c] ?? '')
            }
        }
    }
    if (!alive(lifetime, isActive)) {
        return base('rejected', 0)
    }
    if (!sameDynamicIdentity(identity, currentIdentity(host, identity.workbookId))) {
        return base('stale', 0)
    }
    let appliedSteps = 0
    for (const plan of plans) {
        if (!alive(lifetime, isActive)) {
            return base(appliedSteps === 0 ? 'stale' : 'partially_applied', appliedSteps)
        }
        if (host.writeGuard && host.writeGuard()) {
            return base(appliedSteps === 0 ? 'rejected' : 'partially_applied', appliedSteps)
        }
        const entryNow = activeDataEntry(host)
        if (!entryNow || entryNow.sheet.sheetName !== plan.sheetName || entryNow.sheet.sheetIndex !== plan.sheetIndex) {
            return base(appliedSteps === 0 ? 'rejected' : 'partially_applied', appliedSteps)
        }
        const source = action === 'UNDO' ? plan.after : plan.before
        const target = action === 'UNDO' ? plan.before : plan.after
        const updates: SheetCellUpdate[] = []
        source.forEach((row, r) => row.forEach((value, c) => {
            if (target[r]?.[c] !== value) {
                updates.push({row: plan.range.row + r, col: plan.range.col + c, value: target[r]?.[c] ?? ''})
            }
        }))
        if (updates.length > 0) {
            const outcome = host.writeCells(updates)
            const table = readRangeBlocks(host as RangeReadSource, activeScanSheet, plan.range, 'VALUE')
            const verified = outcome.applied.length === updates.length && outcome.error === undefined
                && matricesEqual(table, target)
            if (!verified) {
                const wrote = outcome.applied.length > 0
                    || (table !== null && !matricesEqual(table, source))
                if (wrote) {
                    return base('partially_applied', appliedSteps)
                }
                break
            }
        }
        appliedSteps += 1
        const afterVersion = host.contentVersion()
        if (action === 'UNDO') {
            store.markUndone(plan.planId)
            plan.beforeContentVersion = afterVersion
            const next = store.peekUndo()
            if (next) {
                next.afterContentVersion = afterVersion
            }
        } else {
            store.markRedone(plan.planId)
            plan.afterContentVersion = afterVersion
            const next = store.peekRedo()
            if (next) {
                next.beforeContentVersion = afterVersion
            }
        }
    }
    const status = appliedSteps === steps
        ? (action === 'UNDO' ? 'undone' : 'redone')
        : (appliedSteps > 0 ? 'partially_applied' : 'rejected')
    return resultText({
        status,
        appliedSteps,
        contentVersion: host.contentVersion(),
        canUndo: store.canUndo(),
        canRedo: store.canRedo()
    })
}
