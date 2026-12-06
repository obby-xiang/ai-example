/**
 * 生成式表单 schema（GF-B / DC-15 `generative_form` 前端形态）。
 *
 * 契约来源：docs/evidence/GFa-生成式表单后端工具验证.md §2（白名单）与 §8（对接契约），
 * GF 优化批（G-A/G-C/G-D/G-E/G-F）在此之上补齐：结构化错误、校验最小集、联动五原语、
 * attachment 字段与 longText 变体。
 *
 * 后端 `GenerativeFormGuard` 已用闸门锁死合法 schema —— 前端这里只做**防御性兜底**：
 * parse 失败即视为"渲染器不可用"，由 store 带 `cancelled:true` 回灌收敛。
 * 但**取值约束**（纯空格算空 / 200 字硬顶 / longText 2000 / 字段≤20 / 选项≤50 / 命名格式 /
 * number·date·multi_select 的边界）与后端**同源同判据**：前端先校验，避免"前端放行、后端 400"。
 *
 * 安全边界：文案（title/label/placeholder/选项文本）一律文本插值渲染，永不 v-html；
 * 联动条件只做**数据比较**（固定 op 闭集），**永不执行表达式**；`format` 只接受命名枚举，
 * **不接受模型自带正则**（ReDoS 面不开放）。
 */

import { head } from 'lodash'

/** 字段类型白名单：GF 优化批后为七型（新增 attachment）。 */
export type FormFieldType = 'text' | 'number' | 'boolean' | 'date' | 'enum' | 'multi_select' | 'attachment'

/** 联动条件 op 闭集（与后端 `GenerativeFormRules.CONDITION_OPS` 同一份）。 */
export type FormConditionOp = 'eq' | 'in' | 'notIn' | 'empty' | 'notEmpty' | 'between'

/** 联动条件：始终是对象 + 固定 op，**不是表达式**。 */
export interface FormCondition {
  key: string
  op: FormConditionOp
  value?: unknown
  values?: unknown[]
}

/** 选项形态：只能是 `{value, label?}` 对象，不接受裸字符串。 */
export interface FormFieldOption {
  value: string
  label?: string
}

/** 选项级联：静态映射或后端注册数据源（`sourceId` 闭集，模型给 URL/脚本一律进不来）。 */
export interface FormOptionsFrom {
  dependsOn: string
  map?: Record<string, FormFieldOption[]>
  sourceId?: string
}

/** 默认值静态映射（联动原语⑤）。 */
export interface FormDefaultFrom {
  dependsOn: string
  map: Record<string, unknown>
}

/** 字段级白名单属性（与后端 `FIELD_ATTRIBUTES` 逐项对应）。 */
export interface FormFieldSpec {
  key: string
  label: string
  type: FormFieldType
  /** 静态必填（parse 后恒有值；字面量夹具可省略） */
  required?: boolean
  defaultValue?: unknown
  options?: FormFieldOption[]
  placeholder?: string
  variant?: 'longText' | 'radio'
  minLength?: number
  maxLength?: number
  format?: TextFormat
  min?: number | string
  max?: number | string
  step?: number
  integer?: boolean
  minItems?: number
  maxItems?: number
  visibleWhen?: FormCondition
  requiredWhen?: FormCondition
  disabledWhen?: FormCondition
  optionsFrom?: FormOptionsFrom
  defaultFrom?: FormDefaultFrom
  /** 可选的轻量分组标题；仅改变字段前的文本标题，不增加卡片或表单嵌套。 */
  sectionKey?: string
  sectionTitle?: string
  sectionHint?: string
  /**
   * 防御性解析标记：该字段的联动声明不可用（引用未声明字段 / 非法 op / 非对象形态）。
   * 处置口径 = **fail-closed**：字段按不可见处理（宁可少渲染，也不猜模型想表达什么）。
   * 正常路径不会出现（后端 schema 闸门会直接拒绝这类表单）。
   */
  linkageInvalid?: true
}

/** 表单级白名单属性（GFa §2.1：scenario 必填、fields 必填 1..20、purpose/title 可选）。 */
export interface FormSpec {
  scenario: string
  /** 表单用途（后端 `purpose`）：选择用途据此复用领域选择控件。 */
  purpose?: string
  title?: string
  fields: FormFieldSpec[]
}

/** 命名格式枚举（禁模型自带正则；与后端 `TEXT_FORMATS` 同源）。 */
export const TEXT_FORMATS = ['email', 'tel', 'url', 'idcard'] as const
export type TextFormat = (typeof TEXT_FORMATS)[number]

export const CONDITION_OPS: readonly FormConditionOp[] = ['eq', 'in', 'notIn', 'empty', 'notEmpty', 'between']

/** 选择用途：提交值可并列携带仅用于展示的定义快照。 */
export const SELECTION_FORM_PURPOSE = 'SELECT_DEFINITIONS'
/** 选择提交的展示快照键（不是表单字段，不参与业务校验）。 */
export const DEFINITION_DISPLAY_SNAPSHOT_KEY = 'definitionDisplaySnapshot'

