/**
 * 历史空正文与工具卡丢失根修：
 * - text/reasoning 段缺 text/null/'' 视为合法空正文，刷新后仍恢复工具卡与待决卡；
 * - start_review 待决/成功/取消/失败在消息 text 缺失/null/'' 下均不丢卡，待决可提交；
 * - create_task/start_export/start_precheck/generative_form/navigate_to 同类空正文不丢卡；
 * - 缺 segments、空 segments、仅工具无正文时回退保留工具段与正文；
 * - 连续 assistant 与 TOOL 混排不丢段、不串 run；
 * - 后置 blank-drop 以构建后的 message.parts 为准；
 * - 非法 seq/重复 toolCallId/未知 kind 安全降级，不抛异常也不吞掉可恢复工具。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import type { AiRunCurrent, AiRunCurrentEntry, ChatMessage, ToolPart } from '@/types/ai'
import { useAiStore } from '@/stores/ai'
import { registerPageHandler, unregisterPageHandler, useWorkspaceStore } from '@/stores/workspace'
import type { PageHandler } from '@/types/workspace'
import { applyLocale } from '@/locales'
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

const SESSION = 'sess-history-empty'
const RUN = 'run-history-empty'
const REVIEW_TOOL_ID = 'sr-empty'
const REVIEW_OPTIONS = [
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
const PRECHECK_FAILED_SUMMARY = '本次操作未执行，请先完成以下准备：\n- 当前操作的前置条件尚未满足'

type TextField = { omit: true } | { omit: false; value: unknown }
type TextVariant = { name: string; message: TextField; segment: TextField }

const TEXT_VARIANTS: TextVariant[] = [
  { name: 'missing', message: { omit: true }, segment: { omit: true } },
  { name: 'null', message: { omit: false, value: null }, segment: { omit: false, value: null } },
  { name: 'empty', message: { omit: false, value: '' }, segment: { omit: false, value: '' } },
  { name: 'empty-message-missing-segment', message: { omit: false, value: '' }, segment: { omit: true } },
  { name: 'empty-message-null-segment', message: { omit: false, value: '' }, segment: { omit: false, value: null } },
  { name: 'text-message-missing-segment', message: { omit: false, value: '正文' }, segment: { omit: true } }
]

function reviewPreflightSummary(options: {
  options?: Array<{ value: string; label: string }>
  submission?: unknown
} = {}): Record<string, unknown> {
  return {
    target: {
      review: {
        taskId: '3',
        precheckJobId: '41',
        options: options.options ?? REVIEW_OPTIONS
      }
    },
    impact: '批准后把当前任务提交给所选复核人。',
    ...(options.submission === undefined ? {} : { submission: options.submission })
  }
}

function failedPreflightSummary(): Record<string, unknown> {
  return {
    target: {
      review: {
        taskId: '3',
        precheckJobId: '41',
        options: REVIEW_OPTIONS
      }
    },
    impact: '批准后把当前任务提交给所选复核人。'
  }
}

function noSuspension(): AiRunCurrent {
  return {
    found: false,
    runId: null,
    snapshotStatus: null,
    pendingEntries: [],
    unresolvedExternal: [],
    awaitingExternal: false,
    archiveMaxSeq: '0'
  }
}

function snapshot(entries: AiRunCurrentEntry[]): AiRunCurrent {
  return {
    found: true,
    runId: RUN,
    snapshotStatus: 'SUSPENDED',
    pendingEntries: entries,
    unresolvedExternal: entries.map((entry) => entry.toolCallId),
    awaitingExternal: entries.length > 0,
    archiveMaxSeq: '12'
  }
}

function pendingEntry(): AiRunCurrentEntry {
  return {
    toolCallId: REVIEW_TOOL_ID,
    entryStatus: 'PENDING',
    kind: 'CONFIRM',
    name: 'start_review',
    arguments: '{}',
    req: true,
    preflight: reviewPreflightSummary() as never
  }
}

function textSegment(variant: TextVariant, seq: string, kind: 'text' | 'reasoning' = 'text'): Record<string, unknown> {
  const segment: Record<string, unknown> = { kind, seq }
  if (!variant.segment.omit) {
    segment.text = variant.segment.value
  }
  return segment
}

function assistantMessage(
  variant: TextVariant,
  options: {
    entryId: string
    segments: unknown[] | undefined
    toolCalls?: unknown[]
    toolCallStates?: Record<string, unknown>
    runId?: string
  }
): Record<string, unknown> {
  const message: Record<string, unknown> = {
    type: 'ASSISTANT',
    runId: options.runId ?? RUN,
    entryId: options.entryId,
    ...(options.segments === undefined ? {} : { segments: options.segments }),
    ...(options.toolCalls === undefined ? {} : { toolCalls: options.toolCalls }),
    ...(options.toolCallStates === undefined ? {} : { toolCallStates: options.toolCallStates })
  }
  if (!variant.message.omit) {
    message.text = variant.message.value
  }
  return message
}

function reviewHistory(
  variant: TextVariant,
  state: Record<string, unknown>,
  responseData?: string,
  preflight: Record<string, unknown> = reviewPreflightSummary()
): Record<string, unknown> {
  const messages: unknown[] = [
    { type: 'USER', text: '提交复核' },
    assistantMessage(variant, {
      entryId: 'entry-sr-empty',
      segments: [
        textSegment(variant, '10'),
        { kind: 'tool', toolCallId: REVIEW_TOOL_ID, seq: '11' }
      ],
      toolCalls: [{ id: REVIEW_TOOL_ID, type: 'function', name: 'start_review', arguments: '{}' }],
      toolCallStates: {
        [REVIEW_TOOL_ID]: {
          kind: 'CONFIRM',
          ...state,
          preflight
        }
      }
    })
  ]
  if (responseData !== undefined) {
    messages.push({
      type: 'TOOL',
      text: '',
      toolResponses: [{ id: REVIEW_TOOL_ID, name: 'start_review', responseData }]
    })
  }
  return { sessionId: SESSION, messages }
}

function findPart(store: ReturnType<typeof useAiStore>, toolCallId = REVIEW_TOOL_ID): ToolPart | null {
  return store.messages
    .flatMap((message) => message.parts)
    .find((part): part is ToolPart => part.kind === 'tool' && part.toolCallId === toolCallId) ?? null
}

function toolPartsOf(message: ChatMessage): ToolPart[] {
  return message.parts.filter((part): part is ToolPart => part.kind === 'tool')
}

async function mountPanel(): Promise<ReturnType<typeof mount>> {
  const { default: AiPanel } = await import('@/components/AiPanel/AiPanel.vue')
  const wrapper = mount(AiPanel, { global: { stubs: { ...baseStubs } } })
  await flushPromises()
  return wrapper
}

let syncHandler: ReturnType<typeof vi.fn>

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
  api.history.mockResolvedValue({ sessionId: SESSION, messages: [] })
  api.runsCurrent.mockResolvedValue(noSuspension())
  api.getContext.mockResolvedValue(null)
  api.reattachRun.mockImplementation((_runId: string, handlers: { onClose?: (info: { terminal: boolean; suspended: boolean }) => void }) => {
    handlers?.onClose?.({ terminal: false, suspended: true })
    return Promise.resolve()
  })
  api.frontendToolResult.mockResolvedValue({})
  api.chat.mockImplementation(() => new Promise(() => {}))
  api.confirm.mockResolvedValue({
    accepted: true, duplicate: false, runId: RUN, toolCallId: REVIEW_TOOL_ID, status: 'APPROVED', approved: true
  })
  api.cancel.mockResolvedValue({})
  api.deleteHistory.mockResolvedValue({})
  installIdentityFixture()
  applyLocale('zh-CN')
  syncHandler = vi.fn(async () => '已同步任务 #3 的复核状态')
  registerPageHandler('import.syncReview', syncHandler as unknown as PageHandler)
  useWorkspaceStore().setTaskId('3', 'IMPORT')
})

afterEach(() => {
  unregisterPageHandler('import.syncReview')
  useAiStore().adoptFreshSession()
  vi.useRealTimers()
})

describe('start_review 空正文刷新恢复（text 缺失/null/空）', () => {
  for (const variant of TEXT_VARIANTS) {
    describe(`消息与段 text=${variant.name}`, () => {
      it('待决刷新后卡恢复且可提交 reviewSubmission', async () => {
        const store = useAiStore()
        store.sessionId = SESSION
        api.history.mockResolvedValue(reviewHistory(variant, {
          status: 'PENDING',
          kind: 'CONFIRM'
        }))
        api.runsCurrent.mockResolvedValue(snapshot([pendingEntry()]))

        await store.loadHistory()
        await flushPromises()

        const part = findPart(store)
        expect(part).toMatchObject({
          name: 'start_review', kind2: 'CONFIRM', status: 'pending', requiresAction: true
        })
        expect(part?.preflight?.target.review?.options).toEqual(REVIEW_OPTIONS)
        const assistant = store.messages.filter((message) => message.role === 'assistant')
        expect(assistant).toHaveLength(1)
        expect(toolPartsOf(assistant[0] as ChatMessage)).toHaveLength(1)
        expect((assistant[0] as ChatMessage).parts.some((item) => item.kind === 'text')).toBe(true)

        const wrapper = await mountPanel()
        expect(wrapper.find('[data-testid="start-review-card"]').exists()).toBe(true)
        const select = wrapper.get('[data-testid="start-review-options"]')
        expect((select.element as HTMLSelectElement).value).toBe('')
        await select.setValue('102')
        await wrapper.get('[data-testid="start-review-submit"]').trigger('click')
        await vi.waitFor(() => expect(api.confirm).toHaveBeenCalledTimes(1))
        expect(api.confirm.mock.calls[0]?.[0]).toMatchObject({
          toolCallId: REVIEW_TOOL_ID, approved: true, reviewSubmission: { reviewerId: '102' }
        })
        expect(api.frontendToolResult).not.toHaveBeenCalled()
        wrapper.unmount()
      })

      it('成功后刷新恢复只读复核卡与权威结果', async () => {
        const store = useAiStore()
        store.sessionId = SESSION
        api.history.mockResolvedValue(reviewHistory(variant, {
          status: 'EXECUTED',
          outcome: 'ok',
          decision: 'approved',
          preflight: reviewPreflightSummary({ submission: { reviewerId: '102' } })
        }, REVIEW_RESULT_JSON, reviewPreflightSummary({ submission: { reviewerId: '102' } })))

        await store.loadHistory()
        await flushPromises()

        const part = findPart(store)
        expect(part).toMatchObject({
          name: 'start_review', status: 'succeeded', decision: 'approved',
          requiresAction: false, submittedValues: REVIEW_RESULT
        })
        expect(api.chat).not.toHaveBeenCalled()
        expect(api.confirm).not.toHaveBeenCalled()

        const wrapper = await mountPanel()
        expect(wrapper.find('[data-testid="start-review-card"]').exists()).toBe(true)
        const select = wrapper.get('[data-testid="start-review-options"]').element as HTMLSelectElement
        expect(select.value).toBe('102')
        expect(select.disabled).toBe(true)
        expect(wrapper.find('form').exists()).toBe(true)
        expect(wrapper.find('[data-testid="start-review-reviewer-label"]').exists()).toBe(true)
        expect(wrapper.find('[data-testid="start-review-actions"]').exists()).toBe(false)
        expect(wrapper.find('[data-testid="start-review-submit"]').exists()).toBe(false)
        expect(wrapper.find('[data-testid="start-review-cancel"]').exists()).toBe(false)
        wrapper.unmount()
      })

      it('取消后刷新保留只读取消卡且不复活待决', async () => {
        const store = useAiStore()
        store.sessionId = SESSION
        api.history.mockResolvedValue(reviewHistory(variant, {
          status: 'REJECTED',
          outcome: 'rejected',
          decision: 'rejected',
          preflight: reviewPreflightSummary({ options: [] })
        }, '已拒绝，本次未执行。', reviewPreflightSummary({ options: [] })))

        await store.loadHistory()
        await flushPromises()

        const part = findPart(store)
        expect(part).toMatchObject({
          name: 'start_review', status: 'rejected', decision: 'rejected',
          requiresAction: false, result: '已拒绝，本次未执行。'
        })
        expect(part?.submittedValues).toBeUndefined()

        const wrapper = await mountPanel()
        expect(wrapper.find('[data-testid="start-review-card"]').exists()).toBe(true)
        expect(wrapper.find('[data-testid="pending-card-' + REVIEW_TOOL_ID + '"]').exists()).toBe(false)
        const select = wrapper.get('[data-testid="start-review-options"]').element as HTMLSelectElement
        expect(select.value).toBe('')
        expect(select.disabled).toBe(true)
        expect(wrapper.find('form').exists()).toBe(true)
        expect(wrapper.find('[data-testid="start-review-reviewer-label"]').exists()).toBe(true)
        expect(wrapper.find('[data-testid="start-review-actions"]').exists()).toBe(false)
        expect(wrapper.find('[data-testid="start-review-submit"]').exists()).toBe(false)
        expect(wrapper.find('[data-testid="start-review-cancel"]').exists()).toBe(false)
        wrapper.unmount()
      })

      it('PRECHECK_FAILED 刷新后保留普通失败卡', async () => {
        const store = useAiStore()
        store.sessionId = SESSION
        api.history.mockResolvedValue(reviewHistory(variant, {
          status: 'PRECHECK_FAILED',
          outcome: 'failed',
          code: 'PRECHECK_FAILED',
          userTextCode: 'PRECHECK_FAILED',
          userTextArgs: { reasons: ['PREPARATION_REQUIRED'] },
          preflight: failedPreflightSummary()
        }, PRECHECK_FAILED_SUMMARY, failedPreflightSummary()))

        await store.loadHistory()
        await flushPromises()

        const part = findPart(store)
        expect(part).toMatchObject({ name: 'start_review', status: 'failed', requiresAction: false })
        expect(part?.decision).toBeUndefined()

        const wrapper = await mountPanel()
        expect(wrapper.find('[data-testid="start-review-card"]').exists()).toBe(false)
        expect(wrapper.find('[data-testid="tool-card-' + REVIEW_TOOL_ID + '"]').exists()).toBe(true)
        wrapper.unmount()
      })
    })
  }

  it('reasoning 段缺 text/null 仍保留工具段与空思考段', async () => {
    const store = useAiStore()
    store.sessionId = SESSION
    api.history.mockResolvedValue({
      sessionId: SESSION,
      messages: [
        { type: 'USER', text: '提交复核' },
        {
          type: 'ASSISTANT',
          text: null,
          runId: RUN,
          entryId: 'entry-reasoning-empty',
          segments: [
            { kind: 'reasoning', seq: '9' },
            { kind: 'reasoning', text: null, seq: '10' },
            { kind: 'tool', toolCallId: REVIEW_TOOL_ID, seq: '11' }
          ],
          toolCalls: [{ id: REVIEW_TOOL_ID, type: 'function', name: 'start_review', arguments: '{}' }],
          toolCallStates: {
            [REVIEW_TOOL_ID]: {
              status: 'EXECUTED',
              outcome: 'ok',
              decision: 'approved',
              kind: 'CONFIRM',
              preflight: reviewPreflightSummary()
            }
          }
        },
        {
          type: 'TOOL',
          text: '',
          toolResponses: [{ id: REVIEW_TOOL_ID, name: 'start_review', responseData: REVIEW_RESULT_JSON }]
        }
      ]
    })

    await store.loadHistory()
    await flushPromises()

    const part = findPart(store)
    expect(part).toMatchObject({ name: 'start_review', status: 'succeeded' })
    const assistant = store.messages.find((message) => message.role === 'assistant') as ChatMessage
    expect(assistant.parts.map((item) => item.kind)).toEqual(['reasoning', 'reasoning', 'tool'])
    expect(assistant.parts[0]).toMatchObject({ kind: 'reasoning', text: '' })
    expect(assistant.parts[1]).toMatchObject({ kind: 'reasoning', text: '' })
  })
})

describe('其他工具空正文刷新恢复', () => {
  const tools = [
    { name: 'create_task', kind: 'CONFIRM' },
    { name: 'start_export', kind: 'CONFIRM' },
    { name: 'start_precheck', kind: 'CONFIRM' },
    { name: 'generative_form', kind: 'FRONTEND' },
    { name: 'navigate_to', kind: 'FRONTEND' }
  ] as const

  for (const tool of tools) {
    for (const variant of TEXT_VARIANTS) {
      it(`${tool.name} text=${variant.name} 仍保留正文与工具段`, async () => {
        const toolCallId = `call-${tool.name}`
        const store = useAiStore()
        store.sessionId = SESSION
        api.history.mockResolvedValue({
          sessionId: SESSION,
          messages: [
            { type: 'USER', text: '执行工具' },
            assistantMessage(variant, {
              entryId: `entry-${tool.name}`,
              segments: [
                textSegment(variant, '1'),
                { kind: 'tool', toolCallId, seq: '2' }
              ],
              toolCalls: [{ id: toolCallId, type: 'function', name: tool.name, arguments: '{}' }],
              toolCallStates: {
                [toolCallId]: { kind: tool.kind, status: 'EXECUTED', outcome: 'ok' }
              }
            }),
            {
              type: 'TOOL',
              text: '',
              toolResponses: [{ id: toolCallId, name: tool.name, responseData: 'ok' }]
            }
          ]
        })

        await store.loadHistory()
        await flushPromises()

        const part = findPart(store, toolCallId)
        expect(part).toMatchObject({ name: tool.name, status: 'succeeded', result: 'ok' })
        const assistant = store.messages.find((message) => message.role === 'assistant') as ChatMessage
        expect(assistant.parts.map((item) => item.kind)).toEqual(['text', 'tool'])
        expect(assistant.parts[0]).toMatchObject({ kind: 'text', text: '' })
        expect(toolPartsOf(assistant)).toHaveLength(1)
      })
    }
  }
})

describe('缺 segments / 空 segments / 仅工具无正文', () => {
  function simpleToolHistory(segments: unknown[] | undefined, textVariant: TextVariant): Record<string, unknown> {
    const toolCallId = 'simple-1'
    const message = assistantMessage(textVariant, {
      entryId: 'entry-simple',
      segments,
      toolCalls: [{ id: toolCallId, type: 'function', name: 'create_task', arguments: '{"openWizard":false}' }],
      toolCallStates: {
        [toolCallId]: { kind: 'CONFIRM', status: 'EXECUTED', outcome: 'ok' }
      }
    })
    return {
      sessionId: SESSION,
      messages: [
        { type: 'USER', text: '创建任务' },
        message,
        { type: 'TOOL', text: '', toolResponses: [{ id: toolCallId, name: 'create_task', responseData: 'created' }] }
      ]
    }
  }

  it('缺 segments：回退保留工具段与结果', async () => {
    const store = useAiStore()
    store.sessionId = SESSION
    api.history.mockResolvedValue(simpleToolHistory(undefined, TEXT_VARIANTS[0] as TextVariant))

    await store.loadHistory()
    await flushPromises()

    const part = findPart(store, 'simple-1')
    expect(part).toMatchObject({ name: 'create_task', status: 'succeeded', result: 'created' })
    const assistant = store.messages.find((message) => message.role === 'assistant') as ChatMessage
    expect(toolPartsOf(assistant)).toHaveLength(1)
  })

  it('空 segments：视作无段序证据，回退保留工具段与结果', async () => {
    const store = useAiStore()
    store.sessionId = SESSION
    api.history.mockResolvedValue(simpleToolHistory([], TEXT_VARIANTS[2] as TextVariant))

    await store.loadHistory()
    await flushPromises()

    const part = findPart(store, 'simple-1')
    expect(part).toMatchObject({ name: 'create_task', status: 'succeeded', result: 'created' })
    const assistant = store.messages.find((message) => message.role === 'assistant') as ChatMessage
    expect(toolPartsOf(assistant)).toHaveLength(1)
  })

  it('仅工具段无正文：保留工具卡且不产生额外文本段', async () => {
    const store = useAiStore()
    store.sessionId = SESSION
    api.history.mockResolvedValue(simpleToolHistory(
      [{ kind: 'tool', toolCallId: 'simple-1', seq: '1' }],
      TEXT_VARIANTS[0] as TextVariant
    ))

    await store.loadHistory()
    await flushPromises()

    const part = findPart(store, 'simple-1')
    expect(part).toMatchObject({ name: 'create_task', status: 'succeeded', result: 'created' })
    const assistant = store.messages.find((message) => message.role === 'assistant') as ChatMessage
    expect(assistant.parts.map((item) => item.kind)).toEqual(['tool'])
  })
})

describe('连续 assistant/TOOL 混排不丢段不串 run', () => {
  it('同 run 连续 assistant 合并保留全部段与结果，不同 run 各自独立', async () => {
    const store = useAiStore()
    store.sessionId = SESSION
    api.history.mockResolvedValue({
      sessionId: SESSION,
      messages: [
        { type: 'USER', text: '第一轮' },
        assistantMessage(TEXT_VARIANTS[0] as TextVariant, {
          runId: 'run-a',
          entryId: 'entry-a1',
          segments: [
            textSegment(TEXT_VARIANTS[0] as TextVariant, '1'),
            { kind: 'tool', toolCallId: 'a1', seq: '2' }
          ],
          toolCalls: [{ id: 'a1', type: 'function', name: 'create_task', arguments: '{}' }],
          toolCallStates: { a1: { kind: 'CONFIRM', status: 'EXECUTED', outcome: 'ok' } }
        }),
        { type: 'TOOL', text: '', toolResponses: [{ id: 'a1', name: 'create_task', responseData: 'ra1' }] },
        {
          type: 'ASSISTANT',
          text: '继续',
          runId: 'run-a',
          entryId: 'entry-a2',
          segments: [
            { kind: 'text', text: '继续', seq: '3' },
            { kind: 'tool', toolCallId: 'a2', seq: '4' }
          ],
          toolCalls: [{ id: 'a2', type: 'function', name: 'start_export', arguments: '{}' }],
          toolCallStates: { a2: { kind: 'CONFIRM', status: 'EXECUTED', outcome: 'ok' } }
        },
        { type: 'TOOL', text: '', toolResponses: [{ id: 'a2', name: 'start_export', responseData: 'ra2' }] },
        { type: 'USER', text: '第二轮' },
        assistantMessage({
          name: 'null',
          message: { omit: false, value: null },
          segment: { omit: false, value: null }
        }, {
          runId: 'run-b',
          entryId: 'entry-b1',
          segments: [
            { kind: 'text', text: null, seq: '1' },
            { kind: 'tool', toolCallId: 'b1', seq: '2' }
          ],
          toolCalls: [{ id: 'b1', type: 'function', name: 'navigate_to', arguments: '{}' }],
          toolCallStates: { b1: { kind: 'FRONTEND', status: 'EXECUTED', outcome: 'ok' } }
        }),
        { type: 'TOOL', text: '', toolResponses: [{ id: 'b1', name: 'navigate_to', responseData: 'rb1' }] }
      ]
    })

    await store.loadHistory()
    await flushPromises()

    expect(store.messages.map((message) => message.role)).toEqual(['user', 'assistant', 'user', 'assistant'])
    const first = store.messages[1] as ChatMessage
    expect(first.runId).toBe('run-a')
    expect(first.parts.map((part) => part.kind)).toEqual(['text', 'tool', 'text', 'tool'])
    expect(first.parts.map((part) => part.seg)).toEqual([0, 1, 2, 3])
    expect(toolPartsOf(first).map((part) => [part.toolCallId, part.result])).toEqual([
      ['a1', 'ra1'],
      ['a2', 'ra2']
    ])
    const second = store.messages[3] as ChatMessage
    expect(second.runId).toBe('run-b')
    expect(second.parts.map((part) => part.kind)).toEqual(['text', 'tool'])
    expect(second.parts.map((part) => part.seg)).toEqual([0, 1])
    expect(toolPartsOf(second).map((part) => [part.toolCallId, part.result])).toEqual([['b1', 'rb1']])
  })
})

describe('后置 blank-drop 以构建后的 message.parts 为准', () => {
  it('message.parts 仅含空 text 时即使 message 级 text 非空也被丢弃', async () => {
    const store = useAiStore()
    store.sessionId = SESSION
    api.history.mockResolvedValue({
      sessionId: SESSION,
      messages: [
        { type: 'USER', text: '问题' },
        {
          type: 'ASSISTANT',
          text: '陈旧正文',
          entryId: 'entry-stale',
          segments: [{ kind: 'text', text: '', seq: '1' }]
        },
        { type: 'USER', text: '下一句' }
      ]
    })

    await store.loadHistory()
    await flushPromises()

    expect(store.messages.map((message) => message.role)).toEqual(['user', 'user'])
    expect(store.messages.some((message) => message.role === 'assistant')).toBe(false)
  })

  it('message.parts 含工具段时即使 message 级 text/reasoning 为空也不被丢弃', async () => {
    const store = useAiStore()
    store.sessionId = SESSION
    api.history.mockResolvedValue({
      sessionId: SESSION,
      messages: [
        { type: 'USER', text: '问题' },
        {
          type: 'ASSISTANT',
          text: '',
          reasoningContent: '',
          runId: RUN,
          entryId: 'entry-tool-only',
          segments: [{ kind: 'tool', toolCallId: 'only-tool', seq: '2' }],
          toolCalls: [{ id: 'only-tool', type: 'function', name: 'create_task', arguments: '{}' }],
          toolCallStates: { 'only-tool': { kind: 'CONFIRM', status: 'EXECUTED', outcome: 'ok' } }
        },
        { type: 'TOOL', text: '', toolResponses: [{ id: 'only-tool', name: 'create_task', responseData: 'created' }] }
      ]
    })

    await store.loadHistory()
    await flushPromises()

    const assistant = store.messages.find((message) => message.role === 'assistant') as ChatMessage
    expect(assistant.parts.map((part) => part.kind)).toEqual(['tool'])
    expect(toolPartsOf(assistant)[0]).toMatchObject({ toolCallId: 'only-tool', result: 'created' })
  })

  it('message.parts 仅含空 text 但有错误事实时仍保留错误卡', async () => {
    const store = useAiStore()
    store.sessionId = SESSION
    api.history.mockResolvedValue({
      sessionId: SESSION,
      messages: [
        { type: 'USER', text: '问题' },
        {
          type: 'ASSISTANT',
          text: '',
          errorCode: 'EMPTY_REPLY',
          errorMessage: '模型没有返回内容。'
        }
      ]
    })

    await store.loadHistory()
    await flushPromises()

    const assistant = store.messages.find((message) => message.role === 'assistant') as ChatMessage
    expect(assistant.code).toBe('EMPTY_REPLY')
    expect(assistant.errorCard).not.toBeNull()
  })
})

describe('非法历史安全降级', () => {
  function invalidHistory(
    segments: unknown[],
    text: string | null = '正文',
    toolCallId = 'invalid-1'
  ): Record<string, unknown> {
    return {
      sessionId: SESSION,
      messages: [
        { type: 'USER', text: '问题' },
        {
          type: 'ASSISTANT',
          text,
          runId: RUN,
          entryId: 'entry-invalid',
          segments,
          toolCalls: [{ id: toolCallId, type: 'function', name: 'create_task', arguments: '{}' }],
          toolCallStates: { [toolCallId]: { kind: 'CONFIRM', status: 'EXECUTED', outcome: 'ok' } }
        },
        {
          type: 'TOOL',
          text: '',
          toolResponses: [{ id: toolCallId, name: 'create_task', responseData: 'ok' }]
        }
      ]
    }
  }

  it('seq 倒序：失败关闭段序但保留正文与工具段', async () => {
    const store = useAiStore()
    store.sessionId = SESSION
    api.history.mockResolvedValue(invalidHistory([
      { kind: 'text', text: '正文', seq: '5' },
      { kind: 'tool', toolCallId: 'invalid-1', seq: '3' }
    ]))

    await store.loadHistory()
    await flushPromises()

    const assistant = store.messages.find((message) => message.role === 'assistant') as ChatMessage
    expect(assistant.parts.map((part) => part.kind)).toEqual(['text', 'tool'])
    expect(assistant.parts[0]).toMatchObject({ kind: 'text', text: '正文' })
    expect(toolPartsOf(assistant)[0]).toMatchObject({ toolCallId: 'invalid-1', result: 'ok' })
  })

  it('seq 缺失/非法数值：安全回退并保留工具段', async () => {
    for (const seq of [undefined, null, 'not-a-number']) {
      setActivePinia(createPinia())
      useWorkspaceStore().setTaskId('3', 'IMPORT')
      const store = useAiStore()
      store.sessionId = SESSION
      api.history.mockResolvedValue(invalidHistory([
        { kind: 'text', text: '正文', ...(seq === undefined ? {} : { seq }) },
        { kind: 'tool', toolCallId: 'invalid-1', seq: '2' }
      ]))

      await store.loadHistory()
      await flushPromises()

      const assistant = store.messages.find((message) => message.role === 'assistant') as ChatMessage
      expect(assistant.parts.map((part) => part.kind)).toEqual(['text', 'tool'])
      expect(toolPartsOf(assistant)[0]).toMatchObject({ toolCallId: 'invalid-1', result: 'ok' })
    }
  })

  it('重复 toolCallId：不抛异常，安全保留唯一定位工具卡', async () => {
    const store = useAiStore()
    store.sessionId = SESSION
    api.history.mockResolvedValue(invalidHistory([
      { kind: 'tool', toolCallId: 'invalid-1', seq: '1' },
      { kind: 'tool', toolCallId: 'invalid-1', seq: '2' }
    ]))

    await store.loadHistory()
    await flushPromises()

    const assistant = store.messages.find((message) => message.role === 'assistant') as ChatMessage
    expect(assistant.parts.map((part) => part.kind)).toEqual(['text', 'tool'])
    expect(toolPartsOf(assistant)).toHaveLength(1)
    expect(toolPartsOf(assistant)[0]).toMatchObject({ toolCallId: 'invalid-1', result: 'ok' })
  })

  it('未知 kind：不抛异常，安全保留正文与工具卡', async () => {
    const store = useAiStore()
    store.sessionId = SESSION
    api.history.mockResolvedValue(invalidHistory([
      { kind: 'mystery', seq: '1' },
      { kind: 'tool', toolCallId: 'invalid-1', seq: '2' }
    ]))

    await store.loadHistory()
    await flushPromises()

    const assistant = store.messages.find((message) => message.role === 'assistant') as ChatMessage
    expect(assistant.parts.map((part) => part.kind)).toEqual(['text', 'tool'])
    expect(toolPartsOf(assistant)[0]).toMatchObject({ toolCallId: 'invalid-1', result: 'ok' })
  })
})
