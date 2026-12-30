/**
 * 对话时序包 批4④（A5' 折叠规则本体）→ R-154 #13+14（用户直裁「彻底拆除」组壳）：`utils/blocks.ts` 纯函数锁。
 *
 * R-154 后口径（裁决依据 = 用户直裁，非调研建议）：
 * - groupParts 每段恒成一个 Block（恒 1 段），不再相邻合并成组；`bare` 概念与 blockHeader 随壳退役；
 * - defaultExpanded 重定义：唯 requiresAction 强制展开，其余（reason 非空 / pending / running / reasoning）一律默认折叠；
 * - isBlockExpanded 三态不变：requiresAction 强制展开 > manual 显式值 > defaultExpanded。
 */
import { describe, expect, it } from 'vitest'
import type { MessagePart, ReasoningPart, ToolPart, ToolRunStatus } from '@/types/ai'
import { applyLocale } from '@/locales'
import { localizedCardFieldValue } from '@/utils/card-content'
import {
  MASKED_VALUE,
  argRows,
  cardStatusOf,
  cardTypeOf,
  createTaskSummaryRows,
  formSpecOf,
  groupParts,
  hasConditionContent,
  hasToolBody,
  isBlankText,
  isConditionShape,
  isReadOnlyCard,
  parsePublishConflicts,
  readableValue,
  readOnlyStateOf,
  reasonHeadline,
  isBlockExpanded,
  submitRows,
  type CardTone
} from '@/utils/blocks'

let seq = 0
function makeTool(overrides: Partial<ToolPart> = {}): ToolPart {
  seq += 1
  return {
    kind: 'tool',
    seg: seq,
    toolCallId: `tc-${seq}`,
    name: 'probe.tool',
    kind2: 'BACKEND',
    status: 'succeeded',
    requiresAction: false,
    ...overrides
  } as ToolPart
}

function makeReasoning(text = '想了一下', overrides: Partial<ReasoningPart> = {}): ReasoningPart {
  seq += 1
  return { kind: 'reasoning', seg: seq, text, streaming: false, ...overrides } as ReasoningPart
}

function exportFilterArgs(): string {
  return JSON.stringify({
    taskId: '673',
    revision: '2',
    fingerprint: 'fp-1',
    schema: [],
    currentValues: []
  })
}

function makeText(text: string, overrides: Partial<MessagePart> = {}): MessagePart {
  seq += 1
  return { kind: 'text', seg: seq, text, streaming: false, ...overrides } as MessagePart
}

describe("R-154 #13+14 groupParts：每段一卡（组壳拆除）", () => {
  it('TS-1① [text, tool, tool, text] ⇒ 正文 + 两个独立单卡块 + 正文，段序与块序一致', () => {
    const t1 = makeText('前文')
    const a = makeTool({ toolCallId: 'a' })
    const b = makeTool({ toolCallId: 'b' })
    const t2 = makeText('后文')
    const blocks = groupParts([t1, a, b, t2], 'msg-1')
    expect(blocks.map((block) => block.kind)).toEqual(['text', 'activity', 'activity', 'text'])
    expect(blocks[1].parts.map((p) => (p.kind === 'tool' ? p.toolCallId : p.kind))).toEqual(['a'])
    expect(blocks[2].parts.map((p) => (p.kind === 'tool' ? p.toolCallId : p.kind))).toEqual(['b'])
    // 每块恒 1 段
    expect(blocks.every((block) => block.parts.length === 1)).toBe(true)
  })

  it('TS-1② [tool, text, tool] ⇒ 被正文隔开的工具各成一卡（两个 activity 块）', () => {
    const blocks = groupParts([makeTool({ toolCallId: 'a' }), makeText('隔断'), makeTool({ toolCallId: 'b' })], 'msg-1')
    expect(blocks.filter((b) => b.kind === 'activity')).toHaveLength(2)
    expect(blocks.map((b) => b.kind)).toEqual(['activity', 'text', 'activity'])
  })

  it('TS-1③ [tool] 单段 ⇒ 恰好一个 activity 块（单卡不再区分 bare/组壳）', () => {
    const blocks = groupParts([makeTool({ toolCallId: 'solo' })], 'msg-1')
    expect(blocks).toHaveLength(1)
    expect(blocks[0].kind).toBe('activity')
    expect(blocks[0].parts).toHaveLength(1)
  })

  it('TS-1④ [reasoning, reasoning] ⇒ 两段各自成卡且均默认折叠（R-154：reasoning 不再成组）', () => {
    const blocks = groupParts([makeReasoning('想一'), makeReasoning('想二')], 'msg-1')
    expect(blocks).toHaveLength(2)
    expect(blocks.every((b) => b.defaultExpanded === false)).toBe(true)
    expect(blocks[0].id).toBe('msg-1:reasoning-' + blocks[0].parts[0].seg)
  })

  it("TS-1⑤ 任何 Block 成员 kind !== 'text'（正文永不进 activity 块；相邻混合段各成单卡）", () => {
    const blocks = groupParts([
      makeText('头'),
      makeTool({ toolCallId: 'a' }),
      makeReasoning('组内思考'),
      makeTool({ toolCallId: 'b' }),
      makeText('尾')
    ], 'msg-1')
    for (const block of blocks) {
      for (const member of block.parts) {
        expect(member.kind === 'text' ? block.kind === 'text' : true).toBe(true)
      }
    }
    // R-154：tool/reasoning/tool 不再合并 —— 三个独立单卡块，序保持
    const activity = blocks.filter((b) => b.kind === 'activity')
    expect(activity).toHaveLength(3)
    expect(activity.map((b) => b.parts[0].kind)).toEqual(['tool', 'reasoning', 'tool'])
  })

  it('TS-1⑥ blockId 稳定性：新增相邻工具段后既有卡 id 不变（D5：业务稳定 id，禁下标）', () => {
    const a = makeTool({ toolCallId: 'a', status: 'running' })
    const b = makeTool({ toolCallId: 'b' })
    const first = groupParts([a, b], 'msg-1')
    expect(first.map((block) => block.id)).toEqual(['msg-1:a', 'msg-1:b'])
    // 后续帧又来了第三个工具（位置相邻）——前两卡 id 不变，新卡取自己成员 id
    const c = makeTool({ toolCallId: 'c' })
    const second = groupParts([a, b, c], 'msg-1')
    expect(second.map((block) => block.id)).toEqual(['msg-1:a', 'msg-1:b', 'msg-1:c'])
  })

  it(' rulings 空正文段不渲染也不成块（相邻工具各成一卡）', () => {
    const blocks = groupParts([
      makeTool({ toolCallId: 'a' }),
      makeText(''),
      makeTool({ toolCallId: 'b' })
    ], 'msg-1')
    expect(blocks).toHaveLength(2)
    expect(blocks.map((block) => block.parts[0].kind)).toEqual(['tool', 'tool'])
  })
})

