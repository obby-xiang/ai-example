/**
 * AI Excel 本地快照与编辑计划（仅内存）。
 *
 * <p>匹配内容、坐标、旧值与 before/after 只在这里保存：不进入 Pinia 持久状态、
 * localStorage/sessionStorage、Redis、日志或模型结果；Workbook 切换/卸载时整体清空。
 * 查询每个 Workbook 只保留 1 个快照（当前页 + 游标 + 计数），历史计划/总容量按定稿上限约束。
 */
import type { ActiveSheetRef, ExcelFindConditions, ExcelRange, ExcelWorksheetRange } from '@/types/excel-ai'

export const FIND_DEFAULT_PAGE_SIZE = 50
export const FIND_MAX_PAGE_SIZE = 100
export const FIND_SCAN_BLOCK_ROWS = 500
export const REPLACE_MAX_PLAN_CELLS = 5000
export const REPLACE_BLOCK_ROWS = 500
export const REPLACE_MAX_UPDATES = 1000
export const HISTORY_MAX_PLANS = 50
export const HISTORY_MAX_PLAN_CELLS = 5000
export const HISTORY_MAX_TOTAL_CELLS = 100000

export const EXCEL_FIND_PAGE_LIMIT_EXCEEDED = 'EXCEL_FIND_PAGE_LIMIT_EXCEEDED'
export const EXCEL_REPLACE_CELL_LIMIT_EXCEEDED = 'EXCEL_REPLACE_CELL_LIMIT_EXCEEDED'
export const EXCEL_REPLACE_UPDATE_LIMIT_EXCEEDED = 'EXCEL_REPLACE_UPDATE_LIMIT_EXCEEDED'
export const EXCEL_HISTORY_CAPACITY_EXHAUSTED = 'EXCEL_HISTORY_CAPACITY_EXHAUSTED'

/** 随机、无内容语义的本地 ID。 */
function randomId(prefix: string): string {
    const cryptoApi = globalThis.crypto
    const token = cryptoApi && typeof cryptoApi.randomUUID === 'function'
        ? cryptoApi.randomUUID()
        : `${Date.now().toString(36)}-${Math.random().toString(36).slice(2)}`
    return `${prefix}-${token}`
}

export interface QueryIdentity {
    workbookId: string
    workbookInstanceId: string
    loadGeneration: number
    contentVersion: number
    /** 创建快照时的活动 sheet（任何活动 sheet 变化都使查询失效）。 */
    activeSheet?: ActiveSheetRef
    /** 查询显式限定的 sheet；全 Workbook 查询为 undefined。 */
    querySheet?: ActiveSheetRef
    range?: ExcelRange
}

export interface QueryMatch {
    sheetName: string
    sheetIndex: number
    row: number
    col: number
}

export interface LocalQuerySnapshot extends QueryIdentity {
    localQueryId: string
    /** 仅本地使用：查询条件与当前页坐标，永不回传模型。 */
    conditions: ExcelFindConditions
    page: number
    pageSize: number
    totalMatches: number
    /** 只保存当前页匹配坐标，不保存完整匹配集合。 */
    matches: QueryMatch[]
    cursor: QueryMatch | null
    createdAt: number
}

export type QueryListener = (snapshot: LocalQuerySnapshot | null) => void

export interface LocalEditPlan {
    planId: string
    /** 进入快照的先后顺序（淘汰按此从最旧到最新）。 */
    sequence: number
    workbookId: string
    workbookInstanceId: string
    loadGeneration: number
    sheetName: string
    sheetIndex: number
    range: ExcelRange
    before: string[][]
    after: string[][]
    beforeContentVersion: number
    afterContentVersion: number
    /** applied = 当前生效；undone = 已撤销可重做；partially_applied = 部分落笔后的恢复现场。 */
    status: 'applied' | 'undone' | 'partially_applied'
    /** replace（缺省）或 excel_edit 的独立真实坐标计划。 */
    planKind?: 'replace' | 'edit'
    worksheetRange?: ExcelWorksheetRange
    editSteps?: ExcelEditPlanStep[]
    snapshotCells?: number
}

export interface ExcelEditCellChange {
    row: number
    col: number
    before: string
    after: string
}

export interface ExcelEditCellStep {
    kind: 'cells'
    range: ExcelWorksheetRange
    changes: ExcelEditCellChange[]
}

