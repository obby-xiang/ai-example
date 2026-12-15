/**
 * 批③c 真机 E2E · C-08 / C-10 / C-13 / C-14（B7 会话摘要压缩闭环）
 *
 * B7 预算需 `W - O(8192) - C_safe(8192) - 前缀(≈6.7K) > 0` 且 `threshold ≥ 0.3W`：
 *   - {@link L1_WINDOW} = 42000；
 *   - {@link C10_WINDOW} = 40000；
 *   - {@link LINEAGE_WINDOW} = 38000；
 * 三个窗口都 > 约 33K（`0.7W > 16384 + 前缀`），且彼此不同、都不同于启动回退键 30000。
 * 压缩触发要求 anchor prompt > threshold≈W-16384-前缀，故桩侧用 `usage-prompt=26000`
 * 覆盖 usage.prompt_tokens（e2e 夹具参数，观察 B7 摘要发布/失败/一致性路径）。
 * 价格配置缺失时 B7 走 RECALIBRATION_REQUIRED：本文件据 `/health.contextBudget.costConfigured`
 * 分别断言"就绪 ⇒ ACTIVE 摘要"与"未配置 ⇒ none"，不伪造压缩结果。
 *
 * <h2>工具面</h2>
 * 本文件用 `get_config_def`（恒常披露的只读业务工具）：压缩是上下文机制，与工具语义无关。
 *
 * 文件级闸门：只有 `E2E_KQC_COMPACT=1` 才跑，常规套跑自动跳过。
 *
 * 运行（专用一棒；端口段 / Redis DB 与别域隔离；**跑前先清 `E2E_RUN_DIR`**）：
 *   桩的请求落档序号（`req-NNN`）每棒从 0 重来，而 harness 只清 H2 / Redis、不清 stub 目录；
 *   残留的上一棒文件会让 `maxStubIndex()` 读到旧的大序号 ⇒ `waitStubRequestsAfter` 永远等不到新请求。
 *   E2E_KQC_COMPACT=1 \
 *   E2E_EXTRA_BACKEND_ARGS="--app.ai.context.limit-tokens=30000 --app.ai.context.q=0.1 --app.ai.context.cache-read-multiplier=0.1 --app.ai.context.cache-write-multiplier=1 --app.ai.context.summary-output-price-ratio=0.1 --app.ai.context.fixed-cost=0 --app.ai.context.cost-price-source=e2e" \
 *   # （cost-price-source+价格四项缺一 ⇒ /health.contextBudget.costConfigured=false，压缩不触发；为跑通 ACTIVE 断言需带上）
 *   E2E_BACKEND_PORT=22930 E2E_DEGRADED_BACKEND_PORT=22931 E2E_STUB_PORT=22999 \
 *   E2E_APP_PORT=22901 E2E_DEGRADED_APP_PORT=22902 E2E_REDIS_DB=6 E2E_REDIS_DB_DEGRADED=6 \
 *   E2E_RUN_DIR=test-results/.e2e-run-kqc-c \
 *   E2E_STUB_SCRIPT="<仓库根>/frontend/e2e/support/kqc-upstream.mjs" \
 *   npx playwright test e2e/16-kqc-c.spec.ts
 */
import { expect, test } from '@playwright/test'
import { E2E_DEF_CODE } from './support/helpers'
import {
  aiHealth,
  chatRound,
  contextSnapshot,
  conversationFactKey,
  conversationSummaryFact,
  fingerprint,
  maxStubIndex,
  newSessionId,
  redisTtl,
  sleep,
  stubRequest,
  toolTextsOf,
  waitStubRequestsAfter,
  withModelWindow,
  type ContextSnapshot
} from './support/helpers-kqc'

test.skip(
  process.env.E2E_KQC_COMPACT !== '1',
  'C-08 / C-10 / C-13 / C-14 需要用「小 max_context 模型行」压分母（模型配置写接口），见文件头运行说明'
)

