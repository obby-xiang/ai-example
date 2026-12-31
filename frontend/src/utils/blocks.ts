/**
 * 消息段的**块分派**纯函数 —— `groupParts`。
 *
 * 口径：
 * - 每个 reasoning / tool 段独立成一个 Block（恒 1 段，不相邻合并成组）；
 * - 相邻 `text` 段合并为同一份 Markdown 源（跨段围栏完整解析）；空正文段不渲染、不成块；
 * - `blockId` 取成员业务稳定 id（toolCallId / `reasoning-${seg}`），禁数组下标，
 *   并加消息命名空间前缀 `${messageId}:`（seg 逐消息自 0 起，跨消息会撞 id 致 expandedBlocks 串味）。
 *
 * 本文件**不依赖 store**（纯函数层，循 utils/parts.ts 分层自述）；展开态三态判定在
 * {@link isBlockExpanded}，用户触碰记录存 store 的 `expandedBlocks`（会话内内存态）。
 */
import {isEmpty, isFinite, isNil, isObjectLike, last, toUpper, trim} from 'lodash'
import {GENERATIVE_FORM_TOOL, type ImportPrepareSubmission, type MessagePart, type ReasoningPart, type ReviewAssignmentResult, type ToolPart, type ToolRunStatus} from '@/types/ai'
import type {SseExportFilterPending, SseImportPreparePending, ToolPreflight, ToolPreflightReviewOption, ToolPreflightReviewTarget, ToolPreflightSummary} from '@/types/sse'
import {parseImportPrepareSubmission} from '@/utils/import-prepare-submission'
import {DEFINITION_DISPLAY_SNAPSHOT_KEY, parseFormSchema, type FormSpec} from '@/types/form-schema'
import {conditionSummaryText, conditionSummaryView, isConditionEmpty, type ConditionOperator, type ConditionSummaryView, type FieldQueryCondition} from '@/types/condition'
import {translate} from '@/composables/useCopy'
import {cardFieldLabel, localizedCardFieldValue, canShowCardField} from '@/utils/card-content'
import {logCaughtError} from '@/utils/log-caught-error'
import {toTaskIdText} from '@/utils/task-id'


export type ActivityPart = ToolPart | ReasoningPart

/** 跨任务未执行结算的结构化用户文案码（历史/实时统一的 mismatch 标记）。 */
export const TASK_CONTEXT_MISMATCH = 'TASK_CONTEXT_MISMATCH'

/** 段是否携带结构化 mismatch 标记。 */
export function isContextMismatchPart(part: Pick<ToolPart, 'userTextCode'> | null | undefined): boolean {
    return part?.userTextCode === TASK_CONTEXT_MISMATCH
}

/**
 * 渲染块：text = 单段正文；activity = 单段 reasoning/tool 卡。
 * 已决交互卡在原工具段上只读渲染，不派生回执块；历史已决卡默认折叠。
 */
export interface Block {
    /** 成员稳定 id（加消息命名空间前缀，F1）：`${messageId}:${toolCallId}` / `${messageId}:reasoning-${seg}`（D5） */
    id: string
    /** 所属消息 id（消息命名空间前缀的原文）——「回合是否仍在进行」判据用（已决终态回合未结束时保持展开）。 */
    messageId: string
    kind: 'text' | 'activity' | 'event'
    /** 恒 1 个元素（每段一卡；B3 事件段也独立成块） */
    parts: MessagePart[]
    /** requiresAction 段 true（强制展开）；其余一律 false */
    defaultExpanded: boolean
}

function stablePartId(part: MessagePart, messageId: string): string {
    const base = part.kind === 'tool'
        ? part.toolCallId
        : part.kind === 'event'
            ? `event-${part.eventId}`
            : `${part.kind}-${part.seg}`
    // seg 逐消息自 0 起（parts.ts nextSeg），跨消息同 seg 会撞 id ⇒ 全量加消息命名空间前缀
    return `${messageId}:${base}`
}

function isActivityPart(part: MessagePart): part is ActivityPart {
    return part.kind === 'tool' || part.kind === 'reasoning'
}

/**
 * defaultExpanded 判定：
 * ① requiresAction === true ⇒ true（强制展开，R4-5 + D-C6，手动收起不生效）；
 * ② 其余（含已决 HITL、reason 非空、pending/running 进行中、纯 reasoning 段）一律 false。
 * 当前轮操作后的显式展开由 AiPanel 的 keepCurrentCardExpanded 记录。
 */
export function isDefaultExpanded(parts: ActivityPart[]): boolean {
    return parts.some((part) => part.kind === 'tool' && part.requiresAction)
}

/**
 * 展开态三态判定（D-C6）：manual = store.expandedBlocks[block.id]。
 * true = 显式展开 / false = 显式收起 / undefined（键缺省）= 未触碰 —— 自动逻辑只作用于未触碰卡。
 * 例外：requiresAction 卡强制展开优先级最高（用户手动收起不生效）。
 */
export function isBlockExpanded(block: Block, manual: boolean | undefined): boolean {
    if (block.parts.some((part) => part.kind === 'tool' && part.requiresAction)) {
        return true
    }
    if (manual !== undefined) {
        return manual
    }
    return block.defaultExpanded
}

/**
 * 段序列 → 渲染块序列（纯函数，不改段）。
 * 每个 activity 段独立成块（恒 1 段）；DEV 下断言 activity 成员 kind ∈ {'reasoning','tool'}。
 * S6 批1：已决 HITL 段的派生 receipt 块删除（只读态由工具段自己的卡承担）。
 */
export function groupParts(parts: MessagePart[], messageId: string): Block[] {
    const blocks: Block[] = []

    for (let index = 0; index < parts.length; index += 1) {
        const part = parts[index]
        if (part.kind === 'text') {
            if (!part.text) {
                // 空正文段不渲染（模板 v-if="part.text"），不成块
                continue
            }
            let text = part.text
            while (parts[index + 1]?.kind === 'text') {
                const next = parts[index + 1]
                if (next.kind === 'text') {
                    text += next.text
                }
                index += 1
            }
            const merged = text === part.text ? part : {...part, text}
            blocks.push({
                id: stablePartId(part, messageId),
                messageId,
                kind: 'text',
                parts: [merged],
                defaultExpanded: true
            })
            continue
        }
        if (part.kind === 'event') {
            // B3：压缩事件独立成块（全宽分隔行，不参与展开/工具查找/复制）
            blocks.push({
                id: stablePartId(part, messageId),
                messageId,
                kind: 'event',
                parts: [part],
                defaultExpanded: false
            })
            continue
        }
        if (!isActivityPart(part)) {
            continue
        }
        // 每段一卡 —— requiresAction 段不再需要"独立成组"特判（天然独立）
        blocks.push({
            id: stablePartId(part, messageId),
            messageId,
            kind: 'activity',
            parts: [part],
            defaultExpanded: isDefaultExpanded([part])
        })
    }
    return blocks
}

/* ============================ S6 批1：卡体行数与只读态判据 ============================
 * 判据一律取「渲染后的内容行数」（v7.10 ajv11 / 场景 19-e 同一句话）：
 *   ≥ 1 行 ⇒ 给 chevron + 卡头可点；0 行 ⇒ 不渲 chevron、卡头 disabled、无 hover、点击 no-op。
 * 两种「空」都算空：`args` 的 `'{}'`（空对象）与 `''` / 全空白；`result` / `reason` 的空白串同理。
 * 全部为纯函数（无 store 依赖），供 AiPanel 模板与测试同源取用。
 * ================================================================================== */

