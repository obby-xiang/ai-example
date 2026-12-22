import {logCaughtError} from '@/utils/log-caught-error'
import type {ExportJobInput} from './export-filter'
import type {JobType} from './job'
import type {ReviewFilter, ReviewStatus} from './review'
/**
 * 任务与任务条目契约。
 *
 * 核对源：backend/.../task/entity/Task.java、TaskItem.java、TaskFile.java
 *         task/controller/TaskController.java、TaskSummary.java
 */

/** 任务类型（Task.TaskType）。 */
export type TaskType = 'EXPORT' | 'IMPORT'

export interface TaskJobCreateRequest {
    jobType: JobType
    input?: ExportJobInput
}

/** 任务状态（Task.TaskStatus）。 */
export type TaskStatus = 'ACTIVE' | 'COMPLETED' | 'CANCELLED' | 'FAILED'

/**
 * 任务条目状态（TaskItem.status 为自由字符串，取值见后端注释）。
 * PENDING / READY / CHECKING / CHECKED / IMPORTING / IMPORTED / PUBLISHING / PUBLISHED / FAILED
 */
export type TaskItemStatus =
    | 'PENDING'
    | 'READY'
    | 'CHECKING'
    | 'CHECKED'
    | 'IMPORTING'
    | 'IMPORTED'
    | 'PUBLISHING'
    | 'PUBLISHED'
    | 'FAILED'

/** 导入模式（settingsJson.importMode）。 */
export type ImportMode = 'MERGE' | 'REPLACE'

/**
 * 任务步骤 key（与后端 @ToolScope 的 task:<type>/<step> 标签一致）。
 * EXPORT: SELECT_DEFS → EXPORT（完成态 DONE）
 * IMPORT: UPLOAD → PRECHECK → REVIEW → PUBLISH（完成态 DONE）
 */
export const TaskSteps = {
    EXPORT: ['SELECT_DEFS', 'EXPORT'],
    IMPORT: ['UPLOAD', 'PRECHECK', 'REVIEW', 'PUBLISH'],
    DONE: 'DONE'
} as const

export type ExportStep = (typeof TaskSteps.EXPORT)[number]
export type ImportStep = (typeof TaskSteps.IMPORT)[number]
/** 后端 currentStep 为自由字符串，故联合类型保留 string 分支 */
export type TaskStep = ExportStep | ImportStep | 'DONE' | (string & {})

/** 任务条目（一个任务选中的配置项）。 */
export interface TaskItem {
    id?: number | string
    taskId: number | string
    defCode: string
    sortOrder: number
    status: TaskItemStatus | string
}

/** 任务本体。 */
export interface Task {
    id?: number | string
    type: TaskType
    title: string
    /** 当前步骤 key，如 SELECT_DEFS / UPLOAD / DONE */
    currentStep: TaskStep
    status: TaskStatus
    /** 任务级设置的 JSON 字符串（含 importMode） */
    settingsJson?: string | null
    /** 复核相关字段（后端 @JsonInclude(NON_NULL)，未分配时省略） */
    reviewerId?: number | string | null
    reviewerName?: string | null
    reviewStatus?: ReviewStatus | null
    reviewedAt?: string | null
    rejectReason?: string | null
    rejectedAt?: string | null
    rejectedImportJobId?: number | string | null
    submitterId?: number | string | null
    reviewPrecheckJobId?: number | string | null
    reviewImportJobId?: number | string | null
    /** 乐观锁版本（@Version Long，十进制字符串） */
    version?: string
    items: TaskItem[]
    createdAt?: string
    updatedAt?: string
}

/** 任务文件（上传件 / 导出结果 / 模板）。 */
export interface TaskFile {
    id?: number | string
    taskId: number | string
    defCode: string
    /** TEMPLATE / UPLOAD / EXPORT */
    fileType: 'TEMPLATE' | 'UPLOAD' | 'EXPORT' | string
    fileName?: string | null
    rowCount?: number | null
    /** @Version Long，十进制字符串 */
    version?: string
    /** 不可变文件存储键（预检绑定摘要与当前文件比对用） */
    storageKey?: string | null
    /** 来源上传文件 id（第一段上传返回；同页 UNKNOWN 对账与提交值身份，不用于草稿恢复） */
    uploadFileId?: string | null
    createdAt?: string
    updatedAt?: string
}

/** 任务列表摘要（后端 record TaskSummary(Task task, int itemCount, int fileCount, Job latestJob)）。 */
export interface TaskSummary {
    task: Task
    itemCount: number
    fileCount: number
    /** 最新作业（可能为空数组时的 null） */
    latestJob: import('./job').Job | null
}

/** 任务列表查询参数（后端 TaskController /api/tasks）。 */
export interface TaskListQuery {
    type?: TaskType
    status?: TaskStatus
    keyword?: string
    /** 后端跨分页过滤：PENDING_MINE = 待当前测试身份复核 */
    review?: ReviewFilter
    page?: number
    size?: number
}

/** 任务详情概览（/api/tasks/{id}/overview 的 data）。 */
export interface TaskOverview {
    task: Task
    jobs: import('./job').Job[]
    files: TaskFile[]
}

/**
 * 读取任务是否已持久化过配置项选择（`settingsJson.selectionInitialized`）。
 *
 * 只反映服务端事实；非空条目本身也代表已持久化，由调用方一并判断。
 */
export function isSelectionInitialized(task: Pick<Task, 'settingsJson'>): boolean {
  if (!task.settingsJson) {
    return false
  }
  try {
    const parsed = JSON.parse(task.settingsJson) as { selectionInitialized?: unknown }
    return parsed.selectionInitialized === true
  } catch (error) {
    logCaughtError(error, 'types/task.ts:150')
    return false
  }
}

/** 读取任务级设置里的导入模式。 */
export function readImportMode(task: Pick<Task, 'settingsJson'>): ImportMode | null {
    if (!task.settingsJson) {
        return null
    }
    try {
        const parsed = JSON.parse(task.settingsJson) as { importMode?: string }
        return parsed.importMode === 'MERGE' || parsed.importMode === 'REPLACE' ? parsed.importMode : null
    } catch (error) {
        logCaughtError(error, 'types/task.ts:145')
        return null
    }
}