/** 分母两档（`ai_model.max_context`；有效预留 = 窗口的一半 ⇒ 分母 = 窗口 / 2，见文件头取值纪律）。 */
const L1_WINDOW = 42000
const C10_WINDOW = 40000
const LINEAGE_WINDOW = 38000
/**
 * 启动参数里的弃用回退键 `app.ai.context.limit-tokens`（必须 > reserve-tokens 13000）。
 * 与上面两档都不同 ⇒ "分母取的是模型行"这件事有断言盯着，而不是靠"两个值恰好相等"。
 */
const ENV_FALLBACK_LIMIT = 30000

/** 工具面：恒常披露的只读业务工具（KB 三工具见文件头 B-KB-1 注）。 */
const TOOL_CALL = `tool=get_config_def&args={"code":"${E2E_DEF_CODE}"}`
/**
 * 压缩判据读上一轮 usage 真值 ⇒ 桩要给一份"够大但不越窗"的真值。
 *
 * 取 `big`（11000/200）而不是 `repeat`（4321/77）：前缀主导守卫要求前缀 &lt; 分母的 80%
 * （本应用真实前缀 ≈ 6.7K token ⇒ 窗口 &gt; 约 16.6K 才不主导）；在那个窗口段里 4321 连 L1 的
 * 70% 都够不到。
 */
const USAGE = 'usage-shape=big usage-prompt=26000'
function levelOf(level: unknown): string {
  return level === undefined || level === null ? 'none' : String(level)
}

/** B7 压缩成本输入是否就绪（缺价格 ⇒ 预算 RECALIBRATION，不触发摘要压缩）。 */
async function summaryCostReady(): Promise<boolean> {
  return (await aiHealth()).contextBudget?.costConfigured === true
}

interface SummaryIdentity {
  level: string
  summaryId: string
  version: number
  summaryCoveredSeq: number
  coveredHash: string
}

function summaryIdentityOf(snapshot: ContextSnapshot): SummaryIdentity {
  return {
    level: levelOf(snapshot.compaction?.level),
    summaryId: String(snapshot.compaction?.summaryId ?? ''),
    version: Number(snapshot.compaction?.version ?? 0),
    summaryCoveredSeq: Number(snapshot.compaction?.summaryCoveredSeq ?? 0),
    coveredHash: String(snapshot.compaction?.coveredHash ?? '')
  }
}

/** `before` 之后新增的桩记录中，命中 `summary-500` 注入的 500 响应判定（直接证据面）。 */
function summary500DecisionsAfter(before: number): Array<Record<string, unknown>> {
  const hits: Array<Record<string, unknown>> = []
  for (let index = before + 1; index <= maxStubIndex(); index += 1) {
    const decision = stubRequest(index)?.decision
    if (decision === null || decision === undefined) continue
    if (String(decision.kind) !== 'error') continue
    if (Number(decision.status) !== 500) continue
    if (!String(decision.reason ?? '').includes('summary-500')) continue
    hits.push(decision)
  }
  return hits
}

function freshDecisionDigestAfter(before: number): string {
  const parts: string[] = []
  for (let index = before + 1; index <= maxStubIndex(); index += 1) {
    const record = stubRequest(index)
    const decision = record?.decision ?? null
    if (record === null || decision === null) {
      parts.push(`#${index}:∅`)
      continue
    }
    parts.push(`#${index}:${String(decision.kind ?? '∅')}/${String(decision.status ?? '-')}/${String(decision.reason ?? '')}`)
  }
  return parts.join(' ; ')
}

