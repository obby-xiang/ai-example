import {describe, expect, it} from 'vitest'
import {definitionCodesProblem, normalizeDefinitionCodes} from '@/utils/definition-codes'

describe('definition codes', () => {
  it('差集保留左侧重复与顺序，归一字符串化去空去重且两条空清单文案不变', () => {
    expect(definitionCodesProblem(['B', 'A', 'B'], ['A'])).toContain('无效配置编码 B、B')
    expect(definitionCodesProblem(['A', 'B', 'A'], ['A'])).toContain('无效配置编码 B：')
    expect(normalizeDefinitionCodes([null, undefined, '', 'A', 'A'])).toEqual(['null', 'undefined', 'A'])
    expect(definitionCodesProblem(['A'], [])).toContain('无法校验 A 是否为可用编码')
    expect(definitionCodesProblem([], ['A'])).toContain('未指定任何配置项')
  })
})
