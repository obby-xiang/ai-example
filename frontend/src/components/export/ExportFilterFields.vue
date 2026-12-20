<template>
  <div class="flex flex-col gap-[12px]" data-testid="export-filter-fields">
    <fieldset
        class="min-w-0 rounded-[8px] border border-solid border-[#e3e6ea] px-[12px] py-[10px]"
        data-testid="filter-group-__common__"
    >
      <legend class="px-[4px] text-[13px] font-semibold text-[#1f2328]">{{ t('exportFilter.commonFilters') }}</legend>
      <label class="mb-[4px] block text-[12.5px] text-[#1f2328]" :for="inputId('__common__', commonTaxUnitField.key)">
        {{ commonTaxUnitField.label }}
      </label>
      <span
          v-if="optionState('__common__', commonTaxUnitField.key).loading"
          class="mb-[4px] block text-[12px] text-[#57606a]"
          role="status"
          :data-testid="`options-loading-__common__-${commonTaxUnitField.key}`"
      >{{ t('exportFilter.optionsLoading') }}</span>
      <div
          v-if="optionState('__common__', commonTaxUnitField.key).error"
          class="mb-[4px] flex items-center gap-[8px] text-[12px] text-[#c0392b]"
          role="alert"
          :data-testid="`options-error-__common__-${commonTaxUnitField.key}`"
      >
        <span>{{ t('exportFilter.optionsError') }}</span>
        <button
            type="button"
            class="min-h-[32px] rounded-[6px] border border-solid border-[#8b949e] bg-white px-[8px] text-[#1f2328]"
            :data-testid="`options-retry-__common__-${commonTaxUnitField.key}`"
            @click="loadOptions('__common__', commonTaxUnitField)"
        >{{ t('exportFilter.retry') }}
        </button>
      </div>
      <TaxUnitMultiSelect
          :id="inputId('__common__', commonTaxUnitField.key)"
          :data-testid="`filter-__common__-${commonTaxUnitField.key}`"
          :model-value="commonTaxUnitValue()"
          :options="optionsFor('__common__', commonTaxUnitField)"
          :append-to="appendTo"
          @update:model-value="updateCommonTaxUnits"
      />
      <span
          v-if="!isEmpty(fieldError('__common__', commonTaxUnitField.key))"
          class="mt-[4px] block text-[12px] text-[#c0392b]"
          role="alert"
          :data-testid="`field-error-__common__-${commonTaxUnitField.key}`"
      >{{ fieldError('__common__', commonTaxUnitField.key) }}</span>
    </fieldset>
    <fieldset
        v-for="entry in dedicatedSchema"
        :key="entry.defCode"
        class="min-w-0 rounded-[8px] border border-solid border-[#e3e6ea] px-[12px] py-[10px]"
        :data-testid="`filter-group-${entry.defCode}`"
    >
      <legend class="px-[4px] text-[13px] font-semibold text-[#1f2328]">{{ entry.defCode }}</legend>
      <div class="flex flex-col gap-[10px]">
        <div v-for="field in entry.fields" :key="field.key">
          <label class="mb-[4px] block text-[12.5px] text-[#1f2328]" :for="inputId(entry.defCode, field.key)">
            {{ field.label }}<span v-if="field.required" aria-hidden="true"> *</span>
          </label>
          <span
              v-if="optionState(entry.defCode, field.key).loading"
              class="mb-[4px] block text-[12px] text-[#57606a]"
              role="status"
              :data-testid="`options-loading-${entry.defCode}-${field.key}`"
          >{{ t('exportFilter.optionsLoading') }}</span>
          <div
              v-if="optionState(entry.defCode, field.key).error"
              class="mb-[4px] flex items-center gap-[8px] text-[12px] text-[#c0392b]"
              role="alert"
              :data-testid="`options-error-${entry.defCode}-${field.key}`"
          >
            <span>{{ t('exportFilter.optionsError') }}</span>
            <button
                type="button"
                class="min-h-[32px] rounded-[6px] border border-solid border-[#8b949e] bg-white px-[8px] text-[#1f2328]"
                :data-testid="`options-retry-${entry.defCode}-${field.key}`"
                @click="loadOptions(entry.defCode, field)"
            >{{ t('exportFilter.retry') }}
            </button>
          </div>
          <span
              v-if="hasUnavailableSingleValue(entry.defCode, field)"
              class="mb-[4px] block text-[12px] text-[#57606a]"
              :data-testid="`current-${entry.defCode}-${field.key}`"
          >{{ t('exportFilter.currentSelection', { value: textValue(entry.defCode, field.key) }) }}</span>
          <input
              v-if="field.control === 'EXACT_TEXT' || field.control === 'FUZZY_TEXT'"
              :id="inputId(entry.defCode, field.key)"
              class="min-h-[32px] w-full rounded-[6px] border border-solid border-[#8b949e] px-[8px] py-[5px] text-[13px]"
              :name="`${entry.defCode}.${field.key}`"
              :data-testid="`filter-${entry.defCode}-${field.key}`"
              :required="field.required"
              :value="textValue(entry.defCode, field.key)"
              :aria-invalid="!isEmpty(fieldError(entry.defCode, field.key))"
              :aria-describedby="!isEmpty(fieldError(entry.defCode, field.key)) ? `${inputId(entry.defCode, field.key)}-error` : undefined"
              type="text"
              @input="updateText(entry.defCode, field.key, $event)"
          />
          <div v-else-if="field.control === 'SINGLE_SELECT'" class="flex flex-wrap gap-[8px]">
            <label class="inline-flex min-h-[32px] items-center gap-[4px] text-[13px]">
              <input
                  type="radio"
                  :name="`${entry.defCode}.${field.key}`"
                  value=""
                  :checked="isEmpty(textValue(entry.defCode, field.key))"
                  :data-testid="`filter-${entry.defCode}-${field.key}-all`"
                  @change="updateValue(entry.defCode, field.key, '')"
              />
              {{ t('exportFilter.allDataOption') }}
            </label>
            <label
                v-for="option in optionsFor(entry.defCode, field)"
                :key="option.value"
                class="inline-flex min-h-[32px] items-center gap-[4px] text-[13px]"
            >
              <input
                  type="radio"
                  :name="`${entry.defCode}.${field.key}`"
                  :value="option.value"
                  :checked="textValue(entry.defCode, field.key) === option.value"
                  :data-testid="`filter-${entry.defCode}-${field.key}`"
                  @change="updateValue(entry.defCode, field.key, option.value)"
              />
              {{ option.label ?? option.value }}
            </label>
          </div>
          <div v-else class="flex flex-wrap gap-[8px]">
            <label
                v-for="option in optionsFor(entry.defCode, field)"
                :key="option.value"
                class="inline-flex min-h-[32px] items-center gap-[4px] text-[13px]"
            >
              <input
                  type="checkbox"
                  :name="`${entry.defCode}.${field.key}`"
                  :value="option.value"
                  :checked="multiValue(entry.defCode, field.key).includes(option.value)"
                  :data-testid="`filter-${entry.defCode}-${field.key}-option`"
                  @change="toggleMulti(entry.defCode, field.key, option.value)"
              />
              {{ option.label ?? option.value }}
            </label>
          </div>
          <span
              v-if="!isEmpty(fieldError(entry.defCode, field.key))"
              :id="`${inputId(entry.defCode, field.key)}-error`"
              class="mt-[4px] block text-[12px] text-[#c0392b]"
              role="alert"
              :data-testid="`field-error-${entry.defCode}-${field.key}`"
          >{{ fieldError(entry.defCode, field.key) }}</span>
        </div>
      </div>
    </fieldset>
  </div>
