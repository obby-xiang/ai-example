/**
 * `ImportPrepareSubmission` 严格形状解析（只读卡恢复与确认请求共用的唯一校验口）。
 *
 * <p>白名单之外的字段（`contentBase64`、`File`、状态/错误、`localId`/`order`、`unmatchedFiles` 等）、
 * 缺字段、坏数组或错误类型一律拒绝（返回 `null`），不恢复、不用于只读卡。
 */
import {every, first, includes, isArray, isFinite, isPlainObject, keys, size, trim, uniq} from 'lodash'
import {logCaughtError} from '@/utils/log-caught-error'
import type {
  ImportPrepareCandidate,
  ImportPrepareSubmission,
  ImportPrepareSubmissionFile,
  ImportPrepareSubmissionServerFile
} from '@/types/ai'

const ROOT_KEYS = ['mode', 'defCodes', 'files', 'serverFiles'] as const

const CANDIDATE_ROOT_KEYS = ['attempt', 'mode', 'defCodes', 'files'] as const

const ATTEMPT_PATTERN = /^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$/
const FILE_KEYS = ['fileId', 'uploadFileId', 'fileName', 'size', 'type', 'coveredDefCodes'] as const
const SERVER_FILE_KEYS = ['defCode', 'fileName', 'fileType', 'storageKey'] as const

function hasOnlyKeys(value: Record<string, unknown>, allowed: readonly string[]): boolean {
  return every(keys(value), (key) => includes(allowed, key))
}

function textOf(value: unknown): string | null {
  if (typeof value !== 'string') {
    return null
  }
  const text = trim(value)
  return text === '' ? null : text
}

function codeListOf(value: unknown): string[] | null {
  if (!isArray(value) || size(value) === 0) {
    return null
  }
  const codes: string[] = []
  for (const item of value) {
    const code = textOf(item)
    if (code === null) {
      return null
    }
    codes.push(code)
  }
  return size(uniq(codes)) === size(codes) ? codes : null
}

function parseSubmissionFile(value: unknown): ImportPrepareSubmissionFile | null {
  if (!isPlainObject(value)) {
    return null
  }
  const record = value as Record<string, unknown>
  if (!hasOnlyKeys(record, FILE_KEYS)) {
    return null
  }
  const fileId = record.fileId === undefined ? null : textOf(record.fileId)
  const uploadFileId = record.uploadFileId === undefined ? null : textOf(record.uploadFileId)
  if (fileId === null && uploadFileId === null) {
    return null
  }
  if (fileId !== null && uploadFileId !== null && fileId !== uploadFileId) {
    return null
  }
  const fileName = textOf(record.fileName)
  const type = textOf(record.type)
  const coveredDefCodes = codeListOf(record.coveredDefCodes)
  if (fileName === null || type === null || coveredDefCodes === null) {
    return null
  }
  const sizeValue = record.size
  if (sizeValue !== undefined && (!isFinite(sizeValue) || (sizeValue as number) < 0)) {
    return null
  }
  return {
    ...(fileId !== null ? {fileId} : {}),
    ...(uploadFileId !== null ? {uploadFileId} : {}),
    fileName,
    ...(sizeValue !== undefined ? {size: sizeValue as number} : {}),
    type,
    coveredDefCodes
  }
}

function parseServerFile(value: unknown): ImportPrepareSubmissionServerFile | null {
  if (!isPlainObject(value)) {
    return null
  }
  const record = value as Record<string, unknown>
  if (!hasOnlyKeys(record, SERVER_FILE_KEYS)) {
    return null
  }
  const defCode = textOf(record.defCode)
  const fileName = textOf(record.fileName)
  const fileType = textOf(record.fileType)
  const storageKey = textOf(record.storageKey)
  if (defCode === null || fileName === null || fileType === null || storageKey === null) {
    return null
  }
  return {defCode, fileName, fileType, storageKey}
}

function parseArray<T>(value: unknown, parseItem: (item: unknown) => T | null): T[] | null {
  if (!isArray(value) || size(value) === 0) {
    return null
  }
  const items: T[] = []
  for (const item of value) {
    const parsed = parseItem(item)
    if (parsed === null) {
      return null
    }
    items.push(parsed)
  }
  return items
}

function parseObject(value: unknown): Record<string, unknown> | null {
  if (typeof value === 'string') {
    try {
      const parsed: unknown = JSON.parse(value)
      return isPlainObject(parsed) ? parsed as Record<string, unknown> : null
    } catch (error) {
      logCaughtError(error, 'utils/import-prepare-submission.ts:parse')
      return null
    }
  }
  return isPlainObject(value) ? value as Record<string, unknown> : null
}

