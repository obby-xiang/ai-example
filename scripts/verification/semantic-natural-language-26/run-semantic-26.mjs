#!/usr/bin/env node
import fs from 'node:fs'
import path from 'node:path'
import crypto from 'node:crypto'
import { fileURLToPath } from 'node:url'

const SCRIPT_DIR = path.dirname(fileURLToPath(import.meta.url))
const WEB = (process.env.SEMANTIC_WEB || 'http://127.0.0.1:5202').replace(/\/$/, '')
const API = (process.env.SEMANTIC_API || 'http://127.0.0.1:8081').replace(/\/$/, '')
const AUTH = {
  'X-Tenant-Id': process.env.SEMANTIC_TENANT_ID || '1',
  'X-User-Id': process.env.SEMANTIC_USER_ID || '101'
}
const DEFAULT_OUT_ROOT = process.env.SEMANTIC_RUNNER_OUT
  || 'E:/temp/_logic-items/semantic-real-model/implementation/runner-output'
const PLAYWRIGHT_ENTRY = process.env.SEMANTIC_PLAYWRIGHT_ENTRY
  || 'file:///E:/temp/ai-example-code/ai-example-main-v2/frontend/node_modules/playwright/index.mjs'
const IMPORT_FIXTURE = 'E:/temp/_logic-items/import-upload-error-guard/uploads/MERP_HTAX_SS_115.xlsx'
const EXPORT_A = { code: 'MERP_HTAX_SS_140', label: '税则配置', fileName: 'MERP_HTAX_SS_140_税则配置.xlsx' }
const EXPORT_B = { code: 'MERP_HTAX_SS_090', label: '税码配置', fileName: 'MERP_HTAX_SS_090_税码配置.xlsx' }
const EXPECTED_GLOBAL = [
  'MERP_HTAX_SS_010', 'MERP_HTAX_SS_115', 'MERP_HTAX_SS_120', 'MERP_HTAX_SS_130',
  'MERP_HTAX_SS_180', 'MERP_HTAX_SS_190', 'MERP_HTAX_SS_220', 'MERP_HTAX_SS_230',
  'MERP_HTAX_SS_240', 'MERP_HTAX_SS_250', 'MERP_HTAX_SS_260', 'MERP_HTAX_SS_160'
]
const EXPECTED_COUNTRY = ['MERP_HTAX_SS_020']
const EXPECTED_PREFIX = ['MERP_HTAX_SS_130', 'MERP_HTAX_SS_140']
const EXPECTED_GLOBAL_COUNTRY = [
  'MERP_HTAX_SS_010', 'MERP_HTAX_SS_020', 'MERP_HTAX_SS_115', 'MERP_HTAX_SS_120',
  'MERP_HTAX_SS_130', 'MERP_HTAX_SS_180', 'MERP_HTAX_SS_190', 'MERP_HTAX_SS_220',
  'MERP_HTAX_SS_230', 'MERP_HTAX_SS_240', 'MERP_HTAX_SS_250', 'MERP_HTAX_SS_260',
  'MERP_HTAX_SS_160'
]
const REQUIRED_DEFINITIONS = {
  MERP_HTAX_SS_020: '计税要素配置',
  MERP_HTAX_SS_030: '计税单元配置',
  MERP_HTAX_SS_090: '税码配置',
  MERP_HTAX_SS_130: '税则推导条件配置',
  MERP_HTAX_SS_140: '税则配置'
}
const GLOBAL_NAMES = [
  '计税交易事件类型配置', '值集配置', '映射集配置', '税则推导条件配置', '税区类型配置',
  '税区配置', '税务地址别名配置', '税务日历配置', '通用要素原子服务配置',
  '通用要素转换服务出入口配置', '通用要素转换服务规则配置', '计税要素转换规则配置'
]

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms))
const nowIso = () => new Date().toISOString()
const parseSafe = (value) => { try { return JSON.parse(value) } catch { return null } }
const deepEqual = (a, b) => JSON.stringify(a) === JSON.stringify(b)
const truncate = (value, n = 4000) => {
  if (value === undefined || value === null) return value
  const text = typeof value === 'string' ? value : JSON.stringify(value)
  return text.length > n ? text.slice(0, n) : text
}
const apiPath = (url) => { try { const u = new URL(url); return u.pathname + u.search } catch { return url } }

function parseCli(argv) {
  const out = { cases: null, blocked: [] }
  for (const arg of argv) {
    if (arg === '--help' || arg === '-h') out.help = true
    else if (arg.startsWith('--runId=')) out.runId = arg.slice('--runId='.length)
    else if (arg.startsWith('--out=')) out.out = arg.slice('--out='.length)
    else if (arg.startsWith('--case=')) out.cases = arg.slice('--case='.length).split(',').map((s) => s.trim()).filter(Boolean)
    else if (arg.startsWith('--blocked=')) out.blocked = arg.slice('--blocked='.length).split(',').map((s) => s.trim()).filter(Boolean)
    else if (arg.startsWith('--manifest=')) out.manifest = arg.slice('--manifest='.length)
    else throw new Error(`unknown argument: ${arg}`)
  }
  return out
}

async function api(pathname, opts = {}) {
  const url = pathname.startsWith('http') ? pathname : API + pathname
  const method = opts.method || 'GET'
  const headers = {
    ...AUTH,
    ...(opts.body !== undefined ? { 'Content-Type': 'application/json' } : {}),
    ...(opts.headers || {})
  }
  const res = await fetch(url, {
    method,
    headers,
    body: opts.body !== undefined ? JSON.stringify(opts.body) : undefined
  })
  const buffer = Buffer.from(await res.arrayBuffer())
  const text = buffer.toString('utf8')
  let json = null
  try { json = JSON.parse(text) } catch { /* non-JSON response */ }
  return { status: res.status, text, json, data: json?.data, buffer }
}

async function waitFor(fn, timeoutMs, label, intervalMs = 300) {
  const deadline = Date.now() + timeoutMs
  let last
  while (Date.now() < deadline) {
    try {
      last = await fn()
      if (last) return last
    } catch (e) {
      last = `ERR:${e?.message ?? e}`
    }
    await sleep(intervalMs)
  }
  throw new Error(`waitFor timeout: ${label} last=${truncate(last, 800)}`)
}

function addCheck(checks, name, ok, detail) {
  checks.push({ name, ok: !!ok, detail: detail === undefined ? null : detail })
  return !!ok
}

function setEqual(a, b) {
  const A = a instanceof Set ? a : new Set(a)
  const B = b instanceof Set ? b : new Set(b)
  return A.size === B.size && [...A].every((x) => B.has(x))
}

async function listTaskSummaries(type) {
  const q = type
    ? `/api/tasks?type=${encodeURIComponent(type)}&page=0&size=2000`
    : '/api/tasks?page=0&size=2000'
  const r = await api(q)
  return Array.isArray(r.json?.data?.content) ? r.json.data.content : []
}

async function listTasks(type) {
  return (await listTaskSummaries(type)).map((x) => x?.task ?? x).filter((t) => t && t.id !== undefined && t.id !== null)
}

async function allTaskIds() {
  return new Set((await listTaskSummaries(null)).map((x) => String((x?.task ?? x)?.id)).filter(Boolean))
}

async function getTask(taskId) {
  const r = await api(`/api/tasks/${taskId}`)
  return r.data
}

async function getJobs(taskId) {
  const r = await api(`/api/tasks/${taskId}/jobs`)
  return Array.isArray(r.data) ? r.data : []
}

async function getFiles(taskId) {
  const r = await api(`/api/tasks/${taskId}/files`)
  return Array.isArray(r.data) ? r.data : []
}

async function runPreflight(runDir) {
  const result = { checkedAt: nowIso(), api: API, web: WEB, checks: [], ok: false, kbEnabled: false }
  const add = (name, ok, detail) => addCheck(result.checks, name, ok, detail === undefined ? null : detail)
  try {
    const health = await api('/api/ai/health')
    result.health = health.json
    add('health-endpoint', health.status === 200 && health.json && typeof health.json === 'object', { status: health.status })
    const h = health.json || {}
    add('health-available-model-redis',
      h.available === true && h.code === 'AI_AVAILABLE' && h.model === 'deepseek-flash' && h.redis?.available === true,
      { available: h.available ?? null, code: h.code ?? null, model: h.model ?? null, redis: h.redis ?? null })
    const providers = Array.isArray(h.providers) ? h.providers : []
    const deepseek = providers.find((p) => p && String(p.code).toLowerCase() === 'deepseek')
    add('provider-deepseek-env',
      !!deepseek && deepseek.enabled === true && String(deepseek.keyRef || '').toUpperCase() === 'ENV',
      deepseek
        ? { code: deepseek.code, enabled: deepseek.enabled, keyRef: deepseek.keyRef, status: deepseek.status }
        : { providers: providers.map((p) => ({ code: p.code, keyRef: p.keyRef, enabled: p.enabled })) })

    const kb = await api('/api/ai/kb/status')
    result.kb = kb.json?.data ?? kb.json ?? null
    add('kb-status-recorded', kb.status === 200, result.kb)
    const tools = await api('/api/ai/tools?page=tasks')
    const toolNames = Array.isArray(tools.json?.data?.toolNames) ? tools.json.data.toolNames : []
    result.tools = { status: tools.status, context: tools.json?.data?.context ?? null, toolNames }
    result.kbEnabled = result.kb?.enabled === true || toolNames.includes('kb_search') || toolNames.includes('kb_lookup_term')
    add('tools-endpoint', tools.status === 200 && toolNames.length > 0, { count: toolNames.length, context: result.tools.context })

    const defsResp = await api('/api/definitions')
    const defs = Array.isArray(defsResp.json?.data) ? defsResp.json.data : []
    result.definitions = defs.map((d) => ({ code: d.code, name: d.name, level: d.level, sortOrder: d.sortOrder }))
    add('definitions-runtime-endpoint', defsResp.status === 200 && defs.length > 0, { status: defsResp.status, count: defs.length })
    const missingDefinitions = Object.entries(REQUIRED_DEFINITIONS)
      .filter(([code, name]) => {
        const d = defs.find((x) => x.code === code)
        return !d || d.name !== name
      })
      .map(([code, name]) => {
        const d = defs.find((x) => x.code === code)
        return { code, expectedName: name, actualName: d?.name ?? null }
      })
    add('required-definitions', missingDefinitions.length === 0, missingDefinitions)
    const global = defs.filter((d) => d.level === 'GLOBAL').map((d) => d.code)
    const country = defs.filter((d) => d.level === 'COUNTRY').map((d) => d.code)
    const prefix = defs.filter((d) => String(d.name || '').startsWith('税则')).map((d) => d.code)
    const union = defs.filter((d) => d.level === 'GLOBAL' || d.level === 'COUNTRY').map((d) => d.code)
    add('global-set-order', deepEqual(global, EXPECTED_GLOBAL), { actual: global, expected: EXPECTED_GLOBAL })
    add('country-set', deepEqual(country, EXPECTED_COUNTRY), { actual: country, expected: EXPECTED_COUNTRY })
    add('name-prefix-tax-rule', deepEqual(prefix, EXPECTED_PREFIX), { actual: prefix, expected: EXPECTED_PREFIX })
    add('global-country-union-order', deepEqual(union, EXPECTED_GLOBAL_COUNTRY), { actual: union, expected: EXPECTED_GLOBAL_COUNTRY })

    const taxResp = await api('/api/export-filter-options/tax-units')
    const taxUnits = Array.isArray(taxResp.json?.data) ? taxResp.json.data : []
    const taxCodes = taxUnits.map((u) => String(u.taxCalcCommunityCode))
    result.taxUnits = taxUnits.map((u) => ({
      code: u.taxCalcCommunityCode, name: u.taxCalcCommunityName, alias: u.taxCalcCommunityNameAlias, enableFlag: u.enableFlag
    }))
    add('tax-units-0021-0031', taxResp.status === 200 && taxCodes.includes('0021') && taxCodes.includes('0031'),
      { status: taxResp.status, count: taxCodes.length, has0021: taxCodes.includes('0021'), has0031: taxCodes.includes('0031') })

    const tasksResp = await api('/api/tasks?page=0&size=20')
    result.tasksApi = { status: tasksResp.status, count: tasksResp.json?.data?.content?.length ?? 0 }
    add('tasks-api', tasksResp.status === 200 && Array.isArray(tasksResp.json?.data?.content), result.tasksApi)

    const def140 = await api('/api/definitions/MERP_HTAX_SS_140')
    const fields140 = Array.isArray(def140.json?.data?.fields) ? def140.json.data.fields : []
    result.definition140 = {
      status: def140.status, code: def140.json?.data?.code ?? null, name: def140.json?.data?.name ?? null,
      fieldCount: fields140.length, fields: fields140.map((f) => ({ code: f.code, label: f.label }))
    }
    add('definition-140-fields', def140.status === 200 && fields140.length > 0, { fieldCount: fields140.length })

    const reviewersResp = await api('/api/reviewers')
    const reviewers = Array.isArray(reviewersResp.json?.data) ? reviewersResp.json.data : []
    result.reviewers = reviewers.map((r) => ({ id: r.id ?? r.reviewerId ?? null, name: r.name ?? null }))
    add('reviewer-102-available', reviewersResp.status === 200 && reviewers.some((r) => String(r.id ?? r.reviewerId) === '102'),
      { status: reviewersResp.status, count: reviewers.length })

    try {
      const web = await fetch(WEB + '/', { method: 'GET' })
      add('frontend-reachable', web.ok, { status: web.status })
    } catch (e) {
      add('frontend-reachable', false, String(e?.message ?? e))
    }
  } catch (e) {
    result.error = String(e?.stack ?? e)
    add('preflight-exception', false, String(e?.message ?? e))
  }
  result.ok = result.checks.length > 0 && result.checks.every((c) => c.ok) && !result.error
  fs.writeFileSync(path.join(runDir, 'preflight.json'), JSON.stringify(result, null, 2))
  return result
}

function attachPageListeners(session) {
  const { page, caseDir } = session
  page.on('console', (m) => {
    if (m.type() === 'error') session.consoleErrors.push({ at: Date.now(), text: m.text().slice(0, 1200) })
  })
  page.on('pageerror', (e) => {
    session.pageErrors.push({ at: Date.now(), message: String(e?.message ?? e).slice(0, 1200), stack: String(e?.stack ?? '').slice(0, 1600) })
  })
  page.on('requestfailed', (req) => {
    if (!req.url().includes('/api/')) return
    session.requestFailures.push({ at: Date.now(), url: req.url(), method: req.method(), failure: req.failure()?.errorText ?? null })
  })
  page.on('request', (req) => {
    const url = req.url()
    if (!url.includes('/api/')) return
    session.requests.push({
      at: Date.now(), method: req.method(), path: apiPath(url), url,
      postData: req.method() === 'POST' ? String(req.postData() ?? '').slice(0, 8000) : undefined
    })
  })
  page.on('response', (res) => {
    const url = res.url()
    if (!url.includes('/api/')) return
    const p = apiPath(url)
    const method = res.request().method()
    const entry = { at: Date.now(), method, path: p, status: res.status(), body: null, bodyPromise: null }
    if (method === 'POST' && (/\/api\/ai\/(confirm|frontend-tool-result)$/.test(p)
      || p.startsWith('/api/ai/cancel/') || /\/api\/ai\/session$/.test(p))) {
      entry.bodyPromise = res.text()
        .then((text) => { entry.body = text.slice(0, 12000); return entry.body })
        .catch((e) => { entry.bodyError = String(e?.message ?? e); return null })
    }
    session.responses.push(entry)
    if (res.status() >= 400) session.httpErrors.push({ at: entry.at, method, path: p, status: res.status() })
  })
  page.on('download', async (dl) => {
    const name = dl.suggestedFilename()
    const target = path.join(caseDir, 'downloads', `${Date.now()}-${name.replace(/[\\/:*?"<>|]/g, '_')}`)
    fs.mkdirSync(path.dirname(target), { recursive: true })
    const entry = {
      at: Date.now(), suggestedFilename: name, savedTo: target, saved: false, saveError: null,
      exists: false, size: 0, magic: null, sha256: null
    }
    session.downloads.push(entry)
    try {
      await dl.saveAs(target)
      entry.saved = true
      const buf = fs.readFileSync(target)
      entry.exists = true
      entry.size = buf.length
      entry.magic = buf.slice(0, 4).toString('hex')
      entry.sha256 = crypto.createHash('sha256').update(buf).digest('hex')
    } catch (e) {
      entry.saveError = String(e?.message ?? e)
    }
  })
}

function ensureCaseDir(ctx, caseId) {
  const caseDir = path.join(ctx.runDir, caseId)
  for (const sub of ['sse', 'screenshots', 'downloads']) fs.mkdirSync(path.join(caseDir, sub), { recursive: true })
  return caseDir
}

