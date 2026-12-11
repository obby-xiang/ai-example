#!/usr/bin/env node
/**
 * check-d6-sync.mjs —— D6 历史检查 + 统一开发规范审查门禁
 *
 * 默认 D6 实现保留为历史工具，不再由 pre-commit 或 CI 调用；D6 正文与既有 d6-review.json
 * 仅作历史参考，不要求随提交更新或新增记录。--standards 的 v4 暂存门禁覆盖非测试代码、非测试文档和日期归档，
 * 并要求逐文件、七规范域、规格变化和真实证据边界的当次记录；测试代码和测试文档-only 无需记录。
 * --standards --base <sha> --head <sha> 用于 CI 逐提交复核：任一侧有 archiveIndex 只按 v4；两侧无索引直接 v3→v2。
 * 统一规范模式在 pre-commit 中缺少 Node 或脚本时失败关闭，且不接受 v2 绕过。
 *
 * 目标（轻量，只证明"有人工确认"，不证明语义正确）：
 *   本次暂存区出现 **AI 对话生产代码与核心契约**（block 面）时，要求同一笔提交里
 *   `docs/delivery/d6-review.json` **新增**一条与当前指纹匹配的确认记录：
 *     - status=synced       已同时更新 D6 正文（门禁核对 D6 文件确实在暂存区）
 *     - status=not-affected 本次改动不影响 D6 描述的迁移面，reason 必须写清为什么
 *   测试 / 模拟设施只告警（warn），文档（doc）与 CI/脚本/构建配置（infra）以及业务文件
 *   （other）都不阻断。
 *
 * 指纹口径（只覆盖"本次暂存的 block 文件"）：
 *   sha256( 规则版本 + 排序后的 `状态 blob 路径` 行 )
 *   —— 改内容（blob 变）、增删 block 文件（集合变）、改分类规则（须升 RULE_VERSION）都会让旧确认失效；
 *      `docs/delivery/d6-review.json` 自身不参与指纹计算。
 *   **确认必须本次新增**：HEAD 中已存在的同指纹记录不许复用（防止历史确认被反复套用）。
 *
 * 退出码：0 = 无需确认或确认有效；1 = 需要确认而未满足（提交应被阻止）；2 = 输入/环境错误
 *         （d6-review.json 非法 JSON、reviews 结构错误、version 缺失或不为 1、非 git 仓库等，fail-closed）。
 *
 * 局限（写在文档里，也必须在这里说清）：
 *   默认模式无法验证 `reason` 的真实性，也无法判断 D6 内容是否与代码语义一致；它不再接入
 *   pre-commit 或 CI，不产生现行提交义务，手动运行结果也不证明 D6 内容正确。
 *
 * 用法：
 *   node scripts/ci/check-d6-sync.mjs [--root <仓库根>]   # 默认按 git 暂存区检查
 *   node scripts/ci/check-d6-sync.mjs --help
 *
 * 零第三方依赖：只用 Node 内置模块与 git 命令（与 scripts/ci 其他门禁同口径）。
 */

import { execFileSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

export const RULE_VERSION = 'd6-sync/v1'
export const REVIEW_VERSION = 1
export const REVIEW_PATH = 'docs/delivery/d6-review.json'
export const D6_DOC_PATH = 'docs/delivery/06-新项目复用与落地指南.md'
export const STANDARDS_RULE_VERSION = 'development-standards/v4'
export const STANDARDS_V3_RULE_VERSION = 'development-standards/v3'
export const STANDARDS_V2_RULE_VERSION = 'development-standards/v2'
export const STANDARDS_ARCHIVE_DIR = 'docs/delivery/development-standards-review-archive/'
export const STANDARDS_ARCHIVE_PATH_RE = /^docs\/delivery\/development-standards-review-archive\/\d{4}-\d{2}-\d{2}\.json$/
export const STANDARDS_REVIEW_VERSION = 1
export const STANDARDS_REVIEW_PATH = 'docs/delivery/development-standards-review.json'
export const STANDARDS_DOC_PATH = 'docs/delivery/development-standards.md'
export const STANDARDS_DOMAINS = Object.freeze([
  'dependency-reuse',
  'java-api-style',
  'logging-exception-safety',
  'toc-interaction',
  'protocol-redis-concurrency',
  'unicode-stream-parsing',
  'verification-review',
])

const ZERO_SHA = '0'.repeat(40)
const ZERO_MODE = '000000'
const MIN_REASON_CHARS = 8
const GENERIC_REASONS = new Set([
  'n/a', 'na', 'none', 'nil', 'null', 'no', '-', '--', 'ok', 'okay',
  'todo', 'tbd', '待补', '待定', '待确认', '未确认', '无', '暂无', '无影响', '不影响', '同上', '见上'
])
const STANDARDS_GENERIC_REASONS = new Set([
  ...GENERIC_REASONS,
  'checked', 'not-affected', 'not applicable', 'no impact', 'same as above',
  '已审查', '已检查', '符合规范', '无异常', '不涉及', '无需修改', '按规范执行',
  'describe the per-file, per-hunk review and its actual evidence boundary',
  'describe every hunk reviewed in this file',
  'give a concrete applicability reason; n/a is not accepted',
  'describe the standards change',
])
const STANDARDS_GENERIC_CLAUSES = new Set([
  '本批已全面审查', '本次已全面审查', '已全面审查', '全面审查',
  '符合规范要求', '符合规范', '按规范执行', '按规范要求执行',
  '本次已检查无异常按规范执行', '本次已检查无异常', '已检查无异常', '无异常',
  '全部变更均不涉及其他规范领域', '全部变更不涉及其他规范领域', '不涉及其他规范领域',
  '本批已审查', '本次已审查', '已审查', '已检查', '本批已检查', '本次已检查',
  '本批已核查', '本次已核查', '已核查', '本批已完成审查', '本次已完成审查', '已完成审查',
  '本批已全面检查', '本次已全面检查', '已全面检查', '全部已审查', '全部已检查',
  '无影响', '不影响', '不涉及',
])
const STANDARDS_SPECIFIC_REASON = /(?:hunk|文件|指纹|fingerprint|merge|tree|ledger|reviews?\b|base|head|mode|fromPath|blob|sha(?:256)?|json|node|ci|api|sse|redis|unicode|utf-?8|specChanges|scripts?[\\/]|[\w-]+\.(?:mjs|java|ts|tsx|vue|json|ya?ml|md|sh)\b|状态机|并发|集合|数组|方法|依赖|序列化|日志|异常|模型|卡片|滚动|边距|白名单|父提交|暂存区|路径|规格变化|代理对|字素簇)/i
const STANDARDS_DOC_EXTENSIONS = new Set(['.md', '.markdown', '.rst', '.adoc', '.asciidoc'])

// ── 路径分类 ────────────────────────────────────────────────────────────────
// 顺序：先判"测试 / 模拟设施 / 多语言共享面"（warn，永不阻断），再判 block。
// 这样 `frontend/src/utils/ai-identity.test.ts` 这类文件落在 warn，而不是被 ai-* 前缀带进 block。
// 改动本表的 block / warn 面**必须同时升 RULE_VERSION**，让旧确认失效。

const WARN_RULES = [
  {
    id: 'backend-ai-tests',
    label: 'backend AI / ID / SSE tests (not part of the migration asset)',
    match: (p) => /^backend\/src\/test\/java\/com\/example\/configmgr\/(ai|common\/id|common\/sse)\//.test(p),
  },
  {
    id: 'frontend-tests',
    label: 'frontend unit tests (__tests__ / *.test / *.spec)',
    match: (p) => p.startsWith('frontend/') && (/(^|\/)__tests__\//.test(p) || /\.(test|spec)\.[cm]?[jt]sx?$/.test(p)),
  },
  {
    id: 'frontend-e2e',
    label: 'frontend E2E / harness / domain-specific stub (not migrated)',
    match: (p) => p.startsWith('frontend/e2e/'),
  },
  {
    id: 'ci-sim',
    label: 'CI upstream stub and E2E facilities (not migrated)',
    match: (p) =>
      p.startsWith('scripts/ci/stub-') ||
      p === 'scripts/verify-e2e.ps1' ||
      p === 'scripts/b23l1-dual-instance.ps1' ||
      p === 'scripts/chat-panel-smoke.mjs',
  },
  {
    id: 'backend-i18n-props',
    label: 'backend error-code messages (key set bound to common/ErrorCodes, see D6 §6.8)',
    match: (p) => /^backend\/src\/main\/resources\/messages[^/]*\.properties$/.test(p),
  },
  {
    id: 'frontend-locale-store',
    label: 'frontend locale switching wiring (see D6 §6.8, three things in one commit)',
    match: (p) => p === 'frontend/src/stores/locale.ts',
  },
]

const BLOCK_RULES = [
  {
    id: 'backend-ai-runtime',
    label: 'backend AI runtime (ai/**)',
    match: (p) => p.startsWith('backend/src/main/java/com/example/configmgr/ai/'),
  },
  {
    id: 'backend-ai-tools',
    label: 'tool disclosure list (resources/ai/**; changing a description affects the prompt cache)',
    match: (p) => p.startsWith('backend/src/main/resources/ai/'),
  },
  {
    id: 'backend-id',
    label: 'session ID issuance (common/id/**)',
    match: (p) => p.startsWith('backend/src/main/java/com/example/configmgr/common/id/'),
  },
  {
    id: 'backend-sse',
    label: 'SSE write budget (common/sse/**)',
    match: (p) => p.startsWith('backend/src/main/java/com/example/configmgr/common/sse/'),
  },
  {
    id: 'frontend-ai-panel',
    label: 'AI panel (components/AiPanel/**)',
    match: (p) => p.startsWith('frontend/src/components/AiPanel/'),
  },
  {
    id: 'frontend-ai-store',
    label: 'AI conversation store (stores/ai.ts)',
    match: (p) => p === 'frontend/src/stores/ai.ts',
  },
  {
    id: 'frontend-ai-api',
    label: 'AI API / SSE client / identity headers (api)',
    match: (p) =>
      p === 'frontend/src/api/ai.ts' ||
      p === 'frontend/src/api/aiConfig.ts' ||
      p === 'frontend/src/api/sse.ts' ||
      p === 'frontend/src/api/http.ts',
  },
  {
    id: 'frontend-ai-types',
    label: 'AI / SSE frame / tool types',
    match: (p) =>
      p === 'frontend/src/types/ai.ts' || p === 'frontend/src/types/sse.ts' || p === 'frontend/src/types/tools.ts',
  },
  {
    id: 'frontend-ai-utils',
    label: 'AI identity / tool feed-back / context accounting helpers',
    match: (p) =>
      p.startsWith('frontend/src/utils/ai-') ||
      p === 'frontend/src/utils/frontend-tools.ts' ||
      p === 'frontend/src/utils/context-usage.ts' ||
      p === 'frontend/src/utils/parts.ts',
  },
  {
    id: 'frontend-locales',
    label: 'frontend i18n (locales/**; AI key set ships with the business section)',
    match: (p) => p.startsWith('frontend/src/locales/'),
  },
]

const INFRA_PREFIXES = ['.github/', 'scripts/', 'spike/', 'test-results/']
const INFRA_BASENAMES = new Set([
  'pom.xml',
  'package.json',
  'package-lock.json',
  'pnpm-lock.yaml',
  'yarn.lock',
  'tsconfig.json',
  'tsconfig.node.json',
  'vite.config.ts',
  '.gitignore',
  '.gitattributes',
  '.gitmodules',
  '.editorconfig',
  '.env.example',
])
const INFRA_BASENAME_PATTERNS = [
  /^tsconfig\..*\.json$/,
  /^vite\.config\./,
  /^application.*\.ya?ml$/,
  /^Dockerfile/,
  /^docker-compose.*\.ya?ml$/,
]

export function normalizePath(filePath) {
  return String(filePath).replace(/\\/g, '/').replace(/^\.\//, '')
}

function isInfra(p) {
  if (INFRA_PREFIXES.some((prefix) => p.startsWith(prefix))) return true
  const base = p.slice(p.lastIndexOf('/') + 1)
  if (INFRA_BASENAMES.has(base)) return true
  return INFRA_BASENAME_PATTERNS.some((re) => re.test(base))
}

/** 单文件分类：block / warn / doc / infra / other（other 即"非 AI 面文件，忽略"）。 */
export function classify(filePath) {
  const p = normalizePath(filePath)
  for (const rule of WARN_RULES) {
    if (rule.match(p)) return { category: 'warn', ruleId: rule.id, label: rule.label }
  }
  for (const rule of BLOCK_RULES) {
    if (rule.match(p)) return { category: 'block', ruleId: rule.id, label: rule.label }
  }
  if (p.startsWith('docs/') || p.endsWith('.md')) return { category: 'doc', ruleId: 'docs', label: 'documentation' }
  if (isInfra(p)) return { category: 'infra', ruleId: 'infra', label: 'CI / scripts / build config' }
  return { category: 'other', ruleId: 'other', label: 'non-AI file (never blocks)' }
}

export function classifyChanges(changes = []) {
  const grouped = { block: [], warn: [], doc: [], infra: [], other: [] }
  for (const change of changes) {
    const p = normalizePath(change.path)
    const { category, ruleId, label } = classify(p)
    grouped[category].push({
      path: p,
      status: change.status || 'M',
      blob: change.blob || '',
      category,
      ruleId,
      label,
    })
  }
  return grouped
}

// ── 指纹与确认记录 ──────────────────────────────────────────────────────────

export function computeChangeFingerprint(changes = [], ruleVersion) {
  const lines = changes
    .map((c) => `${c.status || 'M'} ${c.blob || ZERO_SHA} ${normalizePath(c.path)}`)
    .sort()
  const hash = createHash('sha256')
  hash.update(`${ruleVersion}\n`)
  for (const line of lines) hash.update(`${line}\n`)
  return `sha256:${hash.digest('hex')}`
}

/** 指纹只取 block 文件：状态 + blob + 路径（排序后）与规则版本；d6-review.json 不在其中。 */
export function computeFingerprint(blockChanges = []) {
  return computeChangeFingerprint(blockChanges, RULE_VERSION)
}

const STANDARDS_TEST_SCRIPT_PATHS = new Set([
  'scripts/verify-e2e.ps1',
  'scripts/b23l1-dual-instance.ps1',
  'scripts/chat-panel-smoke.mjs',
  'scripts/redis5-cluster-smoke.sh',
  'scripts/m2t2a-smoke.mjs',
])

export function isStandardsTestPath(filePath) {
  const p = String(filePath)
  if (p.startsWith('backend/src/test/')) {
    return true
  }
  if (/^frontend\/(?:tests?|e2e)\//.test(p)) {
    return true
  }
  if (p.startsWith('frontend/') && /(?:^|\/)__tests__\//.test(p)) {
    return true
  }
  if (/\.(?:test|spec)\.[^/]+$/.test(p)) {
    return true
  }
  if (p.startsWith('scripts/verification/') || p.startsWith('scripts/perf/') || p.startsWith('scripts/ci/stub-')) {
    return true
  }
  return STANDARDS_TEST_SCRIPT_PATHS.has(p) ||
    p.startsWith('docs/verification/') ||
    p.startsWith('test-results/') ||
    p.startsWith('frontend/test-results/')
}

function isV3OrV4(ruleVersion) {
  return ruleVersion === STANDARDS_RULE_VERSION || ruleVersion === STANDARDS_V3_RULE_VERSION
}

function standardsCoveredChanges(changes, ruleVersion) {
  return changes.filter((c) =>
    String(c.path) !== STANDARDS_REVIEW_PATH &&
    (!isV3OrV4(ruleVersion) || !isStandardsTestPath(c.path)))
}

export function computeStandardsFingerprint(changes = [], ruleVersion = STANDARDS_V2_RULE_VERSION) {
  const tuples = standardsCoveredChanges(changes, ruleVersion)
    .map((c) => JSON.stringify([
      c.status || 'M',
      c.mode || ZERO_MODE,
      c.fromPath ? String(c.fromPath) : '',
      String(c.path),
      c.blob || ZERO_SHA,
    ]))
    .sort()
  const hash = createHash('sha256')
  hash.update(`${ruleVersion}\n`)
  for (const tuple of tuples) {
    hash.update(`${tuple}\n`)
  }
  return `sha256:${hash.digest('hex')}`
}

export class GateInputError extends Error {}

export function parseReview(text) {
  let data
  try {
    data = JSON.parse(text)
  } catch (e) {
    throw new GateInputError(`docs/delivery/d6-review.json is not valid JSON (${e.message})`)
  }
  if (!data || typeof data !== 'object' || Array.isArray(data)) {
    throw new GateInputError('docs/delivery/d6-review.json must be a JSON object at the top level')
  }
  if (data.version !== REVIEW_VERSION) {
    throw new GateInputError(`version must be ${REVIEW_VERSION} (current: ${JSON.stringify(data.version)})`)
  }
  if (data.reviews === undefined) return { reviews: [] }
  if (!Array.isArray(data.reviews)) throw new GateInputError('reviews must be an array')
  return { reviews: data.reviews }
}

/** not-affected 的"具体理由"判据：去空白后 ≥8 字，且不是常见占位词。 */
export function isConcreteReason(reason) {
  if (typeof reason !== 'string') return false
  const value = reason.trim()
  if (value.length < MIN_REASON_CHARS) return false
  return !GENERIC_REASONS.has(value.toLowerCase())
}

function isGenericReasonCombination(value) {
  if (STANDARDS_SPECIFIC_REASON.test(value)) return false
  const clauses = value.split(/(?:，|,|。|；|;|、|以及|并且|而且|同时|然后|且|并|和|与|\s+)/).map((item) => item.trim()).filter(Boolean)
  return clauses.length > 0 && clauses.every((item) => STANDARDS_GENERIC_CLAUSES.has(item))
}

function isStandardsPlaceholder(value) {
  if (typeof value !== 'string') return true
  const trimmed = value.trim()
  if (!trimmed || /^<[^>]*>$/.test(trimmed)) return true
  const normalized = trimmed.replace(/\s+/g, ' ').toLowerCase()
  return STANDARDS_GENERIC_REASONS.has(normalized) || isGenericReasonCombination(normalized)
}

export function isConcreteStandardsReason(reason) {
  return isConcreteReason(reason) && !isStandardsPlaceholder(reason)
}

export function isStandardsDocumentation(filePath) {
  const p = String(filePath)
  const extension = path.extname(p).toLowerCase()
  if (p.startsWith('docs/')) return STANDARDS_DOC_EXTENSIONS.has(extension) || extension === '.txt'
  if (STANDARDS_DOC_EXTENSIONS.has(extension)) return true
  const base = p.slice(p.lastIndexOf('/') + 1)
  return /^README(?:\.[^/]*)?$/i.test(base) && (extension === '' || extension === '.txt')
}

function isPlainObject(value) {
  return Boolean(value) && typeof value === 'object' && !Array.isArray(value)
}

function stableValue(value) {
  if (Array.isArray(value)) return value.map(stableValue)
  if (!isPlainObject(value)) return value
  return Object.keys(value).sort().map((key) => [key, stableValue(value[key])])
}

function stableEntry(entry) {
  return JSON.stringify(stableValue(entry))
}

function validateEntry(entry, { d6Updated }) {
  const problems = []
  if (entry.status !== 'synced' && entry.status !== 'not-affected') {
    problems.push(`status must be synced or not-affected (current: ${JSON.stringify(entry.status)})`)
  }
  if (typeof entry.reason !== 'string' || entry.reason.trim() === '') {
    problems.push('reason must not be empty: explain how this change relates to D6')
  }
  if (entry.status === 'synced' && !d6Updated) {
    // 注意：文案里的「同批暂存」被 scripts/ci/check-d6-sync.test.mjs 按子串断言，改动前先改测试。
    problems.push(`status=synced 要求同批暂存 ${D6_DOC_PATH}`)
  }
  if (entry.status === 'not-affected' && !isConcreteReason(entry.reason)) {
    problems.push(`status=not-affected needs a concrete reason (>=${MIN_REASON_CHARS} chars after trimming, and not a placeholder such as n/a / 无 / 待补)`)
  }
  return problems
}

/**
 * 纯函数门禁判定：输入暂存变更集与 d6-review.json 文本，输出退出码与解释。
 * changes: [{ path, status, blob }]；reviewText 必须是**暂存区（索引）版本**的文本。
 */
export function evaluate({ changes = [], reviewText = '', headReviewText = '' } = {}) {
  const grouped = classifyChanges(changes)
  const result = {
    exitCode: 0,
    kind: 'no-block',
    fingerprint: null,
    block: grouped.block,
    warn: grouped.warn,
    doc: grouped.doc,
    infra: grouped.infra,
    other: grouped.other,
    reviewStaged: false,
    d6Updated: false,
    problems: [],
    entry: null,
  }

  if (result.block.length === 0) return result

  result.fingerprint = computeFingerprint(result.block)
  result.reviewStaged = changes.some((c) => normalizePath(c.path) === REVIEW_PATH && (c.status || 'M') !== 'D')
  result.d6Updated = changes.some((c) => normalizePath(c.path) === D6_DOC_PATH && (c.status || 'M') !== 'D')

  if (!result.reviewStaged) {
    result.exitCode = 1
    result.kind = 'review-not-staged'
    result.problems.push(`${result.block.length} block file(s) are staged but ${REVIEW_PATH} was not updated in this commit`)
    return result
  }

  let review
  try {
    review = parseReview(reviewText)
  } catch (e) {
    if (!(e instanceof GateInputError)) throw e
    result.exitCode = 2
    result.kind = 'bad-json'
    result.problems.push(e.message)
    return result
  }

  // HEAD 版本用于"必须本次新增"判定；HEAD 坏 JSON 不阻断（本次的坏 JSON 已在上面判 2）
  let headEntries = []
  if (headReviewText) {
    try {
      headEntries = parseReview(headReviewText).reviews.filter(isPlainObject)
    } catch {
      headEntries = []
    }
  }
  const headKeys = new Set(headEntries.map(stableEntry))

  const sameFingerprint = review.reviews.filter(
    (entry) => isPlainObject(entry) && entry.fingerprint === result.fingerprint
  )

  if (sameFingerprint.length === 0) {
    result.exitCode = 1
    result.kind = 'no-confirmation'
    result.problems.push(
      review.reviews.length === 0
        ? 'reviews is empty: a block change requires a confirmation added in this commit'
        : 'no existing record matches the current fingerprint (file content or the block file set changed, so old confirmations are invalid)'
    )
    return result
  }

  const fresh = sameFingerprint.filter((entry) => !headKeys.has(stableEntry(entry)))
  if (fresh.length === 0) {
    result.exitCode = 1
    result.kind = 'reused-confirmation'
    result.problems.push('the matching confirmation already exists in the previous commit (HEAD): a confirmation must be added in this commit and must not reuse history')
    return result
  }

  const problems = []
  for (const entry of fresh) {
    const entryProblems = validateEntry(entry, { d6Updated: result.d6Updated })
    if (entryProblems.length === 0) {
      result.exitCode = 0
      result.kind = 'ok'
      result.entry = entry
      return result
    }
    problems.push(...entryProblems)
  }

  result.exitCode = 1
  result.kind = 'invalid-confirmation'
  result.problems = problems
  return result
}

// ── 统一开发规范审查：全变更指纹、逐文件与七域确认 ─────────────────────────

export function parseStandardsReview(text) {
  let data
  try {
    data = JSON.parse(text)
  } catch (e) {
    throw new GateInputError(`${STANDARDS_REVIEW_PATH} is not valid JSON (${e.message})`)
  }
  if (!isPlainObject(data)) {
    throw new GateInputError(`${STANDARDS_REVIEW_PATH} must be a JSON object at the top level`)
  }
  if (data.version !== STANDARDS_REVIEW_VERSION) {
    throw new GateInputError(`version must be ${STANDARDS_REVIEW_VERSION} (current: ${JSON.stringify(data.version)})`)
  }
  if (!Array.isArray(data.reviews)) throw new GateInputError('reviews must be present and must be an array')
  const archiveIndex = data.archiveIndex === undefined ? [] : data.archiveIndex
  if (!Array.isArray(archiveIndex)) {
    throw new GateInputError('archiveIndex must be an array when present')
  }
  return { reviews: data.reviews, archiveIndex }
}

function validateStandardsBase(entry, covered) {
  const problems = []
  if (entry.status !== 'reviewed' && entry.status !== 'not-affected') {
    problems.push('status must be reviewed or not-affected')
  }
  if (!isConcreteStandardsReason(entry.reason)) problems.push('reason must give a concrete, non-template per-hunk explanation')
  if (isStandardsPlaceholder(entry.reviewer)) {
    problems.push('reviewer must identify the actual reviewer or independent review context')
  }
  const timestamp = typeof entry.reviewedAt === 'string' ? entry.reviewedAt : ''
  const isoWithZone = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|[+-]\d{2}:\d{2})$/
  if (!isoWithZone.test(timestamp) || Number.isNaN(Date.parse(timestamp))) {
    problems.push('reviewedAt must be an ISO 8601 date-time with an explicit timezone')
  }
  if (entry.status === 'not-affected' && covered.some((c) => !isStandardsDocumentation(c.path))) {
    problems.push('status=not-affected is allowed only when every covered change is whitelist documentation')
  }
  return problems
}

function validateSpecChanges(entry, covered) {
  if (!Array.isArray(entry.specChanges)) return ['specChanges must be an array (use [] when no specification changed)']
  const problems = []
  for (const [index, item] of entry.specChanges.entries()) {
    if (!isPlainObject(item)) {
      problems.push(`specChanges[${index}] must be an object with change, reason and impact`)
      continue
    }
    for (const field of ['change', 'reason', 'impact']) {
      if (!isConcreteStandardsReason(item[field])) {
        problems.push(`specChanges[${index}].${field} must be concrete and non-template`)
      }
    }
  }
  if (covered.some((c) => String(c.path) === STANDARDS_DOC_PATH) && entry.specChanges.length === 0) {
    problems.push(`changing ${STANDARDS_DOC_PATH} requires at least one specChanges item`)
  }
  return problems
}

function validateStandardsFiles(entry, covered) {
  const problems = []
  if (!Array.isArray(entry.files)) return ['files must be an array covering every changed file except the review ledger']
  const expected = new Map(covered.map((c) => [String(c.path), c]))
  const seen = new Set()
  for (const file of entry.files) {
    if (!isPlainObject(file) || typeof file.path !== 'string') {
      problems.push('every files item must be an object with a path')
      continue
    }
    const filePath = file.path
    if (!expected.has(filePath)) problems.push(`files contains an unchanged or duplicate path: ${filePath}`)
    if (seen.has(filePath)) problems.push(`files contains a duplicate path: ${filePath}`)
    seen.add(filePath)
    if (file.status !== 'checked' && file.status !== 'not-affected') {
      problems.push(`files[${filePath}].status must be checked or not-affected`)
    }
    if (file.status === 'not-affected' && !isStandardsDocumentation(filePath)) {
      problems.push(`files[${filePath}] uses not-affected for a non-whitelist-documentation change`)
    }
    if (!isConcreteStandardsReason(file.reason)) problems.push(`files[${filePath}] needs a concrete, non-template per-hunk reason`)
  }
  for (const filePath of expected.keys()) {
    if (!seen.has(filePath)) problems.push(`files is missing the changed path: ${filePath}`)
  }
  return problems
}

function validateStandardsDomains(entry) {
  const problems = []
  if (!isPlainObject(entry.domains)) return ['domains must be an object containing all seven standards domains']
  for (const key of Object.keys(entry.domains)) {
    if (!STANDARDS_DOMAINS.includes(key)) problems.push(`unknown standards domain: ${key}`)
  }
  for (const domain of STANDARDS_DOMAINS) {
    const check = entry.domains[domain]
    if (!isPlainObject(check)) {
      problems.push(`domains.${domain} must be an object`)
      continue
    }
    if (check.status !== 'checked' && check.status !== 'not-affected') {
      problems.push(`domains.${domain}.status must be checked or not-affected`)
    }
    if (!isConcreteStandardsReason(check.reason)) problems.push(`domains.${domain} needs a concrete applicability reason, not a template or generic phrase`)
  }
  if (entry.status === 'reviewed' && !STANDARDS_DOMAINS.some((domain) => entry.domains[domain]?.status === 'checked')) {
    problems.push('status=reviewed requires at least one domain with status=checked')
  }
  return problems
}

export function validateStandardsEntry(entry, changes = [], ruleVersion = STANDARDS_V2_RULE_VERSION) {
  const covered = standardsCoveredChanges(changes, ruleVersion)
  return [
    ...validateStandardsBase(entry, covered),
    ...validateSpecChanges(entry, covered),
    ...validateStandardsFiles(entry, covered),
    ...validateStandardsDomains(entry),
  ]
}

function parseStandardsGateInput(result, text, source, kind) {
  try {
    return parseStandardsReview(text).reviews
  } catch (e) {
    if (!(e instanceof GateInputError)) throw e
    result.exitCode = 2
    result.kind = kind
    result.problems.push(`${source}: ${e.message}`)
    return null
  }
}

function parseArchiveFile(text, expectedPath) {
  let data
  try {
    data = JSON.parse(text)
  } catch (e) {
    throw new GateInputError(`archive ${expectedPath} is not valid JSON (${e.message})`)
  }
  if (!isPlainObject(data)) {
    throw new GateInputError(`archive ${expectedPath} must be a JSON object`)
  }
  if (data.version !== STANDARDS_REVIEW_VERSION) {
    throw new GateInputError(`archive ${expectedPath} version must be ${STANDARDS_REVIEW_VERSION}`)
  }
  if (typeof data.date !== 'string' || !/^\d{4}-\d{2}-\d{2}$/.test(data.date) || dateOfReviewedAt(data.date) !== data.date) {
    throw new GateInputError(`archive ${expectedPath} must have a valid date`)
  }
  const expectedDate = expectedPath.slice(expectedPath.lastIndexOf('/') + 1, -'.json'.length)
  if (data.date !== expectedDate) {
    throw new GateInputError(`archive ${expectedPath} date ${data.date} does not match its file name`)
  }
  if (!Array.isArray(data.reviews) || data.reviews.some((entry) => !isPlainObject(entry))) {
    throw new GateInputError(`archive ${expectedPath} reviews must be an array of objects`)
  }
  for (const review of data.reviews) {
    if (dateOfReviewedAt(review.reviewedAt) !== data.date) {
      throw new GateInputError(`archive ${expectedPath} contains a review whose reviewedAt date is not ${data.date}`)
    }
  }
  return { date: data.date, reviews: data.reviews }
}

function archiveReviewsFrom(index, texts, source, result) {
  const out = []
  for (const entry of index) {
    const text = texts instanceof Map ? texts.get(entry.path) : texts[entry.path]
    if (typeof text !== 'string') {
      result.exitCode = 2
      result.kind = 'archive-missing'
      result.problems.push(`${source}: archive file is missing: ${entry.path}`)
      return null
    }
    try {
      out.push(...parseArchiveFile(text, entry.path).reviews)
    } catch (e) {
      if (!(e instanceof GateInputError)) throw e
      result.exitCode = 2
      result.kind = 'bad-archive-json'
      result.problems.push(e.message)
      return null
    }
  }
  return out
}

function validateLogicalAppend(result, current, parent) {
  if (!parent || parent.length === 0) {
    if (current.length === 0) {
      result.exitCode = 1
      result.kind = 'no-confirmation'
      result.problems.push('the logical history is empty; a confirmation is required')
      return false
    }
    return true
  }
  if (current.length <= parent.length) {
    result.problems.push('the current logical history must strictly append at least one record after the parent logical history')
  } else {
    for (let i = 0; i < parent.length; i += 1) {
      if (stableEntry(current[i]) !== stableEntry(parent[i])) {
        result.problems.push(`parent logical history was edited or reordered at reviews[${i}]; append-only is required`)
        break
      }
    }
  }
  if (result.problems.length === 0) return true
  result.exitCode = 1
  result.kind = 'logical-history-not-append'
  return false
}

function validateArchiveIndex(result, index, texts, files, source) {
  if (!Array.isArray(index)) {
    result.exitCode = 1
    result.kind = 'archive-index-invalid'
    result.problems.push(`${source}: archiveIndex must be an array`)
    return false
  }
  const seenPaths = new Set()
  let previousDate = ''
  for (const entry of index) {
    if (!isPlainObject(entry)) {
      result.exitCode = 1
      result.kind = 'archive-index-invalid'
      result.problems.push(`${source}: every archiveIndex entry must be an object`)
      return false
    }
    const { date, path: archivePath, count } = entry
    if (typeof date !== 'string' || !/^\d{4}-\d{2}-\d{2}$/.test(date) || dateOfReviewedAt(date) !== date) {
      result.exitCode = 1
      result.kind = 'archive-index-invalid'
      result.problems.push(`${source}: archiveIndex date must match YYYY-MM-DD`)
      return false
    }
    if (typeof archivePath !== 'string' || !STANDARDS_ARCHIVE_PATH_RE.test(archivePath)) {
      result.exitCode = 1
      result.kind = 'archive-index-invalid'
      result.problems.push(`${source}: archiveIndex path must be a daily archive path: ${String(archivePath)}`)
      return false
    }
    const fileDate = archivePath.slice(archivePath.lastIndexOf('/') + 1, -'.json'.length)
    if (fileDate !== date) {
      result.exitCode = 1
      result.kind = 'archive-index-invalid'
      result.problems.push(`${source}: archiveIndex date ${date} does not match path ${archivePath}`)
      return false
    }
    if (date <= previousDate || seenPaths.has(archivePath)) {
      result.exitCode = 1
      result.kind = 'archive-index-invalid'
      result.problems.push(`${source}: archiveIndex must be ordered and unique at ${date}`)
      return false
    }
    if (!Number.isInteger(count) || count < 1) {
      result.exitCode = 1
      result.kind = 'archive-index-invalid'
      result.problems.push(`${source}: archiveIndex count must be a positive integer at ${date}`)
      return false
    }
    const text = texts instanceof Map ? texts.get(archivePath) : texts[archivePath]
    if (typeof text !== 'string') {
      result.exitCode = 2
      result.kind = 'archive-missing'
      result.problems.push(`${source}: archive file is missing: ${archivePath}`)
      return false
    }
    try {
      const parsed = parseArchiveFile(text, archivePath)
      if (parsed.reviews.length !== count) {
        result.exitCode = 1
        result.kind = 'archive-index-invalid'
        result.problems.push(`${source}: archiveIndex count ${count} does not match ${archivePath} reviews ${parsed.reviews.length}`)
        return false
      }
    } catch (e) {
      if (!(e instanceof GateInputError)) throw e
      result.exitCode = 2
      result.kind = 'bad-archive-json'
      result.problems.push(e.message)
      return false
    }
    seenPaths.add(archivePath)
    previousDate = date
  }
  if (Array.isArray(files)) {
    const actual = new Set(files.map((filePath) => String(filePath)))
    if (actual.size !== seenPaths.size || [...actual].some((filePath) => !seenPaths.has(filePath))) {
      result.exitCode = 1
      result.kind = 'archive-index-invalid'
      result.problems.push(`${source}: archive directory files and archiveIndex do not match`)
      return false
    }
  }
  return true
}

function dateOfReviewedAt(value) {
  if (typeof value !== 'string') return null
  const datePart = value.slice(0, 10)
  if (!/^\d{4}-\d{2}-\d{2}$/.test(datePart)) return null
  const [year, month, day] = datePart.split('-').map(Number)
  const date = new Date(Date.UTC(year, month - 1, day))
  if (Number.isNaN(date.getTime())) return null
  if (date.getUTCFullYear() !== year || date.getUTCMonth() !== month - 1 || date.getUTCDate() !== day) return null
  return datePart
}

function validateCurrentDateBoundary(result, currentReviews, lastArchiveDate) {
  const dates = new Set()
  for (const entry of currentReviews) {
    const date = isPlainObject(entry) ? dateOfReviewedAt(entry.reviewedAt) : null
    if (date === null) {
      result.exitCode = 1
      result.kind = 'current-date-invalid'
      result.problems.push('every current ledger record must have a valid reviewedAt date')
      return false
    }
    if (lastArchiveDate !== '' && date <= lastArchiveDate) {
      result.exitCode = 1
      result.kind = 'archive-required'
      result.problems.push(`record ${date} belongs to an archived date (${lastArchiveDate}); archive it before adding newer records`)
      return false
    }
    dates.add(date)
  }
  if (dates.size > 1) {
    result.exitCode = 1
    result.kind = 'archive-required'
    result.problems.push(`current ledger spans ${dates.size} dates; archive completed dates first`)
    return false
  }
  return true
}

function validateArchiveImmutability(result, currentIndex, parentIndex, currentTexts, parentTexts) {
  for (let i = 0; i < parentIndex.length; i += 1) {
    const parentEntry = parentIndex[i]
    const currentEntry = currentIndex[i]
    if (
      !isPlainObject(parentEntry) ||
      !isPlainObject(currentEntry) ||
      currentEntry.date !== parentEntry.date ||
      currentEntry.path !== parentEntry.path ||
      currentEntry.count !== parentEntry.count
    ) {
      result.exitCode = 1
      result.kind = 'archive-rewritten'
      result.problems.push(`parent archive index entry ${i} was removed, reordered or rewritten`)
      return false
    }
    const parentText = parentTexts instanceof Map ? parentTexts.get(parentEntry.path) : parentTexts[parentEntry.path]
    const currentText = currentTexts instanceof Map ? currentTexts.get(currentEntry.path) : currentTexts[currentEntry.path]
    if (typeof parentText !== 'string' || typeof currentText !== 'string' || parentText !== currentText) {
      result.exitCode = 1
      result.kind = 'archive-rewritten'
      result.problems.push(`archived date ${parentEntry.date} was rewritten; historical archive files are immutable`)
      return false
    }
  }
  return true
}

function validateUniqueFingerprints(result, logical) {
  const seen = new Set()
  for (const entry of logical) {
    if (!isPlainObject(entry)) continue
    const fingerprint = entry.fingerprint
    if (typeof fingerprint !== 'string') continue
    if (seen.has(fingerprint)) {
      result.exitCode = 1
      result.kind = 'duplicate-fingerprint'
      result.problems.push(`duplicate fingerprint in logical history: ${fingerprint}`)
      return false
    }
    seen.add(fingerprint)
  }
  return true
}

function freshStandardsEntries(result, reviewText, parentReviewText, archiveTexts = new Map(), parentArchiveTexts = new Map(), archiveFiles = [], parentArchiveFiles = []) {
  if (result.ruleVersion === STANDARDS_RULE_VERSION) {
    let currentLedger
    let parentLedger
    try {
      currentLedger = parseStandardsReview(reviewText)
    } catch (e) {
      if (!(e instanceof GateInputError)) throw e
      result.exitCode = 2
      result.kind = 'bad-json'
      result.problems.push(e.message)
      return []
    }
    if (parentReviewText !== null) {
      try {
        parentLedger = parseStandardsReview(parentReviewText)
      } catch (e) {
        if (!(e instanceof GateInputError)) throw e
        result.exitCode = 2
        result.kind = 'bad-parent-json'
        result.problems.push(e.message)
        return []
      }
    } else {
      parentLedger = null
    }
    if (!validateArchiveIndex(result, currentLedger.archiveIndex, archiveTexts, archiveFiles, 'current archive')) {
      return []
    }
    if (parentLedger && !validateArchiveIndex(
      result,
      parentLedger.archiveIndex,
      parentArchiveTexts,
      parentArchiveFiles,
      'parent archive',
    )) {
      return []
    }
    const lastArchiveDate = currentLedger.archiveIndex.length === 0
      ? ''
      : currentLedger.archiveIndex[currentLedger.archiveIndex.length - 1].date
    if (!validateCurrentDateBoundary(result, currentLedger.reviews, lastArchiveDate)) {
      return []
    }
    const currentArchived = archiveReviewsFrom(currentLedger.archiveIndex, archiveTexts, 'current archive', result)
    if (!currentArchived) return []
    const parentArchived = parentLedger
      ? archiveReviewsFrom(parentLedger.archiveIndex, parentArchiveTexts, 'parent archive', result)
      : []
    if (!parentArchived) return []
    if (parentLedger && !validateArchiveImmutability(
      result,
      currentLedger.archiveIndex,
      parentLedger.archiveIndex,
      archiveTexts,
      parentArchiveTexts,
    )) {
      return []
    }
    const currentLogical = [...currentArchived, ...currentLedger.reviews]
    const parentLogical = parentLedger ? [...parentArchived, ...parentLedger.reviews] : []
    if (!validateUniqueFingerprints(result, parentLogical)) return []
    if (!validateUniqueFingerprints(result, currentArchived)) return []
    if (!validateLogicalAppend(result, currentLogical, parentLogical)) return []
    if (!validateUniqueFingerprints(result, currentLogical.slice(parentLogical.length))) return []
    const parentFingerprints = new Set(parentLogical.filter(isPlainObject).map((entry) => entry.fingerprint))
    const matching = currentLogical.filter((entry) => isPlainObject(entry) && entry.fingerprint === result.fingerprint)
    if (matching.length === 0) {
      result.exitCode = 1
      result.kind = 'no-confirmation'
      result.problems.push('no standards review record matches the current fingerprint')
      return []
    }
    const currentReviewKeys = new Set(currentLedger.reviews.map(stableEntry))
    const fresh = currentLogical.slice(parentLogical.length).filter((entry) =>
      isPlainObject(entry) &&
      currentReviewKeys.has(stableEntry(entry)) &&
      entry.fingerprint === result.fingerprint &&
      !parentFingerprints.has(entry.fingerprint))
    if (fresh.length === 0) {
      result.exitCode = 1
      if (parentFingerprints.has(result.fingerprint)) {
        result.kind = 'reused-confirmation'
        result.problems.push('the current fingerprint already exists in the parent logical history; changing other fields does not make it reusable')
      } else {
        result.kind = 'confirmation-not-in-current'
        result.problems.push('the matching confirmation must be added to the current ledger reviews, not only to a new archive')
      }
      return []
    }
    const freshKeys = new Set(fresh.map(stableEntry))
    const seenFingerprints = new Set(
      [...parentLogical, ...currentArchived]
        .filter(isPlainObject)
        .map((entry) => entry.fingerprint)
        .filter((fingerprint) => typeof fingerprint === 'string'),
    )
    for (const entry of currentLogical.slice(parentLogical.length)) {
      if (!isPlainObject(entry) || typeof entry.fingerprint !== 'string') continue
      if (freshKeys.has(stableEntry(entry))) {
        if (seenFingerprints.has(entry.fingerprint)) {
          result.exitCode = 1
          result.kind = 'duplicate-fingerprint'
          result.problems.push(`duplicate fingerprint in logical history: ${entry.fingerprint}`)
          return []
        }
        seenFingerprints.add(entry.fingerprint)
        continue
      }
      if (seenFingerprints.has(entry.fingerprint)) {
        result.exitCode = 1
        result.kind = 'duplicate-fingerprint'
        result.problems.push(`duplicate fingerprint in logical history: ${entry.fingerprint}`)
        return []
      }
      seenFingerprints.add(entry.fingerprint)
    }
    return fresh
  }
  const current = parseStandardsGateInput(result, reviewText, 'current ledger', 'bad-json')
  if (!current) return []
  const parent = parentReviewText === null
    ? null
    : parseStandardsGateInput(result, parentReviewText, 'parent ledger', 'bad-parent-json')
  if (result.exitCode !== 0 || !validateLogicalAppend(result, current, parent)) return []
  const parentEntries = parent || []
  const parentFingerprints = new Set(parentEntries.filter(isPlainObject).map((entry) => entry.fingerprint))
  const matching = current.filter((entry) => isPlainObject(entry) && entry.fingerprint === result.fingerprint)
  if (matching.length === 0) {
    result.exitCode = 1
    result.kind = 'no-confirmation'
    result.problems.push('no standards review record matches the current fingerprint')
    return []
  }
  const fresh = current.slice(parentEntries.length).filter((entry) =>
    isPlainObject(entry) && entry.fingerprint === result.fingerprint && !parentFingerprints.has(entry.fingerprint))
  if (fresh.length === 0) {
    result.exitCode = 1
    result.kind = 'reused-confirmation'
    result.problems.push('the current fingerprint already exists in the parent ledger; changing other fields does not make it reusable')
  }
  return fresh
}

export function evaluateStandards({
  changes = [],
  reviewText = '',
  parentReviewText = null,
  ruleVersion = STANDARDS_V2_RULE_VERSION,
  archiveTexts = new Map(),
  parentArchiveTexts = new Map(),
  archiveFiles = [],
  parentArchiveFiles = [],
} = {}) {
  const covered = standardsCoveredChanges(changes, ruleVersion)
  const excluded = isV3OrV4(ruleVersion)
    ? changes.filter((c) => String(c.path) !== STANDARDS_REVIEW_PATH && isStandardsTestPath(c.path))
    : []
  const ledgerChanged = changes.some((c) => String(c.path) === STANDARDS_REVIEW_PATH)
  const result = {
    exitCode: 0,
    kind: changes.length === 0 ? 'no-changes' : 'no-covered',
    fingerprint: computeStandardsFingerprint(changes, ruleVersion),
    ruleVersion,
    changes,
    covered,
    excluded,
    reviewStaged: false,
    problems: [],
    entry: null,
  }
  if (changes.length === 0) {
    return result
  }
  if (isV3OrV4(ruleVersion) && covered.length === 0 && !ledgerChanged) {
    return result
  }
  result.reviewStaged = changes.some((c) => String(c.path) === STANDARDS_REVIEW_PATH && (c.status || 'M') !== 'D')
  if (!result.reviewStaged) {
    result.exitCode = 1
    result.kind = 'review-not-staged'
    result.problems.push(`${STANDARDS_REVIEW_PATH} must be updated in the same commit`)
    return result
  }
  const fresh = freshStandardsEntries(result, reviewText, parentReviewText, archiveTexts, parentArchiveTexts, archiveFiles, parentArchiveFiles)
  if (result.exitCode !== 0) {
    return result
  }
  for (const entry of fresh) {
    const problems = validateStandardsEntry(entry, changes, ruleVersion)
    if (problems.length === 0) {
      result.kind = 'ok'
      result.entry = entry
      return result
    }
    result.problems.push(...problems)
  }
  result.exitCode = 1
  result.kind = 'invalid-confirmation'
  return result
}

function ledgerHasArchiveIndex(text) {
  if (typeof text !== 'string' || text.trim() === '') return false
  try {
    const data = JSON.parse(text)
    return isPlainObject(data) && Array.isArray(data.archiveIndex)
  } catch {
    return false
  }
}

export function evaluateStandardsWithFallback(input = {}) {
  const hasArchiveIndex =
    ledgerHasArchiveIndex(input.reviewText) ||
    (input.parentReviewText !== null && ledgerHasArchiveIndex(input.parentReviewText))
  if (hasArchiveIndex) {
    return evaluateStandards({ ...input, ruleVersion: STANDARDS_RULE_VERSION })
  }
  const v3 = evaluateStandards({ ...input, ruleVersion: STANDARDS_V3_RULE_VERSION })
  if (v3.kind !== 'no-confirmation') return v3
  return evaluateStandards({ ...input, ruleVersion: STANDARDS_V2_RULE_VERSION })
}

// ── git 读取（CLI 用；测试直接调纯函数，不依赖仓库） ────────────────────────

function git(args, cwd, options = {}) {
  return execFileSync('git', args, {
    cwd,
    encoding: 'utf8',
    maxBuffer: 64 * 1024 * 1024,
    stdio: ['ignore', 'pipe', 'pipe'],
    ...options,
  })
}

function parseNameStatus(raw, mapPath = normalizePath) {
  const fields = raw.split('\0')
  const changes = []
  let i = 0
  while (i < fields.length) {
    const status = fields[i]
    if (!status) {
      i += 1
      continue
    }
    const letter = status.charAt(0)
    if (letter === 'R' || letter === 'C') {
      changes.push({ status: letter, path: mapPath(fields[i + 2]), fromPath: mapPath(fields[i + 1]) })
      i += 3
    } else {
      changes.push({ status: letter, path: mapPath(fields[i + 1]) })
      i += 2
    }
  }
  return changes
}

function attachBlobs(changes, blobByPath) {
  for (const change of changes) change.blob = blobByPath.get(change.path) || ZERO_SHA
  return changes
}

function treeEntries(raw, mapPath, indexFormat) {
  const entries = new Map()
  for (const record of raw.split('\0')) {
    if (!record || record.indexOf('\t') < 0) continue
    const tab = record.indexOf('\t')
    const fields = record.slice(0, tab).split(' ')
    const stage = indexFormat ? fields[2] : '0'
    const sha = indexFormat ? fields[1] : fields[2]
    if (sha && stage === '0') entries.set(mapPath(record.slice(tab + 1)), { mode: fields[0], sha })
  }
  return entries
}

function stagedEntries(repo, mapPath) {
  return treeEntries(git(['ls-files', '-s', '-z'], repo), mapPath, true)
}

function commitEntries(repo, commit, mapPath) {
  return treeEntries(git(['ls-tree', '-r', '-z', commit], repo), mapPath, false)
}

function stagedBlobs(repo) {
  const blobs = new Map()
  for (const [filePath, entry] of stagedEntries(repo, normalizePath)) blobs.set(filePath, entry.sha)
  return blobs
}

function attachMetadata(changes, entries) {
  for (const change of changes) {
    const entry = entries.get(change.path)
    change.blob = entry?.sha || ZERO_SHA
    change.mode = entry?.mode || ZERO_MODE
    change.fromPath ||= ''
  }
  return changes
}

export function readStagedChanges(repo) {
  const raw = git(['diff', '--cached', '--name-status', '-z', '--diff-filter=ACDMRTU', '--no-color', '--no-ext-diff'], repo)
  return attachBlobs(parseNameStatus(raw), stagedBlobs(repo))
}

export function readStandardsStagedChanges(repo) {
  const raw = git(['diff', '--cached', '--name-status', '-z', '--no-renames', '--diff-filter=ACDMRTU', '--no-color', '--no-ext-diff'], repo)
  return attachMetadata(parseNameStatus(raw, String), stagedEntries(repo, String))
}

function readCommitChanges(repo, commit, parent) {
  const common = ['--name-status', '-z', '--no-renames', '--diff-filter=ACDMRTU', '--no-color', '--no-ext-diff']
  const args = parent
    ? ['diff', ...common, parent, commit]
    : ['diff-tree', '--root', '--no-commit-id', '-r', ...common, commit]
  return attachMetadata(parseNameStatus(git(args, repo), String), commitEntries(repo, commit, String))
}

function showFromCommit(repo, commit, relPath) {
  if (!commit) return null
  const listing = git(['ls-tree', '-z', commit, '--', relPath], repo)
  return listing ? git(['show', `${commit}:${relPath}`], repo) : null
}

function isUnbornHead(repo) {
  const branch = git(['symbolic-ref', '-q', 'HEAD'], repo).trim()
  const existing = git(['for-each-ref', '--format=%(refname)', branch], repo).trim()
  return existing === ''
}

function readStagedParentReview(repo) {
  try {
    git(['rev-parse', '--verify', 'HEAD^{commit}'], repo)
  } catch (e) {
    if (isUnbornHead(repo)) return null
    throw e
  }
  return showFromCommit(repo, 'HEAD', STANDARDS_REVIEW_PATH)
}

function readCommitReview(repo, commit) {
  const parents = git(['rev-list', '--parents', '-n', '1', commit], repo).trim().split(' ').slice(1)
  const parent = parents[0] || ''
  const archiveFiles = listCommitArchiveFiles(repo, commit)
  const parentArchiveFiles = listCommitArchiveFiles(repo, parent)
  return {
    parents,
    changes: readCommitChanges(repo, commit, parent),
    reviewText: showFromCommit(repo, commit, STANDARDS_REVIEW_PATH),
    parentReviewText: showFromCommit(repo, parent, STANDARDS_REVIEW_PATH),
    archiveFiles,
    archiveTexts: readArchiveTextsFromCommit(repo, commit, archiveFiles),
    parentArchiveFiles,
    parentArchiveTexts: readArchiveTextsFromCommit(repo, parent, parentArchiveFiles),
  }
}

function assertValidRevision(repo, revision, label) {
  if (!revision || /^0{40}$/.test(revision)) throw new GateInputError(`${label} must be a non-zero commit revision`)
  return git(['rev-parse', '--verify', `${revision}^{commit}`], repo).trim()
}

function readRangeCommits(repo, base, head) {
  if (!base) return [assertValidRevision(repo, head, 'head')]
  const baseCommit = assertValidRevision(repo, base, 'base')
  const headCommit = assertValidRevision(repo, head, 'head')
  if (baseCommit === headCommit) return []
  try {
    git(['merge-base', '--is-ancestor', baseCommit, headCommit], repo)
  } catch {
    throw new GateInputError(`base ${baseCommit} is not an ancestor of head ${headCommit}`)
  }
  const commits = git(['rev-list', '--reverse', `${baseCommit}..${headCommit}`], repo).trim().split('\n').filter(Boolean)
  if (commits.length === 0) throw new GateInputError(`empty commit range ${baseCommit}..${headCommit}; only equal commits may be empty`)
  return commits
}

function automaticMergeTree(repo, parents) {
  let raw
  let conflicted = false
  try {
    raw = git(['merge-tree', '--write-tree', parents[0], parents[1]], repo)
  } catch (e) {
    if (e.status !== 1) throw e
    conflicted = true
    raw = String(e.stdout || '')
  }
  const tree = raw.trim().split('\n')[0]
  if (!/^(?:[0-9a-f]{40}|[0-9a-f]{64})$/.test(tree)) {
    throw new GateInputError('git merge-tree did not produce a valid expected tree; failing closed')
  }
  return { tree, conflicted }
}

function isCleanMerge(repo, commit, parents) {
  if (parents.length < 2) return false
  if (parents.length > 2) throw new GateInputError(`octopus merge ${commit} is not supported; failing closed`)
  const tree = git(['rev-parse', `${commit}^{tree}`], repo).trim()
  if (parents.some((parent) => git(['rev-parse', `${parent}^{tree}`], repo).trim() === tree)) return true
  const expected = automaticMergeTree(repo, parents)
  return !expected.conflicted && tree === expected.tree
}

function showFromIndex(repo, relPath) {
  return git(['show', `:${relPath}`], repo)
}

function showFromHead(repo, relPath) {
  try {
    return git(['show', `HEAD:${relPath}`], repo)
  } catch {
    return ''
  }
}

function listIndexArchiveFiles(repo) {
  return git(['ls-files', '-z', '--', STANDARDS_ARCHIVE_DIR], repo)
    .split('\0')
    .filter(Boolean)
}

function listCommitArchiveFiles(repo, commit) {
  if (!commit) return []
  return git(['ls-tree', '-r', '--name-only', '-z', commit, '--', STANDARDS_ARCHIVE_DIR], repo)
    .split('\0')
    .filter(Boolean)
}

function readArchiveTextsFromIndex(repo, files) {
  const texts = new Map()
  for (const filePath of files) {
    if (!STANDARDS_ARCHIVE_PATH_RE.test(filePath)) continue
    texts.set(filePath, showFromIndex(repo, filePath))
  }
  return texts
}

function readArchiveTextsFromCommit(repo, commit, files) {
  const texts = new Map()
  if (!commit) return texts
  for (const filePath of files) {
    if (!STANDARDS_ARCHIVE_PATH_RE.test(filePath)) continue
    const text = showFromCommit(repo, commit, filePath)
    if (typeof text === 'string') texts.set(filePath, text)
  }
  return texts
}

// ── 输出 ────────────────────────────────────────────────────────────────────

function sorted(files) {
  return [...files].sort((a, b) => a.path.localeCompare(b.path))
}

function confirmationTemplate(fingerprint) {
  return {
    fingerprint,
    status: 'synced',
    reason: '<describe what this commit changes and whether D6 needs an update, and why>',
    reviewedAt: new Date().toISOString().slice(0, 10),
    reviewer: '<name or employee id>',
  }
}

export function describe(result) {
  const lines = [`D6 sync review gate (check-d6-sync, rule version ${RULE_VERSION})`, '']

  if (result.block.length === 0) {
    if (result.warn.length > 0) {
      lines.push(`WARN ${result.warn.length} staged file(s) are test/simulation infrastructure or shared i18n surface; warn only, not blocking:`)
      for (const file of sorted(result.warn)) lines.push(`    ${file.status} ${file.path}   <- ${file.label}`)
      lines.push('')
    }
    lines.push('OK no AI-conversation core file (block surface) is staged; no D6 review confirmation needed')
    return lines
  }

  lines.push(`Staged block files (${result.block.length}; each needs a valid confirmation added in this commit):`)
  for (const file of sorted(result.block)) lines.push(`    ${file.status} ${file.path}   <- ${file.label}`)

  if (result.warn.length > 0) {
    lines.push('')
    lines.push(`WARN ${result.warn.length} more staged file(s) are test/simulation infrastructure or shared i18n surface; warn only, not blocking:`)
    for (const file of sorted(result.warn)) lines.push(`    ${file.status} ${file.path}   <- ${file.label}`)
  }

  lines.push('')
  lines.push(`fingerprint: ${result.fingerprint}`)
  lines.push('      = rule version + "status blob path" of the staged block files (d6-review.json itself is excluded)')
  lines.push('')

  if (result.kind === 'ok') {
    lines.push(`OK new confirmation is valid: status=${result.entry.status}`)
    lines.push(`    reason: ${String(result.entry.reason).trim()}`)
    lines.push(`OK D6 review passed (${REVIEW_PATH} + ${result.block.length} block file(s) in the same commit)`)
    lines.push('')
    lines.push('Note: this gate only proves that a confirmation was recorded for this change, not that the D6 content matches the code.')
    return lines
  }

  if (result.kind === 'bad-json') {
    lines.push('FAIL docs/delivery/d6-review.json is structurally unusable (treated as an environment/input error, rc=2):')
    for (const problem of result.problems) lines.push(`    - ${problem}`)
    lines.push('')
    lines.push('A broken JSON file is never treated as "no confirmation": fix it into valid JSON (version: 1, reviews array) and commit again.')
    return lines
  }

  const headlines = {
    'review-not-staged': `FAIL ${REVIEW_PATH} was not updated in this commit: block changes need a confirmation added in the same commit`,
    'no-confirmation': 'FAIL no confirmation record matches the current fingerprint',
    'reused-confirmation': 'FAIL the matching confirmation was not added in this commit',
    'invalid-confirmation': 'FAIL the confirmation record does not meet the requirements',
  }
  lines.push(headlines[result.kind] || 'FAIL D6 sync review did not pass')
  for (const problem of result.problems) lines.push(`    - ${problem}`)

  if (result.kind === 'invalid-confirmation' && result.entry) {
    lines.push('')
    lines.push(`current record: ${JSON.stringify(result.entry)}`)
  }

  lines.push('')
  lines.push(`How to fix: ADD the record below to the reviews array of ${REVIEW_PATH} and stage that file too:`)
  lines.push('')
  for (const line of JSON.stringify(confirmationTemplate(result.fingerprint), null, 2).split('\n')) {
    lines.push(`  ${line}`)
  }
  lines.push('')
  lines.push('  status, pick one:')
  lines.push(`    synced       = this commit also updates ${D6_DOC_PATH} (the gate checks it is staged)`)
  lines.push('    not-affected = this change does not touch the migration surface described by D6; explain why in reason (not n/a or a placeholder)')
  lines.push('')
  lines.push('  Changing the fingerprint invalidates it: later edits to these files (or adding/removing block files) need a new confirmation.')
  lines.push('  This gate does not judge whether reason is true, nor whether the D6 content is correct; CI / human review remain necessary.')
  return lines
}

function standardsConfirmationTemplate(result) {
  const ruleVersion = result.ruleVersion || STANDARDS_V2_RULE_VERSION
  const covered = result.covered || standardsCoveredChanges(result.changes, ruleVersion)
  return {
    fingerprint: result.fingerprint,
    status: 'reviewed',
    reason: '',
    reviewedAt: new Date().toISOString(),
    reviewer: '',
    specChanges: covered.some((c) => c.path === STANDARDS_DOC_PATH) ? [{ change: '', reason: '', impact: '' }] : [],
    files: covered.map((c) => ({
      path: c.path,
      status: 'checked',
      reason: '',
    })),
    domains: Object.fromEntries(STANDARDS_DOMAINS.map((domain) => [domain, {
      status: domain === 'verification-review' ? 'checked' : 'not-affected',
      reason: '',
    }])),
  }
}

export function describeStandards(result) {
  const ruleVersion = result.ruleVersion || STANDARDS_V2_RULE_VERSION
  const lines = [`Development standards review gate (rule version ${ruleVersion})`, '']
  if (result.kind === 'no-changes') {
    lines.push('OK no staged changes; no standards review confirmation needed')
    return lines
  }
  const excluded = result.excluded || []
  if (result.kind === 'no-covered') {
    lines.push('OK no covered changes; test code/documents are excluded and need no standards review confirmation')
    for (const file of sorted(excluded)) {
      lines.push(`    ${file.status || 'M'} ${file.path}   <- test code/document excluded`)
    }
    return lines
  }
  const covered = result.covered || standardsCoveredChanges(result.changes, ruleVersion)
  const coverage = isV3OrV4(ruleVersion)
    ? 'non-test code and non-test documentation only; test code/documents excluded'
    : 'all non-ledger changes included by the legacy v2 files rule'
  lines.push(`Covered changes: ${covered.length} (${coverage})`)
  if (excluded.length > 0) {
    lines.push(`Excluded test code/documents: ${excluded.length} (not in fingerprint or files)`)
    for (const file of sorted(excluded)) {
      lines.push(`    ${file.status || 'M'} ${file.path}`)
    }
  }
  lines.push(`fingerprint: ${result.fingerprint}`)
  lines.push(`      = ${ruleVersion} covered changes except ${STANDARDS_REVIEW_PATH} itself`, '')
  if (result.kind === 'ok') {
    lines.push(`OK new standards review is valid: status=${result.entry.status}, reviewer=${result.entry.reviewer}`)
    lines.push('Note: checked means human review only; it is not a test, real-interface or Redis PASS.')
    return lines
  }
  const headlines = {
    'review-not-staged': `FAIL ${STANDARDS_REVIEW_PATH} was not updated in this commit`,
    'bad-json': `FAIL ${STANDARDS_REVIEW_PATH} is structurally unusable`,
    'bad-parent-json': 'FAIL the parent ledger could not be read or is structurally invalid',
    'logical-history-not-append': 'FAIL the current logical history is not a strict append-only extension of the parent logical history',
    'duplicate-fingerprint': 'FAIL the logical history contains duplicate fingerprints',
    'confirmation-not-in-current': 'FAIL the matching confirmation must be added to the current ledger reviews',
    'archive-index-invalid': 'FAIL the archiveIndex is missing, unordered, orphaned or inconsistent with its files',
    'archive-rewritten': 'FAIL a historical archive was removed, reordered or rewritten',
    'archive-missing': 'FAIL an archiveIndex entry points to a missing archive file',
    'bad-archive-json': 'FAIL an archive file is not structurally usable',
    'archive-required': 'FAIL the current ledger spans multiple dates or contains an archived date; archive it first',
    'current-date-invalid': 'FAIL a current ledger record has an invalid reviewedAt date',
    'no-confirmation': 'FAIL no standards review matches the current fingerprint',
    'reused-confirmation': 'FAIL the current fingerprint already exists in the parent logical history',
    'invalid-confirmation': 'FAIL the standards review record does not meet the requirements',
  }
  lines.push(headlines[result.kind] || 'FAIL standards review did not pass')
  for (const problem of result.problems) {
    lines.push(`    - ${problem}`)
  }
  lines.push('', `How to fix: ADD and complete the record below in ${STANDARDS_REVIEW_PATH}, then stage it:`)
  for (const line of JSON.stringify(standardsConfirmationTemplate(result), null, 2).split('\n')) {
    lines.push(`  ${line}`)
  }
  lines.push('', 'Every covered file and all seven domains need concrete reasons. Any change to the covered staged state needs a new review.')
  return lines
}

function printHelp() {
  console.log(`D6 historical check + development standards gates

usage:
  node scripts/ci/check-d6-sync.mjs [--root <repo root>] [--staged]
  node scripts/ci/check-d6-sync.mjs --standards [--root <repo root>] [--staged]
  node scripts/ci/check-d6-sync.mjs --standards [--root <repo root>] [--base <sha>] --head <sha>
  node scripts/ci/check-d6-sync.mjs --help

D6 default mode (historical manual tool only): staged AI block files need a fresh matching ${REVIEW_PATH} record when this mode is explicitly run.
standards mode: covered non-test code/documents need an appended matching ${STANDARDS_REVIEW_PATH} record.
  Test code/documents are excluded from v3/v4 fingerprints and files; test-only changes need no record.
  Current ledger keeps one date and an archiveIndex; archives are immutable and only append new dates.
  All seven domains and every covered file need reasons. Parent logical history must be a strict prefix;
  a parent fingerprint cannot be reused. Pre-commit accepts v4 only; without archiveIndex CI uses v3 then v2.
  --base/--head validates ancestry and checks every introduced commit; only equal commits allow an empty range.
  CI never downgrades after a v4 match and never tries v4 before v3/v2 when neither side has an archiveIndex.
  A two-parent merge reusing a parent tree or the automatic merge-tree result needs no merge-specific record;
  octopus merges fail closed; all other merges need their own appended record.

standards fingerprint: sha256(v4 + sorted JSON [status,mode,fromPath,path,blob] of covered changes).
The corresponding review ledger and test code/documents are excluded; D6 v1 is unchanged.
exit code: 0 pass / 1 required confirmation missing or invalid / 2 input or environment error.
D6 default mode is not invoked by pre-commit or CI; the standards hook fails closed without Node.
A confirmation proves written review only, not semantic correctness or real test/interface/Redis execution.`)
}

// ── 入口 ────────────────────────────────────────────────────────────────────

function resolveRepoRoot(explicitRoot) {
  if (explicitRoot) return path.resolve(explicitRoot)
  return git(['rev-parse', '--show-toplevel'], process.cwd()).trim()
}

function runD6(repo) {
  const changes = readStagedChanges(repo)
  const reviewStaged = changes.some((c) => c.path === REVIEW_PATH && c.status !== 'D')
  const reviewText = reviewStaged ? showFromIndex(repo, REVIEW_PATH) : ''
  const result = evaluate({ changes, reviewText, headReviewText: showFromHead(repo, REVIEW_PATH) })
  for (const line of describe(result)) console.log(line)
  return result.exitCode
}

function runStandardsStaged(repo) {
  const changes = readStandardsStagedChanges(repo)
  const reviewStaged = changes.some((c) => c.path === STANDARDS_REVIEW_PATH && c.status !== 'D')
  const reviewText = reviewStaged ? showFromIndex(repo, STANDARDS_REVIEW_PATH) : ''
  const parentReviewText = readStagedParentReview(repo)
  const archiveFiles = listIndexArchiveFiles(repo)
  const archiveTexts = readArchiveTextsFromIndex(repo, archiveFiles)
  let parentArchiveFiles = []
  let parentArchiveTexts = new Map()
  let hasHead = false
  try {
    git(['rev-parse', '--verify', 'HEAD^{commit}'], repo)
    hasHead = true
  } catch (e) {
    if (!isUnbornHead(repo)) throw e
  }
  if (hasHead) {
    parentArchiveFiles = listCommitArchiveFiles(repo, 'HEAD')
    parentArchiveTexts = readArchiveTextsFromCommit(repo, 'HEAD', parentArchiveFiles)
  }
  const result = evaluateStandards({
    changes,
    reviewText,
    parentReviewText,
    ruleVersion: STANDARDS_RULE_VERSION,
    archiveTexts,
    parentArchiveTexts,
    archiveFiles,
    parentArchiveFiles,
  })
  for (const line of describeStandards(result)) {
    console.log(line)
  }
  return result.exitCode
}

function runStandardsCommits(repo, base, head) {
  const commits = readRangeCommits(repo, base, head)
  for (const commit of commits) {
    console.log(`\nStandards review for commit ${commit}`)
    const input = readCommitReview(repo, commit)
    if (isCleanMerge(repo, commit, input.parents)) {
      console.log('OK merge tree reuses a parent tree or the automatic merge-tree result; no merge-specific record required, all introduced commits are still checked')
      continue
    }
    const result = evaluateStandardsWithFallback(input)
    for (const line of describeStandards(result)) {
      console.log(line)
    }
    if (result.exitCode !== 0) {
      return result.exitCode
    }
  }
  console.log(`OK standards review passed for ${commits.length} introduced commit(s)`)
  return 0
}

function parseArguments(argv) {
  const options = { root: '', standards: false, base: '', head: '', unknown: [], missingValue: '' }
  for (let i = 0; i < argv.length; i += 1) {
    const arg = argv[i]
    if (arg === '--standards') options.standards = true
    else if (arg === '--staged') continue
    else if (arg === '--root' || arg === '--base' || arg === '--head') {
      const value = argv[i + 1] || ''
      if (!value) options.missingValue = arg
      options[arg.slice(2)] = value
      i += 1
    } else options.unknown.push(arg)
  }
  return options
}

function main(argv) {
  if (argv.includes('--help') || argv.includes('-h')) {
    printHelp()
    return 0
  }
  const options = parseArguments(argv)
  const invalidRange = (!options.standards && (options.base || options.head)) || (options.base && !options.head)
  if (options.unknown.length || options.missingValue || invalidRange) {
    const detail = options.unknown.join(' ') || options.missingValue || '--base/--head require --standards and --head'
    console.error(`[check-d6-sync] FAIL unrecognised or incomplete arguments: ${detail} (see --help)`)
    return 2
  }
  try {
    const repo = resolveRepoRoot(options.root)
    if (!options.standards) return runD6(repo)
    return options.head ? runStandardsCommits(repo, options.base, options.head) : runStandardsStaged(repo)
  } catch (e) {
    console.error(`[check-d6-sync] FAIL check could not complete (treated as an error, rc=2): ${e.message}`)
    console.error('    Ensure the repository, git, index and requested commits are readable; failures are never a pass.')
    return 2
  }
}

const entry = process.argv[1] ? path.resolve(process.argv[1]) : ''
const self = path.resolve(fileURLToPath(import.meta.url))
if (entry && (entry === self || entry.toLowerCase() === self.toLowerCase())) {
  process.exitCode = main(process.argv.slice(2))
}
