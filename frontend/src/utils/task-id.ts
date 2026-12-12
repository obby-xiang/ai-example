import { isNumber, isObjectLike, isString } from 'lodash'

/**
 * 任务号/作业号等正整数 ID 的字符串收口（全仓唯一入口）。
 *
 * <p>超过 `Number.MAX_SAFE_INTEGER` 的十进制文本原样保留，避免路由、状态与工具事件静默舍入；
 * 数字入参只在自身是安全正整数时转成字符串。
 */
export function toTaskIdText(value: unknown): string | null {
  if (isNumber(value)) {
    return Number.isSafeInteger(value) && value > 0 ? String(value) : null
  }
  if (isString(value) && !isObjectLike(value) && /^[1-9]\d*$/.test(value)) {
    return value
  }
  return null
}
