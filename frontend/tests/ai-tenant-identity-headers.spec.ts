/**
 * Task 4 返修 C2/I3/I5：身份头边界与后端长号发号的**精确解析**。
 *
 * <p>锁三件事：
 * <ol>
 * <li>AI 对话域、模型配置（providers/models/settings）请求统一按当前身份带
 *   `X-Tenant-Id` / `X-User-Id`；health/tools/tenants 精确路径不带；</li>
 * <li>身份切换后设置页请求使用新身份；目录路径与后端一致（`/api/ai/tenants`），没有多余 404 回落；</li>
 * <li>`POST /api/ai/session` 的 19 位 long（> 2^53）是**JSON 字符串**：后端统一序列化，
 *   前端普通解析即可，不需要原始文本正则，也不把号读成 number。</li>
 * </ol>
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { AxiosRequestConfig, AxiosResponse, InternalAxiosRequestConfig } from 'axios'
import { http } from '@/api/http'
import { aiApi } from '@/api/ai'
import { aiConfigApi } from '@/api/aiConfig'
import { resetAiIdentityCache, writeAiIdentity } from '@/utils/ai-identity'

/** 超出 JS 安全整数的真实量级（时间戳 ms × 10^6）；JSON number 在该量级已丢精度。 */
const LONG_SESSION_ID = '1731234567890123456'
const LONG_SESSION_BODY = { success: true, data: { sessionId: LONG_SESSION_ID } }

let captured: InternalAxiosRequestConfig[] = []

function respond(
  config: InternalAxiosRequestConfig,
  data: unknown,
  status = 200
): AxiosResponse {
  return { data, status, statusText: 'OK', headers: {}, config }
}

beforeEach(() => {
  sessionStorage.clear()
  resetAiIdentityCache()
  captured = []
  http.defaults.adapter = async (config: AxiosRequestConfig): Promise<AxiosResponse> => {
    const internal = config as InternalAxiosRequestConfig
    captured.push(internal)
    const url = config.url ?? ''
    if (url === '/ai/session') {
      return respond(internal, LONG_SESSION_BODY)
    }
    if (url.startsWith('/ai/history/')) {
      return respond(internal, { sessionId: '1001', count: 0, messages: [] })
    }
    if (url === '/ai/tenants') {
      return respond(internal, { success: true, data: [] })
    }
    if (url === '/ai/conversations/1001/snapshot') {
      return respond(internal, {
        tabId: null,
        conversationId: '1001', version: 1, coveredSeq: 0, activeRunId: null, runStatus: 'IDLE',
        messages: [], pendingCards: []
      })
    }
    return respond(internal, { success: true, data: {} })
  }
})

afterEach(() => {
  resetAiIdentityCache()
  vi.restoreAllMocks()
})