describe('R-154 defaultExpanded 重定义（唯 requiresAction 强制展开，其余默认折叠）', () => {
  it('TS-1⑦ requiresAction 卡强制展开：defaultExpanded=true，且 isBlockExpanded 手动收起不生效', () => {
    const blocks = groupParts([makeTool({ toolCallId: 'hitl', requiresAction: true, status: 'pending' })], 'msg-1')
    expect(blocks[0].defaultExpanded).toBe(true)
    expect(isBlockExpanded(blocks[0], undefined)).toBe(true)
    expect(isBlockExpanded(blocks[0], false)).toBe(true)
    expect(isBlockExpanded(blocks[0], true)).toBe(true)
  })

  it('R-154：成员段 reason 非空 ⇒ 仍默认折叠（原 D-C1 档随四档判定序退役）；手动展开可达', () => {
    const reasoned = groupParts([makeTool({ toolCallId: 'r', reason: '取消回灌未送达（网络异常）' })], 'msg-1')
    expect(reasoned[0].defaultExpanded).toBe(false)
    expect(isBlockExpanded(reasoned[0], undefined)).toBe(false)
    expect(isBlockExpanded(reasoned[0], true)).toBe(true)
  })

  it('R-154：进行中工具段（pending/running）⇒ 默认折叠（状态 tag 在折叠单行即可辨识）', () => {
    expect(groupParts([makeTool({ toolCallId: 'p', status: 'pending' })], 'msg-1')[0].defaultExpanded).toBe(false)
    expect(groupParts([makeTool({ toolCallId: 'r', status: 'running' })], 'msg-1')[0].defaultExpanded).toBe(false)
  })

  it('TS-1⑨ 手动展开后不得被自动折叠：defaultExpanded=false 的卡，manual=true ⇒ 展开', () => {
    const blocks = groupParts([makeTool({ toolCallId: 'done', status: 'succeeded' })], 'msg-1')
    expect(blocks[0].defaultExpanded).toBe(false)
    expect(isBlockExpanded(blocks[0], true)).toBe(true)
  })

  it('TS-1⑩ 手动收起后不得被自动打开：requiresAction 卡手动收起不生效；普通卡 manual=false ⇒ 收起', () => {
    const hitl = groupParts([makeTool({ toolCallId: 'hitl', requiresAction: true, status: 'pending' })], 'msg-1')[0]
    expect(isBlockExpanded(hitl, false)).toBe(true)
    const run = groupParts([makeTool({ toolCallId: 'run', status: 'running' })], 'msg-1')[0]
    expect(isBlockExpanded(run, false)).toBe(false)
  })

  it('判定序：requiresAction 卡与相邻终态卡各自独立成卡、各自判定（不再合并取最高档）', () => {
    const blocks = groupParts([
      makeTool({ toolCallId: 'hitl', requiresAction: true, status: 'pending' }),
      makeTool({ toolCallId: 'done', status: 'succeeded' })
    ], 'msg-1')
    // R-154：每段一卡 —— 两张独立卡，requiresAction 强制展开、终态卡默认折叠
    expect(blocks).toHaveLength(2)
    expect(blocks[0].defaultExpanded).toBe(true)
    expect(blocks[1].defaultExpanded).toBe(false)
  })
})

describe('R-154 D-C9 兼容面：多 requiresAction 段（每段天然独立成卡）', () => {
  it('同一消息 2 个 requiresAction 段（相邻）⇒ 2 张独立卡，均强制展开', () => {
    const blocks = groupParts([
      makeTool({ toolCallId: 'p1', requiresAction: true, status: 'pending', kind2: 'CONFIRM' }),
      makeTool({ toolCallId: 'p2', requiresAction: true, status: 'pending', kind2: 'CONFIRM' })
    ], 'msg-1')
    expect(blocks).toHaveLength(2)
    expect(blocks.every((b) => b.parts.length === 1)).toBe(true)
    expect(blocks.every((b) => b.defaultExpanded)).toBe(true)
    expect(blocks.map((b) => b.id).sort()).toEqual(['msg-1:p1', 'msg-1:p2'])
  })
})

describe('R-154 收口修 F1/F2 兼容面：跨消息 blockId 命名空间 + 单卡键稳定（红队 M-1 / m-4）', () => {
  it('F2① 跨消息 reasoning 同 seg ⇒ blockId 不碰撞：消息 A 展开不联动消息 B（expandedBlocks 不串味）', () => {
    // seg 逐消息自 0 起（parts.ts nextSeg）——两消息各持 reasoning@seg:0，block.id 靠消息命名空间前缀区分
    const blocksA = groupParts([makeReasoning('想A', { seg: 0 })], 'msg-A')
    const blocksB = groupParts([makeReasoning('想B', { seg: 0 })], 'msg-B')
    expect(blocksA).toHaveLength(1)
    expect(blocksB).toHaveLength(1)
    expect(blocksA[0].id).not.toBe(blocksB[0].id)
    // 串味复现面：消息 A 的展开写入 expandedBlocks 后，消息 B 同 seg 卡不得被联动展开
    const expandedBlocks: Record<string, boolean> = {}
    expandedBlocks[blocksA[0].id] = true
    expect(isBlockExpanded(blocksA[0], expandedBlocks[blocksA[0].id])).toBe(true)
    expect(isBlockExpanded(blocksB[0], expandedBlocks[blocksB[0].id])).toBe(false)
  })

  it('F2② 改判（R-154 单卡化）：requiresAction 翻转前后均为独立单卡，blockId 稳定（不再重并换代）', () => {
    const x = makeTool({ toolCallId: 'call_X', status: 'succeeded' })
    const a = makeTool({ toolCallId: 'call_A', requiresAction: true, status: 'pending' })
    const y = makeTool({ toolCallId: 'call_Y', status: 'succeeded' })
    const before = groupParts([x, a, y], 'msg-1')
    // 每段一卡：3 张独立卡，id = 各成员 toolCallId
    expect(before.map((b) => b.id)).toEqual(['msg-1:call_X', 'msg-1:call_A', 'msg-1:call_Y'])
    // 决议：requiresAction 翻回 false（终态）⇒ 卡集合与 id 均不变（单卡无重并）；该卡回落默认折叠
    const decided = { ...a, requiresAction: false, status: 'cancelled' as const }
    const after = groupParts([x, decided, y], 'msg-1')
    expect(after.map((b) => b.id)).toEqual(['msg-1:call_X', 'msg-1:call_A', 'msg-1:call_Y'])
    const decidedBlock = after.find((b) => b.id === 'msg-1:call_A')!
    expect(decidedBlock.defaultExpanded).toBe(false)
    expect(isBlockExpanded(decidedBlock, undefined)).toBe(false)
    // 手动展开记录随稳定 id 存续：决议前用户对 call_A 卡的展开，决议后仍生效（与旧组壳键换代语义不同，单卡化后的确定性口径）
    expect(isBlockExpanded(decidedBlock, true)).toBe(true)
  })
})