</template>

<script setup lang="ts">
import {computed, onMounted, reactive, ref, watch} from 'vue'
import {useI18n} from 'vue-i18n'
import {isEmpty, isArray, isString, join, size, trim, uniq} from 'lodash'
import TaxUnitMultiSelect from '@/components/export/TaxUnitMultiSelect.vue'
import {exportFilterApi} from '@/api/export-filter'
import {EXPORT_FILTER_COMMON_TAX_UNIT_FIELD} from '@/utils/export-filter-form'
import {logCaughtError} from '@/utils/log-caught-error'
import type {
  ExportFilterField,
  ExportFilterItemInput,
  ExportFilterOption,
  ExportFilterSchema
} from '@/types/export-filter'

const props = withDefaults(defineProps<{
  schema: ExportFilterSchema[]
  modelValue: ExportFilterItemInput[]
  appendTo?: string | HTMLElement
}>(), {
  appendTo: 'body'
})

const emit = defineEmits<{
  'update:modelValue': [value: ExportFilterItemInput[]]
}>()

const {t} = useI18n()

interface OptionState {
  loading: boolean
  error: boolean
  options: ExportFilterOption[]
  requestSeq: number
}

const optionStates = reactive<Record<string, OptionState>>({})
const fieldErrors = reactive<Record<string, string>>({})
const commonTaxUnitField = computed(() => props.schema.flatMap((entry) => entry.fields)
    .find((field) => isTaxUnitField(field)) ?? EXPORT_FILTER_COMMON_TAX_UNIT_FIELD)
