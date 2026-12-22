/**
 * 对话时序包 批3③a：前端工具执行结局（outcome 八态；本文件覆盖 ok / failed / unknown 主路径）。
 *
 * 覆盖测试锁：T4（动作表等待上界耗尽 → unknown+degraded）、T5（handler 结构化失败 /
 * 字符串兼容 / defaultExecutor 透传）、T6（执行器结构化返回三路解读）、T8（makeExecution
 * 工厂 = outcome 单一权威（ok 布尔镜像已退场），D1）。
 *
 * 风格照抄 tools-and-deadline.spec.ts：只驱动真实模块，不挂载面板。
 */
import { describe, expect, it, vi, beforeEach, afterEach } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import {
  executeFrontendTool,
  makeExecution,
  PAGE_READY_TIMEOUT_MS,
  registerFrontendToolExecutor,
  unregisterFrontendToolExecutor
} from '@/utils/frontend-tools'
import { registerPageHandler, unregisterPageHandler, useWorkspaceStore } from '@/stores/workspace'
import { useTaskStore } from '@/stores/task'
import type { FrontendToolExecution } from '@/types/tools'

// 桩掉真实路由：restore_task 契约动作只要求 router.push 结算（本用例测的是**其后**的
// 任务身份等待（isTaskIdentityBoundWithinTimeout → pollUntilReady）最后一拍与上界，不是导航本身）；
// 真实 router 会懒加载向导路由 chunk（SpreadJS），在 jsdom 下把用例拖过 5s 超时，与断言目标无关。
vi.mock('@/router', () => ({
  default: { push: async () => undefined },
  ROUTE_NAMES: new Proxy({}, { get: (_target, key) => String(key) })
}))

beforeEach(() => {
  setActivePinia(createPinia())
  vi.useFakeTimers()
})

afterEach(() => {
  vi.useRealTimers()
})

describe('批3③a T8：makeExecution 工厂 —— outcome 单一权威（D1）', () => {
  it("outcome 'ok' ⇒ outcome ok；'failed' / 'unknown' ⇒ 非 ok（ok 布尔镜像已退场）", () => {
    expect(makeExecution({ outcome: 'ok', availability: 'available', result: 'r' }))
      .toMatchObject({ outcome: 'ok', availability: 'available', result: 'r' })
    expect(makeExecution({ outcome: 'failed', availability: 'degraded', result: 'r' }))
      .toMatchObject({ outcome: 'failed' })
    expect(makeExecution({ outcome: 'unknown', availability: 'degraded', result: 'r' }))
      .toMatchObject({ outcome: 'unknown' })
  })

  it('reason 透传；缺省不产 reason 键', () => {
    const withReason = makeExecution({ outcome: 'unknown', availability: 'degraded', result: 'r', reason: '执行器预算到期' })
    expect(withReason.reason).toBe('执行器预算到期')
    expect('reason' in makeExecution({ outcome: 'ok', availability: 'available', result: 'r' })).toBe(false)
  })
})