/** 单行字段（参数字段表 / GF 提交摘要）：key = 稳定字段键，label = 人话标签，value = 可读化后的值。 */
export interface FieldRow {
    key: string
    label?: string
    value: string
}

/** 发布冲突明细行（表格卡列：配置 / 行键 / 原因）。 */
export interface ConflictRow {
    defCode: string
    rowKey: string
    message: string
}

/** 空文本判据：undefined / 空串 / 全空白一律为空（`'{}'` 之外的第二类空兜底）。 */
export function isBlankText(text: string | undefined | null): boolean {
    return isNil(text) || isEmpty(trim(text))
}

/** 敏感键名：口令、密钥、令牌及身份证件号在所有人读字段中统一掩码。 */
const SENSITIVE_KEY_RE = /pass(word)?|secret|token|api_?key|id_?card/i

/** 敏感值掩码字形（不做长度泄露 —— 定长 6 个圆点）。 */
export const MASKED_VALUE = '••••••'

/**
 * 值可读化（v7.10 规则 5 / 场景 19-f）：
 * 布尔 → 是 / 否；数组 → 顿号列表（空数组 →（空））；空值 →（空）；
 * 文件路径（绝对路径 + 带扩展名）→ 文件名；对象 →（复杂值）（不把 JSON 泄进卡面）。
 */
export function readableValue(value: unknown): string {
    if (typeof value === 'boolean') {
        return value ? translate('ai.value.yes') : translate('ai.value.no')
    }
    if (Array.isArray(value)) {
        const separator = translate('ai.value.listSeparator')
        return !isEmpty(value) ? value.map((item) => readableValue(item)).join(separator) : translate('ai.value.empty')
    }
    if (isNil(value) || value === '') {
        return translate('ai.value.empty')
    }
    if (typeof value === 'number') {
        return String(value)
    }
    if (typeof value === 'string') {
        return fileBasename(value)
    }
    // 对象 / 其它：只报"有值"，不把 JSON 泄进卡面
    return translate('ai.value.complex')
}

/** 绝对路径（含 Windows 盘符）且带扩展名 ⇒ 取文件名；其余字符串原样（v7.10 19-f「路径 → 文件名」）。 */
function fileBasename(value: string): string {
    if (!/^([A-Za-z]:)?[\\/].*\.[A-Za-z0-9]{1,8}$/.test(value)) {
        return value
    }
    const parts = value.split(/[\\/]/)
    return last(parts) ?? value
}

/**
 * 查询条件对象形态（`fields` / `scopeKeys` 任一为数组）—— 只判形状，不判是否为空。
 * 用于把「条件参数」与普通对象参数分开：后者继续走通用可读化（（复杂值）），不冒充条件。
 */
export function isConditionShape(value: unknown): boolean {
    if (!isObjectLike(value) || Array.isArray(value)) {
        return false
    }
    const condition = value as FieldQueryCondition
    return Array.isArray(condition.fields) || Array.isArray(condition.scopeKeys)
}

/**
 * `conditions` 参数是否带真实筛选：必须是查询条件对象，且至少一项非空。
 * 空对象 / 非条件对象 / 空 filters 一律 false。
 */
export function hasConditionContent(value: unknown): boolean {
    return isConditionShape(value) && !isConditionEmpty(value as FieldQueryCondition)
}

/**
 * `conditions` 参数的可读摘要（与数据浏览页同一份条件契约，不渲 raw JSON）。
 * 无真实筛选 ⇒ null —— 空条件的语义随工具而异（创建任务可省略该字段，
 * 显式设置为空条件时由通用规则显示“全部数据”），调用方不得编造额外提示。
 */
export function conditionArgText(value: unknown): string | null {
    if (!hasConditionContent(value)) {
        return null
    }
    return conditionSummaryText(conditionSummaryView(value as FieldQueryCondition), translate)
}

/** 解析 args JSON：仅接受对象形态；空对象 / 非 JSON / 历史脏数据 ⇒ null（不渲 raw 文本）。 */
function parseArgObject(args: string | null | undefined): Record<string, unknown> | null {
    if (isBlankText(args)) {
        return null
    }
    try {
        const parsed = JSON.parse(args as string) as unknown
        if (!isObjectLike(parsed) || Array.isArray(parsed)) {
            return null
        }
        const keys = Object.keys(parsed as Record<string, unknown>)
        return isEmpty(keys) ? null : (parsed as Record<string, unknown>)
    } catch (error) {
        logCaughtError(error, 'utils/blocks.ts:248')
        return null
    }
}

/* ============================ ToolPart args / 派生值缓存 ============================
 * 渲染面同一帧会数次向同一个段要「参数行 / 表单定义 / 卡体判据 / 提交摘要 / 一行摘要」。
 * 每处都 `JSON.parse(part.args)`（blocks.ts 与 tool-summaries.ts 各一份）会在长会话里重复解析
 * 同一段。这里把**解析结果与派生值**按**段对象**存 WeakMap：
 * - 段被替换/回收 ⇒ 条目随之释放，不引入会话级 Map 的泄漏面；
 * - 命中前核对 `part.args` 原串（历史存量写点会原地改 args），args 变了即失效；
 * - `toolArgsOf` 是 blocks.ts / tool-summaries.ts 的唯一解析口，跨模块共用同一份缓存。
 * 直接传 args 原串的调用面（AiPanel 模板）仍走**有界 LRU**，同一帧同样只解析一次。
 * ================================================================================================ */

/** 段判据：只对真正的工具段走 WeakMap（普通对象参数不会被误当段）。 */
function isToolPart(value: unknown): value is ToolPart {
    return isObjectLike(value) && (value as { kind?: unknown }).kind === 'tool'
}

interface ParsedArgsEntry {
    raw: string | null | undefined
    parsed: Record<string, unknown> | null
}

/** 段 → 已解析 args（WeakMap；guard = args 原串一致）。 */
const toolArgsCache = new WeakMap<ToolPart, ParsedArgsEntry>()

/** 原串调用面的有界 LRU：条数与字符预算双上限，避免长会话把大 args 常驻内存。 */
const RAW_ARGS_CACHE_MAX_ENTRIES = 128
const RAW_ARGS_CACHE_MAX_CHARS = 256 * 1024
const rawArgsCache = new Map<string, Record<string, unknown> | null>()
let rawArgsCacheChars = 0

function rememberRawArgs(raw: string, parsed: Record<string, unknown> | null): void {
    rawArgsCache.delete(raw)
    rawArgsCache.set(raw, parsed)
    rawArgsCacheChars += raw.length
    while (rawArgsCache.size > RAW_ARGS_CACHE_MAX_ENTRIES || rawArgsCacheChars > RAW_ARGS_CACHE_MAX_CHARS) {
        const oldest = rawArgsCache.keys().next()
        if (oldest.done) {
            break
        }
        rawArgsCache.delete(oldest.value)
        rawArgsCacheChars -= oldest.value.length
    }
}

function parsedArgsOfRaw(raw: string): Record<string, unknown> | null {
    if (rawArgsCache.has(raw)) {
        const cached = rawArgsCache.get(raw) ?? null
        // LRU：命中移到队尾（Map 保持插入序，队首即最旧）。
        rawArgsCache.delete(raw)
        rawArgsCache.set(raw, cached)
        return cached
    }
    const parsed = parseArgObject(raw)
    rememberRawArgs(raw, parsed)
    return parsed
}

