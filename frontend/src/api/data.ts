/** 数据面 client（/api/data）。 */

import type { AxiosRequestConfig } from 'axios'
import { get } from './http'
import type { PageResult } from '@/types/api'
import type { ConfigDataRow, DataQuery } from '@/types/data'

/** 已发布数据分页（scopeType 缺省时后端按定义层级推导）。 */
export function listData(defCode: string, params: DataQuery = {}, config: AxiosRequestConfig = {}): Promise<PageResult<ConfigDataRow>> {
  return get<PageResult<ConfigDataRow>>(`/data/${encodeURIComponent(defCode)}`, { ...config, params })
}

export const dataApi = {
  listData
}