describe('批3③a T5：runPageHandler 结局解读（A3）', () => {
  it('handler 返回结构化 {ok:false, reason} ⇒ outcome failed（确定性失败，D2）', async () => {
    registerPageHandler('probe.structured-fail', () => ({ ok: false, reason: '表格引擎加载失败' }))
    const execution = await executeFrontendTool({ name: 'probe.structured-fail', args: {}, budgetMs: 5_000 })
    expect(execution).toMatchObject({ outcome: 'failed', availability: 'degraded' })
    expect(execution.result).toContain('表格引擎加载失败')
    unregisterPageHandler('probe.structured-fail')
  })

  it('handler 返回字符串 ⇒ outcome ok（兼容解读不变，D3(iii)）', async () => {
    registerPageHandler('probe.string-ok', () => '已完成某事')
    const execution = await executeFrontendTool({ name: 'probe.string-ok', args: {}, budgetMs: 5_000 })
    expect(execution).toMatchObject({ outcome: 'ok', availability: 'available' })
    expect(execution.result).toBe('已完成某事')
    unregisterPageHandler('probe.string-ok')
  })

  it('handler 返回畸形/缺省结构 ⇒ outcome unknown（不伪造成功；合法三态不变）', async () => {
    const malformed: Array<[string, () => unknown]> = [
      ['undefined', () => undefined],
      ['null', () => null],
      ['{}', () => ({})],
      ['{ok:null}', () => ({ ok: null })],
      ["{ok:'false'}", () => ({ ok: 'false' })],
      ['{ok:1}', () => ({ ok: 1 })]
    ]
    for (const [name, handler] of malformed) {
      registerPageHandler('probe.malformed', handler)
      const execution = await executeFrontendTool({ name: 'probe.malformed', args: {}, budgetMs: 5_000 })
      expect(execution.outcome, name).toBe('unknown')
      expect(execution.availability, name).toBe('degraded')
      expect(execution.result, name).not.toContain('已执行')
      expect(execution.result, name).toContain('执行结果未确认')
      unregisterPageHandler('probe.malformed')
    }

    registerPageHandler('probe.string-ok-control', () => '已完成某事')
    expect((await executeFrontendTool({ name: 'probe.string-ok-control', args: {}, budgetMs: 5_000 })))
      .toMatchObject({ outcome: 'ok', availability: 'available', result: '已完成某事' })
    unregisterPageHandler('probe.string-ok-control')

    registerPageHandler('probe.structured-ok', () => ({ ok: true, result: '结构化成功' }))
    expect((await executeFrontendTool({ name: 'probe.structured-ok', args: {}, budgetMs: 5_000 })))
      .toMatchObject({ outcome: 'ok', availability: 'available', result: '结构化成功' })
    unregisterPageHandler('probe.structured-ok')

    registerPageHandler('probe.structured-fail-control', () => ({ ok: false, reason: '确定性失败' }))
    expect((await executeFrontendTool({ name: 'probe.structured-fail-control', args: {}, budgetMs: 5_000 })))
      .toMatchObject({ outcome: 'failed', availability: 'degraded', result: '确定性失败' })
    unregisterPageHandler('probe.structured-fail-control')
  })

})

describe('批3③a T6：执行器返回 FrontendToolExecution 的结构化解读（A4）', () => {
  it('执行器返回结构化失败 ⇒ 按结构化落 failed（不被成功支包）', async () => {
    registerFrontendToolExecutor('download_export_files', () => ({
      availability: 'degraded',
      outcome: 'failed',
      result: '前置校验失败：结果不存在'
    } satisfies FrontendToolExecution))
    const workspace = useWorkspaceStore()
    workspace.enterPage({ pageId: 'export', page: 'export', taskType: 'EXPORT', step: 'EXPORT', taskId: 7 })
    const execution = await executeFrontendTool({
      name: 'download_export_files',
      args: { taskId: 7, defCodes: ['DEMO'] },
      budgetMs: 5_000
    })
    expect(execution).toMatchObject({ outcome: 'failed', availability: 'degraded' })
    unregisterFrontendToolExecutor('download_export_files')
  })

  it('执行器返回字符串 ⇒ ok（兼容）', async () => {
    registerFrontendToolExecutor('download_export_files', () => '已发起下载')
    const workspace = useWorkspaceStore()
    workspace.enterPage({ pageId: 'export', page: 'export', taskType: 'EXPORT', step: 'EXPORT', taskId: 7 })
    const execution = await executeFrontendTool({
      name: 'download_export_files',
      args: { taskId: 7, defCodes: ['DEMO'] },
      budgetMs: 5_000
    })
    expect(execution).toMatchObject({ outcome: 'ok' })
    unregisterFrontendToolExecutor('download_export_files')
  })

  it('执行器 throw ⇒ failed（负例，既有 catch 路径不变）', async () => {
    registerFrontendToolExecutor('download_export_files', () => {
      throw new Error('前置校验未通过')
    })
    const workspace = useWorkspaceStore()
    workspace.enterPage({ pageId: 'export', page: 'export', taskType: 'EXPORT', step: 'EXPORT', taskId: 7 })
    const execution = await executeFrontendTool({
      name: 'download_export_files',
      args: { taskId: 7, defCodes: ['DEMO'] },
      budgetMs: 5_000
    })
    expect(execution).toMatchObject({ outcome: 'failed', availability: 'degraded' })
    unregisterFrontendToolExecutor('download_export_files')
  })

  it('R-156 必填非空：defCodes 为空数组 ⇒ 参数校验期即不可用（执行器根本不被调用）', async () => {
    const call = vi.fn(() => '不应被执行')
    registerFrontendToolExecutor('download_export_files', call)
    const execution = await executeFrontendTool({
      name: 'download_export_files',
      args: { taskId: 7, defCodes: [] },
      budgetMs: 5_000
    })
    expect(execution).toMatchObject({ outcome: 'failed', availability: 'unavailable' })
    expect(execution.result).toContain('defCodes')
    expect(call).not.toHaveBeenCalled()
    unregisterFrontendToolExecutor('download_export_files')
  })
})

