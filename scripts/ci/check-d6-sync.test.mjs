#!/usr/bin/env node
/**
 * check-d6-sync 门禁用例（零依赖，node --test 运行）。
 *
 * 逐条覆盖：
 *   ① block 面无确认阻断（d6-review.json 未随批 / reviews 为空）
 *   ② synced 必须同批更新 D6
 *   ③ not-affected 必须有具体非占位理由
 *   ④ 指纹变化（blob 变 / block 集合变）使旧确认失效
 *   ⑤ 上一次提交里的同指纹确认不得复用（必须本次新增）
 *   ⑥ d6-review.json 坏 JSON 返回 rc2
 *   ⑦ 业务文件不进入门禁
 *   ⑧ 测试与模拟设施只告警不阻断
 *   ⑨ doc / infra 不阻断
 *   ⑩ 核心路径分类自检：租户、发号、SSE、前端 store、工具、多语言
 *   ⑪ 删除 block 文件同样要求本次确认
 *   ⑫ standards 日归档：首次迁移、同日追加、跨日归档
 *   ⑬ standards 日归档：改写、复用、重复、索引/路径/count、缺失/孤儿、跨日未清理
 *   ⑭ standards 日归档：确认记录必须在 current reviews、归档记录日期一致、目录无非法文件
 *   ⑮ standards 版本：无索引 v3→v2、v3/v4 共享测试排除、v4 命中禁降级
 *
 * 单条运行（禁止批量）：
 *   node --test --test-name-pattern="<用例名>" scripts/ci/check-d6-sync.test.mjs
 */
import assert from 'node:assert/strict'
import { test } from 'node:test'

import {
  D6_DOC_PATH,
  REVIEW_PATH,
  STANDARDS_DOMAINS,
  STANDARDS_REVIEW_PATH,
  classify,
  computeFingerprint,
  computeStandardsFingerprint,
  evaluate,
  evaluateStandards,
  evaluateStandardsWithFallback,
  isConcreteReason,
} from './check-d6-sync.mjs'

const AI_CONTROLLER = 'backend/src/main/java/com/example/configmgr/ai/web/AiChatController.java'
const AI_STORE = 'frontend/src/stores/ai.ts'
const AI_PANEL = 'frontend/src/components/AiPanel/AiPanel.vue'
const AI_API = 'frontend/src/api/ai.ts'
const ID_GENERATOR = 'backend/src/main/java/com/example/configmgr/common/id/TimestampIdGenerator.java'
const SSE_BUDGET = 'backend/src/main/java/com/example/configmgr/common/sse/SseWriteBudget.java'
const LOCALE_ZH = 'frontend/src/locales/zh-CN.json'
const BUSINESS = 'backend/src/main/java/com/example/configmgr/task/TaskService.java'

function change(filePath, status = 'M', blob = `blob-${filePath}`) {
  return { path: filePath, status, blob }
}

function reviewJson(entries) {
  return JSON.stringify({ version: 1, reviews: entries }, null, 2)
}

function confirmation(blockChanges, patch = {}) {
  return {
    fingerprint: computeFingerprint(blockChanges),
    status: 'synced',
    reason: '同批更新 D6 §6.7 的 SSE 帧契约与工具披露表，代码与正文一致',
    reviewedAt: '2026-10-30',
    reviewer: 'tester',
    ...patch,
  }
}

function stagedWithReview(block, entries, { d6 = true, extra = [] } = {}) {
  const changes = [...block, change(REVIEW_PATH, 'A'), ...extra]
  if (d6) changes.push(change(D6_DOC_PATH))
  return { changes, reviewText: reviewJson(entries) }
}

test('核心 AI 文件未带 d6-review.json 变更时阻断', () => {
  const result = evaluate({ changes: [change(AI_CONTROLLER)] })
  assert.equal(result.exitCode, 1)
  assert.equal(result.kind, 'review-not-staged')
  assert.equal(result.block.length, 1)
  assert.match(result.fingerprint, /^sha256:[0-9a-f]{64}$/)
})

test('核心 AI 文件带空 reviews 时阻断', () => {
  const changes = [change(AI_CONTROLLER), change(REVIEW_PATH, 'A')]
  const result = evaluate({ changes, reviewText: reviewJson([]) })
  assert.equal(result.exitCode, 1)
  assert.equal(result.kind, 'no-confirmation')
  assert.equal(result.problems.length, 1)
})

test('synced 确认且同批含 D6 时通过', () => {
  const block = [change(AI_STORE)]
  const { changes, reviewText } = stagedWithReview(block, [confirmation(block)])
  const result = evaluate({ changes, reviewText })
  assert.equal(result.exitCode, 0)
  assert.equal(result.kind, 'ok')
  assert.equal(result.d6Updated, true)
  assert.equal(result.entry.status, 'synced')
})

test('synced 确认缺少同批 D6 变更时阻断', () => {
  const block = [change(AI_PANEL)]
  const { changes, reviewText } = stagedWithReview(block, [confirmation(block)], { d6: false })
  const result = evaluate({ changes, reviewText })
  assert.equal(result.exitCode, 1)
  assert.equal(result.kind, 'invalid-confirmation')
  assert.ok(result.problems.some((problem) => problem.includes('同批暂存')), result.problems.join(' / '))
})

test('not-affected 必须给出具体非占位理由', () => {
  const block = [change(ID_GENERATOR)]
  for (const reason of ['', '   ', 'n/a', '无', '待补']) {
    const { changes, reviewText } = stagedWithReview(block, [
      confirmation(block, { status: 'not-affected', reason }),
    ])
    const result = evaluate({ changes, reviewText })
    assert.equal(result.exitCode, 1, `reason=${JSON.stringify(reason)} 应阻断`)
    assert.equal(result.kind, 'invalid-confirmation')
  }

  assert.equal(isConcreteReason('n/a'), false)
  assert.equal(isConcreteReason('仅调整撞号分支日志级别，撞号语义与 D6 §6.3 描述一致'), true)

  // not-affected 不要求同批改 D6
  const entry = confirmation(block, {
    status: 'not-affected',
    reason: '仅调整撞号分支日志级别，撞号语义与 D6 §6.3 描述一致',
  })
  const result = evaluate({
    changes: [block[0], change(REVIEW_PATH, 'A')],
    reviewText: reviewJson([entry]),
  })
  assert.equal(result.exitCode, 0)
  assert.equal(result.kind, 'ok')
})