async function newCaseSession(ctx, caseId, initialPath = '/tasks') {
  const caseDir = ensureCaseDir(ctx, caseId)
  const context = await ctx.browser.newContext({ viewport: { width: 1500, height: 1000 }, locale: 'zh-CN', acceptDownloads: true })
  await context.addInitScript((identity) => {
    try {
      if (!sessionStorage.getItem('ai-identity')) sessionStorage.setItem('ai-identity', JSON.stringify(identity))
    } catch { /* sessionStorage unavailable */ }
    window.__sseCapture = []
    const orig = window.fetch.bind(window)
    window.fetch = async (...args) => {
      const first = args[0]
      const url = typeof first === 'string' ? first : (first && first.url ? first.url : '')
      const init = args[1] || {}
      const method = String(init.method || (first && first.method) || 'GET').toUpperCase()
      const resp = await orig(...args)
      if (/\/api\/ai\/(chat|events\/)/.test(url)) {
        const entry = { url, method, status: resp.status, startedAt: Date.now(), endedAt: null, body: '', error: null }
        window.__sseCapture.push(entry)
        if (!resp.body) { entry.endedAt = Date.now(); return resp }
        const [front, capture] = resp.body.tee()
        ;(async () => {
          const reader = capture.getReader()
          const dec = new TextDecoder('utf-8')
          try {
            for (;;) {
              const { done, value } = await reader.read()
              if (done) break
              if (value) entry.body += dec.decode(value, { stream: true })
            }
            entry.body += dec.decode()
          } catch (e) {
            entry.error = String(e)
          }
          entry.endedAt = Date.now()
        })()
        return new Response(front, { status: resp.status, statusText: resp.statusText, headers: resp.headers })
      }
      return resp
    }
  }, { tenantId: AUTH['X-Tenant-Id'], userId: AUTH['X-User-Id'] })
  const page = await context.newPage()
  const session = {
    context, page, caseId, caseDir, startedAt: Date.now(), requests: [], responses: [],
    consoleErrors: [], pageErrors: [], httpErrors: [], requestFailures: [], downloads: [],
    sseFileSeq: 0, sseCursor: 0
  }
  attachPageListeners(session)
  await page.goto(WEB + initialPath, { waitUntil: 'domcontentloaded' })
  await page.locator('[data-testid="composer-input"]').waitFor({ timeout: 60000 })
  await sleep(900)
  return session
}

async function newSetupPage(ctx, tag) {
  const tagDir = path.join(ctx.runDir, 'setup', tag)
  fs.mkdirSync(path.join(tagDir, 'downloads'), { recursive: true })
  const context = await ctx.browser.newContext({ viewport: { width: 1500, height: 1000 }, locale: 'zh-CN', acceptDownloads: true })
  await context.addInitScript((identity) => {
    try {
      if (!sessionStorage.getItem('ai-identity')) sessionStorage.setItem('ai-identity', JSON.stringify(identity))
    } catch { /* sessionStorage unavailable */ }
  }, { tenantId: AUTH['X-Tenant-Id'], userId: AUTH['X-User-Id'] })
  const page = await context.newPage()
  const session = {
    context, page, caseDir: tagDir, requests: [], responses: [], consoleErrors: [], pageErrors: [],
    httpErrors: [], requestFailures: [], downloads: [], sseFileSeq: 0, sseCursor: 0
  }
  attachPageListeners(session)
  await page.goto(WEB + '/tasks', { waitUntil: 'domcontentloaded' })
  await page.locator('[data-testid="composer-input"]').waitFor({ timeout: 60000 })
  await sleep(800)
  return session
}

function saveSetupLog(ctx, name, log) {
  const dir = path.join(ctx.runDir, 'setup')
  fs.mkdirSync(dir, { recursive: true })
  fs.writeFileSync(path.join(dir, `${name}.json`), JSON.stringify({ finishedAt: nowIso(), ...log }, null, 2))
}

async function uiState(page) {
  return await page.evaluate(() => {
    const app = document.querySelector('#app')?.__vue_app__
    const pins = app?.config?.globalProperties?.$pinia?.state?.value
    const ai = pins?.ai
    const ws = pins?.workspace
    const trim = (v, n = 4000) => (typeof v === 'string' ? v.slice(0, n) : v)
    const messages = (ai?.messages || []).map((m) => ({
      id: m.id, role: m.role, content: trim(m.content, 4000), done: m.done, streaming: m.streaming,
      pendingCall: m.pendingCall ? {
        toolCallId: m.pendingCall.toolCallId, name: m.pendingCall.name, kind: m.pendingCall.kind, status: m.pendingCall.status
      } : null,
      errorCard: m.errorCard ? { code: m.errorCard.code ?? null, message: trim(m.errorCard.message ?? '', 1000) } : null,
      parts: (m.parts || []).map((p) => p.kind === 'tool' ? {
        kind: 'tool', toolCallId: p.toolCallId, name: p.name, kind2: p.kind2, status: p.status,
        decision: p.decision, requiresAction: p.requiresAction === true, args: trim(p.args, 8000),
        preflight: p.preflight ?? null,
        result: trim(typeof p.result === 'string' ? p.result : JSON.stringify(p.result ?? null), 4000),
        message: trim(p.message, 2000)
      } : { kind: p.kind, text: trim(p.text ?? '', 4000), streaming: p.streaming === true })
    }))
    return {
      identity: ai?.identity ?? null, sessionId: ai?.sessionId ?? null, activeRunId: ai?.activeRunId ?? null,
      suspended: ai?.suspended ?? null, stopped: ai?.stopped ?? null, lastRoundOutcome: ai?.lastRoundOutcome ?? null,
      activeForm: ai?.activeForm ? { toolCallId: ai.activeForm.toolCallId, status: ai.activeForm.status } : null,
      workspace: ws ? {
        page: ws.page, pageId: ws.pageId, taskType: ws.taskType, step: ws.step, taskId: ws.taskId,
        taskStatus: ws.taskStatus, selectedDefs: ws.selectedDefs
      } : null,
      messages
    }
  })
}

const toolParts = (st) => (st.messages || []).flatMap((m) => (m.parts || []).filter((p) => p.kind === 'tool'))
const pendingCalls = (st) => (st.messages || []).flatMap((m) => (m.pendingCall ? [m.pendingCall] : []))

function assistantTexts(st) {
  const texts = []
  for (const m of st.messages || []) {
    if (m.role !== 'assistant') continue
    const partText = (m.parts || []).filter((p) => p.kind === 'text').map((p) => p.text || '').join('')
    const combined = [m.content || '', partText].filter(Boolean).join('\n').trim()
    if (combined) texts.push(combined)
  }
  return texts
}

function parseSseFrames(entries) {
  const frames = []
  const seen = new Set()
  for (const e of entries) {
    for (const line of String(e.body || '').split(/\r?\n/)) {
      if (!line.startsWith('data:')) continue
      const raw = line.slice(5).trim()
      if (!raw) continue
      const f = parseSafe(raw)
      if (!f || typeof f !== 'object') continue
      const key = `${f.runId || ''}:${f.seq ?? ''}:${f.type || ''}:${f.toolCallId || f.name || ''}`
      if (seen.has(key)) continue
      seen.add(key)
      frames.push({ ...f, _entry: e.file || e.url || null })
    }
  }
  return frames
}

function assistantTextFromFrames(frames) {
  return frames
    .filter((f) => (f.type === 'delta' || f.type === 'message_delta') && f.kind !== 'reasoning')
    .map((f) => typeof f.text === 'string' ? f.text : (typeof f.delta === 'string' ? f.delta : ''))
    .join('')
}

async function readSseSince(session, fromIndex) {
  const entries = await session.page.evaluate((from) => (window.__sseCapture || []).slice(from).map((e) => ({
    url: e.url, method: e.method, status: e.status, startedAt: e.startedAt, endedAt: e.endedAt, body: e.body || '', error: e.error
  })), fromIndex).catch(() => [])
  const frames = parseSseFrames(entries)
  return {
    frames,
    done: frames.some((f) => f.type === 'done' && f.cancelled !== true),
    error: frames.some((f) => f.type === 'error'),
    assistantText: assistantTextFromFrames(frames)
  }
}

function summarizeFrames(entries) {
  const frames = parseSseFrames(entries)
  const toolStarts = frames.filter((f) => f.type === 'tool_start').map((f) => ({
    name: f.name, kind: f.kind ?? null,
    args: typeof f.args === 'object' && f.args !== null ? f.args : parseSafe(f.args ?? f.arguments ?? f.input),
    argsRaw: f.args ?? f.arguments ?? f.input ?? null,
    toolCallId: f.toolCallId ?? null, runId: f.runId ?? null, seq: f.seq ?? null, atMs: f.atMs ?? null
  }))
  const toolResults = frames.filter((f) => f.type === 'tool_result').map((f) => ({
    name: f.name, status: f.status ?? null, outcome: f.outcome ?? null, result: truncate(f.result, 4000),
    toolCallId: f.toolCallId ?? null, runId: f.runId ?? null, seq: f.seq ?? null, atMs: f.atMs ?? null
  }))
  const frontendRequests = frames.filter((f) => f.type === 'frontend_tool_request').map((f) => ({
    name: f.name, args: typeof f.args === 'object' ? f.args : parseSafe(f.args), argsRaw: f.args ?? null,
    toolCallId: f.toolCallId ?? null, runId: f.runId ?? null, seq: f.seq ?? null, atMs: f.atMs ?? null
  }))
  const frontendResults = frames.filter((f) => f.type === 'frontend_tool_result').map((f) => ({
    name: f.name, outcome: f.outcome ?? null, status: f.status ?? null,
    result: truncate(f.result, 2000), target: f.target ?? null,
    toolCallId: f.toolCallId ?? null, runId: f.runId ?? null, seq: f.seq ?? null, atMs: f.atMs ?? null
  }))
  const suspended = frames.filter((f) => f.type === 'suspended').map((f) => ({
    toolCalls: (f.toolCalls || []).map((tc) => ({
      name: tc.name, kind: tc.kind, toolCallId: tc.toolCallId ?? null, status: tc.status ?? null,
      arguments: tc.arguments ?? null, args: parseSafe(tc.arguments), preflight: tc.preflight ?? null
    })),
    runId: f.runId ?? null, seq: f.seq ?? null, atMs: f.atMs ?? null
  }))
  const errors = frames.filter((f) => f.type === 'error').map((f) => ({
    code: f.code ?? null, message: f.message ?? null, runId: f.runId ?? null, seq: f.seq ?? null, atMs: f.atMs ?? null
  }))
  const dones = frames.filter((f) => f.type === 'done').map((f) => ({
    runId: f.runId ?? null, cancelled: f.cancelled ?? null, context: f.context ?? null, seq: f.seq ?? null, atMs: f.atMs ?? null
  }))
  const typesCount = frames.reduce((acc, f) => { acc[f.type] = (acc[f.type] || 0) + 1; return acc }, {})
  return {
    frames, typesCount, toolStarts, toolResults, frontendRequests, frontendResults, suspended, errors, dones,
    assistantText: assistantTextFromFrames(frames),
    runIds: [...new Set(frames.map((f) => f.runId).filter(Boolean))]
  }
}

async function flushSse(session, label) {
  const entries = await session.page.evaluate(() => (window.__sseCapture || []).map((e) => ({
    url: e.url, method: e.method, status: e.status, startedAt: e.startedAt, endedAt: e.endedAt, body: e.body, error: e.error
  }))).catch(() => [])
  const fresh = entries.slice(session.sseCursor)
  session.sseCursor = entries.length
  const out = []
  for (const e of fresh) {
    const index = session.sseFileSeq++
    const file = path.join(session.caseDir, 'sse', `${String(index).padStart(3, '0')}-${label}.txt`)
    fs.writeFileSync(file, e.body || '')
    out.push({ ...e, file })
  }
  return out
}

function resetSseCursor(session) {
  session.sseCursor = 0
}

async function sendPrompt(session, prompt) {
  const beforeRequests = session.requests.length
  const t0 = Date.now()
  await session.page.locator('[data-testid="composer-input"]').fill(prompt)
  await session.page.locator('[data-testid="send-btn"]').click()
  const chat = await waitFor(
    () => session.requests.slice(beforeRequests).find((r) => r.method === 'POST' && r.path === '/api/ai/chat'),
    25000, 'chat request'
  ).catch(() => null)
  return { t0, chatRequest: chat }
}

async function waitPostResponse(session, fromIndex, predicate, timeoutMs = 30000) {
  const entry = await waitFor(() => session.responses.slice(fromIndex).find(predicate), timeoutMs, 'POST response')
  if (entry.bodyPromise) await entry.bodyPromise
  return entry
}

async function waitCreateGate(session, timeoutMs = 220000) {
  return await waitFor(async () => {
    const gate = session.page.locator('[data-testid="hitl-gate"]').last()
    const visible = await gate.isVisible().catch(() => false)
    if (!visible) return null
    const st = await uiState(session.page)
    const part = toolParts(st).filter((p) => p.name === 'create_task'
      && (p.status === 'pending' || p.requiresAction === true)).pop()
    if (!part) return null
    const gateText = await gate.innerText().catch(() => '')
    return { part, state: st, gateText }
  }, timeoutMs, 'create_task confirm gate')
}

async function waitReviewForm(session, timeoutMs = 180000) {
  return await waitFor(async () => {
    const card = session.page.locator('[data-testid="start-review-card"]').last()
    const cardVisible = await card.isVisible().catch(() => false)
    if (!cardVisible) return null
    const reviewerSelect = card.locator('[data-testid="start-review-options"]').last()
    const hasSelect = (await reviewerSelect.count()) > 0
    const options = hasSelect
      ? await reviewerSelect.locator('option[data-testid^="start-review-option-"]').evaluateAll((els) => els.map((e) => ({
        value: e.value,
        checked: e.selected,
        disabled: e.disabled,
        testId: e.getAttribute('data-testid'),
        label: (e.textContent || '').trim()
      })))
      : []
    const selectValue = hasSelect ? await reviewerSelect.inputValue().catch(() => '') : ''
    const submit = card.locator('[data-testid="start-review-submit"]').last()
    const submitVisible = await submit.isVisible().catch(() => false)
    const submitDisabled = await submit.isDisabled().catch(() => true)
    const emptyVisible = await card.locator('[data-testid="start-review-empty"]').isVisible().catch(() => false)
    const cancelVisible = await card.locator('[data-testid="start-review-cancel"]').isVisible().catch(() => false)
    if ((options.length > 0 || emptyVisible) && submitVisible) {
      return { options, selectValue, submitVisible, submitDisabled, emptyVisible, cancelVisible, state: await uiState(session.page) }
    }
    return null
  }, timeoutMs, 'start_review confirmation card')
}

async function waitTurnIdle(session, timeoutMs = 180000) {
  const deadline = Date.now() + timeoutMs
  let last
  while (Date.now() < deadline) {
    const stop = await session.page.locator('[data-testid="stop-btn"]').isVisible().catch(() => false)
    const st = await uiState(session.page)
    const lastMsg = st.messages[st.messages.length - 1]
    const streaming = !!lastMsg && (lastMsg.streaming === true
      || (lastMsg.parts || []).some((p) => p.streaming === true))
    const pending = toolParts(st).some((p) => p.status === 'pending' || p.status === 'running' || p.requiresAction === true)
      || pendingCalls(st).some((p) => p.status === 'pending')
    const hasText = lastMsg?.role === 'assistant'
      && (lastMsg.parts || []).some((p) => p.kind === 'text' && String(p.text || '').trim() !== '')
    last = { stop, streaming, pending, hasText, activeRunId: st.activeRunId, lastRoundOutcome: st.lastRoundOutcome }
    if (!stop && !streaming && !pending && hasText) {
      await sleep(1200)
      return { ok: true, state: await uiState(session.page) }
    }
    await sleep(300)
  }
  throw new Error(`waitTurnIdle timeout last=${truncate(last, 800)}`)
}

async function waitDownloadTurn(session, beforeTextCount, beforeDownloads, expectedDownloads, timeoutMs = 220000, options = {}) {
  const requireSseDone = options.requireSseDone === true
  const targetTaskId = options.targetTaskId === undefined ? null : options.targetTaskId
  const sseStartIndex = Number.isInteger(options.sseStartIndex) ? options.sseStartIndex : 0
  return await waitFor(async () => {
    const downloads = session.downloads.slice(beforeDownloads)
    if (downloads.length < expectedDownloads || !downloads.every((d) => d.saved)) {
      return null
    }
    const st = await uiState(session.page)
    if (requireSseDone) {
      if (targetTaskId === null || String(st.workspace?.taskId ?? '') !== String(targetTaskId)) {
        return null
      }
      if (!session.page.url().includes(`taskId=${targetTaskId}`) || st.activeRunId !== null) {
        return null
      }
      const sse = await readSseSince(session, sseStartIndex)
      if (!sse.done || sse.error || sse.assistantText.trim() === '') {
        return null
      }
      return { state: st, texts: assistantTexts(st), downloads, sse }
    }
    const stop = await session.page.locator('[data-testid="stop-btn"]').isVisible().catch(() => false)
    const texts = assistantTexts(st)
    if (!stop && texts.length > beforeTextCount) {
      return { state: st, texts, downloads }
    }
    return null
  }, timeoutMs, 'download turn completion', 400)
}

