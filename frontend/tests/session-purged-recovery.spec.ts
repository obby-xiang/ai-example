/**
 * `/chat` 410 `SESSION_PURGED` 的本地只读收口（服务端已销毁该会话，前端不得自动复用或新建会话）。
 *
 * <p>口径：
 * <ul>
 * <li>进入统一 `applySessionExpiry('purged')`：不换 sessionId、不清旧历史、不删镜像/草稿、
 *   不再创建会话、不自动重发；</li>
 * <li>旧内容只读保留，后续 `chat`/`confirm`/`frontend-tool-result` 等操作零请求；</li>
 * <li>提示走 locale（`ai.notice.sessionPurged`），不回显后端中文原文；</li>
 * <li>只有用户主动「新建对话」（`resetSession()`）才走正常创建流程并换新 sessionId；</li>
 * <li>不清别的会话/业务键（禁止 `storage.clear()`）：草稿、`cm.locale`、`ai-panel-expanded` 都保留。</li>
 * </ul>
 *
 * <p>`resumeSnapshotStream`（`GET /api/ai/events/{runId}`）**不加**同口径：已核后端
 * `AiController` 的会话销毁守卫只装在 `/chat` 开新轮之前，reattach/事件流不查 purge guard，
 * 该路径不会收到 410 `SESSION_PURGED`（凭空加分支只会掩盖真实契约）。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { ApiError } from '@/api/http'
import { ErrorCode } from '@/types/api'
import type { ChatMessage } from '@/types/ai'
import { applyLocale } from '@/locales'
import { useAiStore } from '@/stores/ai'
import { formDraftStorageKey, mirrorStorageKey, sessionIdStorageKey } from '@/utils/ai-identity'
import { installIdentityFixture } from './ai-identity-fixture'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  reattachRun: vi.fn(),
  chat: vi.fn(),
  createSession: vi.fn(),
  cancel: vi.fn(),
  deleteHistory: vi.fn(),
  frontendToolResult: vi.fn(),
  confirm: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))

vi.mock('@/router', () => ({
  default: { push: async () => undefined },
  ROUTE_NAMES: new Proxy({}, { get: (_target, key) => String(key) })
}))

/** 旧会话号：会话号契约是十进制长整（`normalizeSessionId` 只收正整数），故用数字串。 */
const OLD_SESSION = '4101'
const NEW_SESSION = '4202'
const DRAFT_CALL_ID = 'call-9'
const BUSINESS_KEY = 'import-wizard-draft'
const LOCALE_KEY = 'cm.locale'
const EXPANDED_KEY = 'ai-panel-expanded'
const PURGED_NOTICE_ZH = '本次对话已失效，旧内容仅本机可见；发送已暂停。可新建对话，输入草稿会保留。'

function purged(): ApiError {
  return new ApiError('该会话已被销毁，请新建对话（使用新的 sessionId）后重试', 410, ErrorCode.SESSION_PURGED, {
    code: ErrorCode.SESSION_PURGED,
    message: '该会话已被销毁，请新建对话（使用新的 sessionId）后重试',
    sessionId: OLD_SESSION,
    action: 'NEW_SESSION'
  })
}

function historyMessage(): ChatMessage {
  return {
    id: 'a-history',
    role: 'assistant',
    content: '旧历史正文',
    parts: [{ kind: 'text', seg: 0, text: '旧历史正文', streaming: false }],
    reasoning: '',
    toolRuns: [],
    pendingCall: null,
    streaming: false,
    done: true
  } as ChatMessage
}

