/**
 * 查询条件契约（**后端口径**）。
 *
 * 核对源：backend/.../data/service/QueryCondition.java、ConditionEvaluator.java
 *         backend/.../data/controller/DataController.java#list / #count（两处 conditions 入参）
 *         backend/.../job/service/ExportJobRunner.java（读取冻结导出输入）
 *
 * 形态：
 * ```json
 * { "scopeKeys": ["XN"], "fields": [{ "fieldCode": "monthlyFee", "operator": "GT", "value": "100" }] }
 * ```
 *
 * 条件口径：
 * - 操作符白名单含 `LIKE`（后端 `ConditionEvaluator.matchesOp` 有该 case，与 CONTAINS 等价）；
 * - 列表端点 `GET /api/data/{defCode}` 收 `conditions` 入参，数据浏览页走后端口径分页；
 *   客户端只有一套求值语义，不再有镜像求值器。
 *
 * 压平不再"空即丢弃、静默变全量"。`buildConditionOutcome` 把
 * **显式清空**（`cleared`，语义不变：无条件 = 全部数据）与 **非法空输入**（`invalid`：
 * 值算子的空串/纯空白、IN 的空取值）分成两种结局；调用方必须据结局区分。
 */

import type {ConfigField, FieldType} from './definition'
import {parseFieldOptions} from './definition'

/**
 * 操作符白名单（ConditionEvaluator.matchesOp 的 case 全量，含 LIKE）。
 *
 * 后端对未知操作符的处理是**白名单拒绝**：`ConditionEvaluator.validate` 在逐行求值之前先校验，
 * 未登记的操作符抛 `IllegalArgumentException`（`matchesOp` 的 default 分支同样抛），端点据此返回 400，
 * 不再"视为通过"（M1 收尾守卫③）。前端类型只收窄登记在册的算子。
 */
export type ConditionOperator =
    | 'EQ'
    | 'NE'
    | 'CONTAINS'
    | 'LIKE'
    | 'STARTS_WITH'
    | 'IN'
    | 'EMPTY'
    | 'NOT_EMPTY'
    | 'GT'
    | 'GTE'
    | 'LT'
    | 'LTE'

/**
 * 前端条件表单的**草案操作符**：比后端多一个 `BETWEEN`（介于）。
 *
 * 后端没有 BETWEEN，展开为同一字段的两条条件（GTE + LTE）——后端求值器逐条 AND，
 * 语义等价于"介于"。详见 {@link buildFieldConditions}。
 *
 * 注意 `BETWEEN` 只存在于**表单草案**层：提交前必被展开，因此
 * `FieldCondition.operator`（落库/传输口径）里永远不会出现它。
 */
export type DraftOperator = ConditionOperator | 'BETWEEN'

/** 单字段条件（后端 QueryCondition.FieldCondition）。 */
export interface FieldCondition {
    fieldCode: string
    operator: ConditionOperator
    /** 单值；IN 时为字符串数组 */
    value?: unknown
}

/** 完整查询条件（后端 QueryCondition）。 */
export interface FieldQueryCondition {
    /** 范围过滤：地区/项目编码列表（GLOBAL 级配置忽略） */
    scopeKeys?: string[]
    /** 字段级过滤（AND 关系） */
    fields?: FieldCondition[]
}

/**
 * 操作符选项（**i18n code** + 需要值的形态）。
 *
 * <p>UI 只用 `labelCode`（`t(labelCode)`，词条在 `conditions.op.*`）；
 * `label` 保留为**送模型/诊断**的中文名（C5 红线：送模型的串不随 UI 语言变），界面不得再直接用它。
 */
export interface OperatorOption {
    value: DraftOperator
    /** 界面标签的 i18n code（`conditions.op.*`）—— 组件用 `t(labelCode)` 渲染 */
    labelCode: string
    /** @deprecated 中文名（送模型/诊断用）；界面请用 {@link OperatorOption.labelCode} */
    label: string
    /** 是否需要用户填值（EMPTY/NOT_EMPTY 不需要） */
    needsValue: boolean
    /** 是否双值（BETWEEN） */
    range?: boolean
}

