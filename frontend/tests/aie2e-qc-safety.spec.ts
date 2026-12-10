/**
 * E2E 用例全集（第 53 件）· QC 快捷操作 + SAF 草稿/台账：剩余单测缺口
 * （Q-04 / Q-07 / Q-08 / X-13）。
 *
 * <p>Q-01 / Q-05 与 G-18 在 `aie2e-panel.spec.ts`；Q-02 / Q-03 / Q-06 已由
 * `ai-followup-suggestions.spec.ts` 锁死（蓝本标 ✅），此处不重复。
 */
import { describe, expect, it, vi, beforeEach, afterEach } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import type { ChatMessage } from '@/types/ai'
import { useAiStore } from '@/stores/ai'
import { installIdentityFixture } from './ai-identity-fixture'
import { useWorkspaceStore } from '@/stores/workspace'
import { i18n } from '@/locales'
import { readMirrorFixture } from './aie2e-helpers'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  frontendToolResult: vi.fn(),
  reattachRun: vi.fn(),
  chat: vi.fn(),
  feedbackSubmit: vi.fn(),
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

function assistant(text: string, overrides: Partial<ChatMessage> = {}): ChatMessage {
  return {
    id: 'a-1',
    role: 'assistant',
    content: text,
    parts: [{ kind: 'text', seg: 0, text, streaming: overrides.streaming === true }],
    reasoning: '',
    toolRuns: [],
    pendingCall: null,
    streaming: false,
    done: true,
    ...overrides
  }
}

async function mountPanel(): Promise<ReturnType<typeof mount>> {
  const { default: AiPanel } = await import('@/components/AiPanel/AiPanel.vue')
  const wrapper = mount(AiPanel, { global: { stubs } })
  await wrapper.vm.$nextTick()
  return wrapper
}

beforeEach(() => {
  sessionStorage.clear()
  setActivePinia(createPinia())
  document.body.innerHTML = ''
  ;(globalThis as unknown as { ResizeObserver: unknown }).ResizeObserver = ResizeObserverStub
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.health.mockResolvedValue({ available: true, code: 'OK', model: 'm', baseUrl: 'b' })
  api.history.mockResolvedValue({ sessionId: 's', count: 0, messages: [] })
  api.runsCurrent.mockResolvedValue({
    found: false, runId: null, snapshotStatus: null, pendingEntries: [], unresolvedExternal: [],
    awaitingExternal: false
  })
  api.feedbackSubmit.mockResolvedValue({ saved: true })
  api.cancel.mockResolvedValue({ cancelled: true, alreadyCancelled: false })
  api.deleteHistory.mockResolvedValue({})
  api.chat.mockResolvedValue(undefined)
  const workspace = useWorkspaceStore()
  workspace.page = 'tasks'
  workspace.pageId = 'tasks'
  workspace.taskType = null
  workspace.step = null
  workspace.taskId = null
  installIdentityFixture()
})

afterEach(() => {
  vi.restoreAllMocks()
})

describe('Q-04（P2）：建议条已退场，历史整替不产生半旧半新 DOM', () => {
  /**
   * 每轮建议条已退场；历史整替（在途轮/新的已完成轮）不再有建议 DOM 可错配。
   * 仍保留现场事实：整替后 store 的消息替换与 followupReady 由完成/取消终态决定。
   */
  it('整替为在途轮或新的已完成轮：建议 DOM 始终为零，且不残留旧卡', async () => {
    const store = useAiStore()
    store.messages = [assistant('上一轮答案')]
    store.historyLoaded = true
    store.followupReady = true
    store.lastRoundOutcome = 'ok'
    const wrapper = await mountPanel()

    expect(wrapper.find('[data-testid="followup-suggestions"]').exists()).toBe(false)
    expect(wrapper.findAll('[data-testid="followup-suggestion"]')).toHaveLength(0)

    // 历史整替：新会话正在生成（末条流式中）⇒ 同样没有建议 DOM（也不留旧卡）。
    store.messages = [assistant('新一轮的半截', { streaming: true, done: false })]
    await wrapper.vm.$nextTick()
    expect(wrapper.find('[data-testid="followup-suggestions"]').exists()).toBe(false)
    expect(wrapper.findAll('[data-testid="followup-suggestion"]')).toHaveLength(0)

    // 整替为新的已完成轮 ⇒ 仍无建议 DOM。
    store.messages = [assistant('新的完整答案')]
    store.followupReady = true
    await wrapper.vm.$nextTick()
    expect(wrapper.find('[data-testid="followup-suggestions"]').exists()).toBe(false)
    expect(wrapper.findAll('[data-testid="followup-suggestion"]')).toHaveLength(0)
    wrapper.unmount()
  }, 20_000)
})

