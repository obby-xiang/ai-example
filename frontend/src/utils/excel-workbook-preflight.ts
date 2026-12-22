/**
 * 未挂载目标 Workbook 的结构预检加载：复用该 defCode 既有上传/模板获取链，
 * 只解析 OOXML 结构元数据；缺文件、解析失败或代次变化均 fail-closed。
 */
import type { WorkbookStructure } from '@/types/excel-ai'
import { readWorkbookStructure } from '@/utils/excel-ooxml-structure'

export interface WorkbookStructureLoaderDeps {
    generation: () => number
    downloadUploadFile: (taskId: string, defCode: string) => Promise<Blob>
    downloadTemplate: (defCode: string) => Promise<Blob>
    isMissingUploadError: (error: unknown) => boolean
    logError: (error: unknown, location: string) => void
}

export function parseWorkbookId(workbookId: string): {taskId: string; defCode: string} | null {
    const separator = workbookId.indexOf(':')
    if (separator <= 0 || separator >= workbookId.length - 1) {
        return null
    }
    const taskId = workbookId.slice(0, separator)
    const defCode = workbookId.slice(separator + 1)
    if (taskId.trim() === '' || defCode.trim() === '') {
        return null
    }
    return {taskId, defCode}
}

async function downloadTargetBlob(
    taskId: string,
    defCode: string,
    deps: WorkbookStructureLoaderDeps
): Promise<Blob | null> {
    try {
        return await deps.downloadUploadFile(taskId, defCode)
    } catch (error) {
        if (!deps.isMissingUploadError(error)) {
            deps.logError(error, 'utils/excel-workbook-preflight.ts:downloadUploadFile')
            return null
        }
    }
    try {
        return await deps.downloadTemplate(defCode)
    } catch (error) {
        deps.logError(error, 'utils/excel-workbook-preflight.ts:downloadTemplate')
        return null
    }
}

export async function loadWorkbookStructureOnly(
    workbookId: string,
    deps: WorkbookStructureLoaderDeps
): Promise<WorkbookStructure | null> {
    const parsed = parseWorkbookId(workbookId)
    if (!parsed) {
        return null
    }
    const generation = deps.generation()
    const blob = await downloadTargetBlob(parsed.taskId, parsed.defCode, deps)
    if (!blob || deps.generation() !== generation) {
        return null
    }
    try {
        const structure = await readWorkbookStructure(blob)
        return deps.generation() === generation ? structure : null
    } catch (error) {
        deps.logError(error, 'utils/excel-workbook-preflight.ts:readWorkbookStructure')
        return null
    }
}