test('指纹变化使旧确认失效', () => {
  const block = [change(SSE_BUDGET, 'M', 'blob-before')]
  const entries = [confirmation(block)]
  const before = stagedWithReview(block, entries)
  const beforeResult = evaluate({ changes: before.changes, reviewText: before.reviewText })
  assert.equal(beforeResult.exitCode, 0)

  // 同一文件内容再改：blob 变 ⇒ 指纹变
  const edited = [change(SSE_BUDGET, 'M', 'blob-after')]
  const afterEdit = stagedWithReview(edited, entries)
  const editedResult = evaluate({ changes: afterEdit.changes, reviewText: afterEdit.reviewText })
  assert.equal(editedResult.exitCode, 1)
  assert.equal(editedResult.kind, 'no-confirmation')

  // 新增一个 block 文件：集合变 ⇒ 指纹变
  const plusOne = [block[0], change('frontend/src/api/sse.ts', 'A', 'blob-new')]
  const afterAdd = stagedWithReview(plusOne, entries)
  const addedResult = evaluate({ changes: afterAdd.changes, reviewText: afterAdd.reviewText })
  assert.equal(addedResult.exitCode, 1)
  assert.equal(addedResult.kind, 'no-confirmation')
  assert.notEqual(editedResult.fingerprint, beforeResult.fingerprint)
})

test('上一次提交里的同指纹确认不得复用', () => {
  const block = [change(LOCALE_ZH)]
  const entry = confirmation(block)
  const { changes, reviewText } = stagedWithReview(block, [entry])

  const reused = evaluate({ changes, reviewText, headReviewText: reviewJson([entry]) })
  assert.equal(reused.exitCode, 1)
  assert.equal(reused.kind, 'reused-confirmation')

  // 旧记录之外再新增一条（哪怕指纹相同）⇒ 通过
  const fresh = {
    ...entry,
    reason: '本次补充 AI 面板文案键，D6 §6.8 的键集与语言切换口径已同批核对',
  }
  const ok = evaluate({ changes, reviewText: reviewJson([entry, fresh]), headReviewText: reviewJson([entry]) })
  assert.equal(ok.exitCode, 0)
  assert.equal(ok.kind, 'ok')
})

test('d6-review.json 非法 JSON 返回 rc2', () => {
  const block = [change(AI_API)]
  const changes = [...block, change(REVIEW_PATH, 'A')]
  const brokenTexts = [
    '{ "reviews": [ ',
    '',
    '[]',
    '{"version":2,"reviews":[]}',
    '{"reviews":[]}',
    '{"reviews":{}}',
  ]
  for (const text of brokenTexts) {
    const result = evaluate({ changes, reviewText: text })
    assert.equal(result.exitCode, 2, `text=${JSON.stringify(text)} 应 rc2`)
    assert.equal(result.kind, 'bad-json')
  }
  // version 缺失必须单独断言：不能因为“reviews 为空”而落到 rc1
  const missingVersion = evaluate({ changes, reviewText: '{"reviews":[]}' })
  assert.equal(missingVersion.exitCode, 2)
  assert.ok(missingVersion.problems[0].includes('version'), missingVersion.problems.join(' / '))
})

test('业务文件不进入门禁', () => {
  const changes = [change(BUSINESS), change('frontend/src/views/TaskListView.vue')]
  const result = evaluate({ changes })
  assert.equal(result.exitCode, 0)
  assert.equal(result.kind, 'no-block')
  assert.equal(result.block.length, 0)
  assert.equal(result.other.length, 2)
})

test('测试与模拟设施只告警不阻断', () => {
  const changes = [
    change('backend/src/test/java/com/example/configmgr/ai/web/AiChatControllerTest.java'),
    change('backend/src/test/java/com/example/configmgr/common/id/TimestampIdGeneratorTest.java'),
    change('frontend/e2e/03-hitl.spec.ts'),
    change('frontend/src/utils/ai-identity.test.ts'),
    change('scripts/ci/stub-upstream.mjs'),
    change('scripts/ci/stub-routes.json'),
    change('scripts/verify-e2e.ps1'),
    change('scripts/b23l1-dual-instance.ps1'),
    change('backend/src/main/resources/messages_zh.properties'),
    change('frontend/src/stores/locale.ts'),
  ]
  const result = evaluate({ changes })
  assert.equal(result.exitCode, 0)
  assert.equal(result.kind, 'no-block')
  assert.equal(result.block.length, 0)
  assert.equal(result.warn.length, changes.length)
  for (const file of result.warn) assert.ok(file.label.length > 0, file.path)
})

test('doc 与 infra 变更不阻断', () => {
  const changes = [
    change(D6_DOC_PATH),
    change(REVIEW_PATH),
    change('scripts/README.md'),
    change('scripts/ci/check-d6-sync.mjs'),
    change('.github/workflows/ci.yml'),
    change('frontend/package.json'),
    change('backend/src/main/resources/application.yml'),
  ]
  const result = evaluate({ changes })
  assert.equal(result.exitCode, 0)
  assert.equal(result.kind, 'no-block')
  assert.equal(result.block.length, 0)
  assert.equal(result.doc.length, 3)
  assert.equal(result.infra.length, 4)
})

