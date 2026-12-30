/**
 * start_review 连续刷新恢复矩阵 · 真实浏览器验收 oracle。
 *
 * 使用真实 Chromium + 真实前端应用 + 真实页面 reload；仅以网络路由夹具提供 `/api/ai/history`
 * 与 `/api/ai/runs/current` 的权威响应（不伪造 SSE，不篡改业务数据），验证连续 3 次整页刷新：
 * - 已受理 running（preflight.submission.reviewerId=102，无 tool_result）：保留 102、只读提交中、零 confirm/chat/frontend-tool-result；
 * - 成功：只读表单保留 102、零写请求；
 * - 取消：不保存业务数据，只读表单非空白、按钮禁用，候选可为空，零写请求；
 * - PRECHECK_FAILED：普通失败卡，不复活交互卡，零写请求。
 *
 * 运行（后续真实复跑）：
 *   cd frontend && npx playwright test e2e/start-review-refresh-matrix.spec.ts --grep @stub
 */
import { expect, test, type Page, type Route } from '@playwright/test'
import { openApp } from './support/helpers'

const SESSION = 'sess-start-review-refresh-matrix'
const RUN = 'run-start-review-refresh-matrix'
const TOOL_ID = 'sr-matrix'
const OPTIONS = [
  { value: '102', label: '复核人02' },
  { value: '103', label: '复核人03' }
]
const REVIEW_RESULT = {
  taskId: '3',
  reviewerId: '102',
  reviewerName: '复核人02',
  reviewStatus: 'PENDING_REVIEW',
  currentStep: 'REVIEW',
  reviewPrecheckJobId: '41'
}
const REVIEW_RESULT_JSON = JSON.stringify(REVIEW_RESULT)

type FlexiblePreflight = {
  target: { review: { taskId: string; precheckJobId: string; options: Array<{ value: string; label: string }> } }
  impact: string
  submission?: unknown
}

function preflight(options: { options?: Array<{ value: string; label: string }>; submission?: unknown } = {}): FlexiblePreflight {
  return {
    target: {
      review: {
        taskId: '3',
        precheckJobId: '41',
        options: options.options ?? OPTIONS
      }
    },
    impact: '批准后把当前任务提交给所选复核人。',
    ...(options.submission === undefined ? {} : { submission: options.submission })
  }
}

function historyPayload(
  state: Record<string, unknown>,
  responseData?: string
): Record<string, unknown> {
  const count = responseData === undefined ? 2 : 3
  return {
    sessionId: SESSION,
    count,
    total: String(count),
    hasMore: false,
    revision: '0',
    events: [],
    messages: [
      { type: 'USER', text: '提交复核' },
      {
        type: 'ASSISTANT',
        text: '',
        runId: RUN,
        entryId: 'entry-sr-matrix',
        segments: [{ kind: 'tool', toolCallId: TOOL_ID, seq: '11' }],
        toolCalls: [{ id: TOOL_ID, type: 'function', name: 'start_review', arguments: '{}' }],
        toolCallStates: {
          [TOOL_ID]: {
            kind: 'CONFIRM',
            ...state
          }
        }
      },
      ...(responseData === undefined ? [] : [{
        type: 'TOOL',
        toolResponses: [{ id: TOOL_ID, name: 'start_review', responseData }]
      }])
    ]
  }
}

const APPROVED_RUNNING = historyPayload({
  status: 'APPROVED',
  decision: 'approved',
  preflight: preflight({ submission: { reviewerId: '102' } })
})
const SUCCEEDED = historyPayload({
  status: 'EXECUTED',
  outcome: 'ok',
  decision: 'approved',
  preflight: preflight({ submission: { reviewerId: '102' } })
}, REVIEW_RESULT_JSON)
const CANCELLED = historyPayload({
  status: 'REJECTED',
  outcome: 'rejected',
  decision: 'rejected',
  preflight: preflight({ options: [] })
}, '已拒绝，本次未执行。')
const PRECHECK_FAILED = historyPayload({
  status: 'PRECHECK_FAILED',
  outcome: 'failed',
  code: 'PRECHECK_FAILED',
  userTextCode: 'PRECHECK_FAILED',
  userTextArgs: { reasons: ['PREPARATION_REQUIRED'] },
  preflight: preflight()
}, '本次操作未执行，请先完成以下准备：\n- 当前操作的前置条件尚未满足')

interface RequestCounter {
  sideEffects: string[]
  history: number
}

function trackRequests(page: Page): RequestCounter {
  const counter: RequestCounter = { sideEffects: [], history: 0 }
  page.on('request', (request) => {
    const url = new URL(request.url())
    const path = url.pathname
    if (path === '/api/ai/history' || path.startsWith('/api/ai/history/')) {
      counter.history += 1
    }
    if (request.method() === 'POST' && [
      '/api/ai/chat',
      '/api/ai/confirm',
      '/api/ai/frontend-tool-result'
    ].includes(path)) {
      counter.sideEffects.push(`${request.method()} ${path}`)
    }
  })
  return counter
}

async function installHistoryRoutes(page: Page, payload: Record<string, unknown>): Promise<void> {
  await page.route('**/api/ai/history/**', (route: Route) => route.fulfill({
    status: 200,
    contentType: 'application/json',
    body: JSON.stringify(payload)
  }))
  await page.route('**/api/ai/runs/current**', (route: Route) => route.fulfill({
    status: 200,
    contentType: 'application/json',
    body: JSON.stringify({
      found: false,
      runId: null,
      snapshotStatus: null,
      pendingEntries: [],
      unresolvedExternal: [],
      awaitingExternal: false,
      archiveMaxSeq: '0'
    })
  }))
  await page.route('**/api/ai/session/*/status', (route: Route) => route.fulfill({
    status: 200,
    contentType: 'application/json',
    body: JSON.stringify({ success: true, data: { state: 'ALIVE' } })
  }))
}

