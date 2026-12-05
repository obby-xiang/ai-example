/**
 * resultView 数据契约（设计稿 §3）的前端类型。
 *
 * 契约口径 = **白名单 + 数据引用 + 版本降级**：
 * - 三个封闭枚举（`kind` / `columns[].type` / `status`），未知值一律降级；
 * - 一份行数据在帧内只出现一次：`data.ref`（RFC6901 指针，指向 `result` JSON 文档）或 `data.inline`；
 * - `fallback` **必填** —— 任何版本、任何降级都有可读出口。
 *
 * 本类型只用于**展示**；渲染器不渲原始 HTML、不做表达式求值、不认 CSS 类名与模板串（§4-规则 2）。
 */

/**
 * 视图种类：封闭枚举，同时是渲染器注册表的查表键。
 *
 * `text` 只由后端 `degraded`（`status=error`）产出，没有正常文本视图。
 */
export type ResultViewKind = 'table' | 'text'

/** 内容完整度（≠ 工具 `outcome`）：`partial` = 有截断或部分字段缺失。 */
export type ResultViewStatus = 'ok' | 'empty' | 'partial' | 'error'

/** 列类型白名单（九种，§3.4）。 */
export type ResultViewColumnType =
    | 'string'
    | 'number'
    | 'integer'
    | 'boolean'
    | 'date'
    | 'datetime'
    | 'enum'
    | 'link'
    | 'badge'

/** `enum` / `badge` 列的取值表。 */
export interface ResultViewOption {
    value: string
    label: string
    tone?: 'ok' | 'warn' | 'danger' | 'muted'
}

/** 列定义：**只描述不携带值**。 */
export interface ResultViewColumn {
    key: string
    type: ResultViewColumnType
    /** 列头文案：i18n key（`i18n:` 前缀）或业务字段码；缺省 = key 原样展示 */
    label?: string
    /** 语义格式（`number:2` / `date` / `datetime` …）；禁 pattern 串 */
    format?: string
    /** 相对权重 1..12 */
    width?: number
    align?: 'left' | 'right' | 'center'
    options?: ResultViewOption[]
    hidden?: boolean
}

/**
 * 视图实例。字段语义与后端 `com.example.configmgr.ai.resultview.ResultView` 一一对应。
 *
 * `data` 用宽松形态（`ref?` / `inline?`）而不是判别联合：线上旧载荷可能两个键都缺，
 * 判别联合会让"读到坏载荷"在类型层就抛错 —— 而契约要求**降级不报错**。
 */
export interface ResultView {
    version: string
    /** 视图实例稳定 id，约定 `rv-<toolCallId>` */
    id: string
    /** 同 id 单调递增：后到者覆盖先到（覆盖式更新，不是冲突检测） */
    revision: number
    kind: ResultViewKind
    /** 一句话标题（i18n key 或业务原文；≤80 字符） */
    title?: string
    status: ResultViewStatus
    /** 数据来源：`ref` = RFC6901 指针（指向 `result` JSON 文档），`inline` = 内联文档；二者互斥 */
    data?: { ref?: string; inline?: unknown }
    columns?: ResultViewColumn[]
    empty?: { text: string; hint?: string }
    error?: { code: string; message: string; retryable?: boolean }
    a11y?: { label?: string; summary?: string; role?: string }
    /** 降级载荷：**必填**（`text` 必须有内容） */
    fallback: { text: string; format: 'plain' }
    meta?: {
        catalogId?: string
        /** 行数口径的截断（字符口径复用 G5 的 TruncationContract，二者并存不冲突） */
        truncated?: { shownRows: number; totalRows: number }
        source?: string
    }
}