test('核心路径分类自检覆盖租户发号SSE前端store工具多语言', () => {
  const blockPaths = [
    'backend/src/main/java/com/example/configmgr/ai/tenant/RunIdentityScope.java',
    'backend/src/main/java/com/example/configmgr/ai/tenant/TenantIdentityFilter.java',
    'backend/src/main/java/com/example/configmgr/ai/tool/ToolRegistry.java',
    'backend/src/main/java/com/example/configmgr/ai/session/SessionStore.java',
    'backend/src/main/resources/ai/tools.yaml',
    ID_GENERATOR,
    SSE_BUDGET,
    'frontend/src/components/AiPanel/AiPanel.vue',
    AI_STORE,
    AI_API,
    'frontend/src/api/sse.ts',
    'frontend/src/api/http.ts',
    'frontend/src/utils/ai-identity.ts',
    'frontend/src/utils/frontend-tools.ts',
    'frontend/src/types/sse.ts',
    'frontend/src/locales/zh-CN.json',
    'frontend/src/locales/en-US.json',
  ]
  for (const filePath of blockPaths) {
    const result = classify(filePath)
    assert.equal(result.category, 'block', `${filePath} 应为 block（实际 ${result.category}）`)
    assert.ok(result.label.length > 0, filePath)
  }

  const warnPaths = [
    'backend/src/test/java/com/example/configmgr/ai/tenant/RunIdentityScopeTest.java',
    'frontend/e2e/08-session.spec.ts',
    'frontend/e2e/support/harness.ts',
    'frontend/src/components/AiPanel/AiPanel.test.ts',
    'scripts/ci/stub-upstream.mjs',
    'scripts/chat-panel-smoke.mjs',
  ]
  for (const filePath of warnPaths) {
    assert.equal(classify(filePath).category, 'warn', `${filePath} 应为 warn`)
  }

  const otherPaths = [
    BUSINESS,
    'backend/src/main/java/com/example/configmgr/common/ErrorCodes.java',
    'frontend/src/views/TaskListView.vue',
  ]
  for (const filePath of otherPaths) {
    assert.equal(classify(filePath).category, 'other', `${filePath} 应为 other`)
  }
})

test('删除 block 文件同样要求本次确认', () => {
  const deleted = change('backend/src/main/java/com/example/configmgr/ai/web/OldController.java', 'D', '0'.repeat(40))
  const ok = stagedWithReview([deleted], [confirmation([deleted])])
  assert.equal(evaluate({ changes: ok.changes, reviewText: ok.reviewText }).exitCode, 0)

  const staleEntries = [confirmation([change(deleted.path, 'M', 'blob-old')])]
  const stale = stagedWithReview([deleted], staleEntries)
  const result = evaluate({ changes: stale.changes, reviewText: stale.reviewText })
  assert.equal(result.exitCode, 1)
  assert.equal(result.kind, 'no-confirmation')
})

const V4 = 'development-standards/v4'
const ARCHIVE_DAY = 'docs/delivery/development-standards-review-archive/2026-11-07.json'
const ARCHIVE_NEXT_DAY = 'docs/delivery/development-standards-review-archive/2026-12-11.json'

function standardsReviewJson(reviews, archiveIndex = undefined) {
  return JSON.stringify({
    version: 1,
    ...(archiveIndex === undefined ? {} : { archiveIndex }),
    reviews,
  }, null, 2)
}

function standardsEntry(fingerprint, changes, patch = {}) {
  const covered = changes.filter((item) => item.path !== STANDARDS_REVIEW_PATH)
  return {
    fingerprint,
    status: 'reviewed',
    reason: '逐文件逐 hunk 审查合成用例中的归档逻辑历史、严格前缀与 fingerprint 防复用边界',
    reviewedAt: '2026-12-07T10:00:00+08:00',
    reviewer: 'tester',
    specChanges: [],
    files: covered.map((item) => ({
      path: item.path,
      status: 'checked',
      reason: `逐 hunk 审查 ${item.path} 在归档逻辑历史中的内容、顺序与指纹边界`,
    })),
    domains: Object.fromEntries(STANDARDS_DOMAINS.map((domain) => [domain, {
      status: 'checked',
      reason: `检查 ${domain} 在归档逻辑历史与 fingerprint 防复用中的具体行为`,
    }])),
    ...patch,
  }
}

test('standards without archive index uses v3 then v2', () => {
  const changes = [change(AI_CONTROLLER), change(STANDARDS_REVIEW_PATH, 'M')]
  const entry = standardsEntry(computeStandardsFingerprint(changes, 'development-standards/v3'), changes)
  const result = evaluateStandardsWithFallback({
    changes,
    reviewText: standardsReviewJson([entry]),
    parentReviewText: standardsReviewJson([]),
  })
  assert.equal(result.exitCode, 0, result.problems.join(' / '))
  assert.equal(result.kind, 'ok')
  assert.equal(result.ruleVersion, 'development-standards/v3')
})

test('standards with archive index never downgrades after a v4 hit', () => {
  const archived = {
    fingerprint: `sha256:${'8'.repeat(64)}`,
    reviewedAt: '2026-12-11T09:00:00+08:00',
    reason: 'archived record',
  }
  const changes = [
    change(AI_CONTROLLER),
    change(STANDARDS_REVIEW_PATH, 'M'),
  ]
  const invalidV4 = standardsEntry(computeStandardsFingerprint(changes, V4), changes, {
    reviewedAt: '2026-12-12T10:00:00+08:00',
    reason: '无',
  })
  const validV3 = standardsEntry(computeStandardsFingerprint(changes, 'development-standards/v3'), changes, {
    reviewedAt: '2026-12-12T11:00:00+08:00',
  })
  const result = evaluateStandardsWithFallback({
    changes,
    reviewText: standardsReviewJson([invalidV4, validV3], [{
      date: '2026-12-11',
      path: ARCHIVE_NEXT_DAY,
      count: 1,
    }]),
    parentReviewText: standardsReviewJson([], [{
      date: '2026-12-11',
      path: ARCHIVE_NEXT_DAY,
      count: 1,
    }]),
    archiveTexts: new Map([[ARCHIVE_NEXT_DAY, JSON.stringify({
      version: 1,
      date: '2026-12-11',
      reviews: [archived],
    })]]),
    parentArchiveTexts: new Map([[ARCHIVE_NEXT_DAY, JSON.stringify({
      version: 1,
      date: '2026-12-11',
      reviews: [archived],
    })]]),
    archiveFiles: [ARCHIVE_NEXT_DAY],
    parentArchiveFiles: [ARCHIVE_NEXT_DAY],
  })
  assert.equal(result.exitCode, 1)
  assert.equal(result.kind, 'invalid-confirmation', result.problems.join(' / '))
  assert.equal(result.ruleVersion, V4)
})

