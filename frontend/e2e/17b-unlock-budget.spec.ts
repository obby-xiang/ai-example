/**
 * 真机 E2E · 批③c「解锁条目」第二档 —— 需要**缩小预算/前端工具超时**的条目（S-11）。
 *
 * 本档（`playwright.unlock-budget.config.ts`）只传 `--app.ai.resilience.total-budget=8s`
 * 与 `--app.ai.hitl.frontend-tool-timeout=4s`，**不含** `--app.ai.tool.exec-timeout=1ms`：
 * 1ms 会杀死 S-11 批准后的 create_task 真实执行，工具执行超时 S-09 已由
 * `17c-unlock-timeout.spec.ts` + `playwright.unlock-timeout.config.ts` 独占 1ms 承载。
 * 原 A-08（上传交接卡无超时）随 `ui_request_upload` 退出模型工具注册而退役，本档只保留 S-11。
 *
 *   cd frontend && npx playwright test --config playwright.unlock-budget.config.ts
 *
 * 断言仍是「形状 + 终态」（不落在模型语义上）。
 */
import { expect, test, type APIRequestContext } from '@playwright/test'
import { api, openPath, runStatus, sessionId as pageSessionId, until, waitRoundSettled } from './support/helpers'
import { sendAndWaitGate, uniq } from './support/unlock'

async function runOf(request: APIRequestContext, sessionId: string): Promise<{ runId?: string; error?: string }> {
  return api.get<{ runId?: string; error?: string }>(
    request,
    `/api/ai/runs/current?sessionId=${encodeURIComponent(sessionId)}`
  )
}

async function tasksWithTitle(request: APIRequestContext, title: string): Promise<Array<{ id: number; title?: string }>> {
  const page = await api.get<{ content?: Array<{ task?: { id: number; title?: string } }> }>(
    request,
    '/api/tasks?page=0&size=200'
  )
  return (page.content ?? []).map((row) => row.task).filter((task): task is { id: number; title?: string } =>
    !!task && task.title === title)
}

test.describe('@stub S 超时面（缩小预算的独立档）', () => {
  /**
   * S-11 段预算重置式：`total-budget=8s` 下挂起等待 **12s**（> 预算）后再批准，
   * 批准后真实创建任务且不出现 `TOTAL_BUDGET_EXCEEDED`（挂起时长不计入段预算），
   * 随后显式取消并断言取消收敛（当前 HEAD 宿主链会继续进入选择定义表单，不等待自然 DONE）。
   *
   * 差距说明：快照视图不暴露 `gateWaitMs`，故本条断的是"超预算的挂起之后仍无 TOTAL_BUDGET"
   * 这一必要条件；`totalMs - activeMs ≈ 挂起时长` 那一项无取数面（记入报告）。
   */
  test('E2E-S11 挂起不计入段预算：等待超过 total-budget 后批准创建任务并取消收敛、无 TOTAL_BUDGET', async ({ page, request }) => {
    await openPath(page, '/tasks')
    const title = `E2E-S11-${Date.now()}-${Math.floor(Math.random() * 1e6)}`
    await sendAndWaitGate(page, `tool=create_task&args=${JSON.stringify({
      title,
      defCodes: ['CURRENCY'],
      conditions: {},
      openWizard: false
    })} ${uniq('S11')}`)
    const gate = page.locator('[data-testid="hitl-gate"]')
    // 挂起 12s（预算 8s）：人等待的这段时间不能被算进段预算
    await page.waitForTimeout(12_000)
    await expect(gate).toBeVisible()
    const sessionId = await pageSessionId(page)
    const current = await runOf(request, sessionId)
    const runId = String(current.runId ?? '')
    expect(runId.length).toBeGreaterThan(0)
    await gate.getByRole('button', { name: '批准', exact: true }).click()
    await expect(page.locator('[data-testid="hitl-gate"]')).toHaveCount(0, { timeout: 60_000 })

    // 批准后 create_task 真实建任务；HEAD 宿主链继续进入导出页选择定义表单（选择表单无超时），
    // 不等待自然 DONE：验证新建任务恰 1 个后真实点击页面停止按钮（前端本地清挂起并自行 POST cancel），
    // 随后用 API 断言取消收敛，最后等 UI 收敛。
    await until(async () => (await tasksWithTitle(request, title)).length === 1, 30_000, 'create_task 新建任务恰一次')
    expect(await tasksWithTitle(request, title)).toHaveLength(1)
    const stop = page.locator('[data-testid="stop-btn"]')
    await expect(stop).toBeVisible({ timeout: 20_000 })
    await stop.click()
    await until(async () => (await runStatus(request, runId)) === 'CANCELLED', 20_000, 'run CANCELLED')
    await until(async () => {
      const pending = await api.get<Array<{ status?: string }>>(
        request,
        `/api/ai/pending/${encodeURIComponent(runId)}`
      )
      return pending.every((entry) => String(entry.status) !== 'PENDING')
    }, 20_000, 'pending 无 PENDING')
    const afterCancel = await api.get<{ found?: boolean; snapshotStatus?: string }>(
      request,
      `/api/ai/runs/current?sessionId=${encodeURIComponent(sessionId)}`
    )
    expect(afterCancel.found ? String(afterCancel.snapshotStatus) : 'NOT_FOUND').not.toBe('SUSPENDED')
    const detail = await api.get<{ snapshot?: { status?: string; error?: string } }>(
      request,
      `/api/ai/runs/${encodeURIComponent(runId)}`
    )
    expect(detail.snapshot?.status).toBe('CANCELLED')
    expect(String(detail.snapshot?.error ?? '')).not.toContain('TOTAL_BUDGET')
    await waitRoundSettled(page, 30_000)
    // 取消收敛后页面不得出现预算错误文案
    await expect(page.locator('body')).not.toContainText('TOTAL_BUDGET_EXCEEDED')
  })
})

