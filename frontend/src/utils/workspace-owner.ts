import type { AiRunCurrentContext, AiRunCurrentEntry, ToolPart } from '@/types/ai'
import { toTaskIdText } from '@/utils/task-id'
import { logCaughtError } from '@/utils/log-caught-error'
import { isEmpty, isNil, isObjectLike, isString, trim } from 'lodash'

export interface WorkspaceOwnerEvidence {
  known: boolean
  taskId: string | null
}

interface PendingOwnerEvidence {
  name?: string
  arguments?: string | null
  args?: string
  preflight?: { target?: { taskId?: unknown } | null } | null
  target?: Record<string, unknown> | null
}

function pendingTaskId(candidate: PendingOwnerEvidence | null | undefined): string | null {
  if (isNil(candidate)) {
    return null
  }
  const direct = toTaskIdText(candidate.preflight?.target?.taskId) ?? toTaskIdText(candidate.target?.taskId)
  if (direct !== null) {
    return direct
  }
  const raw = candidate.arguments ?? candidate.args
  if (isString(raw) && !isObjectLike(raw) && !isEmpty(trim(raw))) {
    try {
      const parsed = JSON.parse(raw) as Record<string, unknown>
      return toTaskIdText(parsed.taskId) ?? toTaskIdText(parsed.draftTaskId)
    } catch (error) {
      logCaughtError(error, 'utils/workspace-owner.ts:31')
      return null
    }
  }
  return null
}

export function workspaceOwnerEvidence(
  snapshot: AiRunCurrentContext | undefined,
  ...candidates: Array<PendingOwnerEvidence | ToolPart | AiRunCurrentEntry | null | undefined>
): WorkspaceOwnerEvidence {
  const snapshotTaskId = toTaskIdText(snapshot?.taskId)
  if (snapshotTaskId !== null) {
    return { known: true, taskId: snapshotTaskId }
  }
  for (const candidate of candidates) {
    const taskId = pendingTaskId(candidate)
    if (taskId !== null) {
      return { known: true, taskId }
    }
    if (candidate?.name === 'create_task') {
      return { known: true, taskId: null }
    }
  }
  return { known: false, taskId: null }
}