const OP_NEEDS_NO_VALUE: readonly ConditionOperator[] = ['EMPTY', 'NOT_EMPTY']

/** 操作符选项装配（`labelCode` 与中文名同源，避免两套表漂移）。 */
function operatorOption(
    value: DraftOperator,
    label: string,
    needsValue: boolean,
    range?: boolean,
    labelCode?: string
): OperatorOption {
    return {
        value,
        labelCode: labelCode ?? operatorLabelCode(value),
        label,
        needsValue,
        ...(range ? {range: true} : {})
    }
}

/** 按字段类型给出可选操作符（类型感知：枚举/布尔用 EQ/NE/IN，数值/日期加区间）。 */
export function operatorsForFieldType(type: FieldType): OperatorOption[] {
    switch (type) {
        case 'NUMBER':
        case 'DATE':
            return [
                operatorOption('EQ', '等于', true),
                operatorOption('NE', '不等于', true),
                operatorOption('BETWEEN', '介于', true, true),
                operatorOption('GT', '大于', true),
                operatorOption('GTE', '大于等于', true),
                operatorOption('LT', '小于', true),
                operatorOption('LTE', '小于等于', true)
            ]
        case 'ENUM':
        case 'REFERENCE':
            // 枚举/引用面的 IN 与 CONTAINS 语义不同（多选命中 vs 文本包含），下拉标签必须消歧：
            // 用本类型专属词条（`conditions.op.inMulti` / `containsText`），摘要仍用中性的 `conditions.op.in/contains`。
            return [
                operatorOption('EQ', '等于', true),
                operatorOption('NE', '不等于', true),
                operatorOption('IN', '包含于（多选）', true, false, 'conditions.op.inMulti'),
                operatorOption('CONTAINS', '包含文本', true, false, 'conditions.op.containsText')
            ]
        case 'BOOLEAN':
            return [
                operatorOption('EQ', '等于', true),
                operatorOption('NE', '不等于', true)
            ]
        case 'STRING':
        default:
            return [
                operatorOption('EQ', '等于', true),
                operatorOption('NE', '不等于', true),
                operatorOption('CONTAINS', '包含', true),
                operatorOption('STARTS_WITH', '以…开头', true),
                operatorOption('EMPTY', '为空', false),
                operatorOption('NOT_EMPTY', '不为空', false)
            ]
    }
}

/** 该操作符是否要求用户填值。 */
export function hasOperatorValueRequirement(operator: DraftOperator): boolean {
    if (operator === 'BETWEEN') {
        return true
    }
    return !OP_NEEDS_NO_VALUE.includes(operator)
}

/** 表单里一个字段的条件草案。 */
export interface ConditionDraft {
    operator: DraftOperator
    /** 单值（BETWEEN 时为下限） */
    value: string
    /** BETWEEN 的上限 */
    value2: string
}

/**
 * 表单模型：字段编码 → 草案；scopeKeys 为范围（地区/项目编码）多选。
 *
 * 每个字段只放得下一条草案；数据浏览页从空模型开始，提交时由
 * {@link buildConditionOutcome} 统一压平并区分 `cleared` / `invalid`。
 */
export interface ConditionDraftModel {
    scopeKeys: string[]
    fields: Record<string, ConditionDraft>
}

/** 空草案模型。 */
export function emptyDraftModel(scopeKeys: string[] = []): ConditionDraftModel {
    return {scopeKeys: [...scopeKeys], fields: {}}
}

/** 压平后"丢弃了字段"的原因：值算子的空值，或 IN 的空取值（表单以逗号串承载，空串即空列表）。 */
export type ConditionInputIssueCode = 'EMPTY_VALUE' | 'EMPTY_IN'

