import { describe, expect, it } from 'vitest'
import {
  createExportFilterFormPlan,
  exportFilterItems
} from '@/utils/export-filter-form'
import type { ExportFilterSchema } from '@/types/export-filter'

const labels = { commonTitle: '公共筛选' }
const commonField = { key: 'taxCalcCommunityCode', label: '计税单元', control: 'MULTI_SELECT' as const, required: false }

describe('export filter FormRenderer adapter', () => {
  it('expands one common tax unit filter into all owning configurations as unique codes', () => {
    const schema: ExportFilterSchema[] = [
      {
        defCode: 'MERP_HTAX_SS_040',
        defName: '税制配置',
        fields: [
          { key: 'taxRegimeCode', label: '税制编码', control: 'EXACT_TEXT', required: false },
          commonField
        ]
      },
      {
        defCode: 'MERP_HTAX_SS_050',
        defName: '税种配置',
        fields: [{ key: 'taxCategoryType', label: '税种类型', control: 'EXACT_TEXT', required: false }, commonField]
      },
      { defCode: 'UNSELECTED', fields: [commonField] }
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
    expect(plan.form.fields[0]?.optionsFrom).toEqual({ dependsOn: '', sourceId: 'tax-units' })
    expect(plan.form.fields.map((field) => field.key)).not.toContain('common_name')
    expect(items).toEqual([
      {
        defCode: 'MERP_HTAX_SS_040',
        conditions: { taxCalcCommunityCode: ['TU0001', 'TU0002'], taxRegimeCode: 'R2' }
      },
      { defCode: 'MERP_HTAX_SS_050', conditions: { taxCalcCommunityCode: ['TU0001', 'TU0002'] } }
    ])
  })

  it('treats blank text and empty multi-select as unused while preserving unknown values for server rejection', () => {
    const schema: ExportFilterSchema[] = [{
      defCode: 'MERP_HTAX_SS_040',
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

    expect(items).toEqual([{ defCode: 'MERP_HTAX_SS_040', conditions: { tenantId: '7' } }])
  })
})