test('standards v3 mixed test file falls back without test coverage', () => {
  const production = change(AI_CONTROLLER)
  const testFile = change('backend/src/test/java/com/example/configmgr/ai/web/AiChatControllerTest.java')
  const changes = [production, testFile, change(STANDARDS_REVIEW_PATH, 'M')]
  const entry = standardsEntry(
    computeStandardsFingerprint(changes, 'development-standards/v3'),
    [production, change(STANDARDS_REVIEW_PATH, 'M')],
  )
  const result = evaluateStandardsWithFallback({
    changes,
    reviewText: standardsReviewJson([entry]),
    parentReviewText: standardsReviewJson([]),
  })
  assert.equal(result.exitCode, 0, result.problems.join(' / '))
  assert.equal(result.kind, 'ok')
  assert.equal(result.ruleVersion, 'development-standards/v3')
})

test('standards without archive index falls back to v2 after v3 misses', () => {
  const changes = [change(AI_CONTROLLER), change(STANDARDS_REVIEW_PATH, 'M')]
  const entry = standardsEntry(computeStandardsFingerprint(changes, 'development-standards/v2'), changes)
  const result = evaluateStandardsWithFallback({
    changes,
    reviewText: standardsReviewJson([entry]),
    parentReviewText: standardsReviewJson([]),
  })
  assert.equal(result.exitCode, 0, result.problems.join(' / '))
  assert.equal(result.kind, 'ok')
  assert.equal(result.ruleVersion, 'development-standards/v2')
})

test('standards v3 keeps test path exclusions', () => {
  const production = change(AI_CONTROLLER)
  const testFile = change('backend/src/test/java/com/example/configmgr/ai/web/AiChatControllerTest.java')
  assert.equal(
    computeStandardsFingerprint([production, testFile], 'development-standards/v3'),
    computeStandardsFingerprint([production], 'development-standards/v3'),
  )
})

test('standards archive rejects duplicate fingerprints in history', () => {
  const duplicate = {
    fingerprint: `sha256:${'a'.repeat(64)}`,
    reviewedAt: '2026-12-11T09:00:00+08:00',
    reason: 'duplicate archived record',
  }
  const changes = [
    change(AI_CONTROLLER),
    change(STANDARDS_REVIEW_PATH, 'M'),
  ]
  const entry = standardsEntry(computeStandardsFingerprint(changes, V4), changes, {
    reviewedAt: '2026-12-12T10:00:00+08:00',
  })
  const result = evaluateStandards({
    changes,
    reviewText: standardsReviewJson([entry], [{
      date: '2026-12-11',
      path: ARCHIVE_NEXT_DAY,
      count: 2,
    }]),
    parentReviewText: standardsReviewJson([], [{
      date: '2026-12-11',
      path: ARCHIVE_NEXT_DAY,
      count: 2,
    }]),
    ruleVersion: V4,
    archiveTexts: new Map([[ARCHIVE_NEXT_DAY, JSON.stringify({
      version: 1,
      date: '2026-12-11',
      reviews: [duplicate, duplicate],
    })]]),
    parentArchiveTexts: new Map([[ARCHIVE_NEXT_DAY, JSON.stringify({
      version: 1,
      date: '2026-12-11',
      reviews: [duplicate, duplicate],
    })]]),
    archiveFiles: [ARCHIVE_NEXT_DAY],
    parentArchiveFiles: [ARCHIVE_NEXT_DAY],
  })
  assert.equal(result.exitCode, 1)
  assert.equal(result.kind, 'duplicate-fingerprint', result.problems.join(' / '))
})

test('standards archive rejects reuse of a non-matching parent fingerprint', () => {
  const parentFingerprint = `sha256:${'c'.repeat(64)}`
  const archived = {
    fingerprint: parentFingerprint,
    reviewedAt: '2026-12-11T09:00:00+08:00',
    reason: 'parent archived record',
  }
  const changes = [
    change(AI_CONTROLLER),
    change(STANDARDS_REVIEW_PATH, 'M'),
  ]
  const entry = standardsEntry(computeStandardsFingerprint(changes, V4), changes, {
    reviewedAt: '2026-12-12T10:00:00+08:00',
  })
  const reused = {
    fingerprint: parentFingerprint,
    reviewedAt: '2026-12-12T11:00:00+08:00',
    reason: 'reuses a parent fingerprint that is not the current match',
  }
  const result = evaluateStandards({
    changes,
    reviewText: standardsReviewJson([entry, reused], [{
      date: '2026-12-11',
      path: ARCHIVE_NEXT_DAY,
      count: 1,
    }]),
    parentReviewText: standardsReviewJson([], [{
      date: '2026-12-11',
      path: ARCHIVE_NEXT_DAY,
      count: 1,
    }]),
    ruleVersion: V4,
    archiveTexts: new Map([[ARCHIVE_NEXT_DAY, JSON.stringify({
      version: 1,
      date: '2026-12-11',
      reviews: [archived],
    })]]),
    parentArchiveTexts: new Map([[ARCHIVE_NEXT_DAY, JSON.stringify({
      version: 1,
      date: '2026-12-11',
      reviews: [archived],
    })]]),
    archiveFiles: [ARCHIVE_NEXT_DAY],
    parentArchiveFiles: [ARCHIVE_NEXT_DAY],
  })
  assert.equal(result.exitCode, 1)
  assert.equal(result.kind, 'duplicate-fingerprint', result.problems.join(' / '))
})