/** 压平阶段的非法输入问题（`fieldCode` 定位；保留草案算子，便于文案区分 EQ 空值与 IN 空）。 */
export interface ConditionInputIssue {
    fieldCode: string
    operator: DraftOperator
    code: ConditionInputIssueCode
    /** 草案里填的值（已 trim；IN 时为空串） */
    value: string
}

/**
 * 草案 → 后端条件的三种结局。
 *
 * - `ok`：有可提交条件；
 * - `cleared`：草案里没有任何条件条目 —— **显式清空**，语义仍是"无条件 = 全部数据"（不变）；
 * - `invalid`：有条目但压平后会被丢弃（值空 / IN 空）—— **非法空输入**，绝不可当成"无条件"，
 *   调用方必须区分 `issues`，不得静默扩大为全量。
 */
export type ConditionBuildOutcome =
    | { status: 'ok'; condition: FieldQueryCondition; issues: [] }
    | { status: 'cleared'; condition: null; issues: [] }
    | { status: 'invalid'; condition: null; issues: ConditionInputIssue[] }

/** 逐字段展开；空值 / IN 空不再静默丢弃，而是同时记进 `issues`。 */
function expandFields(model: ConditionDraftModel): {
    conditions: FieldCondition[]
    issues: ConditionInputIssue[]
} {
    const conditions: FieldCondition[] = []
    const issues: ConditionInputIssue[] = []
    for (const [fieldCode, draft] of Object.entries(model.fields)) {
        const operator = draft.operator
        if (!hasOperatorValueRequirement(operator)) {
            if (operator === 'EMPTY' || operator === 'NOT_EMPTY') {
                conditions.push({fieldCode, operator})
            }
            continue
        }
        if (operator === 'BETWEEN') {
            const from = draft.value.trim()
            const to = draft.value2.trim()
            if (from === '' && to === '') {
                issues.push({fieldCode, operator, code: 'EMPTY_VALUE', value: ''})
                continue
            }
            if (from !== '') {
                conditions.push({fieldCode, operator: 'GTE', value: from})
            }
            if (to !== '') {
                conditions.push({fieldCode, operator: 'LTE', value: to})
            }
            continue
        }
        if (operator === 'IN') {
            // 表单以逗号串承载多选（`ConditionForm` 的 placeholder 同口径），但后端 IN 的口径是
            // **数组**（`ConditionEvaluator.matchesOp` 的 List 分支）：压成单个字符串会退化成
            // "整串等于行值"（几乎必不命中）。这里拆回数组，空列表仍判非法（不得静默变全量）。
            const values = draft.value.split(',').map((item) => item.trim()).filter((item) => item !== '')
            if (values.length === 0) {
                issues.push({fieldCode, operator, code: 'EMPTY_IN', value: ''})
                continue
            }
            conditions.push({fieldCode, operator, value: values})
            continue
        }
        const value = draft.value.trim()
        if (value === '') {
            issues.push({fieldCode, operator, code: 'EMPTY_VALUE', value})
            continue
        }
        conditions.push({fieldCode, operator, value})
    }
    return {conditions, issues}
}

/**
 * 草案 → 后端条件（`ConditionForm` 的预览面用；需要区分"显式清空"与"非法空输入"时用
 * {@link buildConditionOutcome}）。
 *
 * - EMPTY/NOT_EMPTY 不带值；其余操作符无值即视为"用户未填 → 本函数不展开该字段"；
 * - BETWEEN 展开成 GTE + LTE 两条（同字段多条件，求值器逐条 AND）；两端都空则不展开；
 * - 被跳过的空值**不是**"无条件"：可提交性由 {@link buildConditionOutcome} 判定，
 *   不得只凭本函数的返回值决定查询参数。
 */
export function buildFieldConditions(model: ConditionDraftModel): FieldCondition[] {
    return expandFields(model).conditions
}

/**
 * 草案 → 条件结局：显式清空（`cleared`）与非法空输入（`invalid`）分开。
 *
 * `invalid` 时 `condition` 恒为 null，但**不能**当成"无条件"使用；
 * 调用方必须区分 `issues`，不得静默扩大为全量。
 */
