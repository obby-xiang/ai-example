import {isEmpty, isNil, isPlainObject} from 'lodash'
import type {ChatMessage} from '@/types/ai'
import type {AiIdentity} from '@/utils/ai-identity'
import {toTaskIdText} from '@/utils/task-id'

/** 赞踩本地覆盖的评分值：1 赞、-1 踩、0 取消（取消也要保存，防历史旧评分回跳）。 */
export type FeedbackRating = 1 | -1 | 0

/** 页签缓存的键前缀；键形 `ai-feedback:<tenantId>:<userId>:<sessionId>`。 */
const FEEDBACK_STORAGE_PREFIX = 'ai-feedback:'

function isFeedbackRating(value: unknown): value is FeedbackRating {
  return value === 1 || value === -1 || value === 0
}

/**
 * 身份与会话的归一现场键（`tenantId:userId:sessionId`）；任一段缺失/非法 ⇒ null。
 *
 * <p>缓存键与面板的“每消息操作代次”共用这份归一，保证两处对“同一现场”的判定完全一致。
 */
export function feedbackSiteKey(
  identity: Pick<AiIdentity, 'tenantId' | 'userId'> | null | undefined,
  sessionId: string | null | undefined
): string | null {
  if (isNil(identity)) {
    return null
  }
  const tenantId = toTaskIdText(identity.tenantId)
  const userId = toTaskIdText(identity.userId)
  const session = toTaskIdText(sessionId)
  if (isNil(tenantId) || isNil(userId) || isNil(session)) {
    return null
  }
  return `${tenantId}:${userId}:${session}`
}

/**
 * 当前身份与会话对应的缓存键；身份或会话缺失/非法（尚未接入目录、未发号）⇒ null。
 *
 * <p>三段都经 {@link toTaskIdText} 归一到十进制字符串（身份允许 number 夹具），缺一不可：
 * 只按会话隔离会让不同租户/用户复用同一会话号时串状态；不按会话隔离则新建对话后
 * `history-N` 这类展示 id 会带回上一轮选中。
 */
function feedbackStorageKey(
  identity: Pick<AiIdentity, 'tenantId' | 'userId'> | null | undefined,
  sessionId: string | null | undefined
): string | null {
  const site = feedbackSiteKey(identity, sessionId)
  return isNil(site) ? null : `${FEEDBACK_STORAGE_PREFIX}${site}`
}

/**
 * 读取该身份与会话的页签缓存（不可变新 Map；缺失/非法内容/存储异常一律返回空 Map）。
 *
 * <p>缓存只是刷新期间的展示覆盖层：Redis 历史仍是评价事实源，读写失败退回内存态，
 * 不影响对话与上报。
 */
export function readFeedbackCache(
  identity: Pick<AiIdentity, 'tenantId' | 'userId'> | null | undefined,
  sessionId: string | null | undefined
): Map<string, FeedbackRating> {
  const cached = new Map<string, FeedbackRating>()
  const key = feedbackStorageKey(identity, sessionId)
  if (key === null) {
    return cached
  }
  let raw: string | null = null
  try {
    raw = window.sessionStorage.getItem(key)
  } catch (error) {
    console.warn('[ui] feedback cache read failed', error instanceof Error ? error.name : typeof error)
    return cached
  }
  if (raw === null) {
    return cached
  }
  let parsed: unknown
  try {
    parsed = JSON.parse(raw)
  } catch (error) {
    console.warn('[ui] feedback cache parse failed', error instanceof Error ? error.name : typeof error)
    return cached
  }
  if (!isPlainObject(parsed)) {
    return cached
  }
  for (const [messageId, rating] of Object.entries(parsed as Record<string, unknown>)) {
    if (!isEmpty(messageId) && isFeedbackRating(rating)) {
      cached.set(messageId, rating)
    }
  }
  return cached
}

/**
 * 把当前覆盖层写回该身份与会话的页签缓存；空覆盖层删除键，存储异常静默保留内存态。
 */
export function writeFeedbackCache(
  identity: Pick<AiIdentity, 'tenantId' | 'userId'> | null | undefined,
  sessionId: string | null | undefined,
  ratings: Map<string, FeedbackRating>
): void {
  const key = feedbackStorageKey(identity, sessionId)
  if (key === null) {
    return
  }
  const payload: Record<string, FeedbackRating> = {}
  ratings.forEach((rating, messageId) => {
    if (!isEmpty(messageId) && isFeedbackRating(rating)) {
      payload[messageId] = rating
    }
  })
  try {
    if (isEmpty(payload)) {
      window.sessionStorage.removeItem(key)
      return
    }
    window.sessionStorage.setItem(key, JSON.stringify(payload))
  } catch (error) {
    console.warn('[ui] feedback cache write failed', error instanceof Error ? error.name : typeof error)
  }
}