test('standards archive requires the confirmation in current reviews', () => {
  const confirmationArchive = 'docs/delivery/development-standards-review-archive/2026-12-12.json'
  const parentRecord = {
    fingerprint: `sha256:${'e'.repeat(64)}`,
    reviewedAt: '2026-12-11T09:00:00+08:00',
    reason: 'parent archived record',
  }
  const changes = [
    change(AI_CONTROLLER),
    change(confirmationArchive, 'A'),
    change(STANDARDS_REVIEW_PATH, 'M'),
  ]
  const entry = standardsEntry(computeStandardsFingerprint(changes, V4), changes, {
    reviewedAt: '2026-12-12T10:00:00+08:00',
  })
  const result = evaluateStandards({
    changes,
    reviewText: standardsReviewJson([], [
      { date: '2026-12-11', path: ARCHIVE_NEXT_DAY, count: 1 },
      { date: '2026-12-12', path: confirmationArchive, count: 1 },
    ]),
    parentReviewText: standardsReviewJson([], [
      { date: '2026-12-11', path: ARCHIVE_NEXT_DAY, count: 1 },
    ]),
    ruleVersion: V4,
    archiveTexts: new Map([
      [ARCHIVE_NEXT_DAY, JSON.stringify({ version: 1, date: '2026-12-11', reviews: [parentRecord] })],
      [confirmationArchive, JSON.stringify({ version: 1, date: '2026-12-12', reviews: [entry] })],
    ]),
    parentArchiveTexts: new Map([
      [ARCHIVE_NEXT_DAY, JSON.stringify({ version: 1, date: '2026-12-11', reviews: [parentRecord] })],
    ]),
    archiveFiles: [ARCHIVE_NEXT_DAY, confirmationArchive],
    parentArchiveFiles: [ARCHIVE_NEXT_DAY],
  })
  assert.equal(result.exitCode, 1)
  assert.equal(result.kind, 'confirmation-not-in-current', result.problems.join(' / '))
})

test('standards archive rejects archived fingerprint reuse', () => {
  const changes = [
    change(AI_CONTROLLER),
    change(STANDARDS_REVIEW_PATH, 'M'),
  ]
  const archivedFingerprint = computeStandardsFingerprint(changes, V4)
  const archived = {
    fingerprint: archivedFingerprint,
    reviewedAt: '2026-12-11T09:00:00+08:00',
    reason: 'archived record',
  }
  const previous = {
    fingerprint: `sha256:${'7'.repeat(64)}`,
    reviewedAt: '2026-12-12T09:00:00+08:00',
    reason: 'same-day previous record',
  }
  const entry = standardsEntry(archivedFingerprint, changes, {
    reviewedAt: '2026-12-12T10:00:00+08:00',
  })
  const result = evaluateStandards({
    changes,
    reviewText: standardsReviewJson([previous, entry], [{
      date: '2026-12-11',
      path: ARCHIVE_NEXT_DAY,
      count: 1,
    }]),
    parentReviewText: standardsReviewJson([previous], [{
      date: '2026-12-11',
      path: ARCHIVE_NEXT_DAY,
      count: 1,
    }]),
    ruleVersion: V4,
    archiveTexts: new Map([[ARCHIVE_NEXT_DAY, JSON.stringify({
      version: 1,
      date: '2026-12-11',
      reviews: [archived],
    })]]),
    parentArchiveTexts: new Map([[ARCHIVE_NEXT_DAY, JSON.stringify({
      version: 1,
      date: '2026-12-11',
      reviews: [archived],
    })]]),
    archiveFiles: [ARCHIVE_NEXT_DAY],
    parentArchiveFiles: [ARCHIVE_NEXT_DAY],
  })
  assert.equal(result.exitCode, 1)
  assert.equal(result.kind, 'reused-confirmation', result.problems.join(' / '))
})

test('standards archive appends within the same date', () => {
  const archived = {
    fingerprint: `sha256:${'2'.repeat(64)}`,
    reviewedAt: '2026-12-11T09:00:00+08:00',
    reason: 'archived record',
  }
  const previous = {
    fingerprint: `sha256:${'3'.repeat(64)}`,
    reviewedAt: '2026-12-12T09:00:00+08:00',
    reason: 'same-day previous record',
  }
  const changes = [
    change(AI_CONTROLLER),
    change(STANDARDS_REVIEW_PATH, 'M'),
  ]
  const entry = standardsEntry(computeStandardsFingerprint(changes, V4), changes, {
    reviewedAt: '2026-12-12T10:00:00+08:00',
  })
  const result = evaluateStandards({
    changes,
    reviewText: standardsReviewJson([previous, entry], [{
      date: '2026-12-11',
      path: ARCHIVE_NEXT_DAY,
      count: 1,
    }]),
    parentReviewText: standardsReviewJson([previous], [{
      date: '2026-12-11',
      path: ARCHIVE_NEXT_DAY,
      count: 1,
    }]),
    ruleVersion: V4,
    archiveTexts: new Map([[ARCHIVE_NEXT_DAY, JSON.stringify({
      version: 1,
      date: '2026-12-11',
      reviews: [archived],
    })]]),
    parentArchiveTexts: new Map([[ARCHIVE_NEXT_DAY, JSON.stringify({
      version: 1,
      date: '2026-12-11',
      reviews: [archived],
    })]]),
    archiveFiles: [ARCHIVE_NEXT_DAY],
    parentArchiveFiles: [ARCHIVE_NEXT_DAY],
  })
  assert.equal(result.exitCode, 0, result.problems.join(' / '))
  assert.equal(result.kind, 'ok')
})

