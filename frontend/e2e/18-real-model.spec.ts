/**
 * 真模型层补齐（18）：Q-02（每轮建议生成与去重）的真模型面。
 *
 * <p>蓝本要求的是**模型行为概率面**（建议与上下文相关），只有真 key 才有断言对象。
 * 通用界面原语删除后，原 V-14r 动态披露收窄用例随之退役；上传交接的披露面
 * 已由 `scripts/verify-e2e.ps1`（W-10/W-11）与 17-unlock 的 A 域覆盖。
 *
 * <p>采样口径：Q-02 建议相关性 = 常规行为：N=10、阈值 ≥7。
 * `E2E_REAL_SAMPLING` 只调小 N（本地省成本），阈值随 N 按同一比例推导。
 *
 * <p>证据面：本轮 SSE 帧（`tool_start.name` 是「模型真的调了哪个工具」的唯一真值面，
 * 真机棒不起桩，桩落档不存在）+ 页面 `data-testid`。
 */
import { expect, test } from '@playwright/test'
import { openApp, sendMessage, waitRoundSettled } from './support/helpers'

const SAMPLING = Math.max(1, Number(process.env.E2E_REAL_SAMPLING ?? '10'))
/** 常规行为档（建议相关性）：≥70%。 */
const REGULAR_THRESHOLD = Math.ceil(SAMPLING * 0.7)

/** 建议模板 id 闭集（= `utils/ai-suggestions.ts` 的 `SuggestionId`）。 */
const SUGGESTION_IDS = [
  'taskProgress',
  'exportEstimate',
  'startExport',
  'precheckImport',
  'startImport',
  'listDefs',
  'workspaceState',
  'newExportTask',
  'dataRowCount'
]

/** 根页面（任务中心）上下文可得的建议 id：`buildFollowups` 的 tasks / 兜底分支并集。 */
const ROOT_PAGE_IDS = ['workspaceState', 'listDefs', 'newExportTask']

test.describe('@real 18 真模型层补齐', () => {
  /**
   * Q-02（§2.8，P1）：每轮建议生成与去重。
   * 桩面已断言「≤3 条 / 无重复 / id 闭集 / 同上下文稳定」（16-kqc 的 E2E-Q02）。
   * 本条补真模型面：真模型轮（输出长度、是否调工具都不定）结束后，建议区仍按上下文重建，
   * 且 id 落在根页面的可解释集合里（`ai-suggestions.ts` 用规则模板而非模型生成，故"相关性"
   * 的可判形态 = id 与当前上下文槽位对得上，而不是去评模型文采）。
   */
  test(`E2E-Q02r 每轮建议（真模型轮后）：≤3 条、无重复、id 闭集、与上下文相关（N=${SAMPLING} ≥${REGULAR_THRESHOLD}）`, async ({ page }) => {
    test.setTimeout(600_000)
    let relevant = 0
    const problems: string[] = []

    for (let index = 1; index <= SAMPLING; index += 1) {
      await openApp(page)
      const asked = `第 ${index} 次采样：用一句话说明这个系统能做什么。`
      await sendMessage(page, asked)
      await waitRoundSettled(page, 120_000)

      const group = page.locator('[data-testid="followup-suggestions"]')
      await expect(group, `第 ${index} 次采样：真模型轮结束后建议区没有出现`).toBeVisible({ timeout: 30_000 })
      const items = await page.locator('[data-testid="followup-suggestion"]').evaluateAll((nodes) =>
        nodes.map((node) => ({
          id: (node.getAttribute('data-suggestion-id') ?? '').trim(),
          text: (node.textContent ?? '').trim()
        })))

      // 形状（A/B 级，逐条断言不参与概率计数）
      expect(items.length, `第 ${index} 次采样：建议条数 ${items.length} 越界`).toBeGreaterThanOrEqual(1)
      expect(items.length, `第 ${index} 次采样：建议条数 ${items.length} 超过 3`).toBeLessThanOrEqual(3)
      expect(new Set(items.map((item) => item.id)).size, `第 ${index} 次采样：建议 id 有重复`).toBe(items.length)
      for (const item of items) {
        expect(SUGGESTION_IDS, `第 ${index} 次采样：建议 id ${item.id} 不在闭集里`).toContain(item.id)
        expect(item.text, `第 ${index} 次采样：建议文案为空`).not.toBe('')
        // 不含已问过的问题：建议是"下一步动作"，不该原样回放用户的话
        expect(item.text, `第 ${index} 次采样：建议文案回放了用户提问`).not.toBe(asked)
      }

      // 相关性（C 级概率面）：根页面上下文 ⇒ 至少要有一条落在该上下文的模板集合里
      if (items.some((item) => ROOT_PAGE_IDS.includes(item.id))) {
        relevant += 1
      } else {
        problems.push(`#${index} ids=${items.map((item) => item.id).join(',')}`)
      }

      await page.locator('[data-testid="new-chat"]').click()
      await expect(page.locator('[data-testid="empty-state"]')).toBeVisible({ timeout: 20_000 })
    }

    // eslint-disable-next-line no-console
    console.log(`[Q-02r] N=${SAMPLING} 相关命中=${relevant} 阈值≥${REGULAR_THRESHOLD}`)
    expect(relevant, `相关性未达标采样：\n${problems.join('\n')}`).toBeGreaterThanOrEqual(REGULAR_THRESHOLD)
  })
})
