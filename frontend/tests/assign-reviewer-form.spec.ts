/**
 * 旧独立复核表单 `generative_form(ASSIGN_REVIEWER)` 已整域删除：
 * - `parseFormSchema` 只接受 SELECT_DEFINITIONS，旧 purpose/字段形状不再解析；
 * - FormRenderer 不再有复核人单选专用 empty/facts 分支；
 * - 旧 purpose 的 frontend_tool_request 不会武装 activeForm，直接按不可渲染表单取消收敛；
 * - SELECT_DEFINITIONS 选择卡与旧类型/提交路径保持正常。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import FormRenderer from '@/components/AiPanel/FormRenderer.vue'
import { parseFormSchema } from '@/types/form-schema'
import { useAiStore } from '@/stores/ai'
import { useWorkspaceStore } from '@/stores/workspace'
import type { ToolPart } from '@/types/ai'
import zhCN from '@/locales/zh-CN.json'
import enUS from '@/locales/en-US.json'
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
vi.mock('@/api/definitions', () => ({
  definitionsApi: {
    listDefinitions: vi.fn(async () => [
      { code: 'A', name: '甲', level: 'GLOBAL', description: '', sortOrder: 1, fields: [] },
      { code: 'B', name: '乙', level: 'GLOBAL', description: '', sortOrder: 2, fields: [] }
    ])
  }
}))

const SESSION = 'sess-assign-reviewer-removed'

const OLD_ASSIGN_ARGS = JSON.stringify({
  form: {
    purpose: 'ASSIGN_REVIEWER',
    title: '提交复核',
    fields: [{
      key: 'reviewerId',
      label: '审核人',
      type: 'single_select',
      required: true,
      options: [{ value: '102', label: '复核人02' }]
    }]
  }
})

const SELECTION_FORM_ARGS = JSON.stringify({
  form: {
    purpose: 'SELECT_DEFINITIONS',
    title: '选择配置项',
    fields: [{
      key: 'defCodes',
      label: '配置项',
      type: 'multi_select',
      required: true,
      options: [{ value: 'A', label: '甲' }, { value: 'B', label: '乙' }],
      defaultValue: ['A']
    }]
  }
})

function selectionSchema(): ReturnType<typeof parseFormSchema> {
  return parseFormSchema(JSON.parse(SELECTION_FORM_ARGS).form)
}

beforeEach(() => {
  sessionStorage.clear()
  setActivePinia(createPinia())
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.frontendToolResult.mockResolvedValue({ accepted: true })
  installIdentityFixture()
})

afterEach(() => {
  useAiStore().adoptFreshSession()
})

describe('ASSIGN_REVIEWER purpose 整域删除', () => {
  it('parseFormSchema 拒绝旧 ASSIGN_REVIEWER schema；SELECT_DEFINITIONS 仍可解析', () => {
    expect(parseFormSchema(JSON.parse(OLD_ASSIGN_ARGS).form)).toBeNull()
    const selection = selectionSchema()
    expect(selection?.purpose).toBe('SELECT_DEFINITIONS')
    expect(selection?.fields[0]).toMatchObject({ key: 'defCodes', type: 'multi_select', required: true })
  })

  it('中英文 locale 不再保留旧 purpose 复核文案块', () => {
    expect((zhCN as { ai: { gf: { purpose: Record<string, unknown> } } }).ai.gf.purpose.assignReviewer).toBeUndefined()
    expect((enUS as { ai: { gf: { purpose: Record<string, unknown> } } }).ai.gf.purpose.assignReviewer).toBeUndefined()
    expect((zhCN as { ai: { gf: { purpose: Record<string, unknown> } } }).ai.gf.purpose.selectDefinitions).toBe('选择配置项')
    expect((enUS as { ai: { gf: { purpose: Record<string, unknown> } } }).ai.gf.purpose.selectDefinitions)
      .toBe('Select configuration items')
    expect((zhCN as { ai: { gf: Record<string, unknown> } }).ai.gf.reviewAssignment).toBeUndefined()
    expect((enUS as { ai: { gf: Record<string, unknown> } }).ai.gf.reviewAssignment).toBeUndefined()
  })

  it('旧 ASSIGN_REVIEWER frontend_tool_request 不武装表单，直接取消回灌收敛', async () => {
    const store = useAiStore()
    store.sessionId = SESSION
    store.handleFrame({ type: 'start', runId: 'run-1', sessionId: SESSION, seq: '1' })
    store.appendAssistantMessage()
    store.handleFrame({
      type: 'frontend_tool_request',
      toolCallId: 'gf-review-old',
      name: 'generative_form',
      args: OLD_ASSIGN_ARGS,
      timeoutSeconds: 120,
      runId: 'run-1',
      seq: '2'
    } as never)
    await flushPromises()

    expect(store.activeForm).toBeNull()
    expect(store.queuedForms).toHaveLength(0)
    expect(api.frontendToolResult).toHaveBeenCalledTimes(1)
    expect(api.frontendToolResult.mock.calls[0]?.[0]).toMatchObject({
      toolCallId: 'gf-review-old',
      cancelled: true
    })
    const part = store.messages
      .flatMap((message) => message.parts)
      .find((item): item is ToolPart => item.kind === 'tool' && item.toolCallId === 'gf-review-old')
    expect(part).toMatchObject({ status: 'failed', requiresAction: false })
  })

  it('SELECT_DEFINITIONS 表单仍正常渲染与提交', async () => {
    const wrapper = mount(FormRenderer, {
      props: {
        schema: selectionSchema()!,
        submitting: false,
        error: null,
        toolCallId: 'gf-selection-1',
        initialValues: { defCodes: ['A'] }
      },
      global: { plugins: [ElementPlus] }
    })
    await flushPromises()
    expect(wrapper.find('[data-testid="gf-fields"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="gf-reviewer-empty"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="gf-review-assignment-facts"]').exists()).toBe(false)
    const submit = wrapper.get('[data-testid="gf-submit"]')
    expect((submit.element as HTMLButtonElement).disabled).toBe(false)
    await submit.trigger('click')
    expect(wrapper.emitted('submit')?.[0]?.[0]).toMatchObject({ defCodes: ['A'] })
  })

  it('普通生成式表单取消不再带复核同步', async () => {
    const store = useAiStore()
    store.sessionId = SESSION
    store.handleFrame({ type: 'start', runId: 'run-1', sessionId: SESSION, seq: '1' })
    store.appendAssistantMessage()
    store.handleFrame({
      type: 'frontend_tool_request',
      toolCallId: 'gf-selection-2',
      name: 'generative_form',
      args: SELECTION_FORM_ARGS,
      timeoutSeconds: 120,
      runId: 'run-1',
      seq: '2'
    } as never)
    await flushPromises()
    expect(store.activeForm).toMatchObject({ toolCallId: 'gf-selection-2', status: 'filling' })
    useWorkspaceStore().setTaskId('3', 'IMPORT')
    await store.cancelGenerativeForm()
    await flushPromises()
    expect(store.activeForm).toBeNull()
    expect(api.frontendToolResult).toHaveBeenCalledWith(
      expect.objectContaining({ toolCallId: 'gf-selection-2', cancelled: true }),
      expect.anything()
    )
  })
})