/** 上限常量（与后端同名同值：前端先校验的上限来源）。 */
export const MAX_FORM_FIELDS = 20
export const MAX_FORM_OPTIONS = 50
export const MAX_TEXT_VALUE_CHARS = 200
export const MAX_LONGTEXT_VALUE_CHARS = 2000
/** 字段键形态（与后端 KEY_PATTERN 同口径）。 */
const KEY_PATTERN = /^[A-Za-z_][A-Za-z0-9_]{0,39}$/
const ATTACHMENT_ID_PATTERN = /^att_[A-Za-z0-9_-]{8,64}$/

const FIELD_TYPES: readonly FormFieldType[] = [
  'text',
  'number',
  'boolean',
  'date',
  'enum',
  'multi_select',
  'attachment'
]

/** 原型键黑名单：三者都能通过键名正则，赋到 `{}` 上会污染原型或无法取值；后端已同步拒绝（GenerativeFormRules.FORBIDDEN_FIELD_KEYS）。 */
const FORBIDDEN_FIELD_KEYS = new Set(['__proto__', 'constructor', 'prototype'])

/** 结构化取值问题（G-A）：key 归属字段、code 机器可读、message 人读兜底（渲染层优先按 code 查 i18n）。 */
export interface FormValueIssue {
  key: string
  code: string
  message: string
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return !!value && typeof value === 'object' && !Array.isArray(value)
}

function asString(value: unknown): string | null {
  return typeof value === 'string' ? value : null
}

function asFiniteNumber(value: unknown): number | null {
  return typeof value === 'number' && Number.isFinite(value) ? value : null
}

function asInt(value: unknown): number | undefined {
  return typeof value === 'number' && Number.isInteger(value) ? value : undefined
}

function parseOptions(raw: unknown): FormFieldOption[] | null {
  if (!Array.isArray(raw) || raw.length === 0 || raw.length > MAX_FORM_OPTIONS) {
    return null
  }
  const values = new Set<string>()
  const options: FormFieldOption[] = []
  for (const item of raw) {
    if (!isRecord(item) || typeof item.value !== 'string' || item.value === '') {
      return null
    }
    if (values.has(item.value)) {
      return null
    }
    values.add(item.value)
    options.push(typeof item.label === 'string' ? { value: item.value, label: item.label } : { value: item.value })
  }
  return options
}

function parseCondition(raw: unknown): FormCondition | null | undefined {
  if (raw === undefined) {
    return undefined
  }
  if (!isRecord(raw)) {
    return null
  }
  const key = asString(raw.key)
  const op = asString(raw.op) as FormConditionOp | null
  if (!key || !op || !(CONDITION_OPS as readonly string[]).includes(op)) {
    return null
  }
  if (op === 'eq') {
    if (!('value' in raw)) {
      return null
    }
    return { key, op, value: raw.value }
  }
  if (op === 'in' || op === 'notIn' || op === 'between') {
    if (!Array.isArray(raw.values) || raw.values.length === 0) {
      return null
    }
    if (op === 'between' && raw.values.length !== 2) {
      return null
    }
    return { key, op, values: raw.values }
  }
  return { key, op }
}

function parseOptionsFrom(raw: unknown): FormOptionsFrom | null | undefined {
  if (raw === undefined) {
    return undefined
  }
  if (!isRecord(raw)) {
    return null
  }
  const dependsOn = asString(raw.dependsOn)
  if (!dependsOn) {
    return null
  }
  if (raw.map !== undefined) {
    if (!isRecord(raw.map)) {
      return null
    }
    const map: Record<string, FormFieldOption[]> = {}
    for (const [parentValue, list] of Object.entries(raw.map)) {
      const options = parseOptions(list)
      if (options === null) {
        return null
      }
      map[parentValue] = options
    }
    return { dependsOn, map }
  }
  const sourceId = asString(raw.sourceId)
  if (!sourceId) {
    return null
  }
  return { dependsOn, sourceId }
}

function parseDefaultFrom(raw: unknown): FormDefaultFrom | null | undefined {
  if (raw === undefined) {
    return undefined
  }
  if (!isRecord(raw) || !isRecord(raw.map)) {
    return null
  }
  const dependsOn = asString(raw.dependsOn)
  if (!dependsOn) {
    return null
  }
  const map: Record<string, unknown> = {}
  for (const [parentValue, value] of Object.entries(raw.map)) {
    map[parentValue] = value
  }
  return { dependsOn, map }
}

