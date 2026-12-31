/**
 * 历史面的<b>幻影表单卡</b>（{@code FORM_SLOTS_ALREADY_KNOWN} / {@code FORM_SCHEMA_REJECTED}）：
 * 刷新后不得凭空多出一张卡。
 *
 * <p>缺陷形态（浏览器实测）：生成式表单的系统拒绝是零副作用的（不挂起、不下发、不执行），但旧实现
 * 仍为它发了 {@code tool_start} + {@code frontend_tool_result}，于是实时流里先落一张"已拒绝"的表单卡，
 * 模型改对后再落一张可用卡。后端现已对两个系统拒绝码静默全部用户可见的工具帧（条目/日志/模型回执
 * 照旧）。历史面必须按<b>同一口径</b>隐藏，否则"实时看不到、刷新后又冒出来"—— 同一件事两个答案。
 *
 * <p>判据只认"工具名 + 错误码"：其它拒绝仍要给用户一张"为什么没执行"的卡。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import { createPinia, setActivePinia } from 'pinia'
import AiPanel from '@/components/AiPanel/AiPanel.vue'
import { useAiStore } from '@/stores/ai'
import { installIdentityFixture } from './ai-identity-fixture'
import { isSystemRejectPhantom } from '@/utils/parts'
import type { ToolPart } from '@/types/ai'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  getContext: vi.fn(),
  confirm: vi.fn(),
  cancel: vi.fn(),
  deleteHistory: vi.fn(),
  frontendToolResult: vi.fn(),
  chat: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))

vi.mock('@/utils/markdown', async (importOriginal) => ({
  ...(await importOriginal<object>()) as object,
  renderMermaidSvg: () => Promise.resolve(null),
  setStreamFlushHandler: () => undefined
}))

function toolParts(messages: Array<{ parts: Array<{ kind: string }> }>): ToolPart[] {
  return messages.flatMap((message) => message.parts.filter((part): part is ToolPart => part.kind === 'tool'))
}

beforeEach(() => {
  sessionStorage.clear()
  localStorage.clear()
  setActivePinia(createPinia())
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.runsCurrent.mockResolvedValue({
    found: false,
    runId: null,
    snapshotStatus: null,
    pendingEntries: [],
    unresolvedExternal: [],
    awaitingExternal: false,
    archiveMaxSeq: '0'
  })
  api.getContext.mockResolvedValue({ source: 'none' })
  api.health.mockResolvedValue({ available: true })
  api.confirm.mockResolvedValue({ accepted: true, duplicate: false })
  api.cancel.mockResolvedValue({})
  api.deleteHistory.mockResolvedValue({})
  api.frontendToolResult.mockResolvedValue({ accepted: true, duplicate: false })
  api.chat.mockImplementation(() => new Promise(() => {}))
  installIdentityFixture()
})

describe('历史幻影表单卡（系统拒绝：槽位放行 / schema 白名单）', () => {
  it('历史里系统拒绝的表单不建段，正常工具段照旧配对；其它拒绝码不受影响', async () => {
    expect(isSystemRejectPhantom('generative_form', 'FORM_SLOTS_ALREADY_KNOWN')).toBe(true)
    expect(isSystemRejectPhantom('generative_form', 'FORM_SCHEMA_REJECTED')).toBe(true)
    expect(isSystemRejectPhantom('generative_form', 'TASK_CONTEXT_MISMATCH')).toBe(false)
    expect(isSystemRejectPhantom('download_export_files', 'TASK_CONTEXT_MISMATCH')).toBe(false)
    expect(isSystemRejectPhantom('navigate_to', 'TASK_CONTEXT_MISMATCH')).toBe(false)
    expect(isSystemRejectPhantom('generative_form', 'FORM_RESULT_REJECTED')).toBe(false)
    expect(isSystemRejectPhantom('download_export_files', 'FORM_SLOTS_ALREADY_KNOWN')).toBe(false)
    expect(isSystemRejectPhantom('generative_form', null)).toBe(false)

    api.history.mockResolvedValue({
      sessionId: 'sess-phantom-form',
      count: 6,
      messages: [
        { type: 'USER', text: '用 CURRENCY 做导出' },
        {
          type: 'ASSISTANT',
          text: '',
          toolCalls: [
            { id: 'form-phantom', name: 'generative_form', arguments: '{"form":{}}' },
            // 浏览器实测形态：非法顶层 purpose/scenario/title 被系统拒绝的那次调用
            { id: 'form-schema-reject', name: 'generative_form', arguments: '{"form":{"scenario":"REPORT"}}' },
            { id: 'select-real', name: 'download_export_files', arguments: '{"defCodes":["CURRENCY"]}' }
          ],
          toolCallStates: {
            'form-phantom': {
              status: 'REJECTED_ARGUMENTS',
              outcome: 'rejected',
              code: 'FORM_SLOTS_ALREADY_KNOWN',
              kind: 'FRONTEND'
            },
            'form-schema-reject': {
              status: 'REJECTED_ARGUMENTS',
              outcome: 'rejected',
              code: 'FORM_SCHEMA_REJECTED',
              kind: 'FRONTEND'
            },
            'select-real': { status: 'FRONTEND_RESULT', outcome: 'ok', kind: 'FRONTEND' }
          }
        },
        {
          type: 'TOOL',
          text: '',
          toolResponses: [
            { id: 'form-phantom', name: 'generative_form', responseData: 'FORM_SLOTS_ALREADY_KNOWN：已确定配置项' },
            { id: 'form-schema-reject', name: 'generative_form', responseData: 'FORM_SCHEMA_REJECTED：schema 未过白名单' },
            { id: 'select-real', name: 'download_export_files', responseData: '已触发下载' }
          ]
        }
      ]
    })

    const store = useAiStore()
    store.sessionId = 'sess-phantom-form'
    await store.loadHistory()

    const parts = toolParts(store.messages as unknown as Array<{ parts: Array<{ kind: string }> }>)
    expect(parts.map((part) => part.toolCallId)).toEqual(['select-real'])
    expect(parts.some((part) => part.name === 'generative_form')).toBe(false)
    // 被隐藏的只是"幻影卡"：正常段的工具结果仍按 id 回填，序位兜底不得把幻影响应错配给它
    expect(parts[0].result).toBe('已触发下载')
  })

  /**
   * 真实形态：一条 assistant **只**带 FORM_SLOTS_ALREADY_KNOWN 的幻影卡（无正文、无 reasoning），
   * 且它独立成条夹在两条正常 assistant 之间。
   *
   * <p>为什么必须单独钉：历史整替是"非 TOOL 条目 → 一条消息"的**按位**映射，随后 R-150 合并 pass
   * 又用 `builtCursor` 按同一个位置游标取消息。若某条目被整条丢弃而不告诉合并 pass，游标就会错位 ——
   * 后续每条 assistant 都拿到上一条的消息、末尾还会读到 `undefined`（合并时 push 进 mergedMessages）。
   * 表现是"内容错位 + 空泡 + 崩溃"，比多一张卡更糟。
   */
  it('独立幻影条目被丢弃后不破坏按位配对：无 undefined/空气泡，后续消息 id 与工具结果仍正确', async () => {
    api.history.mockResolvedValue({
      sessionId: 'sess-phantom-standalone',
      count: 7,
      messages: [
        { type: 'USER', text: '用 CURRENCY 做导出' },
        {
          type: 'ASSISTANT',
          text: '',
          toolCalls: [{ id: 'form-phantom', name: 'generative_form', arguments: '{"form":{}}' }],
          toolCallStates: {
            'form-phantom': {
              status: 'REJECTED_ARGUMENTS',
              outcome: 'rejected',
              code: 'FORM_SLOTS_ALREADY_KNOWN',
              kind: 'FRONTEND'
            }
          }
        },
        {
          type: 'TOOL',
          text: '',
          toolResponses: [{ id: 'form-phantom', name: 'generative_form', responseData: 'FORM_SLOTS_ALREADY_KNOWN：已确定配置项' }]
        },
        {
          type: 'ASSISTANT',
          runId: 'run-phantom-standalone',
          text: '',
          toolCalls: [{ id: 'select-real', name: 'download_export_files', arguments: '{"defCodes":["CURRENCY"]}' }],
          toolCallStates: { 'select-real': { status: 'FRONTEND_RESULT', outcome: 'ok', kind: 'FRONTEND' } }
        },
        {
          type: 'TOOL',
          text: '',
          toolResponses: [{ id: 'select-real', name: 'download_export_files', responseData: '已触发下载' }]
        },
        { type: 'ASSISTANT', runId: 'run-phantom-standalone', text: '下载已触发。' }
      ]
    })

    const store = useAiStore()
    store.sessionId = 'sess-phantom-standalone'
    await store.loadHistory()

    // ① 历史整替不得因"整条被隐藏"而抛错被吞：异常一抛，合并 pass 就半途而废、
    //    `messages` 停在未合并态并留下 historyError —— 这是本用例的 RED 观测点。
    expect(store.historyError).toBeNull()
    expect(store.recoveryGap).toBeNull()

    const messages = store.messages as unknown as Array<{ id: string; parts: Array<{ kind: string }> }>
    // ② 没有任何 undefined / 空 parts 的消息（合并 pass 读到 undefined 会把它 push 进结果）
    expect(messages.every((message) => message !== undefined && message !== null)).toBe(true)
    expect(messages.every((message) => Array.isArray(message.parts) && message.parts.length > 0)).toBe(true)
    // ③ 按位配对正确：幻影条目（原始 index=1）整条不产出消息，其余条目仍按同 run 合并为一条
    //    （index=3 与 index=5 同属一个用户轮且中间只有被跳过的 TOOL ⇒ R-150 合并成一条；
    //     有 runId 的助手复用逻辑身份 assistant-{runId}）
    expect(messages.map((message) => message.id)).toEqual(['history-0', 'assistant-run-phantom-standalone'])
    // ④ 合并后的段：工具段（select_real）在前、正文段在后；工具结果按 id 配对，没被幻影抢走
    const parts = toolParts(messages as unknown as Array<{ parts: Array<{ kind: string }> }>)
    expect(parts.map((part) => part.toolCallId)).toEqual(['select-real'])
    expect(parts[0].result).toBe('已触发下载')
    expect(parts.some((part) => part.name === 'generative_form')).toBe(false)
    expect(messages[1].parts.map((part) => part.kind)).toEqual(['tool', 'text'])
  })

  it('跨任务 mismatch 在历史与连续刷新中保留结构化只读卡，FORM 两码仍隐藏且正常工具配对', async () => {
    api.history.mockResolvedValue({
      sessionId: 'sess-phantom-mismatch',
      count: 6,
      messages: [
        { type: 'USER', text: '在当前任务里继续' },
        {
          type: 'ASSISTANT',
          text: '',
          toolCalls: [
            { id: 'mismatch-download', name: 'download_export_files', arguments: '{"taskId":42}' },
            { id: 'select-real', name: 'download_export_files', arguments: '{"taskId":7,"defCodes":["CURRENCY"]}' },
            { id: 'mismatch-form', name: 'generative_form', arguments: '{"taskId":42}' }
          ],
          toolCallStates: {
            'mismatch-download': {
              status: 'REJECTED_ARGUMENTS',
              outcome: 'rejected',
              code: 'TASK_CONTEXT_MISMATCH',
              kind: 'FRONTEND',
              transcriptSegmentRequired: false
            },
            'select-real': { status: 'FRONTEND_RESULT', outcome: 'ok', kind: 'FRONTEND' },
            'mismatch-form': {
              status: 'REJECTED_ARGUMENTS',
              outcome: 'rejected',
              code: 'TASK_CONTEXT_MISMATCH',
              kind: 'FRONTEND',
              transcriptSegmentRequired: false
            }
          }
        },
        {
          type: 'TOOL',
          text: '',
          toolResponses: [
            { id: 'mismatch-download', name: 'download_export_files', responseData: '{"outcome":"rejected","code":"TASK_CONTEXT_MISMATCH","message":"本次未执行"}' },
            { id: 'select-real', name: 'download_export_files', responseData: '已触发下载' },
            { id: 'mismatch-form', name: 'generative_form', responseData: '{"outcome":"rejected","code":"TASK_CONTEXT_MISMATCH","message":"本次未执行"}' }
          ]
        }
      ]
    })

    const store = useAiStore()
    store.sessionId = 'sess-phantom-mismatch'
    await store.loadHistory()
    await store.loadHistory()
    await store.loadHistory()

    expect(store.historyError).toBeNull()
    const messages = store.messages as unknown as Array<{ id: string; parts: Array<{ kind: string }> }>
    expect(messages.every((message) => Array.isArray(message.parts) && message.parts.length > 0)).toBe(true)
    const parts = toolParts(messages)
    expect(parts.map((part) => part.toolCallId)).toEqual(['mismatch-download', 'select-real', 'mismatch-form'])
    expect(parts[0].userTextCode).toBe('TASK_CONTEXT_MISMATCH')
    expect(parts[2].userTextCode).toBe('TASK_CONTEXT_MISMATCH')
    expect(parts[1].result).toBe('已触发下载')
  })
})

