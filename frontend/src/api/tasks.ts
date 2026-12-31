/** 任务域 client（/api/tasks）。 */

import { endsWith, isEmpty, toLower } from 'lodash'
import type { AxiosRequestConfig } from 'axios'
import { del, get, getBlob, post, put, upload } from './http'
import type { PageResult } from '@/types/api'
import type { Job, JobType } from '@/types/job'
import type { TaskListQuery, Task, TaskFile, TaskSummary } from '@/types/task'


/** 任务列表：type/status/keyword 过滤 + 分页（后端 createdAt DESC, id DESC）。 */
export function listTasks(params: TaskListQuery = {}, config: AxiosRequestConfig = {}): Promise<PageResult<TaskSummary>> {
  return get<PageResult<TaskSummary>>('/tasks', { ...config, params })
}

/** 任务详情（含 items）。 */
export function getTask(id: number | string, config: AxiosRequestConfig = {}): Promise<Task> {
  return get<Task>(`/tasks/${id}`, config)
}

/** 创建任务（201；默认步骤 EXPORT→SELECT_DEFS / IMPORT→UPLOAD）。 */
export function createTask(type: 'EXPORT' | 'IMPORT', title?: string, config: AxiosRequestConfig = {}): Promise<Task> {
  return post<Task>('/tasks', title === undefined ? { type } : { type, title }, config)
}

/** 删除任务（级联清理作业/条目/问题/暂存/文件，S4.3b⑦）。 */
export function deleteTask(id: number | string, config: AxiosRequestConfig = {}): Promise<void> {
  return del<void>(`/tasks/${id}`, config)
}

/** 选择配置项（清空重选语义）。 */
export function selectDefs(id: number | string, defCodes: string[], config: AxiosRequestConfig = {}): Promise<Task> {
  return post<Task>(`/tasks/${id}/select-defs`, { defCodes }, config)
}

/** 跳转步骤（currentStep 白名单由后端与工具标签共同约束）。 */
export function goToStep(id: number | string, step: string, config: AxiosRequestConfig = {}): Promise<Task> {
  return put<Task>(`/tasks/${id}/step`, { step }, config)
}

/** 设置导入模式（MERGE/REPLACE，非法值后端 400）。 */
export function setImportMode(id: number | string, mode: 'MERGE' | 'REPLACE', config: AxiosRequestConfig = {}): Promise<Task> {
  return put<Task>(`/tasks/${id}/import-mode`, { mode }, config)
}

/** 任务文件列表。 */
export function getFiles(id: number | string, config: AxiosRequestConfig = {}): Promise<TaskFile[]> {
  return get<TaskFile[]>(`/tasks/${id}/files`, config)
}

/** 配置上传的类型标识（PLAN §4.2）。 */
export type TaskFileUploadKind = 'EXCEL' | 'ZIP'

/** 配置文件上传结果（保留既有 `uploadFile` 返回外观；`fileId` 为来源上传文件标识）。 */
export interface TaskFileUploadResult {
  defCode?: string
  fileName?: string
  /** 来源上传文件 id（第一段 POST /api/files 返回，与 TaskFile.uploadFileId 同源）。 */
  fileId?: string
  matchedFiles: Array<{ defCode: string; fileName: string }>
  unmatchedFiles?: string[]
  count: number
}

/** 两段上传的进度钩子：第一段取到 `fileId` 后、第二段发出前回调（用于 UNKNOWN 对账身份）。 */
export interface TaskFileUploadHooks {
  onFileId?: (fileId: string) => void
}

/**
 * 按扩展名决定配置上传的 kind（单配置 / 多配置 Excel 都是 EXCEL，压缩包是 ZIP）。
 * 扩展名比较大小写不敏感；其余类型交给后端按既有匹配规则裁决。
 */
export function uploadFileKindOf(fileName: string): TaskFileUploadKind {
  return endsWith(toLower(fileName), '.zip') ? 'ZIP' : 'EXCEL'
}

/**
 * 通用上传第一段：`POST /api/files`（multipart 单文件）→ 不透明字符串 `fileId`。
 *
 * <p>后端只有在物理文件与元数据都写入成功后才返回 fileId；这里只做形态收口，
 * 空值/非字符串一律拒绝（不把不可用的 id 送进第二段）。
 */
export async function uploadToFileStorage(file: File, config: AxiosRequestConfig = {}): Promise<string> {
  const form = new FormData()
  form.append('file', file)
  const raw: unknown = await upload<unknown>('/files', form, config)
  if (typeof raw !== 'string' || raw === '') {
    // 技术异常消息固定英文（只进日志/诊断）；用户可见文案由调用方按 i18n 映射。
    throw new Error('Upload service returned no file id')
  }
  return raw
}

