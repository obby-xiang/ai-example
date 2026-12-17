import { defineConfig, devices } from '@playwright/test'

/**
 * 解锁域工具执行超时独立档（17c-unlock-timeout：S-09）。
 *
 * 仅本档携带 `--app.ai.tool.exec-timeout=1ms`：S-09 要验证后端工具执行超时
 * （outcome=timeout / TOOL_TIMEOUT / executed=false）；该 1ms 会连带杀死 create_task 等
 * 需要真实执行成功的工具，故不得与 17b 的 S-11（create_task 创建后 UI stop）同档。
 * 17b 的预算/前端工具超时档由 `playwright.unlock-budget.config.ts` 承载（total-budget=8s +
 * frontend-tool-timeout=4s，无 1ms）。
 *
 * 本档独占端口段 221xx-222xx / DB 10（降级 7）/ RUNDIR / 产物目录。
 * 运行：cd frontend && npx playwright test --config playwright.unlock-timeout.config.ts
 */
process.env.E2E_RUN_DIR ??= 'test-results/.e2e-run-unlock-timeout'
process.env.E2E_BACKEND_PORT ??= '22130'
process.env.E2E_DEGRADED_BACKEND_PORT ??= '22131'
process.env.E2E_STUB_PORT ??= '22199'
process.env.E2E_APP_PORT ??= '22201'
process.env.E2E_DEGRADED_APP_PORT ??= '22202'
process.env.E2E_REDIS_DB ??= '10'
process.env.E2E_REDIS_DB_DEGRADED ??= '7'
process.env.E2E_EXTRA_BACKEND_ARGS ??= '--app.ai.tool.exec-timeout=1ms'

const appBase = process.env.E2E_APP ?? `http://127.0.0.1:${process.env.E2E_APP_PORT}`
const isCI = !!process.env.CI

export default defineConfig({
  testDir: './e2e',
  testMatch: /17c-unlock-timeout\.spec\.ts/,
  fullyParallel: false,
  forbidOnly: isCI,
  retries: 0,
  workers: 1,
  timeout: 120_000,
  expect: { timeout: 15_000 },
  reporter: [
    ['list'],
    ['html', { outputFolder: process.env.E2E_REPORT_DIR ?? 'test-results/html-unlock-timeout', open: 'never' }]
  ],
  outputDir: process.env.E2E_OUTPUT_DIR ?? 'test-results/artifacts-unlock-timeout',
  grep: new RegExp(process.env.E2E_MODE === 'real' ? '@real' : '@stub'),
  globalSetup: './e2e/support/global-setup.ts',
  globalTeardown: './e2e/support/global-teardown.ts',
  use: {
    baseURL: appBase,
    locale: 'zh-CN',
    timezoneId: 'Asia/Shanghai',
    trace: 'retain-on-failure',
    screenshot: 'only-on-failure',
    video: 'off',
    viewport: { width: 1440, height: 900 },
    launchOptions: { args: ['--disable-backgrounding-occluded-windows', '--disable-renderer-backgrounding'] }
  },
  projects: [
    {
      name: 'chromium',
      // 设备预设自带 viewport 1280×720，会覆盖顶层 use 的同名键（project.use 合并在后）；
      // 故在展开之后显式写回 1440×900，保证实际生效的是顶层口径。
      use: { ...devices['Desktop Chrome'], viewport: { width: 1440, height: 900 } }
    }
  ]
})
