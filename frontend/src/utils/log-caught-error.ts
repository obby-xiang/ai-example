import { sanitizeUrl } from '@/utils/url-sanitize'
import { isObjectLike } from 'lodash'

const LOG_DEDUP_INTERVAL_MS = 5000
const LOG_KEY_LIMIT = 512
const MAX_CAUSE_DEPTH = 5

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

const logAllowedAt = new Map<string, number>()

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

function emitCaughtError(projection: ErrorLogProjection, deduped: boolean): void {
  console.error(
    deduped
      ? '[ui] caught error (further occurrences may be suppressed)'
      : '[ui] caught error',
    projection
  )
}

function pruneExpired(now: number): void {
  let checked = 0
  for (const [key, allowedAt] of logAllowedAt) {
    if (checked >= LOG_KEY_LIMIT) {
      break
    }
    checked += 1
    if (allowedAt > now || now - allowedAt >= LOG_DEDUP_INTERVAL_MS) {
      logAllowedAt.delete(key)
    }
  }
}

function recordAllowed(key: string, now: number): void {
  if (!logAllowedAt.has(key) && logAllowedAt.size >= LOG_KEY_LIMIT) {
    pruneExpired(now)
    if (logAllowedAt.size >= LOG_KEY_LIMIT) {
      const oldestKey = logAllowedAt.keys().next().value
      if (oldestKey !== undefined) {
        logAllowedAt.delete(oldestKey)
      }
    }
  }
  logAllowedAt.set(key, now)
}

interface LogCaughtErrorOptions {
  /**
   * 仅显式 `dedupe:true` 启用同 key 的 5 秒简单去重；默认与显式 `false` 均逐次直接输出。
   */
  dedupe?: boolean
}

export function logCaughtError(error: unknown, key?: string, options?: LogCaughtErrorOptions): void {
  const projection = errorLogProjection(error)
  if (typeof options?.dedupe !== 'boolean' || !options?.dedupe) {
    emitCaughtError(projection, false)
    return
  }
  const stableKey = key ?? `${projection.name}:${projection.code ?? ''}:${projection.status ?? ''}`
  const now = Date.now()
  pruneExpired(now)
  const lastAllowedAt = logAllowedAt.get(stableKey)
  if (lastAllowedAt !== undefined && now >= lastAllowedAt
    && now - lastAllowedAt < LOG_DEDUP_INTERVAL_MS) {
    return
  }
  recordAllowed(stableKey, now)
  emitCaughtError(projection, true)
}
