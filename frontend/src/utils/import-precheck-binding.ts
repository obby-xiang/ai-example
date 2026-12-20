import {every, filter, isEmpty, isPlainObject, map, some, trim, uniq} from 'lodash'
import {logCaughtError} from '@/utils/log-caught-error'
import type {Job} from '@/types/job'
import type {Task, TaskFile} from '@/types/task'

/** 预检绑定校验失败原因；任一失败都必须按 fail-closed 视为非 fresh。 */
export type PrecheckBindingFailure =
    | 'task-missing'
    | 'task-refresh-failed'
    | 'files-unavailable'
    | 'files-refresh-failed'
    | 'jobs-refresh-failed'
    | 'refresh-failed'
    | 'job-missing'
    | 'job-not-passed'
    | 'summary-missing'
    | 'summary-invalid'
    | 'items-empty'
    | 'items-mismatch'
    | 'file-missing'
    | 'file-ambiguous'
    | 'file-metadata-missing'
    | 'version-mismatch'
    | 'storage-key-mismatch'

/** 预检摘要中单个配置项 UPLOAD 文件的绑定值（版本 + 不可变存储键）。 */
export interface PrecheckFileBinding {
    defCode: string
    version: string
    storageKey: string
}

/** 解析后的预检绑定摘要（按 defCode 索引）。 */
export interface PrecheckBindingSummary {
    readonly bindings: ReadonlyMap<string, PrecheckFileBinding>
}

export type PrecheckBindingEvaluation =
    | {isFresh: true; reason: null}
    | {isFresh: false; reason: PrecheckBindingFailure}

export interface PrecheckBindingInput {
    task: Pick<Task, 'items'> | null
    precheckJob: Pick<Job, 'status' | 'errorCount' | 'resultJson'> | null
    /** null 表示文件清单未知/刷新失败（fail-closed）。 */
    files: readonly TaskFile[] | null
}

function stale(reason: PrecheckBindingFailure): PrecheckBindingEvaluation {
    return {isFresh: false, reason}
}

function readVersion(raw: unknown): string | null {
    if (typeof raw === 'string') {
        const text = trim(raw)
        return text === '' ? null : text
    }
    if (typeof raw === 'number' && Number.isFinite(raw)) {
        return String(raw)
    }
    return null
}

function readStorageKey(raw: unknown): string | null {
    if (typeof raw !== 'string') {
        return null
    }
    const text = trim(raw)
    return text === '' ? null : text
}

/**
 * 解析预检作业 resultJson 中的文件绑定摘要。
 *
 * 结构：`{ "<defCode>": { "UPLOAD": { version, storageKey, sha256?, size? } } }`。
 * 任一配置项缺少 UPLOAD 绑定、版本或存储键为空，整份摘要即无效（返回 null）。
 */
export function parsePrecheckBindingSummary(resultJson: unknown): PrecheckBindingSummary | null {
    if (typeof resultJson !== 'string' || trim(resultJson) === '') {
        return null
    }
    let parsed: unknown
    try {
        parsed = JSON.parse(resultJson)
    } catch (error) {
        logCaughtError(error, 'utils/import-precheck-binding.ts:parse', {dedupe: true})
        return null
    }
    if (!isPlainObject(parsed) || isEmpty(parsed)) {
        return null
    }
    const bindings = new Map<string, PrecheckFileBinding>()
    for (const [rawCode, usedFileTypes] of Object.entries(parsed as Record<string, unknown>)) {
        const defCode = trim(rawCode)
        if (defCode === '' || !isPlainObject(usedFileTypes)) {
            return null
        }
        const upload = (usedFileTypes as Record<string, unknown>).UPLOAD
        if (!isPlainObject(upload)) {
            return null
        }
        const uploadSource = upload as Record<string, unknown>
        const version = readVersion(uploadSource.version)
        const storageKey = readStorageKey(uploadSource.storageKey)
        if (version === null || storageKey === null) {
            return null
        }
        bindings.set(defCode, {defCode, version, storageKey})
    }
    return {bindings}
}

/**
 * 校验预检绑定是否与当前任务项、当前 UPLOAD 文件版本/存储键一致。
 *
 * `updatedAt` 不参与判定；缺任务项、缺文件、缺元数据、摘要非法或不一致均 fail-closed。
 */
export function evaluatePrecheckBinding(input: PrecheckBindingInput): PrecheckBindingEvaluation {
    const {task, precheckJob, files} = input
    if (!task) {
        return stale('task-missing')
    }
    if (files === null) {
        return stale('files-unavailable')
    }
    const items = task.items ?? []
    if (isEmpty(items)) {
        return stale('items-empty')
    }
    const itemCodes = uniq(map(items, (item) => trim(String(item.defCode ?? ''))))
    if (some(itemCodes, (code) => code === '')) {
        return stale('items-mismatch')
    }
    if (!precheckJob) {
        return stale('job-missing')
    }
    if (precheckJob.status !== 'COMPLETED' || (precheckJob.errorCount ?? 0) !== 0) {
        return stale('job-not-passed')
    }
    if (typeof precheckJob.resultJson !== 'string' || trim(precheckJob.resultJson) === '') {
        return stale('summary-missing')
    }
    const summary = parsePrecheckBindingSummary(precheckJob.resultJson)
    if (summary === null) {
        return stale('summary-invalid')
    }
    if (itemCodes.length !== summary.bindings.size
        || !every(itemCodes, (code) => summary.bindings.has(code))) {
        return stale('items-mismatch')
    }
    for (const code of itemCodes) {
        const binding = summary.bindings.get(code)
        if (!binding) {
            return stale('items-mismatch')
        }
        const uploadFiles = filter(files, (file) => file.defCode === code && file.fileType === 'UPLOAD')
        if (isEmpty(uploadFiles)) {
            return stale('file-missing')
        }
        if (uploadFiles.length > 1) {
            return stale('file-ambiguous')
        }
        const current = uploadFiles[0]!
        const currentVersion = readVersion(current.version)
        const currentStorageKey = readStorageKey(current.storageKey)
        if (currentVersion === null || currentStorageKey === null) {
            return stale('file-metadata-missing')
        }
        if (currentVersion !== binding.version) {
            return stale('version-mismatch')
        }
        if (currentStorageKey !== binding.storageKey) {
            return stale('storage-key-mismatch')
        }
    }
    return {isFresh: true, reason: null}
}
