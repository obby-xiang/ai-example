/**
 * 真机 E2E · 多步工作流（双卡唯一流程）· Task 1「续跑上下文刷新与人工提交边界」
 *
 * <h2>被验的场景</h2>
 * 生产 {@code app.ai.park.enabled=true} 下，一句话走完当前唯一业务链：
 * <b>创建任务 → 导航向导 → 选择配置卡（人工提交）→ 筛选卡（人工提交）→ 真实 Job</b>。
 * 模型只负责意图与结构化预选，代选/步骤推进工具已删除。
 *
 * <p>仍保留的人工条件提交保护：
 * <ul>
 * <li>筛选卡草案阶段<b>零条件写入</b>（旧条件直写通道不再被页面使用）；</li>
 * <li>人工提交筛选卡<b>恰好创建一次</b>作业（不重复提交）；</li>
 * <li>条件值以结构化对象进入作业输入，不由页面改写。</li>
 * </ul>
 * 多值数组不换义由 `12b-vl-tol.spec.ts#E2E-L12b` 覆盖（CURRENCY 没有专用筛选字段）。
 *
 * <h2>为什么必须真机 + 真模型</h2>
 * park 链路只在真装配下存在（验卡挂起 → 决策落库 → 续跑重建 → 下一跳）；
 * "模型会不会按顺序走"是概率面，断言历史载荷里的工具链实际发生过，而不是断言措辞。
 *
 * <h2>证据面（三方同源）</h2>
 * <ol>
 * <li><b>浏览器</b>：选择卡 `gf-fields` 出现且由人工提交；筛选卡 `export-filter-inline` 出现；
 * 无冗余表单（`generative_form` 恰好 1 次）；</li>
 * <li><b>历史载荷</b> {@code GET /api/ai/history/{sid}}：工具链含
 * {@code create_task} / {@code navigate_to} / {@code generative_form}，不再出现已删除的代选/步骤推进工具，
 * 且没有 {@code FORM_SLOTS_ALREADY_KNOWN}；</li>
 * <li><b>业务面</b>：旧条件写通道 0 次；{@code POST /api/tasks/{id}/jobs} 恰好 1 次；
 * 任务 {@code currentStep} 在真实 Job 之后变为 {@code EXPORT}。</li>
 * </ol>
 *
 * <p><b>运行方式</b>：{@code E2E_MODE=real AI_API_KEY=… AI_BASE_URL=… AI_MODEL=… npx playwright test 19-multistep-context}。
 * 本批施工环境不启动服务/浏览器，因此<b>本用例未在本地执行</b>（报告登记 NOT_RUN）。
 */
import { expect, test, type APIRequestContext, type Page } from '@playwright/test'
import { api, openApp, sendMessage, sessionId } from './support/helpers'

/** 需要人工批准的卡（当前场景唯一一张 = create_task 的可逆确认卡：无复选框）。 */
async function approveGatesUntilSettled(page: Page, deadlineMs: number): Promise<number> {
  const gate = page.locator('[data-testid="hitl-gate"]')
  const stop = page.locator('[data-testid="stop-btn"]')
  const deadline = Date.now() + deadlineMs
  let approvals = 0
  while (Date.now() < deadline) {
    if ((await gate.count()) > 0) {
      const approve = gate.getByRole('button', { name: '批准', exact: true })
      if (await approve.isEnabled().catch(() => false)) {
        await approve.click().catch(() => undefined)
        approvals += 1
      }
      await expect(gate).toHaveCount(0, { timeout: 30_000 }).catch(() => undefined)
      continue
    }
    if ((await stop.count()) === 0) {
      return approvals
    }
    await page.waitForTimeout(300)
  }
  return approvals
}

interface HistoryCall {
  id: string
  name: string
  code?: string | null
  result?: string | null
}

/** 历史载荷里的工具调用序列（按 assistant 条目出现序；带条目 code 与工具结果原文）。 */
async function historyCalls(request: APIRequestContext, sid: string): Promise<HistoryCall[]> {
  const history = await api.get<{ messages: Array<Record<string, unknown>> }>(request, `/api/ai/history/${sid}`)
  const responses = new Map<string, string>()
  for (const item of history.messages) {
    for (const response of (item.toolResponses as Array<Record<string, unknown>> | undefined) ?? []) {
      const id = String(response.id ?? '')
      if (id) {
        responses.set(id, String(response.responseData ?? ''))
      }
    }
  }
  const calls: HistoryCall[] = []
  for (const item of history.messages) {
    const states = (item.toolCallStates as Record<string, Record<string, unknown>> | undefined) ?? {}
    for (const call of (item.toolCalls as Array<Record<string, unknown>> | undefined) ?? []) {
      const id = String(call.id ?? '')
      const state = states[id]
      calls.push({
        id,
        name: String(call.name ?? ''),
        code: state?.code === undefined ? null : (state.code as string | null),
        result: responses.get(id) ?? null
      })
    }
  }
  return calls
}

