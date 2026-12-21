import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import ExportFilterFields from '@/components/export/ExportFilterFields.vue'
import type { ExportFilterItemInput, ExportFilterOption, ExportFilterSchema, TaxUnitOption } from '@/types/export-filter'
import TaxUnitMultiSelect from '@/components/export/TaxUnitMultiSelect.vue'
import { ElSelect } from 'element-plus'
import { applyLocale } from '@/locales'

const optionApi = vi.hoisted(() => ({ list: vi.fn(), taxUnits: vi.fn() }))
vi.mock('@/api/export-filter', () => ({ exportFilterApi: { options: optionApi.list, taxUnits: optionApi.taxUnits } }))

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

const taxUnits: TaxUnitOption[] = [{
  taxCalcCommunityCode: 'TU0001',
  taxCalcCommunityName: 'Synthetic Tax Unit 0001',
  taxCalcCommunityNameAlias: '示例计税单元0001',
  territoryCode: 'CN',
  enableFlag: 'Y',
  effectiveDate: '2026-01-01',
  disableDate: ''
}, {
  taxCalcCommunityCode: 'TU0002',
  taxCalcCommunityName: 'Synthetic Tax Unit 0002',
  taxCalcCommunityNameAlias: '示例计税单元0002',
  territoryCode: 'HK',
  enableFlag: 'Y',
  effectiveDate: '2026-01-01',
  disableDate: ''
}]

const commonTaxUnitSchema: ExportFilterSchema[] = [
  {
    defCode: 'MERP_HTAX_SS_040',
    level: 'TAX_UNIT',
    fields: [{ key: 'taxCalcCommunityCode', label: '计税单元', control: 'MULTI_SELECT', required: false }]
  },
  {
    defCode: 'MERP_HTAX_SS_050',
    level: 'TAX_UNIT',
    fields: [{ key: 'taxCalcCommunityCode', label: '计税单元', control: 'MULTI_SELECT', required: false }]
  }
]