export function buildConditionOutcome(model: ConditionDraftModel): ConditionBuildOutcome {
    const {conditions, issues} = expandFields(model)
    if (issues.length > 0) {
        return {status: 'invalid', condition: null, issues}
    }
    const condition: FieldQueryCondition = {}
    const scopeKeys = model.scopeKeys.map((key) => key.trim()).filter((key) => key !== '')
    if (scopeKeys.length > 0) {
        condition.scopeKeys = scopeKeys
    }
    if (conditions.length > 0) {
        condition.fields = conditions
    }
    return condition.scopeKeys || condition.fields
        ? {status: 'ok', condition, issues: []}
        : {status: 'cleared', condition: null, issues: []}
}

/**
 * 兼容入口：`invalid` 与 `cleared` 都返回 null。
 *
 * **不得**把 null 直接当"无条件 = 全部数据"：要区分"非法空输入"和"显式清空"必须看
 * {@link buildConditionOutcome}。
 */
export function buildQueryCondition(model: ConditionDraftModel): FieldQueryCondition | null {
    return buildConditionOutcome(model).condition
}

/** 条件草案的本地校验问题（`ConditionForm` 的 `role=alert` 面据此成文）。 */
export type ConditionIssueCode = 'NUMBER' | 'DATE' | 'RANGE'

export interface ConditionIssue {
    fieldCode: string
    code: ConditionIssueCode
    /** 触发问题的值（BETWEEN 时为下限） */
    value: string
    /** BETWEEN 的上限（其余为空串） */
    value2: string
}

/** 数字文本判定（空串不算数字；与后端解析同口径的常见形态）。 */
function isNumberText(text: string): boolean {
    return text !== '' && Number.isFinite(Number(text))
}

/** 日期文本判定（表单的日期控件固定 `YYYY-MM-DD`）。 */
function isDateText(text: string): boolean {
    if (!/^\d{4}-\d{2}-\d{2}$/.test(text)) {
        return false
    }
    const date = new Date(`${text}T00:00:00Z`)
    return !Number.isNaN(date.getTime()) && date.toISOString().slice(0, 10) === text
}

/**
 * 条件草案的本地校验（**提交前**的判定点，页面侧 `role=alert` 的数据源）。
 *
 * 只覆盖后端会硬拒的三类：数值字段填非数字、日期字段格式不对、区间上下限倒置。
 * 空值不在这里报类型错 —— 值空 / IN 空由 {@link buildConditionOutcome} 判为 `invalid`
 * 并在提交前阻断（不是"未填即忽略"），本函数只报字段类型与区间问题。
 * 返回定位信息而非成文文案：文案走 i18n（双 locale），本函数保持无 UI 依赖。
 */
function validateNumberDraft(fieldCode: string, value: string, value2: string, issues: ConditionIssue[]): void {
    if ((value !== '' && !isNumberText(value)) || (value2 !== '' && !isNumberText(value2))) {
        issues.push({fieldCode, code: 'NUMBER', value, value2})
        return
    }
    if (value !== '' && value2 !== '' && Number(value) > Number(value2)) {
        issues.push({fieldCode, code: 'RANGE', value, value2})
    }
}

function validateDateDraft(fieldCode: string, value: string, value2: string, issues: ConditionIssue[]): void {
    if ((value !== '' && !isDateText(value)) || (value2 !== '' && !isDateText(value2))) {
        issues.push({fieldCode, code: 'DATE', value, value2})
        return
    }
    if (value !== '' && value2 !== '' && value > value2) {
        issues.push({fieldCode, code: 'RANGE', value, value2})
    }
}

