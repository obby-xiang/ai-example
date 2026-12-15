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