/**
 * 严格解析导入准备提交值：形状不完整、数组/类型错误、含白名单外字段或覆盖关系不一致时返回 `null`。
 */
export function parseImportPrepareSubmission(value: unknown): ImportPrepareSubmission | null {
  const record = parseObject(value)
  if (record === null || !hasOnlyKeys(record, ROOT_KEYS)) {
    return null
  }
  const mode = record.mode
  if (mode !== 'EXCEL' && mode !== 'ZIP') {
    return null
  }
  const defCodes = codeListOf(record.defCodes)
  const files = parseArray(record.files, parseSubmissionFile)
  const serverFiles = parseArray(record.serverFiles, parseServerFile)
  if (defCodes === null || files === null || serverFiles === null) {
    return null
  }
  const selected = new Set(defCodes)
  const serverCodes = new Set(serverFiles.map((item) => item.defCode))
  if (size(serverCodes) !== size(selected) || !every(defCodes, (code) => serverCodes.has(code))) {
    return null
  }
  const covered = new Set<string>()
  for (const file of files) {
    const fileCovered = new Set(file.coveredDefCodes)
    if (size(fileCovered) !== size(file.coveredDefCodes)) {
      return null
    }
    for (const code of file.coveredDefCodes) {
      if (!selected.has(code) || covered.has(code)) {
        return null
      }
      covered.add(code)
    }
  }
  if (size(covered) !== size(selected)) {
    return null
  }
  if (mode === 'ZIP') {
    const zipFile = first(files)
    if (size(files) !== 1 || size(zipFile?.coveredDefCodes ?? []) !== size(selected)) {
      return null
    }
  }
  return {mode, defCodes, files, serverFiles}
}

function parseCandidateFile(value: unknown): ImportPrepareSubmissionFile | null {
  if (!isPlainObject(value)) {
    return null
  }
  const record = value as Record<string, unknown>
  if (!hasOnlyKeys(record, FILE_KEYS)) {
    return null
  }
  const fileId = record.fileId === undefined ? null : textOf(record.fileId)
  const uploadFileId = record.uploadFileId === undefined ? null : textOf(record.uploadFileId)
  if (fileId === null && uploadFileId === null) {
    return null
  }
  if (fileId !== null && uploadFileId !== null && fileId !== uploadFileId) {
    return null
  }
  const fileName = textOf(record.fileName)
  const type = textOf(record.type)
  const coveredDefCodes = codeListOf(record.coveredDefCodes)
  if (fileName === null || type === null || coveredDefCodes === null) {
    return null
  }
  const sizeValue = record.size
  if (sizeValue !== undefined && (!isFinite(sizeValue) || (sizeValue as number) < 0)) {
    return null
  }
  return {
    ...(fileId !== null ? {fileId} : {}),
    ...(uploadFileId !== null ? {uploadFileId} : {}),
    fileName,
    ...(sizeValue !== undefined ? {size: sizeValue as number} : {}),
    type,
    coveredDefCodes
  }
}

/**
 * 严格解析导入准备提交候选（临时 fileId + attempt + mode + defCodes）：禁止 serverFiles/File/base64
 * 等正式值或本地字段；临时引用候选绝不作为只读提交快照恢复。
 */
export function parseImportPrepareCandidate(value: unknown): ImportPrepareCandidate | null {
  const record = parseObject(value)
  if (record === null || !hasOnlyKeys(record, CANDIDATE_ROOT_KEYS)) {
    return null
  }
  const attempt = textOf(record.attempt)
  const mode = record.mode
  const defCodes = codeListOf(record.defCodes)
  const files = parseArray(record.files, parseCandidateFile)
  if (attempt === null || !ATTEMPT_PATTERN.test(attempt)
      || (mode !== 'EXCEL' && mode !== 'ZIP') || defCodes === null || files === null) {
    return null
  }
  const selected = new Set(defCodes)
  const covered = new Set<string>()
  for (const file of files) {
    for (const code of file.coveredDefCodes) {
      if (!selected.has(code) || covered.has(code)) {
        return null
      }
      covered.add(code)
    }
  }
  if (size(covered) !== size(selected)) {
    return null
  }
  if (mode === 'ZIP') {
    if (size(files) !== 1 || size(files[0]?.coveredDefCodes ?? []) !== size(selected)) {
      return null
    }
  } else {
    if (size(files) !== size(defCodes) || !every(files, (file) => size(file.coveredDefCodes) === 1)) {
      return null
    }
  }
  return {attempt, mode, defCodes, files}
}