export function validateDraftModel(
    model: ConditionDraftModel,
    fields: readonly ConfigField[]
): ConditionIssue[] {
    const byCode = new Map(fields.map((field) => [field.code, field]))
    const issues: ConditionIssue[] = []
    for (const [fieldCode, draft] of Object.entries(model.fields)) {
        const field = byCode.get(fieldCode)
        if (!field || !hasOperatorValueRequirement(draft.operator)) {
            continue
        }
        const value = draft.value.trim()
        const value2 = draft.operator === 'BETWEEN' ? draft.value2.trim() : ''
        if (value === '' && value2 === '') {
            continue
        }
        if (field.fieldType === 'NUMBER') {
            validateNumberDraft(fieldCode, value, value2, issues)
        } else if (field.fieldType === 'DATE') {
            validateDateDraft(fieldCode, value, value2, issues)
        }
    }
    return issues
}

/** 条件是否为空（空 = 导出全部）。 */
export function isConditionEmpty(condition: FieldQueryCondition | null | undefined): boolean {
    if (!condition) {
        return true
    }
    return (!condition.scopeKeys || condition.scopeKeys.length === 0)
        && (!condition.fields || condition.fields.length === 0)
}

/** 条件 JSON 字符串（数据浏览等 conditions 入参）。 */
export function stringifyCondition(condition: FieldQueryCondition | null): string {
    return JSON.stringify(condition ?? {})
}

/**
 * 条件 → **中文摘要**（送模型 / 诊断用）。
 *
 * <p>**界面不得再直接渲染本函数的返回值**（切 en 会出中文）。
 * 界面走 {@link conditionSummaryView} + {@link conditionSummaryText}（i18n code + args），
 * 本函数只保留给"给模型看的那一句"（送模型的串不随 UI 语言变）。
 */
export function conditionSummary(condition: FieldQueryCondition | null | undefined): string {
    const view = conditionSummaryView(condition)
    if (view.empty) {
        return '全部数据（无条件）'
    }
    const parts: string[] = []
    if (view.scopeKeys.length > 0) {
        parts.push(`范围 = ${view.scopeKeys.join('、')}`)
    }
    for (const field of view.fields) {
        const value = field.values.join('、')
        parts.push(`${field.fieldCode} ${operatorLabel(field.operator)}${value === '' ? '' : ` ${value}`}`)
    }
    return parts.join('；')
}

/** 操作符中文名（送模型/诊断用；界面用 {@link operatorLabelCode} + `t()`）。 */
export function operatorLabel(operator: ConditionOperator): string {
    const table: Record<ConditionOperator, string> = {
        EQ: '等于',
        NE: '不等于',
        CONTAINS: '包含',
        LIKE: '模糊匹配',
        STARTS_WITH: '以…开头',
        IN: '包含于',
        EMPTY: '为空',
        NOT_EMPTY: '不为空',
        GT: '大于',
        GTE: '大于等于',
        LT: '小于',
        LTE: '小于等于'
    }
    return table[operator] ?? operator
}

/** 操作符 → 界面 i18n code（`conditions.op.*`；未知算子回落通用档）。 */
export function operatorLabelCode(operator: DraftOperator): string {
    const table: Record<DraftOperator, string> = {
        EQ: 'conditions.op.eq',
        NE: 'conditions.op.ne',
        CONTAINS: 'conditions.op.contains',
        LIKE: 'conditions.op.like',
        STARTS_WITH: 'conditions.op.startsWith',
        IN: 'conditions.op.in',
        EMPTY: 'conditions.op.empty',
        NOT_EMPTY: 'conditions.op.notEmpty',
        GT: 'conditions.op.gt',
        GTE: 'conditions.op.gte',
        LT: 'conditions.op.lt',
        LTE: 'conditions.op.lte',
        BETWEEN: 'conditions.op.between'
    }
    return table[operator] ?? 'conditions.op.unknown'
}

/**
 * 条件摘要的**结构化视图**（无任何自然语言）：界面按当前语言渲染，见
 * {@link conditionSummaryText}。多值以数组给出，拼接（含分隔符）交给渲染层。
 */
