/**
 * start_review 连续刷新恢复矩阵：
 * - 已受理（running APPROVED）但无 tool_result：连续 3 次恢复/整页刷新仍保留最终复核人 102，零重复 confirm/chat；
 * - 成功：连续 3 次刷新原只读表单布局保留 102，操作区与按钮不存在，零重复 confirm/chat；
 * - 取消/停止：不保存业务数据，连续 3 次刷新表单布局保留只读非空白、操作区与按钮不存在，候选可为空；
 * - PRECHECK_FAILED：仅非法参数/基础设施不可用等可见失败通道，连续 3 次刷新仍是普通失败卡，不复活交互卡；
 * - 预期复核状态冲突静默：历史无 start_review 工具段，连续 3 次刷新无失败卡/确认卡、不复活、零写请求；
 * - 待决无 submission 绝不预填，模型 arguments 始终不参与。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { defineComponent } from 'vue'
import type { ToolPart } from '@/types/ai'
import type { ToolPreflightSummary } from '@/types/sse'
import { useAiStore } from '@/stores/ai'
import { applyLocale } from '@/locales'
import StartReviewCard from '@/components/AiPanel/StartReviewCard.vue'
import { installIdentityFixture } from './ai-identity-fixture'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  getContext: vi.fn(),
  chat: vi.fn(),
  frontendToolResult: vi.fn(),
  confirm: vi.fn(),
  cancel: vi.fn(),
  deleteHistory: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))

const baseStubs = {
  'el-alert': true,
  'el-button': { template: '<button><slot /></button>' },
  'el-empty': true,
  'el-icon': { template: '<i><slot /></i>' },
  'el-input': true,
  'el-skeleton': true,
  'el-tag': { template: '<span class="tag"><slot /></span>' },
  FormRenderer: defineComponent({ name: 'FormRendererStub', template: '<div data-testid="form-renderer-stub" />' })
}

const SESSION = 'sess-start-review-matrix'
const RUN = 'run-start-review-matrix'
const TOOL_ID = 'sr-matrix'
const OPTIONS = [
  { value: '102', label: '复核人02' },
  { value: '103', label: '复核人03' }
]
const REVIEW_RESULT = {
  taskId: '3',
  reviewerId: '102',
  reviewerName: '复核人02',
  reviewStatus: 'PENDING_REVIEW',
  currentStep: 'REVIEW',
  reviewPrecheckJobId: '41'
}
const REVIEW_RESULT_JSON = JSON.stringify(REVIEW_RESULT)

type FlexiblePreflight = ToolPreflightSummary & { submission?: unknown }

function preflightSummary(options: {
  options?: Array<{ value: string; label: string }>
  submission?: unknown
} = {}): FlexiblePreflight {
  return {
    target: {
      review: {
        taskId: '3',
        precheckJobId: '41',
        options: options.options ?? OPTIONS
      }
    },
    impact: '批准后把当前任务提交给所选复核人。',
    ...(options.submission === undefined ? {} : { submission: options.submission })
  } as FlexiblePreflight
}

function failedPreflightSummary(): FlexiblePreflight {
  return {
    target: {
      review: {
        taskId: '3',
        precheckJobId: '41',
        options: OPTIONS
      }
    },
    impact: '批准后把当前任务提交给所选复核人。'
  } as FlexiblePreflight
}

function reviewHistoryMessage(
  state: Record<string, unknown>,
  responseData?: string,
  args = '{}'
): Record<string, unknown> {
  return {
    sessionId: SESSION,
    count: responseData === undefined ? 2 : 3,
    total: String(responseData === undefined ? 2 : 3),
    hasMore: false,
    revision: '0',
    events: [],
    messages: [
      { type: 'USER', text: '提交复核' },
      {
        type: 'ASSISTANT',
        text: '',
        runId: RUN,
        entryId: 'entry-sr-matrix',
        segments: [{ kind: 'tool', toolCallId: TOOL_ID, seq: '11' }],
        toolCalls: [{ id: TOOL_ID, type: 'function', name: 'start_review', arguments: args }],
        toolCallStates: {
          [TOOL_ID]: {
            kind: 'CONFIRM',
            ...state
          }
        }
      },
      ...(responseData === undefined ? [] : [{
        type: 'TOOL',
        toolResponses: [{ id: TOOL_ID, name: 'start_review', responseData }]
      }])
    ]
  }
}

function approvedRunningHistory(): Record<string, unknown> {
  return reviewHistoryMessage({
    status: 'APPROVED',
    decision: 'approved',
    preflight: preflightSummary({ submission: { reviewerId: '102' } })
  })
}

function succeededHistory(): Record<string, unknown> {
  return reviewHistoryMessage({
    status: 'EXECUTED',
    outcome: 'ok',
    decision: 'approved',
    preflight: preflightSummary({ submission: { reviewerId: '102' } })
  }, REVIEW_RESULT_JSON)
}

function cancelledHistory(): Record<string, unknown> {
  return reviewHistoryMessage({
    status: 'REJECTED',
    outcome: 'rejected',
    decision: 'rejected',
    preflight: preflightSummary({ options: [] })
  }, '已拒绝，本次未执行。')
}

function cancelledStopHistory(): Record<string, unknown> {
  return reviewHistoryMessage({
    status: 'CANCELLED',
    outcome: 'cancelled',
    decision: 'cancel',
    preflight: preflightSummary({ submission: { reviewerId: '102' } })
  }, '已停止，本次未执行。')
}

function precheckFailedHistory(): Record<string, unknown> {
  return reviewHistoryMessage({
    status: 'PRECHECK_FAILED',
    outcome: 'failed',
    code: 'PRECHECK_FAILED',
    userTextCode: 'PRECHECK_FAILED',
    userTextArgs: { reasons: ['PREPARATION_REQUIRED'] },
    preflight: failedPreflightSummary()
  }, '本次操作未执行，请先完成以下准备：\n- 当前操作的前置条件尚未满足')
}

function silentReviewConflictHistory(): Record<string, unknown> {
  return {
    sessionId: SESSION,
    count: 2,
    total: '2',
    hasMore: false,
    revision: '0',
    events: [],
    messages: [
      { type: 'USER', text: '提交复核' },
      {
        type: 'ASSISTANT',
        text: '任务已提交复核（PENDING_REVIEW），当前待复核，无需重复提交。',
        runId: RUN,
        entryId: 'entry-sr-silent',
        segments: [{
          kind: 'text',
          text: '任务已提交复核（PENDING_REVIEW），当前待复核，无需重复提交。',
          seq: '11'
        }]
      }
    ]
  }
}

function findPart(store: ReturnType<typeof useAiStore>): ToolPart | null {
  return store.messages
    .flatMap((message) => message.parts)
    .find((part): part is ToolPart => part.kind === 'tool' && part.toolCallId === TOOL_ID) ?? null
}

async function mountPanel(): Promise<ReturnType<typeof mount>> {
  const { default: AiPanel } = await import('@/components/AiPanel/AiPanel.vue')
  const wrapper = mount(AiPanel, { global: { stubs: { ...baseStubs } } })
  await flushPromises()
  return wrapper
}

async function fullReload(payload: Record<string, unknown>): Promise<ReturnType<typeof useAiStore>> {
  api.history.mockResolvedValue(payload)
  api.runsCurrent.mockResolvedValue({
    found: false, runId: null, snapshotStatus: null, pendingEntries: [],
    unresolvedExternal: [], awaitingExternal: false, archiveMaxSeq: '0'
  })
  setActivePinia(createPinia())
  const store = useAiStore()
  store.sessionId = SESSION
  await store.loadHistory()
  await flushPromises()
  return store
}

function zeroSideEffects(): void {
  expect(api.chat).not.toHaveBeenCalled()
  expect(api.confirm).not.toHaveBeenCalled()
  expect(api.frontendToolResult).not.toHaveBeenCalled()
  expect(api.cancel).not.toHaveBeenCalled()
  expect(api.deleteHistory).not.toHaveBeenCalled()
}

beforeEach(() => {
  sessionStorage.clear()
  localStorage.clear()
  setActivePinia(createPinia())
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.health.mockResolvedValue({
    available: true,
    code: 'AI_AVAILABLE',
    model: 'deepseek-flash',
    baseUrl: 'http://127.0.0.1',
    sessionTtl: '1h',
    frontendToolTimeoutSeconds: 120,
    suspendPoolSize: 4,
    activeSuspendGates: 0,
    heldSessions: 0,
    sessionLockRenewals: 0,
    resumeOnStartup: false,
    instanceId: 'test-instance',
    checkedAt: '2026-12-27T00:00:00Z'
  })
  api.history.mockResolvedValue(approvedRunningHistory())
  api.runsCurrent.mockResolvedValue({
    found: false, runId: null, snapshotStatus: null, pendingEntries: [],
    unresolvedExternal: [], awaitingExternal: false, archiveMaxSeq: '0'
  })
  api.getContext.mockResolvedValue(null)
  api.chat.mockImplementation(() => new Promise(() => {}))
  api.frontendToolResult.mockResolvedValue({})
  api.confirm.mockResolvedValue({ accepted: true, duplicate: false, runId: RUN, toolCallId: TOOL_ID, status: 'APPROVED', approved: true })
  api.cancel.mockResolvedValue({})
  api.deleteHistory.mockResolvedValue({})
  installIdentityFixture()
  applyLocale('zh-CN')
})

afterEach(() => {
  useAiStore().adoptFreshSession()
  vi.useRealTimers()
})

describe('start_review 连续刷新恢复矩阵', () => {
  it('已受理 running 无 tool_result：连续 3 次整页恢复都保留 102、只读提交中布局、零重复 confirm/chat', async () => {
    for (let round = 1; round <= 3; round += 1) {
      const store = await fullReload(approvedRunningHistory())
      const part = findPart(store)
      expect(part, `round ${round}`).toMatchObject({
        name: 'start_review', status: 'running', decision: 'approved', requiresAction: false
      })
      expect(part?.submittedValues).toBeUndefined()
      expect((part?.preflight as FlexiblePreflight | undefined)?.submission).toEqual({ reviewerId: '102' })

      const wrapper = await mountPanel()
      expect(wrapper.findAll('[data-testid="start-review-card"]'), `round ${round}`).toHaveLength(1)
      const select = wrapper.get('[data-testid="start-review-options"]').element as HTMLSelectElement
      expect(select.value, `round ${round}`).toBe('102')
      expect(select.disabled).toBe(true)
      const submit = wrapper.get('[data-testid="start-review-submit"]')
      expect(submit.text(), `round ${round}`).toContain('提交中')
      expect((submit.element as HTMLButtonElement).disabled).toBe(true)
      expect((wrapper.get('[data-testid="start-review-cancel"]').element as HTMLButtonElement).disabled).toBe(true)
      expect(store.messages.filter((message) => message.role === 'assistant')).toHaveLength(1)
      wrapper.unmount()
    }
    zeroSideEffects()
  })

  it('已受理 running：同一 store 连续 3 次 loadHistory 不漂移、不复活待决卡、不重复 confirm/chat', async () => {
    api.history.mockResolvedValue(approvedRunningHistory())
    const store = useAiStore()
    store.sessionId = SESSION
    for (let round = 1; round <= 3; round += 1) {
      await store.loadHistory()
      await flushPromises()
      const part = findPart(store)
      expect(part, `round ${round}`).toMatchObject({
        name: 'start_review', status: 'running', decision: 'approved', requiresAction: false
      })
      expect((part?.preflight as FlexiblePreflight | undefined)?.submission).toEqual({ reviewerId: '102' })
      expect(store.messages.filter((message) => message.role === 'assistant')).toHaveLength(1)
      expect(store.suspended).toBe(false)
    }
    const wrapper = await mountPanel()
    expect((wrapper.get('[data-testid="start-review-options"]').element as HTMLSelectElement).value).toBe('102')
    expect(wrapper.find('[data-testid="pending-card-' + TOOL_ID + '"]').exists()).toBe(false)
    wrapper.unmount()
    zeroSideEffects()
  })

  it('成功后连续 3 次刷新：原只读表单布局保留 102、操作区与按钮不存在、零重复 confirm/chat', async () => {
    for (let round = 1; round <= 3; round += 1) {
      const store = await fullReload(succeededHistory())
      const part = findPart(store)
      expect(part, `round ${round}`).toMatchObject({
        name: 'start_review', status: 'succeeded', decision: 'approved', requiresAction: false
      })
      expect(part?.submittedValues).toMatchObject(REVIEW_RESULT)

      const wrapper = await mountPanel()
      expect(wrapper.findAll('[data-testid="start-review-card"]'), `round ${round}`).toHaveLength(1)
      expect(wrapper.find('form').exists()).toBe(true)
      expect(wrapper.find('[data-testid="start-review-reviewer-label"]').exists()).toBe(true)
      const select = wrapper.get('[data-testid="start-review-options"]').element as HTMLSelectElement
      expect(select.value, `round ${round}`).toBe('102')
      expect(select.disabled).toBe(true)
      expect(wrapper.find('[data-testid="start-review-actions"]').exists(), `round ${round}`).toBe(false)
      expect(wrapper.find('[data-testid="start-review-submit"]').exists(), `round ${round}`).toBe(false)
      expect(wrapper.find('[data-testid="start-review-cancel"]').exists(), `round ${round}`).toBe(false)
      wrapper.unmount()
    }
    zeroSideEffects()
  })

  it('取消后连续 3 次刷新：不保存业务数据、表单布局保留只读非空白、操作区与按钮不存在、候选可为空、不复活', async () => {
    for (let round = 1; round <= 3; round += 1) {
      const store = await fullReload(cancelledHistory())
      const part = findPart(store)
      expect(part, `round ${round}`).toMatchObject({
        name: 'start_review', status: 'rejected', decision: 'rejected', requiresAction: false
      })
      expect(part?.submittedValues).toBeUndefined()
      expect((part?.preflight as FlexiblePreflight | undefined)?.submission).toBeUndefined()

      const wrapper = await mountPanel()
      expect(wrapper.findAll('[data-testid="start-review-card"]'), `round ${round}`).toHaveLength(1)
      expect(wrapper.find('form').exists()).toBe(true)
      expect(wrapper.find('[data-testid="start-review-reviewer-label"]').exists()).toBe(true)
      const select = wrapper.get('[data-testid="start-review-options"]').element as HTMLSelectElement
      expect(select.value, `round ${round}`).toBe('')
      expect(select.disabled).toBe(true)
      expect(wrapper.findAll('[data-testid^="start-review-option-"]')).toHaveLength(0)
      expect(wrapper.find('[data-testid="start-review-actions"]').exists(), `round ${round}`).toBe(false)
      expect(wrapper.find('[data-testid="start-review-submit"]').exists(), `round ${round}`).toBe(false)
      expect(wrapper.find('[data-testid="start-review-cancel"]').exists(), `round ${round}`).toBe(false)
      expect(wrapper.text().trim()).not.toBe('')
      expect(wrapper.find('[data-testid="pending-card-' + TOOL_ID + '"]').exists()).toBe(false)
      wrapper.unmount()
    }
    zeroSideEffects()
  })

  it('停止取消后连续 3 次刷新：cancelled/cancel 保持只读表单与禁用 select，操作区和按钮不存在、不复活', async () => {
    for (let round = 1; round <= 3; round += 1) {
      const store = await fullReload(cancelledStopHistory())
      const part = findPart(store)
      expect(part, `round ${round}`).toMatchObject({
        name: 'start_review', status: 'cancelled', decision: 'cancel', requiresAction: false
      })
      expect(part?.submittedValues).toBeUndefined()

      const wrapper = await mountPanel()
      expect(wrapper.findAll('[data-testid="start-review-card"]'), `round ${round}`).toHaveLength(1)
      expect(wrapper.find('form').exists()).toBe(true)
      expect(wrapper.find('[data-testid="start-review-reviewer-label"]').exists()).toBe(true)
      const select = wrapper.get('[data-testid="start-review-options"]').element as HTMLSelectElement
      expect(select.disabled).toBe(true)
      expect(wrapper.find('[data-testid="start-review-actions"]').exists(), `round ${round}`).toBe(false)
      expect(wrapper.find('[data-testid="start-review-submit"]').exists(), `round ${round}`).toBe(false)
      expect(wrapper.find('[data-testid="start-review-cancel"]').exists(), `round ${round}`).toBe(false)
      expect(wrapper.text().trim()).not.toBe('')
      expect(wrapper.find('[data-testid="pending-card-' + TOOL_ID + '"]').exists()).toBe(false)
      wrapper.unmount()
    }
    zeroSideEffects()
  })

  it('可见失败（非法参数/基础设施不可用）PRECHECK_FAILED 连续 3 次刷新仍普通失败卡：无复核表单/按钮、不复活、零 confirm/chat', async () => {
    for (let round = 1; round <= 3; round += 1) {
      const store = await fullReload(precheckFailedHistory())
      const part = findPart(store)
      expect(part, `round ${round}`).toMatchObject({
        name: 'start_review', status: 'failed', requiresAction: false
      })
      expect(part?.decision).toBeUndefined()
      expect(part?.submittedValues).toBeUndefined()

      const wrapper = await mountPanel()
      expect(wrapper.find('[data-testid="start-review-card"]').exists()).toBe(false)
      expect(wrapper.find('[data-testid="start-review-options"]').exists()).toBe(false)
      expect(wrapper.find('[data-testid="start-review-submit"]').exists()).toBe(false)
      expect(wrapper.find('[data-testid="start-review-cancel"]').exists()).toBe(false)
      expect(wrapper.find('[data-testid="tool-card-' + TOOL_ID + '"]').exists()).toBe(true)
      expect(wrapper.text()).toContain('本次操作未执行，请先完成以下准备：')
      wrapper.unmount()
    }
    zeroSideEffects()
  })

  it('预期复核状态冲突静默：连续 3 次刷新无 start_review 工具段/失败卡/确认卡、不复活、零 confirm/chat', async () => {
    for (let round = 1; round <= 3; round += 1) {
      const store = await fullReload(silentReviewConflictHistory())
      expect(findPart(store), `round ${round}`).toBeNull()
      expect(store.messages.flatMap((message) => message.parts)
        .some((part) => part.kind === 'tool' && part.name === 'start_review'), `round ${round}`).toBe(false)

      const wrapper = await mountPanel()
      expect(wrapper.find('[data-testid="start-review-card"]').exists(), `round ${round}`).toBe(false)
      expect(wrapper.find(`[data-testid="tool-card-${TOOL_ID}"]`).exists(), `round ${round}`).toBe(false)
      expect(wrapper.find(`[data-testid="pending-card-${TOOL_ID}"]`).exists(), `round ${round}`).toBe(false)
      expect(wrapper.find('[data-testid="start-review-options"]').exists(), `round ${round}`).toBe(false)
      expect(wrapper.find('[data-testid="start-review-submit"]').exists(), `round ${round}`).toBe(false)
      expect(wrapper.find('[data-testid="start-review-cancel"]').exists(), `round ${round}`).toBe(false)
      expect(wrapper.text()).toContain('任务已提交复核（PENDING_REVIEW），当前待复核，无需重复提交。')
      wrapper.unmount()
    }
    zeroSideEffects()
  })

  it('已决 approved/rejected/cancelled/cancel 历史刷新均仅保留只读表单与禁用 select，操作区和按钮不存在', async () => {
    const cases: Array<[string, Record<string, unknown>, string, string]> = [
      ['approved', succeededHistory(), 'succeeded', 'approved'],
      ['rejected', cancelledHistory(), 'rejected', 'rejected'],
      ['cancelled/cancel', cancelledStopHistory(), 'cancelled', 'cancel']
    ]
    for (const [label, history, expectedStatus, expectedDecision] of cases) {
      const store = await fullReload(history)
      const part = findPart(store)
      expect(part, label).toMatchObject({
        name: 'start_review', status: expectedStatus, decision: expectedDecision, requiresAction: false
      })
      const wrapper = await mountPanel()
      expect(wrapper.findAll('[data-testid="start-review-card"]'), label).toHaveLength(1)
      expect(wrapper.find('form').exists(), label).toBe(true)
      expect(wrapper.find('[data-testid="start-review-reviewer-label"]').exists(), label).toBe(true)
      const select = wrapper.get('[data-testid="start-review-options"]').element as HTMLSelectElement
      expect(select.disabled, label).toBe(true)
      expect(wrapper.find('[data-testid="start-review-actions"]').exists(), label).toBe(false)
      expect(wrapper.find('[data-testid="start-review-submit"]').exists(), label).toBe(false)
      expect(wrapper.find('[data-testid="start-review-cancel"]').exists(), label).toBe(false)
      wrapper.unmount()
    }
    zeroSideEffects()
  })

  it('待决无 submission 不预填；已受理回退 preflight.submission；模型 arguments 始终不参与', async () => {
    const pending = mount(StartReviewCard, {
      props: {
        part: {
          kind: 'tool', seg: 0, toolCallId: TOOL_ID, name: 'start_review', kind2: 'CONFIRM',
          status: 'pending', args: '{"reviewerId":"102"}', result: null,
          preflight: preflightSummary(),
          requiresAction: true
        } as ToolPart,
        submitting: false,
        businessWriteBlocked: false
      }
    })
    expect((pending.get('[data-testid="start-review-options"]').element as HTMLSelectElement).value).toBe('')
    expect((pending.get('[data-testid="start-review-submit"]').element as HTMLButtonElement).disabled).toBe(true)

    const approved = mount(StartReviewCard, {
      props: {
        part: {
          kind: 'tool', seg: 0, toolCallId: TOOL_ID, name: 'start_review', kind2: 'CONFIRM',
          status: 'running', decision: 'approved', args: '{"reviewerId":"103"}', result: null,
          preflight: preflightSummary({ submission: { reviewerId: '102' } }),
          requiresAction: false
        } as ToolPart,
        submitting: true,
        businessWriteBlocked: false
      }
    })
    const select = approved.get('[data-testid="start-review-options"]').element as HTMLSelectElement
    expect(select.value).toBe('102')
    expect(select.disabled).toBe(true)
    expect((approved.get('[data-testid="start-review-submit"]').element as HTMLButtonElement).disabled).toBe(true)
  })
})