describe('Q-07（P2）：换会话清空轮次事实（不跨会话串味）', () => {
  it('新建对话后：sessionId 换新、followupReady 复位，建议 DOM 始终为零', async () => {
    const store = useAiStore()
    store.messages = [assistant('上一会话的答案')]
    store.historyLoaded = true
    store.followupReady = true
    store.lastRoundOutcome = 'ok'
    const wrapper = await mountPanel()
    expect(wrapper.find('[data-testid="followup-suggestions"]').exists()).toBe(false)
    const oldId = store.sessionId

    await store.resetSession()
    await wrapper.vm.$nextTick()

    expect(store.sessionId).not.toBe(oldId)
    expect(store.followupReady).toBe(false)
    expect(wrapper.find('[data-testid="followup-suggestions"]').exists()).toBe(false)
    expect(wrapper.findAll('[data-testid="followup-suggestion"]')).toHaveLength(0)
    wrapper.unmount()
  }, 20_000)
})

describe('Q-08（P1）：chip 回填后发送遇 409 的交互 —— 与 R-04 同判', () => {
  /**
   * 判据：无幻影气泡、草稿不双份、提示只 1 条。现行 chip 入口是**回填**（不再直接发送），
   * 所以走"chip 回填 → 发送钮"这条与手输同源的入口；409 后草稿必须保留原文（不双份、不丢）。
   */
  it('chip 回填后发送遇 409：气泡不新增、草稿保留、提示唯一', async () => {
    const store = useAiStore()
    store.messages = []
    store.historyLoaded = true
    const wrapper = await mountPanel()
    const chip = wrapper.find('[data-testid="suggestion-chip"]')
    const prompt = i18n.global.t('ai.suggestions.listDefsPrompt')

    await chip.trigger('click')
    await flushPromises()
    expect((wrapper.find('[data-testid="composer-input"]').element as HTMLTextAreaElement).value).toBe(prompt)

    const http = await import('@/api/http')
    api.chat.mockRejectedValue(new http.ApiError(
      '该会话已有一轮对话在进行中', 409, 'SESSION_BUSY', { code: 'SESSION_BUSY', runId: 'run-q8' }
    ))
    await wrapper.find('[data-testid="send-btn"]').trigger('click')
    await flushPromises()

    expect(store.messages).toHaveLength(0) // 无幻影气泡（用户气泡也被回收）
    expect(store.notice).toBe('这条消息没有发出去，请稍后再试。')
    const composer = wrapper.find('[data-testid="composer-input"]')
    expect((composer.element as HTMLTextAreaElement).value).toBe(prompt) // 草稿保留原文，不丢不双份
    await wrapper.vm.$nextTick()
    expect(wrapper.find('[data-testid="empty-state"]').exists()).toBe(true) // 空态还在
    wrapper.unmount()
  }, 20_000)
})

describe('X-13（P2）：草稿不落服务器/不进镜像（敏感值只活在浏览器表单里）', () => {
  /**
   * 判据：草稿只在浏览器（不写服务器、不进模型）；安全台账只记元数据（无值）。
   * 前端可达的一半：**草稿不进会话镜像**（镜像会被落进 `sessionStorage` 并被下一次刷新读回，
   * 也会随 `messages` 一起被外送对账）—— 这是"敏感值只活在表单里"的最小可断言面。
   * 后端台账那一半见 `GenerativeFormSafetyLedgerTest`。
   */
  it('updateFormDraft 之后写镜像：镜像 JSON 不含草稿值', async () => {
    const store = useAiStore()
    store.sessionId = 's-x13'
    store.historyLoaded = true
    store.messages = [assistant('请填写表单')]
    store.activeForm = {
      toolCallId: 'gf-1', runId: 'run-x13', form: {
        purpose: 'SELECT_DEFINITIONS',
        fields: [{ key: 'defCodes', label: '配置项', type: 'multi_select', required: true, options: [{ value: 'DEF_A', label: '配置 A' }] }]
      },
      status: 'filling', error: null, values: {}, fieldErrors: []
    }

    store.updateFormDraft({ secretNote: 'SUPER-SECRET-DRAFT-VALUE' })
    store.writeMirrorNow()

    const mirror = JSON.stringify(readMirrorFixture('s-x13'))
    expect(mirror).not.toContain('SUPER-SECRET-DRAFT-VALUE') // 草稿不进镜像
    expect(JSON.stringify(store.messages)).not.toContain('SUPER-SECRET-DRAFT-VALUE') // 不进消息流
  }, 20_000)
})
