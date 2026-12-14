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
import { newAiSession } from './support/ai-identity'
import { expect, test, type APIRequestContext, type Page } from '@playwright/test'
import { confirmCard, conversationFrames } from './support/conversation'
import {
  openApp,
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
  stubRequestsFor,
  uniq,
  type CurrentRun
} from './support/hgta'

const DEF = 'CURRENCY'

interface JobView {
  id: number
  jobType: string
  status: string
}

// ── 通用夹具 ────────────────────────────────────────────────────────────────

/** 造一个停在 EXPORT 步、已选 CURRENCY 的导出任务（start_export 的披露上下文 = task:EXPORT/EXPORT）。 */
async function createExportStepTask(request: APIRequestContext): Promise<number> {
  const task = await apiPost<{ id: number }>(request, '/api/tasks', { type: 'EXPORT', title: `E2E-HGTA-${uniq()}` })
  await apiPost(request, `/api/tasks/${task.id}/select-defs`, { defCodes: [DEF] })
  const res = await request.put(`${API}/api/tasks/${task.id}/step`, { data: { step: 'EXPORT' } })
  if (!res.ok()) throw new Error(`PUT step => HTTP ${res.status()}`)
  return task.id
}

/** 停在导入「上传配置」步的任务（导入类任务的另一条腿，用来造"类型不匹配"的预检失败）。 */
async function createImportAtUpload(request: APIRequestContext): Promise<number> {
  const task = await apiPost<{ id: number }>(request, '/api/tasks', { type: 'IMPORT', title: `E2E-HGTA-IMP-${uniq()}` })
  await apiPost(request, `/api/tasks/${task.id}/select-defs`, { defCodes: [DEF] })
  return task.id
}

async function jobsOf(request: APIRequestContext, taskId: number, type: string): Promise<JobView[]> {
  const all = await apiGet<JobView[]>(request, `/api/tasks/${taskId}/jobs`)
  return all.filter((job) => job.jobType === type)
}

function gate(page: Page) {
  return page.locator('[data-testid="hitl-gate"]')
}

function gateButton(page: Page, name: string) {
  return gate(page).getByRole('button', { name, exact: true })
}

async function openExportStep(page: Page, taskId: number): Promise<void> {
  await openPath(page, `/export?taskId=${taskId}`)
  await expect(page.locator('footer')).toContainText('task:EXPORT/EXPORT', { timeout: 30_000 })
}

async function openPublishStep(page: Page, taskId: number): Promise<void> {
  await openPath(page, `/import?taskId=${taskId}`)
  await expect(page.locator('footer')).toContainText('task:IMPORT/PUBLISH', { timeout: 30_000 })
}

/** 本轮真的披露给模型的工具名（上游请求原文里的 tools[]）。 */
function toolNamesOf(body: Record<string, unknown>): string[] {
  const tools = Array.isArray(body.tools) ? (body.tools as Array<{ function?: { name?: string } }>) : []
  return tools.map((tool) => tool?.function?.name ?? '').filter((name) => name.length > 0)
}

/** 快照里的当前挂起条目（按工具名取第一条未决）。 */
function pendingOf(run: CurrentRun, name: string): Record<string, unknown> | undefined {
  return (run.pendingEntries ?? []).find((entry) => entry.name === name)
}

// ── H-01 单卡批准 → 真实执行 ────────────────────────────────────────────────