describe('A-04 新规：navigate_to(export) 路由已结算 ⇒ 成功（页面探针不参与成败）', () => {
  it('export 页能力 handler 从未注册 ⇒ ok + 「已打开目标页面」', async () => {
    // 现场：open_page 契约动作被受理（router.push 结算），但 export 页能力 handler 从未注册。
    // 新规：路由已成功即工具成功；handler 注册时序不得把导航改判成 failed。
    const workspace = useWorkspaceStore()
    workspace.enterPage({ pageId: 'tasks', page: 'tasks', taskType: null, step: null, taskId: null })
    const execution = await executeFrontendTool({ name: 'navigate_to', args: { page: 'export' }, budgetMs: 30_000 })
    expect(execution.outcome).toBe('ok')
    expect(execution.result).toBe('已打开目标页面。')
    expect(execution.code).not.toBe('UI_PAGE_NOT_READY')
  })
})

describe('pollUntilReady 终点口径（frontend-tools）：任务身份等待到点后的最后一拍现场就绪 ⇒ 按成功处理', () => {
  it('到点那一拍仍是旧值、delay(0) 之后的一拍已满足任务身份 ⇒ restore_task 成功，且上界不延长', async () => {
    // 现场（实测形态）：8.000s 读到未绑定、任务身份约 8.0–8.13s 才落位 —— 判定若只用"到点那一拍"，
    // 绑定正好落在 deadline 与回执之间的空档里。本回归把这一拍做成可控：
    // 到点前恒未绑定；到点后的第一次读仍是旧值；紧接着（delay(0) 之后）的那次读已经绑定。
    const TIMEOUT_MS = PAGE_READY_TIMEOUT_MS
    const taskId = 7
    const workspace = useWorkspaceStore()
    useTaskStore().knownTaskTypes[String(taskId)] = 'EXPORT'
    let startedAt = 0
    let observesAfterDeadline = 0
    Object.defineProperty(workspace, 'taskId', {
      configurable: true,
      get(): string | null {
        if (Date.now() < startedAt + TIMEOUT_MS) return null
        observesAfterDeadline += 1
        return observesAfterDeadline === 1 ? null : String(taskId)
      }
    })
    startedAt = Date.now()
    const pending = executeFrontendTool({
      name: 'restore_task',
      args: { taskId },
      budgetMs: TIMEOUT_MS + 5_000
    })
    await vi.advanceTimersByTimeAsync(TIMEOUT_MS) // 到点那一拍（到点前恒未绑定，故这一拍仍是旧值）
    await vi.advanceTimersByTimeAsync(1) // 让到点后结算的那一拍（delay(0)）跑完

    const execution = await pending
    expect(execution.outcome).toBe('ok')
    expect(execution.result).toBe(`已打开任务 #${taskId}。`)
    expect(observesAfterDeadline).toBe(2) // 到点一拍 + 结算后的最后一拍
    // 上界不延长：多花的是"结算一拍"的 1ms，不是一个轮询间隔（50ms），更没有重试
    expect(Date.now() - startedAt).toBeLessThanOrEqual(TIMEOUT_MS + 1)
  })
})
