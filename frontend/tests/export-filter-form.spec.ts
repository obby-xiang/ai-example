import { describe, expect, it } from 'vitest'
import {
  createExportFilterFormPlan,
  exportFilterItems
} from '@/utils/export-filter-form'
import type { ExportFilterSchema } from '@/types/export-filter'

const labels = { commonTitle: '公共筛选', commonLabel: '名称' }

describe('export filter FormRenderer adapter', () => {
  it('expands common name only into selected configurations that declare it', () => {
    const schema: ExportFilterSchema[] = [
      {
        defCode: 'CURRENCY',
        defName: '货币字典',
        fields: [
          { key: 'code', label: '编码', control: 'EXACT_TEXT', required: false },
          { key: 'name', label: '名称', control: 'FUZZY_TEXT', required: false }
        ]
      },
      {
        defCode: 'DOC_TYPE',
        defName: '单据类型',
        fields: [{ key: 'code', label: '编码', control: 'EXACT_TEXT', required: false }]
      },
      {
        defCode: 'UNSELECTED',
        fields: [{ key: 'name', label: '名称', control: 'FUZZY_TEXT', required: false }]
      }
    ]
    const plan = createExportFilterFormPlan(schema, [
      { defCode: 'CURRENCY', conditions: {} },
      { defCode: 'DOC_TYPE', conditions: {} }
    ], labels)

    const items = exportFilterItems(plan, { common_name: '人民币', def0_code: 'CNY' })

    expect(items).toEqual([
      { defCode: 'CURRENCY', conditions: { code: 'CNY', name: '人民币' } },
      { defCode: 'DOC_TYPE', conditions: {} }
    ])
    expect(plan.form.fields.map((field) => field.key)).not.toContain('def0_name')
  })

  it('treats blank text and empty multi-select as unused while preserving unknown values for server rejection', () => {
    const schema: ExportFilterSchema[] = [{
      defCode: 'CURRENCY',
      fields: [
        { key: 'code', label: '编码', control: 'EXACT_TEXT', required: false },
        { key: 'name', label: '名称', control: 'FUZZY_TEXT', required: false },
        {
          key: 'taxTypes', label: '税种', control: 'MULTI_SELECT', required: false,
          options: [{ value: 'VAT', label: '增值税' }]
        }
      ]
    }]
    const plan = createExportFilterFormPlan(schema, [{
      defCode: 'CURRENCY',
      conditions: { code: 'CNY', name: '旧名称', taxTypes: ['VAT'], tenantId: '7' }
    }], labels)

    const items = exportFilterItems(plan, {
      common_name: '  ',
      def0_code: '',
      def0_taxTypes: []
    })

    expect(items).toEqual([{ defCode: 'CURRENCY', conditions: { tenantId: '7' } }])
  })
})
