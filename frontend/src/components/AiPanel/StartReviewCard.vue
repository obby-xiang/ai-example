<template>
  <div class="flex min-w-0 flex-col" data-testid="start-review-card">
    <form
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
        >{{ t('ai.startReview.reviewerLabel') }}<span class="sr-only">{{ t('ai.startReview.reviewerRequired') }}</span></label>
        <div
            v-if="options.length === 0 && !props.readonly"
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
          v-if="messageText"
          class="mt-[8px] whitespace-pre-wrap break-words rounded-[8px] border border-solid px-[10px] py-[7px] text-[11.9px] leading-[1.6]"
          :class="messageTone === 'neutral'
            ? 'border-[#e3e6ea] bg-[#f6f7f9] text-[#57606a]'
            : 'border-[#f0d5d0] bg-[#fdf1ef] text-[#c0392b]'"
          role="alert"
          data-testid="start-review-error"
      >{{ messageText }}
      </div>
      <div v-if="!props.hideActions && !props.readonly" class="flex flex-wrap items-center gap-[8px] pt-[10px]" data-testid="start-review-actions">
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
 * 审核人只能由用户在宿主表单选择并提交：待决态默认空、不读取模型参数或载荷预填、候选为服务端闭集、
 * 空候选禁提交但可取消；提交经宿主 CONFIRM decide/confirm 链映射 reviewSubmission；
 * 提交后仅从权威 result.reviewerId、当前会话选择快照或服务端 pending.preflight.submission.reviewerId
 * 恢复最终选择；取消/停止不保存业务数据，表单保持只读布局且操作区与按钮不渲染（跨刷新候选可为空），
 * 模型 arguments 始终不参与。
 */
import { computed, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { isEmpty, trim } from 'lodash'
import type { ReviewAssignmentResult, ReviewSubmission, ToolPart } from '@/types/ai'
import {
  isReadOnlyCard,
  parseReviewAssignmentResult,
  reviewTargetOf
} from '@/utils/blocks'

const props = withDefaults(defineProps<{
  part: ToolPart
  submitting?: boolean
  businessWriteBlocked?: boolean
  readonly?: boolean
  hideActions?: boolean
  readOnlyReason?: string | null
  readOnlyReasonTone?: 'error' | 'neutral'
  serverError?: string | null
  selectedReviewerId?: string
}>(), {
  submitting: false,
  businessWriteBlocked: false,
  readonly: false,
  hideActions: false,
  readOnlyReason: null,
  readOnlyReasonTone: 'error',
  serverError: null,
  selectedReviewerId: ''
})

const emit = defineEmits<{
  submit: [submission: ReviewSubmission]
  cancel: [reviewerId: string]
}>()

const { t } = useI18n()

const target = computed(() => reviewTargetOf(props.part))
const options = computed(() => target.value?.options ?? [])
const selected = ref('')
const reviewerSelectId = computed(() => `start-review-reviewer-${props.part.toolCallId}`)
const reviewerLabelId = computed(() => `start-review-reviewer-label-${props.part.toolCallId}`)

const result = computed<ReviewAssignmentResult | null>(() => {
  if (!props.readonly) {
    return null
  }
  return parseReviewAssignmentResult(props.part.submittedValues)
})

function isOption(value: string): boolean {
  return value !== '' && options.value.some((option) => option.value === value)
}

/** 仅已受理/只读/提交中的卡片可采用服务端待决预检里已持久化的宿主提交选择；待决可填卡不预填。 */
const submissionApplicable = computed(() => props.readonly || props.submitting
  || props.part.decision === 'approved' || props.part.status === 'running')
const submissionReviewerId = computed(() => {
  if (!submissionApplicable.value) {
    return ''
  }
  const preflight = props.part.preflight
  if (!preflight || !('submission' in preflight)) {
    return ''
  }
  const submission = preflight.submission
  if (submission === null || typeof submission !== 'object' || Array.isArray(submission)) {
    return ''
  }
  const raw = (submission as Record<string, unknown>).reviewerId
  return typeof raw === 'string' && /^[1-9][0-9]*$/.test(raw) ? raw : ''
})

function selectionForSync(): string {
  if (props.readonly) {
    const authoritative = result.value?.reviewerId ?? ''
    if (isOption(authoritative)) {
      return authoritative
    }
  }
  if (isOption(props.selectedReviewerId)) {
    return props.selectedReviewerId
  }
  if (isOption(submissionReviewerId.value)) {
    return submissionReviewerId.value
  }
  return isOption(selected.value) ? selected.value : ''
}

watch(
    () => [
      options.value.map((option) => `${option.value}\u0000${option.label}`).join('\u0001'),
      props.readonly ? '1' : '0',
      props.selectedReviewerId,
      result.value?.reviewerId ?? '',
      submissionReviewerId.value
    ].join('\u0002'),
    () => {
      selected.value = selectionForSync()
    },
    {immediate: true}
)

const messageText = computed(() => {
  if (props.readonly && isReadOnlyCard(props.part)) {
    return ''
  }
  const explicit = props.readonly
      ? (props.readOnlyReason ?? props.serverError ?? '')
      : (props.serverError ?? '')
  if (!isBlank(explicit)) {
    return explicit
  }
  if (props.readonly && (props.part.status === 'rejected' || props.part.decision === 'rejected')) {
    return ''
  }
  return isBlank(props.part.reason) ? '' : props.part.reason
})

const messageTone = computed<'error' | 'neutral'>(() => props.readonly && props.readOnlyReasonTone === 'neutral'
    ? 'neutral'
    : 'error')

function isBlank(value: string | null | undefined): boolean {
  return value === null || value === undefined || isEmpty(trim(value))
}

const controlsDisabled = computed(() => props.readonly || props.submitting || props.businessWriteBlocked)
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
  emit('cancel', selected.value)
}
</script>
