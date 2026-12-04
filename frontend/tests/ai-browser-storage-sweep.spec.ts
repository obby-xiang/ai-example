/**
 * STO-05：启动期对业务自有 localStorage 墓碑/日志前缀做**有界**过期清理。
 *
 * <p>口径（与施工范围逐条对应）：
 * <ul>
 * <li>只认 `ai-stopped-run:`（停止墓碑）与 `ai-frontend-tool:`（前端工具日志）两个前缀；</li>
 * <li>只删**已过期且非当前会话**的键：当前身份 + 当前会话指针下的键即使过期也保留；</li>
 * <li>其他前缀（镜像/身份/业务键）、非法 JSON、无时间戳记录一律不碰；</li>
 * <li>键扫描与删除都有固定上限，不做无界循环。</li>
 * </ul>
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { sweepExpiredBrowserArtifacts, useAiStore } from '@/stores/ai'
import { resetAiIdentityCache, writeAiIdentity } from '@/utils/ai-identity'

const api = vi.hoisted(() => ({
  tenantUsers: vi.fn(),
  createSession: vi.fn(),
  health: vi.fn(),
  history: vi.fn(),
  getContext: vi.fn(),
  runsCurrent: vi.fn(),
  reattachRun: vi.fn(),
  chat: vi.fn(),
  cancel: vi.fn(),
  deleteHistory: vi.fn(),
  frontendToolResult: vi.fn(),
  confirm: vi.fn(),
  feedbackSubmit: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))
vi.mock('@/router', () => ({
  default: { push: async () => undefined },
  ROUTE_NAMES: new Proxy({}, { get: (_target, key) => String(key) })
}))

const IDENTITY = { tenantId: 7, userId: 71 }
const FINGERPRINT = '7:71'
const CURRENT_SESSION = '1001'
const HOUR_MS = 60 * 60 * 1000

function stoppedRunKey(sessionId: string, runId: string): string {
  return `ai-stopped-run:${[FINGERPRINT, sessionId, runId].map((part) => encodeURIComponent(part)).join(':')}`
}

function journalKey(sessionId: string, runId: string, toolCallId: string): string {
  return `ai-frontend-tool:${[FINGERPRINT, sessionId, runId, toolCallId]
    .map((part) => encodeURIComponent(part)).join(':')}`
}

beforeEach(() => {
  sessionStorage.clear()
  localStorage.clear()
  resetAiIdentityCache()
  writeAiIdentity(IDENTITY)
  setActivePinia(createPinia())
})

describe('sweepExpiredBrowserArtifacts', () => {
  it('只删已过期且非当前会话的墓碑/日志，保留未过期、当前会话与其他前缀', () => {
    const now = Date.now()
    const expiredCurrent = stoppedRunKey(CURRENT_SESSION, 'run-cur')
    const expiredOther = stoppedRunKey('2001', 'run-old')
    const freshOther = stoppedRunKey('2001', 'run-fresh')
    const expiredJournalOther = journalKey('2001', 'run-old', 'tc-old')
    const expiredJournalCurrent = journalKey(CURRENT_SESSION, 'run-cur', 'tc-cur')
    const invalidRecord = stoppedRunKey('2001', 'run-bad')
    const otherPrefix = 'ai-mirror:7:71:1001'

    localStorage.setItem(expiredCurrent, JSON.stringify({ at: now - 25 * HOUR_MS }))
    localStorage.setItem(expiredOther, JSON.stringify({ at: now - 25 * HOUR_MS }))
    localStorage.setItem(freshOther, JSON.stringify({ at: now }))
    localStorage.setItem(expiredJournalOther, JSON.stringify({ updatedAt: now - 25 * HOUR_MS }))
    localStorage.setItem(expiredJournalCurrent, JSON.stringify({ updatedAt: now - 25 * HOUR_MS }))
    localStorage.setItem(invalidRecord, '{不是 JSON')
    localStorage.setItem(otherPrefix, '{}')

    expect(sweepExpiredBrowserArtifacts(CURRENT_SESSION, IDENTITY)).toBe(2)

    expect(localStorage.getItem(expiredOther)).toBeNull()
    expect(localStorage.getItem(expiredJournalOther)).toBeNull()
    // 当前会话的数据即使过期也不由启动清理删除（读取路径自己判过期）。
    expect(localStorage.getItem(expiredCurrent)).not.toBeNull()
    expect(localStorage.getItem(expiredJournalCurrent)).not.toBeNull()
    expect(localStorage.getItem(freshOther)).not.toBeNull()
    // 非法 JSON / 其他前缀不当作过期数据。
    expect(localStorage.getItem(invalidRecord)).not.toBeNull()
    expect(localStorage.getItem(otherPrefix)).not.toBeNull()
  })

  it('单次删除有上限：超出上限的过期键留给后续启动继续收', () => {
    const now = Date.now()
    for (let index = 0; index < 80; index += 1) {
      localStorage.setItem(
        stoppedRunKey('2001', `run-${index}`),
        JSON.stringify({ at: now - 25 * HOUR_MS })
      )
    }

    expect(sweepExpiredBrowserArtifacts(CURRENT_SESSION, IDENTITY)).toBe(64)
    expect(localStorage.length).toBe(16)
  })

  it('removeItem 单项失败只累计实际成功数，其余键继续清理', () => {
    const now = Date.now()
    const failingKey = stoppedRunKey('2001', 'run-a')
    const removableKey = stoppedRunKey('2001', 'run-b')
    localStorage.setItem(failingKey, JSON.stringify({ at: now - 25 * HOUR_MS }))
    localStorage.setItem(removableKey, JSON.stringify({ at: now - 25 * HOUR_MS }))

    const originalRemove = Storage.prototype.removeItem
    const spy = vi.spyOn(Storage.prototype, 'removeItem').mockImplementation(function (key: string) {
      if (key === failingKey) {
        throw new Error('quota')
      }
      originalRemove.call(localStorage, key)
    })
    try {
      expect(sweepExpiredBrowserArtifacts(CURRENT_SESSION, IDENTITY)).toBe(1)
    } finally {
      spy.mockRestore()
    }

    expect(localStorage.getItem(failingKey)).not.toBeNull()
    expect(localStorage.getItem(removableKey)).toBeNull()
  })

  it('store 启动（state 初始化）即执行一次清理', () => {
    const now = Date.now()
    const expiredOther = stoppedRunKey('2001', 'run-boot')
    localStorage.setItem(expiredOther, JSON.stringify({ at: now - 25 * HOUR_MS }))

    useAiStore()

    expect(localStorage.getItem(expiredOther)).toBeNull()
  })
})
