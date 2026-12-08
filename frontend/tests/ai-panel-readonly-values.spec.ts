/**
 * 2026-12-08：只读卡取值（面板与单测共用）：未提交草稿只作展示回退，不冒充已提交。
 */
import { describe, expect, it } from 'vitest'
import { readOnlyFormValues, readonlyFilterCurrentValues } from '@/utils/ai-panel-readonly-values'
import type { ToolPart } from '@/types/ai'
import type { FormSpec } from '@/types/form-schema'

function part(overrides: Partial<ToolPart>): ToolPart {
  return {
    kind: 'tool',
    toolCallId: 'call-1',
    name: 'start_export',
    kind2: 'confirm',
    status: 'running',
    requiresAction: true,
    ...overrides
  } as ToolPart
}

describe('2026-12-08 · 只读卡取值', () => {
  it('筛选卡未提交：回退 exportFilterDraft 作只读展示，不写 submittedValues', () => {
    const draft = [{ defCode: 'CURRENCY', conditions: { code: 'CNY' } }]
    const card = part({ exportFilterDraft: draft })
    const gate = undefined

    expect(readonlyFilterCurrentValues(card, gate)).toEqual(draft)
    expect(card.submittedValues).toBeUndefined()
  })

  it('选择卡无任何草稿：显式空选，不落回 defaultValue 全选', () => {
    const spec = { purpose: 'SELECT_DEFINITIONS', fields: [] } as unknown as FormSpec

    expect(readOnlyFormValues(part({}), spec, {})).toEqual({ defCodes: [] })
  })
})