/**
 * 段 → 已解析 args（统一解析口；blocks.ts 的字段表/表单定义/卡体判据与
 * tool-summaries.ts 的一行摘要共用）。空串 / 非法 JSON / 空对象 / 数组一律 null。
 *
 * 复核结论（跨段共享）：同一条 args 原串会命中同一个有界 LRU 条目，因此**不同段可能拿到
 * 同一个解析对象**。它是只读数据，所有内部消费方（字段表 / 表单定义 / 一行摘要）都只读；
 * 调用方不得原地修改返回值（否则会污染同 args 的其它段）。
 */
export function toolArgsOf(part: ToolPart): Record<string, unknown> | null {
    const raw = part.args
    const cached = toolArgsCache.get(part)
    if (cached !== undefined && cached.raw === raw) {
        return cached.parsed
    }
    const parsed = isBlankText(raw) ? null : parsedArgsOfRaw(raw as string)
    toolArgsCache.set(part, {raw, parsed})
    return parsed
}

/** 十进制 Long 身份：只认十进制字符串并原样保留（不 Number，超 2^53 不丢位）。 */
function decimalIdOf(value: unknown): string | null {
    return typeof value === 'string' && /^\d+$/.test(value) ? value : null
}

export function exportFilterPendingOf(part: ToolPart): SseExportFilterPending | null {
    if (part.name !== 'start_export') {
        return null
    }
    const value = toolArgsOf(part)
    if (value === null || typeof value.fingerprint !== 'string'
        || !Array.isArray(value.schema) || !Array.isArray(value.currentValues)) {
        return null
    }
    const taskId = decimalIdOf(value.taskId)
    const revision = decimalIdOf(value.revision)
    if (taskId === null || revision === null) {
        return null
    }
    return {
        taskId,
        schema: value.schema as SseExportFilterPending['schema'],
        currentValues: value.currentValues as SseExportFilterPending['currentValues'],
        revision,
        fingerprint: value.fingerprint
    }
}

/**
 * 宿主待决 `start_precheck`（准备配置并开始预检）的挂起参数。
 *
 * 契约只依赖 PLAN §4.4 的必需项：`taskId`（十进制字符串或安全正整数，统一收口为字符串）；
 * `defCodes` 可选且只作展示回退 —— 卡片以 `getTask` 的任务条目为已选配置权威，
 * 不假设宿主 args 还携带其它字段（真实宿主参数由后端批次对齐）。
 */
export function importPreparePendingOf(part: ToolPart): SseImportPreparePending | null {
    if (part.name !== 'start_precheck') {
        return null
    }
    const value = toolArgsOf(part)
    if (value === null) {
        return null
    }
    const taskId = toTaskIdText(value.taskId)
    if (taskId === null) {
        return null
    }
    const defCodes = Array.isArray(value.defCodes)
        ? value.defCodes
            .filter((code): code is string => typeof code === 'string')
            .map((code) => trim(code))
            .filter((code) => code !== '')
        : []
    return {taskId, defCodes}
}

/**
 * `start_review` 预检目标：只从权威 `preflight.target.review` 读取，
 * `options` 收敛为 `{value,label}` 闭集；缺省/非法形状一律空候选（仍可查看与取消）。
 */
export function reviewTargetOf(part: ToolPart | null | undefined): ToolPreflightReviewTarget | null {
    if (!part || part.name !== 'start_review') {
        return null
    }
    const raw = part.preflight?.target?.review
    if (!isObjectLike(raw) || Array.isArray(raw)) {
        return null
    }
    const record = raw as unknown as Record<string, unknown>
    const options: ToolPreflightReviewOption[] = []
    const seen = new Set<string>()
    for (const item of Array.isArray(record.options) ? record.options : []) {
        if (!isObjectLike(item) || Array.isArray(item)) {
            continue
        }
        const option = item as Record<string, unknown>
        if (typeof option.value !== 'string' || option.value === '' || seen.has(option.value)) {
            continue
        }
        seen.add(option.value)
        options.push({
            value: option.value,
            label: typeof option.label === 'string' && option.label !== '' ? option.label : option.value
        })
    }
    return {
        taskId: toTaskIdText(record.taskId),
        precheckJobId: toTaskIdText(record.precheckJobId),
        options
    }
}

/** 严格解析后端 `ReviewAssignmentForm.successResultJson` 权威结果；不明形状一律不采用。 */
export function parseReviewAssignmentResult(value: unknown): ReviewAssignmentResult | null {
    if (!isObjectLike(value) || Array.isArray(value)) {
        return null
    }
    const raw = value as Record<string, unknown>
    const allowed = new Set(['taskId', 'reviewerId', 'reviewerName', 'reviewStatus', 'currentStep', 'reviewPrecheckJobId'])
    if (Object.keys(raw).some((key) => !allowed.has(key))) {
        return null
    }
    const nullableString = (item: unknown): string | null | undefined => item === null
        ? null
        : typeof item === 'string' ? item : undefined
    const reviewerId = raw.reviewerId
    if (typeof reviewerId !== 'string' || !/^[1-9][0-9]*$/.test(reviewerId)) {
        return null
    }
    if (typeof raw.reviewerName !== 'string'
        || typeof raw.currentStep !== 'string' || raw.currentStep === '') {
        return null
    }
    const taskId = nullableString(raw.taskId)
    const reviewStatus = nullableString(raw.reviewStatus)
    const reviewPrecheckJobId = nullableString(raw.reviewPrecheckJobId)
    if (taskId === undefined || reviewStatus === undefined || reviewPrecheckJobId === undefined) {
        return null
    }
    return {
        taskId,
        reviewerId,
        reviewerName: raw.reviewerName,
        reviewStatus,
        currentStep: raw.currentStep,
        reviewPrecheckJobId
    }
}

/** `start_review` 段上的权威结果（仅来自后端结果 JSON / 历史响应）。 */
export function reviewResultOf(part: ToolPart): ReviewAssignmentResult | null {
    return part.name === 'start_review' ? parseReviewAssignmentResult(part.submittedValues) : null
}

/** 统一入口：ToolPart 走 WeakMap；原串走有界 LRU；空值直接 null。 */
function parsedArgsOf(source: ToolPart | string | null | undefined): Record<string, unknown> | null {
    if (isToolPart(source)) {
        return toolArgsOf(source)
    }
    if (typeof source !== 'string' || isBlankText(source)) {
        return null
    }
    return parsedArgsOfRaw(source)
}

interface ArgRowsEntry {
    raw: string | null | undefined
    plain: FieldRow[]
    masked: FieldRow[] | null
}

const argRowsCache = new WeakMap<ToolPart, ArgRowsEntry>()

function buildArgRows(parsed: Record<string, unknown>, maskSensitive: boolean): FieldRow[] {
    return Object.entries(parsed)
        .filter(([key]) => canShowCardField(key))
        .map(([key, value]) => ({
            key,
            label: cardFieldLabel(key),
            value: maskSensitive && SENSITIVE_KEY_RE.test(key) ? MASKED_VALUE : argValueText(key, value)
        }))
}

/** 参数值可读化：条件走结构化摘要，已知枚举按字段语义本地化，其余走通用安全规则。 */
function argValueText(key: string, value: unknown): string {
    if (key === 'conditions') {
        const conditionText = conditionArgText(value)
        if (conditionText !== null) {
            return conditionText
        }
        if (isConditionShape(value) && isConditionEmpty(value as FieldQueryCondition)) {
            return translate('conditions.none')
        }
        if (isObjectLike(value) && !Array.isArray(value) && isEmpty(value)) {
            return translate('conditions.none')
        }
    }
    return localizedCardFieldValue(key, value) ?? readableValue(value)
}

/** 可展示的编码/字段名：仅非空字符串；其它类型一律视为不可展示。 */
function displayableCode(value: unknown): string | null {
    return typeof value === 'string' && !isEmpty(trim(value)) ? value : null
}

