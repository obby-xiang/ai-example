import {isPlainObject} from 'lodash'
import {logCaughtError} from '@/utils/log-caught-error'
/**
 * 数据面契约（已发布行 / 导入暂存行）。
 *
 * 核对源：backend/.../data/entity/ConfigDataRow.java、ConfigStagingRow.java
 *         data/controller/DataController.java
 */

/** 范围类型（ConfigDataRow.scopeType，GLOBAL/COUNTRY/TAX_UNIT 字符串）。 */
export type ScopeType = 'GLOBAL' | 'COUNTRY' | 'TAX_UNIT'

/** 已发布配置数据行。 */
export interface ConfigDataRow {
    id?: number | string
    defCode: string
    scopeType: ScopeType | string
    scopeKey?: string | null
    rowKey: string
    /** 行数据 JSON **字符串**（后端为 String/CLOB，前端按需求自行 parse） */
    dataJson: string
    /** 乐观锁版本（@Version Long，十进制字符串；发布冲突检测依据） */
    version?: string
    createdAt?: string
    updatedAt?: string
}

/** 导入暂存行状态。 */
export type StagingStatus = 'STAGED' | 'PUBLISHED' | 'FAILED'

/** 暂存行操作类型。 */
export type StagingOpType = 'UPSERT' | 'DELETE'

/** 导入暂存行（发布前的工作副本）。 */
export interface ConfigStagingRow {
    id?: number | string
    taskId: number | string
    defCode: string
    opType: StagingOpType | string
    rowKey: string
    scopeType: ScopeType | string
    scopeKey?: string | null
    dataJson: string
    status: StagingStatus | string
    /** 预检暂存快照时对应已发布行的版本号（Long 十进制字符串）；null 表示预检快照时为新增行（发布并发冲突检测） */
    baseVersion?: string | null
    createdAt?: string
}

/** 数据浏览查询参数（后端 DataController /api/data/{defCode}）。 */
export interface DataQuery {
    scopeType?: ScopeType
    scopeKey?: string
    /** 查询条件的 JSON 字符串（QueryCondition） */
    conditions?: string
    page?: number
    size?: number
}

export const EMPTY_ROW_DATA: Readonly<Record<string, unknown>> = Object.freeze({})

/** 把 dataJson 安全解析为对象。 */
export function parseRowData(row: Pick<ConfigDataRow | ConfigStagingRow, 'dataJson'>): Readonly<Record<string, unknown>> {
    try {
        const parsed: unknown = JSON.parse(row.dataJson)
        if (isPlainObject(parsed)) {
            return parsed as Record<string, unknown>
        }
        return EMPTY_ROW_DATA
    } catch (error) {
        logCaughtError(error, 'types/data.ts:68', {dedupe: true})
        return EMPTY_ROW_DATA
    }
}
