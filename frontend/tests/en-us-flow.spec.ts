/**
 * 测试扩充 V4 · C11 en-US 全流程抽查（成链，不是逐点）。
 *
 * <p>三格 = AI 对话主链 · 错误码文案 · 工具文案。断言“同一轮里从输入到渲染都走 en 词表”，
 * 而不是再抄一遍键集对齐（`i18n-bootstrap.spec.ts#B1/B3` 已钉双向键集与占位符；
 * `tool-i18n-coverage.spec.ts` 已钉工具标题/摘要的纯函数口径 —— 本文件只补**面板 DOM 链**）。
 *
 * <p>已知的脚本侧中文残留（错误卡标题/引导语、notice 模板、占位符文案）属 **L-69 挂账面**，
 * 本批不修、也不把它伪装成已国际化：错误码这一格只断言**后端按 Accept-Language 给的英文原文
 * 逐字上屏、机器码不被改写**这条契约链。
 *
 * <p><b>2026-10-23 L-69 落地注记</b>：上述脚本侧面已迁入 locale（notice 走 `code + args`、
 * 错误卡/占位符/状态徽标走 `ai.*` 键），本文件的「错误码英文原文」契约不变（后端 message 仍是数据）；
 * C11-03 的卡头徽标断言随之改为英文。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import type { ChatMessage, MessagePart } from '@/types/ai'
import type { SseFrame } from '@/types/sse'
import i18n, { applyLocale } from '@/locales'
import { useAiStore } from '@/stores/ai'
import { installIdentityFixture } from './ai-identity-fixture'
import { useWorkspaceStore } from '@/stores/workspace'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  frontendToolResult: vi.fn(),
  reattachRun: vi.fn(),
  chat: vi.fn(),
  cancel: vi.fn(),
  deleteHistory: vi.fn(),
  confirm: vi.fn(),
  feedbackSubmit: vi.fn()
}))

vi.mock('@/api/ai', () => ({
  aiApi: api
}))

const CJK = /[\u3400-\u4dbf\u4e00-\u9fff\uf900-\ufaff]/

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

function healthFixture(): Record<string, unknown> {
  return {
    available: true, code: 'OK', model: 'm', baseUrl: 'b', memoryBackend: 'redis', sessionTtl: '1h',
    frontendToolTimeoutSeconds: 120, suspendPoolSize: 4, activeSuspendGates: 0, heldSessions: 0,
    sessionLockRenewals: 0, resumeOnStartup: false, instanceId: 'i', checkedAt: '2026-01-01T00:00:00Z'
  }
}

function buildMessage(parts: MessagePart[], overrides: Partial<ChatMessage> = {}): ChatMessage {
  const text = parts.map((part) => (part.kind === 'text' ? part.text : '')).join('')
  return {
    id: 'a-1', role: 'assistant', content: text, parts, reasoning: '', toolRuns: [],
    pendingCall: null, streaming: false, done: true, ...overrides
  }
}

/** 完整一轮（start → message_start → delta → message_end → done），全部走 en 词表。 */
function completeRound(text: string): void {
  api.chat.mockImplementation((_request: unknown, handlers: { onFrame: (frame: SseFrame) => void }) => {
    for (const frame of [
      { type: 'start', runId: 'run-en' },
      { type: 'message_start', messageId: 'm-en' },
      { type: 'delta', text },
      { type: 'message_end', messageId: 'm-en' },
      { type: 'done', runId: 'run-en', cancelled: false }
    ]) {
      handlers.onFrame(frame as SseFrame)
    }
    return Promise.resolve({ terminal: true })
  })
}

let pinia: ReturnType<typeof createPinia>

beforeEach(() => {
  sessionStorage.clear()
  pinia = createPinia()
  setActivePinia(pinia)
  document.body.innerHTML = ''
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.health.mockResolvedValue(healthFixture())
  api.history.mockResolvedValue({ sessionId: 's', count: 0, messages: [] })
  api.runsCurrent.mockResolvedValue({
    found: false, runId: null, snapshotStatus: null, pendingEntries: [], unresolvedExternal: [], coveredSeq: null
  })
  const workspace = useWorkspaceStore(pinia)
  workspace.page = 'tasks'
  workspace.pageId = 'tasks'
  installIdentityFixture()
})

afterEach(() => {
  applyLocale('zh-CN')
})

async function mountPanel(): Promise<ReturnType<typeof mount>> {
  const { default: AiPanel } = await import('@/components/AiPanel/AiPanel.vue')
  const wrapper = mount(AiPanel, { global: { plugins: [pinia], stubs } })
  await wrapper.vm.$nextTick()
  await flushPromises()
  return wrapper
}

