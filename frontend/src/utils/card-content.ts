import {isEmpty, toLower, toUpper, trim} from 'lodash'
import {translate} from '@/composables/useCopy'

const PUBLIC_ENUM_CODE_RE = /^[A-Z][A-Z0-9_]{0,63}$/

function enumRaw(value: unknown): string {
    return typeof value === 'string' ? trim(value) : trim(String(value ?? ''))
}

function unknownEnumText(value: unknown): string {
    const raw = enumRaw(value)
    return PUBLIC_ENUM_CODE_RE.test(raw)
        ? translate('ai.value.unknownWithCode', {code: raw})
        : translate('ai.value.unknown')
}

function translated(key: string, value: unknown): string {
    const localized = translate(key)
    return localized === key ? unknownEnumText(value) : localized
}

export function taskTypeText(value: unknown): string {
    const raw = enumRaw(value)
    switch (toUpper(raw)) {
        case 'EXPORT':
            return translate('views.tasks.exportType')
        case 'IMPORT':
            return translate('views.tasks.importType')
        default:
            return unknownEnumText(raw)
    }
}

export function jobTypeText(value: unknown): string {
    const raw = enumRaw(value)
    switch (toUpper(raw)) {
        case 'EXPORT':
            return translate('tool.start_export.title')
        case 'PRECHECK':
            return translate('tool.import.startPrecheck.title')
        case 'IMPORT':
            return translate('tool.import.startImport.title')
        case 'PUBLISH':
            return translate('tool.import.startPublish.title')
        default:
            return unknownEnumText(raw)
    }
}

export function configLevelText(value: unknown): string {
    const raw = enumRaw(value)
    switch (toUpper(raw)) {
        case 'GLOBAL':
            return translated('ai.values.level.GLOBAL', raw)
        case 'COUNTRY':
            return translated('ai.values.level.COUNTRY', raw)
        case 'TAX_UNIT':
            return translated('ai.values.level.TAX_UNIT', raw)
        default:
            return unknownEnumText(raw)
    }
}

export function importModeText(value: unknown): string {
    const raw = enumRaw(value)
    switch (toUpper(raw)) {
        case 'MERGE':
            return translate('views.import.mergeMode')
        case 'REPLACE':
            return translate('views.import.replaceMode')
        case 'ADD':
            return translated('ai.values.mode.ADD', raw)
        default:
            return unknownEnumText(raw)
    }
}

export function taskStepText(value: unknown): string {
    const raw = enumRaw(value)
    switch (toUpper(raw)) {
        case 'SELECT_DEFS':
            return translate('views.export.steps.select')
        case 'EXPORT':
            return translate('views.export.steps.export')
        case 'UPLOAD':
            return translate('views.import.steps.upload')
        case 'PRECHECK':
            return translate('views.import.steps.check')
        case 'IMPORT':
            return translate('views.import.steps.import')
        case 'PUBLISH':
            return translate('views.import.steps.publish')
        case 'DONE':
            return translated('ai.values.step.DONE', raw)
        default:
            return unknownEnumText(raw)
    }
}

export function workspacePageText(value: unknown): string {
    const raw = enumRaw(value)
    return translated(`ai.workspace.page.${toLower(raw)}`, raw)
}

export function sheetScopeText(value: unknown): string {
    const raw = enumRaw(value)
    return translated(`ai.values.scope.${raw}`, raw)
}

export function textFormatText(value: unknown): string {
    const raw = enumRaw(value)
    return translated(`ai.gf.formats.${toLower(raw)}`, raw)
}

export function configFieldTypeText(value: unknown): string {
    const raw = enumRaw(value)
    return translated(`views.definitions.types.${toUpper(raw)}`, raw)
}

function taskStatusText(value: string): string {
    const raw = enumRaw(value)
    switch (toUpper(raw)) {
        case 'ACTIVE':
            return translate('views.tasks.active')
        case 'COMPLETED':
            return translate('views.tasks.completed')
        case 'CANCELLED':
            return translate('views.tasks.cancelled')
        case 'FAILED':
            return translate('views.tasks.failed')
        default:
            return translated(`tool.status.${toLower(raw)}`, raw)
    }
}

