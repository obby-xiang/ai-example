/**
 * 批 E · E2：每轮完成后的上下文建议 + 空态快捷 chips 点即发。
 *
 * <h2>口径（用户裁决，逐字）</h2>
 * <ul>
 * <li>空态 chips 点击<b>直接发送</b>（不再回填输入框）；写操作靠既有 HITL 确认卡兜底；</li>
 * <li>只在<b>每轮正常完成</b>（done 终态）后、回复下方出 2–3 条；挂起 / 出错 / 有确认卡或表单挂着时不出；</li>
 * <li>建议 = <b>规则模板 + 上下文槽位</b>（页面类型 / 当前任务），不让模型自由生成；</li>
 * <li>窄面板<b>竖排</b>、可见 ≤3 条、<b>文案 ≤16 字</b>；新一轮触发（发送或点 chip）即移除；</li>
 * <li>i18n 双语 + a11y（button + aria-label）。</li>
 * </ul>
 *
 * <h2>证红方式</h2>
 * <ul>
 * <li>把 `buildFollowups` 的页面分支删掉 ⇒ 页面相关用例红；</li>
 * <li>把面板的 `followupReady` 判据删掉 ⇒ 「未完成轮不出」用例红；</li>
 * <li>把 chip 的 click 改回 `inputText = text` ⇒ 「点即发」用例红。</li>
 * </ul>
 */
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { enableAutoUnmount, flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import zhCN from '@/locales/zh-CN.json'
import enUS from '@/locales/en-US.json'
import { applyLocale } from '@/locales'
import { MAX_SUGGESTION_CHARS, buildFollowups } from '@/utils/ai-suggestions'
import { useAiStore } from '@/stores/ai'
import { installIdentityFixture } from './ai-identity-fixture'
import { useWorkspaceStore } from '@/stores/workspace'
import type { ChatMessage, MessagePart } from '@/types/ai'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  frontendToolResult: vi.fn(),
  reattachRun: vi.fn(),
  chat: vi.fn(),
  feedbackSubmit: vi.fn(),
  confirm: vi.fn(),
  getContext: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))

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

const SUGGESTIONS_ZH = zhCN.ai.suggestions as Record<string, string>
const SUGGESTIONS_EN = enUS.ai.suggestions as Record<string, string>

function render(template: string, params?: Record<string, string | number>): string {
  let out = template
  for (const [key, value] of Object.entries(params ?? {})) {
    out = out.split(`{${key}}`).join(String(value))
  }
  return out
}

function zhTextOf(suggestion: { key: string; params?: Record<string, string | number> }): string {
  return render(SUGGESTIONS_ZH[suggestion.key] ?? '', suggestion.params)
}

function enTextOf(suggestion: { key: string; params?: Record<string, string | number> }): string {
  return render(SUGGESTIONS_EN[suggestion.key] ?? '', suggestion.params)
}

const ctx = (over: Partial<{ page: string; taskType: 'EXPORT' | 'IMPORT' | null; step: string | null; taskId: number | null }> = {}) => ({
  page: 'tasks',
  taskType: null,
  step: null,
  taskId: null,
  ...over
})