/** 快照 compaction 标量与 `ai:v1:{c:<sid>}:summary` 事实同源断言（none/ACTIVE 两态各自闭合）。 */
async function assertSummaryConsistent(snapshot: ContextSnapshot, sid: string, label: string): Promise<void> {
  const level = levelOf(snapshot.compaction?.level)
  expect(['none', 'ACTIVE']).toContain(level)
  const summary = await conversationSummaryFact(sid)
  if (level === 'ACTIVE') {
    expect(snapshot.compaction?.compacted, `${label}: ACTIVE 摘要必须 compacted=true`).toBe(true)
    expect(String(snapshot.compaction?.summaryId ?? ''), `${label}: summaryId 必填`).not.toBe('')
    expect(Number(snapshot.compaction?.version ?? 0), `${label}: summary version > 0`).toBeGreaterThan(0)
    expect(Number(snapshot.compaction?.summaryCoveredSeq ?? 0), `${label}: summaryCoveredSeq > 0`).toBeGreaterThan(0)
    expect(String(snapshot.compaction?.coveredHash ?? ''), `${label}: coveredHash 必填`).toMatch(/^[0-9a-f]{16,}$/)
    expect(summary, `${label}: ACTIVE 摘要必须有 ai:v1 summary 事实`).not.toBeNull()
    expect(summary?.summaryId).toBe(snapshot.compaction?.summaryId)
    expect(Number(summary?.version)).toBe(Number(snapshot.compaction?.version))
    expect(Number(summary?.summaryCoveredSeq)).toBe(Number(snapshot.compaction?.summaryCoveredSeq))
    expect(summary?.coveredHash).toBe(snapshot.compaction?.coveredHash)
    const content = String(summary?.content ?? '')
    const sections = ['目标与约束', '已完成动作', '未完成', '关键事实与数字', '下一步建议']
    let position = 0
    for (const section of sections) {
      const index = content.indexOf(section, position)
      expect(index, `${label}: 摘要缺五段之一 ${section}`).toBeGreaterThanOrEqual(0)
      position = index + section.length
    }
  } else {
    expect(snapshot.compaction?.compacted ?? false, `${label}: none 状态不得声称 compacted`).toBe(false)
    expect(snapshot.compaction?.summaryId ?? null, `${label}: none 状态 summaryId 必空`).toBeNull()
    expect(summary, `${label}: none 状态不得存在 ACTIVE 摘要事实`).toBeNull()
  }
}

/**
 * 轮内上下文预算的收尾指令（`SpToolCallingManager.TURN_BUDGET_WRAP_UP`）。
 *
 * 本文件的分母 = `窗口 − min(reserve 13000, 窗口/2)`（三档窗口见文件头：15000 / 13000 / 11000），
 * 这个尺度下工具批之后的**轮内**判定会先撞上 95% 收尾线：产品在工具结果之后追加一条"请收尾"的
 * user 消息（同一轮、同一段历史，不是新一轮对话）⇒ 续轮请求仍然存在，只是末条不再是 `role=tool`。
 */
const TURN_WRAP_UP_PREFIX = '本轮上下文已接近模型窗口上限'

/** 本轮的上游请求里"带刚执行完的工具结果"的那一条（L2 的摘要请求会插在它之前，故不能按序号取）。 */
async function toolRound(sessionId: string, caseId: string, extra = '') {
  const before = maxStubIndex()
  const message = `压缩用例 ${fingerprint(caseId)} ${extra} ${USAGE} ${TOOL_CALL}`
  const round = await chatRound(sessionId, message)
  await waitStubRequestsAfter(before, 1)
  const deadline = Date.now() + 30_000
  while (Date.now() < deadline) {
    for (let index = maxStubIndex(); index > before; index -= 1) {
      const record = stubRequest(index)
      if (record === null) continue
      // 收尾指令是工具结果**之后**追加的同一跳（判据仍看"末条工具结果"，不看指令）
      const tail = record.messages.slice()
      const last = tail[tail.length - 1]
      if (last?.role === 'user' && String(last.content ?? '').startsWith(TURN_WRAP_UP_PREFIX)) tail.pop()
      if (tail[tail.length - 1]?.role === 'tool') return { round, continuation: record }
    }
    await sleep(150)
  }
  throw new Error(`第 ${before} 条之后没有找到带工具结果的续轮请求`)
}

