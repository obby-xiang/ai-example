/**
 * 只读卡取值（面板与单测共用）。
 *
 * <p>铁律：`readOnlyFormValues` 只读已受理 `submittedValues`，不展示未提交草稿；
 * `readonlyFilterCurrentValues` 仅在提交在途回退 `exportFilterDraft`，终态不展示未提交草稿；
 * 未提交值永不写入 `submittedValues`、不参与“已提交”判断。
 */
import type { ToolPart } from '@/types/ai'
import type { FormSpec } from '@/types/form-schema'
import type { ExportFilterItemInput } from '@/types/export-filter'
import { exportFilterPendingOf } from '@/utils/blocks'

export interface ReadonlyFilterGate {
    decision?: string
    syncing?: boolean
}

/**
 * GF 只读取值：只使用已受理提交快照；取消/拒绝/停止等未提交状态不展示本地草稿，
 * 选择卡无快照时显式空选（不得让 `defaultValue` 把整份目录显示成已选）。
 */
export function readOnlyFormValues(
    part: ToolPart,
    spec: FormSpec | null
): Record<string, unknown> | null {
    const values = part.submittedValues ?? null
    if (values !== null) {
        return values
    }
    return spec !== null && spec.purpose === 'SELECT_DEFINITIONS' ? {defCodes: []} : null
}

const UNSUBMITTED_TERMINAL_STATUSES: ReadonlySet<ToolPart['status']> = new Set([
    'rejected', 'cancelled', 'expired', 'failed', 'blocked', 'skipped'
])

/**
 * 只读筛选卡取值：提交快照优先；本端提交在途且批准帧尚未衔接快照时用本地 draft；
 * 未提交终态（拒绝/取消/停止/超时等）不回退本地草稿，使用权威 args 的 currentValues。
 */
export function readonlyFilterCurrentValues(
    part: ToolPart,
    gate: ReadonlyFilterGate | undefined
): ExportFilterItemInput[] {
    const submitted = part.submittedValues?.items
    if (Array.isArray(submitted)) {
        return submitted as ExportFilterItemInput[]
    }
    const terminalWithoutSnapshot = UNSUBMITTED_TERMINAL_STATUSES.has(part.status)
        || part.decision === 'rejected' || part.decision === 'cancel'
    if (!terminalWithoutSnapshot
        && gate?.decision === 'approved' && gate.syncing === false
        && part.decision === 'approved' && part.status === 'running' && typeof part.requiresAction === 'boolean' && !part.requiresAction
        && Array.isArray(part.exportFilterDraft)) {
        return part.exportFilterDraft
    }
    if (!terminalWithoutSnapshot && typeof part.requiresAction === 'boolean' && part.requiresAction
        && Array.isArray(part.exportFilterDraft)) {
        return part.exportFilterDraft
    }
    const authoritative = exportFilterPendingOf(part)?.currentValues
    if (Array.isArray(authoritative)) {
        return authoritative
    }
    return []
}
