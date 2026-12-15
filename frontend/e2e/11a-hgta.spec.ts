/**
 * 批③ 11a · H 域（HITL 确认门）
 *
 * 蓝本：docs/research/设计-真机E2E用例全集-2026-10-23.md §2.4。
 * 批① 已覆盖 H-02（拒绝零执行）/ H-09（不可撤销复选框），本文件做其余 H 条。
 *
 * 端口段 18730/18799/18801、Redis DB 11（统一 `support/harness.ts` 按 `playwright.hgta.config.ts`
 * 提供的 `E2E_*` env 自起自收，RUN_DIR 独立、不与别路共用
 * RUN_DIR/pid 台账）；桩的会话指纹 = 首条 user 消息，故每条提示词都带唯一字母后缀。
 */
import { aiRequestOptions, newAiSession } from './support/ai-identity'
import { expect, test, type APIRequestContext, type Page } from '@playwright/test'
import {
  confirmCard,
  openConversationStream,
  submitFrontendToolResult,
  type ConversationStreamHandle,
  type SemanticFrame
} from './support/conversation'
import {
  E2E_DEF_CODE,
  openPath,
  runStatus,
  sendMessage,
  until,
  waitRoundSettled
} from './support/helpers'
import {
  API,
  apiGet,
  apiPost,
  apiPostRaw,
  chatFrames,
  currentRun,
  sidOf,
  uniq,
  type CurrentRun
} from './support/hgta'

const DEF = E2E_DEF_CODE

interface JobView {
  id: number
  jobType: string
  status: string
}

// ── 通用夹具 ────────────────────────────────────────────────────────────────

/** 造一个停在选择步、已选当前税种定义的导出任务（宿主选择卡 → 启动卡的起点）。 */
async function createExportStepTask(request: APIRequestContext): Promise<number> {
  const task = await apiPost<{ id: number }>(request, '/api/tasks', { type: 'EXPORT', title: `E2E-HGTA-${uniq()}` })
  await apiPost(request, `/api/tasks/${task.id}/select-defs`, { defCodes: [DEF] })
  return task.id
}

async function jobsOf(request: APIRequestContext, taskId: number, type: string): Promise<JobView[]> {
  const all = await apiGet<JobView[]>(request, `/api/tasks/${taskId}/jobs`)
  return all.filter((job) => job.jobType === type)
}

function gate(page: Page) {
  return page.locator('[data-testid="export-filter-inline"]')
    .filter({ has: page.locator('[data-testid="gf-submit"]') })
}

const GATE_BUTTON_TESTIDS: Record<string, string> = {
  '批准': 'gf-submit',
  '拒绝': 'gf-cancel'
}

function gateButton(page: Page, name: string) {
  const testId = GATE_BUTTON_TESTIDS[name]
  if (!testId) throw new Error(`未知确认卡按钮：${name}`)
  return gate(page).locator(`[data-testid="${testId}"]`)
}

/** 导航 → 宿主配置选择卡 → host-start-export 启动确认卡。 */
async function startExportGate(page: Page, taskId: number, marker: string): Promise<void> {
  await openPath(page, '/tasks')
  await expect(page.locator('main').getByRole('heading', { name: '任务中心', exact: true })).toBeVisible({ timeout: 30_000 })
  await sendMessage(page, `导出向导 任务 ${taskId} ${marker}`)
  const form = page.locator('[data-testid^="gf-form-"]').filter({ has: page.locator('[data-testid="gf-submit"]') }).last()
  await expect(form).toBeVisible({ timeout: 60_000 })
  const selection = form.locator('[data-testid="gf-selection-defCodes"]')
  await expect(selection).toBeVisible({ timeout: 60_000 })
  const targetRow = selection.locator('.el-table__row').filter({ hasText: DEF })
  await expect(targetRow).toBeVisible()
  await expect(targetRow.locator('input[type="checkbox"]')).toBeChecked()
  await form.locator('[data-testid="gf-submit"]').click()
  await expect(gate(page)).toBeVisible({ timeout: 60_000 })
}

