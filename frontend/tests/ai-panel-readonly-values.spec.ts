/**
 * 2026-12-08：只读卡取值（面板与单测共用）：未提交草稿只作展示回退，不冒充已提交。
 */
import { describe, expect, it } from 'vitest'
import { readOnlyFormValues, readonlyFilterCurrentValues } from '@/utils/ai-panel-readonly-values'
import { importPreflightSubmission, isReadOnlyCard, isStartToolSubmitting } from '@/utils/blocks'
import type { ToolPart } from '@/types/ai'
import type { FormSpec } from '@/types/form-schema'
import type { ToolPreflight, ToolPreflightSummary } from '@/types/sse'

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

  it('已决取消/拒绝筛选卡不展示未提交草稿；GF 取消无快照不展示未提交草稿', () => {
    const draft = [{ defCode: 'CURRENCY', conditions: { code: 'CNY' } }]
    const authoritative = [{ defCode: 'CURRENCY', conditions: { code: 'USD' } }]
    const args = JSON.stringify({
      taskId: '7', currentValues: authoritative, schema: [], revision: '4', fingerprint: 'fp'
    })
    const cancelled = part({
      name: 'start_export', kind2: 'CONFIRM', status: 'cancelled', decision: 'cancel',
      requiresAction: false, args, exportFilterDraft: draft
    })
    expect(readonlyFilterCurrentValues(cancelled, undefined)).toEqual(authoritative)
    expect(readOnlyFormValues(part({
      name: 'generative_form', kind2: 'FRONTEND', status: 'cancelled', decision: 'cancel', requiresAction: false
    }), null)).toBeNull()
    expect(readOnlyFormValues(part({
      name: 'generative_form', kind2: 'FRONTEND', status: 'cancelled', decision: 'cancel', requiresAction: false
    }), {purpose: 'SELECT_DEFINITIONS', fields: []} as unknown as FormSpec))
      .toEqual({defCodes: []})
  })

  it('选择卡无任何草稿：显式空选，不落回 defaultValue 全选', () => {
    const spec = { purpose: 'SELECT_DEFINITIONS', fields: [] } as unknown as FormSpec

    expect(readOnlyFormValues(part({}), spec)).toEqual({ defCodes: [] })
  })
})

const validImportSubmission = {
  mode: 'EXCEL',
  defCodes: ['CURRENCY'],
  files: [{
    uploadFileId: 'upload-1',
    fileName: 'CURRENCY.xlsx',
    size: 12,
    type: 'UPLOAD',
    coveredDefCodes: ['CURRENCY']
  }],
  serverFiles: [{
    defCode: 'CURRENCY',
    fileName: 'CURRENCY.xlsx',
    fileType: 'UPLOAD',
    storageKey: 'storage-1'
  }]
}

function fullPreflight(extra: Record<string, unknown> = {}): ToolPreflight {
  return {
    target: {type: 'IMPORT'},
    impact: '开始导入预检',
    checks: [],
    reportHash: 'hash-1',
    ...extra
  } as ToolPreflight
}

function summaryPreflight(): ToolPreflightSummary {
  return {
    target: {type: 'IMPORT'},
    impact: '开始导入预检',
    configSummary: null,
    conditionSummary: null,
    publishMode: null
  }
}

