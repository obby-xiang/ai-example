/**
 * 条件草案 → 条件结局的边界：正常展开、显式清空与非法空输入。
 *
 * 数据浏览与 `ConditionForm` 共用 `buildConditionOutcome` / `buildQueryCondition`：
 * `cleared` 表示用户没有条件（全部数据），`invalid` 表示填了但取值不完整，两者不得混用。
 */
import { describe, expect, it } from 'vitest'
import {
  buildConditionOutcome,
  buildQueryCondition,
  draftContentEqual,
  emptyDraftModel,
  isConditionEmpty
} from '@/types/condition'

describe('条件结局：ok / cleared / invalid', () => {
  it('正常字段条件 → ok，IN 数组原样保留', () => {
    const model = emptyDraftModel()
    model.fields.code = { operator: 'IN', value: 'CNY, USD', value2: '' }

    const outcome = buildConditionOutcome(model)

    expect(outcome.status).toBe('ok')
    expect(outcome.condition?.fields).toEqual([{ fieldCode: 'code', operator: 'IN', value: ['CNY', 'USD'] }])
  })

  it('空模型 → cleared，buildQueryCondition 返回 null 且 isConditionEmpty 为真', () => {
    const model = emptyDraftModel()

    const outcome = buildConditionOutcome(model)

    expect(outcome.status).toBe('cleared')
    expect(outcome.condition).toBeNull()
    expect(buildQueryCondition(model)).toBeNull()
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

    expect(draftContentEqual(left, right)).toBe(true)
    right.fields.code = { operator: 'EQ', value: 'USD', value2: '' }
    expect(draftContentEqual(left, right)).toBe(false)
  })
})
