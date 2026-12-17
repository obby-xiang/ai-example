/**
 * 批③c「解锁条目」域专用助手 —— 17-unlock*.spec.ts 私有。
 *
 * 只读复用 `support/helpers.ts` 的公共面（api / 页面驱动 / 夹具构造），不改动任何既有文件。
 *
 * 本域使用的桩面（见 `scripts/README.md` §2.3c）：
 *   - `tool=<name>&args=<json>` 请求级工具路由（L-02…L-08）。
 * 它是**提示词标记**：同一提示词只发一次工具调用（桩的幂等闸），且续轮只发文本
 * （收敛契约 ③），因此「一轮一条请求级工具」是本域用例的固定形态。
 * 上传交接卡场景（A-07/A-08/A-09/A-10/R-17）随 `ui_request_upload` 退出模型工具注册已退役。
 */
import { expect, type APIRequestContext, type Page } from '@playwright/test'
import { api, apiUrl, waitJob, type JobView } from './helpers'
import { aiFetch, aiRequestOptions, newAiSession } from './ai-identity'

export const API_BASE = process.env.E2E_API_BASE
  ?? `http://127.0.0.1:${process.env.E2E_BACKEND_PORT ?? '18330'}`

/** 提示词唯一后缀：桩的会话指纹 = 首条 user 消息，复用同一句话会被判成同一会话。 */
let seq = 0
export function uniq(tag: string): string {
  seq += 1
  return `${tag}-${Date.now().toString(36)}${seq}${Math.random().toString(36).slice(2, 5)}`
}

export interface SseFrame {
  type: string
  seq?: number
  runId?: string
  toolCallId?: string
  name?: string
  ok?: boolean
  executed?: boolean
  status?: string
  outcome?: string
  code?: string | null
  retryable?: boolean
  result?: string
  args?: unknown
  resultView?: { kind?: string; columns?: Array<{ key?: string; label?: string }>; rows?: unknown[] } | null
  usage?: unknown
  [key: string]: unknown
}

export function parseSse(raw: string): SseFrame[] {
  const frames: SseFrame[] = []
  for (const line of raw.split(/\r?\n/)) {
    if (!line.startsWith('data:')) continue
    const payload = line.slice(5).trim()
    if (!payload.startsWith('{')) continue
    try {
      frames.push(JSON.parse(payload) as SseFrame)
    } catch {
      /* 迟到帧/半帧：解析不了即跳过（解析成功与否由断言侧判定） */
    }
  }
  return frames
}

export interface ChatContext {
  page?: string
  taskType?: string
  step?: string
  taskId?: number
  extra?: Record<string, unknown>
}

/**
 * API 层直打 `POST /api/ai/chat`（一次性读完整个流）。
 *
 * 需要写 context 的用例（工具披露面由 `page` / `task:*` 决定）走这里；
 * 需要**中途决策**的用例（确认门）走 UI 的真按钮，不用本函数。
 */
export async function chatStream(
  sessionId: string,
  message: string,
  context?: ChatContext,
  timeoutMs = 180_000
): Promise<{ frames: SseFrame[]; raw: string; status: number }> {
  const resolvedSessionId = /^[1-9]\d*$/.test(sessionId) ? sessionId : await newAiSession(API_BASE)
  const res = await aiFetch(`${API_BASE}/api/ai/chat`, {
    method: 'POST',
    headers: { 'content-type': 'application/json' },
    body: JSON.stringify(context === undefined ? { sessionId: resolvedSessionId, message } : { sessionId: resolvedSessionId, message, context }),
    signal: AbortSignal.timeout(timeoutMs)
  })
  const raw = await res.text()
  return { frames: parseSse(raw), raw, status: res.status }
}

export function framesOf(frames: SseFrame[], type: string): SseFrame[] {
  return frames.filter((frame) => frame.type === type)
}

export function toolResults(frames: SseFrame[]): SseFrame[] {
  return framesOf(frames, 'tool_result')
}
export function doneFrame(frames: SseFrame[]): SseFrame {
  const done = framesOf(frames, 'done')
  expect(done.length, '本轮应恰有 1 个 done').toBe(1)
  return done[0] as SseFrame
}

// ── 页面驱动 ─────────────────────────────────────────────────────────────────

/**
 * 发一句并等本轮收敛（停止钮消失 = 非 loading / 非 suspended）。
 * 挂起类（确认卡 / 表单）**不能**等收敛 —— 它们本来就要停下来等人，
 * 这类用 `sendPromptUnsettled` 或 `sendAndWaitGate`。
 */
export async function sendPrompt(page: Page, text: string, timeout = 90_000): Promise<void> {
  await dispatch(page, text)
  await expect(page.locator('[data-testid="stop-btn"]')).toHaveCount(0, { timeout })
}