interface FlowWrites {
  conditionWrites: string[]
  jobPosts: string[]
}

/** 记录旧条件直写与真实作业创建（"草案零写 / 提交一次"的唯一判据面）。 */
function watchFlowWrites(page: Page): FlowWrites {
  const writes: FlowWrites = { conditionWrites: [], jobPosts: [] }
  page.on('request', (req) => {
    let path = ''
    try {
      path = new URL(req.url()).pathname
    } catch {
      return
    }
    if (req.method() === 'PUT' && /^\/api\/tasks\/\d+\/items\/[^/]+\/condition$/.test(path)) {
      writes.conditionWrites.push(path)
    }
    if (req.method() === 'POST' && /^\/api\/tasks\/\d+\/jobs$/.test(path)) {
      writes.jobPosts.push(path)
    }
  })
  return writes
}

function taskIdOf(page: Page): number | null {
  try {
    const raw = new URL(page.url()).searchParams.get('taskId')
    const id = raw === null ? NaN : Number(raw)
    return Number.isFinite(id) ? id : null
  } catch {
    return null
  }
}

test.describe('@real 19 多步工作流上下文刷新（双卡唯一流程）', () => {
  test('E2E-MC01 创建→导航→选择卡（人工提交）→筛选卡（人工提交）→真实 Job，且全程无冗余表单', async ({ page, request }) => {
    test.setTimeout(600_000)
    const writes = watchFlowWrites(page)

    await openApp(page)
    await sendMessage(page, '把 CURRENCY 货币字典里的全部行导出，直接开始')

    // create_task 的可逆确认卡（保留原场景的人工批准）
    const approvals = await approveGatesUntilSettled(page, 180_000)
    expect(approvals).toBeGreaterThanOrEqual(1)

    // 卡 1：宿主的配置选择卡；人工提交（默认全选即为用户选择）
    await expect(page.locator('[data-testid="gf-fields"]')).toBeVisible({ timeout: 120_000 })
    const taskId = taskIdOf(page)
    expect(taskId).not.toBeNull()

    // 草案阶段：选择卡还没提交 ⇒ 零作业；筛选字段尚未出现
    expect(writes.jobPosts).toHaveLength(0)
    await page.locator('[data-testid="gf-submit"]').click()

    // 卡 2：筛选固定 schema 卡（inline）；保存成功后才会出现
    await expect(page.locator('[data-testid="export-filter-inline"]')).toBeVisible({ timeout: 120_000 })
    // 草案阶段：零条件写入、零作业
    expect(writes.conditionWrites).toHaveLength(0)
    expect(writes.jobPosts).toHaveLength(0)

    const jobRequest = page.waitForRequest((req) => {
      try {
        return req.method() === 'POST' && new URL(req.url()).pathname === `/api/tasks/${taskId}/jobs`
      } catch {
        return false
      }
    })
    await page.locator('[data-testid="export-filter-inline"] [data-testid="gf-submit"]').click()
    await jobRequest

    // 人工提交恰好一次；旧条件直写通道零使用
    expect(writes.jobPosts).toHaveLength(1)
    expect(writes.conditionWrites).toHaveLength(0)

    // 真实 Job 之后任务步骤才转 EXPORT
    await expect.poll(async () => {
      const task = await api.get<{ currentStep: string }>(request, `/api/tasks/${taskId}`)
      return task.currentStep
    }, { timeout: 60_000 }).toBe('EXPORT')

    // 历史链：新工具面真实发生；已删除的代选/步骤推进/条件直写不再出现
    const sid = await sessionId(page)
    const calls = await historyCalls(request, sid)
    const names = calls.map((call) => call.name)
    expect(names).toContain('create_task')
    expect(names).toContain('navigate_to')
    expect(names.filter((name) => name === 'generative_form')).toHaveLength(1)
    for (const removed of ['select_definitions', 'confirm_step', 'set_condition']) {
      expect(names).not.toContain(removed)
    }
    expect(calls.filter((call) => call.code === 'FORM_SLOTS_ALREADY_KNOWN')).toHaveLength(0)
  })
})
