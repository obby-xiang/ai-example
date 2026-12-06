/**
 * #9：FormSpec 安全透传 purpose；展示快照只作为选择用途的旁路键参与提交复核。
 */
import { describe, expect, it } from 'vitest'
import { checkFormIssues, parseFormSchema } from '@/types/form-schema'

const SELECTION_FORM = {
  scenario: 'CLARIFY',
  purpose: 'SELECT_DEFINITIONS',
  title: '选择配置项',
  fields: [
    {
      key: 'defCodes',
      label: '配置项',
      type: 'multi_select',
      required: true,
      options: [{value: 'CURRENCY', label: '币种'}],
      defaultValue: ['CURRENCY']
    }
  ]
}

describe('FormSpec purpose', () => {
  it('透传字符串 purpose', () => {
    const spec = parseFormSchema(SELECTION_FORM)

    expect(spec?.purpose).toBe('SELECT_DEFINITIONS')
  })

  it('非字符串 purpose 安全忽略', () => {
    const spec = parseFormSchema({...SELECTION_FORM, purpose: 42})

    expect(spec).not.toBeNull()
    expect(spec?.purpose).toBeUndefined()
  })
})

describe('选择用途的展示快照旁路', () => {
  it('选择用途允许 definitionDisplaySnapshot 并只校验 defCodes', () => {
    const spec = parseFormSchema(SELECTION_FORM)!
    const issues = checkFormIssues(spec, {
      defCodes: ['CURRENCY'],
      definitionDisplaySnapshot: [
        {code: 'CURRENCY', name: '币种', level: 'GLOBAL', description: '币种字典', selected: true},
        {code: 'OTHER', name: '其他', level: 'GLOBAL', description: '其他字典', selected: false}
      ]
    })

    expect(issues).toEqual([])
  })

  it('普通表单仍拒绝 definitionDisplaySnapshot', () => {
    const spec = parseFormSchema({
      ...SELECTION_FORM,
      purpose: 'GENERAL_CLARIFY'
    })!

    const issues = checkFormIssues(spec, {
      defCodes: ['CURRENCY'],
      definitionDisplaySnapshot: [
        {code: 'CURRENCY', name: '币种', level: 'GLOBAL', description: '币种字典', selected: true},
        {code: 'OTHER', name: '其他', level: 'GLOBAL', description: '其他字典', selected: false}
      ]
    })

    expect(issues.some((issue) => issue.code === 'RESULT_UNKNOWN_FIELD')).toBe(true)
  })
})