test('standards archive rolls over to a new date', () => {
  const previousArchive = 'docs/delivery/development-standards-review-archive/2026-12-10.json'
  const archived = {
    fingerprint: `sha256:${'4'.repeat(64)}`,
    reviewedAt: '2026-12-10T09:00:00+08:00',
    reason: 'archived record',
  }
  const previous = {
    fingerprint: `sha256:${'5'.repeat(64)}`,
    reviewedAt: '2026-12-11T09:00:00+08:00',
    reason: 'previous date record',
  }
  const changes = [
    change(AI_CONTROLLER),
    change(ARCHIVE_NEXT_DAY, 'A'),
    change(STANDARDS_REVIEW_PATH, 'M'),
  ]
  const entry = standardsEntry(computeStandardsFingerprint(changes, V4), changes, {
    reviewedAt: '2026-12-12T10:00:00+08:00',
  })
  const result = evaluateStandards({
    changes,
    reviewText: standardsReviewJson([entry], [
      { date: '2026-12-10', path: previousArchive, count: 1 },
      { date: '2026-12-11', path: ARCHIVE_NEXT_DAY, count: 1 },
    ]),
    parentReviewText: standardsReviewJson([previous], [
      { date: '2026-12-10', path: previousArchive, count: 1 },
    ]),
    ruleVersion: V4,
    archiveTexts: new Map([
      [previousArchive, JSON.stringify({ version: 1, date: '2026-12-10', reviews: [archived] })],
      [ARCHIVE_NEXT_DAY, JSON.stringify({ version: 1, date: '2026-12-11', reviews: [previous] })],
    ]),
    parentArchiveTexts: new Map([
      [previousArchive, JSON.stringify({ version: 1, date: '2026-12-10', reviews: [archived] })],
    ]),
    archiveFiles: [previousArchive, ARCHIVE_NEXT_DAY],
    parentArchiveFiles: [previousArchive],
  })
  assert.equal(result.exitCode, 0, result.problems.join(' / '))
  assert.equal(result.kind, 'ok')
})

test('standards archive composes logical history across first migration', () => {
  const parentRecord = {
    fingerprint: `sha256:${'a'.repeat(64)}`,
    reviewedAt: '2026-11-07T10:00:00+08:00',
    reason: 'parent record',
  }
  const changes = [
    change(AI_CONTROLLER),
    change(ARCHIVE_DAY, 'A'),
    change(STANDARDS_REVIEW_PATH, 'M'),
  ]
  const entry = standardsEntry(computeStandardsFingerprint(changes, V4), changes)
  const result = evaluateStandards({
    changes,
    reviewText: standardsReviewJson([entry], [{
      date: '2026-11-07',
      path: ARCHIVE_DAY,
      count: 1,
    }]),
    parentReviewText: standardsReviewJson([parentRecord]),
    ruleVersion: V4,
    archiveTexts: new Map([[ARCHIVE_DAY, JSON.stringify({
      version: 1,
      date: '2026-11-07',
      reviews: [parentRecord],
    })]]),
    archiveFiles: [ARCHIVE_DAY],
  })
  assert.equal(result.exitCode, 0, result.problems.join(' / '))
  assert.equal(result.kind, 'ok')
})

test('standards archive first migration does not flag archived parent records as duplicates', () => {
  const parentRecord = {
    fingerprint: `sha256:${'a'.repeat(64)}`,
    reviewedAt: '2026-11-07T10:00:00+08:00',
    reason: 'parent record',
  }
  const laterArchivedRecord = {
    fingerprint: `sha256:${'b'.repeat(64)}`,
    reviewedAt: '2026-11-08T10:00:00+08:00',
    reason: 'later archived record',
  }
  const nextArchive = 'docs/delivery/development-standards-review-archive/2026-11-08.json'
  const changes = [
    change(AI_CONTROLLER),
    change(ARCHIVE_DAY, 'A'),
    change(nextArchive, 'A'),
    change(STANDARDS_REVIEW_PATH, 'M'),
  ]
  const entry = standardsEntry(computeStandardsFingerprint(changes, V4), changes)
  const result = evaluateStandards({
    changes,
    reviewText: standardsReviewJson([entry], [
      { date: '2026-11-07', path: ARCHIVE_DAY, count: 1 },
      { date: '2026-11-08', path: nextArchive, count: 1 },
    ]),
    parentReviewText: standardsReviewJson([parentRecord]),
    ruleVersion: V4,
    archiveTexts: new Map([
      [ARCHIVE_DAY, JSON.stringify({
        version: 1,
        date: '2026-11-07',
        reviews: [parentRecord],
      })],
      [nextArchive, JSON.stringify({
        version: 1,
        date: '2026-11-08',
        reviews: [laterArchivedRecord],
      })],
    ]),
    archiveFiles: [ARCHIVE_DAY, nextArchive],
  })
  assert.equal(result.exitCode, 0, result.problems.join(' / '))
  assert.equal(result.kind, 'ok')
})

test('standards archive rejects reviews from a different date', () => {
  const archived = {
    fingerprint: `sha256:${'d'.repeat(64)}`,
    reviewedAt: '2026-12-10T09:00:00+08:00',
    reason: 'record from another date',
  }
  const changes = [
    change(AI_CONTROLLER),
    change(STANDARDS_REVIEW_PATH, 'M'),
  ]
  const entry = standardsEntry(computeStandardsFingerprint(changes, V4), changes, {
    reviewedAt: '2026-12-12T10:00:00+08:00',
  })
  const result = evaluateStandards({
    changes,
    reviewText: standardsReviewJson([entry], [{
      date: '2026-12-11',
      path: ARCHIVE_NEXT_DAY,
      count: 1,
    }]),
    parentReviewText: standardsReviewJson([]),
    ruleVersion: V4,
    archiveTexts: new Map([[ARCHIVE_NEXT_DAY, JSON.stringify({
      version: 1,
      date: '2026-12-11',
      reviews: [archived],
    })]]),
    archiveFiles: [ARCHIVE_NEXT_DAY],
  })
  assert.equal(result.exitCode, 2)
  assert.equal(result.kind, 'bad-archive-json', result.problems.join(' / '))
})

