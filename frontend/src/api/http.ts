/**
 * axios 实例与统一错误拦截（形态参照 glm-5.3 `api/index.js:9-16`，TS 化重写）。
 *
 * 两个后端响应族必须都容得下：
 * 1. 业务端点：`{ success, message?, code?, data? }`（common/ApiResponse）→ 拦截器拆信封取 data；
 * 2. AI 端点：**裸对象**（如 409 SESSION_BUSY 的 {code,message,runId?,degraded,unknown?}、
 *    /api/ai/confirm 的 {accepted,duplicate,...}）→ 原样放行，由调用方按类型收窄。
 */

import axios, { AxiosError, type AxiosInstance, type AxiosRequestConfig } from 'axios'
import { isBoolean, isObjectLike, isEmpty, isString } from 'lodash'
import type { ApiErrorBody, ApiResponse } from '@/types/api'
import { acceptLanguage } from '@/locales'
import { translate } from '@/composables/useCopy'
import { HTTP_TIMEOUT_MS } from '@/utils/time-constants'
import { identityHeaders, isAiConversationPath } from '@/utils/ai-identity'
import { logCaughtError } from '@/utils/log-caught-error'
import { sanitizeUrl } from '@/utils/url-sanitize'

export { sanitizeUrl } from '@/utils/url-sanitize'

/** 前端侧补充的错误码（后端未定义，仅用于网络层异常）。 */
export const FRONTEND_ERROR_CODES = {
  /** 请求未到达后端（网络/代理不可达） */
  NETWORK_ERROR: 'NETWORK_ERROR',
  /** 非预期的响应形态或未知异常 */
  UNKNOWN_ERROR: 'UNKNOWN_ERROR'
} as const

/** 归一化后的接口错误：带 HTTP 状态 + 机器可读码 + 原始响应体。 */
export class ApiError extends Error {
  readonly status: number
  readonly code: string
  readonly body: unknown
  /** `Retry-After` 头折算的毫秒数（缺失/非法 = null；只用于重试排期，不上屏）。 */
  readonly retryAfterMs: number | null

  constructor(message: string, status: number, code: string, body: unknown, retryAfterMs: number | null = null) {
    super(message)
    this.name = 'ApiError'
    this.status = status
    this.code = code
    this.body = body
    this.retryAfterMs = retryAfterMs
  }

  /** 响应体收窄为对象（供读取 runId 等附加字段）。 */
  bodyAs<T>(): T | null {
    return isObjectLike(this.body) ? (this.body as T) : null
  }
}

/** 会话级错误体收窄（只认普通对象响应体；数组/null 一律 null）。 */
export function conversationErrorBodyOf(error: unknown): Record<string, unknown> | null {
  if (error instanceof ApiError) {
    return isObjectLike(error.body) && !Array.isArray(error.body)
      ? error.body as Record<string, unknown>
      : null
  }
  if (isObjectLike(error) && !Array.isArray(error)) {
    const record = error as Record<string, unknown>
    if (isObjectLike(record.body) && !Array.isArray(record.body)) {
      return record.body as Record<string, unknown>
    }
    if (typeof record.status === 'number' && ('code' in record || 'message' in record || 'status' in record)) {
      return record
    }
  }
  return null
}

const SAFE_BUSINESS_CODE_RE = /^[A-Z][A-Z0-9_]{1,63}$/

/** 安全业务码：仅接受大写字母/数字/下划线闭集形态，拒绝任意后端技术文本。 */
export function conversationSafeBusinessCodeOf(error: unknown): string | null {
  const body = conversationErrorBodyOf(error)
  const candidates: unknown[] = []
  if (body !== null) {
    candidates.push(body.code)
  }
  if (error instanceof ApiError) {
    candidates.push(error.code)
  } else if (isObjectLike(error) && !Array.isArray(error)) {
    candidates.push((error as {code?: unknown}).code)
  }
  for (const candidate of candidates) {
    if (isString(candidate)) {
      const code = candidate.trim()
      if (SAFE_BUSINESS_CODE_RE.test(code)) {
        return code
      }
    }
  }
  return null
}