export interface ConditionSummaryView {
    /** 无条件 = 全部数据 */
    empty: boolean
    /** 范围过滤键（GLOBAL 级配置通常为空） */
    scopeKeys: string[]
    fields: Array<{
        fieldCode: string
        operator: ConditionOperator
        /** 展示值（多值时**未拼接**，由 {@link conditionSummaryText} 用本地化分隔符拼） */
        values: string[]
    }>
}

/** 条件 → 结构化摘要视图（纯数据，无中文；界面/日志/测试都从这里取）。 */
export function conditionSummaryView(condition: FieldQueryCondition | null | undefined): ConditionSummaryView {
    if (isConditionEmpty(condition)) {
        return {empty: true, scopeKeys: [], fields: []}
    }
    const fields = (condition?.fields ?? []).map((field) => ({
        fieldCode: field.fieldCode,
        operator: field.operator,
        values: Array.isArray(field.value)
            ? field.value.map((item) => String(item))
            : field.value === undefined || field.value === null
                ? []
                : [String(field.value)]
    }))
    return {
        empty: false,
        scopeKeys: [...(condition?.scopeKeys ?? [])],
        fields
    }
}

/** 命名插值参数（与 `composables/useCopy.ts` 的 `CopyArgs` 同形，避免 types 反向依赖）。 */
export type ConditionTranslateArgs = Record<string, string | number>

/** 翻译出口签名（组件传 `useCopy().t`，脚本侧传 `translate`）。 */
export type ConditionTranslate = (key: string, args?: ConditionTranslateArgs) => string

/**
 * 结构化摘要 → 当前语言成文（**i18n code + args 唯一入口**）。
 *
 * <p>词条：`conditions.none` / `conditions.scope` / `conditions.field` / `conditions.fieldValue` /
 * `conditions.clauseJoin` / `conditions.valueJoin`；算子名走 `operatorLabelCode`。
 */
export function conditionSummaryText(view: ConditionSummaryView, t: ConditionTranslate): string {
    if (view.empty) {
        return t('conditions.none')
    }
    const valueJoin = t('conditions.valueJoin')
    const clauses: string[] = []
    if (view.scopeKeys.length > 0) {
        clauses.push(t('conditions.scope', {keys: view.scopeKeys.join(valueJoin)}))
    }
    for (const field of view.fields) {
        const operator = t(operatorLabelCode(field.operator))
        // 空串值（`EQ ""` / 多值里的空项）不参与展示：否则 `"{field} {op} {value}"` 会留一个
        // 尾随空格（并让"没有值"看起来像"值为空"）。全空 ⇒ 走无值词条。
        const shown = field.values.filter((value) => value !== '')
        if (shown.length === 0) {
            clauses.push(t('conditions.field', {field: field.fieldCode, op: operator}))
            continue
        }
        clauses.push(t('conditions.fieldValue', {
            field: field.fieldCode,
            op: operator,
            value: shown.join(valueJoin)
        }))
    }
    return clauses.join(t('conditions.clauseJoin'))
}

// ── 展示辅助 ─────────────────────────────────────────────────────────────────

/** 行数据按定义字段做中文标签展示（数据浏览页表头）。 */
export function displayFieldValue(field: ConfigField, value: unknown): string {
    if (value === null || value === undefined) {
        return ''
    }
    if (field.fieldType === 'ENUM') {
        const options = parseFieldOptions(field)
        const hit = options.find((option) => option.value === String(value))
        return hit ? hit.label : String(value)
    }
    if (field.fieldType === 'BOOLEAN') {
        return String(value).toLowerCase() === 'true' ? '是' : '否'
    }
    return String(value)
}

/** 两份草案的**内容**是否相同（scopeKeys + 逐字段草案）。 */
export function draftContentEqual(a: ConditionDraftModel, b: ConditionDraftModel): boolean {
    return JSON.stringify({scopeKeys: a.scopeKeys, fields: a.fields})
        === JSON.stringify({scopeKeys: b.scopeKeys, fields: b.fields})
}