export interface ExcelEditRowsStep {
    kind: 'rows'
    action: 'INSERT_ROWS' | 'DELETE_ROWS'
    row: number
    count: number
    beforeRows: string[][]
    afterRows?: string[][]
}

export type ExcelEditPlanStep = ExcelEditCellStep | ExcelEditRowsStep

export type HistoryReserveResult = { ok: true } | { ok: false; code: string }

function planCells(plan: Pick<LocalEditPlan, 'range' | 'snapshotCells'>): number {
    return plan.snapshotCells ?? plan.range.rowCount * plan.range.colCount
}

export class ExcelAiLocalStore {
    private queries = new Map<string, LocalQuerySnapshot>()

    private queryListeners = new Set<QueryListener>()

    private plans = new Map<string, LocalEditPlan>()

    private undoStack: string[] = []

    private redoStack: string[] = []

    private planSequence = 0

    subscribeQuery(listener: QueryListener): () => void {
        this.queryListeners.add(listener)
        listener(this.currentQuery())
        return () => {
            this.queryListeners.delete(listener)
        }
    }

    private currentQuery(): LocalQuerySnapshot | null {
        const first = this.queries.values().next()
        return first.done ? null : first.value
    }

    private notifyQuery(): void {
        const snapshot = this.currentQuery()
        for (const listener of this.queryListeners) {
            listener(snapshot)
        }
    }

    /** 每个 Workbook 仅保留 1 个查询快照：新查询先清除旧查询。 */
    addQuery(snapshot: Omit<LocalQuerySnapshot, 'localQueryId' | 'createdAt'>): LocalQuerySnapshot {
        this.queries.clear()
        const created: LocalQuerySnapshot = {
            ...snapshot,
            localQueryId: randomId('lq'),
            createdAt: Date.now()
        }
        this.queries.set(created.localQueryId, created)
        this.notifyQuery()
        return created
    }

    queryCount(): number {
        return this.queries.size
    }

    query(localQueryId: string): LocalQuerySnapshot | null {
        return this.queries.get(localQueryId) ?? null
    }

    updateQueryPage(
        localQueryId: string,
        page: number,
        pageSize: number,
        totalMatches: number,
        matches: QueryMatch[],
        cursor: QueryMatch | null
    ): void {
        const snapshot = this.queries.get(localQueryId)
        if (!snapshot) {
            return
        }
        snapshot.page = page
        snapshot.pageSize = pageSize
        snapshot.totalMatches = totalMatches
        snapshot.matches = matches
        snapshot.cursor = cursor
        this.notifyQuery()
    }

    /** 实例、代次、内容版本、活动 sheet、目标 sheet 或 Range 变化时查询快照失效并清除。 */
    invalidateQueries(identity: QueryIdentity): void {
        let changed = false
        for (const [id, snapshot] of [...this.queries.entries()]) {
            if (!sameQueryIdentity(snapshot, identity)) {
                this.queries.delete(id)
                changed = true
            }
        }
        if (changed) {
            this.notifyQuery()
        }
    }

    clearQueries(): void {
        if (this.queries.size === 0) {
            return
        }
        this.queries.clear()
        this.notifyQuery()
    }

    reserveHistoryCapacity(newPlanCells: number): HistoryReserveResult {
        if (!Number.isInteger(newPlanCells) || newPlanCells < 1) {
            return {ok: false, code: EXCEL_HISTORY_CAPACITY_EXHAUSTED}
        }
        if (newPlanCells > HISTORY_MAX_PLAN_CELLS) {
            return {ok: false, code: EXCEL_REPLACE_CELL_LIMIT_EXCEEDED}
        }
        for (;;) {
            const overPlans = this.plans.size >= HISTORY_MAX_PLANS
            const overCells = this.usedCells() + newPlanCells > HISTORY_MAX_TOTAL_CELLS
            if (!overPlans && !overCells) {
                return {ok: true}
            }
            const victim = this.oldestEvictablePlan()
            if (!victim) {
                return {ok: false, code: EXCEL_HISTORY_CAPACITY_EXHAUSTED}
            }
            this.removePlan(victim.planId)
        }
    }