/** 卡体参数表 `args-rows` 的逐行「标签 + 值」单元格文本（卡头摘要位退役后的现行参数面）。 */
function argCells(wrapper: ReturnType<typeof mount>, toolCallId: string): (string | null)[][] {
  return wrapper.find(`[data-testid="args-rows-${toolCallId}"]`)
    .findAll(':scope > div')
    .map((row) => Array.from(row.element.children).map((cell) => cell.textContent))
}

describe('C11-01 en-US 对话主链：空态 → 发送 → 正文全走 en', () => {
  it('空态问候与快捷入口是英文；发送后正文仍是英文，轮后建议条已退场且无 key 原文泄漏', async () => {
    applyLocale('en-US')
    completeRound('Here is the summary you asked for.')
    const wrapper = await mountPanel()
    const store = useAiStore(pinia)

    const empty = wrapper.find('[data-testid="empty-state"]')
    expect(empty.text()).toContain('Hello, I am the Configuration Assistant')
    const chips = wrapper.findAll('[data-testid="suggestion-chip"]')
    // 空态快捷入口 = 现行三个（配置定义查询 / 导出任务创建 / 配置知识问答），标题走 en
    expect(chips.map((chip) => chip.attributes('data-suggestion-id')))
      .toEqual(['listDefs', 'createTask', 'knowledgeQa'])
    // 标题与 hint 逐字锁定（chip 整串还含图标/箭头，故对 title/hint 两个 span 精确断言），并保证 hint 不回退中文
    const firstChipBody = chips[0]!.find('span.min-w-0.flex-1')
    const [firstChipTitle, firstChipHint] = firstChipBody.findAll(':scope > span')
    expect(firstChipTitle!.text()).toBe('Configuration definition lookup')
    expect(firstChipHint!.text()).toBe('Browse existing configuration items, fields, and purposes')
    expect(firstChipHint!.text()).not.toMatch(CJK)
    expect(wrapper.text()).not.toContain('您好，我是配置助手')

    await wrapper.find('[data-testid="composer-input"]').setValue('List all definitions')
    await wrapper.find('[data-testid="send-btn"]').trigger('click')
    await flushPromises()
    await wrapper.vm.$nextTick()

    expect(api.chat).toHaveBeenCalledTimes(1)
    expect((api.chat.mock.calls[0]?.[0] as { message: string }).message).toBe('List all definitions')
    expect(store.historyLoaded).toBe(true)
    expect(wrapper.text()).toContain('Here is the summary you asked for.')

    // 轮后建议条自 bd1dde4c 退场（followupReady 仅留在 store，无 UI）：英文界面不再出现该块，也不泄漏 key
    expect(wrapper.find('[data-testid="followup-suggestions"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="followup-suggestion"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('ai.suggestions.')
    wrapper.unmount()
  }, 20_000)
})

describe('C11-02 en-US 错误码文案：卡面走本地化英文，机器码与后端原文留在数据层', () => {
  it('error 终帧（英文 message）⇒ 只走错误卡；卡面是本地化英文，code/detail 原样留在卡数据', async () => {
    applyLocale('en-US')
    api.chat.mockImplementation((_request: unknown, handlers: { onFrame: (frame: SseFrame) => void }) => {
      handlers.onFrame({ type: 'start', runId: 'run-en-err' } as SseFrame)
      handlers.onFrame({
        type: 'error',
        runId: 'run-en-err',
        code: 'UPSTREAM_STREAM_ERROR',
        message: 'Upstream stream failed (503 Service Unavailable)'
      } as SseFrame)
      return Promise.resolve({ terminal: true })
    })
    const wrapper = await mountPanel()
    const store = useAiStore(pinia)

    await wrapper.find('[data-testid="composer-input"]').setValue('hello')
    await wrapper.find('[data-testid="send-btn"]').trigger('click')
    await flushPromises()
    await wrapper.vm.$nextTick()

    expect(store.lastRoundOutcome).toBe('error')
    expect(store.notice).toBeNull() // AR-13：关键错误归错误卡，不再进通知条
    const card = store.messages
      .map((message) => message.errorCard)
      .find((candidate) => candidate !== null && candidate !== undefined)
    expect(card?.code).toBe('UPSTREAM_STREAM_ERROR')
    // 数据层：后端原文逐字保留（诊断用，不翻译不改写）
    expect(card?.detail).toBe('Upstream stream failed (503 Service Unavailable)')
    // 卡面：标题与摘要都是本地化英文；诊断原文自 560fbea0 起不再上屏（detail 只作卡数据）
    const errorMessage = store.messages
      .find((message) => message.errorCard !== null && message.errorCard !== undefined)
    expect(errorMessage).toBeDefined()
    const cardEl = wrapper.find(`[data-testid="error-card-${errorMessage!.id}"]`)
    expect(cardEl.exists()).toBe(true)
    // 标题对 <b> 元素精确断言；摘要已逐字锁定；整卡面无中文 ⇒ guide 回退中文同样会被捕获
    expect(cardEl.find('b').text()).toBe('The AI service returned an error')
    const summary = wrapper.find(`[data-testid="error-card-summary-${errorMessage!.id}"]`)
    expect(summary.text()).toBe('The AI service did not return a normal answer.')
    expect(cardEl.text()).not.toMatch(CJK)
    expect(cardEl.text()).not.toContain('Upstream stream failed')
    wrapper.unmount()
  }, 20_000)
})

describe('C11-03 en-US 工具文案：标题 / 参数表 / 状态词在卡面成链（切回 zh 复位）', () => {
  it('en 下工具卡标题与参数表为英文、状态词 Completed；切回 zh 同一卡变中文', async () => {
    applyLocale('en-US')
    const store = useAiStore(pinia)
    store.messages = [buildMessage([
      {
        kind: 'tool', seg: 0, toolCallId: 't-export', name: 'list_config_defs', kind2: 'BACKEND',
        status: 'succeeded', args: '{"level":"GLOBAL"}', result: 'defs: 1', requiresAction: false
      },
      {
        kind: 'tool', seg: 1, toolCallId: 't-kb', name: 'kb_search', kind2: 'BACKEND',
        status: 'succeeded', args: '{"query":"expense"}', result: '状态: hit', requiresAction: false
      }
    ])]
    store.historyLoaded = true
    const wrapper = await mountPanel()

    expect(wrapper.find('[data-testid="card-title-t-export"]').text()).toBe('List definitions')
    // 卡头摘要位自 560fbea0 起随统一卡头退役：参数改由卡体 args 表承担，仍按"标签 + 值"精确成链
    expect(argCells(wrapper, 't-export')).toEqual([['Level', 'Global']])
    // 状态词链：卡头徽标随语言（L-69：19 个状态词已迁入 `ai.card.*`，现读 Completed / 已完成）
    expect(wrapper.find('[data-testid="card-status-t-export"]').text()).toBe('Completed')
    // 知识库三工具此前无标题键（卡头回落裸工具名）—— 本批补齐后必须是英文标题 + 参数表
    expect(wrapper.find('[data-testid="card-title-t-kb"]').text()).toBe('Search knowledge base')
    expect(argCells(wrapper, 't-kb')).toEqual([['Search', 'expense']])

    applyLocale('zh-CN')
    await wrapper.vm.$nextTick()
    expect(wrapper.find('[data-testid="card-title-t-export"]').text()).toBe('列出配置定义')
    expect(wrapper.find('[data-testid="card-status-t-export"]').text()).toBe('已完成')
    expect(wrapper.find('[data-testid="card-title-t-kb"]').text()).toBe('检索知识库')
    expect(i18n.global.t('tool.status.succeeded')).toBe('已完成')
    wrapper.unmount()

    // 参数表标签在 zh **首渲**落本地化标签（同一 part 就地切语言时 argRowsCache 不重算，属产品缓存面，本批不虚构该刷新）
    const zhParts = [
      {
        kind: 'tool' as const, seg: 0, toolCallId: 't-export', name: 'list_config_defs', kind2: 'BACKEND' as const,
        status: 'succeeded' as const, args: '{"level":"GLOBAL"}', result: 'defs: 1', requiresAction: false
      },
      {
        kind: 'tool' as const, seg: 1, toolCallId: 't-kb', name: 'kb_search', kind2: 'BACKEND' as const,
        status: 'succeeded' as const, args: '{"query":"expense"}', result: '状态: hit', requiresAction: false
      }
    ]
    store.messages = [buildMessage(zhParts)]
    const zhWrapper = await mountPanel()
    expect(argCells(zhWrapper, 't-export')).toEqual([['层级', '全局']])
    expect(argCells(zhWrapper, 't-kb')).toEqual([['搜索内容', 'expense']])
    zhWrapper.unmount()
  }, 20_000)
})