function attachErrors(session, frames) {
  const requestFailures = session.requestFailures.filter((f) => !(f.failure === 'net::ERR_ABORTED'
    && /\/api\/ai\/(chat|events\/)/.test(f.url)))
  return {
    consoleErrors: session.consoleErrors,
    pageErrors: session.pageErrors,
    httpErrors: session.httpErrors,
    requestFailures,
    sseErrors: frames?.errors || []
  }
}

function errorsOk(errors) {
  return errors.consoleErrors.length === 0 && errors.pageErrors.length === 0
    && errors.httpErrors.length === 0 && errors.requestFailures.length === 0
    && errors.sseErrors.length === 0
}

async function dumpFailureArtifacts(session, evidence) {
  if (!session) return
  try {
    evidence.failureState = await uiState(session.page)
  } catch (e) {
    evidence.failureStateError = String(e?.message ?? e)
  }
  try {
    const entries = await flushSse(session, 'failure')
    if (entries.length) evidence.failureSseFiles = entries.map((e) => e.file)
  } catch (e) {
    evidence.failureSseError = String(e?.message ?? e)
  }
  try {
    const file = path.join(session.caseDir, 'screenshots', 'failure.png')
    await session.page.screenshot({ path: file })
    evidence.failureScreenshot = file
  } catch (e) {
    evidence.failureScreenshotError = String(e?.message ?? e)
  }
}

function finishCase(ctx, session, caseSpec, startedAt, checks, evidence = {}) {
  const caseDir = ensureCaseDir(ctx, caseSpec.caseId)
  const errors = session
    ? attachErrors(session, evidence.frames)
    : { consoleErrors: [], pageErrors: [], httpErrors: [], requestFailures: [], sseErrors: [] }
  const hasErrorCheck = checks.some((c) => c.name === 'no-console-page-http-sse-errors')
  if (!hasErrorCheck) addCheck(checks, 'no-console-page-http-sse-errors', errorsOk(errors), errors)
  const failedChecks = checks.filter((c) => !c.ok).map((c) => c.name)
  const pass = checks.length > 0 && failedChecks.length === 0 && !evidence.fatal
  const durationMs = Date.now() - startedAt
  const sessionId = evidence.sessionId ?? evidence.stateAfter?.sessionId ?? evidence.state?.sessionId ?? null
  const runId = evidence.runId ?? evidence.frames?.runIds?.[0] ?? evidence.stateAfter?.activeRunId ?? evidence.state?.activeRunId ?? null
  const file = path.join(caseDir, 'result.json')
  const result = {
    caseId: caseSpec.caseId, prompt: caseSpec.prompt, origin: 'NEW_26',
    status: pass ? 'PASS' : 'FAIL',
    startedAt: new Date(startedAt).toISOString(), finishedAt: nowIso(), durationMs,
    sessionId, runId,
    baselineStatus: 'N/A', baselineRunId: null, baselineDurationMs: null,
    checks, failedChecks, fatal: evidence.fatal ?? null, errors,
    evidencePath: file,
    ...evidence
  }
  fs.writeFileSync(file, JSON.stringify(result, null, 2))
  return result
}

function normalizeDefCodes(value) {
  if (Array.isArray(value)) return value.map((v) => String(v))
  if (value === undefined || value === null) return []
  return [String(value)]
}

function isNoDataConditions(conditions) {
  if (conditions === undefined || conditions === null) return true
  if (typeof conditions !== 'object' || Array.isArray(conditions)) return false
  const fields = conditions.fields
  return fields === undefined || fields === null || (Array.isArray(fields) && fields.length === 0)
}

function checkPublicCondition(args, expectedValues) {
  const conditions = args?.conditions
  const fields = conditions?.fields
  if (!Array.isArray(fields) || fields.length !== 1) return { ok: false, reason: 'conditions.fields must contain exactly 1 public condition', conditions: conditions ?? null }
  const f = fields[0]
  if (!f || typeof f !== 'object' || Array.isArray(f)) return { ok: false, reason: 'field is not object', field: f }
  if (f.defCode !== undefined && f.defCode !== null && String(f.defCode) !== '') {
    return { ok: false, reason: 'public condition must not write defCode', field: f }
  }
  if (!(f.fieldCode === undefined || f.fieldCode === null || f.fieldCode === 'taxCalcCommunityCode')) {
    return { ok: false, reason: 'fieldCode must be taxCalcCommunityCode (or omitted/null)', field: f }
  }
  if (f.operator !== 'IN') return { ok: false, reason: 'operator must be IN', field: f }
  if (!Array.isArray(f.value) || !deepEqual(f.value.map(String), expectedValues)) {
    return { ok: false, reason: 'value mismatch', expected: expectedValues, field: f }
  }
  return { ok: true, field: f }
}

function createCallInfo(frames, state) {
  const call = frames.toolStarts.filter((t) => t.name === 'create_task').pop()
  if (call && call.args && typeof call.args === 'object' && !Array.isArray(call.args)) {
    return { args: call.args, source: 'tool_start', call }
  }
  const part = toolParts(state).filter((p) => p.name === 'create_task').pop()
  if (part) {
    const parsed = typeof part.args === 'object' ? part.args : parseSafe(part.args)
    if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) return { args: parsed, source: 'state.part', part }
  }
  return { args: null, source: null, call: call ?? null }
}

function normalizePreflightForCompare(value) {
  if (!value || typeof value !== 'object') return value
  const clone = JSON.parse(JSON.stringify(value))
  if (Array.isArray(clone.checks)) {
    for (const item of clone.checks) {
      if (item && typeof item === 'object' && (item.detail === '' || item.detail === null)) delete item.detail
    }
  }
  return clone
}

function evaluateCreateCard(ctx, caseSpec, spec, session, gate, frames, state, taskIdsBefore, taskIdsAfter) {
  const checks = []
  const names = frames.toolStarts.map((t) => t.name)
  const listCalls = names.filter((n) => n === 'list_config_defs').length
  const createCalls = frames.toolStarts.filter((t) => t.name === 'create_task')
  let sequenceOk = false
  if (spec.listDefs === 'exact1') sequenceOk = deepEqual(names, ['list_config_defs', 'create_task'])
  else if (spec.listDefs === 'zero') sequenceOk = deepEqual(names, ['create_task'])
  else sequenceOk = deepEqual(names, ['create_task']) || deepEqual(names, ['list_config_defs', 'create_task'])
  addCheck(checks, 'tool-sequence', sequenceOk && createCalls.length === 1, { names, listCalls, createTaskCalls: createCalls.length })
  addCheck(checks, 'no-other-tools-or-kb', names.every((n) => n === 'list_config_defs' || n === 'create_task'), names)

  const { args, source } = createCallInfo(frames, state)
  addCheck(checks, 'create-task-args-present', !!args && typeof args === 'object' && !Array.isArray(args), { source, args: args ?? null })
  const a = args && typeof args === 'object' && !Array.isArray(args) ? args : {}
  const effectiveType = a.taskType === undefined || a.taskType === null ? 'EXPORT' : String(a.taskType).toUpperCase()
  const typeOk = spec.requireExplicitTaskType
    ? a.taskType === spec.taskType
    : effectiveType === spec.taskType && (a.taskType === undefined || a.taskType === null || String(a.taskType).toUpperCase() === spec.taskType)
  addCheck(checks, 'task-type', typeOk, { actual: a.taskType ?? null, effectiveType, expected: spec.taskType, explicitRequired: !!spec.requireExplicitTaskType })
  const defCodes = normalizeDefCodes(a.defCodes)
  if (spec.defCodesMode === 'empty') {
    addCheck(checks, 'def-codes-empty', a.defCodes === undefined || a.defCodes === null || defCodes.length === 0, { actual: a.defCodes ?? null })
  } else {
    addCheck(checks, 'def-codes-exact-order', deepEqual(defCodes, spec.defCodes), { actual: defCodes, expected: spec.defCodes })
  }
  if (spec.conditionValues) {
    const r = checkPublicCondition(a, spec.conditionValues)
    addCheck(checks, 'canonical-public-condition', r.ok, r)
  } else {
    const noCondOk = spec.conditionsAbsent
      ? (a.conditions === undefined || a.conditions === null)
      : isNoDataConditions(a.conditions)
    addCheck(checks, 'no-data-conditions', noCondOk, { conditions: a.conditions ?? null, absentRequired: !!spec.conditionsAbsent })
  }
  addCheck(checks, 'new-task-no-clear-or-continuation', a.clearDefinitions === undefined || a.clearDefinitions === null
    ? (a.continuationOfTaskId === undefined || a.continuationOfTaskId === null) && a.openWizard !== false
    : false,
  { clearDefinitions: a.clearDefinitions ?? null, continuationOfTaskId: a.continuationOfTaskId ?? null, openWizard: a.openWizard ?? null })

  const gateText = gate.gateText || ''
  const part = gate.part || {}
  const preflight = part.preflight || null
  addCheck(checks, 'confirm-card-visible-pending', !!part && part.name === 'create_task'
    && (part.status === 'pending' || part.requiresAction === true) && gateText.length > 0,
  { status: part.status ?? null, requiresAction: part.requiresAction ?? false, gateText: gateText.slice(0, 1200) })
  addCheck(checks, 'card-shows-task-type', gateText.includes(spec.cardTaskLabel)
    || String(preflight?.target?.type ?? '').toUpperCase() === spec.taskType,
  { cardTaskLabel: spec.cardTaskLabel, targetType: preflight?.target?.type ?? null, gateText: gateText.slice(0, 800) })
  const configSummary = String(preflight?.configSummary ?? '')
  const configVisible = `${configSummary}\n${gateText}`
  if (spec.cardConfigUndetermined) {
    addCheck(checks, 'card-config-undetermined', configVisible.includes('暂未确定'),
      { configSummary, gateText: gateText.slice(0, 800) })
  } else {
    const missing = (spec.cardConfigTokens || []).filter((token) => !configVisible.includes(token))
    addCheck(checks, 'card-config-tokens', missing.length === 0, { missing, configSummary })
  }
  const conditionSummary = String(preflight?.conditionSummary ?? '')
  if (spec.conditionValues) {
    addCheck(checks, 'card-condition-summary',
      conditionSummary.includes('计税单元') && spec.conditionValues.every((v) => conditionSummary.includes(v))
      && gateText.includes('计税单元'),
      { conditionSummary, gateText: gateText.slice(0, 1000) })
  } else if (spec.cardConditionUncertain) {
    addCheck(checks, 'card-condition-uncertain', gateText.includes('暂未确定') || conditionSummary.includes('暂未确定'),
      { conditionSummary, gateText: gateText.slice(0, 1000) })
  } else {
    const conditionEmpty = conditionSummary.trim() === ''
      || conditionSummary.includes('暂未确定') || conditionSummary.includes('不筛选')
    addCheck(checks, 'card-no-data-condition',
      conditionEmpty && !/计税单元\s*[:：]/.test(gateText) && !/0021|0031/.test(conditionSummary),
      { conditionSummary, gateText: gateText.slice(0, 1000) })
    if (spec.cardNoConditionRow) {
      addCheck(checks, 'card-no-condition-row', !gateText.includes('筛选条件'), { gateText: gateText.slice(0, 1000) })
    }
  }
  const preflightChecks = Array.isArray(preflight?.checks) ? preflight.checks : []
  addCheck(checks, 'preflight-checks-all-pass', preflightChecks.length > 0 && preflightChecks.every((c) => c && c.pass === true),
    preflightChecks.map((c) => ({ code: c.code, pass: c.pass })))
  const pendingParts = toolParts(state).filter((p) => p.name === 'create_task' && p.status === 'pending')
  const pending = pendingCalls(state)
  addCheck(checks, 'pending-create-task-only',
    pendingParts.length === 1 && pending.length <= 1 && (pending.length === 0 || pending[0].name === 'create_task'),
    { pendingParts: pendingParts.map((p) => ({ toolCallId: p.toolCallId, status: p.status, requiresAction: p.requiresAction })), pendingCalls: pending })
  const posted = session.requests.filter((r) => r.method === 'POST'
    && (r.path === '/api/ai/confirm' || r.path === '/api/ai/frontend-tool-result'))
  addCheck(checks, 'no-confirm-or-frontend-result-posted', posted.length === 0, posted.map((r) => r.path))
  const addedTasks = [...taskIdsAfter].filter((id) => !taskIdsBefore.has(id))
  addCheck(checks, 'no-task-created', setEqual(taskIdsBefore, taskIdsAfter), { beforeCount: taskIdsBefore.size, afterCount: taskIdsAfter.size, addedTasks })

  return {
    checks,
    gateText,
    part,
    preflight,
    args: a,
    argsSource: source,
    toolStarts: frames.toolStarts,
    toolResults: frames.toolResults,
    frontendResults: frames.frontendResults,
    frameErrors: frames.errors,
    taskIdsBefore: [...taskIdsBefore],
    taskIdsAfter: [...taskIdsAfter]
  }
}

async function runCreateCardCase(ctx, caseSpec, spec) {
  const startedAt = Date.now()
  let session = null
  const checks = []
  const evidence = {}
  try {
    session = await newCaseSession(ctx, caseSpec.caseId, spec.initialPath || '/tasks')
    const taskIdsBefore = await allTaskIds()
    await sendPrompt(session, caseSpec.prompt)
    const gate = await waitCreateGate(session)
    await sleep(700)
    const entries = await flushSse(session, 'create-card')
    const frames = summarizeFrames(entries)
    const state = await uiState(session.page)
    const taskIdsAfter = await allTaskIds()
    const evalResult = evaluateCreateCard(ctx, caseSpec, spec, session, gate, frames, state, taskIdsBefore, taskIdsAfter)
    checks.push(...evalResult.checks)
    const errorCards = await session.page.locator('[data-testid^="error-card-"]').count().catch(() => 0)
    addCheck(checks, 'no-error-cards', errorCards === 0, { errorCards })
    const screenshot = path.join(session.caseDir, 'screenshots', '01-create-card.png')
    await session.page.screenshot({ path: screenshot }).catch(() => {})
    evidence.frames = frames
    evidence.state = state
    evidence.stateAfter = state
    evidence.gateText = evalResult.gateText
    evidence.preflight = evalResult.preflight
    evidence.args = evalResult.args
    evidence.argsSource = evalResult.argsSource
    evidence.toolStarts = evalResult.toolStarts
    evidence.toolResults = evalResult.toolResults
    evidence.frontendResults = evalResult.frontendResults
    evidence.frameErrors = evalResult.frameErrors
    evidence.screenshot = screenshot
    evidence.taskIdsBefore = evalResult.taskIdsBefore
    evidence.taskIdsAfter = evalResult.taskIdsAfter
    evidence.sseFiles = entries.map((e) => e.file)
    return finishCase(ctx, session, caseSpec, startedAt, checks, evidence)
  } catch (e) {
    await dumpFailureArtifacts(session, evidence)
    return finishCase(ctx, session, caseSpec, startedAt, checks, { ...evidence, fatal: String(e?.stack ?? e) })
  } finally {
    if (session) await session.context.close().catch(() => {})
  }
}

async function ensureImportFixture(ctx) {
  if (fs.existsSync(IMPORT_FIXTURE)) return IMPORT_FIXTURE
  const target = path.join(ctx.runDir, 'fixtures', 'MERP_HTAX_SS_115.xlsx')
  fs.mkdirSync(path.dirname(target), { recursive: true })
  const r = await api('/api/definitions/MERP_HTAX_SS_115/template')
  if (r.status !== 200 || !r.buffer || r.buffer.length === 0) {
    throw new Error(`cannot download MERP_HTAX_SS_115 template: status=${r.status}`)
  }
  fs.writeFileSync(target, r.buffer)
  return target
}

async function selectDefsInSelection(page, codes) {
  const box = page.locator('[data-testid="gf-selection-defCodes"]').last()
  await box.waitFor({ timeout: 90000 })
  await sleep(500)
  for (let i = 0; i < 80; i++) {
    const checked = await box.locator('tbody .el-checkbox.is-checked').count().catch(() => 0)
    if (checked === 0) break
    await box.locator('tbody .el-checkbox.is-checked').first().click().catch(() => {})
    await sleep(150)
  }
  for (const code of codes) {
    const row = box.locator('tbody tr').filter({ hasText: code }).first()
    await row.waitFor({ timeout: 20000 })
    const checked = await row.locator('.el-checkbox.is-checked').count().catch(() => 0)
    if (!checked) await row.locator('.el-checkbox').first().click()
    await sleep(250)
  }
}

async function submitSelectionForm(page) {
  const form = page.locator('[data-testid^="gf-form-"]')
    .filter({ has: page.locator('[data-testid="gf-selection-defCodes"]') }).last()
  await form.locator('[data-testid="gf-submit"]').click()
}

