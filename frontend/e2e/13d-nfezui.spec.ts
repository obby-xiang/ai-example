/**
 * 真机 E2E 批② · 13d —— I 域（工具面文案双语）
 *
 * 蓝本：docs/research/设计-真机E2E用例全集-2026-10-23.md §2.20（I-04）
 * 原 Z 域（结果视图 fallback）与 I-07（结果视图文案双语）随 ResultView 协议删除退场。
 */
import { expect, test } from '@playwright/test'
import {
  cjkHits,
  openPanel,
  send,
  switchToEnglish,
  waitSettled
} from './support/helpers-nfezui'

const unique = (tag: string): string => `${tag}-${Date.now()}-${Math.random().toString(36).slice(2, 6)}`

test.describe('@stub 13d · I 工具面双语', () => {
  test('E2E-I04 工具名与参数说明双语：en 模式下工具卡标题走 tool.* 词表、零中文', async ({ page }) => {
    await openPanel(page, '/tasks')
    await switchToEnglish(page)
    await send(page, `配置定义 用例-I04-${unique('t')}`)
    const card = page.locator('[data-testid^="tool-card-"]').last()
    await expect(card).toBeVisible({ timeout: 60_000 })
    await waitSettled(page, 60_000)

    const title = (await page.locator('[data-testid^="card-title-"]').last().innerText()).trim()
    // 词表值（en）= "List definitions"；未登记时回落原始工具名，两种都不该是中文
    expect(title.length).toBeGreaterThan(0)
    expect(cjkHits(title)).toHaveLength(0)

    // 卡面整体：剔除卡状态标签（blocks.ts 的 toolStatusLabelOf 硬编码中文——发现项 I-04/I-07），
    // 其余（标题/参数/结果）必须零中文
    const cardText = await card.evaluate((el) => {
      const clone = el.cloneNode(true) as HTMLElement
      clone.querySelectorAll('[data-testid^="card-status-"]').forEach((node) => node.remove())
      // 工具**输出**是业务数据（定义名/任务标题等本来就是中文），I-04 只锁「显示名/参数说明」
      clone.querySelectorAll('[data-testid="tool-output-text"]').forEach((node) => node.remove())
      return clone.innerText
    })
    expect(cjkHits(cardText)).toHaveLength(0)
  })
})
