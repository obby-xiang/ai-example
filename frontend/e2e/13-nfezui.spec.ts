/**
 * 真机 E2E 批② · 13a —— N 域（会话管理与页签所有权）+ F 域（反馈与消息操作）
 *
 * 蓝本：docs/research/设计-真机E2E用例全集-2026-10-23.md §2.14 / §2.15
 * 批①已完成 N-01、F-05（见 08-session.spec.ts），本文件补齐其余 19 条。
 *
 * 运行（独占端口段 19130/19131/19198/19199/19201/19202，Redis DB 13/14）：
 *   cd frontend && npx playwright test --config e2e/playwright.nfezui.config.ts e2e/13-nfezui.spec.ts
 *
 * 口径：断言只落 data-testid / 终态文本 / 真 reload / 真鼠标；不引新依赖；不改共享文件。
 */
import { expect, test, type Page } from '@playwright/test'
import {
  MARK,
  NFEZUI_API,
  NFEZUI_APP,
  apiGet,
  apiRaw,
  assistantBubbles,
  cjkHits,
  computed,
  conversationFactKey,
  feedbackHashKey,
  feedbackOf,
  fulfillTruncatedStream,
  historyOf,
  openPanel,
  NFEZUI_REDIS_DB,
  redisEval,
  redisInt,
  send,
  sessionIdOf,
  storageState,
  userBubbles,
  waitSettled
} from './support/helpers-nfezui'
import { seedSessionStorage, sessionRecordKey } from './support/ai-identity'
import { legacyCurrentRun } from './support/conversation'

const TURN = 'turn-text 用例'
const unique = (tag: string): string => `${tag}-${Date.now()}-${Math.random().toString(36).slice(2, 6)}`

async function seedRound(page: Page, tag: string): Promise<void> {
  await send(page, `${TURN}-${unique(tag)}`)
  await waitSettled(page)
}