function parseField(raw: unknown): FormFieldSpec | null {
  if (!isRecord(raw)) {
    return null
  }
  if (typeof raw.key !== 'string' || raw.key === '' || FORBIDDEN_FIELD_KEYS.has(raw.key)
    || typeof raw.label !== 'string' || raw.label === '') {
    return null
  }
  if (typeof raw.type !== 'string' || !(FIELD_TYPES as readonly string[]).includes(raw.type)) {
    return null
  }
  const type = raw.type as FormFieldType
  const field: FormFieldSpec = {
    key: raw.key,
    label: raw.label,
    type,
    required: raw.required === true
  }
  if (raw.defaultValue !== undefined && raw.defaultValue !== null) {
    field.defaultValue = raw.defaultValue
  }
  if (type === 'number' && raw.defaultValue !== undefined && raw.defaultValue !== null
    && (typeof raw.defaultValue !== 'string' || !isDecimalText(raw.defaultValue))) {
    return null
  }
  if (raw.placeholder !== undefined && typeof raw.placeholder === 'string') {
    field.placeholder = raw.placeholder
  }
  if (type === 'text' && raw.variant === 'longText') {
    field.variant = 'longText'
  }
  const minLength = asInt(raw.minLength)
  const maxLength = asInt(raw.maxLength)
  if (minLength !== undefined) {
    field.minLength = minLength
  }
  if (maxLength !== undefined) {
    field.maxLength = maxLength
  }
  if (typeof raw.format === 'string' && (TEXT_FORMATS as readonly string[]).includes(raw.format)) {
    field.format = raw.format as TextFormat
  }
  if (typeof raw.min === 'number' || typeof raw.min === 'string') {
    field.min = raw.min
  }
  if (typeof raw.max === 'number' || typeof raw.max === 'string') {
    field.max = raw.max
  }
  const step = asFiniteNumber(raw.step)
  if (step !== null) {
    field.step = step
  }
  if (typeof raw.integer === 'boolean') {
    field.integer = raw.integer
  }
  const minItems = asInt(raw.minItems)
  const maxItems = asInt(raw.maxItems)
  if (minItems !== undefined) {
    field.minItems = minItems
  }
  if (maxItems !== undefined) {
    field.maxItems = maxItems
  }
  if (type === 'enum' || type === 'multi_select') {
    if (raw.options !== undefined) {
      const options = parseOptions(raw.options)
      if (options === null) {
        return null
      }
      field.options = options
    }
    const optionsFrom = parseOptionsFrom(raw.optionsFrom)
    if (optionsFrom === null) {
      return null
    }
    if (optionsFrom) {
      field.optionsFrom = optionsFrom
    }
    if (field.options === undefined && field.optionsFrom === undefined) {
      return null
    }
  }
  const defaultFrom = parseDefaultFrom(raw.defaultFrom)
  if (defaultFrom === null) {
    return null
  }
  if (defaultFrom) {
    field.defaultFrom = defaultFrom
  }
  return field
}

/**
 * 防御性解析 `args.form`：任何不符白名单的形状一律返回 null（调用方走取消收敛）。
 * 只判"能不能安全渲染"，不重复后端闸门的强度校验；但**计数与上限**与后端同源
 * （字段 ≤20、选项 ≤50）—— 这些是前端先校验的硬边界。
 */
function parseFormFields(rawFields: unknown): FormFieldSpec[] | null {
  if (!Array.isArray(rawFields) || rawFields.length === 0 || rawFields.length > MAX_FORM_FIELDS) {
    return null
  }
  const keys = new Set<string>()
  const fields: FormFieldSpec[] = []
  for (const item of rawFields) {
    const field = parseField(item)
    if (field === null || keys.has(field.key) || !KEY_PATTERN.test(field.key)) {
      return null
    }
    keys.add(field.key)
    fields.push(field)
  }
  return fields
}

function applyFormLinkage(fields: FormFieldSpec[], rawFields: readonly unknown[]): void {
  const keys = new Set(fields.map((field) => field.key))
  for (let index = 0; index < fields.length; index++) {
    const field = fields[index] as FormFieldSpec
    const rawField = rawFields[index] as Record<string, unknown>
    let invalid = false
    for (const attr of ['visibleWhen', 'requiredWhen', 'disabledWhen'] as const) {
      const condition = parseCondition(rawField[attr])
      if (condition === null) {
        invalid = true
        continue
      }
      if (condition === undefined) {
        continue
      }
      if (!keys.has(condition.key) || condition.key === field.key) {
        invalid = true
        continue
      }
      field[attr] = condition
    }
    for (const attr of ['optionsFrom', 'defaultFrom'] as const) {
      const linkage = field[attr]
      if (linkage && (!keys.has(linkage.dependsOn) || linkage.dependsOn === field.key)) {
        invalid = true
      }
    }
    if (invalid) {
      field.linkageInvalid = true
    }
  }
}

/** 防御性解析 `args.form`：任何不符白名单的形状一律返回 null（调用方走取消收敛）。 */
export function parseFormSchema(raw: unknown): FormSpec | null {
  if (!isRecord(raw) || typeof raw.scenario !== 'string' || raw.scenario === '') {
    return null
  }
  if (raw.title !== undefined && typeof raw.title !== 'string') {
    return null
  }
  const fields = parseFormFields(raw.fields)
  if (fields === null) {
    return null
  }
  applyFormLinkage(fields, raw.fields as unknown[])
  if (fields.some((field) => hasUnreachableRequiredOptions(field, fields))) {
    return null
  }
  return {
    scenario: raw.scenario,
    ...(typeof raw.purpose === 'string' && raw.purpose !== '' ? { purpose: raw.purpose } : {}),
    ...(typeof raw.title === 'string' && raw.title !== '' ? { title: raw.title } : {}),
    fields
  }
}

/**
 * 必填选择题的可选项可达性（AR-07 / Task 7）：静态 `options` 已由 {@link parseOptions} 保证非空；
 * 选项级联的 `map` 还必须**覆盖父枚举的每个取值** —— 缺一个分支，用户切到那个父值时这一格就没有
 * 任何可选项，必填永远填不出来（不是校验失败，而是控件里根本没有东西可选）。
 *
 * <p>判不了就不猜：父值不是"静态可枚举的 enum"（自身来自数据源 / 多选 / 非选项型）时一律放行，
 * 数据源分支的空集留给运行期判据（`checkFormIssues` 的必填/选项校验）。
 */
