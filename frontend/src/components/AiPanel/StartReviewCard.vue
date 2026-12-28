<template>
  <div class="flex min-w-0 flex-col" data-testid="start-review-card">
    <div v-if="props.readonly" class="min-w-0" data-testid="start-review-readonly">
      <div
          v-if="summaryRows.length > 0"
          class="rounded-[8px] border border-solid border-[#eef0f3] bg-[#f6f7f9] px-[10px] py-[6px]"
          data-testid="start-review-assignment-facts"
      >
        <div
            v-for="row in summaryRows"
            :key="row.key"
            class="flex gap-[10px] py-[2px] text-[12.2px] leading-[1.5]"
        >
          <span class="flex-[0_0_88px] text-[#8b949e]">{{ row.label }}</span>
          <span class="min-w-0 flex-1 break-words text-[#1f2328]" :data-testid="`start-review-fact-${row.key}`">{{
              row.value
            }}</span>
        </div>
      </div>
      <div
          v-if="readonlyReasonText"
          class="mt-[8px] whitespace-pre-wrap break-words rounded-[8px] border border-solid px-[10px] py-[7px] text-[11.9px] leading-[1.6]"
          :class="props.readOnlyReasonTone === 'neutral'
            ? 'border-[#e3e6ea] bg-[#f6f7f9] text-[#57606a]'
            : 'border-[#f0d5d0] bg-[#fdf1ef] text-[#c0392b]'"
          data-testid="start-review-readonly-reason"
      >{{ readonlyReasonText }}
      </div>
    </div>
    <form
        v-else
        class="min-w-0"
        :aria-busy="props.submitting ? 'true' : 'false'"
        @submit.prevent="submit"
    >
      <div class="min-w-0">
        <label
            :id="reviewerLabelId"
            :for="reviewerSelectId"
            class="mb-[4px] block text-[11.9px] leading-[1.5] text-[#57606a]"
            data-testid="start-review-reviewer-label"
        >{{ t('ai.startReview.reviewerLabel') }}<span class="text-[#c0392b]" aria-hidden="true"> *</span><span class="sr-only">{{ t('ai.startReview.reviewerRequired') }}</span></label>
        <div
            v-if="options.length === 0"
            class="rounded-[8px] border border-solid border-[#eef0f3] bg-[#fbfcfd] px-[9px] py-[8px] text-[12.2px] leading-[1.55] text-[#57606a]"
            data-testid="start-review-empty"
        >{{ t('ai.startReview.noCandidates') }}
        </div>
        <select
            v-else
            :id="reviewerSelectId"
            name="reviewerId"
            required
            class="w-full border rounded-[8px] px-[9px] py-[6px] font-[inherit] text-[13px] leading-[normal] text-[#1f2328] [outline:none] transition-colors duration-[150ms] motion-reduce:transition-none focus:border-[#2563eb] focus-visible:ring-2 focus-visible:ring-[#2563eb] focus-visible:ring-offset-1 disabled:cursor-default disabled:bg-[#f6f7f9] disabled:text-[#8b949e] border-solid border-[#e3e6ea] bg-white"
            :value="selected"
            :disabled="controlsDisabled"
            :aria-required="true"
            data-testid="start-review-options"
            @change="select(($event.target as HTMLSelectElement).value)"
        >
          <option value="" disabled>{{ t('ai.startReview.reviewerPlaceholder') }}</option>
          <option
              v-for="option in options"
              :key="option.value"
              :value="option.value"
              :data-testid="`start-review-option-${option.value}`"
          >{{ option.label }}</option>
        </select>
      </div>
      <div
          v-if="errorText"
          class="mt-[8px] whitespace-pre-wrap break-words rounded-[8px] border border-solid border-[#f0d5d0] bg-[#fdf1ef] px-[10px] py-[7px] text-[11.9px] leading-[1.6] text-[#c0392b]"
          role="alert"
          data-testid="start-review-error"
      >{{ errorText }}
      </div>
      <div class="flex flex-wrap items-center gap-[8px] pt-[10px]" data-testid="start-review-actions">
        <span class="ml-auto flex flex-none items-center gap-[8px] whitespace-nowrap">
          <button
              type="button"
              class="flex-none whitespace-nowrap min-w-[56px] rounded-[8px] border border-solid border-[#e3e6ea] bg-white px-[13px] py-[5px] text-[12.6px] text-[#57606a] transition-all duration-[150ms] hover:border-[#8b949e] hover:text-[#1f2328] disabled:opacity-50 disabled:cursor-default"
              :disabled="cancelDisabled"
              data-testid="start-review-cancel"
              @click="cancel"
          >{{ t('ai.startReview.cancel') }}
          </button>
          <button
              type="button"
              class="flex-none whitespace-nowrap min-w-[72px] rounded-[8px] border border-solid border-transparent bg-[#2563eb] px-[13px] py-[5px] text-[12.6px] font-semibold text-white transition-all duration-[150ms] hover:brightness-[1.08] disabled:opacity-50 disabled:cursor-default disabled:bg-[#8b949e] disabled:font-normal"
              :disabled="submitDisabled"
              data-testid="start-review-submit"
              @click="submit"
          >
            <span
                v-if="props.submitting"
                class="mr-[6px] inline-block h-[11px] w-[11px] animate-spin rounded-[50%] border-[1.5px] border-solid border-[rgba(255,255,255,.4)] border-t-white align-[-1px] motion-reduce:animate-none"
                aria-hidden="true"
            ></span>{{ props.submitting ? t('ai.startReview.submitting') : t('ai.startReview.submit') }}
          </button>
        </span>
      </div>
    </form>
  </div>
