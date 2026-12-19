/**
 * axios 实例与统一错误拦截。
 *
 * 两个后端响应族必须都容得下：
 * 1. 业务端点：`{ success, message?, code?, data? }`（common/ApiResponse）→ 拦截器拆信封取 data；
 * 2. AI 端点：**裸对象**（如 409 SESSION_BUSY 的 {code,message,runId?,degraded,unknown?}、
 *    /api/ai/confirm 的 {accepted,duplicate,...}）→ 原样放行，由调用方按类型收窄。
 */

import axios, { AxiosError, type AxiosInstance, type AxiosRequestConfig } from 'axios'
import { isObjectLike } from 'lodash'
import type { ApiErrorBody, ApiResponse } from '@/types/api'
import { acceptLanguage } from '@/locales'
import { translate } from '@/composables/useCopy'
import { HTTP_TIMEOUT_MS } from '@/utils/time-constants'
import { identityHeaders, isAiConversationPath } from '@/utils/ai-identity'
import { logCaughtError } from '@/utils/log-caught-error'
import {
  TEST_TENANT_HEADER,
  TEST_USER_HEADER,
  testIdentityHeaders
} from '@/utils/test-identity'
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

  constructor(message: string, status: number, code: string, body: unknown) {
    super(message)
    this.name = 'ApiError'
    this.status = status
    this.code = code
    this.body = body
  }

  /** 响应体收窄为对象（供读取 runId 等附加字段）。 */
  bodyAs<T>(): T | null {
    return isObjectLike(this.body) ? (this.body as T) : null
  }
}

/** 判断是否为业务信封（AI 裸对象没有 success 字段）。 */
function isApiResponse(body: unknown): body is ApiResponse<unknown> {
  return isObjectLike(body) && typeof (body as ApiResponse<unknown>).success === 'boolean'
}

function readBodyField(body: unknown, key: 'code' | 'message'): string | null {
  if (!isObjectLike(body)) {
    return null
  }
  const value = (body as ApiErrorBody)[key]
  return typeof value === 'string' && value.length > 0 ? value : null
}

/** 诊断面：技术细节只进 console，不进用户可见串。 */
function logDiagnostic(stage: string, detail: Record<string, unknown>, error?: unknown): void {
  console.warn('[http]', stage, detail)
  if (error !== undefined) {
    logCaughtError(error, `http:${stage}`, {dedupe: true})
  }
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
    if (bodyMessage) {
      return new ApiError(bodyMessage, status, code, body)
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
      body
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
 * <p>Task 4：AI **对话域**与任务业务请求统一带 `X-Tenant-Id` / `X-User-Id`（来源 = 页签身份）。
 * 判定与排除口径见 {@link isAiConversationPath}：模型配置 / provider / KB / 审计 / 健康探针 /
 * 租户目录本身不纳入；无身份（尚未选身份）时不加头，由后端按缺少身份拒绝（fail-closed）。
 *
 * <p>Task D（V4 裁决）：测试身份改为业务调用点显式 opt-in。仅当请求配置带 `useTestIdentity: true`
 * （由 `withTestIdentity(config)` 标记）时才补 `X-Tenant-Id` / `X-User-Id`；显式同名头优先
 * （大小写不敏感）；未标记请求（含 AI store 的 `/tasks` 调用与 `/api/ai/**`）完全走原逻辑。
 */
http.interceptors.request.use((config) => {
  config.headers.set('Accept-Language', acceptLanguage())
  const url = typeof config.url === 'string' ? config.url : ''
  const useTestIdentity = (config as AxiosRequestConfig & { useTestIdentity?: boolean }).useTestIdentity === true
  const explicitTestHeaders = useTestIdentity
    ? new Set([TEST_TENANT_HEADER, TEST_USER_HEADER].filter((name) => config.headers.has(name)))
    : null
  if (url && isAiConversationPath(url)) {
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
  if (useTestIdentity) {
    for (const [name, value] of Object.entries(testIdentityHeaders())) {
      if (!explicitTestHeaders?.has(name)) {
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
        return Promise.reject(new ApiError(body.message ?? translate('api.error.request'), resp.status, body.code ?? String(resp.status), body))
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
export async function upload<T>(url: string, form: FormData, config?: AxiosRequestConfig): Promise<T> {
  const resp = await http.post(url, form, config)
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