/** 旧会话的页签现场：会话 id + 镜像 + 只读历史 + 与 AI 无关的业务键 / 展示偏好。 */
function seedPurgedTab(): ReturnType<typeof useAiStore> {
  sessionStorage.setItem(sessionIdStorageKey(), OLD_SESSION)
  sessionStorage.setItem(mirrorStorageKey(OLD_SESSION), JSON.stringify({ v: 2, savedAt: 1, messages: [] }))
  sessionStorage.setItem(formDraftStorageKey(DRAFT_CALL_ID), '{"region":"HB"}')
  sessionStorage.setItem(BUSINESS_KEY, 'keep-business')
  sessionStorage.setItem(LOCALE_KEY, 'zh-CN')
  sessionStorage.setItem(EXPANDED_KEY, '1')
  const store = useAiStore()
  store.historyLoaded = true
  store.messages = [historyMessage()]
  return store
}

/**
 * 有界条件等待（只推进微任务）。
 *
 * <p>3d801ff1 起 `send()` 取号前先 `await ensureSession()`（已有 sessionId 也先等页签归属判定），
 * `/chat` 不再落在 `send()` 的第一个微任务里 —— 要等"请求真的发出去"，不能只等一个 `Promise.resolve()`。
 */
async function until(condition: () => boolean, label: string): Promise<void> {
  for (let tick = 0; tick < 500; tick += 1) {
    if (condition()) {
      return
    }
    await Promise.resolve()
  }
  throw new Error(`等待超时：${label}`)
}

beforeEach(() => {
  sessionStorage.clear()
  localStorage.clear()
  setActivePinia(createPinia())
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.history.mockResolvedValue({ sessionId: OLD_SESSION, count: 0, messages: [] })
  api.createSession.mockResolvedValue(NEW_SESSION)
  api.deleteHistory.mockResolvedValue({})
  api.cancel.mockResolvedValue({})
  installIdentityFixture()
})

afterEach(() => {
  applyLocale('zh-CN')
})

