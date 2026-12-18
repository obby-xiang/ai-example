<script setup lang="ts">
import { computed, ref, useId } from 'vue'
import { isEmpty, isArray, join, last, replace, split, trim } from 'lodash'
import { useI18n } from 'vue-i18n'
import BusinessCardHeader from '@/components/AiPanel/BusinessCardHeader.vue'
import { UPLOAD_ACCEPT, UPLOAD_MAX_BYTES } from '@/constants/upload'
import type { UploadHandoffDisplayStatus } from '@/types/ui-handoff'

type HeaderTone = 'neutral' | 'blue' | 'green' | 'amber' | 'red' | 'purple' | 'gray'

const props = withDefaults(defineProps<{
  status: UploadHandoffDisplayStatus
  accept?: string[] | string | null
  label?: string | null
  reason?: string | null
  fileName?: string | null
  interactive?: boolean
  disabled?: boolean
}>(), {
  accept: null,
  label: null,
  reason: null,
  fileName: null,
  interactive: true,
  disabled: false
})

const emit = defineEmits<{
  (event: 'choose'): void
  (event: 'cancel'): void
}>()

const { t } = useI18n()
const bodyId = `upload-handoff-body-${useId()}`
const expandedOverride = ref<boolean | null>(null)

const headerTitle = computed(() => t('ai.uploadHandoff.title'))
const expanded = computed({
  get: () => expandedOverride.value ?? (props.status !== 'uploaded' && props.status !== 'cancelled'),
  set: (value: boolean) => {
    expandedOverride.value = value
  }
})

const statusLabel = computed(() => props.status === 'waiting' || props.status === 'uploading'
  ? t('ai.card.status.actionRequired')
  : t(`ai.uploadHandoff.status.${props.status}`))
const statusTone = computed<HeaderTone>(() => {
  switch (props.status) {
    case 'uploaded':
      return 'green'
    case 'failed':
    case 'missing':
      return 'red'
    case 'unsupported':
      return 'amber'
    case 'cancelled':
      return 'gray'
    case 'waiting':
    case 'uploading':
      return 'amber'
    default:
      return 'blue'
  }
})

const entryLabel = computed(() => props.label ?? t('ai.uploadHandoff.fallbackEntry'))
const displayFileName = computed(() => {
  const raw = trim(props.fileName ?? '')
  if (isEmpty(raw)) {
    return ''
  }
  return last(split(raw, /[\\/]/)) ?? ''
})

const acceptText = computed(() => {
  const raw = props.accept
  const list = isArray(raw)
    ? raw
    : typeof raw === 'string' && !isEmpty(raw)
      ? split(raw, ',').map((item) => trim(item)).filter((item) => !isEmpty(item))
      : split(UPLOAD_ACCEPT, ',')
  const effective = !isEmpty(list) ? list : split(UPLOAD_ACCEPT, ',')
  return join(effective.map((item) => `.${replace(item, /^\./, '')}`), ' / ')
})
const maxSizeText = `${UPLOAD_MAX_BYTES / 1024 / 1024}MB`
const maxFilesPerSelection = 1

const hasReason = computed(() => !isEmpty(trim(props.reason ?? '')))
const isRetry = computed(() => props.status === 'failed' || (props.status === 'waiting' && hasReason.value))
const isChooseDisabled = computed(() => (typeof props.disabled === 'boolean' && props.disabled) || props.status === 'unsupported' || props.status === 'missing')
const canShowChoose = computed(() => props.interactive && ['waiting', 'failed', 'unsupported', 'missing'].includes(props.status))
const canShowCancel = computed(() => props.interactive && props.status !== 'uploaded' && props.status !== 'cancelled')
const canShowEntryHint = computed(() => props.interactive && ['waiting', 'failed', 'unsupported'].includes(props.status))

const hint = computed(() => {
  if (props.status === 'unsupported') {
    return hasReason.value ? props.reason : t('ai.uploadHandoff.hintDegraded')
  }
  if (props.status === 'missing') {
    return t('ai.uploadHandoff.hintMissing')
  }
  if (props.status === 'failed' || (props.status === 'waiting' && hasReason.value)) {
    return hasReason.value ? props.reason : t('ai.uploadHandoff.hintFailed')
  }
  if (props.status === 'uploaded' && isEmpty(displayFileName.value)) {
    return t('ai.uploadHandoff.hintUploaded')
  }
  return null
})