test.describe('@stub 13a · N 会话管理与页签所有权', () => {
  test('E2E-N02 首屏历史加载与骨架屏：骨架与空态互斥，加载完骨架消失、消息出现', async ({ page }) => {
    await openPanel(page)
    // 造 3 轮历史（同一页签会话）
    for (const tag of ['N02-a', 'N02-b', 'N02-c']) {
      await seedRound(page, tag)
    }
    const sid = await sessionIdOf(page)
    await expect(assistantBubbles(page)).toHaveCount(3)

    // 骨架屏的可见前提是「消息未恢复、历史未对账完」：镜像会同步恢复正文，故先按 R-13 的
    // 镜像缺失形态（复制页签/镜像键丢失）清掉本会话镜像，再真重载并把 /history 放慢。
    // 镜像在 pagehide 时会被强制回写（R-14），刷新前删键无效 —— 改用 init script 在新文档的
    // 应用脚本之前清掉镜像键，构造出「有后端历史、本页签无镜像」的真机形态（R-13 的镜像缺失分支）。
    void sid
    await page.addInitScript(() => {
      const doomed: string[] = []
      for (let index = 0; index < sessionStorage.length; index += 1) {
        const key = sessionStorage.key(index)
        if (key && key.startsWith('ai-mirror')) doomed.push(key)
      }
      doomed.forEach((key) => sessionStorage.removeItem(key))
    })
    // 首屏恢复走会话 Snapshot（旧 /history 已不再被前端调用）
    await page.route(/\/api\/ai\/conversations\/[^/]+\/snapshot/, async (route) => {
      await new Promise((done) => setTimeout(done, 2500))
      await route.continue()
    })
    await page.reload({ waitUntil: 'domcontentloaded' })

    await expect(page.locator('[data-testid="history-skeleton"]')).toBeVisible({ timeout: 15_000 })
    // 骨架屏与空态**不同框**
    await expect(page.locator('[data-testid="empty-state"]')).toHaveCount(0)
    await expect(page.locator('[data-testid="history-skeleton"]')).toHaveCount(0, { timeout: 30_000 })
    await expect(assistantBubbles(page)).toHaveCount(3, { timeout: 30_000 })
    await expect(page.locator('[data-testid="empty-state"]')).toHaveCount(0)
  })

  test('E2E-N04 删除会话全链：DELETE 200 → PURGED → 读面失败关闭 → 重复删除幂等', async ({ page, request }) => {
    await openPanel(page)
    const tag = unique('N04')
    await seedRound(page, tag)
    const sid = await sessionIdOf(page)

    // ① 销毁前：真实存在过的状态（不伪造 —— 都是本用例这一轮真跑出来的）
    // 数据库完整历史端点（/history/{sid}/messages）与 ai_chat_message 已随 Task 1 移除；
    // 记忆窗口是本域唯一的历史读面，且必须能看到本轮真写的用户原文（不是只看 count>0）。
    const before = await historyOf(request, sid)
    expect(before.count).toBeGreaterThan(0)
    expect((before.messages ?? []).some((m) => String(m.text ?? '').includes(tag))).toBe(true)
    const ctxBefore = await apiGet<{ usedTokens?: number; source?: string }>(
      request,
      `/api/ai/context/${encodeURIComponent(sid)}`
    )
    expect(Number(ctxBefore.usedTokens ?? 0)).toBeGreaterThan(0)
    // 反馈：真点一次赞（与 F-01 同一入口），让"反馈也随会话销毁"有可验证的销毁前状态
    const messageId = ((await assistantBubbles(page).last().getAttribute('data-testid')) ?? '')
      .replace('msg-bubble-', '')
    await page.locator(`[data-testid="feedback-up-${messageId}"]`).click()
    await expect.poll(async () => (await feedbackOf(sid, messageId))?.r ?? 0, {
      timeout: 15_000
    }).toBe(1)
    // 会话面/事实面/事件面的真键确实在位（Redis DB 13，本域独占）
    // 键形带身份段：`ai:session:1:101:<sid>`（会话 anchor）；
    // B1/B6 事实与事件：`ai:v1:{c:<sid>}:meta|turns|events|feedback`。
    for (const key of [
      sessionRecordKey(sid),
      conversationFactKey(sid, 'meta'),
      conversationFactKey(sid, 'turns'),
      conversationFactKey(sid, 'events'),
      feedbackHashKey(sid)
    ]) {
      expect(await redisInt(NFEZUI_REDIS_DB, ['EXISTS', key]), `${key} 销毁前应存在`).toBe(1)
    }
    // 业务数据基线：「只删 AI 自有数据」不是"顺手删干净"
    const tasksBefore = await apiGet<{ totalElements?: number }>(request, '/api/tasks?page=0&size=1')

    const first = await apiRaw(request, 'delete', `/api/ai/session/${encodeURIComponent(sid)}`)
    expect(first.status()).toBe(200)
    // DELETE 回的是裸对象（B4b 会话销毁契约），不套 ApiResponse：
    // { sessionId, complete, found, phase, deletedKeys, inProgress, deferred, errors, clientCleanup, identity }
    const removed = (await first.json()) as {
      sessionId?: string
      complete?: boolean
      found?: boolean
      phase?: string
      deletedKeys?: number
      inProgress?: boolean
      deferred?: unknown[]
      errors?: string[]
      clientCleanup?: { mirrorKey?: string; draftPrefix?: string; draftToolCallIds?: string[] }
      identity?: { tenantId?: number; userId?: number }
    }
    // 销毁完整性：各面交代清楚且无残留/无延后
    expect(removed.sessionId).toBe(sid)
    expect(removed.complete).toBe(true)
    expect(removed.found).toBe(true)
    expect(removed.inProgress).toBe(false)
    expect(Number(removed.deletedKeys ?? 0)).toBeGreaterThan(0)
    expect(String(removed.phase ?? '').length).toBeGreaterThan(0)
    expect(removed.errors ?? []).toEqual([])
    expect(removed.deferred ?? []).toEqual([])
    expect(String(removed.clientCleanup?.mirrorKey ?? '')).toContain(sid)
    expect(String(removed.clientCleanup?.draftPrefix ?? '').length).toBeGreaterThan(0)
    expect(removed.identity?.tenantId).toBe(Number(process.env.E2E_TENANT_ID ?? '1'))
    expect(removed.identity?.userId).toBe(Number(process.env.E2E_USER_ID ?? '101'))
    expect(await redisInt(NFEZUI_REDIS_DB, ['EXISTS', feedbackHashKey(sid)]))
      .as('反馈 HASH 随会话销毁').toBe(0)

    // ② 销毁后：会话状态为 PURGED；历史/上下文读面失败关闭（不再返回旧数据）；反馈不存在
    const statusAfter = await apiGet<{ state?: string }>(
      request,
      `/api/ai/session/${encodeURIComponent(sid)}/status`
    )
    expect(statusAfter.state).toBe('PURGED')
    const historyAfter = await apiRaw(request, 'get', `/api/ai/history/${encodeURIComponent(sid)}`)
    expect(historyAfter.status()).toBe(410)
    expect(((await historyAfter.json()) as { code?: string }).code).toBe('SESSION_PURGED')
    const ctxAfter = await apiRaw(request, 'get', `/api/ai/context/${encodeURIComponent(sid)}`)
    expect(ctxAfter.status()).toBe(410)
    expect(((await ctxAfter.json()) as { code?: string }).code).toBe('SESSION_PURGED')
    expect(await feedbackOf(sid, messageId)).as('销毁后反馈 field 不存在').toBeNull()
    // 事实与事件键（`ai:v1:{c:<sid>}:*`）随会话销毁全部清除
    for (const key of [
      conversationFactKey(sid, 'meta'),
      conversationFactKey(sid, 'turns'),
      conversationFactKey(sid, 'feedback'),
      conversationFactKey(sid, 'events'),
      conversationFactKey(sid, 'snapshot'),
      conversationFactKey(sid, 'eventTrim')
    ]) {
      expect(await redisInt(NFEZUI_REDIS_DB, ['EXISTS', key]), `${key} 销毁后应不存在`).toBe(0)
    }
    const tasksAfter = await apiGet<{ totalElements?: number }>(request, '/api/tasks?page=0&size=1')
    expect(tasksAfter.totalElements).toBe(tasksBefore.totalElements)

    // ③ 幂等：删一个已不存在的会话仍是 200，不 5xx；不再宣称"删掉了记忆"
    const second = await apiRaw(request, 'delete', `/api/ai/session/${encodeURIComponent(sid)}`)
    expect(second.status()).toBe(200)
    const again = (await second.json()) as { complete?: boolean; found?: boolean; phase?: string }
    expect(again.complete).toBe(true)
    expect(again.found).toBe(false)
    expect(again.phase).toBe('ABSENT')
  })

  test('E2E-N05 会话 id 页签级与刷新沿用：同一 sessionId 沿用、镜像键仍是同一个', async ({ page }) => {
    await openPanel(page)
    await seedRound(page, 'N05')
    const sid = await sessionIdOf(page)
    const before = await storageState(page)
    expect(before.mirror).not.toBeNull()

    await page.reload({ waitUntil: 'domcontentloaded' })
    await expect(page.locator('[data-testid="composer-input"]')).toBeVisible({ timeout: 30_000 })
    const after = await sessionIdOf(page)
    expect(after).toBe(sid)
    const state = await storageState(page)
    expect(state.mirror).not.toBeNull()
    // 镜像不因刷新多出一份（同会话单键）
    expect(state.keys.filter((key) => key.startsWith('ai-mirror:')).length).toBe(1)
    // 会话 id 存 sessionStorage（不是 localStorage）
    const inLocal = await page.evaluate(() => localStorage.getItem('ai-session-id'))
    expect(inLocal).toBeNull()
  })

  test('E2E-N06 关页签重开 = 新会话：新 id、旧历史不出现、sessionStorage 已清', async ({ browser, page }) => {
    await openPanel(page)
    await seedRound(page, 'N06')
    const oldSid = await sessionIdOf(page)
    await expect(assistantBubbles(page)).toHaveCount(1)

    await page.close()
    // 「关页签重开」= 新的浏览会话（sessionStorage 为空的那一档）。同一 context 里 newPage()
    // 会继承上一标签页的 sessionStorage 快照（实测），那是「复制页签」而不是「重开新页签」。
    const freshContext = await browser.newContext({ baseURL: NFEZUI_APP })
    const fresh = await freshContext.newPage()
    await fresh.goto('/', { waitUntil: 'domcontentloaded' })
    await expect(fresh.locator('[data-testid="composer-input"]')).toBeVisible({ timeout: 30_000 })

    const newSid = await sessionIdOf(fresh)
    expect(newSid).not.toBe(oldSid)
    await expect(fresh.locator('[data-testid="empty-state"]')).toBeVisible()
    await expect(assistantBubbles(fresh)).toHaveCount(0)
    const state = await storageState(fresh)
    // 新会话的镜像只能是空壳（产品会在挂载后为本会话写一份空镜像）——
    // 关键判据是「旧会话的正文没有跟着进来」，不是「镜像键不存在」
    const mirror = state.mirror === null ? null : JSON.parse(state.mirror) as { messages?: unknown[] }
    expect(mirror?.messages?.length ?? 0).toBe(0)
    await freshContext.close()
  })

  test('E2E-N07 双页签同会话所有权：一 owner 一 duplicate，duplicate 不双跑', async ({ context, page, request }) => {
    await openPanel(page)
    await seedRound(page, 'N07')
    const sid = await sessionIdOf(page)

    // 「复制标签页」的真机形态：新页签继承同一 sessionStorage 会话 id
    const dup = await context.newPage()
    await seedSessionStorage(dup, sid)
    await dup.goto('/', { waitUntil: 'domcontentloaded' })
    await expect(dup.locator('[data-testid="composer-input"]')).toBeVisible({ timeout: 30_000 })

    // duplicate 就地换新会话（不抢锁、不删原会话记忆）
    await expect
      .poll(async () => sessionIdOf(dup), { timeout: 20_000 })
      .not.toBe(sid)
    const dupSid = await sessionIdOf(dup)
    expect(dupSid).not.toBe(sid)
    await expect(dup.locator('[data-testid="empty-state"]')).toBeVisible()

    // 原页签不受影响：会话 id 与消息都还在
    expect(await sessionIdOf(page)).toBe(sid)
    await expect(assistantBubbles(page)).toHaveCount(1)
    // 后端旧会话记忆未被复制页签删掉
    expect((await historyOf(request, sid)).count).toBeGreaterThan(0)
  })

  test('E2E-N08 复制页签就地换新会话：不显示旧历史、两页签不共用 runId', async ({ context, page }) => {
    await openPanel(page)
    await seedRound(page, 'N08')
    const sid = await sessionIdOf(page)
    const ownerRun = await legacyCurrentRun(NFEZUI_API, sid)

    const dup = await context.newPage()
    await seedSessionStorage(dup, sid)
    await dup.goto('/', { waitUntil: 'domcontentloaded' })
    await expect(dup.locator('[data-testid="composer-input"]')).toBeVisible({ timeout: 30_000 })
    await expect(dup.locator('[data-testid="empty-state"]')).toBeVisible({ timeout: 20_000 })

    // 复制页签里没有任何旧历史气泡（换新会话，不是接管）
    await expect(assistantBubbles(dup)).toHaveCount(0)
    const dupSid = await sessionIdOf(dup)
    expect(dupSid).not.toBe(sid)
    // 两个页签不共用同一 runId：复制页签的会话下没有在途轮
    const dupRun = await legacyCurrentRun(NFEZUI_API, dupSid)
    expect(dupRun.found === true && dupRun.runId === ownerRun.runId).toBe(false)
  })

  test('E2E-N09 接管会话：原页签离开后 duplicate 接手同一会话并读回历史', async ({ context, page }) => {
    await openPanel(page)
    await seedRound(page, 'N09')
    const sid = await sessionIdOf(page)

    const dup = await context.newPage()
    await seedSessionStorage(dup, sid)
    await dup.goto('/', { waitUntil: 'domcontentloaded' })
    await expect(dup.locator('[data-testid="composer-input"]')).toBeVisible({ timeout: 30_000 })
    await expect(dup.locator('[data-testid="empty-state"]')).toBeVisible({ timeout: 20_000 })

    // 原页签离开（pagehide ⇒ 广播 released + 释放锁），duplicate 接手
    await page.close()
    await expect.poll(async () => sessionIdOf(dup), { timeout: 30_000 })
      .toBe(sid)
    // 接手后把该会话历史读回来（真历史，不是空白）
    await expect(assistantBubbles(dup)).toHaveCount(1, { timeout: 30_000 })
  })

  test('E2E-N10 会话滑动 TTL：活跃会话持续续期，键随会话存在', async ({ page, request }) => {
    await openPanel(page)
    await seedRound(page, 'N10-a')
    const sid = await sessionIdOf(page)
    // Redis 面（DB 13 独占）：B1 会话事实 meta 键带 24h 滑动 TTL（活动续期权威在 fact meta / due）
    const metaKey = conversationFactKey(sid, 'meta')
    const ttl1 = await redisInt(NFEZUI_REDIS_DB, ['TTL', metaKey])
    expect(ttl1).toBeGreaterThan(0)
    expect(ttl1).toBeLessThanOrEqual(86_400)

    // 静置 5s ⇒ TTL 自然下掉；B4 活动续期有 60s throttle 窗口，删 throttle 键模拟窗口到期，
    // 再跑一轮 ⇒ 滑动续期把 TTL 抬回满值（先掉后回才可观测）
    await new Promise((done) => setTimeout(done, 5000))
    const ttlIdle = await redisInt(NFEZUI_REDIS_DB, ['TTL', metaKey])
    expect(ttlIdle).toBeLessThan(ttl1)
    await redisEval(NFEZUI_REDIS_DB, ['DEL', conversationFactKey(sid, 'throttle')])
    await seedRound(page, 'N10-b')
    const ttlFresh = await redisInt(NFEZUI_REDIS_DB, ['TTL', metaKey])
    expect(ttlFresh).toBeGreaterThan(ttlIdle)
    expect(ttlFresh).toBeGreaterThanOrEqual(ttl1 - 1)

    // 静默过期的等价面：会话 anchor + 事实 meta/turns/events/snapshot 一并消失 ⇒ 历史不可读
    for (const key of [
      sessionRecordKey(sid),
      conversationFactKey(sid, 'meta'),
      conversationFactKey(sid, 'turns'),
      conversationFactKey(sid, 'events'),
      conversationFactKey(sid, 'snapshot')
    ]) {
      await redisEval(NFEZUI_REDIS_DB, ['DEL', key])
    }
    expect((await historyOf(request, sid)).count).toBe(0)
  })

  test('E2E-N11 会话到期后发消息：发送成功、不 500/409、新会话正常计轮', async ({ page }) => {
    await openPanel(page)
    await seedRound(page, 'N11-a')
    const sid = await sessionIdOf(page)
    // 会话 anchor 键（`ai:session:<t>:<u>:<sid>`）是会话状态判据：删除它即置成过期态
    await redisEval(NFEZUI_REDIS_DB, ['DEL', sessionRecordKey(sid)])

    const failures: number[] = []
    page.on('response', (response) => {
      if (response.url().includes('/api/ai/chat') && response.status() >= 400) {
        failures.push(response.status())
      }
    })
    const tag = unique('N11-b')
    await send(page, `${TURN}-${tag}`)
    await waitSettled(page, 60_000)

    expect(failures).toEqual([])
    await expect(page.locator('[data-testid^="error-card-"]')).toHaveCount(0)
    // 新一轮照常计轮（历史里能看到本轮）
    await expect.poll(async () => (await historyOf(page.request, sid)).count, { timeout: 20_000 }).toBeGreaterThan(0)
  })

  test('E2E-N12 面板收起/展开记忆：收起态刷新后保持，重开后消息仍在', async ({ page }) => {
    await openPanel(page)
    await seedRound(page, 'N12')
    await expect(assistantBubbles(page)).toHaveCount(1)

    await page.getByTitle('收起').click()
    await expect(page.locator('.ai-chat')).toHaveCount(0)
    await expect(page.locator('[data-testid="composer-input"]')).toHaveCount(0)
    await expect(page.locator('.writing-vertical')).toBeVisible()

    // 收起状态是页签级记忆：刷新仍收起
    await page.reload({ waitUntil: 'domcontentloaded' })
    await expect(page.locator('.writing-vertical')).toBeVisible({ timeout: 30_000 })
    await expect(page.locator('.ai-chat')).toHaveCount(0)

    // 收起期间业务照常（后端历史仍在），重开后消息仍在
    await page.locator('.writing-vertical').click()
    await expect(page.locator('.ai-chat')).toBeVisible()
    await expect(assistantBubbles(page)).toHaveCount(1, { timeout: 30_000 })
  })

  test('E2E-N13 首屏 Snapshot 503 独立故障注入：显示可见加载失败与人工重试出口并恢复', async ({ page }) => {
    await openPanel(page)
    await seedRound(page, 'N13')
    await expect(assistantBubbles(page)).toHaveCount(1)
    const sid = await sessionIdOf(page)

    // 读取设施故障（503）独立注入：不混入 PURGED 证据，按“非收尾 503”进入可操作恢复失败。
    const snapshotRoute = /\/api\/ai\/conversations\/[^/]+\/snapshot/
    const faultHits: number[] = []
    await page.route(snapshotRoute, async (route) => {
      faultHits.push(Date.now())
      await route.fulfill({
        status: 503,
        contentType: 'application/json',
        body: JSON.stringify({
          success: false,
          code: 'AI_REDIS_UNAVAILABLE',
          message: 'AI 服务暂不可用，请稍后重试。'
        })
      })
    })
    await page.reload({ waitUntil: 'domcontentloaded' })

    // 当前恢复 UI：可见错误条 + 人工重试出口（alert-history-error / retry-history）
    await expect(page.locator('[data-testid="alert-history-error"]')).toBeVisible({ timeout: 30_000 })
    await expect(page.locator('[data-testid="retry-history"]')).toBeVisible()
    expect(faultHits.length, '503 故障注入应真实命中首屏 Snapshot 请求').toBeGreaterThan(0)

    // 解除注入后点人工重试：重新拉取 Snapshot 成功、恢复历史气泡且错误条消失
    await page.unroute(snapshotRoute)
    const recovered = page.waitForResponse(
      (response) => snapshotRoute.test(response.url())
        && response.request().method() === 'GET'
        && response.status() === 200,
      { timeout: 30_000 }
    )
    await page.locator('[data-testid="retry-history"]').click()
    expect((await recovered).status()).toBe(200)
    await expect(assistantBubbles(page)).toHaveCount(1, { timeout: 30_000 })
    await expect(page.locator('[data-testid="alert-history-error"]')).toHaveCount(0)
    expect(await sessionIdOf(page)).toBe(sid)
  })
})