/** 快照里的当前挂起条目（按工具名取第一条未决）。 */
function pendingOf(run: CurrentRun, name: string): Record<string, unknown> | undefined {
  return (run.pendingEntries ?? []).find((entry) => entry.name === name)
}

async function waitForFrame(
  stream: ConversationStreamHandle,
  predicate: (frame: SemanticFrame) => boolean,
  label: string
): Promise<SemanticFrame> {
  try {
    await until(async () => stream.frames.some(predicate), 60_000, label)
    const frame = stream.frames.find(predicate)
    if (!frame) throw new Error(`${label}：帧不存在`)
    return frame
  } finally {
    stream.close()
  }
}

/** API 版宿主链：导航回灌 → 选择卡回灌 → host-start-export confirm_request。 */
async function createHostExportGate(
  request: APIRequestContext,
  taskId: number,
  marker: string
): Promise<{ sid: string; runId: string; frame: SemanticFrame }> {
  const sid = await newAiSession(API)
  const navigation = await chatFrames(request, {
    sessionId: sid,
    message: `导出向导 任务 ${taskId} ${marker}`,
    context: { page: 'tasks', taskType: 'EXPORT', step: 'SELECT_DEFS', taskId }
  })
  expect(navigation.status).toBe(200)
  const runId = String(navigation.frames.find((frame) => frame.type === 'start')?.runId ?? '')
  const navigationFrame = navigation.frames.find(
    (frame) => frame.type === 'frontend_tool_request' && frame.name === 'navigate_to'
  )
  const navigationCallId = String(navigationFrame?.toolCallId ?? '')
  const executionToken = String(navigationFrame?.executionToken ?? '')
  expect(runId).not.toBe('')
  expect(navigationCallId).not.toBe('')
  expect(executionToken).not.toBe('')
  const navigationResult = await submitFrontendToolResult(API, {
    runId,
    toolCallId: navigationCallId,
    result: JSON.stringify({ ok: true, page: 'export', taskId }),
    outcome: 'ok',
    executionToken,
    claimantId: `hgta-${uniq()}`
  })
  expect(navigationResult.status).toBe(200)
  expect(navigationResult.body.accepted).toBe(true)

  const selectionStream = openConversationStream(API, sid, { cursor: 0, expectedRunId: runId, timeoutMs: 90_000 })
  const selectionFrame = await waitForFrame(
    selectionStream,
    (frame) => frame.type === 'frontend_tool_request' && frame.name === 'generative_form',
    '宿主配置选择卡'
  )
  const selectionArgs = (typeof selectionFrame.args === 'string'
    ? JSON.parse(selectionFrame.args)
    : selectionFrame.args) as {
      form?: { fields?: Array<{ options?: Array<{ value?: string; label?: string }> }> }
    }
  const options = selectionArgs.form?.fields?.[0]?.options ?? []
  expect(options.some((option) => option.value === DEF)).toBe(true)
  const selectionResult = await submitFrontendToolResult(API, {
    runId,
    toolCallId: String(selectionFrame.toolCallId ?? ''),
    result: JSON.stringify({
      defCodes: [DEF],
      definitionDisplaySnapshot: options.map((option) => ({
        code: option.value,
        name: option.label,
        level: 'L1',
        description: option.label,
        selected: option.value === DEF
      }))
    }),
    outcome: 'ok'
  })
  expect(selectionResult.status).toBe(200)
  expect(selectionResult.body.accepted).toBe(true)

  const launchStream = openConversationStream(API, sid, { cursor: 0, expectedRunId: runId, timeoutMs: 90_000 })
  const launchFrame = await waitForFrame(
    launchStream,
    (frame) => frame.type === 'confirm_request'
      && String(frame.toolCallId ?? '').startsWith('host-start-export-'),
    'host-start-export 启动卡'
  )
  return { sid, runId, frame: launchFrame }
}

// ── H-01 单卡批准 → 真实执行 ────────────────────────────────────────────────

