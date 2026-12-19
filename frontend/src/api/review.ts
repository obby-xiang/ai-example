/** 复核域 client（ReviewController：/api/reviewers、/api/tasks/{id}/reviewer、/review/reject、/review/approve）。 */

import type { AxiosRequestConfig } from 'axios'
import { get, post } from './http'
import { withTestIdentity } from '@/utils/test-identity'
import type { Job } from '@/types/job'
import type { Task } from '@/types/task'

/** 复核候选人配置项（GET /api/reviewers）。 */
export interface Reviewer {
  id: string
  name: string
}

function reviewConfig(config: AxiosRequestConfig = {}): AxiosRequestConfig {
  return withTestIdentity(config)
}

/** 复核候选人列表。 */
export function listReviewers(config: AxiosRequestConfig = {}): Promise<Reviewer[]> {
  return get<Reviewer[]>('/reviewers', reviewConfig(config))
}

/** 分配复核人（当前用户为提交人，reviewerId 为指定复核人）。 */
export function assignReviewer(taskId: number | string, reviewerId: string | number, config: AxiosRequestConfig = {}): Promise<Task> {
  return post<Task>(`/tasks/${taskId}/reviewer`, { reviewerId }, reviewConfig(config))
}

/** 驳回复核（当前用户必须是指定复核人）。 */
export function rejectReview(taskId: number | string, reason?: string, config: AxiosRequestConfig = {}): Promise<Task> {
  const body = reason === undefined ? {} : { reason }
  return post<Task>(`/tasks/${taskId}/review/reject`, body, reviewConfig(config))
}

/** 通过复核并创建 PUBLISH 作业（成功返回新发布作业）。 */
export function approveReview(taskId: number | string, config: AxiosRequestConfig = {}): Promise<Job> {
  return post<Job>(`/tasks/${taskId}/review/approve`, undefined, reviewConfig(config))
}

export const reviewApi = {
  listReviewers,
  assignReviewer,
  rejectReview,
  approveReview
}
