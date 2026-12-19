import type { AxiosRequestConfig } from 'axios'
import { isObjectLike, trim } from 'lodash'
import { logCaughtError } from '@/utils/log-caught-error'
import { toTaskIdText } from '@/utils/task-id'

/**
 * 顶部测试身份（Task D / V4：仅业务调用点显式 opt-in）。
 *
 * <p>只有调用方通过 {@link withTestIdentity} 显式标记 `useTestIdentity: true` 时，`api/http.ts`
 * 才为请求补 `X-Tenant-Id` / `X-User-Id`；未标记请求完全沿用原有逻辑（含 AI store 发往 `/tasks`
 * 的请求与 `/api/ai/**`）。测试身份持久化在 localStorage，与 AI 页签身份（`utils/ai-identity.ts`，
 * sessionStorage）各自独立：本模块不读取、不写入 AI 页签身份。
 */

/** 测试身份（字符串形态与请求头一致）。 */
export interface TestIdentity {
  tenantId: string
  userId: string
}

/** 写入结果：空白/非法输入或持久化失败时拒绝，不覆盖已有身份。 */
export type TestIdentityWriteResult =
  | { ok: true; identity: TestIdentity }
  | { ok: false; message: string }

export const TEST_IDENTITY_STORAGE_KEY = 'test-identity'
export const TEST_IDENTITY_CHANGE_EVENT = 'test-identity-change'
export const TEST_TENANT_HEADER = 'X-Tenant-Id'
export const TEST_USER_HEADER = 'X-User-Id'
export const DEFAULT_TEST_IDENTITY: TestIdentity = { tenantId: '1', userId: '101' }

function normalizeId(raw: unknown): string | null {
  const text = toTaskIdText(raw)
  if (text !== null) {
    return text
  }
  return typeof raw === 'string' ? toTaskIdText(trim(raw)) : null
}

function toStoredIdentity(raw: unknown): TestIdentity | null {
  if (!isObjectLike(raw)) {
    return null
  }
  const candidate = raw as { tenantId?: unknown; userId?: unknown }
  const tenantId = normalizeId(candidate.tenantId)
  const userId = normalizeId(candidate.userId)
  if (tenantId === null || userId === null) {
    return null
  }
  return { tenantId, userId }
}

/**
 * 仅当 localStorage 中存在合法测试身份时返回它；缺失/畸形/非法/读取异常返回 null
 * （异常会记录后降级，不抛给调用方）。
 */
export function readStoredTestIdentity(): TestIdentity | null {
  try {
    const raw = localStorage.getItem(TEST_IDENTITY_STORAGE_KEY)
    if (raw === null) {
      return null
    }
    return toStoredIdentity(JSON.parse(raw))
  } catch (error) {
    logCaughtError(error, 'utils/test-identity.ts:read')
    return null
  }
}

/**
 * 读测试身份：每次以 localStorage 为准（刷新恢复也走这里）。
 * 缺失/畸形/非法值回落默认 1/101；存储访问异常记录后同样回落默认值。
 */
export function readTestIdentity(): TestIdentity {
  return readStoredTestIdentity() ?? { ...DEFAULT_TEST_IDENTITY }
}

function notifyTestIdentityChange(identity: TestIdentity): void {
  if (typeof window === 'undefined' || typeof window.dispatchEvent !== 'function') {
    return
  }
  try {
    window.dispatchEvent(new CustomEvent<TestIdentity>(TEST_IDENTITY_CHANGE_EVENT, { detail: identity }))
  } catch (error) {
    logCaughtError(error, 'utils/test-identity.ts:notify')
  }
}

function parseStoredIdentityText(raw: string | null): TestIdentity | null {
  if (raw === null) {
    return null
  }
  try {
    return toStoredIdentity(JSON.parse(raw))
  } catch (error) {
    logCaughtError(error, 'utils/test-identity.ts:parse-storage')
    return null
  }
}

/**
 * 订阅同页测试身份变更（本页 writeTestIdentity 成功后触发）及原生 `storage` 事件
 * （其他页签修改/清除 test-identity）。返回取消订阅函数；不读取、不写入 AI 页签身份。
 */
export function onTestIdentityChange(listener: (identity: TestIdentity) => void): () => void {
  if (typeof window === 'undefined') {
    return () => {}
  }
  const onLocalChange = (event: Event): void => {
    const detail = 'detail' in event ? toStoredIdentity((event as CustomEvent<unknown>).detail) : null
    listener(detail ?? readTestIdentity())
  }
  const onStorage = (event: Event): void => {
    const storageEvent = event as StorageEvent
    const key = 'key' in storageEvent ? storageEvent.key : null
    if (key !== null && key !== TEST_IDENTITY_STORAGE_KEY) {
      return
    }
    const fromEvent = key === TEST_IDENTITY_STORAGE_KEY
      ? parseStoredIdentityText(storageEvent.newValue)
      : null
    listener(fromEvent ?? readTestIdentity())
  }
  window.addEventListener(TEST_IDENTITY_CHANGE_EVENT, onLocalChange)
  window.addEventListener('storage', onStorage)
  return () => {
    window.removeEventListener(TEST_IDENTITY_CHANGE_EVENT, onLocalChange)
    window.removeEventListener('storage', onStorage)
  }
}

/**
 * 写测试身份：输入去首尾空白并校验为正整数 ID；空白/非法输入或 localStorage 写失败时
 * 返回失败结果且不改动已持久化的身份。
 */
export function writeTestIdentity(input: TestIdentity): TestIdentityWriteResult {
  const tenantText = trim(input.tenantId)
  const userText = trim(input.userId)
  if (tenantText === '' || userText === '') {
    return { ok: false, message: '租户 ID 和用户 ID 不能为空' }
  }
  const tenantId = toTaskIdText(tenantText)
  const userId = toTaskIdText(userText)
  if (tenantId === null || userId === null) {
    return { ok: false, message: '租户 ID 和用户 ID 必须为正整数' }
  }
  const identity: TestIdentity = { tenantId, userId }
  try {
    localStorage.setItem(TEST_IDENTITY_STORAGE_KEY, JSON.stringify(identity))
  } catch (error) {
    logCaughtError(error, 'utils/test-identity.ts:write')
    return { ok: false, message: '测试身份保存失败，请检查浏览器存储权限' }
  }
  notifyTestIdentityChange(identity)
  return { ok: true, identity }
}

/** 测试身份请求头；缺省读取当前持久化身份。 */
export function testIdentityHeaders(identity: TestIdentity = readTestIdentity()): Record<string, string> {
  return {
    [TEST_TENANT_HEADER]: identity.tenantId,
    [TEST_USER_HEADER]: identity.userId
  }
}

/**
 * 业务调用点显式 opt-in：给请求配置打上 `useTestIdentity: true` 标记。
 *
 * <p>只有带该标记的请求才会由 `api/http.ts` 补测试身份头；未调用本函数的请求保持原逻辑。
 */
export function withTestIdentity(config: AxiosRequestConfig = {}): AxiosRequestConfig & { useTestIdentity: true } {
  return { ...config, useTestIdentity: true }
}
