<template>
  <el-select
      :id="id"
      :model-value="modelValue"
      class="w-full"
      multiple
      filterable
      clearable
      :remote="false"
      :filter-method="filterOptions"
      :disabled="disabled"
      :teleported="false"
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
}>(), {
  disabled: false
})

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
