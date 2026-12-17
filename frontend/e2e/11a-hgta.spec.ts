/**
 * 批③ 11a · H 域（HITL 确认门）
 *
 * 蓝本：docs/research/设计-真机E2E用例全集-2026-10-23.md §2.4。
 * 批① 已覆盖 H-02（拒绝零执行）/ H-09（不可撤销复选框），本文件做其余 H 条。
 * 第八版 I-8-1：H04/H08 多卡场景已退役（当前后端同一轮只允许一次 create_task，
 * `CREATE_TASK_TURN_LIMIT`；无多卡模型触发面）；H05/H06/H07 旧导出确认预检面已退役。
 * 保留：H01 单卡批准、H03 重复决策幂等、H10 挂起断连/差量重连、H11 刷新重建/双击防重。
 *
 * 端口段 18730/18799/18801、Redis DB 11（统一 `support/harness.ts` 按 `playwright.hgta.config.ts`
 * 提供的 `E2E_*` env 自起自收，RUN_DIR 独立、不与别路共用
 * RUN_DIR/pid 台账）；桩的会话指纹 = 首条 user 消息，故每条提示词都带唯一字母后缀。
 */
import { expect, test, type APIRequestContext, type Page } from '@playwright/test'
import {
  openPath,
  sendMessage,
  until,
  waitRoundSettled
} from './support/helpers'
import {
  apiGet,
  apiPostRaw,
  currentRun,
  sidOf,
  uniq,
  type CurrentRun
} from './support/hgta'

// ── 通用夹具 ────────────────────────────────────────────────────────────────

function createTaskPromptForTitle(title: string): string {
  return `tool=create_task&args=${JSON.stringify({
    title,
    defCodes: ['CURRENCY'],
    conditions: {},
    openWizard: false
  })}`
}

async function tasksWithTitle(request: APIRequestContext, title: string): Promise<Array<{ id: number; title?: string }>> {
  const page = await apiGet<{ content?: Array<{ task?: { id: number; title?: string } }> }>(
    request,
    '/api/tasks?page=0&size=200'
  )
  return (page.content ?? []).map((row) => row.task).filter((task): task is { id: number; title?: string } =>
    !!task && task.title === title)
}

function gate(page: Page) {
  return page.locator('[data-testid="hitl-gate"]')
}

async function stopViaUi(page: Page): Promise<void> {
  const stop = page.locator('[data-testid="stop-btn"]')
  await expect(stop).toBeVisible({ timeout: 20_000 })
  const cancelResponse = page.waitForResponse((response) =>
    response.request().method() === 'POST' && response.url().includes('/api/ai/cancel/'), { timeout: 20_000 })
  await stop.click()
  expect((await cancelResponse).ok()).toBe(true)
}

async function assertCancelled(request: APIRequestContext, runId: string, sid: string): Promise<void> {
  await until(async () => {
    const detail = await apiGet<{ snapshot?: { status?: string } }>(request, `/api/ai/runs/${encodeURIComponent(runId)}`)
    return detail.snapshot?.status === 'CANCELLED'
  }, 20_000, 'run CANCELLED')
  const pending = await apiGet<Array<{ status?: string }>>(request, `/api/ai/pending/${encodeURIComponent(runId)}`)
  for (const entry of pending) expect(String(entry.status)).not.toBe('PENDING')
  const after = await currentRun(request, sid)
  expect(after.found ? String(after.snapshotStatus) : 'NOT_FOUND').not.toBe('SUSPENDED')
}

function gateButton(page: Page, name: string) {
  return gate(page).getByRole('button', { name, exact: true })
}

/** 快照里的当前挂起条目（按工具名取第一条未决）。 */
function pendingOf(run: CurrentRun, name: string): Record<string, unknown> | undefined {
  return (run.pendingEntries ?? []).find((entry) => entry.name === name)
}

// ── H-01 单卡批准 → 真实执行 ────────────────────────────────────────────────

