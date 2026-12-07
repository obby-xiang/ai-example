/**
 * 作业跟踪器：**任务快照轮询**（用户裁决：任务进度直接轮询，不再建立必然 400 的任务事件通道）。
 *
 * 权威口径：终态一律以 `GET /api/jobs/{jobId}` 快照为准（`isJobFinal`）；进度/完成/失败
 * 都由同一份快照驱动，不再依赖任何 SSE 帧。原 `GET /api/tasks/{id}/events` 的 EventSource
 * 通道已从本入口移除（浏览器 EventSource 不能携带身份头，后端身份过滤器必然 400）。
 *
 * 轮询纪律（保持既有轮询能力不回退）：
 * - 固定 3s 快照节奏（`JOB_FALLBACK_POLL_MS`，可注入）；
 * - hidden 停表、visible 错峰补刷；撞在途守卫由 dirty flag 收尾补发，不丢弃；
 * - 同 job 不并发重复取数（in-flight 守卫）；终态快照落地即自制 dispose（`onFinal` 一次）；
 * - dispose 幂等：停表、abort 在途请求、`onDisposed` 一次。
 *
 * `onChannel` 保留为“当前为轮询模式”的提示（启动时一次）；不再有 realtime 态。
 */

import { jobsApi } from '@/api/jobs'
import { isJobFinal, type Job } from '@/types/job'
import { createPollingController } from '@/utils/polling'
import { logCaughtError } from '@/utils/log-caught-error'
import { toTaskIdText } from '@/utils/task-id'

/** 任务快照轮询间隔（3s）。 */
export const JOB_FALLBACK_POLL_MS = 3000

/** 任务进度通道状态：当前实现只有轮询。 */
export type JobChannelState = 'polling'

export interface JobWatchOptions {
  taskId: number | string
  jobId: number | string
  /** 每次取到的作业快照 */
  onSnapshot?: (job: Job) => void
  /** 作业进入终态（快照为准） */
  onFinal?: (job: Job) => void | Promise<void>
  /** 通道状态（当前实现固定为 polling；启动时通知一次） */
  onChannel?: (state: JobChannelState) => void
  /** 轮询间隔（缺省 JOB_FALLBACK_POLL_MS = 3s） */
  pollIntervalMs?: number
  /** 快照失败时的回调（网络抖动不该打断跟踪） */
  onError?: (error: unknown) => void
  /** 跟踪结束回调（终态自收/外部 dispose 谁先触发都只调一次；供注册表同步注销，F10） */
  onDisposed?: () => void
}

/**
 * 开始跟踪一个作业，返回停止函数（页面卸载/切作业时必须调用）。
 */
export function watchJob(options: JobWatchOptions): () => void {
  const taskId = toTaskIdText(options.taskId)
  const jobId = toTaskIdText(options.jobId)
  if (taskId === null || jobId === null) {
    return () => {}
  }
  const watchJobId: string = jobId
  const pollIntervalMs = options.pollIntervalMs ?? JOB_FALLBACK_POLL_MS
  let disposed = false
  const snapshotAbort = new AbortController()

  /**
   * 轮询交给可见性纪律控制器：`hidden` 停表（后台不再空转打后端）、`visible` 错峰补刷一次，
   * 撞在途守卫的刷新由 dirty flag 收尾补发（不丢弃）。
   */
  const poller = createPollingController({
    intervalMs: pollIntervalMs,
    run: () => syncSnapshot()
  })
  poller.start()
  options.onChannel?.('polling')

  /**
   * 在途那一发的 promise：撞在途守卫时**把在途这一发交回** controller，
   * 而不是返回一个已 resolve 的 promise —— 后者会让 controller 以为"本次已完成"，
   * 那次刷新就无声消失（轮询 tick 撞在途即此面：到点却没发）。
   * 交回在途 promise 后 controller 记 dirty flag，在途结束**补发恰好 1 次**（多次叠加合并 1 次）。
   */
  let inflight: Promise<void> | null = null

  function syncSnapshot(): void | Promise<void> {
    if (disposed) {
      return
    }
    if (inflight) {
      return inflight
    }
    inflight = (async () => {
      try {
        const job = await jobsApi.getJob(watchJobId, { signal: snapshotAbort.signal })
        // 在途期间可能已被回收（同 kind 重跑/卸载/终态自制）：此时快照作废 ——
        // 写回会把**上一个作业**的状态盖到新作业的展示位上，甚至按旧终态弹提示。
        if (disposed) {
          return
        }
        options.onSnapshot?.(job)
        if (isJobFinal(job.status)) {
          const finalJob = job
          dispose()
          void Promise.resolve(options.onFinal?.(finalJob))
            .catch((error) => logCaughtError(error, `job-watch:final:${finalJob.id ?? 0}`))
        }
      } catch (error) {
          logCaughtError(error, 'utils/job-watch.ts:250')
        // F8：与 resolve 面的 disposed 复检对称 —— dispose 后迟到失败不许再透传 onError
        // （此时回调已被回收语义作废，透传会把死跟踪的错误弹到新作业的展示位上）。
        if (!disposed) {
          options.onError?.(error)
        }
      } finally {
        inflight = null
      }
    })()
    return inflight
  }

  /** 资源收摊（幂等，不触发 `onDisposed`）：仅正常 dispose 路径进入。 */
  function teardown(): void {
    poller.stop() // 同时清 interval 与卸载 visibilitychange 监听
    snapshotAbort.abort()
  }

  function dispose(): void {
    if (disposed) {
      return
    }
    disposed = true
    teardown()
    // F10：通知注册表同步注销（终态自收时 dispose 不经注册表入口，靠本回调同步清理；
    // onDisposed 接线方 = 页面轮次收尾处，见 ImportWizardView）
    options.onDisposed?.()
  }

  void syncSnapshot()
  return dispose
}
