/**
 * 2026-10-30 复审 I-①：卡面用户文案的结构化插值真的生效 —— `userTextArgs.taskId` / `target.taskId`
 * 驱动 `CREATE_TASK_TURN_LIMIT_WITH_ID`，并且**不再**从中文回执里正则反解任务号。
 *
 * <p>为什么这条要单独锁：两个来源（段上 `userTextArgs`、帧级 `target` 落段）任何一条断了，
 * 卡面就会静默退回"无 id"的通用档；而回到旧实现时，号是从「本轮已创建任务 #N」里抠出来的 ——
 * 于是"回执文本里的号"会冒充"结构化任务号"（本用例把两者刻意写成不同的数字来钉这一点）。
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
  getContext: vi.fn(),
  runsCurrent: vi.fn(),
  frontendToolResult: vi.fn(),
  reattachRun: vi.fn(),
  chat: vi.fn(),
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
  api.getContext.mockResolvedValue({ source: 'none' })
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

describe('2026-10-30 复审 I-①：结构化 taskId 驱动 WITH_ID 文案', { timeout: 20_000 }, () => {
  it('userTextArgs.taskId 与 target.taskId 各自驱动 WITH_ID；回执里的数字不冒充任务号', async () => {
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

    const outputs = wrapper.findAll('[data-testid="tool-output-text"]')
    expect(outputs).toHaveLength(2)

    // ① `userTextArgs.taskId` 生效（WITH_ID 词条带 #12），回执里的 #99 不得冒充
    expect(outputs[0]?.text()).toContain('#12')
    expect(outputs[0]?.text()).not.toContain('#99')

    // ② `target.taskId` 生效（帧目标落段后的兜底通道），回执里的 #98 不得冒充
    expect(outputs[1]?.text()).toContain('#13')
    expect(outputs[1]?.text()).not.toContain('#98')
  })

  it('19 位 taskId 字符串完整插值，非法 taskId 不产生伪编号', async () => {
    const { default: AiPanel } = await import('@/components/AiPanel/AiPanel.vue')
    const wrapper = mount(AiPanel, { global: { stubs } })
    await wrapper.vm.$nextTick()
    await flushPromises()
    const store = useAiStore()
    const longTaskId = '1234567890123456789'

    const success = createTaskLimitMessage('m-long-success', '回执 #99', { target: { taskId: longTaskId } })
    const createOnly = createTaskLimitMessage('m-long-create-only', '回执 #98', {
      userTextArgs: { taskId: longTaskId }
    })
    const turnLimitLong = createTaskLimitMessage('m-long-turn-limit', '回执 #97', {
      userTextArgs: { taskId: longTaskId }
    })
    const turnLimitSmall = createTaskLimitMessage('m-small-turn-limit', '回执 #96', {
      userTextArgs: { taskId: 12 }
    })
    const invalid = createTaskLimitMessage('m-invalid', '回执 #95', { userTextArgs: { taskId: '0012' } })
    const cases: Array<[ChatMessage, 'CREATE_TASK_SUCCESS' | 'CREATE_TASK_CREATE_ONLY' | 'CREATE_TASK_TURN_LIMIT']> = [
      [success, 'CREATE_TASK_SUCCESS'],
      [createOnly, 'CREATE_TASK_CREATE_ONLY'],
      [turnLimitLong, 'CREATE_TASK_TURN_LIMIT'],
      [turnLimitSmall, 'CREATE_TASK_TURN_LIMIT'],
      [invalid, 'CREATE_TASK_TURN_LIMIT']
    ]
    for (const [message, code] of cases) {
      const part = message.parts[0] as ToolPart
      part.status = 'succeeded'
      part.userTextCode = code
    }
    store.messages = cases.map(([message]) => message)
    store.historyLoaded = true
    await wrapper.vm.$nextTick()
    await flushPromises()

    const outputs = wrapper.findAll('[data-testid="tool-output-text"]')
    expect(outputs).toHaveLength(5)
    expect(outputs[0]?.text()).toBe(`任务 #${longTaskId} 已创建`)
    expect(outputs[1]?.text()).toBe(`任务 #${longTaskId} 已创建`)
    expect(outputs[2]?.text()).toBe(`本轮已创建任务 #${longTaskId}；同一轮只允许创建一次任务，这一次没有再创建。`)
    expect(outputs[3]?.text()).toBe('本轮已创建任务 #12；同一轮只允许创建一次任务，这一次没有再创建。')
    expect(outputs[4]?.text()).toBe('同一轮只允许创建一次任务，这一次没有再创建；需要新任务请在下一轮提出。')
    expect(outputs[4]?.text()).not.toContain('#12')
    expect(outputs[4]?.text()).not.toContain('#0012')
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

    const outputs = wrapper.findAll('[data-testid="tool-output-text"]')
    expect(outputs).toHaveLength(2)
    expect(outputs[0]?.text()).toBe('Task #41 was created.')
    expect(outputs[1]?.text()).toBe(
      'Task #43 was created.'
    )
  })
})
