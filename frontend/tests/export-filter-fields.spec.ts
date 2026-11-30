import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import ExportFilterFields from '@/components/export/ExportFilterFields.vue'
import type { ExportFilterItemInput, ExportFilterOption, ExportFilterSchema } from '@/types/export-filter'

const optionApi = vi.hoisted(() => ({ list: vi.fn() }))
vi.mock('@/api/export-filter', () => ({ exportFilterApi: { options: optionApi.list } }))

function deferred<T>() {
  let resolve!: (value: T) => void
  let reject!: (reason: unknown) => void
  const promise = new Promise<T>((done, fail) => {
    resolve = done
    reject = fail
  })
  return { promise, resolve, reject }
}

const textSchema: ExportFilterSchema[] = [
  {
    defCode: 'CURRENCY',
    fields: [
      { key: 'code', label: '编码', control: 'EXACT_TEXT', required: false },
      { key: 'name', label: '名称', control: 'FUZZY_TEXT', required: false }
    ]
  },
  { defCode: 'APPROVE_ROLE', fields: [] }
]

function values(): ExportFilterItemInput[] {
  return [{ defCode: 'CURRENCY', conditions: { code: 'USD' } }]
}

describe('ExportFilterFields', () => {
  beforeEach(() => {
    optionApi.list.mockReset()
  })

  it('keeps AI prefill editable and supports common fields', async () => {
    const wrapper = mount(ExportFilterFields, {
      props: { schema: textSchema, modelValue: values() }
    })

    const code = wrapper.get('[data-testid="filter-CURRENCY-code"]')
    expect((code.element as HTMLInputElement).value).toBe('USD')
    expect(wrapper.find('[data-testid="filter-CURRENCY-category"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="filter-APPROVE_ROLE-code"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="all-data-hint-CURRENCY"]').exists()).toBe(true)

    await wrapper.get('[data-testid="filter-CURRENCY-name"]').setValue('Dollar')
    const emitted = wrapper.emitted('update:modelValue')
    expect(emitted?.at(-1)?.[0]).toEqual([
      { defCode: 'CURRENCY', conditions: { code: 'USD', name: 'Dollar' } },
      { defCode: 'APPROVE_ROLE', conditions: {} }
    ])
  })

  it('renders single and multi select controls with unfiltered defaults', async () => {
    const schema: ExportFilterSchema[] = [
      {
        defCode: 'DOC_TYPE',
        fields: [{
          key: 'category', label: '单据分类', control: 'SINGLE_SELECT', required: false,
          options: [{ value: 'INVOICE', label: '发票' }, { value: 'ORDER', label: '订单' }]
        }]
      },
      {
        defCode: 'TAX_RATE',
        fields: [{
          key: 'taxType', label: '税种类型', control: 'MULTI_SELECT', required: false,
          options: [{ value: 'VAT', label: '增值税' }, { value: 'NONE', label: '免税' }]
        }]
      }
    ]
    const wrapper = mount(ExportFilterFields, {
      props: {
        schema,
        modelValue: [
          { defCode: 'DOC_TYPE', conditions: {} },
          { defCode: 'TAX_RATE', conditions: {} }
        ]
      }
    })

    const all = wrapper.get('[data-testid="filter-DOC_TYPE-category-all"]')
    expect(all.attributes('type')).toBe('radio')
    expect((all.element as HTMLInputElement).checked).toBe(true)
    const taxOptions = wrapper.findAll('[data-testid="filter-TAX_RATE-taxType-option"]')
    expect(taxOptions).toHaveLength(2)
    expect(taxOptions.every((option) => !(option.element as HTMLInputElement).checked)).toBe(true)

    await wrapper.get('[data-testid="filter-DOC_TYPE-category"][value="INVOICE"]').setValue(true)
    await wrapper.setProps({ modelValue: wrapper.emitted('update:modelValue')?.at(-1)?.[0] as ExportFilterItemInput[] })
    await wrapper.get('[data-testid="filter-TAX_RATE-taxType-option"][value="VAT"]').setValue(true)
    await wrapper.setProps({ modelValue: wrapper.emitted('update:modelValue')?.at(-1)?.[0] as ExportFilterItemInput[] })
    await wrapper.get('[data-testid="filter-TAX_RATE-taxType-option"][value="NONE"]').setValue(true)
    expect(wrapper.emitted('update:modelValue')?.at(-1)?.[0]).toEqual([
      { defCode: 'DOC_TYPE', conditions: { category: 'INVOICE' } },
      { defCode: 'TAX_RATE', conditions: { taxType: ['VAT', 'NONE'] } }
    ])
  })

  it('shows dynamic option loading error and retry without clearing selected values', async () => {
    const first = deferred<ExportFilterOption[]>()
    const retry = deferred<ExportFilterOption[]>()
    optionApi.list.mockReturnValueOnce(first.promise).mockReturnValueOnce(retry.promise)
    const schema: ExportFilterSchema[] = [{
      defCode: 'DOC_TYPE',
      fields: [{
        key: 'category', label: '单据分类', control: 'SINGLE_SELECT', required: false,
        optionProvider: 'dynamic:category'
      }]
    }]
    const wrapper = mount(ExportFilterFields, {
      props: { schema, modelValue: [{ defCode: 'DOC_TYPE', conditions: { category: 'INVOICE' } }] }
    })
    await wrapper.vm.$nextTick()

    expect(wrapper.find('[data-testid="options-loading-DOC_TYPE-category"]').exists()).toBe(true)
    first.reject(new Error('offline'))
    await flushPromises()
    expect(wrapper.find('[data-testid="options-error-DOC_TYPE-category"]').exists()).toBe(true)
    expect(wrapper.get('[data-testid="current-DOC_TYPE-category"]').text()).toContain('INVOICE')

    await wrapper.get('[data-testid="options-retry-DOC_TYPE-category"]').trigger('click')
    expect(wrapper.find('[data-testid="options-loading-DOC_TYPE-category"]').exists()).toBe(true)
    retry.resolve([{ value: 'INVOICE', label: '发票' }])
    await flushPromises()
    expect(wrapper.find('[data-testid="options-error-DOC_TYPE-category"]').exists()).toBe(false)
    expect((wrapper.get('[data-testid="filter-DOC_TYPE-category"][value="INVOICE"]').element as HTMLInputElement).checked).toBe(true)
    expect(optionApi.list).toHaveBeenCalledTimes(2)
  })

  it('ignores stale option responses after the provider changes', async () => {
    const oldRequest = deferred<ExportFilterOption[]>()
    const newRequest = deferred<ExportFilterOption[]>()
    optionApi.list.mockReturnValueOnce(oldRequest.promise).mockReturnValueOnce(newRequest.promise)
    const schema: ExportFilterSchema[] = [{
      defCode: 'DOC_TYPE',
      fields: [{
        key: 'category', label: '单据分类', control: 'SINGLE_SELECT', required: false,
        optionProvider: 'dynamic:old'
      }]
    }]
    const wrapper = mount(ExportFilterFields, {
      props: { schema, modelValue: [{ defCode: 'DOC_TYPE', conditions: {} }] }
    })
    await wrapper.vm.$nextTick()

    await wrapper.setProps({
      schema: [{
        defCode: 'DOC_TYPE',
        fields: [{ ...schema[0]!.fields[0]!, optionProvider: 'dynamic:new' }]
      }]
    })
    await wrapper.vm.$nextTick()
    expect(optionApi.list).toHaveBeenCalledTimes(2)

    newRequest.resolve([{ value: 'NEW', label: '新选项' }])
    await flushPromises()
    oldRequest.resolve([{ value: 'OLD', label: '旧选项' }])
    await flushPromises()
    expect(wrapper.find('[data-testid="filter-DOC_TYPE-category"][value="NEW"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="filter-DOC_TYPE-category"][value="OLD"]').exists()).toBe(false)
  })

  it('keeps illegal values visible and reports field level errors', async () => {
    const schema: ExportFilterSchema[] = [
      {
        defCode: 'CURRENCY',
        fields: [{ key: 'code', label: '编码', control: 'EXACT_TEXT', required: true }]
      },
      {
        defCode: 'DOC_TYPE',
        fields: [{
          key: 'category', label: '单据分类', control: 'SINGLE_SELECT', required: false,
          options: [{ value: 'INVOICE', label: '发票' }]
        }]
      }
    ]
    const wrapper = mount(ExportFilterFields, {
      props: {
        schema,
        modelValue: [
          { defCode: 'CURRENCY', conditions: { code: '' } },
          { defCode: 'DOC_TYPE', conditions: { category: 'UNKNOWN' } }
        ]
      }
    })

    const valid = (wrapper.vm as unknown as { validate: () => boolean }).validate()
    await wrapper.vm.$nextTick()
    expect(valid).toBe(false)
    expect(wrapper.get('[data-testid="field-error-CURRENCY-code"]').text()).toContain('编码')
    expect(wrapper.get('[data-testid="field-error-DOC_TYPE-category"]').text()).toContain('UNKNOWN')
    expect((wrapper.get('[data-testid="filter-CURRENCY-code"]').element as HTMLInputElement).value).toBe('')
    expect(wrapper.get('[data-testid="current-DOC_TYPE-category"]').text()).toContain('UNKNOWN')
  })
})
