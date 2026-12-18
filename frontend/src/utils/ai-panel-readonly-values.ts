/**
 * 只读卡取值（面板与单测共用）。
 *
 * <p>铁律：未提交草稿只作**展示回退**，永不写入 `submittedValues`、不参与“已提交”判断。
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
 * GF 只读取值：已受理提交快照优先；停止/取消保留的展示草稿次之；
 * 选择卡两者都没有时显式空选（不得让 `defaultValue` 把整份目录显示成已选）。
 */
export function readOnlyFormValues(
    part: ToolPart,
    spec: FormSpec | null,
    unsubmitted: Record<string, Record<string, unknown>>
): Record<string, unknown> | null {
    const values = part.submittedValues ?? unsubmitted[part.toolCallId] ?? null
    if (values !== null) {
        return values
    }
    return spec !== null && spec.purpose === 'SELECT_DEFINITIONS' ? {defCodes: []} : null
}

/**
 * 只读筛选卡取值：提交快照优先；本端提交在途且批准帧尚未衔接快照时用本地 draft；
 * 未提交（停止/取消/过期）仍待动作时回退本卡 `exportFilterDraft`（仅展示）；
 * 其余已决卡以权威 args 为准。
 */
export function readonlyFilterCurrentValues(
    part: ToolPart,
    gate: ReadonlyFilterGate | undefined
): ExportFilterItemInput[] {
    const submitted = part.submittedValues?.items
    if (Array.isArray(submitted)) {
        return submitted as ExportFilterItemInput[]
    }
    if (gate?.decision === 'approved' && gate.syncing === false
        && part.decision === 'approved' && part.status === 'running' && typeof part.requiresAction === 'boolean' && !part.requiresAction
        && Array.isArray(part.exportFilterDraft)) {
        return part.exportFilterDraft
    }
    if (typeof part.requiresAction === 'boolean' && part.requiresAction && Array.isArray(part.exportFilterDraft)) {
        return part.exportFilterDraft
    }
    const authoritative = exportFilterPendingOf(part)?.currentValues
    if (Array.isArray(authoritative)) {
        return authoritative
    }
    return []
}
