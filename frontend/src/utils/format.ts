/**
 * 展示格式化与中文标签（全中文 UI 的集中来源，DC-06①）。
 */

import dayjs from 'dayjs'
import type { TaskType } from '@/types/task'
import type { ProgressView } from '@/types/job'
import { formatJobProgress } from '@/types/job'
import { translate } from '@/composables/useCopy'
import { toSafeEpochMs } from '@/utils/safe-time'

/**
 * 后端时间字符串的固定形态：`yyyy-MM-dd HH:mm:ss`（秒级，无小数秒）。
 *
 * <p>`AiJsonUtils.OBJECT_MAPPER` 对 `LocalDateTime` 固定输出该格式，`java.util.Date` 也走同一
 * `simpleDateFormat`；dayjs 直接解析即可，展示层不再二次换算。
 */
export const BACKEND_DATETIME_FORMAT = 'YYYY-MM-DD HH:mm:ss'

/** 解析后端时间字符串（空值/非法值返回 null，避免各处 try/catch）。 */
export function parseBackendTime(value: string | null | undefined): dayjs.Dayjs | null {
  if (!value) {
    return null
  }
  const parsed = dayjs(value)
  return parsed.isValid() ? parsed : null
}

/** 时间展示（列表/详情统一口径）。 */
export function formatDateTime(value: string | null | undefined, fallback = '—'): string {
  const parsed = parseBackendTime(value)
  return parsed ? parsed.format(BACKEND_DATETIME_FORMAT) : fallback
}

/** 相对时间（任务中心"最近更新"列）。 */
export function formatFromNow(value: string | null | undefined, fallback = '—'): string {
  const parsed = parseBackendTime(value)
  if (!parsed) {
    return fallback
  }
  const diffSeconds = dayjs().diff(parsed, 'second')
  if (diffSeconds < 60) {
    return '刚刚'
  }
  if (diffSeconds < 3600) {
    return `${Math.floor(diffSeconds / 60)} 分钟前`
  }
  if (diffSeconds < 86400) {
    return `${Math.floor(diffSeconds / 3600)} 小时前`
  }
  return `${Math.floor(diffSeconds / 86400)} 天前`
}

/**
 * R-162 M2：AI 面板的渐进时间格式（元信息行时间戳 / HITL 回执 decidedAt；纯展示层）。
 * 判级**先 diff 后年**，切分一律本地自然日 0 点（startOf('day') 差值，不受时分秒影响）：
 * - diff=0（今天）⇒ `HH:mm`
 * - diff=1（昨天）⇒ `昨天 HH:mm`
 * - 2≤diff≤6（近 7 自然日）⇒ `周X HH:mm`
 * - diff≥7 且同年 ⇒ `M月D日 HH:mm`
 * - 跨年 ⇒ `YYYY年M月D日 HH:mm`
 *
 * `now` 注入可测（epoch 毫秒或 Date；缺省取当前时刻）。未来时刻/无法解析 ⇒ `HH:mm` / 空串。
 */
export function formatProgressiveTs(ts: unknown, now?: number | Date): string {
  const ms = toSafeEpochMs(ts as number | string | null | undefined)
  const parsed = ms !== null ? dayjs(ms) : dayjs(String(ts ?? ''))
  if (!parsed.isValid()) {
    return ''
  }
  const ref = now === undefined ? dayjs() : typeof now === 'number' ? dayjs(now) : dayjs(now)
  const time = parsed.format('HH:mm')
  const diff = ref.startOf('day').diff(parsed.startOf('day'), 'day')
  if (diff <= 0) {
    return time
  }
  if (diff === 1) {
    return translate('ai.time.yesterday', { time })
  }
  if (diff <= 6) {
    return translate(`ai.time.weekday.${parsed.day()}`, { time })
  }
  if (parsed.year() === ref.year()) {
    return translate('ai.time.monthDay', { month: parsed.month() + 1, day: parsed.date(), time })
  }
  return translate('ai.time.yearMonthDay', { year: parsed.year(), month: parsed.month() + 1, day: parsed.date(), time })
}

export const TASK_TYPE_LABELS: Record<TaskType, string> = {
  EXPORT: '导出',
  IMPORT: '导入'
}

/** 步骤 key → 中文（与后端 @ToolScope 标签一致）。 */
export const STEP_LABELS: Record<string, string> = {
  SELECT_DEFS: '选择配置项',
  EXPORT: '导出执行',
  UPLOAD: '上传文件',
  PRECHECK: '预检查',
  IMPORT: '导入暂存',
  PUBLISH: '发布',
  DONE: '完成'
}

/** 步骤 key → 中文（未知 key 原样返回，便于发现后端新增步骤）。 */
export function stepLabel(step: string | null | undefined): string {
  if (!step) {
    return '—'
  }
  return STEP_LABELS[step] ?? step
}

/** 行级进度展示（total 未知 → "处理中"，不显示百分比）。 */
export function progressView(processed: number, total: number): ProgressView {
  return formatJobProgress(processed, total)
}