describe('S6 批1：回执独立块退役（groupParts 不再派生第二块）+ 只读态/行数判据', () => {
  it('已决 CONFIRM 段 ⇒ 恒一张 activity 卡（receipt 块整体删除，只读态由该卡承担）', () => {
    const decided = makeTool({ toolCallId: 'p1', kind2: 'CONFIRM', status: 'succeeded', requiresAction: false, decision: 'approved' })
    const blocks = groupParts([decided], 'm-1')
    expect(blocks.map((b) => b.id)).toEqual(['m-1:p1'])
    expect(blocks.map((b) => b.kind)).toEqual(['activity'])
    // 已决段默认折叠（卡头恒显行承载徽标/摘要；展开体走三态判定）
    expect(blocks[0]!.defaultExpanded).toBe(false)
    expect(isReadOnlyCard(decided)).toBe(true)
  })

  it('负例：BACKEND 段 / 待决 CONFIRM 段（requiresAction）⇒ 不是只读态卡', () => {
    const backend = makeTool({ toolCallId: 'b1' })
    expect(groupParts([backend], 'm-1').map((b) => b.kind)).toEqual(['activity'])
    expect(isReadOnlyCard(backend)).toBe(false)
    const pending = makeTool({ toolCallId: 'p1', kind2: 'CONFIRM', status: 'pending', requiresAction: true })
    expect(groupParts([pending], 'm-1').map((b) => b.kind)).toEqual(['activity'])
    expect(isReadOnlyCard(pending)).toBe(false)
  })

  it('kind2 名兜底仅 GF：kind2=UNKNOWN 的 generative_form 按名认只读态；其余 UNKNOWN 工具不认', () => {
    const gf = makeTool({ toolCallId: 'g1', name: 'generative_form', kind2: 'UNKNOWN', status: 'succeeded' })
    expect(groupParts([gf], 'm-1').map((b) => b.id)).toEqual(['m-1:g1'])
    expect(isReadOnlyCard(gf)).toBe(true)
    const other = makeTool({ toolCallId: 'x1', kind2: 'UNKNOWN', status: 'succeeded' })
    expect(groupParts([other], 'm-1').map((b) => b.id)).toEqual(['m-1:x1'])
    expect(isReadOnlyCard(other)).toBe(false)
  })

  it('hasBodyRows：0 行卡不给入口（两种空都算空）；requiresAction 例外恒 true', () => {
    // args 的 '{}' / 空串 / 全空白 + result/reason 全空 ⇒ false
    for (const args of ['{}', '', '   ', 'not-json{']) {
      expect(hasToolBody(makeTool({ toolCallId: 'e1', args, result: '', reason: '  ' }))).toBe(false)
    }
    // 任一非空 ⇒ true
    expect(hasToolBody(makeTool({ toolCallId: 'e2', args: '{"taskId":1}' }))).toBe(true)
    expect(hasToolBody(makeTool({ toolCallId: 'e3', args: '{}', result: 'ok' }))).toBe(true)
    expect(hasToolBody(makeTool({ toolCallId: 'e4', args: '{}', reason: '失败' }))).toBe(true)
    // requiresAction 待动作卡例外（门卡 / GF 强制展开）
    expect(hasToolBody(makeTool({ toolCallId: 'e5', kind2: 'CONFIRM', status: 'pending', requiresAction: true, args: '{}' }))).toBe(true)
  })

  it('hasBodyRows：ResultView 已删除，遗留 resultView 字段不再充当卡体内容', () => {
    const withLegacyView = {
      ...makeTool({ toolCallId: 'e6', args: '{}', result: '', reason: '' }),
      resultView: {
        version: '1.0',
        id: 'rv-e6',
        revision: 1,
        kind: 'text',
        status: 'ok',
        fallback: { text: 'i18n:resultview.fallback.generic', format: 'plain' }
      }
    }
    expect(hasToolBody(withLegacyView as unknown as ToolPart)).toBe(false)
    expect(hasToolBody(makeTool({ toolCallId: 'e7', args: '{}', result: '', reason: '' }))).toBe(false)
  })

  it('2A/r15：已决只读态全集与默认展开（门卡四态 / 表单两态；六态一律折叠）', () => {
    // 批次2：failed + decision=approved 显示失败（失败优先于批准事实）
    expect(readOnlyStateOf(makeTool({ kind2: 'CONFIRM', status: 'running', decision: 'approved' }))).toBe('approved')
    expect(readOnlyStateOf(makeTool({ kind2: 'CONFIRM', status: 'succeeded', decision: 'approved' }))).toBe('approved')
    expect(readOnlyStateOf(makeTool({ kind2: 'CONFIRM', status: 'failed', decision: 'approved' }))).toBe('failed')
    expect(readOnlyStateOf(makeTool({ kind2: 'CONFIRM', status: 'rejected', decision: 'rejected' }))).toBe('rejected')
    expect(readOnlyStateOf(makeTool({ kind2: 'CONFIRM', status: 'expired' }))).toBe('expired')
    // 批G · S13：**用户停止 = 一次决策**（decision='cancel'）⇒「已取消」；无决策元数据的
    // cancelled 段按 status 同样落 cancelled（当前状态机不再折算成超时）。
    expect(readOnlyStateOf(makeTool({ kind2: 'CONFIRM', status: 'cancelled', decision: 'cancel' }))).toBe('cancelled')
    expect(cardStatusOf(makeTool({ kind2: 'CONFIRM', status: 'cancelled', decision: 'cancel' }))).toMatchObject({
      key: 'cancelled', label: '已取消', tone: 'danger'
    })
    expect(readOnlyStateOf(makeTool({ kind2: 'CONFIRM', status: 'cancelled' }))).toBe('cancelled')
    // 批次2返修：blocked 沿用原卡只读布局；浏览器未知（无 decision/提交值）保留原交互卡只禁用；
    // pending 非终态仍可交互
    expect(isReadOnlyCard(makeTool({ kind2: 'CONFIRM', status: 'blocked', requiresAction: false }))).toBe(true)
    expect(isReadOnlyCard(makeTool({ kind2: 'CONFIRM', status: 'unknown', requiresAction: false }))).toBe(false)
    expect(isReadOnlyCard(makeTool({ kind2: 'CONFIRM', status: 'unknown', decision: 'approved', requiresAction: false }))).toBe(true)
    expect(isReadOnlyCard(makeTool({ kind2: 'CONFIRM', status: 'pending', requiresAction: false }))).toBe(false)
    // 无 decision 的历史段回退 status：没有批准证据的失败/未执行 ⇒ 未批准·未执行（批4）
    expect(readOnlyStateOf(makeTool({ kind2: 'CONFIRM', status: 'succeeded' }))).toBe('approved')
    expect(readOnlyStateOf(makeTool({ kind2: 'CONFIRM', status: 'failed' }))).toBe('failed')
    expect(readOnlyStateOf(makeTool({ kind2: 'CONFIRM', status: 'blocked' }))).toBe('notApproved')
    expect(readOnlyStateOf(makeTool({ kind2: 'CONFIRM', status: 'skipped' }))).toBe('notApproved')
    // 有 approved 决策的 blocked / skipped：决策优先 ⇒ 只读态 approved（已批准）
    expect(readOnlyStateOf(makeTool({ kind2: 'CONFIRM', status: 'blocked', decision: 'approved' }))).toBe('approved')
    expect(readOnlyStateOf(makeTool({ kind2: 'CONFIRM', status: 'skipped', decision: 'approved' }))).toBe('approved')
    expect(isReadOnlyCard(makeTool({ kind2: 'CONFIRM', status: 'blocked', decision: 'approved', requiresAction: false }))).toBe(true)
    // 表单系的已决态按<b>真实结局</b>分列（批：只有真实用户取消才是「已取消」）：
    // 提交成功 = 已提交；用户放弃 = 已取消；被拒 = 已拒绝；过期 = 已失效；执行失败 = 失败；
    // 无批准证据的失败 = failed；skipped/blocked 才落未执行。旧口径把非成功一律画成「已取消」，
    // 于是"表单被安全闸拒绝""等表单超时"都被说成用户主动取消 —— 事实相反。
    expect(readOnlyStateOf(makeTool({ name: 'generative_form', kind2: 'FRONTEND', status: 'succeeded' }))).toBe('submitted')
    expect(readOnlyStateOf(makeTool({ name: 'generative_form', kind2: 'FRONTEND', status: 'cancelled' }))).toBe('cancelled')
    expect(readOnlyStateOf(makeTool({ name: 'generative_form', kind2: 'FRONTEND', status: 'rejected' }))).toBe('rejected')
    expect(readOnlyStateOf(makeTool({ name: 'generative_form', kind2: 'FRONTEND', status: 'expired' }))).toBe('expired')
    expect(readOnlyStateOf(makeTool({ name: 'generative_form', kind2: 'FRONTEND', status: 'failed' }))).toBe('failed')
    expect(readOnlyStateOf(makeTool({ name: 'generative_form', kind2: 'FRONTEND', status: 'skipped' }))).toBe('notExecuted')
    expect(cardStatusOf(makeTool({ name: 'generative_form', kind2: 'FRONTEND', status: 'failed' }))).toMatchObject({
      key: 'failed', label: '执行失败', tone: 'danger'
    })
    // 默认展开：r15 裁决 —— 六态一律折叠（回合结束后只留卡头摘要行）
    expect(groupParts([makeTool({ kind2: 'CONFIRM', status: 'succeeded', decision: 'approved' })], 'm')[0]!.defaultExpanded).toBe(false)
    expect(groupParts([makeTool({ name: 'generative_form', kind2: 'FRONTEND', status: 'succeeded' })], 'm')[0]!.defaultExpanded).toBe(false)
    for (const part of [
      makeTool({ kind2: 'CONFIRM', status: 'rejected', decision: 'rejected' }),
      makeTool({ kind2: 'CONFIRM', status: 'expired' }),
      makeTool({ kind2: 'CONFIRM', status: 'failed', decision: 'approved' }),
      makeTool({ name: 'generative_form', kind2: 'FRONTEND', status: 'cancelled' })
    ]) {
      expect(groupParts([part], 'm')[0]!.defaultExpanded).toBe(false)
    }
  })

  it('export filter 拒绝卡：key 保持 rejected，标签按取消呈现（不并入 cancelled 语义）', () => {
    const part = makeTool({
      name: 'start_export',
      kind2: 'CONFIRM',
      status: 'rejected',
      decision: 'rejected',
      args: exportFilterArgs()
    })

    expect(part.submittedValues).toBeUndefined()
    expect(readOnlyStateOf(part)).toBe('rejected')
    expect(cardStatusOf(part)).toMatchObject({ key: 'rejected', label: '已取消', tone: 'neutral' })
  })

  it('export filter 取消卡保持 cancelled（与拒绝区分）', () => {
    const part = makeTool({
      name: 'start_export',
      kind2: 'CONFIRM',
      status: 'cancelled',
      decision: 'cancel',
      args: exportFilterArgs()
    })

    expect(part.submittedValues).toBeUndefined()
    expect(readOnlyStateOf(part)).toBe('cancelled')
    expect(cardStatusOf(part)).toMatchObject({ key: 'cancelled', label: '已取消', tone: 'danger' })
  })

  it('其他 CONFIRM / GF 的拒绝与取消不互相合并', () => {
    const confirmRejected = makeTool({ kind2: 'CONFIRM', status: 'rejected', decision: 'rejected' })
    const confirmCancelled = makeTool({ kind2: 'CONFIRM', status: 'cancelled', decision: 'cancel' })
    const formRejected = makeTool({ name: 'generative_form', kind2: 'FRONTEND', status: 'rejected' })
    const formCancelled = makeTool({ name: 'generative_form', kind2: 'FRONTEND', status: 'cancelled' })

    expect(readOnlyStateOf(confirmRejected)).toBe('rejected')
    expect(readOnlyStateOf(confirmCancelled)).toBe('cancelled')
    expect(readOnlyStateOf(formRejected)).toBe('rejected')
    expect(readOnlyStateOf(formCancelled)).toBe('cancelled')
  })

  /**
   * GF 段在 `tool_start` 之后、回执之前是 `running` + `requiresAction=false`（还没有待填动作）。
   *
   * <p>旧口径把这种段也判进只读已决卡，而 `readOnlyStateOf` 的 GF 分支只认五个已决态，`running`
   * 落到 default ⇒ 「已失效」—— 一张**还在跑**的表单被说成"会话已失效"，用户会以为要重发。
   * 判据修正：`running`（以及任何未决态）不进只读已决卡，走普通状态标签「执行中」；
   * 不新增文案态、不改已决态的映射。
   */
  it('GF 段 running（tool_start 后、回执前）不得进只读已决卡：显示「执行中」而不是「已失效」', () => {
    const runningForm = makeTool({ name: 'generative_form', kind2: 'FRONTEND', status: 'running' })
    expect(isReadOnlyCard(runningForm)).toBe(false)
    expect(cardStatusOf(runningForm)).toMatchObject({ key: 'running', label: '执行中', tone: 'primary' })
    // 未决待填（requiresAction=true）仍是"待填写"卡，不受本条影响
    expect(cardStatusOf(makeTool({ name: 'generative_form', kind2: 'FRONTEND', status: 'pending', requiresAction: true })))
      .toMatchObject({ key: 'pending', label: '待操作' })
    // 已决态回归锚：状态机与文案不变
    expect(isReadOnlyCard(makeTool({ name: 'generative_form', kind2: 'FRONTEND', status: 'succeeded' }))).toBe(true)
    expect(cardStatusOf(makeTool({ name: 'generative_form', kind2: 'FRONTEND', status: 'cancelled' })))
      .toMatchObject({ key: 'cancelled', label: '已取消' })
    expect(cardStatusOf(makeTool({ name: 'generative_form', kind2: 'FRONTEND', status: 'rejected' })))
      .toMatchObject({ key: 'rejected', label: '提交未通过' })
  })

  it('r15：六态矩阵 —— 每态只读卡 groupParts 默认折叠，手动展开 / 收起优先', () => {
    const matrix: Array<[string, ToolPart]> = [
      ['approved', makeTool({ kind2: 'CONFIRM', status: 'succeeded', decision: 'approved' })],
      ['rejected', makeTool({ kind2: 'CONFIRM', status: 'rejected', decision: 'rejected' })],
      ['expired', makeTool({ kind2: 'CONFIRM', status: 'expired' })],
      ['failed', makeTool({ kind2: 'CONFIRM', status: 'failed', decision: 'approved' })],
      ['notApproved', makeTool({ kind2: 'CONFIRM', status: 'blocked' })],
      ['submitted', makeTool({ name: 'generative_form', kind2: 'FRONTEND', status: 'succeeded' })],
      ['cancelled', makeTool({ name: 'generative_form', kind2: 'FRONTEND', status: 'cancelled' })]
    ]
    for (const [state, part] of matrix) {
      expect(readOnlyStateOf(part)).toBe(state)
      expect(isReadOnlyCard(part)).toBe(true)
      const block = groupParts([part], 'm')[0]!
      expect(block.defaultExpanded).toBe(false)
      expect(isBlockExpanded(block, undefined)).toBe(false)
      expect(isBlockExpanded(block, true)).toBe(true)
      expect(isBlockExpanded(block, false)).toBe(false)
    }
  })

  it('start_review 预检失败（failed 无 decision）不判为只读确认卡；已决/取消仍为只读', () => {
    const failed = makeTool({ name: 'start_review', kind2: 'CONFIRM', status: 'failed', requiresAction: false })
    expect(isReadOnlyCard(failed)).toBe(false)
    expect(cardStatusOf(failed)).toMatchObject({ key: 'failed', label: '失败' })
    expect(isReadOnlyCard(makeTool({ name: 'start_review', kind2: 'CONFIRM', status: 'succeeded', decision: 'approved' }))).toBe(true)
    expect(isReadOnlyCard(makeTool({ name: 'start_review', kind2: 'CONFIRM', status: 'rejected', decision: 'rejected' }))).toBe(true)
    expect(isReadOnlyCard(makeTool({ name: 'start_review', kind2: 'CONFIRM', status: 'cancelled', decision: 'cancel' }))).toBe(true)
  })

  it('r15 负控制：pending/浏览器未知与 requiresAction 待决门卡不走只读折叠策略；blocked 走只读折叠', () => {
    const pending = makeTool({ kind2: 'CONFIRM', status: 'pending', requiresAction: false })
    expect(isReadOnlyCard(pending)).toBe(false)
    expect(groupParts([pending], 'm')[0]!.defaultExpanded).toBe(false)
    const browserUnknown = makeTool({ kind2: 'CONFIRM', status: 'unknown', requiresAction: false })
    expect(isReadOnlyCard(browserUnknown)).toBe(false)
    const blocked = makeTool({ kind2: 'CONFIRM', status: 'blocked', requiresAction: false })
    expect(isReadOnlyCard(blocked)).toBe(true)
    expect(groupParts([blocked], 'm')[0]!.defaultExpanded).toBe(false)
    const gate = makeTool({ kind2: 'CONFIRM', status: 'pending', requiresAction: true })
    expect(isReadOnlyCard(gate)).toBe(false)
    expect(groupParts([gate], 'm')[0]!.defaultExpanded).toBe(true)
    // 待决门卡强制展开：手动收起不生效（与已决终态的「用户优先」划清）
    expect(isBlockExpanded(groupParts([gate], 'm')[0]!, false)).toBe(true)
  })

  it('r15：groupParts 的 defaultExpanded 六态一律折叠 / 待决强制展开', () => {
    const approved = groupParts([makeTool({ toolCallId: 'ok', kind2: 'CONFIRM', status: 'succeeded', decision: 'approved' })], 'm')
    expect(approved[0]!.defaultExpanded).toBe(false)
    const rejected = groupParts([makeTool({ toolCallId: 'no', kind2: 'CONFIRM', status: 'rejected', decision: 'rejected' })], 'm')
    expect(rejected[0]!.defaultExpanded).toBe(false)
    const failed = groupParts([makeTool({ toolCallId: 'bad', kind2: 'CONFIRM', status: 'failed', decision: 'approved' })], 'm')
    expect(failed[0]!.defaultExpanded).toBe(false)
    const submitting = groupParts([makeTool({ toolCallId: 'sub', name: 'generative_form', kind2: 'FRONTEND', status: 'cancelled' })], 'm')
    expect(submitting[0]!.defaultExpanded).toBe(false)
    const pendingGate = groupParts([makeTool({ toolCallId: 'gate', kind2: 'CONFIRM', status: 'pending', requiresAction: true })], 'm')
    expect(pendingGate[0]!.defaultExpanded).toBe(true)
  })

  it('2A：formSpecOf 解析 args.form（非法 / 缺省 ⇒ null，不臆造控件）', () => {
    const part = makeTool({
      name: 'generative_form',
      kind2: 'FRONTEND',
      args: JSON.stringify({ form: {
        purpose: 'SELECT_DEFINITIONS',
        title: '导出参数',
        fields: [{
          key: 'defCodes', label: '配置项', type: 'multi_select', required: true,
          options: [{value: 'A', label: '甲'}]
        }]
      } })
    })
    expect(formSpecOf(part)).toMatchObject({ purpose: 'SELECT_DEFINITIONS', title: '导出参数' })
    expect(formSpecOf(makeTool({ name: 'generative_form', kind2: 'FRONTEND', args: '{}' }))).toBeNull()
    expect(formSpecOf(makeTool({ name: 'generative_form', kind2: 'FRONTEND', args: 'not-json{' }))).toBeNull()
  })

  it('值可读化：布尔 / 数组 / 空值 / 文件路径 / 对象 / 敏感键掩码（门卡口径）', () => {
    expect(readableValue(true)).toBe('是')
    expect(readableValue(false)).toBe('否')
    expect(readableValue(['A', 'B'])).toBe('A、B')
    expect(readableValue([])).toBe('（空）')
    expect(readableValue(null)).toBe('（空）')
    expect(readableValue('')).toBe('（空）')
    expect(readableValue('/srv/app/exports/report.json')).toBe('report.json')
    expect(readableValue('/srv/app/src')).toBe('/srv/app/src') // 无扩展名 ⇒ 路径原样
    expect(readableValue({ a: 1 })).toBe('（复杂值）')
    // 门卡：敏感键掩码（定长圆点，不泄值不泄长度）；普通键照常
    expect(argRows('{"password":"p@ss","apiKey":"k-123","taskId":7}', true)).toEqual([
      { key: 'password', label: 'password', value: MASKED_VALUE },
      { key: 'apiKey', label: 'apiKey', value: MASKED_VALUE },
      { key: 'taskId', label: '任务', value: '7' }
    ])
    expect(argRows('{"password":"p@ss"}', false)).toEqual([{ key: 'password', label: 'password', value: 'p@ss' }])
  })

  it('定义选择参数使用业务标签并隐藏展示快照内部字段', () => {
    const rows = argRows('{"taskId":"7","codes":["A","B"],"definitionDisplaySnapshot":[{"code":"A"}]}')
    expect(rows).toEqual([
      { key: 'taskId', label: '任务', value: '7' },
      { key: 'codes', label: '配置项', value: 'A、B' }
    ])
  })

  it('固定创建摘要：配置与条件缺失时两行都存在且为「暂未确定」', () => {
    const rows = createTaskSummaryRows(makeTool({name: 'create_task', args: '{"type":"EXPORT"}'}))
    expect(rows.find((row) => row.key === 'defCodes')?.value).toBe('暂未确定')
    expect(rows.find((row) => row.key === 'conditions')?.value).toBe('暂未确定')
  })

  it('固定创建摘要：配置为 null/空数组/不可解析时显示「暂未确定」', () => {
    for (const args of ['{"defCodes":null}', '{"defCodes":[]}', '{"defCodes":"A"}']) {
      const rows = createTaskSummaryRows(makeTool({name: 'create_task', args}))
      expect(rows.find((row) => row.key === 'defCodes')?.value).toBe('暂未确定')
    }
  })

  it('固定创建摘要：条件为 null/空/不可解析时显示「暂未确定」', () => {
    for (const args of [
      '{"conditions":null}',
      '{"conditions":{}}',
      '{"conditions":{"fields":[]}}',
      '{"conditions":"x"}'
    ]) {
      const rows = createTaskSummaryRows(makeTool({name: 'create_task', args}))
      expect(rows.find((row) => row.key === 'conditions')?.value).toBe('暂未确定')
    }
  })

  it('固定创建摘要：codes 与 defCodes 的空数组语义一致（均为暂未确定）', () => {
    const byDefCodes = createTaskSummaryRows(makeTool({name: 'create_task', args: '{"defCodes":[]}'}))
    const byCodes = createTaskSummaryRows(makeTool({name: 'create_task', args: '{"codes":[]}'}))
    expect(byDefCodes.find((row) => row.key === 'defCodes')?.value).toBe('暂未确定')
    expect(byCodes.find((row) => row.key === 'defCodes')?.value).toBe('暂未确定')
  })

  it('固定创建摘要：codes 与 defCodes 归一为唯一配置行', () => {
    const rows = createTaskSummaryRows(makeTool({
      name: 'create_task',
      args: JSON.stringify({
        codes: ['A'],
        defCodes: ['B'],
        definitionDisplaySnapshot: [
          {code: 'A', name: '甲', selected: true},
          {code: 'B', name: '乙', selected: true}
        ]
      })
    }))
    expect(rows.some((row) => row.key === 'codes')).toBe(false)
    const configRows = rows.filter((row) => row.key === 'defCodes')
    expect(configRows).toHaveLength(1)
    expect(configRows[0].value).toBe('B（乙）')
  })

  it('固定创建摘要：codes/defCodes 空数组时只有唯一配置行且为「暂未确定」', () => {
    for (const args of ['{"codes":[],"defCodes":[]}', '{"codes":[]}', '{"defCodes":[]}']) {
      const rows = createTaskSummaryRows(makeTool({name: 'create_task', args}))
      expect(rows.some((row) => row.key === 'codes')).toBe(false)
      const configRows = rows.filter((row) => row.key === 'defCodes')
      expect(configRows).toHaveLength(1)
      expect(configRows[0].value).toBe('暂未确定')
    }
  })

  it('固定创建摘要：preflight 优先时也不出现 codes 行', () => {
    const rows = createTaskSummaryRows(makeTool({
      name: 'create_task',
      args: '{"codes":["A"],"defCodes":[]}',
      preflight: {
        target: {type: 'EXPORT', title: '月报'},
        configSummary: 'MERP_HTAX_SS_140（税则配置）'
      } as unknown as ToolPart['preflight']
    }))
    expect(rows.some((row) => row.key === 'codes')).toBe(false)
    const configRows = rows.filter((row) => row.key === 'defCodes')
    expect(configRows).toHaveLength(1)
    expect(configRows[0].value).toBe('MERP_HTAX_SS_140（税则配置）')
  })

  it('固定创建摘要：畸形 conditions 不抛错并回落「暂未确定」', () => {
    for (const args of [
      '{"conditions":{"fields":[null]}}',
      '{"conditions":{"fields":{}}}',
      '{"conditions":{"fields":"x"}}',
      '{"conditions":{"scopeKeys":123}}',
      '{"conditions":{"scopeKeys":{"a":1}}}',
      '{"conditions":{"scopeKeys":[null,{},[]]}}',
      '{"conditions":{"fields":[[],{}]}}',
      '{"conditions":{"fields":[{"fieldCode":null,"operator":"EQ","value":"x"}]}}'
    ]) {
      const rows = createTaskSummaryRows(makeTool({name: 'create_task', args}))
      expect(rows.find((row) => row.key === 'conditions')?.value).toBe('暂未确定')
    }
  })

  it('固定创建摘要：畸形条件元素不显示 null/[object Object]', () => {
    const rows = createTaskSummaryRows(makeTool({
      name: 'create_task',
      args: '{"conditions":{"fields":[{"fieldCode":"x","operator":"EQ","value":[null,{}]}]}}'
    }))
    const value = rows.find((row) => row.key === 'conditions')?.value ?? ''
    expect(value).not.toContain('null')
    expect(value).not.toContain('[object Object]')
  })

  it('固定创建摘要：未知算子/空值数组/全非法值数组/仅 scopeKeys 均回落「暂未确定」', () => {
    const invalid = [
      '{"conditions":{"fields":[{"fieldCode":"x","operator":"BETWEEN","value":"1"}]}}',
      '{"conditions":{"fields":[{"fieldCode":"x","operator":"EQ","value":[]}]}}',
      '{"conditions":{"fields":[{"fieldCode":"x","operator":"EQ","value":[null,{},[]]}]}}',
      '{"conditions":{"scopeKeys":["XN"],"fields":[]}}'
    ]
    for (const args of invalid) {
      const rows = createTaskSummaryRows(makeTool({name: 'create_task', args}))
      expect(rows.find((row) => row.key === 'conditions')?.value).toBe('暂未确定')
    }
  })

  it('固定创建摘要：合法算子与值仍显示条件摘要', () => {
    const rows = createTaskSummaryRows(makeTool({
      name: 'create_task',
      args: '{"conditions":{"fields":[{"fieldCode":"x","operator":"EQ","value":"1"}]}}'
    }))
    expect(rows.find((row) => row.key === 'conditions')?.value).toBe('x 等于 1')
  })

  it('固定创建摘要：非法配置元素不显示 null/[object Object]', () => {
    for (const args of ['{"defCodes":[null]}', '{"defCodes":[{}]}', '{"defCodes":[null,{}]}']) {
      const rows = createTaskSummaryRows(makeTool({name: 'create_task', args}))
      const value = rows.find((row) => row.key === 'defCodes')?.value ?? ''
      expect(value).toBe('暂未确定')
      expect(value).not.toContain('null')
      expect(value).not.toContain('[object Object]')
    }
    const mixed = createTaskSummaryRows(makeTool({name: 'create_task', args: '{"defCodes":[null,"A"]}'}))
    const mixedValue = mixed.find((row) => row.key === 'defCodes')?.value ?? ''
    expect(mixedValue).toBe('A')
    expect(mixedValue).not.toContain('null')
  })

  it('固定创建摘要：明确配置显示编码（名称），明确条件显示条件摘要', () => {
    const rows = createTaskSummaryRows(makeTool({
      name: 'create_task',
      args: JSON.stringify({
        type: 'EXPORT',
        defCodes: ['A', 'B'],
        definitionDisplaySnapshot: [
          {code: 'A', name: '甲', selected: true},
          {code: 'B', name: '乙', selected: true}
        ],
        conditions: {fields: [{fieldCode: 'taxCalcCommunityCode', operator: 'IN', value: ['0021']}]}
      })
    }))
    expect(rows.find((row) => row.key === 'defCodes')?.value).toBe('A（甲）、B（乙）')
    expect(rows.find((row) => row.key === 'conditions')?.value).toBe('taxCalcCommunityCode 包含于 0021')
    expect(rows.some((row) => row.key === 'definitionDisplaySnapshot')).toBe(false)
  })

  it('固定创建摘要：IMPORT/EXPORT 均不展示任务名称，IMPORT 配置行常驻且不渲染筛选条件', () => {
    const exportRows = createTaskSummaryRows(makeTool({
      name: 'create_task',
      args: '{"type":"EXPORT","title":"月报"}'
    }))
    const importRows = createTaskSummaryRows(makeTool({
      name: 'create_task',
      args: '{"taskType":"IMPORT","title":"导入任务"}'
    }))

    expect(exportRows.some((row) => row.key === 'title')).toBe(false)
    expect(importRows.some((row) => row.key === 'title')).toBe(false)
    expect(exportRows.find((row) => row.key === 'defCodes')?.value).toBe('暂未确定')
    expect(exportRows.find((row) => row.key === 'conditions')?.value).toBe('暂未确定')
    expect(importRows.find((row) => row.key === 'defCodes')?.value).toBe('暂未确定')
    expect(importRows.some((row) => row.key === 'conditions')).toBe(false)
    expect(importRows.find((row) => row.key === 'taskType')?.value).toBe('导入配置')
  })

  it('固定创建摘要：IMPORT 已知配置使用预检 configSummary，未确定不回显旧占位', () => {
    const known = createTaskSummaryRows(makeTool({
      name: 'create_task',
      args: '{"taskType":"IMPORT","title":"导入任务"}',
      preflight: {
        target: {type: 'IMPORT', title: '导入任务'},
        configSummary: 'COUNTRY（国家）'
      } as unknown as ToolPart['preflight']
    }))
    const undetermined = createTaskSummaryRows(makeTool({
      name: 'create_task',
      args: '{"taskType":"IMPORT","title":"导入任务"}',
      preflight: {
        target: {type: 'IMPORT', title: '导入任务'},
        configSummary: '当前：暂未确定'
      } as unknown as ToolPart['preflight']
    }))

    expect(known.some((row) => row.key === 'title')).toBe(false)
    expect(known.find((row) => row.key === 'defCodes')?.value).toBe('COUNTRY（国家）')
    expect(known.some((row) => row.key === 'conditions')).toBe(false)
    expect(undetermined.find((row) => row.key === 'defCodes')?.value).toBe('暂未确定')
  })

  it('固定创建摘要：IMPORT 未确定摘要与原始 defCodes 冲突时显示当前语言未确定', () => {
    const undeterminedSummaries = ['暂未确定', '当前：暂未确定', 'Not determined', 'Current: Not determined']
    const locales = [
      {locale: 'zh-CN', expected: '暂未确定'},
      {locale: 'en-US', expected: 'Not determined'}
    ] as const
    for (const locale of locales) {
      applyLocale(locale.locale)
      try {
        for (const configSummary of undeterminedSummaries) {
          const rows = createTaskSummaryRows(makeTool({
            name: 'create_task',
            args: '{"taskType":"IMPORT","title":"导入任务","defCodes":["COUNTRY"]}',
            preflight: {
              target: {type: 'IMPORT', title: '导入任务'},
              configSummary
            } as unknown as ToolPart['preflight']
          }))
          const value = rows.find((row) => row.key === 'defCodes')?.value ?? ''
          expect(value, `${locale.locale} ${configSummary}`).toBe(locale.expected)
          expect(value).not.toContain('COUNTRY')
        }
      } finally {
        applyLocale('zh-CN')
      }
    }
  })

  it('固定创建摘要：preflight 摘要优先于裸参数', () => {
    const rows = createTaskSummaryRows(makeTool({
      name: 'create_task',
      args: '{"defCodes":[],"conditions":null}',
      preflight: {
        target: {type: 'EXPORT', title: '月报'},
        configSummary: 'MERP_HTAX_SS_140（税则配置）',
        conditionSummary: '计税单元：0021'
      } as unknown as ToolPart['preflight']
    }))
    expect(rows.find((row) => row.key === 'defCodes')?.value).toBe('MERP_HTAX_SS_140（税则配置）')
    expect(rows.find((row) => row.key === 'conditions')?.value).toBe('计税单元：0021')
  })

  it('复用：通用工具卡不做编码补名称与暂未确定替换', () => {
    const rows = argRows(JSON.stringify({
      codes: ['A'],
      definitionDisplaySnapshot: [{code: 'A', name: '甲', selected: true}]
    }))
    expect(rows).toEqual([{key: 'codes', label: '配置项', value: 'A'}])
  })

  it('复用：非固定创建摘要的空条件与普通 codes 保持通用语义', () => {
    expect(argRows('{"conditions":{"fields":[],"scopeKeys":[]}}'))
      .toEqual([{key: 'conditions', label: '筛选条件', value: '全部数据（无条件）'}])
    expect(argRows('{"defCodes":[]}')).toEqual([{key: 'defCodes', label: '配置项', value: '（空）'}])
    expect(argRows('{"codes":[]}')).toEqual([{key: 'codes', label: '配置项', value: '（空）'}])
    expect(argRows(makeTool({
      name: 'sample_tool',
      args: '{"conditions":{"fields":[]},"codes":[]}'
    }))).toEqual([
      {key: 'conditions', label: '筛选条件', value: '全部数据（无条件）'},
      {key: 'codes', label: '配置项', value: '（空）'}
    ])
  })

  it('parsePublishConflicts / reasonHeadline：明细行解析成表格数据，首行为摘要', () => {
    const reason = [
      '发布作业 #317 校验冲突明细（共 2 处）',
      '1. CURRENCY#GLOBAL：币种精度与主数据不一致',
      '2. TAX_RULE#PRJ-07：税率区间重叠'
    ].join('\n')
    expect(reasonHeadline(reason)).toBe('发布作业 #317 校验冲突明细（共 2 处）')
    expect(parsePublishConflicts(reason)).toEqual([
      { defCode: 'CURRENCY', rowKey: 'GLOBAL', message: '币种精度与主数据不一致' },
      { defCode: 'TAX_RULE', rowKey: 'PRJ-07', message: '税率区间重叠' }
    ])
    expect(parsePublishConflicts('作业冲突：请先取消在途作业')).toEqual([])
    expect(parsePublishConflicts(undefined)).toEqual([])
  })
})

