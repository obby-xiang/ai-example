import { logCaughtError } from '@/utils/log-caught-error'
import { isFunction } from 'lodash'
/**
 * 轮询治理：**单节奏**可见性纪律定时器封装。
 *
 * 只提供单节奏语义：`intervalMs` + `run`，每次到点即跑；不承担变节奏、冷进入升级、
 * 停用态谓词或即时刷新入口（均已无消费方）。可见性纪律与补刷作废见下方条目；
 * `CATCHUP_JITTER_MS` 为内部常量（**不可删**）——回可见错峰补刷的唯一取值来源，
 * 窗口上界 250ms。
 *
 * 行为（现存消费方依赖）：
 * - **单节奏**：`intervalMs` + `run`，每次到点即跑；
 * - **可见性纪律**：内部挂 `document` 的 `visibilitychange`——
 *   `hidden` → **停表**（清 interval；**不取消在途 run 的 promise**，在途请求照常落地）；
 *   `visible` → 先按 0~250ms 随机错峰延时补刷一次（**错峰作用于补刷本身**：多轮询点同时苏醒
 *   时请求被 250ms 窗口打散，不出现同一毫秒齐射），补刷落地后再按原节奏重新起表；
 *   **不补偿 hidden 期间错过的 tick**：后台错过的那些不发，回可见只补 1 次（避免"补账雪崩"）；
 * - **补刷作废（catchup invalidation）**：待办的可见补刷（`catchupTimer`）在再次 `hidden`
 *   （`pause`）与 `stop` 时一律 `clearTimeout` **作废** —— 状态切换后不会迟到触发，也不补账；
 * - **在途守卫 + 收尾补发**：`run` 返回 promise 时以落地为"本次结束"；到期撞在途只置 dirty，
 *   落地后**补发恰好 1 次**（多次合并 1 次），不丢刷新、不并发取数；`hidden` 期被挡下的 dirty
 *   保持置位，回 `visible` 的错峰补刷落地时恰好消费 1 次（hidden 期对后端 0 请求）；
 * - `stop/dispose`：幂等，卸载 visibilitychange 监听与作废待办。
 *
 * 现存消费方：作业跟踪快照轮询（`utils/job-watch.ts`）。
 */

/** 回可见补刷的错峰窗口上界（0~250ms 均匀取值，**作用于补刷本身**；内部常量，不对外导出）。 */
const CATCHUP_JITTER_MS = 250

export interface PollingControllerOptions {
  /** 轮询间隔（单节奏）。 */
  intervalMs: number
  /** 一次轮询动作；返回 promise 时其落地即"本次结束"（在途守卫与 dirty flag 以它为准）。 */
  run: () => void | Promise<void>
}

export interface PollingController {
  /** 起表（幂等：重复调用不产生第二个 interval）。开局就 hidden 时直接停表。 */
  start(): void
  /** 停表（幂等：重复调用不抛错），同时卸载 visibilitychange 监听与作废待办。 */
  stop(): void
}

