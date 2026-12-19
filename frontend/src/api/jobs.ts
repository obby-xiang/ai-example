/** 作业域 client（JobController：/api/tasks/{id}/jobs、/api/jobs/{id}）。 */

import type { AxiosRequestConfig } from 'axios'
import { del, get, post } from './http'
import type { PageResult } from '@/types/api'
import type { ConfigStagingRow } from '@/types/data'
import type { Job, JobCancelResult, JobType, ValidationIssue } from '@/types/job'
import type { TaskJobCreateRequest } from '@/types/task'

/** 创建并启动作业（201；执行在事务提交后异步开始）。 */
export function createJob(taskId: number | string, jobType: JobType, config: AxiosRequestConfig = {}): Promise<Job> {
  const request: TaskJobCreateRequest = { jobType }
  return post<Job>(`/tasks/${taskId}/jobs`, request, config)
}

/** 任务的全部作业（createdAt DESC, id DESC）。 */
export function listJobs(taskId: number | string, config: AxiosRequestConfig = {}): Promise<Job[]> {
  return get<Job[]>(`/tasks/${taskId}/jobs`, config)
}

/** 单作业快照（行级 progress/total）。 */
export function getJob(jobId: number | string, config: AxiosRequestConfig = {}): Promise<Job> {
  return get<Job>(`/jobs/${jobId}`, config)
}

/** 取消作业；已终态 → 409 JOB_ALREADY_FINAL（响应体带 code）。 */
export function cancelJob(jobId: number | string, config: AxiosRequestConfig = {}): Promise<JobCancelResult> {
  return del<JobCancelResult>(`/jobs/${jobId}`, config)
}

/** 校验问题分页（发布冲突的异步形态全靠它给文案）。 */
export function getIssues(jobId: number | string, page = 0, size = 50, config: AxiosRequestConfig = {}): Promise<PageResult<ValidationIssue>> {
  return get<PageResult<ValidationIssue>>(`/jobs/${jobId}/issues`, { ...config, params: { page, size } })
}

/** 发布差异（暂存行列表）。 */
export function getDiff(jobId: number | string, config: AxiosRequestConfig = {}): Promise<ConfigStagingRow[]> {
  return get<ConfigStagingRow[]>(`/jobs/${jobId}/diff`, config)
}

export const jobsApi = {
  createJob,
  listJobs,
  getJob,
  cancelJob,
  getIssues,
  getDiff
}
