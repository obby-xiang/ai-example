import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { nextTick } from 'vue'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import ElementPlus from 'element-plus'
import JSZip from 'jszip'
import type { ConfigDefinition } from '@/types/definition'
import type { FixtureSheet } from './excel-remediation-fixtures'

const http = vi.hoisted(() => ({
    get: vi.fn(),
    post: vi.fn(),
    put: vi.fn(),
    del: vi.fn(),
    getBlob: vi.fn(),
    upload: vi.fn(),
    saveBlob: vi.fn()
}))

vi.mock('@/api/http', async (importOriginal) => ({
    ...(await importOriginal<object>()) as object,
    get: http.get,
    post: http.post,
    put: http.put,
    del: http.del,
    getBlob: http.getBlob,
    upload: http.upload,
    saveBlob: http.saveBlob
}))

const control = vi.hoisted(() => ({
    sheetsByDef: {} as Record<string, FixtureSheet[]>,
    loadCounts: {} as Record<string, number>,
    instanceSeq: 0,
    actionWrites: [] as Array<{row: number; col: number; value: unknown}>,
    rangeSelections: [] as Array<{row: number; col: number; rowCount: number; colCount: number}>,
    selectSheetCalls: [] as string[],
    emitChangeByDef: {} as Record<string, () => void>,
    readOnlyProps: {} as Record<string, string>,
    uploadGetBlobCalls: [] as string[],
    templateGetBlobCalls: [] as string[],
    missingUploads: new Set<string>(),
    reviewStatus: null as string | null,
    resetSheets: null as null | ((defCode: string) => void)
}))

vi.mock('@/components/SpreadGrid.vue', async () => {
    const { defineComponent, h } = await import('vue')
    const { buildStructure, readTableRange, sheetColCount } = await import('./excel-remediation-fixtures')
    const { isRegisteredDataSheetEntry } = await import('@/utils/excel-data-sheets')
    return {
        default: defineComponent({
            name: 'SpreadGrid',
            props: {
                defCode: { type: String, default: '' },
                sheetName: { type: String, default: '' },
                readOnly: { type: Boolean, default: false }
            },
            emits: ['data-changed', 'ready', 'selection-changed'],
            setup(props, { expose, emit }) {
                const instanceId = `wb-${props.defCode}-${++control.instanceSeq}`
                let version = 1
                let loadGeneration = 0
                let activeIndex = 4
                control.readOnlyProps[props.defCode] = String(props.readOnly)
                const sheets = (): FixtureSheet[] => control.sheetsByDef[props.defCode] ?? []
                const activeRef = () => {
                    const sheet = sheets().find((item) => item.sheetIndex === activeIndex) ?? sheets()[0]
                    return sheet ? { sheetName: sheet.sheetName, sheetIndex: sheet.sheetIndex } : { sheetName: '', sheetIndex: -1 }
                }
                const adapter = {
                    contentVersion: () => version,
                    loadGeneration: () => loadGeneration,
                    workbookInstanceId: () => instanceId,
                    activeSheetInfo: () => activeRef(),
                    sheetStructure: () => buildStructure(sheets(), activeIndex),
                    readRange: (sheetName: string, sheetIndex: number, range: { row: number; col: number; rowCount: number; colCount: number }, target: 'VALUE' | 'TEXT' | 'FORMULA') => {
                        const sheet = sheets().find((item) => item.sheetName === sheetName && item.sheetIndex === sheetIndex)
                        if (!sheet) {
                            return null
                        }
                        const visible = sheet.visible !== false
                        if (!isRegisteredDataSheetEntry({ sheetName: sheet.sheetName, visible })) {
                            return null
                        }
                        if (range.row < 0 || range.col < 0 || range.rowCount < 1 || range.colCount < 1
                            || range.row + range.rowCount > sheet.rows.length
                            || range.col + range.colCount > sheetColCount(sheet)) {
                            return null
                        }
                        return readTableRange(sheet, range, target)
                    },
                    writeCells: (updates: Array<{ row: number; col: number; value: unknown }>) => {
                        const sheet = sheets().find((item) => item.sheetIndex === activeIndex)
                        if (!sheet) {
                            return { applied: [], error: new Error('no sheet') }
                        }
                        const applied = updates.map((update) => {
                            const row = sheet.rows[update.row] ?? []
                            row[update.col] = String(update.value)
                            sheet.rows[update.row] = row
                            control.actionWrites.push({ ...update })
                            return update
                        })
                        if (applied.length > 0) {
                            version += 1
                            emit('data-changed', 'ai')
                        }
                        return { applied }
                    },
                    selectSheet: (sheetName: string, sheetIndex: number) => {
                        control.selectSheetCalls.push(sheetName)
                        const hit = sheets().find((item) => item.sheetName === sheetName && item.sheetIndex === sheetIndex)
                        if (!hit) {
                            return false
                        }
                        activeIndex = hit.sheetIndex
                        return true
                    },
                    selectRange: (range: { row: number; col: number; rowCount: number; colCount: number }) => {
                        control.rangeSelections.push({ ...range })
                        return true
                    }
                }
                control.loadCounts[props.defCode] = control.loadCounts[props.defCode] ?? 0
                control.emitChangeByDef[props.defCode] = () => {
                    version += 1
                    emit('data-changed', 'user')
                }
                expose({
                    loadFromXlsx: async () => {
                        loadGeneration += 1
                        version += 1
                        activeIndex = 4
                        control.resetSheets?.(props.defCode)
                        control.loadCounts[props.defCode] = (control.loadCounts[props.defCode] ?? 0) + 1
                        return { missingHeaders: [] }
                    },
                    rebindActiveSheetEvents: () => undefined,
                    toXlsxBlob: async () => new Blob(['xlsx']),
                    validateLocal: () => [],
                    collectRows: () => [],
                    getSheetAdapter: () => adapter,
                    whenLoaded: async () => undefined
                })
                return () => h('div', {
                    class: 'spread-stub',
                    'data-def-code': props.defCode,
                    'data-readonly': String(props.readOnly)
                })
            }
        })
    }
})

