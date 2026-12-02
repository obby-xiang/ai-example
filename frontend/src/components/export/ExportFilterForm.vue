<template>
  <FormRenderer
      :schema="plan.form"
      :submitting="submitting"
      :error="error"
      :readonly="readonly"
      :advanced-collapsible="false"
      :business-write-blocked="businessWriteBlocked"
      :read-only-reason="readOnlyReason"
      :read-only-reason-tone="readOnlyReasonTone"
      :initial-values="initialValues"
      :full-title="t('exportFilter.allDataHint')"
      :option-loader="loadOptions"
      flat
      @draft="updateDraft"
      @submit="submit"
      @cancel="emit('cancel')"
  />
</template>

<script setup lang="ts">
import {computed} from 'vue'
import {useI18n} from 'vue-i18n'
import FormRenderer from '@/components/AiPanel/FormRenderer.vue'
import type {ExportFilterItemInput, ExportFilterSchema} from '@/types/export-filter'
import {exportFilterApi} from '@/api/export-filter'
import {
  createExportFilterFormPlan,
  exportFilterInitialValues,
  exportFilterItems
} from '@/utils/export-filter-form'

const props = withDefaults(defineProps<{
  schema: ExportFilterSchema[]
  modelValue: ExportFilterItemInput[]
  submitting?: boolean
  error?: string | null
  readonly?: boolean
  businessWriteBlocked?: boolean
  readOnlyReason?: string | null
  readOnlyReasonTone?: 'neutral' | 'error'
}>(), {
  submitting: false,
  error: null,
  readonly: false,
  businessWriteBlocked: false,
  readOnlyReason: null,
  readOnlyReasonTone: 'error'
})

const emit = defineEmits<{
  'update:modelValue': [value: ExportFilterItemInput[]]
  submit: [value: ExportFilterItemInput[]]
  cancel: []
}>()

const {t} = useI18n()

const plan = computed(() => createExportFilterFormPlan(props.schema, props.modelValue, {
  commonTitle: t('exportFilter.commonFilters')
}))
const initialValues = computed(() => exportFilterInitialValues(plan.value))

async function loadOptions(provider: string) {
  if (provider === 'tax-units') {
    const units = await exportFilterApi.taxUnits()
    return units.map((unit) => ({
      value: unit.taxCalcCommunityCode,
      label: `${unit.taxCalcCommunityCode} · ${unit.taxCalcCommunityName} · ${unit.taxCalcCommunityNameAlias} · ${unit.territoryCode}`
    }))
  }
  return exportFilterApi.options(provider)
}

function updateDraft(values: Record<string, unknown>): void {
  emit('update:modelValue', exportFilterItems(plan.value, values))
}

function submit(values: Record<string, unknown>): void {
  const items = exportFilterItems(plan.value, values)
  emit('update:modelValue', items)
  emit('submit', items)
}
</script>