function hasUnreachableRequiredOptions(field: FormFieldSpec, fields: readonly FormFieldSpec[]): boolean {
  if (field.required !== true || (field.type !== 'enum' && field.type !== 'multi_select')) {
    return false
  }
  const map = field.optionsFrom?.map
  if (!map) {
    return false
  }
  const parent = fields.find((candidate) => candidate.key === field.optionsFrom?.dependsOn)
  if (!parent || parent.type !== 'enum' || !parent.options) {
    return false
  }
  return parent.options.some((option) => {
    const branch = map[option.value]
    return !branch || branch.length === 0
  })
}

/**
 * 按 schema 建初始值模型：defaultValue 类型相符才采用，否则给类型空值。
 * （boolean 无"空"态，落 false —— 后端 boolean 必填语义即"必须有一个布尔值"。）
 */
export function buildInitialValues(spec: FormSpec): Record<string, unknown> {
  // Object.create(null) 双保险：即使未来黑名单漏放，畸形键也改写不了原型
  const model = Object.create(null) as Record<string, unknown>
  for (const field of spec.fields) {
    model[field.key] = initialValueOf(field)
  }
  return model
}

function initialValueOf(field: FormFieldSpec): unknown {
  const candidate = field.defaultValue
  switch (field.type) {
    case 'text':
      return typeof candidate === 'string' ? candidate : ''
    case 'number':
      return typeof candidate === 'string' && isDecimalText(candidate) ? candidate : undefined
    case 'boolean':
      return typeof candidate === 'boolean' ? candidate : false
    case 'date':
      return typeof candidate === 'string' ? candidate : ''
    // enum 的初值必须落在合法枚举内 ——
    // defaultValue 缺省 / 非法（不在 options 内）时取**首个选项**，不再回落空串。
    case 'enum':
      if (field.variant === 'radio') {
        return candidate === '' || (typeof candidate === 'string' && isInOptions(field, candidate)) ? candidate : ''
      }
      if (typeof candidate === 'string' && isInOptions(field, candidate)) {
        return candidate
      }
      return head(field.options)?.value ?? ''
    case 'multi_select':
      return Array.isArray(candidate)
        ? candidate.filter((item): item is string => typeof item === 'string' && isInOptions(field, item))
        : []
    // attachment：值只能由用户上传产生（fileId），模型给的 defaultValue 一律忽略
    case 'attachment':
      return ''
  }
}

function isInOptions(field: FormFieldSpec, value: string): boolean {
  return (field.options ?? []).some((option) => option.value === value)
}

const DATE_PATTERN = /^\d{4}-\d{2}-\d{2}$/

function isFilled(value: unknown): boolean {
  if (value === undefined || value === null || value === '') {
    return false
  }
  if (typeof value === 'string') {
    return value.trim() !== ''
  }
  return !Array.isArray(value) || value.length > 0
}

// ── 联动求值（纯数据比较，永不执行表达式） ────────────────────────────────

function comparable(value: unknown): string | number | boolean | null {
  if (value === undefined || value === null) {
    return null
  }
  if (typeof value === 'string' || typeof value === 'number' || typeof value === 'boolean') {
    return value
  }
  return null
}

function isEmptyValue(value: unknown): boolean {
  if (value === undefined || value === null) {
    return true
  }
  if (typeof value === 'string') {
    return value.trim() === ''
  }
  return Array.isArray(value) && value.length === 0
}

function numericOperand(value: unknown): DecimalValue | null {
  if (typeof value === 'number' && Number.isFinite(value)) {
    return decimalOf(String(value))
  }
  return typeof value === 'string' ? decimalOf(value) : null
}

function isEqualValue(actual: unknown, expected: unknown): boolean {
  const left = comparable(actual)
  const right = comparable(expected)
  if (left === null || right === null) {
    return false
  }
  const leftNumber = numericOperand(left)
  const rightNumber = numericOperand(right)
  if (leftNumber !== null && rightNumber !== null) {
    return compareDecimal(leftNumber, rightNumber) === 0
  }
  return String(left) === String(right)
}

/** 条件求值（op 闭集；未知 op 恒 false）。 */
export function isConditionTrue(condition: FormCondition | undefined, values: Record<string, unknown>): boolean {
  if (!condition) {
    return false
  }
  const actual = values[condition.key]
  switch (condition.op) {
    case 'empty':
      return isEmptyValue(actual)
    case 'notEmpty':
      return !isEmptyValue(actual)
    case 'eq':
      return isEqualValue(actual, condition.value)
    case 'in':
      return (condition.values ?? []).some((item) => isEqualValue(actual, item))
    case 'notIn':
      return !(condition.values ?? []).some((item) => isEqualValue(actual, item))
    case 'between': {
      const [low, high] = condition.values ?? []
      const actualNumber = numericOperand(actual)
      const lowNumber = numericOperand(low)
      const highNumber = numericOperand(high)
      if (actualNumber !== null && lowNumber !== null && highNumber !== null) {
        return compareDecimal(actualNumber, lowNumber) >= 0 && compareDecimal(actualNumber, highNumber) <= 0
      }
      const text = comparable(actual)
      if (text === null) {
        return false
      }
      return String(text) >= String(low ?? '') && String(text) <= String(high ?? '')
    }
    default:
      return false
  }
}

