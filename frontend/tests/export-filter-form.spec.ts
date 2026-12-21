import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { nextTick } from 'vue'
import FormRenderer from '@/components/AiPanel/FormRenderer.vue'
import ExportFilterForm from '@/components/export/ExportFilterForm.vue'
import TaxUnitMultiSelect from '@/components/export/TaxUnitMultiSelect.vue'
import {
  createExportFilterFormPlan,
  exportFilterInitialValues,
  exportFilterItems
} from '@/utils/export-filter-form'
import type { ExportFilterSchema } from '@/types/export-filter'
import type { FormSpec } from '@/types/form-schema'
import { applyLocale } from '@/locales'

const efApi = vi.hoisted(() => ({ taxUnits: vi.fn(), options: vi.fn() }))
vi.mock('@/api/export-filter', () => ({ exportFilterApi: efApi }))

beforeEach(() => {
  efApi.taxUnits.mockReset()
  efApi.options.mockReset()
})

const labels = { commonTitle: '公共筛选' }
const commonField = { key: 'taxCalcCommunityCode', label: '计税单元', control: 'MULTI_SELECT' as const, required: false }

describe('export filter FormRenderer adapter', () => {
  it('expands one common tax unit filter into all owning configurations as unique codes', () => {
    const schema: ExportFilterSchema[] = [
      {
        defCode: 'MERP_HTAX_SS_040',
        defName: '税制配置',
        level: 'TAX_UNIT',
        fields: [
          { key: 'taxRegimeCode', label: '税制编码', control: 'EXACT_TEXT', required: false },
          commonField
        ]
      },
      {
        defCode: 'MERP_HTAX_SS_050',
        defName: '税种配置',
        level: 'TAX_UNIT',
        fields: [{ key: 'taxCategoryType', label: '税种类型', control: 'EXACT_TEXT', required: false }, commonField]
      },
      { defCode: 'UNSELECTED', level: 'TAX_UNIT', fields: [commonField] }
    ]
    const plan = createExportFilterFormPlan(schema, [
      { defCode: 'MERP_HTAX_SS_040', conditions: { taxCalcCommunityCode: ['TU0001'] } },
      { defCode: 'MERP_HTAX_SS_050', conditions: { taxCalcCommunityCode: ['TU0001'] } }
    ], labels)

    const items = exportFilterItems(plan, {
      common_tax_unit: ['TU0001', 'TU0002', 'TU0001'],
      def0_taxRegimeCode: 'R2'
    })

    expect(plan.form.fields.map((field) => field.key)).toEqual([
      'common_tax_unit', 'def0_taxRegimeCode', 'def1_taxCategoryType'
    ])
    expect(plan.form.fields[0]?.optionsFrom).toEqual({sourceId: 'tax-units'})
    expect(plan.form.fields.map((field) => field.key)).not.toContain('common_name')
    expect(items).toEqual([
      {
        defCode: 'MERP_HTAX_SS_040',
        conditions: { taxCalcCommunityCode: ['TU0001', 'TU0002'], taxRegimeCode: 'R2' }
      },
      { defCode: 'MERP_HTAX_SS_050', conditions: { taxCalcCommunityCode: ['TU0001', 'TU0002'] } }
    ])
  })

  it('treats blank controls as unused and omits values outside the fixed schema', () => {
    const schema: ExportFilterSchema[] = [{
      defCode: 'MERP_HTAX_SS_040',
      level: 'TAX_UNIT',
      fields: [
        { key: 'taxRegimeCode', label: '税制编码', control: 'EXACT_TEXT', required: false },
        {
          key: 'taxTypes', label: '税种', control: 'MULTI_SELECT', required: false,
          options: [{ value: 'VAT', label: '增值税' }]
        }
      ]
    }]
    const plan = createExportFilterFormPlan(schema, [{
      defCode: 'MERP_HTAX_SS_040',
      conditions: { taxRegimeCode: 'R1', taxTypes: ['VAT'], tenantId: '7' }
    }], labels)

    const items = exportFilterItems(plan, {
      def0_taxRegimeCode: '',
      def0_taxTypes: []
    })

    expect(items).toEqual([{ defCode: 'MERP_HTAX_SS_040', conditions: {} }])
  })

  it('共享渲染text-enum-radio-multi_select-tax-units-sections保留', async () => {
    const schema: ExportFilterSchema[] = [{
      defCode: 'DEF_A',
      defName: '配置 A',
      level: 'TAX_UNIT',
      fields: [
        {key: 'name', label: '名称', control: 'EXACT_TEXT', required: false},
        {
          key: 'status', label: '状态', control: 'SINGLE_SELECT', required: false,
          optionProvider: 'status-source'
        },
        {
          key: 'tags', label: '标签', control: 'MULTI_SELECT', required: false,
          options: [{value: 'T1', label: '标签一'}, {value: 'T2', label: '标签二'}]
        },
        commonField
      ]
    }]
    const plan = createExportFilterFormPlan(schema, [{
      defCode: 'DEF_A',
      conditions: {taxCalcCommunityCode: ['TU0001']}
    }], labels)

    expect('scenario' in plan.form).toBe(false)
    expect(plan.form.fields[0]).toMatchObject({
      key: 'common_tax_unit',
      type: 'multi_select',
      optionsFrom: {sourceId: 'tax-units'},
      sectionKey: '__common__',
      sectionTitle: '公共筛选'
    })
    expect(plan.form.fields.find((field) => field.key.endsWith('_name'))?.type).toBe('text')
    expect(plan.form.fields.find((field) => field.key.endsWith('_status'))).toMatchObject({
      type: 'enum',
      variant: 'radio'
    })
    expect(plan.form.fields.find((field) => field.key.endsWith('_tags'))?.type).toBe('multi_select')
    expect(plan.form.fields.filter((field) => field.sectionTitle).map((field) => field.sectionTitle))
      .toEqual(['公共筛选', '配置 A'])

    const loader = vi.fn(async (sourceId: string) => sourceId === 'tax-units'
      ? [{value: 'TU0001', label: '计税单元一'}]
      : [{value: 'ON', label: '启用'}, {value: 'OFF', label: '停用'}])
    const wrapper = mount(FormRenderer, {
      props: {
        schema: plan.form,
        submitting: false,
        error: null,
        initialValues: {def0_name: '名称', def0_tags: ['T1']},
        optionLoader: loader
      },
      global: {
        stubs: {
          TaxUnitMultiSelect: {
            name: 'TaxUnitMultiSelect',
            props: ['modelValue', 'options'],
            emits: ['update:modelValue'],
            template: '<div class="tax-unit-stub">{{ options.length }}:{{ modelValue.join(",") }}</div>'
          }
        }
      }
    })
    await flushPromises()

    expect(loader).toHaveBeenCalledWith('tax-units')
    expect(loader).toHaveBeenCalledWith('status-source')
    expect(wrapper.findAll('[data-testid="gf-section"]')).toHaveLength(2)
    expect((wrapper.get('input[type="text"]').element as HTMLInputElement).value).toBe('名称')
    expect(wrapper.find('fieldset input[type="radio"]').exists()).toBe(true)
    expect(wrapper.text()).toContain('标签一')

    wrapper.findComponent({name: 'TaxUnitMultiSelect'}).vm.$emit('update:modelValue', ['TU0001'])
    await wrapper.get('fieldset input[value="ON"]').setValue(true)
    expect(wrapper.get('.tax-unit-stub').text()).toBe('1:TU0001')

    await wrapper.get('[data-testid="gf-submit"]').trigger('click')
    const submitted = (wrapper.emitted('submit') ?? []).at(-1)?.[0] as Record<string, unknown>
    expect(submitted.common_tax_unit).toEqual(['TU0001'])
    expect(submitted.def0_status).toBe('ON')
    expect(wrapper.text()).not.toContain('的取值不在选项内')
    expect(wrapper.text()).not.toContain('的取值应在选项内')
  })

  it('does not send common tax units to configurations outside the tax unit level', () => {
    const plan = createExportFilterFormPlan([
      { defCode: 'MERP_HTAX_SS_010', level: 'GLOBAL', fields: [commonField] },
      { defCode: 'MERP_HTAX_SS_040', level: 'TAX_UNIT', fields: [commonField] }
    ], [
      { defCode: 'MERP_HTAX_SS_010', conditions: {} },
      { defCode: 'MERP_HTAX_SS_040', conditions: {} }
    ], labels)

    expect(exportFilterItems(plan, { common_tax_unit: ['0001', '0002'] })).toEqual([
      { defCode: 'MERP_HTAX_SS_010', conditions: {} },
      { defCode: 'MERP_HTAX_SS_040', conditions: { taxCalcCommunityCode: ['0001', '0002'] } }
    ])
  })

  it('仅 GLOBAL/COUNTRY 选中时公共卡仍显示，提交不写公共字段且保留其他条件', () => {
    const plan = createExportFilterFormPlan([
      {
        defCode: 'GLOBAL_A',
        level: 'GLOBAL',
        fields: [{ key: 'gCode', label: '全局编码', control: 'EXACT_TEXT', required: false }, commonField]
      },
      {
        defCode: 'COUNTRY_B',
        level: 'COUNTRY',
        fields: [{ key: 'cCode', label: '国家编码', control: 'EXACT_TEXT', required: false }, commonField]
      }
    ], [
      { defCode: 'GLOBAL_A', conditions: { gCode: 'G1', taxCalcCommunityCode: ['OLD'] } },
      { defCode: 'COUNTRY_B', conditions: { cCode: 'C1', taxCalcCommunityCode: ['OLD2'] } }
    ], labels)

    expect(plan.form.fields[0]).toMatchObject({
      key: 'common_tax_unit',
      type: 'multi_select',
      sectionKey: '__common__',
      sectionTitle: '公共筛选',
      optionsFrom: { sourceId: 'tax-units' }
    })
    expect(plan.commonTargets).toEqual([])
    expect(exportFilterItems(plan, {
      common_tax_unit: ['TU0001'],
      def0_gCode: 'G1',
      def1_cCode: 'C1'
    })).toEqual([
      { defCode: 'GLOBAL_A', conditions: { gCode: 'G1' } },
      { defCode: 'COUNTRY_B', conditions: { cCode: 'C1' } }
    ])
  })

  it('混合选择共享值只写所有 TAX_UNIT 并剔除 GLOBAL/COUNTRY 公共字段，其他条件保留', () => {
    const plan = createExportFilterFormPlan([
      {
        defCode: 'GLOBAL_A',
        level: 'GLOBAL',
        fields: [{ key: 'gCode', label: '全局编码', control: 'EXACT_TEXT', required: false }, commonField]
      },
      {
        defCode: 'TAX_A',
        level: 'TAX_UNIT',
        fields: [{ key: 'tCode', label: '税码', control: 'EXACT_TEXT', required: false }, commonField]
      },
      {
        defCode: 'COUNTRY_B',
        level: 'COUNTRY',
        fields: [{ key: 'cCode', label: '国家编码', control: 'EXACT_TEXT', required: false }, commonField]
      },
      {
        defCode: 'TAX_B',
        level: 'TAX_UNIT',
        fields: [commonField]
      }
    ], [
      { defCode: 'GLOBAL_A', conditions: { gCode: 'G1', taxCalcCommunityCode: ['OLD'] } },
      { defCode: 'TAX_A', conditions: { tCode: 'T1', taxCalcCommunityCode: ['OLD_TAX'] } },
      { defCode: 'COUNTRY_B', conditions: { cCode: 'C1', taxCalcCommunityCode: ['OLD_C'] } },
      { defCode: 'TAX_B', conditions: {} }
    ], labels)

    expect(plan.commonTargets).toEqual(['TAX_A', 'TAX_B'])
    expect(exportFilterItems(plan, {
      common_tax_unit: ['TU0001', 'TU0002', 'TU0001'],
      def0_gCode: 'G1',
      def1_tCode: 'T1',
      def2_cCode: 'C1'
    })).toEqual([
      { defCode: 'GLOBAL_A', conditions: { gCode: 'G1' } },
      { defCode: 'TAX_A', conditions: { tCode: 'T1', taxCalcCommunityCode: ['TU0001', 'TU0002'] } },
      { defCode: 'COUNTRY_B', conditions: { cCode: 'C1' } },
      { defCode: 'TAX_B', conditions: { taxCalcCommunityCode: ['TU0001', 'TU0002'] } }
    ])
  })

  it('空选择与空 schema 时公共卡仍使用固定计税单元字段显示且不写任何 item', () => {
    const plan = createExportFilterFormPlan([], [], labels)

    expect(plan.form.fields).toHaveLength(1)
    expect(plan.form.fields[0]).toMatchObject({
      key: 'common_tax_unit',
      label: '计税单元',
      type: 'multi_select',
      sectionKey: '__common__',
      sectionTitle: '公共筛选',
      optionsFrom: { sourceId: 'tax-units' }
    })
    expect(plan.commonTargets).toEqual([])
    expect(exportFilterItems(plan, { common_tax_unit: ['TU0001'] })).toEqual([])
  })

  it('空 schema 兜底在 en-US 下复用既有 Tax unit 文案', () => {
    applyLocale('en-US')
    try {
      const plan = createExportFilterFormPlan([], [], labels)

      expect(plan.form.fields).toHaveLength(1)
      expect(plan.form.fields[0]).toMatchObject({
        key: 'common_tax_unit',
        label: 'Tax unit',
        type: 'multi_select',
        sectionKey: '__common__',
        sectionTitle: '公共筛选',
        optionsFrom: {sourceId: 'tax-units'}
      })
    } finally {
      applyLocale('zh-CN')
    }
  })

  it('展示值从 TAX_UNIT 现有公共值恢复，提交写入全部 TAX_UNIT', () => {
    const schema: ExportFilterSchema[] = [
      {
        defCode: 'TAX_A',
        level: 'TAX_UNIT',
        fields: [commonField]
      },
      {
        defCode: 'TAX_B',
        level: 'TAX_UNIT',
        fields: [commonField]
      }
    ]
    const plan = createExportFilterFormPlan(schema, [
      { defCode: 'TAX_A', conditions: {} },
      { defCode: 'TAX_B', conditions: { taxCalcCommunityCode: ['TU0002'] } }
    ], labels)

    expect(exportFilterInitialValues(plan).common_tax_unit).toEqual(['TU0002'])
    expect(exportFilterItems(plan, { common_tax_unit: ['TU0002'] })).toEqual([
      { defCode: 'TAX_A', conditions: { taxCalcCommunityCode: ['TU0002'] } },
      { defCode: 'TAX_B', conditions: { taxCalcCommunityCode: ['TU0002'] } }
    ])
  })
})