const taxUnitDefCodes = computed(() => new Set(props.schema
    .filter((entry) => entry.level === 'TAX_UNIT')
    .map((entry) => entry.defCode)))
const localCommonSelection = ref<string[]>([])
const dedicatedSchema = computed(() => props.schema.map((entry) => ({
  ...entry,
  fields: entry.fields.filter((field) => !isTaxUnitField(field))
})).filter((entry) => !isEmpty(entry.fields)))

onMounted(() => {
  if (commonTaxUnitField.value) {
    void loadOptions('__common__', commonTaxUnitField.value)
  }
  for (const entry of dedicatedSchema.value) {
    for (const field of entry.fields) {
      if (field.optionProvider && field.options === undefined) {
        void loadOptions(entry.defCode, field)
      }
    }
  }
})

watch(() => props.schema, (next, previous) => {
  const previousProviders = new Map<string, string | undefined>()
  for (const entry of previous) {
    for (const field of entry.fields) {
      previousProviders.set(`${entry.defCode}:${field.key}`, field.optionProvider)
    }
  }
  for (const entry of next) {
    for (const field of entry.fields) {
      if (isTaxUnitField(field)) {
        continue
      }
      const stateKey = `${entry.defCode}:${field.key}`
      if (field.optionProvider && field.options === undefined
          && previousProviders.get(stateKey) !== field.optionProvider) {
        void loadOptions(entry.defCode, field)
      }
    }
  }
  const commonField = commonTaxUnitField.value
  if (commonField && optionState('__common__', commonField.key).requestSeq === 0) {
    void loadOptions('__common__', commonField)
  }
}, {deep: true})

function optionState(defCode: string, key: string): OptionState {
  const stateKey = `${defCode}:${key}`
  if (!optionStates[stateKey]) {
    optionStates[stateKey] = {loading: false, error: false, options: [], requestSeq: 0}
  }
  return optionStates[stateKey]
}

function optionsFor(defCode: string, field: ExportFilterField): ExportFilterOption[] {
  return field.options ?? optionState(defCode, field.key).options
}

function hasUnavailableSingleValue(defCode: string, field: ExportFilterField): boolean {
  if (field.control !== 'SINGLE_SELECT') {
    return false
  }
  const value = textValue(defCode, field.key)
  return !isEmpty(value) && !optionsFor(defCode, field).some((option) => option.value === value)
}

async function loadOptions(defCode: string, field: ExportFilterField): Promise<void> {
  const taxUnitField = isTaxUnitField(field)
  if (!taxUnitField && !field.optionProvider) {
    return
  }
  const state = optionState(defCode, field.key)
  state.requestSeq += 1
  const requestSeq = state.requestSeq
  state.loading = true
  state.error = false
  try {
    const options = taxUnitField
        ? (await exportFilterApi.taxUnits()).map((unit) => ({
          value: unit.taxCalcCommunityCode,
          label: `${unit.taxCalcCommunityCode} · ${unit.taxCalcCommunityName} · ${unit.taxCalcCommunityNameAlias} · ${unit.territoryCode}`
        }))
        : await exportFilterApi.options(field.optionProvider as string)
    if (state.requestSeq === requestSeq) {
      state.options = options
    }
  } catch (error) {
    // 每次失败都要可观测：显式绕开同 key 的 5 秒去重，避免连续失败被聚合成一条。
    logCaughtError(error, 'export-filter-fields:load-options', {dedupe: false})
    if (state.requestSeq === requestSeq) {
      state.error = true
    }
  } finally {
    if (state.requestSeq === requestSeq) {
      state.loading = false
    }
  }
}

function isTaxUnitField(field: ExportFilterField): boolean {
  return field.key === 'taxCalcCommunityCode'
}