test('standards archive rejects non-date files in archive directory', () => {
  const changes = [
    change(AI_CONTROLLER),
    change(STANDARDS_REVIEW_PATH, 'M'),
  ]
  const entry = standardsEntry(computeStandardsFingerprint(changes, V4), changes, {
    reviewedAt: '2026-12-12T10:00:00+08:00',
  })
  const result = evaluateStandards({
    changes,
    reviewText: standardsReviewJson([entry]),
    parentReviewText: standardsReviewJson([]),
    ruleVersion: V4,
    archiveTexts: new Map(),
    archiveFiles: ['docs/delivery/development-standards-review-archive/README.txt'],
  })
  assert.equal(result.exitCode, 1)
  assert.equal(result.kind, 'archive-index-invalid', result.problems.join(' / '))
})

test('standards archive rejects orphan archive file', () => {
  const changes = [
    change(AI_CONTROLLER),
    change(STANDARDS_REVIEW_PATH, 'M'),
  ]
  const entry = standardsEntry(computeStandardsFingerprint(changes, V4), changes)
  const archived = {
    fingerprint: `sha256:${'f'.repeat(64)}`,
    reviewedAt: '2026-11-07T10:00:00+08:00',
    reason: 'orphan record',
  }
  const result = evaluateStandards({
    changes,
    reviewText: standardsReviewJson([entry]),
    parentReviewText: standardsReviewJson([]),
    ruleVersion: V4,
    archiveTexts: new Map([[ARCHIVE_DAY, JSON.stringify({
      version: 1,
      date: '2026-11-07',
      reviews: [archived],
    })]]),
    archiveFiles: [ARCHIVE_DAY],
  })
  assert.equal(result.exitCode, 1)
  assert.equal(result.kind, 'archive-index-invalid', result.problems.join(' / '))
})

test('standards archive rejects deleting the archive index', () => {
  const changes = [
    change(AI_CONTROLLER),
    change(STANDARDS_REVIEW_PATH, 'M'),
  ]
  const entry = standardsEntry(computeStandardsFingerprint(changes, V4), changes)
  const archived = {
    fingerprint: `sha256:${'1'.repeat(64)}`,
    reviewedAt: '2026-11-07T10:00:00+08:00',
    reason: 'archived record',
  }
  const result = evaluateStandards({
    changes,
    reviewText: standardsReviewJson([entry]),
    parentReviewText: standardsReviewJson([], [{
      date: '2026-11-07',
      path: ARCHIVE_DAY,
      count: 1,
    }]),
    ruleVersion: V4,
    parentArchiveTexts: new Map([[ARCHIVE_DAY, JSON.stringify({
      version: 1,
      date: '2026-11-07',
      reviews: [archived],
    })]]),
    parentArchiveFiles: [ARCHIVE_DAY],
  })
  assert.equal(result.exitCode, 1)
  assert.equal(result.kind, 'archive-rewritten', result.problems.join(' / '))
})

test('standards archive rejects missing archive file', () => {
  const changes = [
    change(AI_CONTROLLER),
    change(ARCHIVE_DAY, 'M'),
    change(STANDARDS_REVIEW_PATH, 'M'),
  ]
  const entry = standardsEntry(computeStandardsFingerprint(changes, V4), changes)
  const result = evaluateStandards({
    changes,
    reviewText: standardsReviewJson([entry], [{
      date: '2026-11-07',
      path: ARCHIVE_DAY,
      count: 1,
    }]),
    parentReviewText: standardsReviewJson([]),
    ruleVersion: V4,
    archiveTexts: new Map(),
    archiveFiles: [ARCHIVE_DAY],
  })
  assert.equal(result.exitCode, 2)
  assert.equal(result.kind, 'archive-missing', result.problems.join(' / '))
})

test('standards archive rejects a current record from an archived date', () => {
  const archived = {
    fingerprint: `sha256:${'9'.repeat(64)}`,
    reviewedAt: '2026-12-11T09:00:00+08:00',
    reason: 'archived record',
  }
  const changes = [
    change(AI_CONTROLLER),
    change(STANDARDS_REVIEW_PATH, 'M'),
  ]
  const entry = standardsEntry(computeStandardsFingerprint(changes, V4), changes, {
    reviewedAt: '2026-12-11T10:00:00+08:00',
  })
  const result = evaluateStandards({
    changes,
    reviewText: standardsReviewJson([entry], [{
      date: '2026-12-11',
      path: ARCHIVE_NEXT_DAY,
      count: 1,
    }]),
    parentReviewText: standardsReviewJson([], [{
      date: '2026-12-11',
      path: ARCHIVE_NEXT_DAY,
      count: 1,
    }]),
    ruleVersion: V4,
    archiveTexts: new Map([[ARCHIVE_NEXT_DAY, JSON.stringify({
      version: 1,
      date: '2026-12-11',
      reviews: [archived],
    })]]),
    parentArchiveTexts: new Map([[ARCHIVE_NEXT_DAY, JSON.stringify({
      version: 1,
      date: '2026-12-11',
      reviews: [archived],
    })]]),
    archiveFiles: [ARCHIVE_NEXT_DAY],
    parentArchiveFiles: [ARCHIVE_NEXT_DAY],
  })
  assert.equal(result.exitCode, 1)
  assert.equal(result.kind, 'archive-required', result.problems.join(' / '))
})