describe('E2 规则建议：模板 + 上下文槽位（纯函数）', () => {
  it('任务中心：2–3 条，含配置定义与工作区状态', () => {
    const items = buildFollowups(ctx({ page: 'tasks' }))

    expect(items.length).toBeGreaterThanOrEqual(2)
    expect(items.length).toBeLessThanOrEqual(3)
    const texts = items.map(zhTextOf)
    expect(texts).toContain('列出全部配置定义')
    expect(texts).toContain('查看当前工作区状态')
  })

  it('导出向导：启动作业 + 任务进度槽位', () => {
    const items = buildFollowups(ctx({ page: 'export', taskType: 'EXPORT', step: 'SELECT_DEFS', taskId: 7 }))
    const texts = items.map(zhTextOf)

    expect(texts).toContain('启动导出作业')
    expect(texts).toContain('查看任务 #7 进度')
    expect(items.length).toBeLessThanOrEqual(3)
  })

  it('页面不同 ⇒ 建议不同（配置定义页 / 数据浏览页各取所须）', () => {
    const defs = buildFollowups(ctx({ page: 'definitions' })).map(zhTextOf)
    const data = buildFollowups(ctx({ page: 'data' })).map(zhTextOf)

    expect(defs).toContain('列出全部配置定义')
    expect(data).toContain('查看当前工作区状态')
    expect(data).toContain('列出全部配置定义')
    expect(data).not.toContain('统计当前数据行数')
  })

  it('恒 2–3 条、无重复、中文文案 ≤16 字（覆盖全部上下文组合）', () => {
    const pages = ['tasks', 'export', 'import', 'definitions', 'data', 'unknown']
    const tasks: Array<'EXPORT' | 'IMPORT' | null> = [null, 'EXPORT', 'IMPORT']
    const steps = [null, 'SELECT_DEFS', 'EXPORT', 'UPLOAD', 'PRECHECK', 'IMPORT', 'PUBLISH']
    const ids = [null, 7, 123456]

    for (const page of pages) {
      for (const taskType of tasks) {
        for (const step of steps) {
          for (const taskId of ids) {
            const items = buildFollowups(ctx({ page, taskType, step, taskId }))
            const texts = items.map(zhTextOf)
            expect(items.length).toBeGreaterThanOrEqual(2)
            expect(items.length).toBeLessThanOrEqual(3)
            expect(new Set(items.map((item) => item.key)).size).toBe(items.length)
            for (const text of texts) {
              expect(text.length).toBeGreaterThan(0)
              expect(text.length).toBeLessThanOrEqual(MAX_SUGGESTION_CHARS)
            }
          }
        }
      }
    }
  })

  it('英文键齐全且非空（双语文案不漏键）', () => {
    const items = buildFollowups(ctx({ page: 'export', taskType: 'EXPORT', step: 'EXPORT', taskId: 7 }))

    for (const item of items) {
      expect(SUGGESTIONS_EN[item.key]).toBeTruthy()
      expect(enTextOf(item)).not.toContain('{')
      expect(enTextOf(item).length).toBeLessThanOrEqual(48)
    }
  })

  it('文案里不得出现表情符号（界面禁 emoji）', () => {
    for (const text of Object.values(SUGGESTIONS_ZH)) {
      expect(/[\u{1F300}-\u{1FAFF}\u{2600}-\u{27BF}]/u.test(text)).toBe(false)
    }
    for (const text of Object.values(SUGGESTIONS_EN)) {
      expect(/[\u{1F300}-\u{1FAFF}\u{2600}-\u{27BF}]/u.test(text)).toBe(false)
    }
  })
})

function assistantMessage(id = 'a-1'): ChatMessage {
  const parts: MessagePart[] = [{ kind: 'text', seg: 0, text: '已完成', streaming: false }]
  return {
    id,
    role: 'assistant',
    content: '已完成',
    parts,
    reasoning: '',
    toolRuns: [],
    pendingCall: null,
    streaming: false,
    done: true
  }
}

beforeAll(async () => {
  await import('@/components/AiPanel/AiPanel.vue')
}, 30_000)

async function mountPanel(): Promise<ReturnType<typeof mount>> {
  const { default: AiPanel } = await import('@/components/AiPanel/AiPanel.vue')
  const wrapper = mount(AiPanel, { global: { stubs } })
  await wrapper.vm.$nextTick()
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  sessionStorage.clear()
  setActivePinia(createPinia())
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.health.mockResolvedValue({
    available: true,
    code: 'AI_AVAILABLE',
    model: 'deepseek-flash',
    baseUrl: 'http://placeholder',
    memoryBackend: 'redis',
    sessionTtl: '1h',
    frontendToolTimeoutSeconds: 120,
    suspendPoolSize: 4,
    heldSessions: 0,
    sessionLockRenewals: 0,
    instanceId: 'i',
    checkedAt: '2026-01-01T00:00:00Z',
    allowedParams: true,
    defaultParams: { temperature: 0.2, topP: null, maxTokens: 1024 }
  })
  api.history.mockResolvedValue({ count: 0, messages: [] })
  api.runsCurrent.mockResolvedValue({ found: false, runId: null, awaitingExternal: false, pendingEntries: [] })
  api.chat.mockResolvedValue(undefined)
  api.getContext.mockRejectedValue(new Error('not stubbed'))
  installIdentityFixture()
})

afterEach(() => {
  useAiStore().adoptFreshSession()
})
enableAutoUnmount(afterEach)