vi.mock('element-plus', async (importOriginal) => {
    const actual = await importOriginal<typeof import('element-plus')>()
    return {
        ...actual,
        ElMessage: { success: vi.fn(), warning: vi.fn(), error: vi.fn(), info: vi.fn() },
        ElMessageBox: { confirm: vi.fn(), alert: vi.fn() }
    }
})

const routeHolder = vi.hoisted(() => ({
    route: null as unknown as { query: { taskId?: string; defCode?: string } }
}))
const routerMock = vi.hoisted(() => ({
    push: vi.fn(),
    replace: vi.fn(),
    guards: [] as Array<() => unknown>
}))

vi.mock('vue-router', async (importOriginal) => {
    const actual = await importOriginal<typeof import('vue-router')>()
    const { reactive } = await import('vue')
    routeHolder.route = reactive({ query: { taskId: '7', defCode: 'CURRENCY' } })
    return {
        ...actual,
        useRoute: () => routeHolder.route,
        useRouter: () => routerMock,
        onBeforeRouteLeave: (guard: () => unknown) => {
            routerMock.guards.push(guard)
        }
    }
})

import { ElMessage } from 'element-plus'
import { ApiError } from '@/api/http'
import ExcelEditorView from '@/views/ExcelEditorView.vue'
import { executeFrontendTool } from '@/utils/frontend-tools'
import { useWorkspaceStore } from '@/stores/workspace'

const CURRENCY_FIELDS = [
    { defCode: 'CURRENCY', code: 'name', label: '名称', fieldType: 'STRING' as const, required: true, key: true, sortOrder: 1 }
]
const COUNTRY_FIELDS = [
    { defCode: 'COUNTRY', code: 'name', label: '名称', fieldType: 'STRING' as const, required: true, key: true, sortOrder: 1 }
]
const CURRENCY_DEF: ConfigDefinition = {
    code: 'CURRENCY', name: '币种', level: 'GLOBAL', description: '', sortOrder: 1, fields: CURRENCY_FIELDS
}
const COUNTRY_DEF: ConfigDefinition = {
    code: 'COUNTRY', name: '国家', level: 'GLOBAL', description: '', sortOrder: 2, fields: COUNTRY_FIELDS
}

