/**
 * 导入 / 导出向导的**文本草稿镜像**（刷新恢复）。
 *
 * <h2>口径</h2>
 * <ul>
 * <li>只存 <b>sessionStorage</b>：按页签、身份、任务隔离，刷新后在同页签恢复；</li>
 * <li>键必须带 {@code tenantId:userId} 指纹；身份缺失 = 不生成键、不持久化（不造无身份裸键）；</li>
 * <li>信封携带 {@code taskId} 与写入时间，读回时校验，旧任务的草稿不会被新任务误用；</li>
 * <li>写入失败（存储不可用 / 配额）返回 {@code false}，调用方必须如实告知用户
 *   本次刷新可能无法恢复，不得伪称“已保存草稿”。</li>
 * </ul>
 *
 * <p>为什么不用 localStorage：草稿是“这一次未提交的编辑”，跨页签/跨天恢复会给人
 * “打开就看到上次脏值”的困惑，也扩大敏感输入的驻留面。
 */

import { currentAiIdentity, identityFingerprint } from '@/utils/ai-identity'
import { logCaughtError } from '@/utils/log-caught-error'
import { isEmpty, isNumber, isObjectLike, isPlainObject, isString } from 'lodash'

export const WIZARD_DRAFT_PREFIX = 'cm.wizard.draft.'

/** 草稿种类（键里的稳定分段，不参与展示）。 */
export type WizardDraftKind = 'export-filter' | 'export-selection'

/** 读回的草稿信封。 */
export interface WizardDraftEnvelope<T> {
  taskId: string
  at: number
  value: T
  /** 写入时已知的 schema 版本（筛选草稿用于判断服务端是否已变化）。 */
  revision?: string | null
  /** 写入时已知的 schema 指纹（与 revision 一起判定草稿是否还适用）。 */
  fingerprint?: string | null
}

export interface WizardDraftExtras {
  revision?: string | null
  fingerprint?: string | null
}

function storage(): Storage | null {
  try {
    return globalThis.sessionStorage ?? null
  } catch (error) {
    logCaughtError(error, 'utils/wizard-drafts.ts:storage')
    return null
  }
}

/**
 * 草稿键；身份缺失 ⇒ {@code null}（不生成裸键、不持久化）。
 *
 * <p>形如 {@code cm.wizard.draft.<tenantId>:<userId>.<kind>.<taskId>}。
 */
export function wizardDraftKey(kind: WizardDraftKind, taskId: string): string | null {
  if (isEmpty(taskId)) {
    return null
  }
  const identity = currentAiIdentity()
  if (identity === null) {
    return null
  }
  return `${WIZARD_DRAFT_PREFIX}${identityFingerprint(identity)}.${kind}.${taskId}`
}

/** 写一笔草稿；返回是否真的写进 storage。 */
export function saveWizardDraft<T>(
    kind: WizardDraftKind,
    taskId: string,
    value: T,
    extras: WizardDraftExtras = {}
): boolean {
  const key = wizardDraftKey(kind, taskId)
  const target = storage()
  if (key === null || target === null) {
    return false
  }
  const envelope: WizardDraftEnvelope<T> = {
    taskId,
    at: Date.now(),
    value,
    ...(extras.revision === undefined ? {} : {revision: extras.revision}),
    ...(extras.fingerprint === undefined ? {} : {fingerprint: extras.fingerprint})
  }
  try {
    target.setItem(key, JSON.stringify(envelope))
    return true
  } catch (error) {
    logCaughtError(error, `wizard-draft:${key}`)
    return false
  }
}

/** 读一笔草稿；缺失 / 非法 / 任务不匹配一律 {@code null}。 */
export function loadWizardDraft<T>(
    kind: WizardDraftKind,
    taskId: string
): WizardDraftEnvelope<T> | null {
  const key = wizardDraftKey(kind, taskId)
  const target = storage()
  if (key === null || target === null) {
    return null
  }
  try {
    const raw = target.getItem(key)
    if (!isString(raw) || isObjectLike(raw) || isEmpty(raw)) {
      return null
    }
    const parsed: unknown = JSON.parse(raw)
    if (!isPlainObject(parsed)) {
      return null
    }
    const envelope = parsed as Partial<WizardDraftEnvelope<T>>
    if (envelope.taskId !== taskId || !('value' in envelope)) {
      return null
    }
    return {
      taskId,
      at: isNumber(envelope.at) ? envelope.at : 0,
      value: envelope.value as T,
      revision: envelope.revision ?? null,
      fingerprint: envelope.fingerprint ?? null
    }
  } catch (error) {
    logCaughtError(error, `wizard-draft:${key}`)
    return null
  }
}

/** 清一笔草稿（幂等）。 */
export function clearWizardDraft(kind: WizardDraftKind, taskId: string): void {
  const key = wizardDraftKey(kind, taskId)
  const target = storage()
  if (key === null || target === null) {
    return
  }
  try {
    target.removeItem(key)
  } catch (error) {
    logCaughtError(error, `wizard-draft:${key}`)
  }
}