test('@stub E2E-C08 B7 摘要压缩：小窗口压缩标量与摘要事实同源、内部键不泄漏、被覆盖材料以摘要+占位呈现', async () => {
  await withModelWindow(L1_WINDOW, async () => {
    const sid = await newSessionId('C08')
    const costReady = await summaryCostReady()
    for (let turn = 1; turn <= 14; turn += 1) {
      const { round, continuation } = await toolRound(sid, `C08-${turn}`)
      expect(round.done).toBeTruthy()
      expect(round.errors).toHaveLength(0)
      const allText = toolTextsOf(continuation).join('\n')
      // 运维面（事实/台账键名）不得泄漏进模型可见文本
      expect(allText).not.toContain('ai:v1:')
      expect(allText).not.toContain('ai:ledger:')
    }
    const snapshot = await contextSnapshot(sid)
    // 分母 = 模型行（L1_WINDOW），既不是弃用键 limit-tokens=30000、也不是种子行的 128000
    expect(snapshot.limitTokens).toBe(L1_WINDOW)
    expect(snapshot.limitTokens).not.toBe(ENV_FALLBACK_LIMIT)
    await assertSummaryConsistent(snapshot, sid, 'C08')
    if (costReady) {
      expect(levelOf(snapshot.compaction?.level), '成本价格就绪时小窗口 14 轮应发布 ACTIVE 摘要').toBe('ACTIVE')
      const { continuation } = await toolRound(sid, 'C08-after')
      const texts = toolTextsOf(continuation).join('\n')
      // 被摘要覆盖的历史材料以 `[summary-covered]` 占位呈现，模型请求里出现摘要系统段
      expect(texts).toContain('[summary-covered]')
      const system = continuation.messages
        .filter((message) => message.role === 'system')
        .map((message) => String(message.content ?? ''))
        .join('\n')
      expect(system).toContain('目标与约束')
      await assertSummaryConsistent(await contextSnapshot(sid), sid, 'C08-after')
    } else {
      expect(levelOf(snapshot.compaction?.level), '成本价格未配置（RECALIBRATION）时不得压缩').toBe('none')
    }
  })
})

test('@stub E2E-C14 摘要事实可回溯：压缩后 ai:v1 summary 事实在位且 TTL 随会话（≤ 24h）', async () => {
  await withModelWindow(L1_WINDOW, async () => {
    const sid = await newSessionId('C14')
    const costReady = await summaryCostReady()
    for (let turn = 1; turn <= 14; turn += 1) {
      const { round } = await toolRound(sid, `C14-${turn}`)
      expect(round.done).toBeTruthy()
    }
    const snapshot = await contextSnapshot(sid)
    expect(snapshot.limitTokens).toBe(L1_WINDOW)
    expect(snapshot.limitTokens).not.toBe(ENV_FALLBACK_LIMIT)
    await assertSummaryConsistent(snapshot, sid, 'C14')
    if (costReady) {
      expect(levelOf(snapshot.compaction?.level), '成本价格就绪时 14 轮小窗口应发布 ACTIVE 摘要').toBe('ACTIVE')
    }
    if (levelOf(snapshot.compaction?.level) === 'ACTIVE') {
      const key = conversationFactKey(sid, 'summary')
      const ttl = await redisTtl(key)
      // TTL 必须存在（-1 = 永不过期是错的：摘要事实必须随会话共亡）
      expect(ttl).toBeGreaterThan(0)
      expect(ttl).toBeLessThanOrEqual(24 * 3600)
    }
  })
})

