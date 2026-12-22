import { beforeEach, describe, expect, it, vi } from 'vitest'

const logMock = vi.hoisted(() => ({ logCaughtError: vi.fn() }))
vi.mock('@/utils/log-caught-error', () => logMock)

const jszipMock = vi.hoisted(() => ({ loadAsync: vi.fn() }))
vi.mock('jszip', () => ({ default: { loadAsync: jszipMock.loadAsync } }))

import { readWorkbookStructure } from '@/utils/excel-ooxml-structure'
import { replaceSpreadValue, spreadSearchMatch } from '@/utils/excel-search'

function fakeWorksheetStream(options: {pauseError?: Error; streamError?: Error}) {
    const listeners: {data?: (chunk: string) => void; end?: () => void; error?: (error: unknown) => void} = {}
    return {
        on(event: 'data' | 'end' | 'error', callback: ((chunk: string) => void) | (() => void) | ((error: unknown) => void)): void {
            if (event === 'data') {
                listeners.data = callback as (chunk: string) => void
            } else if (event === 'end') {
                listeners.end = callback as () => void
            } else {
                listeners.error = callback as (error: unknown) => void
            }
        },
        pause(): void {
            if (options.pauseError) {
                throw options.pauseError
            }
        },
        resume(): void {
            if (options.streamError) {
                listeners.error?.(options.streamError)
                return
            }
            listeners.data?.('<worksheet><dimension ref="A1:C3"/><sheetData>')
        }
    }
}

function fakeZip(options: {pauseError?: Error; streamError?: Error}) {
    const files: Record<string, unknown> = {
        'xl/workbook.xml': {
            async: async () => '<workbook><bookViews><workbookView activeTab="0"/></bookViews>'
                + '<sheets><sheet name="Data" sheetId="1" r:id="rId1"/></sheets></workbook>'
        },
        'xl/_rels/workbook.xml.rels': {
            async: async () => '<Relationships><Relationship Id="rId1" '
                + 'Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" '
                + 'Target="worksheets/sheet1.xml"/></Relationships>'
        },
        'xl/worksheets/sheet1.xml': {
            internalStream: () => fakeWorksheetStream(options)
        }
    }
    return {file: (path: string) => files[path] ?? null}
}

beforeEach(() => {
    logMock.logCaughtError.mockReset()
    jszipMock.loadAsync.mockReset()
})

describe('Excel 生产 catch 日志（保留 Throwable 与英文上下文）', () => {
    it('OOXML stream.pause 失败记录 logCaughtError 且仍按原语义 resolve 结构', async () => {
        const pauseError = new Error('pause failed')
        jszipMock.loadAsync.mockResolvedValue(fakeZip({pauseError}))
        const structure = await readWorkbookStructure(new ArrayBuffer(0))
        expect(structure.sheets).toEqual([
            {sheetName: 'Data', sheetIndex: 0, visible: true, dataRowCount: 2, colCount: 3, registered: true}
        ])
        expect(logMock.logCaughtError).toHaveBeenCalledTimes(1)
        const [error, context] = logMock.logCaughtError.mock.calls[0]
        expect(error).toBe(pauseError)
        expect(context).toBe('utils/excel-ooxml-structure.ts:readHeaderPrefix.pause')
        expect(String(context)).not.toContain('Data')
        expect(String(context)).not.toContain('A1:C3')
    })

    it('OOXML worksheet stream error 仍原样 reject（不吞异常）', async () => {
        const streamError = new Error('stream failed')
        jszipMock.loadAsync.mockResolvedValue(fakeZip({streamError}))
        await expect(readWorkbookStructure(new ArrayBuffer(0))).rejects.toBe(streamError)
    })

    it('搜索正则编译失败记录 logCaughtError 并保持返回 false', () => {
        const result = spreadSearchMatch('abc', '[', {matchCase: true, wholeCell: false, useWildcard: true})
        expect(result).toBe(false)
        expect(logMock.logCaughtError).toHaveBeenCalledTimes(1)
        const [error, context] = logMock.logCaughtError.mock.calls[0]
        expect(error).toBeInstanceOf(SyntaxError)
        expect(context).toBe('utils/excel-search.ts:compile')
        expect(String(context)).not.toContain('[')
    })

    it('替换全局正则失败记录 logCaughtError 并保持返回原值', () => {
        const original = 'abc abc'
        const result = replaceSpreadValue(original, '[', 'X', {matchCase: true, wholeCell: false, useWildcard: true})
        expect(result).toBe(original)
        expect(logMock.logCaughtError).toHaveBeenCalledTimes(1)
        const [error, context] = logMock.logCaughtError.mock.calls[0]
        expect(error).toBeInstanceOf(SyntaxError)
        expect(context).toBe('utils/excel-search.ts:replaceSpreadValue')
        expect(String(context)).not.toContain('abc')
        expect(String(context)).not.toContain('[')
    })
})
