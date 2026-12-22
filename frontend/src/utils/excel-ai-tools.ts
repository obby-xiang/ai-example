/**
 * AI Excel 四工具的浏览器侧执行器。
 *
 * <p>只在 excel-editor 页面注册；执行器属于页面代次，取消/超时/切换/卸载后旧续体不得落笔。
 * 匹配内容、坐标、数量、旧值与 before/after 只在本地处理，不进入模型结果或日志。
 */
import { registerFrontendToolExecutor, unregisterFrontendToolExecutor, type FrontendToolCall } from '@/utils/frontend-tools'
import type { UiEventLifetime } from '@/stores/workspace'
import type {
    ActiveSheetRef,
    ExcelFindConditions,
    ExcelRange,
    SheetCellUpdate,
    SheetTable,
    SheetWriteOutcome,
    WorkbookContext,
    WorkbookRef
} from '@/types/excel-ai'
import { ExcelAiLocalStore } from '@/utils/excel-ai-plans'
import { logCaughtError } from '@/utils/log-caught-error'

export interface ExcelAiHost {
    workbooks(): WorkbookRef[]
    currentWorkbookId(): string | null
    workbookName(defCode: string): string
    workbookInstanceId(): string
    loadGeneration(): number
    contentVersion(): number
    activeSheet(): ActiveSheetRef | null
    /** 当前挂载 Workbook 的全部 sheet 数据（仅本地读取）。 */
    tables(): SheetTable[]
    activeDataTable(): SheetTable | null
    /** 切换 Workbook（复用现有 switchTo，等待新 grid whenLoaded）。 */
    navigateToWorkbook(defCode: string): Promise<void>
    /**
     * 切换前的目标结构预检（复用已缓存元数据/非 UI 解析，不挂载第二工作簿）：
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
}

export interface ExcelAiSession {
    store: ExcelAiLocalStore
    dispose(): void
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

/** 预检缓存中的单个 sheet 结构元数据（不含任何单元格内容）。 */
export interface CachedSheetMeta {
    sheetName: string
    sheetIndex: number
    dataRowCount: number
    colCount: number
}

/** 预检缓存中的 Workbook 结构元数据：只有 sheet 名称/索引、数据行列上界、活动 sheet 与注册数据 sheet。 */
export interface CachedWorkbookMeta {
    sheets: CachedSheetMeta[]
    active: ActiveSheetRef | null
    dataSheet: { sheetName: string; sheetIndex: number } | null
}

/** 把完整 SheetTable 投影为无单元格内容的结构元数据。 */
export function projectWorkbookMeta(tables: SheetTable[], active: ActiveSheetRef | null): CachedWorkbookMeta {
    const sheets: CachedSheetMeta[] = tables.map((table) => ({
        sheetName: table.sheetName,
        sheetIndex: table.sheetIndex,
        dataRowCount: table.rows.length,
        colCount: Math.max(table.headers.length, ...table.rows.map((row) => row.length), 0)
    }))
    const data = tables.find((table) => !table.sheetName.startsWith('_')) ?? tables[0] ?? null
    return {
        sheets,
        active: active ? {sheetName: active.sheetName, sheetIndex: active.sheetIndex} : null,
        dataSheet: data ? {sheetName: data.sheetName, sheetIndex: data.sheetIndex} : null
    }
}

/** 预检结构元数据缓存（仅内存、仅结构，不保存 rows/texts/formulas 或任何单元格内容）。 */
export class ExcelWorkbookMetaCache {
    private readonly cache = new Map<string, CachedWorkbookMeta>()

    remember(workbookId: string, tables: SheetTable[], active: ActiveSheetRef | null): void {
        if (tables.length === 0) {
            return
        }
        this.cache.set(workbookId, projectWorkbookMeta(tables, active))
    }

    get(workbookId: string): CachedWorkbookMeta | null {
        return this.cache.get(workbookId) ?? null
    }

    size(): number {
        return this.cache.size
    }

    clear(): void {
        this.cache.clear()
    }