const CONVERSATION_REPLAY_STATUS_SET: ReadonlySet<string> = new Set([
  'OK', 'ARCHIVE_GAP', 'CURSOR_AHEAD', 'VERSION_MISMATCH', 'RUN_SWITCH', 'UNAVAILABLE'
])

/** 从会话 503 响应体读取 ReplayPage.status（仅接受白名单状态值）。 */
export function conversationReplayStatusOf(error: unknown): string | null {
  const body = conversationErrorBodyOf(error)
  if (body === null) {
    return null
  }
  const status = body.status
  return isString(status) && CONVERSATION_REPLAY_STATUS_SET.has(status) ? status : null
}

/**
 * 区分「正在收尾」终态 503 与普通服务不可用/失配：复用同一判据覆盖 HTTP 与 SSE 路径。
 * 只认 503 + 安全业务码（含 FINALIZING）或正文明确“正在收尾”；其它 503 不得当收尾。
 */
export function isConversationFinalizingError(error: unknown): boolean {
  const status = error instanceof ApiError
    ? error.status
    : (isObjectLike(error) && typeof (error as {status?: unknown}).status === 'number'
      ? (error as {status: number}).status
      : 0)
  if (status !== 503) {
    return false
  }
  const body = conversationErrorBodyOf(error)
  const code = (conversationSafeBusinessCodeOf(error) ?? '').toUpperCase()
  const bodyMessage = body !== null && isString(body.message) ? body.message : ''
  const errorMessage = error instanceof Error ? error.message : ''
  const message = bodyMessage !== '' ? bodyMessage : errorMessage
  return code.includes('FINALIZING') || code === 'CONVERSATION_FINALIZING'
    || message.includes('正在收尾')
}

/** 判断是否为业务信封（AI 裸对象没有 success 字段）。 */
function isApiResponse(body: unknown): body is ApiResponse<unknown> {
  return isObjectLike(body) && isBoolean((body as ApiResponse<unknown>).success)
}

function readBodyField(body: unknown, key: 'code' | 'message'): string | null {
  if (!isObjectLike(body)) {
    return null
  }
  const value = (body as ApiErrorBody)[key]
  return isString(value) && !isObjectLike(value) && !isEmpty(value) ? value : null
}

/** 诊断面：技术细节只进 console，不进用户可见串（A10 R-06）。 */
function logDiagnostic(stage: string, detail: Record<string, unknown>, error?: unknown): void {
  console.warn(`[http] ${stage}`, detail)
  if (error !== undefined) {
    logCaughtError(error, `http:${stage}`)
  }
}

/** `Retry-After`（秒整数或 HTTP-date）→ 毫秒；缺失/非法 = null。 */
export function parseRetryAfterMs(value: unknown, nowMs: number = Date.now()): number | null {
  if (typeof value === 'number') {
    return Number.isFinite(value) && value >= 0 ? Math.round(value * 1000) : null
  }
  if (typeof value !== 'string') {
    return null
  }
  const trimmed = value.trim()
  if (/^\d+$/.test(trimmed)) {
    return Number(trimmed) * 1000
  }
  const at = Date.parse(trimmed)
  return Number.isFinite(at) ? Math.max(0, at - nowMs) : null
}

function retryAfterOfHeaders(headers: unknown): number | null {
  if (headers === null || headers === undefined) {
    return null
  }
  if (isObjectLike(headers) && typeof (headers as { get?: unknown }).get === 'function') {
    const getter = (headers as { get: (name: string) => unknown }).get
    return parseRetryAfterMs(getter.call(headers, 'retry-after'))
  }
  if (isObjectLike(headers)) {
    const record = headers as Record<string, unknown>
    return parseRetryAfterMs(record['retry-after'] ?? record['Retry-After'])
  }
  return null
}

