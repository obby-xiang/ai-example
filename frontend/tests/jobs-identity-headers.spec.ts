import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import type { AxiosRequestConfig, AxiosResponse, InternalAxiosRequestConfig } from 'axios'
import { http } from '@/api/http'
import { cancelJob, getDiff, getIssues, getJob } from '@/api/jobs'
import { resetAiIdentityCache, writeAiIdentity } from '@/utils/ai-identity'

const originalAdapter = http.defaults.adapter
let captured: InternalAxiosRequestConfig[] = []

beforeEach(() => {
  sessionStorage.clear()
  resetAiIdentityCache()
  captured = []
  http.defaults.adapter = async (config: AxiosRequestConfig): Promise<AxiosResponse> => {
    const internal = config as InternalAxiosRequestConfig
    captured.push(internal)
    return {
      data: { success: true, data: {} },
      status: 200,
      statusText: 'OK',
      headers: {},
      config: internal
    }
  }
  writeAiIdentity({ tenantId: 7, userId: 71 })
})

afterEach(() => {
  http.defaults.adapter = originalAdapter
  sessionStorage.clear()
  resetAiIdentityCache()
})

describe('jobs API 身份头', () => {
  it('快照、取消、issues 与 diff 请求携带当前租户和用户身份', async () => {
    await getJob(99)
    await cancelJob(99)
    await getIssues(99)
    await getDiff(99)

    expect(captured.map((config) => ({ method: config.method, url: config.url }))).toEqual([
      { method: 'get', url: '/jobs/99' },
      { method: 'delete', url: '/jobs/99' },
      { method: 'get', url: '/jobs/99/issues' },
      { method: 'get', url: '/jobs/99/diff' }
    ])
    for (const config of captured) {
      expect(config.headers.get('X-Tenant-Id')).toBe('7')
      expect(config.headers.get('X-User-Id')).toBe('71')
    }
  })
})