    private oldestEvictablePlan(): LocalEditPlan | null {
        let victim: LocalEditPlan | null = null
        for (const plan of this.plans.values()) {
            if (plan.status !== 'applied' && plan.status !== 'undone') {
                continue
            }
            if (!victim || plan.sequence < victim.sequence) {
                victim = plan
            }
        }
        return victim
    }

    private removePlan(planId: string): void {
        this.plans.delete(planId)
        this.undoStack = this.undoStack.filter((id) => id !== planId)
        this.redoStack = this.redoStack.filter((id) => id !== planId)
    }

    addPlan(plan: Omit<LocalEditPlan, 'planId' | 'sequence'>): LocalEditPlan {
        const reserved = this.reserveHistoryCapacity(planCells(plan))
        if (!reserved.ok) {
            throw new Error(`history capacity rejected: ${reserved.code}`)
        }
        this.planSequence += 1
        const created: LocalEditPlan = {...plan, planId: randomId('plan'), sequence: this.planSequence}
        this.plans.set(created.planId, created)
        this.undoStack.push(created.planId)
        this.redoStack = []
        return created
    }

    undoPlanIds(steps: number): string[] {
        if (steps < 1 || this.undoStack.length < steps) {
            return []
        }
        return this.undoStack.slice(-steps).reverse()
    }

    redoPlanIds(steps: number): string[] {
        if (steps < 1 || this.redoStack.length < steps) {
            return []
        }
        return this.redoStack.slice(-steps).reverse()
    }

    peekUndo(): LocalEditPlan | null {
        const id = this.undoStack[this.undoStack.length - 1]
        return id ? this.plans.get(id) ?? null : null
    }

    peekRedo(): LocalEditPlan | null {
        const id = this.redoStack[this.redoStack.length - 1]
        return id ? this.plans.get(id) ?? null : null
    }

    plan(planId: string): LocalEditPlan | null {
        return this.plans.get(planId) ?? null
    }

    planCount(): number {
        return this.plans.size
    }

    usedCells(): number {
        let total = 0
        for (const plan of this.plans.values()) {
            total += planCells(plan)
        }
        return total
    }

    undoLength(): number {
        return this.undoStack.length
    }

    redoLength(): number {
        return this.redoStack.length
    }

    markUndone(planId: string): void {
        const plan = this.plans.get(planId)
        if (!plan) {
            return
        }
        plan.status = 'undone'
        this.undoStack = this.undoStack.filter((id) => id !== planId)
        if (!this.redoStack.includes(planId)) {
            this.redoStack.push(planId)
        }
    }

    markRedone(planId: string): void {
        const plan = this.plans.get(planId)
        if (!plan) {
            return
        }
        plan.status = 'applied'
        this.redoStack = this.redoStack.filter((id) => id !== planId)
        if (!this.undoStack.includes(planId)) {
            this.undoStack.push(planId)
        }
    }

    canUndo(): boolean {
        return this.undoStack.length > 0
    }

    canRedo(): boolean {
        return this.redoStack.length > 0
    }

    clear(): void {
        const hadQuery = this.queries.size > 0
        this.queries.clear()
        this.plans.clear()
        this.undoStack = []
        this.redoStack = []
        if (hadQuery) {
            this.notifyQuery()
        }
    }
}

function sameSheetRef(a: ActiveSheetRef | undefined, b: ActiveSheetRef | undefined): boolean {
    return (a?.sheetName ?? null) === (b?.sheetName ?? null)
        && (a?.sheetIndex ?? null) === (b?.sheetIndex ?? null)
}

function sameQueryIdentity(a: QueryIdentity, b: QueryIdentity): boolean {
    if (a.workbookId !== b.workbookId
        || a.workbookInstanceId !== b.workbookInstanceId
        || a.loadGeneration !== b.loadGeneration
        || a.contentVersion !== b.contentVersion) {
        return false
    }
    if (!sameSheetRef(a.activeSheet, b.activeSheet)) {
        return false
    }
    // 目标 sheet/Range 属于快照自身固定作用域；新查询会先清旧查询，外部状态变化按动态身份失效。
    return true
}

export function sameRange(a: ExcelRange | undefined, b: ExcelRange | undefined): boolean {
    if (!a || !b) {
        return a === b
    }
    return a.row === b.row && a.col === b.col && a.rowCount === b.rowCount && a.colCount === b.colCount
}
