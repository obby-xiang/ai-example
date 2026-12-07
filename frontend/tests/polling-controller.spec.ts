/**
 * 手动刷新批（S2，M2 + F1）：`utils/polling.ts` 瘦身后的**单节奏可见性纪律控制器**。
 *
 * 本 spec 锁的契约（TDD 口径，先 RED 后 GREEN）：
 * - **单节奏**：只认 `intervalMs` + `run`；**没有**条件自刷的双速语义
 *   （`shouldRun` / `desiredIntervalMs` / `fallbackIntervalMs` 全部随任务中心自刷摘除）；
 * - **没有** `resync`（F2 冷进入升级的消费者已不存在）与 `isPaused`（hidden 停表状态无读取方）；
 * - **可见性纪律保留**：`hidden` 停表（不取消在途 run）、`visible` 先按 0~250ms 随机错峰补刷一次
 *   再重置节奏，**不补偿 hidden 期间错过的 tick**（hidden 期零请求）；
 * - **在途守卫 + 收尾补发**：`run` 返回 promise 时以落地为"本次结束"；到期撞在途只记 dirty，
 *   落地后**补发恰好 1 次**（多次合并 1 次）；
 * - **已退休的控制器入口**：`refreshNow` / `setIntervals` / `suspendTimers` / `resumeTimers`
 *   随 SSE 事件驱动面一起删除，不再存在（由 `contract-slimmed` 锁定）；
 * - **幂等**：重复 `start()` 不产生第二个 interval、重复 `stop()` 不抛错且卸载监听。
 *
 * 桩件口径：`document.hidden` 在 jsdom 里只读 ⇒ 用 `Object.defineProperty` 覆写自身属性
 * （afterEach 删除自有权以还原本体）；错峰延迟用 `vi.spyOn(Math, 'random')` 可控桩
 * （默认 0.5 ⇒ 125ms，边界见 `catchup-jitter-window`）；时间推进一律 `vi.useFakeTimers()`。
 */
import { afterEach, beforeEach, describe, expect, it, vi, type Mock } from 'vitest'

import { createPollingController, type PollingController } from '@/utils/polling'

/** 错峰桩默认值：0.5 ⇒ 125ms（0~250ms 窗口的中点）。 */
const RANDOM_STUB = 0.5
const JITTER_MS = RANDOM_STUB * 250

/** 基准节奏（generic 单节奏；历史 4s 口径遗留为通用测试节奏）。 */
const BASE_MS = 4000

function deferred<T>(): { promise: Promise<T>; resolve: (value: T) => void } {
  let resolve!: (value: T) => void
  const promise = new Promise<T>((res) => {
    resolve = res
  })
  return { promise, resolve }
}

/** jsdom 的 `document.hidden` 只读（原型 getter）⇒ 覆写为自身访问器属性。 */
function setDocumentHidden(hidden: boolean): void {
  Object.defineProperty(document, 'hidden', { configurable: true, get: () => hidden })
}

function restoreDocumentHidden(): void {
  delete (document as unknown as { hidden?: boolean }).hidden
}

/** 切走 / 切回：listener 是同步的，不需要推进时钟。 */
function hide(): void {
  setDocumentHidden(true)
  document.dispatchEvent(new Event('visibilitychange'))
}

function show(): void {
  setDocumentHidden(false)
  document.dispatchEvent(new Event('visibilitychange'))
}

interface ControllerConfig {
  intervalMs?: number
  run?: () => void | Promise<void>
}

/** 建一个带可观测 `run` 的 controller；`count()` 让"恰好 N 次"的断言读起来就是计数。 */
function makeHarness(config: ControllerConfig = {}): {
  controller: PollingController
  run: Mock
  count: () => number
} {
  const run = vi.fn(config.run ?? (() => {}))
  const controller = createPollingController({
    intervalMs: config.intervalMs ?? BASE_MS,
    run
  })
  return { controller, run, count: () => run.mock.calls.length }
}

/** 用例收尾统一 stop（避免监听器/表跨用例残留，`vi.getTimerCount()` 才有意义）。 */
const live: PollingController[] = []
function launched(controller: PollingController): PollingController {
  live.push(controller)
  return controller
}

