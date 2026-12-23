/**
 * 收尾/回执文案的证据边界：首帧未收到只说明结果未知，不宣称后端没有开始处理；
 * 未映射失败码使用结构化通用文案（双语可用）。
 */
import { describe, expect, it } from 'vitest'
import { applyLocale, i18n } from '@/locales'
import {
  followingAiSummaryText,
  isPartResultInternal,
  partDiagnosticOf,
  shouldShowStartLaunchFinalFact,
  startLaunchCopyContribution,
  startLaunchResultMessage
} from '@/utils/parts'
import type { ChatMessage, MessagePart, ToolPart } from '@/types/ai'

describe('收尾文案证据边界', () => {
  it('首帧超时只说不确定，通用失败文案双语可用', () => {
    applyLocale('zh-CN')
    const zh = i18n.global.t('ai.notice.firstFrameTimeout')
    expect(zh).not.toContain('没有开始处理')
    expect(zh).toContain('尚不确定')
    expect(i18n.global.t('ai.panel.toolResult.TOOL_FAILED_GENERIC'))
        .toBe('本次操作未完成，请稍后重试或联系管理员。')
    expect(i18n.global.t('ai.panel.toolResult.TOOL_RESULT_UNCERTAIN'))
        .toContain('先核对')
    expect(i18n.global.t('ai.panel.toolResult.TARGET_INVALID'))
        .toContain('更换目标任务')

    applyLocale('en-US')
    const en = i18n.global.t('ai.notice.firstFrameTimeout')
    expect(en.toLowerCase()).not.toContain('never started')
    expect(en.toLowerCase()).toContain('unconfirmed')
    expect(i18n.global.t('ai.panel.toolResult.TOOL_FAILED_GENERIC'))
        .toBe('This action did not complete. Please try again later or contact an administrator.')
  })
})

function textPart(seg: number, text: string): MessagePart {
  return {kind: 'text', seg, text, streaming: false}
}

function startToolPart(overrides: Partial<ToolPart> = {}): ToolPart {
  return {
    kind: 'tool',
    seg: 1,
    toolCallId: 'launch-1',
    name: 'start_export',
    kind2: 'CONFIRM',
    status: 'succeeded',
    args: '{"taskId":"7"}',
    result: '导出作业 #20001 已启动（任务 #7）',
    outcome: 'ok',
    decision: 'approved',
    requiresAction: false,
    ...overrides
  }
}

function messageOf(parts: MessagePart[]): ChatMessage {
  return {
    id: 'a-copy-boundary',
    role: 'assistant',
    content: '',
    parts,
    reasoning: '',
    toolRuns: [],
    pendingCall: null,
    streaming: false,
    done: true
  }
}

describe('Task 4 · 段级总结与复制判据', () => {
  it('followingAiSummaryText 只看当前工具之后的 TextPart，多个后续段按空行连接', () => {
    const parts: MessagePart[] = [
      textPart(0, '工具前正文'),
      startToolPart(),
      textPart(2, '第一段后续'),
      {kind: 'reasoning', seg: 3, text: '思考不算', streaming: false},
      textPart(4, '第二段后续')
    ]
    expect(followingAiSummaryText(messageOf(parts), 'launch-1')).toBe('第一段后续\n\n第二段后续')
    expect(followingAiSummaryText(messageOf([textPart(0, '只有前文'), startToolPart()]), 'launch-1')).toBe('')
    expect(followingAiSummaryText(messageOf([startToolPart()]), 'missing')).toBe('')
  })

  it('工具前有文、工具后空白：finalFact.message 仍显示一次，复制保留前文并追加一次', () => {
    const message = messageOf([textPart(0, '工具前正文'), startToolPart()])
    const tool = message.parts[1] as ToolPart
    expect(shouldShowStartLaunchFinalFact(message, tool)).toBe(true)
    expect(startLaunchResultMessage(tool)).toBe('导出作业 #20001 已启动（任务 #7）')
    expect(startLaunchCopyContribution(message, tool)).toBe('导出作业 #20001 已启动（任务 #7）')

    const whitespaceAfter = messageOf([textPart(0, '工具前正文'), startToolPart(), textPart(2, '   \n ')])
    expect(shouldShowStartLaunchFinalFact(whitespaceAfter, whitespaceAfter.parts[1] as ToolPart)).toBe(true)
    expect(startLaunchCopyContribution(whitespaceAfter, whitespaceAfter.parts[1] as ToolPart))
      .toBe('导出作业 #20001 已启动（任务 #7）')
  })

  it('工具后正文非空：隐藏 finalFact.message，复制跳过 finalFact 与 args 模板摘要', () => {
    const message = messageOf([textPart(0, '工具前正文'), startToolPart(), textPart(2, 'AI 总结')])
    const tool = message.parts[1] as ToolPart
    expect(followingAiSummaryText(message, tool.toolCallId)).toBe('AI 总结')
    expect(shouldShowStartLaunchFinalFact(message, tool)).toBe(false)
    expect(startLaunchCopyContribution(message, tool)).toBe('')
  })

  it('工具前后均空白且 finalFact.message 非空：只显示一次；finalFact 为空不伪造也不追加工具摘要', () => {
    const onlyTool = messageOf([startToolPart()])
    const tool = onlyTool.parts[0] as ToolPart
    expect(shouldShowStartLaunchFinalFact(onlyTool, tool)).toBe(true)
    expect(startLaunchCopyContribution(onlyTool, tool)).toBe('导出作业 #20001 已启动（任务 #7）')

    const emptyFact = messageOf([startToolPart({result: '   '})])
    const emptyTool = emptyFact.parts[0] as ToolPart
    expect(startLaunchResultMessage(emptyTool)).toBe('')
    expect(shouldShowStartLaunchFinalFact(emptyFact, emptyTool)).toBe(false)
    expect(startLaunchCopyContribution(emptyFact, emptyTool)).toBe('')
  })

  it('非 OK 启动工具不使用 finalFact 兜底，保留既有结果卡路径', () => {
    const failed = messageOf([startToolPart({status: 'failed', outcome: 'failed', result: '失败回执不应作为最终事实展示'})])
    const tool = failed.parts[0] as ToolPart
    expect(startLaunchResultMessage(tool)).toBe('')
    expect(shouldShowStartLaunchFinalFact(failed, tool)).toBe(false)
    expect(startLaunchCopyContribution(failed, tool)).toBeNull()
  })

  it('成功工具的文件名含 Error:/ .java 不进入内部诊断', () => {
    const success = startToolPart({
      result: '导入预检已创建：Error: 报表.java、Report.java 已受理'
    })
    expect(partDiagnosticOf(success)).toBeNull()
    expect(isPartResultInternal(success)).toBe(false)

    const failedTool = startToolPart({status: 'failed', outcome: 'failed', result: 'java.lang.IllegalStateException: boom'})
    expect(partDiagnosticOf(failedTool)).toBe('internal')
    expect(isPartResultInternal(failedTool)).toBe(true)
  })
})
