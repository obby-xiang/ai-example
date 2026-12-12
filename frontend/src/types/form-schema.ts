/**
 * 表单 schema：生成式表单只保留“配置选择”契约；同一份字段模型仍供固定筛选共享渲染使用。
 *
 * 生成式表单：`purpose=SELECT_DEFINITIONS`，恰好一个 `defCodes/multi_select/required=true` 字段，
 * `options` 为当次完整目录，`defaultValue` 是其非重复子集。
 * 固定筛选复用 `FormSpec` 的 text / enum（radio）/ multi_select / tax-units / sections 字段；
 * 它由 `utils/export-filter-form.ts` 直接构造，不经过生成式表单解析。
 *
 * 安全边界：文案一律文本插值渲染，永不 v-html；选项只做成员比较，不执行表达式。
 */

import { head, isEmpty, isArray, isBoolean, isNil, isObjectLike, isPlainObject, isString, size, trim, uniq } from 'lodash'

/** 共享渲染支持的字段类型（生成式表单只使用 multi_select）。 */
export type FormFieldType = 'text' | 'enum' | 'multi_select'

/** 选项形态：只能是 `{value, label?}` 对象，不接受裸字符串。 */
export interface FormFieldOption {
  value: string
  label?: string
}

/** 固定筛选的本地数据源标识；生成式表单不使用。 */
export interface FormOptionsFrom {
  sourceId: string
}

/** 字段级白名单属性（固定筛选与选择卡共用）。 */
export interface FormFieldSpec {
  key: string
  label: string
  type: FormFieldType
  required?: boolean
  defaultValue?: unknown
  options?: FormFieldOption[]
  optionsFrom?: FormOptionsFrom
  /** 固定筛选的单选变体；生成式表单不使用。 */
  variant?: 'radio'
  /** 可选的轻量分组标题；仅改变字段前的文本标题，不增加卡片或表单嵌套。 */
  sectionKey?: string
  sectionTitle?: string
  sectionHint?: string
}

/** 表单级属性：选择卡带 purpose/title；固定筛选只带 fields。 */
export interface FormSpec {
  purpose?: string
  title?: string
  fields: FormFieldSpec[]
}

/** 选择用途：提交值可并列携带仅用于展示的定义快照。 */
export const SELECTION_FORM_PURPOSE = 'SELECT_DEFINITIONS'
/** 选择提交的展示快照键（不是表单字段，不参与业务校验）。 */
export const DEFINITION_DISPLAY_SNAPSHOT_KEY = 'definitionDisplaySnapshot'

/** 固定筛选 text 控件的本地长度上限（与既有渲染口径一致）。 */
export const MAX_TEXT_VALUE_CHARS = 200

/** 生成式表单唯一字段键。 */
export const SELECTION_FIELD_KEY = 'defCodes'

const KEY_PATTERN = /^[A-Za-z_][A-Za-z0-9_]{0,39}$/
const FORBIDDEN_FIELD_KEYS = new Set(['__proto__', 'constructor', 'prototype'])
const FORM_KEYS = new Set(['purpose', 'title', 'fields'])
const FIELD_KEYS = new Set(['key', 'label', 'type', 'required', 'options', 'defaultValue'])

/** 结构化取值问题：key 归属字段、code 机器可读、message 人读兜底。 */
export interface FormValueIssue {
  key: string
  code: string
  message: string
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return isPlainObject(value)
}

function parseOptions(raw: unknown): FormFieldOption[] | null {
  if (!isArray(raw) || isEmpty(raw)) {
    return null
  }
  const values = new Set<string>()
  const options: FormFieldOption[] = []
  for (const item of raw) {
    if (!isRecord(item) || !isString(item.value) || isObjectLike(item.value) || isEmpty(item.value)) {
      return null
    }
    if (values.has(item.value)) {
      return null
    }
    values.add(item.value)
    options.push(isString(item.label) && !isObjectLike(item.label) ? { value: item.value, label: item.label } : { value: item.value })
  }
  return options
}