test.describe('@stub 13a · F 反馈与消息操作', () => {
  test('E2E-F01 赞全链：按钮选中 + POST 200 + Redis HASH rating=1', async ({ page }) => {
    await openPanel(page)
    await seedRound(page, 'F01')
    const sid = await sessionIdOf(page)
    const bubbleId = (await assistantBubbles(page).last().getAttribute('data-testid')) ?? ''
    const messageId = bubbleId.replace('msg-bubble-', '')
    const up = page.locator(`[data-testid="feedback-up-${messageId}"]`)
    await expect(up).toBeVisible()

    const post = page.waitForResponse((response) =>
      response.url().includes('/api/ai/feedback') && response.request().method() === 'POST')
    await up.click()
    expect((await post).status()).toBe(200)

    await expect(up).toHaveAttribute('aria-pressed', 'true')
    await expect.poll(async () => (await feedbackOf(sid, messageId))?.r ?? 0, { timeout: 15_000 }).toBe(1)
  })

  test('E2E-F02 踩落库：rating=-1、reasonCode 为空（反馈事实只存 rating/reasonCode，不复制消息正文 excerpt）', async ({ page }) => {
    await openPanel(page)
    await seedRound(page, 'F02')
    const sid = await sessionIdOf(page)
    const content = (await assistantBubbles(page).last().innerText()).trim()
    const messageId = ((await assistantBubbles(page).last().getAttribute('data-testid')) ?? '')
      .replace('msg-bubble-', '')

    const down = page.locator(`[data-testid="feedback-down-${messageId}"]`)
    await down.click()
    await expect(down).toHaveAttribute('aria-pressed', 'true')

    await expect.poll(async () => (await feedbackOf(sid, messageId))?.r, { timeout: 15_000 }).toBe(-1)
    const saved = await feedbackOf(sid, messageId)
    // B1 反馈事实只存 rating/reasonCode（messageId 引用消息，不复制正文 excerpt）
    expect(saved?.r).toBe(-1)
    expect(content.length).toBeGreaterThan(0)
    // 面板尚未提供原因入口：未携 q 即不保存（每次 POST 是该 field 的完整新值）
    expect(saved?.q ?? null).toBeNull()
  })

  test('E2E-F03 反馈幂等/重复提交：同一 messageId 只有一条记录，重复点不双发', async ({ page }) => {
    await openPanel(page)
    await seedRound(page, 'F03')
    const sid = await sessionIdOf(page)
    const messageId = ((await assistantBubbles(page).last().getAttribute('data-testid')) ?? '')
      .replace('msg-bubble-', '')
    const up = page.locator(`[data-testid="feedback-up-${messageId}"]`)
    const down = page.locator(`[data-testid="feedback-down-${messageId}"]`)

    let posts = 0
    page.on('request', (req) => {
      if (req.url().includes('/api/ai/feedback') && req.method() === 'POST') posts += 1
    })

    await up.click()
    await expect(up).toHaveAttribute('aria-pressed', 'true')
    // 再点一次 = 取消（rating=0 ⇒ 删 field）；随后改踩
    await up.click()
    await expect(up).toHaveAttribute('aria-pressed', 'false')
    await down.click()
    await expect(down).toHaveAttribute('aria-pressed', 'true')

    expect(posts).toBe(3)
    await expect.poll(async () => (await feedbackOf(sid, messageId))?.r, { timeout: 15_000 }).toBe(-1)
    const saved = await feedbackOf(sid, messageId)
    expect(saved?.r).toBe(-1)
    // 本地态互斥：赞不同时选中
    await expect(up).toHaveAttribute('aria-pressed', 'false')
  })

  test('E2E-F06 编辑用户消息（2026-10-30 直裁：只回填）：非空草稿先确认、全空白草稿不弹确认、不删其后消息；随后发送是普通新消息', async ({ page }) => {
    await openPanel(page)
    await seedRound(page, 'F06-一')
    await seedRound(page, 'F06-二')
    await expect(assistantBubbles(page)).toHaveCount(2)
    expect(await userBubbles(page).count()).toBe(2)

    const firstUser = userBubbles(page).first()
    const originalText = (await firstUser.innerText()).trim()
    const editId = ((await firstUser.getAttribute('data-testid')) ?? '').replace('msg-bubble-', '')

    // 覆盖保护（2026-10-30 补充规格）：输入框有非空白草稿 ⇒ 先弹**一次** Element Plus「覆盖」确认；
    // 删除提示已随重跑入口退役，这里不再有第二道确认。
    await page.locator('[data-testid="composer-input"]').fill('草稿占位')
    await page.locator(`[data-testid="edit-msg-${editId}"]`).click()
    const messageBox = page.locator('.el-message-box')
    await expect(messageBox).toHaveCount(1)
    await expect(messageBox.locator('.el-message-box__message')).toContainText('覆盖')
    await messageBox.locator('.el-message-box__btns .el-button--primary').click()
    await expect(messageBox).toHaveCount(0)
    await expect(page.locator('[data-testid="composer-input"]')).toHaveValue(originalText)

    // 全空白草稿不算「用户真的有草稿」：不弹确认，直接回填
    await page.locator('[data-testid="composer-input"]').fill('   ')
    await page.locator(`[data-testid="edit-msg-${editId}"]`).click()
    await expect(page.locator('[data-testid="composer-input"]')).toHaveValue(originalText)
    await expect(page.locator('.el-message-box')).toHaveCount(0)
    // 其后消息一条不删：两轮对话原样在屏上
    expect(await userBubbles(page).count()).toBe(2)
    await expect(assistantBubbles(page)).toHaveCount(2)

    // 改完自己点发送 = 普通新消息：追加第 3 条用户气泡与第 3 条回答，前两轮一字不动
    const rewritten = `改写后的问题 ${unique('F06')}`
    await page.locator('[data-testid="composer-input"]').fill(rewritten)
    await page.locator('[data-testid="send-btn"]').click()
    await waitSettled(page)

    expect(await userBubbles(page).count()).toBe(3)
    expect((await userBubbles(page).last().innerText()).trim()).toBe(rewritten)
    expect((await userBubbles(page).first().innerText()).trim()).toBe(originalText)
    await expect(assistantBubbles(page)).toHaveCount(3)
  })

  test('E2E-F07 「继续」入口语义：出错轮出继续、被停止轮不出、点击作新用户消息发送', async ({ page }) => {
    await openPanel(page)
    // ① 断流轮（缺终帧 ⇒ lastRoundOutcome=interrupted，且助手消息有半截正文 ⇒ 元信息行在）⇒ 出「继续」
    await fulfillTruncatedStream(page, 'NFZ-F07-STREAM')
    await send(page, 'NFZ-F07-STREAM 用例-F07')
    await expect(page.locator('[data-testid="alert-interrupted"]')).toBeVisible({ timeout: 60_000 })
    await waitSettled(page, 60_000)
    const cont = page.locator('[data-testid="continue-round"]')
    await expect(cont).toBeVisible()

    // 点「继续」= append-drive 续跑（AR-09/AR-05/AR-17）：**不追加伪用户气泡**，只新增一条助手答复
    const userBefore = await userBubbles(page).count()
    const assistantBefore = await assistantBubbles(page).count()
    await cont.click()
    await expect
      .poll(async () => assistantBubbles(page).count(), { timeout: 20_000 })
      .toBe(assistantBefore + 1)
    expect(await userBubbles(page).count()).toBe(userBefore)
    await waitSettled(page)

    // ② 被用户停止的轮**不出**「继续」（与「已停止」标识互斥）
    //    换新会话再停：本轮宿主唯一，避免上一轮（断流/继续）的宿主干扰「已停止」落点判定。
    await page.locator('[data-testid="new-chat"]').click()
    await expect(page.locator('[data-testid="empty-state"]')).toBeVisible({ timeout: 20_000 })
    await send(page, 'stall-frames=1500 stop 用例-F07')
    await expect(page.locator('[data-testid="stop-btn"]')).toBeVisible({ timeout: 20_000 })
    // 先等半截正文落地再停：空气泡不打「已停止」标记（markStoppedMessage 只在有正文/工具段时标）
    await expect
      .poll(async () => (await assistantBubbles(page).last().innerText()).trim().length, { timeout: 30_000 })
      .toBeGreaterThan(0)
    await page.locator('[data-testid="stop-btn"]').click()
    await expect(page.locator('[data-testid^="msg-stopped-"]').last()).toBeVisible({ timeout: 20_000 })
    await expect(page.locator('[data-testid="continue-round"]')).toHaveCount(0)
  })

  test('E2E-F08 时间戳 / 呼吸点 / 操作行显现：流式中呼吸、完成后时间戳、操作行常驻可见', async ({ page }) => {
    await openPanel(page)
    await send(page, 'stall-frames=1200 用例-F08')
    // 流式中：助手行元信息位 = 呼吸点，**同一位**不出现时间戳
    const streamingOps = page.locator('[data-testid^="msg-ops-"]').last()
    await expect(streamingOps.locator('[data-testid="loading-breath"]')).toBeVisible({ timeout: 20_000 })
    await expect(streamingOps.locator('[data-testid="msg-timestamp"]')).toHaveCount(0)
    await waitSettled(page, 60_000)
    // 完成后：同一位呼吸点退场、时间戳出现（二者不同框）
    const settledOps = page.locator('[data-testid^="msg-ops-"]').last()
    await expect(settledOps.locator('[data-testid="loading-breath"]')).toHaveCount(0, { timeout: 20_000 })
    await expect(settledOps.locator('[data-testid="msg-timestamp"]')).toBeVisible()

    // 操作行：常驻（R-165 S4 项 1 起撤掉 opacity-0 浮出机制）—— 未 hover 即可见
    const ops = page.locator('[data-testid^="msg-ops-"]').last()
    await expect(ops).toBeVisible()
    expect(await computed(page, '[data-testid^="msg-ops-"]', 'opacity')).toBe('1')
    expect(await computed(page, '[data-testid^="msg-ops-"]', 'visibility')).toBe('visible')
    await ops.hover()
    expect(await computed(page, '[data-testid^="msg-ops-"]', 'opacity')).toBe('1')
  })

  test('E2E-F09 用户长消息折叠：默认折叠、点开展开全文、再点收起、数据不变', async ({ page, request }) => {
    await openPanel(page)
    const longText = `长消息折叠夹具 ${unique('F09')} ` + '这一段用于撑出超过八行的正文，'.repeat(40)
    await send(page, longText)
    await waitSettled(page)
    const sid = await sessionIdOf(page)
    const historyBefore = await historyOf(request, sid)

    const userBubble = userBubbles(page).first()
    const moreId = ((await userBubble.getAttribute('data-testid')) ?? '').replace('msg-bubble-', '')
    const more = page.locator(`[data-testid="user-msg-more-${moreId}"]`)
    await expect(more).toBeVisible({ timeout: 20_000 })
    await expect(more).toHaveAttribute('aria-expanded', 'false')

    const collapsedHeight = (await userBubble.boundingBox())?.height ?? 0
    await more.click()
    await expect(more).toHaveAttribute('aria-expanded', 'true')
    const expandedHeight = (await userBubble.boundingBox())?.height ?? 0
    expect(expandedHeight).toBeGreaterThan(collapsedHeight)
    expect((await userBubble.innerText()).trim()).toContain(longText.trim())

    await more.click()
    await expect(more).toHaveAttribute('aria-expanded', 'false')
    // 折叠不改变会话数据（后端条数与正文一致）
    const historyAfter = await historyOf(request, sid)
    expect(historyAfter.count).toBe(historyBefore.count)
  })

  test('E2E-F10 反馈提交失败不假成功：不写服务端记录、刷新后不残留选中态', async ({ page }) => {
    await openPanel(page)
    await seedRound(page, 'F10')
    const sid = await sessionIdOf(page)
    const messageId = ((await assistantBubbles(page).last().getAttribute('data-testid')) ?? '')
      .replace('msg-bubble-', '')

    await page.route('**/api/ai/feedback', async (route) => {
      if (route.request().method() === 'POST') {
        await route.fulfill({
          status: 500,
          contentType: 'application/json',
          body: JSON.stringify({ success: false, code: 'INTERNAL_ERROR', message: 'feedback submit failed' })
        })
        return
      }
      await route.continue()
    })

    const up = page.locator(`[data-testid="feedback-up-${messageId}"]`)
    await up.click()
    await page.waitForTimeout(800)
    // 服务端没有这条记录（失败不落库；反馈 HASH 无该 field）
    expect(await feedbackOf(sid, messageId)).toBeNull()

    // 刷新后不残留「已反馈」选中态（本地态不持久化）
    await page.unroute('**/api/ai/feedback')
    await page.reload({ waitUntil: 'domcontentloaded' })
    await expect(assistantBubbles(page).last()).toBeVisible({ timeout: 30_000 })
    const reloadedId = ((await assistantBubbles(page).last().getAttribute('data-testid')) ?? '')
      .replace('msg-bubble-', '')
    await expect(page.locator(`[data-testid="feedback-up-${reloadedId}"]`)).toHaveAttribute('aria-pressed', 'false')
  })

  test('E2E-F02b 踩的 aria 语义（真实鼠标）：aria-pressed 与 aria-label 同步切到「取消」', async ({ page }) => {
    await openPanel(page)
    await seedRound(page, 'F02b')
    const messageId = ((await assistantBubbles(page).last().getAttribute('data-testid')) ?? '')
      .replace('msg-bubble-', '')
    const down = page.locator(`[data-testid="feedback-down-${messageId}"]`)
    const box = await down.boundingBox()
    expect(box).not.toBeNull()
    // 真鼠标坐标点击（不走 element.click 的语义替代）
    await page.mouse.move((box?.x ?? 0) + (box?.width ?? 0) / 2, (box?.y ?? 0) + (box?.height ?? 0) / 2, { steps: 6 })
    await page.mouse.down()
    await page.mouse.up()
    await expect(down).toHaveAttribute('aria-pressed', 'true')
    const label = await down.getAttribute('aria-label')
    expect(cjkHits(label ?? '')).not.toHaveLength(0)
    expect(label).toContain('取消')
  })
})
