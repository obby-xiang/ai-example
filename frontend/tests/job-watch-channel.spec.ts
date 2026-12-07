/**
 * 任务进度通道纪律（直接轮询批）：任务事件流（`GET /api/tasks/{id}/events`）从本入口退休，
 * 原 SSE 主通道 / 帧空闲看门狗不再有被测对象；保留面 = 快照节奏、错峰补刷与 dirty flag
 * 收尾、终态自收、jobId 归一。
 *
 * 新增行为的 RED/GREEN 见 `job-watch-direct-poll.spec.ts`；本 spec 锁**不回退**的纪律：
 * - 启动只通知一次 `polling`（无 realtime 态）；
 * - 每次都按归一后的 jobId 取快照（不得混入 taskId）；
 * - 回可见补刷撞在途 ⇒ 收尾补发恰好 1 次（不丢刷新、不并发）；
 * - 终态快照落地 ⇒ onFinal 一次、计时器归零、不再取数。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

const api = vi.hoisted(() => ({ getJob: vi.fn() }))

vi.mock('@/api/jobs', () => ({ jobsApi: { getJob: api.getJob } }))

import { JOB_FALLBACK_POLL_MS, watchJob } from '@/utils/job-watch'
import type { Job, JobStatus } from '@/types/job'

/** 错峰桩默认值：0.5 ⇒ 125ms（与 utils/polling.ts 的 0~250ms 窗口同口径）。 */
const RANDOM_STUB = 0.5
const JITTER_MS = RANDOM_STUB * 250

function makeJob(status: JobStatus, id = 101): Job {
  return {
    id,
    taskId: 1,
    jobType: 'IMPORT',
    status,
    progress: 0,
    total: 0,
    errorCount: 0,
    warningCount: 0,
    items: []
  }
}

function deferred<T>(): { promise: Promise<T>; resolve: (value: T) => void } {
  let resolve!: (value: T) => void
  const promise = new Promise<T>((res) => {
    resolve = res
  })
  return { promise, resolve }
}

/** 让挂起的 promise 链全部落地。 */
async function flush(): Promise<void> {
  for (let i = 0; i < 4; i += 1) {
    await vi.advanceTimersByTimeAsync(0)
  }
}

function pollCount(): number {
  return api.getJob.mock.calls.length
}

/** jsdom 的 `document.hidden` 只读（原型 getter）⇒ 覆写为自身访问器属性。 */
function setDocumentHidden(hidden: boolean): void {
  Object.defineProperty(document, 'hidden', { configurable: true, get: () => hidden })
}

function restoreDocumentHidden(): void {
  delete (document as unknown as { hidden?: boolean }).hidden
}

function hide(): void {
  setDocumentHidden(true)
  document.dispatchEvent(new Event('visibilitychange'))
}

function show(): void {
  setDocumentHidden(false)
  document.dispatchEvent(new Event('visibilitychange'))
}

const live: Array<() => void> = []

function startWatch(options: Parameters<typeof watchJob>[0]): () => void {
  const stop = watchJob(options)
  live.push(stop)
  return stop
}

beforeEach(() => {
  api.getJob.mockReset()
  api.getJob.mockResolvedValue(makeJob('RUNNING'))
  restoreDocumentHidden()
  vi.useFakeTimers()
  vi.spyOn(Math, 'random').mockReturnValue(RANDOM_STUB)
})

afterEach(() => {
  while (live.length) {
    live.pop()?.()
  }
  vi.restoreAllMocks()
  vi.useRealTimers()
  restoreDocumentHidden()
})

describe('utils/job-watch.ts · 轮询通道纪律（SSE / 看门狗退休后的保留面）', () => {
  it('onChannel-polling-once：启动只通知一次 polling，周期快照不再重复通知（无 realtime 态）', async () => {
    const onChannel = vi.fn()
    startWatch({ taskId: 1, jobId: 101, onChannel })
    await flush()

    expect(onChannel).toHaveBeenCalledTimes(1)
    expect(onChannel).toHaveBeenCalledWith('polling')

    await vi.advanceTimersByTimeAsync(JOB_FALLBACK_POLL_MS * 2)
    expect(pollCount()).toBe(3)
    expect(onChannel).toHaveBeenCalledTimes(1)
  })

  it('jobid-normalized-string：所有快照拉取都用归一后的 jobId（taskId 不得混入）', async () => {
    startWatch({ taskId: 999, jobId: 101 })
    await flush()
    await vi.advanceTimersByTimeAsync(JOB_FALLBACK_POLL_MS)

    expect(pollCount()).toBe(2)
    for (const [jobId] of api.getJob.mock.calls) {
      expect(jobId).toBe('101')
    }
  })

  it('dirty-visible-collision：回可见补刷撞在途 ⇒ 收尾补发恰好 1 次（多次叠加合并）', async () => {
    const first = deferred<Job>()
    api.getJob.mockReturnValueOnce(first.promise) // 开局首拉挂住（在途）
    startWatch({ taskId: 1, jobId: 101 })
    expect(pollCount()).toBe(1)

    hide()
    show()
    await vi.advanceTimersByTimeAsync(JITTER_MS) // 回可见错峰补刷：撞在途守卫
    await flush()
    expect(pollCount()).toBe(1)

    hide()
    show()
    await vi.advanceTimersByTimeAsync(JITTER_MS) // 第二次补刷叠加：仍不并发
    await flush()
    expect(pollCount()).toBe(1)

    first.resolve(makeJob('RUNNING'))
    await flush()
    expect(pollCount()).toBe(2) // 收尾补发恰好 1 次（两次阻挡合并）
  })

  it('final-releases-timers：终态快照 ⇒ onFinal 一次、计时器归零、之后不再取数', async () => {
    api.getJob.mockResolvedValueOnce(makeJob('RUNNING'))
    const onFinal = vi.fn()
    startWatch({ taskId: 1, jobId: 101, onFinal })
    await flush()
    expect(onFinal).not.toHaveBeenCalled()
    expect(vi.getTimerCount()).toBeGreaterThan(0) // 3s 轮询表在册

    api.getJob.mockResolvedValue(makeJob('COMPLETED'))
    await vi.advanceTimersByTimeAsync(JOB_FALLBACK_POLL_MS)
    await flush()

    expect(onFinal).toHaveBeenCalledTimes(1)
    expect(onFinal.mock.calls[0]?.[0]?.status).toBe('COMPLETED')
    expect(vi.getTimerCount()).toBe(0) // 轮询表随终态自收释放

    const after = pollCount()
    await vi.advanceTimersByTimeAsync(JOB_FALLBACK_POLL_MS * 5)
    expect(pollCount()).toBe(after)
  })
})
