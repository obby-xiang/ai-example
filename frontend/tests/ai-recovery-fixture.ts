/**
 * 权威恢复协议夹具：**合法** `UiSnapshotView` + `AiRunCurrent` 配对。
 *
 * <h2>为什么需要它</h2>
 * 恢复的唯一入口是 `restoreRunFromSnapshot`（`restoreSuspendedSnapshot` 在
 * `runs/current` 命中后一次性委托给它）：先 `GET ui-snapshot` 整体替换 parts，
 * 再把游标重置为快照 `coveredSeq`，最后 `reissue` 并按 `coveredSeq` 差量续收。
 * 只用 `runs/current` 的 `pendingEntries` 已经建不出卡 —— 快照的 `parts` 才是投影事实。
 *
 * 旧 spec 里手写的“半份快照”（缺 `runEpoch/snapshotVersion/coveredSeq`，或缺 `parts`）
 * 会让恢复走 `noteSnapshotRestoreGap('snapshot-unavailable')`：不建卡、不建连。
 * 本夹具把**同一组数值**同时摊到两个载荷上，避免两侧打架：
 *
 * <ol>
 * <li>`view.coveredSeq === current.coveredSeq`，`runEpoch` / `snapshotVersion` 两侧同值
 *   （`reissue` 与 `claim` 都按这两个代次因子裁决，测试不得只给一边）；</li>
 * <li>`current.pendingEntries` 由 `pending` 同源映射（status/kind/name/args/req/batchIndex/
 *   preflight/irreversible/expiresAt），与既有 `snapshotPendingEntryOf` 口径一致；</li>
 * <li>`parts` 只放**请求帧已发**的工具段 —— 后端快照不投影“还没走到”的待决条目，
 *   旧 spec 的 `req === false` 条目仍留在 `pending`（进恢复队列），但不进 `parts`。</li>
 * </ol>
 *
 * <h2>不是降测</h2>
 * 本夹具不提供“缺快照也出帧”“空 parts 也算恢复成功”一类宽松形态：要给卡就必须给
 * 合法 tool 段，要断言锚点就必须带 `coveredSeq`。行为差异（已决回执丢 `decision/decidedAt`、
 * `submitted` 变 `filling`）不得靠本夹具改期望 —— 那属于产品回归，保持失败单列。
 */
import type {
  AiRunCurrent,
  AiRunCurrentEntry,
  UiSnapshotPart,
  UiSnapshotPending,
  UiSnapshotTool,
  UiSnapshotView
} from '@/types/ai'
import type { ToolOutcome } from '@/types/sse'

/** 缺省配对常量：两侧同源，用例覆写时请用 {@link recoveryPair} 生成而非各写一份。 */
export const RECOVERY_RUN_ID = 'run-recovery'
export const RECOVERY_SESSION_ID = 'sess-recovery'
export const RECOVERY_RUN_EPOCH = '3'
export const RECOVERY_SNAPSHOT_VERSION = '9'
export const RECOVERY_COVERED_SEQ = '40'

export interface RecoverySnapshotOptions {
  runId?: string
  sessionId?: string
  /** 快照状态（RUNNING / SUSPENDED / 终态）；同时作为 `runs/current.snapshotStatus`。 */
  status?: string
  /** 代次（`reissue`/`claim` 的因子之一）。 */
  runEpoch?: string
  /** 权威快照版本（`reissue` 的因子之一）。 */
  snapshotVersion?: string
  /** 已完整覆盖的包含式末帧序号；也是续收锚点，**不得**折成 0。 */
  coveredSeq?: string
  parts?: UiSnapshotPart[]
  pending?: UiSnapshotPending[]
  terminal?: UiSnapshotView['terminal']
  materializedAtMs?: string | number | null
  /** `runs/current`：空态（索引缺失/进程已死/快照已清）。 */
  found?: boolean
  /** `runs/current`：是否还有外部待办（缺省按 PENDING 且非 BACKEND 推导）。 */
  awaitingExternal?: boolean
  unresolvedExternal?: string[]
  /** 显式指定 `pendingEntries`（缺省由 `pending` 同源映射）。 */
  pendingEntries?: AiRunCurrentEntry[]
  preparing?: boolean
  preparingSinceMs?: number | null
  preparingElapsedMs?: number | null
  snapshotRemainingMs?: number | string | null
  snapshotExpiresAt?: number | string | null
}

/** 权威快照（唯一 UI 恢复事实）。 */
export function recoveryUiSnapshot(options: RecoverySnapshotOptions = {}): UiSnapshotView {
  return {
    runId: options.runId ?? RECOVERY_RUN_ID,
    sessionId: options.sessionId ?? RECOVERY_SESSION_ID,
    runEpoch: options.runEpoch ?? RECOVERY_RUN_EPOCH,
    snapshotVersion: options.snapshotVersion ?? RECOVERY_SNAPSHOT_VERSION,
    coveredSeq: options.coveredSeq ?? RECOVERY_COVERED_SEQ,
    status: options.status ?? 'SUSPENDED',
    parts: options.parts ?? [],
    pending: options.pending ?? [],
    terminal: options.terminal ?? null,
    ...(options.materializedAtMs === undefined ? {} : {materializedAtMs: options.materializedAtMs})
  }
}

/** 快照待决条目 → `runs/current` 条目（与 store 的 `snapshotPendingEntryOf` 同源口径）。 */
export function recoveryPendingEntryOf(pending: UiSnapshotPending): AiRunCurrentEntry {
  return {
    toolCallId: pending.toolCallId,
    entryStatus: pending.status,
    kind: pending.kind,
    name: pending.name,
    arguments: pending.args ?? '{}',
    ...(typeof pending.batchIndex === 'number' ? {batchIndex: pending.batchIndex} : {}),
    ...(pending.req !== undefined ? {req: pending.req} : {}),
    ...(pending.expiresAt != null ? {expiresAt: pending.expiresAt} : {}),
    ...(pending.preflight !== undefined ? {preflight: pending.preflight as AiRunCurrentEntry['preflight']} : {}),
    ...(pending.irreversible === true ? {irreversible: true} : {})
  }
}

