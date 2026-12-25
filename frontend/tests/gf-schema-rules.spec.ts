/**
 * 生成式表单最小契约：purpose 只能是 SELECT_DEFINITIONS，恰好一个
 * defCodes/multi_select/required 字段；options 为完整目录，defaultValue 为非重复子集。
 */
import { describe, expect, it } from 'vitest'
import {
  DEFINITION_DISPLAY_SNAPSHOT_KEY,
  buildInitialValues,
  checkFormIssues,
  parseFormSchema,
  type FormSpec
} from '@/types/form-schema'

const OPTIONS = [
  { value: 'A', label: '甲' },
  { value: 'B', label: '乙' },
  { value: 'C', label: '丙' }
]

function selection(overrides: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    purpose: 'SELECT_DEFINITIONS',
    title: '选择配置项',
    fields: [{
      key: 'defCodes',
      label: '配置项',
      type: 'multi_select',
      required: true,
      options: OPTIONS,
      defaultValue: ['A']
    }],
    ...overrides
  }
}

function parsed(raw: Record<string, unknown> = selection()): FormSpec {
  const spec = parseFormSchema(raw)
  if (spec === null) {
    throw new Error('schema 应当解析成功')
  }
  return spec
}

describe('最小GF契约校验', () => {
  it('只接受 SELECT_DEFINITIONS 与单个 defCodes 字段', () => {
    expect(parsed().purpose).toBe('SELECT_DEFINITIONS')
    expect(parsed().fields).toHaveLength(1)
    expect(parsed().fields[0]).toMatchObject({
      key: 'defCodes',
      type: 'multi_select',
      required: true
    })

    expect(parseFormSchema(selection({purpose: 'GENERAL_CLARIFY'}))).toBeNull()
    expect(parseFormSchema(selection({purpose: 'TASK_TYPE'}))).toBeNull()
    expect(parseFormSchema({...selection(), purpose: undefined})).toBeNull()
    expect(parseFormSchema(selection({scenario: 'CLARIFY'}))).toBeNull()
  })

  it('拒绝错字段、错类型、非必填与多字段', () => {
    const wrongKey = selection()
    wrongKey.fields = [{...((wrongKey.fields as Array<Record<string, unknown>>)[0]), key: 'codes'}]
    expect(parseFormSchema(wrongKey)).toBeNull()

    const wrongType = selection()
    wrongType.fields = [{...((wrongType.fields as Array<Record<string, unknown>>)[0]), type: 'text'}]
    expect(parseFormSchema(wrongType)).toBeNull()

    const notRequired = selection()
    notRequired.fields = [{...((notRequired.fields as Array<Record<string, unknown>>)[0]), required: false}]
    expect(parseFormSchema(notRequired)).toBeNull()

    const twoFields = selection()
    const field = (twoFields.fields as Array<Record<string, unknown>>)[0]
    twoFields.fields = [field, {...field, key: 'other'}]
    expect(parseFormSchema(twoFields)).toBeNull()
  })

  it('defaultValue 必须是非重复的选项子集', () => {
    expect(parsed(selection({}))).not.toBeNull()

    const withEmpty = selection()
    ;(withEmpty.fields as Array<Record<string, unknown>>)[0]!.defaultValue = []
    expect(parsed(withEmpty)).not.toBeNull()

    const outside = selection()
    ;(outside.fields as Array<Record<string, unknown>>)[0]!.defaultValue = ['Z']
    expect(parseFormSchema(outside)).toBeNull()

    const duplicate = selection()
    ;(duplicate.fields as Array<Record<string, unknown>>)[0]!.defaultValue = ['A', 'A']
    expect(parseFormSchema(duplicate)).toBeNull()

    const notArray = selection()
    ;(notArray.fields as Array<Record<string, unknown>>)[0]!.defaultValue = 'A'
    expect(parseFormSchema(notArray)).toBeNull()
  })

  it('提交值非空、去重且属于 options', () => {
    const spec = parsed()
    expect(checkFormIssues(spec, {defCodes: []}).map((issue) => issue.code))
      .toEqual(['VALUE_REQUIRED_MISSING'])
    expect(checkFormIssues(spec, {defCodes: ['A', 'A']}).map((issue) => issue.code))
      .toEqual(['VALUE_DUPLICATE'])
    expect(checkFormIssues(spec, {defCodes: ['Z']}).map((issue) => issue.code))
      .toEqual(['VALUE_OUT_OF_OPTIONS'])
    expect(checkFormIssues(spec, {defCodes: ['B', 'A']})).toEqual([])
  })

  it('文本字段不设 200 字符固定上限，类型与必填校验不变', () => {
    const spec: FormSpec = {
      fields: [{key: 'note', label: '备注', type: 'text', required: true}]
    }
    const longText = 'x'.repeat(201)

    expect(checkFormIssues(spec, {note: longText})).toEqual([])
    expect(checkFormIssues(spec, {note: 42}).map((issue) => issue.code)).toEqual(['VALUE_TYPE_MISMATCH'])
    expect(checkFormIssues(spec, {}).map((issue) => issue.code)).toEqual(['VALUE_REQUIRED_MISSING'])
  })

  it('完整目录不按旧 50 上限截断', () => {
    const options = Array.from({length: 51}, (_, index) => ({value: `D${index}`}))
    const raw = selection()
    ;(raw.fields as Array<Record<string, unknown>>)[0]!.options = options
    ;(raw.fields as Array<Record<string, unknown>>)[0]!.defaultValue = ['D0']
    const spec = parsed(raw)
    expect(spec.fields[0]?.options).toHaveLength(51)
  })

  it('展示快照只作为选择用途的旁路键参与提交值白名单', () => {
    const spec = parsed()
    const values = {
      defCodes: ['A'],
      [DEFINITION_DISPLAY_SNAPSHOT_KEY]: [
        {code: 'A', name: '甲', level: 'GLOBAL', description: '', selected: true},
        {code: 'B', name: '乙', level: 'GLOBAL', description: '', selected: false}
      ]
    }
    expect(checkFormIssues(spec, values)).toEqual([])
  })

  it('buildInitialValues 只采用合法子集', () => {
    const spec = parsed()
    expect(buildInitialValues(spec)).toEqual({defCodes: ['A']})
  })
})
