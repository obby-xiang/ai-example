/**
 * 批③ 11b · G 域（GF 生成式表单）现行能力回归
 *
 * 蓝本：docs/research/设计-真机E2E用例全集-2026-10-23.md §2.5。
 * 旧通用表单及 AI 表格工具已退场；本文件仅保留当前固定 SELECT_DEFINITIONS 选择卡上的
 * 取消路径与 FORM_RESULT_REJECTED 复核拒绝场景。
 */
import { expect, test, type APIRequestContext, type Locator, type Page } from '@playwright/test'
import { E2E_DEF_CODE, openPath, sendMessage, until, waitRoundSettled } from './support/helpers'
import { apiPost, uniq, watchPost } from './support/hgta'

const DRAFT_PREFIX = 'cm.ai.form.draft.'

async function draftKeys(page: Page): Promise<string[]> {
  return page.evaluate((prefix) => {
    const keys: string[] = []
    for (let i = 0; i < sessionStorage.length; i += 1) {
      const key = sessionStorage.key(i)
      if (key && key.startsWith(prefix)) keys.push(key)
    }
    return keys
  }, DRAFT_PREFIX)
}

async function openFixedSelectionCard(
  page: Page,
  request: APIRequestContext,
  marker: string
): Promise<Locator> {
  const task = await apiPost<{ id: number }>(request, '/api/tasks', {
    type: 'EXPORT',
    title: `E2E-GF-${uniq()}`
  })
  await apiPost(request, `/api/tasks/${task.id}/select-defs`, { defCodes: [E2E_DEF_CODE] })
  await openPath(page, `/export?taskId=${task.id}`)
  await expect(page.locator('footer')).toContainText('task:EXPORT/SELECT_DEFS', { timeout: 30_000 })
  await sendMessage(page, marker)
  await expect(page.locator('[data-testid="gf-fields"]')).toBeVisible({ timeout: 40_000 })
  const selection = page.locator('[data-testid="gf-selection-defCodes"]').last()
  await expect(selection).toBeVisible({ timeout: 30_000 })
  return selection
}

test.describe('@stub G 生成式表单', () => {
  test('E2E-G03 取消路径：固定选择卡回灌 cancelled=true、无挂起残留、输入解禁、本轮可继续', async ({
    page,
    request
  }) => {
    const selection = await openFixedSelectionCard(page, request, `gf-filter 用例G03-${uniq()}`)
    const row = selection.locator('.el-table__row').filter({ hasText: E2E_DEF_CODE })
    await row.locator('.el-checkbox').click()
    await expect(row.locator('input[type="checkbox"]')).toBeChecked()

    const submitted = watchPost(page, '/api/ai/frontend-tool-result')
    await page.locator('[data-testid="gf-cancel"]').click()
    const body = (await submitted).postDataJSON() as { cancelled?: boolean }
    expect(body.cancelled).toBe(true)

    // 取消后表单退出可编辑态（只读锁定 + 无操作按钮）
    await expect(page.locator('[data-testid="gf-submit"]')).toHaveCount(0, { timeout: 20_000 })
    await expect(page.locator('[data-testid="gf-cancel"]')).toHaveCount(0)
    await waitRoundSettled(page, 60_000)
    await expect(page.locator('[data-testid="composer-input"]')).toBeEnabled()
    expect(await draftKeys(page)).toHaveLength(0)

    // 本轮之后还能继续发消息（不被"挂起未决"卡住）
    const before = await page.locator('[data-testid^="msg-bubble-"].w-full').count()
    await sendMessage(page, `turn-text 续发-${uniq()}`)
    await until(async () => (await page.locator('[data-testid^="msg-bubble-"].w-full').count()) > before, 30_000, '新轮有回复')
    await waitRoundSettled(page, 30_000)
  })

  test('E2E-G04/G17 复核拒绝点亮字段：固定选择卡 400 FORM_RESULT_REJECTED、按 key 点亮、改值后重发成功', async ({
    page,
    request
  }) => {
    const selection = await openFixedSelectionCard(page, request, `gf-filter 用例G04-${uniq()}`)
    const row = selection.locator('.el-table__row').filter({ hasText: E2E_DEF_CODE })
    await row.locator('.el-checkbox').click()
    await expect(row.locator('input[type="checkbox"]')).toBeChecked()
    await expect(page.locator('[data-testid="gf-submit"]')).toBeEnabled({ timeout: 20_000 })

    // 让线上请求体里的 defCodes 越出选项（前端自校验通过、后端复核拒绝的真实分支）
    await page.route('**/api/ai/frontend-tool-result', async (route) => {
      const raw = route.request().postData() ?? ''
      let postData = raw
      try {
        const body = JSON.parse(raw) as Record<string, unknown>
        if (typeof body.result === 'string') {
          const values = JSON.parse(body.result) as Record<string, unknown>
          if (Array.isArray(values.defCodes)) {
            values.defCodes = (values.defCodes as unknown[]).map((code) =>
              String(code) === E2E_DEF_CODE ? 'MERP_HTAX_SS_999' : code)
          }
          body.result = JSON.stringify(values)
          postData = JSON.stringify(body)
        }
      } catch {
        postData = raw
      }
      await route.continue(postData === raw ? {} : { postData })
    })

    const rejected = page.waitForResponse(
      (res) => res.url().includes('/api/ai/frontend-tool-result') && res.request().method() === 'POST',
      { timeout: 20_000 }
    )
    await page.locator('[data-testid="gf-submit"]').click()
    const response = await rejected
    expect(response.status()).toBe(400)
    const text = JSON.stringify(await response.json())
    expect(text).toContain('FORM_RESULT_REJECTED')
    expect(text).toContain('VALUE_OUT_OF_OPTIONS')
    expect(text).toMatch(/"retryable"\s*:\s*true/)

    // 挂起仍在等待：表单回到填写态，且按 key 点亮了 defCodes 字段
    await expect(page.locator('[data-testid="gf-submit"]')).toBeVisible({ timeout: 20_000 })
    const fieldError = page.locator('#gf-field-defCodes-error')
    await expect(fieldError).toBeVisible({ timeout: 20_000 })
    await expect(fieldError).toContainText('不在选项内')
    await expect(page.locator('[data-testid="gf-selection-defCodes"]')).toHaveAttribute('aria-invalid', 'true')
    // 读屏播报（错误 live region）非空
    await expect(page.locator('[data-testid="gf-live-region"]')).not.toBeEmpty()

    // 改值后重发成功
    await page.unroute('**/api/ai/frontend-tool-result')
    const ok = page.waitForResponse(
      (res) => res.url().includes('/api/ai/frontend-tool-result') && res.request().method() === 'POST',
      { timeout: 20_000 }
    )
    await page.locator('[data-testid="gf-submit"]').click()
    expect((await ok).status()).toBe(200)
    await expect(page.locator('[data-testid="gf-submit"]')).toHaveCount(0, { timeout: 20_000 })

    // 选择已保存后，当前宿主链会挂出 host-start-export 启动确认卡：拒绝收尾，避免污染后续用例。
    const hostGate = page.locator('[data-testid="export-filter-inline"]')
      .filter({ has: page.locator('[data-testid="gf-submit"]') })
    await expect(hostGate).toBeVisible({ timeout: 30_000 })
    await hostGate.locator('[data-testid="gf-cancel"]').click()
    await expect(hostGate).toHaveCount(0, { timeout: 20_000 })
    await waitRoundSettled(page, 60_000)
  })
})
