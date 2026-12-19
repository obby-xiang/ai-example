/** 任务域 client（/api/tasks）。 */

import { isEmpty } from 'lodash'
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

/**
 * 上传文件（.xlsx 或 .zip 批量）。
 *
 * <p>`defCodes` = 页面此刻的草案选择集，随同一个 multipart 请求携带：后端按这批编码做文件名
 * 匹配，因此上传不需要先 `POST /select-defs`（选择集的提交点是"下一步"、「保存草稿」以及
 * 打开独立 Excel 编辑页前，不是上传）。
 * 该参数是必填契约，缺失/空集合会被后端按 400 拒绝；调用方必须先确保已勾选配置项。
 */
export function uploadFile(id: number | string, file: File, defCodes: readonly string[], config: AxiosRequestConfig = {}): Promise<{
  defCode?: string
  fileName?: string
  matchedFiles: Array<{ defCode: string; fileName: string }>
  unmatchedFiles?: string[]
  count: number
}> {
  const form = new FormData()
  form.append('file', file)
  for (const code of defCodes) {
    form.append('defCodes', code)
  }
  return upload(`/tasks/${id}/files/upload`, form, config)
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
