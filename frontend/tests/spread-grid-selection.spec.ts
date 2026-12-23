/**
 * 测试扩充 V5 · B12 事件源：`SpreadGrid` 的 `selection-changed` 是"预览计划可能不再匹配"的
 * 唯一信号源（面板/页面据此收口）。这里只锁两件事：
 *
 * 1. 引擎的 `SelectionChanged` 事件被**真的**接到组件 emit 上（不是只写在文档里）；
 * 2. 换算口径与适配器 `selection()` 同源（视口第 0 行是表头 ⇒ 数据行 = 视口行 − 1）。
 *
 * 不测程序化载入期间的抑制（`restoring` 是组件内部态，需要整套 SpreadJS 行为才能触发；
 * 属真引擎面，留给批③浏览器验收）。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'

const capture = vi.hoisted(() => ({
  handlers: new Map<string, (event?: unknown) => void>(),
  selection: [{ row: 2, rowCount: 3, col: 1, colCount: 2 }] as Array<{ row: number; rowCount: number; col: number; colCount: number }>,
  sheets: [{ name: 'Sheet1', visible: true }] as Array<{ name: string; visible: boolean | number }>,
  activeIndex: 0,
  setActiveMode: 'normal' as 'normal' | 'noop' | 'wrong',
  setActiveCalls: [] as string[],
  rowCount: 100,
  columnCount: 5,
  viewportRows: [] as unknown[][],
  selectionCalls: [] as Array<{ row: number; col: number; rowCount: number; colCount: number }>
}))

vi.mock('@/utils/spreadjs', () => ({
  loadSpreadCore: () => Promise.resolve(fakeGc()),
  loadSpreadExcelIO: () => new Promise(() => {})
}))

function fakeSheet(definition: { name: string; visible: boolean | number }): Record<string, unknown> {
  return {
    name: () => definition.name,
    visible: () => definition.visible,
    options: { isProtected: false },
    bind: (event: string, handler: (payload?: unknown) => void) => {
      capture.handlers.set(event, handler)
    },
    suspendPaint: () => {},
    resumePaint: () => {},
    setRowCount: () => {},
    setColumnCount: () => {},
    setColumnWidth: () => {},
    getRowCount: () => capture.rowCount,
    getColumnCount: () => capture.columnCount,
    getArray: (row: number, col: number, rows: number, cols: number) => {
      const matrix: unknown[][] = []
      for (let r = 0; r < rows; r += 1) {
        const line: unknown[] = []
        for (let c = 0; c < cols; c += 1) {
          line.push(capture.viewportRows[row + r]?.[col + c] ?? null)
        }
        matrix.push(line)
      }
      return matrix
    },
    setSelection: (row: number, col: number, rowCount: number, colCount: number) => {
      capture.selectionCalls.push({ row, col, rowCount, colCount })
    },
    getCell: () => ({ formatter: () => {}, backColor: () => {}, validator: () => {} }),
    getValue: () => '',
    getSelections: () => capture.selection
  }
}

function fakeGc(): unknown {
  const sheets = capture.sheets.map((definition) => ({
    definition,
    sheet: fakeSheet(definition)
  }))
  class Workbook {
    fromJSON(): void {}
    toJSON(): string {
      return '{}'
    }
    getActiveSheet(): unknown {
      return sheets[capture.activeIndex]?.sheet
    }
    getSheetCount(): number {
      return sheets.length
    }
    getSheet(index: number): unknown {
      return sheets[index]?.sheet
    }
    setActiveSheet(name: string): void {
      capture.setActiveCalls.push(name)
      if (capture.setActiveMode === 'noop') {
        return
      }
      if (capture.setActiveMode === 'wrong') {
        capture.activeIndex = 0
        return
      }
      const index = sheets.findIndex((item) => item.definition.name === name)
      if (index >= 0) {
        capture.activeIndex = index
      }
    }
    getActiveSheetIndex(): number {
      return capture.activeIndex
    }
    refresh(): void {}
    destroy(): void {}
  }
  return {
    Spread: {
      Sheets: {
        Workbook,
        Events: {
          CellChanged: 'CellChanged',
          RangeChanged: 'RangeChanged',
          RowChanged: 'RowChanged',
          SelectionChanged: 'SelectionChanged'
        },
        DataValidation: {},
        ConditionalFormatting: { ComparisonOperators: {} },
        SheetArea: { viewport: 0 }
      }
    }
  }
}

beforeEach(() => {
  vi.resetModules()
  capture.handlers.clear()
  capture.selection = [{ row: 2, rowCount: 3, col: 1, colCount: 2 }]
  capture.sheets = [{ name: 'Sheet1', visible: true }]
  capture.activeIndex = 0
  capture.setActiveMode = 'normal'
  capture.setActiveCalls = []
  capture.rowCount = 100
  capture.columnCount = 5
  capture.viewportRows = []
  capture.selectionCalls = []
})

describe('SpreadGrid selection-changed（B12 事件源）', () => {
  it('引擎 SelectionChanged ⇒ emit 数据面选区（视口行 − 1）', async () => {
    const { default: SpreadGrid } = await import('@/components/SpreadGrid.vue')
    const wrapper = mount(SpreadGrid, { props: { defCode: 'DEMO' } })
    await new Promise((resolve) => setTimeout(resolve, 0))

    const handler = capture.handlers.get('SelectionChanged')
    expect(handler).toBeTypeOf('function')
    handler!(undefined)
    await wrapper.vm.$nextTick()

    const events = wrapper.emitted('selection-changed')
    expect(events).toHaveLength(1)
    expect(events![0]![0]).toEqual({ row: 1, col: 1, rowCount: 3, colCount: 2 })
    wrapper.unmount()
  })

  it('选区被清空 ⇒ emit null（不吞事件，让上游能收口）', async () => {
    capture.selection = []
    const { default: SpreadGrid } = await import('@/components/SpreadGrid.vue')
    const wrapper = mount(SpreadGrid, { props: { defCode: 'DEMO' } })
    await new Promise((resolve) => setTimeout(resolve, 0))

    capture.handlers.get('SelectionChanged')!(undefined)
    await wrapper.vm.$nextTick()
    expect(wrapper.emitted('selection-changed')![0]![0]).toBeNull()
    wrapper.unmount()
  })
})

type SelectSheetApi = {
  getSheetAdapter: () => {
    selectSheet?: (sheetName: string, sheetIndex: number) => boolean
    selectRange?: (range: { row: number; col: number; rowCount: number; colCount: number }) => boolean
    activeSheetInfo?: () => { sheetName: string; sheetIndex: number } | null
  }
}

async function mountGridForSelectSheet(): Promise<ReturnType<typeof mount>> {
  const { default: SpreadGrid } = await import('@/components/SpreadGrid.vue')
  const wrapper = mount(SpreadGrid, { props: { defCode: 'DEMO' } })
  await new Promise((resolve) => setTimeout(resolve, 0))
  return wrapper
}

describe('SpreadGrid selectSheet 注册数据表与最终 active 复核', () => {
  it('辅助表返回 false 且不改变当前 active，也不调用 setActiveSheet', async () => {
    capture.sheets = [
      { name: 'Sheet1', visible: true },
      { name: '_Aux', visible: false },
      { name: 'Sheet2', visible: true }
    ]
    const wrapper = await mountGridForSelectSheet()
    const adapter = (wrapper.vm as unknown as SelectSheetApi).getSheetAdapter()

    expect(adapter.selectSheet?.('_Aux', 1)).toBe(false)
    expect(capture.activeIndex).toBe(0)
    expect(adapter.activeSheetInfo?.()).toEqual({ sheetName: 'Sheet1', sheetIndex: 0 })
    expect(capture.setActiveCalls).toEqual([])
    wrapper.unmount()
  })

  it('合法目标名称与索引共同匹配后返回 true，最终 active 与目标一致', async () => {
    capture.sheets = [
      { name: 'Sheet1', visible: true },
      { name: '_Aux', visible: false },
      { name: 'Sheet2', visible: true }
    ]
    const wrapper = await mountGridForSelectSheet()
    const adapter = (wrapper.vm as unknown as SelectSheetApi).getSheetAdapter()

    expect(adapter.selectSheet?.('Sheet2', 0)).toBe(false)
    expect(adapter.selectSheet?.('NoSuchSheet', 2)).toBe(false)
    expect(adapter.selectSheet?.('Sheet2', 2)).toBe(true)
    expect(capture.activeIndex).toBe(2)
    expect(adapter.activeSheetInfo?.()).toEqual({ sheetName: 'Sheet2', sheetIndex: 2 })
    expect(capture.setActiveCalls).toEqual(['Sheet2'])
    wrapper.unmount()
  })

  it('setActiveSheet 后最终 active 与请求不一致时返回 false', async () => {
    capture.sheets = [
      { name: 'Sheet1', visible: true },
      { name: 'Sheet2', visible: true }
    ]
    capture.setActiveMode = 'noop'
    const wrapper = await mountGridForSelectSheet()
    const adapter = (wrapper.vm as unknown as SelectSheetApi).getSheetAdapter()

    expect(adapter.selectSheet?.('Sheet2', 1)).toBe(false)
    expect(capture.activeIndex).toBe(0)
    expect(adapter.activeSheetInfo?.()).toEqual({ sheetName: 'Sheet1', sheetIndex: 0 })
    expect(capture.setActiveCalls).toEqual(['Sheet2'])
    wrapper.unmount()
  })
})

describe('SpreadGrid selectRange 真实数据行边界', () => {
  it('selectRange 按真实数据行校验，200 行 padding 不误放行', async () => {
    capture.rowCount = 202
    capture.columnCount = 1
    capture.viewportRows = [['h'], ['v'], ...Array.from({ length: 200 }, () => [null])]
    const wrapper = await mountGridForSelectSheet()
    const adapter = (wrapper.vm as unknown as SelectSheetApi).getSheetAdapter()

    expect(adapter.selectRange?.({ row: 0, col: 0, rowCount: 1, colCount: 1 })).toBe(true)
    expect(capture.selectionCalls).toEqual([{ row: 1, col: 0, rowCount: 1, colCount: 1 }])
    expect(adapter.selectRange?.({ row: 1, col: 0, rowCount: 1, colCount: 1 })).toBe(false)
    expect(capture.selectionCalls).toEqual([{ row: 1, col: 0, rowCount: 1, colCount: 1 }])
    wrapper.unmount()
  })
})