/** 显隐联动：联动声明不可用（fail-closed）或有 visibleWhen 未成立 ⇒ 不渲染。 */
export function isFieldVisible(field: FormFieldSpec, values: Record<string, unknown>): boolean {
  if (field.linkageInvalid === true) {
    return false
  }
  return field.visibleWhen === undefined || isConditionTrue(field.visibleWhen, values)
}

/** 必填联动：静态 required 或 requiredWhen 成立。 */
export function isFieldRequired(field: FormFieldSpec, values: Record<string, unknown>): boolean {
  return field.required === true || isConditionTrue(field.requiredWhen, values)
}

/** 禁用联动：disabledWhen 成立 ⇒ 只读（值保留、不参与修改）。 */
export function isFieldDisabled(field: FormFieldSpec, values: Record<string, unknown>): boolean {
  return isConditionTrue(field.disabledWhen, values)
}

export const EMPTY_FORM_FIELD_OPTIONS: readonly FormFieldOption[] = Object.freeze([])

/**
 * 解析字段当前可见的选项：静态 options → optionsFrom.map 的父值分支 → 外部数据源结果。
 * `external` 按**字段 key** 提供（组件取到 sourceId 的分支后回填；数据源闭集由后端把关）。
 *
 * 解析不出选项时返回**共享空数组**（渲染口径：控件只剩占位项）。
 */
export function resolveFieldOptions(
  field: FormFieldSpec,
  values: Record<string, unknown>,
  external?: Record<string, readonly FormFieldOption[]>
): readonly FormFieldOption[] {
  return resolvableOptions(field, values, external) ?? EMPTY_FORM_FIELD_OPTIONS
}

/**
 * 与 {@link resolveFieldOptions} 同源，但**区分"空集"与"无法枚举"**：
 * - 能枚举的选项源（静态 options / optionsFrom.map）解析不出选项时返回空数组 ——
 *   级联语义：父值没选、或父值没有对应分支，子选项就不存在，提交任何值都是"不在选项内"；
 * - 规则层无法枚举的选项源（optionsFrom.sourceId，选项在后端数据源里、还没取到）返回 null ——
 *   调用方据此**跳过**成员校验（与后端 `GenerativeFormRules.runtimeOptionValues` 同口径）。
 *
 * 两者混用会让"空集"被当成"不用校验"，级联子值就能任意通过。
 */
function resolvableOptions(
  field: FormFieldSpec,
  values: Record<string, unknown>,
  external?: Record<string, readonly FormFieldOption[]>
): readonly FormFieldOption[] | null {
  if (field.options) {
    return field.options
  }
  const resolved = external?.[field.key]
  if (resolved && resolved.length > 0) {
    return resolved
  }
  if (field.optionsFrom?.sourceId) {
    return null
  }
  const from = field.optionsFrom
  if (!from?.map) {
    return null
  }
  const parentValue = values[from.dependsOn]
  if (parentValue === undefined || parentValue === null || parentValue === '') {
    return EMPTY_FORM_FIELD_OPTIONS
  }
  return from.map[String(parentValue)] ?? EMPTY_FORM_FIELD_OPTIONS
}

/**
 * 默认值联动（原语⑤）：父值变化时套用静态映射。
 * 已"被用户碰过"的字段不覆盖（`touched` 由渲染层维护）；返回新对象（不原地改）。
 */
export function applyDefaultFrom(
  spec: FormSpec,
  values: Record<string, unknown>,
  changedKey: string,
  options: { touched?: ReadonlySet<string> } = {}
): Record<string, unknown> {
  const next = { ...values }
  for (const field of spec.fields) {
    const from = field.defaultFrom
    if (!from || from.dependsOn !== changedKey || options.touched?.has(field.key)) {
      continue
    }
    const parentValue = next[changedKey]
    if (parentValue === undefined || parentValue === null) {
      continue
    }
    const mapped = from.map[String(parentValue)]
    if (mapped !== undefined) {
      next[field.key] = mapped
    }
  }
  return next
}

// ── 级联裁剪（父值变化后清掉不再合法的子值） ──────────────────────────────

/**
 * 级联裁剪（I2）：父值变化后，把依赖它的子字段里"按新的可解析选项已经不合法"的值清掉。
 *
 * <p>为什么必须有：多选的复选框只渲染**当前**选项（`FormRenderer` 的 `optionsOf`），父值一改成
 * 没有对应分支的值，整组复选框就消失了，而模型里仍留着旧值 ⇒ 提交被判
 * `VALUE_OUT_OF_OPTIONS`，用户既无法取消勾选、也无法重交（只能把父值改回去或重开卡片）。
 * enum 靠空白占位项能人工清空，但同一条判据一并裁掉 —— 否则控件显示"未选"、模型仍带旧值，
 * 提交仍被拒（显示与提交两套状态）。
 *
 * <p>口径：
 * - 只碰**选项级联**字段（`optionsFrom.dependsOn`），且只清"不再合法"的值；
 * - enum ⇒ `''`（未选）；multi_select ⇒ 保留仍合法的子集（子集为空即 `[]`）；
 * - 无法枚举的选项源（`optionsFrom.sourceId` 且外部选项还没取到）不动 —— 判不了就不猜；
 * - 值未变就不下探它的下游（它的分支键没变，下游不受影响）；值变了才继续递归（A→B→C）。
 *
 * 纯函数：返回新对象，不原地改；`values` 里应已带上本次父值的新值。
 */
