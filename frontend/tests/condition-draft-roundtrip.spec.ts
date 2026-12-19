/**
 * 条件草案 → 条件结局的边界：正常展开、显式清空与非法空输入。
 *
 * 数据浏览与 `ConditionForm` 共用 `buildConditionOutcome`：
 * `cleared` 表示用户没有条件（全部数据），`invalid` 表示填了但取值不完整，两者不得混用。
 */
import { describe, expect, it } from 'vitest'
import {
  buildConditionOutcome,
  isDraftContentEqual,
  emptyDraftModel,
  isConditionEmpty,
  type ConditionDraftModel
} from '@/types/condition'

describe('条件结局：ok / cleared / invalid', () => {
  it('正常字段条件 → ok，IN 数组原样保留', () => {
    const model = emptyDraftModel()
    model.fields.code = { operator: 'IN', value: 'CNY, USD', value2: '' }

    const outcome = buildConditionOutcome(model)

    expect(outcome.status).toBe('ok')
    expect(outcome.condition?.fields).toEqual([{ fieldCode: 'code', operator: 'IN', value: ['CNY', 'USD'] }])
  })

  it('空模型 → cleared，condition 为 null 且 isConditionEmpty 为真', () => {
    const model = emptyDraftModel()

    const outcome = buildConditionOutcome(model)

    expect(outcome.status).toBe('cleared')
    expect(outcome.condition).toBeNull()
    expect(isConditionEmpty(outcome.condition)).toBe(true)
  })

  it('IN 空白取值 → invalid / EMPTY_IN（不得静默变成全部数据）', () => {
    const model = emptyDraftModel()
    model.fields.code = { operator: 'IN', value: ' , ', value2: '' }

    const outcome = buildConditionOutcome(model)

    expect(outcome.status).toBe('invalid')
    expect(outcome.status === 'invalid' ? outcome.issues.map((issue) => issue.code) : []).toEqual(['EMPTY_IN'])
  })

  it('值算子的空串 → invalid / EMPTY_VALUE', () => {
    const model = emptyDraftModel()
    model.fields.amount = { operator: 'EQ', value: '   ', value2: '' }

    const outcome = buildConditionOutcome(model)

    expect(outcome.status).toBe('invalid')
    expect(outcome.status === 'invalid' ? outcome.issues.map((issue) => issue.code) : []).toEqual(['EMPTY_VALUE'])
  })

  it('BETWEEN 两端都空 → invalid / EMPTY_VALUE', () => {
    const model = emptyDraftModel()
    model.fields.amount = { operator: 'BETWEEN', value: '', value2: '' }

    const outcome = buildConditionOutcome(model)

    expect(outcome.status).toBe('invalid')
    expect(outcome.status === 'invalid' ? outcome.issues.map((issue) => issue.code) : []).toEqual(['EMPTY_VALUE'])
  })

  it('草案内容相等按 scopeKeys + 字段比较', () => {
    const left = emptyDraftModel(['XN'])
    left.fields.code = { operator: 'EQ', value: 'CNY', value2: '' }
    const right = emptyDraftModel(['XN'])
    right.fields.code = { operator: 'EQ', value: 'CNY', value2: '' }

    expect(isDraftContentEqual(left, right)).toBe(true)
    right.fields.code = { operator: 'EQ', value: 'USD', value2: '' }
    expect(isDraftContentEqual(left, right)).toBe(false)
  })
})

