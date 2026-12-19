/**
 * Task D 返修轮 1（V4 显式 opt-in）：测试身份仅由业务调用点显式启用。
 *
 * <p>锁五件事：
 * <ol>
 * <li>默认身份 tenant=1 / user=101，持久化 localStorage，刷新保留；空白/非法输入拒绝不覆盖；</li>
 * <li>未 opt-in 的请求（含 AI store 的 tasksApi.getTask → `/tasks` 与 `/api/ai/**`）完全沿用原逻辑，
 *   有无 localStorage test-identity 都不变；</li>
 * <li>只有 withTestIdentity(config) 标记 useTestIdentity=true 的请求才补测试身份头；</li>
 * <li>显式同名头优先，大小写不敏感、逐头判断；</li>
 * <li>`/api/ai/**` 头、响应行为不变。</li>
 * </ol>
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent } from 'vue'
import { mount, type VueWrapper } from '@vue/test-utils'
import { createPinia } from 'pinia'
import { createMemoryHistory, createRouter } from 'vue-router'
import type { AxiosRequestConfig, AxiosResponse, InternalAxiosRequestConfig } from 'axios'
import App from '@/App.vue'
import { http, post } from '@/api/http'
import { tasksApi } from '@/api/tasks'
import { reviewApi } from '@/api/review'
import { writeAiIdentity } from '@/utils/ai-identity'
import {
  DEFAULT_TEST_IDENTITY,
  TEST_IDENTITY_CHANGE_EVENT,
  TEST_IDENTITY_STORAGE_KEY,
  onTestIdentityChange,
  readStoredTestIdentity,
  readTestIdentity,
  testIdentityHeaders,
  withTestIdentity,
  writeTestIdentity
} from '@/utils/test-identity'

const AppStubs = {
  'el-config-provider': { template: '<div><slot /></div>' },
  'el-menu': { template: '<nav><slot /></nav>' },
  'el-menu-item': { template: '<span><slot /></span>' },
  'el-button': defineComponent({
    emits: ['click'],
    template: '<button @click="$emit(\'click\', $event)"><slot /></button>'
  }),
  'el-input': defineComponent({
    props: { modelValue: { type: String, default: '' }, size: { type: String, default: '' } },
    emits: ['update:modelValue'],
    template: '<input :value="modelValue" @input="$emit(\'update:modelValue\', $event.target.value)" />'
  }),
  'el-aside': { template: '<aside><slot /></aside>' },
  'router-view': true,
  AiPanel: true
}

let captured: InternalAxiosRequestConfig[] = []

function respond(config: InternalAxiosRequestConfig, data: unknown, status = 200): AxiosResponse {
  return { data, status, statusText: 'OK', headers: {}, config }
}

async function mountApp(): Promise<VueWrapper> {
  const pinia = createPinia()
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [{ path: '/', name: 'task-center', component: { template: '<div />' } }]
  })
  await router.push('/')
  await router.isReady()
  return mount(App, { global: { plugins: [pinia, router], stubs: AppStubs } })
}

async function submitIdentity(tenantId: string, userId: string): Promise<VueWrapper> {
  const wrapper = await mountApp()
  await wrapper.find('[data-test="test-tenant-id"]').setValue(tenantId)
  await wrapper.find('[data-test="test-user-id"]').setValue(userId)
  await wrapper.find('[data-test="test-identity-switch"]').trigger('click')
  return wrapper
}

function headerOf(config: InternalAxiosRequestConfig | undefined, name: string): string | null {
  if (!config) {
    throw new Error('未捕获请求')
  }
  const headers = config.headers as { get?: (header: string) => string | null }
  return headers.get?.(name) ?? null
}

function byUrl(url: string): InternalAxiosRequestConfig {
  const found = captured.find((config) => config.url === url)
  if (!found) {
    throw new Error(`未捕获请求：${url}`)
  }
  return found
}

beforeEach(() => {
  localStorage.clear()
  sessionStorage.clear()
  writeAiIdentity(null)
  captured = []
  http.defaults.adapter = async (config: AxiosRequestConfig): Promise<AxiosResponse> => {
    const internal = config as InternalAxiosRequestConfig
    captured.push(internal)
    if (internal.url === '/ai/session') {
      return respond(internal, { sessionId: '1731234567890123456' })
    }
    return respond(internal, { success: true, data: {} })
  }
})

afterEach(() => {
  vi.restoreAllMocks()
  localStorage.clear()
  sessionStorage.clear()
  writeAiIdentity(null)
})

describe('Task D：测试身份工具与显式 opt-in', () => {
  it('未持久化时 readTestIdentity/testIdentityHeaders 使用默认 1/101', () => {
    expect(readStoredTestIdentity()).toBeNull()
    expect(readTestIdentity()).toEqual(DEFAULT_TEST_IDENTITY)
    expect(readTestIdentity()).toEqual({ tenantId: '1', userId: '101' })
    expect(testIdentityHeaders()).toEqual({ 'X-Tenant-Id': '1', 'X-User-Id': '101' })
  })

  it('writeTestIdentity 去首尾空白并持久化到 localStorage，读取与请求头同步', () => {
    const result = writeTestIdentity({ tenantId: ' 12 ', userId: ' 345 ' })
    expect(result).toEqual({ ok: true, identity: { tenantId: '12', userId: '345' } })
    expect(JSON.parse(localStorage.getItem(TEST_IDENTITY_STORAGE_KEY) ?? 'null')).toEqual({
      tenantId: '12',
      userId: '345'
    })
    expect(readTestIdentity()).toEqual({ tenantId: '12', userId: '345' })
    expect(readStoredTestIdentity()).toEqual({ tenantId: '12', userId: '345' })
    expect(testIdentityHeaders()).toEqual({ 'X-Tenant-Id': '12', 'X-User-Id': '345' })
  })

  it('空白/非法输入拒绝并提示，不覆盖已有身份', () => {
    writeTestIdentity({ tenantId: '2', userId: '202' })
    for (const input of [
      { tenantId: '   ', userId: '303' },
      { tenantId: '3', userId: '' },
      { tenantId: 'abc', userId: '303' },
      { tenantId: '3', userId: '0' },
      { tenantId: '-3', userId: '303' }
    ]) {
      const result = writeTestIdentity(input)
      expect(result.ok, JSON.stringify(input)).toBe(false)
      if (!result.ok) {
        expect(result.message.trim().length).toBeGreaterThan(0)
      }
    }
    expect(readTestIdentity()).toEqual({ tenantId: '2', userId: '202' })
    expect(JSON.parse(localStorage.getItem(TEST_IDENTITY_STORAGE_KEY) ?? 'null')).toEqual({
      tenantId: '2',
      userId: '202'
    })
  })

  it('持久化值缺失/畸形/非法时回落默认；存储读写异常记录后安全降级且不覆盖', () => {
    const consoleSpy = vi.spyOn(console, 'error').mockImplementation(() => {})
    localStorage.setItem(TEST_IDENTITY_STORAGE_KEY, '{bad json')
    expect(readTestIdentity()).toEqual(DEFAULT_TEST_IDENTITY)
    localStorage.setItem(TEST_IDENTITY_STORAGE_KEY, JSON.stringify({ tenantId: '0', userId: '2' }))
    expect(readTestIdentity()).toEqual(DEFAULT_TEST_IDENTITY)

    localStorage.clear()
    const getItemSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
      throw new Error('storage blocked')
    })
    expect(readTestIdentity()).toEqual(DEFAULT_TEST_IDENTITY)
    getItemSpy.mockRestore()

    const setItemSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
      throw new Error('quota exceeded')
    })
    const failed = writeTestIdentity({ tenantId: '8', userId: '808' })
    expect(failed.ok).toBe(false)
    if (!failed.ok) {
      expect(failed.message.trim().length).toBeGreaterThan(0)
    }
    setItemSpy.mockRestore()
    expect(readTestIdentity()).toEqual(DEFAULT_TEST_IDENTITY)
    expect(consoleSpy).toHaveBeenCalled()
  })

  it('withTestIdentity 标记 useTestIdentity=true 并保留调用方原配置', () => {
    expect(withTestIdentity()).toEqual({ useTestIdentity: true })
    expect(withTestIdentity({ params: { page: 1 }, headers: { 'x-trace': '1' } })).toEqual({
      params: { page: 1 },
      headers: { 'x-trace': '1' },
      useTestIdentity: true
    })
  })
})

describe('Task D：未 opt-in 请求完全沿用原逻辑', () => {
  it('AI store/tasks 未 opt-in：有无 test-identity 都始终使用 AI 页签身份', async () => {
    writeAiIdentity({ tenantId: 7, userId: 71 })
    await http.get('/tasks')
    expect(headerOf(byUrl('/tasks'), 'X-Tenant-Id')).toBe('7')
    expect(headerOf(byUrl('/tasks'), 'X-User-Id')).toBe('71')

    captured = []
    writeTestIdentity({ tenantId: '8', userId: '808' })
    await http.get('/tasks')
    await http.get('/tasks/42')
    expect(headerOf(byUrl('/tasks'), 'X-Tenant-Id')).toBe('7')
    expect(headerOf(byUrl('/tasks'), 'X-User-Id')).toBe('71')
    expect(headerOf(byUrl('/tasks/42'), 'X-Tenant-Id')).toBe('7')
    expect(headerOf(byUrl('/tasks/42'), 'X-User-Id')).toBe('71')

    captured = []
    await tasksApi.getTask('99')
    expect(headerOf(byUrl('/tasks/99'), 'X-Tenant-Id')).toBe('7')
    expect(headerOf(byUrl('/tasks/99'), 'X-User-Id')).toBe('71')
  })

  it('未 opt-in 的 /tasks 在无 AI 身份时不加头，不受 localStorage test-identity 影响', async () => {
    await http.get('/tasks')
    expect(headerOf(byUrl('/tasks'), 'X-Tenant-Id')).toBeNull()
    expect(headerOf(byUrl('/tasks'), 'X-User-Id')).toBeNull()

    captured = []
    writeTestIdentity({ tenantId: '8', userId: '808' })
    await http.get('/tasks')
    expect(headerOf(byUrl('/tasks'), 'X-Tenant-Id')).toBeNull()
    expect(headerOf(byUrl('/tasks'), 'X-User-Id')).toBeNull()
  })

  it('未标记的 /jobs、/definitions、/data 不自动添加测试身份头', async () => {
    writeTestIdentity({ tenantId: '5', userId: '505' })
    await http.get('/jobs/7')
    await http.get('/definitions')
    await http.get('/data/CODE')

    for (const url of ['/jobs/7', '/definitions', '/data/CODE']) {
      expect(headerOf(byUrl(url), 'X-Tenant-Id'), url).toBeNull()
      expect(headerOf(byUrl(url), 'X-User-Id'), url).toBeNull()
    }
  })
})

describe('Task D：业务调用点显式 opt-in 才使用测试身份', () => {
  it('opt-in 请求使用测试身份（默认 1/101；切换持久化后为新值）；未 opt-in 的 /tasks 不受影响', async () => {
    await http.get('/tasks', withTestIdentity())
    expect(headerOf(byUrl('/tasks'), 'X-Tenant-Id')).toBe('1')
    expect(headerOf(byUrl('/tasks'), 'X-User-Id')).toBe('101')

    const wrapper = await submitIdentity('2', '202')
    wrapper.unmount()
    captured = []
    await http.get('/tasks', withTestIdentity())
    await http.get('/tasks/42', withTestIdentity())
    await http.get('/jobs/7', withTestIdentity())
    await http.get('/definitions', withTestIdentity())
    await http.get('/data/CODE', withTestIdentity())
    await tasksApi.getTask('7', withTestIdentity())

    for (const url of ['/tasks', '/tasks/42', '/jobs/7', '/definitions', '/data/CODE', '/tasks/7']) {
      expect(headerOf(byUrl(url), 'X-Tenant-Id'), url).toBe('2')
      expect(headerOf(byUrl(url), 'X-User-Id'), url).toBe('202')
    }

    captured = []
    await http.get('/tasks')
    expect(headerOf(byUrl('/tasks'), 'X-Tenant-Id')).toBeNull()
    expect(headerOf(byUrl('/tasks'), 'X-User-Id')).toBeNull()
  })

  it('opt-in 的 /tasks 与 AI 页签身份并存时以测试身份为缺省，但显式同名头优先', async () => {
    writeAiIdentity({ tenantId: 7, userId: 71 })
    writeTestIdentity({ tenantId: '8', userId: '808' })

    await http.get('/tasks', withTestIdentity())
    expect(headerOf(byUrl('/tasks'), 'X-Tenant-Id')).toBe('8')
    expect(headerOf(byUrl('/tasks'), 'X-User-Id')).toBe('808')

    captured = []
    await http.get('/tasks', withTestIdentity({ headers: { 'x-tenant-id': '9', 'X-USER-ID': '90' } }))
    expect(headerOf(byUrl('/tasks'), 'X-Tenant-Id')).toBe('9')
    expect(headerOf(byUrl('/tasks'), 'X-User-Id')).toBe('90')

    captured = []
    await http.get('/tasks', withTestIdentity({ headers: { 'x-user-id': '99' } }))
    expect(headerOf(byUrl('/tasks'), 'X-Tenant-Id')).toBe('8')
    expect(headerOf(byUrl('/tasks'), 'X-User-Id')).toBe('99')
  })

  it('reviewApi 复核接口统一启用测试身份（列表/分配/驳回/通过）', async () => {
    writeTestIdentity({ tenantId: '6', userId: '606' })
    await reviewApi.listReviewers()
    await reviewApi.assignReviewer(3, '102')
    await reviewApi.rejectReview(3, '材料不完整')
    await reviewApi.approveReview(3)

    for (const url of ['/reviewers', '/tasks/3/reviewer', '/tasks/3/review/reject', '/tasks/3/review/approve']) {
      expect(headerOf(byUrl(url), 'X-Tenant-Id'), url).toBe('6')
      expect(headerOf(byUrl(url), 'X-User-Id'), url).toBe('606')
    }
  })

  it('显式同名请求头优先且大小写不敏感（逐头缺省补齐）', async () => {
    writeTestIdentity({ tenantId: '4', userId: '404' })

    await http.get('/jobs/2', withTestIdentity({ headers: { 'x-tenant-id': '9' } }))
    expect(headerOf(byUrl('/jobs/2'), 'X-Tenant-Id')).toBe('9')
    expect(headerOf(byUrl('/jobs/2'), 'X-User-Id')).toBe('404')

    captured = []
    await http.get('/definitions', withTestIdentity({ headers: { 'x-user-id': '88' } }))
    expect(headerOf(byUrl('/definitions'), 'X-Tenant-Id')).toBe('4')
    expect(headerOf(byUrl('/definitions'), 'X-User-Id')).toBe('88')
  })
})

describe('Task D：顶部测试身份切换', () => {
  it('默认 tenant=1/user=101；切换后持久化并在重新挂载（刷新）后保留', async () => {
    const initial = await mountApp()
    expect((initial.find('[data-test="test-tenant-id"]').element as HTMLInputElement).value).toBe('1')
    expect((initial.find('[data-test="test-user-id"]').element as HTMLInputElement).value).toBe('101')
    initial.unmount()

    const switched = await submitIdentity('2', '202')
    expect(switched.find('[data-test="test-identity-error"]').exists()).toBe(false)
    switched.unmount()

    const refreshed = await mountApp()
    expect((refreshed.find('[data-test="test-tenant-id"]').element as HTMLInputElement).value).toBe('2')
    expect((refreshed.find('[data-test="test-user-id"]').element as HTMLInputElement).value).toBe('202')
    refreshed.unmount()
  })

  it('空白输入拒绝并提示，不覆盖已有身份，不伪造默认身份', async () => {
    const stored = await submitIdentity('5', '505')
    stored.unmount()

    const blankTenant = await submitIdentity('   ', '606')
    const alert = blankTenant.find('[data-test="test-identity-error"]')
    expect(alert.exists()).toBe(true)
    expect(alert.text().trim().length).toBeGreaterThan(0)
    blankTenant.unmount()

    const blankUser = await submitIdentity('7', '')
    expect(blankUser.find('[data-test="test-identity-error"]').exists()).toBe(true)
    blankUser.unmount()

    const refreshed = await mountApp()
    expect((refreshed.find('[data-test="test-tenant-id"]').element as HTMLInputElement).value).toBe('5')
    expect((refreshed.find('[data-test="test-user-id"]').element as HTMLInputElement).value).toBe('505')
    refreshed.unmount()

    await http.get('/tasks', withTestIdentity())
    expect(headerOf(byUrl('/tasks'), 'X-Tenant-Id')).toBe('5')
    expect(headerOf(byUrl('/tasks'), 'X-User-Id')).toBe('505')
  })
})

describe('Task C 返修：测试身份同页变更通知', () => {
  it('writeTestIdentity 成功写入后发出同页变更通知（含新身份）；失败不通知', () => {
    const seen: Array<{ tenantId: string; userId: string }> = []
    const dispose = onTestIdentityChange((identity) => seen.push(identity))
    const ok = writeTestIdentity({ tenantId: '2', userId: '202' })
    expect(ok.ok).toBe(true)
    expect(seen).toEqual([{ tenantId: '2', userId: '202' }])

    writeTestIdentity({ tenantId: '   ', userId: '303' })
    expect(seen).toHaveLength(1)

    dispose()
    writeTestIdentity({ tenantId: '3', userId: '303' })
    expect(seen).toHaveLength(1)
  })

  it('onTestIdentityChange 同时响应原生 storage 事件与自建同页事件', () => {
    const seen: Array<{ tenantId: string; userId: string }> = []
    const dispose = onTestIdentityChange((identity) => seen.push(identity))

    localStorage.setItem(TEST_IDENTITY_STORAGE_KEY, JSON.stringify({ tenantId: '4', userId: '404' }))
    window.dispatchEvent(new StorageEvent('storage', { key: TEST_IDENTITY_STORAGE_KEY }))
    expect(seen.at(-1)).toEqual({ tenantId: '4', userId: '404' })

    const countBeforeOtherKey = seen.length
    window.dispatchEvent(new StorageEvent('storage', { key: 'other-key' }))
    expect(seen).toHaveLength(countBeforeOtherKey)

    window.dispatchEvent(new CustomEvent(TEST_IDENTITY_CHANGE_EVENT, {
      detail: { tenantId: '6', userId: '606' }
    }))
    expect(seen.at(-1)).toEqual({ tenantId: '6', userId: '606' })
    dispose()
  })

  it('原生 storage 事件的畸形 newValue 被记录并回退到当前已存身份', () => {
    const consoleSpy = vi.spyOn(console, 'error').mockImplementation(() => {})
    const seen: Array<{ tenantId: string; userId: string }> = []
    const dispose = onTestIdentityChange((identity) => seen.push(identity))
    localStorage.setItem(TEST_IDENTITY_STORAGE_KEY, JSON.stringify({ tenantId: '7', userId: '707' }))

    window.dispatchEvent(new StorageEvent('storage', {
      key: TEST_IDENTITY_STORAGE_KEY,
      newValue: '{bad json'
    }))

    expect(seen.at(-1)).toEqual({ tenantId: '7', userId: '707' })
    expect(consoleSpy).toHaveBeenCalled()
    dispose()
    consoleSpy.mockRestore()
  })
})

describe('Task D：/api/ai/** 完全不变', () => {
  it('有无 test-identity 时 AI 请求头与响应行为一致，测试身份不进入 AI 路径', async () => {
    writeTestIdentity({ tenantId: '6', userId: '606' })
    writeAiIdentity({ tenantId: 7, userId: 71 })
    await http.get('/ai/history/1001')
    await http.get('/api/ai/chat')
    await http.get('/ai/health')
    await http.get('/api/ai/tools')
    await http.get('/api/ai/tenants')
    const rawSession = await post('/ai/session')

    for (const url of ['/ai/history/1001', '/api/ai/chat']) {
      expect(headerOf(byUrl(url), 'X-Tenant-Id'), url).toBe('7')
      expect(headerOf(byUrl(url), 'X-User-Id'), url).toBe('71')
    }
    for (const url of ['/ai/health', '/api/ai/tools', '/api/ai/tenants']) {
      expect(headerOf(byUrl(url), 'X-Tenant-Id'), url).toBeNull()
      expect(headerOf(byUrl(url), 'X-User-Id'), url).toBeNull()
    }
    expect(rawSession).toEqual({ sessionId: '1731234567890123456' })
    expect(headerOf(byUrl('/ai/history/1001'), 'Accept-Language')).not.toBeNull()
  })
})
