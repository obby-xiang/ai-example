/**
 * D21 测试辅助：非生产解析器、仅直接 store/parts 单测辅助，不构成旧协议兼容。
 * 仅供绕过 SSE 解析器直接调用 applyFrameToParts 的既有单测补齐 /chat 基础字段，不用于 wire 解析验收。
 */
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
