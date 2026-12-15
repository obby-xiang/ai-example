/**
 * 真机 E2E · 批③ L 域（工具全量面）—— 12b
 *
 * 蓝本：`docs/research/设计-真机E2E用例全集-2026-10-23.md` §2.24（L-01…L-18）。
 * 本文件承接可在**当前桩与产品面**上真机承载的 11 条；L-02…L-08 不可承载，
 * 理由（缺桩路由 / 无直接调用面）见交付报告。
 *
 * 执行路径：
 *   - 后端工具：真模型路径（桩下发 → 后端执行 → 卡面）与只读披露端点 `GET /api/ai/tools`；
 *   - 前端工具：真模块直调 `executeFrontendTool`（真 DOM、真下载、真落库）。
 */
import { expect, test, type APIRequestContext, type Page } from '@playwright/test'
import { E2E_DEF_CODE, apiUrl, createExportedTask, sendMessage, waitRoundSettled } from './support/helpers'
import { aiIdentityHeaders } from './support/ai-identity'
import {
  ensureVlStack,
  stopVlStack,
  VL_API,
  vlCall,
  vlOpenApp,
  vlSnapshotWithRegion
} from './support/helpers-vl'

function mark(tag: string): string {
  return `${tag} ${Date.now()}-${Math.floor(Math.random() * 1000)}`
}

interface ToolView {
  name: string
  titleKey: string
  lang: string
  riskLevel: string
  channel: string
  scopePatterns: string[]
}

async function toolsFor(request: APIRequestContext, query: string): Promise<{ toolNames: string[]; tools: ToolView[] }> {
  const res = await request.get(`${VL_API}/api/ai/tools?${query}`)
  expect(res.ok()).toBe(true)
  const body = (await res.json()) as { data: { toolNames: string[]; tools: ToolView[] } }
  return body.data
}


/** 前端工具回执（`executeFrontendTool` 的返回面）。 */
interface ToolOutcome {
  outcome?: string
  availability?: string
  result?: string
  code?: string
}

/**
 * 轮询一次前端工具调用，直到回执满足**就绪判据**（L-109）。
 *
 * 这页面上有三层"晚于断言"的注册：SpreadJS 引擎挂载（~1s）、页面的 `registerPageHandler`
 * 处理器、以及区域注册表（页面首帧后还可能被 Vite 重载整体重建）。于是同一段代码
 * 既可能打到"适配器还没就绪"（`0 列` / `当前页面没有可操作的表格`），也可能打到
 * "页面处理器还没注册"（回执变成后端的 ui_event 错误文案）。旧写法用 `outcome === 'ok'`
 * 当就绪判据 —— 而 `已匹配 0/4 列` 恰恰是 outcome=ok 的错误数据面，于是假红。
 * 这里让调用方给出**正向判据**（真拿到期望内容才算就绪），轮询有界，超时返回末次回执由断言报错。
 */
async function callUntil(
  page: import('@playwright/test').Page,
  name: string,
  args: Record<string, unknown>,
  ready: (view: ToolOutcome) => boolean,
  timeoutMs = 30_000
): Promise<ToolOutcome> {
  const deadline = Date.now() + timeoutMs
  let last: ToolOutcome = {}
  while (Date.now() < deadline) {
    last = await vlCall(page, name, args)
    if (ready(last)) return last
    await page.waitForTimeout(600)
  }
  return last
}

/** 造一个停在选择步、只选了指定配置的导出任务（人工下一步/筛选卡的起点）。 */
async function createExportTaskAtSelectDefs(
  request: APIRequestContext,
  defCodes: string[] = ['MERP_HTAX_SS_040']
): Promise<number> {
  const task = await postTaskApi<{ id: number }>(request, '/api/tasks', {
    type: 'EXPORT',
    title: `E2E-VL-SELECT-${Date.now()}`
  })
  await postTaskApi(request, `/api/tasks/${task.id}/select-defs`, { defCodes })
  return task.id
}

/** 任务业务面同样在身份边界内：夹具直连必须带 `X-Tenant-Id` / `X-User-Id`。 */
async function postTaskApi<T>(request: APIRequestContext, path: string, body: unknown): Promise<T> {
  const res = await request.post(apiUrl(path), { data: body, headers: aiIdentityHeaders() })
  if (!res.ok()) throw new Error(`POST ${path} => HTTP ${res.status()} ${await res.text()}`)
  const json = (await res.json()) as { success?: boolean; data?: T }
  if (json.success === false) throw new Error(`POST ${path} => success=false`)
  return json.data as T
}

