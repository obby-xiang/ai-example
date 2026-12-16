import { sanitizeUrl } from '@/utils/url-sanitize'
import { isObjectLike } from 'lodash'

const LOG_DEDUP_INTERVAL_MS = 5000
const LOG_KEY_LIMIT = 512
const MAX_CAUSE_DEPTH = 5
const recentLogKeys = new Map<string, number>()

interface ErrorLogProjection {
  name: string
  message?: string
  stack?: string
  code?: string | number
  status?: number
  cause?: ErrorLogProjection
}

interface ErrorSource {
  name?: unknown
  message?: unknown
  stack?: unknown
  code?: unknown
  status?: unknown
  cause?: unknown
  response?: { status?: unknown }
}

function sanitizeText(text: string): string {
  return text
    .replace(/file:\/\/\S+/g, '[path]')
    .replace(/https?:\/\/[^\s)]+/g, (url) => sanitizeUrl(url))
    .replace(/(?<![A-Za-z])[A-Za-z]:[\\/][^\s):]*/g, '[path]')
    .replace(/(^|[\s(])\/(?:[^/\s):]+\/)+[^\s):]*/g, (_match, prefix: string) => `${prefix}[path]`)
}

function sanitizeStack(stack: string): string | undefined {
  const frames = stack.split(/\r?\n/).filter((line) => /^\s*at\s/.test(line) || /^\s*[\w$.\[\]]+@/.test(line))
  if (frames.length === 0) {
    return undefined
  }
  return frames.map(sanitizeText).join('\n')
}

function hasProjectableField(value: object): boolean {
  const source = value as ErrorSource
  return typeof source.name === 'string'
    || typeof source.message === 'string'
    || typeof source.stack === 'string'
    || typeof source.code === 'string'
    || typeof source.code === 'number'
    || typeof source.status === 'number'
    || typeof source.response?.status === 'number'
    || source.cause !== undefined
}

function projectError(error: unknown, seen: WeakSet<object>, depth: number): ErrorLogProjection {
  const source = isObjectLike(error) ? error as ErrorSource : null
  if (source !== null) {
    seen.add(source)
  }
  const name = typeof source?.name === 'string' && source.name !== ''
    ? source.name
    : error instanceof Error && error.name !== '' ? error.name : typeof error
  const code = typeof source?.code === 'string' || typeof source?.code === 'number' ? source.code : undefined
  const rawStatus = source?.status ?? source?.response?.status
  const status = typeof rawStatus === 'number' ? rawStatus : undefined
  const message = typeof source?.message === 'string' ? sanitizeText(source.message) : undefined
  const stack = typeof source?.stack === 'string' ? sanitizeStack(source.stack) : undefined
  const rawCause = source?.cause
  const causeSource = isObjectLike(rawCause) ? rawCause as object : null
  let cause: ErrorLogProjection | undefined
  if (depth < MAX_CAUSE_DEPTH && causeSource !== null && !seen.has(causeSource)
    && (rawCause instanceof Error || hasProjectableField(causeSource))) {
    cause = projectError(causeSource, seen, depth + 1)
  }
  return {
    name,
    ...(message === undefined ? {} : { message }),
    ...(stack === undefined ? {} : { stack }),
    ...(code === undefined ? {} : { code }),
    ...(status === undefined ? {} : { status }),
    ...(cause === undefined ? {} : { cause })
  }
}

function errorLogProjection(error: unknown): ErrorLogProjection {
  return projectError(error, new WeakSet<object>(), 0)
}

function rememberLogKey(key: string, now: number): void {
  recentLogKeys.delete(key)
  recentLogKeys.set(key, now)
  if (recentLogKeys.size > LOG_KEY_LIMIT) {
    const oldest = recentLogKeys.keys().next().value
    if (oldest !== undefined) {
      recentLogKeys.delete(oldest)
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
  if (options?.dedupe !== false) {
    const now = Date.now()
    const previous = recentLogKeys.get(stableKey)
    if (previous !== undefined && now >= previous && now - previous < LOG_DEDUP_INTERVAL_MS) {
      return
    }
    rememberLogKey(stableKey, now)
  }
  console.error('[ui] caught error', projection)
}
