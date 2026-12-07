/**
 * 任务进度直接轮询：watchJob 不再建任务事件 SSE（EventSource 必然 400），
 * 只以 GET /api/jobs/{jobId} 快照驱动进度/完成/失败。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

const api = vi.hoisted(() => ({ getJob: vi.fn(), openTaskEvents: vi.fn() }))

vi.mock('@/api/jobs', () => ({ jobsApi: { getJob: api.getJob } }))
vi.mock('@/api/tasks', () => ({ tasksApi: { openTaskEvents: api.openTaskEvents } }))

import { watchJob, JOB_FALLBACK_POLL_MS } from '@/utils/job-watch'
import type { Job, JobStatus } from '@/types/job'

function makeJob(status: JobStatus, id = 101, progress = 0, total = 10): Job {
  return {
    id,
    taskId: 1,
    jobType: 'EXPORT',
    status,
    progress,
    total,
    errorCount: 0,
    warningCount: 0,
    items: []
  }
}

function deferred<T>(): { promise: Promise<T>; resolve: (value: T) => void; reject: (reason: unknown) => void } {
  let resolve!: (value: T) => void
  let reject!: (reason: unknown) => void
  const promise = new Promise<T>((res, rej) => {
    resolve = res
    reject = rej
  })
  return { promise, resolve, reject }
}

async function flush(): Promise<void> {
  for (let i = 0; i < 4; i += 1) {
    await vi.advanceTimersByTimeAsync(0)
  }
}

function setDocumentHidden(hidden: boolean): void {
  Object.defineProperty(document, 'hidden', { configurable: true, get: () => hidden })
}

function restoreDocumentHidden(): void {
  delete (document as unknown as { hidden?: boolean }).hidden
}

const live: Array<() => void> = []
function start(options: Parameters<typeof watchJob>[0]): () => void {
  const stop = watchJob(options)
  live.push(stop)
  return stop
}

beforeEach(() => {
  api.getJob.mockReset().mockResolvedValue(makeJob('RUNNING'))
  api.openTaskEvents.mockReset()
  // 全程不提供 EventSource 全局：任何构造尝试都会抛 ReferenceError（被 onError 捕获）
  delete (globalThis as unknown as { EventSource?: unknown }).EventSource
  restoreDocumentHidden()
  vi.useFakeTimers()
})

afterEach(() => {
  while (live.length > 0) {
    live.pop()?.()
  }
  vi.useRealTimers()
  restoreDocumentHidden()
  delete (globalThis as unknown as { EventSource?: unknown }).EventSource
})

describe('watchJob 直接轮询（无事件流）', () => {
  it('启动即轮询：首拉 + 3s 节奏，openTaskEvents 零调用，无全局 EventSource 也能跑', async () => {
    const onError = vi.fn()
    const stop = start({ taskId: 1, jobId: 101, onError })
    await flush()
    expect(api.getJob).toHaveBeenCalledTimes(1)
    expect(api.openTaskEvents).not.toHaveBeenCalled()
    expect(onError).not.toHaveBeenCalled() // 没有 EventSource 全局也不应触发任何构造错误

    await vi.advanceTimersByTimeAsync(JOB_FALLBACK_POLL_MS)
    expect(api.getJob).toHaveBeenCalledTimes(2)
    await vi.advanceTimersByTimeAsync(JOB_FALLBACK_POLL_MS)
    expect(api.getJob).toHaveBeenCalledTimes(3)
    expect(api.openTaskEvents).not.toHaveBeenCalled()
    expect(onError).not.toHaveBeenCalled()
    stop()
  })

  it('完成：快照 RUNNING→COMPLETED ⇒ onFinal 恰好 1 次、onDisposed 1 次，之后零轮询', async () => {
    api.getJob
      .mockResolvedValueOnce(makeJob('RUNNING'))
      .mockResolvedValueOnce(makeJob('COMPLETED'))
    const onFinal = vi.fn()
    const onDisposed = vi.fn()
    start({ taskId: 1, jobId: 101, onFinal, onDisposed })
    await flush()
    await vi.advanceTimersByTimeAsync(JOB_FALLBACK_POLL_MS)
    await flush()

    expect(onFinal).toHaveBeenCalledTimes(1)
    expect(onFinal.mock.calls[0][0].status).toBe('COMPLETED')
    expect(onDisposed).toHaveBeenCalledTimes(1)
    expect(api.openTaskEvents).not.toHaveBeenCalled()

    const calls = api.getJob.mock.calls.length
    await vi.advanceTimersByTimeAsync(JOB_FALLBACK_POLL_MS * 5)
    expect(api.getJob).toHaveBeenCalledTimes(calls)
  })

  it('失败：快照 reject ⇒ onError 1 次，下一拍继续轮询', async () => {
    api.getJob
      .mockRejectedValueOnce(new Error('network down'))
      .mockResolvedValue(makeJob('RUNNING'))
    const onError = vi.fn()
    start({ taskId: 1, jobId: 101, onError })
    await flush()
    expect(onError).toHaveBeenCalledTimes(1)
    expect(api.openTaskEvents).not.toHaveBeenCalled()

    await vi.advanceTimersByTimeAsync(JOB_FALLBACK_POLL_MS)
    await flush()
    expect(onError).toHaveBeenCalledTimes(1)
    expect(api.getJob).toHaveBeenCalledTimes(2)
  })

  it('dispose：停止轮询、在途快照不写回、onDisposed 一次', async () => {
    const slow = deferred<Job>()
    api.getJob.mockReturnValueOnce(slow.promise)
    const onSnapshot = vi.fn()
    const onDisposed = vi.fn()
    const stop = start({ taskId: 1, jobId: 101, onSnapshot, onDisposed })
    await flush()
    expect(api.getJob).toHaveBeenCalledTimes(1)
    expect(api.openTaskEvents).not.toHaveBeenCalled()

    stop()
    expect(onDisposed).toHaveBeenCalledTimes(1)
    slow.resolve(makeJob('RUNNING'))
    await flush()
    expect(onSnapshot).not.toHaveBeenCalled()

    await vi.advanceTimersByTimeAsync(JOB_FALLBACK_POLL_MS * 5)
    expect(api.getJob).toHaveBeenCalledTimes(1)
  })

  it('多 watcher：不同 job 各自轮询、互不回收', async () => {
    api.getJob.mockImplementation((jobId: string) => Promise.resolve(makeJob('RUNNING', Number(jobId))))
    const stopA = start({ taskId: 1, jobId: 201 })
    const stopB = start({ taskId: 1, jobId: 202 })
    await flush()
    expect(api.getJob).toHaveBeenCalledWith('201', expect.anything())
    expect(api.getJob).toHaveBeenCalledWith('202', expect.anything())
    expect(api.openTaskEvents).not.toHaveBeenCalled()

    stopA()
    api.getJob.mockClear()
    await vi.advanceTimersByTimeAsync(JOB_FALLBACK_POLL_MS)
    expect(api.getJob.mock.calls.map(([id]) => id)).toEqual(['202'])
    stopB()
  })

  it('无重复轮询：上一发在途时下一拍不并发取数', async () => {
    const slow = deferred<Job>()
    api.getJob.mockReturnValueOnce(slow.promise)
    start({ taskId: 1, jobId: 101 })
    await flush()
    expect(api.getJob).toHaveBeenCalledTimes(1)
    expect(api.openTaskEvents).not.toHaveBeenCalled()

    await vi.advanceTimersByTimeAsync(JOB_FALLBACK_POLL_MS)

    slow.resolve(makeJob('RUNNING'))
    await flush()
    await vi.advanceTimersByTimeAsync(JOB_FALLBACK_POLL_MS)
    await flush()
    expect(api.getJob).toHaveBeenCalledTimes(2)
  })

  it('hidden 停表 / visible 补刷：后台零轮询，回前台补一次', async () => {
    start({ taskId: 1, jobId: 101 })
    await flush()
    expect(api.getJob).toHaveBeenCalledTimes(1)
    expect(api.openTaskEvents).not.toHaveBeenCalled()

    setDocumentHidden(true)
    document.dispatchEvent(new Event('visibilitychange'))
    await vi.advanceTimersByTimeAsync(JOB_FALLBACK_POLL_MS * 3)
    expect(api.getJob).toHaveBeenCalledTimes(1)

    setDocumentHidden(false)
    document.dispatchEvent(new Event('visibilitychange'))
    await vi.advanceTimersByTimeAsync(250) // 回可见补刷带 0~250ms 错峰抖动
    await flush()
    expect(api.getJob).toHaveBeenCalledTimes(2)
  })
})
