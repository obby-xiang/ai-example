import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import ExportFilterLaunchDialog from '@/components/export/ExportFilterLaunchDialog.vue'
import enUS from '@/locales/en-US.json'
import type { ExportFilterSchema } from '@/types/export-filter'

const api = vi.hoisted(() => ({
  options: vi.fn(),
  taxUnits: vi.fn(),
  launch: vi.fn(),
  schema: vi.fn()
}))
vi.mock('@/api/export-filter', () => ({
  exportFilterApi: { options: api.options, taxUnits: api.taxUnits, launch: api.launch, schema: api.schema }
}))
vi.mock('@/utils/log-caught-error', () => ({ logCaughtError: vi.fn() }))

const schema: ExportFilterSchema[] = [{
  defCode: 'CURRENCY',
  fields: [{ key: 'code', label: '编码', control: 'EXACT_TEXT', required: false }]
}]

const editableInlineProps = {
  inline: true,
  open: true,
  taskId: '7',
  schema,
  currentValues: [{ defCode: 'CURRENCY', conditions: {} }],
  revision: '3',
  fingerprint: 'fp-pending'
}

beforeEach(() => {
  vi.clearAllMocks()
  HTMLDialogElement.prototype.showModal = vi.fn(function (this: HTMLDialogElement) {
    this.setAttribute('open', '')
  })
  HTMLDialogElement.prototype.close = vi.fn(function (this: HTMLDialogElement) {
    this.removeAttribute('open')
  })
})

describe('ExportFilterLaunchDialog：提交后果提示行', () => {
  it('可编辑筛选卡在底部操作按钮上方显示一行中文后果提示', async () => {
    const wrapper = mount(ExportFilterLaunchDialog, { props: editableInlineProps })
    await flushPromises()

    const hint = wrapper.get('[data-testid="gf-action-hint"]')
    expect(hint.text().trim()).toBe('提交后将启动导出作业。')
    expect(hint.classes()).toEqual(expect.arrayContaining(['text-[#57606a]']))
    const submit = wrapper.get('[data-testid="gf-submit"]')
    expect((hint.element.compareDocumentPosition(submit.element) & Node.DOCUMENT_POSITION_FOLLOWING) !== 0).toBe(true)
    wrapper.unmount()
  })

  it('英文界面显示精确英文后果提示', async () => {
    const enI18n = createI18n({ legacy: false, locale: 'en-US', fallbackLocale: 'en-US', messages: { 'en-US': enUS } })
    const wrapper = mount(ExportFilterLaunchDialog, {
      props: editableInlineProps,
      global: { plugins: [enI18n] }
    })
    await flushPromises()

    expect(wrapper.get('[data-testid="gf-action-hint"]').text().trim())
      .toBe('An export job will start after submission.')
    wrapper.unmount()
  })

  it('只读筛选卡不显示后果提示', async () => {
    const wrapper = mount(ExportFilterLaunchDialog, {
      props: { ...editableInlineProps, readonly: true, readOnlyReason: '本轮运行态已失效。' }
    })
    await flushPromises()

    expect(wrapper.find('[data-testid="gf-action-hint"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('弹窗筛选卡同样在底部操作按钮上方显示后果提示', async () => {
    const wrapper = mount(ExportFilterLaunchDialog, {
      props: {
        open: true,
        taskId: '7',
        schema,
        currentValues: [{ defCode: 'CURRENCY', conditions: {} }],
        revision: '3',
        fingerprint: 'fp-pending'
      }
    })
    await flushPromises()

    const hint = wrapper.get('[data-testid="export-filter-action-hint"]')
    expect(hint.text().trim()).toBe('提交后将启动导出作业。')
    const submit = wrapper.get('[data-testid="export-filter-submit"]')
    expect((hint.element.compareDocumentPosition(submit.element) & Node.DOCUMENT_POSITION_FOLLOWING) !== 0).toBe(true)
    wrapper.unmount()
  })
})