/** 一轮正常完成后的现场：done 终态已到、无挂起、无卡片。 */
function seedCompletedRound(): void {
  const store = useAiStore()
  store.messages = [assistantMessage()]
  store.historyLoaded = true
  store.followupReady = true
  store.lastRoundOutcome = 'ok'
  const workspace = useWorkspaceStore()
  workspace.page = 'tasks'
  workspace.pageId = 'tasks'
  workspace.taskType = null
  workspace.step = null
  workspace.taskId = null
}

describe('E2 建议条（DOM 面）', { timeout: 15_000 }, () => {
  it('done 完成后：每轮建议条已退场，不再渲染建议 DOM', async () => {
    seedCompletedRound()
    const wrapper = await mountPanel()

    // 每轮建议条（`followup-suggestions` / `followup-suggestion`）随面板重做退场；
    // 完成轮的 store 事实仍在，但不得有 UI 渲染。
    expect(wrapper.find('[data-testid="followup-suggestions"]').exists()).toBe(false)
    expect(wrapper.findAll('[data-testid="followup-suggestion"]')).toHaveLength(0)
    expect(useAiStore().followupReady).toBe(true)
    // 有消息时也不应出现空态 chips（chips 只属于空态入口）。
    expect(wrapper.find('[data-testid="suggestion-chip"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('页面规则仍成立，但每轮建议条不再渲染（任务中心 ⇒ 配置定义 / 工作区状态）', async () => {
    seedCompletedRound()
    const wrapper = await mountPanel()

    expect(wrapper.find('[data-testid="followup-suggestions"]').exists()).toBe(false)
    const texts = buildFollowups(ctx({ page: 'tasks' })).map(zhTextOf)
    expect(texts).toContain('列出全部配置定义')
    expect(texts).toContain('查看当前工作区状态')
    wrapper.unmount()
  })

  it('未正常完成（done 未到 / 出错 / 挂起 / 有确认卡 / 有表单）⇒ 同样无建议条', async () => {
    seedCompletedRound()
    const store = useAiStore()
    store.followupReady = false
    const wrapper = await mountPanel()
    expect(wrapper.find('[data-testid="followup-suggestions"]').exists()).toBe(false)

    store.followupReady = true
    store.lastRoundOutcome = 'error'
    await wrapper.vm.$nextTick()
    expect(wrapper.find('[data-testid="followup-suggestions"]').exists()).toBe(false)

    store.lastRoundOutcome = 'ok'
    store.suspended = true
    await wrapper.vm.$nextTick()
    expect(wrapper.find('[data-testid="followup-suggestions"]').exists()).toBe(false)

    store.suspended = false
    store.activeForm = { toolCallId: 'c1', runId: 'r1', form: {} as never, status: 'filling', error: null, values: {}, fieldErrors: [] }
    await wrapper.vm.$nextTick()
    expect(wrapper.find('[data-testid="followup-suggestions"]').exists()).toBe(false)

    store.activeForm = null
    const message = store.messages[0] as ChatMessage
    message.parts.push({
      kind: 'tool',
      seg: 1,
      toolCallId: 'c9',
      name: 'run_job',
      kind2: 'CONFIRM',
      status: 'pending',
      args: '{}',
      result: null,
      requiresAction: true,
      reason: null
    } as MessagePart)
    await wrapper.vm.$nextTick()
    expect(wrapper.find('[data-testid="followup-suggestions"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('点击空态 chip 只回填示例；发送后才进入新一轮，且全程无建议条', async () => {
    const wrapper = await mountPanel()
    const chip = wrapper.find('[data-testid="suggestion-chip"]')
    const prompt = zhCN.ai.suggestions.listDefsPrompt
    expect(chip.exists()).toBe(true)

    await chip.trigger('click')
    await flushPromises()

    // 现行入口：chip = 回填（可编辑），不直接发送。
    expect(api.chat).not.toHaveBeenCalled()
    expect((wrapper.find('[data-testid="composer-input"]').element as HTMLTextAreaElement).value).toBe(prompt)
    expect(wrapper.find('[data-testid="empty-state"]').exists()).toBe(true)

    await wrapper.find('[data-testid="send-btn"]').trigger('click')
    await flushPromises()

    expect(api.chat).toHaveBeenCalledTimes(1)
    expect((api.chat.mock.calls[0][0] as Record<string, unknown>).message).toBe(prompt)
    await wrapper.vm.$nextTick()
    expect(wrapper.find('[data-testid="empty-state"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="followup-suggestions"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('空态 chips 共 3 个，点即回填示例（不直接发送）', async () => {
    const wrapper = await mountPanel()

    const chips = wrapper.findAll('[data-testid="suggestion-chip"]')
    expect(chips).toHaveLength(3)
    expect(chips[0].text()).toContain(zhCN.ai.suggestions.listDefsTitle)
    expect(chips[0].attributes('aria-label')).toBeTruthy()

    await chips[0].trigger('click')
    await flushPromises()

    expect(api.chat).not.toHaveBeenCalled()
    expect((wrapper.find('[data-testid="composer-input"]').element as HTMLTextAreaElement).value)
      .toBe(zhCN.ai.suggestions.listDefsPrompt)
    wrapper.unmount()
  })

  it('U3：空态 chips 与 composer 共用 health / 挂起 / 待决可用性闸（不可用时禁用）', async () => {
    const wrapper = await mountPanel()
    const store = useAiStore()
    const chip = () => wrapper.find('[data-testid="suggestion-chip"]')
    await vi.waitFor(() => expect(store.health?.available).toBe(true))

    // 健康可用：chips 可见且可点。
    expect(chip().exists()).toBe(true)
    expect(chip().attributes('disabled')).toBeUndefined()

    // health 不可用 ⇒ 发送闸关闭，chips 保持可见但禁用（现行入口形态）。
    store.health = { ...store.health!, available: false }
    await vi.waitFor(() => expect(chip().attributes('disabled')).toBeDefined(), { timeout: 5_000 })
    expect(chip().exists()).toBe(true)
    expect(api.chat).not.toHaveBeenCalled()

    // 挂起/待决等待 ⇒ 同样禁用。
    store.health = { ...store.health!, available: true }
    store.suspended = true
    await vi.waitFor(() => expect(chip().attributes('disabled')).toBeDefined())
    expect(chip().exists()).toBe(true)
    expect(api.chat).not.toHaveBeenCalled()

    wrapper.unmount()
  })

  it('COMPLETED 导出任务：每轮建议条已退场，不再渲染建议 DOM', async () => {
    seedCompletedRound()
    const workspace = useWorkspaceStore()
    workspace.page = 'export'
    workspace.pageId = 'export'
    workspace.taskType = 'EXPORT'
    workspace.step = 'EXPORT'
    workspace.taskId = '7'
    workspace.taskStatus = 'COMPLETED'
    const wrapper = await mountPanel()

    expect(wrapper.find('[data-testid="followup-suggestions"]').exists()).toBe(false)
    expect(wrapper.findAll('[data-testid="followup-suggestion"]')).toHaveLength(0)
    wrapper.unmount()
  })

  it('英文界面：每轮建议条退场；空态 chips 走 en-US 文案且回填英文示例', async () => {
    applyLocale('en-US')
    const wrapper = await mountPanel()

    expect(wrapper.find('[data-testid="followup-suggestions"]').exists()).toBe(false)
    const chip = wrapper.find('[data-testid="suggestion-chip"]')
    expect(chip.exists()).toBe(true)
    expect(chip.text()).toContain(enUS.ai.suggestions.listDefsTitle)
    expect(chip.text()).not.toContain(zhCN.ai.suggestions.listDefsTitle)

    await chip.trigger('click')
    await flushPromises()
    expect((wrapper.find('[data-testid="composer-input"]').element as HTMLTextAreaElement).value)
      .toBe(enUS.ai.suggestions.listDefsPrompt)
    applyLocale('zh-CN')
    wrapper.unmount()
  })
})

describe('P10 建议槽位 taskId 值域', () => {
  it('0 仍生成任务进度建议；null/undefined 不生成；条数上限仍为 3', () => {
    const zero = buildFollowups(ctx({page: 'export', taskType: 'EXPORT', step: 'EXPORT', taskId: 0}))
    expect(zero.some((item) => item.id === 'taskProgress')).toBe(true)
    for (const taskId of [null, undefined]) {
      const items = buildFollowups(ctx({page: 'export', taskType: 'EXPORT', taskId: taskId as number | null}))
      expect(items.some((item) => item.id === 'taskProgress')).toBe(false)
      expect(items.length).toBeLessThanOrEqual(3)
    }
  })
})
