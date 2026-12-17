/**
 * 真机 E2E · 批③c「解锁条目」工具执行超时独立档 —— S-09。
 *
 * 本档（`playwright.unlock-timeout.config.ts`）独占 `--app.ai.tool.exec-timeout=1ms`：
 * 任何后端工具执行都会超时 ⇒ `outcome=timeout` / `code=TOOL_TIMEOUT` / `executed=false`，
 * 轮继续到 done（不判整轮失败）。1ms 不得放进 `playwright.unlock-budget.config.ts`：
 * 那会杀死 S-11 批准后的 create_task 真实执行。
 *
 *   cd frontend && npx playwright test --config playwright.unlock-timeout.config.ts
 */
import { expect, test } from '@playwright/test'
import {
  chatStream,
  doneFrame,
  framesOf,
  toolResults,
  uniq
} from './support/unlock'

function sid(tag: string): string {
  return `unlock-${tag}-${Date.now().toString(36)}-${Math.floor(Math.random() * 1e6)}`
}

test.describe('@stub S 工具执行超时独立档', () => {
  /**
   * S-09 工具执行独立超时：`app.ai.tool.exec-timeout=1ms` 下任何后端工具都超时 ⇒
   * `outcome=timeout` + `code=TOOL_TIMEOUT` + `executed=false`，**轮继续**到 done（不判整轮失败）。
   */
  test('E2E-S09 工具执行超时：outcome=timeout/TOOL_TIMEOUT、executed=false、轮继续到 done', async () => {
    const run = await chatStream(sid('s09'), `tool=get_config_def&args={"code":"CURRENCY"} ${uniq('S09')}`, {
      page: 'definitions'
    })
    const res = toolResults(run.frames).find((frame) => frame.name === 'get_config_def')
    expect(res, '应有一个 get_config_def 的 tool_result').toBeTruthy()
    expect(res?.outcome).toBe('timeout')
    expect(res?.code).toBe('TOOL_TIMEOUT')
    expect(res?.executed).toBe(false)
    expect(res?.status).toBe('TIMEOUT')
    // 轮继续：有 done 终帧，且没有整轮级 error 帧
    expect(doneFrame(run.frames).type).toBe('done')
    expect(framesOf(run.frames, 'error')).toHaveLength(0)
  })
})