async function reloadThreeTimes(page: Page): Promise<void> {
  for (let round = 1; round <= 3; round += 1) {
    await page.reload({ waitUntil: 'domcontentloaded' })
    await expect(page.locator('[data-testid="composer-input"]')).toBeVisible({ timeout: 30_000 })
    await expect(page.locator('[data-testid="start-review-card"]')
      .or(page.locator(`[data-testid="tool-card-${TOOL_ID}"]`)).first())
      .toBeVisible({ timeout: 30_000 })
  }
}

test.describe('@stub start_review 连续刷新恢复矩阵 oracle', () => {
  test('O-SR-01 已受理 running 无 tool_result：连续 3 次 reload 保留 102 且零写请求', async ({ page }) => {
    await installHistoryRoutes(page, APPROVED_RUNNING)
    const counter = trackRequests(page)
    await openApp(page)
    await expect(page.locator('[data-testid="start-review-card"]')).toHaveCount(1, { timeout: 30_000 })
    await reloadThreeTimes(page)

    await expect(page.locator('[data-testid="start-review-card"]')).toHaveCount(1)
    const select = page.locator('[data-testid="start-review-options"]')
    await expect(select).toHaveValue('102')
    await expect(select).toBeDisabled()
    await expect(page.locator('[data-testid="start-review-submit"]')).toBeDisabled()
    await expect(page.locator('[data-testid="start-review-cancel"]')).toBeDisabled()
    await expect(page.locator(`[data-testid="pending-card-${TOOL_ID}"]`)).toHaveCount(0)
    expect(counter.history).toBeGreaterThanOrEqual(3)
    expect(counter.sideEffects).toEqual([])
  })

  test('O-SR-02 成功后连续 3 次 reload：原只读表单保留 102、零写请求', async ({ page }) => {
    await installHistoryRoutes(page, SUCCEEDED)
    const counter = trackRequests(page)
    await openApp(page)
    await expect(page.locator('[data-testid="start-review-card"]')).toHaveCount(1, { timeout: 30_000 })
    await reloadThreeTimes(page)

    await expect(page.locator('[data-testid="start-review-card"]')).toHaveCount(1)
    await expect(page.locator('form')).toBeVisible()
    await expect(page.locator('[data-testid="start-review-reviewer-label"]')).toBeVisible()
    await expect(page.locator('[data-testid="start-review-options"]')).toHaveValue('102')
    await expect(page.locator('[data-testid="start-review-options"]')).toBeDisabled()
    await expect(page.locator('[data-testid="start-review-actions"]')).toHaveCount(0)
    await expect(page.locator('[data-testid="start-review-submit"]')).toHaveCount(0)
    await expect(page.locator('[data-testid="start-review-cancel"]')).toHaveCount(0)
    expect(counter.sideEffects).toEqual([])
  })

  test('O-SR-03 取消后连续 3 次 reload：不保存业务数据、只读表单非空白可空候选、零写请求', async ({ page }) => {
    await installHistoryRoutes(page, CANCELLED)
    const counter = trackRequests(page)
    await openApp(page)
    await expect(page.locator('[data-testid="start-review-card"]')).toHaveCount(1, { timeout: 30_000 })
    await reloadThreeTimes(page)

    await expect(page.locator('[data-testid="start-review-card"]')).toHaveCount(1)
    await expect(page.locator('form')).toBeVisible()
    await expect(page.locator('[data-testid="start-review-reviewer-label"]')).toBeVisible()
    await expect(page.locator('[data-testid="start-review-options"]')).toHaveValue('')
    await expect(page.locator('[data-testid="start-review-options"]')).toBeDisabled()
    await expect(page.locator('[data-testid="start-review-actions"]')).toHaveCount(0)
    await expect(page.locator('[data-testid="start-review-submit"]')).toHaveCount(0)
    await expect(page.locator('[data-testid="start-review-cancel"]')).toHaveCount(0)
    await expect(page.locator('[data-testid^="start-review-option-"]')).toHaveCount(0)
    await expect(page.locator(`[data-testid="pending-card-${TOOL_ID}"]`)).toHaveCount(0)
    expect(counter.sideEffects).toEqual([])
  })

  test('O-SR-04 PRECHECK_FAILED 连续 3 次 reload：始终普通失败卡、不复活交互卡、零写请求', async ({ page }) => {
    await installHistoryRoutes(page, PRECHECK_FAILED)
    const counter = trackRequests(page)
    await openApp(page)
    await expect(page.locator(`[data-testid="tool-card-${TOOL_ID}"]`)).toBeVisible({ timeout: 30_000 })
    await reloadThreeTimes(page)

    await expect(page.locator('[data-testid="start-review-card"]')).toHaveCount(0)
    await expect(page.locator('[data-testid="start-review-options"]')).toHaveCount(0)
    await expect(page.locator('[data-testid="start-review-submit"]')).toHaveCount(0)
    await expect(page.locator('[data-testid="start-review-cancel"]')).toHaveCount(0)
    await expect(page.locator(`[data-testid="tool-card-${TOOL_ID}"]`)).toBeVisible()
    await expect(page.locator(`[data-testid="tool-card-${TOOL_ID}"]`)).toContainText('本次操作未执行，请先完成以下准备：')
    expect(counter.sideEffects).toEqual([])
  })
})