function task(reviewStatus: string | null = null) {
    return {
        id: 7,
        type: 'IMPORT',
        title: '导入任务 7',
        status: 'ACTIVE',
        currentStep: 'UPLOAD',
        reviewStatus,
        items: [
            { id: 1, taskId: 7, defCode: 'CURRENCY', sortOrder: 0, status: 'PENDING' },
            { id: 2, taskId: 7, defCode: 'COUNTRY', sortOrder: 1, status: 'PENDING' }
        ],
        settingsJson: null
    }
}

function makeRows(): string[][] {
    const rows: string[][] = [['Alpha', 'A-1'], ['Beta', 'B-1']]
    for (let row = 2; row < 130; row += 1) {
        rows.push([`hit-${row}`, `c-${row}`])
    }
    return rows
}

function makeSheets(): FixtureSheet[] {
    return [
        { sheetName: 'Evaluation Version', sheetIndex: 0, visible: true, headers: ['x'], rows: [['Evaluation']] },
        { sheetName: '_meta', sheetIndex: 1, visible: false, headers: ['x'], rows: [['meta']] },
        { sheetName: '_dict', sheetIndex: 2, visible: false, headers: ['x'], rows: [['dict']] },
        { sheetName: 'AuxHidden', sheetIndex: 3, visible: false, headers: ['a', 'b', 'c', 'd'], rows: [['aux']] },
        { sheetName: 'Data', sheetIndex: 4, visible: true, headers: ['name', 'code'], rows: makeRows() }
    ]
}

async function makeOoxmlBlob(): Promise<Blob> {
    const zip = new JSZip()
    const sheets = [
        { name: 'Evaluation Version', state: '', dimension: 'A1:T20' },
        { name: '_meta', state: ' state="hidden"', dimension: 'A1:C2' },
        { name: '_dict', state: ' state="hidden"', dimension: 'A1:C2' },
        { name: 'AuxHidden', state: ' state="hidden"', dimension: 'A1:D200' },
        { name: 'Data', state: '', dimension: 'A1:B131' }
    ]
    const workbookXml = '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        + '<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">'
        + '<bookViews><workbookView activeTab="4"/></bookViews><sheets>'
        + sheets.map((sheet, index) => `<sheet name="${sheet.name}" sheetId="${index + 1}"${sheet.state} r:id="rId${index + 1}"/>`).join('')
        + '</sheets></workbook>'
    const rels = '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        + '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
        + sheets.map((_, index) => `<Relationship Id="rId${index + 1}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet${index + 1}.xml"/>`).join('')
        + '</Relationships>'
    zip.file('xl/workbook.xml', workbookXml)
    zip.file('xl/_rels/workbook.xml.rels', rels)
    sheets.forEach((sheet, index) => {
        zip.file(`xl/worksheets/sheet${index + 1}.xml`,
            `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>`
            + `<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><dimension ref="${sheet.dimension}"/>`
            + '<sheetData><row r="1"><c r="A1" t="inlineStr"><is><t>SECRET</t></is></c></row></sheetData></worksheet>')
    })
    const buffer = await zip.generateAsync({ type: 'arraybuffer' })
    return new Blob([buffer])
}

const mounted: VueWrapper[] = []
let ooxmlFixtureBlob: Blob

async function mountEditor(): Promise<VueWrapper> {
    const wrapper = mount(ExcelEditorView, {
        attachTo: document.body,
        global: { plugins: [createPinia(), ElementPlus] }
    })
    mounted.push(wrapper)
    await flushPromises()
    await nextTick()
    await flushPromises()
    return wrapper
}

