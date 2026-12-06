<template>
  <el-select
      :id="id"
      :model-value="modelValue"
      class="tax-unit-select w-full rounded-[6px] text-[13px]"
      multiple
      filterable
      clearable
      collapse-tags
      collapse-tags-tooltip
      :tag-tooltip="tagTooltip"
      :max-collapse-tags="1"
      popper-class="tax-unit-select__dropdown"
      :remote="false"
      :filter-method="filterOptions"
      :disabled="disabled"
      :teleported="true"
      :append-to="appendTo"
      :popper-options="popperOptions"
      @update:model-value="updateValue"
  >
    <el-option
        v-for="option in filteredOptions"
        :key="`${option.value}:${option.label ?? ''}`"
        :label="option.label ?? option.value"
        :value="option.value"
        :data-testid="`tax-unit-option-${option.value}`"
    />
  </el-select>
</template>

<script setup lang="ts">
import {computed, ref} from 'vue'
import {ElOption, ElSelect} from 'element-plus'
import type {ExportFilterOption} from '@/types/export-filter'

const props = withDefaults(defineProps<{
  id: string
  modelValue: readonly string[]
  options: readonly ExportFilterOption[]
  disabled?: boolean
  appendTo?: string | HTMLElement
}>(), {
  disabled: false,
  appendTo: 'body'
})

const popperOptions = {
  strategy: 'fixed' as const,
  modifiers: [
    {
      name: 'flip',
      options: {fallbackPlacements: ['top', 'bottom', 'top-start', 'bottom-start', 'top-end', 'bottom-end']}
    },
    {name: 'preventOverflow', options: {boundary: 'viewport', padding: 8, altAxis: true}}
  ]
}
const tagTooltip = computed(() => ({teleported: true, appendTo: props.appendTo}))

const emit = defineEmits<{
  'update:modelValue': [value: string[]]
}>()

const query = ref('')
const filteredOptions = computed(() => {
  const selected = new Set(props.modelValue)
  const selectedOptions = props.modelValue.map((value) => props.options.find((option) => option.value === value)
      ?? {value, label: value})
  const keyword = query.value.trim().toLowerCase()
  const visible = keyword === ''
      ? props.options
      : props.options.filter((option) => `${option.value} ${option.label ?? ''}`.toLowerCase().includes(keyword))
  return [...selectedOptions, ...visible.filter((option) => !selected.has(option.value))]
})

function filterOptions(value: string): void {
  query.value = value
}

function updateValue(values: string[]): void {
  emit('update:modelValue', [...new Set(values)])
}
</script>

<style>
.tax-unit-select {
  width: 100%;
  font-size: 13px;
}

.tax-unit-select .el-select__wrapper {
  box-sizing: border-box;
  block-size: 32px;
  min-block-size: 32px;
  max-block-size: 32px;
  flex-wrap: nowrap;
  gap: 4px;
  overflow: hidden;
  padding: 3px 8px;
  border: 1px solid #e3e6ea;
  border-radius: 6px;
  background: #fff;
  box-shadow: none;
  font-size: 13px;
  line-height: 1.5;
  white-space: nowrap;
}

.tax-unit-select .el-select__wrapper.is-focused {
  border-color: #2563eb;
  box-shadow: 0 0 0 1px #2563eb;
}

.tax-unit-select[aria-invalid="true"] .el-select__wrapper {
  border-color: #c0392b;
  background: #fdf1ef;
}

.tax-unit-select .el-select__wrapper.is-disabled {
  cursor: default;
  border-color: #e3e6ea;
  background: #f6f7f9;
  color: #8b949e;
  box-shadow: none;
}

.tax-unit-select .el-select__selection {
  box-sizing: border-box;
  block-size: 24px;
  min-block-size: 24px;
  max-block-size: 24px;
  min-width: 0;
  align-items: center;
  flex-wrap: nowrap;
  gap: 4px;
  overflow: hidden;
}

.tax-unit-select .el-select__tags-text {
  overflow: hidden;
  font-size: 12px;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.tax-unit-select__dropdown {
  margin-top: 4px !important;
  border-radius: 6px;
}

.tax-unit-select__dropdown,
.tax-unit-select__dropdown .el-select-dropdown__wrap {
  max-height: min(240px, 40vh);
}

.tax-unit-select__dropdown .el-select-dropdown__wrap {
  overflow-y: auto;
}

.tax-unit-select__dropdown .el-select-dropdown__item {
  height: 32px;
  font-size: 13px;
  line-height: 32px;
}
</style>