    preflight(target: {
        workbookId: string
        sheetName?: string
        sheetIndex?: number
        range?: ExcelRange
    }): boolean {
        const meta = this.cache.get(target.workbookId)
        if (!meta) {
            return false
        }
        const hasName = target.sheetName !== undefined && target.sheetName !== null
        const hasIndex = target.sheetIndex !== undefined && target.sheetIndex !== null
        const hit = (hasName || hasIndex)
            ? meta.sheets.find((sheet) => (!hasName || sheet.sheetName === target.sheetName)
                && (!hasIndex || sheet.sheetIndex === target.sheetIndex)) ?? null
            : null
        if ((hasName || hasIndex) && !hit) {
            return false
        }
        if (target.range) {
            const active = meta.active
            const rangeSheet = hit ?? (active
                ? meta.sheets.find((sheet) => sheet.sheetName === active.sheetName
                    && sheet.sheetIndex === active.sheetIndex) ?? null
                : null)
            if (!rangeSheet) {
                return false
            }
            if (!meta.dataSheet || meta.dataSheet.sheetName !== rangeSheet.sheetName
                || meta.dataSheet.sheetIndex !== rangeSheet.sheetIndex) {
                return false
            }
            if (target.range.row < 0 || target.range.col < 0
                || target.range.rowCount < 1 || target.range.colCount < 1
                || target.range.row + target.range.rowCount > rangeSheet.dataRowCount
                || target.range.col + target.range.colCount > rangeSheet.colCount) {
                return false
            }
        }
        return true
    }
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

interface MatchCell {
    sheetName: string
    sheetIndex: number
    row: number
    col: number
}

function currentIdentity(host: ExcelAiHost, workbookId: string) {
    const activeSheet = host.activeSheet()
    return {
        workbookId,
        workbookInstanceId: host.workbookInstanceId(),
        loadGeneration: host.loadGeneration(),
        contentVersion: host.contentVersion(),
        sheet: activeSheet ?? undefined
    }
}

function resolveSheets(host: ExcelAiHost, conditions: ExcelFindConditions): SheetTable[] | null {
    const tables = host.tables()
    if (conditions.sheetName !== undefined && conditions.sheetIndex !== undefined) {
        const hit = tables.find((table) => table.sheetName === conditions.sheetName
            && table.sheetIndex === conditions.sheetIndex)
        return hit ? [hit] : null
    }
    return tables
}

function rangeFits(table: SheetTable, range: ExcelRange): boolean {
    const colCount = Math.max(table.headers.length, ...table.rows.map((row) => row.length), 0)
    return range.row + range.rowCount <= table.rows.length && range.col + range.colCount <= colCount
}

function cellMatches(value: string, conditions: ExcelFindConditions): boolean {
    const needle = conditions.searchString
    const haystack = conditions.matchCase ? value : value.toLowerCase()
    const target = conditions.matchCase ? needle : needle.toLowerCase()
    if (conditions.wholeCell) {
        return conditions.useWildcard ? wildcardRegex(target, true).test(haystack) : haystack === target
    }
    if (conditions.useWildcard) {
        return wildcardRegex(target, false).test(haystack)
    }
    return haystack.includes(target)
}

function wildcardRegex(pattern: string, whole: boolean): RegExp {
    const escaped = pattern.replace(/[.+^${}()|[\]\\]/g, '\\$&')
        .replace(/\*/g, '.*')
        .replace(/\?/g, '.')
    return new RegExp(whole ? `^${escaped}$` : escaped)
}

function replaceValue(value: string, conditions: ExcelFindConditions, replacement: string): string {
    const flags = conditions.matchCase ? 'g' : 'gi'
    const escaped = conditions.searchString.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
    const pattern = conditions.useWildcard ? escaped.replace(/\\\*/g, '.*').replace(/\\\?/g, '.') : escaped
    if (conditions.wholeCell) {
        return cellMatches(value, conditions) ? replacement : value
    }
    return value.replace(new RegExp(pattern, flags), () => replacement)
}

function searchCellValue(table: SheetTable, row: number, col: number, target: ExcelFindConditions['searchTarget']): string {
    if (target === 'FORMULA') {
        return table.formulas?.[row]?.[col] ?? ''
    }
    if (target === 'TEXT') {
        return table.texts?.[row]?.[col] ?? table.rows[row]?.[col] ?? ''
    }
    return table.rows[row]?.[col] ?? ''
}

function findMatches(tables: SheetTable[], conditions: ExcelFindConditions): MatchCell[] | null {
    const matches: MatchCell[] = []
    const target = conditions.searchTarget ?? 'VALUE'
    for (const table of tables) {
        const range = conditions.range
        if (range && !rangeFits(table, range)) {
            return null
        }
        const rows = range ? {start: range.row, end: range.row + range.rowCount} : {start: 0, end: table.rows.length}
        const maxCols = Math.max(table.headers.length, ...table.rows.map((row) => row.length), 0)
        const cols = range ? {start: range.col, end: range.col + range.colCount} : {start: 0, end: maxCols}
        if (conditions.searchOrder === 'COLUMN') {
            for (let col = cols.start; col < cols.end; col += 1) {
                for (let row = rows.start; row < rows.end; row += 1) {
                    const value = searchCellValue(table, row, col, target)
                    if (value !== '' && cellMatches(value, conditions)) {
                        matches.push({sheetName: table.sheetName, sheetIndex: table.sheetIndex, row, col})
                    }
                }
            }
        } else {
            for (let row = rows.start; row < rows.end; row += 1) {
                for (let col = cols.start; col < cols.end; col += 1) {
                    const value = searchCellValue(table, row, col, target)
                    if (value !== '' && cellMatches(value, conditions)) {
                        matches.push({sheetName: table.sheetName, sheetIndex: table.sheetIndex, row, col})
                    }
                }
            }
        }
    }
    return matches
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
    const tables = host.tables()
    const hit = (hasSheetName || hasSheetIndex)
        ? tables.find((table) =>
            (!hasSheetName || table.sheetName === args.sheetName)
            && (!hasSheetIndex || table.sheetIndex === args.sheetIndex)) ?? null
        : null
    if ((hasSheetName || hasSheetIndex) && !hit) {
        return resultText({status: 'rejected'})
    }
    if (range) {
        const rangeTable = hit ?? host.activeDataTable() ?? tables[0]
        if (!rangeTable || !rangeFits(rangeTable, range)) {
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
    }
    if (range) {
        if (!alive(lifetime, isActive)) {
            return resultText({status: 'rejected'})
        }
        const activeTable = host.activeDataTable()
        if (!activeTable || !rangeFits(activeTable, range) || !host.selectRange(range)
            || !alive(lifetime, isActive)) {
            return resultText({status: 'rejected'})
        }
    }
    const active = host.activeSheet()
    if (!active || !alive(lifetime, isActive)) {
        return resultText({status: 'rejected'})
    }
    // 仅跨 Workbook 切换且验证/定位全部成功后，才清理旧 Workbook 的本地查询/历史资格；
    // 同 Workbook 导航（选区或切 sheet）保留查询与撤销历史。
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
    const tables = resolveSheets(host, conditions)
    if (!tables) {
        return resultText({status: 'rejected'})
    }
    const matches = findMatches(tables, conditions)
    if (!matches) {
        return resultText({status: 'rejected'})
    }
    const identity = currentIdentity(host, conditions.workbookId)
    store.invalidateQueries(identity)
    const snapshot = store.addQuery({
        ...identity,
        sheet: conditions.sheetName !== undefined && conditions.sheetIndex !== undefined
            ? {sheetName: conditions.sheetName, sheetIndex: conditions.sheetIndex}
            : undefined,
        range: conditions.range,
        matches
    })
    return resultText({status: 'completed', localQueryId: snapshot.localQueryId})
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
    const activeTable = host.activeDataTable()
    const activeSheet = host.activeSheet()
    if (!activeTable || !activeSheet) {
        return resultText({status: 'rejected'})
    }
    if (conditions.sheetName !== undefined
        && (conditions.sheetName !== activeTable.sheetName || conditions.sheetIndex !== activeTable.sheetIndex)) {
        return resultText({status: 'rejected'})
    }
    const matches = findMatches([activeTable], conditions)
    if (!matches || matches.length === 0) {
        return resultText({status: 'rejected'})
    }
    if (replacement.startsWith('=')) {
        return resultText({status: 'rejected'})
    }
    const built = buildPlanMatrices(activeTable, conditions, replacement, matches)
    if (!built) {
        return resultText({status: 'rejected'})
    }
    const identity = currentIdentity(host, conditions.workbookId)
    if (!alive(lifetime, isActive)) {
        return resultText({status: 'rejected'})
    }
    if (!sameIdentity(host, identity) || !sameTable(host.activeDataTable(), activeTable)) {
        return resultText({status: 'stale'})
    }
    const outcome = host.writeCells(built.updates)
    const appliedCount = outcome.applied.length
    const contentVersion = host.contentVersion()
    if (appliedCount === 0) {
        return resultText({status: 'rejected'})
    }
    if (outcome.error !== undefined || appliedCount < built.updates.length) {
        const actualAfter = applyActualAfter(built, outcome.applied)
        const partial = store.addPlan({
            workbookId: identity.workbookId,
            workbookInstanceId: identity.workbookInstanceId,
            loadGeneration: identity.loadGeneration,
            sheetName: activeTable.sheetName,
            sheetIndex: activeTable.sheetIndex,
            range: built.planRange,
            before: built.before,
            after: actualAfter,
            beforeContentVersion: identity.contentVersion,
            afterContentVersion: contentVersion,
            status: 'partially_applied'
        })
        return resultText({status: 'partially_applied', planId: partial.planId, contentVersion})
    }
    const tableAfter = host.activeDataTable()
    const verified = tableAfter !== null && built.updates.every((update) =>
        (tableAfter.rows[update.row]?.[update.col] ?? '') === update.value)
    if (!verified) {
        const actualAfter = tableAfter === null
            ? applyActualAfter(built, outcome.applied)
            : actualRangeValues(tableAfter, built.planRange)
        const partial = store.addPlan({
            workbookId: identity.workbookId,
            workbookInstanceId: identity.workbookInstanceId,
            loadGeneration: identity.loadGeneration,
            sheetName: activeTable.sheetName,
            sheetIndex: activeTable.sheetIndex,
            range: built.planRange,
            before: built.before,
            after: actualAfter,
            beforeContentVersion: identity.contentVersion,
            afterContentVersion: contentVersion,
            status: 'partially_applied'
        })
        return resultText({status: 'partially_applied', planId: partial.planId, contentVersion})
    }
    const plan = store.addPlan({
        workbookId: identity.workbookId,
        workbookInstanceId: identity.workbookInstanceId,
        loadGeneration: identity.loadGeneration,
        sheetName: activeTable.sheetName,
        sheetIndex: activeTable.sheetIndex,
        range: built.planRange,
        before: built.before,
        after: built.after,
        beforeContentVersion: identity.contentVersion,
        afterContentVersion: contentVersion,
        status: 'applied'
    })
    return resultText({status: 'succeeded', planId: plan.planId, contentVersion})
}

function actualRangeValues(table: SheetTable, range: ExcelRange): string[][] {
    const out: string[][] = []
    for (let r = 0; r < range.rowCount; r++) {
        const row: string[] = []
        for (let c = 0; c < range.colCount; c++) {
            row.push(table.rows[range.row + r]?.[range.col + c] ?? '')
        }
        out.push(row)
    }
    return out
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

function buildPlanMatrices(table: SheetTable, conditions: ExcelFindConditions, replacement: string,
                           matches: MatchCell[]) {
    const minRow = Math.min(...matches.map((m) => m.row))
    const maxRow = Math.max(...matches.map((m) => m.row))
    const minCol = Math.min(...matches.map((m) => m.col))
    const maxCol = Math.max(...matches.map((m) => m.col))
    const before = table.rows.slice(minRow, maxRow + 1)
        .map((row) => row.slice(minCol, maxCol + 1).map((value) => value ?? ''))
    const after = before.map((row) => [...row])
    const updates: SheetCellUpdate[] = []
    const rows: Array<{location: string; before: string; after: string}> = []
    for (const match of matches) {
        if ((table.formulas?.[match.row]?.[match.col] ?? '') !== '') {
            // 公式目标不得被 replace 改写
            return null
        }
        const beforeValue = table.rows[match.row]?.[match.col] ?? ''
        const next = replaceValue(beforeValue, conditions, replacement)
        if (next.startsWith('=')) {
            return null
        }
        updates.push({row: match.row, col: match.col, value: next})
        after[match.row - minRow][match.col - minCol] = next
        rows.push({location: `${match.row + 1},${match.col + 1}`, before: beforeValue, after: next})
    }
    for (const match of matches) {
        const merged = [...(table.rows[match.row] ?? [])]
        for (const update of updates.filter((item) => item.row === match.row)) {
            merged[update.col] = String(update.value)
        }
        if (merged.every((value) => value === '')) {
            return null
        }
    }
    const range: ExcelRange = {row: minRow, col: minCol, rowCount: maxRow - minRow + 1, colCount: maxCol - minCol + 1}
    return {updates, before, after, rows, planRange: range}
}

async function runHistory(host: ExcelAiHost, store: ExcelAiLocalStore, args: Record<string, unknown>,
                          lifetime?: UiEventLifetime, isActive: () => boolean = () => true): Promise<string> {
    const currentVersion = host.contentVersion()
    const base = (status: string, appliedSteps: number) => resultText({
        status,
        appliedSteps,
        contentVersion: currentVersion,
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
    const activeSheet = host.activeSheet()
    const instanceId = host.workbookInstanceId()
    const generation = host.loadGeneration()
    const workbookId = host.currentWorkbookId()
    const activeDataTable = host.activeDataTable()
    const tables = activeDataTable === null ? [] : [activeDataTable]
    const topVersionOk = action === 'UNDO'
        ? plans[0].afterContentVersion === currentVersion
        : plans[0].beforeContentVersion === currentVersion
    const precheck = activeDataTable !== null && topVersionOk && plans.every((plan) =>
        plan.workbookId === workbookId
        && plan.workbookInstanceId === instanceId && plan.loadGeneration === generation
        && activeSheet !== null && plan.sheetName === activeSheet.sheetName
        && plan.sheetIndex === activeSheet.sheetIndex
        && plan.sheetName === activeDataTable.sheetName && plan.sheetIndex === activeDataTable.sheetIndex
        && cellsEqual(tables, plan, action === 'UNDO' ? plan.after : plan.before))
    if (!precheck) {
        return base('rejected', 0)
    }
    if (!alive(lifetime, isActive)) {
        return base('rejected', 0)
    }
    if (host.workbookInstanceId() !== instanceId || host.loadGeneration() !== generation
        || host.contentVersion() !== currentVersion || host.currentWorkbookId() !== workbookId) {
        return base('stale', 0)
    }
    if (plans.some((plan) => activeDataSheetForPlan(host, plan) === null)) {
        return base('stale', 0)
    }
    let appliedSteps = 0
    for (const plan of plans) {
        if (!alive(lifetime, isActive)) {
            return resultText({
                status: appliedSteps === 0 ? 'stale' : 'rejected',
                appliedSteps,
                contentVersion: host.contentVersion(),
                canUndo: store.canUndo(),
                canRedo: store.canRedo()
            })
        }
        // 确认后、每次写入前重新核对当前活动注册数据 sheet 与计划 sheetName+sheetIndex
        if (activeDataSheetForPlan(host, plan) === null) {
            return resultText({
                status: appliedSteps === 0 ? 'stale' : 'rejected',
                appliedSteps,
                contentVersion: host.contentVersion(),
                canUndo: store.canUndo(),
                canRedo: store.canRedo()
            })
        }
        const source = action === 'UNDO' ? plan.after : plan.before
        const target = action === 'UNDO' ? plan.before : plan.after
        const updates: SheetCellUpdate[] = []
        source.forEach((row, r) => row.forEach((value, c) => {
            if (target[r]?.[c] !== value) {
                updates.push({row: plan.range.row + r, col: plan.range.col + c, value: target[r]?.[c] ?? ''})
            }
        }))
        const outcome = host.writeCells(updates)
        const table = activeDataSheetForPlan(host, plan)
        const verified = outcome.applied.length === updates.length && outcome.error === undefined && table !== null
            && updates.every((update) => (table.rows[update.row]?.[update.col] ?? '') === update.value)
        if (!verified) {
            break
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
    const status = appliedSteps === steps ? (action === 'UNDO' ? 'undone' : 'redone') : 'rejected'
    return resultText({
        status,
        appliedSteps,
        contentVersion: host.contentVersion(),
        canUndo: store.canUndo(),
        canRedo: store.canRedo()
    })
}

function activeDataSheetForPlan(host: ExcelAiHost, plan: {sheetName: string; sheetIndex: number}): SheetTable | null {
    const sheet = host.activeSheet()
    const table = host.activeDataTable()
    if (!sheet || !table) {
        return null
    }
    const sheetMatches = sheet.sheetName === plan.sheetName && sheet.sheetIndex === plan.sheetIndex
    const tableMatches = table.sheetName === plan.sheetName && table.sheetIndex === plan.sheetIndex
    return sheetMatches && tableMatches ? table : null
}

function cellsEqual(tables: SheetTable[], plan: {sheetName: string; sheetIndex: number; range: ExcelRange; before?: string[][]; after?: string[][]}, expected: string[][]): boolean {
    const table = tables.find((item) => item.sheetName === plan.sheetName && item.sheetIndex === plan.sheetIndex)
    if (!table || !rangeFits(table, plan.range)) {
        return false
    }
    return expected.every((row, r) => row.every((value, c) =>
        (table.rows[plan.range.row + r]?.[plan.range.col + c] ?? '') === value))
}

function sameIdentity(host: ExcelAiHost, identity: {workbookId: string; workbookInstanceId: string; loadGeneration: number; contentVersion: number}): boolean {
    return host.currentWorkbookId() === identity.workbookId
        && host.workbookInstanceId() === identity.workbookInstanceId
        && host.loadGeneration() === identity.loadGeneration
        && host.contentVersion() === identity.contentVersion
}

function sameTable(current: SheetTable | null, original: SheetTable): boolean {
    if (!current || current.sheetName !== original.sheetName || current.sheetIndex !== original.sheetIndex) {
        return false
    }
    return JSON.stringify(current.rows) === JSON.stringify(original.rows)
}
