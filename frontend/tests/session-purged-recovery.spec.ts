/**
 * `/chat` 410 `SESSION_PURGED` 的**本地恢复**（服务端已销毁该会话，前端不得继续复用旧 id）。
 *
 * <p>口径：
 * <ul>
 * <li>换 id 复用 `adoptFreshSession()`（换新 sessionId + 清现场：镜像、乐观气泡、在途轮），
 *   **不再** DELETE 已销毁的会话、**不**自动重发；</li>
 * <li>本次两条乐观消息不留残影，用户输入由面板既有「失败回稿」留在输入框一处
 *   （`send()` 返回非 ok/cancelled 即可，面板据此回稿）；</li>
 * <li>提示走 locale（`ai.notice.sessionPurged`），不回显后端中文原文；</li>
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
import { applyLocale } from '@/locales'
import { AUTO_RECOVERY_DELAY_MS, AUTO_RECOVERY_MAX_ATTEMPTS, useAiStore } from '@/stores/ai'
import { formDraftStorageKey, mirrorStorageKey, sessionIdStorageKey } from '@/utils/ai-identity'
import { installIdentityFixture } from './ai-identity-fixture'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  reattachRun: vi.fn(),
  chat: vi.fn(),
  cancel: vi.fn(),
  deleteHistory: vi.fn(),
  frontendToolResult: vi.fn(),
  feedbackSubmit: vi.fn(),
  confirm: vi.fn(),
  conversationSnapshot: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))

vi.mock('@/router', () => ({
  default: { push: async () => undefined },
  ROUTE_NAMES: new Proxy({}, { get: (_target, key) => String(key) })
}))

/** 旧会话号：会话号契约是十进制长整（`normalizeSessionId` 只收正整数），故用数字串。 */
const OLD_SESSION = '4101'
const DRAFT_CALL_ID = 'call-9'
const BUSINESS_KEY = 'import-wizard-draft'
const LOCALE_KEY = 'cm.locale'
const EXPANDED_KEY = 'ai-panel-expanded'

function purged(): ApiError {
  return new ApiError('该会话已被销毁，请新建对话（使用新的 sessionId）后重试', 410, ErrorCode.SESSION_PURGED, {
    code: ErrorCode.SESSION_PURGED,
    message: '该会话已被销毁，请新建对话（使用新的 sessionId）后重试',
    sessionId: OLD_SESSION,
    action: 'NEW_SESSION'
  })
}

/** 新会话没有权威在途轮：purge 后的恢复对账可读的空现场。 */
function emptyCurrent() {
  return {
    found: false, runId: null, snapshotStatus: null, pendingEntries: [],
    unresolvedExternal: [], awaitingExternal: false
  }
}

/** 触发一次 410 purge 并等本次发送收口；此时 purged 对账已排期但未到点。 */
async function purgeOnce(store: ReturnType<typeof useAiStore>, text = '第一条'): Promise<string> {
  api.chat.mockRejectedValueOnce(purged())
  const result = await store.send(text)
  expect(result.outcome).toBe('error')
  return store.sessionId
}

/** 旧会话的页签现场：会话 id + 镜像 + 与 AI 无关的业务键 / 展示偏好。 */
function seedPurgedTab(): ReturnType<typeof useAiStore> {
  sessionStorage.setItem(sessionIdStorageKey(), OLD_SESSION)
  sessionStorage.setItem(mirrorStorageKey(OLD_SESSION), JSON.stringify({ v: 2, savedAt: 1, messages: [] }))
  sessionStorage.setItem(formDraftStorageKey(DRAFT_CALL_ID), '{"region":"HB"}')
  sessionStorage.setItem(BUSINESS_KEY, 'keep-business')
  sessionStorage.setItem(LOCALE_KEY, 'zh-CN')
  sessionStorage.setItem(EXPANDED_KEY, '1')
  return useAiStore()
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
  setActivePinia(createPinia())
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.history.mockResolvedValue({ sessionId: OLD_SESSION, count: 0, messages: [] })
  api.conversationSnapshot.mockImplementation(async (conversationId: string) => ({
    tabId: null,
    conversationId, version: 1, coveredSeq: 0, activeRunId: null, runStatus: 'IDLE',
    messages: [], pendingCards: []
  }))
  api.deleteHistory.mockResolvedValue({})
  api.cancel.mockResolvedValue({})
  installIdentityFixture()
})

afterEach(() => {
  vi.useRealTimers()
  applyLocale('zh-CN')
})

