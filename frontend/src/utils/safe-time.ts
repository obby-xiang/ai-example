import { isFinite, isNumber, isObjectLike, isString } from 'lodash'

/**
 * 服务端数值时间的统一安全转换（Long 字符串契约，全仓唯一入口）。
 *
 * <p>后端 Long 统一输出十进制字符串，旧测试夹具可能是 number。空串、十六进制、小数、
 * 溢出与非法字符串一律视为缺失；期限类字段在使用点先过这里归一。
 */

/**
 * 安全 epoch 毫秒：number 需有限；字符串需纯十进制且落在 safe integer 内；其余 null。
 */
export function toSafeEpochMs(value: number | string | null | undefined): number | null {
  if (isNumber(value)) {
    return isFinite(value) ? value : null
  }
  if (isString(value) && !isObjectLike(value) && /^\d+$/.test(value)) {
    const parsed = Number(value)
    return Number.isSafeInteger(parsed) ? parsed : null
  }
  return null
}

/**
 * 安全正时长（毫秒）：在 {@link toSafeEpochMs} 之上要求 > 0；0/负数/缺失 → null。
 */
export function toSafePositiveMs(value: number | string | null | undefined): number | null {
  const ms = toSafeEpochMs(value)
  return ms !== null && ms > 0 ? ms : null
}
