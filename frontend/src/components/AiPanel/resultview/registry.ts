import type {Component} from 'vue'
import ResultViewTable from './ResultViewTable.vue'

/**
 * `kind → 组件` 注册表（设计稿 §7.1-②）：渲染器唯一的查表入口。
 *
 * 契约口径：表里**没有**的 kind ⇒ 走 `fallback` 文案（不是空白）；所以新增形态只有两种改法 ——
 * 在契约里加一个 kind（并同步后端造口），或什么都不做（旧前端按 fallback 渲）。
 * 当前只有 `table`；`text` 仅用于降级错误视图，由渲染器的 error 分支承接，没有独立组件。
 */
export const RESULTVIEW_RENDERERS: Record<string, Component> = {
    table: ResultViewTable
}
