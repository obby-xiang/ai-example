/** 导入任务复核契约（与后端 ReviewStatus / Reviewer / GET /api/tasks?review= 对齐）。 */

export type ReviewStatus = 'PENDING_REVIEW' | 'APPROVED' | 'REJECTED'

/** 复核候选人（后端应用配置，id 为字符串形式）。 */
export interface Reviewer {
  id: string
  name: string
}

/** 任务中心“待我复核”后端过滤值。 */
export type ReviewFilter = 'PENDING_MINE'