export function createPollingController(options: PollingControllerOptions): PollingController {
  const intervalMs = options.intervalMs

  let timer: ReturnType<typeof setInterval> | null = null
  let catchupTimer: ReturnType<typeof setTimeout> | null = null
  let started = false
  let paused = false
  /** run 在途（`run` 返回 promise 时以它为准；同步 `run` 视为立即结束）。 */
  let running = false
  /** dirty flag：被在途守卫挡掉的刷新（不丢弃、收尾补发恰好 1 次、多次合并 1 次）。 */
  let dirty = false
  let listening = false

  const isHidden = (): boolean => typeof document !== 'undefined' && typeof document.hidden === 'boolean' && document.hidden

  function clearTimer(): void {
    if (timer !== null) {
      clearInterval(timer)
      timer = null
    }
  }

  function clearCatchup(): void {
    if (catchupTimer !== null) {
      clearTimeout(catchupTimer)
      catchupTimer = null
    }
  }

  /**
   * 收尾补发：被在途守卫挡掉的刷新在这里落地（恰好 1 次；多次阻挡已由 dirty 布尔合并）。
   * dirty 的清除在 invoke() 真正落地时做。
   */
  function flushPending(): void {
    if (!dirty) {
      return
    }
    invoke()
  }

  function settleRun(): void {
    running = false
    flushPending()
  }

  /**
   * 跑一次 `run`：在途时改记 dirty flag，否则发起并在落地时收尾补发。
   *
   * 双闸：
   * - `!started`（stop() 之后）→ 直接丢弃：控制器已收摊，不得再 invoke；
   * - `paused`（hidden 停表期）→ **只置 dirty 不发请求**：hidden 期对后端 0 请求，
   *   回 visible 的错峰补刷落地时恰好消费 1 次。
   */
  function invoke(): void {
    if (!started) {
      return
    }
    if (paused) {
      dirty = true
      return
    }
    if (running) {
      dirty = true
      return
    }
    dirty = false // 真正落地的那一次把待办清零：本次执行即补发本身
    running = true
    let result: void | Promise<void>
    try {
      result = options.run()
    } catch (error) {
        logCaughtError(error, 'utils/polling.ts:132', {dedupe: true})
      // 同步抛错：本次就此结束（异常出口由 `run` 自身承担：store 写 error 字段 / watcher 走 onError），
      // 仍走收尾补发，避免"挡掉的那次刷新"随异常一起丢。
      settleRun()
      return
    }
    const pending = result as Promise<void> | undefined
    if (pending !== undefined && isFunction(pending.then)) {
      // 两侧都按"本次结束"处理：tick 路径不产生未捕获 rejection（run 的错误由 run 自己的出口承担）。
      pending.then(settleRun, settleRun)
      return
    }
    settleRun()
  }

  /** 按当前节奏起表；清旧表防重复表并存。 */
  function arm(): void {
    clearTimer()
    timer = setInterval(onTick, intervalMs)
  }

  function onTick(): void {
    if (!started || paused) {
      return
    }
    invoke()
  }

  function pause(): void {
    paused = true
    clearTimer()
    // 补刷还没落地就又 hidden：作废（不补偿，也不留着醒来后再打一发旧的）
    clearCatchup()
  }

  function resume(): void {
    paused = false
    clearCatchup()
    // 可见补刷：先按 0~250ms 随机错峰延时（错峰作用于补刷本身），补刷落地后再按当前节奏重置表。
    // hidden 期间错过的 tick 不补偿 —— 只补这 1 次。
    const jitterMs = Math.random() * CATCHUP_JITTER_MS
    catchupTimer = setTimeout(() => {
      catchupTimer = null
      if (!started || paused) {
        return
      }
      invoke()
      arm()
    }, jitterMs)
  }

  function onVisibilityChange(): void {
    if (!started) {
      return
    }
    if (isHidden()) {
      if (!paused) {
        pause()
      }
      return
    }
    if (paused) {
      resume()
    }
  }

  function bindVisibility(): void {
    if (listening || typeof document === 'undefined') {
      return
    }
    document.addEventListener('visibilitychange', onVisibilityChange)
    listening = true
  }

  function unbindVisibility(): void {
    if (!listening || typeof document === 'undefined') {
      return
    }
    document.removeEventListener('visibilitychange', onVisibilityChange)
    listening = false
  }

  return {
    start(): void {
      if (started) {
        return // 幂等：重复 start 不再起第二个表
      }
      started = true
      paused = false
      bindVisibility()
      if (isHidden()) {
        paused = true // 开局就不可见：直接停表，回可见时按错峰补刷一次
        return
      }
      arm()
    },

    stop(): void {
      // 幂等：表/监听器已清则空操作，重复 stop 不抛错
      started = false
      paused = false
      dirty = false // 停表即作废待办：控制器已收摊，补发没有意义
      clearTimer()
      clearCatchup()
      unbindVisibility()
    }
  }
}