/** 固定创建摘要里的配置文案：非空编码按展示快照补名称；其余（缺失/null/空/不可解析）统一“暂未确定”。 */
function fixedConfigText(parsed: Record<string, unknown>, preflightSummary: string | null | undefined): string {
    const summary = typeof preflightSummary === 'string' ? trim(preflightSummary) : ''
    if (summary !== '') {
        return summary
    }
    const raw = Array.isArray(parsed['defCodes']) ? parsed['defCodes'] : parsed['codes']
    if (!Array.isArray(raw)) {
        return translate('ai.value.undetermined')
    }
    const codes = raw
        .map(displayableCode)
        .filter((code): code is string => code !== null)
    if (isEmpty(codes)) {
        return translate('ai.value.undetermined')
    }
    const names = new Map<string, string>()
    const snapshot = parsed[DEFINITION_DISPLAY_SNAPSHOT_KEY]
    if (Array.isArray(snapshot)) {
        for (const row of snapshot) {
            if (!isObjectLike(row)) {
                continue
            }
            const code = (row as {code?: unknown}).code
            const name = (row as {name?: unknown}).name
            if (typeof code === 'string' && typeof name === 'string' && name !== '') {
                names.set(code, name)
            }
        }
    }
    return codes
        .map((code) => {
            const name = names.get(code)
            return name === undefined ? code : translate('ai.value.codeWithName', {code, name})
        })
        .join(translate('ai.value.listSeparator'))
}

/** 仅展示用的标量：字符串/有限数字/布尔；null、对象、数组等无法展示的值一律丢弃。 */
function displayableScalar(value: unknown): string | null {
    if (typeof value === 'string') {
        return isEmpty(trim(value)) ? null : value
    }
    if (typeof value === 'number') {
        return isFinite(value) ? String(value) : null
    }
    if (typeof value === 'boolean') {
        return String(value)
    }
    return null
}

/** 固定创建摘要可展示的已知算子（与后端条件算子白名单同源）。 */
const KNOWN_CONDITION_OPERATORS: readonly ConditionOperator[] = [
    'EQ', 'NE', 'CONTAINS', 'LIKE', 'STARTS_WITH', 'IN', 'EMPTY', 'NOT_EMPTY', 'GT', 'GTE', 'LT', 'LTE'
]

/** 不要求值的算子：没有值也可形成可展示子句。 */
const CONDITION_OPERATORS_WITHOUT_VALUE: readonly ConditionOperator[] = ['EMPTY', 'NOT_EMPTY']

function knownConditionOperator(value: unknown): ConditionOperator | null {
    return typeof value === 'string' && (KNOWN_CONDITION_OPERATORS as readonly string[]).includes(value)
        ? value as ConditionOperator
        : null
}

/**
 * 固定创建摘要的条件安全解析：只认固定 fields schema。
 * 畸形元素、未知算子、需要值但没有任何有效标量的子句一律跳过；无任何可展示子句返回 null。
 */
function safeConditionView(value: unknown): ConditionSummaryView | null {
    if (!isObjectLike(value) || Array.isArray(value)) {
        return null
    }
    const source = value as Record<string, unknown>
    const fields: ConditionSummaryView['fields'] = []
    if (Array.isArray(source['fields'])) {
        for (const rawField of source['fields']) {
            if (!isObjectLike(rawField) || Array.isArray(rawField)) {
                continue
            }
            const field = rawField as Record<string, unknown>
            const fieldCode = displayableCode(field['fieldCode'])
            const operator = knownConditionOperator(field['operator'])
            if (fieldCode === null || operator === null) {
                continue
            }
            const values: string[] = []
            const rawValues = Array.isArray(field['value']) ? field['value'] : [field['value']]
            for (const rawValue of rawValues) {
                const text = displayableScalar(rawValue)
                if (text !== null) {
                    values.push(text)
                }
            }
            if (!CONDITION_OPERATORS_WITHOUT_VALUE.includes(operator) && isEmpty(values)) {
                continue
            }
            fields.push({fieldCode, operator, values})
        }
    }
    if (isEmpty(fields)) {
        return null
    }
    return {empty: false, scopeKeys: [], fields}
}

/** 固定创建摘要里的条件文案：明确条件走摘要；其余（缺失/null/空/畸形）统一“暂未确定”。 */
function fixedConditionText(parsed: Record<string, unknown>, preflightSummary: string | null | undefined): string {
    const summary = typeof preflightSummary === 'string' ? preflightSummary.trim() : ''
    if (summary !== '') {
        return summary
    }
    const view = safeConditionView(parsed['conditions'])
    return view === null ? translate('ai.value.undetermined') : conditionSummaryText(view, translate)
}

/** 预检未确定配置摘要：中英文通用占位，不作为已知配置展示。 */
export function isUndeterminedConfigSummary(summary: string): boolean {
    const trimmed = trim(summary)
    if (trimmed === '') {
        return false
    }
    const current = translate('ai.value.undetermined')
    return trimmed === current
        || trimmed === `当前：${current}`
        || trimmed === '暂未确定'
        || trimmed === '当前：暂未确定'
        || trimmed === 'Not determined'
        || trimmed === 'Current: Not determined'
}

function upsertSummaryRow(rows: FieldRow[], key: string, value: string): void {
    const index = rows.findIndex((row) => row.key === key)
    if (index >= 0) {
        rows[index] = {...rows[index], value}
        return
    }
    rows.push({key, label: cardFieldLabel(key), value})
}

function createTaskBaseRows(parsed: Record<string, unknown>, maskSensitive: boolean): FieldRow[] {
    return Object.entries(parsed)
        .filter(([key]) => canShowCardField(key) && key !== 'title' && key !== 'defCodes'
            && key !== 'codes' && key !== 'conditions')
        .map(([key, value]) => ({
            key,
            label: cardFieldLabel(key),
            value: maskSensitive && SENSITIVE_KEY_RE.test(key) ? MASKED_VALUE : argValueText(key, value)
        }))
}

/**
 * 创建任务固定创建摘要的字段行：IMPORT/EXPORT 均不展示任务名称；配置行常驻且归一为唯一 `defCodes` 行，
 * 未确定时显示“暂未确定”，已知时使用预检 configSummary；EXPORT 额外常驻条件行，IMPORT 不渲染条件行。
 * 只服务于固定创建摘要，通用工具卡继续走 {@link argRows} 的原语义。
 */
export function createTaskSummaryRows(part: ToolPart, maskSensitive = false): FieldRow[] {
    const parsed = toolArgsOf(part) ?? {}
    const rows = createTaskBaseRows(parsed, maskSensitive)
    const preflightType = trim(String(part.preflight?.target?.type ?? ''))
    const rawType = preflightType !== '' ? preflightType : trim(String(parsed['taskType'] ?? parsed['type'] ?? ''))
    const importType = toUpper(rawType) === 'IMPORT'
    const preflightConfigSummary = part.preflight?.configSummary
    const configSummary = importType && typeof preflightConfigSummary === 'string'
        && isUndeterminedConfigSummary(preflightConfigSummary)
        ? translate('ai.value.undetermined')
        : preflightConfigSummary
    upsertSummaryRow(rows, 'defCodes', fixedConfigText(parsed, configSummary))
    if (!importType) {
        upsertSummaryRow(rows, 'conditions', fixedConditionText(parsed, part.preflight?.conditionSummary))
    }
    return rows
}