/** 发一句但不等收敛（只确认被受理：出现了新的消息气泡）。 */
export async function sendPromptUnsettled(page: Page, text: string): Promise<void> {
  await dispatch(page, text)
}

async function dispatch(page: Page, text: string): Promise<void> {
  const composer = page.locator('[data-testid="composer-input"]')
  const send = page.locator('[data-testid="send-btn"]')
  const bubbles = page.locator('[data-testid^="msg-bubble-"]')
  // 上一轮的 done 与"发送可用"之间有一个极短窗口：此时点发送会被 409 打回
  // （store 回收乐观气泡、清草稿 ⇒ 提示词无声消失）。故按"气泡是否新增"判定受理并重试。
  await expect(composer).toBeEditable({ timeout: 30_000 })
  const before = await bubbles.count()
  let accepted = false
  for (let attempt = 0; attempt < 3 && !accepted; attempt += 1) {
    await composer.fill(text)
    await expect(send).toBeEnabled({ timeout: 15_000 })
    await send.click()
    for (let poll = 0; poll < 10; poll += 1) {
      if (await bubbles.count() > before) {
        accepted = true
        break
      }
      await page.waitForTimeout(200)
    }
  }
  if (!accepted) throw new Error(`提示词未被受理（无新气泡）：${text}`)
}

/** 发一句但**不等**收敛（挂起类用例自己等卡）。 */
export async function sendAndWaitGate(page: Page, text: string, timeout = 40_000): Promise<void> {
  const composer = page.locator('[data-testid="composer-input"]')
  await composer.fill(text)
  await page.locator('[data-testid="send-btn"]').click()
  await expect(page.locator('[data-testid="hitl-gate"]')).toBeVisible({ timeout })
}

// ── 夹具 ─────────────────────────────────────────────────────────────────────

/** 造一个「已上传真实文件 + 预检通过」的导入任务，并推进到指定步。 */
export async function createImportTaskAtStep(
  request: APIRequestContext,
  step: 'UPLOAD' | 'PRECHECK' | 'IMPORT',
  defCode = 'DOC_TYPE'
): Promise<number> {
  const task = await api.post<{ id: number }>(request, '/api/tasks', {
    type: 'IMPORT',
    title: `E2E-UNLOCK-${step}-${Date.now()}`
  })
  const id = task.id
  await api.post(request, `/api/tasks/${id}/select-defs`, { defCodes: [defCode] })
  const templateUrl = apiUrl(`/api/tasks/${id}/files/templates?codes=${defCode}`)
  const template = await request.get(templateUrl, aiRequestOptions(templateUrl))
  if (!template.ok()) throw new Error(`模板下载失败：HTTP ${template.status()}`)
  const bytes = await template.body()
  const uploadUrl = apiUrl(`/api/tasks/${id}/files/upload`)
  const upload = await request.post(uploadUrl, {
    ...aiRequestOptions(uploadUrl),
    multipart: {
      file: {
        name: `${defCode}_unlock.xlsx`,
        mimeType: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
        buffer: bytes
      }
    }
  })
  if (!upload.ok()) throw new Error(`上传失败：HTTP ${upload.status()} ${await upload.text()}`)
  if (step === 'IMPORT') {
    const job = await api.post<JobView>(request, `/api/tasks/${id}/jobs`, { jobType: 'PRECHECK' })
    const final = await waitJob(request, job.id)
    if (final.status !== 'COMPLETED') throw new Error(`PRECHECK 终态 ${final.status}`)
    await api.put(request, `/api/tasks/${id}/step`, { step: 'IMPORT' })
  } else if (step === 'PRECHECK') {
    // 停在「检查配置」步
    await api.put(request, `/api/tasks/${id}/step`, { step: 'PRECHECK' })
  }
  return id
}

export interface TaskView {
  id: number
  title?: string
  type?: string
  status?: string
}

/**
 * `GET /api/tasks` 返回 Spring `Page`（`data.content` + 分页元数据），
 * 每行是 `TaskSummary{task, itemCount, fileCount, latestJob}` —— 任务本体在 `task` 键下。
 */
export async function listTasks(request: APIRequestContext, size = 50): Promise<TaskView[]> {
  const page = await api.get<{ content?: Array<{ task?: TaskView }> }>(request, `/api/tasks?size=${size}`)
  return (page.content ?? []).map((row) => row.task).filter((task): task is TaskView => task !== undefined)
}

export async function taskJobs(request: APIRequestContext, taskId: number, jobType?: string): Promise<JobView[]> {
  const jobs = await api.get<JobView[]>(request, `/api/tasks/${taskId}/jobs`)
  return jobType === undefined ? jobs : jobs.filter((job) => job.jobType === jobType)
}

