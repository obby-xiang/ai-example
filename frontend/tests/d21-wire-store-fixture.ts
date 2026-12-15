import { useAiStore as useAiStoreRaw } from '@/stores/ai'
import type { SseFrame } from '@/types/sse'
import { withChatWireBase, type TestChatFrame } from './d21-wire-fixture'

export * from '@/stores/ai'

type Store = ReturnType<typeof useAiStoreRaw>
type HandleFrameArgs = Parameters<Store['handleFrame']>
type HandleFrameRest = HandleFrameArgs extends [unknown, ...infer Rest] ? Rest : never
type WireStore = Omit<Store, 'handleFrame'> & {
  handleFrame: (frame: TestChatFrame, ...rest: HandleFrameRest) => ReturnType<Store['handleFrame']>
}

export function useAiStore(...args: Parameters<typeof useAiStoreRaw>): WireStore {
  const store = useAiStoreRaw(...args)
  const wireStore = store as unknown as WireStore
  const original = store.handleFrame.bind(store)
  wireStore.handleFrame = (frame: TestChatFrame, ...rest: HandleFrameRest): ReturnType<Store['handleFrame']> => {
    return original.call(store, withChatWireBase(frame) as SseFrame as HandleFrameArgs[0], ...rest)
  }
  return wireStore
}
