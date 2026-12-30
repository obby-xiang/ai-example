/**
 * start_review 实际提交复核动作工具（Task 3）前端回归锁：
 * - 专用确认卡只读 part.preflight.target.review/options：待决默认空、不读取模型参数预填、候选闭集、空候选禁提交可取消；提交后仅从权威 result/会话快照/pending.preflight.submission 恢复，取消/停止不保存业务数据但保持只读布局且操作区与按钮不渲染；
 * - 提交走既有 CONFIRM 链并映射 reviewSubmission={reviewerId}，不调用 submitGenerativeForm / frontend-tool-result；
 * - submittedValues 只来自后端权威结果（tool_result / history TOOL response），提交前/失败/取消/停止零分配；
 * - 成功与 409 幂等受理后 import.syncReview 恰一次；失败/取消/停止不触发；409 不覆盖先到权威值；
 * - 刷新按 pending/snapshot/history 恢复同一张 start_review 卡，不重调模型、不重复分配。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import type { AiRunCurrent, AiRunCurrentEntry, ChatMessage, ConfirmRequest, ToolPart } from '@/types/ai'
import type { ToolPreflight, ToolPreflightSummary } from '@/types/sse'
import { useAiStore } from '@/stores/ai'
import { registerPageHandler, unregisterPageHandler, useWorkspaceStore } from '@/stores/workspace'
import type { PageHandler } from '@/types/workspace'
import { ApiError } from '@/api/http'
import { ErrorCode } from '@/types/api'
import { applyLocale } from '@/locales'
import StartReviewCard from '@/components/AiPanel/StartReviewCard.vue'
import { parseReviewAssignmentResult } from '@/utils/blocks'
import { installIdentityFixture } from './ai-identity-fixture'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  getContext: vi.fn(),
  reattachRun: vi.fn(),
  frontendToolResult: vi.fn(),
  chat: vi.fn(),
  confirm: vi.fn(),
  cancel: vi.fn(),
  deleteHistory: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))

class ResizeObserverStub {
  observe(): void {}
  unobserve(): void {}
  disconnect(): void {}
}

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

const SESSION = 'sess-start-review'
const RUN = 'run-start-review'
const TOOL_ID = 'sr-1'

const REVIEW_OPTIONS = [
  { value: '102', label: '复核人02' },
  { value: '103', label: '复核人03' }
]

const REVIEW_TARGET = {
  taskId: '3',
  precheckJobId: '41',
  options: REVIEW_OPTIONS
}

function reviewPreflight(overrides: {
  options?: Array<{ value: string; label: string }>
  taskId?: string | null
} = {}): ToolPreflight {
  return {
    target: {
      review: {
        taskId: overrides.taskId === undefined ? REVIEW_TARGET.taskId : overrides.taskId,
        precheckJobId: REVIEW_TARGET.precheckJobId,
        options: overrides.options ?? REVIEW_OPTIONS
      }
    },
    checks: [{ code: 'REVIEW_ASSIGNMENT', name: '复核分配', pass: true }],
    impact: '批准后把当前任务提交给所选复核人。',
    reportHash: 'report-hash-review'
  } as unknown as ToolPreflight
}

function reviewPreflightSummary(overrides: Parameters<typeof reviewPreflight>[0] = {}): ToolPreflightSummary {
  const full = reviewPreflight(overrides)
  return {
    target: full.target,
    impact: full.impact
  } as ToolPreflightSummary
}

const REVIEW_RESULT = {
  taskId: '3',
  reviewerId: '102',
  reviewerName: '复核人02',
  reviewStatus: 'PENDING_REVIEW',
  currentStep: 'REVIEW',
  reviewPrecheckJobId: '41'
}
const REVIEW_RESULT_JSON = JSON.stringify(REVIEW_RESULT)

function pendingPart(overrides: Partial<ToolPart> = {}): ToolPart {
  return {
    kind: 'tool',
    seg: 0,
    toolCallId: TOOL_ID,
    name: 'start_review',
    kind2: 'CONFIRM',
    status: 'pending',
    args: '{}',
    result: null,
    preflight: reviewPreflight(),
    requiresAction: true,
    ...overrides
  }
}

function findPart(toolCallId = TOOL_ID): ToolPart | null {
  const store = useAiStore()
  return store.messages
    .flatMap((message) => message.parts)
    .find((part): part is ToolPart => part.kind === 'tool' && part.toolCallId === toolCallId) ?? null
}

let syncHandler: ReturnType<typeof vi.fn>

function armReviewGate(
  store: ReturnType<typeof useAiStore>,
  options: {
    toolCallId?: string
    preflight?: ToolPreflight | null
    args?: string
    sessionId?: string
    runId?: string
  } = {}
): string {
  const toolCallId = options.toolCallId ?? TOOL_ID
  const sessionId = options.sessionId ?? SESSION
  const runId = options.runId ?? RUN
  store.sessionId = sessionId
  store.handleFrame({ type: 'start', runId, sessionId, seq: '1' } as never)
  store.appendAssistantMessage()
  store.handleFrame({
    type: 'confirm_request',
    runId,
    toolCallId,
    name: 'start_review',
    args: options.args ?? '{}',
    preflight: options.preflight === undefined ? reviewPreflight() : options.preflight,
    seq: '2'
  } as never)
  return toolCallId
}

function snapshot(entries: AiRunCurrentEntry[], runId = RUN): AiRunCurrent {
  return {
    found: true,
    runId,
    snapshotStatus: 'SUSPENDED',
    pendingEntries: entries,
    unresolvedExternal: entries.map((entry) => entry.toolCallId),
    awaitingExternal: entries.length > 0,
    archiveMaxSeq: '12'
  }
}

function pendingEntry(
  toolCallId = 'sr-history',
  preflight: ToolPreflightSummary = reviewPreflightSummary()
): AiRunCurrentEntry {
  return {
    toolCallId,
    entryStatus: 'PENDING',
    kind: 'CONFIRM',
    name: 'start_review',
    arguments: '{}',
    req: true,
    preflight: preflight as ToolPreflight
  }
}

function historyPending(preflight: ToolPreflightSummary = reviewPreflightSummary()): Record<string, unknown> {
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
        text: '',
        runId: RUN,
        entryId: 'entry-sr',
        segments: [{ kind: 'tool', toolCallId: 'sr-history', seq: '11' }],
        toolCalls: [{ id: 'sr-history', type: 'function', name: 'start_review', arguments: '{}' }],
        toolCallStates: {
          'sr-history': {
            status: 'PENDING',
            kind: 'CONFIRM',
            userTextCode: 'TOOL_RESULT_UNCERTAIN',
            preflight
          }
        }
      }
    ]
  }
}

function historyCancelled(): Record<string, unknown> {
  const preflight = reviewPreflightSummary()
  return {
    sessionId: SESSION,
    count: 3,
    total: '3',
    hasMore: false,
    revision: '0',
    events: [],
    messages: [
      { type: 'USER', text: '提交复核' },
      {
        type: 'ASSISTANT',
        text: '',
        runId: RUN,
        entryId: 'entry-sr-cancelled',
        segments: [{ kind: 'tool', toolCallId: 'sr-history', seq: '11' }],
        toolCalls: [{ id: 'sr-history', type: 'function', name: 'start_review', arguments: '{}' }],
        toolCallStates: {
          'sr-history': {
            status: 'REJECTED',
            decision: 'rejected',
            kind: 'CONFIRM',
            preflight
          }
        }
      },
      {
        type: 'TOOL',
        toolResponses: [{ id: 'sr-history', name: 'start_review', responseData: '已拒绝，本次未执行。' }]
      }
    ]
  }
}

function failedPreflight(): ToolPreflight {
  const base = reviewPreflight()
  return {
    ...base,
    checks: [{
      code: 'REVIEW_ASSIGNMENT',
      name: '复核提交条件',
      pass: false,
      detail: 'start_review 不接受业务参数；复核人只能由宿主复核表单选择并提交',
      args: { taskId: '3', precheckJobId: '41', errorCode: 'REVIEW_STATE_INVALID' }
    }]
  } as unknown as ToolPreflight
}

const PRECHECK_FAILED_SUMMARY = '本次操作未执行，请先完成以下准备：\n- 当前操作的前置条件尚未满足'

function historySilentReviewConflict(): Record<string, unknown> {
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

function historyPrecheckFailed(): Record<string, unknown> {
  return {
    sessionId: SESSION,
    count: 3,
    total: '3',
    hasMore: false,
    revision: '0',
    events: [],
    messages: [
      { type: 'USER', text: '提交复核' },
      {
        type: 'ASSISTANT',
        text: '',
        runId: RUN,
        entryId: 'entry-sr-failed',
        segments: [{ kind: 'tool', toolCallId: 'sr-fail', seq: '11' }],
        toolCalls: [{ id: 'sr-fail', type: 'function', name: 'start_review', arguments: '{}' }],
        toolCallStates: {
          'sr-fail': {
            status: 'PRECHECK_FAILED',
            outcome: 'failed',
            code: 'PRECHECK_FAILED',
            kind: 'CONFIRM',
            userTextCode: 'PRECHECK_FAILED',
            userTextArgs: { reasons: ['PREPARATION_REQUIRED'] },
            preflight: failedPreflight()
          }
        }
      },
      {
        type: 'TOOL',
        toolResponses: [{ id: 'sr-fail', name: 'start_review', responseData: PRECHECK_FAILED_SUMMARY }]
      }
    ]
  }
}

function historySucceeded(resultJson = REVIEW_RESULT_JSON): Record<string, unknown> {
  const preflight = reviewPreflightSummary()
  return {
    sessionId: SESSION,
    count: 3,
    total: '3',
    hasMore: false,
    revision: '0',
    events: [],
    messages: [
      { type: 'USER', text: '提交复核' },
      {
        type: 'ASSISTANT',
        text: '',
        runId: RUN,
        entryId: 'entry-sr-done',
        segments: [{ kind: 'tool', toolCallId: 'sr-history', seq: '11' }],
        toolCalls: [{ id: 'sr-history', type: 'function', name: 'start_review', arguments: '{}' }],
        toolCallStates: {
          'sr-history': {
            status: 'EXECUTED',
            outcome: 'ok',
            decision: 'approved',
            kind: 'CONFIRM',
            preflight
          }
        }
      },
      {
        type: 'TOOL',
        toolResponses: [{
          id: 'sr-history',
          name: 'start_review',
          responseData: resultJson
        }]
      },
      {
        type: 'ASSISTANT',
        text: '已提交复核，等待复核人处理。',
        runId: RUN,
        entryId: 'entry-sr-final',
        segments: [{ kind: 'text', text: '已提交复核，等待复核人处理。', seq: '12' }]
      }
    ]
  }
}

async function mountPanel(): Promise<ReturnType<typeof mount>> {
  const { default: AiPanel } = await import('@/components/AiPanel/AiPanel.vue')
  const wrapper = mount(AiPanel, { global: { stubs: { ...baseStubs } } })
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  sessionStorage.clear()
  localStorage.clear()
  setActivePinia(createPinia())
  vi.stubGlobal('ResizeObserver', ResizeObserverStub)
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
  api.history.mockResolvedValue(historyPending())
  api.runsCurrent.mockResolvedValue(snapshot([]))
  api.getContext.mockResolvedValue(null)
  api.reattachRun.mockImplementation((_runId: string, handlers: { onClose?: (info: { terminal: boolean; suspended: boolean }) => void }) => {
    handlers?.onClose?.({ terminal: false, suspended: true })
    return Promise.resolve()
  })
  api.frontendToolResult.mockResolvedValue({})
  api.chat.mockImplementation(() => new Promise(() => {}))
  api.confirm.mockResolvedValue({
    accepted: true, duplicate: false, runId: RUN, toolCallId: TOOL_ID, status: 'APPROVED', approved: true
  })
  api.cancel.mockResolvedValue({})
  api.deleteHistory.mockResolvedValue({})
  installIdentityFixture()
  syncHandler = vi.fn(async () => '已同步任务 #3 的复核状态')
  registerPageHandler('import.syncReview', syncHandler as unknown as PageHandler)
  useWorkspaceStore().setTaskId('3', 'IMPORT')
})

afterEach(() => {
  unregisterPageHandler('import.syncReview')
  useAiStore().adoptFreshSession()
  vi.useRealTimers()
})

describe('类型契约：reviewSubmission 与 target.review/options 实时/历史共用', () => {
  it('ConfirmRequest 携带 reviewSubmission 白名单；ToolPreflight/Summary 的 target.review.options 同形', () => {
    const request: ConfirmRequest = {
      runId: RUN,
      toolCallId: TOOL_ID,
      approved: true,
      reviewSubmission: { reviewerId: '102' }
    }
    const live: ToolPreflight = reviewPreflight()
    const summary: ToolPreflightSummary = reviewPreflightSummary()
    expect(request.reviewSubmission).toEqual({ reviewerId: '102' })
    expect(live.target.review?.options).toEqual(REVIEW_OPTIONS)
    expect(summary.target.review).toMatchObject({
      taskId: '3', precheckJobId: '41', options: REVIEW_OPTIONS
    })
    expect('reviewerId' in (summary.target.review ?? {})).toBe(false)
  })
})

describe('StartReviewCard 专用确认卡', () => {
  it('缺省 reviewerId 不预选；下拉必填且选择候选后可提交，关闭集外值不可提交', async () => {
    const wrapper = mount(StartReviewCard, {
      props: { part: pendingPart(), submitting: false, businessWriteBlocked: false }
    })
    expect(wrapper.find('input[type="radio"]').exists()).toBe(false)
    expect(wrapper.find('[role="radiogroup"]').exists()).toBe(false)
    const select = wrapper.get('[data-testid="start-review-options"]')
    expect(select.element.tagName).toBe('SELECT')
    expect((select.element as HTMLSelectElement).required).toBe(true)
    expect(select.attributes('required')).toBeDefined()
    expect(select.attributes('name')).toBe('reviewerId')
    expect(select.attributes('aria-required')).toBe('true')
    expect((select.element as HTMLSelectElement).value).toBe('')
    expect(select.findAll('option')).toHaveLength(3)
    expect(select.findAll('option')[0]?.text()).toBe('请选择复核人')
    const options = wrapper.findAll('[data-testid^="start-review-option-"]')
    expect(options).toHaveLength(2)
    expect(options.every((option) => option.element.tagName === 'OPTION')).toBe(true)
    const label = wrapper.get('[data-testid="start-review-reviewer-label"]')
    expect(label.element.tagName).toBe('LABEL')
    expect(label.attributes('for')).toBe(select.attributes('id'))
    expect(label.text()).not.toContain('*')
    expect(label.find('.sr-only').text()).toBe('必填')
    const submit = wrapper.get('[data-testid="start-review-submit"]')
    expect(submit.text()).toBe('提交')
    expect((submit.element as HTMLButtonElement).disabled).toBe(true)
    await submit.trigger('click')
    expect(wrapper.emitted('submit')).toBeUndefined()

    await select.setValue('103')
    expect((select.element as HTMLSelectElement).value).toBe('103')
    expect((submit.element as HTMLButtonElement).disabled).toBe(false)

    await select.setValue('')
    expect((select.element as HTMLSelectElement).value).toBe('')
    expect((submit.element as HTMLButtonElement).disabled).toBe(true)
    expect(select.findAll('option')[0]?.attributes('disabled')).toBeDefined()
    await submit.trigger('click')
    expect(wrapper.emitted('submit')).toBeUndefined()

    await select.setValue('103')
    expect((select.element as HTMLSelectElement).value).toBe('103')
    expect((submit.element as HTMLButtonElement).disabled).toBe(false)
    await submit.trigger('click')
    expect(wrapper.emitted('submit')).toEqual([[{ reviewerId: '103' }]])
  })

  it('即使旧载荷或消息携带 reviewerId，卡片仍默认空不预填，必须由用户选择后才能提交', async () => {
    const legacy = reviewPreflight()
    const legacyTarget = {
      ...legacy,
      target: {
        review: {
          ...legacy.target.review,
          reviewerId: '102'
        }
      }
    } as unknown as ToolPreflight
    const wrapper = mount(StartReviewCard, {
      props: {
        part: pendingPart({
          args: '{"reviewerId":"102"}',
          preflight: legacyTarget
        }),
        submitting: false,
        businessWriteBlocked: false
      }
    })
    expect(wrapper.find('input[type="radio"]').exists()).toBe(false)
    const select = wrapper.get('[data-testid="start-review-options"]')
    expect(select.element.tagName).toBe('SELECT')
    expect((select.element as HTMLSelectElement).value).toBe('')
    expect(wrapper.findAll('[data-testid^="start-review-option-"]')
      .every((option) => option.element.tagName === 'OPTION')).toBe(true)
    const submit = wrapper.get('[data-testid="start-review-submit"]')
    expect((submit.element as HTMLButtonElement).disabled).toBe(true)
    await submit.trigger('click')
    expect(wrapper.emitted('submit')).toBeUndefined()

    await select.setValue('102')
    expect((submit.element as HTMLButtonElement).disabled).toBe(false)
    await submit.trigger('click')
    expect(wrapper.emitted('submit')).toEqual([[{ reviewerId: '102' }]])
  })

  it('空候选（或缺失 target.review）：提示不可提交，仍可取消', async () => {
    const empty = mount(StartReviewCard, {
      props: {
        part: pendingPart({ preflight: reviewPreflight({ options: [] }) }),
        submitting: false,
        businessWriteBlocked: false
      }
    })
    expect(empty.get('[data-testid="start-review-empty"]').text()).toContain('暂无可选复核人')
    expect(empty.find('select').exists()).toBe(false)
    expect(empty.find('input[type="radio"]').exists()).toBe(false)
    expect(empty.findAll('[data-testid^="start-review-option-"]')).toHaveLength(0)
    expect((empty.get('[data-testid="start-review-submit"]').element as HTMLButtonElement).disabled).toBe(true)
    const cancel = empty.get('[data-testid="start-review-cancel"]')
    expect((cancel.element as HTMLButtonElement).disabled).toBe(false)
    await cancel.trigger('click')
    expect(empty.emitted('cancel')).toHaveLength(1)
    expect(empty.emitted('submit')).toBeUndefined()

    const missing = mount(StartReviewCard, {
      props: { part: pendingPart({ preflight: null }), submitting: false, businessWriteBlocked: false }
    })
    expect((missing.get('[data-testid="start-review-submit"]').element as HTMLButtonElement).disabled).toBe(true)
    await missing.get('[data-testid="start-review-cancel"]').trigger('click')
    expect(missing.emitted('cancel')).toHaveLength(1)
  })

  it('提交中禁用提交与取消并显示提交中；业务保护时禁用操作', async () => {
    const submitting = mount(StartReviewCard, {
      props: {
        part: pendingPart({ preflight: reviewPreflight() }),
        submitting: true,
        businessWriteBlocked: false
      }
    })
    expect((submitting.get('[data-testid="start-review-submit"]').element as HTMLButtonElement).disabled).toBe(true)
    expect(submitting.get('[data-testid="start-review-submit"]').text()).toContain('提交中')
    expect((submitting.get('[data-testid="start-review-cancel"]').element as HTMLButtonElement).disabled).toBe(true)
    expect(submitting.emitted('submit')).toBeUndefined()

    const blocked = mount(StartReviewCard, {
      props: {
        part: pendingPart({ preflight: reviewPreflight() }),
        submitting: false,
        businessWriteBlocked: true
      }
    })
    expect((blocked.get('[data-testid="start-review-submit"]').element as HTMLButtonElement).disabled).toBe(true)
  })

  it('只读复用同一表单布局：控件保留禁用，操作区与按钮不存在，成功回填权威 reviewerId', async () => {
    const readonlyPart = pendingPart({
      status: 'succeeded',
      decision: 'approved',
      requiresAction: false,
      preflight: reviewPreflight(),
      submittedValues: REVIEW_RESULT
    })
    const wrapper = mount(StartReviewCard, {
      props: { part: readonlyPart, readonly: true, submitting: false, businessWriteBlocked: false }
    })
    expect(wrapper.find('[data-testid="start-review-card"]').exists()).toBe(true)
    expect(wrapper.find('form').exists()).toBe(true)
    expect(wrapper.find('[data-testid="start-review-reviewer-label"]').exists()).toBe(true)
    const select = wrapper.get('[data-testid="start-review-options"]')
    expect(select.element.tagName).toBe('SELECT')
    expect((select.element as HTMLSelectElement).value).toBe('102')
    expect((select.element as HTMLSelectElement).required).toBe(true)
    expect(select.attributes('aria-required')).toBe('true')
    expect((select.element as HTMLSelectElement).disabled).toBe(true)
    expect(wrapper.find('[data-testid="start-review-assignment-facts"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-fact-reviewerName"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-actions"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-submit"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-cancel"]').exists()).toBe(false)
    expect(wrapper.emitted('submit')).toBeUndefined()
    expect(wrapper.emitted('cancel')).toBeUndefined()

    applyLocale('en-US')
    await wrapper.vm.$nextTick()
    expect((wrapper.get('[data-testid="start-review-options"]').element as HTMLSelectElement).value).toBe('102')
    expect(wrapper.find('[data-testid="start-review-actions"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-submit"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-cancel"]').exists()).toBe(false)
    expect(wrapper.get('[data-testid="start-review-reviewer-label"]').text()).not.toContain('*')
    expect(wrapper.get('[data-testid="start-review-reviewer-label"]').find('.sr-only').text()).toBe('Required')
  })

  it('已决 approved/rejected/cancelled/cancel 只读态均保留表单与禁用 select，操作区及按钮不存在', () => {
    const states: Array<[string, Partial<ToolPart>, string, string]> = [
      ['approved', {
        status: 'succeeded', decision: 'approved', requiresAction: false, submittedValues: REVIEW_RESULT
      }, '', '102'],
      ['rejected', { status: 'rejected', decision: 'rejected', requiresAction: false }, '103', '103'],
      ['cancelled/cancel', { status: 'cancelled', decision: 'cancel', requiresAction: false }, '103', '103']
    ]
    for (const [label, overrides, selectedReviewerId, expectedValue] of states) {
      const wrapper = mount(StartReviewCard, {
        props: {
          part: pendingPart(overrides),
          readonly: true,
          selectedReviewerId,
          submitting: false,
          businessWriteBlocked: false
        }
      })
      expect(wrapper.find('form').exists(), label).toBe(true)
      expect(wrapper.find('[data-testid="start-review-reviewer-label"]').exists(), label).toBe(true)
      const select = wrapper.get('[data-testid="start-review-options"]')
      expect(select.element.tagName, label).toBe('SELECT')
      expect((select.element as HTMLSelectElement).disabled, label).toBe(true)
      expect((select.element as HTMLSelectElement).value, label).toBe(expectedValue)
      expect(wrapper.find('[data-testid="start-review-actions"]').exists(), label).toBe(false)
      expect(wrapper.find('[data-testid="start-review-submit"]').exists(), label).toBe(false)
      expect(wrapper.find('[data-testid="start-review-cancel"]').exists(), label).toBe(false)
      expect(wrapper.emitted('submit'), label).toBeUndefined()
      expect(wrapper.emitted('cancel'), label).toBeUndefined()
      expect(wrapper.text().trim(), label).not.toBe('')
    }
  })

  it('只读取消/拒绝后保持同一表单非空白并保留当次选择，不回退摘要', async () => {
    const rejectedPart = pendingPart({
      status: 'rejected',
      decision: 'rejected',
      requiresAction: false,
      preflight: reviewPreflight()
    })
    const wrapper = mount(StartReviewCard, {
      props: {
        part: rejectedPart,
        readonly: true,
        selectedReviewerId: '103',
        submitting: false,
        businessWriteBlocked: false
      }
    })
    expect(wrapper.find('form').exists()).toBe(true)
    expect(wrapper.find('[data-testid="start-review-reviewer-label"]').exists()).toBe(true)
    const select = wrapper.get('[data-testid="start-review-options"]')
    expect(select.element.tagName).toBe('SELECT')
    expect((select.element as HTMLSelectElement).value).toBe('103')
    expect((select.element as HTMLSelectElement).disabled).toBe(true)
    expect(wrapper.text().trim()).not.toBe('')
    expect(wrapper.find('[data-testid="start-review-assignment-facts"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-actions"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-submit"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-cancel"]').exists()).toBe(false)
  })

  it('取消事件携带当次选择；同一实例切只读保留选择；权威 reviewerId 覆盖回填', async () => {
    const wrapper = mount(StartReviewCard, {
      props: { part: pendingPart(), submitting: false, businessWriteBlocked: false }
    })
    const select = wrapper.get('[data-testid="start-review-options"]')
    await select.setValue('103')
    await wrapper.get('[data-testid="start-review-cancel"]').trigger('click')
    expect(wrapper.emitted('cancel')).toEqual([['103']])

    await wrapper.setProps({ readonly: true, part: pendingPart({ status: 'rejected', decision: 'rejected', requiresAction: false }) })
    expect((wrapper.get('[data-testid="start-review-options"]').element as HTMLSelectElement).value).toBe('103')
    expect((wrapper.get('[data-testid="start-review-options"]').element as HTMLSelectElement).disabled).toBe(true)
    expect(wrapper.find('[data-testid="start-review-actions"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-submit"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-cancel"]').exists()).toBe(false)

    await wrapper.setProps({
      part: pendingPart({ status: 'succeeded', decision: 'approved', requiresAction: false, submittedValues: REVIEW_RESULT }),
      readonly: true
    })
    expect((wrapper.get('[data-testid="start-review-options"]').element as HTMLSelectElement).value).toBe('102')
    expect(wrapper.find('[data-testid="start-review-actions"]').exists()).toBe(false)
  })

  it('英文界面标题/按钮/空候选文案一致', async () => {
    applyLocale('en-US')
    const wrapper = mount(StartReviewCard, {
      props: {
        part: pendingPart({ preflight: reviewPreflight({ options: [] }) }),
        submitting: false,
        businessWriteBlocked: false
      }
    })
    expect(wrapper.text()).toContain('Reviewer')
    expect(wrapper.get('[data-testid="start-review-empty"]').text()).toContain('No reviewer')
    expect(wrapper.get('[data-testid="start-review-cancel"]').text()).toBe('Cancel')

    const ready = mount(StartReviewCard, {
      props: {
        part: pendingPart({ preflight: reviewPreflight() }),
        submitting: false,
        businessWriteBlocked: false
      }
    })
    const select = ready.get('[data-testid="start-review-options"]')
    expect(select.findAll('option')[0]?.text()).toBe('Select a reviewer')
    expect(ready.get('[data-testid="start-review-reviewer-label"]').text()).not.toContain('*')
    expect(ready.get('[data-testid="start-review-reviewer-label"]').find('.sr-only').text()).toBe('Required')
    expect(ready.get('[data-testid="start-review-submit"]').text()).toBe('Submit')
  })
})

describe('store start_review 提交、权威结果与同步', () => {
  it('提交前零分配：卡片出现后不调用 confirm/frontendToolResult/syncReview，段仅待决', () => {
    const store = useAiStore()
    armReviewGate(store)
    const part = findPart()
    expect(part).toMatchObject({
      name: 'start_review', kind2: 'CONFIRM', status: 'pending', requiresAction: true
    })
    expect(part?.preflight?.target.review?.options).toEqual(REVIEW_OPTIONS)
    expect(part?.submittedValues).toBeUndefined()
    expect(api.confirm).not.toHaveBeenCalled()
    expect(api.frontendToolResult).not.toHaveBeenCalled()
    expect(api.chat).not.toHaveBeenCalled()
    expect(syncHandler).not.toHaveBeenCalled()
  })

  it('普通 200 accepted 不立即 syncReview；真实 tool_result outcome=ok 后才同步一次且不本端写 submittedValues', async () => {
    const store = useAiStore()
    armReviewGate(store)

    await store.confirm(true, undefined, TOOL_ID, { reviewerId: '102' }, { propagateError: true })
    await flushPromises()

    expect(api.confirm).toHaveBeenCalledTimes(1)
    const payload = api.confirm.mock.calls[0]?.[0] as ConfirmRequest
    expect(payload).toMatchObject({
      runId: RUN,
      toolCallId: TOOL_ID,
      approved: true,
      reviewSubmission: { reviewerId: '102' }
    })
    expect('input' in payload).toBe(false)
    expect('importSubmission' in payload).toBe(false)
    expect(api.frontendToolResult).not.toHaveBeenCalled()
    expect(syncHandler).not.toHaveBeenCalled()
    expect(findPart()).toMatchObject({ status: 'running', decision: 'approved', requiresAction: false })
    expect(findPart()?.submittedValues).toBeUndefined()
    expect(store.notice).toBeNull()

    store.handleFrame({
      type: 'tool_result', runId: RUN, seq: '3', toolCallId: TOOL_ID, name: 'start_review',
      kind: 'CONFIRM', status: 'EXECUTED', outcome: 'ok', executed: true, result: REVIEW_RESULT_JSON
    } as never)
    await flushPromises()

    expect(syncHandler).toHaveBeenCalledTimes(1)
    expect(syncHandler).toHaveBeenCalledWith({ taskId: '3', toolCallId: TOOL_ID })
    expect(findPart()).toMatchObject({
      status: 'succeeded', decision: 'approved', requiresAction: false, submittedValues: REVIEW_RESULT
    })
    expect(store.notice).toBeNull()
  })

  it('防重：同一 toolCallId 重复提交只发一次 confirm；重复 tool_result 只同步一次', async () => {
    const store = useAiStore()
    armReviewGate(store)
    let resolveConfirm!: (value: unknown) => void
    api.confirm.mockReturnValueOnce(new Promise((resolve) => { resolveConfirm = resolve }))

    const first = store.confirm(true, undefined, TOOL_ID, { reviewerId: '102' }, { propagateError: true })
    const second = store.confirm(true, undefined, TOOL_ID, { reviewerId: '102' }, { propagateError: true })
    expect(api.confirm).toHaveBeenCalledTimes(1)
    resolveConfirm({ accepted: true, duplicate: false, runId: RUN, toolCallId: TOOL_ID, status: 'APPROVED', approved: true })
    await Promise.all([first, second])
    await flushPromises()

    expect(api.confirm).toHaveBeenCalledTimes(1)
    expect(syncHandler).not.toHaveBeenCalled()
    store.handleFrame({
      type: 'tool_result', runId: RUN, seq: '3', toolCallId: TOOL_ID, name: 'start_review',
      kind: 'CONFIRM', status: 'EXECUTED', outcome: 'ok', executed: true, result: REVIEW_RESULT_JSON
    } as never)
    store.handleFrame({
      type: 'tool_result', runId: RUN, seq: '4', toolCallId: TOOL_ID, name: 'start_review',
      kind: 'CONFIRM', status: 'EXECUTED', outcome: 'ok', executed: true, result: REVIEW_RESULT_JSON
    } as never)
    await flushPromises()

    expect(api.confirm).toHaveBeenCalledTimes(1)
    expect(syncHandler).toHaveBeenCalledTimes(1)
  })

  it('非法/缺失 reviewerSubmission 本地拒绝：零 confirm、卡保持待决可重试、无同步', async () => {
    const store = useAiStore()
    armReviewGate(store)

    await expect(store.confirm(true, undefined, TOOL_ID, { reviewerId: '' }, { propagateError: true }))
      .rejects.toBeInstanceOf(ApiError)
    expect(api.confirm).not.toHaveBeenCalled()
    expect(syncHandler).not.toHaveBeenCalled()
    expect(findPart()).toMatchObject({ status: 'pending', requiresAction: true })
    expect(findPart()?.submittedValues).toBeUndefined()
    expect(findPart()?.reason).toBeTruthy()

    await expect(store.confirm(true, undefined, TOOL_ID, { reviewerId: '102', extra: 'x' } as never, { propagateError: true }))
      .rejects.toBeInstanceOf(ApiError)
    await expect(store.confirm(true, undefined, TOOL_ID, { reviewerId: 102 } as never, { propagateError: true }))
      .rejects.toBeInstanceOf(ApiError)
    expect(api.confirm).not.toHaveBeenCalled()
  })

  it('非 start_review 的 CONFIRM 不携带 reviewSubmission；拒绝 start_review 也不携带', async () => {
    const store = useAiStore()
    store.sessionId = SESSION
    store.handleFrame({ type: 'start', runId: RUN, sessionId: SESSION, seq: '1' } as never)
    store.appendAssistantMessage()
    store.handleFrame({
      type: 'confirm_request', runId: RUN, toolCallId: 'create-1', name: 'create_task',
      args: '{"type":"IMPORT","title":"x"}', seq: '2'
    } as never)
    await store.confirm(true, undefined, 'create-1', { reviewerId: '102' } as never)
    const createPayload = api.confirm.mock.calls[0]?.[0] as ConfirmRequest
    expect('reviewSubmission' in createPayload).toBe(false)

    armReviewGate(store, { toolCallId: 'sr-cancel', sessionId: 'sess-cancel', runId: 'run-cancel' })
    api.confirm.mockClear()
    await store.confirm(false, '用户拒绝执行', 'sr-cancel')
    const cancelPayload = api.confirm.mock.calls[0]?.[0] as ConfirmRequest
    expect(cancelPayload).toMatchObject({ approved: false })
    expect('reviewSubmission' in cancelPayload).toBe(false)
    expect(syncHandler).not.toHaveBeenCalled()
    expect(findPart('sr-cancel')).toMatchObject({
      status: 'rejected', decision: 'rejected', requiresAction: false
    })
    expect(findPart('sr-cancel')?.submittedValues).toBeUndefined()
  })

  it('成功结果帧才写入权威 submittedValues（解析后端结果 JSON）；同步不重复、不触发前端回灌', async () => {
    const store = useAiStore()
    armReviewGate(store)
    await store.confirm(true, undefined, TOOL_ID, { reviewerId: '102' }, { propagateError: true })
    await flushPromises()
    expect(syncHandler).not.toHaveBeenCalled()
    expect(findPart()?.submittedValues).toBeUndefined()

    store.handleFrame({
      type: 'tool_result', runId: RUN, seq: '3', toolCallId: TOOL_ID, name: 'start_review',
      kind: 'CONFIRM', status: 'EXECUTED', outcome: 'ok', executed: true, result: REVIEW_RESULT_JSON
    } as never)
    await flushPromises()

    const part = findPart()
    expect(part).toMatchObject({
      name: 'start_review', status: 'succeeded', decision: 'approved', requiresAction: false,
      submittedValues: REVIEW_RESULT
    })
    expect(syncHandler).toHaveBeenCalledTimes(1)
    expect(api.frontendToolResult).not.toHaveBeenCalled()
    expect(store.activeForm).toBeNull()
  })

  it('失败结果帧/非 JSON 结果不伪造 submittedValues；outcome=failed 不触发 syncReview', async () => {
    const store = useAiStore()
    armReviewGate(store)
    store.handleFrame({
      type: 'tool_result', runId: RUN, seq: '3', toolCallId: TOOL_ID, name: 'start_review',
      kind: 'CONFIRM', status: 'EXECUTED', outcome: 'ok', executed: true, result: '已受理提交复核'
    } as never)
    expect(findPart()?.status).toBe('succeeded')
    expect(findPart()?.submittedValues).toBeUndefined()
    await flushPromises()
    expect(syncHandler).toHaveBeenCalledTimes(1)

    const failedStore = useAiStore()
    failedStore.adoptFreshSession()
    syncHandler.mockClear()
    armReviewGate(failedStore, { toolCallId: 'sr-failed' })
    failedStore.handleFrame({
      type: 'tool_result', runId: RUN, seq: '3', toolCallId: 'sr-failed', name: 'start_review',
      kind: 'CONFIRM', status: 'EXECUTED', outcome: 'failed', executed: false, result: '{"foo":"bar"}',
      reason: '复核失败'
    } as never)
    await flushPromises()
    expect(findPart('sr-failed')).toMatchObject({ status: 'failed', requiresAction: false })
    expect(findPart('sr-failed')?.submittedValues).toBeUndefined()
    expect(syncHandler).not.toHaveBeenCalled()
  })

  it('409 幂等受理：不覆盖先到权威 submittedValues、同步一次、不本地写入 reviewer；后续 tool_result 不重复同步', async () => {
    const store = useAiStore()
    armReviewGate(store)
    const authoritative = {
      taskId: '3', reviewerId: '103', reviewerName: '复核人03', reviewStatus: 'PENDING_REVIEW',
      currentStep: 'REVIEW', reviewPrecheckJobId: '41'
    }
    findPart()!.submittedValues = { ...authoritative }
    api.confirm.mockRejectedValueOnce(new ApiError('Conflict', 409, ErrorCode.DUPLICATE_TOOL_CALL_ID, {
      status: 'EXECUTED'
    }))

    await store.confirm(true, undefined, TOOL_ID, { reviewerId: '102' }, { propagateError: true })
    await flushPromises()

    expect(syncHandler).toHaveBeenCalledTimes(1)
    expect(syncHandler).toHaveBeenCalledWith({ taskId: '3', toolCallId: TOOL_ID })
    expect(findPart()?.submittedValues).toEqual(authoritative)
    expect(api.frontendToolResult).not.toHaveBeenCalled()

    store.handleFrame({
      type: 'tool_result', runId: RUN, seq: '3', toolCallId: TOOL_ID, name: 'start_review',
      kind: 'CONFIRM', status: 'EXECUTED', outcome: 'ok', executed: true,
      result: JSON.stringify(authoritative)
    } as never)
    await flushPromises()
    expect(syncHandler).toHaveBeenCalledTimes(1)
    expect(findPart()?.submittedValues).toEqual(authoritative)
  })

  it('业务拒绝失败保持待决可重试并显示原因；不写 submittedValues、不同步', async () => {
    const store = useAiStore()
    armReviewGate(store)
    api.confirm.mockRejectedValueOnce(new ApiError('invalid', 400, 'REVIEWER_INVALID', {
      code: 'REVIEWER_INVALID',
      message: '复核人参数无效，请重新选择。'
    }))

    await expect(store.confirm(true, undefined, TOOL_ID, { reviewerId: '102' }, { propagateError: true }))
      .rejects.toBeInstanceOf(ApiError)
    await flushPromises()

    expect(findPart()).toMatchObject({ status: 'pending', requiresAction: true })
    expect(findPart()?.reason).toContain('复核人参数无效')
    expect(findPart()?.submittedValues).toBeUndefined()
    expect(syncHandler).not.toHaveBeenCalled()
    expect(store.gateSubmissionOf(TOOL_ID)).toBeNull()
  })

  it('未知结局（5xx/网络）：进入权威对账瞬态，不写 submittedValues、不同步', async () => {
    const store = useAiStore()
    armReviewGate(store)
    api.confirm.mockRejectedValueOnce(new ApiError('server error', 503, 'SERVICE_UNAVAILABLE', null))

    await store.confirm(true, undefined, TOOL_ID, { reviewerId: '102' }, { propagateError: true })
    await flushPromises()

    expect(store.gateSubmissionOf(TOOL_ID)?.syncing).toBe(true)
    expect(findPart()?.submittedValues).toBeUndefined()
    expect(syncHandler).not.toHaveBeenCalled()
  })

  it('取消（拒绝）不分配、不同步；停止取消待决卡且不分配、不同步、刷新不复活', async () => {
    const store = useAiStore()
    armReviewGate(store, { toolCallId: 'sr-reject' })
    await store.confirm(false, '用户拒绝执行', 'sr-reject')
    await flushPromises()
    expect(api.confirm).toHaveBeenCalledTimes(1)
    expect(api.confirm.mock.calls[0]?.[0]).toMatchObject({ approved: false, toolCallId: 'sr-reject' })
    expect(findPart('sr-reject')).toMatchObject({
      status: 'rejected', decision: 'rejected', requiresAction: false
    })
    expect(syncHandler).not.toHaveBeenCalled()
    expect(api.frontendToolResult).not.toHaveBeenCalled()

    api.confirm.mockClear()
    armReviewGate(store, { toolCallId: 'sr-stop', sessionId: 'sess-stop', runId: 'run-stop' })
    await store.stop()
    await flushPromises()
    expect(api.cancel).toHaveBeenCalledTimes(1)
    expect(api.confirm).not.toHaveBeenCalled()
    expect(syncHandler).not.toHaveBeenCalled()
    expect(findPart('sr-stop')).toMatchObject({
      status: 'cancelled', decision: 'cancel', requiresAction: false
    })
    expect(findPart('sr-stop')?.submittedValues).toBeUndefined()
  })

  it('停止发生在 confirm 在途：迟到成功回包不触发同步、不写 submittedValues', async () => {
    const store = useAiStore()
    armReviewGate(store)
    let resolveConfirm!: (value: unknown) => void
    api.confirm.mockReturnValueOnce(new Promise((resolve) => { resolveConfirm = resolve }))

    const pending = store.confirm(true, undefined, TOOL_ID, { reviewerId: '102' }, { propagateError: true })
    await flushPromises()
    await store.stop()
    resolveConfirm({ accepted: true, duplicate: false, runId: RUN, toolCallId: TOOL_ID, status: 'APPROVED', approved: true })
    await pending
    await flushPromises()

    expect(syncHandler).not.toHaveBeenCalled()
    expect(findPart(TOOL_ID)?.submittedValues).toBeUndefined()
  })

  it('停止轮已受理的真实 tool_result outcome=ok 仍同步一次并写入权威结果', async () => {
    const store = useAiStore()
    armReviewGate(store)
    await store.confirm(true, undefined, TOOL_ID, { reviewerId: '102' }, { propagateError: true })
    await flushPromises()
    expect(syncHandler).not.toHaveBeenCalled()
    await store.stop()
    await flushPromises()
    expect(syncHandler).not.toHaveBeenCalled()

    store.handleFrame({
      type: 'tool_result', runId: RUN, seq: '3', toolCallId: TOOL_ID, name: 'start_review',
      kind: 'CONFIRM', status: 'EXECUTED', outcome: 'ok', executed: true, result: REVIEW_RESULT_JSON
    } as never)
    await flushPromises()

    expect(syncHandler).toHaveBeenCalledTimes(1)
    expect(syncHandler).toHaveBeenCalledWith({ taskId: '3', toolCallId: TOOL_ID })
    expect(findPart()).toMatchObject({
      status: 'succeeded', submittedValues: REVIEW_RESULT, requiresAction: false
    })
    expect(store.notice).toBeNull()
  })

  it('切任务后 tool_result 到达：按提交时任务号调用一次同步，失败不在新现场提示', async () => {
    const store = useAiStore()
    armReviewGate(store)
    await store.confirm(true, undefined, TOOL_ID, { reviewerId: '102' }, { propagateError: true })
    await flushPromises()
    useWorkspaceStore().setTaskId('4', 'IMPORT')
    syncHandler.mockResolvedValueOnce({ok: false, reason: '任务已切换'})

    store.handleFrame({
      type: 'tool_result', runId: RUN, seq: '3', toolCallId: TOOL_ID, name: 'start_review',
      kind: 'CONFIRM', status: 'EXECUTED', outcome: 'ok', executed: true, result: REVIEW_RESULT_JSON
    } as never)
    await flushPromises()

    expect(syncHandler).toHaveBeenCalledTimes(1)
    expect(syncHandler).toHaveBeenCalledWith({ taskId: '3', toolCallId: TOOL_ID })
    expect(store.notice).toBeNull()
    expect(store.noticeSeverity).not.toBe('warning')
  })

  it('身份变化后迟到 tool_result 不同步到新现场提示', async () => {
    const store = useAiStore()
    armReviewGate(store)
    await store.confirm(true, undefined, TOOL_ID, { reviewerId: '102' }, { propagateError: true })
    await flushPromises()
    store.sessionIdentity = {tenantId: '8', userId: '81'} as never
    syncHandler.mockResolvedValueOnce({ok: false, reason: '身份已切换'})

    store.handleFrame({
      type: 'tool_result', runId: RUN, seq: '3', toolCallId: TOOL_ID, name: 'start_review',
      kind: 'CONFIRM', status: 'EXECUTED', outcome: 'ok', executed: true, result: REVIEW_RESULT_JSON
    } as never)
    await flushPromises()

    expect(store.notice).toBeNull()
    expect(store.noticeSeverity).not.toBe('warning')
  })

  it('缺宿主/空消息的停止轮 tool_result 不触发同步也不提示', async () => {
    const store = useAiStore()
    store.sessionId = SESSION
    store.messages = []
    store.stopped = true
    store.handleFrame({
      type: 'tool_result', runId: RUN, seq: '1', toolCallId: TOOL_ID, name: 'start_review',
      kind: 'CONFIRM', status: 'EXECUTED', outcome: 'ok', executed: true, result: REVIEW_RESULT_JSON
    } as never)
    await flushPromises()

    expect(syncHandler).not.toHaveBeenCalled()
    expect(store.notice).toBeNull()
  })
})

describe('AiPanel 接入：start_review 专用卡与只读权威结果', () => {
  it('待决 start_review 渲染专用卡（无通用 hitl-gate/独立生成式表单），提交走 confirm reviewSubmission', async () => {
    const store = useAiStore()
    armReviewGate(store)
    const wrapper = await mountPanel()

    expect(wrapper.find('[data-testid="pending-card-sr-1"]').exists()).toBe(true)
    expect(wrapper.get('[data-testid="card-title-sr-1"]').text()).toBe('提交复核')
    expect(wrapper.find('[data-testid="start-review-card"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="hitl-gate"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="gate-actions"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="form-renderer-stub"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-option-103"]').exists()).toBe(true)
    expect(wrapper.find('input[type="radio"]').exists()).toBe(false)
    const select = wrapper.get('[data-testid="start-review-options"]')
    expect(select.element.tagName).toBe('SELECT')
    expect((select.element as HTMLSelectElement).required).toBe(true)
    expect((select.element as HTMLSelectElement).value).toBe('')
    expect((wrapper.get('[data-testid="start-review-submit"]').element as HTMLButtonElement).disabled).toBe(true)
    expect(api.confirm).not.toHaveBeenCalled()
    expect(syncHandler).not.toHaveBeenCalled()

    await select.setValue('102')
    expect((wrapper.get('[data-testid="start-review-submit"]').element as HTMLButtonElement).disabled).toBe(false)
    await wrapper.get('[data-testid="start-review-submit"]').trigger('click')
    await vi.waitFor(() => expect(api.confirm).toHaveBeenCalledTimes(1))
    expect(api.confirm.mock.calls[0]?.[0]).toMatchObject({
      toolCallId: 'sr-1', approved: true, reviewSubmission: { reviewerId: '102' }
    })
    expect(api.frontendToolResult).not.toHaveBeenCalled()
    expect(syncHandler).not.toHaveBeenCalled()
    store.handleFrame({
      type: 'tool_result', runId: RUN, seq: '3', toolCallId: 'sr-1', name: 'start_review',
      kind: 'CONFIRM', status: 'EXECUTED', outcome: 'ok', executed: true, result: REVIEW_RESULT_JSON
    } as never)
    await vi.waitFor(() => expect(syncHandler).toHaveBeenCalledTimes(1))
    wrapper.unmount()
  })

  it('提交后同一表单保持只读布局并回填权威 reviewerId，操作区与按钮不存在，JSON 原文不直出', async () => {
    const store = useAiStore()
    store.messages = [{
      id: 'a-done', role: 'assistant', content: '', reasoning: '', toolRuns: [], pendingCall: null,
      streaming: false, done: true,
      parts: [pendingPart({
        toolCallId: 'sr-done', status: 'succeeded', decision: 'approved', requiresAction: false,
        preflight: reviewPreflight(), result: REVIEW_RESULT_JSON,
        submittedValues: REVIEW_RESULT
      })]
    } as ChatMessage]
    store.historyLoaded = true

    const wrapper = await mountPanel()
    await flushPromises()

    expect(wrapper.find('[data-testid="hitl-receipt"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="start-review-card"]').exists()).toBe(true)
    expect(wrapper.find('form').exists()).toBe(true)
    expect(wrapper.find('[data-testid="start-review-reviewer-label"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="start-review-reviewer-label"]').text()).not.toContain('*')
    const select = wrapper.get('[data-testid="start-review-options"]').element as HTMLSelectElement
    expect(select.value).toBe('102')
    expect(select.required).toBe(true)
    expect(select.disabled).toBe(true)
    expect(wrapper.find('[data-testid="start-review-assignment-facts"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-actions"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-submit"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-cancel"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="hitl-gate"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('"reviewerName"')
    wrapper.unmount()
  })

  it('点击提交当次同步立即显示提交中，不等待 confirm POST 返回', async () => {
    const store = useAiStore()
    armReviewGate(store)
    let resolveConfirm: (value: unknown) => void = () => undefined
    api.confirm.mockImplementation(() => new Promise((resolve) => {
      resolveConfirm = resolve
    }))
    const wrapper = await mountPanel()
    const select = wrapper.get('[data-testid="start-review-options"]')
    await select.setValue('102')
    await wrapper.get('[data-testid="start-review-submit"]').trigger('click')
    await wrapper.vm.$nextTick()

    const submitting = wrapper.get('[data-testid="start-review-submit"]')
    expect(submitting.text()).toContain('提交中')
    expect(submitting.text()).not.toContain('提交复核')
    expect((submitting.element as HTMLButtonElement).disabled).toBe(true)
    expect((wrapper.get('[data-testid="start-review-cancel"]').element as HTMLButtonElement).disabled).toBe(true)
    expect((wrapper.get('[data-testid="start-review-options"]').element as HTMLSelectElement).disabled).toBe(true)
    expect((wrapper.get('[data-testid="start-review-options"]').element as HTMLSelectElement).value).toBe('102')
    expect(api.confirm).toHaveBeenCalledTimes(1)
    resolveConfirm({
      accepted: true, duplicate: false, runId: RUN, toolCallId: TOOL_ID, status: 'APPROVED', approved: true
    })
    await flushPromises()
    wrapper.unmount()
  })

  it('取消后同一表单保持非空白只读并清理当次未提交选择，操作区和按钮不存在', async () => {
    const store = useAiStore()
    armReviewGate(store)
    const wrapper = await mountPanel()
    const select = wrapper.get('[data-testid="start-review-options"]')
    await select.setValue('103')
    await wrapper.get('[data-testid="start-review-cancel"]').trigger('click')
    await flushPromises()

    expect(api.confirm).toHaveBeenCalledTimes(1)
    const cancelPayload = api.confirm.mock.calls[0]?.[0] as ConfirmRequest
    expect(cancelPayload).toMatchObject({ toolCallId: 'sr-1', approved: false, reason: '用户拒绝执行' })
    expect('reviewSubmission' in cancelPayload).toBe(false)
    expect(wrapper.find('[data-testid="hitl-receipt"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="start-review-card"]').exists()).toBe(true)
    expect(wrapper.find('form').exists()).toBe(true)
    expect(wrapper.find('[data-testid="start-review-assignment-facts"]').exists()).toBe(false)
    const readonlySelect = wrapper.get('[data-testid="start-review-options"]').element as HTMLSelectElement
    expect(readonlySelect.value).toBe('')
    expect(readonlySelect.disabled).toBe(true)
    expect(wrapper.find('[data-testid="start-review-actions"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-submit"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-cancel"]').exists()).toBe(false)
    expect(wrapper.text().trim()).not.toBe('')
    wrapper.unmount()
  })

  it('停止待决 start_review 不写后端：只读保留表单与禁用 select，操作区和按钮不存在', async () => {
    const store = useAiStore()
    armReviewGate(store, { toolCallId: 'sr-stop', sessionId: 'sess-stop', runId: 'run-stop' })
    const wrapper = await mountPanel()
    const select = wrapper.get('[data-testid="start-review-options"]')
    await select.setValue('103')
    await store.stop()
    await flushPromises()

    expect(api.cancel).toHaveBeenCalledTimes(1)
    expect(api.confirm).not.toHaveBeenCalled()
    expect(api.frontendToolResult).not.toHaveBeenCalled()
    expect(syncHandler).not.toHaveBeenCalled()
    expect(findPart('sr-stop')).toMatchObject({
      status: 'cancelled', decision: 'cancel', requiresAction: false
    })
    expect(findPart('sr-stop')?.submittedValues).toBeUndefined()
    expect(wrapper.find('[data-testid="hitl-receipt"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="start-review-card"]').exists()).toBe(true)
    expect(wrapper.find('form').exists()).toBe(true)
    expect(wrapper.find('[data-testid="start-review-reviewer-label"]').exists()).toBe(true)
    const readonlySelect = wrapper.get('[data-testid="start-review-options"]').element as HTMLSelectElement
    expect(readonlySelect.value).toBe('')
    expect(readonlySelect.disabled).toBe(true)
    expect(wrapper.find('[data-testid="start-review-actions"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-submit"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-cancel"]').exists()).toBe(false)
    expect(wrapper.text().trim()).not.toBe('')
    wrapper.unmount()
  })

  it('浏览器未知：start_review 保留原交互卡实例与复核人选择，无状态标签且操作禁用；权威 PENDING 恢复可编辑', async () => {
    const store = useAiStore()
    armReviewGate(store)
    api.confirm.mockRejectedValue(new ApiError('Network Error', 0, 'NETWORK_ERROR', null))
    const wrapper = await mountPanel()
    const selectEl = wrapper.get('[data-testid="start-review-options"]').element as HTMLSelectElement
    await wrapper.get('[data-testid="start-review-options"]').setValue('103')
    await wrapper.get('[data-testid="start-review-submit"]').trigger('click')
    await flushPromises()

    expect(findPart()).toMatchObject({
      status: 'unknown', decision: undefined, submittedValues: undefined, requiresAction: false
    })
    expect(wrapper.get('[data-testid="start-review-options"]').element).toBe(selectEl)
    expect(wrapper.find('[data-testid="ro-badge-sr-1"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="card-status-sr-1"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-actions"]').exists()).toBe(true)
    const unknownSelect = wrapper.get('[data-testid="start-review-options"]').element as HTMLSelectElement
    expect(unknownSelect.value).toBe('103')
    expect(unknownSelect.disabled).toBe(true)
    expect(wrapper.get('[data-testid="start-review-submit"]').attributes('disabled')).toBeDefined()
    expect(wrapper.get('[data-testid="start-review-cancel"]').attributes('disabled')).toBeDefined()

    api.runsCurrent.mockResolvedValue(snapshot([pendingEntry(TOOL_ID)]))
    await store.syncGateFromAuthority(TOOL_ID)
    await flushPromises()

    expect(findPart()).toMatchObject({status: 'pending', requiresAction: true, decision: undefined})
    expect(wrapper.get('[data-testid="start-review-options"]').element).toBe(selectEl)
    const restoredSelect = wrapper.get('[data-testid="start-review-options"]').element as HTMLSelectElement
    expect(restoredSelect.value).toBe('103')
    expect(restoredSelect.disabled).toBe(false)
    expect(wrapper.get('[data-testid="start-review-submit"]').attributes('disabled')).toBeUndefined()
    expect(wrapper.get('[data-testid="start-review-cancel"]').attributes('disabled')).toBeUndefined()
    wrapper.unmount()
  })

  it('mismatch 结算后 start_review 保持只读、清空当次选择且不落提交值', async () => {
    const store = useAiStore()
    armReviewGate(store)
    const wrapper = await mountPanel()
    await wrapper.get('[data-testid="start-review-options"]').setValue('103')
    store.applyContextMismatchSettled(TOOL_ID)
    await flushPromises()

    expect(findPart()).toMatchObject({
      status: 'rejected', userTextCode: 'TASK_CONTEXT_MISMATCH', requiresAction: false
    })
    expect(findPart()?.submittedValues).toBeUndefined()
    const readonlySelect = wrapper.get('[data-testid="start-review-options"]').element as HTMLSelectElement
    expect(readonlySelect.value).toBe('')
    expect(readonlySelect.disabled).toBe(true)
    expect(wrapper.find('[data-testid="start-review-actions"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('提交失败经 Vue 事件链传播，不因丢弃 Promise 变成未处理 rejection，卡保持待决可重试', async () => {
    const store = useAiStore()
    armReviewGate(store)
    api.confirm.mockRejectedValueOnce(new ApiError('invalid', 400, 'REVIEWER_INVALID', {
      code: 'REVIEWER_INVALID',
      message: '复核人参数无效，请重新选择。'
    }))
    const errors: unknown[] = []
    const { default: AiPanel } = await import('@/components/AiPanel/AiPanel.vue')
    const wrapper = mount(AiPanel, {
      global: {
        stubs: { ...baseStubs },
        config: { errorHandler: (error: unknown) => { errors.push(error) } }
      }
    })
    await flushPromises()
    const select = wrapper.get('[data-testid="start-review-options"]')
    await select.setValue('102')
    await wrapper.get('[data-testid="start-review-submit"]').trigger('click')
    await vi.waitFor(() => expect(errors).toHaveLength(1))
    expect(errors[0]).toBeInstanceOf(ApiError)
    expect(findPart()).toMatchObject({ status: 'pending', requiresAction: true })
    expect(findPart()?.reason).toContain('复核人参数无效')
    expect(findPart()?.submittedValues).toBeUndefined()
    expect(store.gateSubmissionOf(TOOL_ID)).toBeNull()
    expect(syncHandler).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('其他 CONFIRM 仍渲染通用确认卡（不误入复核卡）', async () => {
    const store = useAiStore()
    store.sessionId = SESSION
    store.handleFrame({ type: 'start', runId: RUN, sessionId: SESSION, seq: '1' } as never)
    store.appendAssistantMessage()
    store.handleFrame({
      type: 'confirm_request', runId: RUN, toolCallId: 'create-1', name: 'create_task',
      args: '{"type":"IMPORT","title":"导入任务"}', seq: '2'
    } as never)
    const wrapper = await mountPanel()
    expect(wrapper.find('[data-testid="hitl-gate"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="start-review-card"]').exists()).toBe(false)
    wrapper.unmount()
  })
})

describe('刷新恢复：同一张 start_review 卡，不重调模型、不重复分配', () => {
  it('过期镜像 + history pending + snapshot PENDING：恢复可操作卡并保留 target.review/options，零 model/confirm 调用', async () => {
    const store = useAiStore()
    store.sessionId = SESSION
    api.history.mockResolvedValue(historyPending())
    api.runsCurrent.mockResolvedValue(snapshot([pendingEntry()]))

    await store.loadHistory()
    await flushPromises()

    const part = findPart('sr-history')
    expect(part).toMatchObject({
      name: 'start_review', kind2: 'CONFIRM', status: 'pending', requiresAction: true
    })
    expect(part?.preflight?.target.review).toMatchObject({
      taskId: '3', precheckJobId: '41', options: REVIEW_OPTIONS
    })
    expect(part?.submittedValues).toBeUndefined()
    expect(api.chat).not.toHaveBeenCalled()
    expect(api.confirm).not.toHaveBeenCalled()
    expect(api.frontendToolResult).not.toHaveBeenCalled()
    expect(syncHandler).not.toHaveBeenCalled()
    expect(store.activeForm).toBeNull()

    const wrapper = await mountPanel()
    expect(wrapper.find('[data-testid="start-review-card"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="hitl-gate"]').exists()).toBe(false)
    expect(wrapper.get('[data-testid="card-title-sr-history"]').text()).toBe('提交复核')
    expect(wrapper.find('input[type="radio"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-option-102"]').exists()).toBe(true)
    const select = wrapper.get('[data-testid="start-review-options"]')
    expect(select.element.tagName).toBe('SELECT')
    expect((select.element as HTMLSelectElement).value).toBe('')
    expect((wrapper.get('[data-testid="start-review-submit"]').element as HTMLButtonElement).disabled).toBe(true)
    wrapper.unmount()
  }, 20000)

  it('历史成功 start_review：从 TOOL responseData 解析权威 submittedValues，只读卡直接展示', async () => {
    const store = useAiStore()
    store.sessionId = SESSION
    api.history.mockResolvedValue(historySucceeded())
    api.runsCurrent.mockResolvedValue({
      found: false, runId: null, snapshotStatus: null, pendingEntries: [],
      unresolvedExternal: [], awaitingExternal: false, archiveMaxSeq: '0'
    })

    await store.loadHistory()
    await flushPromises()

    const part = findPart('sr-history')
    expect(part).toMatchObject({
      name: 'start_review', status: 'succeeded', decision: 'approved',
      requiresAction: false, submittedValues: REVIEW_RESULT
    })
    expect(part?.preflight?.target.review?.options).toEqual(REVIEW_OPTIONS)
    expect(api.chat).not.toHaveBeenCalled()
    expect(api.confirm).not.toHaveBeenCalled()
    expect(api.frontendToolResult).not.toHaveBeenCalled()
    expect(syncHandler).toHaveBeenCalledTimes(1)
    expect(syncHandler).toHaveBeenCalledWith({ taskId: '3', toolCallId: 'sr-history' })

    const wrapper = await mountPanel()
    expect(wrapper.find('form').exists()).toBe(true)
    const select = wrapper.get('[data-testid="start-review-options"]').element as HTMLSelectElement
    expect(select.value).toBe('102')
    expect(select.disabled).toBe(true)
    expect(wrapper.find('[data-testid="start-review-assignment-facts"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-actions"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-submit"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-cancel"]').exists()).toBe(false)
    wrapper.unmount()
  }, 20000)

  it('历史成功刷新：只读表单默认展开可见（非折叠摘要行），保留权威选择且不可操作', async () => {
    const store = useAiStore()
    store.sessionId = SESSION
    api.history.mockResolvedValue(historySucceeded())
    api.runsCurrent.mockResolvedValue({
      found: false, runId: null, snapshotStatus: null, pendingEntries: [],
      unresolvedExternal: [], awaitingExternal: false, archiveMaxSeq: '0'
    })

    await store.loadHistory()
    await flushPromises()

    const wrapper = await mountPanel()
    const roBody = wrapper.find('[data-testid="ro-body-sr-history"]')
    expect(roBody.exists()).toBe(true)
    expect(roBody.attributes('style') ?? '').not.toContain('display: none')
    expect(wrapper.find('[data-testid="start-review-card"]').exists()).toBe(true)
    expect(wrapper.find('form').exists()).toBe(true)
    expect(wrapper.find('[data-testid="start-review-assignment-facts"]').exists()).toBe(false)
    const select = wrapper.get('[data-testid="start-review-options"]').element as HTMLSelectElement
    expect(select.value).toBe('102')
    expect(select.disabled).toBe(true)
    expect(wrapper.find('[data-testid="start-review-actions"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-submit"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-cancel"]').exists()).toBe(false)
    expect(wrapper.get('[data-testid="card-title-sr-history"]').text()).toBe('提交复核')
    wrapper.unmount()
  }, 20000)

  it('历史取消刷新：同一只读表单默认展开非空白、空选择不可操作，不恢复为待决定卡', async () => {
    const store = useAiStore()
    store.sessionId = SESSION
    api.history.mockResolvedValue(historyCancelled())
    api.runsCurrent.mockResolvedValue({
      found: false, runId: null, snapshotStatus: null, pendingEntries: [],
      unresolvedExternal: [], awaitingExternal: false, archiveMaxSeq: '0'
    })

    await store.loadHistory()
    await flushPromises()

    const part = findPart('sr-history')
    expect(part).toMatchObject({
      name: 'start_review', status: 'rejected', decision: 'rejected',
      requiresAction: false, result: '已拒绝，本次未执行。'
    })

    const wrapper = await mountPanel()
    const roBody = wrapper.find('[data-testid="ro-body-sr-history"]')
    expect(roBody.exists()).toBe(true)
    expect(roBody.attributes('style') ?? '').not.toContain('display: none')
    expect(wrapper.find('[data-testid="start-review-card"]').exists()).toBe(true)
    expect(wrapper.find('form').exists()).toBe(true)
    expect(wrapper.find('[data-testid="start-review-assignment-facts"]').exists()).toBe(false)
    const select = wrapper.get('[data-testid="start-review-options"]').element as HTMLSelectElement
    expect(select.value).toBe('')
    expect(select.disabled).toBe(true)
    expect(wrapper.find('[data-testid="start-review-option-102"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="start-review-option-103"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="start-review-actions"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-submit"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-cancel"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="hitl-receipt"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="pending-card-sr-history"]').exists()).toBe(false)
    wrapper.unmount()
  }, 20000)

  it('刷新看到历史成功结果（已决）不重建可操作卡、历史权威结果触发 sync 一次且重复加载不重复', async () => {
    const store = useAiStore()
    store.sessionId = SESSION
    api.history.mockResolvedValue(historySucceeded())
    api.runsCurrent.mockResolvedValue(snapshot([{
      ...pendingEntry(),
      entryStatus: 'EXECUTED'
    }]))

    await store.loadHistory()
    await flushPromises()

    const part = findPart('sr-history')
    expect(part).toMatchObject({ status: 'succeeded', decision: 'approved', requiresAction: false })
    expect(part?.requiresAction).toBe(false)
    expect(store.messages.some((message) => message.pendingCall !== null)).toBe(false)
    expect(syncHandler).toHaveBeenCalledTimes(1)
    expect(syncHandler).toHaveBeenCalledWith({ taskId: '3', toolCallId: 'sr-history' })
    expect(api.chat).not.toHaveBeenCalled()

    await store.loadHistory()
    await flushPromises()
    expect(syncHandler).toHaveBeenCalledTimes(1)
  }, 20000)
})

describe('PRECHECK_FAILED 可见失败通道（非法参数/基础设施不可用）：不形成有效确认卡，显示真实失败原因', () => {
  it('历史 PRECHECK_FAILED（非法参数可见失败，failed 无 decision）：不渲染 start_review 表单/控件，显示预检失败摘要', async () => {
    const store = useAiStore()
    store.sessionId = SESSION
    api.history.mockResolvedValue(historyPrecheckFailed())
    api.runsCurrent.mockResolvedValue({
      found: false, runId: null, snapshotStatus: null, pendingEntries: [],
      unresolvedExternal: [], awaitingExternal: false, archiveMaxSeq: '0'
    })

    await store.loadHistory()
    await flushPromises()

    const part = findPart('sr-fail')
    expect(part).toMatchObject({
      name: 'start_review', status: 'failed', requiresAction: false
    })
    expect(part?.decision).toBeUndefined()
    expect(part?.submittedValues).toBeUndefined()

    const wrapper = await mountPanel()
    expect(wrapper.find('[data-testid="hitl-receipt"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-card"]').exists()).toBe(false)
    expect(wrapper.find('form').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-options"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-submit"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-cancel"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="tool-card-sr-fail"]').exists()).toBe(true)
    expect(wrapper.get('[data-testid="card-status-sr-fail"]').text()).toBe('失败')
    expect(wrapper.text()).toContain('本次操作未执行，请先完成以下准备：')
    expect(wrapper.text()).toContain('当前操作的前置条件尚未满足')
    expect(wrapper.text()).not.toContain('"reasons"')
    wrapper.unmount()
  }, 20000)

  it('实时 tool_result PRECHECK_FAILED：关闭为普通失败卡，不出现禁用同构表单，显示失败原因', async () => {
    const store = useAiStore()
    const preflight = failedPreflight()
    armReviewGate(store, { toolCallId: 'sr-live-fail', preflight })
    const wrapperBefore = await mountPanel()
    expect(wrapperBefore.find('[data-testid="start-review-card"]').exists()).toBe(true)
    wrapperBefore.unmount()

    store.handleFrame({
      type: 'tool_result', runId: RUN, seq: '3', toolCallId: 'sr-live-fail', name: 'start_review',
      kind: 'CONFIRM', status: 'PRECHECK_FAILED', outcome: 'failed', code: 'PRECHECK_FAILED',
      executed: false, result: PRECHECK_FAILED_SUMMARY,
      userTextCode: 'PRECHECK_FAILED', userTextArgs: { reasons: ['PREPARATION_REQUIRED'] },
      preflight
    } as never)
    await flushPromises()

    const part = findPart('sr-live-fail')
    expect(part).toMatchObject({
      name: 'start_review', status: 'failed', outcome: 'failed', requiresAction: false
    })
    expect(part?.decision).toBeUndefined()

    const wrapper = await mountPanel()
    expect(wrapper.find('[data-testid="hitl-receipt"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-card"]').exists()).toBe(false)
    expect(wrapper.find('form').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-options"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-submit"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-cancel"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="pending-card-sr-live-fail"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="tool-card-sr-live-fail"]').exists()).toBe(true)
    const card = wrapper.find('[data-testid="tool-card-sr-live-fail"]')
    const body = card.find('[data-testid^="block-body-"]')
    expect(body.exists()).toBe(true)
    expect(body.attributes('style') ?? '').not.toContain('display: none')
    expect(body.text()).toContain('本次操作未执行，请先完成以下准备：')
    expect(body.text()).toContain('当前操作的前置条件尚未满足')
    wrapper.unmount()
  }, 20000)

  it('预期复核状态冲突静默：历史无 start_review 工具段 ⇒ 无确认卡/失败卡、不复活、零 confirm/chat', async () => {
    const store = useAiStore()
    store.sessionId = SESSION
    api.history.mockResolvedValue(historySilentReviewConflict())
    api.runsCurrent.mockResolvedValue(snapshot([]))

    await store.loadHistory()
    await flushPromises()

    expect(findPart('sr-fail')).toBeNull()
    expect(store.messages.flatMap((message) => message.parts)
      .some((part) => part.kind === 'tool' && part.name === 'start_review')).toBe(false)

    const wrapper = await mountPanel()
    expect(wrapper.find('[data-testid="start-review-card"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="tool-card-sr-fail"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="hitl-gate"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="start-review-submit"]').exists()).toBe(false)
    expect(wrapper.text()).toContain('任务已提交复核（PENDING_REVIEW），当前待复核，无需重复提交。')
    expect(api.confirm).not.toHaveBeenCalled()
    expect(api.chat).not.toHaveBeenCalled()
    expect(api.frontendToolResult).not.toHaveBeenCalled()
    wrapper.unmount()
  }, 20000)
})

describe('空白 reviewerName 权威结果、ID 回退与旧冲突表回归', () => {
  function blankNameResult(name: string) {
    return { ...REVIEW_RESULT, reviewerName: name }
  }

  it('parseReviewAssignmentResult 接受空串/仅空白/正常名称并拒绝缺失、null、非字符串', () => {
    expect(parseReviewAssignmentResult(blankNameResult(''))).toEqual(blankNameResult(''))
    expect(parseReviewAssignmentResult(blankNameResult('   '))).toEqual(blankNameResult('   '))
    expect(parseReviewAssignmentResult(blankNameResult('复核人02'))).toEqual(REVIEW_RESULT)
    const missing = {
      taskId: REVIEW_RESULT.taskId,
      reviewerId: REVIEW_RESULT.reviewerId,
      reviewStatus: REVIEW_RESULT.reviewStatus,
      currentStep: REVIEW_RESULT.currentStep,
      reviewPrecheckJobId: REVIEW_RESULT.reviewPrecheckJobId
    }
    expect(parseReviewAssignmentResult(missing)).toBeNull()
    expect(parseReviewAssignmentResult({ ...REVIEW_RESULT, reviewerName: null })).toBeNull()
    expect(parseReviewAssignmentResult({ ...REVIEW_RESULT, reviewerName: 102 })).toBeNull()
  })

  it('实时成功 tool_result 的空白 reviewerName 仍写入完整 submittedValues，只读卡回填 reviewerId 并保留表单', async () => {
    const store = useAiStore()
    armReviewGate(store)
    const blank = blankNameResult('')
    store.handleFrame({
      type: 'tool_result', runId: RUN, seq: '3', toolCallId: TOOL_ID, name: 'start_review',
      kind: 'CONFIRM', status: 'EXECUTED', outcome: 'ok', executed: true, result: JSON.stringify(blank)
    } as never)
    await flushPromises()
    expect(findPart()?.submittedValues).toEqual(blank)
    const wrapper = await mountPanel()
    expect(wrapper.find('form').exists()).toBe(true)
    expect((wrapper.get('[data-testid="start-review-options"]').element as HTMLSelectElement).value).toBe('102')
    expect(wrapper.find('[data-testid="start-review-assignment-facts"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('实时成功 tool_result 的仅空白 reviewerName 仍写入权威结果并回填 reviewerId', async () => {
    const store = useAiStore()
    armReviewGate(store)
    const blank = blankNameResult('   ')
    store.handleFrame({
      type: 'tool_result', runId: RUN, seq: '3', toolCallId: TOOL_ID, name: 'start_review',
      kind: 'CONFIRM', status: 'EXECUTED', outcome: 'ok', executed: true, result: JSON.stringify(blank)
    } as never)
    await flushPromises()
    expect(findPart()?.submittedValues).toEqual(blank)
    const wrapper = await mountPanel()
    expect((wrapper.get('[data-testid="start-review-options"]').element as HTMLSelectElement).value).toBe('102')
    wrapper.unmount()
  })

  it('历史 TOOL responseData 的空字符串 reviewerName 恢复权威 submittedValues，只读卡回填 reviewerId', async () => {
    const store = useAiStore()
    store.sessionId = SESSION
    const blank = blankNameResult('')
    api.history.mockResolvedValue(historySucceeded(JSON.stringify(blank)))
    api.runsCurrent.mockResolvedValue({
      found: false, runId: null, snapshotStatus: null, pendingEntries: [],
      unresolvedExternal: [], awaitingExternal: false, archiveMaxSeq: '0'
    })

    await store.loadHistory()
    await flushPromises()

    expect(findPart('sr-history')).toMatchObject({
      status: 'succeeded', decision: 'approved', submittedValues: blank
    })
    const wrapper = await mountPanel()
    expect(wrapper.find('form').exists()).toBe(true)
    expect((wrapper.get('[data-testid="start-review-options"]').element as HTMLSelectElement).value).toBe('102')
    wrapper.unmount()
  }, 20000)

  it('历史 TOOL responseData 的仅空白 reviewerName 回填 reviewerId；正常名称回填同一权威 reviewerId', async () => {
    const store = useAiStore()
    store.sessionId = SESSION
    const whitespace = blankNameResult('   ')
    api.history.mockResolvedValue(historySucceeded(JSON.stringify(whitespace)))
    api.runsCurrent.mockResolvedValue({
      found: false, runId: null, snapshotStatus: null, pendingEntries: [],
      unresolvedExternal: [], awaitingExternal: false, archiveMaxSeq: '0'
    })

    await store.loadHistory()
    await flushPromises()

    expect(findPart('sr-history')?.submittedValues).toEqual(whitespace)
    const wrapper = await mountPanel()
    expect((wrapper.get('[data-testid="start-review-options"]').element as HTMLSelectElement).value).toBe('102')
    wrapper.unmount()

    const normal = mount(StartReviewCard, {
      props: {
        part: pendingPart({
          status: 'succeeded', decision: 'approved', requiresAction: false,
          preflight: reviewPreflight(), submittedValues: REVIEW_RESULT
        }),
        readonly: true, submitting: false, businessWriteBlocked: false
      }
    })
    expect((normal.get('[data-testid="start-review-options"]').element as HTMLSelectElement).value).toBe('102')
  })

  it('旧发布冲突表回退不受空白 reviewerName 处理影响', async () => {
    const store = useAiStore()
    const reason = [
      '发布作业 #317 校验冲突明细（共 2 处）',
      '1. CURRENCY#GLOBAL：币种精度与主数据不一致',
      '2. TAX_RULE#PRJ-07：税率区间重叠'
    ].join('\n')
    store.messages = [{
      id: 'a-conflict', role: 'assistant', content: '', reasoning: '', toolRuns: [], pendingCall: null,
      streaming: false, done: true,
      parts: [{
        kind: 'tool', seg: 0, toolCallId: 'rv-conflict', name: 'start_export', kind2: 'BACKEND',
        status: 'failed', args: '{"taskId":291}', result: '发布作业已启动（作业 #317）…',
        reason, requiresAction: false
      }]
    } as ChatMessage]
    store.historyLoaded = true
    const wrapper = await mountPanel()
    await wrapper.find('[data-testid="block-toggle-a-conflict:rv-conflict"]').trigger('click')
    expect(wrapper.find('[data-testid="conflict-table"]').exists()).toBe(true)
    const err = wrapper.find('[data-testid="tool-error"]')
    expect(err.text()).toContain('发布作业 #317 校验冲突明细（共 2 处）')
    expect(err.text()).not.toContain('CURRENCY')
    wrapper.unmount()
  })
})