/**
 * 工具参数行（普通工具卡折叠区字段表 / 门卡字段表共用）。
 * `maskSensitive` = 门卡口径：键名命中敏感词的值显示定长圆点（v7.10 门卡全键）。
 *
 * 接受 `ToolPart`（推荐，走 WeakMap 缓存）或 args 原串。
 */
export function argRows(source: ToolPart | string | null | undefined, maskSensitive = false): FieldRow[] {
    if (!isToolPart(source)) {
        const parsed = parsedArgsOf(source)
        return parsed === null ? [] : buildArgRows(parsed, maskSensitive)
    }
    const raw = source.args
    const cached = argRowsCache.get(source)
    if (cached !== undefined && cached.raw === raw) {
        if (!maskSensitive) {
            return cached.plain
        }
        cached.masked ??= buildArgRows(toolArgsOf(source) ?? {}, true)
        return cached.masked
    }
    const parsed = toolArgsOf(source)
    const plain = parsed === null ? [] : buildArgRows(parsed, false)
    const entry: ArgRowsEntry = {
        raw,
        plain,
        masked: maskSensitive ? (parsed === null ? [] : buildArgRows(parsed, true)) : null
    }
    argRowsCache.set(source, entry)
    return maskSensitive ? (entry.masked as FieldRow[]) : plain
}

/** GF 表单字段（宽松提取：只认 key / label 两个非空字符串 + options 的中文标签）。 */
export interface FormFieldLite {
    key: string
    label: string
    type?: string
    format?: string
    options?: Array<{ value: string; label?: string }>
}

interface FormFieldsEntry {
    raw: string | null | undefined
    value: FormFieldLite[]
}

const formFieldsCache = new WeakMap<ToolPart, FormFieldsEntry>()

/**
 * GF 字段表（宽松口径，与 RC-1 的 `formFields` 同源）：`args.form.fields[]` 的 `key / label`
 * 保持 schema 序；类型与 options 取到就用（枚举中文标签），取不到不阻断 —— **不重复 schema 强度校验**
 * （那属 FormRenderer / 后端闸门的职责，回执摘要不能因脏字段整列失效）。
 *
 * 接受 `ToolPart`（推荐）或 args 原串；按段缓存，同一帧不重复解析。
 */
export function formFieldsOf(source: ToolPart | string | null | undefined): FormFieldLite[] {
    if (!isToolPart(source)) {
        const parsed = parsedArgsOf(source)
        return parsed === null ? [] : buildFormFields(parsed)
    }
    const raw = source.args
    const cached = formFieldsCache.get(source)
    if (cached !== undefined && cached.raw === raw) {
        return cached.value
    }
    const parsed = toolArgsOf(source)
    const value = parsed === null ? [] : buildFormFields(parsed)
    formFieldsCache.set(source, {raw, value})
    return value
}

function buildFormFields(parsed: Record<string, unknown>): FormFieldLite[] {
    const raw = (parsed as { form?: { fields?: unknown } }).form?.fields
    if (!Array.isArray(raw)) {
        return []
    }
    const fields: FormFieldLite[] = []
    for (const item of raw) {
        if (!isObjectLike(item)) {
            continue
        }
        const key = (item as { key?: unknown }).key
        const label = (item as { label?: unknown }).label
        if (typeof key !== 'string' || key === '' || typeof label !== 'string' || label === '') {
            continue
        }
        const field: FormFieldLite = {key, label}
        const type = (item as { type?: unknown }).type
        if (typeof type === 'string') {
            field.type = type
        }
        const format = (item as { format?: unknown }).format
        if (typeof format === 'string') {
            field.format = format
        }
        const options = (item as { options?: unknown }).options
        if (Array.isArray(options)) {
            const parsedOptions: Array<{ value: string; label?: string }> = []
            for (const option of options) {
                if (isObjectLike(option) && typeof (option as { value?: unknown }).value === 'string') {
                    const value = (option as { value: string }).value
                    const optionLabel = (option as { label?: unknown }).label
                    parsedOptions.push(typeof optionLabel === 'string' ? {value, label: optionLabel} : {value})
                }
            }
            field.options = parsedOptions
        }
        fields.push(field)
    }
    return fields
}

interface SubmitRowsEntry {
    raw: string | null | undefined
    values: Record<string, unknown>
    rows: FieldRow[]
}

/** 段 → 提交摘要（guard = args 原串 + submittedValues 对象身份；值对象由写点整体替换）。 */
const submitRowsCache = new WeakMap<ToolPart, SubmitRowsEntry>()

function submitValueText(field: FormFieldLite, value: unknown): string {
    return SENSITIVE_KEY_RE.test(field.key) || field.format === 'idcard'
        ? MASKED_VALUE
        : optionLabel(field, value)
}

/** GF 摘要的唯一人读值出口；敏感键与 idcard 格式在卡头、title 和卡体前统一掩码。 */
export function submitRows(part: ToolPart): FieldRow[] {
    const values = part.submittedValues
    if (isNil(values) || isEmpty(values)) {
        return []
    }
    const cached = submitRowsCache.get(part)
    if (cached !== undefined && cached.raw === part.args && cached.values === values) {
        return cached.rows
    }
    const fields = formFieldsOf(part)
    const byKey = new Map(fields.map((field) => [field.key, field]))
    const rows: FieldRow[] = []
    const seen = new Set<string>()
    for (const field of fields) {
        if (Object.prototype.hasOwnProperty.call(values, field.key)) {
            rows.push({key: field.label, value: submitValueText(field, values[field.key])})
            seen.add(field.key)
        }
    }
    for (const [key, value] of Object.entries(values)) {
        if (!seen.has(key)) {
            const field = byKey.get(key)
            rows.push({
                key: field?.label ?? key,
                value: SENSITIVE_KEY_RE.test(key) || field?.format === 'idcard' ? MASKED_VALUE : readableValue(value)
            })
        }
    }
    submitRowsCache.set(part, {raw: part.args, values, rows})
    return rows
}

/**
 * 枚举 / 多选的值可读化：`options[].value → label`（v7.10 19-f「枚举 → 中文标签」）；
 * 无匹配 label（值不在选项内 / 非枚举字段 / 缺 type）回落通用可读化。
 */
function optionLabel(field: FormFieldLite, value: unknown): string {
    if (field.type !== 'enum' && field.type !== 'multi_select') {
        return readableValue(value)
    }
    const labels = new Map((field.options ?? []).map((option) => [option.value, option.label ?? option.value]))
    const pick = (item: unknown): string =>
        typeof item === 'string' && labels.has(item) ? (labels.get(item) as string) : readableValue(item)
    if (Array.isArray(value)) {
        const separator = translate('ai.value.listSeparator')
        return !isEmpty(value) ? value.map(pick).join(separator) : translate('ai.value.empty')
    }
    return pick(value)
}

/** 宿主启动工具：最终事实与提交快照共用这两个工具名。 */
export function isStartLaunchTool(name: string): boolean {
    return name === 'start_export' || name === 'start_precheck'
}

/** 完整 preflight 的 submission 经严格解析；摘要形态/缺失/非法形状一律按无快照。 */
export function importPreflightSubmission(
    preflight: ToolPreflight | ToolPreflightSummary | null | undefined
): ImportPrepareSubmission | null {
    if (preflight == null || !('submission' in preflight)) {
        return null
    }
    return parseImportPrepareSubmission(preflight.submission)
}