/** 身份/会话切换时清空旧现场的赞踩缓存（只删精确现场键，不整份 clear）。 */
export function clearFeedbackCache(
  identity: Pick<AiIdentity, 'tenantId' | 'userId'> | null | undefined,
  sessionId: string | null | undefined
): void {
  const key = feedbackStorageKey(identity, sessionId)
  if (key === null) {
    return
  }
  try {
    window.sessionStorage.removeItem(key)
  } catch (error) {
    console.warn('[ui] feedback cache clear failed', error instanceof Error ? error.name : typeof error)
  }
}

/**
 * 失败回滚：仅当旧缓存里该消息仍是本次点击写入的乐观值，才把它改回点击前值（或删除）。
 *
 * <p>条件读改写：同一键上的后续点击已写入别的值时本次回滚直接放弃；其他消息的键不受影响。
 * 这样即便回包已跨身份/会话，也不会把旧现场灌进新现场，更不会覆盖后续操作。
 */
export function rollbackFeedbackCache(
  identity: Pick<AiIdentity, 'tenantId' | 'userId'> | null | undefined,
  sessionId: string | null | undefined,
  messageId: string,
  optimistic: FeedbackRating,
  previous: FeedbackRating | null
): void {
  const key = feedbackStorageKey(identity, sessionId)
  if (key === null) {
    return
  }
  const cached = readFeedbackCache(identity, sessionId)
  if (cached.get(messageId) !== optimistic) {
    return
  }
  if (isNil(previous)) {
    cached.delete(messageId)
  } else {
    cached.set(messageId, previous)
  }
  writeFeedbackCache(identity, sessionId, cached)
}

/**
 * 归一化服务端只读 feedback 响应（`messageId→rating`）为本地覆盖层。
 *
 * <p>兼容裸对象、Map、`{feedbacks}`/`{data}` 信封与 `{messageId,rating}` 数组；只接受 1/-1，
 * 其它值（含取消 0、脏数据）一律丢弃，避免把未知值写进缓存或面板。
 */
export function normalizeFeedbackRatings(raw: unknown): Map<string, FeedbackRating> {
  const normalized = new Map<string, FeedbackRating>()
  const absorb = (value: unknown): void => {
    if (value instanceof Map) {
      value.forEach((rating, messageId) => {
        if (typeof messageId === 'string' && !isEmpty(messageId) && (rating === 1 || rating === -1)) {
          normalized.set(messageId, rating)
        }
      })
      return
    }
    if (Array.isArray(value)) {
      for (const item of value) {
        if (!isPlainObject(item)) {
          continue
        }
        const itemRecord = item as Record<string, unknown>
        const messageId = itemRecord.messageId
        const rating = itemRecord.rating
        if (typeof messageId === 'string' && !isEmpty(messageId) && (rating === 1 || rating === -1)) {
          normalized.set(messageId, rating as FeedbackRating)
        }
      }
      return
    }
    if (!isPlainObject(value)) {
      return
    }
    const record = value as Record<string, unknown>
    if (isPlainObject(record.feedbacks)) {
      absorb(record.feedbacks)
      return
    }
    if (isPlainObject(record.data)) {
      absorb(record.data)
      return
    }
    for (const [messageId, rating] of Object.entries(record)) {
      if (!isEmpty(messageId) && (rating === 1 || rating === -1)) {
        normalized.set(messageId, rating as FeedbackRating)
      }
    }
  }
  absorb(raw)
  return normalized
}

/**
 * 赞踩的身份键（面板显示 Map 与 POST 上报共用同一口径）：
 * 稳定 `messageId` 优先；`runId` 已到但 `messageId` 尚未落定时派生同形态
 * `assistant-{runId}`（start 帧稳定后键不变）；无 runId 的历史条目才退回展示 id。
 */
export function feedbackMessageId(message: Pick<ChatMessage, 'id' | 'messageId' | 'runId'>): string {
  if (message.messageId !== undefined && !isEmpty(message.messageId)) {
    return message.messageId
  }
  if (message.runId !== undefined && !isEmpty(message.runId)) {
    return `assistant-${message.runId}`
  }
  return message.id
}