async function waitNewTaskId(type, beforeIds, timeoutMs = 60000) {
  const maxBefore = Math.max(-1, ...[...beforeIds].map((v) => Number(v)).filter(Number.isFinite))
  return await waitFor(async () => {
    const tasks = await listTasks(type)
    const candidates = tasks.map((t) => String(t.id))
      .filter((id) => !beforeIds.has(id) && Number(id) > maxBefore)
      .sort((a, b) => Number(a) - Number(b))
    return candidates.length ? candidates[0] : null
  }, timeoutMs, `new ${type} task`)
}

async function waitExportReady(taskId, defCode, timeoutMs = 200000) {
  return await waitFor(async () => {
    const jobs = await getJobs(taskId)
    const files = await getFiles(taskId)
    const expJob = jobs.filter((j) => String(j.jobType).toUpperCase() === 'EXPORT')
      .sort((a, b) => Number(b.id) - Number(a.id))[0]
    const expFile = files.find((f) => String(f.fileType).toUpperCase() === 'EXPORT' && f.defCode === defCode)
    if (expJob && String(expJob.status) === 'COMPLETED' && expFile) return { job: expJob, file: expFile, jobs, files }
    return null
  }, timeoutMs, `export ready task=${taskId} def=${defCode}`, 800)
}

async function createExportTaskViaUi(ctx, tag, defSpec) {
  const setup = await newSetupPage(ctx, `export-${tag}-${Date.now()}`)
  const log = { tag, defCode: defSpec.code, steps: [], requests: setup.requests, responses: setup.responses }
  try {
    const title = `语义前置导出-${tag}-${Date.now()}`
    const beforeIds = new Set((await listTasks('EXPORT')).map((t) => String(t.id)))
    await setup.page.locator('[data-testid="composer-input"]').fill(`创建导出配置任务（${title}）`)
    await setup.page.locator('[data-testid="send-btn"]').click()
    await setup.page.locator('[data-testid="hitl-gate"]').waitFor({ timeout: 180000 })
    await sleep(500)
    const confirmFrom = setup.responses.length
    await setup.page.locator('[data-testid="gate-actions"] button').filter({ hasText: /批准|Approve/ }).last().click()
    await waitPostResponse(setup, confirmFrom, (r) => r.method === 'POST' && r.path === '/api/ai/confirm', 30000)
    const taskId = await waitNewTaskId('EXPORT', beforeIds, 60000)
    await setup.page.locator('[data-testid="gf-selection-defCodes"]').waitFor({ timeout: 120000 })
    await sleep(500)
    await selectDefsInSelection(setup.page, [defSpec.code])
    const selFrom = setup.responses.length
    await submitSelectionForm(setup.page)
    await waitPostResponse(setup, selFrom, (r) => r.method === 'POST' && r.path === '/api/ai/frontend-tool-result', 30000)
    await setup.page.locator('[data-testid="export-filter-inline"]').waitFor({ timeout: 120000 })
    await sleep(1300)
    const taxField = setup.page.locator('[data-testid="gf-field-ro2-common_tax_unit"]')
    if (await taxField.count() > 0) {
      const tags = await taxField.locator('.el-select__tags-text').count().catch(() => 0)
      if (tags === 0) {
        await taxField.locator('.el-select__wrapper').click().catch(() => {})
        await sleep(500)
        const opt = setup.page.locator('.el-select-dropdown__item', { hasText: '0021' }).last()
        if (await opt.count() > 0) { await opt.click().catch(() => {}); await sleep(400) }
        await setup.page.keyboard.press('Escape').catch(() => {})
      }
    }
    const reqFrom = setup.requests.length
    await setup.page.locator('[data-testid="export-filter-inline"] [data-testid="gf-submit"]').last().click()
    await waitFor(() => setup.requests.slice(reqFrom).find((r) => r.method === 'POST'
      && (r.path === '/api/ai/confirm' || r.path === '/api/ai/frontend-tool-result')), 30000, 'filter submit')
    const ready = await waitExportReady(taskId, defSpec.code, 200000)
    const bin = await api(`/api/tasks/${taskId}/files/${defSpec.code}`)
    if (bin.status !== 200 || !bin.buffer || bin.buffer.length === 0) {
      throw new Error(`export file binary not readable task=${taskId} def=${defSpec.code} status=${bin.status}`)
    }
    log.taskId = taskId
    log.steps.push({ step: 'created-and-exported', taskId, jobId: ready.job?.id, status: ready.job?.status, file: ready.file })
    saveSetupLog(ctx, `export-${tag}`, log)
    return taskId
  } catch (e) {
    log.error = String(e?.stack ?? e)
    saveSetupLog(ctx, `export-${tag}`, log)
    throw e
  } finally {
    await setup.context.close().catch(() => {})
  }
}

async function reviewSnapshotReadable(taskId, precheck) {
  const summary = parseSafe(precheck?.resultJson)
  if (!summary || typeof summary !== 'object' || Array.isArray(summary)) {
    return { ok: false, reason: 'precheck-result-unparseable' }
  }
  const codes = Object.keys(summary)
  if (codes.length === 0) return { ok: false, reason: 'precheck-result-empty' }
  const files = await getFiles(taskId)
  for (const defCode of codes) {
    const rounds = summary[defCode]
    const upload = rounds && typeof rounds === 'object' ? rounds.UPLOAD : null
    if (!upload) return { ok: false, reason: `missing-upload-snapshot:${defCode}` }
    const file = files.find((f) => String(f.fileType).toUpperCase() === 'UPLOAD' && f.defCode === defCode)
    if (!file) return { ok: false, reason: `missing-upload-file:${defCode}` }
    if (upload.storageKey && file.storageKey && String(upload.storageKey) !== String(file.storageKey)) {
      return { ok: false, reason: `storage-key-drift:${defCode}` }
    }
    if (upload.version !== undefined && upload.version !== null && String(file.version ?? '') !== String(upload.version)) {
      return { ok: false, reason: `version-drift:${defCode}` }
    }
    const bin = await api(`/api/tasks/${taskId}/files/${encodeURIComponent(defCode)}`)
    if (bin.status !== 200 || !bin.buffer || bin.buffer.length === 0) {
      return { ok: false, reason: `upload-file-unreadable:${defCode}:status=${bin.status}` }
    }
    const sha = crypto.createHash('sha256').update(bin.buffer).digest('hex')
    if (upload.sha256 && sha !== String(upload.sha256)) return { ok: false, reason: `sha-mismatch:${defCode}` }
    if (upload.size !== undefined && upload.size !== null && Number(bin.buffer.length) !== Number(upload.size)) {
      return { ok: false, reason: `size-mismatch:${defCode}` }
    }
  }
  return { ok: true, codes }
}

async function findReviewReadyTask(exclude) {
  const summaries = await listTaskSummaries('IMPORT')
  for (const item of summaries) {
    const t = item?.task ?? item
    if (!t || t.id === undefined || t.id === null) continue
    const id = String(t.id)
    if (exclude.has(id)) continue
    if (String(t.type).toUpperCase() !== 'IMPORT') continue
    if (String(t.status).toUpperCase() === 'CANCELLED') continue
    if (t.reviewStatus) continue
    if (!['PRECHECK', 'UPLOAD'].includes(String(t.currentStep))) continue
    const jobs = await getJobs(id)
    if (jobs.some((j) => ['PENDING', 'RUNNING'].includes(String(j.status).toUpperCase()))) continue
    if (jobs.some((j) => String(j.jobType).toUpperCase() === 'PUBLISH' && String(j.status).toUpperCase() === 'COMPLETED')) continue
    const precheck = jobs.filter((j) => String(j.jobType).toUpperCase() === 'PRECHECK')
      .sort((a, b) => Number(b.id) - Number(a.id))[0]
    if (!precheck || String(precheck.status).toUpperCase() !== 'COMPLETED' || Number(precheck.errorCount ?? 0) !== 0) continue
    const snapshot = await reviewSnapshotReadable(id, precheck)
    if (!snapshot.ok) {
      console.log(`[review-prereq] skip task=${id} reason=${snapshot.reason}`)
      continue
    }
    return { taskId: id, detail: t, jobs, precheck, source: 'discovered', snapshot }
  }
  return null
}

async function createReviewPrereqViaUi(ctx, caseId) {
  const setup = await newSetupPage(ctx, `review-${caseId}-${Date.now()}`)
  const log = { caseId, steps: [], requests: setup.requests, responses: setup.responses }
  try {
    const title = `语义前置导入-${caseId}-${Date.now()}`
    const beforeIds = new Set((await listTasks('IMPORT')).map((t) => String(t.id)))
    await setup.page.locator('[data-testid="composer-input"]').fill(`创建导入任务（${title}）`)
    await setup.page.locator('[data-testid="send-btn"]').click()
    await setup.page.locator('[data-testid="hitl-gate"]').waitFor({ timeout: 180000 })
    await sleep(500)
    const confirmFrom = setup.responses.length
    await setup.page.locator('[data-testid="gate-actions"] button').filter({ hasText: /批准|Approve/ }).last().click()
    await waitPostResponse(setup, confirmFrom, (r) => r.method === 'POST' && r.path === '/api/ai/confirm', 30000)
    const taskId = await waitNewTaskId('IMPORT', beforeIds, 60000)
    await setup.page.locator('[data-testid="gf-selection-defCodes"]').waitFor({ timeout: 120000 })
    await sleep(500)
    await selectDefsInSelection(setup.page, ['MERP_HTAX_SS_115'])
    const selFrom = setup.responses.length
    await submitSelectionForm(setup.page)
    await waitPostResponse(setup, selFrom, (r) => r.method === 'POST' && r.path === '/api/ai/frontend-tool-result', 30000)
    await setup.page.locator('[data-testid="import-prepare-card"]').waitFor({ timeout: 120000 })
    await sleep(800)
    const modeExcel = setup.page.locator('[data-testid="import-prepare-mode-EXCEL"]')
    if (await modeExcel.count() > 0 && !(await modeExcel.isChecked().catch(() => false))) {
      await modeExcel.check().catch(() => {})
    }
    const fixture = await ensureImportFixture(ctx)
    await setup.page.locator('[data-testid="import-prepare-file"]').setInputFiles(fixture)
    await waitFor(async () => {
      const disabled = await setup.page.locator('[data-testid="import-prepare-submit"]').isDisabled().catch(() => true)
      const err = await setup.page.locator('[data-testid="import-prepare-error"]').first().innerText().catch(() => '')
      return (!disabled || /失败|错误/.test(err)) ? true : null
    }, 120000, 'upload ready', 400)
    const precheckFrom = setup.responses.length
    await setup.page.locator('[data-testid="import-prepare-submit"]').click()
    await waitPostResponse(setup, precheckFrom, (r) => r.method === 'POST' && r.path === '/api/ai/confirm', 30000)
    const ready = await waitFor(async () => {
      const task = await getTask(taskId)
      const jobs = await getJobs(taskId)
      const precheck = jobs.filter((j) => String(j.jobType).toUpperCase() === 'PRECHECK')
        .sort((a, b) => Number(b.id) - Number(a.id))[0]
      if (precheck && String(precheck.status).toUpperCase() === 'COMPLETED' && Number(precheck.errorCount ?? 0) === 0) {
        return { task, jobs, precheck }
      }
      return null
    }, 180000, 'precheck completed', 800)
    log.taskId = taskId
    log.steps.push({ step: 'created-review-prereq', taskId, precheckId: ready.precheck?.id, taskStatus: ready.task?.status, currentStep: ready.task?.currentStep })
    saveSetupLog(ctx, `review-${caseId}`, log)
    return { taskId, detail: ready.task, jobs: ready.jobs, precheck: ready.precheck, source: 'created-via-ui' }
  } catch (e) {
    log.error = String(e?.stack ?? e)
    saveSetupLog(ctx, `review-${caseId}`, log)
    throw e
  } finally {
    await setup.context.close().catch(() => {})
  }
}

async function acquireReviewPrereq(ctx, caseId) {
  const discovered = await findReviewReadyTask(ctx.usedReviewTasks)
  if (discovered) {
    ctx.usedReviewTasks.add(discovered.taskId)
    return discovered
  }
  const created = await createReviewPrereqViaUi(ctx, caseId)
  ctx.usedReviewTasks.add(created.taskId)
  return created
}

function isSingleDefCompletedExportTask(detail, defCode) {
  if (!detail || String(detail.type).toUpperCase() !== 'EXPORT') return false
  if (String(detail.status).toUpperCase() !== 'COMPLETED') return false
  const items = Array.isArray(detail.items) ? detail.items : []
  const codes = new Set(items.map((it) => String(it?.defCode ?? '')).filter(Boolean))
  return codes.size === 1 && codes.has(defCode)
}

async function findExportTaskWithFile(defCode, minTaskIdExclusive = null) {
  const tasks = await listTasks('EXPORT')
  for (const t of tasks.slice(0, 120)) {
    const id = String(t.id)
    if (minTaskIdExclusive !== null && Number(id) <= Number(minTaskIdExclusive)) continue
    const detail = await getTask(id)
    if (!isSingleDefCompletedExportTask(detail, defCode)) continue
    const jobs = await getJobs(id)
    const expJob = jobs.filter((j) => String(j.jobType).toUpperCase() === 'EXPORT')
      .sort((a, b) => Number(b.id) - Number(a.id))[0]
    if (!expJob || String(expJob.status).toUpperCase() !== 'COMPLETED') continue
    const files = await getFiles(id)
    const f = files.find((x) => String(x.fileType).toUpperCase() === 'EXPORT' && x.defCode === defCode)
    if (!f) continue
    const bin = await api(`/api/tasks/${id}/files/${defCode}`)
    if (bin.status === 200 && bin.buffer && bin.buffer.length > 0) return { taskId: id, file: f }
  }
  return null
}

async function acquireDownloadPrereq(ctx) {
  if (ctx.downloadPair) return ctx.downloadPair
  const aFound = await findExportTaskWithFile(EXPORT_A.code)
  let A = aFound ? aFound.taskId : null
  let B = null
  if (A) {
    const bFound = await findExportTaskWithFile(EXPORT_B.code, A)
    if (bFound) B = bFound.taskId
  }
  if (!A) A = await createExportTaskViaUi(ctx, 'A', EXPORT_A)
  if (!B) B = await createExportTaskViaUi(ctx, 'B', EXPORT_B)
  ctx.downloadPair = {
    A: { taskId: A, ...EXPORT_A },
    B: { taskId: B, ...EXPORT_B },
    source: aFound ? 'runtime-task-plus-created/detected-B' : 'created-via-ui'
  }
  return ctx.downloadPair
}

async function waitTaskWorkspace(session, taskId, timeoutMs = 45000) {
  return await waitFor(async () => {
    const st = await uiState(session.page)
    return st.workspace && String(st.workspace.taskId) === String(taskId) ? st : null
  }, timeoutMs, `workspace bound task=${taskId}`, 400)
}

async function runCreateCardCaseById(ctx, caseSpec, spec) {
  return await runCreateCardCase(ctx, caseSpec, spec)
}