async function runTool(name: string, args: Record<string, unknown>): Promise<Record<string, unknown>> {
    const execution = await executeFrontendTool({ name, args, budgetMs: 5_000 })
    return JSON.parse(execution.result) as Record<string, unknown>
}

beforeEach(async () => {
    setActivePinia(createPinia())
    vi.clearAllMocks()
    ooxmlFixtureBlob = await makeOoxmlBlob()
    routeHolder.route.query.taskId = '7'
    routeHolder.route.query.defCode = 'CURRENCY'
    routerMock.guards.length = 0
    control.loadCounts = {}
    control.instanceSeq = 0
    control.actionWrites = []
    control.rangeSelections = []
    control.selectSheetCalls = []
    control.emitChangeByDef = {}
    control.readOnlyProps = {}
    control.uploadGetBlobCalls = []
    control.templateGetBlobCalls = []
    control.missingUploads = new Set()
    control.reviewStatus = null
    control.sheetsByDef = { CURRENCY: makeSheets(), COUNTRY: makeSheets() }
    control.resetSheets = (defCode: string) => {
        control.sheetsByDef[defCode] = makeSheets()
    }

    http.get.mockImplementation(async (url: string) => {
        if (url === '/tasks/7') {
            return task(control.reviewStatus)
        }
        if (url === '/definitions') {
            return [CURRENCY_DEF, COUNTRY_DEF, { code: 'EXTRA', name: '未选', level: 'GLOBAL', description: '', sortOrder: 3, fields: [] }]
        }
        throw new Error(`unexpected GET ${url}`)
    })
    http.getBlob.mockImplementation(async (url: string) => {
        const templateMatch = /^\/definitions\/([^/]+)\/template$/.exec(url)
        if (templateMatch) {
            control.templateGetBlobCalls.push(url)
            return ooxmlFixtureBlob
        }
        const uploadMatch = /^\/tasks\/7\/files\/([^/]+)\/upload$/.exec(url)
        if (uploadMatch) {
            const code = decodeURIComponent(uploadMatch[1])
            control.uploadGetBlobCalls.push(url)
            if (control.missingUploads.has(code)) {
                throw new ApiError('UPLOAD missing', 404, 'NOT_FOUND', {})
            }
            return ooxmlFixtureBlob
        }
        throw new Error(`unexpected GET blob ${url}`)
    })
    http.put.mockImplementation(async () => undefined)
    http.post.mockImplementation(async () => undefined)
    http.upload.mockImplementation(async () => ({}))
})

afterEach(() => {
    while (mounted.length > 0) {
        mounted.pop()?.unmount()
    }
    document.body.innerHTML = ''
})