describe('只读 options opt-in 与 provider 单飞（K3 契约）', () => {
  const taxSchema: ExportFilterSchema[] = [{
    defCode: 'MERP_HTAX_SS_040',
    defName: '税制配置',
    level: 'TAX_UNIT',
    fields: [
      { key: 'taxCalcCommunityCode', label: '计税单元', control: 'MULTI_SELECT', required: false }
    ]
  }]

  it('只读 optionsFrom 默认不加载，固定筛选显式 opt-in 才加载', async () => {
    const schema: FormSpec = {
      fields: [{
        key: 'tax', label: '计税单元', type: 'multi_select', required: false,
        optionsFrom: { sourceId: 'tax-units' }
      }]
    }
    const loader = vi.fn().mockResolvedValue([{ value: 'TU0001', label: 'TU0001 - 名称' }])
    const off = mount(FormRenderer, {
      props: {
        schema,
        submitting: false,
        error: null,
        readonly: true,
        initialValues: { tax: ['TU0001'] },
        optionLoader: loader
      }
    })
    await flushPromises()
    expect(loader).not.toHaveBeenCalled()
    off.unmount()

    const on = mount(FormRenderer, {
      props: {
        schema,
        submitting: false,
        error: null,
        readonly: true,
        readonlyOptions: true,
        initialValues: { tax: ['TU0001'] },
        optionLoader: loader
      }
    })
    await flushPromises()
    expect(loader).toHaveBeenCalledWith('tax-units')
    on.unmount()
  })

  it('固定筛选只读标签严格 code - name，缺名只显示编码', async () => {
    efApi.taxUnits.mockResolvedValue([{
      taxCalcCommunityCode: 'TU0001',
      taxCalcCommunityName: 'Synthetic Tax Unit 0001',
      taxCalcCommunityNameAlias: '示例计税单元0001',
      territoryCode: 'CN',
      enableFlag: 'Y',
      effectiveDate: '2026-01-01',
      disableDate: ''
    }, {
      taxCalcCommunityCode: 'TU0002',
      taxCalcCommunityName: '   ',
      taxCalcCommunityNameAlias: '空名',
      territoryCode: 'HK',
      enableFlag: 'Y',
      effectiveDate: '2026-01-01',
      disableDate: ''
    }])
    const wrapper = mount(ExportFilterForm, {
      props: {
        schema: taxSchema,
        readonly: true,
        modelValue: [{
          defCode: 'MERP_HTAX_SS_040',
          conditions: { taxCalcCommunityCode: ['TU0001', 'TU0002'] }
        }]
      }
    })
    await flushPromises()

    const options = wrapper.findComponent(TaxUnitMultiSelect).props('options') as Array<{ value: string, label: string }>
    expect(options.find((option) => option.value === 'TU0001')?.label).toBe('TU0001 - Synthetic Tax Unit 0001')
    expect(options.find((option) => option.value === 'TU0002')?.label).toBe('TU0002')
    for (const option of options) {
      expect(option.label).not.toContain('·')
      expect(option.label).not.toContain('示例计税单元0001')
      expect(option.label).not.toContain('CN')
    }
  })

  it('provider 在途共享 Promise，settle 后可重新请求', async () => {
    let resolveOptions!: (value: Array<{ value: string, label: string }>) => void
    const pending = new Promise<Array<{ value: string, label: string }>>((resolve) => {
      resolveOptions = resolve
    })
    efApi.options.mockReturnValue(pending)
    const schema: ExportFilterSchema[] = [{
      defCode: 'A',
      fields: [{ key: 'a', label: 'A', control: 'SINGLE_SELECT', required: false, optionProvider: 'shared' }]
    }, {
      defCode: 'B',
      fields: [{ key: 'b', label: 'B', control: 'SINGLE_SELECT', required: false, optionProvider: 'shared' }]
    }]
    const modelValue = [
      { defCode: 'A', conditions: {} },
      { defCode: 'B', conditions: {} }
    ]

    const first = mount(ExportFilterForm, { props: { schema, modelValue } })
    await nextTick()
    await nextTick()
    expect(efApi.options).toHaveBeenCalledTimes(1)

    const second = mount(ExportFilterForm, { props: { schema, modelValue } })
    await nextTick()
    await nextTick()
    expect(efApi.options).toHaveBeenCalledTimes(1)

    resolveOptions([{ value: 'ON', label: '启用' }])
    await flushPromises()
    expect(first.text()).toContain('启用')
    expect(second.text()).toContain('启用')
    first.unmount()
    second.unmount()

    const third = mount(ExportFilterForm, { props: { schema, modelValue } })
    await nextTick()
    await nextTick()
    expect(efApi.options).toHaveBeenCalledTimes(2)
    third.unmount()
  })

  it('选项失败/缺码只显示编码并保留诊断', async () => {
    efApi.taxUnits.mockRejectedValue(new Error('catalog down'))
    const failed = mount(ExportFilterForm, {
      props: {
        schema: taxSchema,
        modelValue: [{
          defCode: 'MERP_HTAX_SS_040',
          conditions: { taxCalcCommunityCode: ['TU0001'] }
        }]
      }
    })
    await flushPromises()
    expect(failed.find('[data-testid$="-options-failed"]').exists()).toBe(true)
    expect(failed.text()).toContain('TU0001')
    failed.unmount()

    efApi.taxUnits.mockResolvedValue([])
    const unknown = mount(ExportFilterForm, {
      props: {
        schema: taxSchema,
        modelValue: [{
          defCode: 'MERP_HTAX_SS_040',
          conditions: { taxCalcCommunityCode: ['TU9999'] }
        }]
      }
    })
    await flushPromises()
    expect(unknown.text()).toContain('TU9999')
    unknown.unmount()
  })
})