describe('410 SESSION_PURGED ⇒ 本地只读收口（不自动换会话、不自动重发）', () => {
  it('同一 sessionId、旧历史与草稿/镜像保留、不自动创建会话、提示走 locale', async () => {
    const store = seedPurgedTab()
    expect(store.sessionId).toBe(OLD_SESSION)
    api.chat.mockRejectedValueOnce(purged())

    const result = await store.send('帮我导一张表')

    // 这次发送按失败收口（面板据此把原稿留在输入框，且不会自动重试）
    expect(result.outcome).toBe('error')
    // 不换号：内存与 sessionStorage 指针都保持旧会话
    expect(store.sessionId).toBe(OLD_SESSION)
    expect(sessionStorage.getItem(sessionIdStorageKey())).toBe(OLD_SESSION)
    expect(store.sessionExpiryState).toBe('purged')
    // 不自动创建新会话、不自动重发
    expect(api.createSession).not.toHaveBeenCalled()
    expect(api.deleteHistory).not.toHaveBeenCalled()
    expect(api.chat).toHaveBeenCalledTimes(1)
    expect(api.chat.mock.calls[0]![0]).toMatchObject({ sessionId: OLD_SESSION })
    // 运行时状态收口为只读终态
    expect(store.loading).toBe(false)
    expect(store.suspended).toBe(false)
    expect(store.activeRunId).toBeNull()
    expect(store.canSend).toBe(false)
    // 旧历史正文仍只读保留，本次用户输入与本轮助手消息不丢
    expect(store.messages.some((message) => message.content.includes('旧历史正文'))).toBe(true)
    expect(store.messages.some((message) => message.role === 'user' && message.content === '帮我导一张表')).toBe(true)
    // 旧会话镜像仍在（刷新后旧内容仍可见），草稿与业务键原样保留
    expect(sessionStorage.getItem(mirrorStorageKey(OLD_SESSION))).not.toBeNull()
    expect(sessionStorage.getItem(formDraftStorageKey(DRAFT_CALL_ID))).toBe('{"region":"HB"}')
    // 通知：本地模板 + 中文译文（不回显后端中文原文）
    expect(store.noticeCode).toBe('ai.notice.sessionPurged')
    expect(store.notice).toBe(PURGED_NOTICE_ZH)
  })

  it('不清别的会话/业务键：草稿、业务键、locale、展开态全部原样保留', async () => {
    const store = seedPurgedTab()
    api.chat.mockRejectedValueOnce(purged())

    await store.send('再试一次')

    expect(sessionStorage.getItem(formDraftStorageKey(DRAFT_CALL_ID))).toBe('{"region":"HB"}')
    expect(sessionStorage.getItem(BUSINESS_KEY)).toBe('keep-business')
    expect(sessionStorage.getItem(LOCALE_KEY)).toBe('zh-CN')
    expect(sessionStorage.getItem(EXPANDED_KEY)).toBe('1')
  })

  it('清除后再次发送/确认/提交零请求且不自动创建会话', async () => {
    const store = seedPurgedTab()
    api.chat.mockRejectedValueOnce(purged())
    await store.send('第一条')
    for (const fn of [api.chat, api.confirm, api.frontendToolResult, api.createSession, api.deleteHistory]) {
      fn.mockClear()
    }

    const second = await store.send('第二条')
    expect(second.outcome).toBe('not-sent')
    await store.confirm(true, undefined, 'call-1')
    await store.submitGenerativeForm({ region: 'HB' })
    await store.submitFrontendToolResult('call-1', '{}')
    await store.cancelGenerativeForm()
    await store.cancelQueuedForm('call-1')
    await store.stop()
    await flushPromises()

    expect(store.sessionId).toBe(OLD_SESSION)
    expect(api.chat).not.toHaveBeenCalled()
    expect(api.confirm).not.toHaveBeenCalled()
    expect(api.frontendToolResult).not.toHaveBeenCalled()
    expect(api.createSession).not.toHaveBeenCalled()
    expect(api.deleteHistory).not.toHaveBeenCalled()
  })

  it('用户主动新建对话才走正常创建流程：换新 sessionId、清旧历史并销毁旧会话', async () => {
    const store = seedPurgedTab()
    api.chat.mockRejectedValueOnce(purged())
    await store.send('第一条')
    expect(store.messages.some((message) => message.content.includes('旧历史正文'))).toBe(true)

    await store.resetSession()
    await flushPromises()

    expect(api.createSession).toHaveBeenCalledTimes(1)
    expect(store.sessionId).toBe(NEW_SESSION)
    expect(sessionStorage.getItem(sessionIdStorageKey())).toBe(NEW_SESSION)
    expect(store.messages).toHaveLength(0)
    expect(store.sessionExpiryState).not.toBe('purged')
    expect(api.deleteHistory).toHaveBeenCalledTimes(1)
    expect(api.deleteHistory.mock.calls[0]![0]).toBe(OLD_SESSION)
  })

  it('英文界面提示走英文模板（不出现中文）', async () => {
    applyLocale('en-US')
    const store = seedPurgedTab()
    api.chat.mockRejectedValueOnce(purged())

    await store.send('export a sheet')

    expect(store.noticeCode).toBe('ai.notice.sessionPurged')
    expect(store.notice).not.toMatch(/[\u4e00-\u9fff]/)
    expect(store.notice).toContain('Start a new conversation')
  })

  it('失败时本轮身份已被换掉（用户期间已新建对话）⇒ 不二次换会话、不覆盖提示', async () => {
    const store = seedPurgedTab()
    let reject: ((error: unknown) => void) | null = null
    api.chat.mockImplementation(() => new Promise((_resolve, fail) => {
      reject = fail
    }))

    const sending = store.send('慢请求')
    await until(() => reject !== null, 'send() 没有走到 aiApi.chat')
    // 期间用户点了「新建对话」：本轮已不是当前轮
    const adopted = store.adoptFreshSession()
    reject!(purged())
    const result = await sending

    expect(store.sessionId).toBe(adopted)
    expect(result.outcome).toBe('interrupted')
    expect(store.noticeCode).toBeNull()
  })
})
