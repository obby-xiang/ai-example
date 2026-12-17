/**
 * E2E 用例全集（第 53 件）· QC 快捷操作 + SAF 草稿/台账：剩余单测缺口
 * （Q-08 / X-13）。
 */
import { describe, expect, it, vi, beforeEach, afterEach } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import type { ChatMessage } from '@/types/ai'
import { useAiStore } from '@/stores/ai'
import { installIdentityFixture } from './ai-identity-fixture'
import { useWorkspaceStore } from '@/stores/workspace'
import { readMirrorFixture } from './aie2e-helpers'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  frontendToolResult: vi.fn(),
  reattachRun: vi.fn(),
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
    awaitingExternal: false, archiveMaxSeq: '0'
  })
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

describe('Q-08（P1）：点即发与 409 的交互 —— 与 R-04 同判', () => {
  /**
   * 判据：无幻影气泡、草稿不双份、提示只 1 条。走 **chip 点击**这条入口（不是手打），
   * 因此额外锁"chip 文案不会被回填进输入框"（批 E · E2：点即发、不回填）。
   */
  it('chip 点击遇 409：气泡不新增、输入框不被写、提示唯一', async () => {
    const store = useAiStore()
    store.messages = []
    store.historyLoaded = true
    const wrapper = await mountPanel()
    const chip = wrapper.find('[data-testid="suggestion-chip"]')
    const text = chip.text()

    const http = await import('@/api/http')
    api.chat.mockRejectedValue(new http.ApiError(
      '该会话已有一轮对话在进行中', 409, 'SESSION_BUSY', { code: 'SESSION_BUSY', runId: 'run-q8' }
    ))
    await chip.trigger('click')
    await flushPromises()

    expect(store.messages).toHaveLength(0) // 无幻影气泡（用户气泡也被回收）
    expect(store.notice).toBe('这条消息没有发出去，请稍后再试。')
    const composer = wrapper.find('[data-testid="composer-input"]')
    expect((composer.element as HTMLTextAreaElement).value).toBe('') // 草稿不双份
    expect((composer.element as HTMLTextAreaElement).value).not.toBe(text)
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