/** 从已确认的 EXPORT 参数推导提交快照；待决初始参数缺少完整身份时返回 null。 */
function exportSubmissionFromArgs(args: string | null | undefined): Record<string, unknown> | null {
    const value = parsedArgsOf(args)
    if (value === null) {
        return null
    }
    const taskId = value.taskId
    const revision = value.revision
    const fingerprint = value.fingerprint
    const items = Array.isArray(value.items)
        ? value.items
        : Array.isArray(value.currentValues) ? value.currentValues : null
    if ((typeof taskId !== 'string' || !/^\d+$/.test(taskId))
        || (typeof revision !== 'string' || !/^\d+$/.test(revision))
        || typeof fingerprint !== 'string' || fingerprint === ''
        || items === null) {
        return null
    }
    return {taskId, items, revision, fingerprint}
}

/** 启动工具的有效提交快照：已有有效值优先，其次完整 preflight submission / 已确认参数。 */
export function startLaunchSubmissionOf(
    name: string,
    submittedValues: unknown,
    args: string | null | undefined,
    preflight: ToolPreflight | ToolPreflightSummary | null | undefined
): Record<string, unknown> | null {
    if (name === 'start_precheck') {
        const existing = parseImportPrepareSubmission(submittedValues)
        if (existing !== null) {
            return existing as unknown as Record<string, unknown>
        }
        const fromPreflight = importPreflightSubmission(preflight)
        return fromPreflight === null ? null : fromPreflight as unknown as Record<string, unknown>
    }
    if (name === 'start_export') {
        if (isObjectLike(submittedValues) && Array.isArray((submittedValues as Record<string, unknown>).items)) {
            return submittedValues as Record<string, unknown>
        }
        return exportSubmissionFromArgs(args)
    }
    return null
}

/** `start_review` 是否已有后端权威结果（仅成功工具结果 JSON / 历史响应）。 */
export function hasStartReviewResult(part: ToolPart): boolean {
    return reviewResultOf(part) !== null
}

/** `start_review` 提交中：已批准进入执行、但权威结果尚未到达。 */
export function isStartReviewSubmitting(part: ToolPart): boolean {
    return part.name === 'start_review'
        && part.decision === 'approved'
        && part.status === 'running'
        && !hasStartReviewResult(part)
}

/** 启动工具是否已有权威提交快照（有效 submittedValues 或完整 preflight submission）。 */
export function hasStartSubmissionSnapshot(part: ToolPart): boolean {
    if (part.name === 'start_precheck') {
        return parseImportPrepareSubmission(part.submittedValues) !== null
            || importPreflightSubmission(part.preflight) !== null
    }
    if (part.name === 'start_export') {
        return isObjectLike(part.submittedValues)
            && Array.isArray((part.submittedValues as Record<string, unknown>).items)
    }
    if (part.name === 'start_review') {
        return hasStartReviewResult(part)
    }
    return false
}

/** 提交中：提前批准帧已到（approved + running），但尚无权威提交快照。 */
export function isStartToolSubmitting(part: ToolPart): boolean {
    if (part.name === 'start_review') {
        return isStartReviewSubmitting(part)
    }
    return isStartLaunchTool(part.name)
        && part.decision === 'approved'
        && part.status === 'running'
        && !hasStartSubmissionSnapshot(part)
}

/**
 * 浏览器未收到提交/决策响应形成的本地未知态：保留原交互卡组件实例与当前内容，
 * 无状态标签、仅禁用操作；权威 PENDING 恢复可编辑，真实终态/取消/拒绝/mismatch 才按既定清理。
 * 与后端已受理 unknown 的区分：后者带 decision 批准事实或权威 submittedValues，不落此分支。
 */
export function isBrowserUnknownPart(part: ToolPart): boolean {
    if (part.kind2 !== 'CONFIRM' && part.name !== GENERATIVE_FORM_TOOL) {
        return false
    }
    return part.status === 'unknown'
        && part.decision === undefined
        && (part.submittedValues === undefined || part.submittedValues === null)
}

/** 已受理的交互卡结局未知：仅批准事实或权威提交快照成立；rejected/cancel 交回已决只读态。 */
export function isAcceptedInteractiveUnknown(part: ToolPart): boolean {
    if (part.status !== 'unknown' || isBrowserUnknownPart(part)) {
        return false
    }
    if (part.kind2 !== 'CONFIRM' && part.name !== GENERATIVE_FORM_TOOL) {
        return false
    }
    if (part.decision === 'approved') {
        return true
    }
    if (part.decision !== undefined) {
        return false
    }
    if (part.name === GENERATIVE_FORM_TOOL) {
        return part.submittedValues !== undefined && part.submittedValues !== null
    }
    return hasStartSubmissionSnapshot(part)
}

/** 无决定、无提交值时，这些状态仍属于执行侧，不得冒充交互终态。 */
const NON_INTERACTIVE_STATUSES: ReadonlySet<ToolRunStatus> = new Set(['pending', 'running'])

export function isReadOnlyCard(part: ToolPart): boolean {
    if (isBrowserUnknownPart(part)) {
        return false
    }
    if (part.name === 'start_review') {
        if (hasStartReviewResult(part) && part.decision !== 'rejected' && part.decision !== 'cancel') {
            return true
        }
        if (isStartReviewSubmitting(part)) {
            return false
        }
        // 预检/参数失败关闭（failed 且无用户决策）从未进入确认门：不形成有效确认卡，走普通失败卡显示真实原因。
        if (part.status === 'failed' && part.decision === undefined) {
            return false
        }
    }
    if (part.requiresAction) {
        return false
    }
    if (isStartToolSubmitting(part)) {
        return false
    }
    if (isStartLaunchTool(part.name) && hasStartSubmissionSnapshot(part)
        && part.decision !== 'rejected' && part.decision !== 'cancel') {
        return true
    }
    if (part.kind2 === 'CONFIRM' && part.decision !== undefined) {
        return true
    }
    if (part.name === GENERATIVE_FORM_TOOL) {
        if (part.submittedValues !== undefined && part.submittedValues !== null) {
            return true
        }
        if (part.status === 'running') {
            return false
        }
    }
    return (part.kind2 === 'CONFIRM' || part.name === GENERATIVE_FORM_TOOL)
        && !NON_INTERACTIVE_STATUSES.has(part.status)
}

/**
 * GF **提交后在途**：用户已点提交、结果已送达后端，结局帧还没到。
 *
 * <p>为什么单列一条判据：提交成功那一刻 store 会写回 `submittedValues`（`writeSubmittedValues`），
 * 而段状态在结局帧之前仍是 `pending` / `running` —— 若按普通未决卡处理，这张卡会掉出只读态（`liveForm` 也不再
 * 提供表单），卡体瞬间空白或换成普通工具卡，等结局帧到达再变回只读表单，用户看到"闪一下 schema"。
 * 本判据把「已提交、未结局」这一段固定成**同一张只读表单**（{@link AiPanel} 的 isReadOnlyLike 分支），
 * 卡头状态也统一按「✓ 已提交」显示，直到结局帧把段推入终态。
 *
 * <p>边界：只在 `pending` / `running` 两态成立（终态一律由 {@link isReadOnlyCard} 接管）；
 * 没有本地提交值（他端提交 / 409 幂等）时无从回填，仍走原路径 —— 不伪造"同值"。
 */
export function isFormAwaitingOutcome(part: ToolPart): boolean {
    if (part.name !== GENERATIVE_FORM_TOOL || part.kind2 !== 'FRONTEND') {
        return false
    }
    if (part.status !== 'pending' && part.status !== 'running') {
        return false
    }
    return part.submittedValues !== undefined && part.submittedValues !== null
}

/**
 * 只读卡呈现用户决定：普通 HITL 的 decision 优先；表单系先保留真实失败、拒绝、取消等终态，
 * 提交值只用于在途或成功回填。无这些证据的旧数据才按 status 回退。
 */