const FIELD_LABEL_KEYS: Record<string, string> = {
    taskId: 'ai.fields.taskId',
    jobId: 'ai.fields.jobId',
    defCode: 'ai.fields.defCode',
    defCodes: 'ai.fields.defCodes',
    codes: 'ai.fields.codes',
    code: 'ai.fields.code',
    type: 'ai.fields.type',
    taskType: 'ai.fields.type',
    task: 'ai.fields.type',
    title: 'ai.fields.title',
    conditions: 'ai.fields.conditions',
    predicate: 'ai.fields.conditions',
    scope: 'ai.fields.scope',
    format: 'ai.fields.format',
    level: 'ai.fields.level',
    mode: 'ai.fields.mode',
    option: 'ai.fields.option',
    step: 'ai.fields.step',
    page: 'ai.fields.page',
    jobType: 'ai.fields.jobType',
    status: 'ai.fields.status',
    filename: 'ai.fields.filename',
    accept: 'ai.fields.accept',
    query: 'ai.fields.query',
    term: 'ai.fields.term',
    search: 'ai.fields.search',
    replace: 'ai.fields.replace',
    groupBy: 'ai.fields.groupBy',
    columnCode: 'ai.fields.columnCode',
    columnCodes: 'ai.fields.columnCodes',
    metrics: 'ai.fields.metrics',
    sort: 'ai.fields.sort',
    limit: 'ai.fields.limit',
    rules: 'ai.fields.rules',
    caseMode: 'ai.fields.caseMode',
    commit: 'ai.fields.commit',
    preview: 'ai.fields.preview',
    set: 'ai.fields.set',
    distributionBy: 'ai.fields.distributionBy',
    regions: 'ai.fields.regions',
    kinds: 'ai.fields.kinds',
    text: 'ai.fields.text',
    value: 'ai.fields.value',
    note: 'ai.fields.note',
    delta: 'ai.fields.delta',
    block: 'ai.fields.block',
    rowRange: 'ai.fields.rowRange',
    match: 'ai.fields.match',
    ignoreCase: 'ai.fields.ignoreCase',
    fieldType: 'ai.fields.fieldType',
    maxChars: 'ai.fields.maxChars',
    offset: 'ai.fields.offset',
    workbookId: 'ai.fields.workbookId',
    sheet: 'ai.fields.sheet',
    range: 'ai.fields.range',
    searchString: 'ai.fields.searchString',
    replacement: 'ai.fields.replacement',
    searchTarget: 'ai.fields.searchTarget',
    searchOrder: 'ai.fields.searchOrder',
    matchCase: 'ai.fields.matchCase',
    wholeCell: 'ai.fields.wholeCell',
    useWildcard: 'ai.fields.useWildcard',
    action: 'ai.fields.action',
    steps: 'ai.fields.steps'
}

const INTERNAL_FIELDS = new Set([
    'runid',
    'toolcallid',
    'fileid',
    'sessionid',
    'messageid',
    'ref',
    'epoch',
    'path',
    'url',
    'endpoint',
    'baseurl',
    'filepath',
    'fileurl',
    'downloadurl',
    'reporthash',
    'openwizard',
    'independent',
    'definitiondisplaysnapshot'
])

export function canShowCardField(key: string): boolean {
    return !INTERNAL_FIELDS.has(toLower(key.replace(/[_-]/g, '')))
}

export function cardFieldLabel(key: string): string {
    const labelKey = FIELD_LABEL_KEYS[key]
    return labelKey === undefined ? key : translate(labelKey)
}

function scalarCardFieldValue(key: string, value: unknown): string | undefined {
    if (typeof value !== 'string') {
        return undefined
    }
    switch (key) {
        case 'type':
        case 'taskType':
        case 'task':
            return taskTypeText(value)
        case 'jobType':
            return jobTypeText(value)
        case 'level':
            return configLevelText(value)
        case 'mode':
        case 'option':
            return importModeText(value)
        case 'step':
            return taskStepText(value)
        case 'page':
            return workspacePageText(value)
        case 'scope':
            return sheetScopeText(value)
        case 'format':
            return textFormatText(value)
        case 'fieldType':
            return configFieldTypeText(value)
        case 'match':
            return translated(`ai.values.match.${value}`, value)
        case 'preview':
            return translated(`ai.values.preview.${value}`, value)
        case 'sort':
            return translated(`ai.values.sort.${value}`, value)
        case 'metrics':
            return translated(`ai.values.metric.${value}`, value)
        case 'status':
            return taskStatusText(value)
        default:
            return undefined
    }
}

export function localizedCardFieldValue(key: string, value: unknown): string | undefined {
    if (Array.isArray(value)) {
        if (isEmpty(value)) {
            return undefined
        }
        const items = value.map((item) => scalarCardFieldValue(key, item))
        if (items.every((item) => item !== undefined)) {
            return items.join(translate('ai.value.listSeparator'))
        }
        return undefined
    }
    return scalarCardFieldValue(key, value)
}
