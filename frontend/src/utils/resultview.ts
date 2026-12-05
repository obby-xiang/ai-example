/**
 * resultView 的前端契约工具（设计稿 §3 / §4 / §7.2）。
 *
 * 四组能力，全部是**纯函数**（可快照对账、可在测试里直接钉）：
 * 1. {@link buildPublishConflictView}：发布冲突 → `kind=table` 视图（确定性构造，首个迁移对象）；
 * 2. {@link normalizeResultView}：入站视图的白名单归一化 + 规模收敛 + **未知一律降级**；
 * 3. {@link resolveViewRows} / {@link resolveJsonPointer}：`data.ref`（RFC6901）与 `data.inline` 求值；
 * 4. {@link sanitizeResultViewText}：出端消毒（HTML 标签 / 事件处理器 / `javascript:`）。
 *
 * 另加一条派生判据 {@link isRenderableView}：卡面「视图接管 / 回落旧卡」的唯一分界（迁移步④）。
 *
 * 与后端 `com.example.configmgr.ai.resultview.ResultViews` 同值同口径（上限、消毒占位符、目录标识），
 * 两侧各有一组用例钉住同一份契约 —— 跨端漂移在任一侧都会红。
 */
import type {
    ResultView,
    ResultViewColumn,
    ResultViewColumnType,
    ResultViewKind,
    ResultViewStatus
} from '@/types/resultview'
import {logCaughtError} from '@/utils/log-caught-error'


/** 契约版本（major-only：major 不同即不兼容，走 fallback）。 */
export const RESULTVIEW_VERSION = '1.0'

/** 宿主组件目录标识（v1 只有一个目录）。 */
export const RESULTVIEW_CATALOG_ID = 'configmgr/resultview/v1'

/** 规模上限（与后端 `ResultViews` 同值）：行 / 列 / UTF-8 字节。 */
export const RESULTVIEW_LIMITS = {maxRows: 200, maxColumns: 50, maxBytes: 256 * 1024} as const

/** 消毒占位符（与后端 `ResultViews.REDACTED` 同值）。 */
export const RESULTVIEW_REDACTED = '[redacted]'

/** 连 `fallback` 都没有时的通用兜底文案 key。 */
export const RESULTVIEW_GENERIC_FALLBACK = 'i18n:resultview.fallback.generic'

/**
 * `status=empty` 的中性空态文案 key（与后端 `ResultViews.DEFAULT_EMPTY_TEXT` 同值）。
 *
 * 空 ≠ 失败：`empty.text` 若与 `fallback.text` 相同（后端旧造口把失败出口文案复用到空态），
 * 归一化换成这一句 —— 否则零行的表会读成"无法以表格展示"。
 */
export const RESULTVIEW_EMPTY_TEXT = 'i18n:resultview.empty.generic'

/** 发布冲突视图只展示前 5 条（与旧摘要 `slice(0, 5)` 及模型侧口径一致）。 */
export const PUBLISH_CONFLICT_SHOWN_ROWS = 5

/** v1 已实现的 kind（未知一律走 fallback；`text` 只用于降级错误视图）。 */
const IMPLEMENTED_KINDS: readonly ResultViewKind[] = ['table', 'text']

const COLUMN_TYPES: readonly ResultViewColumnType[] = [
    'string', 'number', 'integer', 'boolean', 'date', 'datetime', 'enum', 'link', 'badge'
]

const STATUSES: readonly ResultViewStatus[] = ['ok', 'empty', 'partial', 'error']

/**
 * 禁形：HTML 可执行/可外联标签、`javascript:` 伪协议、事件处理器属性。
 *
 * 与后端 `ResultViews.FORBIDDEN_MARKUP` 同形 —— 刻意**不**拦裸尖括号（`值 <ABC> 不合法`
 * 是正常业务文本，拦了会把正常结果误判成攻击）。
 */
const FORBIDDEN_MARKUP = /<\s*\/?\s*(script|iframe|object|embed|svg|style|link|meta|base)\b[^>]*>?|javascript\s*:|\bon[a-z]+\s*=/gi
const FORBIDDEN_MARKUP_TEST = /<\s*\/?\s*(script|iframe|object|embed|svg|style|link|meta|base)\b[^>]*>?|javascript\s*:|\bon[a-z]+\s*=/i

export interface NormalizedResultView {
    /** null = 不可渲（调用方渲 `fallbackText`）。 */
    view: ResultView | null
    /** 降级文案（视图自带 `fallback.text` 优先，缺省用通用兜底 key）。 */
    fallbackText: string
}

/** 发布冲突明细的一行（来源 = 后端 `ValidationIssue` 的结构化字段）。 */
export interface PublishConflictIssue {
    defCode: string
    rowKey?: string | null
    message: string
}

// ── 消毒 ──────────────────────────────────────────────────────────────────

