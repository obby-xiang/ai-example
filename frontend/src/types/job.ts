/**
 * 作业与校验问题契约。
 *
 * 核对源：backend/.../job/entity/Job.java、JobItem.java、ValidationIssue.java
 *         job/controller/JobController.java、job/service/JobService.java、JobProgressService.java
 */

/** 作业类型（Job.JobType）。 */
export type JobType = 'EXPORT' | 'PRECHECK' | 'IMPORT' | 'PUBLISH'

/** 作业状态（Job.JobStatus）。 */
export type JobStatus = 'PENDING' | 'RUNNING' | 'COMPLETED' | 'FAILED' | 'CANCELLED'

/** 作业条目状态：后端为自由字符串，取值 RUNNING/COMPLETED/FAILED/CANCELLED 等。 */
export type JobItemStatus = string

/**
 * 作业条目（每个配置项一条）。
 *
 * 进度口径（JobProgressService 注释）：job_items 承载**配置项级** processed/total，
 * 作业行 jobs 承载**行级** processed/total（字段名 progress/total），两者不混用。
 */
export interface JobItem {
  id?: number | string
  jobId: number | string
  defCode: string
  status: JobItemStatus
  processed: number
  total: number
}

/** 作业本体：progress/total 为**行级**口径。 */
export interface Job {
  id?: number | string
  taskId: number | string
  jobType: JobType
  status: JobStatus
  /** 已处理行数（行级） */
  progress: number
  /** 已知待处理行数（行级）；total 未知时按 -1 约定展示"处理中"（见 formatJobProgress） */
  total: number
  errorCount: number
  warningCount: number
  /** 结果 JSON 字符串 */
  resultJson?: string | null
  items: JobItem[]
  createdAt?: string
  startedAt?: string | null
  finishedAt?: string | null
}

/**
 * 发布差异摘要项原始响应（GET /api/jobs/{jobId}/diff）：仅含各配置项暂存行数。
 * 后端 Long 计数序列化为十进制字符串，同时兼容 number 输入；前端解析时统一归一为 number。
 */
export interface JobDiffSummaryItem {
  defCode: string
  rowCount: number | string
}

/** 归一化后的发布差异摘要项（rowCount 统一为 number）。 */
export interface NormalizedJobDiffSummaryItem {
  defCode: string
  rowCount: number
}

/** 发布差异摘要响应；暂存行明细通过分页接口按需读取。 */
export interface JobDiffSummary {
  items: JobDiffSummaryItem[]
}

/** 校验问题严重级（ValidationIssue.Severity）。 */
export type Severity = 'ERROR' | 'WARNING' | 'INFO'

/** 校验问题（预检查/导入/发布逐行问题）。 */
export interface ValidationIssue {
  id?: number | string
  jobId: number | string
  defCode: string
  rowKey?: string | null
  fieldCode?: string | null
  severity: Severity
  message: string
  rowIndex?: number | null
}

/** 取消作业的响应（DELETE /api/jobs/{jobId} 的 data）。 */
export interface JobCancelResult {
  jobId: number | string
}

/** 作业是否处于终态（终态作业取消 → 409 JOB_ALREADY_FINAL）。 */
export function isJobFinal(status: JobStatus): boolean {
  return status === 'COMPLETED' || status === 'FAILED' || status === 'CANCELLED'
}

/** 行级进度展示口径：total 未知（<=0）时不显示百分比。 */
export interface ProgressView {
  /** total 已知时 = processed/total*100，未知时 null */
  percent: number | null
  /** 展示文案：'处理中' 或 '处理中 123/456' */
  label: string
  /** 是否处于"总量未知"形态 */
  unknownTotal: boolean
}

/**
 * 行级进度 → 展示文案。
 *
 * total <= 0 表示总量未知（后端约定 -1）：只显示"处理中"，不显示百分比。
 */
export function formatJobProgress(progress: number, total: number): ProgressView {
  if (total <= 0) {
    return { percent: null, label: '处理中', unknownTotal: true }
  }
  const clamped = Math.max(0, Math.min(progress, total))
  const percent = Math.round((clamped / total) * 100)
  return { percent, label: `处理中 ${clamped}/${total}`, unknownTotal: false }
}
