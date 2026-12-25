import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import ExportFilterLaunchDialog from '@/components/export/ExportFilterLaunchDialog.vue'
import FormRenderer from '@/components/AiPanel/FormRenderer.vue'
import ExportWizardView from '@/views/ExportWizardView.vue'
import ConditionForm from '@/components/wizard/ConditionForm.vue'
import type { ExportFilterItemInput, ExportFilterOption, ExportFilterSchema, ExportFilterSchemaResponse, TaxUnitOption } from '@/types/export-filter'
import TaxUnitMultiSelect from '@/components/export/TaxUnitMultiSelect.vue'
import ExportFilterFields from '@/components/export/ExportFilterFields.vue'
import { ElMessage, ElOption, ElSelect } from 'element-plus'
import { ApiError } from '@/api/http'
import { writeAiIdentity } from '@/utils/ai-identity'
import { isWizardDraftSaved, wizardDraftKey } from '@/utils/wizard-drafts'
import { useWorkspaceStore } from '@/stores/workspace'

const api = vi.hoisted(() => ({
  options: vi.fn(),
  taxUnits: vi.fn(),
  launch: vi.fn(),
  schema: vi.fn()
}))
const routeHolder = vi.hoisted(() => ({
  route: null as unknown as { query: { taskId: string } }
}))
const wizardApi = vi.hoisted(() => ({
  getTask: vi.fn(),
  getFiles: vi.fn(),
  listJobs: vi.fn(),
  getIssues: vi.fn(),
  createJob: vi.fn(),
  listDefinitions: vi.fn(),
  goToStep: vi.fn(),
  selectDefs: vi.fn(),
  setCondition: vi.fn()
}))
vi.mock('@/api/export-filter', () => ({
  exportFilterApi: { options: api.options, taxUnits: api.taxUnits, launch: api.launch, schema: api.schema }
}))
vi.mock('@/utils/log-caught-error', () => ({ logCaughtError: vi.fn() }))
vi.mock('@/api/tasks', () => ({ tasksApi: wizardApi }))
vi.mock('@/api/jobs', () => ({ jobsApi: wizardApi }))
vi.mock('@/api/definitions', () => ({ definitionsApi: wizardApi }))
vi.mock('vue-router', async (importOriginal) => {
  const { reactive } = await import('vue')
  if (routeHolder.route === null) {
    routeHolder.route = reactive({ query: { taskId: '7' } })
  }
  return {
    ...(await importOriginal<object>()) as object,
    useRoute: () => routeHolder.route,
    useRouter: () => ({ replace: vi.fn(), push: vi.fn() })
  }
})
vi.mock('element-plus', async (importOriginal) => ({
  ...(await importOriginal<object>()) as object,
  ElMessage: { error: vi.fn(), warning: vi.fn(), success: vi.fn(), info: vi.fn() }
}))
vi.mock('@/components/SpreadGrid.vue', async () => {
  const { defineComponent } = await import('vue')
  return { default: defineComponent({ name: 'SpreadGrid', template: '<div />' }) }
})
vi.mock('@/components/JobProgress.vue', async () => {
  const { defineComponent } = await import('vue')
  return { default: defineComponent({ name: 'JobProgress', template: '<div data-testid="job-progress" />' }) }
})
vi.mock('@/components/TaskWizard.vue', async () => {
  const { defineComponent } = await import('vue')
  return { default: defineComponent({ name: 'TaskWizard', template: '<div><slot /></div>' }) }
})

function deferred<T>() {
  let resolve!: (value: T) => void
  let reject!: (reason: unknown) => void
  const promise = new Promise<T>((done, fail) => {
    resolve = done
    reject = fail
  })
  return { promise, resolve, reject }
}

const schema: ExportFilterSchema[] = [{
  defCode: 'CURRENCY',
  fields: [
    { key: 'code', label: '编码', control: 'EXACT_TEXT', required: false },
    { key: 'category', label: '分类', control: 'SINGLE_SELECT', required: false, optionProvider: 'dynamic:category' }
  ]
}]

const htaxSchema: ExportFilterSchema[] = [{
  defCode: 'MERP_HTAX_SS_040',
  defName: '税制配置',
  level: 'TAX_UNIT',
  fields: [
    { key: 'taxRegimeCode', label: '税制编码', control: 'EXACT_TEXT', required: false },
    { key: 'taxRegimeName', label: '税制名称', control: 'FUZZY_TEXT', required: false },
    {
      key: 'taxSystemType', label: '税务体系类型', control: 'SINGLE_SELECT', required: false,
      options: [{ value: 'ITX', label: 'ITX' }, { value: 'WHT', label: 'WHT' }]
    },
    {
      key: 'enableFlag', label: '有效标识', control: 'SINGLE_SELECT', required: false,
      options: [{ value: 'Y', label: 'Y' }, { value: 'N', label: 'N' }]
    },
    { key: 'taxCalcCommunityCode', label: '计税单元', control: 'MULTI_SELECT', required: false }
  ]
}, {
  defCode: 'MERP_HTAX_SS_050',
  defName: '税种配置',
  level: 'TAX_UNIT',
  fields: [
    { key: 'taxCategoryCode', label: '税种编码', control: 'EXACT_TEXT', required: false },
    { key: 'taxCategoryName', label: '税种名称', control: 'FUZZY_TEXT', required: false },
    { key: 'taxCategoryType', label: '税种类型', control: 'EXACT_TEXT', required: false },
    {
      key: 'enableFlag', label: '有效标识', control: 'SINGLE_SELECT', required: false,
      options: [{ value: 'Y', label: 'Y' }, { value: 'N', label: 'N' }]
    },
    { key: 'taxCalcCommunityCode', label: '计税单元', control: 'MULTI_SELECT', required: false }
  ]
}]

const htaxValues: ExportFilterItemInput[] = [
  { defCode: 'MERP_HTAX_SS_040', conditions: { enableFlag: 'Y' } },
  {
    defCode: 'MERP_HTAX_SS_050',
    conditions: { taxCategoryType: 'VAT', enableFlag: 'Y', taxCalcCommunityCode: ['TU0001', 'TU0002'] }
  }
]

