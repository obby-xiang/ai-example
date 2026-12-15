import * as partsRaw from '@/utils/parts'
import type { SseFrame } from '@/types/sse'
import { withChatWireBase, type TestChatFrame } from './d21-wire-fixture'

export * from '@/utils/parts'

export function applyFrameToParts(
  message: Parameters<typeof partsRaw.applyFrameToParts>[0],
  frame: TestChatFrame
): ReturnType<typeof partsRaw.applyFrameToParts> {
  return partsRaw.applyFrameToParts(message, withChatWireBase(frame) as SseFrame as Parameters<typeof partsRaw.applyFrameToParts>[1])
}