describe('410 SESSION_PURGED ⇒ 本地换会话恢复（不 DELETE、不自动重发）', () => {
  it('换新 sessionId、乐观气泡与旧镜像不残留、提示走 locale', async () => {
    const store = seedPurgedTab()
    expect(store.sessionId).toBe(OLD_SESSION)
    api.chat.mockRejectedValueOnce(purged())

    const result = await store.send('帮我导一张表')

    // 这次发送按失败收口（面板据此把原稿留在输入框，且不会自动重试）
    expect(result.outcome).toBe('error')
    // 换 id：内存与 sessionStorage 双写一致
    const nextId = store.sessionId
    expect(nextId).not.toBe(OLD_SESSION)
    expect(sessionStorage.getItem(sessionIdStorageKey())).toBe(nextId)
    // 本次两条乐观消息（用户 + 空气泡）都不残留；清场走 adoptFreshSession
    expect(store.messages).toHaveLength(0)
    expect(store.loading).toBe(false)
    expect(store.activeRunId).toBeNull()
    // 旧会话镜像被移除（下一次刷新不会再把它读回来，也不会拿旧 id 复跑）
    expect(sessionStorage.getItem(mirrorStorageKey(OLD_SESSION))).toBeNull()
    // 通知：本地模板 + 中文译文（不回显后端中文原文时也不出现"新建对话后重试"这类后端措辞差异）
    expect(store.noticeCode).toBe('ai.notice.sessionPurged')
    expect(store.notice).toBe('对话已自动更新。刚才那条消息没有发出，内容已保留在输入框，请重新发送。')
    // 不重复 DELETE 已销毁的会话，也不自动重发
    expect(api.deleteHistory).not.toHaveBeenCalled()
    expect(api.chat).toHaveBeenCalledTimes(1)
    expect(api.chat.mock.calls[0]![0]).toMatchObject({ sessionId: OLD_SESSION })
  })

  it('不清别的会话/业务键：草稿按换会话口径清孤儿，业务键/locale/展开态原样保留', async () => {
    const store = seedPurgedTab()
    api.chat.mockRejectedValueOnce(purged())

    await store.send('再试一次')

    // 批次6B（N10）：换会话按 draft 前缀 + 在场白名单清孤儿键（DRAFT_CALL_ID 不在场）
    expect(sessionStorage.getItem(formDraftStorageKey(DRAFT_CALL_ID))).toBeNull()
    expect(sessionStorage.getItem(BUSINESS_KEY)).toBe('keep-business')
    expect(sessionStorage.getItem(LOCALE_KEY)).toBe('zh-CN')
    expect(sessionStorage.getItem(EXPANDED_KEY)).toBe('1')
  })

  it('下一次发送带新 sid，不再复用旧 sessionId', async () => {
    const store = seedPurgedTab()
    // 新会话没有权威在途轮：purge 后的恢复对账需要可读的空 /runs/current，
    // 否则对账失败会发布 manualRecovery 并持续禁发（与本用例验证的“新 sid 可发送”无关）。
    api.runsCurrent.mockResolvedValue({
      found: false, runId: null, snapshotStatus: null, pendingEntries: [],
      unresolvedExternal: [], awaitingExternal: false
    })
    api.chat.mockRejectedValueOnce(purged())
    await store.send('第一条')
    const nextId = store.sessionId

    // purge 后的对账排期 400ms；等恢复完成、业务写门禁解除后再发第二条（不固定 sleep）。
    await vi.waitFor(() => expect(store.restoringRecovery).toBe(false))
    expect(store.manualRecovery).toBeNull()
    expect(store.businessWriteBlocked).toBe(false)

    api.chat.mockResolvedValueOnce(undefined)
    const second = await store.send('第二条')
    expect(second.outcome).toBe('ok')

    const calls = api.chat.mock.calls
    expect(calls).toHaveLength(2)
    expect(calls[1]![0]).toMatchObject({ sessionId: nextId, message: '第二条' })
    expect(calls[1]![0].sessionId).not.toBe(OLD_SESSION)
  })

  it('英文界面提示走英文模板（不出现中文）', async () => {
    applyLocale('en-US')
    const store = seedPurgedTab()
    api.chat.mockRejectedValueOnce(purged())

    await store.send('export a sheet')

    expect(store.noticeCode).toBe('ai.notice.sessionPurged')
    expect(store.notice).not.toMatch(/[\u4e00-\u9fff]/)
    expect(store.notice).toContain('updated automatically')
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

/**
 * purge 提示后**即时人工重发**（C6 后续窄批）：
 * 仅“已排期未执行”的 purged 对账可被本次人工发送作废；attempt 在途不放行但可见反馈；
 * 其他恢复/manualRecovery/loading 保持禁发；不排队、不自动重放、不新增发送链。
 */
describe('purge 提示后即时人工重发', () => {
  it('<400ms 首次重发成功，旧 purged attempt 不运行', async () => {
    vi.useFakeTimers()
    const store = seedPurgedTab()
    api.runsCurrent.mockResolvedValue(emptyCurrent())
    const nextId = await purgeOnce(store, '旧句')
    const historyBefore = api.conversationSnapshot.mock.calls.length

    api.chat.mockResolvedValueOnce(undefined)
    const second = await store.send('新句')
    await vi.advanceTimersByTimeAsync(0)

    expect(second.outcome).toBe('ok')
    expect(store.restoringRecovery).toBe(false)
    const calls = api.chat.mock.calls
    expect(calls).toHaveLength(2)
    expect(calls[1]![0]).toMatchObject({ sessionId: nextId, message: '新句' })
    expect(calls[1]![0].sessionId).not.toBe(OLD_SESSION)
    expect(store.messages.filter((message) => message.role === 'user').map((message) => message.content))
      .toEqual(['新句'])

    // 作废后的旧 purged attempt 不得在 400ms 到点后运行
    await vi.advanceTimersByTimeAsync(AUTO_RECOVERY_DELAY_MS + 50)
    expect(api.conversationSnapshot.mock.calls.length).toBe(historyBefore)
    expect(store.messages.filter((message) => message.role === 'user').map((message) => message.content))
      .toEqual(['新句'])
  })

  it('同 tick 双发：A 挂起 ensureSession 时 B 立即 not-sent，A 完成后 C 正常发送', async () => {
    vi.useFakeTimers()
    const store = seedPurgedTab()
    api.runsCurrent.mockResolvedValue(emptyCurrent())
    const nextId = await purgeOnce(store, '旧句')

    let releaseEnsure: ((sessionId: string) => void) | null = null
    const ensureSpy = vi.spyOn(store, 'ensureSession').mockImplementation(() => new Promise((resolve) => {
      releaseEnsure = resolve
    }))
    api.chat.mockResolvedValue(undefined)

    const first = store.send('A')
    await until(() => ensureSpy.mock.calls.length === 1, 'A 未进入 ensureSession')

    // A 仍挂在 ensureSession 的 await 上：B 必须在进入 ensureSession 前被 claim 拒绝
    const secondResult = await store.send('B')
    expect(secondResult.outcome).toBe('not-sent')
    expect(ensureSpy).toHaveBeenCalledTimes(1)
    expect(api.chat).toHaveBeenCalledTimes(1) // 仅原 410
    expect(store.messages.some((message) => message.content === 'B')).toBe(false)

    releaseEnsure!(nextId)
    const firstResult = await first
    await vi.advanceTimersByTimeAsync(0)
    expect(firstResult.outcome).toBe('ok')
    expect(api.chat).toHaveBeenCalledTimes(2)
    expect(api.chat.mock.calls[1]![0]).toMatchObject({ sessionId: nextId, message: 'A' })
    expect(store.messages.filter((message) => message.role === 'user').map((message) => message.content))
      .toEqual(['A'])

    // A 完成后 claim 必须已释放：普通发送 C 成功且只新增一次 /chat
    ensureSpy.mockRestore()
    const historyBefore = api.conversationSnapshot.mock.calls.length
    const third = await store.send('C')
    expect(third.outcome).toBe('ok')
    expect(api.chat).toHaveBeenCalledTimes(3)
    expect(api.chat.mock.calls[2]![0]).toMatchObject({ sessionId: nextId, message: 'C' })
    await vi.advanceTimersByTimeAsync(AUTO_RECOVERY_DELAY_MS + 50)
    expect(api.conversationSnapshot.mock.calls.length).toBe(historyBefore)
  })

  it('history 等其他恢复 operation 在场：仍 not-sent 且不取消 purged', async () => {
    vi.useFakeTimers()
    const store = seedPurgedTab()
    api.runsCurrent.mockResolvedValue(emptyCurrent())
    await purgeOnce(store, '旧句')
    expect(store.canStartAutoRecovery('history', async () => true)).toBe(true)

    const beforeChat = api.chat.mock.calls.length
    const second = await store.send('新句')

    expect(second.outcome).toBe('not-sent')
    expect(api.chat).toHaveBeenCalledTimes(beforeChat)
    expect(store.noticeCode).toBe('ai.notice.sessionPurged')
    expect(store.restoringRecovery).toBe(true)
    // purged operation 未被取消：同类再排仍被既有 operation 拦住
    expect(store.canStartAutoRecovery('purged', async () => true)).toBe(false)
  })

  it('attempt 在途：not-sent + 双语可见反馈；完成后提示清除、重发 ok', async () => {
    vi.useFakeTimers()
    const store = seedPurgedTab()
    api.runsCurrent.mockResolvedValue(emptyCurrent())
    await purgeOnce(store, '旧句')

    let releaseHistory: ((value: unknown) => void) | null = null
    api.conversationSnapshot.mockImplementation(() => new Promise((resolve) => {
      releaseHistory = resolve
    }))
    await vi.advanceTimersByTimeAsync(AUTO_RECOVERY_DELAY_MS)

    const blocked = await store.send('新句')
    expect(blocked.outcome).toBe('not-sent')
    expect(store.noticeCode).toBe('ai.notice.purgeRecoveryRunning')
    expect(api.chat).toHaveBeenCalledTimes(1)
    expect(store.restoringRecovery).toBe(true)

    releaseHistory!({ tabId: null, conversationId: store.sessionId, version: 1, coveredSeq: 0, activeRunId: null, runStatus: 'IDLE', messages: [], pendingCards: [] })
    await flushPromises()
    await vi.advanceTimersByTimeAsync(0)
    expect(store.noticeCode).toBeNull()
    expect(store.restoringRecovery).toBe(false)

    api.chat.mockResolvedValueOnce(undefined)
    const ok = await store.send('再发')
    expect(ok.outcome).toBe('ok')
    expect(api.chat).toHaveBeenCalledTimes(2)
    expect(api.chat.mock.calls[1]![0]).toMatchObject({ sessionId: store.sessionId, message: '再发' })
  })

  it('换会话后旧 purged 不复活：只使用当前 sid，旧 attempt 不运行', async () => {
    vi.useFakeTimers()
    const store = seedPurgedTab()
    api.runsCurrent.mockResolvedValue(emptyCurrent())
    const staleSession = await purgeOnce(store, '旧句')
    const historyBefore = api.conversationSnapshot.mock.calls.length

    store.adoptFreshSession()
    api.chat.mockResolvedValueOnce(undefined)
    const second = await store.send('新会话')
    await vi.advanceTimersByTimeAsync(0)

    expect(second.outcome).toBe('ok')
    const currentSession = store.sessionId
    expect(currentSession).not.toBe(staleSession)
    expect(api.chat.mock.calls[1]![0]).toMatchObject({ sessionId: currentSession, message: '新会话' })
    expect(api.chat.mock.calls[1]![0].sessionId).not.toBe(staleSession)

    await vi.advanceTimersByTimeAsync(AUTO_RECOVERY_DELAY_MS + 50)
    expect(api.conversationSnapshot.mock.calls.length).toBe(historyBefore)
  })

  it('manualRecovery 在场：not-sent、不取消 purged、无新提示', async () => {
    vi.useFakeTimers()
    const store = seedPurgedTab()
    api.runsCurrent.mockResolvedValue(emptyCurrent())
    await purgeOnce(store, '旧句')
    store.manualRecovery = { scope: 'current', reason: 'load', error: null }

    const blocked = await store.send('新句')
    expect(blocked.outcome).toBe('not-sent')
    expect(store.noticeCode).toBe('ai.notice.sessionPurged')
    expect(api.chat).toHaveBeenCalledTimes(1)
    expect(store.canStartAutoRecovery('purged', async () => true)).toBe(false)
  })

  it('loading 在场：not-sent、不取消 purged、无新提示', async () => {
    vi.useFakeTimers()
    const store = seedPurgedTab()
    api.runsCurrent.mockResolvedValue(emptyCurrent())
    await purgeOnce(store, '旧句')
    store.loading = true

    const blocked = await store.send('新句')
    expect(blocked.outcome).toBe('not-sent')
    expect(store.noticeCode).toBe('ai.notice.sessionPurged')
    expect(api.chat).toHaveBeenCalledTimes(1)
    expect(store.canStartAutoRecovery('purged', async () => true)).toBe(false)
  })

  it('attempt 耗尽：恢复中提示清除，manualRecovery 接管', async () => {
    vi.useFakeTimers()
    const store = seedPurgedTab()
    api.runsCurrent.mockResolvedValue(emptyCurrent())
    await purgeOnce(store, '旧句')

    let rejectHistory: ((error: unknown) => void) | null = null
    api.conversationSnapshot.mockImplementationOnce(() => new Promise((_resolve, reject) => {
      rejectHistory = reject
    }))
    api.conversationSnapshot.mockRejectedValue(new Error('history down'))
    await vi.advanceTimersByTimeAsync(AUTO_RECOVERY_DELAY_MS)

    const blocked = await store.send('新句')
    expect(blocked.outcome).toBe('not-sent')
    expect(store.noticeCode).toBe('ai.notice.purgeRecoveryRunning')

    rejectHistory!(new Error('history down'))
    await flushPromises()
    await vi.advanceTimersByTimeAsync(AUTO_RECOVERY_DELAY_MS * (AUTO_RECOVERY_MAX_ATTEMPTS + 1))
    await flushPromises()

    expect(store.noticeCode).not.toBe('ai.notice.purgeRecoveryRunning')
    expect(store.manualRecovery).not.toBeNull()
    expect(api.chat).toHaveBeenCalledTimes(1)
  })
})