describe('Task 4 返修 C2/I3：身份头与长号发号', () => {
  it('AI 对话与模型配置请求带当前身份头；health/tools/tenants 精确排除', async () => {
    writeAiIdentity({ tenantId: 7, userId: 71 })

    await aiApi.conversationSnapshot('1001')
    await aiApi.feedbackSubmit({ messageId: 'm-1', sessionId: '1001', rating: 1 })
    await aiConfigApi.listProviders()
    await aiConfigApi.createProvider({})
    await aiConfigApi.updateProvider('7', {})
    await aiConfigApi.deleteProvider('7')
    await aiConfigApi.testProvider('7')
    await aiConfigApi.fetchModels('7', false)
    await aiConfigApi.listModels('7')
    await aiConfigApi.addModel('7', {})
    await aiConfigApi.updateModel('7', 'm1', {})
    await aiConfigApi.deleteModel('7', 'm1')
    await aiConfigApi.getDefaults()
    await aiConfigApi.updateDefaults({})
    await aiApi.health()
    await http.get('/ai/tools')
    await aiApi.tenantUsers()

    const byUrl = (suffix: string): InternalAxiosRequestConfig => {
      const found = captured.find((config) => (config.url ?? '').startsWith(suffix))
      if (!found) {
        throw new Error(`未捕获请求：${suffix}`)
      }
      return found
    }
    const tenantHeader = (config: InternalAxiosRequestConfig): string | null =>
      (config.headers as { get?: (name: string) => string | null }).get?.('X-Tenant-Id') ?? null
    const userHeader = (config: InternalAxiosRequestConfig): string | null =>
      (config.headers as { get?: (name: string) => string | null }).get?.('X-User-Id') ?? null

    for (const url of ['/ai/conversations/1001/snapshot', '/ai/feedback']) {
      const config = byUrl(url)
      expect(tenantHeader(config)).toBe('7')
      expect(userHeader(config)).toBe('71')
    }
    // 模型配置 provider/model/settings 请求全部按当前身份注入头。
    const configCalls = captured.filter((config) => {
      const url = config.url ?? ''
      return url.startsWith('/ai/providers') || url.startsWith('/ai/settings')
        || url.startsWith('/ai/models')
    })
    expect(configCalls).toHaveLength(12)
    for (const config of configCalls) {
      expect(tenantHeader(config)).toBe('7')
      expect(userHeader(config)).toBe('71')
    }
    // 排除表仅保留 health/tools/tenants 精确路径。
    for (const url of ['/ai/health', '/ai/tools', '/ai/tenants']) {
      const config = byUrl(url)
      expect(tenantHeader(config)).toBeNull()
      expect(userHeader(config)).toBeNull()
    }
    // 目录路径与后端一致，没有 404 回落（只打一次 /ai/tenants）。
    expect(captured.filter((config) => (config.url ?? '').includes('tenant')).map((config) => config.url))
      .toEqual(['/ai/tenants'])
  })

  it('切换身份后设置页 provider/settings 请求使用新身份头', async () => {
    writeAiIdentity({ tenantId: 7, userId: 71 })
    await aiConfigApi.listProviders()
    writeAiIdentity({ tenantId: 8, userId: 81 })
    await aiConfigApi.getDefaults()

    expect(captured).toHaveLength(2)
    const first = captured[0]!
    const second = captured[1]!
    expect(first.url).toBe('/ai/providers')
    expect((first.headers as { get?: (name: string) => string | null }).get?.('X-Tenant-Id')).toBe('7')
    expect((first.headers as { get?: (name: string) => string | null }).get?.('X-User-Id')).toBe('71')
    expect(second.url).toBe('/ai/settings/defaults')
    expect((second.headers as { get?: (name: string) => string | null }).get?.('X-Tenant-Id')).toBe('8')
    expect((second.headers as { get?: (name: string) => string | null }).get?.('X-User-Id')).toBe('81')
  })

  it('task list and detail reuse conversation identity headers while tenant directory stays unheaded', async () => {
    writeAiIdentity({ tenantId: 7, userId: 71 })

    await http.get('/tasks')
    await http.get('/tasks/42')
    await http.get('/ai/tenants')

    const byUrl = (url: string): InternalAxiosRequestConfig => {
      const found = captured.find((config) => config.url === url)
      if (!found) {
        throw new Error(`未捕获请求：${url}`)
      }
      return found
    }
    for (const url of ['/tasks', '/tasks/42']) {
      const headers = byUrl(url).headers as { get?: (name: string) => string | null }
      expect(headers.get?.('X-Tenant-Id')).toBe('7')
      expect(headers.get?.('X-User-Id')).toBe('71')
    }
    const excluded = byUrl('/ai/tenants').headers as { get?: (name: string) => string | null }
    expect(excluded.get?.('X-Tenant-Id') ?? null).toBeNull()
    expect(excluded.get?.('X-User-Id') ?? null).toBeNull()
  })

  it('19 位 long 长号按字符串原样取回（不经过 Number）', async () => {
    writeAiIdentity({ tenantId: 7, userId: 71 })
    const sessionId = await aiApi.createSession()

    expect(sessionId).toBe(LONG_SESSION_ID)
    // 证明这不是"解析成 number 再转回来"的结果：double 表示会丢低位。
    expect(String(Number(LONG_SESSION_ID))).not.toBe(LONG_SESSION_ID)

    const call = captured.find((config) => config.url === '/ai/session')
    expect(call).toBeDefined()
    const headers = call?.headers as { get?: (name: string) => string | null }
    expect(headers.get?.('X-Tenant-Id')).toBe('7')
    expect(headers.get?.('X-User-Id')).toBe('71')
  })
})