function parseSelectionField(raw: unknown): FormFieldSpec | null {
  if (!isRecord(raw) || Object.keys(raw).some((key) => !FIELD_KEYS.has(key))) {
    return null
  }
  if (raw.key !== SELECTION_FIELD_KEY || raw.type !== 'multi_select' || !(isBoolean(raw.required) && raw.required)) {
    return null
  }
  if (!isString(raw.label) || isObjectLike(raw.label) || isEmpty(raw.label)) {
    return null
  }
  const options = parseOptions(raw.options)
  if (options === null) {
    return null
  }
  const field: FormFieldSpec = {
    key: SELECTION_FIELD_KEY,
    label: raw.label,
    type: 'multi_select',
    required: true,
    options
  }
  const defaultValue = parseSelectionDefault(raw.defaultValue, options)
  if (defaultValue === null) {
    return null
  }
  if (defaultValue !== undefined) {
    field.defaultValue = defaultValue
  }
  return field
}

/** defaultValue 必须是非重复的选项子集；`[]` 是合法的“明确空集”。 */
function parseSelectionDefault(raw: unknown, options: readonly FormFieldOption[]): string[] | null | undefined {
  if (raw === undefined) {
    return undefined
  }
  if (!isArray(raw)) {
    return null
  }
  const allowed = new Set(options.map((option) => option.value))
  const values: string[] = []
  const seen = new Set<string>()
  for (const item of raw) {
    if (!isString(item) || isObjectLike(item) || !allowed.has(item) || seen.has(item)) {
      return null
    }
    seen.add(item)
    values.push(item)
  }
  return values
}

/**
 * 防御性解析 `args.form`：只接受当前唯一的配置选择契约；任何不符形状返回 null。
 * 合法性由后端闸门最终裁决，前端只避免渲染一张注定不可用的卡。
 */
export function parseFormSchema(raw: unknown): FormSpec | null {
  if (!isRecord(raw) || Object.keys(raw).some((key) => !FORM_KEYS.has(key))) {
    return null
  }
  if (raw.purpose !== SELECTION_FORM_PURPOSE) {
    return null
  }
  if (raw.title !== undefined && (!isString(raw.title) || isObjectLike(raw.title))) {
    return null
  }
  if (!isArray(raw.fields) || size(raw.fields) !== 1) {
    return null
  }
  const field = parseSelectionField(head(raw.fields))
  if (field === null || !KEY_PATTERN.test(field.key) || FORBIDDEN_FIELD_KEYS.has(field.key)) {
    return null
  }
  return {
    purpose: SELECTION_FORM_PURPOSE,
    ...(isString(raw.title) && !isObjectLike(raw.title) && !isEmpty(raw.title) ? { title: raw.title } : {}),
    fields: [field]
  }
}

/** 按 schema 建初始值模型：defaultValue 类型相符才采用，否则给类型空值。 */
export function buildInitialValues(spec: FormSpec): Record<string, unknown> {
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
      return isString(candidate) && !isObjectLike(candidate) ? candidate : ''
    case 'enum':
      if (field.variant === 'radio') {
        return isString(candidate) && !isObjectLike(candidate) && (isEmpty(candidate) || isInOptions(field, candidate)) ? candidate : ''
      }
      if (isString(candidate) && !isObjectLike(candidate) && isInOptions(field, candidate)) {
        return candidate
      }
      return head(field.options)?.value ?? ''
    case 'multi_select':
      return isArray(candidate)
        ? candidate.filter((item): item is string => isString(item) && !isObjectLike(item) && isInOptions(field, item))
        : []
  }
}

function isInOptions(field: FormFieldSpec, value: string): boolean {
  return (field.options ?? []).some((option) => option.value === value)
}

function isFilled(value: unknown): boolean {
  if (isNil(value) || (isString(value) && !isObjectLike(value) && isEmpty(value))) {
    return false
  }
  if (isString(value) && !isObjectLike(value)) {
    return !isEmpty(trim(value))
  }
  return !isArray(value) || !isEmpty(value)
}

export const EMPTY_FORM_FIELD_OPTIONS: readonly FormFieldOption[] = Object.freeze([])

/** 解析字段当前可见的选项：静态 options → 本地数据源结果（fixed filter optionLoader）。 */
export function resolveFieldOptions(
  field: FormFieldSpec,
  external?: Record<string, readonly FormFieldOption[]>
): readonly FormFieldOption[] {
  if (field.options) {
    return field.options
  }
  return external?.[field.key] ?? EMPTY_FORM_FIELD_OPTIONS
}

