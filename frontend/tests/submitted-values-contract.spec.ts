import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { useAiStore } from '@/stores/ai'
import { exportFilterPendingOf, readOnlyStateOf } from '@/utils/blocks'
import { installIdentityFixture } from './ai-identity-fixture'
import type { AiHistoryMessage, ChatMessage, ToolPart } from '@/types/ai'

const api = vi.hoisted(() => ({
  history: vi.fn(),
  runsCurrent: vi.fn(),
  getContext: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))

beforeEach(() => {
  sessionStorage.clear()
  localStorage.clear()
  setActivePinia(createPinia())
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.runsCurrent.mockResolvedValue({
    found: false,
    runId: null,
    snapshotStatus: null,
    pendingEntries: [],
    unresolvedExternal: [],
    awaitingExternal: false,
    archiveMaxSeq: '0'
  })
  api.getContext.mockResolvedValue({ source: 'none' })
  installIdentityFixture()
})

interface HistoryFormCase {
  readonly toolCallId: string
  readonly kind: string
  readonly submittedValues?: string
  readonly responseData: string
  /** 缺省 `generative_form`；非 GF 的前端工具用于锁定"历史不再旁路回读"的边界。 */
  readonly name?: string
  /** 缺省 `FRONTEND_RESULT`（成功终态）。 */
  readonly status?: string
  /** 缺省不写 outcome（段状态由 status 派生为 succeeded）。 */
  readonly outcome?: string
  readonly decision?: string
  /** 工具入参（缺省 `{}`）。 */
  readonly args?: string
  readonly preflight?: Record<string, unknown>
  readonly userTextCode?: string
}

/** 一条 ASSISTANT（带 toolCallStates）+ 一条 TOOL（原文）的最小历史片段。 */
function formHistory(toolCase: HistoryFormCase): AiHistoryMessage[] {
  const name = toolCase.name ?? 'generative_form'
  const status = toolCase.status ?? 'FRONTEND_RESULT'
  return [
    { type: 'USER', text: '提交表单' },
    {
      type: 'ASSISTANT',
      text: '',
      toolCalls: [{ id: toolCase.toolCallId, name, arguments: toolCase.args ?? '{}' }],
      segments: [{ kind: 'tool', toolCallId: toolCase.toolCallId, seq: '0' }],
      toolCallStates: {
        [toolCase.toolCallId]: {
          status,
          kind: toolCase.kind,
          submittedValues: toolCase.submittedValues,
          ...(toolCase.outcome !== undefined ? { outcome: toolCase.outcome } : {}),
          ...(toolCase.decision !== undefined ? { decision: toolCase.decision } : {}),
          ...(toolCase.preflight !== undefined ? { preflight: toolCase.preflight as never } : {}),
          ...(toolCase.userTextCode !== undefined ? { userTextCode: toolCase.userTextCode } : {})
        }
      }
    },
    {
      type: 'TOOL',
      text: '',
      toolResponses: [{
        id: toolCase.toolCallId,
        name,
        responseData: toolCase.responseData
      }]
    }
  ]
}

function toolPart(messages: ChatMessage[], toolCallId: string): ToolPart {
  const part = messages
    .flatMap((message) => message.parts)
    .find((item): item is ToolPart => item.kind === 'tool' && item.toolCallId === toolCallId)
  expect(part, `历史里缺少工具段 ${toolCallId}`).toBeTruthy()
  return part as ToolPart
}

describe('submittedValues 契约：历史回读只收 JSON 对象', () => {
  it('JSON 对象结果回填解析后的提交值', () => {
    const store = useAiStore()
    const raw = '{"region":"HB","compress":true}'

    const part = toolPart(
      store.buildHistoryMessages(formHistory({
        toolCallId: 'g-obj',
        kind: 'FRONTEND',
        submittedValues: raw,
        responseData: raw
      })),
      'g-obj'
    )

    expect(part.submittedValues).toEqual({ region: 'HB', compress: true })
  })

  it('普通文本结果不写提交值且不抛异常', () => {
    const store = useAiStore()

    const part = toolPart(
      store.buildHistoryMessages(formHistory({
        toolCallId: 'g-text',
        kind: 'FRONTEND',
        submittedValues: '已提交：导出范围 华北',
        responseData: '已提交：导出范围 华北'
      })),
      'g-text'
    )

    expect(part.submittedValues).toBeUndefined()
  })

  it('坏 JSON 结果不写提交值', () => {
    const store = useAiStore()

    const part = toolPart(
      store.buildHistoryMessages(formHistory({
        toolCallId: 'g-bad',
        kind: 'FRONTEND',
        submittedValues: '{"region":',
        responseData: '{"region":'
      })),
      'g-bad'
    )

    expect(part.submittedValues).toBeUndefined()
  })

  it('JSON 数组结果不写提交值', () => {
    const store = useAiStore()

    const part = toolPart(
      store.buildHistoryMessages(formHistory({
        toolCallId: 'g-array',
        kind: 'FRONTEND',
        submittedValues: '[{"region":"HB"}]',
        responseData: '[{"region":"HB"}]'
      })),
      'g-array'
    )

    expect(part.submittedValues).toBeUndefined()
  })

  it('JSON 标量结果不写提交值', () => {
    const store = useAiStore()
    const messages = store.buildHistoryMessages([
      ...formHistory({
        toolCallId: 'g-str',
        kind: 'FRONTEND',
        submittedValues: '"HB"',
        responseData: '"HB"'
      }),
      ...formHistory({
        toolCallId: 'g-num',
        kind: 'FRONTEND',
        submittedValues: '42',
        responseData: '42'
      }),
      ...formHistory({
        toolCallId: 'g-bool',
        kind: 'FRONTEND',
        submittedValues: 'true',
        responseData: 'true'
      }),
      ...formHistory({
        toolCallId: 'g-null',
        kind: 'FRONTEND',
        submittedValues: 'null',
        responseData: 'null'
      })
    ])

    expect(toolPart(messages, 'g-str').submittedValues).toBeUndefined()
    expect(toolPart(messages, 'g-num').submittedValues).toBeUndefined()
    expect(toolPart(messages, 'g-bool').submittedValues).toBeUndefined()
    expect(toolPart(messages, 'g-null').submittedValues).toBeUndefined()
  })

  it('非 FRONTEND 条目的提交值不进入工具段', () => {
    const store = useAiStore()

    const part = toolPart(
      store.buildHistoryMessages(formHistory({
        toolCallId: 'c-confirm',
        kind: 'CONFIRM',
        submittedValues: '{"taskId":3}',
        responseData: '{"taskId":3}'
      })),
      'c-confirm'
    )

    expect(part.submittedValues).toBeUndefined()
  })

  it('原文保留：resultText 与 responseData 不被改写或迁移', () => {
    const store = useAiStore()
    const objectRaw = '{"region":"HB"}'
    const textRaw = '已提交：导出范围 华北'
    const inputs = [
      formHistory({ toolCallId: 'g-raw-obj', kind: 'FRONTEND', submittedValues: objectRaw, responseData: objectRaw }),
      formHistory({ toolCallId: 'g-raw-text', kind: 'FRONTEND', submittedValues: textRaw, responseData: textRaw })
    ]

    const messages = store.buildHistoryMessages(inputs.flat())

    expect(toolPart(messages, 'g-raw-obj').result).toBe(objectRaw)
    expect(toolPart(messages, 'g-raw-text').result).toBe(textRaw)
    const stateOfObject = (inputs[0]![1] as {
      toolCallStates?: Record<string, { submittedValues?: string }>
    }).toolCallStates?.['g-raw-obj']
    const stateOfText = (inputs[1]![1] as {
      toolCallStates?: Record<string, { submittedValues?: string }>
    }).toolCallStates?.['g-raw-text']
    expect(stateOfObject?.submittedValues).toBe(objectRaw)
    expect(stateOfText?.submittedValues).toBe(textRaw)
  })

  it('已受理终态（failed/blocked/unknown）保留对象提交值；取消/拒绝不写', () => {
    const store = useAiStore()
    const raw = '{"region":"HB"}'
    const messages = store.buildHistoryMessages([
      ...formHistory({
        toolCallId: 'g-failed',
        kind: 'FRONTEND',
        status: 'FRONTEND_RESULT',
        outcome: 'failed',
        submittedValues: raw,
        responseData: raw
      }),
      ...formHistory({
        toolCallId: 'g-blocked',
        kind: 'FRONTEND',
        status: 'FRONTEND_RESULT',
        outcome: 'blocked',
        submittedValues: raw,
        responseData: raw
      }),
      ...formHistory({
        toolCallId: 'g-unknown',
        kind: 'FRONTEND',
        status: 'FRONTEND_RESULT',
        outcome: 'unknown',
        submittedValues: raw,
        responseData: raw
      }),
      ...formHistory({
        toolCallId: 'g-cancelled',
        kind: 'FRONTEND',
        status: 'CANCELLED',
        outcome: 'cancelled',
        submittedValues: raw,
        responseData: raw
      }),
      ...formHistory({
        toolCallId: 'g-rejected',
        kind: 'FRONTEND',
        status: 'REJECTED',
        outcome: 'rejected',
        submittedValues: raw,
        responseData: raw
      })
    ])

    // 批次2：后端已受理的 failed/blocked/unknown 保留权威提交值；取消/拒绝不写
    expect(toolPart(messages, 'g-failed').submittedValues).toEqual({ region: 'HB' })
    expect(toolPart(messages, 'g-blocked').submittedValues).toEqual({ region: 'HB' })
    expect(toolPart(messages, 'g-unknown').submittedValues).toEqual({ region: 'HB' })
    expect(toolPart(messages, 'g-cancelled').submittedValues).toBeUndefined()
    expect(toolPart(messages, 'g-rejected').submittedValues).toBeUndefined()
    expect(toolPart(messages, 'g-failed').result).toBe(raw)
  })

  it('非 generative_form 的前端工具对象结果不写提交值', () => {
    const store = useAiStore()
    const raw = '{"page":"tasks"}'

    const part = toolPart(
      store.buildHistoryMessages(formHistory({
        toolCallId: 'n-obj',
        kind: 'FRONTEND',
        name: 'navigate_to',
        submittedValues: raw,
        responseData: raw
      })),
      'n-obj'
    )

    // 历史不再旁路回读：与帧路径一致，只有生成式表单的结果才是提交值
    expect(part.submittedValues).toBeUndefined()
  })

  it('历史不回读其他 CONFIRM 的提交值；无筛选参数的 CONFIRM 只读态走决策分支', () => {
    const store = useAiStore()
    const messages = store.buildHistoryMessages([
      ...formHistory({
        toolCallId: 'g-ok',
        kind: 'FRONTEND',
        submittedValues: '{"region":"HB"}',
        responseData: '{"region":"HB"}'
      }),
      ...formHistory({
        toolCallId: 'c-export',
        kind: 'CONFIRM',
        name: 'create_task',
        status: 'EXECUTED',
        outcome: 'ok',
        decision: 'approved',
        submittedValues: '{"taskId":3}',
        responseData: '{"taskId":3}'
      })
    ])
    const form = toolPart(messages, 'g-ok')
    const confirm = toolPart(messages, 'c-export')

    // 只读卡/表单只读态：GF 成功走 submitted（值来自 submittedValues 反序列化）
    expect(readOnlyStateOf(form)).toBe('submitted')
    // 历史写入面按 kind 门：其他 CONFIRM 载荷里的 submittedValues 不进段（不是消费面结论）
    expect(confirm.submittedValues).toBeUndefined()
    // 无筛选参数的 CONFIRM 走决策分支（exportFilterPendingOf === null）
    expect(exportFilterPendingOf(confirm)).toBeNull()
    expect(readOnlyStateOf(confirm)).toBe('approved')
  })

  it('start_export CONFIRM 在 EXECUTED/ok 时回填提交值', () => {
    const store = useAiStore()
    const raw = JSON.stringify({
      taskId: '610',
      items: [{defCode: 'MERP_HTAX_SS_140', conditions: {taxCalcCommunityCode: ['0021']}}],
      revision: '2',
      fingerprint: 'sha256:abc'
    })
    const part = toolPart(
      store.buildHistoryMessages(formHistory({
        toolCallId: 'c-export-executed',
        kind: 'CONFIRM',
        name: 'start_export',
        status: 'EXECUTED',
        outcome: 'ok',
        decision: 'approved',
        submittedValues: raw,
        responseData: '导出作业已启动（作业 #481）'
      })),
      'c-export-executed'
    )

    expect(part.submittedValues).toEqual(JSON.parse(raw))
  })

  it('start_export CONFIRM 在 APPROVED/running 时回填提交值', () => {
    const store = useAiStore()
    const raw = JSON.stringify({
      taskId: '610',
      items: [{defCode: 'MERP_HTAX_SS_140', conditions: {taxCalcCommunityCode: ['0021']}}],
      revision: '2',
      fingerprint: 'sha256:abc'
    })
    const part = toolPart(
      store.buildHistoryMessages(formHistory({
        toolCallId: 'c-export-approved',
        kind: 'CONFIRM',
        name: 'start_export',
        status: 'APPROVED',
        decision: 'approved',
        submittedValues: raw,
        responseData: '导出作业已启动（作业 #481）'
      })),
      'c-export-approved'
    )

    expect(part.submittedValues).toEqual(JSON.parse(raw))
  })

  it('其他 CONFIRM 的提交值仍不进入工具段', () => {
    const store = useAiStore()
    const raw = '{"taskId":3}'

    const part = toolPart(
      store.buildHistoryMessages(formHistory({
        toolCallId: 'c-other-confirm',
        kind: 'CONFIRM',
        name: 'create_task',
        status: 'APPROVED',
        decision: 'approved',
        submittedValues: raw,
        responseData: raw
      })),
      'c-other-confirm'
    )

    expect(part.submittedValues).toBeUndefined()
  })

  it('start_export 的筛选卡只读态消费已有段上的提交值', () => {
    const filterArgs = JSON.stringify({
      taskId: '7',
      revision: '3',
      fingerprint: 'fp-1',
      schema: [],
      currentValues: []
    })
    const base: ToolPart = {
      kind: 'tool',
      seg: 0,
      toolCallId: 'c-filter',
      name: 'start_export',
      kind2: 'CONFIRM',
      status: 'pending',
      args: filterArgs,
      requiresAction: false
    }
    const withValues: ToolPart = {...base, submittedValues: {region: 'HB'}}
    const withoutValues: ToolPart = {...base, toolCallId: 'c-filter-empty'}

    // 带筛选参数 ⇒ 走 exportFilterPendingOf 分支，之后 formReadOnlyState 仍会读 submittedValues
    expect(exportFilterPendingOf(withValues)).not.toBeNull()
    expect(readOnlyStateOf(withValues)).toBe('submitted')
    // 同一筛选卡上没有段值时不是 submitted —— 证明上面的结论来自 submittedValues 而非恒真
    expect(readOnlyStateOf(withoutValues)).toBe('expired')
  })
})

/** start_precheck 的导入提交值：仅 APPROVED / EXECUTED+ok 且严格白名单形状才回填。 */
function importSubmissionValue(): Record<string, unknown> {
  return {
    mode: 'EXCEL',
    defCodes: ['COUNTRY'],
    files: [{
      uploadFileId: 'upload-1',
      fileName: 'COUNTRY.xlsx',
      size: 12,
      type: 'xlsx',
      coveredDefCodes: ['COUNTRY']
    }],
    serverFiles: [{
      defCode: 'COUNTRY',
      fileName: 'COUNTRY.xlsx',
      fileType: 'UPLOAD',
      storageKey: 'storage-country'
    }]
  }
}

describe('submittedValues 契约：start_precheck 导入提交值', () => {
  it('APPROVED/running 时回填导入提交值', () => {
    const store = useAiStore()
    const raw = JSON.stringify(importSubmissionValue())
    const part = toolPart(
      store.buildHistoryMessages(formHistory({
        toolCallId: 'c-import-approved',
        kind: 'CONFIRM',
        name: 'start_precheck',
        status: 'APPROVED',
        decision: 'approved',
        submittedValues: raw,
        responseData: '预检作业已启动'
      })),
      'c-import-approved'
    )

    expect(part.submittedValues).toEqual(importSubmissionValue())
  })

  it('EXECUTED/ok 时回填导入提交值', () => {
    const store = useAiStore()
    const raw = JSON.stringify(importSubmissionValue())
    const part = toolPart(
      store.buildHistoryMessages(formHistory({
        toolCallId: 'c-import-executed',
        kind: 'CONFIRM',
        name: 'start_precheck',
        status: 'EXECUTED',
        outcome: 'ok',
        decision: 'approved',
        submittedValues: raw,
        responseData: '预检作业已启动（作业 #88）'
      })),
      'c-import-executed'
    )

    expect(part.submittedValues).toEqual(importSubmissionValue())
  })

  it('坏形状（缺字段/坏数组/禁止字段/错误类型/覆盖不一致）一律不恢复', () => {
    const store = useAiStore()
    const base = importSubmissionValue()
    const variants: Array<Record<string, unknown>> = [
      {...base, serverFiles: undefined},
      {...base, files: 'not-array'},
      {...base, contentBase64: 'AAAA'},
      {...base, files: [{...(base as {files: Array<Record<string, unknown>>}).files[0], unmatchedFiles: ['ghost.xlsx']}]},
      {...base, files: [{...(base as {files: Array<Record<string, unknown>>}).files[0], status: 'UPLOADING'}]},
      {...base, files: [{...(base as {files: Array<Record<string, unknown>>}).files[0], size: '12'}]},
      {...base, files: [{...(base as {files: Array<Record<string, unknown>>}).files[0], coveredDefCodes: ['OTHER']}]},
      {...base, mode: 'RAR'},
      {...base, defCodes: ['COUNTRY', 'COUNTRY']}
    ]
    variants.forEach((variant, index) => {
      const part = toolPart(
        store.buildHistoryMessages(formHistory({
          toolCallId: `c-import-bad-${index}`,
          kind: 'CONFIRM',
          name: 'start_precheck',
          status: 'APPROVED',
          decision: 'approved',
          submittedValues: JSON.stringify(variant),
          responseData: '预检作业已启动'
        })),
        `c-import-bad-${index}`
      )
      expect(part.submittedValues, `bad variant ${index}`).toBeUndefined()
    })
  })

  it('坏 JSON 与非批准/执行态不恢复导入提交值', () => {
    const store = useAiStore()
    const rejected = toolPart(
      store.buildHistoryMessages(formHistory({
        toolCallId: 'c-import-rejected',
        kind: 'CONFIRM',
        name: 'start_precheck',
        status: 'REJECTED',
        decision: 'rejected',
        submittedValues: JSON.stringify(importSubmissionValue()),
        responseData: '用户拒绝了该操作'
      })),
      'c-import-rejected'
    )
    const broken = toolPart(
      store.buildHistoryMessages(formHistory({
        toolCallId: 'c-import-broken',
        kind: 'CONFIRM',
        name: 'start_precheck',
        status: 'APPROVED',
        decision: 'approved',
        submittedValues: '{"mode":"EXCEL"',
        responseData: '预检作业已启动'
      })),
      'c-import-broken'
    )

    expect(rejected.submittedValues).toBeUndefined()
    expect(broken.submittedValues).toBeUndefined()
  })

  it('其它 CONFIRM 不消费导入提交值形状', () => {
    const store = useAiStore()
    const part = toolPart(
      store.buildHistoryMessages(formHistory({
        toolCallId: 'c-other-import',
        kind: 'CONFIRM',
        name: 'create_task',
        status: 'APPROVED',
        decision: 'approved',
        submittedValues: JSON.stringify(importSubmissionValue()),
        responseData: '已创建任务'
      })),
      'c-other-import'
    )

    expect(part.submittedValues).toBeUndefined()
  })
})

describe('批次2 · 已受理提交值兜底与未受理/失效不写值', () => {
  const exportArgs = JSON.stringify({
    taskId: '7',
    items: [{defCode: 'MERP_HTAX_SS_140', conditions: {taxCalcCommunityCode: ['0021']}}],
    revision: '3',
    fingerprint: 'fp-3',
    schema: [],
    currentValues: []
  })
  const expectedExport = {
    taskId: '7',
    items: [{defCode: 'MERP_HTAX_SS_140', conditions: {taxCalcCommunityCode: ['0021']}}],
    revision: '3',
    fingerprint: 'fp-3'
  }

  it('start_export 已受理 failed/blocked/unknown 用批准后 arguments 保留提交值', () => {
    const store = useAiStore()
    const outcomes = ['failed', 'blocked', 'unknown'] as const
    const messages = store.buildHistoryMessages(outcomes.flatMap((outcome) => formHistory({
      toolCallId: `e-${outcome}`,
      kind: 'CONFIRM',
      name: 'start_export',
      status: 'EXECUTED',
      outcome,
      decision: 'approved',
      args: exportArgs,
      responseData: '执行未成功'
    })))

    for (const outcome of outcomes) {
      expect(toolPart(messages, `e-${outcome}`).submittedValues).toEqual(expectedExport)
    }
  })

  it('start_export 未受理（PENDING / 预批准 BLOCKED）不得把 arguments 当提交值', () => {
    const store = useAiStore()
    const messages = store.buildHistoryMessages([
      ...formHistory({
        toolCallId: 'e-pending', kind: 'CONFIRM', name: 'start_export',
        status: 'PENDING', args: exportArgs, responseData: ''
      }),
      ...formHistory({
        toolCallId: 'e-blocked', kind: 'CONFIRM', name: 'start_export',
        status: 'BLOCKED', outcome: 'blocked', args: exportArgs, responseData: '未执行'
      })
    ])

    expect(toolPart(messages, 'e-pending').submittedValues).toBeUndefined()
    expect(toolPart(messages, 'e-blocked').submittedValues).toBeUndefined()
  })

  it('mismatch 结算的 start_export 不写提交值', () => {
    const store = useAiStore()
    const messages = store.buildHistoryMessages(formHistory({
      toolCallId: 'e-mismatch', kind: 'CONFIRM', name: 'start_export',
      status: 'EXECUTED', outcome: 'ok', decision: 'approved', args: exportArgs,
      userTextCode: 'TASK_CONTEXT_MISMATCH', responseData: '已失效'
    }))

    expect(toolPart(messages, 'e-mismatch').submittedValues).toBeUndefined()
  })

  it('start_precheck 已受理 failed 保留 preflight.submission；预批准 pending 不写', () => {
    const store = useAiStore()
    const submission = importSubmissionValue()
    const messages = store.buildHistoryMessages([
      ...formHistory({
        toolCallId: 'p-failed', kind: 'CONFIRM', name: 'start_precheck',
        status: 'EXECUTED', outcome: 'failed', decision: 'approved',
        preflight: {submission}, responseData: '预检失败'
      }),
      ...formHistory({
        toolCallId: 'p-pending', kind: 'CONFIRM', name: 'start_precheck',
        status: 'PENDING', preflight: {submission}, responseData: ''
      })
    ])

    expect(toolPart(messages, 'p-failed').submittedValues).toEqual(submission)
    expect(toolPart(messages, 'p-pending').submittedValues).toBeUndefined()
  })
})

describe('Task 2 · 临时引用候选不得恢复为导入提交值', () => {
  it('带 attempt + 临时 files、无 serverFiles 的候选不会被当作 start_precheck 提交快照恢复', () => {
    const store = useAiStore()
    const candidate = {
      attempt: 'attempt-temp-1',
      mode: 'EXCEL',
      defCodes: ['COUNTRY'],
      files: [{
        uploadFileId: 'temp-country',
        fileName: 'COUNTRY.xlsx',
        size: 12,
        type: 'xlsx',
        coveredDefCodes: ['COUNTRY']
      }]
    }
    const messages = store.buildHistoryMessages([
      ...formHistory({
        toolCallId: 'p-temp-submitted', kind: 'CONFIRM', name: 'start_precheck',
        status: 'APPROVED', decision: 'approved',
        submittedValues: JSON.stringify(candidate), preflight: {submission: candidate},
        responseData: '预检作业已启动'
      }),
      ...formHistory({
        toolCallId: 'p-temp-failed', kind: 'CONFIRM', name: 'start_precheck',
        status: 'EXECUTED', outcome: 'failed', decision: 'approved',
        preflight: {submission: candidate}, responseData: '预检失败'
      })
    ])

    expect(toolPart(messages, 'p-temp-submitted').submittedValues).toBeUndefined()
    expect(toolPart(messages, 'p-temp-failed').submittedValues).toBeUndefined()
  })
})
