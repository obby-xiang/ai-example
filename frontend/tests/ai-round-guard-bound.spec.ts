/**
 * B2 收口：**共性代次**（会话 + 轮次纪元 + runId）与**有界序号**。
 *
 * <p>锁住的四类缺陷：
 * <ol>
 * <li>排队中的前端工具在停止/换会话后仍执行（副作用、回灌旧 run）；</li>
 * <li>await 回来的旧现场被挂进新会话（已删除轮次入口的迟到分支）；</li>
 * <li>await 回来的旧现场在新会话里"复活"（取消卡被失败回退改回待决 /
 *     迟到交接收口摘掉新卡）；</li>
 * <li>序号台账无界（`runSeq` 全量累积、`appliedSeqs` 无窗口）。</li>
 * </ol>
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import type { ChatMessage } from '@/types/ai'
import type { SseFrame } from '@/types/sse'
import type { ActiveUploadHandoff } from '@/types/ui-handoff'
import { useAiStore } from '@/stores/ai'
import { APPLIED_SEQ_WINDOW, alreadyApplied, markApplied } from '@/utils/parts'
import { resetAiTestState } from './ai-fixtures'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  reattachRun: vi.fn(),
  chat: vi.fn(),
  cancel: vi.fn(),
  deleteHistory: vi.fn(),
  frontendToolResult: vi.fn(),
  confirm: vi.fn(),
  feedbackSubmit: vi.fn(),
  getContext: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))
vi.mock('@/router', () => ({
  default: { push: async () => undefined },
  ROUTE_NAMES: new Proxy({}, { get: (_target, key) => String(key) })
}))

/** 手动放行的等待闸（测"await 期间现场被换掉"）。 */
function defer(): { promise: Promise<void>; release: () => void } {
  let release: () => void = () => undefined
  const promise = new Promise<void>((resolve) => {
    release = resolve
  })
  return { promise, release }
}

function makeMessage(id = 'a-1'): ChatMessage {
  return {
    id,
    role: 'assistant',
    content: '',
    parts: [],
    reasoning: '',
    toolRuns: [],
    pendingCall: null,
    streaming: true,
    done: false
  }
}

function toolPartOf(message: ChatMessage, toolCallId: string): { status: string; requiresAction?: boolean } | null {
  const part = message.parts.find((item) => item.kind === 'tool' && item.toolCallId === toolCallId)
  return part && part.kind === 'tool' ? part : null
}

beforeEach(() => {
  sessionStorage.clear()
  setActivePinia(createPinia())
  resetAiTestState()
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.reattachRun.mockImplementation(() => new Promise(() => undefined))
  api.frontendToolResult.mockResolvedValue({ ok: true, duplicate: false })
  api.cancel.mockResolvedValue({})
  api.getContext.mockResolvedValue({ source: 'none' })
})

describe('B2-02 confirm：提交失败不得把已提交的卡改回待决', () => {
  function armGate(store: ReturnType<typeof useAiStore>): ChatMessage {
    const assistant = store.appendAssistantMessage()
    store.handleFrame({
      type: 'confirm_request',
      toolCallId: 'c1',
      name: 'start_export',
      args: '{"taskId":291}',
      timeoutSeconds: 240,
      expiresAt: Date.now() + 240_000,
      atMs: Date.now(),
      runId: 'run-1',
      seq: '2'
    } as SseFrame)
    return assistant
  }

  it('停止发生在确认 POST 在途 ⇒ 失败回退不复活挂起卡', async () => {
    const store = useAiStore()
    const assistant = armGate(store)
    store.activeRunId = 'run-1'
    store.loading = true

    const gate = defer()
    api.confirm.mockImplementation(async () => {
      await gate.promise
      throw new Error('网络中断')
    })

    const pending = store.confirm(true, undefined, 'c1')
    await vi.waitFor(() => expect(api.confirm).toHaveBeenCalled())
    await store.stop()
    // 已提交确认 POST 的段在停止后保持 running：不是 cancelled，也不是 pending。
    expect(toolPartOf(assistant, 'c1')?.status).toBe('running')
    expect(toolPartOf(assistant, 'c1')?.status).not.toBe('pending')
    expect(toolPartOf(assistant, 'c1')?.requiresAction).toBe(false)

    gate.release()
    await pending

    const part = toolPartOf(assistant, 'c1')
    // 失败回退不得复活挂起卡：仍为 running，且不再要求用户动作。
    expect(part?.status).toBe('running')
    expect(part?.status).not.toBe('pending')
    expect(part?.requiresAction).toBe(false)
  })

  it('同轮普通失败仍回退为待决（守卫不误伤）', async () => {
    const store = useAiStore()
    const assistant = armGate(store)
    store.activeRunId = 'run-1'
    api.confirm.mockRejectedValue(new Error('网关超时'))

    await store.confirm(true, undefined, 'c1')

    const part = toolPartOf(assistant, 'c1')
    expect(part?.status).toBe('pending')
    expect(part?.requiresAction).toBe(true)
  })
})