describe('ExcelEditorView 工作区与首次/往返导航', () => {
    it('首次路由加载真实 OOXML 往返内容并写入 Workbook D0；sync 只 patch workbookId/workbooks 不写 recentActions/复位任务字段', async () => {
        const wrapper = await mountEditor()
        const workspace = useWorkspaceStore()
        expect(control.loadCounts.CURRENCY).toBe(1)
        expect(wrapper.find('.spread-stub').attributes('data-def-code')).toBe('CURRENCY')
        expect(workspace.pageId).toBe('excel-editor')
        expect(workspace.taskId).toBe('7')
        expect(workspace.taskType).toBe('IMPORT')
        expect(workspace.step).toBe('UPLOAD')
        expect(workspace.workbookId).toBe('7:CURRENCY')
        expect(workspace.workbooks).toEqual([
            { workbookId: '7:CURRENCY', defCode: 'CURRENCY', name: '币种' },
            { workbookId: '7:COUNTRY', defCode: 'COUNTRY', name: '国家' }
        ])
        workspace.clearRecentActions()
        await wrapper.find('button[data-def-code="COUNTRY"]').trigger('click')
        await flushPromises()
        await nextTick()
        await flushPromises()
        expect(workspace.workbookId).toBe('7:COUNTRY')
        expect(workspace.taskId).toBe('7')
        expect(workspace.taskType).toBe('IMPORT')
        expect(workspace.step).toBe('UPLOAD')
        expect(workspace.recentActions).toEqual([])
        wrapper.unmount()
        mounted.pop()
        expect(workspace.workbookId).toBeNull()
        expect(workspace.workbooks).toEqual([])
    })

    it('跨 Workbook 首次/往返导航通过既有上传链 OOXML 结构-only 预检并定位', async () => {
        await mountEditor()
        control.uploadGetBlobCalls.length = 0
        const first = await runTool('excel_navigate', {
            workbookId: '7:COUNTRY', sheetName: 'Data', sheetIndex: 4,
            range: { row: 0, col: 0, rowCount: 1, colCount: 1 }
        })
        expect(first.status).toBe('succeeded')
        expect(first.workbookId).toBe('7:COUNTRY')
        expect(first.activeSheet).toEqual({ sheetName: 'Data', sheetIndex: 4 })
        expect(control.uploadGetBlobCalls).toContain('/tasks/7/files/COUNTRY/upload')
        expect(control.templateGetBlobCalls).toEqual([])
        expect(control.loadCounts.COUNTRY).toBe(1)
        expect(useWorkspaceStore().workbookId).toBe('7:COUNTRY')

        const back = await runTool('excel_navigate', {
            workbookId: '7:CURRENCY', sheetName: 'Data', sheetIndex: 4,
            range: { row: 0, col: 0, rowCount: 1, colCount: 1 }
        })
        expect(back.status).toBe('succeeded')
        expect(back.workbookId).toBe('7:CURRENCY')
        expect(control.uploadGetBlobCalls.filter((url) => url.endsWith('/CURRENCY/upload')).length).toBeGreaterThan(0)
        expect(control.templateGetBlobCalls).toEqual([])
        expect(control.loadCounts.CURRENCY).toBe(2)
        expect(useWorkspaceStore().workbookId).toBe('7:CURRENCY')
    })

    it('首次目标上传文件缺失时回退模板获取链结构-only 预检并成功导航', async () => {
        control.missingUploads.add('COUNTRY')
        await mountEditor()
        const first = await runTool('excel_navigate', {
            workbookId: '7:COUNTRY', sheetName: 'Data', sheetIndex: 4,
            range: { row: 0, col: 0, rowCount: 1, colCount: 1 }
        })
        expect(first.status).toBe('succeeded')
        expect(control.uploadGetBlobCalls).toContain('/tasks/7/files/COUNTRY/upload')
        expect(control.templateGetBlobCalls).toContain('/definitions/COUNTRY/template')
        expect(control.loadCounts.COUNTRY).toBe(1)
    })
})

