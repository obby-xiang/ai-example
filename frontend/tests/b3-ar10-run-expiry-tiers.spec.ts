/**
 * 批次3 补齐 · AR-10：运行态寿命的**纯函数**口径（只写不跑；聚焦 RED/GREEN 在
 * `b3-ar10-run-expiry.spec.ts`）。
 *
 * 锁三件事：
 * 1. 锚点只认后端给的值 —— `found=false` / 缺 `snapshotRemainingMs` / 非正值一律 null
 *    （不拿 24h 常量兜底，不自己造第二套到期时间）；
 * 2. 剩余额只按"本地收到时刻之后流逝"扣减，下界 0（= 已到期）；
 * 3. 读秒分档：<10 分钟 mm:ss、<1 小时按分钟、更长按小时；到 0 走「已失效」。
 */
import { describe, expect, it } from 'vitest'
import { runExpiryAnchorOf, runExpiryRemainingMs } from '@/utils/run-expiry'
import type { AiRunCurrent } from '@/types/ai'

function current(overrides: Partial<AiRunCurrent> = {}): AiRunCurrent {
  return {
    found: true,
    runId: 'run-1',
    snapshotStatus: 'SUSPENDED',
    pendingEntries: [],
    unresolvedExternal: [],
    awaitingExternal: true,
    archiveMaxSeq: '1',
    ...overrides
  }
}

describe('AR-10 · 运行态寿命（只读推导）', () => {
  it('锚点只认后端权威值：空态 / 缺键 / 非正剩余一律 null', () => {
    expect(runExpiryAnchorOf(current(), 1_000)).toBeNull()
    expect(runExpiryAnchorOf(current({ found: false }), 1_000)).toBeNull()
    expect(runExpiryAnchorOf(current({ runId: null }), 1_000)).toBeNull()
    expect(runExpiryAnchorOf(current({ snapshotRemainingMs: null }), 1_000)).toBeNull()
    expect(runExpiryAnchorOf(current({ snapshotRemainingMs: 0 }), 1_000)).toBeNull()
    expect(runExpiryAnchorOf(current({ snapshotRemainingMs: -5 }), 1_000)).toBeNull()
    expect(runExpiryAnchorOf(current({ snapshotRemainingMs: Number.NaN }), 1_000)).toBeNull()
  })

  it('锚点保留轮次归属与到期时刻；缺到期时刻时只保留剩余额', () => {
    expect(runExpiryAnchorOf(current({ snapshotRemainingMs: 60_000, snapshotExpiresAt: 1_060_000 }), 1_000))
      .toEqual({ runId: 'run-1', remainingMs: 60_000, expiresAt: 1_060_000, receivedAtMs: 1_000 })
    expect(runExpiryAnchorOf(current({ snapshotRemainingMs: 60_000, snapshotExpiresAt: null }), 1_000))
      .toEqual({ runId: 'run-1', remainingMs: 60_000, expiresAt: null, receivedAtMs: 1_000 })
  })

  it('剩余额只扣本地流逝，下界 0', () => {
    const anchor = { runId: 'run-1', remainingMs: 5_000, expiresAt: null, receivedAtMs: 10_000 }
    expect(runExpiryRemainingMs(anchor, 10_000)).toBe(5_000)
    expect(runExpiryRemainingMs(anchor, 13_000)).toBe(2_000)
    expect(runExpiryRemainingMs(anchor, 15_000)).toBe(0)
    expect(runExpiryRemainingMs(anchor, 99_000)).toBe(0)
  })

  it('C 端不再展示保留期倒计时：runExpiryLabel 已随界面退场', async () => {
    const mod = await import('@/utils/run-expiry')
    expect('runExpiryLabel' in mod).toBe(false)
  })

  it('字符串 Long 与旧 number 同口径：字符串剩余/到期、已到期、缺失', () => {
    // 字符串剩余额 + 字符串到期时刻：归一为数字锚点
    expect(runExpiryAnchorOf(current({ snapshotRemainingMs: '60000', snapshotExpiresAt: '1060000' }), 1_000))
      .toEqual({ runId: 'run-1', remainingMs: 60_000, expiresAt: 1_060_000, receivedAtMs: 1_000 })
    // 字符串 "0" = 已到期（不落锚点）
    expect(runExpiryAnchorOf(current({ snapshotRemainingMs: '0' }), 1_000)).toBeNull()
    // 旧 number 行为不变
    expect(runExpiryAnchorOf(current({ snapshotRemainingMs: 60_000 }), 1_000)?.remainingMs).toBe(60_000)
    // 缺失不猜
    expect(runExpiryAnchorOf(current(), 1_000)).toBeNull()
  })
})
