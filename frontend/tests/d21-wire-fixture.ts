/**
 * D21 测试辅助：非生产解析器、仅直接 store/parts 单测辅助，不构成旧协议兼容。
 * 该夹具允许直接 store/parts 单测调用侧省略 /chat 基础字段并注入测试值；
 * 真实 SSE/API 解析 wire fixture 必须显式携带 tabId/conversationId/version，不能依赖本辅助。
 */
import type { SseFrame, SseFrameBase } from '@/types/sse'

type ChatFrameBaseKey = 'tabId' | 'conversationId' | 'version'

export type TestChatFrame = SseFrame extends infer Frame
  ? Frame extends SseFrameBase
    ? Omit<Frame, ChatFrameBaseKey> & Partial<Pick<SseFrameBase, ChatFrameBaseKey>>
    : never
  : never

export function withChatWireBase(frame: TestChatFrame): SseFrame {
  return {
    tabId: null,
    conversationId: 'conv-test',
    version: 1,
    ...(frame as unknown as Record<string, unknown>)
  } as unknown as SseFrame
}