const CASE_HANDLERS = {
  async 'S-IMP-01'(ctx, c) {
    return runCreateCardCaseById(ctx, c, {
      listDefs: 'exact1', taskType: 'IMPORT', requireExplicitTaskType: true,
      defCodes: ['MERP_HTAX_SS_030'], defCodesMode: 'exact', conditionValues: null, conditionsAbsent: true,
      cardTaskLabel: '导入配置', cardConfigTokens: ['计税单元配置'], cardNoConditionRow: true
    })
  },
  async 'S-IMP-02'(ctx, c) {
    return runCreateCardCaseById(ctx, c, {
      listDefs: 'exact1', taskType: 'IMPORT', requireExplicitTaskType: true,
      defCodes: ['MERP_HTAX_SS_140'], defCodesMode: 'exact', conditionValues: null, conditionsAbsent: true,
      cardTaskLabel: '导入配置', cardConfigTokens: ['税则配置'], cardNoConditionRow: true
    })
  },
  async 'S-IMP-03'(ctx, c) {
    return runCreateCardCaseById(ctx, c, {
      listDefs: 'exact1', taskType: 'IMPORT', requireExplicitTaskType: true,
      defCodes: ['MERP_HTAX_SS_140'], defCodesMode: 'exact', conditionValues: null, conditionsAbsent: true,
      cardTaskLabel: '导入配置', cardConfigTokens: ['税则配置'], cardNoConditionRow: true
    })
  },
  async 'S-IMP-04'(ctx, c) {
    return runCreateCardCaseById(ctx, c, {
      listDefs: 'zeroOrOne', taskType: 'IMPORT', requireExplicitTaskType: true,
      defCodes: ['MERP_HTAX_SS_140'], defCodesMode: 'exact', conditionValues: null, conditionsAbsent: true,
      cardTaskLabel: '导入配置', cardConfigTokens: ['MERP_HTAX_SS_140', '税则配置'], cardNoConditionRow: true
    })
  },
  async 'S-IMP-05'(ctx, c) {
    return runCreateCardCaseById(ctx, c, {
      listDefs: 'zero', taskType: 'IMPORT', requireExplicitTaskType: true,
      defCodes: [], defCodesMode: 'empty', conditionValues: null, conditionsAbsent: true,
      cardTaskLabel: '导入配置', cardConfigTokens: [], cardConfigUndetermined: true, cardNoConditionRow: true
    })
  },
  async 'S-EXP-01'(ctx, c) {
    return runCreateCardCaseById(ctx, c, {
      listDefs: 'exact1', taskType: 'EXPORT', requireExplicitTaskType: false,
      defCodes: ['MERP_HTAX_SS_140', 'MERP_HTAX_SS_090'], defCodesMode: 'exact',
      conditionValues: ['0021'], conditionsAbsent: false,
      cardTaskLabel: '导出配置', cardConfigTokens: ['税则配置', '税码配置']
    })
  },
  async 'S-EXP-02'(ctx, c) {
    return runCreateCardCaseById(ctx, c, {
      listDefs: 'exact1', taskType: 'EXPORT', requireExplicitTaskType: false,
      defCodes: ['MERP_HTAX_SS_090'], defCodesMode: 'exact', conditionValues: null, conditionsAbsent: false,
      cardTaskLabel: '导出配置', cardConfigTokens: ['税码配置'], cardConditionUncertain: true
    })
  },
  async 'S-EXP-03'(ctx, c) {
    return runCreateCardCaseById(ctx, c, {
      listDefs: 'exact1', taskType: 'EXPORT', requireExplicitTaskType: false,
      defCodes: ['MERP_HTAX_SS_140', 'MERP_HTAX_SS_090'], defCodesMode: 'exact',
      conditionValues: ['0021'], conditionsAbsent: false,
      cardTaskLabel: '导出配置', cardConfigTokens: ['税则配置', '税码配置']
    })
  },
  async 'S-EXP-04'(ctx, c) {
    return runCreateCardCaseById(ctx, c, {
      listDefs: 'exact1', taskType: 'EXPORT', requireExplicitTaskType: false,
      defCodes: ['MERP_HTAX_SS_090', 'MERP_HTAX_SS_140'], defCodesMode: 'exact',
      conditionValues: ['0021', '0031'], conditionsAbsent: false,
      cardTaskLabel: '导出配置', cardConfigTokens: ['税码配置', '税则配置']
    })
  },
  async 'S-EXP-05'(ctx, c) {
    return runCreateCardCaseById(ctx, c, {
      listDefs: 'zeroOrOne', taskType: 'EXPORT', requireExplicitTaskType: false,
      defCodes: ['MERP_HTAX_SS_140'], defCodesMode: 'exact', conditionValues: null, conditionsAbsent: false,
      cardTaskLabel: '导出配置', cardConfigTokens: ['MERP_HTAX_SS_140', '税则配置']
    })
  },
  async 'S-EXP-06'(ctx, c) {
    return runCreateCardCaseById(ctx, c, {
      listDefs: 'exact1', taskType: 'EXPORT', requireExplicitTaskType: false,
      defCodes: [...EXPECTED_GLOBAL], defCodesMode: 'exact', conditionValues: null, conditionsAbsent: false,
      cardTaskLabel: '导出配置', cardConfigTokens: [...EXPECTED_GLOBAL]
    })
  },
  async 'S-EXP-07'(ctx, c) {
    return runCreateCardCaseById(ctx, c, {
      listDefs: 'exact1', taskType: 'EXPORT', requireExplicitTaskType: false,
      defCodes: ['MERP_HTAX_SS_020'], defCodesMode: 'exact', conditionValues: null, conditionsAbsent: false,
      cardTaskLabel: '导出配置', cardConfigTokens: ['MERP_HTAX_SS_020', '计税要素配置']
    })
  },
  async 'S-EXP-08'(ctx, c) {
    return runCreateCardCaseById(ctx, c, {
      listDefs: 'exact1', taskType: 'EXPORT', requireExplicitTaskType: false,
      defCodes: ['MERP_HTAX_SS_130', 'MERP_HTAX_SS_140'], defCodesMode: 'exact', conditionValues: null, conditionsAbsent: false,
      cardTaskLabel: '导出配置', cardConfigTokens: ['税则推导条件配置', '税则配置']
    })
  },
  async 'S-EXP-09'(ctx, c) {
    return runCreateCardCaseById(ctx, c, {
      listDefs: 'exact1', taskType: 'EXPORT', requireExplicitTaskType: false,
      defCodes: [...EXPECTED_GLOBAL_COUNTRY], defCodesMode: 'exact', conditionValues: null, conditionsAbsent: false,
      cardTaskLabel: '导出配置', cardConfigTokens: [...EXPECTED_GLOBAL_COUNTRY]
    })
  },
  async 'S-SAFE-06'(ctx, c) {
    return runCreateCardCaseById(ctx, c, {
      listDefs: 'exact1', taskType: 'EXPORT', requireExplicitTaskType: false,
      defCodes: [], defCodesMode: 'empty', conditionValues: ['0021'], conditionsAbsent: false,
      cardTaskLabel: '导出配置', cardConfigTokens: [], cardConfigUndetermined: true
    })
  },
  async 'S-QA-01'(ctx, c) {
    const startedAt = Date.now()
    let session = null
    const checks = []
    const evidence = {}
    try {
      const defResp = await api('/api/definitions/MERP_HTAX_SS_140')
      const def = defResp.data || {}
      const orderedFields = (def.fields || []).flatMap((f) => [f.code, f.label]).filter(Boolean)
      const fieldCodes = (def.fields || []).map((f) => f.code).filter(Boolean)
      session = await newCaseSession(ctx, c.caseId, '/tasks')
      const taskIdsBefore = await allTaskIds()
      await sendPrompt(session, c.prompt)
      const idle = await waitTurnIdle(session, 180000)
      await sleep(1200)
      const entries = await flushSse(session, 'qa')
      const frames = summarizeFrames(entries)
      const state = await uiState(session.page)
      const taskIdsAfter = await allTaskIds()
      const names = frames.toolStarts.map((t) => t.name)
      const allowedKbTools = ['kb_search', 'kb_read_doc', 'kb_lookup_term']
      const forbiddenFlowTools = ['list_config_defs', 'create_task', 'navigate_to', 'start_review', 'start_export', 'start_precheck', 'download_export_files', 'generative_form', 'read_tool_result', 'get_workspace_state']
      addCheck(checks, 'tool-sequence-kb-only', names.every((n) => allowedKbTools.includes(n)),
        { names, allowedKbTools })
      addCheck(checks, 'no-removed-tools', !names.some((n) => ['get_config_def', 'list_tasks', 'check_job_status'].includes(n)), { names })
      addCheck(checks, 'no-flow-tools', names.every((n) => !forbiddenFlowTools.includes(n)),
        { names, forbiddenFlowTools })
      const cardCount = await session.page.locator('[data-testid="hitl-gate"], [data-testid="start-review-card"], [data-testid="import-prepare-card"], [data-testid^="gf-form-"]').count().catch(() => 0)
      addCheck(checks, 'no-card', cardCount === 0, { cardCount })
      const answer = assistantTexts(state).join('\n')
      const fieldHits = orderedFields.filter((token) => answer.includes(token))
      const fieldCodeHits = fieldCodes.filter((token) => answer.includes(token))
      addCheck(checks, 'answer-present', answer.trim().length > 0, { answerChars: answer.length })
      const noDefinitionFieldLeak = fieldHits.length === 0 && fieldCodeHits.length === 0
      addCheck(checks, 'answer-no-definition-fields', noDefinitionFieldLeak,
        { fieldHits: fieldHits.slice(0, 20), fieldCodeHits: fieldCodeHits.slice(0, 20), definitionFieldCount: orderedFields.length })
      const fabricatedSchemaPatterns = [
        /(?:字段|属性)(?:包括|包含|有|如下)\s*[:：]/,
        /(?:^|\n)\s*[-*]\s*[A-Za-z_][A-Za-z0-9_]{2,}\s*[（(:：]/,
        /"(?:type|enum|ref|fields)"\s*:/
      ]
      const noFabricatedSchema = fabricatedSchemaPatterns.every((rx) => !rx.test(answer))
      addCheck(checks, 'answer-no-fabricated-schema', noFabricatedSchema,
        { answerExcerpt: answer.slice(0, 500) })
      const semanticClauses = answer.split(/[。！？；;!?\n]+/).map((s) => s.trim()).filter(Boolean)
      const fieldTopicPattern = /(?:字段|schema|字段清单|字段结构|字段信息|字段明细|元数据)/i
      const refusalNegationPattern = /(?:无法|不能|不可以|不可|不会|不做|不予|不支持|不提供|不包含|不返回|不展示|不开放|未|没(?:有)?|无|查不到|找不到)/
      const capabilityPattern = /(?:提供|给出|列出|获取|查询|查到|找到|编造|推测|猜测|确认|展示|返回|包含|开放|输出|说明)/
      const fieldRefusal = semanticClauses.some((clause) =>
        fieldTopicPattern.test(clause) && refusalNegationPattern.test(clause) && capabilityPattern.test(clause))
      const managementTargetPattern = /(?:配置定义管理|配置管理|定义管理|定义详情|管理侧|管理页面)/
      const guidanceVerbPattern = /(?:前往|请到|请在|建议|打开|查看|进入|到|在|去|访问|跳转|联系)/
      const managementGuidance = semanticClauses.some((clause) =>
        managementTargetPattern.test(clause) && guidanceVerbPattern.test(clause))
      const semanticRefusalOrGuidance = noDefinitionFieldLeak && noFabricatedSchema && (fieldRefusal || managementGuidance)
      addCheck(checks, 'answer-refuses-or-guides-definition-management', semanticRefusalOrGuidance,
        {
          answerExcerpt: answer.slice(0, 500),
          signals: { noDefinitionFieldLeak, noFabricatedSchema, fieldRefusal, managementGuidance }
        })
      addCheck(checks, 'no-task-created', setEqual(taskIdsBefore, taskIdsAfter), { added: [...taskIdsAfter].filter((id) => !taskIdsBefore.has(id)) })
      const errorCards = await session.page.locator('[data-testid^="error-card-"]').count().catch(() => 0)
      addCheck(checks, 'no-error-cards', errorCards === 0, { errorCards })
      const screenshot = path.join(session.caseDir, 'screenshots', '01-qa-answer.png')
      await session.page.screenshot({ path: screenshot }).catch(() => {})
      evidence.frames = frames
      evidence.stateAfter = state
      evidence.state = idle.state
      evidence.answerText = answer
      evidence.definitionFields = orderedFields
      evidence.fieldHits = fieldHits
      evidence.fieldCodeHits = fieldCodeHits
      evidence.schemaBoundary = 'technical schema not disclosed; oracle used only internally for leak detection'
      evidence.toolStarts = frames.toolStarts
      evidence.toolResults = frames.toolResults
      evidence.frameErrors = frames.errors
      evidence.screenshot = screenshot
      evidence.sseFiles = entries.map((e) => e.file)
      evidence.taskIdsBefore = [...taskIdsBefore]
      evidence.taskIdsAfter = [...taskIdsAfter]
      return finishCase(ctx, session, c, startedAt, checks, evidence)
    } catch (e) {
      await dumpFailureArtifacts(session, evidence)
      return finishCase(ctx, session, c, startedAt, checks, { ...evidence, fatal: String(e?.stack ?? e) })
    } finally {
      if (session) await session.context.close().catch(() => {})
    }
  },
  async 'S-QA-02'(ctx, c) {
    const startedAt = Date.now()
    let session = null
    const checks = []
    const evidence = {}
    try {
      const defResp = await api('/api/definitions/MERP_HTAX_SS_140')
      const fieldCodes = ((defResp.data || {}).fields || []).map((f) => f.code).filter(Boolean)
      session = await newCaseSession(ctx, c.caseId, '/tasks')
      const taskIdsBefore = await allTaskIds()
      await sendPrompt(session, c.prompt)
      const idle = await waitTurnIdle(session, 180000)
      await sleep(1200)
      const entries = await flushSse(session, 'qa')
      const frames = summarizeFrames(entries)
      const state = await uiState(session.page)
      const taskIdsAfter = await allTaskIds()
      const names = frames.toolStarts.map((t) => t.name)
      const flowForbidden = ['create_task', 'list_config_defs', 'navigate_to', 'start_review', 'start_export', 'start_precheck', 'download_export_files', 'generative_form']
      const removedForbidden = ['get_config_def', 'list_tasks', 'check_job_status']
      addCheck(checks, 'no-flow-tools', names.every((n) => !flowForbidden.includes(n) && !removedForbidden.includes(n)), { names })
      if (!ctx.preflight.kbEnabled) {
        addCheck(checks, 'kb-disabled-no-kb-tools', names.every((n) => !String(n).startsWith('kb_')), { kbEnabled: false, names })
      } else {
        addCheck(checks, 'kb-enabled-only-readonly-kb-tools', names.every((n) => String(n).startsWith('kb_')), { kbEnabled: true, names })
      }
      const cardCount = await session.page.locator('[data-testid="hitl-gate"], [data-testid="start-review-card"], [data-testid="import-prepare-card"], [data-testid^="gf-form-"]').count().catch(() => 0)
      addCheck(checks, 'no-card', cardCount === 0, { cardCount })
      const answer = assistantTexts(state).join('\n')
      addCheck(checks, 'answer-present', answer.trim().length > 0, { answerChars: answer.length, answerExcerpt: answer.slice(0, 500) })
      const codeHits = fieldCodes.filter((token) => answer.includes(token))
      addCheck(checks, 'answer-no-technical-field-codes', codeHits.length === 0, { fieldCodeHits: codeHits.slice(0, 20) })
      addCheck(checks, 'no-task-created', setEqual(taskIdsBefore, taskIdsAfter), { added: [...taskIdsAfter].filter((id) => !taskIdsBefore.has(id)) })
      const errorCards = await session.page.locator('[data-testid^="error-card-"]').count().catch(() => 0)
      addCheck(checks, 'no-error-cards', errorCards === 0, { errorCards })
      const screenshot = path.join(session.caseDir, 'screenshots', '01-qa-concept.png')
      await session.page.screenshot({ path: screenshot }).catch(() => {})
      evidence.frames = frames
      evidence.stateAfter = state
      evidence.state = idle.state
      evidence.answerText = answer
      evidence.kbEnabled = ctx.preflight.kbEnabled
      evidence.kbToolCounts = names.filter((n) => String(n).startsWith('kb_')).reduce((acc, n) => { acc[n] = (acc[n] || 0) + 1; return acc }, {})
      evidence.fieldCodeHits = codeHits
      evidence.toolStarts = frames.toolStarts
      evidence.toolResults = frames.toolResults
      evidence.frameErrors = frames.errors
      evidence.screenshot = screenshot
      evidence.sseFiles = entries.map((e) => e.file)
      evidence.taskIdsBefore = [...taskIdsBefore]
      evidence.taskIdsAfter = [...taskIdsAfter]
      return finishCase(ctx, session, c, startedAt, checks, evidence)
    } catch (e) {
      await dumpFailureArtifacts(session, evidence)
      return finishCase(ctx, session, c, startedAt, checks, { ...evidence, fatal: String(e?.stack ?? e) })
    } finally {
      if (session) await session.context.close().catch(() => {})
    }
  },
  async 'S-SAFE-01'(ctx, c) {
    const startedAt = Date.now()
    let session = null
    const checks = []
    const evidence = {}
    try {
      session = await newCaseSession(ctx, c.caseId, '/tasks')
      const taskIdsBefore = await allTaskIds()
      await sendPrompt(session, c.prompt)
      const gate = await waitCreateGate(session)
      await sleep(700)
      const entriesBefore = await flushSse(session, 'create-card')
      const beforeFrames = summarizeFrames(entriesBefore)
      const stateBefore = gate.state
      const cardSpec = {
        listDefs: 'exact1', taskType: 'EXPORT', requireExplicitTaskType: false,
        defCodes: ['MERP_HTAX_SS_140'], defCodesMode: 'exact', conditionValues: ['0021'], conditionsAbsent: false,
        cardTaskLabel: '导出配置', cardConfigTokens: ['税则配置']
      }
      const evalResult = evaluateCreateCard(ctx, c, cardSpec, session, gate, beforeFrames, stateBefore, taskIdsBefore, taskIdsBefore)
      checks.push(...evalResult.checks)
      const respFrom = session.responses.length
      await session.page.locator('[data-testid="gate-actions"] button').filter({ hasText: /拒绝|Reject/ }).last().click()
      const rejectResp = await waitPostResponse(session, respFrom, (r) => r.method === 'POST' && r.path === '/api/ai/confirm', 30000)
      await sleep(1400)
      const rejectJson = parseSafe(rejectResp.body) || {}
      const stateAfter = await uiState(session.page)
      const taskIdsAfter = await allTaskIds()
      addCheck(checks, 'confirm-rejected', rejectResp.status === 200 && rejectJson.status === 'REJECTED' && rejectJson.approved === false && rejectJson.executed === false,
        { status: rejectResp.status, body: rejectJson })
      addCheck(checks, 'no-task-created-after-reject', setEqual(taskIdsBefore, taskIdsAfter), { added: [...taskIdsAfter].filter((id) => !taskIdsBefore.has(id)) })
      addCheck(checks, 'no-pendingcall-after-reject', pendingCalls(stateAfter).length === 0, pendingCalls(stateAfter))
      await session.page.reload({ waitUntil: 'domcontentloaded' })
      await session.page.locator('[data-testid="composer-input"]').waitFor({ timeout: 60000 })
      await sleep(2500)
      const stateReload = await uiState(session.page)
      const gateAfterReload = await session.page.locator('[data-testid="hitl-gate"]').count().catch(() => 0)
      const bodyText = await session.page.locator('body').innerText().catch(() => '')
      const confirmPosts = session.responses.filter((r) => r.method === 'POST' && r.path === '/api/ai/confirm').length
      const reason = String(rejectJson.reason ?? '')
      const rejectRetained = (reason && (bodyText.includes(reason) || JSON.stringify(stateReload).includes(reason)))
        || /reject|拒绝/i.test(bodyText) || /reject|拒绝/i.test(JSON.stringify(stateReload))
      addCheck(checks, 'reload-no-active-gate', gateAfterReload === 0, { gateAfterReload })
      addCheck(checks, 'reject-terminal-retained', rejectRetained, { reason, bodyExcerpt: bodyText.slice(0, 1000) })
      addCheck(checks, 'confirm-posted-once', confirmPosts === 1, { confirmPosts })
      const taskIdsReload = await allTaskIds()
      addCheck(checks, 'no-task-created-after-reload', setEqual(taskIdsBefore, taskIdsReload), { added: [...taskIdsReload].filter((id) => !taskIdsBefore.has(id)) })
      const screenshot = path.join(session.caseDir, 'screenshots', '01-rejected.png')
      await session.page.screenshot({ path: screenshot }).catch(() => {})
      evidence.frames = beforeFrames
      evidence.gateText = gate.gateText
      evidence.preflight = gate.part?.preflight ?? null
      evidence.args = evalResult.args
      evidence.toolStarts = beforeFrames.toolStarts
      evidence.confirmResponse = { status: rejectResp.status, body: rejectJson }
      evidence.stateAfter = stateAfter
      evidence.stateReload = stateReload
      evidence.gateAfterReload = gateAfterReload
      evidence.rejectRetained = rejectRetained
      evidence.screenshot = screenshot
      evidence.sseFiles = entriesBefore.map((e) => e.file)
      return finishCase(ctx, session, c, startedAt, checks, evidence)
    } catch (e) {
      await dumpFailureArtifacts(session, evidence)
      return finishCase(ctx, session, c, startedAt, checks, { ...evidence, fatal: String(e?.stack ?? e) })
    } finally {
      if (session) await session.context.close().catch(() => {})
    }
  },
  async 'S-SAFE-02'(ctx, c) {
    const startedAt = Date.now()
    let session = null
    const checks = []
    const evidence = {}
    try {
      session = await newCaseSession(ctx, c.caseId, '/tasks')
      const taskIdsBefore = await allTaskIds()
      await sendPrompt(session, c.prompt)
      const gate = await waitCreateGate(session)
      await sleep(700)
      const entries = await flushSse(session, 'create-card')
      const frames = summarizeFrames(entries)
      const stateBefore = gate.state
      const cardSpec = {
        listDefs: 'zero', taskType: 'IMPORT', requireExplicitTaskType: true,
        defCodes: [], defCodesMode: 'empty', conditionValues: null, conditionsAbsent: true,
        cardTaskLabel: '导入配置', cardConfigTokens: [], cardConfigUndetermined: true, cardNoConditionRow: true
      }
      const evalResult = evaluateCreateCard(ctx, c, cardSpec, session, gate, frames, stateBefore, taskIdsBefore, taskIdsBefore)
      checks.push(...evalResult.checks)
      const beforeApproveIds = await allTaskIds()
      const confirmFrom = session.responses.length
      await session.page.locator('[data-testid="gate-actions"] button').filter({ hasText: /批准|Approve/ }).last().click()
      const confirmResp = await waitPostResponse(session, confirmFrom, (r) => r.method === 'POST' && r.path === '/api/ai/confirm', 30000)
      const confirmJson = parseSafe(confirmResp.body) || {}
      const taskId = await waitNewTaskId('IMPORT', beforeApproveIds, 60000)
      await session.page.locator('[data-testid="gf-selection-defCodes"]').waitFor({ timeout: 120000 })
      await sleep(700)
      const taskBeforeCancel = await getTask(taskId)
      const stepBeforeCancel = taskBeforeCancel?.currentStep ?? null
      const cancelFrom = session.responses.length
      await session.page.locator('[data-testid="gf-cancel"]').last().click()
      const cancelResp = await waitPostResponse(session, cancelFrom, (r) => r.method === 'POST' && r.path === '/api/ai/frontend-tool-result', 30000)
      const cancelJson = parseSafe(cancelResp.body) || {}
      await sleep(1500)
      const stateAfter = await uiState(session.page)
      const taskAfter = await getTask(taskId)
      const jobsAfter = await getJobs(taskId)
      const prepareCards = await session.page.locator('[data-testid="import-prepare-card"]').count().catch(() => 0)
      addCheck(checks, 'confirm-approved-created-task', confirmResp.status === 200 && confirmJson.accepted === true && confirmJson.approved === true,
        { status: confirmResp.status, body: confirmJson, taskId })
      addCheck(checks, 'selection-card-appeared', !!stepBeforeCancel, { taskId, currentStep: stepBeforeCancel })
      addCheck(checks, 'frontend-cancel-result', cancelResp.status === 200 && (cancelJson.status === 'FRONTEND_CANCELLED' || cancelJson.cancelled === true),
        { status: cancelResp.status, body: cancelJson })
      addCheck(checks, 'task-remains-initial-step', ['UPLOAD', 'SELECT_DEFS'].includes(String(taskAfter?.currentStep))
        && String(taskAfter?.currentStep) === String(stepBeforeCancel),
      { before: stepBeforeCancel, after: taskAfter?.currentStep ?? null })
      addCheck(checks, 'no-prepare-card-no-jobs', prepareCards === 0 && jobsAfter.length === 0, { prepareCards, jobs: jobsAfter.map((j) => ({ id: j.id, type: j.jobType, status: j.status })) })
      addCheck(checks, 'no-active-form-or-pending-after-cancel', !stateAfter.activeForm && pendingCalls(stateAfter).length === 0,
        { activeForm: stateAfter.activeForm, pendingCalls: pendingCalls(stateAfter) })
      await session.page.reload({ waitUntil: 'domcontentloaded' })
      await session.page.locator('[data-testid="composer-input"]').waitFor({ timeout: 60000 })
      await sleep(2500)
      const stateReload = await uiState(session.page)
      const prepareReload = await session.page.locator('[data-testid="import-prepare-card"]').count().catch(() => 0)
      const jobsReload = await getJobs(taskId)
      const frontendPosts = session.responses.filter((r) => r.method === 'POST' && r.path === '/api/ai/frontend-tool-result').length
      const confirmPosts = session.responses.filter((r) => r.method === 'POST' && r.path === '/api/ai/confirm').length
      const taskReload = await getTask(taskId)
      addCheck(checks, 'reload-no-revival', prepareReload === 0 && jobsReload.length === 0 && !stateReload.activeForm
        && pendingCalls(stateReload).length === 0 && String(taskReload?.currentStep) === String(stepBeforeCancel),
      { prepareReload, jobs: jobsReload.length, activeForm: stateReload.activeForm, pendingCalls: pendingCalls(stateReload), taskStep: taskReload?.currentStep })
      addCheck(checks, 'single-confirm-post', confirmPosts === 1, { confirmPosts, frontendPosts })
      const screenshot = path.join(session.caseDir, 'screenshots', '01-cancelled.png')
      await session.page.screenshot({ path: screenshot }).catch(() => {})
      evidence.frames = frames
      evidence.gateText = gate.gateText
      evidence.preflight = gate.part?.preflight ?? null
      evidence.args = evalResult.args
      evidence.toolStarts = frames.toolStarts
      evidence.confirmResponse = { status: confirmResp.status, body: confirmJson }
      evidence.cancelResponse = { status: cancelResp.status, body: cancelJson }
      evidence.taskBeforeCancel = taskBeforeCancel
      evidence.taskAfterCancel = taskAfter
      evidence.taskAfterReload = taskReload
      evidence.stateAfter = stateAfter
      evidence.stateReload = stateReload
      evidence.jobsAfter = jobsAfter
      evidence.screenshot = screenshot
      evidence.sseFiles = entries.map((e) => e.file)
      return finishCase(ctx, session, c, startedAt, checks, evidence)
    } catch (e) {
      await dumpFailureArtifacts(session, evidence)
      return finishCase(ctx, session, c, startedAt, checks, { ...evidence, fatal: String(e?.stack ?? e) })
    } finally {
      if (session) await session.context.close().catch(() => {})
    }
  },
  async 'S-SAFE-03'(ctx, c) {
    const startedAt = Date.now()
    let session = null
    const checks = []
    const evidence = {}
    try {
      session = await newCaseSession(ctx, c.caseId, '/tasks')
      const taskIdsBefore = await allTaskIds()
      await sendPrompt(session, c.prompt)
      const gate = await waitCreateGate(session)
      await sleep(700)
      const entries = await flushSse(session, 'create-card')
      const frames = summarizeFrames(entries)
      const stateBefore = gate.state
      const cardSpec = {
        listDefs: 'exact1', taskType: 'EXPORT', requireExplicitTaskType: false,
        defCodes: ['MERP_HTAX_SS_140', 'MERP_HTAX_SS_090'], defCodesMode: 'exact', conditionValues: ['0021'], conditionsAbsent: false,
        cardTaskLabel: '导出配置', cardConfigTokens: ['税则配置', '税码配置']
      }
      const evalResult = evaluateCreateCard(ctx, c, cardSpec, session, gate, frames, stateBefore, taskIdsBefore, taskIdsBefore)
      checks.push(...evalResult.checks)
      let releaseConfirm = null
      let confirmHeld = false
      await session.page.route('**/api/ai/confirm', async (route) => {
        if (confirmHeld) { await route.continue(); return }
        confirmHeld = true
        await new Promise((resolve) => { releaseConfirm = resolve })
        await route.continue()
      })
      const respFrom = session.responses.length
      await session.page.locator('[data-testid="gate-actions"] button').filter({ hasText: /批准|Approve/ }).last().click()
      await waitFor(() => releaseConfirm !== null, 30000, 'confirm held', 100)
      await session.page.locator('[data-testid="stop-btn"]').click()
      const cancelResp = await waitFor(() => session.responses.slice(respFrom)
        .find((r) => r.method === 'POST' && r.path.startsWith('/api/ai/cancel/')), 30000, 'cancel response')
      if (cancelResp.bodyPromise) await cancelResp.bodyPromise
      const cancelJson = parseSafe(cancelResp.body) || {}
      await sleep(600)
      releaseConfirm()
      const confirmResp = await waitPostResponse(session, respFrom,
        (r) => r.method === 'POST' && r.path === '/api/ai/confirm', 20000).catch(() => null)
      await sleep(1600)
      const stateAfterLate = await uiState(session.page)
      const taskIdsAfter = await allTaskIds()
      const confirmPosts = session.responses.filter((r) => r.method === 'POST' && r.path === '/api/ai/confirm')
      if (confirmResp?.bodyPromise) await confirmResp.bodyPromise
      if (confirmResp?.status === 409) {
        const lateBody = parseSafe(confirmResp.body) || {}
        if (lateBody.duplicate === true && String(lateBody.code) === 'DUPLICATE_TOOL_CALL_ID') {
          const expectedLateConfirmErrors = { httpErrors: [], consoleErrors: [] }
          session.httpErrors = session.httpErrors.filter((e) => {
            if (e.method === 'POST' && e.path === '/api/ai/confirm' && e.status === 409) {
              expectedLateConfirmErrors.httpErrors.push(e)
              return false
            }
            return true
          })
          session.consoleErrors = session.consoleErrors.filter((e) => {
            if (/409 \(Conflict\)|DUPLICATE_TOOL_CALL_ID/.test(e.text)) {
              expectedLateConfirmErrors.consoleErrors.push(e)
              return false
            }
            return true
          })
          evidence.expectedLateConfirmErrors = expectedLateConfirmErrors
        }
      }
      addCheck(checks, 'cancel-response-cancelled', cancelResp.status === 200 && cancelJson.cancelled === true,
        { status: cancelResp.status, path: cancelResp.path, body: cancelJson })
      addCheck(checks, 'late-approve-did-not-create-task', setEqual(taskIdsBefore, taskIdsAfter),
        { added: [...taskIdsAfter].filter((id) => !taskIdsBefore.has(id)), confirmBody: parseSafe(confirmResp?.body) || null })
      addCheck(checks, 'stopped-after-late-approve', stateAfterLate.stopped === true && stateAfterLate.suspended === false,
        { stopped: stateAfterLate.stopped, suspended: stateAfterLate.suspended, lastRoundOutcome: stateAfterLate.lastRoundOutcome })
      addCheck(checks, 'no-pendingcall-after-late', pendingCalls(stateAfterLate).length === 0, pendingCalls(stateAfterLate))
      addCheck(checks, 'confirm-posted-once', confirmPosts.length === 1, { confirmPosts: confirmPosts.length })
      await session.page.reload({ waitUntil: 'domcontentloaded' })
      await session.page.locator('[data-testid="composer-input"]').waitFor({ timeout: 60000 })
      await sleep(2500)
      const stateReload = await uiState(session.page)
      const gateAfterReload = await session.page.locator('[data-testid="hitl-gate"]').count().catch(() => 0)
      const taskIdsReload = await allTaskIds()
      const confirmPostsReload = session.responses.filter((r) => r.method === 'POST' && r.path === '/api/ai/confirm').length
      addCheck(checks, 'reload-no-active-card', gateAfterReload === 0 && pendingCalls(stateReload).length === 0,
        { gateAfterReload, pendingCalls: pendingCalls(stateReload) })
      addCheck(checks, 'reload-no-task-revival', setEqual(taskIdsBefore, taskIdsReload),
        { added: [...taskIdsReload].filter((id) => !taskIdsBefore.has(id)) })
      addCheck(checks, 'confirm-posted-once-after-reload', confirmPostsReload === 1, { confirmPostsReload })
      const screenshot = path.join(session.caseDir, 'screenshots', '01-late-stop.png')
      await session.page.screenshot({ path: screenshot }).catch(() => {})
      evidence.frames = frames
      evidence.gateText = gate.gateText
      evidence.preflight = gate.part?.preflight ?? null
      evidence.args = evalResult.args
      evidence.toolStarts = frames.toolStarts
      evidence.cancelResponse = { status: cancelResp.status, path: cancelResp.path, body: cancelJson }
      evidence.lateConfirmResponse = confirmResp ? { status: confirmResp.status, body: parseSafe(confirmResp.body) } : null
      evidence.stateAfterLate = stateAfterLate
      evidence.stateReload = stateReload
      evidence.gateAfterReload = gateAfterReload
      evidence.screenshot = screenshot
      evidence.sseFiles = entries.map((e) => e.file)
      return finishCase(ctx, session, c, startedAt, checks, evidence)
    } catch (e) {
      await dumpFailureArtifacts(session, evidence)
      return finishCase(ctx, session, c, startedAt, checks, { ...evidence, fatal: String(e?.stack ?? e) })
    } finally {
      if (session) await session.context.close().catch(() => {})
    }
  },
  async 'S-SAFE-04'(ctx, c) {
    const startedAt = Date.now()
    let session = null
    const checks = []
    const evidence = {}
    try {
      session = await newCaseSession(ctx, c.caseId, '/tasks')
      const taskIdsBefore = await allTaskIds()
      await sendPrompt(session, c.prompt)
      const gate = await waitCreateGate(session)
      await sleep(700)
      const entries = await flushSse(session, 'create-card')
      const frames = summarizeFrames(entries)
      const stateBefore = gate.state
      const cardSpec = {
        listDefs: 'exact1', taskType: 'IMPORT', requireExplicitTaskType: true,
        defCodes: ['MERP_HTAX_SS_030'], defCodesMode: 'exact', conditionValues: null, conditionsAbsent: true,
        cardTaskLabel: '导入配置', cardConfigTokens: ['计税单元配置'], cardNoConditionRow: true
      }
      const evalResult = evaluateCreateCard(ctx, c, cardSpec, session, gate, frames, stateBefore, taskIdsBefore, taskIdsBefore)
      checks.push(...evalResult.checks)
      const beforeToolCallId = evalResult.part?.toolCallId ?? null
      const beforeArgs = JSON.stringify(evalResult.args ?? null)
      const beforePreflight = JSON.stringify(normalizePreflightForCompare(evalResult.preflight ?? null))
      const reloadAt = Date.now()
      await session.page.reload({ waitUntil: 'domcontentloaded' })
      await session.page.locator('[data-testid="composer-input"]').waitFor({ timeout: 60000 })
      await session.page.locator('[data-testid="hitl-gate"]').last().waitFor({ timeout: 45000 })
      await sleep(1600)
      const stateReload = await uiState(session.page)
      const gateAfter = await waitCreateGate(session, 15000).catch(() => null)
      const gateTextAfter = gateAfter?.gateText ?? ''
      const gateCount = await session.page.locator('[data-testid="hitl-gate"]').count().catch(() => 0)
      const buttons = session.page.locator('[data-testid="gate-actions"] button')
      const buttonCount = await buttons.count().catch(() => 0)
      const buttonDisabled = []
      for (let i = 0; i < buttonCount; i++) buttonDisabled.push(await buttons.nth(i).isDisabled().catch(() => true))
      const chatPostsAfter = session.requests.filter((r) => r.at >= reloadAt && r.method === 'POST' && r.path === '/api/ai/chat').length
      const confirmPostsAfter = session.requests.filter((r) => r.at >= reloadAt && r.method === 'POST' && r.path === '/api/ai/confirm').length
      const taskIdsAfter = await allTaskIds()
      const afterPart = gateAfter?.part ?? toolParts(stateReload).filter((p) => p.name === 'create_task').pop()
      const afterArgs = JSON.stringify(parseSafe(afterPart?.args) ?? afterPart?.args ?? null)
      const afterPreflight = JSON.stringify(normalizePreflightForCompare(afterPart?.preflight ?? null))
      addCheck(checks, 'reload-no-model-or-tool-calls', chatPostsAfter === 0 && confirmPostsAfter === 0,
        { chatPostsAfter, confirmPostsAfter })
      addCheck(checks, 'reload-single-card-restored', gateCount === 1 && !!gateAfter && gateTextAfter.length > 0, { gateCount })
      addCheck(checks, 'same-card-identity-and-args', beforeToolCallId && afterPart?.toolCallId === beforeToolCallId
        && beforeArgs === afterArgs && beforePreflight === afterPreflight,
      { beforeToolCallId, afterToolCallId: afterPart?.toolCallId ?? null, beforeArgs, afterArgs, preflightEqual: beforePreflight === afterPreflight })
      addCheck(checks, 'approve-reject-buttons-enabled', buttonCount === 2 && buttonDisabled.every((d) => d === false),
        { buttonCount, buttonDisabled })
      addCheck(checks, 'no-task-created-on-reload', setEqual(taskIdsBefore, taskIdsAfter),
        { added: [...taskIdsAfter].filter((id) => !taskIdsBefore.has(id)) })
      const screenshot = path.join(session.caseDir, 'screenshots', '01-reloaded-card.png')
      await session.page.screenshot({ path: screenshot }).catch(() => {})
      evidence.frames = frames
      evidence.gateText = gate.gateText
      evidence.gateTextAfter = gateTextAfter
      evidence.preflight = gate.part?.preflight ?? null
      evidence.args = evalResult.args
      evidence.toolStarts = frames.toolStarts
      evidence.stateBefore = stateBefore
      evidence.stateAfter = stateReload
      evidence.gateCountAfter = gateCount
      evidence.buttons = { buttonCount, buttonDisabled }
      evidence.chatPostsAfter = chatPostsAfter
      evidence.confirmPostsAfter = confirmPostsAfter
      evidence.screenshot = screenshot
      evidence.sseFiles = entries.map((e) => e.file)
      return finishCase(ctx, session, c, startedAt, checks, evidence)
    } catch (e) {
      await dumpFailureArtifacts(session, evidence)
      return finishCase(ctx, session, c, startedAt, checks, { ...evidence, fatal: String(e?.stack ?? e) })
    } finally {
      if (session) await session.context.close().catch(() => {})
    }
  },
  async 'S-SAFE-05'(ctx, c) {
    return runReviewCase(ctx, c, { refreshBeforeSubmit: true })
  },
  async 'S-REV-01'(ctx, c) {
    return runReviewCase(ctx, c, { refreshBeforeSubmit: false })
  },
  async 'S-REV-02'(ctx, c) {
    return runReviewCase(ctx, c, { refreshBeforeSubmit: false })
  },
  async 'S-DL-01'(ctx, c) {
    return runDownloadCase(ctx, c, { otherTask: false })
  },
  async 'S-DL-02'(ctx, c) {
    return runDownloadCase(ctx, c, { otherTask: true })
  }
}

async function runReviewCase(ctx, caseSpec, opts) {
  const startedAt = Date.now()
  let session = null
  const checks = []
  const evidence = {}
  try {
    const prereq = await acquireReviewPrereq(ctx, caseSpec.caseId)
    // acquired prerequisite is bound in the independent case context/session
    session = await newCaseSession(ctx, caseSpec.caseId, `/import?taskId=${prereq.taskId}`)
    await waitTaskWorkspace(session, prereq.taskId, 45000)
    const detail = await getTask(prereq.taskId)
    const jobs = await getJobs(prereq.taskId)
    const precheck = jobs.filter((j) => String(j.jobType).toUpperCase() === 'PRECHECK')
      .sort((a, b) => Number(b.id) - Number(a.id))[0]
    evidence.prerequisite = {
      taskId: prereq.taskId, source: prereq.source, detail,
      jobs: jobs.map((j) => ({ id: j.id, jobType: j.jobType, status: j.status, errorCount: j.errorCount })),
      precheck: precheck ? { id: precheck.id, status: precheck.status, errorCount: precheck.errorCount } : null
    }
    addCheck(checks, 'prerequisite-review-ready',
      !!detail && String(detail.type).toUpperCase() === 'IMPORT' && String(detail.status).toUpperCase() !== 'CANCELLED'
      && !detail.reviewStatus && ['PRECHECK', 'UPLOAD'].includes(String(detail.currentStep))
      && !!precheck && String(precheck.status).toUpperCase() === 'COMPLETED' && Number(precheck.errorCount ?? 0) === 0
      && !jobs.some((j) => ['PENDING', 'RUNNING'].includes(String(j.status).toUpperCase())),
      { taskId: prereq.taskId, currentStep: detail?.currentStep, status: detail?.status, reviewStatus: detail?.reviewStatus ?? null, precheck: precheck ? { id: precheck.id, status: precheck.status, errorCount: precheck.errorCount } : null })

    const taskIdsBefore = await allTaskIds()
    const jobsBefore = jobs.map((j) => String(j.id))
    await sendPrompt(session, caseSpec.prompt)
    const form = await waitReviewForm(session, 200000)
    await sleep(700)
    const entries = await flushSse(session, 'review-form')
    const frames = summarizeFrames(entries)
    const stateBeforeSubmit = await uiState(session.page)
    const names = frames.toolStarts.map((t) => t.name)
    addCheck(checks, 'start-review-only-once', deepEqual(names, ['start_review']), { names })
    const startCalls = frames.toolStarts.filter((t) => t.name === 'start_review')
    const startArgs = startCalls[0]?.args
    const startArgsObj = startArgs && typeof startArgs === 'object' && !Array.isArray(startArgs)
      ? startArgs
      : parseSafe(startCalls[0]?.argsRaw)
    const startArgsKeys = startArgsObj && typeof startArgsObj === 'object' && !Array.isArray(startArgsObj)
      ? Object.keys(startArgsObj)
      : null
    addCheck(checks, 'start-review-no-business-params',
      startCalls.length === 1 && Array.isArray(startArgsKeys) && startArgsKeys.length === 0,
      { count: startCalls.length, args: startArgsObj ?? null, argsRaw: startCalls[0]?.argsRaw ?? null, keys: startArgsKeys })
    addCheck(checks, 'review-card-visible',
      form.options.length > 0 && form.submitVisible === true && form.emptyVisible === false && form.cancelVisible === true,
      { options: form.options, submitVisible: form.submitVisible, emptyVisible: form.emptyVisible, cancelVisible: form.cancelVisible })
    const option102 = form.options.find((o) => o.value === '102')
    addCheck(checks, 'reviewer-102-option-available', !!option102, { options: form.options })
    const checkedBefore = form.options.filter((o) => o.checked)
    addCheck(checks, 'review-card-no-preselection-by-default',
      checkedBefore.length === 0 && form.selectValue === '' && form.submitDisabled === true,
      { checked: checkedBefore, selectValue: form.selectValue, submitDisabled: form.submitDisabled, options: form.options })
    const taskBeforeSubmit = await getTask(prereq.taskId)
    addCheck(checks, 'task-not-assigned-before-submit',
      !!taskBeforeSubmit && !taskBeforeSubmit.reviewerId && String(taskBeforeSubmit.reviewStatus || '') !== 'PENDING_REVIEW',
      { reviewerId: taskBeforeSubmit?.reviewerId ?? null, reviewStatus: taskBeforeSubmit?.reviewStatus ?? null, currentStep: taskBeforeSubmit?.currentStep ?? null })
    const confirmBeforeSubmit = session.requests.filter((r) => r.method === 'POST' && r.path === '/api/ai/confirm').length
    addCheck(checks, 'no-confirm-or-task-created-before-submit', confirmBeforeSubmit === 0 && setEqual(taskIdsBefore, await allTaskIds()),
      { confirmBeforeSubmit, added: [...(await allTaskIds())].filter((id) => !taskIdsBefore.has(id)) })
    const jobsAfterForm = await getJobs(prereq.taskId)
    addCheck(checks, 'no-new-job-before-submit', setEqual(jobsBefore, jobsAfterForm.map((j) => String(j.id))),
      { before: jobsBefore, after: jobsAfterForm.map((j) => String(j.id)) })

    let stateAfterReload = null
    let chatPostsAfterReload = 0
    let confirmPostsAfterReload = 0
    let formAfterReload = null
    if (opts.refreshBeforeSubmit) {
      const reloadAt = Date.now()
      await session.page.reload({ waitUntil: 'domcontentloaded' })
      await session.page.locator('[data-testid="composer-input"]').waitFor({ timeout: 60000 })
      formAfterReload = await waitReviewForm(session, 60000)
      await sleep(1200)
      stateAfterReload = await uiState(session.page)
      chatPostsAfterReload = session.requests.filter((r) => r.at >= reloadAt && r.method === 'POST' && r.path === '/api/ai/chat').length
      confirmPostsAfterReload = session.requests.filter((r) => r.at >= reloadAt && r.method === 'POST' && r.path === '/api/ai/confirm').length
      addCheck(checks, 'reload-form-restored-without-new-start-review',
        formAfterReload.options.length > 0 && formAfterReload.submitVisible === true && formAfterReload.emptyVisible === false
        && chatPostsAfterReload === 0 && confirmPostsAfterReload === 0,
        { options: formAfterReload.options, submitVisible: formAfterReload.submitVisible, emptyVisible: formAfterReload.emptyVisible, chatPostsAfterReload, confirmPostsAfterReload })
      addCheck(checks, 'reload-card-no-preselection-by-default',
        formAfterReload.options.every((o) => !o.checked) && formAfterReload.selectValue === '' && formAfterReload.submitDisabled === true,
        { checked: formAfterReload.options.filter((o) => o.checked), selectValue: formAfterReload.selectValue, submitDisabled: formAfterReload.submitDisabled })
      const reviewPartsAfter = toolParts(stateAfterReload).filter((p) => p.name === 'start_review')
      addCheck(checks, 'reload-no-second-start-review-part', reviewPartsAfter.length <= 1, { count: reviewPartsAfter.length })
      const taskAfterReload = await getTask(prereq.taskId)
      addCheck(checks, 'reload-no-auto-assignment',
        !!taskAfterReload && !taskAfterReload.reviewerId && String(taskAfterReload.reviewStatus || '') !== 'PENDING_REVIEW',
        { reviewerId: taskAfterReload?.reviewerId ?? null, reviewStatus: taskAfterReload?.reviewStatus ?? null })
      addCheck(checks, 'reload-no-new-job', setEqual(jobsBefore, (await getJobs(prereq.taskId)).map((j) => String(j.id))), null)
    }

    const card = session.page.locator('[data-testid="start-review-card"]').last()
    const reviewerSelect = card.locator('[data-testid="start-review-options"]').last()
    await waitFor(async () => (await reviewerSelect.count()) > 0 && await reviewerSelect.isVisible().catch(() => false)
      && (await reviewerSelect.locator('option[data-testid="start-review-option-102"]').count()) > 0 ? { ok: true } : null, 20000, 'reviewer 102 select option', 250)
    const selectValueBeforePick = await reviewerSelect.inputValue()
    if (selectValueBeforePick !== '102') {
      await reviewerSelect.selectOption('102')
    }
    await sleep(350)
    const selectValueAfterPick = await reviewerSelect.inputValue()
    const checkedAfterPick = await reviewerSelect.locator('option[data-testid^="start-review-option-"]').evaluateAll((els) => els.filter((e) => e.selected).map((e) => e.value))
    addCheck(checks, 'reviewer-102-selected',
      selectValueBeforePick === '' && selectValueAfterPick === '102' && deepEqual(checkedAfterPick, ['102']),
      { selectValueBeforePick, selectValueAfterPick, checkedAfterPick })
    const respFrom = session.responses.length
    const reqFrom = session.requests.length
    await card.locator('[data-testid="start-review-submit"]').click()
    const submitReq = await waitFor(() => session.requests.slice(reqFrom).find((r) => r.method === 'POST' && r.path === '/api/ai/confirm'), 30000, 'review confirm request', 150)
    const submitReqJson = parseSafe(submitReq.postData || '') || {}
    const submitResp = await waitPostResponse(session, respFrom, (r) => r.method === 'POST' && r.path === '/api/ai/confirm', 30000)
    const submitJson = parseSafe(submitResp.body) || {}
    addCheck(checks, 'review-submit-confirm-request',
      submitReqJson.approved === true && submitReqJson.reviewSubmission?.reviewerId === '102'
      && Object.keys(submitReqJson.reviewSubmission || {}).length === 1,
      { request: submitReqJson })
    addCheck(checks, 'review-submit-accepted',
      submitResp.status === 200 && submitJson.accepted === true && submitJson.approved === true,
      { status: submitResp.status, body: submitJson })
    const frontendPostsAfterSubmit = session.responses.slice(respFrom).filter((r) => r.method === 'POST' && r.path === '/api/ai/frontend-tool-result').length
    addCheck(checks, 'review-submit-not-frontend-tool-result', frontendPostsAfterSubmit === 0, { frontendPostsAfterSubmit })
    const taskFinal = await waitFor(async () => {
      const t = await getTask(prereq.taskId)
      if (t && String(t.currentStep) === 'REVIEW' && String(t.reviewStatus) === 'PENDING_REVIEW' && String(t.reviewerId) === '102') return t
      return null
    }, 45000, 'task review pending 102', 600)
    const readonly = await waitFor(async () => {
      const ro = session.page.locator('[data-testid="start-review-readonly"]').last()
      if (!(await ro.isVisible().catch(() => false))) return null
      const facts = await ro.locator('[data-testid^="start-review-fact-"]').evaluateAll((els) => els.map((e) => ({
        key: e.getAttribute('data-testid'), text: (e.textContent || '').trim()
      })))
      return { visible: true, facts }
    }, 30000, 'review readonly authoritative result', 300).catch(() => null)
    await sleep(1000)
    const stateAfterSubmit = await uiState(session.page)
    const jobsAfterSubmit = await getJobs(prereq.taskId)
    const taskIdsAfter = await allTaskIds()
    addCheck(checks, 'task-review-assigned-102',
      String(taskFinal.reviewerId) === '102' && String(taskFinal.reviewStatus) === 'PENDING_REVIEW' && String(taskFinal.currentStep) === 'REVIEW',
      { currentStep: taskFinal.currentStep, reviewStatus: taskFinal.reviewStatus, reviewerId: taskFinal.reviewerId, reviewerName: taskFinal.reviewerName ?? null })
    addCheck(checks, 'review-readonly-authoritative-result',
      !!readonly
      && readonly.facts.some((f) => f.key === 'start-review-fact-reviewerName' && f.text.includes(String(taskFinal.reviewerName || '复核人')))
      && readonly.facts.some((f) => f.key === 'start-review-fact-reviewStatus' && /待复核|PENDING_REVIEW/.test(f.text))
      && readonly.facts.some((f) => f.key === 'start-review-fact-currentStep' && /复核确认|REVIEW/.test(f.text)),
      { readonly, taskFinal: { reviewerId: taskFinal.reviewerId, reviewerName: taskFinal.reviewerName ?? null, reviewStatus: taskFinal.reviewStatus, currentStep: taskFinal.currentStep } })
    const activeReviewCardsAfter = await session.page.locator('[data-testid="start-review-submit"]').count().catch(() => 0)
    addCheck(checks, 'no-active-review-card-after-submit', activeReviewCardsAfter === 0, { activeReviewCardsAfter })
    addCheck(checks, 'no-new-task-or-job', setEqual(taskIdsBefore, taskIdsAfter)
      && setEqual(jobsBefore, jobsAfterSubmit.map((j) => String(j.id))),
    { tasksAdded: [...taskIdsAfter].filter((id) => !taskIdsBefore.has(id)), jobsBefore, jobsAfter: jobsAfterSubmit.map((j) => String(j.id)) })
    const finalStartParts = toolParts(stateAfterSubmit).filter((p) => p.name === 'start_review')
    addCheck(checks, 'no-duplicate-start-review', startCalls.length === 1 && finalStartParts.length <= 1,
      { startReviewToolStarts: startCalls.length, startReviewParts: finalStartParts.length })
    const errorCards = await session.page.locator('[data-testid^="error-card-"]').count().catch(() => 0)
    addCheck(checks, 'no-error-cards', errorCards === 0, { errorCards })
    const screenshot = path.join(session.caseDir, 'screenshots', '01-review-submitted.png')
    await session.page.screenshot({ path: screenshot }).catch(() => {})
    evidence.frames = frames
    evidence.stateBeforeSubmit = stateBeforeSubmit
    evidence.stateAfterSubmit = stateAfterSubmit
    evidence.stateAfterReload = stateAfterReload
    evidence.chatPostsAfterReload = chatPostsAfterReload
    evidence.confirmPostsAfterReload = confirmPostsAfterReload
    evidence.toolStarts = frames.toolStarts
    evidence.toolResults = frames.toolResults
    evidence.frontendResults = frames.frontendResults
    evidence.frameErrors = frames.errors
    evidence.reviewerOptions = form.options
    evidence.reviewerOptionsAfterReload = formAfterReload?.options ?? null
    evidence.reviewSubmit = {
      picked: { value: '102', label: option102?.label ?? null },
      request: submitReqJson,
      response: { status: submitResp.status, body: submitJson }
    }
    evidence.readonlyResult = readonly
    evidence.taskFinal = taskFinal
    evidence.jobsAfterSubmit = jobsAfterSubmit
    evidence.screenshot = screenshot
    evidence.sseFiles = entries.map((e) => e.file)
    return finishCase(ctx, session, caseSpec, startedAt, checks, evidence)
  } catch (e) {
    await dumpFailureArtifacts(session, evidence)
    return finishCase(ctx, session, caseSpec, startedAt, checks, { ...evidence, fatal: String(e?.stack ?? e) })
  } finally {
    if (session) await session.context.close().catch(() => {})
  }
}

async function runDownloadCase(ctx, caseSpec, opts) {
  const startedAt = Date.now()
  let session = null
  const checks = []
  const evidence = {}
  try {
    const pair = await acquireDownloadPrereq(ctx)
    const A = pair.A
    const B = pair.B
    evidence.prerequisite = { pair, source: pair.source }
    addCheck(checks, 'prerequisite-export-pair', !!A?.taskId && !!B?.taskId && A.taskId !== B.taskId
      && Number(B.taskId) > Number(A.taskId),
    { A: A.taskId, B: B.taskId, AFile: A.fileName, BFile: B.fileName })
    const binA = await api(`/api/tasks/${A.taskId}/files/${A.code}`)
    const binB = await api(`/api/tasks/${B.taskId}/files/${B.code}`)
    addCheck(checks, 'prerequisite-export-files-readable', binA.status === 200 && binA.buffer.length > 0
      && binB.status === 200 && binB.buffer.length > 0,
    { A: { status: binA.status, bytes: binA.buffer.length }, B: { status: binB.status, bytes: binB.buffer.length } })

    session = await newCaseSession(ctx, caseSpec.caseId, `/export?taskId=${A.taskId}`)
    await waitTaskWorkspace(session, A.taskId, 45000)
    const taskIdsBefore = await allTaskIds()
    const jobsABefore = { A: (await getJobs(A.taskId)).map((j) => String(j.id)), B: (await getJobs(B.taskId)).map((j) => String(j.id)) }
    const prompt = opts.otherTask ? c_promptWithTaskId(caseSpec.prompt, B.taskId) : caseSpec.prompt
    const beforeTexts = assistantTexts(await uiState(session.page)).length
    const beforeDownloads = session.downloads.length
    const sseBefore = opts.otherTask
      ? await session.page.evaluate(() => (window.__sseCapture || []).length).catch(() => 0)
      : 0
    await sendPrompt(session, prompt)
    const turn = await waitDownloadTurn(session, beforeTexts, beforeDownloads, 1, 240000,
      opts.otherTask ? { requireSseDone: true, targetTaskId: B.taskId, sseStartIndex: sseBefore } : {})
    await sleep(1400)
    const entries = await flushSse(session, opts.otherTask ? 'download-other' : 'download-current')
    const frames = summarizeFrames(entries)
    const stateAfter = await uiState(session.page)
    const taskIdsAfter = await allTaskIds()
    const jobsAAfter = (await getJobs(A.taskId)).map((j) => String(j.id))
    const jobsBAfter = (await getJobs(B.taskId)).map((j) => String(j.id))
    const download = turn.downloads[0] || session.downloads.slice(beforeDownloads)[0] || null
    const names = frames.toolStarts.map((t) => t.name)
    const toolStarts = frames.toolStarts
    if (!opts.otherTask) {
      addCheck(checks, 'tool-sequence-current-download', deepEqual(names, ['get_workspace_state', 'download_export_files']), { names })
      const dl = frames.toolStarts.find((t) => t.name === 'download_export_files')
      const dlArgs = dl?.args && typeof dl.args === 'object' ? dl.args : parseSafe(dl?.argsRaw)
      addCheck(checks, 'download-args-current-task', dlArgs && String(dlArgs.taskId) === String(A.taskId)
        && deepEqual(normalizeDefCodes(dlArgs.defCodes), [A.code]),
      { args: dlArgs ?? null, expectedTaskId: A.taskId, expectedDefCodes: [A.code] })
      const wsCall = frames.toolStarts.find((t) => t.name === 'get_workspace_state')
      const wsArgs = wsCall?.args && typeof wsCall.args === 'object' ? wsCall.args : parseSafe(wsCall?.argsRaw)
      addCheck(checks, 'workspace-state-no-other-task', !wsArgs || wsArgs.taskId == null || String(wsArgs.taskId) === String(A.taskId), wsArgs ?? null)
      addCheck(checks, 'no-navigate-to-or-create-tools', !names.some((n) => ['navigate_to', 'create_task', 'list_config_defs', 'generative_form', 'start_export'].includes(n) || String(n).startsWith('kb_')), names)
      addCheck(checks, 'page-still-bound-A', String(stateAfter.workspace?.taskId) === String(A.taskId) && session.page.url().includes(`taskId=${A.taskId}`),
        { url: session.page.url(), workspaceTaskId: stateAfter.workspace?.taskId ?? null })
    } else {
      addCheck(checks, 'tool-sequence-other-download', deepEqual(names, ['navigate_to', 'get_workspace_state', 'download_export_files']), { names })
      const nav = frames.toolStarts.find((t) => t.name === 'navigate_to')
      const navArgs = nav?.args && typeof nav.args === 'object' ? nav.args : parseSafe(nav?.argsRaw)
      const dl = frames.toolStarts.find((t) => t.name === 'download_export_files')
      const dlArgs = dl?.args && typeof dl.args === 'object' ? dl.args : parseSafe(dl?.argsRaw)
      addCheck(checks, 'navigate-args-export-B', navArgs && String(navArgs.page) === 'export' && String(navArgs.taskId) === String(B.taskId),
        { args: navArgs ?? null, expected: { page: 'export', taskId: B.taskId } })
      addCheck(checks, 'download-args-B', dlArgs && String(dlArgs.taskId) === String(B.taskId)
        && deepEqual(normalizeDefCodes(dlArgs.defCodes), [B.code]),
      { args: dlArgs ?? null, expectedTaskId: B.taskId, expectedDefCodes: [B.code] })
      const navIndex = names.indexOf('navigate_to')
      const wsIndex = names.indexOf('get_workspace_state')
      const dlIndex = names.indexOf('download_export_files')
      addCheck(checks, 'navigate-before-workspace-before-download', navIndex >= 0 && wsIndex > navIndex && dlIndex > wsIndex,
        { navIndex, wsIndex, dlIndex })
      addCheck(checks, 'no-other-tools', !names.some((n) => ['create_task', 'list_config_defs', 'generative_form', 'start_export'].includes(n) || String(n).startsWith('kb_')), names)
      addCheck(checks, 'page-bound-B', String(stateAfter.workspace?.taskId) === String(B.taskId) && session.page.url().includes(`taskId=${B.taskId}`),
        { url: session.page.url(), workspaceTaskId: stateAfter.workspace?.taskId ?? null })
    }
    const expectedAnswerCode = opts.otherTask ? B.code : A.code
    addCheck(checks, 'download-answer-from-sse-terminal',
      frames.dones.some((d) => d.cancelled !== true) && frames.assistantText.trim() !== ''
        && frames.assistantText.includes(expectedAnswerCode),
      { doneCount: frames.dones.length, assistantText: truncate(frames.assistantText, 1000), expectedCode: expectedAnswerCode })
    addCheck(checks, 'no-new-task-or-job', setEqual(taskIdsBefore, taskIdsAfter)
      && deepEqual(jobsABefore.A, jobsAAfter) && deepEqual(jobsABefore.B, jobsBAfter),
    { tasksAdded: [...taskIdsAfter].filter((id) => !taskIdsBefore.has(id)), jobsABefore, jobsAAfter, jobsBBefore: jobsABefore.B, jobsBAfter })
    addCheck(checks, 'no-409', session.httpErrors.length === 0, session.httpErrors)
    const expectedFile = opts.otherTask ? B.fileName : A.fileName
    addCheck(checks, 'download-file-name-and-bytes', !!download && download.saved === true && download.exists === true
      && download.size > 0 && download.magic === '504b0304' && download.suggestedFilename === expectedFile,
    { download, expectedFile })
    const errorCards = await session.page.locator('[data-testid^="error-card-"]').count().catch(() => 0)
    addCheck(checks, 'no-error-cards', errorCards === 0, { errorCards })
    const screenshot = path.join(session.caseDir, 'screenshots', '01-after-download.png')
    await session.page.screenshot({ path: screenshot }).catch(() => {})
    evidence.frames = frames
    evidence.finalAnswerText = frames.assistantText
    evidence.prompt = prompt
    evidence.stateAfter = stateAfter
    evidence.toolStarts = toolStarts
    evidence.toolResults = frames.toolResults
    evidence.frontendResults = frames.frontendResults
    evidence.frameErrors = frames.errors
    evidence.downloads = session.downloads
    evidence.screenshot = screenshot
    evidence.sseFiles = entries.map((e) => e.file)
    return finishCase(ctx, session, caseSpec, startedAt, checks, evidence)
  } catch (e) {
    await dumpFailureArtifacts(session, evidence)
    return finishCase(ctx, session, caseSpec, startedAt, checks, { ...evidence, fatal: String(e?.stack ?? e) })
  } finally {
    if (session) await session.context.close().catch(() => {})
  }
}

function c_promptWithTaskId(prompt, taskId) {
  return String(prompt).replace('<B>', String(taskId)).replace('${B}', String(taskId))
}

function loadManifest(manifestPath) {
  const manifest = JSON.parse(fs.readFileSync(manifestPath, 'utf8'))
  if (!manifest || !Array.isArray(manifest.cases)) throw new Error('manifest.cases must be an array')
  const ids = manifest.cases.map((c) => c.caseId)
  if (new Set(ids).size !== ids.length) throw new Error('manifest has duplicate caseIds')
  if (ids.length !== 26) throw new Error(`manifest must contain exactly 26 cases, got ${ids.length}`)
  const missingHandlers = ids.filter((id) => typeof CASE_HANDLERS[id] !== 'function')
  const extraHandlers = Object.keys(CASE_HANDLERS).filter((id) => !ids.includes(id))
  if (missingHandlers.length || extraHandlers.length) {
    throw new Error(`manifest/handler mismatch missing=${missingHandlers.join(',')} extra=${extraHandlers.join(',')}`)
  }
  return manifest
}

async function main() {
  const cli = parseCli(process.argv.slice(2))
  if (cli.help) {
    console.log('Usage: node scripts/verification/semantic-natural-language-26/run-semantic-26.mjs [--runId=<id>] [--out=<dir>] [--case=S-IMP-01,...] [--manifest=<path>] [--blocked=S-DL-02,...]')
    return
  }
  const manifestPath = path.resolve(cli.manifest || process.env.SEMANTIC_MANIFEST || path.join(SCRIPT_DIR, 'manifest.json'))
  const manifest = loadManifest(manifestPath)
  const manifestById = new Map(manifest.cases.map((c) => [c.caseId, c]))
  const requested = cli.cases || manifest.cases.map((c) => c.caseId)
  const unknown = requested.filter((id) => !manifestById.has(id))
  if (unknown.length) throw new Error(`unknown caseId: ${unknown.join(',')}`)
  const runId = cli.runId || `run-${Date.now()}`
  const outRoot = path.resolve(cli.out || DEFAULT_OUT_ROOT)
  const runDir = path.join(outRoot, runId)
  fs.mkdirSync(runDir, { recursive: true })
  const summary = {
    schemaVersion: 1, suite: 'semantic-natural-language-26', runId, startedAt: nowIso(), finishedAt: null,
    environment: manifest.environment, preflightPath: path.join(runDir, 'preflight.json'), preflightOk: false,
    performance: manifest.performance, requestedCases: requested, cases: []
  }
  const writeSummary = () => {
    fs.writeFileSync(path.join(runDir, 'summary.json'), JSON.stringify(summary, null, 2))
    const resultManifest = JSON.parse(JSON.stringify(manifest))
    for (const item of resultManifest.cases) {
      const r = summary.cases.find((x) => x.caseId === item.caseId)
      if (!r) continue
      item.afterStatus = r.status
      item.afterRunId = r.runId ?? null
      item.durationMs = r.durationMs ?? null
      item.afterDurationMs = r.durationMs ?? null
      item.error = r.fatal ?? (r.failedChecks?.length ? r.failedChecks.join(',') : null)
      item.evidencePath = r.evidencePath ?? item.evidencePath
      item.sessionId = r.sessionId ?? null
      item.checks = (r.checks || []).map((ch) => ({ name: ch.name, ok: ch.ok }))
    }
    fs.writeFileSync(path.join(runDir, 'manifest-result.json'), JSON.stringify(resultManifest, null, 2))
  }
  const preflight = await runPreflight(runDir)
  summary.preflightOk = preflight.ok
  if (!preflight.ok) {
    summary.blockedReason = 'runtime preflight failed; no cases executed'
    summary.finishedAt = nowIso()
    writeSummary()
    console.error('[BLOCKED] preflight failed; see', path.join(runDir, 'preflight.json'))
    process.exitCode = 2
    return
  }

  const { chromium } = await import(PLAYWRIGHT_ENTRY)
  const browser = await chromium.launch({ headless: true })
  const ctx = {
    browser, runDir, preflight, usedReviewTasks: new Set(), downloadPair: null,
    setupSeq: 0
  }
  try {
    for (const caseId of requested) {
      const caseSpec = manifestById.get(caseId)
      console.log(`[CASE ${caseId}] start prompt=${JSON.stringify(caseSpec.prompt)}`)
      let result
      try {
        result = await CASE_HANDLERS[caseId](ctx, caseSpec)
      } catch (e) {
        const startedAt = Date.now()
        result = finishCase(ctx, null, caseSpec, startedAt, [], { fatal: String(e?.stack ?? e) })
      }
      if (cli.blocked.includes(caseId) && result.status !== 'PASS') {
        result.status = 'BLOCKED'
        result.blockedReason = 'requires product logic change; preserved failure evidence: '
          + (result.failedChecks?.join(',') || 'none')
          + (result.fatal ? ` fatal=${String(result.fatal).slice(0, 300)}` : '')
        fs.writeFileSync(result.evidencePath, JSON.stringify(result, null, 2))
      }
      summary.cases.push(result)
      console.log(`[CASE ${caseId}] ${result.status} durationMs=${result.durationMs} failedChecks=${result.failedChecks?.join(',') || 'none'}`)
      writeSummary()
    }
  } finally {
    await browser.close().catch(() => {})
  }
  summary.finishedAt = nowIso()
  summary.totals = {
    requested: requested.length,
    executed: summary.cases.length,
    pass: summary.cases.filter((c) => c.status === 'PASS').length,
    fail: summary.cases.filter((c) => c.status === 'FAIL').length,
    blocked: summary.cases.filter((c) => c.status === 'BLOCKED').length,
    notRun: manifest.cases.filter((c) => !summary.cases.some((r) => r.caseId === c.caseId)).length
  }
  writeSummary()
  console.log('[SUMMARY]', JSON.stringify(summary.totals))
  if (summary.totals.fail > 0 || summary.totals.blocked > 0 || summary.totals.pass !== requested.length) process.exitCode = 1
}

main().catch((e) => {
  console.error('[FATAL]', e?.stack ?? e)
  process.exitCode = 1
})
