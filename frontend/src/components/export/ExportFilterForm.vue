<template>
  <FormRenderer
      :schema="plan.form"
      :submitting="submitting"
      :error="error"
      :readonly="readonly"
      :business-write-blocked="businessWriteBlocked"
      :read-only-reason="readOnlyReason"
      :read-only-reason-tone="readOnlyReasonTone"
      :action-hint="actionHint"
      :initial-values="initialValues"
      :option-loader="loadOptions"
      :readonly-options="true"
      @draft="updateDraft"
      @submit="submit"
      @cancel="emit('cancel')"
  />
</template>

<script lang="ts">
import type {FormFieldOption} from '@/types/form-schema'

/**
 * 固定筛选选项源的模块级在途表：多张历史筛选卡共享同一次全量请求；
 * settle 即删，不做长期缓存，也不自动重试。失败时只读态只显示编码，错误走既有日志诊断。
 */
const inflightProviderOptions = new Map<string, Promise<readonly FormFieldOption[]>>()
</script>

<script setup lang="ts">
import {computed} from 'vue'
import {useI18n} from 'vue-i18n'
import {isEmpty, trim} from 'lodash'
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
  actionHint?: string
}>(), {
  submitting: false,
  error: null,
  readonly: false,
  businessWriteBlocked: false,
  readOnlyReason: null,
  readOnlyReasonTone: 'error',
  actionHint: ''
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

async function loadOptions(provider: string): Promise<readonly FormFieldOption[]> {
  const inflight = inflightProviderOptions.get(provider)
  if (inflight !== undefined) {
    return inflight
  }
  const request = (async (): Promise<readonly FormFieldOption[]> => {
    if (provider === 'tax-units') {
      const units = await exportFilterApi.taxUnits()
      return units.map((unit) => {
        const code = trim(String(unit.taxCalcCommunityCode ?? ''))
        const name = trim(String(unit.taxCalcCommunityName ?? ''))
        return {
          value: unit.taxCalcCommunityCode,
          label: !isEmpty(code) && !isEmpty(name) ? `${code} - ${name}` : String(unit.taxCalcCommunityCode ?? '')
        }
      })
    }
    return exportFilterApi.options(provider)
  })()
  inflightProviderOptions.set(provider, request)
  const settle = (): void => {
    if (inflightProviderOptions.get(provider) === request) {
      inflightProviderOptions.delete(provider)
    }
  }
  void request.then(settle, settle)
  return request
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
