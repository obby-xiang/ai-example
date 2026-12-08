import type {ChatMessage} from '@/types/ai'

/**
 * 赞踩的身份键（面板显示 Map 与 POST 上报共用同一口径）：
 * 稳定 `messageId` 优先；`runId` 已到但 `messageId` 尚未落定时派生同形态
 * `assistant-{runId}`（start 帧稳定后键不变）；无 runId 的历史条目才退回展示 id。
 */
export function feedbackMessageId(message: Pick<ChatMessage, 'id' | 'messageId' | 'runId'>): string {
  if (message.messageId !== undefined && message.messageId !== '') {
    return message.messageId
  }
  if (message.runId !== undefined && message.runId !== '') {
    return `assistant-${message.runId}`
  }
  return message.id
}