/** 从任意响应体/异常中抽出可读错误文案与码。 */
function normalizeError(error: unknown): ApiError {
  if (error instanceof ApiError) {
    return error
  }
  if (error instanceof AxiosError) {
    const status = error.response?.status ?? 0
    const body: unknown = error.response?.data
    const url = error.config?.url ?? ''
    if (status === 0) {
      logDiagnostic('network error', { url: sanitizeUrl(url) }, error)
      return new ApiError(
        translate('api.error.network'),
        0,
        FRONTEND_ERROR_CODES.NETWORK_ERROR,
        body
      )
    }
    const code = readBodyField(body, 'code') ?? String(status)
    const bodyMessage = readBodyField(body, 'message')
    const retryAfterMs = retryAfterOfHeaders(error.response?.headers)
    if (bodyMessage) {
      return new ApiError(bodyMessage, status, code, body, retryAfterMs)
    }
    // 代理/网关类失败（如 vite 代理目标不可达 → 500 且无 JSON 体）不该把 axios 的英文原文抛给用户；
    // HTTP 状态码属于诊断信息，只进 console。
    logDiagnostic(status >= 500 ? 'server error' : 'request failed', {
      status,
      url: sanitizeUrl(url),
      code
    }, error)
    return new ApiError(
      translate(status >= 500 ? 'api.error.server' : 'api.error.request'),
      status,
      code,
      body,
      retryAfterMs
    )
  }
  if (error instanceof Error) {
    logDiagnostic('unexpected error', { type: 'Error' }, error)
    return new ApiError(translate('api.error.unknown'), 0, FRONTEND_ERROR_CODES.UNKNOWN_ERROR, null)
  }
  logDiagnostic('unexpected error', { type: error === null ? 'null' : typeof error })
  return new ApiError(translate('api.error.unknown'), 0, FRONTEND_ERROR_CODES.UNKNOWN_ERROR, error)
}

/**
 * 全部 axios 请求的单次上限（毫秒）。
 *
 * 取值依据（业界依据 §1「HTTP 客户端超时（connect / read / write）」）：axios 官方源码缺省
 * `timeout: 0` = **不超时**（`lib/defaults/index.js`，是所有主流客户端里唯一"必须显式设置"的），
 * 故本值不可省；同节对内网企业应用给出的推荐区间是**整体 callTimeout 60–120s**
 * （对照：OkHttp 缺省 10/10/10s、AWS SDK for Java 2.x 官方示例 connect 5s / socket 30s、
 * OpenAI/Anthropic SDK 整体 600s）。本项目取区间**下限 60s**：内网直连、响应短，
 * 长响应走 SSE 通道（`api/sse.ts` 自有 90s 帧间静默 + 15s 建连看门狗），不占本上限。
 *
 * **单一事实源**：值定义在 `utils/time-constants.ts` 的 `HTTP_TIMEOUT_MS`，本文件只做转出 + 使用。
 * 其余前端超时常量与它<b>代码同源</b>：
 * `utils/frontend-tools.ts` 的 `FRONTEND_TOOL_RESULT_HEADROOM_MS`、`stores/workspace.ts` 的
 * `DOWNLOAD_FETCH_TIMEOUT_MS` 都直接 import 这个常量 —— 改值一次生效三处。
 * （`components/SpreadGrid.vue` 的 `READY_TIMEOUT_MS` 是"表格引擎就绪"的独立语义，不并入：
 * 它不是 HTTP 请求上限。）
 *
 * 本文件保留同名转出，调用方从 `@/api/http` 导入即可。
 */
export { HTTP_TIMEOUT_MS }

export const http: AxiosInstance = axios.create({
  baseURL: '/api',
  timeout: HTTP_TIMEOUT_MS
})

