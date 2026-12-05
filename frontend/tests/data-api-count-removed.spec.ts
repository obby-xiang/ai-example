import { describe, expect, it } from 'vitest'
import * as dataModule from '@/api/data'
import { dataApi } from '@/api/data'

/**
 * S31：/count 端点的前端封装已删除；数据浏览只依赖分页端点返回的 totalElements。
 */
describe('data api 不再暴露计数端点', () => {
  it('dataApi 只保留 listData，且没有 countData 导出', () => {
    expect(Object.keys(dataApi)).toEqual(['listData'])
    expect('countData' in dataModule).toBe(false)
  })
})
