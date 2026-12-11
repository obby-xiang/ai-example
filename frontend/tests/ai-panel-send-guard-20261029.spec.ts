/**
 * 2026-10-29 审计批（M-15）：AiPanel 的发送闸。
 *
 * <p>M-15：健康探针失败（网络抖动 / 代理 502 / 体形态不符）**不得**直接禁用发送 ——
 * 发送闸只看真实轮次（`loading`）与挂起（`suspended` / 待决卡）；探针结果只作提示。
 *
 * <p>同批的 M-16（「编辑后重跑」的失败还原）随该入口于 2026-10-30 用户直裁一并退役：
 * 编辑不再重跑、不删/不截断消息、不设锚点，改用例见
 * `tests/ai-panel-edit-copy-only-20261030.spec.ts`。
 */
import { beforeAll, beforeEach, afterEach, describe, expect, it, vi } from 'vitest'
import { enableAutoUnmount, flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { ApiError } from '@/api/http'
import { applyLocale } from '@/locales'
import zhCN from '@/locales/zh-CN.json'
import { useAiStore } from '@/stores/ai'
import { installIdentityFixture } from './ai-identity-fixture'
import { createFakeChat, type FakeChat } from './ai-fake-transport'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  uiSnapshot: vi.fn(),
  frontendToolResult: vi.fn(),
  reattachRun: vi.fn(),
  chat: vi.fn(),
  feedbackSubmit: vi.fn(),
  confirm: vi.fn()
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

let fakeChat: FakeChat

beforeAll(async () => {
  await import('@/components/AiPanel/AiPanel.vue')
}, 30_000)

beforeEach(() => {
  sessionStorage.clear()
  setActivePinia(createPinia())
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.health.mockResolvedValue({
    available: true,
    code: 'OK',
    model: 'm',
    baseUrl: 'b',
    memoryBackend: 'redis',
    sessionTtl: '1h',
    frontendToolTimeoutSeconds: 120,
    suspendPoolSize: 4,
    activeSuspendGates: 0,
    heldSessions: 0,
    sessionLockRenewals: 0,
    resumeOnStartup: false,
    instanceId: 'i',
    checkedAt: '2026-01-01T00:00:00Z'
  })
  api.history.mockResolvedValue({ count: 0, messages: [] })
  api.runsCurrent.mockResolvedValue({ found: false, runId: null, awaitingExternal: false, pendingEntries: [] })
  fakeChat = createFakeChat()
  api.chat.mockImplementation(fakeChat.impl)
  api.uiSnapshot.mockRejectedValue(new Error('snapshot unavailable'))
  installIdentityFixture()
})

/**
 * 跨用例收尾：本文件的 `reattachRun` 桩永不结算 ⇒ 模块级在途连接（`currentAbort`）不会自行
 * 清空，`setActivePinia` 只换 store 不碰它。不清则下一个用例的 `loadHistory()` 会按"本端已有
 * 在途轮"跳过镜像与历史两条分支。丢弃本页签轮次 = 每个用例一张新页面。
 */
afterEach(() => {
  useAiStore().adoptFreshSession()
})

/**
 * 自动卸载：用例若在 `wrapper.unmount()` 之前就红（或本就漏写 unmount），那个 wrapper 会一直挂着，
 * 其 `onMounted` 的取数/看护会把**下一条用例**的 store 拽回上一条的 pinia（实测：下一条用例
 * `useAiStore()` 拿到上一条实例 ⇒ 渲染空态、`pending-card-*` / `edit-msg-*` 找不到）。
 * VTU 的 `enableAutoUnmount` 正是为此：用例结束即卸载。
 */
enableAutoUnmount(afterEach)

async function mountPanel(): Promise<ReturnType<typeof mount>> {
  const { default: AiPanel } = await import('@/components/AiPanel/AiPanel.vue')
  const wrapper = mount(AiPanel, { global: { stubs } })
  await wrapper.vm.$nextTick()
  await flushPromises()
  return wrapper
}

describe('M-15 健康探针失败不再锁死输入', { timeout: 20_000 }, () => {
  it('M-15 原始：探针失败（health=null + healthError）⇒ 仍可输入并发送', async () => {
    api.health.mockRejectedValue(new ApiError('probe down', 502, 'NETWORK_ERROR', null))
    const wrapper = await mountPanel()
    const store = useAiStore()
    expect(store.available).toBe(false)
    expect(store.healthError).not.toBeNull()

    await wrapper.find('[data-testid="composer-input"]').setValue('探针失败也要能发')
    expect(wrapper.find('[data-testid="send-btn"]').attributes('disabled')).toBeUndefined()

    await wrapper.find('[data-testid="send-btn"]').trigger('click')
    await flushPromises()
    expect(api.chat).toHaveBeenCalledTimes(1)
    wrapper.unmount()
  })

  it('M-15 反向：探针成功且明确不可用 ⇒ 仍按降级限制（不把"已关掉 AI"当抖动）', async () => {
    api.health.mockResolvedValue({ available: false, code: 'AI_UNAVAILABLE', message: '未配置可用模型' })
    const wrapper = await mountPanel()
    const store = useAiStore()
    expect(store.health).not.toBeNull()
    await wrapper.find('[data-testid="composer-input"]').setValue('不可用时不能发')

    expect(wrapper.find('[data-testid="send-btn"]').attributes('disabled')).toBeDefined()
    await wrapper.find('[data-testid="send-btn"]').trigger('click')
    await flushPromises()
    expect(api.chat).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('M-15 反向：真实轮次与挂起仍然限制发送（健康探针成功也不放宽）', async () => {
    const wrapper = await mountPanel()
    const store = useAiStore()
    expect(store.available).toBe(true)
    await wrapper.find('[data-testid="composer-input"]').setValue('有内容')

    store.suspended = true
    await wrapper.vm.$nextTick()
    expect(wrapper.find('[data-testid="send-btn"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="stop-btn"]').exists()).toBe(true)

    store.suspended = false
    store.loading = true
    await wrapper.vm.$nextTick()
    // 在跑一轮时输入区改为「停止」按钮：发送入口不出现（不是"变灰的发送钮"）
    expect(wrapper.find('[data-testid="send-btn"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="stop-btn"]').exists()).toBe(true)
    wrapper.unmount()
  })
})

describe('I8 健康提示文案与发送闸同一判据', { timeout: 20_000 }, () => {
  it('N1 原始：探针失败 ⇒ 不再挂胶囊/降级条；healthError 只进 store，发送不受影响', async () => {
    api.health.mockRejectedValue(new ApiError('probe down: 502', 502, 'NETWORK_ERROR', null))
    const wrapper = await mountPanel()
    const store = useAiStore()
    expect(store.health).toBeNull()
    expect(store.healthError).not.toBeNull()

    // 常驻健康胶囊已退场；探针失败也不伪造降级横幅（探针成功且明确不可用才有横幅）。
    expect(wrapper.find('[data-testid="health-chip"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="alert-degraded"]').exists()).toBe(false)

    // 发送闸只看真实轮次/挂起，探针失败不锁死输入。
    await wrapper.find('[data-testid="composer-input"]').setValue('探针失败也要能发')
    expect(wrapper.find('[data-testid="send-btn"]').attributes('disabled')).toBeUndefined()
    wrapper.unmount()
  })

  it('N-1 原始：探针失败的后端原文不上屏（无胶囊、无横幅、无机制词）', async () => {
    // 后端/网关原文里带足机制词：一律不得出现在屏上任何位置
    api.health.mockRejectedValue(new ApiError(
      'AI_API_KEY is not set for provider=deepseek (KEK unreadable, http 502 from gateway, Redis down)',
      502,
      'AI_KEY_MISSING',
      null
    ))
    const wrapper = await mountPanel()
    const store = useAiStore()
    expect(store.healthError).toContain('AI_API_KEY')
    expect(wrapper.find('[data-testid="health-chip"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="alert-degraded"]').exists()).toBe(false)

    const forbidden = ['AI_API_KEY', 'DEEPSEEK_API_KEY', 'AI_SECRET_KEK', 'KEK', 'provider', 'http', '502', 'Redis']
    for (const word of forbidden) {
      expect(wrapper.text(), word).not.toContain(word)
    }
    wrapper.unmount()
  })

  it('N-1 相邻：英文界面明确不可用 ⇒ alert-degraded 英文文案；探针失败仍不上屏原文', async () => {
    // 探针失败：无胶囊/无横幅，也不泄漏原文。
    api.health.mockRejectedValue(new ApiError('AI_API_KEY missing (provider=deepseek)', 502, 'AI_KEY_MISSING', null))
    const failed = await mountPanel()
    applyLocale('en-US')
    await failed.vm.$nextTick()
    expect(failed.find('[data-testid="health-chip"]').exists()).toBe(false)
    expect(failed.find('[data-testid="alert-degraded"]').exists()).toBe(false)
    expect(failed.text()).not.toContain('AI_API_KEY')
    failed.unmount()

    // 明确不可用：重定向到降级横幅，标题/原因随界面语言。
    api.health.mockResolvedValue({ available: false, code: 'AI_UNAVAILABLE', message: '' })
    const degraded = await mountPanel()
    await degraded.vm.$nextTick()
    const banner = degraded.find('[data-testid="alert-degraded"]')
    expect(banner.exists()).toBe(true)
    expect(banner.text()).toContain('AI features are temporarily unavailable')
    expect(banner.text()).toContain('AI availability has not been detected yet')
    expect(banner.text()).not.toContain('AI_API_KEY')
    applyLocale('zh-CN')
    degraded.unmount()
  })

  it('N1 相邻：明确不可用 ⇒ 降级横幅；从未探测 ⇒ 无横幅（三档不串）', async () => {
    api.health.mockResolvedValue({ available: false, code: 'AI_UNAVAILABLE', message: '未配置可用模型' })
    const degraded = await mountPanel()
    const banner = degraded.find('[data-testid="alert-degraded"]')
    expect(banner.exists()).toBe(true)
    expect(banner.text()).toContain(zhCN.ai.panel.unavailableDegraded)
    expect(banner.text()).toContain('未配置可用模型')
    expect(degraded.find('[data-testid="health-chip"]').exists()).toBe(false)
    degraded.unmount()

    // 从未探测：新 Pinia + 隔离探针，避免前一档的在途结果或 onMounted 真实探针回填。
    setActivePinia(createPinia())
    const untestedStore = useAiStore()
    untestedStore.health = null
    untestedStore.healthError = null
    vi.spyOn(untestedStore, 'probeHealth').mockResolvedValue(undefined)
    const untested = await mountPanel()
    await untested.vm.$nextTick()
    expect(untested.find('[data-testid="alert-degraded"]').exists()).toBe(false)
    expect(untested.find('[data-testid="health-chip"]').exists()).toBe(false)
    untested.unmount()
  })

  it('I8 原始：探针失败 ⇒ 不显示"AI 能力不可用"降级条、占位文案不谎报不可用', async () => {
    api.health.mockRejectedValue(new ApiError('probe down', 502, 'NETWORK_ERROR', null))
    const wrapper = await mountPanel()

    expect(wrapper.find('[data-testid="alert-degraded"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="composer-input"]').attributes('placeholder'))
      .toBe('输入消息，Enter 发送，Shift+Enter 换行')
    wrapper.unmount()
  })

  it('I8 反向：探针成功且明确不可用 ⇒ 降级条与不可用占位文案一致出现', async () => {
    api.health.mockResolvedValue({ available: false, code: 'AI_UNAVAILABLE', message: '未配置可用模型' })
    const wrapper = await mountPanel()

    expect(wrapper.find('[data-testid="alert-degraded"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="composer-input"]').attributes('placeholder'))
      .toBe('AI 当前不可用（已降级，可继续使用页面手动操作）')
    wrapper.unmount()
  })
})

describe('R4 停止态不恢复挂起卡 + 探针原文零出口', { timeout: 20_000 }, () => {
  it('R4 原始：停止后 loadHistory 即使后端 awaitingExternal 也不重建挂起卡、不重置 suspended', async () => {
    const store = useAiStore()
    store.sessionId = 'sess-r4-stopped'
    store.historyLoaded = true
    api.history.mockResolvedValue({
      sessionId: 'sess-r4-stopped',
      count: 2,
      messages: [
        { type: 'USER', text: '旧问题' },
        { type: 'ASSISTANT', text: '旧回答' }
      ]
    })
    // 后端仍把这一轮当"等外部决策"（cancel 尚未落地/未传播）
    api.runsCurrent.mockResolvedValue({
      found: true,
      runId: 'run-stopped',
      snapshotStatus: 'SUSPENDED',
      pendingEntries: [
        { toolCallId: 'confirm-stopped', entryStatus: 'PENDING', kind: 'CONFIRM', name: 'start_export', arguments: '{}', req: true }
      ],
      unresolvedExternal: [],
      awaitingExternal: true,
      coveredSeq: '9'
    })
    store.loading = true
    await store.stop()
    expect(store.stopped).toBe(true)

    const wrapper = await mountPanel()
    await flushPromises()

    // 本地"已停止"展示保持不变：不挂起、不锁输入、不重建可点卡、不重连
    expect(store.suspended).toBe(false)
    expect(store.pendingToolCall).toBeNull()
    expect(store.pendingConfirms).toHaveLength(0)
    expect(store.messages.some((message) => message.parts.some(
      (part) => part.kind === 'tool' && part.toolCallId === 'confirm-stopped'
    ))).toBe(false)
    expect(api.reattachRun).not.toHaveBeenCalled()
    // 输入区解禁（发送入口在，停止钮不在）
    expect(wrapper.find('[data-testid="send-btn"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="stop-btn"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('R4 反向：未停止时同快照照常恢复挂起卡并锁输入（守卫不误伤）', async () => {
    const store = useAiStore()
    store.sessionId = 'sess-r4-live'
    store.historyLoaded = true
    store.messages = [
      {
        id: 'a-live',
        role: 'assistant',
        content: '',
        parts: [],
        reasoning: '',
        toolRuns: [],
        pendingCall: null,
        streaming: false,
        done: true,
        runId: 'run-live'
      }
    ]
    expect(store.stopped).toBe(false)
    api.runsCurrent.mockResolvedValue({
      found: true,
      runId: 'run-live',
      snapshotStatus: 'SUSPENDED',
      pendingEntries: [
        { toolCallId: 'confirm-live', entryStatus: 'PENDING', kind: 'CONFIRM', name: 'start_export', arguments: '{}', req: true }
      ],
      unresolvedExternal: [],
      awaitingExternal: true,
      coveredSeq: '9'
    })
    api.reattachRun.mockImplementation(() => new Promise(() => {}))
    // 现行恢复算法只认权威 UI 快照：同一 run 的挂起快照（含待决 CONFIRM）才能重建卡与 suspended。
    api.uiSnapshot.mockResolvedValue({
      runId: 'run-live',
      sessionId: 'sess-r4-live',
      runEpoch: '0',
      snapshotVersion: '1',
      coveredSeq: '0',
      status: 'SUSPENDED',
      parts: [
        {
          kind: 'tool',
          seg: 0,
          toolCallId: 'confirm-live',
          tool: { name: 'start_export', kind: 'CONFIRM', args: '{}', executed: false, status: 'PENDING' }
        }
      ],
      pending: [
        { toolCallId: 'confirm-live', name: 'start_export', kind: 'CONFIRM', status: 'PENDING', args: '{}', req: true }
      ]
    })

    await store.restoreSuspendedSnapshot(() => true)

    expect(store.suspended).toBe(true)
    expect(store.pendingConfirms).toHaveLength(1)
    expect(api.reattachRun).toHaveBeenCalledTimes(1)
  })

  it('R4 相邻：探针原文零出口 —— 降级文案只取 health.message / 固定兜底', async () => {
    const store = useAiStore()
    store.health = { available: false, code: 'AI_UNAVAILABLE', message: '未配置可用模型' } as never
    store.healthError = 'AI_API_KEY is not set for provider=deepseek (KEK unreadable)'
    expect(store.unavailableReason).toBe('未配置可用模型')

    store.health = null
    expect(store.unavailableReason).toBeNull()

    const wrapper = await mountPanel()
    const forbidden = ['AI_API_KEY', 'provider', 'KEK']
    for (const word of forbidden) {
      expect(wrapper.text(), word).not.toContain(word)
    }
    wrapper.unmount()
  })
})

describe('R5 降级原因为空串时回落固定兜底', { timeout: 20_000 }, () => {
  it('R5 原始：health.message 为空串 ⇒ 降级条显示 ai.panel.degradeUnknown（不是空白）', async () => {
    api.health.mockResolvedValue({ available: false, code: 'AI_UNAVAILABLE', message: '' })
    const wrapper = await mountPanel()
    const store = useAiStore()

    expect(store.health?.message).toBe('')
    expect(store.unavailableReason).toBeNull()

    const banner = wrapper.find('[data-testid="alert-degraded"]')
    expect(banner.exists()).toBe(true)
    expect(banner.text()).toContain(zhCN.ai.panel.degradeUnknown)
    expect(banner.text().trim().length).toBeGreaterThan(0)
    wrapper.unmount()
  })
})