function commonTaxUnitValue(): string[] {
  if (size(taxUnitDefCodes.value) === 0) {
    return localCommonSelection.value
  }
  for (const item of props.modelValue) {
    if (!taxUnitDefCodes.value.has(item.defCode)) {
      continue
    }
    const value = item.conditions.taxCalcCommunityCode
    if (isArray(value) && !isEmpty(value)) {
      return uniq(value)
    }
  }
  return []
}

function updateCommonTaxUnits(value: string[]): void {
  const selected = uniq(value)
  if (size(taxUnitDefCodes.value) === 0) {
    localCommonSelection.value = selected
  } else {
    localCommonSelection.value = []
  }
  const items = props.modelValue.map((item) => {
    const conditions = {...item.conditions}
    delete conditions.taxCalcCommunityCode
    if (taxUnitDefCodes.value.has(item.defCode) && !isEmpty(selected)) {
      conditions.taxCalcCommunityCode = selected
    }
    return {defCode: item.defCode, conditions}
  })
  emit('update:modelValue', items)
}

function inputId(defCode: string, key: string): string {
  return `export-filter-${defCode}-${key}`
}

function textValue(defCode: string, key: string): string {
  const value = props.modelValue.find((item) => item.defCode === defCode)?.conditions[key]
  return isString(value) ? value : ''
}

function multiValue(defCode: string, key: string): string[] {
  const value = props.modelValue.find((item) => item.defCode === defCode)?.conditions[key]
  return isArray(value) ? value : []
}

function updateText(defCode: string, key: string, event: Event): void {
  updateValue(defCode, key, (event.target as HTMLInputElement).value)
}

function toggleMulti(defCode: string, key: string, option: string): void {
  const current = multiValue(defCode, key)
  const value = current.includes(option)
      ? current.filter((item) => item !== option)
      : [...current, option]
  updateValue(defCode, key, value)
}

function fieldError(defCode: string, key: string): string {
  return fieldErrors[`${defCode}:${key}`] ?? ''
}

function isValid(): boolean {
  // 按当前 schema 重建客户端校验错误表：已移除字段的旧键不得残留，当前字段错误随本轮重新计算。
  for (const key of Object.keys(fieldErrors)) {
    delete fieldErrors[key]
  }
  for (const entry of props.schema) {
    for (const field of entry.fields) {
      if (isTaxUnitField(field)) {
        continue
      }
      const stateKey = `${entry.defCode}:${field.key}`
      const text = textValue(entry.defCode, field.key)
      const selected = multiValue(entry.defCode, field.key)
      if (field.required && (field.control === 'MULTI_SELECT' ? isEmpty(selected) : isEmpty(trim(text)))) {
        fieldErrors[stateKey] = t('exportFilter.required', {label: field.label})
        continue
      }
      const invalid = field.control === 'SINGLE_SELECT'
          ? !isEmpty(text) && !optionsFor(entry.defCode, field).some((option) => option.value === text)
          : field.control === 'MULTI_SELECT'
              ? selected.some((value) => !optionsFor(entry.defCode, field).some((option) => option.value === value))
              : false
      if (invalid) {
        const value = field.control === 'MULTI_SELECT' ? join(selected, ', ') : text
        fieldErrors[stateKey] = t('exportFilter.invalidOption', {value})
      }
    }
  }
  if (commonTaxUnitField.value) {
    const field = commonTaxUnitField.value
    const stateKey = `__common__:${field.key}`
    const selected = commonTaxUnitValue()
    if (field.required && isEmpty(selected)) {
      fieldErrors[stateKey] = t('exportFilter.required', {label: field.label})
    } else if (selected.some((value) => !optionsFor('__common__', field).some((option) => option.value === value))) {
      fieldErrors[stateKey] = t('exportFilter.invalidOption', {value: join(selected, ', ')})
    }
  }
  return isEmpty(fieldErrors)
}

function updateValue(defCode: string, key: string, value: string | string[]): void {
  delete fieldErrors[`${defCode}:${key}`]
  const items = props.schema.map((entry) => {
    const current = props.modelValue.find((item) => item.defCode === entry.defCode)?.conditions ?? {}
    return {
      defCode: entry.defCode,
      conditions: entry.defCode === defCode ? {...current, [key]: value} : {...current}
    }
  })
  emit('update:modelValue', items)
}

defineExpose({validate: isValid})
</script>