test.describe('@stub H HITL 确认门（批③ 剩余条）', () => {
  test('E2E-H01 单卡批准：作业真实创建 + 文件产出 + 卡转只读「已批准」', async ({ page, request }) => {
    const taskId = await createExportStepTask(request)
    await startExportGate(page, taskId, `批准用例-${uniq()}`)

    const sid = await sidOf(page)
    const before = await currentRun(request, sid)
    expect(before.found).toBe(true)
    expect(before.snapshotStatus).toBe('SUSPENDED')
    const entry = pendingOf(before, 'start_export')
    expect(entry).toBeTruthy()
    const toolCallId = String(entry?.toolCallId ?? '')
    expect(toolCallId).toMatch(/^host-start-export-/)
    // 三真值之一：请求帧确实发过（否则前端不该为它建卡）
    expect(entry?.req).toBe(true)
    expect(entry?.kind).toBe('CONFIRM')
    // 预检通过才进闸门（线上形态无 pass 布尔：pass = 各检查项全过）
    const preflight = entry?.preflight as {
      target?: { taskId?: unknown }
      checks?: Array<{ name: string; pass: boolean }>
      reportHash?: string
    } | null
    // 卡面必须指向真实目标（不是模型口头说的任务）
    expect(String(preflight?.target?.taskId ?? '')).toBe(String(taskId))
    expect(preflight?.checks?.length ?? 0).toBeGreaterThan(3)
    expect(preflight?.checks?.every((check) => check.pass)).toBe(true)
    expect(String(preflight?.reportHash ?? '')).toMatch(/^[0-9a-f]{8,64}$/)

    // 批准前零作业
    expect(await jobsOf(request, taskId, 'EXPORT')).toHaveLength(0)

    await gateButton(page, '批准').click()
    await expect(gate(page)).toHaveCount(0, { timeout: 20_000 })
    await waitRoundSettled(page, 90_000)

    // 真实执行：作业恰好 1 个且跑到终态
    await until(async () => (await jobsOf(request, taskId, 'EXPORT')).length === 1, 30_000, '导出作业创建')
    await until(
      async () => (await jobsOf(request, taskId, 'EXPORT')).every((job) => ['COMPLETED', 'FAILED', 'CANCELLED'].includes(job.status)),
      60_000,
      '导出作业终态'
    )
    expect((await jobsOf(request, taskId, 'EXPORT'))[0]?.status).toBe('COMPLETED')

    // 产出文件真的可下载（不是"作业完成但无产物"）
    const filePath = `/api/tasks/${taskId}/files/${DEF}`
    const file = await request.get(`${API}${filePath}`, aiRequestOptions(filePath))
    expect(file.ok()).toBe(true)
    expect((await file.body()).byteLength).toBeGreaterThan(1000)

    // 卡转只读「已批准」，且不再有待决按钮
    await expect(page.locator(`[data-testid="ro-badge-${toolCallId}"]`)).toHaveText(/已批准/, { timeout: 20_000 })
    await expect(page.locator(`[data-testid="ro-body-${toolCallId}"]`)).toHaveCount(1)
    await expect(gateButton(page, '批准')).toHaveCount(0)
  })

  // ── H-03 重复决策幂等（API 层：两次同 toolCallId） ───────────────────────

  test('E2E-H03 重复决策幂等：二次同卡幂等 ALREADY_SETTLED 且不二次执行', async ({ page, request }) => {
    const taskId = await createExportStepTask(request)
    await startExportGate(page, taskId, `幂等用例-${uniq()}`)

    const sid = await sidOf(page)
    const run = await currentRun(request, sid)
    const entry = pendingOf(run, 'start_export')
    const runId = String(run.runId ?? '')
    const toolCallId = String(entry?.toolCallId ?? '')
    expect(toolCallId).toMatch(/^host-start-export-/)
    const cardId = String(entry?.cardId ?? '')
    const expectedVersion = Number(entry?.cardVersion ?? 0)
    expect(runId).not.toBe('')
    expect(toolCallId).not.toBe('')
    expect(cardId).not.toBe('')
    expect(expectedVersion).toBeGreaterThan(0)

    const first = await apiPostRaw(request, '/api/ai/confirm', {
      conversationId: sid,
      runId,
      cardId,
      decision: 'APPROVE',
      expectedVersion
    })
    expect(first.status).toBe(202)
    expect(first.json.outcome).toBe('APPROVED')
    expect(first.json.cardId).toBe(cardId)
    expect(first.json.cardStatus).toBe('APPROVED')
    const newRunId = String(first.json.newRunId ?? '')
    expect(newRunId).not.toBe('')

    // 裁决落库后由挂起线程异步执行 ⇒ executed 用台账轮询取（不在响应瞬间断言）
    await until(async () => {
      const pendings = await apiGet<Array<Record<string, unknown>>>(request, `/api/ai/pending/${runId}`)
      return pendings.some((item) => item.toolCallId === toolCallId && item.executed === true)
    }, 30_000, '决策已执行（executed=true）')
    // 新 run 创建并受理后，同一卡再次决策返回幂等 ALREADY_SETTLED（不再二次执行）
    await until(async () => {
      const status = await runStatus(request, newRunId)
      return ['DONE', 'FAILED', 'CANCELLED'].includes(status)
    }, 30_000, '批准后的新 run 收敛')

    const second = await apiPostRaw(request, '/api/ai/confirm', {
      conversationId: sid,
      runId,
      cardId,
      decision: 'APPROVE',
      expectedVersion
    })
    expect(second.status).toBe(200)
    expect(second.json.outcome).toBe('ALREADY_SETTLED')
    expect(second.json.cardStatus).toBe('APPROVED')

    // 台账计数不变：仍只有 1 个导出作业（重复决策不二次执行）
    await until(async () => (await jobsOf(request, taskId, 'EXPORT')).length === 1, 30_000, '唯一导出作业')

    // 重复决策后台账仍只记一次执行（状态只前进一步）
    const ledger = await apiGet<Array<Record<string, unknown>>>(request, `/api/ai/pending/${runId}`)
    const decided = ledger.find((item) => item.toolCallId === toolCallId)
    expect(decided?.status).toBe('APPROVED')

    // 决策后挂起收敛（不再有待决条目等待外部）
    await until(async () => {
      const now = await currentRun(request, await sidOf(page))
      return now.awaitingExternal !== true
    }, 30_000, '挂起收敛')

    // 他端（API）决策后本页签不自行感知 ⇒ 真刷新按快照重建为只读「已批准」，作业仍只 1 个
    await page.reload({ waitUntil: 'domcontentloaded' })
    await expect(page.locator('[data-testid="composer-input"]')).toBeVisible({ timeout: 30_000 })
    await expect(page.locator(`[data-testid="ro-badge-${toolCallId}"]`)).toHaveText(/已批准/, { timeout: 40_000 })
    await expect(gate(page)).toHaveCount(0)
    expect(await jobsOf(request, taskId, 'EXPORT')).toHaveLength(1)
  })

  // ── H-05 预检摘要三通道同源（帧 / runs·current / pending） ──────────────

  test('E2E-H05 预检摘要三通道同源：confirm_request 帧 = Snapshot 适配投影 = pending', async ({ request }) => {
    const taskId = await createExportStepTask(request)
    const hosted = await createHostExportGate(request, taskId, `预检同源-${uniq()}`)
    const sid = hosted.sid

    // 通道① confirmation 请求帧（宿主导航与选择回灌后的启动卡）
    const confirmFrame = hosted.frame
    const frameGate = (confirmFrame.gate ?? confirmFrame) as Record<string, unknown>
    const framePreflight = (frameGate.preflight ?? confirmFrame.preflight) as Record<string, unknown> | null
    expect(framePreflight).toBeTruthy()

    // 通道② 会话 Snapshot + pending 详情（runCurrent 适配投影）
    const run = await currentRun(request, sid)
    expect(run.snapshotStatus).toBe('SUSPENDED')
    const entry = pendingOf(run, 'start_export')
    const currentPreflight = entry?.preflight as Record<string, unknown> | null
    expect(currentPreflight).toBeTruthy()

    // 通道③ pending/{runId}（诊断快照：同一条目的另一份原文）
    const pendings = await apiGet<Array<Record<string, unknown>>>(request, `/api/ai/pending/${String(run.runId)}`)
    const pendingEntry = pendings.find((item) => item.name === 'start_export')
    const pendingPreflight = pendingEntry?.preflight as Record<string, unknown> | null
    expect(pendingPreflight).toBeTruthy()

    // 逐值相等：target / checks / impact / reportHash
    expect(currentPreflight).toEqual(framePreflight)
    expect(pendingPreflight).toEqual(framePreflight)
    const checks = (framePreflight?.checks ?? []) as Array<{ name: string; pass: boolean; detail: string }>
    // 预检清单 = 后端 ToolPreflightService 的九项（55e6078 追加 ⑤配置项齐备 / ⑥上传文件齐备 /
    // ⑦目标一致；2026-10-30 起追加 ⑧步骤就绪 / ⑨条件已决定）。顺序即后端产出序。
    expect(checks.map((check) => check.name)).toEqual([
      '任务存在',
      '类型匹配',
      '无在途作业',
      '预检指纹新鲜',
      '配置项齐备',
      '上传文件齐备',
      '目标一致',
      '步骤就绪',
      '条件已决定'
    ])
    expect(checks.every((check) => check.pass)).toBe(true)
    expect(String(framePreflight?.impact ?? '')).toContain('将导出 1 个配置定义')
    expect(String(framePreflight?.reportHash ?? '')).toMatch(/^[0-9a-f]{8,64}$/)
    const target = framePreflight?.target as { taskId?: number; type?: string; status?: string } | undefined
    expect(target?.taskId).toBe(taskId)
    expect(target?.type).toBe('EXPORT')
    // reportHash 绑定：同一份预检结论 ⇒ 三通道同号
    expect(pendingPreflight?.reportHash).toBe(currentPreflight?.reportHash)
    expect(framePreflight?.reportHash).toBe(currentPreflight?.reportHash)

    // 收尾：拒绝，让挂起轮收敛，避免污染后续（同一 Redis DB 下的孤儿挂起）
    await confirmCard({
      base: API,
      conversationId: sid,
      runId: String(run.runId),
      toolCallId: String(entry?.toolCallId ?? ''),
      cardId: String(entry?.cardId ?? ''),
      expectedVersion: Number(entry?.cardVersion ?? 0) || undefined,
      decision: 'REJECT'
    })
  })

  // ── H-10 挂起即断连 + 决策后差量重连 ────────────────────────────────────

  test('E2E-H10 挂起即断连：浏览器侧 SSE 流在挂起处结束，决策后按 cursor 差量重连并续写原气泡', async ({ page, request }) => {
    // 观察器只读：把页面里真实 SSE 流的结束时刻记下来（不改产品、不改请求）
    await page.addInitScript(() => {
      const store = { streams: [] as Array<{ url: string; ended: boolean; chunks: number; error?: string }> }
      ;(window as unknown as { __hgtaStreams: typeof store }).__hgtaStreams = store
      const original = window.fetch.bind(window)
      window.fetch = async (input: RequestInfo | URL, init?: RequestInit): Promise<Response> => {
        const res = await original(input as RequestInfo, init)
        const url = typeof input === 'string' ? input : input instanceof URL ? input.href : input.url
        if (!(res.headers.get('content-type') ?? '').includes('text/event-stream') || !res.body) return res
        const record = { url, ended: false, chunks: 0 }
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

    const taskId = await createExportStepTask(request)

    const reattachUrls: string[] = []
    page.on('request', (req) => {
      if (req.url().includes('/api/ai/conversations/') && req.url().includes('/stream')) {
        reattachUrls.push(req.url())
      }
    })

    await startExportGate(page, taskId, `断连-${uniq()}`)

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

    // 挂起卡宿主身份（与 H01/H03/H11 一致）
    const sid = await sidOf(page)
    const pendingRun = await currentRun(request, sid)
    const pendingEntry = pendingOf(pendingRun, 'start_export')
    expect(String(pendingEntry?.toolCallId ?? '')).toMatch(/^host-start-export-/)

    // 决策前的原气泡与已收字数
    const bubbleId = await page.locator('[data-testid^="msg-bubble-"].w-full').last().getAttribute('data-testid')
    expect(bubbleId).toBeTruthy()
    const beforeText = await page.locator(`[data-testid="${bubbleId}"]`).innerText()

    // 批准前重连基线：导航/选择卡阶段可能已产生重连，批准后的断言只看新增切片
    const reattachBaseline = reattachUrls.length

    await gateButton(page, '批准').click()
    await waitRoundSettled(page, 90_000)

    // 差量重连：决策后必须新增 stream 重连；只对批准后的新增切片断言（带序号 = 差量，不是全量回放）
    await until(async () => reattachUrls.length > reattachBaseline, 20_000, '决策后重连')
    const decisionReattachUrls = reattachUrls.slice(reattachBaseline)
    expect(decisionReattachUrls.length).toBeGreaterThan(0)
    expect(decisionReattachUrls.some((url) => /\/api\/ai\/conversations\/[^/]+\/stream/.test(url))).toBe(true)
    expect(decisionReattachUrls.every((url) => url.includes('cursor='))).toBe(true)
    expect(decisionReattachUrls.every((url) => url.includes('expectedVersion='))).toBe(true)
    // 差量口径：cursor > 0（已收过帧才可能带非零序号；全量回放会带 0）
    const cursors = decisionReattachUrls.map((url) => Number(/[?&]cursor=(\d+)/.exec(url)?.[1] ?? '-1'))
    expect(cursors.every((seq) => seq > 0)).toBe(true)

    // 新增重连后的正文续写证据：同一原气泡文本必须继续增长，而不是保持原样
    const bubble = page.locator(`[data-testid="${bubbleId}"]`)
    await expect(bubble).toHaveCount(1)
    await until(async () => (await bubble.innerText()).length > beforeText.length, 20_000, '重连后原气泡正文续写')
    const afterText = await bubble.innerText()
    expect(afterText.length).toBeGreaterThan(beforeText.length)
    expect(afterText).not.toBe('')
  })

  // ── H-11 卡快照重建 ─────────────────────────────────────────────────────

  test('E2E-H11 刷新后卡快照重建：只对已发帧的未决条目建卡，重建后决策仍真实执行', async ({ page, request }) => {
    const taskId = await createExportStepTask(request)
    await startExportGate(page, taskId, `重建-${uniq()}`)

    const sid = await sidOf(page)
    const before = await currentRun(request, sid)
    const expected = (before.pendingEntries ?? []).filter(
      (entry) =>
        entry.req === true
        && entry.entryStatus === 'PENDING'
        && ['CONFIRM', 'FRONTEND'].includes(String(entry.kind))
    )
    expect(expected.length).toBe(1)
    const toolCallId = String(expected[0]?.toolCallId ?? '')
    expect(toolCallId).toMatch(/^host-start-export-/)

    // 真刷新：卡由会话 Snapshot（pendingCards）重建（不是浏览器内存里那张）
    await page.reload({ waitUntil: 'domcontentloaded' })
    await expect(page.locator('[data-testid="composer-input"]')).toBeVisible({ timeout: 30_000 })
    await expect(gate(page)).toHaveCount(expected.length, { timeout: 40_000 })
    // kind 三值按真值过滤：CONFIRM 才画成确认门（BACKEND/FRONTEND 不冒充）
    await expect(page.locator(`[data-testid="card-title-${toolCallId}"]`)).toBeVisible()
    await expect(page.locator(`[data-testid="card-status-${toolCallId}"]`)).toHaveAttribute('data-state', 'pending')
    // 重建的卡不能是"一点即发"：批准按钮此刻必须可点但要求真实决策
    await gateButton(page, '批准').click()
    await expect(gate(page)).toHaveCount(0, { timeout: 20_000 })
    await waitRoundSettled(page, 90_000)

    await until(async () => (await jobsOf(request, taskId, 'EXPORT')).length === 1, 30_000, '重建后仅执行一次')
    expect(await jobsOf(request, taskId, 'EXPORT')).toHaveLength(1)
    // 已决卡不被补发帧复活：刷新后 + 决策后都不再出现待决门
    await expect(gate(page)).toHaveCount(0)
  })
})