describe('ExcelEditorView 查找内联展示与即时失效', () => {
    it('内联展示计数/坐标/分页/零匹配并可点击定位，数据变化立即清理', async () => {
        const wrapper = await mountEditor()
        const found = await runTool('excel_find', { workbookId: '7:CURRENCY', searchString: 'hit' })
        expect(found.status).toBe('completed')
        await flushPromises()
        expect(wrapper.find('[data-testid="excel-find-panel"]').exists()).toBe(true)
        expect(wrapper.find('[data-testid="excel-find-summary"]').text()).toContain('共 128 个匹配')
        expect(wrapper.find('[data-testid="excel-find-summary"]').text()).toContain('第 1/3 页')
        expect(wrapper.findAll('[data-testid="excel-find-locate"]')).toHaveLength(50)
        expect(wrapper.find('[data-testid="excel-find-locate"]').text()).toContain('Data 第 4 行，第 1 列')

        await wrapper.find('[data-testid="excel-find-next"]').trigger('click')
        await flushPromises()
        expect(wrapper.find('[data-testid="excel-find-summary"]').text()).toContain('第 2/3 页')
        expect(wrapper.findAll('[data-testid="excel-find-locate"]')).toHaveLength(50)
        await wrapper.find('[data-testid="excel-find-next"]').trigger('click')
        await flushPromises()
        expect(wrapper.find('[data-testid="excel-find-summary"]').text()).toContain('第 3/3 页')
        expect(wrapper.findAll('[data-testid="excel-find-locate"]')).toHaveLength(28)
        await wrapper.find('[data-testid="excel-find-locate"]').trigger('click')
        await flushPromises()
        expect(control.rangeSelections).toEqual([{ row: 102, col: 0, rowCount: 1, colCount: 1 }])

        const zero = await runTool('excel_find', { workbookId: '7:CURRENCY', searchString: 'NoSuchText' })
        expect(zero.status).toBe('completed')
        await flushPromises()
        expect(wrapper.find('[data-testid="excel-find-summary"]').text()).toContain('共 0 个匹配')
        expect(wrapper.find('[data-testid="excel-find-zero"]').exists()).toBe(true)
        expect(wrapper.findAll('[data-testid="excel-find-locate"]')).toHaveLength(0)

        control.emitChangeByDef.CURRENCY?.()
        await flushPromises()
        await nextTick()
        expect(wrapper.find('[data-testid="excel-find-panel"]').exists()).toBe(false)
    })

    it('结果内容只本地展示，不进入模型结果或 ElMessage 提示', async () => {
        await mountEditor()
        const execution = await executeFrontendTool({
            name: 'excel_find', args: { workbookId: '7:CURRENCY', searchString: 'hit' }, budgetMs: 5_000
        })
        expect(execution.result).not.toContain('hit-')
        expect(execution.result).not.toContain('128')
        const warning = vi.mocked(ElMessage.warning)
        expect(warning.mock.calls.flat().join(' ')).not.toContain('hit-')
    })
})

describe('ExcelEditorView 只读守卫与生命周期清理', () => {
    it('复核锁下 grid 只读且 replace 写前拒绝零写入', async () => {
        control.reviewStatus = 'PENDING_REVIEW'
        const wrapper = await mountEditor()
        expect(wrapper.find('.spread-stub').attributes('data-readonly')).toBe('true')
        expect(control.readOnlyProps.CURRENCY).toBe('true')
        const result = await runTool('excel_replace', {
            workbookId: '7:CURRENCY', searchString: 'Alpha', replacement: 'Beta'
        })
        expect(result).toEqual({ status: 'rejected' })
        expect(control.actionWrites).toEqual([])
        expect(control.sheetsByDef.CURRENCY[4].rows[0][0]).toBe('Alpha')
    })

    it('手动切换 Workbook 清理旧计划/恢复资格', async () => {
        const wrapper = await mountEditor()
        const replaced = await runTool('excel_replace', {
            workbookId: '7:CURRENCY', searchString: 'Alpha', replacement: 'Beta'
        })
        expect(replaced.status).toBe('succeeded')
        expect(control.sheetsByDef.CURRENCY[4].rows[0][0]).toBe('Beta')
        await wrapper.find('button[data-def-code="COUNTRY"]').trigger('click')
        await flushPromises()
        await nextTick()
        await flushPromises()
        expect(useWorkspaceStore().workbookId).toBe('7:COUNTRY')
        const undo = await runTool('excel_history', { action: 'UNDO' })
        expect(undo.status).toBe('rejected')
        expect(undo.appliedSteps).toBe(0)
    })

    it('重载清理旧计划/恢复资格', async () => {
        const wrapper = await mountEditor()
        const replaced = await runTool('excel_replace', {
            workbookId: '7:CURRENCY', searchString: 'Alpha', replacement: 'Beta'
        })
        expect(replaced.status).toBe('succeeded')
        const state = (wrapper.vm as unknown as { $: { setupState: { reloadActive: () => Promise<void> } } }).$.setupState
        await state.reloadActive()
        await flushPromises()
        expect(control.loadCounts.CURRENCY).toBe(2)
        expect(control.sheetsByDef.CURRENCY[4].rows[0][0]).toBe('Alpha')
        const undo = await runTool('excel_history', { action: 'UNDO' })
        expect(undo.status).toBe('rejected')
        expect(undo.appliedSteps).toBe(0)
    })
})
