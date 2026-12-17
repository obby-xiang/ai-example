/**
 * 批③ 11b · G 域（GF 生成式表单）
 *
 * 蓝本：docs/research/设计-真机E2E用例全集-2026-10-23.md §2.5。
 * 批① 已覆盖 G-07（七型渲染）/ G-18（boolean 真实坐标），本文件做其余 G 条。
 * 原 T 域（表格工具场景）随表格模型工具退出注册表与主桩 `SHEET-*` 路由删除一并退役，
 * 不再以已删路由驱动旧工具卡。
 *
 * 桩的两条硬约束（决定了用例怎么写）：
 * 1. 会话指纹 = 首条 user 消息 ⇒ 每条提示词带唯一字母后缀；
 * 2. 上下文里出现 role=tool 后不再发起工具调用（收敛契约③）⇒ 一个会话只出一张卡/一次工具调用
 *    （「同会话两轮 GF」这种形态因此单开 11c-gf2.spec.ts + 本域桩，见 L-92）。
 */
import { expect, test, type APIRequestContext, type Page } from '@playwright/test'
import {
  openApp,
  openPath,
  sendMessage,
  until,
  waitRoundSettled,
  waitRoundSettledDismissingPending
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
  toolMessagesOf,
  uniq,
  watchPost,
  type CurrentRun
} from './support/hgta'
import { aiRequestOptions, newAiSession } from './support/ai-identity'

function pendingOf(run: CurrentRun): Record<string, unknown> | undefined {
  return (run.pendingEntries ?? [])[0]
}

async function openForm(page: Page, message: string): Promise<void> {
  await openApp(page)
  await sendMessage(page, message)
  await expect(page.locator('[data-testid="gf-fields"]')).toBeVisible({ timeout: 40_000 })
}

async function formRefs(request: APIRequestContext, sid: string): Promise<{ runId: string; toolCallId: string }> {
  const run = await currentRun(request, sid)
  const entry = pendingOf(run)
  return { runId: String(run.runId ?? ''), toolCallId: String(entry?.toolCallId ?? '') }
}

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

// ── G 域 ────────────────────────────────────────────────────────────────────

