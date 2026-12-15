/**
 * 2026-10-30 复审 I-① → 2026-12-11 skipped 隐藏契约：`create_task` 单轮上限的卡 **默认不上屏**。
 *
 * <p>真实 `status='skipped'` 的工具段（无 decision、无 requiresAction）由 `shouldShowToolPart` 隐藏，
 * 卡体输出区与任务号一律不渲染；同时**结构化事实必须保留**——`userTextCode`、`resultText`、
 * `userTextArgs.taskId` 与帧级 `target.taskId` 各自独立存在（面板隐藏 ≠ 结果丢失），
 * 且任务号只能来自这两个结构化来源，不得从中文回执里正则反解。
 *
 * <p>旧「WITH_ID 文案驱动」断言与 `ai.panel.toolResult.CREATE_TASK_TURN_LIMIT(_WITH_ID)` 双语文案键
 * 已随死分支删除（该文案只服务这张永不可见的卡）；可见性正控由本文件第二条
 * （`CREATE_TASK_SUCCESS` / `CREATE_TASK_CREATE_ONLY` 的 succeeded 卡）承担。
 */
import { beforeAll, beforeEach, afterEach, describe, expect, it, vi } from 'vitest'
import { enableAutoUnmount, flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { useAiStore } from '@/stores/ai'
import { installIdentityFixture } from './ai-identity-fixture'
import type { ChatMessage, ToolPart } from '@/types/ai'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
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
    heldSessions: 0,
    sessionLockRenewals: 0,
    instanceId: 'i',
    checkedAt: '2026-01-01T00:00:00Z'
  })
  api.history.mockResolvedValue({ count: 0, messages: [] })
  api.runsCurrent.mockResolvedValue({ found: false, runId: null, awaitingExternal: false, pendingEntries: [] })
  api.chat.mockResolvedValue(undefined)
  installIdentityFixture()
})

afterEach(() => {
  useAiStore().adoptFreshSession()
})

enableAutoUnmount(afterEach)

/** 一张"单轮 create_task 上限"的工具卡（`userTextCode` 命中 WITH_ID 词条）。 */
function createTaskLimitMessage(
  id: string,
  receiptText: string,
  structured: { userTextArgs?: Record<string, unknown> | null; target?: Record<string, unknown> | null } = {}
): ChatMessage {
  return {
    id,
    role: 'assistant',
    content: '',
    parts: [
      {
        kind: 'tool',
        seg: 0,
        toolCallId: `call-${id}`,
        name: 'create_task',
        kind2: 'BACKEND',
        status: 'skipped',
        args: '{"type":"EXPORT","title":"t"}',
        result: receiptText,
        userTextCode: 'CREATE_TASK_TURN_LIMIT',
        requiresAction: false,
        ...structured
      }
    ],
    reasoning: '',
    toolRuns: [],
    pendingCall: null,
    streaming: false,
    done: true
  }
}

describe('skipped 默认隐藏：turn-limit 卡不上屏，结构化事实保留', { timeout: 20_000 }, () => {
  it('真实 skipped 的 turn-limit 不渲染输出/任务号/内部码；userTextArgs 与 target 的 taskId 原样保留', async () => {
    const { default: AiPanel } = await import('@/components/AiPanel/AiPanel.vue')
    const wrapper = mount(AiPanel, { global: { stubs } })
    await wrapper.vm.$nextTick()
    await flushPromises()
    const store = useAiStore()

    store.messages = [
      // ① 段上 `userTextArgs`：结构化 12，回执里却是 #99（旧实现会取 99）
      createTaskLimitMessage('m-args', '本轮已创建任务 #99，本次未创建。', { userTextArgs: { taskId: 12 } }),
      // ② 只有帧级 `target`（落段后是 part.target）：结构化 13，回执里是 #98
      createTaskLimitMessage('m-target', '本轮已创建任务 #98，本次未创建。', { target: { taskId: 13 } })
    ]
    store.historyLoaded = true
    await wrapper.vm.$nextTick()
    await flushPromises()

    // skipped 默认隐藏（无 decision / 无 requiresAction）：输出区一条都不渲染
    expect(wrapper.findAll('[data-testid="tool-output-text"]')).toHaveLength(0)
    // 默认隐藏 = 零技术噪声：不出现内部码、不出现任何任务号（含回执里的 #98/#99）
    const shown = wrapper.text()
    expect(shown).not.toContain('CREATE_TASK_TURN_LIMIT')
    expect(shown).not.toContain('#12')
    expect(shown).not.toContain('#13')
    expect(shown).not.toContain('#98')
    expect(shown).not.toContain('#99')
    // 也不得把 skipped 伪装成失败卡（不是 failed 渲染路径）
    expect(wrapper.find('[data-testid="tool-error"]').exists()).toBe(false)

    // 面板隐藏 ≠ 结果事实丢失：结构化 code/resultText/taskId 原样保留，且两个任务号互不冒充
    const parts = store.messages.map((message) => message.parts[0] as ToolPart)
    expect(parts[0]?.status).toBe('skipped')
    expect(parts[0]?.userTextCode).toBe('CREATE_TASK_TURN_LIMIT')
    expect(parts[0]?.userTextArgs).toMatchObject({ taskId: 12 })
    expect(parts[0]?.result).toBe('本轮已创建任务 #99，本次未创建。')
    expect(parts[0]?.target).toBeUndefined()
    expect(parts[1]?.status).toBe('skipped')
    expect(parts[1]?.userTextArgs).toBeUndefined()
    expect(parts[1]?.target).toMatchObject({ taskId: 13 })
    expect(parts[1]?.result).toBe('本轮已创建任务 #98，本次未创建。')
    wrapper.unmount()
  })

  it('英文创建成功与 create-only 按稳定摘要码和 target.taskId 渲染，不信回执编号', async () => {
    const { applyLocale } = await import('@/locales')
    applyLocale('en-US')
    const { default: AiPanel } = await import('@/components/AiPanel/AiPanel.vue')
    const wrapper = mount(AiPanel, { global: { stubs } })
    await wrapper.vm.$nextTick()
    await flushPromises()
    const store = useAiStore()

    store.messages = [
      createTaskLimitMessage('m-created', '已创建导出任务 #999', {
        target: { taskId: '41', openWizard: true }
      }),
      createTaskLimitMessage('m-create-only', 'Task #998 was created without opening the wizard', {
        target: { taskId: '43', openWizard: false }
      })
    ]
    ;(store.messages[0]!.parts[0]! as ToolPart).userTextCode = 'CREATE_TASK_SUCCESS'
    ;(store.messages[0]!.parts[0]! as ToolPart).status = 'succeeded'
    ;(store.messages[1]!.parts[0]! as ToolPart).userTextCode = 'CREATE_TASK_CREATE_ONLY'
    ;(store.messages[1]!.parts[0]! as ToolPart).status = 'succeeded'
    store.historyLoaded = true
    await wrapper.vm.$nextTick()
    await flushPromises()

    await vi.waitFor(() => expect(wrapper.findAll('[data-testid="tool-output-text"]')).toHaveLength(2))
    const outputs = wrapper.findAll('[data-testid="tool-output-text"]')
    expect(outputs[0]?.text()).toBe('Task #41 was created.')
    expect(outputs[1]?.text()).toBe(
      'Task #43 was created.'
    )
  })
})
