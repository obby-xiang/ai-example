import {describe, expect, it, vi} from 'vitest'
import {EMPTY_ROW_DATA, parseRowData} from '@/types/data'

describe('parseRowData', () => {
  it('只接受 JSON 普通对象，数组/null/原始值/坏 JSON 回落共享空对象', () => {
    vi.spyOn(console, 'error').mockImplementation(() => {})
    expect(parseRowData({dataJson: '{"a":1}'})).toEqual({a: 1})
    expect(parseRowData({dataJson: '[1,2]'})).toBe(EMPTY_ROW_DATA)
    expect(parseRowData({dataJson: 'null'})).toBe(EMPTY_ROW_DATA)
    expect(parseRowData({dataJson: '1'})).toBe(EMPTY_ROW_DATA)
    expect(parseRowData({dataJson: '{bad'})).toBe(EMPTY_ROW_DATA)
  })
})