/**
 * 语言协商头：随每次请求发送当前 UI 语言。
 *
 * 后端 `AcceptHeaderLocaleResolver` 默认 locale = zh-CN，**不带该头的调用方零变化**
 * （E2E / curl / 桩的既有行为不变）；带 `en-US` 时才取英文 messages。
 *
 * <p>Task 4：AI 端点（含模型配置 providers/models/settings 与 KB 路径）与任务业务请求统一按当前
 * 页签身份带 `X-Tenant-Id` / `X-User-Id`。判定与精确排除口径见 {@link isAiConversationPath}：
 * 仅 `/ai/health`、`/ai/tools`、`/ai/tenants` 精确路径不纳入；无身份（尚未选身份）时不加头，
 * 由后端按缺少身份拒绝（fail-closed）。
 */
http.interceptors.request.use((config) => {
  config.headers.set('Accept-Language', acceptLanguage())
  const url = isString(config.url) ? config.url : ''
  if (!isEmpty(url) && isAiConversationPath(url)) {
    /**
     * 只补**缺省**：调用方显式给的 `X-Tenant-Id` / `X-User-Id` 优先。
     *
     * <p>为什么不能让拦截器无条件覆盖：拦截器在**微任务**里才跑，而身份切换/换会话是同步的 ——
     * 切身份时"按旧身份发"的 cancel 等请求会被贴上**新身份**头（后端按新身份找不到那一轮）。
     * 显式值 = 调用方在动作入口捕获的身份，是更可信的事实源。
     */
    for (const [name, value] of Object.entries(identityHeaders())) {
      if (!config.headers.has(name)) {
        config.headers.set(name, value)
      }
    }
  }
  return config
})

http.interceptors.response.use(
  (resp) => {
    const body: unknown = resp.data
    if (isApiResponse(body)) {
      if (!body.success) {
        return Promise.reject(new ApiError(
          body.message ?? translate('api.error.request'),
          resp.status,
          body.code ?? String(resp.status),
          body,
          retryAfterOfHeaders(resp.headers)
        ))
      }
      // 信封已拆：调用方拿到的即 data；原地改 data 保留 AxiosResponse 语义
      resp.data = body.data
      return resp
    }
    return resp
  },
  (error: unknown) => Promise.reject(normalizeError(error))
)

/** GET，返回拆信封后的 data。 */
export async function get<T>(url: string, config?: AxiosRequestConfig): Promise<T> {
  const resp = await http.get(url, config)
  return resp.data as T
}

/** POST，返回拆信封后的 data（AI 裸对象端点也走这里）。 */
export async function post<T>(url: string, body?: unknown, config?: AxiosRequestConfig): Promise<T> {
  const resp = await http.post(url, body, config)
  return resp.data as T
}

/** PUT，返回拆信封后的 data。 */
export async function put<T>(url: string, body?: unknown, config?: AxiosRequestConfig): Promise<T> {
  const resp = await http.put(url, body, config)
  return resp.data as T
}

/** DELETE，返回拆信封后的 data。 */
export async function del<T>(url: string, config?: AxiosRequestConfig): Promise<T> {
  const resp = await http.delete(url, config)
  return resp.data as T
}

/** 下载类请求：返回 Blob（不拆信封，后端返回字节流）。 */
export async function getBlob(url: string, config?: AxiosRequestConfig): Promise<Blob> {
  const resp = await http.get(url, { ...config, responseType: 'blob' })
  return resp.data as Blob
}

/** 上传类请求：multipart/form-data（边界由 axios 依据 FormData 自动生成）。 */
export async function upload<T>(url: string, form: FormData): Promise<T> {
  const resp = await http.post(url, form)
  return resp.data as T
}

/**
 * 触发浏览器下载。
 *
 * 用途有两处：用户点击下载，以及 AI 前端工具 `download_export_files` 的回灌路径
 * （副作用发生在浏览器里，故必须由前端工具执行器调用本函数）。
 */
export function saveBlob(blob: Blob, filename: string): void {
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = filename
  document.body.appendChild(link)
  link.click()
  document.body.removeChild(link)
  URL.revokeObjectURL(url)
}

export { normalizeError }