/**
 * 提交前的结构化复核（防御性兜底，不替代后端闸门）。
 * 返回 {key, code, message} 清单；message 是中文兜底。
 */
export function checkFormIssues(
  spec: FormSpec,
  values: Record<string, unknown>,
  externalOptions?: Record<string, readonly FormFieldOption[]>
): FormValueIssue[] {
  const issues: FormValueIssue[] = []
  const knownKeys = new Set(spec.fields.map((field) => field.key))
  if (spec.purpose === SELECTION_FORM_PURPOSE) {
    knownKeys.add(DEFINITION_DISPLAY_SNAPSHOT_KEY)
  }
  for (const key of Object.keys(values)) {
    if (!knownKeys.has(key)) {
      issues.push({ key, code: 'RESULT_UNKNOWN_FIELD', message: `存在 schema 之外的字段：${key}` })
    }
  }
  for (const field of spec.fields) {
    const value = values[field.key]
    if (!isFilled(value)) {
      if (isBoolean(field.required) && field.required) {
        issues.push({
          key: field.key,
          code: 'VALUE_REQUIRED_MISSING',
          message: `「${field.label}」为必填项`
        })
      }
      continue
    }
    issues.push(...fieldValueIssues(field, value, externalOptions))
  }
  return issues
}

function fieldValueIssues(
  field: FormFieldSpec,
  value: unknown,
  externalOptions?: Record<string, readonly FormFieldOption[]>
): FormValueIssue[] {
  const issues: FormValueIssue[] = []
  const push = (code: string, message: string): void => {
    issues.push({ key: field.key, code, message })
  }
  switch (field.type) {
    case 'text': {
      if (!isString(value) || isObjectLike(value)) {
        push('VALUE_TYPE_MISMATCH', `「${field.label}」应为文本`)
      } else if (value.length > MAX_TEXT_VALUE_CHARS) {
        // 文本预算按 UTF-16 code unit（String.length）计，与输入框 maxlength 同尺
        push('VALUE_TOO_LONG', `「${field.label}」过长：${value.length} 字符（上限 ${MAX_TEXT_VALUE_CHARS}）`)
      }
      break
    }
    case 'enum': {
      const options = field.options ?? externalOptions?.[field.key]
      if (!isString(value) || isObjectLike(value)) {
        push('VALUE_TYPE_MISMATCH', `「${field.label}」应为单选值`)
      } else if (options !== undefined && !options.some((option) => option.value === value)) {
        push('VALUE_OUT_OF_OPTIONS', `「${field.label}」的取值不在选项内`)
      }
      break
    }
    case 'multi_select': {
      const options = field.options ?? externalOptions?.[field.key]
      if (!isArray(value) || value.some((item) => !isString(item) || isObjectLike(item))) {
        push('VALUE_TYPE_MISMATCH', `「${field.label}」应为多选值数组`)
        break
      }
      const list = value as string[]
      if (options !== undefined && list.some((item) => !options.some((option) => option.value === item))) {
        push('VALUE_OUT_OF_OPTIONS', `「${field.label}」的取值应在选项内`)
      }
      if (size(uniq(list)) !== size(list)) {
        push('VALUE_DUPLICATE', `「${field.label}」的取值不得重复`)
      }
      break
    }
  }
  return issues
}

/**
 * 提交值投影：保留可见字段；可选字段的空串 = 未填，不提交。
 */
export function visibleValues(spec: FormSpec, values: Record<string, unknown>): Record<string, unknown> {
  const out: Record<string, unknown> = {}
  for (const field of spec.fields) {
    const value = values[field.key]
    if (isString(value) && !isObjectLike(value) && isEmpty(value) && !(isBoolean(field.required) && field.required)) {
      continue
    }
    out[field.key] = value
  }
  return out
}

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

/** 该错误码是否允许“改对后重试”（未知码按可重试处理）。 */
export function isRetryableIssue(code: string): boolean {
  return !NON_RETRYABLE_CODES.has(code)
}