export function pruneCascadeValues(
  spec: FormSpec,
  values: Record<string, unknown>,
  changedKey: string
): Record<string, unknown> {
  const next = { ...values }
  const queue: string[] = [changedKey]
  const visited = new Set<string>([changedKey])
  while (queue.length > 0) {
    const parent = queue.shift() as string
    for (const field of spec.fields) {
      if (field.optionsFrom?.dependsOn !== parent || visited.has(field.key)) {
        continue
      }
      const current = next[field.key]
      const pruned = prunedCascadeValue(field, current, next)
      if (isSameValue(pruned, current)) {
        continue
      }
      next[field.key] = pruned
      visited.add(field.key)
      queue.push(field.key)
    }
  }
  return next
}

/** 单个级联字段的值裁剪：不合法 ⇒ 清空；合法或无法判定 ⇒ 原样返回。 */
function prunedCascadeValue(
  field: FormFieldSpec,
  value: unknown,
  values: Record<string, unknown>
): unknown {
  if (field.type !== 'enum' && field.type !== 'multi_select') {
    return value
  }
  if (!isFilled(value)) {
    return value
  }
  const options = resolvableOptions(field, values)
  if (options === null) {
    return value
  }
  const allowed = new Set(options.map((option) => option.value))
  if (field.type === 'enum') {
    return typeof value === 'string' && allowed.has(value) ? value : ''
  }
  if (!Array.isArray(value)) {
    return value
  }
  return value.filter((item): item is string => typeof item === 'string' && allowed.has(item))
}

function isSameValue(left: unknown, right: unknown): boolean {
  if (!Array.isArray(left) || !Array.isArray(right)) {
    return left === right
  }
  return left.length === right.length && left.every((item, index) => item === right[index])
}

/**
 * 级联清值的**一次性告知**（AR-07 / Task 7 Step 1「父值变化清值有提示」）：
 * 返回本次父值变化后被清空的级联字段（按 schema 顺序）。
 *
 * <p>口径：只认"原来有值、现在空了"的选项级联字段 —— 原本就空的字段不算被清（否则提示会
 * 在每次改父值时刷出一条与用户无关的说明）。渲染层把这份清单聚成**一句**提示，
 * 不逐字段弹条：一次改动最多一条说明。
 *
 * <p>纯函数：只读入参，不写模型。
 */
export function clearedCascadeFields(
  spec: FormSpec,
  before: Record<string, unknown>,
  after: Record<string, unknown>
): FormFieldSpec[] {
  const cleared: FormFieldSpec[] = []
  for (const field of spec.fields) {
    if (field.type !== 'enum' && field.type !== 'multi_select') {
      continue
    }
    if (!field.optionsFrom?.dependsOn) {
      continue
    }
    if (!isFilled(before[field.key]) || isFilled(after[field.key])) {
      continue
    }
    cleared.push(field)
  }
  return cleared
}

// ── 取值校验（与后端同源判据） ─────────────────────────────────────────────

const EMAIL_PATTERN = /^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}$/
const TEL_PATTERN = /^\+?[0-9][0-9\s\-()]{5,19}$/
const URL_PATTERN = /^https?:\/\/[^\s]+$/
const IDCARD_PATTERN = /^(\d{15}|\d{17}[\dXx])$/

function isFormatMatch(format: TextFormat, text: string): boolean {
  switch (format) {
    case 'email':
      return EMAIL_PATTERN.test(text)
    case 'tel':
      return TEL_PATTERN.test(text)
    case 'url':
      return URL_PATTERN.test(text)
    case 'idcard':
      return IDCARD_PATTERN.test(text)
    default:
      return true
  }
}

function textLimitOf(field: FormFieldSpec): number {
  return field.variant === 'longText' ? MAX_LONGTEXT_VALUE_CHARS : MAX_TEXT_VALUE_CHARS
}

function isIsoDate(value: string): boolean {
  return DATE_PATTERN.test(value) && !Number.isNaN(Date.parse(value))
}

const DECIMAL_TEXT = /^-?\d+(?:\.\d+)?$/

interface DecimalValue {
  negative: boolean
  digits: bigint
  scale: number
}

/** 十进制字符串 → 精确整数表示（不做 Number 转换；18 位整数逐字保留）。 */
function decimalOf(text: string): DecimalValue | null {
  const trimmed = text.trim()
  if (!DECIMAL_TEXT.test(trimmed)) {
    return null
  }
  const negative = trimmed.startsWith('-')
  const body = negative ? trimmed.slice(1) : trimmed
  const [whole, fraction = ''] = body.split('.')
  const digits = BigInt(`${whole}${fraction}`)
  return {negative: negative && digits !== 0n, digits, scale: fraction.length}
}

export function isDecimalText(text: string): boolean {
  return decimalOf(text) !== null
}

function decimalPow(exp: number): bigint {
  return 10n ** BigInt(exp)
}