describe('R2 面板级：FORM 两码 + 正常卡 + 已结算 mismatch 同 fixture 的 AiPanel DOM 对照', () => {
  const mismatchFormSchema = {
    purpose: 'SELECT_DEFINITIONS',
    title: '选择配置项',
    fields: [{
      key: 'defCodes',
      label: '配置项',
      type: 'multi_select',
      required: true,
      options: [{ value: 'A', label: '甲' }, { value: 'B', label: '乙' }],
      defaultValue: []
    }]
  }

  it('按 toolCallId 断言：两码无 DOM 卡、正常卡保留、mismatch 原只读表单布局且无操作按钮', async () => {
    api.history.mockResolvedValue({
      sessionId: 'sess-phantom-dom',
      count: 5,
      messages: [
        { type: 'USER', text: '继续当前任务' },
        {
          type: 'ASSISTANT',
          text: '',
          toolCalls: [
            { id: 'form-slot-known', name: 'generative_form', arguments: JSON.stringify({ form: mismatchFormSchema }) },
            { id: 'form-schema-rejected', name: 'generative_form', arguments: '{"form":{"scenario":"REPORT"}}' },
            { id: 'normal-tool', name: 'download_export_files', arguments: '{"taskId":7,"defCodes":["CURRENCY"]}' },
            { id: 'mismatch-form', name: 'generative_form', arguments: JSON.stringify({ form: mismatchFormSchema }) }
          ],
          toolCallStates: {
            'form-slot-known': {
              status: 'REJECTED_ARGUMENTS',
              outcome: 'rejected',
              code: 'FORM_SLOTS_ALREADY_KNOWN',
              kind: 'FRONTEND'
            },
            'form-schema-rejected': {
              status: 'REJECTED_ARGUMENTS',
              outcome: 'rejected',
              code: 'FORM_SCHEMA_REJECTED',
              kind: 'FRONTEND'
            },
            'normal-tool': { status: 'FRONTEND_RESULT', outcome: 'ok', kind: 'FRONTEND' },
            'mismatch-form': {
              status: 'REJECTED_ARGUMENTS',
              outcome: 'rejected',
              code: 'TASK_CONTEXT_MISMATCH',
              reason: 'TASK_CONTEXT_MISMATCH',
              kind: 'FRONTEND',
              transcriptSegmentRequired: false
            }
          }
        },
        {
          type: 'TOOL',
          text: '',
          toolResponses: [
            { id: 'form-slot-known', name: 'generative_form', responseData: 'FORM_SLOTS_ALREADY_KNOWN：已确定配置项' },
            { id: 'form-schema-rejected', name: 'generative_form', responseData: 'FORM_SCHEMA_REJECTED：schema 未过白名单' },
            { id: 'normal-tool', name: 'download_export_files', responseData: '已触发下载' },
            { id: 'mismatch-form', name: 'generative_form', responseData: '{"outcome":"rejected","code":"TASK_CONTEXT_MISMATCH","message":"本次未执行"}' }
          ]
        }
      ]
    })

    const store = useAiStore()
    store.sessionId = 'sess-phantom-dom'
    await store.loadHistory()
    expect(store.historyError).toBeNull()
    expect(toolParts(store.messages as unknown as Array<{ parts: Array<{ kind: string }> }>).map((part) => part.toolCallId))
      .toEqual(['normal-tool', 'mismatch-form'])

    const wrapper = mount(AiPanel, { global: { plugins: [ElementPlus] } })
    await flushPromises()
    await flushPromises()

    // 两码：DOM 中没有任何对应 toolCallId 的卡或段。
    expect(wrapper.find('[data-testid*="form-slot-known"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid*="form-schema-rejected"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('FORM_SLOTS_ALREADY_KNOWN')
    expect(wrapper.text()).not.toContain('FORM_SCHEMA_REJECTED')

    // 正常工具卡保留：卡体与输出非空。
    expect(wrapper.find('[data-testid="tool-card-normal-tool"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="args-rows-normal-tool"]').exists()).toBe(true)
    expect(wrapper.get('[data-testid="args-rows-normal-tool"]').text()).toContain('CURRENCY')
    expect(wrapper.get('[data-testid="tool-card-normal-tool"] [data-testid="tool-output-text"]').text()).toContain('已触发下载')

    // mismatch：原只读表单布局保留，已失效中性徽标，无交互入口。
    expect(wrapper.find('[data-testid="hitl-receipt"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="card-title-mismatch-form"]').exists()).toBe(true)
    const badge = wrapper.get('[data-testid="ro-badge-mismatch-form"]')
    expect(badge.text()).toContain('已失效')
    expect(badge.classes()).toContain('text-[#57606a]')
    expect(wrapper.find('[data-testid="ro-body-mismatch-form"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="ro-form-mismatch-form"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="gf-submit"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="gf-cancel"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="hitl-gate"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="gate-actions"]').exists()).toBe(false)
    wrapper.unmount()
  })
})
