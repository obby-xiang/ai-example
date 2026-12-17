/**
 * DeepSeek B · 前端 Long 数值契约（行为组单方法测试）。
 *
 * 后端 Long 统一输出十进制字符串；这里逐组锁住展示/恢复/分页/筛选卡的真实行为：
 * - S1 formatProgressiveTs 数字串按 epoch 毫秒解析；
 * - S2 probeReattach 202 体接受字符串 elapsedMs / retryAfterMs；
 * - S3 compacting 心跳接受字符串 elapsedMs；
 * - S4 历史 decidedAt / 快照 claimedAtMs 接受字符串；
 * - S6 /history 的字符串 total / revision 严格归一；
 * - S7 AiHealth 会话锁计数按字符串；
 * - S8 @Version 字段按字符串；
 * - S35 exportFilterPendingOf 保留超 2^53 的 revision 十进制串。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { formatProgressiveTs } from '@/utils/format'
import { probeReattach } from '@/api/sse'
import { useAiStore } from '@/stores/ai'
import { exportFilterPendingOf } from '@/utils/blocks'
import { reasoningElapsedMs } from '@/utils/parts'
import { installIdentityFixture } from './ai-identity-fixture'
import type { AiHealth, AiRunCurrentEntry, ReasoningPart, ToolPart } from '@/types/ai'
import type { PendingToolCallSnapshot, SseFrame } from '@/types/sse'
import type { ConfigDataRow, ConfigStagingRow } from '@/types/data'
import type { Task, TaskFile } from '@/types/task'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  getContext: vi.fn(),
  chat: vi.fn(),
  cancel: vi.fn(),
  reattachRun: vi.fn(),
  confirm: vi.fn(),
  frontendToolResult: vi.fn(),
  deleteHistory: vi.fn(),
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))

function freshStore() {
  setActivePinia(createPinia())
  return useAiStore()
}

beforeEach(() => {
  sessionStorage.clear()
  localStorage.clear()
  setActivePinia(createPinia())
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.health.mockResolvedValue({ available: true, code: 'OK' })
  api.runsCurrent.mockResolvedValue({ found: false })
  api.getContext.mockResolvedValue({ source: 'none' })
  installIdentityFixture()
})

afterEach(() => {
  vi.unstubAllGlobals()
})

describe('前端 Long 数值契约', () => {
  it('S1：formatProgressiveTs 的十进制 epoch 字符串与 number 同解析', () => {
    const now = new Date(2026, 9, 13, 12, 0, 0).getTime()
    const epochMs = 1_791_234_567_890
    expect(formatProgressiveTs(String(epochMs), now)).toBe(formatProgressiveTs(epochMs, now))
    expect(formatProgressiveTs(String(epochMs), now)).not.toBe('')
  })

  it('S2：probeReattach 接受字符串 elapsedMs / retryAfterMs', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValueOnce(new Response(JSON.stringify({
      preparing: true,
      runId: 'run-str',
      elapsedMs: '4500',
      retryAfterMs: '2000'
    }), { status: 202, headers: { 'Content-Type': 'application/json' } })))

    const probe = await probeReattach('run-str')

    expect(probe.status).toBe(202)
    expect(probe.preparing).toMatchObject({ runId: 'run-str', elapsedMs: 4500, retryAfterMs: 2000 })
  })

  it('S3：compacting 心跳按字符串 elapsedMs 回推真实起点', () => {
    const store = freshStore()
    const host = store.appendAssistantMessage('')
    store.handleFrame({ type: 'start', runId: 'run-c', sessionId: 'sess' } as unknown as SseFrame)
    store.handleFrame({ type: 'heartbeat', phase: 'compacting', elapsedMs: '12000', atMs: Date.now() } as unknown as SseFrame)

    expect(host.compactingStartedAtMs).toBeTypeOf('number')
    expect(Date.now() - (host.compactingStartedAtMs as number)).toBeGreaterThanOrEqual(11_000)
  })

  it('S4a：历史回读接受字符串 decidedAt', async () => {
    api.history.mockResolvedValue({
      sessionId: 'sess-decided',
      count: 1,
      total: 1,
      messages: [{
        type: 'ASSISTANT',
        text: '历史正文',
        segments: [
          { kind: 'text', text: '历史正文', seq: '0' },
          { kind: 'tool', toolCallId: 'tc-decided', seq: '1' }
        ],
        toolCalls: [{ id: 'tc-decided', name: 'start_export', arguments: '{"taskId":3}' }],
        toolResponses: [],
        toolCallStates: {
          'tc-decided': { status: 'EXECUTED', kind: 'CONFIRM', decision: 'approved', decidedAt: '1791234567890' }
        }
      }]
    })
    const store = freshStore()
    store.sessionId = 'sess-decided'

    await store.loadHistory()

    const part = store.messages[0]!.parts.find(
      (candidate): candidate is ToolPart => candidate.kind === 'tool' && candidate.toolCallId === 'tc-decided'
    )
    expect(part?.decidedAt).toBe(1_791_234_567_890)
  })

  it('S4b：PENDING 快照的字符串 claimedAtMs 视为已认领，不再重复驱动', async () => {
    const store = freshStore()
    store.sessionId = 'sess-claimed'
    const entry = {
      toolCallId: 'tc-claimed',
      entryStatus: 'PENDING',
      kind: 'FRONTEND',
      name: 'navigate_to',
      arguments: '{"path":"/tasks"}',
      req: true,
      claimedAtMs: '5'
    } as unknown as AiRunCurrentEntry

    const driven = store.drivePendingFrontendTools('run-claimed', [entry])
    // 认领判定已在同步路径完成；作废轮次守卫，避免入队的执行体在用例外继续跑。
    store.activeRunId = 'run-other'
    await Promise.resolve()

    expect(driven).toBe(0)
  })

  it('S4c：非流式思考段按已确认 lastFrameAt 报时长', () => {
    const startedAt = 1_791_234_000_000
    const lastFrameAt = 1_791_234_567_890
    const elapsed = reasoningElapsedMs({
      kind: 'reasoning',
      seg: 0,
      text: '',
      streaming: false,
      startedAt,
      lastFrameAt
    } as ReasoningPart, Date.now())

    expect(elapsed).toBe(lastFrameAt - startedAt)
  })

  it('S6b：/history 的 number total 不再属于入站契约（按缺失回落本页条数）', async () => {
    api.history.mockResolvedValue({
      sessionId: 'sess-old-total',
      count: 2,
      total: 42,
      messages: [
        { type: 'USER', text: 'q-0' },
        { type: 'ASSISTANT', text: 'a-1' }
      ]
    })
    const store = freshStore()
    store.sessionId = 'sess-old-total'

    await store.loadHistory()

    expect(store.historyTotal).toBe(2)
    expect(store.historyOffset).toBe(0)
  })

  it('S6：/history 的字符串 total / revision 严格归一', async () => {
    api.history.mockResolvedValue({
      sessionId: 'sess-long',
      count: 2,
      total: '42',
      revision: '17',
      hasMore: true,
      nextCursor: '40',
      messages: [
        { type: 'USER', text: 'q-0' },
        { type: 'ASSISTANT', text: 'a-1' }
      ]
    })
    const store = freshStore()
    store.sessionId = 'sess-long'

    await store.loadHistory()

    expect(store.historyTotal).toBe(42)
    expect(store.historyOffset).toBe(40)
    expect(store.historyRevision).toBe('17')
  })

  it('S7：AiHealth 会话锁计数按 Long 字符串契约', () => {
    const health: Pick<AiHealth, 'sessionLockRenewals' | 'sessionLockLost'> = {
      sessionLockRenewals: '0',
      sessionLockLost: '12'
    }
    expect(health).toEqual({ sessionLockRenewals: '0', sessionLockLost: '12' })
  })

  it('S8：Task / TaskFile / ConfigDataRow / ConfigStagingRow 的 @Version 按 Long 字符串契约', () => {
    const task: Pick<Task, 'version'> = { version: '3' }
    const file: Pick<TaskFile, 'version'> = { version: '4' }
    const row: Pick<ConfigDataRow, 'version'> = { version: '12' }
    const staging: Pick<ConfigStagingRow, 'baseVersion'> = { baseVersion: '11' }
    expect([task.version, file.version, row.version, staging.baseVersion]).toEqual(['3', '4', '12', '11'])
  })

  it('S35：exportFilterPendingOf 保留超 2^53 的 revision 十进制串', () => {
    const part: ToolPart = {
      kind: 'tool',
      seg: 1,
      toolCallId: 'tc-export',
      name: 'start_export',
      kind2: 'BACKEND',
      status: 'pending',
      args: JSON.stringify({
        taskId: '12',
        revision: '9007199254740993',
        fingerprint: 'fp-1',
        schema: [],
        currentValues: []
      }),
      result: null,
      requiresAction: true
    }

    const pending = exportFilterPendingOf(part)
    expect(pending).not.toBeNull()
    expect(pending).toMatchObject({ taskId: '12', revision: '9007199254740993', fingerprint: 'fp-1' })

    // 旧 number 兼容分支已删除：taskId / revision 任一为 number 都不再产卡。
    const numericTaskId = exportFilterPendingOf({
      ...part,
      args: JSON.stringify({
        taskId: 12,
        revision: '3',
        fingerprint: 'fp-2',
        schema: [],
        currentValues: []
      })
    })
    expect(numericTaskId).toBeNull()

    const numericRevision = exportFilterPendingOf({
      ...part,
      args: JSON.stringify({
        taskId: '12',
        revision: 3,
        fingerprint: 'fp-2',
        schema: [],
        currentValues: []
      })
    })
    expect(numericRevision).toBeNull()
  })

  it('S36：PendingToolCallSnapshot.createdTaskId 可选镜像支持 string/number/null（与 createdJobId 同形）', () => {
    const base: PendingToolCallSnapshot = {
      toolCallId: 'tc-created',
      name: 'create_task',
      type: 'function',
      kind: 'CONFIRM',
      arguments: '{}',
      status: 'APPROVED',
      executed: true
    }
    const snapshots: PendingToolCallSnapshot[] = [
      {...base},
      {...base, createdTaskId: '9007199254740993'},
      {...base, createdTaskId: 42},
      {...base, createdTaskId: null},
      {...base, createdJobId: '7', createdTaskId: '7'}
    ]
    expect(snapshots.map((item) => item.createdTaskId)).toEqual([undefined, '9007199254740993', 42, null, '7'])
    expect(snapshots[4]?.createdJobId).toBe('7')
  })
})