const commonTaxUnits: TaxUnitOption[] = [{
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

beforeEach(() => {
  api.options.mockReset()
  api.taxUnits.mockReset()
  api.taxUnits.mockResolvedValue([])
  api.launch.mockReset()
  api.schema.mockReset()
  HTMLDialogElement.prototype.showModal = vi.fn(function (this: HTMLDialogElement) {
    this.setAttribute('open', '')
  })
  HTMLDialogElement.prototype.close = vi.fn(function (this: HTMLDialogElement) {
    this.removeAttribute('open')
  })
})

describe('ExportFilterLaunchDialog', () => {
  it('shares one common tax unit card across tax unit configurations and unifies stored values on submit', async () => {
    api.taxUnits.mockResolvedValue(commonTaxUnits)
    const launchHandler = vi.fn().mockResolvedValue(undefined)
    const distinctOwnerValues: ExportFilterItemInput[] = [
      {
        defCode: 'MERP_HTAX_SS_040',
        conditions: { enableFlag: 'Y', taxCalcCommunityCode: ['TU0001'] }
      },
      {
        defCode: 'MERP_HTAX_SS_050',
        conditions: { taxCategoryType: 'VAT', enableFlag: 'Y', taxCalcCommunityCode: ['TU0002'] }
      }
    ]
    const wrapper = mount(ExportFilterLaunchDialog, {
      props: {
        inline: true,
        open: true,
        taskId: '9',
        schema: htaxSchema,
        currentValues: distinctOwnerValues,
        revision: '2',
        fingerprint: 'fp-h-distinct',
        launchHandler
      }
    })
    await flushPromises()

    expect(wrapper.findAll('[data-section-key="__common__"]')).toHaveLength(1)
    expect(wrapper.find('#gf-field-def0_taxCalcCommunityCode').exists()).toBe(false)
    expect(wrapper.find('#gf-field-def1_taxCalcCommunityCode').exists()).toBe(false)
    expect(wrapper.find('#gf-field-common_tax_unit').exists()).toBe(true)
    expect(wrapper.findAllComponents(TaxUnitMultiSelect).map((select) => select.props('modelValue'))).toEqual([
      ['TU0001']
    ])

    await wrapper.setProps({
      schema: htaxSchema.map((entry) => ({ ...entry, fields: entry.fields.map((field) => ({ ...field })) })),
      currentValues: distinctOwnerValues.map((item) => ({ ...item, conditions: { ...item.conditions } }))
    })
    await wrapper.vm.$nextTick()
    expect(wrapper.findAllComponents(TaxUnitMultiSelect).map((select) => select.props('modelValue'))).toEqual([
      ['TU0001']
    ])

    await wrapper.get('[data-testid="gf-submit"]').trigger('click')
    await flushPromises()
    expect(launchHandler).toHaveBeenCalledWith({
      taskId: '9',
      items: [
        {
          defCode: 'MERP_HTAX_SS_040',
          conditions: { enableFlag: 'Y', taxCalcCommunityCode: ['TU0001'] }
        },
        {
          defCode: 'MERP_HTAX_SS_050',
          conditions: { taxCategoryType: 'VAT', enableFlag: 'Y', taxCalcCommunityCode: ['TU0001'] }
        }
      ],
      revision: '2',
      fingerprint: 'fp-h-distinct'
    })
  })

  it('hydrates late arriving owner fields at the same revision without changing submit values', async () => {
    api.taxUnits.mockResolvedValue(commonTaxUnits)
    const launchHandler = vi.fn().mockResolvedValue(undefined)
    const restoredValues: ExportFilterItemInput[] = [
      {
        defCode: 'MERP_HTAX_SS_040',
        conditions: { enableFlag: 'Y', taxCalcCommunityCode: ['TU0001'] }
      },
      {
        defCode: 'MERP_HTAX_SS_050',
        conditions: { taxCategoryType: 'VAT', enableFlag: 'Y', taxCalcCommunityCode: ['TU0002'] }
      }
    ]
    const wrapper = mount(ExportFilterLaunchDialog, {
      props: {
        inline: true,
        open: true,
        taskId: '9',
        schema: htaxSchema.map((entry) => entry.defCode === 'MERP_HTAX_SS_050'
          ? { ...entry, fields: entry.fields.slice(0, 2) }
          : entry),
        currentValues: restoredValues,
        revision: '2',
        fingerprint: 'fp-h-distinct',
        launchHandler
      }
    })
    await flushPromises()

    await wrapper.setProps({ schema: htaxSchema })
    await wrapper.vm.$nextTick()
    expect((wrapper.get('#gf-field-def1_taxCategoryType').element as HTMLInputElement).value).toBe('VAT')
    expect(wrapper.get('#gf-field-def1_enableFlag input[value="Y"]').element).toHaveProperty('checked', true)
    expect(wrapper.findAllComponents(TaxUnitMultiSelect).map((select) => select.props('modelValue'))).toEqual([
      ['TU0001']
    ])

    await wrapper.get('[data-testid="gf-submit"]').trigger('click')
    await flushPromises()
    expect(launchHandler).toHaveBeenCalledWith({
      taskId: '9',
      items: [
        {
          defCode: 'MERP_HTAX_SS_040',
          conditions: { enableFlag: 'Y', taxCalcCommunityCode: ['TU0001'] }
        },
        {
          defCode: 'MERP_HTAX_SS_050',
          conditions: { taxCategoryType: 'VAT', enableFlag: 'Y', taxCalcCommunityCode: ['TU0001'] }
        }
      ],
      revision: '2',
      fingerprint: 'fp-h-distinct'
    })
  })

  it('restores shared H tax values through a same revision refresh and submits them to all TAX_UNIT items', async () => {
    api.taxUnits.mockResolvedValue(commonTaxUnits)
    const launchHandler = vi.fn().mockResolvedValue(undefined)
    const wrapper = mount(ExportFilterLaunchDialog, {
      props: {
        inline: true,
        open: true,
        taskId: '9',
        schema: htaxSchema,
        currentValues: htaxValues,
        revision: '2',
        fingerprint: 'fp-h',
        launchHandler
      }
    })
    await flushPromises()

    expect(wrapper.findAll('[data-section-key="__common__"]')).toHaveLength(1)
    expect(wrapper.findComponent(TaxUnitMultiSelect).props('modelValue')).toEqual(['TU0001', 'TU0002'])
    expect((wrapper.get('#gf-field-def1_taxCategoryType').element as HTMLInputElement).value).toBe('VAT')
    expect(wrapper.get('#gf-field-def1_enableFlag input[value="Y"]').element).toHaveProperty('checked', true)

    await wrapper.setProps({
      schema: htaxSchema.map((entry) => ({ ...entry, fields: entry.fields.map((field) => ({ ...field })) })),
      currentValues: htaxValues.map((item) => ({ ...item, conditions: { ...item.conditions } }))
    })
    await wrapper.vm.$nextTick()
    expect(wrapper.findComponent(TaxUnitMultiSelect).props('modelValue')).toEqual(['TU0001', 'TU0002'])
    expect((wrapper.get('#gf-field-def1_taxCategoryType').element as HTMLInputElement).value).toBe('VAT')
    expect(wrapper.get('#gf-field-def1_enableFlag input[value="Y"]').element).toHaveProperty('checked', true)

    await wrapper.get('[data-testid="gf-submit"]').trigger('click')
    await flushPromises()
    expect(launchHandler).toHaveBeenCalledWith({
      taskId: '9',
      items: [
        {
          defCode: 'MERP_HTAX_SS_040',
          conditions: { enableFlag: 'Y', taxCalcCommunityCode: ['TU0001', 'TU0002'] }
        },
        {
          defCode: 'MERP_HTAX_SS_050',
          conditions: { taxCategoryType: 'VAT', enableFlag: 'Y', taxCalcCommunityCode: ['TU0001', 'TU0002'] }
        }
      ],
      revision: '2',
      fingerprint: 'fp-h'
    })
  })

  it('uses the flat FormRenderer and its actions for the AI inline card', async () => {
    const wrapper = mount(ExportFilterLaunchDialog, {
      props: {
        inline: true,
        open: true,
        taskId: '7',
        schema,
        currentValues: [{ defCode: 'CURRENCY', conditions: {} }],
        revision: '3',
        fingerprint: 'fp-pending'
      }
    })
    await wrapper.vm.$nextTick()

    expect(wrapper.findComponent(FormRenderer).exists()).toBe(true)
    expect(wrapper.find('[data-testid="gf-submit"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="gf-cancel"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="export-filter-submit"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="export-filter-cancel"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="export-filter-fields"]').exists()).toBe(false)
    expect(wrapper.find('fieldset[data-testid^="filter-group-"]').exists()).toBe(false)
  })

  it('keeps the card without an obsolete common name filter when a configuration has no fields', async () => {
    const wrapper = mount(ExportFilterLaunchDialog, {
      props: {
        inline: true,
        open: true,
        taskId: '7',
        schema: [{ defCode: 'APPROVE_ROLE', defName: '审批角色', fields: [] }],
        currentValues: [{ defCode: 'APPROVE_ROLE', conditions: {} }],
        revision: '3',
        fingerprint: 'fp-pending'
      }
    })
    await wrapper.vm.$nextTick()

    expect(wrapper.find('[data-testid="export-filter-inline"]').exists()).toBe(true)
    expect(wrapper.find('#gf-field-common_name').exists()).toBe(false)
    expect(wrapper.findAll('[data-section-key="__common__"]')).toHaveLength(1)
    expect(wrapper.find('#gf-field-common_tax_unit').exists()).toBe(true)
    expect(wrapper.find('[data-section-key="APPROVE_ROLE"]').exists()).toBe(false)
  })

  it('does not render configurations absent from the selected current values', async () => {
    const wrapper = mount(ExportFilterLaunchDialog, {
      props: {
        inline: true,
        open: true,
        taskId: '7',
        schema: [
          { defCode: 'CURRENCY', defName: '货币字典', fields: [{ key: 'code', label: '编码', control: 'EXACT_TEXT', required: false }] },
          { defCode: 'DOC_TYPE', defName: '单据类型', fields: [{ key: 'code', label: '编码', control: 'EXACT_TEXT', required: false }] }
        ],
        currentValues: [{ defCode: 'CURRENCY', conditions: {} }],
        revision: '3',
        fingerprint: 'fp-pending'
      }
    })
    await wrapper.vm.$nextTick()

    expect(wrapper.find('[data-section-key="CURRENCY"]').exists()).toBe(true)
    expect(wrapper.find('[data-section-key="DOC_TYPE"]').exists()).toBe(false)
    expect(wrapper.find('#gf-field-def1_code').exists()).toBe(false)
  })

  it('renders the fixed filter controls under each section instead of only the section title', async () => {
    const wrapper = mount(ExportFilterLaunchDialog, {
      props: {
        inline: true,
        open: true,
        taskId: '7',
        schema: [{
          defCode: 'CURRENCY',
          defName: '货币字典',
          fields: [
            { key: 'code', label: '编码', control: 'EXACT_TEXT', required: false },
            { key: 'name', label: '名称', control: 'FUZZY_TEXT', required: false }
          ]
        }],
        currentValues: [{ defCode: 'CURRENCY', conditions: {} }],
        revision: '3',
        fingerprint: 'fp-pending'
      }
    })
    await wrapper.vm.$nextTick()

    const code = wrapper.get('#gf-field-def0_code')
    const name = wrapper.get('#gf-field-def0_name')
    expect(code.element.closest('template')).toBeNull()
    expect(name.element.closest('template')).toBeNull()
    expect(wrapper.find('#gf-field-common_tax_unit').exists()).toBe(true)
    expect(wrapper.findAll('input[type="text"]')).toHaveLength(3)
  })

  it('keeps text radio and checkbox controls through the FormRenderer adapter', async () => {
    const wrapper = mount(ExportFilterLaunchDialog, {
      props: {
        inline: true,
        open: true,
        taskId: '7',
        schema: [{
          defCode: 'CURRENCY',
          defName: '货币字典',
          fields: [
            { key: 'code', label: '编码', control: 'EXACT_TEXT', required: false },
            { key: 'name', label: '名称', control: 'FUZZY_TEXT', required: false },
            {
              key: 'category', label: '分类', control: 'SINGLE_SELECT', required: false,
              options: [{ value: 'INVOICE', label: '发票' }]
            },
            {
              key: 'taxTypes', label: '税种', control: 'MULTI_SELECT', required: false,
              options: [{ value: 'VAT', label: '增值税' }, { value: 'SERVICE', label: '服务税' }]
            }
          ]
        }],
        currentValues: [{ defCode: 'CURRENCY', conditions: {} }],
        revision: '3',
        fingerprint: 'fp-pending'
      }
    })
    await wrapper.vm.$nextTick()

    expect(wrapper.find('#gf-field-common_name').exists()).toBe(false)
    expect(wrapper.find('#gf-field-def0_name').attributes('type')).toBe('text')
    expect(wrapper.find('#gf-field-def0_code').attributes('type')).toBe('text')
    expect(wrapper.findAll('#gf-field-def0_category input[type="radio"]')).toHaveLength(2)
    expect(wrapper.findAll('#gf-field-def0_taxTypes input[type="checkbox"]')).toHaveLength(2)
  })

  it('loads the full tax unit catalog once and submits only unique codes from the inline card', async () => {
    const units: TaxUnitOption[] = [{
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
    const catalog = deferred<TaxUnitOption[]>()
    api.taxUnits.mockReturnValue(catalog.promise)
    const launchHandler = vi.fn().mockResolvedValue(undefined)
    const wrapper = mount(ExportFilterLaunchDialog, {
      props: {
        inline: true,
        open: true,
        taskId: '7',
        schema: [{
          defCode: 'MERP_HTAX_SS_040',
          defName: '税制配置',
          level: 'TAX_UNIT',
          fields: [{ key: 'taxCalcCommunityCode', label: '计税单元', control: 'MULTI_SELECT', required: false }]
        }],
        currentValues: [{
          defCode: 'MERP_HTAX_SS_040',
          conditions: { taxCalcCommunityCode: ['TU0001'] }
        }],
        revision: '3',
        fingerprint: 'fp-pending',
        launchHandler
      }
    })
    await wrapper.vm.$nextTick()
    const select = wrapper.findComponent(TaxUnitMultiSelect)
    expect(select.findAllComponents(ElOption).map((option) => option.props('value'))).toContain('TU0001')
    expect(select.findAll('.el-select__tags-text').map((tag) => tag.text()).join(' ')).toContain('TU0001')
    catalog.resolve(units)
    await flushPromises()

    expect(api.taxUnits).toHaveBeenCalledTimes(1)
    expect(api.options).not.toHaveBeenCalled()
    expect(select.exists()).toBe(true)
    expect(select.props('options')).toEqual([{
      value: 'TU0001', label: 'TU0001 - Synthetic Tax Unit 0001'
    }, {
      value: 'TU0002', label: 'TU0002 - Synthetic Tax Unit 0002'
    }])
    select.findComponent(ElSelect).vm.$emit('update:modelValue', ['TU0001', 'TU0002', 'TU0001'])
    await wrapper.vm.$nextTick()
    await wrapper.get('[data-testid="gf-submit"]').trigger('click')
    await flushPromises()

    expect(api.taxUnits).toHaveBeenCalledTimes(1)
    expect(launchHandler).toHaveBeenCalledWith({
      taskId: '7',
      items: [{
        defCode: 'MERP_HTAX_SS_040',
        conditions: { taxCalcCommunityCode: ['TU0001', 'TU0002'] }
      }],
      revision: '3',
      fingerprint: 'fp-pending'
    })
  })

  it('keeps restored multi selections visible in the standalone dialog when the catalog fails', async () => {
    api.taxUnits.mockRejectedValue(new Error('offline'))
    const wrapper = mount(ExportFilterLaunchDialog, {
      props: {
        inline: false,
        open: true,
        taskId: '7',
        schema: [{
          defCode: 'MERP_HTAX_SS_050',
          defName: '税种配置',
          level: 'TAX_UNIT',
          fields: [{ key: 'taxCalcCommunityCode', label: '计税单元', control: 'MULTI_SELECT', required: false }]
        }],
        currentValues: [{
          defCode: 'MERP_HTAX_SS_050',
          conditions: { taxCalcCommunityCode: ['TU0001', 'TU0002'] }
        }],
        revision: '3',
        fingerprint: 'fp-pending'
      }
    })
    await flushPromises()

    const select = wrapper.findComponent(TaxUnitMultiSelect)
    expect(select.props('modelValue')).toEqual(['TU0001', 'TU0002'])
    expect(select.findAllComponents(ElOption).map((option) => option.props('value')))
      .toEqual(expect.arrayContaining(['TU0001', 'TU0002']))
    const selected = select.findAll('.el-select__tags-text').map((tag) => tag.text()).join(' ')
    expect(selected).toContain('TU0001')
    expect(selected).toContain('+ 1')
    expect(api.taxUnits).toHaveBeenCalledTimes(1)
    expect(wrapper.emitted('submit')).toBeUndefined()
  })

  it('完全不编辑公共卡直接提交：currentInput 移除 GLOBAL/COUNTRY 公共字段并保留其他条件与 TAX_UNIT 值', async () => {
    const mixedSchema: ExportFilterSchema[] = [
      {
        defCode: 'GLOBAL_A',
        level: 'GLOBAL',
        fields: [
          { key: 'code', label: '编码', control: 'EXACT_TEXT', required: false },
          { key: 'taxCalcCommunityCode', label: '计税单元', control: 'MULTI_SELECT', required: false }
        ]
      },
      {
        defCode: 'TAX_A',
        level: 'TAX_UNIT',
        fields: [{ key: 'taxCalcCommunityCode', label: '计税单元', control: 'MULTI_SELECT', required: false }]
      },
      {
        defCode: 'COUNTRY_B',
        level: 'COUNTRY',
        fields: [
          { key: 'countryCode', label: '国家编码', control: 'EXACT_TEXT', required: false },
          { key: 'taxCalcCommunityCode', label: '计税单元', control: 'MULTI_SELECT', required: false }
        ]
      }
    ]
    const launchHandler = vi.fn().mockResolvedValue(undefined)
    api.taxUnits.mockResolvedValue(commonTaxUnits)
    const wrapper = mount(ExportFilterLaunchDialog, {
      attachTo: document.body,
      props: {
        open: true,
        taskId: '9',
        schema: mixedSchema,
        currentValues: [
          { defCode: 'GLOBAL_A', conditions: { code: 'G1', taxCalcCommunityCode: ['OLD_G'] } },
          { defCode: 'TAX_A', conditions: { taxCalcCommunityCode: ['TU0001'] } },
          { defCode: 'COUNTRY_B', conditions: { countryCode: 'CN', taxCalcCommunityCode: ['OLD_C'] } }
        ],
        revision: '2',
        fingerprint: 'fp-mixed',
        launchHandler
      }
    })
    try {
      await flushPromises()
      expect(wrapper.find('[data-testid="filter-group-__common__"]').exists()).toBe(true)
      await wrapper.get('form').trigger('submit')
      await flushPromises()

      expect(launchHandler).toHaveBeenCalledWith({
        taskId: '9',
        items: [
          { defCode: 'GLOBAL_A', conditions: { code: 'G1' } },
          { defCode: 'TAX_A', conditions: { taxCalcCommunityCode: ['TU0001'] } },
          { defCode: 'COUNTRY_B', conditions: { countryCode: 'CN' } }
        ],
        revision: '2',
        fingerprint: 'fp-mixed'
      })
    } finally {
      wrapper.unmount()
    }
  })

  it('仅 GLOBAL/COUNTRY 完全不编辑公共卡直接提交：不写公共字段且保留其他条件', async () => {
    const onlyNonTaxSchema: ExportFilterSchema[] = [
      {
        defCode: 'GLOBAL_A',
        level: 'GLOBAL',
        fields: [
          { key: 'code', label: '编码', control: 'EXACT_TEXT', required: false },
          { key: 'taxCalcCommunityCode', label: '计税单元', control: 'MULTI_SELECT', required: false }
        ]
      },
      {
        defCode: 'COUNTRY_B',
        level: 'COUNTRY',
        fields: [
          { key: 'countryCode', label: '国家编码', control: 'EXACT_TEXT', required: false },
          { key: 'taxCalcCommunityCode', label: '计税单元', control: 'MULTI_SELECT', required: false }
        ]
      }
    ]
    const launchHandler = vi.fn().mockResolvedValue(undefined)
    api.taxUnits.mockResolvedValue(commonTaxUnits)
    const wrapper = mount(ExportFilterLaunchDialog, {
      attachTo: document.body,
      props: {
        open: true,
        taskId: '9',
        schema: onlyNonTaxSchema,
        currentValues: [
          { defCode: 'GLOBAL_A', conditions: { code: 'G1', taxCalcCommunityCode: ['OLD_G'] } },
          { defCode: 'COUNTRY_B', conditions: { countryCode: 'CN', taxCalcCommunityCode: ['OLD_C'] } }
        ],
        revision: '2',
        fingerprint: 'fp-other',
        launchHandler
      }
    })
    try {
      await flushPromises()
      await wrapper.get('form').trigger('submit')
      await flushPromises()

      expect(launchHandler).toHaveBeenCalledWith({
        taskId: '9',
        items: [
          { defCode: 'GLOBAL_A', conditions: { code: 'G1' } },
          { defCode: 'COUNTRY_B', conditions: { countryCode: 'CN' } }
        ],
        revision: '2',
        fingerprint: 'fp-other'
      })
    } finally {
      wrapper.unmount()
    }
  })

  it('多个 TAX_UNIT 不同旧值未编辑直接提交：共享展示值统一写入全部 TAX_UNIT，其他条件保留', async () => {
    const sharedSchema: ExportFilterSchema[] = [
      {
        defCode: 'GLOBAL_A',
        level: 'GLOBAL',
        fields: [
          { key: 'gCode', label: '全局编码', control: 'EXACT_TEXT', required: false },
          { key: 'taxCalcCommunityCode', label: '计税单元', control: 'MULTI_SELECT', required: false }
        ]
      },
      {
        defCode: 'TAX_A',
        level: 'TAX_UNIT',
        fields: [
          { key: 'taxCategoryType', label: '税种类型', control: 'EXACT_TEXT', required: false },
          { key: 'taxCalcCommunityCode', label: '计税单元', control: 'MULTI_SELECT', required: false }
        ]
      },
      {
        defCode: 'TAX_B',
        level: 'TAX_UNIT',
        fields: [
          { key: 'taxRegimeCode', label: '税制编码', control: 'EXACT_TEXT', required: false },
          { key: 'taxCalcCommunityCode', label: '计税单元', control: 'MULTI_SELECT', required: false }
        ]
      },
      {
        defCode: 'COUNTRY_B',
        level: 'COUNTRY',
        fields: [
          { key: 'countryCode', label: '国家编码', control: 'EXACT_TEXT', required: false },
          { key: 'taxCalcCommunityCode', label: '计税单元', control: 'MULTI_SELECT', required: false }
        ]
      }
    ]
    const launchHandler = vi.fn().mockResolvedValue(undefined)
    api.taxUnits.mockResolvedValue(commonTaxUnits)
    const wrapper = mount(ExportFilterLaunchDialog, {
      attachTo: document.body,
      props: {
        open: true,
        taskId: '9',
        schema: sharedSchema,
        currentValues: [
          { defCode: 'GLOBAL_A', conditions: { gCode: 'G1', taxCalcCommunityCode: ['OLD_G'] } },
          { defCode: 'TAX_A', conditions: { taxCategoryType: 'VAT', taxCalcCommunityCode: ['TU0001'] } },
          { defCode: 'TAX_B', conditions: { taxRegimeCode: 'R1', taxCalcCommunityCode: ['TU0002'] } },
          { defCode: 'COUNTRY_B', conditions: { countryCode: 'CN', taxCalcCommunityCode: ['OLD_C'] } }
        ],
        revision: '2',
        fingerprint: 'fp-shared',
        launchHandler
      }
    })
    try {
      await flushPromises()
      expect(wrapper.findComponent(TaxUnitMultiSelect).props('modelValue')).toEqual(['TU0001'])
      await wrapper.get('form').trigger('submit')
      await flushPromises()

      expect(launchHandler).toHaveBeenCalledWith({
        taskId: '9',
        items: [
          { defCode: 'GLOBAL_A', conditions: { gCode: 'G1' } },
          {
            defCode: 'TAX_A',
            conditions: { taxCategoryType: 'VAT', taxCalcCommunityCode: ['TU0001'] }
          },
          {
            defCode: 'TAX_B',
            conditions: { taxRegimeCode: 'R1', taxCalcCommunityCode: ['TU0001'] }
          },
          { defCode: 'COUNTRY_B', conditions: { countryCode: 'CN' } }
        ],
        revision: '2',
        fingerprint: 'fp-shared'
      })
    } finally {
      wrapper.unmount()
    }
  })

  it('刷新恢复后直接提交：currentInput 移除 GLOBAL/COUNTRY 公共字段并保留其他条件', async () => {
    const restoredSchema: ExportFilterSchema[] = [
      {
        defCode: 'GLOBAL_A',
        level: 'GLOBAL',
        fields: [
          { key: 'code', label: '编码', control: 'EXACT_TEXT', required: false },
          { key: 'taxCalcCommunityCode', label: '计税单元', control: 'MULTI_SELECT', required: false }
        ]
      },
      {
        defCode: 'TAX_A',
        level: 'TAX_UNIT',
        fields: [{ key: 'taxCalcCommunityCode', label: '计税单元', control: 'MULTI_SELECT', required: false }]
      },
      {
        defCode: 'COUNTRY_B',
        level: 'COUNTRY',
        fields: [
          { key: 'countryCode', label: '国家编码', control: 'EXACT_TEXT', required: false },
          { key: 'taxCalcCommunityCode', label: '计税单元', control: 'MULTI_SELECT', required: false }
        ]
      }
    ]
    const restoredValues: ExportFilterItemInput[] = [
      { defCode: 'GLOBAL_A', conditions: { code: 'G1', taxCalcCommunityCode: ['RESTORED_G'] } },
      { defCode: 'TAX_A', conditions: { taxCalcCommunityCode: ['TU0002'] } },
      { defCode: 'COUNTRY_B', conditions: { countryCode: 'CN', taxCalcCommunityCode: ['RESTORED_C'] } }
    ]
    api.schema.mockResolvedValue({
      schema: restoredSchema,
      currentValues: restoredValues.map((item) => ({ ...item, conditions: { ...item.conditions } })),
      revision: '5',
      fingerprint: 'fp-restore'
    })
    const launchHandler = vi.fn().mockResolvedValue(undefined)
    api.taxUnits.mockResolvedValue(commonTaxUnits)
    const wrapper = mount(ExportFilterLaunchDialog, {
      attachTo: document.body,
      props: {
        open: true,
        taskId: '9',
        restoreDraft: { values: restoredValues, revision: '5', fingerprint: 'fp-restore' },
        launchHandler
      }
    })
    try {
      await flushPromises()
      await wrapper.get('form').trigger('submit')
      await flushPromises()

      expect(api.schema).toHaveBeenCalledWith('9')
      expect(launchHandler).toHaveBeenCalledWith({
        taskId: '9',
        items: [
          { defCode: 'GLOBAL_A', conditions: { code: 'G1' } },
          { defCode: 'TAX_A', conditions: { taxCalcCommunityCode: ['TU0002'] } },
          { defCode: 'COUNTRY_B', conditions: { countryCode: 'CN' } }
        ],
        revision: '5',
        fingerprint: 'fp-restore'
      })
    } finally {
      wrapper.unmount()
    }
  })

  it('shows every export filter field without the advanced disclosure group', async () => {
    const wrapper = mount(ExportFilterLaunchDialog, {
      props: {
        inline: true,
        open: true,
        taskId: '7',
        schema: [{
          defCode: 'CURRENCY',
          defName: '货币字典',
          fields: Array.from({ length: 8 }, (_, index) => ({
            key: `field${index}`, label: `字段${index}`, control: 'EXACT_TEXT' as const, required: false
          }))
        }],
        currentValues: [{ defCode: 'CURRENCY', conditions: {} }],
        revision: '3',
        fingerprint: 'fp-pending'
      }
    })
    await wrapper.vm.$nextTick()

    expect(wrapper.find('[data-testid="gf-advanced-toggle"]').exists()).toBe(false)
    expect(wrapper.find('#gf-field-def0_field6').exists()).toBe(true)
    expect(wrapper.find('#gf-field-def0_field7').exists()).toBe(true)
    expect(wrapper.find('#gf-field-common_tax_unit').exists()).toBe(true)
    expect(wrapper.findAll('input[type="text"]')).toHaveLength(9)
  })

  it('loads dynamic options and submits the complete AI export identity', async () => {
    api.options.mockResolvedValue([{ value: 'INVOICE', label: '发票' }])
    const launchHandler = vi.fn().mockResolvedValue(undefined)
    const wrapper = mount(ExportFilterLaunchDialog, {
      props: {
        inline: true,
        open: true,
        taskId: '7',
        schema,
        currentValues: [{ defCode: 'CURRENCY', conditions: { code: 'CNY', category: 'INVOICE' } }],
        revision: '3',
        fingerprint: 'fp-pending',
        launchHandler
      }
    })
    await flushPromises()

    expect(api.options).toHaveBeenCalledWith('dynamic:category')
    const selected = wrapper.get('#gf-field-def0_category input[value="INVOICE"]')
    expect((selected.element as HTMLInputElement).checked).toBe(true)
    await wrapper.get('#gf-field-def0_code').setValue('EUR')
    await wrapper.get('[data-testid="gf-submit"]').trigger('click')
    await flushPromises()

    expect(launchHandler).toHaveBeenCalledWith({
      taskId: '7',
      items: [{ defCode: 'CURRENCY', conditions: { code: 'EUR', category: 'INVOICE' } }],
      revision: '3',
      fingerprint: 'fp-pending'
    })
  })

  it('does not show the all-data hint and submits an explicitly empty filter', async () => {
    const launchHandler = vi.fn().mockResolvedValue(undefined)
    const wrapper = mount(ExportFilterLaunchDialog, {
      props: {
        inline: true,
        open: true,
        taskId: '7',
        schema: [{ defCode: 'APPROVE_ROLE', defName: '审批角色', fields: [] }],
        currentValues: [{ defCode: 'APPROVE_ROLE', conditions: {} }],
        revision: '3',
        fingerprint: 'fp-pending',
        launchHandler
      }
    })
    await wrapper.vm.$nextTick()

    expect(wrapper.find('[data-testid="gf-full-title"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('未填写条件时，导出全部数据。')
    await wrapper.get('[data-testid="gf-submit"]').trigger('click')
    await flushPromises()
    expect(launchHandler).toHaveBeenCalledWith({
      taskId: '7',
      items: [{ defCode: 'APPROVE_ROLE', conditions: {} }],
      revision: '3',
      fingerprint: 'fp-pending'
    })
  })

  it('keeps the tax unit popper outside the scrolling dialog body', async () => {
    api.taxUnits.mockResolvedValue([])
    const wrapper = mount(ExportFilterLaunchDialog, {
      props: {
        open: true,
        taskId: '7',
        schema: [{
          defCode: 'MERP_HTAX_SS_040',
          defName: '税制配置',
          level: 'TAX_UNIT',
          fields: [
            { key: 'taxRegimeCode', label: '税制编码', control: 'EXACT_TEXT', required: false },
            { key: 'taxCalcCommunityCode', label: '计税单元', control: 'MULTI_SELECT', required: false }
          ]
        }],
        currentValues: [{ defCode: 'MERP_HTAX_SS_040', conditions: {} }],
        revision: '3',
        fingerprint: 'fp-pending'
      }
    })
    await flushPromises()

    const dialog = wrapper.get('dialog')
    expect(dialog.classes()).toEqual(expect.arrayContaining(['max-h-[calc(100vh-32px)]', 'overflow-visible']))
    const popper = wrapper.get('[data-testid="export-filter-popper"]')
    const scroll = wrapper.get('[data-testid="export-filter-scroll"]')
    expect(scroll.classes()).toEqual(expect.arrayContaining(['overflow-y-auto']))
    expect(scroll.element.contains(popper.element)).toBe(false)
    expect(dialog.element.contains(popper.element)).toBe(true)
    expect(scroll.element.contains(wrapper.get('[data-testid="export-filter-fields"]').element)).toBe(true)
    expect(scroll.element.contains(wrapper.get('#export-filter-launch-title').element)).toBe(false)
    expect(scroll.element.contains(wrapper.get('[data-testid="export-filter-submit"]').element)).toBe(false)
    expect(wrapper.findComponent(ExportFilterFields).props('appendTo')).toBe(popper.element)
    expect(wrapper.findComponent(TaxUnitMultiSelect).props('appendTo')).toBe(popper.element)
  })

  it('preserves inputs when option loading or launch fails', async () => {
    const options = deferred<ExportFilterOption[]>()
    api.options.mockReturnValue(options.promise)
    api.launch.mockRejectedValue(new ApiError('Request failed', 500, 'SERVER', null))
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
    await wrapper.vm.$nextTick()
    expect(wrapper.find('[data-testid="options-loading-CURRENCY-category"]').exists()).toBe(true)

    await wrapper.get('[data-testid="filter-CURRENCY-code"]').setValue('USD')
    await wrapper.get('form').trigger('submit')
    await flushPromises()

    expect(api.launch).toHaveBeenCalledTimes(1)
    expect(wrapper.get('dialog').attributes('open')).toBeDefined()
    expect((wrapper.get('[data-testid="filter-CURRENCY-code"]').element as HTMLInputElement).value).toBe('USD')
    expect(wrapper.find('[data-testid="options-loading-CURRENCY-category"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="export-filter-launch-error"]').exists()).toBe(true)
  })

  it('loads and submits all configurations in one launch request', async () => {
    const loadedSchema: ExportFilterSchema[] = [
      { defCode: 'CURRENCY', fields: [{ key: 'code', label: '编码', control: 'EXACT_TEXT', required: false }] },
      {
        defCode: 'DOC_TYPE',
        fields: [{
          key: 'category', label: '分类', control: 'SINGLE_SELECT', required: false,
          options: [{ value: 'INVOICE', label: '发票' }]
        }]
      }
    ]
    api.schema.mockResolvedValue({
      schema: loadedSchema,
      currentValues: [{ defCode: 'CURRENCY', conditions: {} }, { defCode: 'DOC_TYPE', conditions: {} }],
      revision: '0',
      fingerprint: 'fp-initial'
    })
    api.launch.mockResolvedValue({ id: 19, taskId: '7', jobType: 'EXPORT', status: 'PENDING' })
    const wrapper = mount(ExportFilterLaunchDialog, {
      props: { open: true, taskId: '7' }
    })
    await flushPromises()

    await wrapper.get('[data-testid="filter-CURRENCY-code"]').setValue('USD')
    await wrapper.get('[data-testid="filter-DOC_TYPE-category"][value="INVOICE"]').setValue(true)
    await wrapper.get('form').trigger('submit')
    await flushPromises()

    expect(api.schema).toHaveBeenCalledWith('7')
    expect(api.launch).toHaveBeenCalledTimes(1)
    expect(api.launch).toHaveBeenCalledWith('7', {
      taskId: '7',
      items: [
        { defCode: 'CURRENCY', conditions: { code: 'USD' } },
        { defCode: 'DOC_TYPE', conditions: { category: 'INVOICE' } }
      ],
      revision: '0',
      fingerprint: 'fp-initial'
    })
    expect(wrapper.emitted('launched')).toHaveLength(1)
    expect(wrapper.emitted('update:open')?.at(-1)).toEqual([false])
  })

  it('reloads schema values and identity when taskId changes', async () => {
    const taskB = deferred<{
      schema: ExportFilterSchema[]
      currentValues: Array<{ defCode: string; conditions: Record<string, string> }>
      revision: string
      fingerprint: string
    }>()
    api.schema.mockResolvedValueOnce({
      schema: [{ defCode: 'CURRENCY', fields: [{ key: 'code', label: '编码', control: 'EXACT_TEXT', required: false }] }],
      currentValues: [{ defCode: 'CURRENCY', conditions: { code: 'USD' } }],
      revision: '1',
      fingerprint: 'fp-a'
    }).mockReturnValueOnce(taskB.promise)
    api.launch.mockResolvedValue({ id: 20, taskId: '8', jobType: 'EXPORT', status: 'PENDING' })
    const wrapper = mount(ExportFilterLaunchDialog, {
      props: { open: true, taskId: '7' }
    })
    await flushPromises()
    expect((wrapper.get('[data-testid="filter-CURRENCY-code"]').element as HTMLInputElement).value).toBe('USD')

    await wrapper.setProps({ taskId: '8' })
    await wrapper.vm.$nextTick()
    expect(api.schema).toHaveBeenCalledTimes(2)
    expect(api.schema).toHaveBeenNthCalledWith(2, '8')
    expect(wrapper.find('[data-testid="filter-CURRENCY-code"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('USD')

    taskB.resolve({
      schema: [{ defCode: 'CURRENCY', fields: [{ key: 'code', label: '编码', control: 'EXACT_TEXT', required: false }] }],
      currentValues: [{ defCode: 'CURRENCY', conditions: { code: 'CNY' } }],
      revision: '2',
      fingerprint: 'fp-b'
    })
    await flushPromises()
    expect((wrapper.get('[data-testid="filter-CURRENCY-code"]').element as HTMLInputElement).value).toBe('CNY')
    await wrapper.get('form').trigger('submit')
    await flushPromises()
    expect(api.launch).toHaveBeenCalledWith('8', {
      taskId: '8',
      items: [{ defCode: 'CURRENCY', conditions: { code: 'CNY' } }],
      revision: '2',
      fingerprint: 'fp-b'
    })
  })

  it('accepts only latest schema request across task changes and stale failure', async () => {
    const firstA = deferred<ExportFilterSchemaResponse>()
    const taskB = deferred<ExportFilterSchemaResponse>()
    const latestA = deferred<ExportFilterSchemaResponse>()
    api.schema.mockReturnValueOnce(firstA.promise)
      .mockReturnValueOnce(taskB.promise)
      .mockReturnValueOnce(latestA.promise)
    api.launch.mockResolvedValue({ id: 21, taskId: '7', jobType: 'EXPORT', status: 'PENDING' })
    const response = (code: string, revision: string, fingerprint: string): ExportFilterSchemaResponse => ({
      schema: [{ defCode: 'CURRENCY', fields: [{ key: 'code', label: '编码', control: 'EXACT_TEXT', required: false }] }],
      currentValues: [{ defCode: 'CURRENCY', conditions: { code } }],
      revision,
      fingerprint
    })
    const wrapper = mount(ExportFilterLaunchDialog, {
      props: { open: true, taskId: '7' }
    })
    await wrapper.vm.$nextTick()
    await wrapper.setProps({ taskId: '8' })
    await wrapper.vm.$nextTick()
    await wrapper.setProps({ taskId: '7' })
    await wrapper.vm.$nextTick()
    expect(api.schema.mock.calls.map((call) => call[0])).toEqual(['7', '8', '7'])

    latestA.resolve(response('CNY', '3', 'fp-a-latest')
    )
    await flushPromises()
    expect((wrapper.get('[data-testid="filter-CURRENCY-code"]').element as HTMLInputElement).value).toBe('CNY')
    taskB.resolve(response('USD', '2', 'fp-b-stale'))
    await flushPromises()
    expect((wrapper.get('[data-testid="filter-CURRENCY-code"]').element as HTMLInputElement).value).toBe('CNY')
    firstA.reject(new ApiError('Request failed', 500, 'SERVER', null))
    await flushPromises()
    expect(wrapper.find('[data-testid="export-filter-launch-error"]').exists()).toBe(false)

    await wrapper.get('form').trigger('submit')
    await flushPromises()
    expect(api.launch).toHaveBeenCalledWith('7', {
      taskId: '7',
      items: [{ defCode: 'CURRENCY', conditions: { code: 'CNY' } }],
      revision: '3',
      fingerprint: 'fp-a-latest'
    })
  })

  it('hydrates pending values without overwriting edits or in flight launch', async () => {
    const confirmation = deferred<unknown>()
    const launchHandler = vi.fn().mockReturnValue(confirmation.promise)
    const pendingSchema: ExportFilterSchema[] = [{
      defCode: 'CURRENCY',
      fields: [{ key: 'code', label: '编码', control: 'EXACT_TEXT', required: false }]
    }]
    const wrapper = mount(ExportFilterLaunchDialog, {
      props: {
        inline: true,
        open: true,
        taskId: '7',
        currentValues: [],
        revision: '0',
        fingerprint: '',
        launchHandler
      }
    })
    await wrapper.vm.$nextTick()
    expect(api.schema).not.toHaveBeenCalled()

    await wrapper.setProps({
      schema: pendingSchema,
      currentValues: [{ defCode: 'CURRENCY', conditions: { code: 'CNY' } }],
      revision: '5',
      fingerprint: 'fp-5'
    })
    await wrapper.vm.$nextTick()
    expect((wrapper.get('#gf-field-def0_code').element as HTMLInputElement).value).toBe('CNY')

    await wrapper.get('#gf-field-def0_code').setValue('EUR')
    await wrapper.setProps({
      schema: [...pendingSchema],
      currentValues: [{ defCode: 'CURRENCY', conditions: { code: 'USD' } }],
      revision: '5',
      fingerprint: 'fp-5'
    })
    await wrapper.vm.$nextTick()
    expect((wrapper.get('#gf-field-def0_code').element as HTMLInputElement).value).toBe('EUR')

    await wrapper.get('[data-testid="gf-submit"]').trigger('click')
    expect(launchHandler).toHaveBeenCalledWith({
      taskId: '7',
      items: [{ defCode: 'CURRENCY', conditions: { code: 'EUR' } }],
      revision: '5',
      fingerprint: 'fp-5'
    })
    await wrapper.setProps({
      schema: [...pendingSchema],
      currentValues: [{ defCode: 'CURRENCY', conditions: { code: 'USD' } }],
      revision: '6',
      fingerprint: 'fp-6'
    })
    await wrapper.vm.$nextTick()
    expect((wrapper.get('#gf-field-def0_code').element as HTMLInputElement).value).toBe('EUR')
    confirmation.resolve(undefined)
    await flushPromises()
    expect((wrapper.get('#gf-field-def0_code').element as HTMLInputElement).value).toBe('EUR')
  })

  it('allows only one job for repeated submit clicks', async () => {
    const launched = deferred<{ id: number }>()
    api.launch.mockReturnValue(launched.promise)
    const wrapper = mount(ExportFilterLaunchDialog, {
      attachTo: document.body,
      props: {
        open: true,
        taskId: '7',
        schema: [{ defCode: 'CURRENCY', fields: [] }],
        currentValues: [{ defCode: 'CURRENCY', conditions: {} }],
        revision: '0',
        fingerprint: 'fp-initial'
      }
    })
    try {
      const button = wrapper.get('[data-testid="export-filter-submit"]')
      await button.trigger('click')
      await button.trigger('click')
      expect(api.launch).toHaveBeenCalledTimes(1)
      expect(api.launch).toHaveBeenCalledWith('7', {
        taskId: '7',
        items: [{ defCode: 'CURRENCY', conditions: {} }],
        revision: '0',
        fingerprint: 'fp-initial'
      })

      launched.resolve({ id: 19 })
      await flushPromises()
      expect(wrapper.emitted('launched')).toHaveLength(1)
    } finally {
      wrapper.unmount()
    }
  })

  it('单次提交按钮激活只启动一个作业', async () => {
    const launchHandler = vi.fn().mockResolvedValue(undefined)
    const wrapper = mount(ExportFilterLaunchDialog, {
      attachTo: document.body,
      props: {
        open: true,
        taskId: '7',
        schema: [{ defCode: 'CURRENCY', fields: [{ key: 'code', label: '编码', control: 'EXACT_TEXT', required: false }] }],
        currentValues: [{ defCode: 'CURRENCY', conditions: { code: 'USD' } }],
        revision: '0',
        fingerprint: 'fp-single',
        launchHandler
      }
    })
    try {
      await wrapper.vm.$nextTick()

      const button = wrapper.get('[data-testid="export-filter-submit"]')
      expect(button.attributes('type')).toBe('submit')
      await button.trigger('click')
      await flushPromises()

      expect(launchHandler).toHaveBeenCalledTimes(1)
      expect(launchHandler).toHaveBeenCalledWith({
        taskId: '7',
        items: [{ defCode: 'CURRENCY', conditions: { code: 'USD' } }],
        revision: '0',
        fingerprint: 'fp-single'
      })
      expect(wrapper.emitted('launched')).toHaveLength(1)
    } finally {
      wrapper.unmount()
    }
  })
})

describe('ExportWizardView fixed filter launch', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    routeHolder.route.query.taskId = '7'
    wizardApi.getTask.mockReset()
    wizardApi.getFiles.mockReset()
    wizardApi.listJobs.mockReset()
    wizardApi.getIssues.mockReset()
    wizardApi.createJob.mockReset()
    wizardApi.listDefinitions.mockReset()
    wizardApi.goToStep.mockReset()
    wizardApi.selectDefs.mockReset()
    wizardApi.setCondition.mockReset()
    wizardApi.getTask.mockResolvedValue({
      id: 7,
      type: 'EXPORT',
      title: '导出任务',
      status: 'ACTIVE',
      currentStep: 'EXPORT',
      items: [{ taskId: '7', defCode: 'CURRENCY', sortOrder: 1, status: 'READY' }]
    })
    wizardApi.getFiles.mockResolvedValue([])
    wizardApi.listJobs.mockResolvedValue([])
    wizardApi.getIssues.mockResolvedValue({ content: [] })
    wizardApi.listDefinitions.mockResolvedValue([])
    wizardApi.goToStep.mockResolvedValue({})
    wizardApi.selectDefs.mockResolvedValue({})
  })

  it('does not call legacy condition endpoint and keeps shared ConditionForm available', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const wrapper = mount(ExportWizardView, {
      attachTo: document.body,
      global: {
        plugins: [pinia],
        stubs: {
          DefSelector: true,
          ConditionForm: true,
          ExportFilterLaunchDialog: true,
          'el-alert': true,
          'el-empty': true,
          'el-card': true,
          'el-divider': true,
          'el-checkbox': true,
          'el-checkbox-group': true,
          'el-tab-pane': true,
          'el-tabs': true,
          'el-button': { template: '<button @click="$emit(\'click\')"><slot /></button>' }
        }
      }
    })
    await flushPromises()

    expect(ConditionForm).toBeDefined()
    expect(wrapper.find('[data-testid="legacy-query-conditions"]').exists()).toBe(false)
    expect(wizardApi.setCondition).not.toHaveBeenCalled()
  })

  it('uses next to open one filter-driven launch without a start button', async () => {
    const selectedTask = {
      id: 7,
      type: 'EXPORT',
      title: '导出任务',
      status: 'ACTIVE',
      currentStep: 'SELECT_DEFS',
      items: [{ taskId: '7', defCode: 'CURRENCY', sortOrder: 1, status: 'READY' }]
    }
    wizardApi.getTask.mockResolvedValue(selectedTask)
    wizardApi.goToStep.mockResolvedValue({ ...selectedTask, currentStep: 'EXPORT' })
    api.schema.mockResolvedValue({
      schema,
      currentValues: [{ defCode: 'CURRENCY', conditions: {} }],
      revision: '4',
      fingerprint: 'fp-frozen'
    })
    const launched = deferred<unknown>()
    api.launch.mockReturnValue(launched.promise)
    const pinia = createPinia()
    setActivePinia(pinia)
    const wrapper = mount(ExportWizardView, {
      attachTo: document.body,
      global: {
        plugins: [pinia],
        stubs: {
          DefSelector: true,
          ConditionForm: true,
          'el-alert': true,
          'el-empty': true,
          'el-card': true,
          'el-divider': true,
          'el-checkbox': true,
          'el-checkbox-group': true,
          'el-tab-pane': true,
          'el-tabs': true,
          'el-button': { template: '<button @click="$emit(\'click\')"><slot /></button>' }
        }
      }
    })
    await flushPromises()

    wrapper.findComponent({ name: 'TaskWizard' }).vm.$emit('next')
    await flushPromises()

    expect(wizardApi.selectDefs).toHaveBeenCalledWith('7', ['CURRENCY'])
    expect(wrapper.findComponent(ExportFilterLaunchDialog).exists()).toBe(true)
    expect(wrapper.find('[data-testid="manual-export-start"]').exists()).toBe(false)
    expect(api.launch).not.toHaveBeenCalled()
    expect(wizardApi.createJob).not.toHaveBeenCalled()

    await wrapper.get('[data-testid="filter-CURRENCY-code"]').setValue('USD')
    const submit = wrapper.get('[data-testid="export-filter-submit"]')
    await submit.trigger('click')
    await submit.trigger('click')
    expect(api.launch).toHaveBeenCalledTimes(1)
    expect(api.launch).toHaveBeenCalledWith('7', {
      taskId: '7',
      items: [{ defCode: 'CURRENCY', conditions: { code: 'USD' } }],
      revision: '4',
      fingerprint: 'fp-frozen'
    })

    // 真实作业已创建：任务详情对账为 EXPORT，页面进入执行步骤。
    wizardApi.getTask.mockResolvedValue({...selectedTask, currentStep: 'EXPORT'})
    launched.resolve({
      id: 19,
      taskId: '7',
      jobType: 'EXPORT',
      status: 'COMPLETED',
      progress: 1,
      total: 1,
      errorCount: 0,
      warningCount: 0,
      items: []
    })
    await flushPromises()
    expect(wrapper.findComponent(ExportFilterLaunchDialog).exists()).toBe(false)
    expect(wrapper.find('[data-testid="job-progress"]').exists()).toBe(true)
    expect(useWorkspaceStore().step).toBe('EXPORT')
    expect(wizardApi.createJob).not.toHaveBeenCalled()
  })

  it('cancel after next closes the filter dialog without creating a job', async () => {
    wizardApi.getTask.mockResolvedValue({
      id: 7,
      type: 'EXPORT',
      title: '导出任务',
      status: 'ACTIVE',
      currentStep: 'SELECT_DEFS',
      items: [{ taskId: '7', defCode: 'CURRENCY', sortOrder: 1, status: 'READY' }]
    })
    api.schema.mockResolvedValue({
      schema,
      currentValues: [{ defCode: 'CURRENCY', conditions: {} }],
      revision: '4',
      fingerprint: 'fp-frozen'
    })
    const pinia = createPinia()
    setActivePinia(pinia)
    const wrapper = mount(ExportWizardView, {
      attachTo: document.body,
      global: {
        plugins: [pinia],
        stubs: {
          DefSelector: true,
          ConditionForm: true,
          'el-alert': true,
          'el-empty': true,
          'el-card': true,
          'el-divider': true,
          'el-checkbox': true,
          'el-checkbox-group': true,
          'el-tab-pane': true,
          'el-tabs': true,
          'el-button': { template: '<button @click="$emit(\'click\')"><slot /></button>' }
        }
      }
    })
    await flushPromises()

    wrapper.findComponent({ name: 'TaskWizard' }).vm.$emit('next')
    await flushPromises()
    expect(wrapper.findComponent(ExportFilterLaunchDialog).exists()).toBe(true)

    await wrapper.get('[data-testid="export-filter-cancel"]').trigger('click')
    await flushPromises()
    expect(wrapper.findComponent(ExportFilterLaunchDialog).exists()).toBe(false)
    expect(api.launch).not.toHaveBeenCalled()
    expect(wizardApi.createJob).not.toHaveBeenCalled()
  })

  it('closes the filter dialog when the task changes', async () => {
    wizardApi.getTask.mockResolvedValue({
      id: 7,
      type: 'EXPORT',
      title: '导出任务',
      status: 'ACTIVE',
      currentStep: 'SELECT_DEFS',
      items: [{ taskId: '7', defCode: 'CURRENCY', sortOrder: 1, status: 'READY' }]
    })
    const pinia = createPinia()
    setActivePinia(pinia)
    const wrapper = mount(ExportWizardView, {
      attachTo: document.body,
      global: {
        plugins: [pinia],
        stubs: {
          DefSelector: true,
          ConditionForm: true,
          ExportFilterLaunchDialog: true,
          'el-alert': true,
          'el-empty': true,
          'el-card': true,
          'el-divider': true,
          'el-checkbox': true,
          'el-checkbox-group': true,
          'el-tab-pane': true,
          'el-tabs': true,
          'el-button': { template: '<button @click="$emit(\'click\')"><slot /></button>' }
        }
      }
    })
    await flushPromises()
    wrapper.findComponent({ name: 'TaskWizard' }).vm.$emit('next')
    await flushPromises()
    expect(wrapper.findComponent(ExportFilterLaunchDialog).exists()).toBe(true)

    routeHolder.route.query.taskId = '8'
    await flushPromises()
    expect(wrapper.findComponent(ExportFilterLaunchDialog).exists()).toBe(false)
    expect(wizardApi.createJob).not.toHaveBeenCalled()
  })

  /** 装载完整导出向导（真弹窗、真表单）；身份由用例自行安装。 */
  function mountWizard() {
    const pinia = createPinia()
    setActivePinia(pinia)
    return mount(ExportWizardView, {
      attachTo: document.body,
      global: {
        plugins: [pinia],
        stubs: {
          DefSelector: true,
          ConditionForm: true,
          'el-alert': true,
          'el-empty': true,
          'el-card': true,
          'el-divider': true,
          'el-checkbox': true,
          'el-checkbox-group': true,
          'el-tab-pane': true,
          'el-tabs': true,
          'el-button': { template: '<button @click="$emit(\'click\')"><slot /></button>' }
        }
      }
    })
  }

  function selectDefsTask() {
    return {
      id: 7,
      type: 'EXPORT',
      title: '导出任务',
      status: 'ACTIVE',
      currentStep: 'SELECT_DEFS',
      items: [{ taskId: '7', defCode: 'CURRENCY', sortOrder: 1, status: 'READY' }]
    }
  }

  function installDraftIdentity() {
    sessionStorage.clear()
    writeAiIdentity({ tenantId: 7, userId: 71 })
  }

  it('AI 选择卡只读同步的选择被页面采用，人工下一步按最新集合保存', async () => {
    wizardApi.getTask.mockResolvedValue(selectDefsTask())
    const wrapper = mountWizard()
    await flushPromises()

    useWorkspaceStore().selectedDefs = ['OTHER']
    await flushPromises()

    wrapper.findComponent({ name: 'TaskWizard' }).vm.$emit('next')
    await flushPromises()

    expect(wizardApi.selectDefs).toHaveBeenCalledWith('7', ['OTHER'])
    expect(wizardApi.goToStep).not.toHaveBeenCalled()
  })

  it('选择卡同步遇到更晚人工编辑：保留编辑并推进 confirmed/草稿基线', async () => {
    installDraftIdentity()
    wizardApi.getTask.mockResolvedValue(selectDefsTask())
    const wrapper = mountWizard()
    await flushPromises()

    const defSelector = wrapper.findComponent({ name: 'DefSelector' })
    expect(defSelector.exists()).toBe(true)
    defSelector.vm.$emit('update:modelValue', ['OTHER'])
    await flushPromises()

    // 人工编辑尚未落库（防抖窗口内），此时权威选择卡同步到达
    useWorkspaceStore().selectedDefs = ['SYNCED']
    await flushPromises()

    // 未二次保存
    expect(wizardApi.selectDefs).not.toHaveBeenCalled()
    // 草稿基线推进到权威值，pending 保留更晚的人工编辑（刷新可恢复）
    const key = wizardDraftKey('export-selection', '7')
    expect(key).not.toBeNull()
    const envelope = JSON.parse(sessionStorage.getItem(key ?? '') ?? '{}') as {
      value?: { confirmed?: string[]; pending?: string[] }
    }
    expect(envelope.value).toEqual({ confirmed: ['SYNCED'], pending: ['OTHER'] })
  })

  it('restores an unsubmitted manual filter draft after refresh and reopens the dialog', async () => {
    installDraftIdentity()
    wizardApi.getTask.mockResolvedValue(selectDefsTask())
    api.schema.mockResolvedValue({
      schema,
      currentValues: [{ defCode: 'CURRENCY', conditions: {} }],
      revision: '4',
      fingerprint: 'fp-frozen'
    })

    const first = mountWizard()
    await flushPromises()
    first.findComponent({ name: 'TaskWizard' }).vm.$emit('next')
    await flushPromises()
    await first.get('[data-testid="filter-CURRENCY-code"]').setValue('USD')
    await flushPromises()

    const key = wizardDraftKey('export-filter', '7')
    expect(key).not.toBeNull()
    expect(sessionStorage.getItem(key ?? '')).toContain('USD')
    first.unmount()

    const refreshed = mountWizard()
    await flushPromises()
    await flushPromises()
    expect(refreshed.findComponent(ExportFilterLaunchDialog).exists()).toBe(true)
    expect((refreshed.get('[data-testid="filter-CURRENCY-code"]').element as HTMLInputElement).value)
        .toBe('USD')
  })

  it('discards a restored draft when the server revision changed', async () => {
    installDraftIdentity()
    const key = wizardDraftKey('export-filter', '7')
    expect(key).not.toBeNull()
    isWizardDraftSaved('export-filter', '7', [{ defCode: 'CURRENCY', conditions: { code: 'USD' } }], {
      revision: '3',
      fingerprint: 'fp-old'
    })
    wizardApi.getTask.mockResolvedValue(selectDefsTask())
    api.schema.mockResolvedValue({
      schema,
      currentValues: [{ defCode: 'CURRENCY', conditions: {} }],
      revision: '4',
      fingerprint: 'fp-frozen'
    })

    const wrapper = mountWizard()
    await flushPromises()
    await flushPromises()

    expect(wrapper.findComponent(ExportFilterLaunchDialog).exists()).toBe(true)
    expect((wrapper.get('[data-testid="filter-CURRENCY-code"]').element as HTMLInputElement).value).toBe('')
    expect(sessionStorage.getItem(key ?? '')).toBeNull()
  })

  it('clears the manual filter draft when the dialog is cancelled', async () => {
    installDraftIdentity()
    wizardApi.getTask.mockResolvedValue(selectDefsTask())
    api.schema.mockResolvedValue({
      schema,
      currentValues: [{ defCode: 'CURRENCY', conditions: {} }],
      revision: '4',
      fingerprint: 'fp-frozen'
    })

    const wrapper = mountWizard()
    await flushPromises()
    wrapper.findComponent({ name: 'TaskWizard' }).vm.$emit('next')
    await flushPromises()
    await wrapper.get('[data-testid="filter-CURRENCY-code"]').setValue('USD')
    await flushPromises()
    const key = wizardDraftKey('export-filter', '7')
    expect(sessionStorage.getItem(key ?? '')).toContain('USD')

    await wrapper.get('[data-testid="export-filter-cancel"]').trigger('click')
    await flushPromises()
    expect(sessionStorage.getItem(key ?? '')).toBeNull()
  })

  it('草稿存储不可用时只提示一次，不谎称已保存', async () => {
    vi.mocked(ElMessage.warning).mockClear()
    installDraftIdentity()
    wizardApi.getTask.mockResolvedValue(selectDefsTask())
    api.schema.mockResolvedValue({
      schema,
      currentValues: [{ defCode: 'CURRENCY', conditions: {} }],
      revision: '4',
      fingerprint: 'fp-frozen'
    })
    const setItem = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
      throw new Error('QuotaExceededError')
    })
    try {
      const wrapper = mountWizard()
      await flushPromises()
      wrapper.findComponent({ name: 'TaskWizard' }).vm.$emit('next')
      await flushPromises()

      await wrapper.get('[data-testid="filter-CURRENCY-code"]').setValue('USD')
      await flushPromises()
      await wrapper.get('[data-testid="filter-CURRENCY-code"]').setValue('EUR')
      await flushPromises()

      const warnings = (ElMessage.warning as unknown as { mock: { calls: unknown[][] } }).mock.calls
          .map((call) => String(call[0] ?? ''))
      expect(warnings.filter((text) => text.includes('无法暂存')).length).toBe(1)
    } finally {
      setItem.mockRestore()
    }
  })

  it('clears the manual filter draft after a successful launch', async () => {
    installDraftIdentity()
    wizardApi.getTask.mockResolvedValue(selectDefsTask())
    api.schema.mockResolvedValue({
      schema,
      currentValues: [{ defCode: 'CURRENCY', conditions: {} }],
      revision: '4',
      fingerprint: 'fp-frozen'
    })
    api.launch.mockResolvedValue({
      id: 19,
      taskId: '7',
      jobType: 'EXPORT',
      status: 'COMPLETED',
      progress: 1,
      total: 1,
      errorCount: 0,
      warningCount: 0,
      items: []
    })

    const wrapper = mountWizard()
    await flushPromises()
    wrapper.findComponent({ name: 'TaskWizard' }).vm.$emit('next')
    await flushPromises()
    await wrapper.get('[data-testid="filter-CURRENCY-code"]').setValue('USD')
    await flushPromises()
    const key = wizardDraftKey('export-filter', '7')
    expect(sessionStorage.getItem(key ?? '')).toContain('USD')

    await wrapper.get('[data-testid="export-filter-submit"]').trigger('click')
    await flushPromises()
    expect(api.launch).toHaveBeenCalledTimes(1)
    expect(sessionStorage.getItem(key ?? '')).toBeNull()
  })
})

describe('只读筛选卡同 revision 水合（K3 契约）', () => {
  const initialValues = [{
    defCode: 'MERP_HTAX_SS_040',
    conditions: { taxRegimeCode: 'R1', taxCalcCommunityCode: ['TU0001'] }
  }]
  const submittedValues = [{
    defCode: 'MERP_HTAX_SS_040',
    conditions: { taxRegimeCode: 'R2', taxCalcCommunityCode: ['TU0002'] }
  }]

  it('只读实例：同 revision 的 currentValues 变化也重新水合', async () => {
    const wrapper = mount(ExportFilterLaunchDialog, {
      props: {
        open: true,
        inline: true,
        readonly: true,
        taskId: '7',
        schema: htaxSchema,
        currentValues: initialValues,
        revision: '4',
        fingerprint: 'fp-4'
      }
    })
    await flushPromises()
    expect((wrapper.get('[data-testid$="-def0_taxRegimeCode"]').element as HTMLInputElement).value).toBe('R1')

    await wrapper.setProps({ currentValues: submittedValues })
    await flushPromises()
    expect((wrapper.get('[data-testid$="-def0_taxRegimeCode"]').element as HTMLInputElement).value).toBe('R2')
    expect(wrapper.findComponent(TaxUnitMultiSelect).props('modelValue')).toEqual(['TU0002'])
  })

  it('可编辑实例：同 revision 的 currentValues 变化不得覆盖本地草稿', async () => {
    const wrapper = mount(ExportFilterLaunchDialog, {
      props: {
        open: true,
        inline: true,
        taskId: '7',
        schema: htaxSchema,
        currentValues: initialValues,
        revision: '4',
        fingerprint: 'fp-4'
      }
    })
    await flushPromises()
    expect((wrapper.get('[data-testid$="-def0_taxRegimeCode"]').element as HTMLInputElement).value).toBe('R1')

    await wrapper.setProps({ currentValues: submittedValues })
    await flushPromises()
    expect((wrapper.get('[data-testid$="-def0_taxRegimeCode"]').element as HTMLInputElement).value).toBe('R1')
  })
})

describe('Task 4 · 只读最终事实与提交中防重', () => {
  const values = [{
    defCode: 'MERP_HTAX_SS_040',
    conditions: {taxRegimeCode: 'R1', taxCalcCommunityCode: ['TU0001']}
  }]

  it('只读实例不展示 finalFactMessage 自由文本；结构化字段保留且组件无该 prop', async () => {
    const wrapper = mount(ExportFilterLaunchDialog, {
      props: {
        open: true,
        inline: true,
        readonly: true,
        taskId: '7',
        schema: htaxSchema,
        currentValues: values,
        revision: '4',
        fingerprint: 'fp-4',
        finalFactMessage: '导出作业 #20001 已启动（任务 #7）'
      } as never
    })
    await flushPromises()
    expect(wrapper.findAll('[data-testid="export-filter-final-fact"]')).toHaveLength(0)
    expect(wrapper.text()).not.toContain('导出作业 #20001 已启动（任务 #7）')
    expect(wrapper.props()).not.toHaveProperty('finalFactMessage')
    expect(wrapper.find('[data-testid="export-filter-inline"]').exists()).toBe(true)
    expect(wrapper.findComponent(TaxUnitMultiSelect).props('modelValue')).toEqual(['TU0001'])
    expect((wrapper.get('[data-testid$="-def0_taxRegimeCode"]').element as HTMLInputElement).value).toBe('R1')
  })

  it('提交中/业务写阻断时 submit 不重复发起 launch', async () => {
    const launchHandler = vi.fn().mockResolvedValue(undefined)
    const wrapper = mount(ExportFilterLaunchDialog, {
      props: {
        open: true,
        inline: true,
        taskId: '7',
        schema: htaxSchema,
        currentValues: values,
        revision: '4',
        fingerprint: 'fp-4',
        businessWriteBlocked: true,
        launchHandler
      }
    })
    await flushPromises()
    expect(wrapper.find('[data-testid="gf-submit"]').attributes('disabled')).toBeDefined()
    expect(launchHandler).not.toHaveBeenCalled()
  })
})