export type ReadOnlyState =
    'approved'
    | 'rejected'
    | 'expired'
    | 'failed'
    | 'submitted'
    | 'cancelled'
    | 'notApproved'
    | 'notExecuted'

function formReadOnlyState(part: ToolPart): ReadOnlyState {
    switch (part.status) {
        case 'cancelled':
            return 'cancelled'
        case 'rejected':
            return 'rejected'
        case 'expired':
            return 'expired'
        case 'failed':
            return 'failed'
        case 'blocked':
        case 'skipped':
            return 'notExecuted'
    }
    if (part.submittedValues !== undefined && part.submittedValues !== null) {
        return 'submitted'
    }
    if (part.status === 'succeeded') {
        return 'submitted'
    }
    return 'expired'
}

function decisionReadOnlyState(part: ToolPart): ReadOnlyState | null {
    if (part.decision === 'approved') {
        return 'approved'
    }
    if (part.decision === 'rejected') {
        return 'rejected'
    }
    if (part.decision === 'cancel') {
        return 'cancelled'
    }
    return null
}

function statusReadOnlyState(part: ToolPart): ReadOnlyState {
    switch (part.status) {
        case 'succeeded':
        case 'running':
            return 'approved'
        case 'failed':
            return 'failed'
        case 'blocked':
        case 'skipped':
            return 'notApproved'
        case 'rejected':
            return 'rejected'
        case 'cancelled':
            return 'cancelled'
        default:
            return 'expired'
    }
}

export function readOnlyStateOf(part: ToolPart): ReadOnlyState {
    if (isContextMismatchPart(part)) {
        return 'expired'
    }
    if (part.name === 'start_review') {
        if (part.status === 'cancelled' || part.decision === 'cancel') {
            return 'cancelled'
        }
        if (part.status === 'rejected' || part.decision === 'rejected') {
            return 'rejected'
        }
        if (part.status === 'failed') {
            return 'failed'
        }
        if (part.status === 'blocked' || part.status === 'skipped') {
            return 'notExecuted'
        }
        if (part.status === 'expired') {
            return 'expired'
        }
        return hasStartReviewResult(part) || part.status === 'succeeded' ? 'submitted' : 'expired'
    }
    if (part.name === GENERATIVE_FORM_TOOL) {
        return formReadOnlyState(part)
    }
    if (exportFilterPendingOf(part) !== null || importPreparePendingOf(part) !== null) {
        if (part.status === 'cancelled' || part.decision === 'cancel') {
            return 'cancelled'
        }
        if (part.status === 'failed') {
            return 'failed'
        }
        if (part.status === 'rejected' && part.decision === 'rejected') {
            return 'rejected'
        }
        if (part.status === 'pending' || part.status === 'running') {
            const decision = decisionReadOnlyState(part)
            if (decision === 'approved') {
                return 'submitted'
            }
            if (decision !== null) {
                return decision
            }
        }
        return formReadOnlyState(part)
    }
    if (part.status === 'cancelled' || part.decision === 'cancel') {
        return 'cancelled'
    }
    if (part.status === 'rejected' || part.decision === 'rejected') {
        return 'rejected'
    }
    if (part.status === 'failed') {
        return 'failed'
    }
    return decisionReadOnlyState(part) ?? statusReadOnlyState(part)
}

/* 卡片类型与状态的单一来源：交互决定走只读判据，普通工具直接走段状态。 */

export type CardType = 'tool' | 'hitl' | 'form'
/** 右状态标签色族（与既有胶囊/徽标色族一一对应；neutral = 原 warning/info 中性灰族）。 */
export type CardTone = 'primary' | 'success' | 'danger' | 'warning' | 'neutral'

export interface CardStatusOptions {
    submitting?: boolean
    queued?: boolean
    syncing?: boolean
}

export interface CardStatus {
    /** 段状态 key，或已决只读态 key（approved / rejected / expired / failed / submitted / cancelled） */
    key: ToolRunStatus | ReadOnlyState | 'submitting' | 'queued' | 'syncing'
    /** 右标签文案（已决 HITL / GF 带既有 ✓ / ✗ / ! 字形前缀） */
    label: string
    /** 状态色族；只作用于右标签 */
    tone: CardTone
}

/** 普通工具状态色族；交互卡的用户决定使用下方独立色族。 */
const TOOL_STATUS_TONE: Record<ToolRunStatus, CardTone> = {
    pending: 'primary',
    running: 'primary',
    succeeded: 'success',
    failed: 'danger',
    rejected: 'neutral',
    blocked: 'neutral',
    expired: 'neutral',
    cancelled: 'neutral',
    unknown: 'neutral',
    skipped: 'neutral'
}

/** 工具状态全集：从完整 Record 的 key 派生，避免第二份十态清单。 */
export const TOOL_STATUSES: readonly ToolRunStatus[] = Object.keys(TOOL_STATUS_TONE) as ToolRunStatus[]

/**
 * 已决只读态文案（2A 批 §9 K2 / §10 F6 原样；批G · S13 起门卡的 `cancelled` 不再被折叠成
 * 「已超时」—— 用户停止是一次决策，文案与 GF 取消同字：`✗ 已取消`）。
 *
 * 这里存 **locale key**，取文案经 {@link translate}（调用点在渲染/computed 内 ⇒ 切语言即重算）。
 */
const READ_ONLY_LABEL_KEY: Record<ReadOnlyState, string> = {
    approved: 'ai.card.readonly.approved',
    rejected: 'ai.card.readonly.rejected',
    expired: 'ai.card.status.expired',
    failed: 'ai.card.readonly.failed',
    submitted: 'ai.card.readonly.submitted',
    cancelled: 'ai.card.status.cancelled',
    notApproved: 'ai.card.readonly.notApproved',
    notExecuted: 'ai.card.readonly.notExecuted'
}

function readOnlyLabelKeyOf(part: ToolPart, state: ReadOnlyState): string {
    if (cardTypeOf(part) === 'form') {
        // 导出筛选卡没有独立"提交审核"步骤：用户点取消/拒绝即一次撤销，按取消呈现而非"提交未通过"。
        if ((exportFilterPendingOf(part) !== null || importPreparePendingOf(part) !== null) && state === 'rejected') {
            return 'ai.card.status.cancelled'
        }
        if (state === 'failed') {
            return 'ai.card.readonly.formFailed'
        }
        if (state === 'rejected') {
            return 'ai.card.status.submissionRejected'
        }
    }
    return READ_ONLY_LABEL_KEY[state]
}

/**
 * 已决多态色族（与旧 READONLY_BADGE_TONE 同源：通过琥珀、提交/批准绿、拒绝/失败/取消红）。
 * 批4：未批准/已批准未执行都用中性色 —— 它们不是执行失败（不得染红），也不是成功（不得染绿）。
 */
const READ_ONLY_TONE: Record<ReadOnlyState, CardTone> = {
    approved: 'success',
    rejected: 'danger',
    expired: 'warning',
    failed: 'danger',
    submitted: 'success',
    cancelled: 'danger',
    notApproved: 'neutral',
    notExecuted: 'warning'
}

/** 已决只读色族：导出筛选卡与导入准备卡的用户取消（按 cancelled 呈现）走中性，不染失败红。 */
function readOnlyToneOf(part: ToolPart, state: ReadOnlyState): CardTone {
    if (isContextMismatchPart(part)) {
        return 'neutral'
    }
    if (cardTypeOf(part) === 'form' && state === 'rejected'
        && (exportFilterPendingOf(part) !== null || importPreparePendingOf(part) !== null)) {
        return 'neutral'
    }
    return READ_ONLY_TONE[state]
}