test.describe('@stub H HITL 确认门（批③ 剩余条）', () => {
  test('E2E-H01 单卡批准：作业真实创建 + 文件产出 + 卡转只读「已批准」', async ({ page, request }) => {
    const taskId = await createExportStepTask(request)
    await openExportStep(page, taskId)
    await sendMessage(page, `start_export 任务 ${taskId} 批准用例-${uniq()}`)

    await expect(gate(page)).toBeVisible({ timeout: 40_000 })
    // 卡面必须指向真实目标（不是模型口头说的任务）
    await expect(page.locator('[data-testid="gate-rows"]')).toContainText(String(taskId))

    const sid = await sidOf(page)
    const before = await currentRun(request, sid)
    expect(before.found).toBe(true)
    expect(before.snapshotStatus).toBe('SUSPENDED')
    const entry = pendingOf(before, 'start_export')
    expect(entry).toBeTruthy()
    const toolCallId = String(entry?.toolCallId ?? '')
    // 三真值之一：请求帧确实发过（否则前端不该为它建卡）
    expect(entry?.req).toBe(true)
    expect(entry?.kind).toBe('CONFIRM')
    // 预检通过才进闸门（线上形态无 pass 布尔：pass = 各检查项全过）
    const preflight = entry?.preflight as { checks?: Array<{ name: string; pass: boolean }>; reportHash?: string } | null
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
    const file = await request.get(`${API}/api/tasks/${taskId}/files/${DEF}`)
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
    await openExportStep(page, taskId)
    await sendMessage(page, `start_export 任务 ${taskId} 幂等用例-${uniq()}`)
    await expect(gate(page)).toBeVisible({ timeout: 40_000 })

    const sid = await sidOf(page)
    const run = await currentRun(request, sid)
    const entry = pendingOf(run, 'start_export')
    const runId = String(run.runId ?? '')
    const toolCallId = String(entry?.toolCallId ?? '')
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
    await expect(page.locator('[data-testid="hitl-gate"]')).toHaveCount(0)
    expect(await jobsOf(request, taskId, 'EXPORT')).toHaveLength(1)
  })

  // ── H-04 多卡逐卡决策 ───────────────────────────────────────────────────

  test('E2E-H04 多卡逐卡决策：整批 park 前公布（全部 req=true）、逐卡决策、全决前仍挂起全决后解除', async ({ page, request }) => {
    const taskId = await createExportStepTask(request)
    await openExportStep(page, taskId)
    const resumeRequests: string[] = []
    page.on('request', (request_) => {
      if (request_.url().includes('/api/ai/conversations/') && request_.url().includes('/stream')) {
        resumeRequests.push(request_.url())
      }
    })
    await sendMessage(page, `start_export 任务 ${taskId} multi-card=3 多卡-${uniq()}`)

    await expect(gate(page).first()).toBeVisible({ timeout: 40_000 })
    const sid = await sidOf(page)
    const run = await currentRun(request, sid)
    const runId = String(run.runId ?? '')
    const confirms = (run.pendingEntries ?? []).filter(
      (entry) => entry.name === 'start_export' && entry.kind === 'CONFIRM' && entry.entryStatus === 'PENDING'
    )
    // 一批三条待决条目（桩一条消息发 3 个 tool_call，id 互异）
    expect(confirms.length).toBe(3)
    expect(new Set(confirms.map((entry) => entry.toolCallId)).size).toBe(3)
    // C1（整批公布）：park 之前把本批**每一张**卡的请求帧都公布并置 req=true ——
    // 不是"决策一张才放一张"。契约来源：`ConfirmGate#publishRequestsForParkedBatch` 类注 C1，
    // 以及 `HumanWaitParkTest#multiCardBatchPublishesEveryRequestBeforeParking`
    // （两张卡 req 均为 true、两条 confirm_request 都在 park 前归档）。
    expect(confirms.filter((entry) => entry.req === true)).toHaveLength(3)
    const archivedConfirms = (await conversationFrames(API, sid, { limit: 500 }))
      .filter((frame) => frame.type === 'confirm_request')
    expect(archivedConfirms, '整批 3 张卡的请求帧都必须在 park 前公布').toHaveLength(3)
    // 全决前：本轮仍挂起、仍可被发现（停止钮在）—— 此处**不裁决**屏上并排几张卡（呈现面另案）；
    // 逐卡决策靠"每次点一张、台账里恰好收敛一条"来证明。
    await expect(page.locator('[data-testid="stop-btn"]')).toHaveCount(1)
    await until(async () => {
      const now = await currentRun(request, sid)
      return now.snapshotStatus === 'SUSPENDED' && now.awaitingExternal === true
    }, 30_000, '整批公布后本轮挂起（awaitingExternal=true）')

    // 逐卡拒绝（零执行路径）：每点一张只收敛该卡；其余未决 ⇒ 快照仍是 SUSPENDED 且 awaitingExternal=true
    const decidedIds = new Set<string>()
    for (let i = 1; i <= 3; i += 1) {
      await gateButton(page, '拒绝').first().click()
      await until(async () => {
        const now = await currentRun(request, sid)
        const rejected = (now.pendingEntries ?? []).filter(
          (entry) => entry.name === 'start_export' && entry.entryStatus === 'REJECTED'
        )
        rejected.forEach((entry) => decidedIds.add(String(entry.toolCallId)))
        if (decidedIds.size !== i) return false
        const stillPending = (now.pendingEntries ?? []).filter(
          (entry) => entry.name === 'start_export' && entry.entryStatus === 'PENDING'
        )
        if (i < 3) {
          return stillPending.length === 3 - i
            && now.snapshotStatus === 'SUSPENDED' && now.awaitingExternal === true
        }
        return now.awaitingExternal !== true
      }, 40_000, `第 ${i} 张决策落账${i < 3 ? '且本轮仍挂起' : '且本轮解除'}`)
      if (i === 1) {
        // 慢人决策也是正常路径：覆盖重连最大退避窗口，非末卡只能续收一次且不得误报断流。
        await page.waitForTimeout(22_000)
        expect(resumeRequests).toHaveLength(1)
        expect(resumeRequests[0]).toContain('cursor=')
        expect(Number(/[?&]cursor=(\d+)/.exec(resumeRequests[0])?.[1] ?? '0')).toBeGreaterThan(0)
        expect(resumeRequests[0]).toContain('expectedVersion=')
        expect(resumeRequests[0]).toContain('expectedRunId=')
        await expect(page.locator('[data-testid="notice-bar"]')).toHaveCount(0)
      }
    }

    await waitRoundSettled(page, 60_000)
    const after = await currentRun(request, sid)
    expect(after.awaitingExternal).toBe(false)
    expect(after.snapshotStatus).not.toBe('SUSPENDED')
    // 三张全拒绝 ⇒ 零作业、零执行（台账逐条未执行）
    expect(await jobsOf(request, taskId, 'EXPORT')).toHaveLength(0)
    const ledger = await apiGet<Array<Record<string, unknown>>>(request, `/api/ai/pending/${runId}`)
    const mine = ledger.filter((entry) => entry.name === 'start_export')
    expect(mine).toHaveLength(3)
    expect(mine.every((entry) => entry.status === 'REJECTED')).toBe(true)
    expect(mine.filter((entry) => entry.executed === true)).toHaveLength(0)
    // 三张已决卡都留在屏上且转只读「已拒绝」
    await expect(page.locator('[data-testid^="ro-badge-"]').filter({ hasText: '已拒绝' })).toHaveCount(3)
  })

  // ── H-05 预检摘要三通道同源（帧 / runs·current / pending） ──────────────

  test('E2E-H05 预检摘要三通道同源：confirm_request 帧 = Snapshot 适配投影 = pending', async ({ request }) => {
    const taskId = await createExportStepTask(request)
    const sid = await newAiSession(API)
    const chat = await chatFrames(request, {
      sessionId: sid,
      message: `start_export 任务 ${taskId} 预检同源-${uniq()}`,
      context: { page: 'tasks', taskType: 'EXPORT', step: 'EXPORT', taskId }
    })
    expect(chat.status).toBe(200)

    // 通道① confirmation 请求帧（挂起即断连，响应体就是已发帧）
    const confirmFrame = chat.frames.find((frame) => frame.type === 'confirm_request')
    expect(confirmFrame, `已发帧类型：${chat.frames.map((f) => f.type).join(',')}`).toBeTruthy()
    const frameGate = (confirmFrame?.gate ?? confirmFrame) as Record<string, unknown>
    const framePreflight = (frameGate.preflight ?? confirmFrame?.preflight) as Record<string, unknown> | null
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

  // ── H-06 预检失败不进闸门 ───────────────────────────────────────────────

  test('E2E-H06 预检失败不进闸门：PRECHECK_FAILED 结构化失败 + 零闸门副作用 + retryable', async ({ request }) => {
    // 导入类任务不能发起 EXPORT 作业 ⇒ 预检「类型匹配」项必失败
    const importTask = await createImportAtUpload(request)
    const sid = await newAiSession(API)
    const chat = await chatFrames(request, {
      sessionId: sid,
      message: `start_export 任务 ${importTask} 预检失败-${uniq()}`,
      context: { page: 'tasks', taskType: 'IMPORT', step: 'UPLOAD', taskId: importTask }
    })
    expect(chat.status).toBe(200)

    const types = chat.frames.map((frame) => String(frame.type ?? ''))
    // 零闸门副作用：绝不出现 confirm_request / suspended 帧
    expect(types).not.toContain('confirm_request')
    expect(types).not.toContain('suspended')

    // 结构化失败：tool_result 帧带 PRECHECK_FAILED 与 retryable
    const resultFrame = chat.frames.find((frame) => String(frame.type ?? '').includes('tool_result'))
    expect(resultFrame, `已发帧类型：${types.join(',')}`).toBeTruthy()
    const payload = JSON.stringify(resultFrame)
    expect(payload).toContain('PRECHECK_FAILED')
    expect(payload).toMatch(/"retryable"\s*:\s*true/)

    // 零副作用②：没有挂起轮，也没有待决条目
    const run = await currentRun(request, sid)
    expect(run.awaitingExternal).toBe(false)
    if (run.found) {
      expect((run.pendingEntries ?? []).filter((entry) => entry.entryStatus === 'PENDING')).toHaveLength(0)
    }
    // 零副作用③：导入任务上没有任何 EXPORT 作业
    expect(await jobsOf(request, importTask, 'EXPORT')).toHaveLength(0)
  })

  // ── H-07 越 scope 面：披露闸先于预检（未披露 ⇒ 零发起、零预检） ──────────

  test('E2E-H07 越 scope 面：未披露的工具零发起（披露闸先于预检），page:tasks 下才披露', async ({ request }) => {
    const taskId = await createExportStepTask(request)

    // ── 半段① 上下文 = definitions（不披露 start_export） ──
    const sid = await newAiSession(API)
    const message = `start_export 任务 ${taskId} 越scope-${uniq()}`
    const chat = await chatFrames(request, { sessionId: sid, message, context: { page: 'definitions' } })
    expect(chat.status).toBe(200)

    // 披露面证据（唯一真相：本轮真的发给模型的 tools[]）
    const sent = stubRequestsFor(message)
    expect(sent.length).toBeGreaterThan(0)
    const tools = toolNamesOf(sent[0].body)
    expect(tools.length).toBeGreaterThan(0)
    expect(tools).not.toContain('start_export')

    // 零闸门、零预检、零执行：一轮纯文本
    const types = chat.frames.map((frame) => String(frame.type ?? ''))
    expect(types).not.toContain('confirm_request')
    expect(types).not.toContain('suspended')
    expect(types).not.toContain('tool_start')
    expect(types).toContain('done')
    const run = await currentRun(request, sid)
    expect(run.awaitingExternal ?? false).toBe(false)
    expect(await jobsOf(request, taskId, 'EXPORT')).toHaveLength(0)

    // ── 半段② 同一句话，上下文换成 page:tasks ⇒ 披露恢复、闸门出现（对照，证明①不是空转） ──
    const sid2 = await newAiSession(API)
    const message2 = `start_export 任务 ${taskId} 对照-${uniq()}`
    const chat2 = await chatFrames(request, { sessionId: sid2, message: message2, context: { page: 'tasks' } })
    expect(chat2.status).toBe(200)
    const sent2 = stubRequestsFor(message2)
    expect(toolNamesOf(sent2[0].body)).toContain('start_export')
    expect(chat2.frames.map((frame) => String(frame.type ?? ''))).toContain('confirm_request')
    // 收尾：拒绝，让挂起轮收敛
    const run2 = await currentRun(request, sid2)
    const entry2 = pendingOf(run2, 'start_export')
    await confirmCard({
      base: API,
      conversationId: sid2,
      runId: String(run2.runId ?? ''),
      toolCallId: String(entry2?.toolCallId ?? ''),
      cardId: String(entry2?.cardId ?? ''),
      expectedVersion: Number(entry2?.cardVersion ?? 0) || undefined,
      decision: 'REJECT'
    })
    expect(await jobsOf(request, taskId, 'EXPORT')).toHaveLength(0)
  })

  // ── H-08 已决只读态 + 六态徽标（可产出部分） ────────────────────────────

  test('E2E-H08 已决只读态：一轮内「已拒绝 + 已批准」双徽标正确、卡体默认折叠可展开', async ({ page, request }) => {
    const taskId = await createExportStepTask(request)
    await openExportStep(page, taskId)
    // 同一轮出两张卡（桩 multi-card），一张拒绝一张批准 ⇒ 两种终态徽标同屏可比。
    // C1 整批公布 ⇒ 两张卡同时可决策，故按 `.first()` 取第一张（不裁决并排张数的呈现面）。
    await sendMessage(page, `start_export 任务 ${taskId} multi-card=2 只读态-${uniq()}`)
    await expect(gate(page).first()).toBeVisible({ timeout: 40_000 })

    const sid = await sidOf(page)
    const pendingGates = (target: CurrentRun) => (target.pendingEntries ?? []).filter(
      (entry) => entry.name === 'start_export' && entry.kind === 'CONFIRM' && entry.entryStatus === 'PENDING'
    )
    const first = await currentRun(request, sid)
    const runId = String(first.runId ?? '')
    expect(pendingGates(first).map((entry) => String(entry.toolCallId))).toHaveLength(2)
    // C1（整批公布）：两张卡的请求帧都在 park 前发出，因此两条都是 req=true、都可被决策 ——
    // 不再是"第一张决策后才揭示第二张"。契约来源：`ConfirmGate#publishRequestsForParkedBatch`
    // 类注 C1 / `HumanWaitParkTest#multiCardBatchPublishesEveryRequestBeforeParking`。
    // 数组顺序不是契约，决策结果一律以台账回读为准。
    expect(pendingGates(first).filter((entry) => entry.req === true)).toHaveLength(2)
    expect(await jobsOf(request, taskId, 'EXPORT')).toHaveLength(0)

    // 卡①拒绝（拒绝永远可用，且拒绝不得被画成「已批准 · 执行失败」）。
    // 两张卡同时可决策（C1 整批公布），点哪张不假设 DOM 顺序，决策归属以台账回读为准。
    let rejectedId = ''
    let approvedId = ''
    await gateButton(page, '拒绝').first().click()
    // 决策是异步 POST：点完立刻读 Snapshot 投影会撞在"拒绝还没落账"的窗口上 ⇒ 等判据本身成立。
    // 全决前（还剩 1 张未决）本轮必须仍 SUSPENDED 且 awaitingExternal=true（不得提前解除）。
    await until(async () => {
      const now = await currentRun(request, sid)
      const rejected = (now.pendingEntries ?? []).filter(
        (entry) => entry.name === 'start_export' && entry.entryStatus === 'REJECTED'
      )
      rejectedId = String(rejected[0]?.toolCallId ?? '')
      const still = pendingGates(now)
      approvedId = String(still[0]?.toolCallId ?? '')
      return rejectedId !== '' && still.length === 1 && approvedId !== rejectedId && approvedId !== ''
        && now.snapshotStatus === 'SUSPENDED' && now.awaitingExternal === true
    }, 40_000, '拒绝落账、另一张仍待决且本轮仍挂起')
    expect(approvedId).not.toBe(rejectedId)

    // 卡②批准（真实执行）—— 两张的请求帧都已公布，无需再等"揭示第二张"。
    // 先等"可批准的唯一一张"成立（已拒绝那张已转只读、无操作按钮），避免点在正在收口的旧卡上。
    await expect(gateButton(page, '批准')).toHaveCount(1, { timeout: 20_000 })
    await gateButton(page, '批准').click()
    await expect(gate(page)).toHaveCount(0, { timeout: 20_000 })
    await waitRoundSettled(page, 90_000)
    const after = await currentRun(request, sid)
    expect(after.awaitingExternal).toBe(false)
    expect(after.snapshotStatus).not.toBe('SUSPENDED')

    // 拒绝终态：✗ 已拒绝 / data-state=rejected
    const rejectedBadge = page.locator(`[data-testid="ro-badge-${rejectedId}"]`)
    await expect(rejectedBadge).toHaveText('✗ 已拒绝', { timeout: 20_000 })
    await expect(rejectedBadge).toHaveAttribute('data-state', 'rejected')
    // 批准终态：✓ 已批准（执行成功）或 ! 已批准 · 执行失败（真实执行结论，二者都算「已批准」支）
    const approvedBadge = page.locator(`[data-testid="ro-badge-${approvedId}"]`)
    await expect(approvedBadge).toHaveText(/已批准|执行失败/, { timeout: 30_000 })
    await expect(approvedBadge).toHaveAttribute('data-state', /^(approved|failed)$/)

    // 已决卡体默认折叠（v-show 隐藏，不是不渲染）
    await expect(page.locator(`[data-testid="ro-body-${rejectedId}"]`)).toBeHidden()
    await expect(page.locator(`[data-testid="ro-body-${approvedId}"]`)).toBeHidden()

    // 卡头可点开 → 卡体显示；已决不出现任何操作按钮
    await page.locator(`[data-testid="card-title-${rejectedId}"]`).click()
    await expect(page.locator(`[data-testid="ro-body-${rejectedId}"]`)).toBeVisible()
    await expect(page.locator('[data-testid="hitl-gate"]')).toHaveCount(0)
    await expect(page.locator('[data-testid="ro-body-'+rejectedId+'"]').getByRole('button', { name: '批准' })).toHaveCount(0)

    // 真实执行只发生在被批准的那一张：恰好 1 个导出作业，且台账里恰好 1 条 executed。
    await until(async () => (await jobsOf(request, taskId, 'EXPORT')).length === 1, 30_000, '批准的那张才执行')
    expect(await jobsOf(request, taskId, 'EXPORT')).toHaveLength(1)
    const ledger = await apiGet<Array<Record<string, unknown>>>(request, `/api/ai/pending/${runId}`)
    const mine = ledger.filter((entry) => entry.name === 'start_export')
    expect(mine).toHaveLength(2)
    expect(mine.find((entry) => entry.toolCallId === rejectedId)?.status).toBe('REJECTED')
    expect(mine.filter((entry) => entry.executed === true).map((entry) => String(entry.toolCallId)))
      .toEqual([approvedId])
    // 两张已决卡同屏（历史卡不被新一轮/刷新吞掉）
    await expect(page.locator('[data-testid^="ro-badge-"]')).toHaveCount(2)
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
    await openExportStep(page, taskId)

    const reattachUrls: string[] = []
    page.on('request', (req) => {
      if (req.url().includes('/api/ai/conversations/') && req.url().includes('/stream')) {
        reattachUrls.push(req.url())
      }
    })

    await sendMessage(page, `start_export 任务 ${taskId} 断连-${uniq()}`)
    await expect(gate(page)).toBeVisible({ timeout: 40_000 })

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
    await waitRoundSettled(page, 90_000)

    // 差量重连：决策后走 GET /api/ai/conversations/{sid}/stream?cursor=…（带序号 = 差量，不是全量回放）
    await until(async () => reattachUrls.length > 0, 20_000, '决策后重连')
    expect(reattachUrls.some((url) => /\/api\/ai\/conversations\/[^/]+\/stream/.test(url))).toBe(true)
    expect(reattachUrls.every((url) => url.includes('cursor='))).toBe(true)
    expect(reattachUrls.every((url) => url.includes('expectedVersion='))).toBe(true)
    // 差量口径：cursor > 0（已收过帧才可能带非零序号；全量回放会带 0）
    const cursors = reattachUrls.map((url) => Number(/[?&]cursor=(\d+)/.exec(url)?.[1] ?? '-1'))
    expect(cursors.every((seq) => seq > 0)).toBe(true)

    // 续写原气泡（同一 data-testid 仍在，且文本不丢）
    const bubble = page.locator(`[data-testid="${bubbleId}"]`)
    await expect(bubble).toHaveCount(1)
    const afterText = await bubble.innerText()
    expect(afterText.length).toBeGreaterThanOrEqual(beforeText.length)
    expect(afterText).not.toBe('')
  })

  // ── H-11 卡快照重建 ─────────────────────────────────────────────────────

  test('E2E-H11 刷新后卡快照重建：只对已发帧的未决条目建卡，重建后决策仍真实执行', async ({ page, request }) => {
    const taskId = await createExportStepTask(request)
    await openExportStep(page, taskId)
    await sendMessage(page, `start_export 任务 ${taskId} 重建-${uniq()}`)
    await expect(gate(page)).toBeVisible({ timeout: 40_000 })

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
