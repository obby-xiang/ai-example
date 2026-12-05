/**
 * R1 独立审查返修：准备中 elapsed 未知保持未知；导出筛选/历史时间段不再双读 number。
 *
 * 行为组：
 * - probeReattach：elapsedMs 缺失/非法 = null，合法 0 保留；
 * - store：未知 elapsed 不伪造本地计时锚点；
 * - LaunchDialog：revision 未取得权威值（null）时禁止提交；
 * - 历史段：字符串时刻在边界归一为内部安全 number。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { flushPromises, mount } from '@vue/test-utils'
import { probeReattach } from '@/api/sse'
import ExportFilterLaunchDialog from '@/components/export/ExportFilterLaunchDialog.vue'
import { useAiStore } from '@/stores/ai'
import { installIdentityFixture } from './ai-identity-fixture'
import type { ExportJobInput, ExportFilterSchemaResponse } from '@/types/export-filter'
import type { AiHistoryMessage, ReasoningPart } from '@/types/ai'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  getContext: vi.fn(),
  chat: vi.fn(),
  cancel: vi.fn(),
  reattachRun: vi.fn(),
  confirm: vi.fn(),
  frontendToolResult: vi.fn(),
  deleteHistory: vi.fn(),
  feedbackSubmit: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))

function freshStore() {
  setActivePinia(createPinia())
  return useAiStore()
}

beforeEach(() => {
  sessionStorage.clear()
  localStorage.clear()
  setActivePinia(createPinia())
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.health.mockResolvedValue({ available: true, code: 'OK' })
  api.runsCurrent.mockResolvedValue({ found: false })
  api.getContext.mockResolvedValue({ source: 'none' })
  installIdentityFixture()
})

afterEach(() => {
  vi.unstubAllGlobals()
})

describe('R1 双读清理', () => {
  it('R1-probe：elapsedMs 缺失/非法为 null，合法 0 保留', async () => {
    const responses = [
      { preparing: true, runId: 'run-missing' },
      { preparing: true, runId: 'run-bad', elapsedMs: 'not-a-number' },
      { preparing: true, runId: 'run-zero', elapsedMs: '0' }
    ]
    vi.stubGlobal('fetch', vi.fn().mockImplementation(() => {
      const body = responses.shift()
      return Promise.resolve(new Response(JSON.stringify(body), {
        status: 202,
        headers: { 'Content-Type': 'application/json' }
      }))
    }))

    const missing = await probeReattach('run-missing')
    const bad = await probeReattach('run-bad')
    const zero = await probeReattach('run-zero')

    expect(missing.preparing?.elapsedMs).toBeNull()
    expect(bad.preparing?.elapsedMs).toBeNull()
    expect(zero.preparing?.elapsedMs).toBe(0)
  })

  it('R1-anchor：未知 elapsed 不伪造本地计时起点', () => {
    const store = freshStore()
    store.notePreparingHeartbeat('run-unknown', null)

    expect(store.preparingRun).not.toBeNull()
    expect(store.preparingRun?.startedAtMs).toBeNull()
    expect(store.preparingRun?.elapsedMs).toBeNull()
  })

  it('R1-dialog：revision 未取得权威值时禁止提交', async () => {
    const launchHandler = vi.fn().mockResolvedValue(undefined)
    const wrapper = mount(ExportFilterLaunchDialog, {
      props: {
        inline: true,
        open: true,
        taskId: '7',
        schema: [],
        currentValues: [],
        revision: null as unknown as string,
        fingerprint: 'fp',
        launchHandler
      } as never
    })
    await flushPromises()

    await wrapper.get('[data-testid="gf-submit"]').trigger('click')
    await flushPromises()

    expect(launchHandler).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('R1-history：历史段字符串时刻在边界归一为内部安全 number', async () => {
    api.history.mockResolvedValue({
      sessionId: 'sess-time',
      count: 1,
      total: '1',
      messages: [{
        type: 'ASSISTANT',
        text: '正文',
        segments: [{
          kind: 'reasoning',
          text: '思考',
          seq: '1',
          startedAt: '1000',
          endedAt: '6000',
          lastFrameAt: '4000'
        }]
      } as unknown as AiHistoryMessage]
    })
    const store = freshStore()
    store.sessionId = 'sess-time'

    await store.loadHistory()

    const part = store.messages[0]!.parts.find(
      (candidate): candidate is ReasoningPart => candidate.kind === 'reasoning'
    )
    expect(part?.startedAt).toBe(1_000)
    expect(part?.lastFrameAt).toBe(4_000)
    expect(part?.endedAt).toBe(6_000)
  })
})

// ── 类型契约（编译期断言；运行时只保证夹具被使用） ─────────────────────────────

const numericExportInput: ExportJobInput = {
  // @ts-expect-error 入站任务身份只认十进制字符串
  taskId: 7,
  items: [],
  // @ts-expect-error 入站版本身份只认十进制字符串
  revision: 4,
  fingerprint: 'fp'
}
const numericSchemaResponse: ExportFilterSchemaResponse = {
  schema: [],
  currentValues: [],
  // @ts-expect-error 入站版本身份只认十进制字符串
  revision: 4,
  fingerprint: 'fp'
}
const numericHistoryTime: NonNullable<AiHistoryMessage['segments']>[number] = {
  kind: 'reasoning',
  text: '',
  seq: '1',
  // @ts-expect-error 历史时间段不再接受旧 number
  startedAt: 1000
}
const stringInternalTime: ReasoningPart = {
  kind: 'reasoning',
  seg: 0,
  text: '',
  streaming: false,
  // @ts-expect-error 内部思考段只存安全 number
  startedAt: '1000'
}

void numericExportInput
void numericSchemaResponse
void numericHistoryTime
void stringInternalTime