/** 是否含禁形（HTML 可执行标签 / 事件处理器 / 伪协议）。 */
export function containsForbiddenMarkup(text: string | null | undefined): boolean {
    return typeof text === 'string' && FORBIDDEN_MARKUP_TEST.test(text)
}

/** 自由文本消毒：命中的片段替换为 {@link RESULTVIEW_REDACTED}。 */
export function sanitizeResultViewText(text: string | null | undefined): string {
    if (typeof text !== 'string' || text.length === 0) {
        return typeof text === 'string' ? text : ''
    }
    return text.replace(FORBIDDEN_MARKUP, RESULTVIEW_REDACTED)
}

/** i18n 解析：`i18n:` 前缀走 `t()`，其余按原文（业务字段码 / 用户数据不翻译）。 */
export function resolveViewText(translate: (key: string) => string, text: string | null | undefined): string {
    if (typeof text !== 'string' || text.length === 0) {
        return ''
    }
    if (!text.startsWith('i18n:')) {
        return text
    }
    const key = text.slice('i18n:'.length)
    const translated = translate(key)
    return translated === key ? '' : translated
}

// ── 数据引用 ──────────────────────────────────────────────────────────────

/** RFC6901 指针求值（`/` = 整份；`~1` → `/`，`~0` → `~`；越界 / 形状不符返回 undefined）。 */
export function resolveJsonPointer(document: unknown, ref: string): unknown {
    if (typeof ref !== 'string' || ref.length === 0 || ref === '/') {
        return document
    }
    if (!ref.startsWith('/')) {
        return undefined
    }
    let cursor: unknown = document
    for (const rawToken of ref.slice(1).split('/')) {
        const token = rawToken.replace(/~1/g, '/').replace(/~0/g, '~')
        if (Array.isArray(cursor)) {
            const index = Number(token)
            if (!Number.isInteger(index) || index < 0 || index >= cursor.length) {
                return undefined
            }
            cursor = cursor[index]
            continue
        }
        if (cursor === null || typeof cursor !== 'object' || !(token in (cursor as object))) {
            return undefined
        }
        cursor = (cursor as Record<string, unknown>)[token]
    }
    return cursor
}

export const EMPTY_RESULT_ROWS: readonly Record<string, unknown>[] = Object.freeze([])

/** 把"行容器"（数组 / `{rows|issues|items}`）规范成行数组。 */
function rowsOf(document: unknown): readonly Record<string, unknown>[] {
    let source: unknown[] | null = null
    if (Array.isArray(document)) {
        source = document
    } else if (document !== null && typeof document === 'object') {
        for (const key of ['rows', 'issues', 'items'] as const) {
            const candidate = (document as Record<string, unknown>)[key]
            if (Array.isArray(candidate)) {
                source = candidate
                break
            }
        }
    }
    if (source === null) {
        return EMPTY_RESULT_ROWS
    }
    const rows = source.filter((row): row is Record<string, unknown> => row !== null && typeof row === 'object')
    return rows.length === 0 ? EMPTY_RESULT_ROWS : rows
}

/**
 * 视图的行数组。
 *
 * @param documentText `result` 原文（`data.ref` 的求值域；非 JSON 或指针不中 ⇒ null）
 * @returns null = 解不出（渲染走 fallback）；`[]` = 解得出但零行（渲染空态）
 */
export function resolveViewRows(
    view: ResultView,
    documentText?: string | null
): readonly Record<string, unknown>[] | null {
    const data = view.data
    if (!data) {
        return EMPTY_RESULT_ROWS
    }
    if (data.inline !== undefined && data.inline !== null) {
        return rowsOf(data.inline)
    }
    if (typeof data.ref === 'string') {
        if (typeof documentText !== 'string' || documentText.trim().length === 0) {
            return null
        }
        let document: unknown
        try {
            document = JSON.parse(documentText)
        } catch (error) {
            logCaughtError(error, 'utils/resultview.ts:185')
            return null
        }
        const target = resolveJsonPointer(document, data.ref)
        return target === undefined ? null : rowsOf(target)
    }
    return EMPTY_RESULT_ROWS
}

// ── 归一化（白名单 + 规模收敛 + 降级） ────────────────────────────────────

function fallbackTextOf(raw: unknown): string {
    if (raw !== null && typeof raw === 'object') {
        const fallback = (raw as Record<string, unknown>).fallback
        if (fallback !== null && typeof fallback === 'object') {
            const text = (fallback as Record<string, unknown>).text
            if (typeof text === 'string' && text.trim().length > 0) {
                return text
            }
        }
    }
    return RESULTVIEW_GENERIC_FALLBACK
}

function majorOf(version: unknown): string | null {
    if (typeof version !== 'string') {
        return null
    }
    const [major] = version.split('.')
    return major && /^\d+$/.test(major) ? major : null
}

