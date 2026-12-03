import type {
    ExportFilterItemInput,
    ExportFilterSchema,
    ExportFilterField
} from '@/types/export-filter'
import type {FormFieldSpec, FormSpec} from '@/types/form-schema'

export interface ExportFilterFieldBinding {
    formKey: string
    defCode: string | null
    conditionKey: string
}

export interface ExportFilterFormPlan {
    form: FormSpec
    bindings: ExportFilterFieldBinding[]
    commonTargets: string[]
    selectedItems: ExportFilterItemInput[]
}

export interface ExportFilterFormLabels {
    commonTitle: string
}

export function createExportFilterFormPlan(
    schema: readonly ExportFilterSchema[],
    currentValues: readonly ExportFilterItemInput[],
    labels: ExportFilterFormLabels
): ExportFilterFormPlan {
    const selectedCodes = new Set(currentValues.map((item) => item.defCode))
    const selectedSchema = schema.filter((entry) => selectedCodes.has(entry.defCode))
    const taxUnitSchema = selectedSchema.filter((entry) => entry.level === 'TAX_UNIT')
    const commonField = taxUnitSchema.flatMap((entry) => entry.fields)
        .find((field) => field.key === 'taxCalcCommunityCode')
    const normalizedCommonValues = new Map<string, string>()
    const commonOwners = taxUnitSchema.filter((entry) => {
        const value = currentValues.find((item) => item.defCode === entry.defCode)
            ?.conditions.taxCalcCommunityCode
        normalizedCommonValues.set(entry.defCode,
            JSON.stringify(Array.isArray(value) ? [...new Set(value)] : value ?? ''))
        return Array.isArray(value) ? value.length > 0 : value !== undefined && value !== ''
    })
    const firstCommonValue = commonOwners.length > 0
        ? normalizedCommonValues.get(commonOwners[0]!.defCode)
        : undefined
    const hasDistinctCommonValues = commonOwners
        .some((entry) => normalizedCommonValues.get(entry.defCode) !== firstCommonValue)
    const useCommonField = commonField !== undefined && !hasDistinctCommonValues
    const fields: FormFieldSpec[] = useCommonField ? [{
        ...toExportFormField(commonField, 'common_tax_unit'),
        sectionKey: '__common__',
        sectionTitle: labels.commonTitle
    }] : []
    const bindings: ExportFilterFieldBinding[] = useCommonField
        ? [{formKey: 'common_tax_unit', defCode: null, conditionKey: 'taxCalcCommunityCode'}]
        : []
    const commonTargets = useCommonField
        ? (commonOwners.length > 0 ? commonOwners : taxUnitSchema).map((entry) => entry.defCode)
        : []
    selectedSchema.forEach((entry, entryIndex) => {
        let sectionPending = true
        entry.fields.forEach((field) => {
            const currentCommonValue = currentValues.find((item) => item.defCode === entry.defCode)
                ?.conditions.taxCalcCommunityCode
            const hasLegacyCommonValue = entry.level === undefined
                && (Array.isArray(currentCommonValue) ? currentCommonValue.length > 0 : currentCommonValue !== undefined)
            if (field.key === 'taxCalcCommunityCode'
                && ((entry.level === 'TAX_UNIT' && useCommonField)
                    || (entry.level !== undefined && entry.level !== 'TAX_UNIT')
                    || (entry.level === undefined && !hasLegacyCommonValue))) {
                return
            }
            const formKey = `def${entryIndex}_${field.key}`
            const adapted = toExportFormField(field, formKey)
            fields.push({
                ...adapted,
                ...(sectionPending ? {
                    sectionKey: entry.defCode,
                    sectionTitle: entry.defName ?? entry.defCode,
                    sectionHint: entry.defName === undefined ? undefined : entry.defCode
                } : {})
            })
            sectionPending = false
            bindings.push({formKey, defCode: entry.defCode, conditionKey: field.key})
        })
    })
    return {
        form: {scenario: 'FILTER', fields},
        bindings,
        commonTargets,
        selectedItems: currentValues.map((item) => ({
            defCode: item.defCode,
            conditions: {...item.conditions}
        }))
    }
}

function toExportFormField(field: ExportFilterField, formKey: string): FormFieldSpec {
    const base = {key: formKey, label: field.label, required: field.required}
    if (field.control === 'EXACT_TEXT' || field.control === 'FUZZY_TEXT') {
        return {...base, type: 'text'}
    }
    if (field.control === 'SINGLE_SELECT') {
        return {
            ...base,
            type: 'enum',
            variant: 'radio',
            defaultValue: '',
            ...(field.options === undefined ? {} : {options: field.options}),
            ...(field.options === undefined && field.optionProvider
                ? {optionsFrom: {dependsOn: '', sourceId: field.optionProvider}}
                : {})
        }
    }
    return {
        ...base,
        type: 'multi_select',
        defaultValue: [],
        ...(field.options === undefined ? {} : {options: field.options}),
        ...(field.key === 'taxCalcCommunityCode'
            ? {optionsFrom: {dependsOn: '', sourceId: 'tax-units'}}
            : field.options === undefined && field.optionProvider
                ? {optionsFrom: {dependsOn: '', sourceId: field.optionProvider}}
                : {})
    }
}

export function exportFilterInitialValues(plan: ExportFilterFormPlan): Record<string, unknown> {
    const values: Record<string, unknown> = {}
    for (const binding of plan.bindings) {
        const defCode = binding.defCode ?? plan.commonTargets[0]
        const item = plan.selectedItems.find((candidate) => candidate.defCode === defCode)
        values[binding.formKey] = item?.conditions[binding.conditionKey] ?? ''
    }
    return values
}

export function exportFilterItems(
    plan: ExportFilterFormPlan,
    values: Record<string, unknown>
): ExportFilterItemInput[] {
    const items = plan.selectedItems.map((item) => ({
        defCode: item.defCode,
        conditions: {}
    }))
    for (const binding of plan.bindings) {
        if (binding.defCode === null) {
            for (const item of items) {
                if (plan.commonTargets.includes(item.defCode)) {
                    writeCondition(item, binding.conditionKey, values[binding.formKey])
                }
            }
            continue
        }
        const item = items.find((candidate) => candidate.defCode === binding.defCode)
        if (!item) {
            continue
        }
        writeCondition(item, binding.conditionKey, values[binding.formKey])
    }
    return items
}

function writeCondition(item: ExportFilterItemInput, key: string, value: unknown): void {
    const normalized = Array.isArray(value) ? [...new Set(value)] : value
    if ((typeof normalized === 'string' && normalized.trim() !== '')
        || (Array.isArray(normalized) && normalized.length > 0)) {
        item.conditions[key] = normalized as string | string[]
    } else {
        delete item.conditions[key]
    }
}