test('@stub E2E-C10 摘要失败不静默：上游 500 ⇒ 不发布新摘要、旧摘要保持、历史原文仍在', async () => {
  test.setTimeout(300_000)
  await withModelWindow(C10_WINDOW, async () => {
    const sid = await newSessionId('C10')
    // 必须走成本就绪 + 已有 ACTIVE 摘要的更新路径（不满足即失败，不允许“始终没尝试摘要”也通过）
    expect(await summaryCostReady(), 'C10 必须 costReady=true（成本价格已配置）才能验证摘要更新失败路径').toBe(true)

    // ① 无 marker 推进直到发布首枚 ACTIVE 摘要
    let activeSnapshot: ContextSnapshot | null = null
    for (let turn = 1; turn <= 24; turn += 1) {
      const { round } = await toolRound(sid, `C10-warm-${turn}`)
      expect(round.done).toBeTruthy()
      expect(round.errors).toHaveLength(0)
      const snapshot = await contextSnapshot(sid)
      expect(snapshot.limitTokens).toBe(C10_WINDOW)
      expect(snapshot.limitTokens).not.toBe(ENV_FALLBACK_LIMIT)
      if (levelOf(snapshot.compaction?.level) === 'ACTIVE') {
        activeSnapshot = snapshot
        break
      }
    }
    expect(activeSnapshot, 'C10 需要先发布 ACTIVE 摘要再验证更新失败路径').not.toBeNull()
    await assertSummaryConsistent(activeSnapshot!, sid, 'C10-active')

    // ② 继续积累：旧摘要之外保留未覆盖的已关闭轮与历史工具结果
    for (let turn = 1; turn <= 4; turn += 1) {
      const { round } = await toolRound(sid, `C10-accum-${turn}`)
      expect(round.done).toBeTruthy()
      expect(round.errors).toHaveLength(0)
      const snapshot = await contextSnapshot(sid)
      expect(levelOf(snapshot.compaction?.level), '积累轮后旧摘要必须仍为 ACTIVE').toBe('ACTIVE')
      await assertSummaryConsistent(snapshot, sid, `C10-accum-${turn}`)
    }

    // ③ arm 轮把 summary-500 注入带到桩（arm 自身轮首摘要在 marker 到达桩之前，可能合法更新旧摘要）；
    //    随后的 target 轮轮首摘要命中 500 ⇒ 必须保留 arm 后捕获的旧摘要四字段与历史原文。
    let verified = false
    let diagnostic = ''
    for (let attempt = 1; attempt <= 12 && !verified; attempt += 1) {
      const { round: armRound, continuation: armContinuation } = await toolRound(
        sid, `C10-arm-${attempt}`, 'summary-500')
      expect(armRound.done).toBeTruthy()
      expect(armRound.errors).toHaveLength(0)

      const beforeState = await contextSnapshot(sid)
      expect(beforeState.limitTokens).toBe(C10_WINDOW)
      expect(beforeState.limitTokens).not.toBe(ENV_FALLBACK_LIMIT)
      expect(levelOf(beforeState.compaction?.level), 'C10 target 轮前必须有 ACTIVE 旧摘要').toBe('ACTIVE')
      await assertSummaryConsistent(beforeState, sid, `C10-before-${attempt}`)
      const beforeIdentity = summaryIdentityOf(beforeState)
      const baselineTexts = toolTextsOf(armContinuation)
        .filter((text) => text.includes(E2E_DEF_CODE) && !text.includes('[summary-covered]'))
      expect(baselineTexts.length, `失败前必须存在未被旧摘要覆盖的历史工具结果原文（含 ${E2E_DEF_CODE} 且非占位）`)
        .toBeGreaterThan(0)

      const beforeStub = maxStubIndex()
      const { round, continuation } = await toolRound(sid, `C10-target-${attempt}`)
      expect(round.done).toBeTruthy()
      expect(round.errors).toHaveLength(0)

      const summary500 = summary500DecisionsAfter(beforeStub)
      if (summary500.length === 0) {
        diagnostic = `attempt=${attempt} 未观测到 summary-500 500 响应；新增桩记录：${freshDecisionDigestAfter(beforeStub)}`
        continue
      }

      const afterState = await contextSnapshot(sid)
      expect(afterState.limitTokens).toBe(C10_WINDOW)
      await assertSummaryConsistent(afterState, sid, `C10-after-${attempt}`)
      expect(levelOf(afterState.compaction?.level), '摘要 500 失败后旧摘要等级必须保持 ACTIVE').toBe('ACTIVE')
      // 旧摘要 summaryId/version/summaryCoveredSeq/coveredHash 全部不变
      expect(summaryIdentityOf(afterState), '摘要更新 500 ⇒ 旧摘要四字段必须全部不变')
        .toEqual(beforeIdentity)

      const afterTexts = toolTextsOf(continuation)
      const afterOriginal = afterTexts.filter((text) => text.includes(E2E_DEF_CODE) && !text.includes('[summary-covered]'))
      // 失败前已存在且未被旧摘要覆盖的历史工具结果原文必须保留；本轮另新增一条 ⇒ 原文条数至少 +1
      expect(afterOriginal.length, '失败前未覆盖的历史工具结果原文必须保留（不得被占位替换）')
        .toBeGreaterThanOrEqual(baselineTexts.length + 1)
      for (const text of baselineTexts) {
        expect(afterTexts, '失败前已存在的历史工具结果原文必须逐字保留').toContain(text)
      }
      // 旧摘要仍在生效：被覆盖轮以占位呈现，system 仍注入旧摘要正文
      expect(afterTexts.join('\n')).toContain('[summary-covered]')
      const system = continuation.messages
        .filter((message) => message.role === 'system')
        .map((message) => String(message.content ?? ''))
        .join('\n')
      expect(system).toContain('目标与约束')
      // eslint-disable-next-line no-console
      console.log(
        `[C-10] attempt=${attempt} summary500=${summary500.length} baseline=${baselineTexts.length} ` +
          `afterOriginal=${afterOriginal.length} summaryId=${beforeIdentity.summaryId} version=${beforeIdentity.version} ` +
          `coveredSeq=${beforeIdentity.summaryCoveredSeq}`
      )
      verified = true
    }
    expect(verified, `C10 目标轮必须实际触发摘要请求并取得 summary-500 的 500 直接证据：${diagnostic}`).toBe(true)
  })
})