/** 视图序列化后的 UTF-8 字节数（契约的第三把尺，与帧预算无关 —— 帧侧另算）。 */
function viewBytes(view: ResultView): number {
    try {
        return new TextEncoder().encode(JSON.stringify(view)).length
    } catch (error) {
        logCaughtError(error, 'utils/resultview.ts:221')
        return 0
    }
}

function isColumn(raw: unknown): raw is ResultViewColumn {
    if (raw === null || typeof raw !== 'object') {
        return false
    }
    const column = raw as Record<string, unknown>
    return typeof column.key === 'string'
        && column.key.length > 0
        && typeof column.type === 'string'
        && (COLUMN_TYPES as readonly string[]).includes(column.type)
}

/**
 * 空态文案归一化（§3.2：`empty` 是「空态文案与出口提示」，不是 `fallback`）。
 *
 * `status=empty` 时 `empty.text` 必填；且**不得**与 `fallback.text` 相同 —— 重合成了一句
 * "无法以表格展示"的失败话术，会把"零行"读成"渲不出"（后端旧造口就复用过 fallback）。
 * 工具自己的空态 key（如 `i18n:resultview.listTasks.empty`）原样保留。
 */
function repairEmptyText(view: ResultView): ResultView {
    if (view.status !== 'empty') {
        return view
    }
    const current = view.empty?.text
    const usable = typeof current === 'string' && current.trim().length > 0 && current !== view.fallback?.text
    return usable ? view : {...view, empty: {...(view.empty ?? {}), text: RESULTVIEW_EMPTY_TEXT}}
}

/**
 * 入站视图归一化：**只认白名单，未知一律降级**（§4-规则 1）。
 *
 * 归一的动作有三类（都不改语义，只收敛形状）：
 * - 版本 / kind / 列类型 / status / fallback 任一项不合法 ⇒ `view: null` + 降级文案；
 * - 列数 > 50 ⇒ 截到 50；行数 > 200 ⇒ 截到 200，并置 `status: partial` + `meta.truncated`；
 * - `kind` 只认 `table` / `text`；`text` 仅允许 `status=error`（降级错误视图），
 *   非 ERROR 的 text 与未知 kind 一样走 fallback。
 *
 * @param documentText `result` 原文（供 `data.ref` 求值；缺省 = 只有 inline 能解）
 */
function resultViewCandidate(raw: unknown): Record<string, unknown> | null {
    if (raw === null || typeof raw !== 'object') {
        return null
    }
    const candidate = raw as Record<string, unknown>
    if (majorOf(candidate.version) !== '1' || typeof candidate.kind !== 'string'
        || !(IMPLEMENTED_KINDS as readonly string[]).includes(candidate.kind)) {
        return null
    }
    if (typeof candidate.status !== 'string' || !(STATUSES as readonly string[]).includes(candidate.status)) {
        return null
    }
    // 规格：TEXT 只允许 ERROR（正常 text 造口已删除）；table 的任意合法 status 保持原语义。
    if (candidate.kind === 'text' && candidate.status !== 'error') {
        return null
    }
    const fallback = candidate.fallback
    return fallback !== null && typeof fallback === 'object'
    && typeof (fallback as Record<string, unknown>).text === 'string'
    && ((fallback as Record<string, unknown>).text as string).trim().length > 0
        ? candidate
        : null
}

function normalizeTableView(
    view: ResultView,
    rows: readonly Record<string, unknown>[],
    candidate: Record<string, unknown>,
    columns: ResultViewColumn[] | undefined
): ResultView {
    let status = view.status
    let meta = view.meta
    const clippedColumns = (columns?.length ?? 0) < ((candidate.columns as unknown[]).length)
    let trimmed: ResultView = view
    if (rows.length > RESULTVIEW_LIMITS.maxRows) {
        const totalRows = rows.length
        const kept = rows.slice(0, RESULTVIEW_LIMITS.maxRows)
        status = 'partial'
        meta = {
            ...(meta ?? {}),
            truncated: {
                shownRows: RESULTVIEW_LIMITS.maxRows,
                totalRows: (meta?.truncated?.totalRows ?? 0) > totalRows ? (meta?.truncated?.totalRows as number) : totalRows
            }
        }
        trimmed = {
            ...view,
            status,
            meta,
            data: view.data?.inline !== undefined
                ? {...view.data, inline: {rows: kept}}
                : {inline: {rows: kept}}
        }
    }
    if (clippedColumns && status === 'ok') {
        status = 'partial'
    }
    return trimmed === view ? {...view, status, meta} : {...trimmed, status}
}

