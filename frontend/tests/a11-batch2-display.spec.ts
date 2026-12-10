/**
 * 批次2 前端展示层 · 面板交互（只写不跑；聚焦 RED/GREEN 在 a11-batch2-error-card.spec.ts）。
 *
 * 覆盖父令的六件事：
 * 1. park 气泡 = 真实待操作时统一「等待中…」，其余运行阶段显示「工作中…」；
 * 2. unconfirmed 中性视图（本轮已结束、状态未确认 + 重新载入），不写乐观 done；
 * 3. 历史恢复错误条 + 重试（store 适配器）；
 * 4. 409「回到进行中的回答」按钮（store 适配器）；
 * 5. 编辑用户消息前提示「将删除 N 条后续消息」并确认；
 * 6. 失败/断流末条统一「继续」；普通 regenerate 本批不做（AR-17）⇒ 入口整体隐藏。
 *
 * 本 spec 只通过 store 的**公开字段 / action** 注入状态与动作；「继续」走 `store.send('继续')`。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import type { ChatMessage, MessagePart, PendingToolCall } from '@/types/ai'
import { useAiStore } from '@/stores/ai'
import { installIdentityFixture } from './ai-identity-fixture'
import { applyLocale } from '@/locales'
import { buildErrorCard } from '@/utils/error-card'
import { mirrorStorageKey } from '@/utils/ai-identity'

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

function buildMessage(
  parts: MessagePart[],
  pendingCall: PendingToolCall | null = null,
  streaming = false
): ChatMessage {
  const text = parts.map((part) => (part.kind === 'text' ? part.text : '')).join('')
  return {
    id: 'a-1',
    role: 'assistant',
    content: text,
    parts,
    reasoning: '',
    toolRuns: [],
    pendingCall,
    streaming,
    done: !streaming
  }
}

function userMessage(id: string, text: string): ChatMessage {
  return {
    id,
    role: 'user',
    content: text,
    parts: [{ kind: 'text', seg: 0, text, streaming: false }],
    reasoning: '',
    toolRuns: [],
    pendingCall: null,
    streaming: false,
    done: true
  }
}

type LooseStore = Record<string, unknown>

async function mountPanel(messages: ChatMessage[], state: LooseStore = {}): Promise<ReturnType<typeof mount>> {
  const store = useAiStore()
  store.messages = messages
  store.historyLoaded = true
  for (const [key, value] of Object.entries(state)) {
    ;(store as unknown as LooseStore)[key] = value
  }
  const { default: AiPanel } = await import('@/components/AiPanel/AiPanel.vue')
  const wrapper = mount(AiPanel, { global: { stubs } })
  await wrapper.vm.$nextTick()
  return wrapper
}

beforeEach(() => {
  sessionStorage.clear()
  setActivePinia(createPinia())
  api.health.mockReset()
  api.history.mockReset()
  api.runsCurrent.mockReset()
  api.reattachRun.mockReset()
  api.chat.mockReset()
  api.feedbackSubmit.mockReset()
  api.confirm.mockReset()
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
  api.history.mockResolvedValue({ messages: [] })
  api.runsCurrent.mockResolvedValue({ found: false })
  applyLocale('zh-CN')
  installIdentityFixture()
})

afterEach(() => {
  vi.restoreAllMocks()
})

describe('批次2 · park 气泡', () => {
  it('真实待操作时统一显示「等待中」，沿用呼吸样式且不显示时间戳', async () => {
    const reply = buildMessage(
      [
        { kind: 'text', seg: 0, text: '准备执行', streaming: true },
        {
          kind: 'tool',
          seg: 1,
          toolCallId: 'c1',
          name: 'start_export',
          kind2: 'CONFIRM',
          status: 'pending',
          requiresAction: true
        }
      ],
      { toolCallId: 'c1', name: 'start_export', kind: 'CONFIRM', args: {}, rawArgs: '{}', status: 'pending' },
      true
    )
    reply.timestamp = 1_700_000_000_000
    const wrapper = await mountPanel([userMessage('u-1', '请导出'), reply], { suspended: true })
    const wait = wrapper.find('[data-testid="park-waiting"]')
    expect(wait.exists()).toBe(true)
    expect(wait.text()).toBe('等待中…')
    expect(wait.classes()).toEqual(expect.arrayContaining([
      'inline-flex', 'items-center', 'gap-[5px]', 'text-[12.2px]', 'text-[#b45309]', 'tracking-[.3px]'
    ]))
    expect(wait.classes()).not.toContain('loading-breath')
    const dot = wait.find('.animate-breathe')
    expect(dot.exists()).toBe(true)
    expect(dot.classes()).toContain('bg-[#b45309]')
    expect(wrapper.find('[data-testid="loading-breath"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="msg-timestamp"]').exists()).toBe(false)

    const store = useAiStore()
    store.messages[1]!.streaming = false
    store.messages[1]!.done = true
    await wrapper.vm.$nextTick()
    expect(wrapper.find('[data-testid="park-waiting"]').exists()).toBe(false)
    await new Promise((resolve) => setTimeout(resolve, 350))
    await wrapper.vm.$nextTick()
    expect(wrapper.find('[data-testid="msg-timestamp"]').exists()).toBe(true)
    wrapper.unmount()
  })

  it('挂起生成式表单时，气泡统一显示「等待中」', async () => {
    const reply = buildMessage(
      [
        {
          kind: 'tool',
          seg: 0,
          toolCallId: 'f1',
          name: 'generative_form',
          kind2: 'FRONTEND',
          status: 'pending',
          requiresAction: true
        }
      ],
      { toolCallId: 'f1', name: 'generative_form', kind: 'FRONTEND', args: {}, rawArgs: '{}', status: 'pending' },
      true
    )
    const wrapper = await mountPanel([reply], { suspended: true, activeForm: { toolCallId: 'f1', runId: 'r1', form: {}, status: 'filling', error: null, values: {}, fieldErrors: [] } })
    expect(wrapper.find('[data-testid="park-waiting"]').text()).toContain('等待中')
    expect(wrapper.find('[data-testid="loading-breath"]').exists()).toBe(false)
    wrapper.unmount()
  })
})

describe('批次2 · unconfirmed 中性视图', () => {
  it('状态未确认时显示中性提示与重新核对入口，不伪造 done、不显示工作中/继续', async () => {
    const reply = buildMessage([{ kind: 'text', seg: 0, text: '半截回答', streaming: true }], null, true)
    reply.unconfirmed = true
    const store = useAiStore()
    const rest = vi.spyOn(store, 'retryLoadHistory').mockResolvedValue(undefined)
    const wrapper = await mountPanel([reply], {
      suspended: true,
      lastRoundOutcome: 'unconfirmed',
      manualRecovery: { scope: 'history', reason: 'unconfirmed', error: null, runId: 'r1' }
    })
    const banner = wrapper.find('[data-testid="alert-history-error"]')
    expect(banner.exists()).toBe(true)
    expect(banner.text()).toContain('本轮结果未能确认')
    expect(banner.text()).toContain('上一轮结果尚未确认，请重新核对；核对完成前暂不能发送。')
    expect(wrapper.find('[data-testid="loading-breath"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="continue-round"]').exists()).toBe(false)
    expect(store.messages[0]?.done).toBe(false) // 显示层不写乐观 done
    expect(store.messages[0]?.streaming).toBe(true)
    await banner.find('[data-testid="retry-history"]').trigger('click')
    expect(rest).toHaveBeenCalledTimes(1)
    wrapper.unmount()
  })
})

describe('批次2 · 历史恢复错误出口', () => {
  it('manualRecovery(history) 存在时出错误条，点重试调用适配器 action', async () => {
    const store = useAiStore()
    const wrapper = await mountPanel([buildMessage([{ kind: 'text', seg: 0, text: '本地缓存', streaming: false }])], {
      manualRecovery: {
        scope: 'history',
        reason: 'load',
        error: { scope: 'history', code: 'NETWORK_ERROR', status: 0, at: Date.now() }
      }
    })
    const bar = wrapper.find('[data-testid="alert-history-error"]')
    expect(bar.exists()).toBe(true)
    expect(bar.text()).toContain('更早的对话未能加载')
    expect(bar.text()).toContain('网络不可达')
    const retry = vi.spyOn(store, 'retryLoadHistory').mockResolvedValue(undefined)
    await bar.find('[data-testid="retry-history"]').trigger('click')
    expect(retry).toHaveBeenCalledTimes(1)
    wrapper.unmount()
  })

  it('仅快照恢复失败（无 recoveryGap）时只有错误条与一个动作，不出现完整性文案', async () => {
    // restoreSuspendedSnapshot 的 preparingRun 分支只写 manualRecovery(current/load)、不登记缺口
    // （ai.ts:3717-3719）—— 此时「内容可能不完整」是凭空的事实，不得上屏。
    const store = useAiStore()
    const restore = vi.spyOn(store, 'retryRestoreSnapshot').mockResolvedValue(undefined)
    const wrapper = await mountPanel([buildMessage([{ kind: 'text', seg: 0, text: '完整内容', streaming: false }])], {
      manualRecovery: {
        scope: 'current',
        reason: 'load',
        error: { scope: 'current', code: 'NETWORK_ERROR', status: 0, at: Date.now() }
      }
    })
    const bar = wrapper.find('[data-testid="alert-history-error"]')
    expect(bar.exists()).toBe(true)
    expect(bar.text()).toContain('对话未能继续')
    expect(bar.findAll('button')).toHaveLength(1)
    expect(wrapper.find('[data-testid="alert-recovery-gap"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('部分内容缺失')
    await bar.find('[data-testid="retry-history"]').trigger('click')
    expect(restore).toHaveBeenCalledTimes(1)
    wrapper.unmount()
  })

  it('同一恢复失败只出一条全局提示与一个重试动作（不重复消息级提示）', async () => {
    const reply = buildMessage([{ kind: 'text', seg: 0, text: '镜像里的这一段', streaming: false }])
    reply.id = 'a-gap'
    reply.recoveryGap = true
    const store = useAiStore()
    // sealRecovery 的一次失败：manualRecovery(history/load) 与 recoveryGap 同帧写入
    const wrapper = await mountPanel([reply], {
      manualRecovery: {
        scope: 'history',
        reason: 'load',
        error: { scope: 'history', code: 'NETWORK_ERROR', status: 0, at: Date.now() }
      },
      recoveryGap: { reason: 'history-unavailable', fromSeq: null, toSeq: null, at: Date.now() }
    })
    expect(wrapper.findAll('[data-testid="alert-history-error"]')).toHaveLength(1)
    expect(wrapper.find('[data-testid="alert-recovery-gap"]').exists()).toBe(false)
    const bar = wrapper.find('[data-testid="alert-history-error"]')
    expect(bar.text()).toContain('更早的对话未能加载')
    expect(bar.text()).toContain('网络不可达')
    // 当前 contract：load 错误条只陈述加载失败；archive-window 缺口由独立用例覆盖，不另起第二条
    // 一个动作：不再并列第二个「重新载入」
    expect(bar.findAll('button')).toHaveLength(1)
    expect(wrapper.find('[data-testid="retry-recovery-gap"]').exists()).toBe(false)
    // 消息级第三条不出现
    expect(wrapper.find('[data-testid="recovery-gap-msg-a-gap"]').exists()).toBe(false)
    // 无镜像时同样出条 —— 不得无条件声称「当前显示的是本地缓存」
    expect(wrapper.text()).not.toContain('本地缓存')
    const retry = vi.spyOn(store, 'retryLoadHistory').mockResolvedValue(undefined)
    await bar.find('[data-testid="retry-history"]').trigger('click')
    expect(retry).toHaveBeenCalledTimes(1)
    wrapper.unmount()
  })

  it('archive-window 真实缺帧（未伴随恢复错误）仍单独出中性缺口条', async () => {
    const reply = buildMessage([{ kind: 'text', seg: 0, text: '缺帧后的内容', streaming: false }])
    reply.id = 'a-gap2'
    reply.recoveryGap = true
    const wrapper = await mountPanel([reply], {
      manualRecovery: {scope: 'history', reason: 'archive-window', error: null},
      recoveryGap: { reason: 'archive-window', fromSeq: 4, toSeq: 6, at: Date.now() }
    })
    const bar = wrapper.find('[data-testid="alert-history-error"]')
    expect(bar.exists()).toBe(true)
    expect(bar.text()).toContain('部分内容缺失')
    // archive-window 是中性缺口事实，不提供人工重试
    expect(bar.findAll('button')).toHaveLength(0)
    expect(wrapper.find('[data-testid="alert-recovery-gap"]').exists()).toBe(false)
    wrapper.unmount()
  })
})

describe('批次2 · 409 回到进行中的回答', () => {
  it('store 暴露 busyRun 时通知槽出「回到进行中的回答」，点击走 reattachBusyRun', async () => {
    const store = useAiStore()
    const reattach = vi.spyOn(store, 'reattachBusyRun').mockResolvedValue(undefined)
    const wrapper = await mountPanel([buildMessage([{ kind: 'text', seg: 0, text: '上一轮', streaming: false }])], {
      notice: '这条消息没有发出去，请稍后再试。',
      noticeCode: 'ai.notice.sendFailed',
      busyRun: { runId: 'run-busy' }
    })
    const button = wrapper.find('[data-testid="return-active-run"]')
    expect(button.exists()).toBe(true)
    expect(button.text()).toContain('回到进行中的回答')
    await button.trigger('click')
    expect(reattach).toHaveBeenCalledTimes(1)
    wrapper.unmount()
  })
})

describe('批次2 · 编辑用户消息（2026-10-30 直裁：只回填、无删除提示）', () => {
  it('编辑不弹「将删除 N 条」：直接回填该条正文，后续消息一条不删', async () => {
    const user = userMessage('u-edit', '原提问')
    const a1 = buildMessage([{ kind: 'text', seg: 0, text: '回答一', streaming: false }])
    a1.id = 'a-1'
    const a2 = buildMessage([{ kind: 'text', seg: 0, text: '回答二', streaming: false }])
    a2.id = 'a-2'
    const wrapper = await mountPanel([user, a1, a2])
    const confirmSpy = vi.spyOn(window, 'confirm').mockReturnValue(false)
    await wrapper.find('[data-testid="edit-msg-u-edit"]').trigger('click')
    // 编辑不再有删除后果：不弹任何确认，正文直接回填
    expect(confirmSpy).not.toHaveBeenCalled()
    expect((wrapper.find('[data-testid="composer-input"]').element as HTMLTextAreaElement).value).toBe('原提问')
    // 后的两条消息仍在屏上（编辑是纯回填，不删不截断）
    expect(wrapper.find('[data-testid="msg-bubble-a-1"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="msg-bubble-a-2"]').exists()).toBe(true)
    confirmSpy.mockRestore()
    wrapper.unmount()
  })
})

describe('批次2 · 继续（唯一恢复入口；普通 regenerate 本批不做）', () => {
  it('有产出且失败 ⇒ 只出「继续」，不出 regenerate', async () => {
    const user = userMessage('u-1', '提问')
    const reply = buildMessage([{ kind: 'text', seg: 0, text: '部分回答', streaming: false }])
    reply.id = 'a-1'
    reply.runId = 'run-a1'
    const wrapper = await mountPanel([user, reply], { lastRoundOutcome: 'interrupted' })
    expect(wrapper.findAll('[data-testid="continue-round"]')).toHaveLength(1)
    expect(wrapper.find('[data-testid="regenerate-msg-a-1"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('零产出失败 ⇒ 同样出「继续」（统一入口，不再有「重试本轮」）', async () => {
    const user = userMessage('u-1', '提问')
    const reply = buildMessage([{ kind: 'text', seg: 0, text: '', streaming: false }])
    reply.id = 'a-1'
    reply.runId = 'run-a1'
    const wrapper = await mountPanel([user, reply], { lastRoundOutcome: 'error' })
    expect(wrapper.findAll('[data-testid="continue-round"]')).toHaveLength(1)
    expect(wrapper.find('[data-testid="regenerate-msg-a-1"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('零正文零思考但工具已结算的失败轮 ⇒ 点「继续」走正常发送（不本地截断、不重跑工具）', async () => {
    const user = userMessage('u-1', '提问')
    const reply = buildMessage([{
      kind: 'tool',
      seg: 0,
      toolCallId: 'tool-settled',
      name: 'list_tasks',
      kind2: 'BACKEND',
      status: 'succeeded',
      requiresAction: false,
      result: '[]'
    }])
    reply.id = 'a-1'
    reply.runId = 'run-a1'
    const store = useAiStore()
    const send = vi.spyOn(store, 'send').mockResolvedValue({ outcome: 'ok', userMessageId: null })
    const wrapper = await mountPanel([user, reply], { lastRoundOutcome: 'error' })
    const button = wrapper.find('[data-testid="continue-round"]')
    expect(button.exists()).toBe(true)
    await button.trigger('click')
    expect(send).toHaveBeenCalledWith('继续')
    // 旧半截与工具卡原样保留（继续 = 新开一轮，不删历史）
    expect(store.messages.some((message) => message.id === 'a-1')).toBe(true)
    wrapper.unmount()
  })

  it('普通 regenerate 入口整体隐藏，绝不本地截断后 send', async () => {
    const user = userMessage('u-1', '提问')
    const reply = buildMessage([{ kind: 'text', seg: 0, text: '旧回答', streaming: false }])
    reply.id = 'a-1'
    const store = useAiStore()
    const send = vi.spyOn(store, 'send').mockResolvedValue({ outcome: 'ok', userMessageId: null })
    const wrapper = await mountPanel([user, reply])
    expect(wrapper.find('[data-testid="regenerate-msg-a-1"]').exists()).toBe(false)
    expect(send).not.toHaveBeenCalled()
    expect(store.messages.filter((message) => message.role === 'user')).toHaveLength(1)
    expect(store.messages.some((message) => message.id === 'a-1')).toBe(true)
    wrapper.unmount()
  })

  it('刷新后（lastRoundOutcome 仍是 ok）：消息级失败事实 ⇒ 仍有且仅有一个「继续」', async () => {
    const user = userMessage('u-1', '提问')
    const reply = buildMessage([{ kind: 'text', seg: 0, text: '出错了', streaming: false }])
    reply.id = 'a-1'
    // 镜像可恢复的失败现场（/history 不带，由 carryMirrorOutcomeMarkers 补回）
    reply.errorCard = buildErrorCard('UPSTREAM_STREAM_ERROR', 'boom')
    const store = useAiStore()
    const send = vi.spyOn(store, 'send').mockResolvedValue({ outcome: 'ok', userMessageId: null })
    const wrapper = await mountPanel([user, reply], { lastRoundOutcome: 'ok' })
    expect(wrapper.findAll('[data-testid="continue-round"]')).toHaveLength(1)
    await wrapper.find('[data-testid="continue-round"]').trigger('click')
    expect(send).toHaveBeenCalledWith('继续')
    wrapper.unmount()
  })

  it('刷新后：断流消息级事实 ⇒ 仍有且仅有一个「继续」', async () => {
    const user = userMessage('u-1', '提问')
    const reply = buildMessage([{ kind: 'text', seg: 0, text: '半截回答', streaming: false }])
    reply.id = 'a-1'
    reply.interrupted = true
    const wrapper = await mountPanel([user, reply], { lastRoundOutcome: 'ok' })
    expect(wrapper.findAll('[data-testid="continue-round"]')).toHaveLength(1)
    wrapper.unmount()
  })

  it('刷新后：配额错误卡的「继续」是唯一入口（元信息行不重复）', async () => {
    const user = userMessage('u-1', '提问')
    const reply = buildMessage([{ kind: 'text', seg: 0, text: '', streaming: false }])
    reply.id = 'a-1'
    reply.errorCard = buildErrorCard('429', '配额用尽')
    const store = useAiStore()
    const send = vi.spyOn(store, 'send').mockResolvedValue({ outcome: 'ok', userMessageId: null })
    const wrapper = await mountPanel([user, reply], { lastRoundOutcome: 'ok' })
    expect(wrapper.find('[data-testid="continue-round"]').exists()).toBe(false)
    const action = wrapper.find('[data-testid="error-card-action-a-1"]')
    expect(action.exists()).toBe(true)
    await action.trigger('click')
    expect(send).toHaveBeenCalledWith('继续')
    wrapper.unmount()
  })
})

describe('批次2 · recoveryGap 的中性呈现', () => {
  it('recoveryGap 渲染中性「不可完整恢复」提示，不是错误卡', async () => {
    const reply = buildMessage([{ kind: 'text', seg: 0, text: '缓存内容', streaming: false }])
    reply.id = 'a-gap'
    reply.recoveryGap = true
    const wrapper = await mountPanel([reply], {
      manualRecovery: {scope: 'history', reason: 'archive-window', error: null},
      recoveryGap: { reason: 'history-unavailable', fromSeq: null, toSeq: null, at: Date.now() }
    })
    const bar = wrapper.find('[data-testid="alert-history-error"]')
    expect(bar.exists()).toBe(true)
    expect(bar.text()).toContain('部分内容缺失')
    // 同一事实只留一个提示面：全局条已在说这件事，消息级不再重复
    expect(wrapper.find('[data-testid="recovery-gap-msg-a-gap"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="error-card-a-gap"]').exists()).toBe(false)
    wrapper.unmount()
  })
})

describe('批次2 · 错误卡两层文案', () => {
  it('创建澄清失败在面板实际显示可行动说明，而不是空回复旧文案', async () => {
    const reply = buildMessage([{ kind: 'text', seg: 0, text: '', streaming: false }])
    reply.id = 'a-clarify'
    reply.errorCard = buildErrorCard(
      'CREATE_ENTRY_CLARIFICATION_REQUIRED',
      '未能确定配置项或筛选条件，请补充后再试。'
    )
    const wrapper = await mountPanel([reply])
    const card = wrapper.get('[data-testid="error-card-a-clarify"]')
    expect(card.text()).toContain('未能确定配置项或筛选条件。')
    expect(card.text()).not.toContain('请补充后再试。')
    expect(card.text()).not.toContain('本轮没有返回内容')
    expect(card.text()).not.toContain('模型没有返回任何内容')
  })

  it('首屏是用户向摘要，机器码与后端原文收进诊断详情', async () => {
    const reply = buildMessage([{ kind: 'text', seg: 0, text: '半截', streaming: false }])
    reply.id = 'a-err'
    reply.errorCard = buildErrorCard('UPSTREAM_STREAM_INCOMPLETE_AFTER_TOOL_SIDE_EFFECT', '上游流提前结束')
    const wrapper = await mountPanel([reply])
    const card = wrapper.find('[data-testid="error-card-a-err"]')
    expect(card.exists()).toBe(true)
    expect(card.find('[data-testid="error-card-summary-a-err"]').text()).toContain('工具')
    // 诊断隐私面不得上屏（560fbea0 起退场）
    expect(card.find('[data-testid="error-card-diagnostic-a-err"]').exists()).toBe(false)
    expect(card.find('[data-testid="error-card-code-a-err"]').exists()).toBe(false)
    expect(card.find('[data-testid="error-card-detail-a-err"]').exists()).toBe(false)
    expect(card.text()).not.toContain('UPSTREAM_STREAM_INCOMPLETE_AFTER_TOOL_SIDE_EFFECT')
    expect(card.text()).not.toContain('上游流提前结束')
    // 数据层逐字保留（排障/审计载荷不丢）
    expect(reply.errorCard?.code).toBe('UPSTREAM_STREAM_INCOMPLETE_AFTER_TOOL_SIDE_EFFECT')
    expect(reply.errorCard?.detail).toBe('上游流提前结束')
    wrapper.unmount()
  })
})

describe('批次2 · 续跑成功（#5）', () => {
  it('非取消 done 复位轮次结局：完成回答上不再出「继续」', async () => {
    const user = userMessage('u-1', '提问')
    const reply = buildMessage([{ kind: 'text', seg: 0, text: '断流前的半截', streaming: true }], null, true)
    reply.id = 'a-1'
    reply.runId = 'run-a'
    reply.interrupted = true
    const store = useAiStore()
    store.messages = [user, reply]
    store.historyLoaded = true
    store.loading = true
    store.activeRunId = 'run-a'
    store.lastRoundOutcome = 'interrupted'

    // 续跑拿到非取消 done：轮次结局复位、断流事实清除
    store.handleFrame({ type: 'done', runId: 'run-a', seq: '9' } as never)

    expect(store.lastRoundOutcome).toBe('ok')
    expect(reply.interrupted).toBeUndefined()
    expect(reply.done).toBe(true)

    const wrapper = await mountPanel([user, reply], { lastRoundOutcome: 'ok' })
    expect(wrapper.find('[data-testid="continue-round"]').exists()).toBe(false)
    wrapper.unmount()
  })
})

describe('批次2 · 失败判据的终态守卫（#6）', () => {
  it('未收尾的断流事实（done=false / streaming=true）不出「继续」', async () => {
    const user = userMessage('u-1', '提问')
    const reply = buildMessage([{ kind: 'text', seg: 0, text: '续跑中', streaming: true }], null, true)
    reply.id = 'a-1'
    reply.runId = 'run-a'
    reply.interrupted = true
    const wrapper = await mountPanel([user, reply], { lastRoundOutcome: 'interrupted' })

    expect(wrapper.find('[data-testid="continue-round"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="error-card-action-a-1"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('未收尾时配额卡的「继续」动作同样不露出（错误卡动作不在 invisible 组内）', async () => {
    const reply = buildMessage([{ kind: 'text', seg: 0, text: '', streaming: true }], null, true)
    reply.id = 'a-1'
    reply.runId = 'run-a'
    reply.errorCard = buildErrorCard('429', '配额用尽')
    const wrapper = await mountPanel([userMessage('u-1', '提问'), reply], { lastRoundOutcome: 'error' })

    expect(wrapper.find('[data-testid="error-card-action-a-1"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="continue-round"]').exists()).toBe(false)
    wrapper.unmount()
  })
})

describe('批次2 · 历史已完成时镜像断流标记不得搬运（#1 反向）', () => {
  it('镜像 interrupted+inFlight，历史以该轮完整回答结尾 ⇒ 完成回答无 interrupted、0 个「继续」', async () => {
    const sessionId = 'sess-done-carry'
    sessionStorage.setItem(mirrorStorageKey(sessionId), JSON.stringify({
      v: 2,
      savedAt: Date.now(),
      inFlight: true,
      lastRunId: 'run-done',
      messages: [
        {
          id: 'u-m',
          role: 'user',
          content: '问一句',
          parts: [{ kind: 'text', seg: 0, text: '问一句', streaming: false }],
          reasoning: '',
          toolRuns: [],
          pendingCall: null
        },
        {
          id: 'a-m',
          role: 'assistant',
          content: '断网时的半截',
          runId: 'run-done',
          interrupted: true,
          parts: [{ kind: 'text', seg: 0, text: '断网时的半截', streaming: false }],
          reasoning: '',
          toolRuns: [],
          pendingCall: null
        }
      ]
    }))
    api.history.mockResolvedValue({
      sessionId,
      count: 2,
      total: 2,
      messages: [
        { type: 'USER', text: '问一句' },
        { type: 'ASSISTANT', text: '后端已完成的完整回答', runId: 'run-done' }
      ]
    })
    api.runsCurrent.mockResolvedValue({ found: false })

    const store = useAiStore()
    store.sessionId = sessionId
    await store.loadHistory()
    await store.restoreSnapshotGuarded()

    expect(store.messages).toHaveLength(2)
    const last = store.messages[1]
    expect(last).toMatchObject({ role: 'assistant', content: '后端已完成的完整回答' })
    expect(last?.interrupted).toBeUndefined()

    const wrapper = await mountPanel(store.messages, { lastRoundOutcome: store.lastRoundOutcome })
    expect(wrapper.findAll('[data-testid="continue-round"]')).toHaveLength(0)
    wrapper.unmount()
  })
})

describe('批次2 · 断流后刷新（#1 端到端）', () => {
  it('send 断流 ⇒ 镜像 inFlight 保留半截；刷新后人工恢复面接管，不出逐条「继续」', async () => {
    const sessionId = 'sess-int-e2e'
    const store = useAiStore()
    store.sessionId = sessionId
    store.historyLoaded = true
    api.chat.mockImplementation((
      _req: unknown,
      handlers: {
        onFrame?: (frame: { type: string; runId: string; seq: string; sessionId?: string; text?: string }) => void
        onClose?: (info: { terminal: boolean; reason?: string }) => void
      }
    ) => {
      handlers.onFrame?.({ type: 'start', runId: 'run-int-e2e', sessionId, seq: '1' })
      handlers.onFrame?.({ type: 'delta', runId: 'run-int-e2e', seq: '2', text: '半截回答' })
      handlers.onClose?.({ terminal: false, reason: '断流' })
      return Promise.resolve({ terminal: false, reason: '断流' })
    })

    const result = await store.send('问一句')
    expect(result.outcome).toBe('interrupted')
    store.writeMirrorNow()

    const raw = JSON.parse(sessionStorage.getItem(mirrorStorageKey(sessionId)) ?? '{}') as {
      inFlight?: boolean
      messages?: Array<{ role: string; content: string; interrupted?: boolean }>
    }
    expect(raw.inFlight).toBe(true)
    expect(raw.messages?.at(-1)).toMatchObject({ role: 'assistant', content: '半截回答', interrupted: true })

    // 刷新：历史里本轮只有 USER（断流轮没有 assistant 终态条目）
    api.history.mockResolvedValue({
      sessionId,
      count: 1,
      total: 1,
      messages: [{ type: 'USER', text: '问一句' }]
    })
    api.runsCurrent.mockResolvedValue({ found: false })
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(new Response('{}', { status: 404 })))

    setActivePinia(createPinia())
    const reloaded = useAiStore()
    reloaded.sessionId = sessionId
    await reloaded.loadHistory()
    await reloaded.restoreSnapshotGuarded()

    const tail = reloaded.messages[reloaded.messages.length - 1]
    expect(tail).toMatchObject({ role: 'assistant', content: '半截回答', done: true })
    expect(tail?.interrupted).toBe(true)

    const retry = vi.spyOn(reloaded, 'retryRestoreSnapshot').mockResolvedValue(undefined)
    const { default: AiPanel } = await import('@/components/AiPanel/AiPanel.vue')
    const wrapper = mount(AiPanel, { global: { stubs } })
    await wrapper.vm.$nextTick()
    expect(wrapper.findAll('[data-testid="continue-round"]')).toHaveLength(0)
    const banner = wrapper.find('[data-testid="alert-history-error"]')
    expect(banner.exists()).toBe(true)
    expect(banner.text()).toContain('对话未能继续')
    expect(banner.text()).toContain('连接中断，结果可能不完整。已生成的内容保留。')
    const retryButton = banner.find('[data-testid="retry-history"]')
    expect(retryButton.exists()).toBe(true)
    await retryButton.trigger('click')
    expect(retry).toHaveBeenCalledTimes(1)
    wrapper.unmount()
    vi.unstubAllGlobals()
  })
})
