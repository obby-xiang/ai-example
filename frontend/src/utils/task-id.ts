/**
 * 任务号/作业号等正整数 ID 的字符串收口。
 *
 * <p>不再经过 `Number(...)`：超过 `Number.MAX_SAFE_INTEGER` 的十进制文本必须原样保留，
 * 否则路由、状态与工具事件会静默舍入或错误绑定。数字入参只在自身是安全整数时转成字符串。
 */
export function toTaskIdText(value: unknown): string | null {
  if (typeof value === 'number') {
    return Number.isSafeInteger(value) && value > 0 ? String(value) : null
  }
  if (typeof value === 'string' && /^[1-9]\d*$/.test(value)) {
    return value
  }
  return null
}