/** 缺省“外部待办”= PENDING 且非 BACKEND（与生产 `unresolvedExternal` 口径一致）。 */
export function recoveryUnresolvedExternalOf(pending: UiSnapshotPending[]): string[] {
  return pending
    .filter((entry) => entry.status === 'PENDING' && entry.kind !== 'BACKEND')
    .map((entry) => entry.toolCallId)
}

/** `GET /api/ai/runs/current` 载荷：与 {@link recoveryUiSnapshot} 同一组代次/序号。 */
export function recoveryRunCurrent(options: RecoverySnapshotOptions = {}): AiRunCurrent {
  const pending = options.pending ?? []
  const entries = options.pendingEntries ?? pending.map(recoveryPendingEntryOf)
  return {
    found: options.found ?? true,
    runId: options.runId ?? RECOVERY_RUN_ID,
    snapshotStatus: options.status ?? 'SUSPENDED',
    pendingEntries: entries,
    unresolvedExternal: options.unresolvedExternal ?? recoveryUnresolvedExternalOf(pending),
    awaitingExternal: options.awaitingExternal ?? recoveryUnresolvedExternalOf(pending).length > 0,
    runEpoch: options.runEpoch ?? RECOVERY_RUN_EPOCH,
    snapshotVersion: options.snapshotVersion ?? RECOVERY_SNAPSHOT_VERSION,
    coveredSeq: options.coveredSeq ?? RECOVERY_COVERED_SEQ,
    ...(options.preparing === undefined ? {} : {preparing: options.preparing}),
    ...(options.preparingSinceMs === undefined ? {} : {preparingSinceMs: options.preparingSinceMs}),
    ...(options.preparingElapsedMs === undefined ? {} : {preparingElapsedMs: options.preparingElapsedMs}),
    ...(options.snapshotRemainingMs === undefined ? {} : {snapshotRemainingMs: options.snapshotRemainingMs}),
    ...(options.snapshotExpiresAt === undefined ? {} : {snapshotExpiresAt: options.snapshotExpiresAt})
  }
}

/**
 * 成对生成 `{ view, current }`：所有代次/序号两侧同值，避免“mock 只补一边”再次漂移。
 *
 * <p>典型用法：
 * <pre>
 * const pair = recoveryPair({
 *   status: 'SUSPENDED',
 *   pending: [recoveryPendingOf(confirmEntry('c1', {req: true}))],
 *   parts: [recoveryToolPartOf(confirmEntry('c1', {req: true}), '4')]
 * })
 * api.runsCurrent.mockResolvedValue(pair.current)
 * api.uiSnapshot.mockResolvedValue(pair.view)
 * </pre>
 */
export function recoveryPair(options: RecoverySnapshotOptions = {}): {
  view: UiSnapshotView
  current: AiRunCurrent
} {
  return {view: recoveryUiSnapshot(options), current: recoveryRunCurrent(options)}
}

/** `runs/current` 旧式条目 → 快照待决条目（保留 `req`/`batchIndex` 等既有语义）。 */
export function recoveryPendingOf(
  entry: AiRunCurrentEntry,
  extra: Partial<UiSnapshotPending> = {}
): UiSnapshotPending {
  return {
    toolCallId: entry.toolCallId,
    name: entry.name,
    kind: entry.kind,
    args: entry.arguments ?? '{}',
    status: entry.entryStatus,
    ...(typeof entry.batchIndex === 'number' ? {batchIndex: entry.batchIndex} : {}),
    ...(entry.req !== undefined ? {req: entry.req} : {}),
    ...(entry.expiresAt != null ? {expiresAt: entry.expiresAt} : {}),
    ...(entry.preflight !== undefined ? {preflight: entry.preflight} : {}),
    ...(entry.irreversible === true ? {irreversible: true} : {}),
    ...extra
  }
}

/**
 * 快照待决条目 → 工具段（`parts` 的事实来源）。
 *
 * <p>`seq` 必须是快照覆盖区间内的序号：段序号是权威投影的一部分，缺省不编造。
 * `tool` 缺省由待决条目推导，仅供“只读回执”类断言覆写 `executed/result/outcome`。
 */
export function recoveryToolPartOf(
  pending: UiSnapshotPending,
  seq: string | number,
  tool: Partial<UiSnapshotTool> = {},
  extra: Partial<UiSnapshotPart> = {}
): UiSnapshotPart {
  return {
    kind: 'tool',
    toolCallId: pending.toolCallId,
    seq,
    tool: {
      name: pending.name,
      kind: pending.kind,
      args: pending.args ?? '{}',
      executed: pending.executed === true,
      result: pending.result ?? null,
      ...(pending.status !== undefined ? {status: pending.status} : {}),
      // 待决条目的 outcome 是线上自由字符串（`UiSnapshotPending`），工具段是闭集（`UiSnapshotTool`）。
      // 快照由后端按八态词表产出，这里按同一事实精确标注，不做运行时改写。
      ...(pending.outcome !== undefined ? {outcome: pending.outcome as ToolOutcome | null} : {}),
      ...(pending.preflight !== undefined ? {preflight: pending.preflight} : {}),
      ...tool
    },
    ...extra
  }
}

/** 文本段（快照正文），序号同样来自权威区间。 */
export function recoveryTextPart(text: string, seq: string | number): UiSnapshotPart {
  return {kind: 'text', text, seq}
}