test.describe('@stub G 生成式表单', () => {
  test('E2E-G02 CLARIFY 回灌续跑：提交 200、本轮续跑到落定、模型收到值 JSON', async ({ page }) => {
    const suffix = uniq()
    const prompt = `scenario=CLARIFY 用例G02-${suffix}`
    await openForm(page, prompt)
    // CLARIFY 型的两个字段（标题在卡头，不在 fields 容器里）
    await expect(page.locator('#gf-field-exportScope')).toBeVisible()
    await expect(page.locator('#gf-field-includeInactive')).toHaveAttribute('type', 'checkbox')

    await page.locator('#gf-field-exportScope').selectOption('ALL')
    const include = page.locator('#gf-field-includeInactive')
    const box = await include.boundingBox()
    expect(box).not.toBeNull()
    await page.mouse.click(box!.x + box!.width / 2, box!.y + box!.height / 2)
    await expect(include).toBeChecked()

    const posted = page.waitForResponse(
      (res) => res.url().includes('/api/ai/frontend-tool-result') && res.request().method() === 'POST',
      { timeout: 20_000 }
    )
    await page.locator('[data-testid="gf-submit"]').click()
    expect((await posted).status()).toBe(200)

    await waitRoundSettled(page, 60_000)
    await expect(page.locator('[data-testid="gf-submit"]')).toHaveCount(0)
    // 提交成功 ⇒ 草稿镜像即清（G-16 的提交收口）
    expect(await draftKeys(page)).toHaveLength(0)

    // 模型侧真收到了值 JSON：续轮请求里的 tool 消息含两个字段名与取值
    const calls = stubCalls(prompt)
    expect(calls.length).toBeGreaterThanOrEqual(2)
    const continuation = calls[calls.length - 1]
    expect(continuation).toContain('exportScope')
    expect(continuation).toContain('ALL')
    expect(continuation).toContain('includeInactive')
  })

  test('E2E-G03 取消路径：回灌 cancelled=true、无挂起残留、输入解禁、本轮可继续', async ({ page }) => {
    await openForm(page, `scenario=FILTER 用例G03-${uniq()}`)
    await page.locator('#gf-field-keyword').fill('待取消')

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

  test('E2E-G04/G17 复核拒绝点亮字段：400 FORM_RESULT_REJECTED、按 key 点亮、改值后重发成功', async ({ page }) => {
    await openForm(page, `scenario=FILTER 用例G04-${uniq()}`)
    await page.locator('#gf-field-keyword').fill('E2E 复核')
    await page.locator('#gf-field-effectiveDate').fill('2026-10-23')
    await page.locator('#gf-field-scope').selectOption('XN')

    // 让线上请求体里的 enum 值越出选项（前端自校验通过、后端复核拒绝的真实分支）
    await page.route('**/api/ai/frontend-tool-result', async (route) => {
      const data = route.request().postData() ?? ''
      const tampered = data.replaceAll('XN', 'ZZ')
      await route.continue(tampered === data ? {} : { postData: tampered })
    })

    const rejected = page.waitForResponse(
      (res) => res.url().includes('/api/ai/frontend-tool-result') && res.request().method() === 'POST',
      { timeout: 20_000 }
    )
    await page.locator('[data-testid="gf-submit"]').click()
    const response = await rejected
    expect(response.status()).toBe(400)
    const payload = (await response.json()) as {
      code?: string
      data?: { retryable?: boolean; issues?: Array<{ key?: string; code?: string }> }
      errors?: Array<{ key?: string; code?: string }>
      issues?: Array<{ key?: string; code?: string }>
    }
    const text = JSON.stringify(payload)
    expect(text).toContain('FORM_RESULT_REJECTED')
    expect(text).toContain('VALUE_OUT_OF_OPTIONS')
    expect(text).toMatch(/"retryable"\s*:\s*true/)

    // 挂起仍在等待：表单回到填写态，且按 key 点亮了 scope 字段
    await expect(page.locator('[data-testid="gf-submit"]')).toBeVisible({ timeout: 20_000 })
    const fieldError = page.locator('#gf-field-scope-error')
    await expect(fieldError).toBeVisible({ timeout: 20_000 })
    await expect(fieldError).toContainText('不在选项内')
    await expect(page.locator('#gf-field-scope')).toHaveAttribute('aria-invalid', 'true')
    // 读屏播报（错误 live region）非空
    await expect(page.locator('[data-testid="gf-live-region"]')).not.toBeEmpty()

    // 改值后重发成功
    await page.unroute('**/api/ai/frontend-tool-result')
    await page.locator('#gf-field-scope').selectOption('HD')
    const ok = page.waitForResponse(
      (res) => res.url().includes('/api/ai/frontend-tool-result') && res.request().method() === 'POST',
      { timeout: 20_000 }
    )
    await page.locator('[data-testid="gf-submit"]').click()
    expect((await ok).status()).toBe(200)
    await waitRoundSettled(page, 60_000)
    await expect(page.locator('[data-testid="gf-submit"]')).toHaveCount(0)
  })

  test('E2E-G05 回灌幂等：重复回灌冲突 409、不二次推进', async ({ request }) => {
    const sid = await newAiSession(API)
    const chat = await chatFrames(request, { sessionId: sid, message: `scenario=FILTER 用例G05-${uniq()}`, context: { page: 'tasks' } })
    expect(chat.frames.map((frame) => String(frame.type))).toContain('frontend_tool_request')
    const { runId, toolCallId } = await formRefs(request, sid)
    const body = { runId, toolCallId, result: JSON.stringify({ keyword: '幂等' }) }

    const first = await apiPostRaw(request, '/api/ai/frontend-tool-result', body)
    expect(first.status).toBe(200)
    const second = await apiPostRaw(request, '/api/ai/frontend-tool-result', body)
    expect(second.status).toBe(409)
    expect(second.text).toContain('DUPLICATE_TOOL_CALL_ID')

    // 不二次推进：挂起条目只前进一步（终态 FRONTEND_RESULT 邻近值），且台账里只有一个该 toolCallId
    const pendings = await apiGet<Array<Record<string, unknown>>>(request, `/api/ai/pending/${runId}`)
    const mine = pendings.filter((item) => item.toolCallId === toolCallId)
    expect(mine).toHaveLength(1)
    expect(mine[0]?.status).not.toBe('PENDING')
  })

  test('E2E-G06 入参闸门：非法联动 schema 被拒、不挂起、不下发坏表单（表达式不求值）', async ({ request }) => {
    const sid = await newAiSession(API)
    const chat = await chatFrames(request, { sessionId: sid, message: `gf-expr-linkage 用例G06-${uniq()}`, context: { page: 'tasks' } })
    expect(chat.status).toBe(200)
    const types = chat.frames.map((frame) => String(frame.type))
    // schema 系统拒绝只回执模型（浏览器实测批）：不下发请求帧、不落任何卡片帧 ——
    // 否则用户先看见一张"已拒绝"的表单卡，模型改对后又落一张可用卡。
    // 不再用正文里出现错误码代理"模型被告知"：帧静默后 SSE 正文只剩模型自己的措辞。
    expect(types).not.toContain('frontend_tool_request')
    expect(types).not.toContain('frontend_tool_result')
    expect(
      chat.frames.filter((frame) => String(frame.type) === 'tool_start' && String(frame.name) === 'generative_form')
    ).toHaveLength(0)
    // 轮继续并正常收尾
    expect(types).toContain('done')
    const run = await currentRun(request, sid)
    expect(run.awaitingExternal ?? false).toBe(false)

    // 零卡帧 ≠ 任意静默：被拒的那次调用必须在账上留下**具体的联动拒绝**证据。
    // 结算条目已不再出现在实时 /pending（0c74f20f 起清理更快），改从 /history 的
    // toolCallStates（终态 + code）与 toolResponses（resultText）取证。
    let code = ''
    let result = ''
    await until(async () => {
      const history = await apiGet<{ messages: Array<Record<string, unknown>> }>(request, `/api/ai/history/${sid}`)
      const responses = new Map<string, string>()
      for (const message of history.messages) {
        for (const response of (message.toolResponses as Array<Record<string, unknown>> | undefined) ?? []) {
          const id = String(response.id ?? '')
          if (id) responses.set(id, String(response.responseData ?? ''))
        }
      }
      for (const message of history.messages) {
        const states = (message.toolCallStates as Record<string, Record<string, unknown>> | undefined) ?? {}
        for (const call of (message.toolCalls as Array<Record<string, unknown>> | undefined) ?? []) {
          if (String(call.name) !== 'generative_form') continue
          const id = String(call.id ?? '')
          const state = states[id]
          if (String(state?.status ?? '') !== 'REJECTED_ARGUMENTS') continue
          code = String(state?.code ?? '')
          result = responses.get(id) ?? ''
          return true
        }
      }
      return false
    }, 15_000, '历史出现 generative_form 的 REJECTED_ARGUMENTS 证据')
    // 条目码 = schema 级系统拒绝（服务端写入的终态事实）；具体原因在 result 文本里。
    expect(code).toBe('FORM_SCHEMA_REJECTED')
    // 具体原因 = 联动条件表达式非法（不是"槽位已知"或别的静默原因）。
    // result 是回给模型的人读原因（不带错误码字面量），按字段与拒因断言。
    expect(result).toContain('visibleWhen')
    expect(result).toContain('不接受表达式字符串')
  })

  test('E2E-G08 longText 上限 2000 / text 上限 200：前端即时拦、后端 400 VALUE_TOO_LONG', async ({ page, request }) => {
    const prompt = `gf-longtext 用例G08-${uniq()}`
    await openForm(page, prompt)
    const memo = page.locator('#gf-field-memo')
    const short = page.locator('#gf-field-short')
    await expect(memo).toHaveAttribute('maxlength', '2000')
    await expect(short).toHaveAttribute('maxlength', '200')

    // 2000 字填满后再敲一个字符：即时拦在 2000（不静默截断已输入内容）
    await memo.fill('长'.repeat(2000))
    await memo.pressSequentially('X')
    expect((await memo.inputValue()).length).toBe(2000)

    // 后端也拒：直接回灌一个 2001 字的值
    const { runId, toolCallId } = await formRefs(request, await sidOf(page))
    const tooLong = await apiPostRaw(request, '/api/ai/frontend-tool-result', {
      runId,
      toolCallId,
      result: JSON.stringify({ memo: '长'.repeat(2001) })
    })
    expect(tooLong.status).toBe(400)
    expect(tooLong.text).toContain('VALUE_TOO_LONG')
    // 挂起仍在等待（可改后重发）
    await expect(page.locator('[data-testid="gf-submit"]')).toBeVisible()
  })

  test('E2E-G09 联动 visibleWhen：A 值决定 B 可见性，且不执行表达式', async ({ page }) => {
    await openForm(page, `gf-linkage 用例G09-${uniq()}`)
    const detail = page.locator('#gf-field-detail')
    const kind = page.locator('#gf-field-kind')

    // A2（依赖不满足）⇒ 不可见
    await kind.selectOption('A2')
    await expect(detail).toHaveCount(0)
    // A1（依赖满足）⇒ 可见
    await kind.selectOption('A1')
    await expect(detail).toBeVisible()
    await detail.fill('明细值')
    // A2 ⇒ 再次隐藏（隐藏字段的值不进回灌体）
    await kind.selectOption('A2')
    await expect(detail).toHaveCount(0)
    await kind.selectOption('A1')
    await expect(detail).toBeVisible()
    await expect(detail).toHaveValue('明细值')
  })

  test('E2E-G10 联动 requiredWhen/disabledWhen：必填与禁用随 A 变化', async ({ page }) => {
    await openForm(page, `gf-linkage 用例G10-${uniq()}`)
    const kind = page.locator('#gf-field-kind')
    const detail = page.locator('#gf-field-detail')
    const note = page.locator('#gf-field-note')

    await kind.selectOption('A1')
    await expect(detail).toHaveAttribute('aria-required', 'true')
    await expect(note).toBeEnabled()

    await kind.selectOption('A2')
    await expect(note).toBeDisabled()
    // A2 时 detail 不可见 ⇒ 必填随可见性一起消失（不会拦表单）
    await expect(detail).toHaveCount(0)
    await expect(page.locator('[data-testid="gf-submit"]')).toBeEnabled()
  })

  test('E2E-G13 依赖深度上限 2：四层联动被拒（fail-closed，不猜）', async ({ request }) => {
    const sid = await newAiSession(API)
    const chat = await chatFrames(request, { sessionId: sid, message: `gf-deep-linkage 用例G13-${uniq()}`, context: { page: 'tasks' } })
    expect(chat.status).toBe(200)
    const types = chat.frames.map((frame) => String(frame.type))
    // 与 G06 同口径：schema 系统拒绝只回执模型，用户面零卡片（不下发请求帧、不落失败卡帧）
    expect(types).not.toContain('frontend_tool_request')
    expect(types).not.toContain('frontend_tool_result')
    expect(
      chat.frames.filter((frame) => String(frame.type) === 'tool_start' && String(frame.name) === 'generative_form')
    ).toHaveLength(0)
    // 轮继续并正常收尾
    expect(types).toContain('done')
    const run = await currentRun(request, sid)
    expect(run.awaitingExternal ?? false).toBe(false)
  })

  test('E2E-G16 草稿生命周期：只在 sessionStorage、取消即清、不用 localStorage、无倒计时', async ({ page }) => {
    await openForm(page, `scenario=FILTER 用例G16-${uniq()}`)
    await page.locator('#gf-field-keyword').fill('草稿值')

    // 草稿按 toolCallId 单键落 sessionStorage（且只有这一个键）
    await until(async () => (await draftKeys(page)).length === 1, 10_000, '草稿键写入')
    const keys = await draftKeys(page)
    expect(keys[0]).toMatch(/^cm\.ai\.form\.draft\./)
    const localKeys = await page.evaluate(() => {
      const out: string[] = []
      for (let i = 0; i < localStorage.length; i += 1) {
        const key = localStorage.key(i)
        if (key && key.startsWith('cm.ai.form.draft.')) out.push(key)
      }
      return out
    })
    expect(localKeys).toHaveLength(0)

    // 全程无倒计时文案
    const panelText = await page.locator('[data-testid="ai-panel"], aside').first().innerText()
    expect(panelText).not.toMatch(/倒计时|剩余\s*\d+\s*秒/)

    // 取消 ⇒ 草稿清空
    await page.locator('[data-testid="gf-cancel"]').click()
    await until(async () => (await draftKeys(page)).length === 0, 15_000, '取消后草稿清空')
  })

})

test.describe('@real G 生成式表单（真模型）', () => {
  /**
   * G-01（新契约，2026-10-30）：SET_CONDITIONS 表单只由宿主在 QUERY_COND 统一发放，
   * 模型不得自行下发。本条因此不再按"模型愿不愿意发表单"做概率采样，而走确定性的宿主链：
   * 任务真实停在 QUERY_COND + 条件未决定 ⇒ 下一轮 AI 由宿主挂出唯一一张条件表；
   * 回灌后本轮收尾，不再出现第二张条件表。
   */
  test('E2E-G01 宿主在 QUERY_COND 统一发条件表（真模型，单轮）', async ({ page, request }) => {
    test.setTimeout(300_000)
    const title = `E2E-G01-${uniq()}`
    const task = await apiPost<{ id: number }>(request, '/api/tasks', { type: 'EXPORT', title })
    await apiPost(request, `/api/tasks/${task.id}/select-defs`, { defCodes: ['CURRENCY'] })
    const stepRes = await request.put(
      `${API}/api/tasks/${task.id}/step`,
      aiRequestOptions(`/api/tasks/${task.id}/step`, { data: { step: 'QUERY_COND' } })
    )
    expect(stepRes.status()).toBe(200)

    await openPath(page, `/export?taskId=${task.id}`)
    await expect(page.locator('footer')).toContainText('task:EXPORT/QUERY_COND', { timeout: 30_000 })

    // 下一轮 AI 进入 QUERY_COND 且条件未决定 ⇒ 宿主（不是模型）下发一次 SET_CONDITIONS 表单。
    await sendMessage(page, `请继续处理任务 ${task.id} 的筛选条件。`)
    const form = page
      .locator('[data-testid^="gf-form-"]')
      .filter({ has: page.locator('[data-testid="gf-submit"]') })
      .last()
    await expect(form).toBeVisible({ timeout: 60_000 })
    // 宿主条件表形状：单个非必填长文本 conditions（不是模型自定义字段面）。
    await expect(form.locator('#gf-field-conditions')).toBeVisible()
    await expect(form).toContainText('筛选条件')

    await form.locator('#gf-field-conditions').fill('币种代码等于 CNY')
    const posted = page.waitForResponse(
      (res) => res.url().includes('/api/ai/frontend-tool-result') && res.request().method() === 'POST',
      { timeout: 30_000 }
    )
    await form.locator('[data-testid="gf-submit"]').click()
    expect((await posted).status()).toBe(200)

    // 续跑里可能追加确认门/其它挂起面 ⇒ 逐个收掉再等收敛；条件表本身不得再发第二张。
    await waitRoundSettledDismissingPending(page, 120_000)
    await expect(page.locator('[data-testid^="gf-form-"]')).toHaveCount(1)
    await expect(page.locator('[data-testid="gf-error"]')).toHaveCount(0)
  })
})

/** 桩落档里该指纹的全部上游请求（tool 消息原文拼接）。 */
function stubCalls(firstUserText: string): string[] {
  return stubRequestsFor(firstUserText).map((item) => JSON.stringify(toolMessagesOf(item.body)))
}