test('standards archive requires cleanup before a new date', () => {
  const archived = {
    fingerprint: `sha256:${'d'.repeat(64)}`,
    reviewedAt: '2026-11-07T10:00:00+08:00',
    reason: 'archived record',
  }
  const previousDate = {
    fingerprint: `sha256:${'e'.repeat(64)}`,
    reviewedAt: '2026-12-01T10:00:00+08:00',
    reason: 'previous date record',
  }
  const changes = [
    change(AI_CONTROLLER),
    change(ARCHIVE_DAY, 'M'),
    change(STANDARDS_REVIEW_PATH, 'M'),
  ]
  const entry = standardsEntry(computeStandardsFingerprint(changes, V4), changes)
  const result = evaluateStandards({
    changes,
    reviewText: standardsReviewJson([previousDate, entry], [{
      date: '2026-11-07',
      path: ARCHIVE_DAY,
      count: 1,
    }]),
    parentReviewText: standardsReviewJson([previousDate], [{
      date: '2026-11-07',
      path: ARCHIVE_DAY,
      count: 1,
    }]),
    ruleVersion: V4,
    archiveTexts: new Map([[ARCHIVE_DAY, JSON.stringify({
      version: 1,
      date: '2026-11-07',
      reviews: [archived],
    })]]),
    parentArchiveTexts: new Map([[ARCHIVE_DAY, JSON.stringify({
      version: 1,
      date: '2026-11-07',
      reviews: [archived],
    })]]),
    parentArchiveFiles: [ARCHIVE_DAY],
    archiveFiles: [ARCHIVE_DAY],
  })
  assert.equal(result.exitCode, 1)
  assert.equal(result.kind, 'archive-required', result.problems.join(' / '))
})

test('standards archive rejects unordered or mismatched index', () => {
  const archived = {
    fingerprint: `sha256:${'c'.repeat(64)}`,
    reviewedAt: '2026-11-07T10:00:00+08:00',
    reason: 'archived record',
  }
  const changes = [
    change(AI_CONTROLLER),
    change(ARCHIVE_DAY, 'M'),
    change(STANDARDS_REVIEW_PATH, 'M'),
  ]
  const entry = standardsEntry(computeStandardsFingerprint(changes, V4), changes)
  const result = evaluateStandards({
    changes,
    reviewText: standardsReviewJson([entry], [{
      date: '2026-11-07',
      path: ARCHIVE_DAY,
      count: 2,
    }]),
    parentReviewText: standardsReviewJson([], [{
      date: '2026-11-07',
      path: ARCHIVE_DAY,
      count: 1,
    }]),
    ruleVersion: V4,
    archiveTexts: new Map([[ARCHIVE_DAY, JSON.stringify({
      version: 1,
      date: '2026-11-07',
      reviews: [archived],
    })]]),
    parentArchiveTexts: new Map([[ARCHIVE_DAY, JSON.stringify({
      version: 1,
      date: '2026-11-07',
      reviews: [archived],
    })]]),
    parentArchiveFiles: [ARCHIVE_DAY],
    archiveFiles: [ARCHIVE_DAY],
  })
  assert.equal(result.exitCode, 1)
  assert.equal(result.kind, 'archive-index-invalid', result.problems.join(' / '))
})

test('standards archive rejects index path and date mismatch', () => {
  const wrongPath = 'docs/delivery/development-standards-review-archive/2026-11-08.json'
  const archived = {
    fingerprint: `sha256:${'b'.repeat(64)}`,
    reviewedAt: '2026-11-08T09:00:00+08:00',
    reason: 'archived record',
  }
  const changes = [
    change(AI_CONTROLLER),
    change(STANDARDS_REVIEW_PATH, 'M'),
  ]
  const entry = standardsEntry(computeStandardsFingerprint(changes, V4), changes, {
    reviewedAt: '2026-12-12T10:00:00+08:00',
  })
  const result = evaluateStandards({
    changes,
    reviewText: standardsReviewJson([entry], [{
      date: '2026-11-07',
      path: wrongPath,
      count: 1,
    }]),
    parentReviewText: standardsReviewJson([]),
    ruleVersion: V4,
    archiveTexts: new Map([[wrongPath, JSON.stringify({
      version: 1,
      date: '2026-11-08',
      reviews: [archived],
    })]]),
    archiveFiles: [wrongPath],
  })
  assert.equal(result.exitCode, 1)
  assert.equal(result.kind, 'archive-index-invalid', result.problems.join(' / '))
})

test('standards archive rejects rewritten historical date', () => {
  const archived = {
    fingerprint: `sha256:${'b'.repeat(64)}`,
    reviewedAt: '2026-11-07T10:00:00+08:00',
    reason: 'archived record',
  }
  const rewritten = { ...archived, reason: 'rewritten archive record' }
  const changes = [
    change(AI_CONTROLLER),
    change(ARCHIVE_DAY, 'M'),
    change(STANDARDS_REVIEW_PATH, 'M'),
  ]
  const entry = standardsEntry(computeStandardsFingerprint(changes, V4), changes)
  const result = evaluateStandards({
    changes,
    reviewText: standardsReviewJson([entry], [{
      date: '2026-11-07',
      path: ARCHIVE_DAY,
      count: 1,
    }]),
    parentReviewText: standardsReviewJson([], [{
      date: '2026-11-07',
      path: ARCHIVE_DAY,
      count: 1,
    }]),
    ruleVersion: V4,
    archiveTexts: new Map([[ARCHIVE_DAY, JSON.stringify({
      version: 1,
      date: '2026-11-07',
      reviews: [rewritten],
    })]]),
    parentArchiveTexts: new Map([[ARCHIVE_DAY, JSON.stringify({
      version: 1,
      date: '2026-11-07',
      reviews: [archived],
    })]]),
    parentArchiveFiles: [ARCHIVE_DAY],
    archiveFiles: [ARCHIVE_DAY],
  })
  assert.equal(result.exitCode, 1)
  assert.equal(result.kind, 'archive-rewritten', result.problems.join(' / '))
})
