import {mkdir, writeFile} from 'node:fs/promises'
import path from 'node:path'
import {createHash, randomUUID} from 'node:crypto'
import {execFile} from 'node:child_process'
import {promisify} from 'node:util'
import {fileURLToPath} from 'node:url'
import {
    classifyCancelProbe,
    createLoadRunner,
    diffRedisCommandStats,
    formatSseFrames,
    parseApiLoadConfig,
    planPairedDeletes,
    shouldRetrySseEof,
    summarizeLatencies
} from './load-support.mjs'

function isConversationDelta(frame) {
    return frame !== null && typeof frame === 'object' && typeof frame.kind === 'string'
        && !Object.prototype.hasOwnProperty.call(frame, 'type')
}

function frameKind(frame) {
    return frame?.kind ?? frame?.type ?? null
}

function frameField(frame, name) {
    if (frame === null || frame === undefined) return undefined
    if (frame[name] !== undefined) return frame[name]
    return frame.payload?.[name]
}

function numericSeq(value) {
    if (typeof value === 'number') return Number.isSafeInteger(value) && value >= 0 ? value : null
    if (typeof value === 'string' && /^\d+$/.test(value)) {
        const parsed = Number(value)
        return Number.isSafeInteger(parsed) ? parsed : null
    }
    return null
}

function assertConversationDelta(frame, expectedConversationId, previousSeq = null) {
    assert(frame !== null && typeof frame === 'object' && !Array.isArray(frame),
        'ConversationDelta frame must be an object')
    assert(!Object.prototype.hasOwnProperty.call(frame, 'type')
        && !Object.prototype.hasOwnProperty.call(frame, 'seq'),
        'legacy chat frame must not enter conversation stream')
    assert(typeof frame.kind === 'string' && frame.kind.length > 0, 'ConversationDelta kind missing')
    assert(typeof frame.conversationId === 'string' && frame.conversationId === expectedConversationId,
        `ConversationDelta conversationId mismatch: ${frame.conversationId ?? 'missing'}`)
    assert(typeof frame.version === 'number' && Number.isSafeInteger(frame.version) && frame.version >= 0,
        'ConversationDelta version must be a non-negative integer')
    assert(typeof frame.eventSeq === 'number' && Number.isSafeInteger(frame.eventSeq) && frame.eventSeq > 0,
        'ConversationDelta eventSeq must be a positive integer')
    assert(typeof frame.runId === 'string' && frame.runId.length > 0, 'ConversationDelta runId missing')
    assert(frame.payload !== null && typeof frame.payload === 'object' && !Array.isArray(frame.payload),
        'ConversationDelta payload must be an object')
    if (previousSeq !== null) {
        assert(frame.eventSeq > previousSeq,
            `conversation eventSeq must increase: ${frame.eventSeq} <= ${previousSeq}`)
    }
}

function isTerminalFrame(frame) {
    if (frame === null || frame === undefined || typeof frame !== 'object') return false
    if (frame.kind !== 'terminal') return false
    const payload = frame.payload
    if (payload === null || typeof payload !== 'object' || Array.isArray(payload)) return false
    return typeof payload.outcome === 'string' && payload.outcome.trim().length > 0
}

function isErrorTerminalFrame(frame) {
    if (frame === null || frame === undefined) return false
    if (frame.kind === 'terminal') {
        const outcome = String(frame.payload?.outcome ?? '').trim().toUpperCase()
        return outcome === 'FAILED' || outcome === 'ERROR'
    }
    return frame.type === 'error'
}

function conversationIdFromRunId(runId) {
    assert(typeof runId === 'string' && runId.length > 0, 'runId is required to derive conversationId')
    const separator = runId.lastIndexOf('.')
    assert(separator > 0 && separator < runId.length - 1,
        `runId must be <conversationId>.<canonical-lowercase-uuid>: ${runId}`)
    return runId.slice(0, separator)
}

function frameEvidence(frame) {
    if (frame === null || frame === undefined) return null
    return {
        type: frame.type ?? null,
        kind: frame.kind ?? null,
        name: frameField(frame, 'name') ?? null,
        conversationId: frame.conversationId ?? null,
        version: frame.version ?? null,
        runId: frame.runId ?? null,
        toolCallId: frameField(frame, 'toolCallId') ?? null,
        seq: typeof frame.seq === 'number' ? frame.seq : null,
        eventSeq: typeof frame.eventSeq === 'number' ? frame.eventSeq : null,
        replay: frame.replay ?? null,
        outcome: frameField(frame, 'outcome') ?? null,
        code: frameField(frame, 'code') ?? null,
        errorCode: frameField(frame, 'errorCode') ?? null,
        cancelled: frameField(frame, 'cancelled') ?? null,
        status: frameField(frame, 'status') ?? null,
        transcriptDegraded: frameField(frame, 'transcriptDegraded') ?? null,
        historyComplete: frameField(frame, 'historyComplete') ?? null,
        turnEndCode: frameField(frame, 'turnEnd')?.code ?? null
    }
}

const baseInput = process.env.BASE_URL?.trim()
if (!baseInput) throw new Error('BASE_URL is required')
const base = new URL(baseInput)
if (!['http:', 'https:'].includes(base.protocol) || base.username || base.password || base.search || base.hash) {
    throw new Error('BASE_URL must be an absolute HTTP(S) URL without credentials, query, or fragment')
}
if (process.env.EVAL_ISOLATED_ENV !== 'true') throw new Error('EVAL_ISOLATED_ENV=true is required')
if (process.env.EVAL_ALLOW_WRITES !== 'true') throw new Error('EVAL_ALLOW_WRITES=true is required')
const localHosts = new Set(['localhost', '127.0.0.1', '::1', '[::1]'])
if (!localHosts.has(base.hostname) && process.env.EVAL_CONFIRM_REMOTE !== 'true') {
    throw new Error('EVAL_CONFIRM_REMOTE=true is required for a remote BASE_URL')
}
const tenantId = process.env.TENANT_ID?.trim()
const userId = process.env.USER_ID?.trim()
if (!tenantId || !userId) throw new Error('TENANT_ID and USER_ID are required')
const modelConcurrencyConfigured = Number.parseInt(process.env.EVAL_MODEL_CONCURRENCY ?? '6', 10)
if (!Number.isInteger(modelConcurrencyConfigured) || modelConcurrencyConfigured < 1 || modelConcurrencyConfigured > 10) {
    throw new Error('EVAL_MODEL_CONCURRENCY must be an integer between 1 and 10')
}
const timeoutMs = Number.parseInt(process.env.TIMEOUT_MS ?? '120000', 10)
const SSE_EOF_RETRY_ATTEMPTS = 8
const SSE_EOF_RETRY_DELAY_MS = 200
const CANCEL_STATUS_POLL_ATTEMPTS = 180
const CANCEL_STATUS_POLL_INTERVAL_MS = 250
const outDirInput = process.env.OUT_DIR?.trim()
if (!outDirInput) throw new Error('OUT_DIR is required and must be outside the repository')
const outDir = path.resolve(outDirInput)
const repoRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../..')
const outDirRelative = path.relative(repoRoot, outDir)
if (outDirRelative === '' || (!outDirRelative.startsWith(`..${path.sep}`) && outDirRelative !== '..')
    || path.isAbsolute(outDirRelative)) {
    throw new Error('OUT_DIR must be outside the repository')
}
function boundedId(value, maxLength) {
    return value.length <= maxLength
        ? value
        : createHash('sha256').update(value).digest('hex').slice(0, maxLength)
}
function newSessionId() {
    const raw = createHash('sha256').update(randomUUID()).digest('hex').slice(0, 12)
    return String(Number.parseInt(raw, 16) || 1)
}
const runPrefix = boundedId(process.env.COVERAGE_PREFIX?.trim() || `core-${randomUUID()}`, 16)
const apiLoadConfig = parseApiLoadConfig(process.env)
const redisVerificationEnabled = process.env.EVAL_ENABLE_REDIS_VERIFY === 'true'
const redisCli = process.env.REDIS_CLI?.trim() || process.env.MEMURAI_CLI?.trim() || 'redis-cli'
const redisHost = process.env.REDIS_HOST?.trim() || '127.0.0.1'
const redisPort = process.env.REDIS_PORT?.trim() || '6379'
const redisDb = process.env.REDIS_DB?.trim() || '0'
if (!/^\d+$/.test(redisPort) || !/^\d+$/.test(redisDb)) throw new Error('REDIS_PORT and REDIS_DB must be non-negative integers')
const execFileAsync = promisify(execFile)
const redisConnectionArgs = [
    '--raw', '-h', redisHost, '-p', redisPort, '-n', redisDb,
    ...(process.env.REDIS_CLUSTER === 'true' ? ['-c'] : []),
    ...(process.env.REDIS_TLS === 'true' ? ['--tls'] : [])
]
const redisEvidence = {
    status: 'NOT_RUN',
    directlyVerifiedByCoreCoverage: false,
    mode: 'READ_ONLY_REDIS_CLI',
    preCleanup: {status: 'NOT_RUN', keys: {}, assertions: []},
    postCleanup: {status: 'NOT_RUN', keys: {}, assertions: []},
    note: redisVerificationEnabled
        ? '等待本轮真实 redis-cli 定向只读与清理后复核；静态实现不构成直验。'
        : 'EVAL_ENABLE_REDIS_VERIFY is not true: real Redis verification NOT_RUN; API coverage cannot become overall PASS.'
}
const redisClusterEnabled = process.env.REDIS_CLUSTER === 'true'
const clusterCommandStats = {
    status: redisClusterEnabled && apiLoadConfig.enabled ? 'PENDING' : 'NOT_RUN',
    mode: 'PER_MASTER_INFO_COMMANDSTATS_DELTA',
    before: {status: 'NOT_RUN', nodes: {}},
    after: {status: 'NOT_RUN', nodes: {}},
    deltas: {},
    error: null,
    note: 'Cumulative counters are snapshots only; this run uses after-before increments for every master.'
}
const createdTasks = new Set()
const createdSessions = new Set()
const loadCreatedSessions = new Set()
const loadCreatedTasks = new Set()
const loadActiveRuns = new Set()
const loadFeedbackMessageIds = new Set()
const loadSessionIds = []
const loadBaselines = {captured: false, tasks: new Set(), runs: new Set()}
const activeRuns = new Set()
const cleanupLog = []
const cleanupErrors = []
const coreCleanupErrors = []
let modelInFlight = 0
let maxObservedInFlight = 0
let modelFailure = null
const modelWaiters = []
const safelyRecoveredModelErrors = new WeakSet()

const API_LOAD_PLAN = [
    {
        key: 'GET /api/ai/health',
        route: 'GET /api/ai/health',
        variant: 'shared-readonly',
        scenario: 'shared-readonly',
        note: '200 or 503 with a code is accepted by the existing health semantics'
    },
    {
        key: 'GET /api/ai/tools',
        route: 'GET /api/ai/tools',
        variant: 'shared-readonly',
        scenario: 'shared-readonly',
        note: 'toolNames must still disclose create_task'
    },
    {
        key: 'GET /api/ai/tenants',
        route: 'GET /api/ai/tenants',
        variant: 'shared-readonly',
        scenario: 'shared-readonly',
        note: 'current identity must remain in the directory'
    },
    {
        key: 'GET /api/ai/kb/status',
        route: 'GET /api/ai/kb/status',
        variant: 'shared-readonly',
        scenario: 'shared-readonly'
    },
    {
        key: 'GET /api/ai/kb/docs', route: 'GET /api/ai/kb/docs', variant: 'shared-readonly', scenario: 'shared-readonly'},
    {key: 'GET /api/ai/runs', route: 'GET /api/ai/runs', variant: 'shared-readonly', scenario: 'shared-readonly'},
    {
        key: 'GET /api/ai/runs/{runId}',
        route: 'GET /api/ai/runs/{runId}',
        variant: 'shared-readonly',
        scenario: 'shared-readonly'
    },
    {
        key: 'GET /api/ai/conversations/{conversationId}/snapshot',
        route: 'GET /api/ai/conversations/{conversationId}/snapshot',
        variant: 'shared-readonly',
        scenario: 'shared-readonly',
        note: 'terminal conversation snapshot must be IDLE with no active run and full message/pending projections'
    },
    {
        key: 'GET /api/ai/history/{sessionId}',
        route: 'GET /api/ai/history/{sessionId}',
        variant: 'shared-readonly',
        scenario: 'shared-readonly'
    },
    {
        key: 'GET /api/ai/context/{sessionId}',
        route: 'GET /api/ai/context/{sessionId}',
        variant: 'shared-readonly',
        scenario: 'shared-readonly'
    },
    {
        key: 'GET /api/ai/pending/{runId}',
        route: 'GET /api/ai/pending/{runId}',
        variant: 'shared-readonly',
        scenario: 'shared-readonly',
        note: 'after cancellation pending entries may be CANCELLED; shape is asserted, not PENDING'
    },
    {
        key: 'GET /api/ai/conversations/{conversationId}/feedback',
        route: 'GET /api/ai/conversations/{conversationId}/feedback',
        variant: 'shared-readonly',
        scenario: 'shared-readonly',
        note: 'per-conversation feedback map messageId -> rating'
    },
    {
        key: 'GET /api/ai/cancel/{runId}',
        route: 'GET /api/ai/cancel/{runId}',
        variant: 'shared-readonly',
        scenario: 'shared-readonly'
    },
    {
        key: 'GET /api/ai/conversations/{conversationId}/events',
        route: 'GET /api/ai/conversations/{conversationId}/events',
        variant: 'shared-readonly',
        scenario: 'shared-readonly',
        note: 'ReplayPage JSON with status/highSeq/lowSeq and monotonically ordered eventSeq deltas'
    },
    {
        key: 'GET /api/ai/conversations/{conversationId}/stream [sse-replay]',
        route: 'GET /api/ai/conversations/{conversationId}/stream',
        variant: 'sse-replay',
        scenario: 'shared-readonly',
        note: 'real SSE replay from cursor 0 until the terminal ConversationDelta; X-High-Seq must match the replay page'
    },
    {
        key: 'POST /api/ai/cancel/{runId} [terminal-idempotent]',
        route: 'POST /api/ai/cancel/{runId}',
        variant: 'terminal-idempotent',
        scenario: 'terminal-idempotent',
        note: 'run is already CANCELLED; this is not a first cancel of a running run'
    },
    {
        key: 'POST /api/ai/frontend-tool-claim [terminal-noop]',
        route: 'POST /api/ai/frontend-tool-claim',
        variant: 'terminal-noop',
        scenario: 'terminal-idempotent',
        note: 'claims against the terminal CANCELLED run are read-only no-ops returning won=false/outcome=CANCELLED'
    },
    {
        key: 'POST /api/ai/cancel/client-request',
        route: 'POST /api/ai/cancel/client-request',
        variant: 'independent-session-tombstone',
        scenario: 'independent-resource',
        note: 'each request uses a unique session and clientRequestId; tombstone session purged in finally'
    },
    {
        key: 'POST /api/ai/feedback',
        route: 'POST /api/ai/feedback',
        variant: 'independent-message-id',
        scenario: 'independent-resource',
        note: 'each request uses a unique messageId and is removed with rating=0 in finally'
    },
    {
        key: 'GET /api/ai/session/{sessionId}/status',
        route: 'GET /api/ai/session/{sessionId}/status',
        variant: 'shared-readonly',
        scenario: 'shared-readonly',
        note: 'read-only session projection for the active shared session'
    },
    {
        key: 'POST /api/ai/session',
        route: 'POST /api/ai/session',
        variant: 'independent-resource',
        scenario: 'independent-resource',
        serial: true,
        note: 'serial on purpose: the millisecond id generator can legitimately answer 503 on same-millisecond collisions; serial measurement avoids manufactured collisions and does not retry them away'
    },
    {
        key: 'DELETE /api/ai/session/{sessionId}',
        route: 'DELETE /api/ai/session/{sessionId}',
        variant: 'paired-delete',
        scenario: 'paired-delete',
        pairedDeletes: true,
        note: 'deletes only sessions created successfully by the previous entry; configured=created count, skipped=remaining planned slots, zero targets are SKIPPED'
    }
]

const apiLoad = {
    enabled: apiLoadConfig.enabled,
    ran: false,
    status: 'NOT_RUN',
    config: {
        concurrency: apiLoadConfig.concurrency,
        requestsPerEndpoint: apiLoadConfig.requestsPerEndpoint
    },
    maxObservedApiInFlight: 0,
    skipped: 0,
    scriptTimeoutCancelled: 0,
    complete: null,
    planned: API_LOAD_PLAN.map((plan) => plan.key),
    endpoints: {},
    clusterCommandStats,
    cleanup: {done: true, detail: 'no load-created resources'},
    cleanupErrors: [],
    fatalError: null,
    notes: apiLoadConfig.enabled
        ? []
        : ['EVAL_ENABLE_API_LOAD is not true: API load stage NOT_RUN; NOT_RUN is not PASS']
}

class CoverageError extends Error {
}

class PlainTextModelResponseError extends CoverageError {
}

class ScriptTimeoutCancelError extends CoverageError {
    constructor(runId, lastSeq, waitKind, realCode, recovered, httpStatus = null) {
        super(`SCRIPT_TIMEOUT_CANCEL waitKind=${waitKind} runId=${runId ?? 'unknown'} lastSeq=${lastSeq ?? 0} `
            + `realCode=${realCode ?? 'unknown'} cancelRecovered=${recovered}`)
        this.classification = 'SCRIPT_TIMEOUT_CANCEL'
        this.runId = runId
        this.lastSeq = lastSeq
        this.waitKind = waitKind
        this.realCode = realCode
        this.cancelRecovered = recovered
        this.httpStatus = httpStatus
    }
}