function decimalAtScale(value: DecimalValue, scale: number): bigint {
  const scaled = value.digits * decimalPow(scale - value.scale)
  return value.negative ? -scaled : scaled
}

function compareDecimal(left: DecimalValue, right: DecimalValue): number {
  const scale = Math.max(left.scale, right.scale)
  const a = decimalAtScale(left, scale)
  const b = decimalAtScale(right, scale)
  return a === b ? 0 : a < b ? -1 : 1
}

function isDecimalInteger(value: DecimalValue): boolean {
  return value.digits % decimalPow(value.scale) === 0n
}

function isNumberOutOfRange(field: FormFieldSpec, value: DecimalValue): boolean {
  const min = typeof field.min === 'number' ? decimalOf(String(field.min)) : null
  const max = typeof field.max === 'number' ? decimalOf(String(field.max)) : null
  return (min !== null && compareDecimal(value, min) < 0)
    || (max !== null && compareDecimal(value, max) > 0)
}

function isDateOutOfRange(field: FormFieldSpec, value: string): boolean {
  const min = typeof field.min === 'string' ? field.min : undefined
  const max = typeof field.max === 'string' ? field.max : undefined
  return (min !== undefined && value < min) || (max !== undefined && value > max)
}

function hasStepMismatch(field: FormFieldSpec, value: DecimalValue): boolean {
  if (field.step === undefined || field.step <= 0) {
    return false
  }
  const step = decimalOf(String(field.step))
  if (step === null || step.digits === 0n) {
    return false
  }
  const base = typeof field.min === 'number' ? decimalOf(String(field.min)) : null
  const scale = Math.max(value.scale, step.scale, base?.scale ?? 0)
  const diff = decimalAtScale(value, scale) - decimalAtScale(base ?? {negative: false, digits: 0n, scale}, scale)
  return diff % decimalAtScale(step, scale) !== 0n
}

/**
 * 提交前的结构化复核（防御性兜底，不替代后端闸门）。
 * 返回 {key, code, message} 清单；message 是中文兜底，渲染层优先按 code 取 i18n 文案。
 */
export function checkFormIssues(spec: FormSpec, values: Record<string, unknown>): FormValueIssue[] {
  const issues: FormValueIssue[] = []
  const knownKeys = new Set(spec.fields.map((field) => field.key))
  if (spec.purpose === SELECTION_FORM_PURPOSE) {
    // 展示元数据与 defCodes 并列提交，只做展示；业务校验仍只认 defCodes。
    knownKeys.add(DEFINITION_DISPLAY_SNAPSHOT_KEY)
  }
  for (const key of Object.keys(values)) {
    if (!knownKeys.has(key)) {
      issues.push({ key, code: 'RESULT_UNKNOWN_FIELD', message: `存在 schema 之外的字段：${key}` })
    }
  }
  for (const field of spec.fields) {
    if (!isFieldVisible(field, values)) {
      continue
    }
    const value = values[field.key]
    const required = isFieldRequired(field, values)
    if (!isFilled(value)) {
      if (required) {
        issues.push({
          key: field.key,
          code: 'VALUE_REQUIRED_MISSING',
          message: `「${field.label}」为必填项`
        })
      }
      continue
    }
    issues.push(...fieldValueIssues(field, value, values))
  }
  return issues
}