/**
 * 上传文件（.xlsx 或 .zip）：**两段上传**（PLAN §4.2）。
 *
 * <p>保留既有调用外观 `uploadFile(taskId, file, defCodes)`；内部固定先 `POST /api/files`
 * 取字符串 `fileId`，再 `POST /api/tasks/{taskId}/files/upload` 以 JSON
 * `{ kind, fileIds, defCodes }` 完成配置上传，不再有 multipart 旁路。
 *
 * <p>`defCodes` = 页面此刻的草案选择集，随第二段携带：后端按这批编码做文件名匹配，
 * 因此上传不需要先 `POST /select-defs`（选择集的提交点是"下一步"、「保存草稿」以及
 * 打开独立 Excel 编辑页前，不是上传）。
 * 该参数是必填契约，缺失/空集合会被后端按 400 拒绝；调用方必须先确保已勾选配置项。
 */
export async function uploadFile(
  id: number | string,
  file: File,
  defCodes: readonly string[],
  config: AxiosRequestConfig = {},
  hooks?: TaskFileUploadHooks
): Promise<TaskFileUploadResult> {
  const fileId = await uploadToFileStorage(file, config)
  hooks?.onFileId?.(fileId)
  const result = await post<TaskFileUploadResult>(
    `/tasks/${id}/files/upload`,
    { kind: uploadFileKindOf(file.name), fileIds: [fileId], defCodes: [...defCodes] },
    config
  )
  const resolved = typeof result?.fileId === 'string' && result.fileId !== '' ? result.fileId : fileId
  return {...result, fileId: resolved}
}

/** 下载单个配置的文件（xlsx 字节流；EXPORT 优先，回退 UPLOAD）。 */
export function downloadFile(id: number | string, defCode: string, config: AxiosRequestConfig = {}): Promise<Blob> {
  return getBlob(`/tasks/${id}/files/${encodeURIComponent(defCode)}`, config)
}

/** 直接写回文件字节（在线编辑保存）。 */
export function saveFile(id: number | string, defCode: string, data: ArrayBuffer, config: AxiosRequestConfig = {}): Promise<void> {
  return put<void>(`/tasks/${id}/files/${encodeURIComponent(defCode)}`, data, {
    ...config,
    headers: { 'Content-Type': 'application/octet-stream', ...(config.headers ?? {}) }
  })
}

/**
 * 下载指定配置的 UPLOAD 文件（仅 UPLOAD，禁止回退 EXPORT）。
 *
 * <p>后端 Task A 契约：`GET /api/tasks/{taskId}/files/{defCode}/upload` 只读 UPLOAD，
 * 不存在 UPLOAD 记录时按缺失处理；前端独立 Excel 编辑页只走本接口。
 */
export function downloadUploadFile(id: number | string, defCode: string, config: AxiosRequestConfig = {}): Promise<Blob> {
  return getBlob(`/tasks/${id}/files/${encodeURIComponent(defCode)}/upload`, config)
}

/**
 * 写回指定配置的 UPLOAD 文件（仅写 UPLOAD，不创建/写入 EXPORT）。
 *
 * <p>后端 Task A 契约：`PUT /api/tasks/{taskId}/files/{defCode}/upload`；UPLOAD 记录不存在时
 * 后端按缺失处理并拒绝，不得新建 EXPORT 或把 UPLOAD 内容写入 EXPORT。若后端接口尚未合入，
 * 本函数仍按该契约封装，页面通过缺 UPLOAD 提示与禁用保存避免伪保存。
 */
export function saveUploadFile(id: number | string, defCode: string, data: ArrayBuffer, config: AxiosRequestConfig = {}): Promise<void> {
  return put<void>(`/tasks/${id}/files/${encodeURIComponent(defCode)}/upload`, data, {
    ...config,
    headers: { 'Content-Type': 'application/octet-stream', ...(config.headers ?? {}) }
  })
}

/** 下载全部导出/上传文件（zip）。 */
export function downloadAllFiles(id: number | string, config: AxiosRequestConfig = {}): Promise<Blob> {
  return getBlob(`/tasks/${id}/files/download-all`, config)
}

/** 下载勾选的文件（单个 xlsx 或 zip）。 */
export function downloadSelected(id: number | string, codes: string[], config: AxiosRequestConfig = {}): Promise<Blob> {
  return getBlob(`/tasks/${id}/files/download`, { ...config, params: { codes } })
}

/** 下载导入模板（单个 xlsx 或 zip）。 */
export function downloadTemplates(id: number | string, codes?: string[], config: AxiosRequestConfig = {}): Promise<Blob> {
  if (isEmpty(codes)) {
    return getBlob(`/tasks/${id}/files/templates`, isEmpty(config) ? undefined : config)
  }
  return getBlob(`/tasks/${id}/files/templates`, { ...config, params: { codes } })
}

export const tasksApi = {
  listTasks,
  getTask,
  createTask,
  deleteTask,
  selectDefs,
  goToStep,
  setImportMode,
  getFiles,
  uploadFile,
  uploadToFileStorage,
  downloadFile,
  saveFile,
  downloadUploadFile,
  saveUploadFile,
  downloadAllFiles,
  downloadSelected,
  downloadTemplates
}


/** 便捷类型出口（供 store 使用）。 */
export type { Job, JobType, Task, TaskFile, TaskSummary }