describe('卡片三类型统一判据（tool / hitl / form）', () => {
  it('cardTypeOf：CONFIRM→hitl、generative_form→form（按名优先）、其余→tool；不存在第四类型', () => {
    expect(cardTypeOf(makeTool({ kind2: 'CONFIRM', status: 'pending', requiresAction: true }))).toBe('hitl')
    expect(cardTypeOf(makeTool({ name: 'generative_form', kind2: 'FRONTEND', status: 'pending', requiresAction: true }))).toBe('form')
    // 名与 kind2 同时可判时按名 —— 表单永远不是 HITL
    expect(cardTypeOf(makeTool({ name: 'generative_form', kind2: 'CONFIRM', status: 'pending', requiresAction: true }))).toBe('form')
    expect(cardTypeOf(makeTool({ name: 'start_export', kind2: 'BACKEND' }))).toBe('tool')
    expect(cardTypeOf(makeTool({ name: 'navigate_to', kind2: 'FRONTEND' }))).toBe('tool')
    // 全状态扫描：类型只可能是三值，已决六态也不产生「decided」第四类型
    const states: ToolPart[] = [
      makeTool({ status: 'pending' }),
      makeTool({ status: 'running' }),
      makeTool({ status: 'succeeded' }),
      makeTool({ status: 'failed' }),
      makeTool({ status: 'rejected' }),
      makeTool({ status: 'blocked' }),
      makeTool({ status: 'expired' }),
      makeTool({ status: 'cancelled' }),
      makeTool({ status: 'unknown' }),
      makeTool({ kind2: 'CONFIRM', status: 'succeeded', decision: 'approved' }),
      makeTool({ kind2: 'CONFIRM', status: 'rejected', decision: 'rejected' }),
      makeTool({ name: 'generative_form', kind2: 'FRONTEND', status: 'succeeded' })
    ]
    for (const part of states) {
      expect(['tool', 'hitl', 'form']).toContain(cardTypeOf(part))
    }
  })

  it('cardStatusOf：pending 文案按类型分工（tool 待执行 / hitl 待操作 / form 待填写）', () => {
    expect(cardStatusOf(makeTool({ status: 'pending', requiresAction: false }))).toEqual({
      key: 'pending', label: '待执行', tone: 'primary'
    })
    expect(cardStatusOf(makeTool({ kind2: 'CONFIRM', status: 'pending', requiresAction: true }))).toEqual({
      key: 'pending', label: '待操作', tone: 'warning'
    })
    expect(cardStatusOf(makeTool({ name: 'generative_form', kind2: 'FRONTEND', status: 'pending', requiresAction: true }))).toEqual({
      key: 'pending', label: '待操作', tone: 'warning'
    })
  })

  it('cardStatusOf：普通工具十态文案 / 色族（仅 pending 改「待执行」，其余保持）', () => {
    const matrix: Array<[ToolRunStatus, string, CardTone]> = [
      ['pending', '待执行', 'primary'],
      ['running', '执行中', 'primary'],
      ['succeeded', '已完成', 'success'],
      ['failed', '失败', 'danger'],
      ['rejected', '未执行', 'neutral'],
      ['blocked', '未执行', 'neutral'],
      ['expired', '已失效', 'neutral'],
      ['cancelled', '已取消', 'neutral'],
      ['unknown', '需人工核对', 'neutral'],
      ['skipped', '已跳过', 'neutral']
    ]
    for (const [status, label, tone] of matrix) {
      expect(cardStatusOf(makeTool({ status }))).toEqual({ key: status, label, tone })
    }
  })

  it('cardStatusOf：HITL 六态 = readOnlyStateOf 单一状态机（key / label / tone）', () => {
    const matrix: Array<[ToolPart, { key: string; label: string; tone: CardTone }]> = [
      [makeTool({ kind2: 'CONFIRM', status: 'succeeded', decision: 'approved' }), { key: 'approved', label: '已批准', tone: 'success' }],
      [makeTool({ kind2: 'CONFIRM', status: 'rejected', decision: 'rejected' }), { key: 'rejected', label: '已拒绝', tone: 'danger' }],
      [makeTool({ kind2: 'CONFIRM', status: 'expired' }), { key: 'expired', label: '已失效', tone: 'warning' }],
      [makeTool({ kind2: 'CONFIRM', status: 'failed', decision: 'approved' }), { key: 'failed', label: '失败', tone: 'danger' }],
      // 无批准证据的失败：status=failed 落「失败」（不是未批准未执行）
      [makeTool({ kind2: 'CONFIRM', status: 'failed' }), { key: 'failed', label: '失败', tone: 'danger' }],
      [makeTool({ kind2: 'CONFIRM', status: 'blocked', decision: 'approved' }), { key: 'approved', label: '已批准', tone: 'success' }],
      // 用户停止（decision='cancel'）⇒ 「已取消」
      [makeTool({ kind2: 'CONFIRM', status: 'cancelled', decision: 'cancel' }), { key: 'cancelled', label: '已取消', tone: 'danger' }],
      // 无决策元数据的 cancelled 段按 status 落 cancelled
      [makeTool({ kind2: 'CONFIRM', status: 'cancelled' }), { key: 'cancelled', label: '已取消', tone: 'danger' }]
    ]
    for (const [part, expected] of matrix) {
      expect(isReadOnlyCard(part)).toBe(true)
      expect(cardTypeOf(part)).toBe('hitl')
      expect(cardStatusOf(part)).toEqual(expected)
      expect(cardStatusOf(part).key).toBe(readOnlyStateOf(part))
    }
  })

  it('cardStatusOf：GF 已决态各读真态（提交 / 取消 / 执行失败）；待填写走 pending', () => {
    expect(cardStatusOf(makeTool({ name: 'generative_form', kind2: 'FRONTEND', status: 'succeeded' }))).toEqual({
      key: 'submitted', label: '已提交', tone: 'success'
    })
    expect(cardStatusOf(makeTool({ name: 'generative_form', kind2: 'FRONTEND', status: 'cancelled' }))).toEqual({
      key: 'cancelled', label: '已取消', tone: 'danger'
    })
    // 2026-10-29 批（utils/blocks readOnlyStateOf）：只有真取消画「已取消」；
    // 执行失败如实落 failed（旧口径把它也说成"用户自己取消了"，与事实相反）
    expect(cardStatusOf(makeTool({ name: 'generative_form', kind2: 'FRONTEND', status: 'failed' }))).toEqual({
      key: 'failed', label: '执行失败', tone: 'danger'
    })
  })

  it('GF 无批准步骤：failed 只说「执行失败」；门卡 CONFIRM 的批准后失败显示失败', () => {
    expect(cardStatusOf(makeTool({ name: 'generative_form', kind2: 'FRONTEND', status: 'failed' }))).toEqual({
      key: 'failed', label: '执行失败', tone: 'danger'
    })
    expect(cardStatusOf(makeTool({ kind2: 'CONFIRM', status: 'failed', decision: 'approved' }))).toEqual({
      key: 'failed', label: '失败', tone: 'danger'
    })
  })

  it('blocked / unknown / 非决策 pending：unknown 无标签，blocked 走只读原卡，pending 走普通状态文案', () => {
    expect(cardStatusOf(makeTool({ kind2: 'CONFIRM', status: 'blocked' }))).toEqual({
      key: 'notApproved', label: '未执行', tone: 'neutral'
    })
    expect(cardStatusOf(makeTool({ kind2: 'CONFIRM', status: 'unknown' }))).toEqual({
      key: 'unknown', label: '需人工核对', tone: 'neutral'
    })
    expect(cardStatusOf(makeTool({ kind2: 'CONFIRM', status: 'pending' }))).toEqual({
      key: 'pending', label: '待操作', tone: 'warning'
    })
    // 契约增量：skipped 不是决策态 —— 门卡/表单卡同样显示「已跳过」，不被只读状态机折成「已失效」
    expect(cardStatusOf(makeTool({ kind2: 'CONFIRM', status: 'skipped' }))).toEqual({
      key: 'skipped', label: '已跳过', tone: 'neutral'
    })
    expect(cardStatusOf(makeTool({ name: 'generative_form', kind2: 'FRONTEND', status: 'skipped' }))).toEqual({
      key: 'skipped', label: '已跳过', tone: 'neutral'
    })
    expect(cardStatusOf(makeTool({ name: 'generative_form', kind2: 'FRONTEND', status: 'blocked' }))).toEqual({
      key: 'notExecuted', label: '未执行', tone: 'warning'
    })
    expect(cardStatusOf(makeTool({ name: 'generative_form', kind2: 'FRONTEND', status: 'unknown' }))).toEqual({
      key: 'unknown', label: '需人工核对', tone: 'neutral'
    })
  })
})