describe('B2-04 上传交接：迟到收口不得摘掉新卡', () => {
  function handoff(toolCallId: string): ActiveUploadHandoff {
    return {
      toolCallId,
      runId: 'run-1',
      ref: null,
      accept: null,
      status: 'waiting',
      reason: null,
      filename: null
    }
  }

  it('旧卡收口时单例里已是新卡 ⇒ 新卡保持不动', async () => {
    const store = useAiStore()
    store.activeUploadHandoff = handoff('up-new')

    await store.finishUploadHandoff(handoff('up-old'), 'cancelled', '用户已放弃', true)

    expect(store.activeUploadHandoff?.toolCallId).toBe('up-new')
  })

  it('自己这张收口 ⇒ 单例清空（口径不变）', async () => {
    const store = useAiStore()
    const current = handoff('up-1')
    store.activeUploadHandoff = current

    await store.finishUploadHandoff(current, 'cancelled', '用户已放弃', true)

    expect(store.activeUploadHandoff).toBeNull()
  })
})

describe('B2-05 序号台账有界', () => {
  it('appliedSeqs：保留最近 64 条，成员去重语义不变', () => {
    const message = makeMessage()
    for (let seq = 1; seq <= APPLIED_SEQ_WINDOW + 8; seq += 1) {
      markApplied(message, String(seq))
    }
    expect(message.appliedSeqs).toHaveLength(APPLIED_SEQ_WINDOW)
    expect(alreadyApplied(message, String(APPLIED_SEQ_WINDOW + 8))).toBe(true)
    expect(alreadyApplied(message, String(APPLIED_SEQ_WINDOW))).toBe(true)
    // 最旧的已滑出窗口
    expect(alreadyApplied(message, '1')).toBe(false)
    // 重复记账不挤掉别的位置
    markApplied(message, String(APPLIED_SEQ_WINDOW + 8))
    expect(message.appliedSeqs).toHaveLength(APPLIED_SEQ_WINDOW)
  })

  it('runSeq：只保留最近 16 个 runId，换会话清空', () => {
    const store = useAiStore()
    const assistant = store.appendAssistantMessage()
    for (let index = 1; index <= 20; index += 1) {
      store.handleFrame(
        { type: 'delta', text: `t${index}`, seq: String(index), runId: `run-${index}` },
        assistant.id
      )
    }
    const ids = Object.keys(store.runSeq)
    expect(ids).toHaveLength(16)
    expect(ids).toContain('run-20')
    expect(ids).not.toContain('run-1')

    store.adoptFreshSession()
    expect(store.runSeq).toEqual({})
  })
})

describe('F33 换会话回收请求代次（旧在途响应不得落入新会话）', () => {
  function contextSnapshot(usedTokens: number) {
    return {
      sessionId: 'unused',
      model: null,
      turnNo: 1,
      measuredAtMs: null,
      limitTokens: 1_000,
      usedTokens,
      percent: usedTokens / 10,
      source: 'stream',
      estimated: false,
      compaction: {
        level: 'none',
        compactedTurns: 0,
        lostTokens: 0,
        lastAtMs: null,
        reason: null,
        circuit: 'closed',
        fuseFails: 0
      }
    }
  }

  it('历史代次：旧会话在途响应不写入新会话', async () => {
    const store = useAiStore()
    store.sessionId = 'b07-h1'
    const gate = defer()
    api.history.mockImplementationOnce(async () => {
      await gate.promise
      return { messages: [] }
    })
    api.runsCurrent.mockResolvedValue({ found: false })

    const old = store.loadHistory()
    await vi.waitFor(() => expect(api.history).toHaveBeenCalledTimes(1))

    store.adoptFreshSession()
    expect(store.sessionId).toBe('')
    store.sessionId = 'b07-h2'
    api.history.mockResolvedValueOnce({ messages: [] })
    await store.loadHistory()
    expect(store.historyLoaded).toBe(true)

    gate.release()
    await old

    expect(store.sessionId).toBe('b07-h2')
    expect(store.historyError).toBeNull()
  })

  it('上下文代次：旧会话在途响应不覆盖新会话', async () => {
    const store = useAiStore()
    store.sessionId = 'b07-c1'
    const gate = defer()
    api.getContext.mockImplementationOnce(async () => {
      await gate.promise
      return contextSnapshot(7)
    })

    const old = store.loadContext()
    await vi.waitFor(() => expect(api.getContext).toHaveBeenCalledTimes(1))

    store.adoptFreshSession()
    store.sessionId = 'b07-c2'
    api.getContext.mockResolvedValueOnce(contextSnapshot(42))
    await store.loadContext()
    expect(store.contextUsage?.usedTokens).toBe(42)

    gate.release()
    await old
    expect(store.contextUsage?.usedTokens).toBe(42)
  })
})
