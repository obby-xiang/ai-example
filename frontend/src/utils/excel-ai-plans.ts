/**
 * AI Excel 本地快照与编辑计划（仅内存）。
 *
 * <p>匹配内容、坐标、旧值与 before/after 只在这里保存：不进入 Pinia 持久状态、
 * localStorage/sessionStorage、Redis、日志或模型结果；Workbook 切换/卸载时整体清空。
 */
import type { ActiveSheetRef, ExcelRange } from '@/types/excel-ai'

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
    sheet?: ActiveSheetRef
    range?: ExcelRange
}

export interface LocalQuerySnapshot extends QueryIdentity {
    localQueryId: string
    /** 只本地使用：匹配坐标与内容，永不回传模型。 */
    matches: Array<{ sheetName: string; sheetIndex: number; row: number; col: number }>
    createdAt: number
}

export interface LocalEditPlan {
    planId: string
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
}

export class ExcelAiLocalStore {
    private queries = new Map<string, LocalQuerySnapshot>()

    private plans = new Map<string, LocalEditPlan>()

    private undoStack: string[] = []

    private redoStack: string[] = []

    addQuery(snapshot: Omit<LocalQuerySnapshot, 'localQueryId' | 'createdAt'>): LocalQuerySnapshot {
        const created: LocalQuerySnapshot = {
            ...snapshot,
            localQueryId: randomId('lq'),
            createdAt: Date.now()
        }
        this.queries.set(created.localQueryId, created)
        return created
    }

    queryCount(): number {
        return this.queries.size
    }

    query(localQueryId: string): LocalQuerySnapshot | null {
        return this.queries.get(localQueryId) ?? null
    }

    /** 实例、代次、内容版本、sheet 或 Range 变化时查询快照失效并清除。 */
    invalidateQueries(identity: QueryIdentity): void {
        for (const [id, snapshot] of [...this.queries.entries()]) {
            if (!sameQueryIdentity(snapshot, identity)) {
                this.queries.delete(id)
            }
        }
    }

    addPlan(plan: Omit<LocalEditPlan, 'planId'>): LocalEditPlan {
        const created: LocalEditPlan = {...plan, planId: randomId('plan')}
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
        this.queries.clear()
        this.plans.clear()
        this.undoStack = []
        this.redoStack = []
    }
}

function sameQueryIdentity(a: QueryIdentity, b: QueryIdentity): boolean {
    if (a.workbookId !== b.workbookId
        || a.workbookInstanceId !== b.workbookInstanceId
        || a.loadGeneration !== b.loadGeneration
        || a.contentVersion !== b.contentVersion) {
        return false
    }
    if ((a.sheet?.sheetName ?? null) !== (b.sheet?.sheetName ?? null)
        || (a.sheet?.sheetIndex ?? null) !== (b.sheet?.sheetIndex ?? null)) {
        return false
    }
    return sameRange(a.range, b.range)
}

export function sameRange(a: ExcelRange | undefined, b: ExcelRange | undefined): boolean {
    if (!a || !b) {
        return a === b
    }
    return a.row === b.row && a.col === b.col && a.rowCount === b.rowCount && a.colCount === b.colCount
}