describe('P10 空值判据（B-1…B-9 值域）', () => {
  it('nil/空白/0/false/NaN、JSON 形态、空条件与空提交值保持原语义', () => {
    expect(isBlankText(null)).toBe(true)
    expect(isBlankText(undefined)).toBe(true)
    expect(isBlankText('')).toBe(true)
    expect(isBlankText('  ')).toBe(true)
    expect(isBlankText('0')).toBe(false)

    expect(readableValue(null)).toBe('（空）')
    expect(readableValue(undefined)).toBe('（空）')
    expect(readableValue('')).toBe('（空）')
    expect(readableValue(0)).toBe('0')
    expect(readableValue(false)).toBe('否')
    expect(readableValue([])).toBe('（空）')
    expect(readableValue([0, false])).toBe('0、否')
    expect(readableValue(Number.NaN)).toBe('NaN')

    expect(argRows('{}')).toEqual([])
    expect(argRows('[]')).toEqual([])
    expect(argRows('x')).toEqual([])
    expect(isConditionShape([])).toBe(false)
    expect(isConditionShape(null)).toBe(false)
    expect(isConditionShape({fields: []})).toBe(true)
    expect(hasConditionContent({})).toBe(false)
    expect(hasConditionContent({fields: []})).toBe(false)

    expect(submitRows(makeTool({submittedValues: {}}))).toEqual([])
    expect(submitRows(makeTool({submittedValues: {a: ''}}))).toHaveLength(1)
  })
})