/**
 * E2E-C13（B7 压缩闭环）：会话摘要真验。
 *
 * 证据面（B7 删除了旧压缩台账与 L1/L2/L3 档位，判据迁到新契约的实际字段）：
 *   ① 快照 `compaction` 标量（level none/ACTIVE、compacted、summaryId/version/
 *      summaryCoveredSeq/coveredHash/inputTokens/outputTokens/reason）与
 *      `ai:v1:{c:<sid>}:summary` 事实逐值同源；
 *   ② 成本价格已配置时小窗口多轮后必须发布 ACTIVE 摘要，摘要正文含 B7 五段（按序各一次），
 *      且后续模型请求 system 段包含摘要正文；价格未配置（RECALIBRATION）时不得发布摘要；
 *   ③ 档位只从 none 进入 ACTIVE、不得回退；
 *   ④ 触发与展示同分母：每轮 `done.context.percent == used/limitTokens`。
 *
 * 分母由**小 max_context 的模型行**提供（写接口改、跑完恢复）；对照组用默认行跑同样轮次，
 * 证明"不压"确实来自窗口而不是别的偶然。
 */
test('@stub E2E-C13 压缩摘要真验：小 max_context 模型行 ⇒ 快照标量 / 摘要事实 / 模型可见材料同源', async () => {
  test.setTimeout(300_000)
  const costReady = await summaryCostReady()

  // ── 对照组：默认窗口（种子行 max_context=128000）下 3 轮工具往返不压缩 ─────────────
  const controlSid = await newSessionId('C13-ctl')
  for (let turn = 1; turn <= 3; turn += 1) {
    const { round } = await toolRound(controlSid, `C13-ctl-${turn}`)
    expect(round.done).toBeTruthy()
  }
  const controlSnapshot = await contextSnapshot(controlSid)
  const bigWindow = controlSnapshot.limitTokens ?? 0
  // 大分母来自**模型行**（128000），不是启动参数里的 limit-tokens=30000
  expect(bigWindow, '对照组必须跑在大分母上（种子行 128000）').toBeGreaterThan(100_000)
  expect(bigWindow).not.toBe(ENV_FALLBACK_LIMIT)
  expect(levelOf(controlSnapshot.compaction?.level), '大分母下不该压缩').toBe('none')
  await assertSummaryConsistent(controlSnapshot, controlSid, 'C13-control')

  // ── 处置组：小窗口 ⇒ 摘要发布（成本输入就绪时）或保持 none（未配置价格）──
  await withModelWindow(LINEAGE_WINDOW, async () => {
    const sid = await newSessionId('C13')
    const rounds: Array<{
      turn: number
      level: string
      percent: number | null
    }> = []

    for (let turn = 1; turn <= 12; turn += 1) {
      const { round } = await toolRound(sid, `C13-${turn}`)
      expect(round.done, `第 ${turn} 轮未收敛`).toBeTruthy()
      expect(round.errors).toHaveLength(0)
      const snapshot = await contextSnapshot(sid)
      // 分母 = 模型行（写接口写进去的那个值）；`--app.ai.context.limit-tokens=30000` 不参与
      expect(snapshot.limitTokens, `第 ${turn} 轮分母必须是模型行`).toBe(LINEAGE_WINDOW)
      expect(snapshot.limitTokens).not.toBe(ENV_FALLBACK_LIMIT)
      const telemetry = (round.done?.context ?? {}) as { usedTokens?: number; percent?: number }
      const used = Number(telemetry.usedTokens ?? snapshot.usedTokens)
      const percent = telemetry.percent === undefined ? snapshot.percent : Number(telemetry.percent)
      if (percent !== null && Number.isFinite(percent)) {
        // 触发与展示同分母：帧里的百分比就是 used / limitTokens
        expect(Math.abs(percent - (used * 100) / LINEAGE_WINDOW), `第 ${turn} 轮展示百分比与分母不同源`).toBeLessThanOrEqual(1)
      }
      await assertSummaryConsistent(snapshot, sid, `C13-turn-${turn}`)
      rounds.push({
        turn,
        level: levelOf(snapshot.compaction?.level),
        percent
      })
    }

    const levels = rounds.map((row) => row.level)
    // eslint-disable-next-line no-console
    console.log(
      `[C-13] 窗口=${LINEAGE_WINDOW} costReady=${costReady} 档位=${levels.join(' → ')} ` +
        `占用=${rounds.map((row) => (row.percent === null ? '-' : `${row.percent.toFixed(1)}%`)).join(' → ')}`
    )

    // ① 档位只允许 none/ACTIVE，且一旦 ACTIVE 不得回退为 none
    expect(levels.every((level) => level === 'none' || level === 'ACTIVE')).toBe(true)
    const firstActive = levels.indexOf('ACTIVE')
    if (firstActive >= 0) {
      expect(levels.slice(firstActive).every((level) => level === 'ACTIVE'), `摘要档位回退：${levels.join(' → ')}`)
        .toBe(true)
    }

    // ② 价格配置决定是否真的压：就绪 ⇒ 必须 ACTIVE；未配置（RECALIBRATION）⇒ 必须 none
    if (costReady) {
      expect(firstActive, `成本价格就绪但 12 轮内未发布摘要：${levels.join(' → ')}`).toBeGreaterThanOrEqual(0)
    } else {
      expect(firstActive, `成本价格未配置时不得发布摘要：${levels.join(' → ')}`).toBe(-1)
    }

    const finalSnapshot = await contextSnapshot(sid)
    await assertSummaryConsistent(finalSnapshot, sid, 'C13-final')
    const finalSummary = await conversationSummaryFact(sid)
    if (costReady) {
      expect(finalSummary, 'ACTIVE 摘要必须落在 ai:v1 summary 事实').not.toBeNull()
      expect(String(finalSummary?.content ?? '')).toContain('目标与约束')
      expect(Number(finalSummary?.inputTokens ?? 0)).toBeGreaterThan(0)
      // 摘要发布后模型看到的投影里必须注入摘要正文（独立 system 段）
      const { continuation } = await toolRound(sid, 'C13-visible')
      const system = continuation.messages
        .filter((message) => message.role === 'system')
        .map((message) => String(message.content ?? ''))
        .join('\n')
      expect(system).toContain('目标与约束')
      await assertSummaryConsistent(await contextSnapshot(sid), sid, 'C13-visible')
    } else {
      expect(finalSummary).toBeNull()
    }
  })
})