describe('Q-05 isDraftContentEqual（lodash isEqual 语义）', () => {
  function withValue(value: unknown): ConditionDraftModel {
    return {
      ...emptyDraftModel(),
      fields: {amount: {operator: 'EQ', value, value2: ''}}
    } as unknown as ConditionDraftModel
  }

  it('fields 键序不同仍相等', () => {
    const left = emptyDraftModel(['XN'])
    left.fields.code = {operator: 'EQ', value: 'CNY', value2: ''}
    left.fields.amount = {operator: 'GT', value: '10', value2: ''}
    const right = emptyDraftModel(['XN'])
    right.fields.amount = {operator: 'GT', value: '10', value2: ''}
    right.fields.code = {operator: 'EQ', value: 'CNY', value2: ''}

    expect(isDraftContentEqual(left, right)).toBe(true)
  })

  it('对象显式 undefined 属性与缺键不再相等（含顶层 undefined 与缺键）', () => {
    const missingField = emptyDraftModel()
    const explicitUndefinedField = {
      ...missingField,
      fields: {code: undefined}
    } as unknown as ConditionDraftModel

    expect(isDraftContentEqual(missingField, explicitUndefinedField)).toBe(false)

    const explicitUndefinedScope = {scopeKeys: undefined, fields: {}} as unknown as ConditionDraftModel
    const missingScope = {fields: {}} as unknown as ConditionDraftModel
    expect(isDraftContentEqual(explicitUndefinedScope, missingScope)).toBe(false)
  })

  it('数组 undefined、稀疏空位与 null 按 isEqual 区分', () => {
    const undefinedElement = {...emptyDraftModel(), scopeKeys: [undefined]} as unknown as ConditionDraftModel
    const nullElement = {...emptyDraftModel(), scopeKeys: [null]} as unknown as ConditionDraftModel
    const sparse = {...emptyDraftModel(), scopeKeys: new Array(1)} as unknown as ConditionDraftModel

    expect(isDraftContentEqual(undefinedElement, nullElement)).toBe(false)
    expect(isDraftContentEqual(sparse, nullElement)).toBe(false)
    expect(isDraftContentEqual(sparse, undefinedElement)).toBe(true)
  })

  it('NaN、Infinity、RegExp 与 Date 按 isEqual 语义比较', () => {
    expect(isDraftContentEqual(withValue(Number.NaN), withValue(null))).toBe(false)
    expect(isDraftContentEqual(withValue(Number.NaN), withValue(Number.NaN))).toBe(true)
    expect(isDraftContentEqual(withValue(Number.POSITIVE_INFINITY), withValue(Number.NEGATIVE_INFINITY))).toBe(false)
    expect(isDraftContentEqual(withValue(-0), withValue(0))).toBe(true)
    expect(isDraftContentEqual(withValue(/a/), withValue(/b/))).toBe(false)
    expect(isDraftContentEqual(withValue(new Date(Number.NaN)), withValue(new Date(Number.NaN)))).toBe(true)
    expect(isDraftContentEqual(withValue(new Date(Number.NaN)), withValue(null))).toBe(false)
  })

  it('顶层额外自有可枚举字符串属性参与比较（旧投影忽略：旧 true→新 false）', () => {
    const base = emptyDraftModel()
    const withExtraX = {...base, extra: 'x'} as ConditionDraftModel
    const withExtraY = {...base, extra: 'y'} as ConditionDraftModel
    const withSameExtra = {...base, extra: 'x'} as ConditionDraftModel

    expect(isDraftContentEqual(base, withExtraX)).toBe(false)
    expect(isDraftContentEqual(withExtraX, withExtraY)).toBe(false)
    expect(isDraftContentEqual(withExtraX, withSameExtra)).toBe(true)
  })

  it('顶层 symbol 自有可枚举键参与比较（旧投影忽略 symbol 键）', () => {
    const extraKey = Symbol('extra')
    const withOne = {...emptyDraftModel(), [extraKey]: 1} as ConditionDraftModel
    const withTwo = {...emptyDraftModel(), [extraKey]: 2} as ConditionDraftModel
    const withOneAgain = {...emptyDraftModel(), [extraKey]: 1} as ConditionDraftModel

    expect(isDraftContentEqual(withOne, withTwo)).toBe(false)
    expect(isDraftContentEqual(withOne, emptyDraftModel())).toBe(false)
    expect(isDraftContentEqual(withOne, withOneAgain)).toBe(true)
  })
})