function isScriptTimeout(error) {
    return error instanceof Error && error.name === 'TimeoutError'
}

function scriptTimeoutCancelError(error, runId, lastSeq, waitKind, recovered) {
    const wrapped = new ScriptTimeoutCancelError(runId, lastSeq, waitKind, error.realCode ?? null,
        recovered, error.httpStatus ?? null)
    wrapped.terminalEvidence = error.terminalEvidence ?? null
    wrapped.lastSseEvidence = error.lastSseEvidence ?? null
    wrapped.pendingEvidence = error.pendingEvidence ?? null
    wrapped.cancelResponse = error.cancelResponse ?? null
    return wrapped
}

let plainTextRetryCount = 0

function errorDetail(error) {
    if (error instanceof CoverageError) return error.message
    if (error instanceof Error) return error.name
    return 'non-Error rejection'
}

function assert(condition, message) {
    if (!condition) throw new CoverageError(message)
}

function payloadOf(response) {
    return response.body?.data ?? response.body
}

function headers(json = false) {
    return {
        'X-Tenant-Id': tenantId,
        'X-User-Id': userId,
        ...(json ? {'Content-Type': 'application/json'} : {})
    }
}

function tripModelCircuit(error, phase = 'model-execution') {
    const failure = error instanceof Error ? error : new CoverageError('non-Error rejection')
    if (modelFailure === null) modelFailure = {error: failure, phase}
    for (const waiter of modelWaiters.splice(0)) waiter.reject(modelFailure.error)
}

async function acquireModel() {
    if (modelFailure !== null) throw modelFailure.error
    while (modelInFlight >= modelConcurrencyConfigured) {
        await new Promise((resolve, reject) => modelWaiters.push({resolve, reject}))
        if (modelFailure !== null) throw modelFailure.error
    }
    modelInFlight += 1
    maxObservedInFlight = Math.max(maxObservedInFlight, modelInFlight)
}

function releaseModel() {
    modelInFlight -= 1
    if (modelFailure !== null) return
    const next = modelWaiters.shift()
    if (next) next.resolve()
}

function isSafelyRecoveredModelError(error) {
    return error !== null && (typeof error === 'object' || typeof error === 'function')
        && safelyRecoveredModelErrors.has(error)
}

async function modelCall(fn, allowPlainTextRetry = false, runEvidence = null, scopeErrors = coreCleanupErrors) {
    await acquireModel()
    let safeToRelease = false
    try {
        const result = await fn()
        safeToRelease = true
        return result
    } catch (error) {
        let finalError = error
        if (isScriptTimeout(error) && runEvidence !== null) {
            const recovered = await settleRunAfterSseError(runEvidence.runId, runEvidence.lastSeq, error,
                scopeErrors, runEvidence)
            finalError = scriptTimeoutCancelError(error, runEvidence.runId, runEvidence.lastSeq,
                'HITL_RECEIPT', recovered)
        }
        const retryPlainText = allowPlainTextRetry && finalError instanceof PlainTextModelResponseError
        const scriptTimeout = finalError instanceof ScriptTimeoutCancelError
        const safelyRecovered = isSafelyRecoveredModelError(finalError)
        if (scriptTimeout) {
            safeToRelease = finalError.cancelRecovered === true
            if (!safeToRelease) tripModelCircuit(new CoverageError('SCRIPT_TIMEOUT_CANCEL recovery failed'), 'script-cancel-recovery')
        } else {
            if (!retryPlainText || !safelyRecovered) tripModelCircuit(finalError)
            safeToRelease = safelyRecovered
        }
        throw finalError
    } finally {
        if (safeToRelease) releaseModel()
    }
}

const coverage = Object.fromEntries([
    ['POST /api/ai/chat', true],
    ['POST /api/ai/confirm', true],
    ['POST /api/ai/frontend-tool-result', true],
    ['POST /api/ai/frontend-tool-claim', true],
    ['POST /api/ai/cancel/{runId}', true],
    ['POST /api/ai/cancel/client-request', true],
    ['GET /api/ai/cancel/{runId}', true],
    ['GET /api/ai/runs', true],
    ['GET /api/ai/runs/{runId}', true],
    ['GET /api/ai/history/{sessionId}', true],
    ['GET /api/ai/context/{sessionId}', true],
    ['GET /api/ai/health', true],
    ['GET /api/ai/pending/{runId}', true],
    ['GET /api/ai/conversations/{conversationId}/snapshot', true],
    ['GET /api/ai/conversations/{conversationId}/events', true],
    ['GET /api/ai/conversations/{conversationId}/stream', true],
    ['GET /api/ai/conversations/{conversationId}/feedback', true],
    ['POST /api/ai/feedback', true],
    ['GET /api/ai/kb/status', true],
    ['GET /api/ai/kb/docs', true],
    ['POST /api/ai/session', true],
    ['GET /api/ai/session/{sessionId}/status', true],
    ['DELETE /api/ai/session/{sessionId}', true],
    ['GET /api/ai/tools', true],
    ['GET /api/ai/tenants', true]
].map(([key]) => [key, {
    method: key.split(' ')[0],
    path: key.slice(key.indexOf(' ') + 1),
    covered: false,
    latencyMs: null,
    httpStatus: null,
    assertions: [],
    error: null,
    cleanup: {done: false, detail: 'pending finally cleanup'},
    attempts: []
}]))

function record(key, {httpStatus, latencyMs, assertions = [], error = null, stage = null}) {
    const entry = coverage[key]
    assert(entry, `unregistered endpoint ${key}`)
    if (error !== null) entry.covered = false
    else if (entry.error === null) entry.covered = true
    entry.latencyMs = latencyMs
    entry.httpStatus = httpStatus
    entry.assertions.push(...assertions)
    if (entry.error === null) entry.error = error
    entry.attempts.push({httpStatus, latencyMs, assertions, error, stage})
}

async function request(url, options = {}) {
    const started = Date.now()
    const response = await fetch(`${base.toString().replace(/\/$/, '')}${url}`, {
        ...options,
        headers: {...headers(options.json === true), ...(options.headers ?? {})},
        signal: AbortSignal.timeout(timeoutMs)
    })
    const text = await response.text()
    let body = null
    try {
        body = text === '' ? null : JSON.parse(text)
    } catch {
        body = text
    }
    return {
        status: response.status,
        body,
        text,
        contentType: response.headers.get('content-type') ?? '',
        xHighSeq: response.headers.get('x-high-seq'),
        latencyMs: Date.now() - started
    }
}

async function call(key, url, options, assertion, recordResult = true) {
    const started = Date.now()
    let response = null
    try {
        response = await request(url, options)
        const assertions = await assertion(response)
        if (recordResult) {
            record(key, {
                httpStatus: response.status,
                latencyMs: response.latencyMs,
                assertions: Array.isArray(assertions) ? assertions : [assertions]
            })
        }
        return response
    } catch (error) {
        const httpStatus = response?.status ?? null
        if (recordResult) {
            record(key, {
                httpStatus,
                latencyMs: response?.latencyMs ?? Date.now() - started,
                assertions: [],
                error: errorDetail(error)
            })
        }
        if (httpStatus !== null && error !== null && typeof error === 'object' && error.httpStatus === undefined) {
            error.httpStatus = httpStatus
        }
        throw error
    }
}

function ok(response, detail = 'HTTP 2xx') {
    assert(response.status >= 200 && response.status < 300, `${detail}: got ${response.status}`)
    return detail
}

function dataObject(response) {
    const data = payloadOf(response)
    assert(data !== null && typeof data === 'object' && !Array.isArray(data), `expected object payload: HTTP ${response.status}`)
    return data
}

function dataArray(response) {
    const data = payloadOf(response)
    assert(Array.isArray(data), `expected array payload: HTTP ${response.status}`)
    return data
}

const TRANSCRIPT_FAILURE_CODES = new Set(['AI_TRANSCRIPT_INCOMPLETE', 'AI_TRANSCRIPT_WRITE_FAILED'])

function assertHealthyTranscript(frame) {
    assert(frame !== null && typeof frame === 'object' && !Array.isArray(frame), 'terminal/history entry must be an object')
    assert(frameField(frame, 'transcriptDegraded') !== true, 'transcriptDegraded=true is never a healthy terminal')
    assert(frameField(frame, 'historyComplete') !== false, 'historyComplete=false is never a healthy terminal')
    const errorObject = frameField(frame, 'error')
    const turnEnd = frameField(frame, 'turnEnd')
    const codes = [frameField(frame, 'code'), frameField(frame, 'errorCode'), errorObject?.code, turnEnd?.code]
        .filter((code) => typeof code === 'string')
        .map((code) => code.toUpperCase())
    const degradedCode = codes.find((code) => TRANSCRIPT_FAILURE_CODES.has(code))
    assert(degradedCode === undefined, `transcript failure code is never healthy: ${degradedCode ?? 'unknown'}`)
}

function assertHealthyTerminal(frame, {runId = null, cancelled = false} = {}) {
    assert(frame !== null && typeof frame === 'object' && !Array.isArray(frame), 'terminal frame must be an object')
    assertHealthyTranscript(frame)
    if (Object.prototype.hasOwnProperty.call(frame, 'type')) {
        assert(frame.type === 'done', 'ordinary business/model error terminal remains FAIL; expected a healthy done frame')
        if (runId !== null) assert(frame.runId === runId, 'terminal runId does not belong to the current run')
        if (cancelled) assert(frame.cancelled === true, 'expected a cancelled done terminal')
        else assert(frame.cancelled !== true, 'normal model scenario unexpectedly ended cancelled')
        return cancelled ? 'healthy cancelled done; transcript complete' : 'healthy normal done; transcript complete'
    }
    assert(frame.kind === 'terminal', 'conversation terminal delta kind must be terminal')
    const payload = frame.payload
    assert(payload !== null && typeof payload === 'object' && !Array.isArray(payload)
        && typeof payload.outcome === 'string' && payload.outcome.trim().length > 0,
        'conversation terminal delta requires explicit payload.outcome')
    if (runId !== null) assert(frame.runId === runId, 'terminal runId does not belong to the current run')
    const outcome = payload.outcome.trim().toUpperCase()
    const cancelledFlag = payload.cancelled === true
    if (cancelled) {
        assert(outcome === 'CANCELLED',
            `expected a cancelled terminal delta, got outcome=${outcome || 'unknown'}`)
    } else {
        assert(outcome === 'DONE',
            `ordinary business/model error terminal remains FAIL; expected healthy DONE terminal, got outcome=${outcome || 'unknown'}`)
        assert(cancelledFlag !== true, 'normal model scenario unexpectedly ended cancelled')
    }
    return cancelled ? 'healthy cancelled terminal delta; transcript complete' : 'healthy normal terminal delta; transcript complete'
}

function normalizeTranscriptMessages(messages) {
    assert(Array.isArray(messages), 'history messages must be an array')
    return messages.map((message) => {
        assert(message !== null && typeof message === 'object' && !Array.isArray(message), 'history message must be an object')
        const kind = String(message.kind ?? message.type ?? '').toLowerCase()
        const toolResponses = Array.isArray(message.toolResponses)
            ? message.toolResponses
            : kind === 'tool' && typeof message.toolCallId === 'string'
                ? [{id: message.toolCallId, name: message.name ?? null, responseData: message.result ?? ''}]
                : []
        return {
            kind,
            runId: message.runId ?? null,
            text: message.text ?? '',
            stopped: message.stopped === true,
            outcome: message.outcome ?? null,
            errorCode: message.errorCode ?? null,
            errorMessage: message.errorMessage ?? null,
            unconfirmed: message.unconfirmed === true,
            toolCalls: Array.isArray(message.toolCalls)
                ? message.toolCalls.map((call) => ({
                    id: call?.id ?? null,
                    type: call?.type ?? null,
                    name: call?.name ?? null,
                    arguments: call?.arguments ?? null
                }))
                : [],
            toolCallStates: message.toolCallStates ?? {},
            segments: Array.isArray(message.segments)
                ? message.segments.filter((segment) => segment?.kind !== 'reasoning').map((segment) => ({
                    kind: segment?.kind ?? null,
                    text: segment?.text ?? null,
                    toolCallId: segment?.toolCallId ?? null,
                    seq: typeof segment?.seq === 'number' || typeof segment?.seq === 'string' ? String(segment.seq) : null
                }))
                : [],
            toolResponses: toolResponses.map((response) => ({
                id: response?.id ?? null,
                name: response?.name ?? null,
                responseData: response?.responseData ?? null,
                createdTaskId: response?.createdTaskId ?? response?.data?.createdTaskId ?? null
            }))
        }
    })
}

function stableValue(value) {
    if (Array.isArray(value)) return value.map((item) => stableValue(item))
    if (value !== null && typeof value === 'object') {
        return Object.fromEntries(Object.keys(value).sort().map((key) => [key, stableValue(value[key])]))
    }
    return value
}

function transcriptFingerprint(entries) {
    const comparable = entries.map((entry) => ({
        ...entry,
        toolResponses: entry.toolResponses.map((response) => ({
            id: response.id,
            name: response.name,
            responseData: response.responseData
        }))
    }))
    return createHash('sha256').update(JSON.stringify(stableValue(comparable))).digest('hex')
}

function visibleTextFromFrames(frames) {
    let previousSeq = null
    let text = ''
    for (const frame of frames) {
        const isDelta = isConversationDelta(frame)
        const seqValue = isDelta ? frame.eventSeq : frame.seq
        if (seqValue !== undefined && seqValue !== null) {
            const seq = BigInt(seqValue)
            if (previousSeq !== null) assert(seq > previousSeq, 'combined SSE evidence sequence must strictly increase')
            previousSeq = seq
        }
        if (isDelta) {
            if (frame.kind !== 'delta') continue
            const partKind = frame.payload?.partKind ?? frame.payload?.kind ?? 'text'
            if (partKind === 'reasoning') continue
            const delta = frame.payload?.delta ?? frame.payload?.text ?? ''
            assert(typeof delta === 'string', 'conversation text delta must carry string delta')
            text += delta
            continue
        }
        if (frame.type !== 'delta' || frame.kind === 'reasoning') continue
        assert(typeof frame.text === 'string', 'text delta must carry string text')
        text += frame.text
    }
    return text
}