interface SelectionFlowWrites {
  /** 旧条件直写通道（草案阶段必须 0 次）。 */
  conditionWrites: string[]
  /** 真实导出作业创建（人工提交筛选卡恰好 1 次）。 */
  jobPosts: string[]
}

/**
 * 记录选择 → 筛选提交流程的写请求。
 *
 * <p>"草案阶段零条件写入"与"人工提交恰好一次"都靠请求计数判据：事后读库只证明最终值，
 * 分辨不出提前写 / 重复写。旧条件 PUT 通道已下线，仍保留监听以证明页面不会再走它。
 */
function watchSelectionFlow(page: Page, taskId: number): SelectionFlowWrites {
  const conditionPath = `/api/tasks/${taskId}/items/`
  const jobPath = `/api/tasks/${taskId}/jobs`
  const writes: SelectionFlowWrites = { conditionWrites: [], jobPosts: [] }
  page.on('request', (req) => {
    let path = ''
    try {
      path = new URL(req.url()).pathname
    } catch {
      return
    }
    if (req.method() === 'PUT' && path.startsWith(conditionPath) && path.endsWith('/condition')) {
      writes.conditionWrites.push(path)
    }
    if (req.method() === 'POST' && path === jobPath) {
      writes.jobPosts.push(path)
    }
  })
  return writes
}

/** 人工「下一步」：保存当前选择并打开固定筛选卡（不创建作业）。 */
async function openManualFilterCard(page: Page): Promise<void> {
  await page.getByRole('button', { name: '下一步' }).first().click()
  await expect(page.locator('[data-testid="export-filter-submit"]')).toBeVisible({ timeout: 30_000 })
}

