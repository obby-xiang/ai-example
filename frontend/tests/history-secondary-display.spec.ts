/**
 * 历史条目次级显示：start_precheck 缺参降级与工具名缺失诊断卡。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { enableAutoUnmount, flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import AiPanel from '@/components/AiPanel/AiPanel.vue'
import i18n from '@/locales'
import { useAiStore } from '@/stores/ai'
import type { AiHistoryMessage, ToolPart } from '@/types/ai'
import { toolSummary } from '@/utils/tool-summaries'
import { installIdentityFixture } from './ai-identity-fixture'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  frontendToolResult: vi.fn(),
  reattachRun: vi.fn(),
  chat: vi.fn(),
  confirm: vi.fn()
}))
vi.mock('@/api/ai', () => ({ aiApi: api }))
const tasksApi = vi.hoisted(() => ({ getTask: vi.fn(), getFiles: vi.fn() }))
vi.mock('@/api/tasks', () => ({ tasksApi }))
const definitionsApi = vi.hoisted(() => ({ listDefinitions: vi.fn() }))
vi.mock('@/api/definitions', () => ({ definitionsApi }))

const stubs = {
  'el-alert': true,
  'el-button': { template: '<button><slot /></button>' },
  'el-empty': true,
  'el-icon': { template: '<i><slot /></i>' },
  'el-input': true,
  'el-skeleton': true,
  'el-tag': { template: '<span class="tag"><slot /></span>' },
  FormRenderer: true
}

beforeEach(() => {
  sessionStorage.clear()
  setActivePinia(createPinia())
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.health.mockResolvedValue({ available: true, code: 'OK', model: 'm', baseUrl: 'b', sessionTtl: '1h', frontendToolTimeoutSeconds: 120, suspendPoolSize: 4, activeSuspendGates: 0, heldSessions: 0, sessionLockRenewals: 0, resumeOnStartup: false, instanceId: 'i', checkedAt: '2026-01-01T00:00:00Z' })
  api.history.mockResolvedValue({ sessionId: 's-1', messages: [] })
  api.runsCurrent.mockResolvedValue({ found: false })
  tasksApi.getTask.mockReset()
  tasksApi.getFiles.mockReset()
  definitionsApi.listDefinitions.mockReset()
  tasksApi.getTask.mockResolvedValue({ id: 7, type: 'IMPORT', currentStep: 'UPLOAD', status: 'ACTIVE', items: [{ id: 1, taskId: 7, defCode: 'CURRENCY', sortOrder: 0, status: 'PENDING' }] })
  tasksApi.getFiles.mockResolvedValue([])
  definitionsApi.listDefinitions.mockResolvedValue([{ code: 'CURRENCY', name: '币种' }])
  installIdentityFixture()
})

enableAutoUnmount(afterEach)

function precheckEntry(args?: string): AiHistoryMessage {
  return {
    type: 'ASSISTANT',
    text: '',
    runId: 'run-pre',
    entryId: 'entry-pre',
    segments: [{ kind: 'tool', toolCallId: 'pre', seq: '1' }],
    toolCalls: [{ id: 'pre', type: 'function', name: 'start_precheck', ...(args === undefined ? {} : { arguments: args }) }],
    toolCallStates: { pre: { status: 'EXECUTED', outcome: 'ok', kind: 'CONFIRM', decision: 'approved' } }
  }
}

function unnamedEntry(overrides: Partial<AiHistoryMessage> = {}): AiHistoryMessage {
  return {
    type: 'ASSISTANT',
    text: '',
    runId: 'run-un',
    entryId: 'entry-un',
    segments: [{ kind: 'tool', toolCallId: 'un', seq: '1' }],
    toolCalls: [{ id: 'un', type: 'function', arguments: '{"taskId":"7"}' }],
    toolCallStates: { un: { status: 'EXECUTED', outcome: 'ok', kind: 'BACKEND' } },
    ...overrides
  }
}

function toolPartOf(store: ReturnType<typeof useAiStore>, toolCallId: string): ToolPart | undefined {
  return store.messages
    .flatMap((message) => message.parts)
    .find((part): part is ToolPart => part.kind === 'tool' && part.toolCallId === toolCallId)
}

async function mountHistory(entries: AiHistoryMessage[]) {
  const store = useAiStore()
  store.messages = store.buildHistoryMessages(entries)
  store.historyLoaded = true
  const wrapper = mount(AiPanel, { global: { stubs } })
  await flushPromises()
  return { wrapper, store }
}

describe('历史次级显示：start_precheck 缺参降级', () => {
  it.each([
    ['缺 arguments', undefined],
    ['空 arguments', ''],
    ['空对象 arguments', '{}']
  ])('%s：已决只读卡保留标题/状态且不显示技术降级提示', async (_label, args) => {
    const { wrapper, store } = await mountHistory([precheckEntry(args)])

    const part = toolPartOf(store, 'pre')
    expect(part).toMatchObject({ name: 'start_precheck', toolCallId: 'pre' })
    if (args !== undefined) {
      expect(part?.args).toBe(args)
    }
    expect(toolSummary(part as ToolPart)).toBe('上传配置并开始预检')

    expect(wrapper.findAll('[data-testid="import-prepare-card"]')).toHaveLength(0)
    expect(wrapper.find('[data-testid="hitl-receipt"]').exists()).toBe(true)
    expect(wrapper.get('[data-testid="card-title-pre"]').text()).toBe('上传配置并开始预检')
    expect(wrapper.get('[data-testid="ro-badge-pre"]').text()).toBe('已批准')
    expect(wrapper.find('[data-testid="start-precheck-degraded-pre"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="ro-reason-pre"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('准备信息不完整')
    expect(wrapper.text()).not.toContain('其他操作')
    expect(wrapper.text()).not.toContain('任务 #')
  })

  it('缺 taskId：已决只读卡保留真实参数摘要且不编造任务号、不显示降级提示', async () => {
    const { wrapper, store } = await mountHistory([
      precheckEntry('{"defCodes":["CURRENCY"],"note":"real-note"}')
    ])

    expect(toolSummary(toolPartOf(store, 'pre') as ToolPart)).toBe('上传配置并开始预检')
    expect(wrapper.findAll('[data-testid="import-prepare-card"]')).toHaveLength(0)
    expect(wrapper.get('[data-testid="card-title-pre"]').text()).toBe('上传配置并开始预检')
    expect(wrapper.find('[data-testid="start-precheck-degraded-pre"]').exists()).toBe(false)
    expect(wrapper.get('[data-testid="ro-rows-pre"]').text()).toContain('CURRENCY')
    expect(wrapper.get('[data-testid="ro-rows-pre"]').text()).toContain('real-note')
    expect(wrapper.text()).not.toContain('缺少有效的任务信息')
    expect(wrapper.text()).not.toContain('任务 #')
    expect(wrapper.text()).not.toContain('其他操作')
  })

  it('非法 JSON：已决只读卡不解析不伪造业务字段，也不显示降级提示', async () => {
    const { wrapper, store } = await mountHistory([precheckEntry('{not-json')])

    expect(toolSummary(toolPartOf(store, 'pre') as ToolPart)).toBe('上传配置并开始预检')
    expect(wrapper.get('[data-testid="card-title-pre"]').text()).toBe('上传配置并开始预检')
    expect(wrapper.find('[data-testid="start-precheck-degraded-pre"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="ro-rows-pre"]').exists()).toBe(false)
    expect(wrapper.findAll('[data-testid="import-prepare-card"]')).toHaveLength(0)
    expect(wrapper.text()).not.toContain('缺失或无法解析')
    expect(wrapper.text()).not.toContain('CURRENCY')
    expect(wrapper.text()).not.toContain('任务 #')
    expect(wrapper.text()).not.toContain('其他操作')
  })

  it('合法 taskId：保持现有 ImportPrepareCard 专用只读卡', async () => {
    const { wrapper, store } = await mountHistory([
      precheckEntry('{"taskId":"7","defCodes":["CURRENCY"]}')
    ])

    expect(toolSummary(toolPartOf(store, 'pre') as ToolPart)).toBe('上传配置并开始预检（任务 #7）')
    expect(wrapper.findAll('[data-testid="import-prepare-card"]')).toHaveLength(1)
    expect(wrapper.find('[data-testid="import-prepare-readonly"]').exists()).toBe(true)
    expect(wrapper.get('[data-testid="card-title-pre"]').text()).toBe('上传配置并开始预检')
    expect(wrapper.find('[data-testid="start-precheck-degraded-pre"]').exists()).toBe(false)
    expect(wrapper.get('[data-testid="import-prepare-defs"]').text()).toContain('CURRENCY')
  })

  it('非只读的 start_precheck 缺参历史显示降级通用卡', async () => {
    const entry = precheckEntry('{}')
    entry.toolCallStates = { pre: { status: 'FAILED', outcome: 'failed', kind: 'UNKNOWN' } }
    const { wrapper } = await mountHistory([entry])

    expect(wrapper.find('[data-testid="tool-card-pre"]').exists()).toBe(true)
    expect(wrapper.get('[data-testid="card-title-pre"]').text()).toBe('上传配置并开始预检')
    expect(wrapper.get('[data-testid="start-precheck-degraded-pre"]').text()).toContain('缺失或无法解析')
    expect(wrapper.findAll('[data-testid="import-prepare-card"]')).toHaveLength(0)
    expect(wrapper.text()).not.toContain('任务 #')
  })

  it('start_precheck 标题与诊断文案中英文均存在', () => {
    for (const locale of ['zh-CN', 'en-US'] as const) {
      const messages = i18n.global.getLocaleMessage(locale) as {
        ai?: { panel?: Record<string, unknown> }
        tool?: Record<string, unknown>
      }
      expect(messages.tool, locale).toHaveProperty('start_precheck')
      for (const key of ['missingToolName', 'missingToolNameHint', 'startPrecheckMissingArgs', 'startPrecheckInvalidArgs', 'startPrecheckMissingTask']) {
        expect(messages.ai?.panel, `${locale}.${key}`).toHaveProperty(key)
      }
    }
  })
})

describe('历史次级显示：工具名缺失诊断卡', () => {
  it('缺 name：显示可诊断通用卡，保留真实参数与结果，不再静默消失', async () => {
    const { wrapper, store } = await mountHistory([
      unnamedEntry(),
      { type: 'TOOL', text: '', toolResponses: [{ id: 'un', name: '', responseData: '执行结果' }] }
    ])

    const part = toolPartOf(store, 'un')
    expect(part).toBeDefined()
    expect(part?.name).toBe('')
    expect(wrapper.find('[data-testid="tool-card-un"]').exists()).toBe(true)
    expect(wrapper.get('[data-testid="card-title-un"]').text()).toBe('未识别的操作')
    expect(wrapper.get('[data-testid="tool-name-missing-un"]').text()).toContain('工具名称缺失')
    expect(wrapper.get('[data-testid="args-rows-un"]').text()).toContain('7')
    expect(wrapper.get('[data-testid="tool-output-text"]').text()).toContain('执行结果')
    expect(wrapper.text()).not.toContain('其他操作')
  })

  it('缺 name 的已决只读历史：隐藏技术缺失提示且不伪造参数', async () => {
    const { wrapper } = await mountHistory([
      unnamedEntry({
        runId: 'run-un-ro',
        entryId: 'entry-un-ro',
        segments: [{ kind: 'tool', toolCallId: 'un-ro', seq: '1' }],
        toolCalls: [{ id: 'un-ro', type: 'function', arguments: '{bad-json' }],
        toolCallStates: { 'un-ro': { status: 'EXECUTED', outcome: 'ok', kind: 'CONFIRM', decision: 'approved' } }
      })
    ])

    expect(wrapper.find('[data-testid="hitl-receipt"]').exists()).toBe(true)
    expect(wrapper.get('[data-testid="card-title-un-ro"]').text()).toBe('未识别的操作')
    expect(wrapper.get('[data-testid="ro-badge-un-ro"]').text()).toBe('已批准')
    expect(wrapper.find('[data-testid="tool-name-missing-un-ro"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('工具名称缺失')
    expect(wrapper.find('[data-testid="ro-rows-un-ro"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('任务 #')
    expect(wrapper.text()).not.toContain('其他操作')
  })
})