/** start + 登记（用例收尾由 afterEach 统一 stop）。 */
function started(controller: PollingController): void {
  controller.start()
  launched(controller)
}

beforeEach(() => {
  vi.useFakeTimers()
  vi.spyOn(Math, 'random').mockReturnValue(RANDOM_STUB)
  restoreDocumentHidden()
})

afterEach(() => {
  while (live.length) {
    live.pop()?.stop()
  }
  vi.restoreAllMocks()
  vi.useRealTimers()
  restoreDocumentHidden()
})

describe('utils/polling.ts · 单节奏可见性纪律控制器（S2 契约）', () => {
  it('contract-slimmed：无 resync / isPaused / shouldRun 双速面，且即时刷新/换节奏/停用恢复入口已退休', () => {
    const { controller } = makeHarness()
    const face = controller as unknown as Record<string, unknown>
    expect(face.resync).toBeUndefined()
    expect(face.isPaused).toBeUndefined()
    expect('resync' in controller).toBe(false)
    expect('isPaused' in controller).toBe(false)
    expect('refreshNow' in controller).toBe(false)
    expect('setIntervals' in controller).toBe(false)
    expect('suspendTimers' in controller).toBe(false)
    expect('resumeTimers' in controller).toBe(false)
  })

  it('single-rhythm-tick：单节奏起表，按 intervalMs 周期触发', async () => {
    const { controller, count } = makeHarness()
    started(controller)

    await vi.advanceTimersByTimeAsync(BASE_MS - 1)
    expect(count()).toBe(0)
    await vi.advanceTimersByTimeAsync(1)
    expect(count()).toBe(1)

    await vi.advanceTimersByTimeAsync(BASE_MS)
    expect(count()).toBe(2)
    await vi.advanceTimersByTimeAsync(BASE_MS)
    expect(count()).toBe(3)
  })

  it('hidden-stops-tick：hidden 后推进任意时长，run 0 次调用（hidden 期零请求）', async () => {
    const { controller, count } = makeHarness()
    started(controller)

    await vi.advanceTimersByTimeAsync(BASE_MS)
    expect(count()).toBe(1)

    hide()
    await vi.advanceTimersByTimeAsync(5 * BASE_MS)
    expect(count()).toBe(1)
  })

  it('visible-single-catchup：visible 后恰好补 1 次 run，随后按原周期继续', async () => {
    const { controller, count } = makeHarness()
    started(controller)
    await vi.advanceTimersByTimeAsync(1000)
    hide()
    await vi.advanceTimersByTimeAsync(10 * BASE_MS)
    expect(count()).toBe(0)

    show()
    expect(count()).toBe(0) // 错峰作用于补刷本身：补刷不抢跑在 visible 同步栈里
    await vi.advanceTimersByTimeAsync(JITTER_MS)
    expect(count()).toBe(1) // 恰好 1 次补刷

    await vi.advanceTimersByTimeAsync(BASE_MS)
    expect(count()).toBe(2) // 随后按原周期
  })

  it('no-missed-tick-compensation：hidden 期间推进 N 倍周期，visible 后总调用数 = 1（补刷）+ 后续真实应发数（不补发错过的 tick）', async () => {
    const { controller, count } = makeHarness()
    started(controller)
    await vi.advanceTimersByTimeAsync(BASE_MS)
    expect(count()).toBe(1)

    hide()
    await vi.advanceTimersByTimeAsync(10 * BASE_MS) // hidden 期间错过 10 个 tick
    expect(count()).toBe(1)

    show()
    await vi.advanceTimersByTimeAsync(JITTER_MS)
    expect(count()).toBe(2) // 只有 1 次补刷，错过的 10 个不补偿
    await vi.advanceTimersByTimeAsync(BASE_MS)
    expect(count()).toBe(3)
    await vi.advanceTimersByTimeAsync(BASE_MS)
    expect(count()).toBe(4)
  })

  it('catchup-jitter-window：Math.random 桩下 visible 补刷延时落在 0~250ms；同一假时钟口径下"推进 ≤250ms 窗口内观测恰好 1 次 run"', async () => {
    const random = vi.spyOn(Math, 'random').mockReturnValue(0.999) // ⇒ ≈249.75ms（窗口上界侧）
    const upper = makeHarness()
    started(upper.controller)
    hide()
    show()
    expect(random).toHaveBeenCalled()
    expect(upper.count()).toBe(0) // 补刷不在 visible 的同步栈里抢跑
    await vi.advanceTimersByTimeAsync(250) // ≤250ms 窗口
    expect(upper.count()).toBe(1) // 窗口内恰好 1 次
    await vi.advanceTimersByTimeAsync(250)
    expect(upper.count()).toBe(1) // 补刷不重复发

    // 错峰量随 Math.random 线性取值（不是写死 250ms 常量）：0.4 ⇒ 100ms
    random.mockReturnValue(0.4)
    const lower = makeHarness()
    started(lower.controller)
    hide()
    show()
    await vi.advanceTimersByTimeAsync(99)
    expect(lower.count()).toBe(0)
    await vi.advanceTimersByTimeAsync(1)
    expect(lower.count()).toBe(1)
  })

  it('inflight-not-cancelled：hidden 时刻已发出的 run promise 仍可 resolve（run 被调用过且 promise 完成）', async () => {
    const pending = deferred<void>()
    const run = vi.fn(() => pending.promise)
    const harness = makeHarness({ run })
    const { controller, count } = harness
    started(controller)

    await vi.advanceTimersByTimeAsync(BASE_MS)
    expect(count()).toBe(1)
    expect(run).toHaveBeenCalledTimes(1)

    let settled = false
    void pending.promise.then(() => {
      settled = true
    })

    hide()
    await vi.advanceTimersByTimeAsync(5 * BASE_MS)
    expect(count()).toBe(1) // 停表：hidden 期间不再发新的

    pending.resolve()
    await vi.advanceTimersByTimeAsync(0)
    expect(settled).toBe(true) // 在途那一发不被取消，照常 resolve
  })

  it('hidden-inflight-dirty-visible-catchup：第一跳在途、第二跳撞在途置 dirty；hidden 后 resolve 不补发也不推进周期；visible+jitter 恰好补 1 次并恢复周期', async () => {
    const first = deferred<void>()
    const run = vi.fn<() => void | Promise<void>>()
    run.mockReturnValueOnce(first.promise).mockReturnValue(undefined)
    const { controller, count } = makeHarness({ run })
    started(controller)

    await vi.advanceTimersByTimeAsync(BASE_MS) // 第一跳：在途
    expect(count()).toBe(1)

    await vi.advanceTimersByTimeAsync(BASE_MS) // 第二跳：撞在途 ⇒ 只置 dirty（不并发）
    expect(count()).toBe(1)

    hide() // hidden：停表
    first.resolve() // 在途落地：dirty 仍在，但 hidden 不得发请求
    await vi.advanceTimersByTimeAsync(0)
    expect(count()).toBe(1)

    await vi.advanceTimersByTimeAsync(5 * BASE_MS) // hidden 期推进多个周期：仍 0 新请求
    expect(count()).toBe(1)

    show()
    expect(count()).toBe(1) // 补刷不在 visible 同步栈抢跑
    await vi.advanceTimersByTimeAsync(JITTER_MS)
    expect(count()).toBe(2) // 恰好消费 dirty 一次

    await vi.advanceTimersByTimeAsync(BASE_MS)
    expect(count()).toBe(3) // 周期恢复
    await vi.advanceTimersByTimeAsync(BASE_MS)
    expect(count()).toBe(4)
  })

  it('start-stop-idempotent：重复 start 不产第二个 interval（run 调用频率不变）、重复 stop 不抛错', async () => {
    const { controller, count } = makeHarness()
    started(controller)
    controller.start()
    controller.start()

    await vi.advanceTimersByTimeAsync(3 * BASE_MS)
    expect(count()).toBe(3) // 起了第二个 interval 就会是 6
    expect(vi.getTimerCount()).toBe(1) // 同刻只有一个表

    controller.stop()
    expect(() => controller.stop()).not.toThrow()
    expect(vi.getTimerCount()).toBe(0)
    await vi.advanceTimersByTimeAsync(60_000)
    expect(count()).toBe(3)

    hide()
    show()
    await vi.advanceTimersByTimeAsync(60_000)
    expect(count()).toBe(3) // 监听器已卸载：停表状态不再翻转
  })
})