/**
 * 卡片类型（唯一来源）：generative_form、带固定筛选 schema 的 start_export 与宿主待决
 * start_precheck ⇒ form；其他 kind2=CONFIRM ⇒ hitl；其余 ⇒ tool。
 * 已决 / 待决不改变类型（不存在「decided」第四类型），左图标因此整生命周期不变。
 */
export function cardTypeOf(part: ToolPart): CardType {
    if (part.name === GENERATIVE_FORM_TOOL
        || exportFilterPendingOf(part) !== null || importPreparePendingOf(part) !== null) {
        return 'form'
    }
    if (part.kind2 === 'CONFIRM') {
        return 'hitl'
    }
    return 'tool'
}

/**
 * 普通段状态文案（排除 pending —— 已由 {@link cardStatusOf} 按类型分工先判；
 * 只读状态机走 {@link readOnlyStateOf}，不在此重复）。
 *
 * 文案走 `ai.card.status.*`；`blocked` 的 en 由「out of scope」改准为
 * 「超出可展示范围」（zh「超出当前范围」= 工具/结果越出本轮可展示面，不是"不归本功能管"）。
 */
function toolStatusLabelOf(status: Exclude<ToolRunStatus, 'pending'>): string {
    return translate(`ai.card.status.${status}`)
}

/**
 * 卡片状态（key / label / tone）：
 * - 已受理交互卡 unknown（{@link isAcceptedInteractiveUnknown}）⇒ 中性「结果未知」；
 * - 已决 HITL / GF（{@link isReadOnlyCard}）⇒ key / tone 全由 {@link readOnlyStateOf} 派生，
 *   label 再按类型分工（表单系无批准步骤，`failed` 只说「执行失败」，见 {@link readOnlyLabelKeyOf}）；
 * - GF 提交后在途（{@link isFormAwaitingOutcome}）⇒ **恒定「✓ 已提交」**（与结局成功后的只读态同字，
 *   卡头状态从提交那一刻起不再跳字）；
 * - 其余 pending ⇒ 文案按 {@link cardTypeOf} 分工；
 * - 其余段状态（running / succeeded / failed / rejected / blocked / expired / cancelled / unknown / skipped）
 *   ⇒ 既有九态文案 + 色族（blocked / unknown / skipped 无批准决策时不落只读状态机；pending 已在前一分支处理）。
 */
export function cardStatusOf(part: ToolPart, options: CardStatusOptions = {}): CardStatus {
    if (isContextMismatchPart(part)) {
        return {key: 'expired', label: translate('ai.card.status.expired'), tone: 'neutral'}
    }
    if (isAcceptedInteractiveUnknown(part)) {
        return {key: 'unknown', label: translate('ai.card.status.resultUnknown'), tone: 'neutral'}
    }
    if (part.status === 'unknown' && part.decision === undefined) {
        return {key: 'unknown', label: translate('ai.card.status.unknown'), tone: 'neutral'}
    }
    if (part.status === 'skipped' && part.decision === undefined) {
        return {key: 'skipped', label: translate('ai.card.status.skipped'), tone: 'neutral'}
    }
    if (isReadOnlyCard(part)) {
        const state = readOnlyStateOf(part)
        return {key: state, label: translate(readOnlyLabelKeyOf(part, state)), tone: readOnlyToneOf(part, state)}
    }
    if (isStartReviewSubmitting(part)) {
        return {key: 'submitting', label: translate('ai.card.status.submitting'), tone: 'primary'}
    }
    if (isFormAwaitingOutcome(part)) {
        return {key: 'submitted', label: translate(READ_ONLY_LABEL_KEY.submitted), tone: READ_ONLY_TONE.submitted}
    }
    const type = cardTypeOf(part)
    if (type !== 'tool' && (part.requiresAction || options.syncing || options.submitting || options.queued)) {
        return {key: 'pending', label: translate('ai.card.status.actionRequired'), tone: 'warning'}
    }
    if (options.syncing) {
        return {key: 'syncing', label: translate('ai.panel.submitting'), tone: 'primary'}
    }
    if (options.submitting) {
        return {key: 'submitting', label: translate('ai.card.status.submitting'), tone: 'primary'}
    }
    if (options.queued) {
        return {key: 'queued', label: translate('ai.card.status.queued'), tone: 'primary'}
    }
    if (part.status === 'pending') {
        return {
            key: 'pending',
            label: type === 'tool' ? translate('ai.card.status.pending.tool') : translate('ai.card.status.actionRequired'),
            tone: type === 'tool' ? 'primary' : 'warning'
        }
    }
    return {
        key: part.status,
        label: toolStatusLabelOf(part.status),
        tone: TOOL_STATUS_TONE[part.status]
    }
}

/**
 * GF 表单定义（`args.form` 的防御性解析）—— 已决只读态要复用**同一张表单**（K1），
 * 七型控件（GF 优化批新增 attachment）与字段序都取自这里；解析失败返回 null
 * （卡面只留兜底文案，不臆造控件）。按段缓存（guard = args 原串）。
 */
interface FormSpecEntry {
    raw: string | null | undefined
    value: FormSpec | null
}

const formSpecCache = new WeakMap<ToolPart, FormSpecEntry>()

export function formSpecOf(part: ToolPart): FormSpec | null {
    const raw = part.args
    const cached = formSpecCache.get(part)
    if (cached !== undefined && cached.raw === raw) {
        return cached.value
    }
    const parsed = toolArgsOf(part)
    const value = parsed === null ? null : parseFormSchema((parsed as { form?: unknown }).form)
    formSpecCache.set(part, {raw, value})
    return value
}

/**
 * 普通工具卡展开体行数 ≥ 1 判据（v7.10 ajv11 / 场景 19-e）：
 * 参数字段表（requiresAction 段不渲参数区 —— 门卡字段表 / GF 表单本身就是待填内容）
 * ＋ 输出 ＋ 原因，三者任一非空即有行；requiresAction 待动作卡例外（恒 true，强制展开）。
 */
export function hasToolBody(part: ToolPart): boolean {
    if (part.requiresAction) {
        return true
    }
    if (!isEmpty(argRows(part))) {
        return true
    }
    if (!isBlankText(part.result)) {
        return true
    }
    return !isBlankText(part.reason)
}

/**
 * 发布冲突明细解析：把写回段的 reason 文本拆成
 *   ① headline = 首行（人话摘要，卡面 reason 行只显这一句）；
 *   ② rows = 编号明细行 `N. defCode#rowKey：message` → 表格数据（配置 / 行键 / 原因）。
 * 非冲突失败（普通错误文案）⇒ rows 为空，reason 原样渲染。
 *
 * **兜底而非死码**：本函数 + {@link ConflictRow} + AiPanel 的反解表分支保留旧历史段的冲突表渲染。
 */
export function parsePublishConflicts(reason: string | null | undefined): ConflictRow[] {
    if (isBlankText(reason)) {
        return []
    }
    const rows: ConflictRow[] = []
    for (const line of (reason as string).split('\n')) {
        const match = /^\s*\d+\.\s*(.+?)#(.+?)[：:](.+)$/.exec(line)
        if (match) {
            rows.push({defCode: match[1].trim(), rowKey: match[2].trim(), message: match[3].trim()})
        }
    }
    return rows
}

/** reason 首行（人话摘要）：明细回落表格后，卡面红底行只留这一句。 */
export function reasonHeadline(reason: string | null | undefined): string {
    if (isBlankText(reason)) {
        return ''
    }
    const [head] = (reason as string).split('\n')
    return (head ?? '').trim()
}