test.describe('@stub L 工具全量面（12b）', () => {
  test.beforeAll(async () => {
    await ensureVlStack()
  })

  test.afterAll(async () => {
    await stopVlStack()
  })

  test('E2E-L01 list_config_defs：真回合列出定义、卡面可读、披露口径为全页可用', async ({ page, request }) => {
    // 披露面：list_config_defs 的 scope 是 `*` ⇒ 任何页面都披露（不被 page 收窄）
    for (const query of ['page=tasks', 'page=definitions', 'page=export']) {
      const data = await toolsFor(request, query)
      expect(data.toolNames).toContain('list_config_defs')
      const meta = data.tools.find((tool) => tool.name === 'list_config_defs')
      expect(meta?.riskLevel).toBe('READ')
      expect(meta?.channel).toBe('BACKEND')
      expect(meta?.scopePatterns).toContain('*')
    }

    // 真回合：桩下发 list_config_defs → 后端真执行 → 卡面可读（不依赖 resultView 也完整）
    await vlOpenApp(page, '/definitions')
    await sendMessage(page, `配置定义 ${mark('L01')}`)
    const card = page.locator('[data-testid^="tool-card-"]').last()
    await expect(card).toBeVisible({ timeout: 30_000 })
    await expect(card.locator('[data-testid^="card-status-"]')).toHaveAttribute('data-state', 'succeeded', { timeout: 20_000 })
    const output = card.locator('[data-testid="tool-output-text"]')
    await expect(output).toContainText(E2E_DEF_CODE)
    await expect(output).toContainText('MERP_HTAX_SS_040')
    await waitRoundSettled(page, 60_000)
  })

  test('E2E-L12 人工下一步 + 筛选卡：草案阶段零条件写入，提交恰好一次', async ({ page, request }) => {
    const taskId = await createExportTaskAtSelectDefs(request, ['MERP_HTAX_SS_040'])
    const writes = watchSelectionFlow(page, taskId)
    await vlOpenApp(page, `/export?taskId=${taskId}`)
    await vlSnapshotWithRegion(page, 'export.selectDefs')

    await openManualFilterCard(page)
    // 当前仅公共计税单元可筛选：配置专属字段不得再出现在卡面
    await expect(page.locator('[data-testid="filter-MERP_HTAX_SS_040-taxRegimeCode"]')).toHaveCount(0)
    // 草案阶段：只填公共条件、不提交 —— 业务库与作业都必须零写入
    await page.locator('[data-testid="filter-__common__-taxCalcCommunityCode"]').click()
    await expect(page.locator('[data-testid="tax-unit-option-0001"]')).toBeVisible({ timeout: 30_000 })
    await page.locator('[data-testid="tax-unit-option-0001"]').click()
    await page.keyboard.press('Escape')
    await page.waitForTimeout(500)
    expect(writes.conditionWrites).toHaveLength(0)
    expect(writes.jobPosts).toHaveLength(0)

    const jobRequest = page.waitForRequest((req) => {
      try {
        return req.method() === 'POST' && new URL(req.url()).pathname === `/api/tasks/${taskId}/jobs`
      } catch {
        return false
      }
    })
    await page.locator('[data-testid="export-filter-submit"]').click()
    const body = (await jobRequest).postDataJSON() as {
      input?: { items?: Array<{ defCode: string; conditions?: Record<string, unknown> }> }
    }

    // 人工提交恰好一次：作业 1 次、旧条件直写 0 次
    expect(writes.jobPosts).toHaveLength(1)
    expect(writes.conditionWrites).toHaveLength(0)
    const item = body.input?.items?.find((entry) => entry.defCode === 'MERP_HTAX_SS_040')
    expect(item?.conditions?.taxCalcCommunityCode).toEqual(['0001'])
    expect(item?.conditions).not.toHaveProperty('taxRegimeCode')
  })

  test('E2E-L12b 人工筛选卡：多值以数组提交，不换义成字符串', async ({ page, request }) => {
    const taskId = await createExportTaskAtSelectDefs(request, ['MERP_HTAX_SS_040'])
    const writes = watchSelectionFlow(page, taskId)
    await vlOpenApp(page, `/export?taskId=${taskId}`)
    await vlSnapshotWithRegion(page, 'export.selectDefs')

    await openManualFilterCard(page)
    // 通用计税单元是唯一多值筛选：选 2 个，提交后必须仍是数组（后端按 IN 语义读取）
    await page.locator('[data-testid="filter-__common__-taxCalcCommunityCode"]').click()
    await expect(page.locator('[data-testid="tax-unit-option-0001"]')).toBeVisible({ timeout: 30_000 })
    await page.locator('[data-testid="tax-unit-option-0001"]').click()
    await page.locator('[data-testid="tax-unit-option-0002"]').click()
    await page.keyboard.press('Escape')

    expect(writes.conditionWrites).toHaveLength(0)
    expect(writes.jobPosts).toHaveLength(0)

    const jobRequest = page.waitForRequest((req) => {
      try {
        return req.method() === 'POST' && new URL(req.url()).pathname === `/api/tasks/${taskId}/jobs`
      } catch {
        return false
      }
    })
    await page.locator('[data-testid="export-filter-submit"]').click()
    const body = (await jobRequest).postDataJSON() as {
      input?: { items?: Array<{ defCode: string; conditions?: Record<string, unknown> }> }
    }

    expect(writes.jobPosts).toHaveLength(1)
    expect(writes.conditionWrites).toHaveLength(0)
    const item = body.input?.items?.find((entry) => entry.defCode === 'MERP_HTAX_SS_040')
    expect(item?.conditions?.taxCalcCommunityCode).toEqual(['0001', '0002'])
    // 数组不得被压成 "0001,0002" 字符串
    expect(typeof item?.conditions?.taxCalcCommunityCode).not.toBe('string')
  })

  test('E2E-L15 download_export_files：真下载事件 + 文件名与产物一致', async ({ page, request }) => {
    const taskId = await createExportedTask(request)
    await vlOpenApp(page, `/export?taskId=${taskId}`)
    await vlSnapshotWithRegion(page, 'export.selectDefs')

    const downloadPromise = page.waitForEvent('download', { timeout: 90_000 })
    const outcome = await callUntil(page, 'download_export_files', { taskId, defCodes: [E2E_DEF_CODE] },
      (view) => String(view.result ?? '').includes(E2E_DEF_CODE))
    const download = await downloadPromise
    const name = download.suggestedFilename()
    expect(name).toContain(E2E_DEF_CODE)
    expect(name).toMatch(/\.(xlsx|zip)$/)
    expect(String(outcome.result ?? '')).toContain(E2E_DEF_CODE)
  })

  test('E2E-L15b 定义列表不可用（0 字段）：download_export_files 必须确定性失败且零下载', async ({ page, request }) => {
    const taskId = await createExportedTask(request)
    // 真机把定义列表打成空（后端仍在，但页面拿不到字段）——0 字段不得按成功载入，更不得
    // 产出空 xlsx 交给浏览器。路由必须在打开页面前挂上（页面挂载即拉定义）。
    await page.route(/\/api\/definitions(\?|$)/, (route) => route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({ success: true, data: [] })
    }))
    await vlOpenApp(page, `/export?taskId=${taskId}`)
    await vlSnapshotWithRegion(page, 'export.selectDefs')

    const outcome = await callUntil(page, 'download_export_files', { taskId, defCodes: [E2E_DEF_CODE] },
      (view) => view.outcome === 'failed' && String(view.result ?? '').includes('字段'))
    expect(String(outcome.outcome)).toBe('failed')
    expect(String(outcome.result ?? '')).toContain('字段')
    expect(String(outcome.result ?? '')).toContain('未触发下载')
    // 浏览器侧一个下载事件都不该发生（空文件比"没有文件"更糟：用户会当成导出结果）
    await expect(page.waitForEvent('download', { timeout: 2_000 })).rejects.toThrow()
  })

  test('E2E-L16 越 scope 的工具不披露也不执行：READ 同样受 scope 约束', async ({ page, request }) => {
    // ① 披露面：任务级 READ 工具（check_job_status）只在对应上下文披露；
    //    已退场的 AI 表格工具在任何上下文都不再披露
    const pageTasks = await toolsFor(request, 'page=tasks')
    expect(pageTasks.toolNames).not.toContain('check_job_status')
    expect(pageTasks.toolNames).not.toContain('inspect_columns')
    const taskCtx = await toolsFor(request, 'page=export&taskType=EXPORT&step=QUERY_COND')
    expect(taskCtx.toolNames).toContain('check_job_status')
    expect(taskCtx.toolNames).not.toContain('inspect_columns')
    const exportCtx = await toolsFor(request, 'page=export&taskType=EXPORT&step=EXPORT')
    expect(exportCtx.toolNames).not.toContain('inspect_columns')
    expect(exportCtx.toolNames).toContain('download_export_files')

    // ② 执行面：不在允许页面时前端工具直接拒执（不静默执行）
    await vlOpenApp(page, '/tasks')
    const denied = await vlCall(page, 'download_export_files', { taskId: 1, defCodes: [E2E_DEF_CODE] })
    expect(denied.outcome).toBe('failed')
    expect(denied.availability).toBe('unavailable')
    expect(String(denied.result)).toContain('不支持下载导出文件')
  })

  test('E2E-L17 工具定义注解契约：titleKey/语言/风险/通道与注解一致', async ({ request }) => {
    const data = await toolsFor(request, 'page=tasks')
    const listTasks = data.tools.find((tool) => tool.name === 'list_tasks')
    expect(listTasks?.titleKey).toBe('tool.list_tasks.title')
    expect(listTasks?.lang).toBe('zh')
    const createTask = data.tools.find((tool) => tool.name === 'create_task')
    expect(createTask?.titleKey).toBe('tool.create_task.title')
    // 只校验注解元数据契约：展示名走前端 i18n，风险/通道来自注解；不校验披露顺序，也不做 YAML 前后对比
    expect(listTasks?.riskLevel).toBe('READ')
    expect(listTasks?.channel).toBe('BACKEND')
  })

  test('E2E-L18 未知工具名 ⇒ 结构化对账：明确不可用、不抛异常、无幽灵卡', async ({ page }) => {
    await vlOpenApp(page, '/tasks')
    const outcome = await vlCall(page, 'definitely_not_a_tool_xyz', {})
    expect(outcome.outcome).toBe('failed')
    expect(outcome.availability).toBe('unavailable')
    expect(String(outcome.result)).toContain('未知前端工具')
    expect(String(outcome.result)).toContain('definitely_not_a_tool_xyz')
    // 不产生幽灵卡：页面上没有新增工具卡
    await expect(page.locator('[data-testid^="tool-card-"]')).toHaveCount(0)
  })
})
