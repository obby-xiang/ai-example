/**
 * A10 文案收口（R-01 / R-02 / R-03 / R-06 / R-07）回归锁。
 *
 * <p>目标不是"文案好看"，而是**换语言后用户可见面真的换掉**：
 * - R-01 Definitions 的取消按钮不得渲染裸 key；
 * - R-02 JobProgress 的状态/严重度/进度/通道提示四块全走 locale；
 * - R-03 TaskWizard 的默认按钮与任务状态标签走 locale；
 * - R-06 HTTP 兜底不把 VITE_API_BASE / HTTP 码交给用户，技术细节只进 console；
 * - R-07 不可撤销确认框不再覆盖 Element Plus 的确定/取消。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { defineComponent } from 'vue'
import { AxiosError } from 'axios'
import { applyLocale } from '@/locales'
import type { Job, ValidationIssue } from '@/types/job'

const defsApi = vi.hoisted(() => ({ listDefinitions: vi.fn() }))
const confirmMock = vi.hoisted(() => vi.fn())

vi.mock('@/api/definitions', () => ({ definitionsApi: defsApi }))
vi.mock('@/utils/excel', () => ({ downloadBlob: vi.fn() }))
vi.mock('@/stores/workspace', () => ({ useWorkspaceStore: () => ({ enterPage: vi.fn() }) }))
vi.mock('vue-router', () => ({ useRouter: () => ({ push: vi.fn() }), useRoute: () => ({ query: {} }) }))
vi.mock('@/router', () => ({
  ROUTE_NAMES: { taskCenter: 'tasks', definitions: 'definitions', dataBrowser: 'data' },
  default: { push: vi.fn() }
}))
vi.mock('element-plus', async (importOriginal) => {
  const actual = await importOriginal<typeof import('element-plus')>()
  return {
    ...actual,
    ElMessage: { success: vi.fn(), warning: vi.fn(), error: vi.fn() },
    ElMessageBox: { confirm: confirmMock }
  }
})

import { ApiError, get, normalizeError } from '@/api/http'
import { confirmIrreversible, confirmPublishByMode } from '@/utils/confirm-irreversible'
import DefinitionsView from '@/views/DefinitionsView.vue'
import JobProgress from '@/components/JobProgress.vue'
import TaskWizard from '@/components/TaskWizard.vue'

const ButtonStub = defineComponent({
  props: { type: { type: String, default: '' }, link: Boolean, circle: Boolean, loading: Boolean },
  template: '<button v-bind="$attrs"><slot /></button>'
})

const DrawerStub = defineComponent({ template: '<div class="drawer-stub"><slot /></div>' })

const TableStub = defineComponent({
  props: { data: { type: Array, default: () => [] } },
  provide() {
    return { elTableRows: () => this.data }
  },
  template: '<div class="table-stub"><slot /><slot v-if="!(data && data.length)" name="empty" /></div>'
})

const ColumnStub = defineComponent({
  props: { type: { type: String, default: '' }, label: { type: String, default: '' } },
  inject: { rows: { from: 'elTableRows', default: () => () => [] } },
  template:
    '<span class="col-stub"><template v-for="(row, i) in rows()" :key="i"><slot :row="row" :$index="i" /></template></span>'
})

const stubs = {
  'el-alert': defineComponent({
    props: { title: { type: String, default: '' } },
    template: '<div class="alert-stub">{{ title }}<slot /></div>'
  }),
  'el-button': ButtonStub,
  'el-drawer': DrawerStub,
  'el-table': TableStub,
  'el-table-column': ColumnStub,
  'el-tag': defineComponent({ template: '<span class="tag-stub"><slot /></span>' }),
  'el-progress': true,
  'el-empty': true,
  'el-input': true,
  'el-select': true,
  'el-option': true,
  'el-form': true,
  'el-form-item': true,
  'el-radio-group': true,
  'el-radio-button': true,
  'el-descriptions': true,
  'el-descriptions-item': true,
  'el-divider': true,
  'el-input-number': true,
  'el-switch': true
}

function jobFixture(): Job {
  return {
    taskId: 1,
    jobType: 'IMPORT',
    status: 'RUNNING',
    progress: 3,
    total: -1,
    errorCount: 0,
    warningCount: 0,
    items: [{ jobId: 1, defCode: 'DEMO', status: 'RUNNING', processed: 1, total: 2 }]
  }
}

function issueFixture(): ValidationIssue {
  return { jobId: 1, defCode: 'DEMO', severity: 'ERROR', message: 'bad row', rowIndex: 1 }
}

beforeEach(() => {
  applyLocale('zh-CN')
  defsApi.listDefinitions.mockReset()
  defsApi.listDefinitions.mockResolvedValue([])
  confirmMock.mockReset()
  confirmMock.mockResolvedValue(undefined)
  vi.spyOn(console, 'warn').mockImplementation(() => {})
})

describe('R-01 Definitions 取消按钮复用 common.action.cancel', () => {
  it('抽屉里的取消按钮渲染「取消」，不是裸 i18n key', async () => {
    const wrapper = mount(DefinitionsView, { global: { stubs } })
    await flushPromises()

    expect(wrapper.text()).toContain('取消')
    expect(wrapper.text()).not.toContain('views.definitions.cancel')
    wrapper.unmount()
  })
})

describe('R-02 JobProgress 状态 / 严重度 / 进度 / 通道提示走 locale', () => {
  it('JobProgress 不再渲染恒空的 sortOrder 列', () => {
    const wrapper = mount(JobProgress, {
      props: { job: jobFixture(), issues: [] },
      global: { stubs }
    })

    expect(wrapper.html()).not.toContain('sortOrder')
    wrapper.unmount()
  })

  it('未知 severity 回落 INFO，不把拼出来的 key 原样上屏', async () => {
    applyLocale('en-US')
    const unknown = { ...issueFixture(), severity: 'SEVERITY' as ValidationIssue['severity'], message: 'odd row' }
    const wrapper = mount(JobProgress, {
      props: { job: jobFixture(), issues: [issueFixture(), unknown] },
      global: { stubs }
    })
    await flushPromises()

    expect(wrapper.text()).toContain('Info')
    expect(wrapper.text()).not.toContain('job.severity.SEVERITY')
    wrapper.unmount()
  })

  it('英文界面四块全换英文；切回中文按现有术语还原', async () => {
    applyLocale('en-US')
    const wrapper = mount(JobProgress, {
      props: { job: jobFixture(), issues: [issueFixture()] },
      global: { stubs }
    })
    await flushPromises()

    expect(wrapper.text()).toContain('Running')
    expect(wrapper.text()).toContain('Error')
    expect(wrapper.text()).toContain('Processing · 3 rows scanned (total pending)')
    expect(wrapper.text()).not.toMatch(/[\u4e00-\u9fff]/)

    applyLocale('zh-CN')
    await flushPromises()
    expect(wrapper.text()).toContain('运行中')
    expect(wrapper.text()).toContain('错误')
    expect(wrapper.text()).toContain('处理中 · 已扫描 3 行（总量待定）')
    wrapper.unmount()
  })

  it('R07：作业进度不再显示轮询提示，进度照常推进', async () => {
    const wrapper = mount(JobProgress, {
      props: { job: jobFixture(), issues: [] },
      global: { stubs }
    })

    expect(wrapper.text()).not.toContain('任务进度轮询中')
    await wrapper.setProps({ job: { ...jobFixture(), progress: 2, total: 4 } })
    expect(wrapper.text()).toContain('2 / 4')
    wrapper.unmount()
  })

  it('R09：扫描口径显示已扫描/扫描总量，不出现已处理/总行数', () => {
    const wrapper = mount(JobProgress, {
      props: {
        job: {
          ...jobFixture(),
          status: 'COMPLETED',
          progress: 5,
          total: 5,
          items: [{ jobId: 1, defCode: 'DEMO', status: 'COMPLETED', processed: 5, total: 5 }]
        },
        issues: []
      },
      global: {
        stubs: {
          ...stubs,
          'el-table': { template: '<div><slot /></div>' },
          'el-table-column': { props: ['label'], template: '<span class="col-label">{{ label }}</span>' }
        }
      }
    })

    expect(wrapper.text()).toContain('已扫描')
    expect(wrapper.text()).toContain('扫描总量')
    expect(wrapper.text()).not.toContain('已处理')
    expect(wrapper.text()).not.toContain('总行数')
    expect(wrapper.text()).toContain('5 / 5')
    wrapper.unmount()
  })
})

describe('R-03 TaskWizard 默认按钮与任务状态标签走 locale', () => {
  it('不再使用中文默认值；英文界面按钮与状态标签均为英文', async () => {
    applyLocale('en-US')
    const wrapper = mount(TaskWizard, {
      props: { title: 'Task', steps: [{ key: 'a', label: 'Step' }], activeIndex: 0, taskStatus: 'COMPLETED' },
      global: { stubs }
    })
    await flushPromises()

    expect(wrapper.text()).toContain('Back to task list')
    expect(wrapper.text()).toContain('Next')
    expect(wrapper.text()).toContain('Completed')
    expect(wrapper.text()).not.toMatch(/[\u4e00-\u9fff]/)
    wrapper.unmount()
  })
})

describe('R-06 HTTP 兜底走 api.error.*，技术细节只进 console', () => {
  it('网络不可达：英文统一长句不含 VITE_API_BASE / HTTP 码', () => {
    applyLocale('en-US')
    const error = normalizeError(new AxiosError('Network Error', 'ERR_NETWORK'))
    expect(error.message).toBe('The action did not complete. The current page is preserved; check the network and retry, or contact an administrator if this happens again.')
    expect(error.message).not.toContain('VITE_API_BASE')
    expect(error.code).toBe('NETWORK_ERROR')
    expect(console.warn).toHaveBeenCalled()
  })

  it('5xx：用户只看到本地化可行动长句，HTTP 状态只进 console', () => {
    applyLocale('en-US')
    const response = {
      status: 502,
      statusText: 'Bad Gateway',
      headers: {},
      config: { url: '/api/x' },
      data: undefined
    }
    const error = normalizeError(
      new AxiosError('Request failed with status code 502', 'ERR_BAD_RESPONSE', { url: '/api/x' } as never, undefined, response as never)
    )
    expect(error.message).toBe('The action did not complete. The current page is preserved; the service is temporarily unavailable, so refresh later to check the state before deciding whether to retry.')
    expect(error.message).not.toContain('502')
    const logged = JSON.stringify((console.warn as unknown as { mock: { calls: unknown[][] } }).mock.calls)
    expect(logged).toContain('502')
  })

  it('非 Error 兜底也不吐硬编码中文', () => {
    applyLocale('en-US')
    expect(normalizeError('weird').message).toBe('The action did not complete and its result is unconfirmed. The current page is preserved; refresh to check the state before deciding whether to retry, or contact an administrator if this happens again.')
  })

  it('P14 对象判形：bodyAs / 信封与裸对象 / readBodyField 边界保持原语义', async () => {
    applyLocale('en-US')

    // #1 bodyAs：对象与数组放行（同一引用），标量与 null 返回 null。
    const objBody = { runId: 'r-1' }
    expect(new ApiError('m', 409, 'SESSION_BUSY', objBody).bodyAs()).toBe(objBody)
    const arrBody = [{ runId: 'r-2' }]
    expect(new ApiError('m', 409, 'SESSION_BUSY', arrBody).bodyAs()).toBe(arrBody)
    for (const scalar of [null, undefined, 'x', 0, false]) {
      expect(new ApiError('m', 409, 'SESSION_BUSY', scalar).bodyAs()).toBeNull()
    }

    // #2 信封判形：success 为 boolean 才拆包；裸对象与 success 非 boolean 的响应原样返回。
    const envelope = await get<{ ok: number }>('/p14/envelope', {
      adapter: async (config) => ({ data: { success: true, data: { ok: 1 } }, status: 200, statusText: 'OK', headers: {}, config })
    })
    expect(envelope).toEqual({ ok: 1 })
    const naked = await get<{ code: string }>('/p14/naked', {
      adapter: async (config) => ({ data: { code: 'SESSION_BUSY' }, status: 200, statusText: 'OK', headers: {}, config })
    })
    expect(naked).toEqual({ code: 'SESSION_BUSY' })
    const nonBoolean = await get<{ success: string; data: number }>('/p14/non-boolean', {
      adapter: async (config) => ({ data: { success: 'yes', data: 7 }, status: 200, statusText: 'OK', headers: {}, config })
    })
    expect(nonBoolean).toEqual({ success: 'yes', data: 7 })

    // #3 readBodyField（经 normalizeError，普通字符串收窄保留）：非空 code/message 读出；
    // 空串、String 包装对象与非对象体一律落回状态码/兜底文案。
    const failed = (data: unknown) => normalizeError(new AxiosError(
      'Request failed with status code 409',
      'ERR_BAD_RESPONSE',
      { url: '/api/x' } as never,
      undefined,
      { status: 409, statusText: 'Conflict', headers: {}, config: { url: '/api/x' }, data } as never
    ))
    const withMessage = failed({ code: 'SESSION_BUSY', message: 'boom' })
    expect(withMessage.code).toBe('SESSION_BUSY')
    expect(withMessage.message).toBe('boom')
    expect(failed({ code: 'SESSION_BUSY', message: '' }).code).toBe('SESSION_BUSY')
    expect(failed({ code: new String('SESSION_BUSY') }).code).toBe('409')
    expect(failed('plain').code).toBe('409')
    expect(failed(null).code).toBe('409')
  })
})

describe('R-07 不可撤销确认框的按钮文案由调用方按当前 locale 传入', () => {
  it('confirmButtonText / cancelButtonText 原样透传给 Element Plus', async () => {
    await confirmIrreversible({ title: 'Cancel job', message: 'm', ack: 'ack', confirmText: 'Confirm', cancelText: 'Keep' })
    const options = confirmMock.mock.calls.at(-1)?.[2] as Record<string, unknown>
    expect(options.confirmButtonText).toBe('Confirm')
    expect(options.cancelButtonText).toBe('Keep')
  })

  it('发布确认函数保留：REPLACE 才弹确认，MERGE 直接放行', async () => {
    confirmMock.mockClear()
    expect(await confirmPublishByMode('MERGE')).toBe(true)
    expect(confirmMock).not.toHaveBeenCalled()

    confirmMock.mockResolvedValue(undefined)
    expect(await confirmPublishByMode('REPLACE')).toBe(true)
    expect(confirmMock).toHaveBeenCalledTimes(1)
  })
})
