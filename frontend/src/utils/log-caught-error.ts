import { sanitizeUrl } from '@/utils/url-sanitize'
import { defaultTo, isEmpty, isNumber, isObjectLike, isString, join, replace, size, split } from 'lodash'

const LOG_DEDUP_INTERVAL_MS = 5000
const LOG_KEY_LIMIT = 512
const recentLogKeys = new Map<string, number>()
const suppressedLogCounts = new Map<string, number>()

interface ErrorLogProjection {
  name: string
  stack?: string
  code?: string | number
  status?: number
}

function sanitizeStack(stack: string): string | undefined {
  const frames = split(stack, /\r?\n/).filter((line) => /^\s*at\s/.test(line) || /^\s*[\w$.\[\]]+@/.test(line))
  if (isEmpty(frames)) {
    return undefined
  }
  return join(frames.map((frame) => replace(replace(replace(replace(frame, /file:\/\/\S+/g, '[path]'), /https?:\/\/[^\s)]+/g, (url) => sanitizeUrl(url)), /[A-Za-z]:[\\/][^\s):]*/g, '[path]'), /(^|[\s(])\/(?:[^/\s):]+\/)+[^\s):]*/g, (_match, prefix: string) => `${prefix}[path]`)
  ), '\n')
}

/**
 * 只认原始字符串：`new String('x')` 这类装箱形态不得进入日志投影（p11-boxed 用例锁死）。
 * lodash `isString` 对装箱字符串也返回 true，故再排除对象形态。
 */
function isPrimitiveString(value: unknown): value is string {
  return isString(value) && !isObjectLike(value)
}

function errorLogProjection(error: unknown): ErrorLogProjection {
  const source = isObjectLike(error)
    ? error as { name?: unknown; stack?: unknown; code?: unknown; status?: unknown; response?: { status?: unknown } }
    : null
  const rawName = source?.name
  const rawCode = source?.code
  const rawStack = source?.stack
  const name = isPrimitiveString(rawName) && !isEmpty(rawName)
    ? rawName
    : error instanceof Error && !isEmpty(error.name) ? error.name : typeof error
  const code = isPrimitiveString(rawCode) || isNumber(rawCode) ? rawCode : undefined
  const rawStatus = source?.status ?? source?.response?.status
  const status = isNumber(rawStatus) ? rawStatus : undefined
  const stack = isPrimitiveString(rawStack) ? sanitizeStack(rawStack) : undefined
  return {
    name,
    ...(stack === undefined ? {} : { stack }),
    ...(code === undefined ? {} : { code }),
    ...(status === undefined ? {} : { status })
  }
}

function rememberLogKey(key: string, now: number): void {
  recentLogKeys.delete(key)
  recentLogKeys.set(key, now)
  if (size(recentLogKeys) > LOG_KEY_LIMIT) {
    const oldest = recentLogKeys.keys().next().value
    if (oldest !== undefined) {
      recentLogKeys.delete(oldest)
      suppressedLogCounts.delete(oldest)
    }
  }
}

interface LogCaughtErrorOptions {
  /**
   * 是否参与同 key 的 5 秒去重。默认启用（既有调用方行为不变）；
   * 显式 `false` 仅用于必须逐次可观测的调用点，避免连续失败被静默聚合成一条。
   */
  dedupe?: boolean
}

export function logCaughtError(error: unknown, key?: string, options?: LogCaughtErrorOptions): void {
  const projection = errorLogProjection(error)
  const stableKey = key ?? `${projection.name}:${projection.code ?? ''}:${projection.status ?? ''}`
  if (defaultTo(options?.dedupe, true)) {
    const now = Date.now()
    const previous = recentLogKeys.get(stableKey)
    if (previous !== undefined && now >= previous && now - previous < LOG_DEDUP_INTERVAL_MS) {
      suppressedLogCounts.set(stableKey, (suppressedLogCounts.get(stableKey) ?? 0) + 1)
      return
    }
    rememberLogKey(stableKey, now)
  }
  const suppressed = suppressedLogCounts.get(stableKey) ?? 0
  suppressedLogCounts.delete(stableKey)
  console.error('[ui] caught error', suppressed > 0 ? { ...projection, suppressed } : projection)
}