describe('Task 4 · importPreflightSubmission 与提交三态判据', () => {
  it('完整 preflight 中合法 submission 经严格解析返回；非法/缺失/Summary 一律 null', () => {
    expect(importPreflightSubmission(fullPreflight({submission: validImportSubmission})))
      .toEqual(validImportSubmission)
    expect(importPreflightSubmission(fullPreflight({submission: {mode: 'EXCEL'}}))).toBeNull()
    expect(importPreflightSubmission(fullPreflight({submission: null}))).toBeNull()
    expect(importPreflightSubmission(fullPreflight())).toBeNull()
    expect(importPreflightSubmission(summaryPreflight())).toBeNull()
    expect(importPreflightSubmission(null)).toBeNull()
    expect(importPreflightSubmission(undefined)).toBeNull()
  })

  it('start_export 提前批准帧无快照保持原组件；写回权威快照后才只读', () => {
    const items = [{defCode: 'CURRENCY', conditions: {code: 'CNY'}}]
    const noSnapshot = part({
      name: 'start_export',
      kind2: 'CONFIRM',
      status: 'running',
      decision: 'approved',
      requiresAction: false,
      args: JSON.stringify({taskId: '7', items, currentValues: items, schema: [], revision: '4', fingerprint: 'fp'}),
      exportFilterDraft: items
    })
    expect(isStartToolSubmitting(noSnapshot)).toBe(true)
    expect(isReadOnlyCard(noSnapshot)).toBe(false)

    const withSnapshot = part({
      name: 'start_export',
      kind2: 'CONFIRM',
      status: 'running',
      decision: 'approved',
      requiresAction: false,
      args: noSnapshot.args,
      submittedValues: {taskId: '7', items, revision: '4', fingerprint: 'fp'}
    })
    expect(isStartToolSubmitting(withSnapshot)).toBe(false)
    expect(isReadOnlyCard(withSnapshot)).toBe(true)
  })

  it('已受理只读快照优先于本地草稿；提交中尚未受理时不写 submittedValues', () => {
    const draft = [{defCode: 'CURRENCY', conditions: {code: 'DRAFT'}}]
    const submitted = [{defCode: 'CURRENCY', conditions: {code: 'SUBMITTED'}}]
    const accepted = part({
      name: 'start_export',
      kind2: 'CONFIRM',
      status: 'running',
      decision: 'approved',
      requiresAction: false,
      exportFilterDraft: draft,
      submittedValues: {taskId: '7', items: submitted, revision: '4', fingerprint: 'fp'}
    })
    expect(readonlyFilterCurrentValues(accepted, {decision: 'approved', syncing: false})).toEqual(submitted)
    expect(accepted.submittedValues).toEqual({taskId: '7', items: submitted, revision: '4', fingerprint: 'fp'})
  })

  it('start_precheck 完整 preflight submission 视为有效快照；Summary/非法 submission 保持提交中', () => {
    const withPreflightSubmission = part({
      name: 'start_precheck',
      kind2: 'CONFIRM',
      status: 'running',
      decision: 'approved',
      requiresAction: false,
      args: '{"taskId":"7"}',
      preflight: fullPreflight({submission: validImportSubmission})
    })
    expect(isStartToolSubmitting(withPreflightSubmission)).toBe(false)
    expect(isReadOnlyCard(withPreflightSubmission)).toBe(true)

    const withSummary = part({
      name: 'start_precheck',
      kind2: 'CONFIRM',
      status: 'running',
      decision: 'approved',
      requiresAction: false,
      args: '{"taskId":"7"}',
      preflight: summaryPreflight()
    })
    expect(isStartToolSubmitting(withSummary)).toBe(true)
    expect(isReadOnlyCard(withSummary)).toBe(false)

    const withBadSubmission = part({
      name: 'start_precheck',
      kind2: 'CONFIRM',
      status: 'running',
      decision: 'approved',
      requiresAction: false,
      args: '{"taskId":"7"}',
      preflight: fullPreflight({submission: {mode: 'EXCEL'}})
    })
    expect(isStartToolSubmitting(withBadSubmission)).toBe(true)
    expect(isReadOnlyCard(withBadSubmission)).toBe(false)
  })

  it('REJECTED/CANCELLED/FAILED/UNKNOWN 仍走既有只读结果卡，不要求 submission', () => {
    const base = {
      name: 'start_export',
      kind2: 'CONFIRM' as const,
      args: JSON.stringify({taskId: '7', items: [], currentValues: [], schema: [], revision: '4', fingerprint: 'fp'}),
      requiresAction: false
    }
    expect(isReadOnlyCard(part({...base, status: 'rejected', decision: 'rejected'}))).toBe(true)
    expect(isReadOnlyCard(part({...base, status: 'cancelled', decision: 'cancel'}))).toBe(true)
    expect(isReadOnlyCard(part({...base, status: 'failed', decision: 'approved'}))).toBe(true)
    expect(isReadOnlyCard(part({...base, status: 'unknown', decision: 'approved'}))).toBe(true)
  })
})
