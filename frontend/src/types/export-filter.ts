export type ExportFilterControl = 'EXACT_TEXT' | 'FUZZY_TEXT' | 'SINGLE_SELECT' | 'MULTI_SELECT'

export interface ExportFilterOption {
    value: string
    label?: string
}

export interface TaxUnitOption {
    taxCalcCommunityCode: string
    taxCalcCommunityName: string
    taxCalcCommunityNameAlias: string
    territoryCode: string
    enableFlag: string
    effectiveDate: string
    disableDate: string
}

export interface ExportFilterField {
    key: string
    label: string
    control: ExportFilterControl
    required: boolean
    optionProvider?: string
    options?: ExportFilterOption[]
}

export interface ExportFilterSchema {
    defCode: string
    defName?: string
    level?: 'GLOBAL' | 'COUNTRY' | 'TAX_UNIT'
    fields: ExportFilterField[]
}

export type ExportFilterConditionValue = string | string[]

export interface ExportFilterItemInput {
    defCode: string
    conditions: Record<string, ExportFilterConditionValue>
}

export interface ExportJobInput {
    taskId: number | string
    items: ExportFilterItemInput[]
    revision: number | string
    fingerprint: string
}

export interface ExportFilterSchemaResponse {
    schema: ExportFilterSchema[]
    currentValues: ExportFilterItemInput[]
    revision: number | string
    fingerprint: string
}