describe('P10 卡面数组值域（K-1）', () => {
  it('空数组 undefined，非空数组逐项映射后拼接，非数组回落标量出口', () => {
    expect(localizedCardFieldValue('page', [])).toBeUndefined()
    expect(localizedCardFieldValue('page', null)).toBeUndefined()
    const joined = localizedCardFieldValue('page', ['import', 'export'])
    expect(joined).toBeTruthy()
    expect(joined).toContain('、')
    expect(localizedCardFieldValue('page', ['import'])).toBeTruthy()
    expect(localizedCardFieldValue('page', 'import')).toBeTruthy()
  })
})

describe('F1 Excel 工具结果状态文案', () => {
  it('undone/redone/stale/partially_applied 中英文显示，既有状态不回归', () => {
    const excelStatuses: Array<[string, string, string]> = [
      ['undone', '已撤销', 'Undone'],
      ['redone', '已重做', 'Redone'],
      ['stale', '已过期', 'Stale'],
      ['partially_applied', '部分生效', 'Partially applied']
    ]
    const existingStatuses: Array<[string, string, string]> = [
      ['pending', '待执行', 'Pending'],
      ['running', '执行中', 'Running'],
      ['succeeded', '已完成', 'Completed'],
      ['failed', '已失败', 'Failed'],
      ['rejected', '未执行', 'Not executed'],
      ['blocked', '未执行', 'Not executed'],
      ['expired', '已失效', 'Expired'],
      ['cancelled', '已取消', 'Cancelled'],
      ['skipped', '已跳过', 'Skipped'],
      ['unknown', '需人工核对', 'Manual review']
    ]
    try {
      applyLocale('zh-CN')
      for (const [status, zh] of excelStatuses) {
        expect(localizedCardFieldValue('status', status), status).toBe(zh)
        expect(localizedCardFieldValue('status', status), status).not.toBe(status)
      }
      for (const [status, zh] of existingStatuses) {
        expect(localizedCardFieldValue('status', status), status).toBe(zh)
      }
      applyLocale('en-US')
      for (const [status, , en] of excelStatuses) {
        expect(localizedCardFieldValue('status', status), status).toBe(en)
        expect(localizedCardFieldValue('status', status), status).not.toBe(status)
      }
      for (const [status, , en] of existingStatuses) {
        expect(localizedCardFieldValue('status', status), status).toBe(en)
      }
    } finally {
      applyLocale('zh-CN')
    }
  })
})