function assertCreateTaskResponse(response, expectedTaskId, source) {
    assert(response !== null && response !== undefined, `${source}: create_task response is missing`)
    let structuredId = response.createdTaskId
    if (structuredId === null && typeof response.responseData === 'string' && response.responseData.trimStart().startsWith('{')) {
        try {
            const parsed = JSON.parse(response.responseData)
            structuredId = parsed?.createdTaskId ?? parsed?.data?.createdTaskId ?? null
        } catch {
            structuredId = null
        }
    }
    if (structuredId !== null && structuredId !== undefined) {
        assert(normalizeTaskId(structuredId) === expectedTaskId,
            `${source}: structured createdTaskId does not match the created task`)
        return 'structured-createdTaskId'
    }
    assert(typeof response.responseData === 'string', `${source}: create_task response body is missing`)
    const explicitIds = [...response.responseData.matchAll(/#([1-9]\d*)/g)]
        .map((match) => normalizeTaskId(match[1]))
    assert(explicitIds.includes(expectedTaskId), `${source}: create_task response lacks the exact #taskId boundary`)
    return 'explicit-#taskId-boundary'
}

function assertMainTerminalHistory(messages, expectation, source = 'HTTP history') {
    const entries = normalizeTranscriptMessages(messages)
    assert(entries.length > 0, `${source}: history is empty`)
    const historyTurnId = expectation.turnId ?? expectation.runId
    assert(entries.every((entry) => entry.runId === historyTurnId), `${source}: entry belongs to another or unknown turn`)
    for (const entry of entries) assertHealthyTranscript(entry)
    const users = entries.filter((entry) => entry.kind === 'user')
    assert(users.length === 1 && users[0].text === expectation.userMessage,
        `${source}: expected exactly one original USER body`)
    const assistants = entries.filter((entry) => entry.kind === 'assistant')
    assert(assistants.length > 0, `${source}: same-run ASSISTANT is missing`)
    const parts = []
    for (const assistant of assistants) {
        if (assistant.segments.length === 0) {
            assert(assistant.toolCalls.length === 0, `${source}: assistant tool calls have no persisted parts`)
            if (assistant.text !== '') parts.push({kind: 'text', text: assistant.text, toolCallId: null, seq: null})
            continue
        }
        let previousSeq = null
        for (const segment of assistant.segments) {
            assert(segment.seq !== null && /^\d+$/.test(segment.seq), `${source}: part has no valid seq`)
            const seq = BigInt(segment.seq)
            if (previousSeq !== null) assert(seq >= previousSeq, `${source}: parts are out of order`)
            previousSeq = seq
            if (segment.kind === 'text') {
                assert(typeof segment.text === 'string', `${source}: text part has no string body`)
                parts.push({kind: 'text', text: segment.text, toolCallId: null, seq: segment.seq})
            } else if (segment.kind === 'tool') {
                assert(typeof segment.toolCallId === 'string' && segment.toolCallId.length > 0,
                    `${source}: tool part has no stable toolCallId`)
                parts.push({kind: 'tool', text: null, toolCallId: segment.toolCallId, seq: segment.seq})
            } else {
                throw new CoverageError(`${source}: unsupported persisted part kind`)
            }
        }
    }
    const toolParts = parts.filter((part) => part.kind === 'tool')
    for (const assistant of assistants) {
        for (const call of assistant.toolCalls) {
            assert(typeof call.id === 'string' && toolParts.filter((part) => part.toolCallId === call.id).length === 1,
                `${source}: assistant tool call must have exactly one ordered part`)
        }
    }
    const createIndex = toolParts.findIndex((part) => part.toolCallId === expectation.createCallId)
    const navigateIndex = toolParts.findIndex((part) => part.toolCallId === expectation.navigationCallId)
    assert(createIndex >= 0 && navigateIndex > createIndex,
        `${source}: create_task part must precede navigate_to part`)
    const actualText = parts.filter((part) => part.kind === 'text').map((part) => part.text).join('')
    assert(actualText === expectation.assistantText, `${source}: assistant正文与有序 SSE text deltas 不一致`)
    const responses = entries.flatMap((entry) => entry.toolResponses)
    const createResponse = responses.find((response) => response.id === expectation.createCallId)
    const navigateResponse = responses.find((response) => response.id === expectation.navigationCallId)
    const createTaskIdSource = assertCreateTaskResponse(createResponse, expectation.taskId, source)
    assert(navigateResponse?.responseData === expectation.navigationResult,
        `${source}: navigate_to final response body mismatch`)
    const createState = assistants.map((assistant) => assistant.toolCallStates?.[expectation.createCallId])
        .find((state) => state !== undefined)
    const navigateState = assistants.map((assistant) => assistant.toolCallStates?.[expectation.navigationCallId])
        .find((state) => state !== undefined)
    assert(createState?.status === 'EXECUTED' && createState?.outcome === 'ok',
        `${source}: create_task did not retain its executed/ok outcome`)
    assert(navigateState?.status === 'FRONTEND_RESULT' && navigateState?.outcome === 'ok',
        `${source}: navigate_to did not retain its frontend-result/ok outcome`)
    assert(assistants.every((assistant) => assistant.outcome === 'CANCELLED' && !assistant.unconfirmed),
        `${source}: final assistant outcome must be confirmed CANCELLED`)
    assertHealthyTerminal(expectation.terminalFrame, {runId: expectation.runId, cancelled: true})
    return {
        entryCount: entries.length,
        assistantCount: assistants.length,
        partCount: parts.length,
        textChars: actualText.length,
        createTaskIdSource,
        parts: parts.map((part) => ({
            kind: part.kind,
            toolCallId: part.toolCallId,
            seq: part.seq,
            textLength: part.text?.length ?? null
        })),
        fingerprint: transcriptFingerprint(entries)
    }
}

async function redisCommand(...args) {
    try {
        const {stdout} = await execFileAsync(redisCli, [...redisConnectionArgs, ...args], {
            timeout: timeoutMs,
            maxBuffer: 4 * 1024 * 1024,
            windowsHide: true
        })
        return stdout.replace(/\r?\n$/, '')
    } catch (error) {
        throw new CoverageError(`redis-cli ${args[0]} failed: ${errorDetail(error)}`)
    }
}

function redisClusterNodes() {
    const raw = process.env.REDIS_CLUSTER_NODES?.trim() ?? ''
    if (raw === '') throw new CoverageError('REDIS_CLUSTER_NODES is required for Cluster load commandstats evidence')
    return raw.split(',').map((entry, index) => {
        const value = entry.trim()
        const match = /^\[([0-9A-Fa-f:]+)]:(\d+)$/.exec(value) ?? /^([^:]+):(\d+)$/.exec(value)
        if (!match) throw new CoverageError('REDIS_CLUSTER_NODES entries must be host:port or [IPv6]:port')
        return {id: `master-${index + 1}`, host: match[1], port: match[2], endpoint: value}
    })
}

async function captureClusterCommandStats(phase) {
    const target = clusterCommandStats[phase]
    target.status = 'RUNNING'
    clusterCommandStats.status = 'RUNNING'
    try {
        for (const node of redisClusterNodes()) {
            const {stdout} = await execFileAsync(redisCli, [
                '--raw', '-h', node.host, '-p', node.port, '-n', '0',
                ...(process.env.REDIS_TLS === 'true' ? ['--tls'] : []), 'INFO', 'commandstats'
            ], {timeout: timeoutMs, maxBuffer: 4 * 1024 * 1024, windowsHide: true})
            target.nodes[node.id] = {
                endpoint: node.endpoint,
                status: 'PASS',
                ...diffRedisCommandStats('', stdout)
            }
        }
        target.status = 'PASS'
        if (phase === 'after') {
            for (const [nodeId, after] of Object.entries(target.nodes)) {
                const before = clusterCommandStats.before.nodes[nodeId]
                assert(before?.status === 'PASS', `missing before commandstats for ${nodeId}`)
                clusterCommandStats.deltas[nodeId] = {
                    endpoint: after.endpoint,
                    ...diffRedisCommandStats(
                        Object.entries(before.commands).map(([name, calls]) => `cmdstat_${name}:calls=${calls}`).join('\n'),
                        Object.entries(after.commands).map(([name, calls]) => `cmdstat_${name}:calls=${calls}`).join('\n'))
                }
            }
            clusterCommandStats.status = 'PASS'
        }
    } catch (error) {
        target.status = 'FAIL'
        clusterCommandStats.status = 'FAIL'
        clusterCommandStats.error = limitedMessage(errorDetail(error))
        throw error
    }
}

function redisLines(output) {
    return output === '' ? [] : output.split(/\r?\n/)
}

function parseRedisJson(raw, label) {
    assert(typeof raw === 'string' && raw.length > 0, `${label}: Redis value is missing`)
    try {
        const value = JSON.parse(raw)
        assert(value !== null && typeof value === 'object' && !Array.isArray(value), `${label}: expected JSON object`)
        return value
    } catch (error) {
        if (error instanceof CoverageError) throw error
        throw new CoverageError(`${label}: invalid JSON value`)
    }
}

const HOUR_MS = 60 * 60 * 1000
const TTL_SESSION_MS = 24 * HOUR_MS
const TTL_META_MS = 24 * HOUR_MS + 5 * 60 * 1000
const TTL_CONTENT_MS = 24 * HOUR_MS + 30 * 60 * 1000
const TTL_RUN_MS = 26 * HOUR_MS
const TTL_EVENTS_MS = HOUR_MS
const TTL_GUARD_MS = 72 * HOUR_MS
const TTL_THROTTLE_MS = 60 * 1000
const TTL_RUN_LEASE_MS = 30000

function escapedRedisId(value) {
    return value.replaceAll('%', '%25').replaceAll('{', '%7B').replaceAll('}', '%7D')
}

function redisKeysFor({sessionId, conversationId = sessionId, runId, initialRunId = runId, turnId = null}) {
    const escapedConversation = escapedRedisId(conversationId)
    const base = `ai:v1:{c:${escapedConversation}}`
    const runTag = `{c:${escapedConversation}}`
    const identity = `${tenantId}:${userId}:`
    const runKeys = (id) => ({
        run: `ai:run:${runTag}:${id}`,
        runstate: `ai:runstate:${runTag}:${id}`,
        runPending: `ai:pending:${runTag}:${id}`,
        runClaim: `ai:claim:${runTag}:${id}`,
        runLedger: `ai:ledger:${runTag}:${id}`,
        runIdem: `ai:idem:${runTag}:${id}`,
        runLease: `ai:lease:run:${runTag}:${id}`,
        runFence: `ai:fence:run:${runTag}:${id}`,
        runCancel: `ai:cancel:${runTag}:${id}`
    })
    return {
        conversationBase: base,
        meta: `${base}:meta`,
        turns: `${base}:turns`,
        turn: turnId ? `${base}:turn:${turnId}` : null,
        summary: `${base}:summary`,
        feedback: `${base}:feedback`,
        pending: `${base}:pending`,
        artifactRefs: `${base}:artifactRefs`,
        guard: `${base}:guard`,
        throttle: `${base}:throttle`,
        claimConversation: `${base}:claim`,
        claimConversationFence: `${base}:claim:fence`,
        claimConversationEpoch: `ai:lease:epoch:${runTag}:claim`,
        events: `${base}:events`,
        snapshot: `${base}:snapshot`,
        eventTrim: `${base}:eventTrim`,
        ack: `${base}:ack:${runId}`,
        terminalAttempt: `${base}:terminalAttempt:${runId}`,
        terminalReceipt: `${base}:terminalReceipt:${runId}`,
        compactionLease: `${base}:compaction-lease`,
        compactionLeaseFence: `${base}:compaction-lease:fence`,
        compactionLeaseEpoch: `ai:lease:epoch:${runTag}:compaction-lease`,
        ...runKeys(runId),
        initialRun: runKeys(initialRunId),
        sessionAnchor: `ai:session:${identity}${sessionId}`,
        dueIndex: 'ai:v1:due'
    }
}

async function readRedisKey(target, name, key, expectedType, required = true, maxTtlMs = 86400000) {
    const type = (await redisCommand('TYPE', key)).trim()
    const pttlMs = Number.parseInt(await redisCommand('PTTL', key), 10)
    if (type === 'none') {
        assert(!required, `${name}: required Redis key is absent`)
        target[name] = {key, type, pttlMs, count: 0}
        return target[name]
    }
    assert(type === expectedType, `${name}: expected Redis type ${expectedType}, got ${type}`)
    assert(Number.isSafeInteger(pttlMs) && pttlMs > 0 && pttlMs <= maxTtlMs,
        `${name}: TTL must be bounded in (0, ${maxTtlMs}] ms`)
    const countCommand = {string: 'STRLEN', hash: 'HLEN', list: 'LLEN', stream: 'XLEN', zset: 'ZCARD', set: 'SCARD'}[type]
    assert(countCommand !== undefined, `${name}: unsupported Redis type ${type}`)
    const count = Number.parseInt(await redisCommand(countCommand, key), 10)
    assert(Number.isSafeInteger(count) && count >= 0, `${name}: invalid Redis count`)
    target[name] = {key, type, pttlMs, count}
    return target[name]
}

function parseLatestStreamEntry(raw) {
    const lines = redisLines(raw)
    assert(lines.length >= 3 && lines.length % 2 === 1,
        'conversation stream entry must contain an id followed by field/value pairs')
    const fields = {}
    for (let index = 1; index < lines.length; index += 2) fields[lines[index]] = lines[index + 1]
    return {id: lines[0], fields}
}

async function redisHashEntries(key) {
    const lines = redisLines(await redisCommand('HGETALL', key))
    const out = {}
    for (let index = 0; index + 1 < lines.length; index += 2) out[lines[index]] = lines[index + 1]
    return out
}

async function verifyRedisPreCleanup(expectation) {
    const keys = redisKeysFor(expectation)
    assert(keys.turn !== null, 'turnId is required for B1 turn verification')
    const observed = {}
    const specs = [
        ['meta', keys.meta, 'hash', true, TTL_META_MS],
        ['turns', keys.turns, 'zset', true, TTL_META_MS],
        ['turn', keys.turn, 'hash', true, TTL_META_MS],
        ['summary', keys.summary, 'hash', false, TTL_CONTENT_MS],
        ['feedback', keys.feedback, 'hash', true, TTL_CONTENT_MS],
        ['pending', keys.pending, 'hash', true, TTL_CONTENT_MS],
        ['artifactRefs', keys.artifactRefs, 'hash', false, TTL_CONTENT_MS],
        ['guard', keys.guard, 'string', false, TTL_GUARD_MS],
        ['throttle', keys.throttle, 'string', false, TTL_THROTTLE_MS],
        ['events', keys.events, 'stream', true, TTL_EVENTS_MS],
        ['snapshot', keys.snapshot, 'string', true, TTL_CONTENT_MS],
        ['eventTrim', keys.eventTrim, 'string', true, TTL_CONTENT_MS],
        ['ack', keys.ack, 'hash', true, TTL_CONTENT_MS],
        ['terminalAttempt', keys.terminalAttempt, 'hash', false, TTL_EVENTS_MS],
        ['terminalReceipt', keys.terminalReceipt, 'hash', true, TTL_CONTENT_MS],
        ['compactionLease', keys.compactionLease, 'string', false, TTL_THROTTLE_MS],
        ['run', keys.run, 'string', true, TTL_RUN_MS],
        ['runstate', keys.runstate, 'string', true, TTL_RUN_MS],
        ['runPending', keys.runPending, 'hash', true, TTL_RUN_MS],
        ['runClaim', keys.runClaim, 'hash', false, TTL_RUN_MS],
        ['runLedger', keys.runLedger, 'list', false, TTL_RUN_MS],
        ['runIdem', keys.runIdem, 'hash', false, TTL_RUN_MS],
        ['runLease', keys.runLease, 'string', false, TTL_RUN_LEASE_MS],
        ['runFence', keys.runFence, 'string', true, TTL_RUN_MS],
        ['runCancel', keys.runCancel, 'string', true, TTL_RUN_MS],
        ['initialRun', keys.initialRun.run, 'string', true, TTL_RUN_MS],
        ['initialRunstate', keys.initialRun.runstate, 'string', true, TTL_RUN_MS],
        ['initialRunPending', keys.initialRun.runPending, 'hash', true, TTL_RUN_MS],
        ['initialRunClaim', keys.initialRun.runClaim, 'hash', true, TTL_RUN_MS],
        ['initialRunLedger', keys.initialRun.runLedger, 'list', true, TTL_RUN_MS],
        ['initialRunIdem', keys.initialRun.runIdem, 'hash', true, TTL_RUN_MS],
        ['initialRunLease', keys.initialRun.runLease, 'string', false, TTL_RUN_LEASE_MS],
        ['initialRunFence', keys.initialRun.runFence, 'string', false, TTL_RUN_MS],
        ['initialRunCancel', keys.initialRun.runCancel, 'string', false, TTL_RUN_MS],
        ['sessionAnchor', keys.sessionAnchor, 'string', true, TTL_SESSION_MS],
        ['dueIndex', keys.dueIndex, 'zset', false, TTL_GUARD_MS]
    ]
    for (const [name, key, type, required, maxTtl] of specs) {
        await readRedisKey(observed, name, key, type, required, maxTtl)
    }
    assert(observed.guard.type === 'none', 'purge guard must be absent before cleanup')
    assert(observed.terminalAttempt.type === 'none', 'terminalAttempt must be cleared after terminal commit')
    assert(observed.compactionLease.type === 'none', 'compaction lease must be released after model preparation')

    const metaTenant = (await redisCommand('HGET', keys.meta, 'tenantId')).trim()
    const metaUser = (await redisCommand('HGET', keys.meta, 'userId')).trim()
    const metaEpoch = numericSeq((await redisCommand('HGET', keys.meta, 'epoch')).trim())
    const metaVersion = numericSeq((await redisCommand('HGET', keys.meta, 'version')).trim())
    const metaRunVersion = numericSeq((await redisCommand('HGET', keys.meta, 'runVersion')).trim())
    const metaEventSeq = numericSeq((await redisCommand('HGET', keys.meta, 'eventSeq')).trim())
    assert(metaTenant === String(tenantId) && metaUser === String(userId), 'B1 meta identity mismatch')
    assert(metaEpoch !== null && metaEpoch > 0, 'B1 meta epoch must be positive')
    assert(metaVersion !== null && metaVersion > 0, 'B1 meta version must be positive')
    assert(metaRunVersion !== null && metaRunVersion > 0, 'B1 meta runVersion must be positive')
    assert(metaEventSeq !== null && metaEventSeq > 0, 'B1 meta eventSeq must be positive')
    assert((await redisCommand('HGET', keys.meta, 'activeRunId')).trim() === '',
        'terminal conversation meta activeRunId must be empty')
    assert((await redisCommand('HGET', keys.meta, 'runStatus')).trim() === 'IDLE',
        'terminal conversation meta runStatus must be IDLE')

    const snapshot = parseRedisJson(await redisCommand('GET', keys.snapshot), 'conversation snapshot')
    assert(snapshot.conversationId === expectation.sessionId, 'conversation snapshot ownership mismatch')
    assert(snapshot.version === metaRunVersion && snapshot.coveredSeq === metaEventSeq,
        'conversation snapshot version/coveredSeq differs from meta runVersion/eventSeq')
    assert(snapshot.activeRunId === null || snapshot.activeRunId === '',
        'terminal conversation snapshot still has an active run')
    assert(snapshot.runStatus === 'IDLE', 'terminal conversation snapshot runStatus is not IDLE')
    assert(Array.isArray(snapshot.messages) && Array.isArray(snapshot.pendingCards),
        'conversation snapshot messages/pendingCards shape invalid')

    const turnMembers = redisLines(await redisCommand('ZRANGE', keys.turns, '0', '99'))
    assert(turnMembers.length >= 1 && turnMembers.length <= 100, 'B1 turns index is empty or exceeds bounded evidence')
    assert(turnMembers.includes(expectation.turnId), 'B1 turns index lacks the terminal turn')
    const turnScore = numericSeq((await redisCommand('ZSCORE', keys.turns, expectation.turnId)).trim())
    assert(turnScore !== null && turnScore > 0, 'B1 turn score missing')
    const fact = parseRedisJson(await redisCommand('HGET', keys.turn, 'fact'), 'B1 turn fact')
    const turnSeq = numericSeq((await redisCommand('HGET', keys.turn, 'turnSeq')).trim())
    const turnEpoch = numericSeq((await redisCommand('HGET', keys.turn, 'epoch')).trim())
    assert(turnSeq === turnScore && turnSeq > 0 && turnEpoch !== null && turnEpoch > 0,
        'B1 turn fields are inconsistent with turns index')
    assert(fact.turnId === expectation.turnId && (fact.status === 'DONE' || fact.status === 'CANCELLED'),
        'B1 turn fact identity/status mismatch')
    assert(Array.isArray(fact.messages) && fact.messages.length > 0, 'B1 turn fact has no messages')
    const userTexts = fact.messages.filter((message) => message.role === 'user')
        .flatMap((message) => (message.parts ?? []).filter((part) => part.kind === 'text')
            .map((part) => part.payload ?? ''))
    assert(userTexts.includes(expectation.userMessage), 'B1 turn fact lacks the original user body')
    const factAssistantText = fact.messages.filter((message) => message.role === 'assistant')
        .flatMap((message) => (message.parts ?? []).filter((part) => part.kind === 'text')
            .map((part) => part.payload ?? '')).join('')
    assert(factAssistantText === expectation.assistantText,
        'B1 turn fact assistant text differs from visible SSE deltas')

    const historyResponse = await request(`/api/ai/history/${encodeURIComponent(expectation.sessionId)}?latest=100`)
    ok(historyResponse)
    const historyData = dataObject(historyResponse)
    assert(historyData.hasMore !== true, 'HTTP history comparison requires the complete bounded page')
    const httpHistory = assertMainTerminalHistory(historyData.messages, expectation, 'HTTP history for B1 fact comparison')

    const feedbackRaw = await redisCommand('HGET', keys.feedback, expectation.feedbackMessageId)
    assert(feedbackRaw !== '', 'conversation feedback lacks the created messageId entry')
    const feedback = parseRedisJson(feedbackRaw, 'conversation feedback fact')
    assert(feedback.messageId === expectation.feedbackMessageId && feedback.rating === 1,
        'conversation feedback rating/messageId mismatch')

    const pendingValues = await redisHashEntries(keys.pending)
    const pendingCards = Object.values(pendingValues).map((raw) => parseRedisJson(raw, 'B1 pending card'))
    const createCard = pendingCards.find((card) => card.toolCallId === expectation.createCallId
        || card.cardId === expectation.createCallId || card.cardId === `tool:${expectation.createCallId}`)
    const navigateCard = pendingCards.find((card) => card.toolCallId === expectation.navigationCallId
        || card.cardId === expectation.navigationCallId || card.cardId === `tool:${expectation.navigationCallId}`)
    assert(createCard && createCard.runId === expectation.initialRunId && createCard.status !== 'PENDING',
        'B1 create_task card missing or not settled on the initial run')
    assert(navigateCard && navigateCard.runId === expectation.runId && navigateCard.status !== 'PENDING',
        'B1 navigate_to card missing or not settled on the continuation run')
    assert(observed.pending.count >= 2 && observed.pending.count <= 100,
        'B1 pending count is incomplete or exceeds bounded evidence')

    const createPendingRaw = await redisCommand('HGET', keys.initialRun.runPending, expectation.createCallId)
    const navigatePendingRaw = await redisCommand('HGET', keys.runPending, expectation.navigationCallId)
    assert(createPendingRaw !== '' && navigatePendingRaw !== '', 'run pending entries are missing')
    const createPending = parseRedisJson(createPendingRaw, 'create_task pending')
    const navigatePending = parseRedisJson(navigatePendingRaw, 'navigate_to pending')
    assert(createPending.toolCallId === expectation.createCallId
        && createPending.status === 'EXECUTED' && createPending.outcome === 'ok'
        && normalizeTaskId(createPending.createdTaskId) === expectation.taskId,
        'Redis create_task pending outcome/createdTaskId mismatch')
    assert(navigatePending.toolCallId === expectation.navigationCallId
        && navigatePending.status === 'FRONTEND_RESULT' && navigatePending.outcome === 'ok',
        'Redis navigate_to pending outcome mismatch')
    assert(observed.initialRunLedger.count >= 1 && observed.initialRunLedger.count <= 100,
        'initial run ledger count is incomplete or exceeds bounded evidence')
    const ledger = redisLines(await redisCommand('LRANGE', keys.initialRun.runLedger, '0', '99'))
        .map((entry) => parseRedisJson(entry, 'ledger entry'))
    assert(ledger.some((entry) => entry.toolCallId === expectation.createCallId
        && entry.name === 'create_task' && entry.outcome === 'ok'), 'Redis ledger lacks executed create_task/ok entry')
    assert(observed.initialRunIdem.count >= 1, 'initial run idempotency index is empty')

    const runSnapshot = parseRedisJson(await redisCommand('GET', keys.run), 'run snapshot')
    assert(runSnapshot.runId === expectation.runId && runSnapshot.sessionId === expectation.sessionId,
        'Redis run snapshot ownership mismatch')
    assert(String(runSnapshot.tenantId) === tenantId && String(runSnapshot.userId) === userId,
        'Redis run snapshot identity mismatch')
    assert(runSnapshot.status === 'CANCELLED', 'Redis continuation run snapshot is not CANCELLED')
    assert((await redisCommand('GET', keys.runstate)).trim() === 'CANCELLED',
        'Redis continuation runstate is not CANCELLED')
    assert((await redisCommand('GET', keys.runCancel)).trim() !== '', 'Redis cancel fact is missing')
    const initialRunSnapshot = parseRedisJson(await redisCommand('GET', keys.initialRun.run), 'initial run snapshot')
    assert(initialRunSnapshot.runId === expectation.initialRunId
        && initialRunSnapshot.sessionId === expectation.sessionId,
        'initial run snapshot ownership mismatch')
    assert(initialRunSnapshot.status === 'DONE', 'initial approved run snapshot is not DONE')
    assert((await redisCommand('GET', keys.initialRun.runstate)).trim() === 'DONE',
        'initial approved runstate is not DONE')

    const firstEntry = parseLatestStreamEntry(await redisCommand('XRANGE', keys.events, '-', '+', 'COUNT', '1'))
    const lastEntry = parseLatestStreamEntry(await redisCommand('XREVRANGE', keys.events, '+', '-', 'COUNT', '1'))
    const firstSeq = numericSeq(firstEntry.id.split('-')[0])
    const lastSeq = numericSeq(lastEntry.id.split('-')[0])
    assert(firstSeq !== null && firstSeq > 0 && lastSeq === metaEventSeq,
        'conversation stream first/last seq differs from B1 meta eventSeq')
    const eventTrim = numericSeq((await redisCommand('GET', keys.eventTrim)).trim())
    assert(eventTrim === firstSeq, 'conversation eventTrim does not match first stream seq')
    assert(observed.events.count === metaEventSeq - eventTrim + 1,
        'conversation stream length is not contiguous with eventTrim/meta eventSeq')
    const terminalPayload = parseRedisJson(lastEntry.fields.payload, 'terminal delta payload')
    assert(lastEntry.fields.kind === 'terminal', 'latest conversation event is not terminal')
    assert(lastEntry.fields.runId === expectation.runId, 'terminal conversation event runId mismatch')
    assert(terminalPayload.outcome === 'CANCELLED', 'terminal conversation event outcome is not CANCELLED')
    assertHealthyTerminal({kind: 'terminal', runId: expectation.runId, payload: terminalPayload},
        {runId: expectation.runId, cancelled: true})

    const receiptOutcome = (await redisCommand('HGET', keys.terminalReceipt, 'terminalOutcome')).trim()
    const receiptEventSeq = numericSeq((await redisCommand('HGET', keys.terminalReceipt, 'eventSeq')).trim())
    const receiptCoveredSeq = numericSeq((await redisCommand('HGET', keys.terminalReceipt, 'coveredSeq')).trim())
    const receiptVersion = numericSeq((await redisCommand('HGET', keys.terminalReceipt, 'version')).trim())
    assert(receiptOutcome === 'CANCELLED', 'terminal receipt outcome is not CANCELLED')
    assert(receiptEventSeq === metaEventSeq && receiptCoveredSeq === metaEventSeq
        && receiptVersion === snapshot.version,
        'terminal receipt does not mirror meta eventSeq/snapshot version')
    assert(observed.ack.count >= 1, 'conversation ack hash is empty')

    let summaryEvidence = {present: false}
    if (observed.summary.type !== 'none') {
        const activeId = (await redisCommand('HGET', keys.summary, 'activeId')).trim()
        assert(activeId !== '', 'summary hash lacks activeId')
        const summary = parseRedisJson(await redisCommand('HGET', keys.summary, `v:${activeId}`), 'active summary')
        assert(summary.summaryId === activeId && summary.status === 'ACTIVE'
            && typeof summary.coveredHash === 'string' && summary.coveredHash.length > 0
            && summary.summaryCoveredSeq > 0 && summary.version > 0
            && typeof summary.content === 'string' && summary.content.length > 0
            && typeof summary.model === 'string' && summary.model.length > 0
            && typeof summary.promptVersion === 'string' && summary.promptVersion.length > 0,
            'active B7 summary invariant invalid')
        summaryEvidence = {
            present: true,
            summaryId: summary.summaryId,
            version: summary.version,
            summaryCoveredSeq: summary.summaryCoveredSeq,
            coveredHash: summary.coveredHash,
            reason: summary.reason,
            model: summary.model,
            promptVersion: summary.promptVersion
        }
    } else {
        assert(observed.compactionLease.type === 'none', 'compaction lease remains without an active summary')
    }
    const dueScore = (await redisCommand('ZSCORE', keys.dueIndex, expectation.sessionId)).trim()
    assert(dueScore !== '' && /^[1-9]\d*$/.test(dueScore), 'session due index lacks the active conversation')

    return {
        keys: observed,
        httpHistory,
        b1Turn: {turnId: expectation.turnId, turnSeq, epoch: turnEpoch, status: fact.status},
        summary: summaryEvidence,
        terminalEvent: {
            id: lastEntry.id,
            seq: lastSeq,
            kind: lastEntry.fields.kind,
            outcome: terminalPayload.outcome
        },
        assertions: [
            'B1 meta/turns/turn/summary/pending/feedback/guard and B6 events/snapshot/eventTrim/ack/terminalReceipt are directly read',
            'run snapshot/runstate/pending/claim/ledger/idem/fence/cancel and terminal outcomes are directly read',
            'HTTP history matches B1 turn facts and visible SSE deltas',
            'conversation events are contiguous with eventTrim/meta eventSeq and terminal delta/receipt are consistent',
            'all observed keys have expected types and per-family bounded TTL; no KEYS/SCAN/write command used'
        ]
    }
}

async function verifyRedisPostCleanup(expectation) {
    const keys = redisKeysFor(expectation)
    assert(keys.turn !== null, 'turnId is required for B1 post-cleanup verification')
    const observed = {}
    const absentSpecs = [
        ['meta', keys.meta, 'hash'], ['turns', keys.turns, 'zset'], ['turn', keys.turn, 'hash'],
        ['summary', keys.summary, 'hash'], ['feedback', keys.feedback, 'hash'], ['pending', keys.pending, 'hash'],
        ['artifactRefs', keys.artifactRefs, 'hash'], ['events', keys.events, 'stream'], ['snapshot', keys.snapshot, 'string'],
        ['eventTrim', keys.eventTrim, 'string'], ['ack', keys.ack, 'hash'],
        ['terminalAttempt', keys.terminalAttempt, 'hash'], ['terminalReceipt', keys.terminalReceipt, 'hash'],
        ['compactionLease', keys.compactionLease, 'string'], ['compactionLeaseFence', keys.compactionLeaseFence, 'string'],
        ['compactionLeaseEpoch', keys.compactionLeaseEpoch, 'string'],
        ['claimConversation', keys.claimConversation, 'string'],
        ['claimConversationFence', keys.claimConversationFence, 'string'],
        ['claimConversationEpoch', keys.claimConversationEpoch, 'string'],
        ['run', keys.run, 'string'], ['runstate', keys.runstate, 'string'], ['runPending', keys.runPending, 'hash'],
        ['runClaim', keys.runClaim, 'hash'], ['runLedger', keys.runLedger, 'list'], ['runIdem', keys.runIdem, 'hash'],
        ['runLease', keys.runLease, 'string'], ['runFence', keys.runFence, 'string'], ['runCancel', keys.runCancel, 'string'],
        ['initialRun', keys.initialRun.run, 'string'], ['initialRunstate', keys.initialRun.runstate, 'string'],
        ['initialRunPending', keys.initialRun.runPending, 'hash'], ['initialRunClaim', keys.initialRun.runClaim, 'hash'],
        ['initialRunLedger', keys.initialRun.runLedger, 'list'], ['initialRunIdem', keys.initialRun.runIdem, 'hash'],
        ['initialRunLease', keys.initialRun.runLease, 'string'], ['initialRunFence', keys.initialRun.runFence, 'string'],
        ['initialRunCancel', keys.initialRun.runCancel, 'string']
    ]
    for (const [name, key, type] of absentSpecs) {
        await readRedisKey(observed, name, key, type, false)
        assert(observed[name].type === 'none', `${name}: session-owned key survived post-cleanup`)
    }
    for (const [name, key, type, required, maxTtl] of [
        ['guard', keys.guard, 'string', true, TTL_GUARD_MS],
        ['dueIndex', keys.dueIndex, 'zset', false, TTL_GUARD_MS],
        ['sessionAnchor', keys.sessionAnchor, 'string', false, TTL_SESSION_MS],
        ['throttle', keys.throttle, 'string', false, TTL_THROTTLE_MS]
    ]) {
        await readRedisKey(observed, name, key, type, required, maxTtl)
    }
    const guardValue = (await redisCommand('GET', keys.guard)).trim()
    const guardParts = /^(PURGING|PURGED):([1-9]\d*):([1-9]\d*)$/.exec(guardValue)
    assert(guardParts !== null && guardParts[1] === 'PURGED' && guardParts[3] === String(tenantId),
        'post-cleanup guard must be PURGED for the current tenant')
    assert((await redisCommand('ZSCORE', keys.dueIndex, expectation.sessionId)).trim() === '',
        'post-cleanup due index still references the conversation')
    return {
        keys: observed,
        purgeVerification: {
            guardState: guardParts[1],
            guardFence: guardParts[2],
            guardTenantId: guardParts[3],
            dueMemberAbsent: true
        },
        assertions: [
            'B1/B6/B7 conversation facts, summary, feedback, events, snapshot, claims and run keys are absent post-cleanup',
            'compaction lease/fence and per-run ack/terminal kernel keys are absent post-cleanup',
            'conversation due index no longer references the purged conversation; guard is PURGED with bounded grace TTL',
            'session anchor/throttle may remain only with their bounded TTLs and are blocked by the PURGED guard',
            'post-cleanup evidence is directly read with the same read-only redis-cli boundary'
        ]
    }
}

async function runRedisPreCleanup(expectation) {
    if (!redisVerificationEnabled) return
    redisEvidence.status = 'RUNNING'
    redisEvidence.preCleanup.status = 'RUNNING'
    try {
        const result = await verifyRedisPreCleanup(expectation)
        redisEvidence.preCleanup = {status: 'PASS', ...result}
        redisEvidence.note = '本轮 pre-cleanup 已直读；等待 post-cleanup 复核后才能声明核心脚本直验完成。'
    } catch (error) {
        redisEvidence.status = 'FAIL'
        redisEvidence.preCleanup.status = 'FAIL'
        redisEvidence.preCleanup.error = errorDetail(error)
        throw error
    }
}

async function runRedisPostCleanup(expectation) {
    if (!redisVerificationEnabled || redisEvidence.preCleanup.status !== 'PASS') return
    redisEvidence.postCleanup.status = 'RUNNING'
    try {
        const result = await verifyRedisPostCleanup(expectation)
        redisEvidence.postCleanup = {status: 'PASS', ...result}
        redisEvidence.status = 'PASS'
        redisEvidence.note = '本轮真实 redis-cli 定向只读及 post-cleanup 均已执行；不代表 B 套件或 Cluster/多实例验收。'
    } catch (error) {
        redisEvidence.status = 'FAIL'
        redisEvidence.postCleanup.status = 'FAIL'
        redisEvidence.postCleanup.error = errorDetail(error)
        console.error('Redis post-cleanup verification failed:', errorDetail(error))
    } finally {
        redisEvidence.directlyVerifiedByCoreCoverage = redisEvidence.status === 'PASS'
    }
}

function parseSseBlock(block) {
    const data = block.split(/\r?\n/)
        .filter((line) => line.startsWith('data:'))
        .map((line) => `${line.slice(5).trimStart()}\n`)
        .join('')
    if (data === '') return null
    try {
        return JSON.parse(data)
    } catch {
        return null
    }
}

function parseConversationSseBlock(block) {
    const data = block.split(/\r?\n/)
        .filter((line) => line.startsWith('data:'))
        .map((line) => `${line.slice(5).trimStart()}\n`)
        .join('')
    if (data === '') return null
    try {
        return JSON.parse(data)
    } catch {
        throw new CoverageError('conversation stream delivered invalid JSON frame')
    }
}

function terminalRealCode(frame) {
    return frameField(frame, 'code') ?? frameField(frame, 'errorCode')
        ?? frameField(frame, 'turnEnd')?.code ?? null
}

async function pendingRunEvidence(runId) {
    try {
        const response = await request(`/api/ai/pending/${runId}`)
        ok(response)
        return {
            httpStatus: response.status,
            entries: dataArray(response).map((entry) => ({
                toolCallId: entry.toolCallId ?? null,
                name: entry.name ?? null,
                kind: entry.kind ?? null,
                status: entry.status ?? null,
                outcome: entry.outcome ?? null
            })),
            error: null
        }
    } catch (error) {
        return {httpStatus: error?.httpStatus ?? null, entries: null, error: errorDetail(error)}
    }
}

function assignPendingEvidence(error, phase, observation) {
    error.pendingEvidence = {
        ...(error.pendingEvidence ?? {}),
        [phase]: observation.entries,
        [`${phase}HttpStatus`]: observation.httpStatus,
        [`${phase}Error`]: observation.error
    }
}

class RealTerminalFailureError extends CoverageError {
}

function copySettlementEvidence(target, source, runId) {
    target.runId = runId
    target.realCode = source.realCode ?? null
    target.terminalEvidence = source.terminalEvidence ?? null
    target.lastSseEvidence = source.lastSseEvidence ?? null
    target.pendingEvidence = source.pendingEvidence ?? null
    target.cancelResponse = source.cancelResponse ?? null
    target.cancellationSource = source.cancellationSource ?? null
    target.httpStatus = source.httpStatus ?? null
    return target
}

async function captureRequiredPending(runId, phase, error) {
    const observation = await pendingRunEvidence(runId)
    assert(observation.error === null && Array.isArray(observation.entries), `${phase} pending evidence unavailable`)
    assignPendingEvidence(error, phase, observation)
}

async function settleRunAfterSseError(runId, lastSeq, error, scopeErrors = coreCleanupErrors) {
    if (!runId) {
        const detail = 'runId=unknown:SSE cleanup ownership unknown'
        cleanupLog.push(detail)
        cleanupErrors.push(detail)
        scopeErrors.push(detail)
        return false
    }
    activeRuns.add(runId)
    const conversationId = conversationIdFromRunId(runId)
    try {
        const response = await request(`/api/ai/cancel/${runId}`, {method: 'POST'})
        assert(response.status >= 200 && response.status < 300, `SSE error cancel ${response.status}`)
        const data = dataObject(response)
        error.cancelResponse = {
            httpStatus: response.status,
            cancelled: data.cancelled ?? null,
            alreadyCancelled: data.alreadyCancelled ?? null,
            alreadyTerminal: data.alreadyTerminal ?? null,
            statusBeforeCancel: data.statusBeforeCancel ?? null
        }
        if (data.alreadyTerminal === true && data.cancelled === false
            && ['DONE', 'FAILED'].includes(data.statusBeforeCancel)) {
            const terminal = await readConversationSse(conversationId, 0, (frame) => isTerminalFrame(frame),
                false, scopeErrors, 0, false, runId)
            error.terminalEvidence = frameEvidence(terminal.matched)
            error.lastSseEvidence = error.terminalEvidence
            error.realCode = terminalRealCode(terminal.matched)
            const realFailure = data.statusBeforeCancel === 'FAILED' || isErrorTerminalFrame(terminal.matched)
                || error.realCode !== null
            if (realFailure) {
                const failure = copySettlementEvidence(new RealTerminalFailureError(
                    `REAL_TERMINAL_FAILURE runId=${runId} realCode=${error.realCode ?? 'unknown'}`), error, runId)
                tripModelCircuit(failure, 'real-terminal-failed')
                activeRuns.delete(runId)
                throw failure
            }
            assertHealthyTerminal(terminal.matched, {runId, cancelled: false})
            activeRuns.delete(runId)
            cleanupLog.push(`sse-error-cancel:${runId}=ok`)
            safelyRecoveredModelErrors.add(error)
            return true
        }
        assert(data.cancelled === true, `SSE error cancel not accepted: HTTP ${response.status}`)
        const terminal = await readConversationSse(conversationId, lastSeq ?? 0, (frame) => isTerminalFrame(frame),
            false, scopeErrors, 0, false, runId)
        assertHealthyTerminal(terminal.matched, {runId, cancelled: true})
        error.terminalEvidence = frameEvidence(terminal.matched)
        error.lastSseEvidence = error.terminalEvidence
        error.realCode = terminalRealCode(terminal.matched)
        activeRuns.delete(runId)
        cleanupLog.push(`sse-error-cancel:${runId}=ok`)
        safelyRecoveredModelErrors.add(error)
        return true
    } catch (cleanupError) {
        if (cleanupError instanceof RealTerminalFailureError) throw cleanupError
        console.error('SSE error cleanup failed:', cleanupError)
        const detail = `sse-error-cancel:${runId}=${errorDetail(cleanupError)}`
        cleanupLog.push(detail)
        cleanupErrors.push(detail)
        scopeErrors.push(detail)
        return false
    }
}

async function readConversationSse(conversationId, cursor, predicate, recoverOnError = true,
                                   scopeErrors = coreCleanupErrors, eofRetry = 0, drainToEof = false,
                                   knownRunId = null) {
    const started = Date.now()
    let reader = null
    let previousSeq = numericSeq(cursor) ?? 0
    let recoverySeq = previousSeq
    let matched = null
    let terminalSeen = false
    let httpStatus = null
    let nextCursor = previousSeq
    let lastHighSeq = null
    let runId = knownRunId
    let remainingEofRetries = Number.isInteger(eofRetry) && eofRetry > 0 ? eofRetry : 0
    const frames = []
    const shouldRead = () => matched === null || drainToEof
    try {
        while (shouldRead()) {
            let buffer = ''
            const response = await fetch(`${base.toString().replace(/\/$/, '')}/api/ai/conversations/${encodeURIComponent(conversationId)}/stream?cursor=${encodeURIComponent(nextCursor)}`, {
                headers: {...headers(), Accept: 'text/event-stream'},
                signal: AbortSignal.timeout(timeoutMs)
            })
            httpStatus = response.status
            const contentType = response.headers.get('content-type') ?? ''
            assert(response.status === 200 && contentType.includes('text/event-stream'),
                `conversation stream expected 200 text/event-stream, got ${response.status} ${contentType}`)
            const highSeqHeader = response.headers.get('x-high-seq')
            assert(/^\d+$/.test(highSeqHeader ?? ''),
                `conversation stream expected X-High-Seq header, got ${highSeqHeader}`)
            const highSeq = Number(highSeqHeader)
            assert(Number.isSafeInteger(highSeq) && highSeq >= previousSeq,
                `conversation stream X-High-Seq=${highSeq} is below cursor=${previousSeq}`)
            lastHighSeq = highSeq
            reader = response.body.getReader()
            const decoder = new TextDecoder()
            const processFrame = (frame) => {
                if (frame === null || frame === undefined) return
                assert(frame !== null && typeof frame === 'object' && !Array.isArray(frame),
                    'conversation stream frame must be an object')
                if (frame.kind === 'heartbeat' && !Object.prototype.hasOwnProperty.call(frame, 'eventSeq')
                    && !Object.prototype.hasOwnProperty.call(frame, 'type')) return
                assertConversationDelta(frame, conversationId, previousSeq)
                runId = frame.runId
                activeRuns.add(runId)
                previousSeq = frame.eventSeq
                if (isTerminalFrame(frame)) terminalSeen = true
                if (recoverOnError) trackCreatedTaskFrame(frame)
                frames.push(frame)
                if (matched === null && predicate(frame)) matched = frame
                recoverySeq = previousSeq
            }
            const processBufferedFrames = () => {
                let boundary
                while ((boundary = buffer.search(/\r?\n\r?\n/)) >= 0 && shouldRead()) {
                    const block = buffer.slice(0, boundary)
                    buffer = buffer.slice(boundary).replace(/^\r?\n/, '')
                    const frame = parseConversationSseBlock(block)
                    if (frame !== null) processFrame(frame)
                }
            }
            while (shouldRead()) {
                const {done, value} = await reader.read()
                if (done) break
                buffer += decoder.decode(value, {stream: true})
                processBufferedFrames()
            }
            buffer += decoder.decode()
            processBufferedFrames()
            if (shouldRead() && buffer.trim() !== '') {
                const frame = parseConversationSseBlock(buffer)
                buffer = ''
                if (frame !== null) processFrame(frame)
            }
            await reader.cancel().catch(() => {
            })
            reader = null
            if (matched !== null) break
            if (!shouldRetrySseEof(matched, remainingEofRetries, terminalSeen)) break
            remainingEofRetries -= 1
            nextCursor = recoverySeq
            await sleep(SSE_EOF_RETRY_DELAY_MS)
        }
        assert(matched !== null,
            `conversation SSE predicate not reached; cursor=${recoverySeq}; frames=${formatSseFrames(frames.map((frame) => ({type: frameKind(frame), name: frameField(frame, 'name'), seq: frame.eventSeq ?? null})))}`)
        return {
            frames,
            matched,
            lastSeq: previousSeq,
            highSeq: lastHighSeq,
            latencyMs: Date.now() - started,
            drainedToEof: drainToEof
        }
    } catch (error) {
        if (httpStatus !== null && error !== null && (typeof error === 'object' || typeof error === 'function')
            && error.httpStatus === undefined) {
            error.httpStatus = httpStatus
        }
        error.lastSseEvidence = frameEvidence(frames.at(-1))
        if (recoverOnError) {
            const scriptTimeout = isScriptTimeout(error)
            if (!scriptTimeout) tripModelCircuit(error, runId ? 'sse-failed' : 'sse-unknown')
            const recovered = await settleRunAfterSseError(runId, recoverySeq, error, scopeErrors)
            if (scriptTimeout) throw scriptTimeoutCancelError(error, runId, recoverySeq, 'MODEL_RESPONSE', recovered)
        }
        throw error
    } finally {
        if (reader !== null) await reader.cancel().catch(() => {
        })
    }
}

async function startChat(sessionId, message, context, predicate, awaitTerminal = false, recordCoverage = true,
                         scopeErrors = coreCleanupErrors, params = null, allowPlainTextRetry = false) {
    const started = Date.now()
    return modelCall(async () => {
        let chat
        try {
            chat = await readSseChat(sessionId, message, context, predicate, true, scopeErrors,
                params, allowPlainTextRetry)
        } catch (error) {
            if (recordCoverage && !(allowPlainTextRetry && error instanceof PlainTextModelResponseError)) {
                record('POST /api/ai/chat', {
                    httpStatus: null,
                    latencyMs: Date.now() - started,
                    assertions: [],
                    error: errorDetail(error)
                })
            }
            throw error
        }
        if (!awaitTerminal) return chat
        const terminal = await callConversationSse(sessionId, chat.lastSeq, (frame) => {
            if (!isTerminalFrame(frame)) return false
            assertHealthyTerminal(frame, {runId: chat.runId})
            return true
        }, true, scopeErrors, 'model-terminal', false, true, chat.runId)
        return {...chat, terminal: terminal.matched, terminalLatencyMs: terminal.latencyMs}
    }, allowPlainTextRetry)
}

async function readSseChat(sessionId, message, context, predicate, recoverOnError = true,
                           scopeErrors = coreCleanupErrors, params = null, allowPlainTextRetry = false) {
    const started = Date.now()
    const body = {
        sessionId, message, context, clientRequestId: `${runPrefix}-${randomUUID()}`,
        ...(params === null ? {} : {params})
    }
    let reader = null
    let buffer = ''
    let previousSeq = 0
    let recoverySeq = 0
    let runId = null
    let matched = null
    const frames = []
    try {
        const response = await fetch(`${base.toString().replace(/\/$/, '')}/api/ai/chat`, {
            method: 'POST',
            headers: headers(true),
            body: JSON.stringify(body),
            signal: AbortSignal.timeout(timeoutMs)
        })
        const contentType = response.headers.get('content-type') ?? ''
        if (response.status !== 200 || !contentType.includes('text/event-stream')) {
            throw new CoverageError(`chat expected SSE, got ${response.status} ${contentType}`)
        }
        reader = response.body.getReader()
        const decoder = new TextDecoder()
        const processFrame = (frame) => {
            runId = frame.runId ?? runId
            if (runId !== null) activeRuns.add(runId)
            if (typeof frame.seq === 'number') {
                assert(frame.seq > previousSeq, `chat seq must increase: ${frame.seq} <= ${previousSeq}`)
                previousSeq = frame.seq
            }
            trackCreatedTaskFrame(frame)
            if (frame.type === 'done' || frame.type === 'error') assertHealthyTerminal(frame, {runId})
            frames.push(frame)
            if (predicate(frame)) matched = frame
            recoverySeq = previousSeq
            if (allowPlainTextRetry && matched === null && frame.type === 'done' && frame.cancelled !== true
                && frames.every((item) => !['tool_start', 'tool_result', 'confirm_request', 'frontend_tool_request'].includes(item.type))) {
                throw new PlainTextModelResponseError('model returned normal done without tool activity before predicate matched')
            }
        }
        while (matched === null) {
            const {done, value} = await reader.read()
            if (done) break
            buffer += decoder.decode(value, {stream: true})
            let boundary
            while ((boundary = buffer.search(/\r?\n\r?\n/)) >= 0 && matched === null) {
                const block = buffer.slice(0, boundary)
                buffer = buffer.slice(boundary).replace(/^\r?\n/, '')
                const frame = parseSseBlock(block)
                if (frame !== null) processFrame(frame)
            }
        }
        assert(runId !== null, 'chat start did not carry runId')
        activeRuns.add(runId)
        assert(matched !== null, `chat predicate not reached; frames=${frames.map((frame) => `${frame.type}:${frame.name ?? ''}`).join(',')}`)
        return {runId, frames, matched, lastSeq: previousSeq, latencyMs: Date.now() - started}
    } catch (error) {
        error.lastSseEvidence = frameEvidence(frames.at(-1))
        if (recoverOnError) {
            const scriptTimeout = isScriptTimeout(error)
            if (!scriptTimeout && (!allowPlainTextRetry || !(error instanceof PlainTextModelResponseError))) {
                tripModelCircuit(error, runId ? 'sse-failed' : 'sse-unknown')
            }
            const recovered = await settleRunAfterSseError(runId, recoverySeq, error, scopeErrors)
            if (scriptTimeout) throw scriptTimeoutCancelError(error, runId, recoverySeq, 'MODEL_RESPONSE', recovered)
        }
        throw error
    } finally {
        if (reader !== null) await reader.cancel().catch(() => {
        })
    }
}

async function callConversationSse(conversationId, cursor, predicate, recordResult = true,
                                   scopeErrors = coreCleanupErrors, stage = 'unspecified', drainToEof = false,
                                   recoverOnError = true, knownRunId = null) {
    const started = Date.now()
    try {
        const result = await readConversationSse(conversationId, cursor, predicate, recoverOnError, scopeErrors,
            SSE_EOF_RETRY_ATTEMPTS, drainToEof, knownRunId)
        if (recordResult) {
            record('GET /api/ai/conversations/{conversationId}/stream', {
                httpStatus: 200,
                latencyMs: result.latencyMs,
                assertions: [`SSE ${frameKind(result.matched)} eventSeq=${result.lastSeq} highSeq=${result.highSeq ?? 'unknown'}`,
                    ...(drainToEof ? [`batch drained to EOF at eventSeq=${result.lastSeq}`] : [])],
                stage
            })
        }
        return result
    } catch (error) {
        if (recordResult) {
            record('GET /api/ai/conversations/{conversationId}/stream', {
                httpStatus: error?.httpStatus ?? null,
                latencyMs: Date.now() - started,
                assertions: [],
                error: `${stage}: ${errorDetail(error)}`,
                stage
            })
        }
        throw error
    }
}

async function waitForCancelStatus(runId, evidence) {
    const probe = evidence.statusProbe
    let lastObservation = null
    for (let attempt = 1; attempt <= CANCEL_STATUS_POLL_ATTEMPTS; attempt += 1) {
        const started = Date.now()
        let response = null
        try {
            response = await request(`/api/ai/runs/${encodeURIComponent(runId)}`)
            assert([200, 503].includes(response.status), `cancel status poll unexpected HTTP ${response.status}`)
            let status = null
            let degraded = response.status === 503
            if (!degraded) {
                ok(response)
                const data = dataObject(response)
                assert(data.exists === true && data.snapshot?.runId === runId,
                    'cancel status poll returned no run snapshot')
                status = data.snapshot.status ?? null
            }
            const observation = {
                attempt,
                httpStatus: response.status,
                latencyMs: response.latencyMs,
                status,
                ready: status !== null,
                preparing: false,
                degraded
            }
            lastObservation = observation
            probe.trajectory.push(observation)
            probe.degraded = probe.degraded || degraded
            const outcome = classifyCancelProbe(observation)
            probe.outcome = outcome
            record('GET /api/ai/runs/{runId}', {
                httpStatus: response.status,
                latencyMs: response.latencyMs,
                assertions: [`cancel status poll ${attempt}: ${outcome}; status=${observation.status ?? 'unknown'}; degraded=${degraded}`],
                stage: 'after-cancel-status-probe'
            })
            if (outcome === 'CANCELLED' || outcome === 'OTHER_TERMINAL') {
                probe.finalStatus = observation.status
                evidence.runStatus = observation.status
                return observation
            }
        } catch (error) {
            const message = errorDetail(error)
            probe.error = message
            record('GET /api/ai/runs/{runId}', {
                httpStatus: response?.status ?? null,
                latencyMs: response?.latencyMs ?? Date.now() - started,
                assertions: [],
                error: `after-cancel-status-probe: ${message}`,
                stage: 'after-cancel-status-probe'
            })
            throw error
        }
        if (attempt < CANCEL_STATUS_POLL_ATTEMPTS) await sleep(CANCEL_STATUS_POLL_INTERVAL_MS)
    }
    probe.timedOut = true
    probe.outcome = classifyCancelProbe({...lastObservation, attemptsExhausted: true})
    if (lastObservation?.status === 'SUSPENDED' && evidence.redisFlagWritten === true) {
        throw new CoverageError(`cancel accepted but not driven: status remained SUSPENDED after ${CANCEL_STATUS_POLL_ATTEMPTS} run status polls with redisFlagWritten=true; terminal delta was not observed`)
    }
    if (probe.outcome === 'DEGRADED') {
        throw new CoverageError(`cancel status poll degraded after ${CANCEL_STATUS_POLL_ATTEMPTS} attempts; no terminal status confirmed`)
    }
    throw new CoverageError(`cancel status poll timed out after ${CANCEL_STATUS_POLL_ATTEMPTS} attempts; last status=${lastObservation?.status ?? 'unknown'}`)
}

function trackCreatedTaskFrame(frame) {
    if (frameKind(frame) !== 'tool_result' || frameField(frame, 'name') !== 'create_task'
        || frameField(frame, 'outcome') !== 'ok') return
    const taskId = taskIdFrom([frame])
    if (taskId === null) {
        throw new CoverageError('successful create_task result has no positive safe-integer task id (number or decimal string); cleanup ownership unknown')
    }
    createdTasks.add(taskId)
}

function normalizeTaskId(value) {
    if (typeof value === 'number') {
        return Number.isSafeInteger(value) && value > 0 ? String(value) : null
    }
    if (typeof value !== 'string' || !/^[1-9]\d*$/.test(value)) return null
    const numeric = Number(value)
    return Number.isSafeInteger(numeric) && numeric > 0 ? String(numeric) : null
}

function taskIdFrom(frames) {
    for (const frame of frames) {
        if (frameKind(frame) !== 'tool_result' || frameField(frame, 'name') !== 'create_task') continue
        const structured = normalizeTaskId(frameField(frame, 'createdTaskId') ?? frameField(frame, 'data')?.createdTaskId)
        if (structured !== null) return structured
        const match = /任务\s*#(\d+)/.exec(String(frameField(frame, 'result') ?? ''))
        if (match) return normalizeTaskId(match[1])
    }
    return null
}

async function cleanupOne(kind, id, fn, scopeErrors = coreCleanupErrors) {
    try {
        await fn()
        cleanupLog.push(`${kind}=${id}:ok`)
    } catch (error) {
        console.error(`Cleanup failed for ${kind}=${id}:`, error)
        const detail = `${kind}=${id}:${errorDetail(error)}`
        cleanupLog.push(detail)
        cleanupErrors.push(detail)
        scopeErrors.push(detail)
    }
}

function ensureLoadEntry(plan) {
    const existing = apiLoad.endpoints[plan.key]
    if (existing !== undefined) return existing
    const entry = {
        route: plan.route,
        variant: plan.variant,
        scenario: plan.scenario,
        modelGate: plan.modelGate === true,
        serial: plan.serial === true,
        configured: apiLoadConfig.requestsPerEndpoint,
        requested: 0,
        completed: 0,
        failed: 0,
        scriptTimeoutCancelled: 0,
        skipped: 0,
        status: 'PENDING',
        latencyMs: null,
        httpStatuses: {},
        errors: [],
        durationMs: null,
        notes: plan.note ? [plan.note] : []
    }
    apiLoad.endpoints[plan.key] = entry
    return entry
}

function attachHttpStatus(error, status) {
    if (status !== null && error !== null && (typeof error === 'object' || typeof error === 'function')
        && error.httpStatus === undefined) {
        error.httpStatus = status
    }
    return error
}

function limitedMessage(message) {
    const text = String(message)
    return text.length > 500 ? `${text.slice(0, 500)}...` : text
}

function sleep(ms) {
    return new Promise((resolve) => setTimeout(resolve, ms))
}

function httpUnit(url, options, assertion) {
    return async () => {
        const response = await request(url, options)
        try {
            await assertion(response)
        } catch (error) {
            throw attachHttpStatus(error, response.status)
        }
        return {status: response.status, latencyMs: response.latencyMs}
    }
}

async function runLoadScenario(runner, plan, unit, overrides = {}) {
    const entry = ensureLoadEntry(plan)
    const startedAt = Date.now()
    const configured = overrides.configured ?? entry.configured
    entry.configured = configured
    entry.skipped = overrides.skipped ?? 0
    entry.requested = 0
    entry.completed = 0
    entry.failed = 0
    entry.scriptTimeoutCancelled = 0
    entry.latencyMs = summarizeLatencies([])
    entry.httpStatuses = {}
    entry.errors = []
    if (configured === 0) {
        entry.durationMs = 0
        entry.status = 'SKIPPED'
        return entry
    }
    const attempt = (index) => runner.run(async () => {
        entry.requested += 1
        try {
            const result = await unit(index)
            return {
                ok: true,
                status: result?.status ?? null,
                latencyMs: Number.isFinite(result?.latencyMs) ? result.latencyMs : null
            }
        } catch (error) {
            console.error(`API load attempt failed for ${plan.key} #${index}:`, error)
            return {
                ok: false,
                status: error?.httpStatus ?? null,
                latencyMs: null,
                message: limitedMessage(errorDetail(error)),
                classification: error?.classification ?? 'FAIL',
                realCode: error?.realCode ?? null,
                runId: error?.runId ?? null
            }
        }
    })
    let attempts
    if (entry.serial) {
        attempts = []
        for (let index = 0; index < configured; index += 1) {
            try {
                attempts.push({status: 'fulfilled', value: await attempt(index)})
            } catch (reason) {
                attempts.push({status: 'rejected', reason})
            }
        }
    } else {
        attempts = await Promise.allSettled(Array.from({length: configured}, (_, index) => attempt(index)))
    }
    const samples = []
    attempts.forEach((settled, index) => {
        if (settled.status === 'rejected') {
            console.error(`API load attempt rejected for ${plan.key} #${index}:`, settled.reason)
            entry.failed += 1
            if (settled.reason?.classification === 'SCRIPT_TIMEOUT_CANCEL') entry.scriptTimeoutCancelled += 1
            entry.errors.push({
                index,
                httpStatus: null,
                message: limitedMessage(errorDetail(settled.reason)),
                classification: settled.reason?.classification ?? 'FAIL',
                realCode: settled.reason?.realCode ?? null,
                runId: settled.reason?.runId ?? null
            })
            return
        }
        const attempt = settled.value
        if (attempt.status !== null) {
            const code = String(attempt.status)
            entry.httpStatuses[code] = (entry.httpStatuses[code] ?? 0) + 1
        }
        if (attempt.ok) {
            entry.completed += 1
            if (attempt.latencyMs !== null) samples.push(attempt.latencyMs)
        } else {
            entry.failed += 1
            if (attempt.classification === 'SCRIPT_TIMEOUT_CANCEL') entry.scriptTimeoutCancelled += 1
            entry.errors.push({
                index,
                httpStatus: attempt.status,
                message: attempt.message,
                classification: attempt.classification,
                realCode: attempt.realCode,
                runId: attempt.runId,
                evidencePath: attempt.evidencePath
            })
        }
    })
    entry.latencyMs = summarizeLatencies(samples)
    entry.durationMs = Date.now() - startedAt
    entry.status = entry.requested === entry.configured
    && entry.completed === entry.configured
    && entry.failed === 0
        ? 'PASS'
        : 'FAIL'
    return entry
}

function buildLoadUnits({sessionId, runId, historyExpectation}) {
    const units = new Map()

    units.set('GET /api/ai/health', httpUnit('/api/ai/health', {}, (response) => {
        const data = dataObject(response)
        assert([200, 503].includes(response.status), `health unexpected ${response.status}`)
        assert(typeof data.code === 'string' && data.code.length > 0, 'health code missing')
    }))
    units.set('GET /api/ai/tools', httpUnit('/api/ai/tools', {}, (response) => {
        ok(response)
        const data = dataObject(response)
        assert(Array.isArray(data.toolNames) && data.toolNames.includes('create_task'), 'create_task not disclosed')
    }))
    units.set('GET /api/ai/tenants', httpUnit('/api/ai/tenants', {}, (response) => {
        ok(response)
        const data = dataArray(response)
        assert(data.some((tenant) => String(tenant.tenantId ?? tenant.id) === tenantId), 'current tenant not in directory')
    }))
    units.set('GET /api/ai/kb/status', httpUnit('/api/ai/kb/status', {}, (response) => {
        ok(response)
        const data = dataObject(response)
        assert(typeof data.enabled === 'boolean' && typeof data.ready === 'boolean', 'KB enabled/ready missing')
    }))
    units.set('GET /api/ai/kb/docs', httpUnit('/api/ai/kb/docs', {}, (response) => {
        ok(response)
        const data = dataArray(response)
        assert(data.every((doc) => typeof doc.id === 'string' && typeof doc.title === 'string'), 'KB doc shape invalid')
    }))
    units.set('GET /api/ai/runs', httpUnit('/api/ai/runs', {}, (response) => {
        ok(response)
        const data = dataObject(response)
        assert(Array.isArray(data.items) && data.items.some((run) => run.runId === runId),
            'run list lacks the shared terminal run')
    }))
    units.set('GET /api/ai/runs/{runId}', httpUnit(`/api/ai/runs/${runId}`, {}, (response) => {
        ok(response)
        const data = dataObject(response)
        assert(data.exists === true && data.snapshot?.runId === runId, 'run detail missing for the shared terminal run')
        assert(data.snapshot.sessionId === sessionId && data.snapshot.status === 'CANCELLED',
            'shared terminal run ownership/final status mismatch')
    }))
    units.set('GET /api/ai/conversations/{conversationId}/snapshot',
        httpUnit(`/api/ai/conversations/${encodeURIComponent(sessionId)}/snapshot`, {}, (response) => {
            ok(response)
            const data = dataObject(response)
            assert(data.conversationId === sessionId, 'conversation snapshot ownership mismatch')
            assert(Number.isFinite(data.version) && Number.isFinite(data.coveredSeq)
                && data.version >= 1 && data.coveredSeq >= 1, 'conversation snapshot version/coveredSeq invalid')
            assert(data.runStatus === 'IDLE' && (data.activeRunId === null || data.activeRunId === ''),
                'terminal conversation snapshot must be IDLE without activeRunId')
            assert(Array.isArray(data.messages) && Array.isArray(data.pendingCards),
                'conversation snapshot projections missing')
        }))
    units.set('GET /api/ai/history/{sessionId}',
        httpUnit(`/api/ai/history/${sessionId}?latest=100`, {}, (response) => {
            ok(response)
            const data = dataObject(response)
            assert(data.sessionId === sessionId && data.hasMore !== true, 'terminal history must be one complete bounded page')
            assertMainTerminalHistory(data.messages, historyExpectation, 'API load history')
        }))
    units.set('GET /api/ai/context/{sessionId}', httpUnit(`/api/ai/context/${sessionId}`, {}, (response) => {
        ok(response)
        const data = dataObject(response)
        assert(data.sessionId === sessionId, 'context sessionId mismatch')
    }))
    units.set('GET /api/ai/pending/{runId}', httpUnit(`/api/ai/pending/${runId}`, {}, (response) => {
        ok(response)
        const data = dataArray(response)
        assert(data.every((pending) => typeof pending.toolCallId === 'string'), 'pending entry shape invalid')
    }))
    units.set('GET /api/ai/conversations/{conversationId}/feedback',
        httpUnit(`/api/ai/conversations/${encodeURIComponent(sessionId)}/feedback`, {}, (response) => {
            ok(response)
            const data = dataObject(response)
            assert(data[historyExpectation.feedbackMessageId] === 1,
                'conversation feedback map lacks the created rating=1 entry')
        }))
    units.set('GET /api/ai/cancel/{runId}', httpUnit(`/api/ai/cancel/${runId}`, {}, (response) => {
        ok(response)
        const data = dataObject(response)
        assert(data.redisFlag === true || data.localFlag === true, 'cancel flag missing on the terminal run')
    }))
    units.set('GET /api/ai/conversations/{conversationId}/events',
        httpUnit(`/api/ai/conversations/${encodeURIComponent(sessionId)}/events?cursor=0&limit=500`, {}, (response) => {
            ok(response)
            const data = dataObject(response)
            assert(data.status === 'OK', `conversation events status was ${data.status ?? 'unknown'}`)
            assert(Array.isArray(data.events) && data.events.length > 0, 'conversation events page is empty')
            assert(Number.isSafeInteger(data.highSeq) && Number.isSafeInteger(data.lowSeq),
                'conversation events page lacks highSeq/lowSeq')
            assert(response.xHighSeq === String(data.highSeq),
                `conversation events X-High-Seq mismatch: header=${response.xHighSeq} highSeq=${data.highSeq}`)
            let previousEventSeq = -1
            for (const event of data.events) {
                assertConversationDelta(event, sessionId, previousEventSeq)
                previousEventSeq = event.eventSeq
            }
        }))
    units.set('GET /api/ai/conversations/{conversationId}/stream [sse-replay]', async () => {
        try {
            const result = await readConversationSse(sessionId, 0, (frame) => {
                if (!isTerminalFrame(frame)) return false
                assertHealthyTerminal(frame, {runId, cancelled: true})
                return true
            }, false, coreCleanupErrors, 0, false, runId)
            assert(Number.isSafeInteger(result.highSeq), 'conversation stream replay lacks X-High-Seq')
            return {status: 200, latencyMs: result.latencyMs}
        } finally {
            activeRuns.delete(runId)
        }
    })
    units.set('POST /api/ai/cancel/{runId} [terminal-idempotent]',
        httpUnit(`/api/ai/cancel/${runId}`, {method: 'POST'}, (response) => {
            ok(response)
            const data = dataObject(response)
            assert(data.cancelled === true, 'terminal cancel did not report cancelled=true')
            assert(data.alreadyCancelled === true, 'terminal cancel did not report alreadyCancelled=true')
        }))
    units.set('POST /api/ai/frontend-tool-claim [terminal-noop]', async () => {
        const response = await request('/api/ai/frontend-tool-claim', {
            method: 'POST',
            json: true,
            body: JSON.stringify({
                runId,
                runEpoch: historyExpectation.runEpoch,
                toolCallId: historyExpectation.navigationCallId,
                executionToken: 'core-load-terminal-token',
                claimantId: 'core-load-tab'
            })
        })
        try {
            assert(response.status === 200, `terminal frontend-tool-claim expected 200, got ${response.status}`)
            const data = dataObject(response)
            assert(data.won === (data.outcome === 'WON'), 'terminal frontend-tool-claim outcome/won inconsistent')
            assert(data.won === false && data.outcome === 'CANCELLED',
                'terminal frontend-tool-claim must be a CANCELLED no-op')
            assert(data.runId === runId && data.toolCallId === historyExpectation.navigationCallId,
                'terminal frontend-tool-claim ownership mismatch')
        } catch (error) {
            throw attachHttpStatus(error, response.status)
        }
        return {status: response.status, latencyMs: response.latencyMs}
    })
    units.set('POST /api/ai/cancel/client-request', async (index) => {
        const loadSession = newSessionId()
        createdSessions.add(loadSession)
        loadCreatedSessions.add(loadSession)
        const clientRequestId = `${runPrefix}-load-client-request-${index}-${randomUUID()}`
        const response = await request('/api/ai/cancel/client-request', {
            method: 'POST',
            json: true,
            body: JSON.stringify({sessionId: loadSession, clientRequestId})
        })
        try {
            ok(response)
            const data = dataObject(response)
            assert(data.cancelled === true && data.pendingRun === true, 'clientRequestId pre-cancel tombstone missing')
            assert(data.clientRequestId === clientRequestId, 'clientRequestId echo mismatch')
        } catch (error) {
            throw attachHttpStatus(error, response.status)
        }
        return {status: response.status, latencyMs: response.latencyMs}
    })
    units.set('POST /api/ai/feedback', async (index) => {
        const messageId = boundedId(`${runPrefix}-load-feedback-${index}-${randomUUID()}`, 64)
        const response = await request('/api/ai/feedback', {
            method: 'POST',
            json: true,
            body: JSON.stringify({messageId, sessionId, rating: 1, reason: 'api load'})
        })
        try {
            ok(response)
            assert(dataObject(response).saved === true, 'feedback was not saved')
            loadFeedbackMessageIds.add(messageId)
        } catch (error) {
            throw attachHttpStatus(error, response.status)
        }
        return {status: response.status, latencyMs: response.latencyMs}
    })
    units.set('GET /api/ai/session/{sessionId}/status',
        httpUnit(`/api/ai/session/${sessionId}/status`, {}, (response) => {
            ok(response)
            const data = dataObject(response)
            assert(data.state === 'ALIVE', `shared session status was ${data.state ?? 'unknown'}`)
        }))
    units.set('POST /api/ai/session', async () => {
        const response = await request('/api/ai/session', {method: 'POST', json: true})
        try {
            ok(response)
            const data = dataObject(response)
            const createdSessionId = normalizeTaskId(data.sessionId)
            assert(createdSessionId !== null, 'sessionId missing')
            loadSessionIds.push(createdSessionId)
            createdSessions.add(createdSessionId)
            loadCreatedSessions.add(createdSessionId)
        } catch (error) {
            throw attachHttpStatus(error, response.status)
        }
        return {status: response.status, latencyMs: response.latencyMs}
    })
    units.set('DELETE /api/ai/session/{sessionId}', async (index) => {
        const loadSession = loadSessionIds[index]
        assert(typeof loadSession === 'string' && loadSession.length > 0,
            'no successfully created session is available for the paired DELETE load')
        const response = await request(`/api/ai/session/${loadSession}`, {method: 'DELETE'})
        try {
            ok(response)
            const data = dataObject(response)
            const deferred = Array.isArray(data.deferred) ? data.deferred : []
            const errors = Array.isArray(data.errors) ? data.errors : []
            assert(data.complete === true && deferred.length === 0 && errors.length === 0,
                `session purge incomplete: HTTP ${response.status}`)
            createdSessions.delete(loadSession)
            loadCreatedSessions.delete(loadSession)
        } catch (error) {
            throw attachHttpStatus(error, response.status)
        }
        return {status: response.status, latencyMs: response.latencyMs}
    })

    return units
}

async function runApiLoadStage({sessionId, runId, historyExpectation}) {
    if (!apiLoad.enabled) return
    apiLoad.ran = true
    apiLoad.status = 'RUNNING'
    loadBaselines.captured = true
    loadBaselines.tasks = new Set(createdTasks)
    loadBaselines.runs = new Set(activeRuns)
    const runner = createLoadRunner({concurrency: apiLoadConfig.concurrency})
    try {
        if (redisClusterEnabled) await captureClusterCommandStats('before')
        const units = buildLoadUnits({sessionId, runId, historyExpectation})
        for (const plan of API_LOAD_PLAN) {
            const entry = ensureLoadEntry(plan)
            const unit = units.get(plan.key)
            if (unit === undefined) {
                entry.status = 'FAIL'
                entry.failed = entry.configured
                entry.errors.push({index: null, httpStatus: null, message: 'no load unit registered for plan entry'})
                continue
            }
            const overrides = plan.pairedDeletes === true
                ? (() => {
                    const planned = planPairedDeletes(loadSessionIds, apiLoadConfig.requestsPerEndpoint)
                    return {configured: planned.configured, skipped: planned.skipped}
                })()
                : undefined
            await runLoadScenario(runner, plan, unit, overrides)
        }
    } catch (error) {
        console.error('API load stage failed:', error)
        apiLoad.fatalError = limitedMessage(errorDetail(error))
        apiLoad.notes.push('load stage aborted before every planned entry finished')
    } finally {
        if (redisClusterEnabled && clusterCommandStats.before.status === 'PASS') {
            try {
                await captureClusterCommandStats('after')
            } catch (error) {
                apiLoad.fatalError = limitedMessage(errorDetail(error))
                apiLoad.notes.push('Cluster after commandstats capture failed; cumulative counters cannot prove this run')
            }
        }
        apiLoad.maxObservedApiInFlight = runner.snapshot().maxObserved
    }
}

async function knowledgeWorkflow() {
    const sessionId = newSessionId()
    createdSessions.add(sessionId)
    const knowledge = await startChat(sessionId, '请查询区域费率的正式管理口径，并给出引用。', null,
        (frame) => frame.type === 'tool_start' && frame.name === 'kb_search', true)
    record('POST /api/ai/chat', {
        httpStatus: 200,
        latencyMs: knowledge.latencyMs,
        assertions: ['real KB retrieval through chat', 'kb_search observed', 'done terminal confirmed']
    })
    activeRuns.delete(knowledge.runId)
}


async function independentModelWorker(workflow) {
    try {
        return await workflow()
    } catch (error) {
        if (!(error instanceof ScriptTimeoutCancelError)) tripModelCircuit(error, 'model-worker')
        throw error
    }
}

async function runIndependentModelScenarios() {
    const results = await Promise.allSettled([
        knowledgeWorkflow, knowledgeWorkflow, knowledgeWorkflow, knowledgeWorkflow, knowledgeWorkflow, knowledgeWorkflow
    ].map((workflow) => independentModelWorker(workflow)))
    if (modelFailure !== null) throw modelFailure.error
    const failed = results.find((result) => result.status === 'rejected')
    if (failed) throw failed.reason
}

let mainSession = null
const feedbackMessageId = boundedId(`${runPrefix}-feedback-${randomUUID()}`, 64)
const cancelEvidence = {
    runId: null,
    httpStatus: null,
    statusBeforeCancel: null,
    parkedResume: null,
    cancelFinalize: null,
    redisFlagWritten: null,
    alreadyCancelled: null,
    degraded: null,
    suspendedBatch: {matched: null, frames: [], lastSeq: null, drainedToEof: false},
    statusProbe: {
        maxAttempts: CANCEL_STATUS_POLL_ATTEMPTS,
        intervalMs: CANCEL_STATUS_POLL_INTERVAL_MS,
        trajectory: [],
        outcome: 'NOT_RUN',
        finalStatus: null,
        degraded: false,
        timedOut: false,
        error: null
    },
    runStatus: null,
    terminalFrame: null,
    terminalFrames: [],
    cancelFlag: null
}
let feedbackCreated = false
let redisExpectation = null

async function main() {
    await call('GET /api/ai/health', '/api/ai/health', {}, async (response) => {
        const data = dataObject(response)
        assert([200, 503].includes(response.status), `health unexpected ${response.status}`)
        assert(typeof data.code === 'string' && data.code.length > 0, 'health code missing')
        return `health ${response.status} ${data.code}`
    })
    await call('GET /api/ai/tools', '/api/ai/tools', {}, async (response) => {
        ok(response)
        const data = dataObject(response)
        assert(Array.isArray(data.toolNames) && data.toolNames.includes('create_task'), 'create_task not disclosed')
        return `tools=${data.toolNames.length}`
    })
    await call('GET /api/ai/tenants', '/api/ai/tenants', {}, async (response) => {
        ok(response)
        const data = dataArray(response)
        assert(data.some((tenant) => String(tenant.tenantId ?? tenant.id) === tenantId), 'current tenant not in directory')
        return `tenants=${data.length}`
    })
    await call('GET /api/ai/kb/status', '/api/ai/kb/status', {}, async (response) => {
        ok(response)
        const data = dataObject(response)
        assert(typeof data.enabled === 'boolean' && typeof data.ready === 'boolean', 'KB enabled/ready missing')
        return `kb enabled=${data.enabled} ready=${data.ready}`
    })
    await call('GET /api/ai/kb/docs', '/api/ai/kb/docs', {}, async (response) => {
        ok(response)
        const data = dataArray(response)
        assert(data.every((doc) => typeof doc.id === 'string' && typeof doc.title === 'string'), 'KB doc shape invalid')
        return `kb docs=${data.length}`
    })

    const clientCancelSession = newSessionId()
    createdSessions.add(clientCancelSession)
    await call('POST /api/ai/cancel/client-request', '/api/ai/cancel/client-request', {
        method: 'POST',
        json: true,
        body: JSON.stringify({
            sessionId: clientCancelSession,
            clientRequestId: `${runPrefix}-pre-cancel-${randomUUID()}`
        })
    }, async (response) => {
        ok(response)
        const data = dataObject(response)
        assert(data.cancelled === true && data.pendingRun === true, 'clientRequestId pre-cancel tombstone missing')
        return `clientRequestId pre-cancel ${data.clientRequestId}`
    })

    const mainSessionResponse = await call('POST /api/ai/session', '/api/ai/session', {
        method: 'POST',
        json: true
    }, async (response) => {
        ok(response)
        const data = dataObject(response)
        assert(normalizeTaskId(data.sessionId) !== null, 'main sessionId missing or invalid')
        return `main session created ${data.sessionId}`
    })
    mainSession = normalizeTaskId(dataObject(mainSessionResponse).sessionId)
    createdSessions.add(mainSession)
    const mainUserMessage = '请调用 create_task 工具创建导出任务，不要调用其他工具。'
    const mainChat = await startChat(mainSession, mainUserMessage, null,
        (frame) => frame.type === 'confirm_request' && frame.name === 'create_task')
    let mainRun = mainChat.runId
    const initialRunId = mainRun
    const createCallId = mainChat.matched.toolCallId
    let mainTurnId = null
    let mainRunEpoch = null
    let createCardId = null
    let createCardVersion = null
    record('POST /api/ai/chat', {
        httpStatus: 200,
        latencyMs: mainChat.latencyMs,
        assertions: ['real create_task confirm pending', 'chat seq strictly increasing']
    })

    await call('GET /api/ai/pending/{runId}', `/api/ai/pending/${mainRun}`, {}, async (response) => {
        ok(response)
        const data = dataArray(response)
        assert(data.some((pending) => pending.toolCallId === createCallId && pending.name === 'create_task'
            && pending.status === 'PENDING'), 'create_task pending missing')
        return `pending=${createCallId}`
    })
    await call('GET /api/ai/runs/{runId}', `/api/ai/runs/${mainRun}`, {}, async (response) => {
        ok(response)
        const data = dataObject(response)
        assert(data.exists === true && data.snapshot?.runId === mainRun, 'run detail missing')
        assert(typeof data.snapshot.turnId === 'string' && data.snapshot.turnId.length > 0,
            'run detail lacks turnId for B1 turn verification')
        assert(data.snapshot.runEpoch !== undefined && data.snapshot.runEpoch !== null,
            'run detail lacks runEpoch for frontend claim verification')
        mainRunEpoch = numericSeq(data.snapshot.runEpoch)
        assert(mainRunEpoch !== null && mainRunEpoch > 0,
            'run detail has invalid runEpoch for frontend claim verification')
        mainTurnId = data.snapshot.turnId
        return `run exists ${mainRun} turn=${mainTurnId} epoch=${mainRunEpoch}`
    })
    await call('GET /api/ai/conversations/{conversationId}/snapshot',
        `/api/ai/conversations/${encodeURIComponent(mainSession)}/snapshot`, {}, async (response) => {
            ok(response)
            const data = dataObject(response)
            assert(data.conversationId === mainSession, 'conversation snapshot id mismatch')
            assert(data.activeRunId === mainRun, 'conversation snapshot activeRunId mismatch')
            assert(data.runStatus === 'RUNNING' || data.runStatus === 'SUSPENDED',
                `active conversation snapshot runStatus was ${data.runStatus ?? 'unknown'}`)
            assert(Array.isArray(data.messages) && Array.isArray(data.pendingCards),
                'conversation snapshot projections missing')
            const card = data.pendingCards.find((item) => item.status === 'PENDING'
                && (item.toolCallId === createCallId || item.cardId === createCallId
                    || item.cardId === `tool:${createCallId}`))
            assert(card && typeof card.cardId === 'string' && card.cardId.length > 0
                && Number.isInteger(card.version) && card.version > 0,
                'conversation snapshot lacks create_task pending card/version')
            createCardId = card.cardId
            createCardVersion = card.version
            return `snapshot active=${data.activeRunId} cards=${data.pendingCards.length} card=${createCardId}#${createCardVersion}`
        })
    await call('GET /api/ai/runs', '/api/ai/runs', {}, async (response) => {
        ok(response)
        const data = dataObject(response)
        assert(Array.isArray(data.items) && data.items.some((run) => run.runId === mainRun), 'run list lacks current run')
        return `runs=${data.items.length}`
    })
    await call('GET /api/ai/history/{sessionId}', `/api/ai/history/${mainSession}?latest=20`, {}, async (response) => {
        ok(response)
        const data = dataObject(response)
        assert(Array.isArray(data.messages) && data.messages.length > 0, 'history is empty after chat')
        return `history messages=${data.messages.length}`
    })
    await call('GET /api/ai/context/{sessionId}', `/api/ai/context/${mainSession}`, {}, async (response) => {
        ok(response)
        const data = dataObject(response)
        assert(data.sessionId === mainSession, 'context sessionId mismatch')
        return `context turnNo=${data.turnNo ?? 'unknown'}`
    })

    await call('GET /api/ai/conversations/{conversationId}/events',
        `/api/ai/conversations/${encodeURIComponent(mainSession)}/events?cursor=0&limit=500`, {}, async (response) => {
            ok(response)
            const data = dataObject(response)
            assert(data.status === 'OK', `conversation events status was ${data.status ?? 'unknown'}`)
            assert(Array.isArray(data.events) && data.events.length > 0, 'conversation events replay is empty')
            assert(Number.isSafeInteger(data.highSeq) && Number.isSafeInteger(data.lowSeq),
                'conversation events replay lacks highSeq/lowSeq')
            assert(response.xHighSeq === String(data.highSeq),
                `conversation events X-High-Seq mismatch: header=${response.xHighSeq} highSeq=${data.highSeq}`)
            let previousEventSeq = -1
            for (const event of data.events) {
                assertConversationDelta(event, mainSession, previousEventSeq)
                previousEventSeq = event.eventSeq
            }
            const confirmEvent = data.events.find((event) => event.kind === 'confirm_request'
                && frameField(event, 'name') === 'create_task')
            assert(confirmEvent, 'conversation events replay lacks create_task confirm_request')
            return `conversation events=${data.events.length} highSeq=${data.highSeq} lowSeq=${data.lowSeq}`
        })
    const replay = await callConversationSse(mainSession, 0,
        (frame) => frameKind(frame) === 'confirm_request' && frameField(frame, 'name') === 'create_task',
        true, coreCleanupErrors, 'replay-confirm', false, true, mainRun)

    let approvedNewRunId = null
    const confirmed = await modelCall(async () => {
        await call('POST /api/ai/confirm', '/api/ai/confirm', {
            method: 'POST',
            json: true,
            body: JSON.stringify({
                conversationId: mainSession,
                runId: initialRunId,
                cardId: createCardId,
                decision: 'APPROVE',
                expectedVersion: createCardVersion,
                reason: 'core coverage approval'
            })
        }, async (response) => {
            assert(response.status === 202, `first confirm expected 202, got ${response.status}`)
            const data = dataObject(response)
            assert(data.outcome === 'APPROVED', `first create_task approval outcome was ${data.outcome ?? 'unknown'}`)
            assert(data.conversationId === mainSession && data.runId === initialRunId,
                'first confirm response ownership mismatch')
            assert(data.cardId === createCardId, 'first confirm response cardId mismatch')
            assert(data.cardStatus === 'APPROVED', `first confirm cardStatus was ${data.cardStatus ?? 'unknown'}`)
            assert(typeof data.newRunId === 'string' && data.newRunId.length > 0,
                'first confirm APPROVE response lacks newRunId')
            approvedNewRunId = data.newRunId
            return `real create_task ${data.outcome} newRun=${data.newRunId}`
        })
        await call('POST /api/ai/confirm', '/api/ai/confirm', {
            method: 'POST',
            json: true,
            body: JSON.stringify({
                conversationId: mainSession,
                runId: initialRunId,
                cardId: createCardId,
                decision: 'APPROVE',
                expectedVersion: createCardVersion,
                reason: 'core coverage duplicate approval'
            })
        }, async (response) => {
            assert(response.status === 200, `duplicate confirm expected 200, got ${response.status}`)
            const data = dataObject(response)
            assert(data.outcome === 'ALREADY_SETTLED',
                `duplicate create_task approval outcome was ${data.outcome ?? 'unknown'}`)
            assert(data.conversationId === mainSession && data.runId === initialRunId,
                'duplicate confirm response ownership mismatch')
            assert(data.cardId === createCardId, 'duplicate confirm response cardId mismatch')
            assert(data.cardStatus === 'APPROVED', `duplicate confirm cardStatus was ${data.cardStatus ?? 'unknown'}`)
            return `duplicate create_task ${data.outcome} newRun=${data.newRunId ?? 'none'}`
        })
        mainRun = approvedNewRunId
        activeRuns.delete(initialRunId)
        const approvedRunDetail = await request(`/api/ai/runs/${encodeURIComponent(mainRun)}`)
        ok(approvedRunDetail)
        const approvedRunData = dataObject(approvedRunDetail)
        assert(approvedRunData.exists === true && approvedRunData.snapshot?.runId === mainRun,
            'approved continuation run detail is missing')
        assert(approvedRunData.snapshot.runEpoch !== undefined && approvedRunData.snapshot.runEpoch !== null,
            'approved continuation run lacks runEpoch')
        mainRunEpoch = numericSeq(approvedRunData.snapshot.runEpoch)
        assert(mainRunEpoch !== null && mainRunEpoch > 0,
            'approved continuation run has invalid runEpoch')
        if (typeof approvedRunData.snapshot.turnId === 'string' && approvedRunData.snapshot.turnId.length > 0) {
            mainTurnId = approvedRunData.snapshot.turnId
        }
        return callConversationSse(mainSession, mainChat.lastSeq,
            (frame) => frameKind(frame) === 'frontend_tool_request' && frameField(frame, 'name') === 'navigate_to',
            true, coreCleanupErrors, 'post-confirm-navigate', false, true, mainRun)
    })
    const taskId = taskIdFrom(confirmed.frames)
    assert(taskId !== null, 'create_task result after approval must carry a positive safe-integer number or decimal string')
    createdTasks.add(taskId)
    const navigationCallId = frameField(confirmed.matched, 'toolCallId')
    assert(typeof navigationCallId === 'string' && navigationCallId.length > 0,
        'navigate_to frontend request lacks toolCallId')
    const navigationExecutionToken = frameField(confirmed.matched, 'executionToken')
    const navigationHasIssuedToken = typeof navigationExecutionToken === 'string' && navigationExecutionToken.length > 0
    const navigationClaimToken = navigationHasIssuedToken ? navigationExecutionToken : 'core-coverage-unsigned-claim-probe'
    let navigationClaim = null
    await call('POST /api/ai/frontend-tool-claim', '/api/ai/frontend-tool-claim', {
        method: 'POST',
        json: true,
        body: JSON.stringify({
            runId: mainRun,
            runEpoch: mainRunEpoch,
            toolCallId: navigationCallId,
            executionToken: navigationClaimToken,
            claimantId: 'core-coverage-tab'
        })
    }, async (response) => {
        assert(response.status === 200, `frontend-tool-claim expected 200, got ${response.status}`)
        const data = dataObject(response)
        assert(typeof data.won === 'boolean' && typeof data.outcome === 'string',
            'frontend-tool-claim response shape invalid')
        assert(data.won === (data.outcome === 'WON'), 'frontend-tool-claim outcome/won inconsistent')
        if (navigationHasIssuedToken) {
            assert(data.outcome === 'WON' && data.won === true,
                `frontend-tool-claim with issued token expected WON/won=true, got ${data.outcome}/won=${data.won}`)
        } else {
            assert(data.outcome === 'STALE' && data.won === false,
                `frontend-tool-claim without issued token expected STALE/won=false, got ${data.outcome}/won=${data.won}`)
        }
        assert(data.runId === mainRun && data.toolCallId === navigationCallId,
            'frontend-tool-claim ownership mismatch')
        navigationClaim = data
        return `frontend claim ${data.outcome} won=${data.won}`
    })
    const navigationResult = `已恢复到任务 #${taskId} 的向导（导出）（页面已就绪，任务 #${taskId} 已绑定，可继续执行本页动作）`
    const navigationResponse = await modelCall(async () => {
        const resultBody = {
            runId: mainRun,
            toolCallId: navigationCallId,
            result: navigationResult,
            source: 'frontend-executor',
            outcome: 'ok',
            context: {
                page: 'export', taskType: 'EXPORT', step: 'SELECT_DEFS', taskId, taskStatus: 'ACTIVE',
                extra: {pageId: 'export', selectedDefs: [], selectionSynced: true, importMode: null}
            }
        }
        if (navigationHasIssuedToken && navigationClaim?.won === true) {
            resultBody.executionToken = navigationExecutionToken
            resultBody.claimantId = 'core-coverage-tab'
        }
        const response = await call('POST /api/ai/frontend-tool-result', '/api/ai/frontend-tool-result', {
            method: 'POST',
            json: true,
            body: JSON.stringify(resultBody)
        }, async (response) => {
            ok(response)
            const data = dataObject(response)
            assert(data.accepted === true && data.status === 'FRONTEND_RESULT', 'navigate_to result not accepted')
            return 'real navigate_to frontend result accepted'
        })
        return callConversationSse(mainSession, confirmed.lastSeq,
            (frame) => frameKind(frame) === 'suspended',
            true, coreCleanupErrors, 'after-frontend-result-suspended', false, true, mainRun)
    })
    cancelEvidence.runId = mainRun
    cancelEvidence.suspendedBatch = {
        matched: navigationResponse.matched,
        frames: navigationResponse.frames,
        lastSeq: navigationResponse.lastSeq,
        drainedToEof: navigationResponse.drainedToEof
    }

    await call('POST /api/ai/cancel/{runId}', `/api/ai/cancel/${mainRun}`, {method: 'POST'}, async (response) => {
        ok(response)
        const data = dataObject(response)
        Object.assign(cancelEvidence, {
            httpStatus: response.status,
            statusBeforeCancel: data.statusBeforeCancel ?? null,
            parkedResume: data.parkedResume ?? null,
            cancelFinalize: data.cancelFinalize ?? null,
            redisFlagWritten: data.redisFlagWritten ?? null,
            alreadyCancelled: data.alreadyCancelled ?? null,
            degraded: data.degraded ?? null
        })
        assert(data.cancelled === true, 'run cancellation not accepted')
        assert(data.alreadyCancelled === false, 'first cancellation unexpectedly reported alreadyCancelled=true')
        await waitForCancelStatus(mainRun, cancelEvidence)
        const terminal = await callConversationSse(mainSession, navigationResponse.lastSeq, (frame) => {
            if (!isTerminalFrame(frame)) return false
            assertHealthyTerminal(frame, {runId: mainRun, cancelled: true})
            return true
        }, true, coreCleanupErrors, 'after-cancel-terminal', false, false, mainRun)
        cancelEvidence.terminalFrame = terminal.matched
        cancelEvidence.terminalFrames = terminal.frames
        activeRuns.delete(mainRun)
        return `cancelled ${mainRun}; runStatus=${cancelEvidence.runStatus}; terminal=${frameField(terminal.matched, 'outcome') ?? frameKind(terminal.matched)}`
    })
    await call('GET /api/ai/cancel/{runId}', `/api/ai/cancel/${mainRun}`, {}, async (response) => {
        ok(response)
        const data = dataObject(response)
        cancelEvidence.cancelFlag = {
            redisFlag: data.redisFlag ?? null,
            localFlag: data.localFlag ?? null,
            cancelState: data.cancelState ?? null,
            degraded: data.degraded ?? null
        }
        assert(data.redisFlag === true || data.localFlag === true, 'cancel flag missing')
        return `cancel status ${mainRun}`
    })
    await call('POST /api/ai/feedback', '/api/ai/feedback', {
        method: 'POST',
        json: true,
        body: JSON.stringify({messageId: feedbackMessageId, sessionId: mainSession, rating: 1, reason: 'core coverage'})
    }, async (response) => {
        ok(response)
        assert(dataObject(response).saved === true, 'feedback was not saved')
        feedbackCreated = true
        return `feedback saved ${feedbackMessageId}`
    })
    await call('GET /api/ai/conversations/{conversationId}/feedback',
        `/api/ai/conversations/${encodeURIComponent(mainSession)}/feedback`, {}, async (response) => {
            ok(response)
            const data = dataObject(response)
            assert(data[feedbackMessageId] === 1, 'conversation feedback map lacks created rating=1 entry')
            return `feedback listed ${feedbackMessageId}`
        })
    const lifecycle = await call('POST /api/ai/session', '/api/ai/session', {
        method: 'POST',
        json: true
    }, async (response) => {
        ok(response)
        const data = dataObject(response)
        assert(normalizeTaskId(data.sessionId) !== null, 'sessionId missing')
        return `session created ${data.sessionId}`
    })
    const lifecycleSession = normalizeTaskId(dataObject(lifecycle).sessionId)
    createdSessions.add(lifecycleSession)
    await call('GET /api/ai/session/{sessionId}/status',
        `/api/ai/session/${lifecycleSession}/status`, {}, async (response) => {
            ok(response)
            const data = dataObject(response)
            assert(data.state === 'ALIVE', `created session status was ${data.state ?? 'unknown'}`)
            return `session alive ${lifecycleSession}`
        })
    await call('DELETE /api/ai/session/{sessionId}', `/api/ai/session/${lifecycleSession}`, {method: 'DELETE'}, async (response) => {
        ok(response)
        const data = dataObject(response)
        assert(data.complete === true, `session purge incomplete: HTTP ${response.status}`)
        return `session purge complete ${lifecycleSession}`
    })
    createdSessions.delete(lifecycleSession)

    await runIndependentModelScenarios()

    redisExpectation = {
        sessionId: mainSession,
        conversationId: mainSession,
        runId: mainRun,
        initialRunId,
        turnId: mainTurnId,
        runEpoch: mainRunEpoch,
        userMessage: mainUserMessage,
        createCallId,
        navigationCallId,
        navigationResult,
        taskId,
        feedbackMessageId,
        terminalFrame: cancelEvidence.terminalFrame,
        assistantText: visibleTextFromFrames([
            ...mainChat.frames,
            ...confirmed.frames,
            ...navigationResponse.frames,
            ...cancelEvidence.terminalFrames
        ])
    }
    await runApiLoadStage({sessionId: mainSession, runId: mainRun, historyExpectation: redisExpectation})
    await runRedisPreCleanup(redisExpectation)
}

let fatalError = null
try {
    await main()
} catch (error) {
    console.error('Core coverage failed:', error)
    fatalError = errorDetail(error)
} finally {
    if (loadBaselines.captured) {
        for (const taskId of createdTasks) {
            if (!loadBaselines.tasks.has(taskId)) loadCreatedTasks.add(taskId)
        }
        for (const runId of activeRuns) {
            if (!loadBaselines.runs.has(runId)) loadActiveRuns.add(runId)
        }
    }
    if (feedbackCreated) {
        await cleanupOne('feedback-rating-zero', feedbackMessageId, async () => {
            const response = await request('/api/ai/feedback', {
                method: 'POST', json: true,
                body: JSON.stringify({messageId: feedbackMessageId, sessionId: mainSession, rating: 0})
            })
            assert(response.status >= 200 && response.status < 300, `feedback cleanup ${response.status}`)
            assert(dataObject(response).cancelled === true, `feedback cleanup not cancelled: HTTP ${response.status}`)
        })
    }
    for (const messageId of loadFeedbackMessageIds) {
        await cleanupOne('load-feedback-rating-zero', messageId, async () => {
            const response = await request('/api/ai/feedback', {
                method: 'POST', json: true,
                body: JSON.stringify({messageId, sessionId: mainSession, rating: 0})
            })
            assert(response.status >= 200 && response.status < 300, `load feedback cleanup ${response.status}`)
            const data = dataObject(response)
            assert(data.saved === false, `load feedback cleanup unexpectedly saved: HTTP ${response.status}`)
            assert(data.cancelled === true, `load feedback cleanup not cancelled: HTTP ${response.status}`)
        }, apiLoad.cleanupErrors)
    }
    for (const runId of activeRuns) {
        await cleanupOne(`cancel-run:${runId}`, runId, async () => {
            const response = await request(`/api/ai/cancel/${runId}`, {method: 'POST'})
            assert(response.status >= 200 && response.status < 300, `cancel cleanup ${response.status}`)
        }, loadActiveRuns.has(runId) ? apiLoad.cleanupErrors : coreCleanupErrors)
    }
    for (const taskId of createdTasks) {
        await cleanupOne(`delete-task:${taskId}`, taskId, async () => {
            const response = await request(`/api/tasks/${taskId}`, {method: 'DELETE'})
            assert([200, 404].includes(response.status), `task cleanup ${response.status}`)
        }, loadCreatedTasks.has(taskId) ? apiLoad.cleanupErrors : coreCleanupErrors)
    }
    for (const sessionId of createdSessions) {
        await cleanupOne(`delete-session:${sessionId}`, sessionId, async () => {
            const response = await request(`/api/ai/session/${sessionId}`, {method: 'DELETE'})
            assert(response.status >= 200 && response.status < 300, `session cleanup ${response.status}`)
            const data = dataObject(response)
            const deferred = Array.isArray(data.deferred) ? data.deferred : []
            const errors = Array.isArray(data.errors) ? data.errors : []
            assert(data.complete === true && deferred.length === 0 && errors.length === 0,
                `session cleanup incomplete: complete=${data.complete} deferred=${deferred.length} errors=${errors.length}`)
        }, loadCreatedSessions.has(sessionId) ? apiLoad.cleanupErrors : coreCleanupErrors)
    }
    if (redisExpectation !== null) await runRedisPostCleanup(redisExpectation)
    const loadEntries = Object.values(apiLoad.endpoints)
    if (!apiLoad.enabled) {
        apiLoad.complete = null
        apiLoad.status = 'NOT_RUN'
    } else if (!apiLoad.ran) {
        apiLoad.complete = false
        apiLoad.status = 'NOT_RUN'
        apiLoad.notes.push('EVAL_ENABLE_API_LOAD=true but the load stage was not reached; NOT_RUN is not PASS')
    } else {
        const everyPlannedRan = API_LOAD_PLAN.every((plan) => apiLoad.endpoints[plan.key] !== undefined)
        const everyEntryPassed = everyPlannedRan && loadEntries.every((entry) => {
            if (entry.status === 'SKIPPED') {
                return entry.configured === 0 && entry.requested === 0 && entry.completed === 0 && entry.failed === 0
            }
            return entry.status === 'PASS'
                && entry.requested === entry.configured
                && entry.completed === entry.configured
                && entry.failed === 0
        })
        apiLoad.complete = everyEntryPassed && apiLoad.fatalError === null && apiLoad.cleanupErrors.length === 0
            && (!redisClusterEnabled || clusterCommandStats.status === 'PASS')
        apiLoad.status = apiLoad.complete ? 'PASS' : 'FAIL'
    }
    apiLoad.skipped = loadEntries.reduce((total, entry) => total + (entry.skipped ?? 0), 0)
    apiLoad.scriptTimeoutCancelled = loadEntries.reduce((total, entry) => total + entry.scriptTimeoutCancelled, 0)
    apiLoad.cleanup = {
        done: apiLoad.cleanupErrors.length === 0,
        detail: !apiLoad.enabled || !apiLoad.ran
            ? 'no load-created resources'
            : apiLoad.cleanupErrors.length === 0
                ? 'load-created resources cleaned'
                : apiLoad.cleanupErrors.join('; ')
    }
    const missing = Object.values(coverage).filter((entry) => !entry.covered || entry.assertions.length === 0)
    const loadComplete = apiLoad.enabled ? apiLoad.complete === true : true
    const httpComplete = missing.length === 0 && cleanupErrors.length === 0 && fatalError === null
        && modelFailure === null && loadComplete
    const complete = httpComplete && redisEvidence.status === 'PASS'
    const verificationVerdict = complete
        ? 'PASS'
        : !httpComplete || redisEvidence.status === 'FAIL' ? 'FAIL' : 'NOT_RUN'
    const notRun = [
        ...missing.map((entry) => `${entry.method} ${entry.path}`),
        ...(redisEvidence.status === 'NOT_RUN' ? ['READ_ONLY Redis pre/post verification'] : [])
    ]
    for (const entry of Object.values(coverage)) {
        entry.cleanup = {
            done: coreCleanupErrors.length === 0,
            detail: coreCleanupErrors.length === 0 ? 'core-created resources cleaned' : coreCleanupErrors.join('; ')
        }
    }
    const report = {
        generatedAt: new Date().toISOString(),
        baseUrl: base.toString(),
        tenantId,
        userId,
        configured: modelConcurrencyConfigured,
        modelConcurrencyConfigured,
        independentModelWorkers: 6,
        maxObservedInFlight,
        plainTextRetryCount,
        modelCircuitBreaker: {
            failed: modelFailure !== null,
            phase: modelFailure?.phase ?? null,
            error: modelFailure === null ? null : errorDetail(modelFailure.error),
            modelInFlight,
            slotsNotSafelyReleased: modelInFlight
        },
        verificationVerdict,
        statusScope: 'PUBLIC_API_SSE_REDIS_ONLY; business database and broader B-suite/Cluster/multi-instance verdicts remain separate',
        coverage: {
            complete,
            httpComplete,
            expected: Object.keys(coverage).length,
            covered: Object.values(coverage).filter((entry) => entry.covered).length,
            notRun
        },
        endpoints: coverage,
        load: apiLoad,
        cleanup: cleanupLog,
        cleanupErrors,
        coreCleanupErrors,
        fatalError,
        cancelEvidence,
        redisVerification: {
            ...redisEvidence,
            owner: 'core-coverage 本轮定向只读；B 套件（scripts/perf/redis）继续负责其独立验收范围',
            scope: [
                'B1 ai:v1:{c:<cid>} 同槽 meta/turns/turn/summary/feedback/pending/artifactRefs/guard/throttle',
                'B6 events/snapshot/eventTrim/ack/terminalAttempt/terminalReceipt 与 terminal delta',
                'B7 summary activeId/v:<summaryId>、compaction-lease/fence 与各族有界 TTL',
                'run snapshot/runstate/pending/claim/ledger/idem/fence/cancel',
                'HTTP history 与 B1 turn 事实/可见 SSE deltas 对照',
                'post-cleanup 残留、PURGED guard 与 due 索引回收'
            ],
            notCovered: ['跨身份不误删', '真实 Redis Cluster', '多实例随机路由', 'B 套件全量场景']
        },
        businessDatabaseVerification: {
            status: 'NOT_RUN',
            directlyVerifiedByCoreCoverage: false,
            reason: '本脚本没有可行的仓外业务数据库只读连接契约；公开任务/反馈 API 证据不冒充数据库直验。',
            aiDataBoundary: '未新增数据库访问；AI 会话及运行数据未读取或写入任何数据库表，既有反馈仅走允许的用户反馈 API。'
        },
        deleteEvidenceDependencies: [
            'scripts/perf/redis/perf_redis/scenarios.py:226-233 (repeat_delete and concurrent_delete)',
            'scripts/perf/redis/perf_redis/verify.py:248-337 (owned keys, guard/pending and gen/ver final state)',
            'scripts/verification/ai-current-protocol-api.mjs:67-87 (repeat delete and empty history)'
        ]
    }
    await mkdir(outDir, {recursive: true})
    await writeFile(path.join(outDir, 'coverage-results.json'), JSON.stringify(report, null, 2) + '\n')
    console.log(JSON.stringify({
        complete,
        verificationVerdict,
        expected: report.coverage.expected,
        covered: report.coverage.covered,
        notRun: report.coverage.notRun,
        modelConcurrencyConfigured,
        maxObservedInFlight,
        redis: {
            status: redisEvidence.status,
            directlyVerifiedByCoreCoverage: redisEvidence.directlyVerifiedByCoreCoverage,
            preCleanup: redisEvidence.preCleanup.status,
            postCleanup: redisEvidence.postCleanup.status
        },
        load: {
            enabled: apiLoad.enabled,
            status: apiLoad.status,
            complete: apiLoad.complete,
            maxObservedApiInFlight: apiLoad.maxObservedApiInFlight
        },
        fatalError,
        output: path.join(outDir, 'coverage-results.json')
    }, null, 2))
    if (!complete) process.exitCode = 1
}