</template>

<script setup lang="ts">
/**
 * start_review 专用确认卡：只读 `part.preflight.target.review/options`，
 * 审核人只能由用户在宿主表单选择并提交：卡片始终默认空、不读取任何模型/载荷预填、候选为服务端闭集、
 * 空候选禁提交但可取消；提交经宿主 CONFIRM decide/confirm 链映射 reviewSubmission；只读显示后端权威结果。
 */
import { computed, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { isEmpty, trim } from 'lodash'
import type { ReviewAssignmentResult, ReviewSubmission, ToolPart } from '@/types/ai'
import {
  parseReviewAssignmentResult,
  reviewTargetOf
} from '@/utils/blocks'

const props = withDefaults(defineProps<{
  part: ToolPart
  submitting?: boolean
  businessWriteBlocked?: boolean
  readonly?: boolean
  readOnlyReason?: string | null
  readOnlyReasonTone?: 'error' | 'neutral'
  serverError?: string | null
}>(), {
  submitting: false,
  businessWriteBlocked: false,
  readonly: false,
  readOnlyReason: null,
  readOnlyReasonTone: 'error',
  serverError: null
})

const emit = defineEmits<{
  submit: [submission: ReviewSubmission]
  cancel: []
}>()

const { t } = useI18n()

const target = computed(() => reviewTargetOf(props.part))
const options = computed(() => target.value?.options ?? [])
const selected = ref('')
const reviewerSelectId = computed(() => `start-review-reviewer-${props.part.toolCallId}`)
const reviewerLabelId = computed(() => `start-review-reviewer-label-${props.part.toolCallId}`)

watch(
    () => options.value.map((option) => `${option.value}\u0000${option.label}`).join('\u0001'),
    () => {
      if (!options.value.some((option) => option.value === selected.value)) {
        selected.value = ''
      }
    }
)

const result = computed<ReviewAssignmentResult | null>(() => {
  if (!props.readonly) {
    return null
  }
  return parseReviewAssignmentResult(props.part.submittedValues)
})

function localizedOr(key: string, fallback: string): string {
  const translated = t(key)
  return translated === key ? fallback : translated
}

const summaryRows = computed<Array<{ key: string; label: string; value: string }>>(() => {
  const value = result.value
  if (value === null) {
    return []
  }
  const rows: Array<{ key: string; label: string; value: string }> = [{
    key: 'reviewerName',
    label: t('ai.startReview.reviewerName'),
    value: isEmpty(trim(value.reviewerName)) ? (value.reviewerId ?? '') : value.reviewerName
  }]
  if (value.currentStep !== '') {
    rows.push({
      key: 'currentStep',
      label: t('ai.startReview.currentStep'),
      value: localizedOr(`ai.startReview.steps.${value.currentStep}`, value.currentStep)
    })
  }
  if (value.reviewStatus !== null && value.reviewStatus !== '') {
    rows.push({
      key: 'reviewStatus',
      label: t('ai.startReview.reviewStatus'),
      value: localizedOr(`ai.startReview.statuses.${value.reviewStatus}`, value.reviewStatus)
    })
  }
  return rows
})

const readonlyReasonText = computed(() => {
  const explicit = props.readOnlyReason ?? props.serverError ?? ''
  if (!isEmpty(trim(explicit))) {
    return explicit
  }
  if (props.part.status === 'rejected' || props.part.decision === 'rejected') {
    return ''
  }
  return isBlank(props.part.reason) ? '' : props.part.reason
})

const errorText = computed(() => {
  const candidate = props.serverError ?? props.part.reason ?? ''
  return isBlank(candidate) ? '' : candidate
})

function isBlank(value: string | null | undefined): boolean {
  return value === null || value === undefined || isEmpty(trim(value))
}

const controlsDisabled = computed(() => props.submitting || props.businessWriteBlocked)
const cancelDisabled = computed(() => controlsDisabled.value)
const submitDisabled = computed(() => controlsDisabled.value
    || options.value.length === 0
    || !options.value.some((option) => option.value === selected.value))

function select(value: string): void {
  if (controlsDisabled.value) {
    return
  }
  if (value === '') {
    selected.value = ''
    return
  }
  if (options.value.some((option) => option.value === value)) {
    selected.value = value
  }
}

function submit(): void {
  if (submitDisabled.value) {
    return
  }
  emit('submit', { reviewerId: selected.value })
}

function cancel(): void {
  if (cancelDisabled.value) {
    return
  }
  emit('cancel')
}
</script>