describe('ExportFilterFields', () => {
  beforeEach(() => {
    optionApi.list.mockReset()
    optionApi.taxUnits.mockReset()
    optionApi.taxUnits.mockResolvedValue([])
  })

  it('keeps AI prefill editable and supports common fields', async () => {
    const wrapper = mount(ExportFilterFields, {
      props: { schema: textSchema, modelValue: values() }
    })

    const code = wrapper.get('[data-testid="filter-CURRENCY-code"]')
    expect((code.element as HTMLInputElement).value).toBe('USD')
    expect(wrapper.find('[data-testid="filter-CURRENCY-category"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="filter-APPROVE_ROLE-code"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="all-data-hint-CURRENCY"]').exists()).toBe(false)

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

  it('loads one common tax unit catalog and shares deduplicated codes across configurations', async () => {
    optionApi.taxUnits.mockResolvedValue(taxUnits)
    const wrapper = mount(ExportFilterFields, {
      props: {
        schema: commonTaxUnitSchema,
        modelValue: [
          { defCode: 'MERP_HTAX_SS_040', conditions: { taxCalcCommunityCode: ['TU0001'] } },
          { defCode: 'MERP_HTAX_SS_050', conditions: {} }
        ]
      }
    })
    await flushPromises()

    expect(optionApi.taxUnits).toHaveBeenCalledTimes(1)
    expect(optionApi.list).not.toHaveBeenCalled()
    expect(wrapper.findAllComponents(TaxUnitMultiSelect)).toHaveLength(1)
    expect(wrapper.find('[data-testid="filter-group-__common__"]').exists()).toBe(true)
    const select = wrapper.findComponent(TaxUnitMultiSelect)
    const filter = select.findComponent(ElSelect).props('filterMethod') as (query: string) => void
    await filter('Synthetic Tax Unit 0002')
    await filter('示例计税单元0001')
    expect(optionApi.taxUnits).toHaveBeenCalledTimes(1)

    select.findComponent(ElSelect).vm.$emit('update:modelValue', ['TU0001', 'TU0002', 'TU0001'])
    await wrapper.vm.$nextTick()
    expect(wrapper.emitted('update:modelValue')?.at(-1)?.[0]).toEqual([
      { defCode: 'MERP_HTAX_SS_040', conditions: { taxCalcCommunityCode: ['TU0001', 'TU0002'] } },
      { defCode: 'MERP_HTAX_SS_050', conditions: { taxCalcCommunityCode: ['TU0001', 'TU0002'] } }
    ])
  })

  it('forwards the popper append target to the shared tax unit select', async () => {
    optionApi.taxUnits.mockResolvedValue(taxUnits)
    const wrapper = mount(ExportFilterFields, {
      props: {
        schema: commonTaxUnitSchema,
        modelValue: [
          { defCode: 'MERP_HTAX_SS_040', conditions: { taxCalcCommunityCode: ['TU0001'] } },
          { defCode: 'MERP_HTAX_SS_050', conditions: {} }
        ]
      }
    })
    await flushPromises()
    expect(wrapper.findComponent(TaxUnitMultiSelect).props('appendTo')).toBe('body')

    const popper = document.createElement('div')
    await wrapper.setProps({ appendTo: popper })
    expect(wrapper.findComponent(TaxUnitMultiSelect).props('appendTo')).toBe(popper)
  })

  it('validates a common tax unit selection against the single loaded catalog', async () => {
    optionApi.taxUnits.mockResolvedValue(taxUnits)
    const wrapper = mount(ExportFilterFields, {
      props: {
        schema: commonTaxUnitSchema,
        modelValue: [
          { defCode: 'MERP_HTAX_SS_040', conditions: { taxCalcCommunityCode: ['TU0001'] } },
          { defCode: 'MERP_HTAX_SS_050', conditions: { taxCalcCommunityCode: ['TU0001'] } }
        ]
      }
    })
    await flushPromises()

    const valid = (wrapper.vm as unknown as { validate: () => boolean }).validate()
    await wrapper.vm.$nextTick()

    expect(valid).toBe(true)
    expect(wrapper.find('[data-testid="field-error-__common__-taxCalcCommunityCode"]').exists()).toBe(false)
  })

  it('keeps tax unit loading failure retryable instead of showing an empty success', async () => {
    const first = deferred<TaxUnitOption[]>()
    const retry = deferred<TaxUnitOption[]>()
    optionApi.taxUnits.mockReturnValueOnce(first.promise).mockReturnValueOnce(retry.promise)
    const wrapper = mount(ExportFilterFields, {
      props: {
        schema: commonTaxUnitSchema,
        modelValue: [
          { defCode: 'MERP_HTAX_SS_040', conditions: { taxCalcCommunityCode: ['TU0001'] } },
          { defCode: 'MERP_HTAX_SS_050', conditions: {} }
        ]
      }
    })
    await wrapper.vm.$nextTick()
    first.reject(new Error('offline'))
    await flushPromises()

    expect(wrapper.find('[data-testid="options-error-__common__-taxCalcCommunityCode"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="options-empty-__common__-taxCalcCommunityCode"]').exists()).toBe(false)
    await wrapper.get('[data-testid="options-retry-__common__-taxCalcCommunityCode"]').trigger('click')
    retry.resolve(taxUnits)
    await flushPromises()

    expect(wrapper.find('[data-testid="options-error-__common__-taxCalcCommunityCode"]').exists()).toBe(false)
    expect(wrapper.findComponent(TaxUnitMultiSelect).props('modelValue')).toEqual(['TU0001'])
    expect(optionApi.taxUnits).toHaveBeenCalledTimes(2)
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

  it('schema 变更后移除失效字段错误并保留当前有效错误', async () => {
    const wrapper = mount(ExportFilterFields, {
      props: {
        schema: [
          { defCode: 'CURRENCY', fields: [{ key: 'code', label: '编码', control: 'EXACT_TEXT', required: true }] },
          { defCode: 'DOC_TYPE', fields: [{ key: 'category', label: '分类', control: 'EXACT_TEXT', required: true }] }
        ],
        modelValue: [
          { defCode: 'CURRENCY', conditions: {} },
          { defCode: 'DOC_TYPE', conditions: {} }
        ]
      }
    })
    const validate = (): boolean => (wrapper.vm as unknown as { validate: () => boolean }).validate()
    expect(validate()).toBe(false)
    await wrapper.vm.$nextTick()
    expect(wrapper.find('[data-testid="field-error-CURRENCY-code"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="field-error-DOC_TYPE-category"]').exists()).toBe(true)

    await wrapper.setProps({
      schema: [
        { defCode: 'DOC_TYPE', fields: [{ key: 'category', label: '分类', control: 'EXACT_TEXT', required: true }] }
      ]
    })
    await wrapper.vm.$nextTick()
    expect(validate()).toBe(false)
    await wrapper.vm.$nextTick()
    expect(wrapper.find('[data-testid="field-error-DOC_TYPE-category"]').exists()).toBe(true)

    await wrapper.setProps({ modelValue: [{ defCode: 'DOC_TYPE', conditions: { category: 'INVOICE' } }] })
    await wrapper.vm.$nextTick()
    expect(validate()).toBe(true)
  })

  it('选项加载连续失败时每次都产生安全诊断（不受同 key 去重影响）', async () => {
    const errorSpy = vi.spyOn(console, 'error').mockImplementation(() => undefined)
    try {
      const offline1 = new Error('offline-1')
      const offline2 = new Error('offline-2')
      optionApi.list
          .mockRejectedValueOnce(offline1)
          .mockRejectedValueOnce(offline2)
      const wrapper = mount(ExportFilterFields, {
        props: {
          schema: [{
            defCode: 'DOC_TYPE',
            fields: [{
              key: 'category', label: '单据分类', control: 'SINGLE_SELECT', required: false,
              optionProvider: 'dynamic:category'
            }]
          }],
          modelValue: [{ defCode: 'DOC_TYPE', conditions: {} }]
        }
      })
      await wrapper.vm.$nextTick()
      await flushPromises()
      expect(wrapper.find('[data-testid="options-error-DOC_TYPE-category"]').exists()).toBe(true)

      await wrapper.get('[data-testid="options-retry-DOC_TYPE-category"]').trigger('click')
      await flushPromises()
      expect(optionApi.list).toHaveBeenCalledTimes(2)

      const caughtCalls = errorSpy.mock.calls.filter((call) => call[0] === '[ui] caught error')
      const diagnostics = caughtCalls.map((call) => call[1] as Record<string, unknown>)
      expect(caughtCalls).toHaveLength(2)
      expect(diagnostics).toHaveLength(2)
      expect(diagnostics[0]?.message).toBe('offline-1')
      expect(diagnostics[1]?.message).toBe('offline-2')
      expect(caughtCalls.every((call) => call[1] !== offline1 && call[1] !== offline2
        && !(call[1] instanceof Error))).toBe(true)
      expect(caughtCalls.some((call) => call.includes(offline1) || call.includes(offline2))).toBe(false)
      for (const projection of diagnostics) {
        expect(projection.name).toBe('Error')
        expect(projection).not.toBeInstanceOf(Error)
        expect(typeof projection.message).toBe('string')
        expect(projection.message).not.toMatch(/file:\/\/|https?:\/\/|[A-Za-z]:[\\/]/)
        if (typeof projection.stack === 'string') {
          expect(projection.stack).not.toContain('file://')
          expect(projection.stack).not.toMatch(/[A-Za-z]:[\\/]/)
          expect(projection.stack).not.toMatch(/(^|\s)\/(?:[^/\s)]+\/)+/)
        }
      }
    } finally {
      errorSpy.mockRestore()
    }
  })

  /**
   * 公共分组（各配置共享的计税单元）只能有一个"字段名"：`legend` 是**分组标题**（通用条件），
   * 字段名只出现在 `<label for=控件>` 上。旧实现两者都渲染 `field.label`，界面上「计税单元」出现两次。
   */
  it('renders the common group legend as the group title and keeps exactly one field label', async () => {
    optionApi.taxUnits.mockResolvedValue(taxUnits)
    const wrapper = mount(ExportFilterFields, {
      props: { schema: commonTaxUnitSchema, modelValue: [] }
    })
    await flushPromises()

    const group = wrapper.get('[data-testid="filter-group-__common__"]')
    expect(group.get('legend').text()).toBe('通用条件')

    const label = group.get('label')
    expect(label.text()).toBe('计税单元')
    expect(group.findAll('legend, label').map(node => node.text()).filter(text => text === '计税单元'))
      .toHaveLength(1)

    // label 的 for 关联必须保留（点击标签可聚焦控件）
    const forId = label.attributes('for')
    expect(forId).toBe('export-filter-__common__-taxCalcCommunityCode')
    expect(group.find(`#${forId}`).exists()).toBe(true)
  })

  it('公共分组在仅 GLOBAL/COUNTRY、混合与空 schema 时始终显示', async () => {
    const onlyGlobal: ExportFilterSchema[] = [
      { defCode: 'GLOBAL_A', level: 'GLOBAL', fields: [] },
      { defCode: 'COUNTRY_B', level: 'COUNTRY', fields: [] }
    ]
    const globalWrapper = mount(ExportFilterFields, {
      props: {
        schema: onlyGlobal,
        modelValue: [{ defCode: 'GLOBAL_A', conditions: {} }, { defCode: 'COUNTRY_B', conditions: {} }]
      }
    })
    await flushPromises()
    expect(globalWrapper.find('[data-testid="filter-group-__common__"]').exists()).toBe(true)
    expect(globalWrapper.find('[data-testid="filter-__common__-taxCalcCommunityCode"]').exists()).toBe(true)
    expect(optionApi.taxUnits).toHaveBeenCalledTimes(1)
    globalWrapper.unmount()

    optionApi.taxUnits.mockClear()
    const emptyWrapper = mount(ExportFilterFields, {
      props: { schema: [], modelValue: [] }
    })
    await flushPromises()
    expect(emptyWrapper.find('[data-testid="filter-group-__common__"]').exists()).toBe(true)
    expect(emptyWrapper.find('[data-testid="filter-__common__-taxCalcCommunityCode"]').exists()).toBe(true)
    expect(optionApi.taxUnits).toHaveBeenCalledTimes(1)
    emptyWrapper.unmount()

    optionApi.taxUnits.mockClear()
    const mixedWrapper = mount(ExportFilterFields, {
      props: {
        schema: [
          { defCode: 'GLOBAL_A', level: 'GLOBAL', fields: [] },
          { defCode: 'TAX_A', level: 'TAX_UNIT', fields: [] },
          { defCode: 'COUNTRY_B', level: 'COUNTRY', fields: [] },
          { defCode: 'TAX_B', level: 'TAX_UNIT', fields: [] }
        ],
        modelValue: [
          { defCode: 'GLOBAL_A', conditions: {} },
          { defCode: 'TAX_A', conditions: {} },
          { defCode: 'COUNTRY_B', conditions: {} },
          { defCode: 'TAX_B', conditions: {} }
        ]
      }
    })
    await flushPromises()
    expect(mixedWrapper.find('[data-testid="filter-group-__common__"]').exists()).toBe(true)
    expect(optionApi.taxUnits).toHaveBeenCalledTimes(1)
    mixedWrapper.unmount()
  })

  it('空 schema 的公共字段标签随 en-US 使用既有 Tax unit 文案', async () => {
    applyLocale('en-US')
    const wrapper = mount(ExportFilterFields, {
      props: {schema: [], modelValue: []}
    })
    try {
      await flushPromises()

      expect(wrapper.get('label[for="export-filter-__common__-taxCalcCommunityCode"]').text())
        .toBe('Tax unit')
    } finally {
      wrapper.unmount()
      applyLocale('zh-CN')
    }
  })

  it('updateCommonTaxUnits 只写所有 TAX_UNIT 并剔除 GLOBAL/COUNTRY 公共字段，其他条件保留', async () => {
    const schema: ExportFilterSchema[] = [
      {
        defCode: 'GLOBAL_A',
        level: 'GLOBAL',
        fields: [{ key: 'gCode', label: '全局编码', control: 'EXACT_TEXT', required: false }]
      },
      {
        defCode: 'TAX_A',
        level: 'TAX_UNIT',
        fields: [{ key: 'tCode', label: '税码', control: 'EXACT_TEXT', required: false }]
      },
      {
        defCode: 'COUNTRY_B',
        level: 'COUNTRY',
        fields: [{ key: 'cCode', label: '国家编码', control: 'EXACT_TEXT', required: false }]
      },
      {
        defCode: 'TAX_B',
        level: 'TAX_UNIT',
        fields: []
      }
    ]
    const wrapper = mount(ExportFilterFields, {
      props: {
        schema,
        modelValue: [
          { defCode: 'GLOBAL_A', conditions: { gCode: 'G1', taxCalcCommunityCode: ['OLD'] } },
          { defCode: 'TAX_A', conditions: { tCode: 'T1', taxCalcCommunityCode: ['OLD_TAX'] } },
          { defCode: 'COUNTRY_B', conditions: { cCode: 'C1', taxCalcCommunityCode: ['OLD_C'] } },
          { defCode: 'TAX_B', conditions: {} }
        ]
      }
    })
    await flushPromises()

    expect(wrapper.find('[data-testid="filter-group-__common__"]').exists()).toBe(true)
    wrapper.findComponent(TaxUnitMultiSelect).findComponent(ElSelect).vm.$emit(
        'update:modelValue', ['TU0001', 'TU0002', 'TU0001']
    )
    await wrapper.vm.$nextTick()

    expect(wrapper.emitted('update:modelValue')?.at(-1)?.[0]).toEqual([
      { defCode: 'GLOBAL_A', conditions: { gCode: 'G1' } },
      { defCode: 'TAX_A', conditions: { tCode: 'T1', taxCalcCommunityCode: ['TU0001', 'TU0002'] } },
      { defCode: 'COUNTRY_B', conditions: { cCode: 'C1' } },
      { defCode: 'TAX_B', conditions: { taxCalcCommunityCode: ['TU0001', 'TU0002'] } }
    ])
  })

  it('仅 GLOBAL/COUNTRY 时公共卡可编辑但不向任何 item 写入公共值', async () => {
    const schema: ExportFilterSchema[] = [
      {
        defCode: 'GLOBAL_A',
        level: 'GLOBAL',
        fields: [{ key: 'gCode', label: '全局编码', control: 'EXACT_TEXT', required: false }]
      },
      {
        defCode: 'COUNTRY_B',
        level: 'COUNTRY',
        fields: [{ key: 'cCode', label: '国家编码', control: 'EXACT_TEXT', required: false }]
      }
    ]
    const wrapper = mount(ExportFilterFields, {
      props: {
        schema,
        modelValue: [
          { defCode: 'GLOBAL_A', conditions: { gCode: 'G1', taxCalcCommunityCode: ['OLD'] } },
          { defCode: 'COUNTRY_B', conditions: { cCode: 'C1' } }
        ]
      }
    })
    await flushPromises()

    const select = wrapper.findComponent(TaxUnitMultiSelect)
    expect(select.exists()).toBe(true)
    select.findComponent(ElSelect).vm.$emit('update:modelValue', ['TU0001'])
    await wrapper.vm.$nextTick()
    expect(wrapper.emitted('update:modelValue')?.at(-1)?.[0]).toEqual([
      { defCode: 'GLOBAL_A', conditions: { gCode: 'G1' } },
      { defCode: 'COUNTRY_B', conditions: { cCode: 'C1' } }
    ])
    expect(wrapper.findComponent(TaxUnitMultiSelect).props('modelValue')).toEqual(['TU0001'])

    wrapper.findComponent(TaxUnitMultiSelect).findComponent(ElSelect).vm.$emit('update:modelValue', ['TU0002'])
    await wrapper.vm.$nextTick()
    expect(wrapper.findComponent(TaxUnitMultiSelect).props('modelValue')).toEqual(['TU0002'])
    expect(wrapper.emitted('update:modelValue')?.at(-1)?.[0]).toEqual([
      { defCode: 'GLOBAL_A', conditions: { gCode: 'G1' } },
      { defCode: 'COUNTRY_B', conditions: { cCode: 'C1' } }
    ])
  })

  it('空 schema 无 TAX_UNIT 时当前实例本地保留公共选择且不写任何 item', async () => {
    const wrapper = mount(ExportFilterFields, {
      props: { schema: [], modelValue: [] }
    })
    await flushPromises()

    const select = wrapper.findComponent(TaxUnitMultiSelect)
    expect(select.exists()).toBe(true)
    select.findComponent(ElSelect).vm.$emit('update:modelValue', ['TU0001'])
    await wrapper.vm.$nextTick()

    expect(wrapper.findComponent(TaxUnitMultiSelect).props('modelValue')).toEqual(['TU0001'])
    expect(wrapper.emitted('update:modelValue')?.at(-1)?.[0]).toEqual([])
  })

  it('公共卡展示值从 TAX_UNIT 现有公共值恢复，忽略非目标层级旧值', async () => {
    const schema: ExportFilterSchema[] = [
      { defCode: 'GLOBAL_A', level: 'GLOBAL', fields: [] },
      {
        defCode: 'TAX_A',
        level: 'TAX_UNIT',
        fields: [{ key: 'taxCalcCommunityCode', label: '计税单元', control: 'MULTI_SELECT', required: false }]
      }
    ]
    const wrapper = mount(ExportFilterFields, {
      props: {
        schema,
        modelValue: [
          { defCode: 'GLOBAL_A', conditions: { taxCalcCommunityCode: ['OLD'] } },
          { defCode: 'TAX_A', conditions: { taxCalcCommunityCode: ['TU0002'] } }
        ]
      }
    })
    await flushPromises()
    expect(wrapper.findComponent(TaxUnitMultiSelect).props('modelValue')).toEqual(['TU0002'])
  })
})