test.describe('@stub H HITL 确认门（批③ 剩余条）', () => {
  test('E2E-H01 单卡批准：任务真实创建 + 卡转只读「已批准」', async ({ page, request }) => {
    const title = `E2E-HGTA-H01-${uniq()}`
    await openPath(page, '/tasks')
    await sendMessage(page, createTaskPromptForTitle(title))
    await expect(gate(page)).toBeVisible({ timeout: 40_000 })

    const sid = await sidOf(page)
    const before = await currentRun(request, sid)
    expect(before.found).toBe(true)
    expect(before.snapshotStatus).toBe('SUSPENDED')
    const runId = String(before.runId ?? '')
    expect(runId.length).toBeGreaterThan(0)
    const entry = pendingOf(before, 'create_task')
    expect(entry).toBeTruthy()
    const toolCallId = String(entry?.toolCallId ?? '')
    expect(entry?.req).toBe(true)
    expect(entry?.kind).toBe('CONFIRM')

    // 批准前零任务新增
    expect(await tasksWithTitle(request, title)).toHaveLength(0)

    await gateButton(page, '批准').click()
    await expect(gate(page)).toHaveCount(0, { timeout: 20_000 })

    await until(async () => (await tasksWithTitle(request, title)).length === 1, 30_000, 'create_task 新建任务恰一次')
    expect(await tasksWithTitle(request, title)).toHaveLength(1)
    // 批准后宿主链继续进入导出页选择定义表单；验证任务创建后点击页面停止按钮（前端自行 cancel），
    // 再用 API 断言取消收敛，最后等 UI 收敛（不等待自然 DONE）。
    await stopViaUi(page)
    await assertCancelled(request, runId, sid)
    await waitRoundSettled(page, 30_000)

    // 卡转只读「已批准」，且不再有待决按钮
    await expect(page.locator(`[data-testid="ro-badge-${toolCallId}"]`)).toHaveText(/已批准/, { timeout: 20_000 })
    await expect(page.locator(`[data-testid="ro-body-${toolCallId}"]`)).toHaveCount(1)
    await expect(gateButton(page, '批准')).toHaveCount(0)
  })

  // ── H-03 重复决策幂等（API 层：两次同 toolCallId） ───────────────────────

  test('E2E-H03 重复决策幂等：二次同 toolCallId 冲突 409 且不二次执行', async ({ page, request }) => {
    const title = `E2E-HGTA-H03-${uniq()}`
    await openPath(page, '/tasks')
    await sendMessage(page, createTaskPromptForTitle(title))
    await expect(gate(page)).toBeVisible({ timeout: 40_000 })

    const sid = await sidOf(page)
    const run = await currentRun(request, sid)
    const entry = pendingOf(run, 'create_task')
    const runId = String(run.runId ?? '')
    const toolCallId = String(entry?.toolCallId ?? '')
    expect(runId).not.toBe('')
    expect(toolCallId).not.toBe('')

    const first = await apiPostRaw(request, '/api/ai/confirm', { runId, toolCallId, approved: true })
    expect(first.status).toBe(200)
    expect(first.json.accepted).toBe(true)
    expect(first.json.duplicate).toBe(false)
    expect(first.json.approved).toBe(true)
    expect(first.json.status).toBe('APPROVED')

    // 裁决落库后由挂起线程异步执行 ⇒ executed 用台账轮询取（不在响应瞬间断言）
    await until(async () => {
      const pendings = await apiGet<Array<Record<string, unknown>>>(request, `/api/ai/pending/${runId}`)
      return pendings.some((item) => item.toolCallId === toolCallId && item.executed === true)
    }, 30_000, '决策已执行（executed=true）')

    const second = await apiPostRaw(request, '/api/ai/confirm', { runId, toolCallId, approved: true })
    expect(second.status).toBe(409)
    expect(JSON.stringify(second.json)).toContain('DUPLICATE_TOOL_CALL_ID')

    // 台账计数不变：仍只有 1 个新建任务（重复决策不二次执行）
    await until(async () => (await tasksWithTitle(request, title)).length === 1, 30_000, '唯一新建任务')

    // 重复决策后台账仍只记一次执行（状态只前进一步）
    const ledger = await apiGet<Array<Record<string, unknown>>>(request, `/api/ai/pending/${runId}`)
    const decided = ledger.find((item) => item.toolCallId === toolCallId)
    expect(decided?.status).toBe('APPROVED')

    // 纯 API 批准后 HEAD 宿主链仍会继续进入 navigate_to/选择定义表单（openWizard=false 不能跳过）；
    // 本页不会自动感知他端决策去驱动宿主链，故在刷新前按 API 语义显式取消并断言取消收敛。
    const cancelled = await apiPostRaw(request, `/api/ai/cancel/${encodeURIComponent(runId)}`, {})
    expect(cancelled.status).toBe(200)
    expect(cancelled.json.cancelled).toBe(true)
    await until(async () => {
      const detail = await apiGet<{ snapshot?: { status?: string } }>(
        request,
        `/api/ai/runs/${encodeURIComponent(runId)}`
      )
      return detail.snapshot?.status === 'CANCELLED'
    }, 20_000, 'run CANCELLED')
    await until(async () => {
      const pendings = await apiGet<Array<{ status?: string }>>(request, `/api/ai/pending/${runId}`)
      return pendings.every((item) => String(item.status) !== 'PENDING')
    }, 20_000, 'pending 无 PENDING')
    const afterCancel = await currentRun(request, sid)
    expect(afterCancel.found ? String(afterCancel.snapshotStatus) : 'NOT_FOUND').not.toBe('SUSPENDED')

    // 他端（API）决策后本页签不自行感知 ⇒ 真刷新按快照重建为只读「已批准」，任务仍只 1 个
    await page.reload({ waitUntil: 'domcontentloaded' })
    await expect(page.locator('[data-testid="composer-input"]')).toBeVisible({ timeout: 30_000 })
    await expect(page.locator(`[data-testid="ro-badge-${toolCallId}"]`)).toHaveText(/已批准/, { timeout: 40_000 })
    await expect(page.locator('[data-testid="hitl-gate"]')).toHaveCount(0)
    expect(await tasksWithTitle(request, title)).toHaveLength(1)
  })

  // E2E-H04 / E2E-H08 已退役（第八版 I-8-1）：二者依赖 stub `multi-card=3/2` 在同一轮下发多张
  // `create_task` 卡；当前后端 `SpToolCallingManager` AR-03 规定同一轮只允许创建一次任务，
  // 第二次 `create_task` 结算为 `CREATE_TASK_TURN_LIMIT` 被拒，当前没有多卡模型触发面。
  // 不恢复已退场的假 `start_export`，也不把多卡语义降级成单卡测试冒充保留。
  // E2E-H05 / E2E-H06 / E2E-H07 已退役：三者分别依赖旧导出确认工具的九项预检摘要、
  // 类型不匹配预检失败与 scope 披露差异；当前活跃 DANGER 模型工具 create_task 没有对应预检/披露面，
  // 不以假场景替代。

  // ── H-10 挂起即断连 + 决策后差量重连 ────────────────────────────────────

  test('E2E-H10 挂起即断连：浏览器侧 SSE 流在挂起处结束，决策后按 lastSeq 差量重连并续写原气泡', async ({ page, request }) => {
    // 观察器只读：把页面里真实 SSE 流的结束时刻记下来（不改产品、不改请求）
    await page.addInitScript(() => {
      const store = { streams: [] as Array<{ url: string; ended: boolean; chunks: number; error?: string }> }
      ;(window as unknown as { __hgtaStreams: typeof store }).__hgtaStreams = store
      const original = window.fetch.bind(window)
      window.fetch = async (input: RequestInfo | URL, init?: RequestInit): Promise<Response> => {
        const res = await original(input as RequestInfo, init)
        const url = typeof input === 'string' ? input : input instanceof URL ? input.href : input.url
        if (!(res.headers.get('content-type') ?? '').includes('text/event-stream') || !res.body) return res
        const record: { url: string; ended: boolean; chunks: number; error?: string } = { url, ended: false, chunks: 0 }
        store.streams.push(record)
        const reader = res.body.getReader()
        const stream = new ReadableStream<Uint8Array>({
          start(controller) {
            const pump = async (): Promise<void> => {
              try {
                for (;;) {
                  const { done, value } = await reader.read()
                  if (done) {
                    record.ended = true
                    controller.close()
                    return
                  }
                  record.chunks += 1
                  controller.enqueue(value)
                }
              } catch (error) {
                record.error = String(error)
                try {
                  controller.error(error)
                } catch {
                  /* 已关闭 */
                }
              }
            }
            void pump()
          },
          cancel(reason) {
            record.ended = true
            void reader.cancel(reason)
          }
        })
        return new Response(stream, { status: res.status, statusText: res.statusText, headers: res.headers })
      }
    })

    await openPath(page, '/tasks')

    const reattachUrls: string[] = []
    page.on('request', (req) => {
      // 恢复/存活探针 `?probe=1` 不是 SSE 重连；与 10-srp R06 同口径排除。
      if (req.url().includes('/api/ai/events/') && !req.url().includes('probe=1')) reattachUrls.push(req.url())
    })

    const title = `E2E-HGTA-H10-${uniq()}`
    await sendMessage(page, createTaskPromptForTitle(title))
    await expect(gate(page)).toBeVisible({ timeout: 40_000 })
    const sid = await sidOf(page)
    const pendingRun = await currentRun(request, sid)
    const runId = String(pendingRun.runId ?? '')
    expect(runId.length).toBeGreaterThan(0)

    // 断连证据：chat 的 SSE 流已经在浏览器侧读到 EOF，而卡还在等用户（挂起即收流）
    await until(
      async () => page.evaluate(() => {
        const store = (window as unknown as { __hgtaStreams?: { streams: Array<{ url: string; ended: boolean }> } }).__hgtaStreams
        return (store?.streams ?? []).some((item) => item.url.includes('/api/ai/chat') && item.ended === true)
      }),
      20_000,
      'chat SSE 流结束（挂起即断连）'
    )
    await expect(gate(page)).toBeVisible()
    // 挂起期间流已结束：不会有迟到帧再往原连接里写
    const streamSnapshot = await page.evaluate(() => {
      const store = (window as unknown as { __hgtaStreams?: { streams: Array<{ url: string; ended: boolean }> } }).__hgtaStreams
      return (store?.streams ?? []).map((item) => ({ url: item.url, ended: item.ended }))
    })
    expect(streamSnapshot.filter((item) => item.url.includes('/api/ai/chat') && item.ended).length).toBe(1)

    // 决策前的原气泡与已收字数
    const bubbleId = await page.locator('[data-testid^="msg-bubble-"].w-full').last().getAttribute('data-testid')
    expect(bubbleId).toBeTruthy()
    const beforeText = await page.locator(`[data-testid="${bubbleId}"]`).innerText()

    await gateButton(page, '批准').click()

    // 差量重连：决策后走 GET /api/ai/events/{runId}?lastSeq=…（带序号 = 差量，不是全量回放）
    await until(async () => reattachUrls.length > 0, 20_000, '决策后重连')
    expect(reattachUrls.some((url) => /\/api\/ai\/events\/[^?]+/.test(url))).toBe(true)
    expect(reattachUrls.every((url) => url.includes('lastSeq='))).toBe(true)
    // 差量口径：lastSeq > 0（已收过帧才可能带非零序号；全量回放会带 0）
    const lastSeqs = reattachUrls.map((url) => Number(/lastSeq=(\d+)/.exec(url)?.[1] ?? '-1'))
    expect(lastSeqs.every((seq) => seq > 0)).toBe(true)

    // 批准后任务真实创建，宿主链继续进入导出页选择定义表单（真实等待态）；
    // 不等待自然 DONE，验证新建任务恰 1 个后显式取消并断言取消收敛。
    await until(async () => (await tasksWithTitle(request, title)).length === 1, 30_000, 'create_task 新建任务恰一次')
    expect(await tasksWithTitle(request, title)).toHaveLength(1)
    await until(async () => {
      const now = await currentRun(request, sid)
      return now.found && String(now.snapshotStatus) === 'SUSPENDED'
    }, 30_000, '批准后宿主表单等待态')
    await stopViaUi(page)
    await assertCancelled(request, runId, sid)
    await waitRoundSettled(page, 30_000)

    // 续写原气泡（同一 data-testid 仍在，且文本不丢）
    const bubble = page.locator(`[data-testid="${bubbleId}"]`)
    await expect(bubble).toHaveCount(1)
    const afterText = await bubble.innerText()
    expect(afterText.length).toBeGreaterThanOrEqual(beforeText.length)
    expect(afterText).not.toBe('')
  })

  // ── H-11 卡快照重建 ─────────────────────────────────────────────────────

  test('E2E-H11 刷新后卡快照重建：只对已发帧的未决条目建卡，重建后决策仍真实执行', async ({ page, request }) => {
    const title = `E2E-HGTA-H11-${uniq()}`
    await openPath(page, '/tasks')
    await sendMessage(page, createTaskPromptForTitle(title))
    await expect(gate(page)).toBeVisible({ timeout: 40_000 })

    const sid = await sidOf(page)
    const before = await currentRun(request, sid)
    const runId = String(before.runId ?? '')
    expect(runId.length).toBeGreaterThan(0)
    const expected = (before.pendingEntries ?? []).filter(
      (entry) =>
        entry.req === true
        && entry.entryStatus === 'PENDING'
        && ['CONFIRM', 'FRONTEND'].includes(String(entry.kind))
    )
    expect(expected.length).toBe(1)
    const toolCallId = String(expected[0]?.toolCallId ?? '')

    // 真刷新：卡由 /runs/current 快照重建（不是浏览器内存里那张）
    await page.reload({ waitUntil: 'domcontentloaded' })
    await expect(page.locator('[data-testid="composer-input"]')).toBeVisible({ timeout: 30_000 })
    await expect(gate(page)).toHaveCount(expected.length, { timeout: 40_000 })
    // kind 三值按真值过滤：CONFIRM 才画成确认门（BACKEND/FRONTEND 不冒充）
    await expect(page.locator(`[data-testid="card-title-${toolCallId}"]`)).toBeVisible()
    await expect(page.locator(`[data-testid="card-status-${toolCallId}"]`)).toHaveAttribute('data-state', 'pending')
    // 重建的卡不能是"一点即发"：批准按钮此刻必须可点但要求真实决策
    await gateButton(page, '批准').click()
    await expect(gate(page)).toHaveCount(0, { timeout: 20_000 })

    await until(async () => (await tasksWithTitle(request, title)).length === 1, 30_000, '重建后仅执行一次')
    expect(await tasksWithTitle(request, title)).toHaveLength(1)
    // 批准后宿主链继续进入导出页选择定义表单；验证任务创建后点击页面停止按钮（前端自行 cancel），
    // 再用 API 断言取消收敛，最后等 UI 收敛（不等待自然 DONE）。
    await stopViaUi(page)
    await assertCancelled(request, runId, sid)
    await waitRoundSettled(page, 30_000)
    // 已决卡不被补发帧复活：刷新后 + 决策后都不再出现待决门
    await expect(gate(page)).toHaveCount(0)
  })
})
