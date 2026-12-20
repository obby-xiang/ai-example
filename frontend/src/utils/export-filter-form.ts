import {find, isEmpty, isArray, isString, trim, uniq} from 'lodash'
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

export const EXPORT_FILTER_COMMON_TAX_UNIT_FIELD: ExportFilterField = {
    key: 'taxCalcCommunityCode',
    label: '计税单元',
    control: 'MULTI_SELECT',
    required: false
}

export function exportFilterCommonTaxUnitField(schema: readonly ExportFilterSchema[]): ExportFilterField {
    return schema.flatMap((entry) => entry.fields)
        .find((field) => field.key === 'taxCalcCommunityCode')
        ?? EXPORT_FILTER_COMMON_TAX_UNIT_FIELD
}

export function createExportFilterFormPlan(
    schema: readonly ExportFilterSchema[],
    currentValues: readonly ExportFilterItemInput[],
    labels: ExportFilterFormLabels
): ExportFilterFormPlan {
    const selectedCodes = new Set(currentValues.map((item) => item.defCode))
    const selectedSchema = schema.filter((entry) => selectedCodes.has(entry.defCode))
    const commonField = exportFilterCommonTaxUnitField(selectedSchema)
    const fields: FormFieldSpec[] = [{
        ...toExportFormField(commonField, 'common_tax_unit'),
        sectionKey: '__common__',
        sectionTitle: labels.commonTitle
    }]
    const bindings: ExportFilterFieldBinding[] = [
        {formKey: 'common_tax_unit', defCode: null, conditionKey: 'taxCalcCommunityCode'}
    ]
    const commonTargets = selectedSchema
        .filter((entry) => entry.level === 'TAX_UNIT')
        .map((entry) => entry.defCode)
    selectedSchema.forEach((entry, entryIndex) => {
        let sectionPending = true
        entry.fields.forEach((field) => {
            if (field.key === 'taxCalcCommunityCode') {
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
        form: {fields},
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
                ? {optionsFrom: {sourceId: field.optionProvider}}
                : {})
        }
    }
    return {
        ...base,
        type: 'multi_select',
        defaultValue: [],
        ...(field.options === undefined ? {} : {options: field.options}),
        ...(field.key === 'taxCalcCommunityCode'
            ? {optionsFrom: {sourceId: 'tax-units'}}
            : field.options === undefined && field.optionProvider
                ? {optionsFrom: {sourceId: field.optionProvider}}
                : {})
    }
}

export function exportFilterInitialValues(plan: ExportFilterFormPlan): Record<string, unknown> {
    const values: Record<string, unknown> = {}
    for (const binding of plan.bindings) {
        if (binding.defCode === null) {
            const sourceCode = find(plan.commonTargets, (candidateCode) => {
                const value = plan.selectedItems
                    .find((item) => item.defCode === candidateCode)?.conditions[binding.conditionKey]
                return isArray(value) ? !isEmpty(value) : value !== undefined && value !== ''
            })
            const source = sourceCode === undefined
                ? undefined
                : plan.selectedItems.find((item) => item.defCode === sourceCode)
            values[binding.formKey] = source?.conditions[binding.conditionKey] ?? ''
            continue
        }
        const item = plan.selectedItems.find((candidate) => candidate.defCode === binding.defCode)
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
    const normalized = Array.isArray(value) ? uniq(value) : value
    if ((isString(normalized) && !isEmpty(trim(normalized)))
        || (Array.isArray(normalized) && !isEmpty(normalized))) {
        item.conditions[key] = normalized as string | string[]
    } else {
        delete item.conditions[key]
    }
}