export function normalizeResultView(raw: unknown, documentText?: string | null): NormalizedResultView {
    const fallbackText = fallbackTextOf(raw)
    const candidate = resultViewCandidate(raw)
    if (candidate === null) {
        return {view: null, fallbackText}
    }
    const kind = candidate.kind as ResultViewKind
    let columns: ResultViewColumn[] | undefined
    if (kind === 'table') {
        const rawColumns = candidate.columns
        if (!Array.isArray(rawColumns) || rawColumns.length === 0 || !rawColumns.every(isColumn)) {
            return {view: null, fallbackText}
        }
        columns = rawColumns.slice(0, RESULTVIEW_LIMITS.maxColumns)
    }
    const view = repairEmptyText({...(candidate as unknown as ResultView), columns})
    if (kind !== 'table') {
        return viewBytes(view) > RESULTVIEW_LIMITS.maxBytes ? {view: null, fallbackText} : {view, fallbackText}
    }
    const rows = resolveViewRows(view, documentText)
    if (rows === null) {
        return {view: null, fallbackText}
    }
    const finalView = normalizeTableView(view, rows, candidate, columns)
    return viewBytes(finalView) > RESULTVIEW_LIMITS.maxBytes ? {view: null, fallbackText} : {
        view: finalView,
        fallbackText
    }
}

/**
 * 视图能否交给通用渲染器（S6 批2 **迁移步④** 的旧卡让位判据，设计稿 §7.1-④）。
 *
 * `false` ⇒ 调用方回落**旧渲染**（工具卡原文盒 / 旧反解表），不是白屏、不抛错：
 * - {@link normalizeResultView} 判为不可渲（未知 kind / major 不兼容 / 列类型不认识 / `data` 解不出 / 缺 fallback）；
 * - 或 `status:"error"`（视图构造失败但工具本身可能成功）—— 此时工具原文比一句错误码更可信。
 *
 * 判据收敛在这一个纯函数里：渲染器与旧路径各判一次，迟早出现"渲了视图又渲原文"的双份。
 */
export function isRenderableView(raw: unknown, documentText?: string | null): boolean {
    const view = normalizeResultView(raw, documentText).view
    return view !== null && view.status !== 'error'
}

// ── 发布冲突视图（首个迁移对象，§5.3） ────────────────────────────────────

function labelOrNull(label: string): string | null {
    return containsForbiddenMarkup(label) ? null : label
}

/**
 * 发布冲突明细 → `kind=table` 视图。列 = 配置 / 行键 / 原因，行 = 结构化 issues（前 5 条）。
 *
 * 为什么在前端构造：发布是**异步作业**，冲突在作业终态后由前端拉 `/issues` 才发现
 * （后端 `start_publish` 只回「作业已启动」）。这条路径上没有 `tool_result` 帧可挂视图，
 * 所以视图在**检出点**按同一份契约确定性构造，并经 `ToolPart.resultView` 随段持久化。
 * 后端契约模型仍是口径权威（上限 / 消毒 / 降级判据两侧同值）。
 */
function publishConflictRows(issues: readonly PublishConflictIssue[]): Array<Record<string, unknown>> {
    return issues.slice(0, PUBLISH_CONFLICT_SHOWN_ROWS).map((issue) => ({
        defCode: sanitizeResultViewText(issue.defCode),
        rowKey: sanitizeResultViewText(issue.rowKey ?? '-') || '-',
        message: sanitizeResultViewText(issue.message)
    }))
}

function publishConflictColumns(): ResultViewColumn[] {
    return [
        {
            key: 'defCode',
            type: 'string',
            label: labelOrNull('i18n:resultview.publishConflict.col.defCode') ?? undefined,
            width: 4
        },
        {
            key: 'rowKey',
            type: 'string',
            label: labelOrNull('i18n:resultview.publishConflict.col.rowKey') ?? undefined,
            width: 3
        },
        {
            key: 'message',
            type: 'string',
            label: labelOrNull('i18n:resultview.publishConflict.col.message') ?? undefined,
            width: 5
        }
    ]
}

export function buildPublishConflictView(input: {
    id: string
    issues: PublishConflictIssue[]
    total: number
}): ResultView {
    const shown = publishConflictRows(input.issues)
    const totalRows = Math.max(input.total, input.issues.length)
    const truncated = totalRows > shown.length ? {shownRows: shown.length, totalRows} : undefined
    return {
        version: RESULTVIEW_VERSION,
        id: input.id,
        revision: 1,
        kind: 'table',
        title: labelOrNull('i18n:resultview.publishConflict.title') ?? undefined,
        status: truncated ? 'partial' : 'ok',
        data: {inline: {rows: shown}},
        columns: publishConflictColumns(),
        a11y: {label: 'i18n:resultview.publishConflict.label', role: 'table'},
        fallback: {text: 'i18n:resultview.publishConflict.fallback', format: 'plain'},
        meta: {
            catalogId: RESULTVIEW_CATALOG_ID,
            source: 'validation_issue',
            ...(truncated ? {truncated} : {})
        }
    }
}
