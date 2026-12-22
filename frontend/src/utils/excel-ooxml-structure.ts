/**
 * 未挂载目标工作簿的 OOXML 结构-only 读取（浏览器本地，不创建隐藏 Workbook 执行器）。
 *
 * <p>只解析 `xl/workbook.xml`、`xl/_rels/workbook.xml.rels` 与每张工作表头部的
 * `<dimension>` 元数据；工作表的 `<sheetData>` 与单元格 XML 不读取、不展开，
 * 不保存 rows/texts/formulas 或完整 Workbook JSON。
 */
import JSZip from 'jszip'
import type { SheetStructure, WorkbookStructure } from '@/types/excel-ai'
import { isRegisteredDataSheetEntry } from '@/utils/excel-data-sheets'
import { logCaughtError } from '@/utils/log-caught-error'

const HEADER_STREAM_LIMIT = 256 * 1024
const XML_HEADER_MARKERS = ['</dimension>', '<sheetData']

function decodeXmlEntities(value: string): string {
    return value
        .replace(/&#x([0-9a-f]+);/gi, (_match, hex: string) => String.fromCodePoint(parseInt(hex, 16)))
        .replace(/&#(\d+);/g, (_match, dec: string) => String.fromCodePoint(parseInt(dec, 10)))
        .replace(/&lt;/g, '<')
        .replace(/&gt;/g, '>')
        .replace(/&quot;/g, '"')
        .replace(/&apos;/g, "'")
        .replace(/&amp;/g, '&')
}

function tagAttribute(tag: string, name: string): string | null {
    const pattern = new RegExp(`(?:^|\\s)${name}="([^"]*)"`)
    const match = pattern.exec(tag)
    return match ? decodeXmlEntities(match[1]) : null
}

function columnIndex(letters: string): number {
    let value = 0
    const upper = letters.toUpperCase()
    for (let index = 0; index < upper.length; index += 1) {
        value = value * 26 + (upper.charCodeAt(index) - 64)
    }
    return value
}

function parseDimensionRef(ref: string): { rows: number; cols: number } | null {
    const match = /^([A-Za-z]+)(\d+)(?::([A-Za-z]+)(\d+))?$/.exec(ref.trim())
    if (!match) {
        return null
    }
    const endCol = match[3] ?? match[1]
    const endRow = Number(match[4] ?? match[2])
    const cols = columnIndex(endCol)
    if (!Number.isFinite(endRow) || endRow < 1 || cols < 1) {
        return null
    }
    return {rows: endRow, cols}
}

function resolveTarget(target: string): string {
    const raw = target.startsWith('/') ? target.slice(1) : `xl/${target}`
    const parts: string[] = []
    for (const part of raw.split('/')) {
        if (part === '' || part === '.') {
            continue
        }
        if (part === '..') {
            parts.pop()
        } else {
            parts.push(part)
        }
    }
    return parts.join('/')
}

function readHeaderPrefix(zip: JSZip, path: string): Promise<string> {
    const file = zip.file(path)
    if (!file) {
        return Promise.reject(new Error(`OOXML worksheet missing: ${path}`))
    }
    return new Promise<string>((resolve, reject) => {
        const stream = (file as unknown as {
            internalStream(type: string): {
                on(event: 'data', callback: (chunk: string) => void): void
                on(event: 'end', callback: () => void): void
                on(event: 'error', callback: (error: unknown) => void): void
                pause(): void
                resume(): void
            }
        }).internalStream('string')
        let buffer = ''
        let settled = false
        const finish = (value: string): void => {
            if (settled) {
                return
            }
            settled = true
            try {
                stream.pause()
            } catch (error) {
                logCaughtError(error, 'utils/excel-ooxml-structure.ts:readHeaderPrefix.pause')
            }
            resolve(value)
        }
        stream.on('data', (chunk: string) => {
            if (settled) {
                return
            }
            buffer += chunk
            if (XML_HEADER_MARKERS.some((marker) => buffer.includes(marker))
                || buffer.length >= HEADER_STREAM_LIMIT) {
                finish(buffer)
            }
        })
        stream.on('end', () => finish(buffer))
        stream.on('error', (error: unknown) => {
            if (!settled) {
                settled = true
                reject(error instanceof Error ? error : new Error(String(error)))
            }
        })
        stream.resume()
    })
}

async function readWorksheetBounds(zip: JSZip, path: string): Promise<{ rows: number; cols: number }> {
    const header = await readHeaderPrefix(zip, path)
    const match = /<dimension\b[^>]*\bref="([^"]+)"/.exec(header)
    if (!match) {
        throw new Error(`OOXML worksheet dimension missing: ${path}`)
    }
    const bounds = parseDimensionRef(match[1])
    if (!bounds) {
        throw new Error(`OOXML worksheet dimension invalid: ${path}`)
    }
    return bounds
}

export async function readWorkbookStructure(input: Blob | ArrayBuffer | Uint8Array): Promise<WorkbookStructure> {
    const data = input instanceof Blob ? await input.arrayBuffer() : input
    const zip = await JSZip.loadAsync(data)
    const workbookFile = zip.file('xl/workbook.xml')
    const relsFile = zip.file('xl/_rels/workbook.xml.rels')
    if (!workbookFile || !relsFile) {
        throw new Error('OOXML workbook.xml or relationships missing')
    }
    const workbookXml = await workbookFile.async('string')
    const relsXml = await relsFile.async('string')
    const relTargets = new Map<string, string>()
    for (const match of relsXml.matchAll(/<Relationship\b[^>]*>/g)) {
        const id = tagAttribute(match[0], 'Id')
        const target = tagAttribute(match[0], 'Target')
        if (id && target) {
            relTargets.set(id, resolveTarget(target))
        }
    }
    const sheetTags = [...workbookXml.matchAll(/<sheet\b[^>]*>/g)].map((match) => match[0])
    if (sheetTags.length === 0) {
        throw new Error('OOXML workbook has no sheets')
    }
    const sheets: SheetStructure[] = []
    for (let index = 0; index < sheetTags.length; index += 1) {
        const tag = sheetTags[index]
        const name = tagAttribute(tag, 'name')
        const relId = tagAttribute(tag, 'r:id')
        if (!name || !relId) {
            throw new Error('OOXML sheet definition invalid')
        }
        const state = (tagAttribute(tag, 'state') ?? 'visible').toLowerCase()
        const visible = state !== 'hidden' && state !== 'veryhidden'
        const path = relTargets.get(relId)
        if (!path) {
            throw new Error(`OOXML sheet relationship missing: ${name}`)
        }
        const bounds = await readWorksheetBounds(zip, path)
        sheets.push({
            sheetName: name,
            sheetIndex: index,
            visible,
            dataRowCount: Math.max(0, bounds.rows - 1),
            colCount: bounds.cols,
            registered: isRegisteredDataSheetEntry({sheetName: name, visible})
        })
    }
    const activeMatch = /<workbookView\b[^>]*\bactiveTab="(\d+)"/.exec(workbookXml)
    const activeTab = activeMatch ? Number(activeMatch[1]) : 0
    const activeSheetIndex = Number.isInteger(activeTab) && activeTab >= 0 && activeTab < sheets.length
        ? activeTab
        : null
    return {sheets, source: 'ooxml', activeSheetIndex}
}
