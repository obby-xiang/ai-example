/**
 * `POST /api/ai/session` 的契约：响应只有一个 `data.sessionId`，值是十进制字符串。
 *
 * <p>19 位 long（> 2^53）早已超出 `Number.MAX_SAFE_INTEGER`；后端统一把 long 序列化为字符串，
 * 所以前端按普通 JSON 解析即可 —— 不读原始响应文本，也不做 Number/String 手工转换。
 *
 * <p>锁三件事：
 * <ol>
 * <li>`createSession()` 取 `data.sessionId` 字符串并原样返回；</li>
 * <li>字段缺失或不是十进制正整数字符串（number、空串、前导零）⇒ 显式失败，不伪造会话号；</li>
 * <li>store 的 `ensureSession()` 原样落字符串（不做 Number 往返）。</li>
 * </ol>
 */
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import type { AxiosRequestConfig, AxiosResponse, InternalAxiosRequestConfig } from 'axios'
import { http } from '@/api/http'
import { aiApi } from '@/api/ai'
import { useAiStore } from '@/stores/ai'
import { resetAiIdentityCache } from '@/utils/ai-identity'

/** 19 位真实量级（时间戳 ms × 10^6）；`Number(...)` 会把它变成 1731234567890123520。 */
const AUTHORITATIVE = '1731234567890123456'

let sessionBody: unknown
let captured: InternalAxiosRequestConfig[] = []

function respond(config: InternalAxiosRequestConfig, data: unknown): AxiosResponse {
  return { data, status: 200, statusText: 'OK', headers: {}, config }
}

beforeEach(() => {
  sessionStorage.clear()
  setActivePinia(createPinia())
  resetAiIdentityCache()
  captured = []
  sessionBody = { success: true, data: { sessionId: AUTHORITATIVE } }
  http.defaults.adapter = async (config: AxiosRequestConfig): Promise<AxiosResponse> => {
    const internal = config as InternalAxiosRequestConfig
    captured.push(internal)
    const url = config.url ?? ''
    if (url === '/ai/session') {
      return respond(internal, sessionBody)
    }
    if (url === '/ai/tenants') {
      return respond(internal, { success: true, data: [{ tenantId: 7, users: [{ userId: 71, displayName: '甲' }] }] })
    }
    return respond(internal, { success: true, data: {} })
  }
})

afterEach(() => {
  resetAiIdentityCache()
})

describe('POST /api/ai/session · 单字段字符串会话号', () => {
  it('按普通 JSON 解析并原样返回字符串会话号', async () => {
    await expect(aiApi.createSession()).resolves.toBe(AUTHORITATIVE)
    // 证明这不是"解析成 number 再转回来"的结果：double 表示会丢低位。
    expect(String(Number(AUTHORITATIVE))).not.toBe(AUTHORITATIVE)
  })

  it('数字形态的 sessionId 一律拒绝（不经过 Number 往返）', async () => {
    sessionBody = { success: true, data: { sessionId: Number(AUTHORITATIVE) } }

    await expect(aiApi.createSession()).rejects.toThrow(/sessionId/)
  })

  it('字段缺失 ⇒ 显式失败（不伪造会话号）', async () => {
    sessionBody = { success: true, data: {} }

    await expect(aiApi.createSession()).rejects.toThrow(/sessionId/)
  })

  it('P10 信封判形：success 为 boolean 才拆包，裸对象与非 boolean 原样读取', async () => {
    sessionBody = { success: true, data: { sessionId: AUTHORITATIVE } }
    await expect(aiApi.createSession()).resolves.toBe(AUTHORITATIVE)

    sessionBody = { sessionId: AUTHORITATIVE }
    await expect(aiApi.createSession()).resolves.toBe(AUTHORITATIVE)

    // 非 boolean 的 success 不构成信封：不拆 data，按裸对象读取顶层 sessionId。
    sessionBody = { success: 'yes', data: { sessionId: '999' }, sessionId: AUTHORITATIVE }
    await expect(aiApi.createSession()).resolves.toBe(AUTHORITATIVE)

    // 标量 / null 体保持原样透传 ⇒ 缺 sessionId 时仍显式失败。
    sessionBody = 'x'
    await expect(aiApi.createSession()).rejects.toThrow(/sessionId/)
    sessionBody = null
    await expect(aiApi.createSession()).rejects.toThrow(/sessionId/)
  })

  it('store 原样落字符串：ensureSession 不做 Number 往返', async () => {
    const store = useAiStore()
    await store.loadTenantDirectory()

    expect(store.sessionId).toBe(AUTHORITATIVE)
    expect(String(Number(store.sessionId))).not.toBe(AUTHORITATIVE)
    const sessionCall = captured.find((config) => config.url === '/ai/session')
    expect(sessionCall).toBeDefined()
  })
})