function fieldValueIssues(
  field: FormFieldSpec,
  value: unknown,
  values: Record<string, unknown>
): FormValueIssue[] {
  const issues: FormValueIssue[] = []
  const push = (code: string, message: string): void => {
    issues.push({ key: field.key, code, message })
  }
  switch (field.type) {
    case 'text': {
      if (typeof value !== 'string') {
        push('VALUE_TYPE_MISMATCH', `「${field.label}」应为文本`)
        break
      }
      const limit = textLimitOf(field)
      if (value.length > limit) {
        push('VALUE_TOO_LONG', `「${field.label}」过长：${value.length} 字符（上限 ${limit}）`)
      }
      if (field.minLength !== undefined && value.length < field.minLength) {
        push('VALUE_TOO_SHORT', `「${field.label}」过短：${value.length} 字符（下限 ${field.minLength}）`)
      }
      if (field.maxLength !== undefined && value.length > field.maxLength) {
        push('VALUE_TOO_LONG', `「${field.label}」过长：${value.length} 字符（上限 ${field.maxLength}）`)
      }
      if (field.format && !isFormatMatch(field.format, value)) {
        push('VALUE_FORMAT_MISMATCH', `「${field.label}」不符合 ${field.format} 格式`)
      }
      break
    }
    case 'number': {
      if (typeof value !== 'string') {
        push('VALUE_TYPE_MISMATCH', `「${field.label}」应为十进制数字符串`)
        break
      }
      const decimal = decimalOf(value)
      if (decimal === null) {
        push('VALUE_TYPE_MISMATCH', `「${field.label}」应为十进制数字符串（实际 ${value}）`)
        break
      }
      if (isNumberOutOfRange(field, decimal)) {
        push('VALUE_OUT_OF_RANGE', `「${field.label}」超出范围：${value}`)
      }
      if (hasStepMismatch(field, decimal)) {
        push('VALUE_STEP_MISMATCH', `「${field.label}」必须按步长 ${field.step} 取值（实际 ${value}）`)
      }
      if (field.integer === true && !isDecimalInteger(decimal)) {
        push('VALUE_NOT_INTEGER', `「${field.label}」必须是整数（实际 ${value}）`)
      }
      break
    }
    case 'boolean': {
      if (typeof value !== 'boolean') {
        push('VALUE_TYPE_MISMATCH', `「${field.label}」应为布尔值`)
      }
      break
    }
    case 'date': {
      if (typeof value !== 'string' || !isIsoDate(value)) {
        push('VALUE_TYPE_MISMATCH', `「${field.label}」应为 yyyy-MM-dd 格式的合法日期`)
        break
      }
      if (isDateOutOfRange(field, value)) {
        push('VALUE_OUT_OF_RANGE', `「${field.label}」超出日期范围：${value}`)
      }
      break
    }
    case 'enum': {
      const options = resolvableOptions(field, values)
      if (typeof value !== 'string') {
        push('VALUE_TYPE_MISMATCH', `「${field.label}」应为单选值`)
      } else if (options !== null && !options.some((option) => option.value === value)) {
        push('VALUE_OUT_OF_OPTIONS', `「${field.label}」的取值不在选项内`)
      }
      break
    }
    case 'multi_select': {
      const options = resolvableOptions(field, values)
      if (!Array.isArray(value) || value.some((item) => typeof item !== 'string')) {
        push('VALUE_TYPE_MISMATCH', `「${field.label}」应为多选值数组`)
        break
      }
      const list = value as string[]
      if (options !== null && list.some((item) => !options.some((option) => option.value === item))) {
        push('VALUE_OUT_OF_OPTIONS', `「${field.label}」的取值应在选项内`)
      }
      if (new Set(list).size !== list.length) {
        push('VALUE_DUPLICATE', `「${field.label}」的取值不得重复`)
      }
      if (field.minItems !== undefined && list.length < field.minItems) {
        push('VALUE_TOO_FEW_ITEMS', `「${field.label}」至少选 ${field.minItems} 项（实际 ${list.length}）`)
      }
      if (field.maxItems !== undefined && list.length > field.maxItems) {
        push('VALUE_TOO_MANY_ITEMS', `「${field.label}」最多选 ${field.maxItems} 项（实际 ${list.length}）`)
      }
      break
    }
    case 'attachment': {
      if (typeof value !== 'string') {
        push('VALUE_TYPE_MISMATCH', `「${field.label}」应为附件 fileId`)
      } else if (!ATTACHMENT_ID_PATTERN.test(value)) {
        push('VALUE_ATTACHMENT_ID_INVALID', `「${field.label}」的值不是有效的附件 fileId`)
      }
      break
    }
  }
  return issues
}

/**
 * 提交前的客户端复核（兼容形态）：返回人读问题清单（空数组 = 通过）。
 * 新代码请用 {@link checkFormIssues}（按 key/code 点亮字段）。
 */
export function checkFormValues(spec: FormSpec, values: Record<string, unknown>): string[] {
  return checkFormIssues(spec, values).map((issue) => issue.message)
}

/**
 * 提交值投影：只保留可见字段（隐藏字段不进回灌，与后端"隐藏不校验"同口径）。
 *
 * <p>L-77（真机 E2E 批② HGTA 域）：**可选字段的空串 = 未填，不提交**。
 * 与本地校验同口径（`checkFormIssues` 对空值只判「必填缺失」、不算格式错），
 * 否则「表单侧认为没填、照常提交」与「后端按类型校验空串」两侧打架：
 * `filter` 场景的可选日期留空被提交成 `""` ⇒ 后端判 `VALUE_TYPE_MISMATCH` 400。
 * 裁定修法 = **前端丢弃空串可选值**（后端不改）。必填字段的空值走本地校验拦截，不会走到这里。
 */
export function visibleValues(spec: FormSpec, values: Record<string, unknown>): Record<string, unknown> {
  const out: Record<string, unknown> = {}
  for (const field of spec.fields) {
    if (!isFieldVisible(field, values)) {
      continue
    }
    const value = values[field.key]
    if (value === '' && !isFieldRequired(field, values)) {
      // 可选且未填：不提交该键（"没填"不等于"填了空"）
      continue
    }
    out[field.key] = value
  }
  return out
}

/**
 * 不可重试的错误码（G-A：`code 决定是否可重试`）。
 *
 * <p>这些码表达"这张表已经没救了"：schema 不可用 / 参数形态错 —— 再点提交只会得到同一个拒绝。
 * 其余码（值不合法、类型不符、附件过期/被消费）都意味着"改对后可以重发"，表单保持可编辑。
 */
const NON_RETRYABLE_CODES = new Set([
  'FORM_SCHEMA_REJECTED',
  'RESULT_SCHEMA_UNAVAILABLE',
  'ARG_NOT_OBJECT',
  'ARG_EXTRA_KEY',
  'ARG_MISSING_FORM',
  'FORM_NOT_OBJECT',
  'FORM_FIELDS_MISSING',
  'FORM_FIELDS_NOT_ARRAY',
  'FORM_FIELDS_EMPTY'
])

/** 该错误码是否允许"改对后重试"（未知码按可重试处理：宁可让用户再试，也不无路可走）。 */
export function isRetryableIssue(code: string): boolean {
  return !NON_RETRYABLE_CODES.has(code)
}