function onChoose(): void {
  if (!canShowChoose.value || isChooseDisabled.value) {
    return
  }
  expandedOverride.value = true
  emit('choose')
}

function onCancel(): void {
  if (typeof props.disabled === 'boolean' && props.disabled) {
    return
  }
  expandedOverride.value = true
  emit('cancel')
}

const PRIMARY_BUTTON = 'min-w-[84px] flex-none whitespace-nowrap rounded-[8px] border border-solid border-transparent bg-[#2563eb] px-[13px] py-[5px] text-[12.6px] font-semibold text-white transition-all duration-[150ms] hover:brightness-[1.08] focus-visible:outline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-[#2563eb] disabled:cursor-default disabled:bg-[#8b949e] disabled:font-normal disabled:opacity-50 motion-reduce:transition-none'
const SECONDARY_BUTTON = 'min-w-[56px] flex-none whitespace-nowrap rounded-[8px] border border-solid border-[#e3e6ea] bg-white px-[13px] py-[5px] text-[12.6px] text-[#57606a] transition-colors duration-[150ms] hover:border-[#8b949e] hover:text-[#1f2328] focus-visible:outline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-[#2563eb] motion-reduce:transition-none'
</script>

<template>
  <div class="min-w-0" data-testid="upload-handoff">
    <BusinessCardHeader
      icon="upload"
      :title="headerTitle"
      :status="statusLabel"
      :tone="statusTone"
      :expanded="expanded"
      :controls="bodyId"
      @toggle="expanded = !expanded"
    />
    <span class="sr-only" role="status" aria-live="polite">{{ statusLabel }}</span>

    <div :id="bodyId" v-show="expanded" class="px-[10px] pb-[10px]">
      <div class="flex flex-col gap-[8px]">
        <div v-if="displayFileName" class="flex min-w-0 items-center gap-[8px] text-[12.2px] leading-[1.55] text-[#57606a]" data-testid="upload-handoff-file">
          <span class="min-w-0 break-all">{{ displayFileName }}</span>
        </div>

        <p v-if="status === 'uploading'" class="m-0 flex items-center gap-[6px] text-[12.2px] leading-[1.55] text-[#57606a]">
          <span class="inline-block h-[11px] w-[11px] animate-spin rounded-[50%] border-[1.5px] border-solid border-[#cddcff] border-t-[#2563eb] motion-reduce:animate-none" aria-hidden="true"></span>
          {{ t('ai.uploadHandoff.uploadingHint') }}
        </p>

        <template v-if="status !== 'uploading' && status !== 'uploaded' && status !== 'cancelled'">
          <p class="m-0 text-[12.2px] leading-[1.55] text-[#57606a]">
            {{ t('ai.uploadHandoff.limitsHint', { accept: acceptText, maxSize: maxSizeText, maxFiles: maxFilesPerSelection }) }}
          </p>
          <p v-if="canShowEntryHint" class="m-0 text-[12.2px] leading-[1.55] text-[#57606a]">
            {{ t('ai.uploadHandoff.orClick', { label: entryLabel }) }}
          </p>
        </template>

        <p v-if="hint" class="m-0 text-[12.2px] leading-[1.55] text-[#57606a]" data-testid="upload-handoff-hint">
          {{ hint }}
        </p>

        <div v-if="canShowChoose || canShowCancel" class="flex flex-wrap items-center gap-[8px] pt-[2px]">
          <button
            v-if="canShowChoose"
            type="button"
            :class="PRIMARY_BUTTON"
            data-testid="upload-handoff-choose"
            :disabled="isChooseDisabled"
            @click="onChoose"
          >
            {{ isRetry ? t('ai.uploadHandoff.retry') : t('ai.uploadHandoff.choose') }}
          </button>
          <button
            v-if="canShowCancel"
            type="button"
            :class="SECONDARY_BUTTON"
            data-testid="upload-handoff-cancel"
            :disabled="disabled"
            @click="onCancel"
          >
            {{ t('ai.uploadHandoff.discard') }}
          </button>
        </div>
      </div>
    </div>
  </div>
</template>