describe('K3 返修1：只读失败/缺码与失败后重新加载（逐单方法）', () => {
  const taxSchema: ExportFilterSchema[] = [{
    defCode: 'MERP_HTAX_SS_040',
    defName: '税制配置',
    level: 'TAX_UNIT',
    fields: [
      { key: 'taxCalcCommunityCode', label: '计税单元', control: 'MULTI_SELECT', required: false }
    ]
  }]

  it('只读失败/缺码只显示编码且不渲染可见诊断', async () => {
    efApi.taxUnits.mockRejectedValue(new Error('catalog down'))
    const failed = mount(ExportFilterForm, {
      props: {
        schema: taxSchema,
        readonly: true,
        modelValue: [{
          defCode: 'MERP_HTAX_SS_040',
          conditions: { taxCalcCommunityCode: ['TU0001'] }
        }]
      }
    })
    await flushPromises()
    const failedOptions = failed.findComponent(TaxUnitMultiSelect).props('options') as Array<{ value: string, label: string }>
    expect(failedOptions.find((option) => option.value === 'TU0001')?.label ?? failedOptions.find((option) => option.value === 'TU0001')?.value).toBe('TU0001')
    expect(failed.text()).toContain('TU0001')
    expect(failed.find('[data-testid$="-options-failed"]').exists()).toBe(false)
    failed.unmount()

    efApi.taxUnits.mockResolvedValue([])
    const unknown = mount(ExportFilterForm, {
      props: {
        schema: taxSchema,
        readonly: true,
        modelValue: [{
          defCode: 'MERP_HTAX_SS_040',
          conditions: { taxCalcCommunityCode: ['TU9999'] }
        }]
      }
    })
    await flushPromises()
    const unknownOptions = unknown.findComponent(TaxUnitMultiSelect).props('options') as Array<{ value: string, label: string }>
    expect(unknownOptions.find((option) => option.value === 'TU9999')?.label ?? unknownOptions.find((option) => option.value === 'TU9999')?.value).toBe('TU9999')
    expect(unknown.text()).toContain('TU9999')
    unknown.unmount()
  })

  it('失败后下一批重新加载（settle 删除、不长期缓存）', async () => {
    efApi.taxUnits
        .mockRejectedValueOnce(new Error('catalog down'))
        .mockResolvedValueOnce([{
          taxCalcCommunityCode: 'TU0001',
          taxCalcCommunityName: 'Synthetic Tax Unit 0001',
          taxCalcCommunityNameAlias: '示例计税单元0001',
          territoryCode: 'CN',
          enableFlag: 'Y',
          effectiveDate: '2026-01-01',
          disableDate: ''
        }])
    const props = {
      schema: taxSchema,
      readonly: true,
      modelValue: [{
        defCode: 'MERP_HTAX_SS_040',
        conditions: { taxCalcCommunityCode: ['TU0001'] }
      }]
    }
    const first = mount(ExportFilterForm, { props })
    await flushPromises()
    expect(efApi.taxUnits).toHaveBeenCalledTimes(1)
    first.unmount()

    const second = mount(ExportFilterForm, { props })
    await flushPromises()
    expect(efApi.taxUnits).toHaveBeenCalledTimes(2)
    const options = second.findComponent(TaxUnitMultiSelect).props('options') as Array<{ value: string, label: string }>
    expect(options.find((option) => option.value === 'TU0001')?.label).toBe('TU0001 - Synthetic Tax Unit 0001')
    second.unmount()
  })
})
