<template>
  <div
      ref="rootRef"
      :data-testid="`gf-form-${scope}`"
      class="min-w-0"
  >
    <div
        :class="['min-w-0 p-1', isSelectionForm ? 'overflow-visible' : 'max-h-[min(320px,45vh)] overflow-y-auto', SCROLLBAR_CLASS]"
        data-testid="gf-fields"
    >
      <div class="flex flex-col gap-[8px]">
        <div v-if="fullTitle" class="flex items-baseline justify-between gap-x-[10px]">
          <p class="m-0 min-w-0 flex-1 break-words text-[12.6px] font-semibold leading-[1.55] text-[#1f2328] [overflow-wrap:anywhere]"
             data-testid="gf-full-title">{{ fullTitle }}</p>
          <span v-if="isSelectionForm"
                class="flex-none whitespace-nowrap text-[12px] leading-[1.55] text-[#57606a]"
                data-testid="gf-selection-count">{{ selectionCountText }}</span>
        </div>
        <span v-else-if="isSelectionForm"
              class="block text-[12px] leading-[1.55] text-[#57606a]"
              data-testid="gf-selection-count">{{ selectionCountText }}</span>
        <div v-for="field in schema.fields" :key="field.key">
          <div
              v-if="isSectionStart(field)"
              class="mb-[4px] mt-[4px] flex flex-wrap items-baseline gap-x-[6px] first:mt-0"
              data-testid="gf-section"
              :data-section-key="field.sectionKey"
          >
            <span class="break-words text-[12.6px] font-semibold text-[#1f2328]">{{ field.sectionTitle }}</span>
            <span v-if="field.sectionHint"
                  class="break-words text-[11.4px] text-[#8b949e]">{{ field.sectionHint }}</span>
          </div>
          <label
              v-if="(field.type !== 'multi_select' || isTaxUnitField(field)) && field.variant !== 'radio'"
              :for="controlId(field)"
              class="mb-[4px] block break-words text-[12.2px] [overflow-wrap:anywhere]"
              :class="!isEmpty(fieldIssues(field)) ? 'text-[#c0392b]' : 'text-[#57606a]'"
          >
            {{ field.label }}<span v-if="isRequired(field)" class="text-[#c0392b]" aria-hidden="true"> *</span>
          </label>
          <span :id="hintId(field)" class="sr-only">{{ hintOf(field) }}</span>

          <input
              v-if="field.type === 'text'"
              :id="controlId(field)"
              :data-testid="controlTestId(field)"
              type="text"
              :class="fieldClass(field)"
              :value="textValue(field.key)"
              :maxlength="MAX_TEXT_VALUE_CHARS"
              :disabled="isDisabled()"
              :aria-invalid="!isEmpty(fieldIssues(field))"
              :aria-required="isRequired(field)"
              :aria-describedby="describedBy(field)"
              @input="setValue(field.key, ($event.target as HTMLInputElement).value)"
          />
          <fieldset
              v-else-if="field.type === 'enum' && field.variant === 'radio'"
              :id="controlId(field)"
              class="m-0 min-w-0 border-0 p-0"
              :aria-invalid="!isEmpty(fieldIssues(field))"
              :aria-describedby="describedBy(field)"
          >
            <legend
                class="mb-[4px] block break-words text-[12.2px] [overflow-wrap:anywhere]"
                :class="!isEmpty(fieldIssues(field)) ? 'text-[#c0392b]' : 'text-[#57606a]'"
            >{{ field.label }}<span v-if="isRequired(field)" class="text-[#c0392b]" aria-hidden="true"> *</span>
            </legend>
            <span class="flex flex-wrap gap-[6px]">
              <label class="inline-flex min-h-[24px] items-center gap-[5px] text-[12.2px] text-[#57606a]">
                <input
                    type="radio"
                    :name="controlId(field)"
                    value=""
                    class="m-0 accent-[#2563eb]"
                    :checked="isEmpty(textValue(field.key))"
                    :disabled="isDisabled()"
                    @change="setValue(field.key, '')"
                />
                {{ t('ai.gf.selectPlaceholder', {label: field.label}) }}
              </label>
              <label
                  v-for="option in optionsOf(field)"
                  :key="option.value"
                  class="inline-flex min-h-[24px] items-center gap-[5px] text-[12.2px] text-[#57606a]"
              >
                <input
                    type="radio"
                    :name="controlId(field)"
                    :value="option.value"
                    class="m-0 accent-[#2563eb]"
                    :checked="textValue(field.key) === option.value"
                    :disabled="isDisabled()"
                    :aria-required="isRequired(field)"
                    @change="setValue(field.key, option.value)"
                />
                {{ option.label ?? option.value }}
              </label>
            </span>
          </fieldset>
          <select
              v-else-if="field.type === 'enum'"
              :id="controlId(field)"
              :data-testid="controlTestId(field)"
              :class="fieldClass(field)"
              :value="textValue(field.key)"
              :disabled="isDisabled()"
              :aria-invalid="!isEmpty(fieldIssues(field))"
              :aria-required="isRequired(field)"
              :aria-describedby="describedBy(field)"
              @change="setValue(field.key, ($event.target as HTMLSelectElement).value)"
          >
            <option value="">{{ t('ai.gf.selectPlaceholder', {label: field.label}) }}</option>
            <template v-if="optionStatusOf(field) === null">
              <option v-for="option in optionsOf(field)" :key="option.value" :value="option.value">
                {{ option.label ?? option.value }}
              </option>
            </template>
          </select>
          <template v-else-if="field.type === 'single_select'">
            <select
                :id="controlId(field)"
                :data-testid="controlTestId(field)"
                :class="fieldClass(field)"
                :value="textValue(field.key)"
                :disabled="isDisabled() || isEmpty(optionsOf(field))"
                :aria-invalid="!isEmpty(fieldIssues(field))"
                :aria-required="isRequired(field)"
                :aria-describedby="describedBy(field)"
                @change="setValue(field.key, ($event.target as HTMLSelectElement).value)"
            >
              <option value="">{{ t('ai.gf.selectPlaceholder', {label: field.label}) }}</option>
              <option v-for="option in optionsOf(field)" :key="option.value" :value="option.value">
                {{ option.label ?? option.value }}
              </option>
            </select>
            <div
                v-if="isEmpty(optionsOf(field))"
                class="mt-[5px] text-[11.8px] leading-[1.5] text-[#57606a]"
                data-testid="gf-reviewer-empty"
            >{{ t('ai.gf.reviewAssignment.noCandidates') }}</div>
          </template>
          <TaxUnitMultiSelect
              v-else-if="field.type === 'multi_select' && isTaxUnitField(field)"
              :id="controlId(field)"
              :data-testid="controlTestId(field)"
              :model-value="multiValues(field)"
              :options="optionsOf(field)"
              :disabled="isDisabled()"
              :aria-invalid="!isEmpty(fieldIssues(field))"
              :aria-describedby="describedBy(field)"
              @update:model-value="setValue(field.key, $event)"
          />
          <fieldset
              v-else-if="field.type === 'multi_select' && isSelectionField(field)"
              :data-testid="`gf-selection-${field.key}`"
              class="m-0 min-w-0 border-0 p-0"
              :aria-label="fieldLabel(field)"
              :aria-invalid="!isEmpty(fieldIssues(field))"
              :aria-describedby="describedBy(field)"
          >
            <DefSelector
                :model-value="multiValues(field)"
                :defs="selectionRowsFor()"
                :loading="!props.readonly && selectionLoading"
                :disabled="isDisabled()"
                :show-meta="false"
                :show-index="true"
                :show-filters="false"
                @update:model-value="setValue(field.key, $event)"
            />
            <div
                v-if="selectionError && (typeof props.readonly !== 'boolean' || !props.readonly)"
                class="mt-[5px] flex flex-wrap items-center gap-[8px] text-[11.8px] leading-[1.5] text-[#c0392b]"
                data-testid="gf-selection-error"
            >
              <span role="alert">{{ t('ai.gf.definitionSelection.unavailable') }}</span>
              <button
                  type="button"
                  data-testid="gf-selection-retry"
                  :class="['min-h-[24px] rounded-[6px] border border-solid border-[#e3e6ea] bg-white px-[8px] py-[2px] text-[11.8px] text-[#57606a] hover:border-[#8b949e] hover:text-[#1f2328] disabled:cursor-default disabled:opacity-50', GF_FOCUS]"
                  :disabled="selectionLoading"
                  @click="loadSelectionDefinitions"
              >{{ t('ai.gf.options.retry') }}</button>
            </div>
          </fieldset>
          <fieldset
              v-else-if="field.type === 'multi_select'"
              :id="controlId(field)"
              class="m-0 min-w-0 border-0 p-0"
              tabindex="-1"
              :aria-invalid="!isEmpty(fieldIssues(field))"
              :aria-describedby="describedBy(field)"
          >
            <legend
                class="mb-[4px] block break-words text-[12.2px] [overflow-wrap:anywhere]"
                :class="!isEmpty(fieldIssues(field)) ? 'text-[#c0392b]' : 'text-[#57606a]'"
            >
              {{ field.label }}<span v-if="isRequired(field)" class="text-[#c0392b]" aria-hidden="true"> *</span>
            </legend>
            <div v-if="shouldShowMultiTools(field)"
                 class="mb-[6px] flex flex-wrap items-center gap-x-[10px] gap-y-[4px] text-[12px] text-[#57606a]">
              <label :for="`${controlId(field)}-select-all`"
                     class="inline-flex min-h-[24px] cursor-pointer items-center gap-[5px]">
                <input
                    :id="`${controlId(field)}-select-all`"
                    :data-testid="`${controlTestId(field)}-select-all`"
                    type="checkbox"
                    class="m-0 accent-[#2563eb]"
                    :checked="isMultiAllSelected(field)"
                    :indeterminate="isMultiPartiallySelected(field)"
                    :disabled="isDisabled()"
                    :aria-describedby="describedBy(field)"
                    @change="onMultiSelectAll(field)"
                />
                {{ t('ai.gf.multiSelect.selectAll') }}
              </label>
              <span :data-testid="`${controlTestId(field)}-selected-count`">
                {{
                  t('ai.gf.multiSelect.selectedCount', {
                    selected: multiSelectedCount(field),
                    total: size(optionsOf(field))
                  })
                }}
              </span>
            </div>
            <span v-if="optionStatusOf(field) === null" class="flex flex-wrap gap-[6px]">
              <label
                  v-for="option in optionsOf(field)"
                  :key="option.value"
                  :for="`${controlId(field)}-${option.value}`"
                  class="inline-flex items-center gap-[5px] rounded-[999px] border border-solid px-[11px] py-[4px] text-[12.2px] transition-colors duration-[150ms]"
                  :class="[
                  isMultiChecked(field, option.value)
                    ? 'border-[#cddcff] bg-[#eff4ff] text-[#2563eb]'
                    : 'border-[#e3e6ea] bg-white text-[#57606a]',
                  readonly ? 'cursor-default' : 'cursor-pointer'
                ]"
              >
                <input
                    :id="`${controlId(field)}-${option.value}`"
                    :data-testid="`${controlTestId(field)}-${option.value}`"
                    data-multi-option
                    type="checkbox"
                    class="m-0 accent-[#2563eb]"
                    :checked="isMultiChecked(field, option.value)"
                    :disabled="isDisabled()"
                    :aria-invalid="!isEmpty(fieldIssues(field))"
                    :aria-required="isRequired(field)"
                    :aria-describedby="describedBy(field)"
                    @change="onMultiToggle(field.key, option.value, ($event.target as HTMLInputElement).checked)"
                />
                {{ option.label ?? option.value }}
              </label>
            </span>
          </fieldset>

          <div
              v-if="!readonly && optionStatusOf(field) !== null"
              class="mt-[5px] flex flex-wrap items-center gap-[8px] text-[11.8px] leading-[1.5]"
              :class="optionStatusOf(field) === 'failed' ? 'text-[#c0392b]' : 'text-[#57606a]'"
          >
            <span
                :id="optionStatusId(field)"
                :role="optionStatusOf(field) === 'failed' ? 'alert' : undefined"
                :data-testid="`${controlTestId(field)}-options-${optionStatusOf(field)}`"
            >{{ optionStatusText(field) }}</span>
            <button
                v-if="optionStatusOf(field) === 'failed' && !readonly"
                type="button"
                :data-testid="`${controlTestId(field)}-options-retry`"
                :class="['min-h-[24px] rounded-[6px] border border-solid border-[#e3e6ea] bg-white px-[8px] py-[2px] text-[11.8px] text-[#57606a] hover:border-[#8b949e] hover:text-[#1f2328] disabled:cursor-default disabled:opacity-50', GF_FOCUS]"
                :disabled="isDisabled() || isSourceLoading(field)"
                @click="refreshSourceOptions(field)"
            >{{ t('ai.gf.options.retry') }}
            </button>
          </div>
          <span v-if="!isEmpty(fieldIssues(field))" :id="errorId(field)" :class="[FMSG, 'mt-[5px]']">
            {{ join(fieldIssues(field).map((issue) => issueText(field, issue)), '；') }}
          </span>
        </div>
        <div
            v-if="reviewSummaryRows.length > 0"
            class="rounded-[8px] border border-solid border-[#eef0f3] bg-[#f6f7f9] px-[10px] py-[6px]"
            data-testid="gf-review-assignment-facts"
        >
          <div
              v-for="row in reviewSummaryRows"
              :key="row.key"
              class="flex gap-[10px] py-[2px] text-[12.2px] leading-[1.5]"
          >
            <span class="flex-[0_0_88px] text-[#8b949e]">{{ row.label }}</span>
            <span class="min-w-0 flex-1 break-words text-[#1f2328]" :data-testid="`gf-review-fact-${row.key}`">{{
                row.value
              }}</span>
          </div>
        </div>
        <div
            v-if="readonly && readOnlyReason"
            class="whitespace-pre-wrap break-words rounded-[8px] border border-solid px-[10px] py-[7px] text-[11.9px] leading-[1.6]"
            :class="readOnlyReasonTone === 'neutral'
            ? 'border-[#e3e6ea] bg-[#f6f7f9] text-[#57606a]'
            : 'border-[#f0d5d0] bg-[#fdf1ef] text-[#c0392b]'"
            data-testid="gf-readonly-reason"
        >{{ readOnlyReason }}
        </div>
        <span v-if="!readonly && cardError" :class="FMSG" data-testid="gf-error">{{ cardError }}</span>
      </div>
    </div>

    <span class="sr-only" role="alert" aria-live="polite" data-testid="gf-live-region">{{ liveSummary }}</span>

    <p
        v-if="!readonly && !isEmpty(actionHint)"
        class="mt-[8px] text-[12px] leading-[1.55] text-[#57606a]"
        data-testid="gf-action-hint"
    >{{ actionHint }}</p>

    <div v-if="!readonly" class="mt-[8px] flex flex-wrap items-center justify-end gap-2">
      <span v-if="!canRetry" class="mr-auto text-[11.8px] text-[#57606a]">{{ t('ai.gf.notRetryable') }}</span>
      <button
          type="button"
          data-testid="gf-cancel"
          :class="GF_CANCEL"
          :disabled="isFormDisabled || businessWriteBlocked"
          @click="onCancel"
      >{{ t('ai.gf.cancel') }}
      </button>
      <button
          v-if="canRetry"
          type="button"
          data-testid="gf-submit"
          :class="GF_SUBMIT"
          :disabled="isFormDisabled || businessWriteBlocked || isSelectionSubmitBlocked || isReviewSubmitBlocked"
          @click="onSubmit"
      >
        <span
            v-if="submitting"
            class="mr-[6px] inline-block h-[11px] w-[11px] rounded-[50%] border-[1.5px] border-solid border-[rgba(255,255,255,.4)] border-t-white align-[-1px] animate-spin motion-reduce:animate-none"
            aria-hidden="true"
        ></span>{{ submitting ? t('ai.gf.submitting') : t('ai.gf.submit') }}
      </button>
    </div>
  </div>
</template>

<script setup lang="ts">
/**
 * 表单卡体：生成式表单支持 SELECT_DEFINITIONS 配置选择与仅宿主的 ASSIGN_REVIEWER 复核人单选；
 * 固定筛选复用 text / enum(radio) / multi_select / tax-units / sections / defaultValue / required。
 * 宿主统一提供业务卡头与卡片外壳。
 */
import {computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch} from 'vue'
import {useI18n} from 'vue-i18n'
import {
  ASSIGN_REVIEWER_FORM_PURPOSE,
  DEFINITION_DISPLAY_SNAPSHOT_KEY,
  EMPTY_FORM_FIELD_OPTIONS,
  MAX_TEXT_VALUE_CHARS,
  REVIEWER_FIELD_KEY,
  SELECTION_FORM_PURPOSE,
  buildInitialValues,
  checkFormIssues,
  isRetryableIssue,
  resolveFieldOptions,
  visibleValues,
  type FormFieldOption,
  type FormFieldSpec,
  type FormSpec,
  type FormValueIssue
} from '@/types/form-schema'
import {SCROLLBAR_CLASS} from '@/utils/markdown'
import {head, includes, isArray, isEmpty, isString, join, size} from 'lodash'
import {nextReadonlyFormScope} from '@/utils/form-scope'
import {flushFormDraft} from '@/utils/form-draft'
import {definitionsApi} from '@/api/definitions'
import {logCaughtError} from '@/utils/log-caught-error'
import TaxUnitMultiSelect from '@/components/export/TaxUnitMultiSelect.vue'
import DefSelector from '@/components/wizard/DefSelector.vue'
import type {ConfigDefinition, ConfigLevel, SelectorDefRow} from '@/types/definition'

type FormModelValue = string | undefined | string[]

const props = withDefaults(defineProps<{
  schema: FormSpec
  submitting: boolean
  /** 卡级错误标记（仅触发安全通用文案；字段级见 fieldErrors） */
  error: string | null
  /** 已决只读态：控件原生禁用并回填真实值，不渲染操作区或卡级错误。 */
  readonly?: boolean
  /** 未决表单的过程性禁用：保留字段与操作区，不改变只读回填语义。 */
  disabled?: boolean
  /** 只禁用提交、取消和业务动作；本地字段与草稿仍可编辑。 */
  businessWriteBlocked?: boolean
  /** 只读态回填值 / 待填态草稿值。 */
  initialValues?: Record<string, unknown> | null
  /**
   * 只读态是否加载 `optionsFrom` 选项源（opt-in，默认 false）。
   *
   * <p>只有固定筛选（`ExportFilterForm`）开启：已决筛选卡需要用现有 provider 还原
   * 编码→名称；普通 GF/定义选择只读保持不加载，避免历史多卡各发一次全量请求。
   */
  readonlyOptions?: boolean
  /** 交互卡的轮次归属：DOM 作用域与草稿键。 */
  toolCallId?: string
  /** 长标题在字段主滚动区内完整显示。 */
  fullTitle?: string
  /** 只读结局原因与字段共用主滚动区。 */
  readOnlyReason?: string | null
  readOnlyReasonTone?: 'neutral' | 'error'
  /** 后端结构化错误按字段归属，与本地复核结果合并渲染。 */
  fieldErrors?: FormValueIssue[] | null
  /** 业务拒绝终态：隐藏提交入口，仅保留不可重试提示与取消。 */
  rejected?: boolean
  /** 固定筛选的本地选项源适配。 */
  optionLoader?: (sourceId: string) => Promise<readonly FormFieldOption[]>
  /** 操作按钮上方的提交后果提示行（只读态不渲染）。 */
  actionHint?: string
}>(), {
  disabled: false,
  businessWriteBlocked: false,
  initialValues: null,
  readonlyOptions: false,
  toolCallId: undefined,
  fullTitle: '',
  readOnlyReason: null,
  readOnlyReasonTone: 'error',
  fieldErrors: null,
  rejected: false,
  actionHint: ''
})

const emit = defineEmits<{
  (event: 'submit', values: Record<string, unknown>): void
  (event: 'cancel'): void
  (event: 'draft', values: Record<string, unknown>): void
}>()

const {t, te} = useI18n()

const scope = props.toolCallId ?? nextReadonlyFormScope()
const draftToolCallId = props.toolCallId
const isInteractive = typeof props.readonly !== 'boolean' || !props.readonly

const FI_BASE = 'w-full border rounded-[8px] px-[9px] py-[6px] font-[inherit] text-[13px] leading-[normal] text-[#1f2328] [outline:none] transition-colors duration-[150ms] motion-reduce:transition-none focus:border-[#2563eb] focus-visible:ring-2 focus-visible:ring-[#2563eb] focus-visible:ring-offset-1 disabled:cursor-default'
const FI_DISABLED = 'disabled:bg-[#f6f7f9] disabled:text-[#8b949e]'
const FI_READONLY = 'disabled:bg-white disabled:text-[#57606a]'
const FI_IDLE = 'border-solid border-[#e3e6ea] bg-white'
const FI_BAD = 'border-solid border-[#c0392b] bg-[#fdf1ef]'
const FMSG = 'block text-[11.8px] leading-[1.5] text-[#c0392b] bg-[#fdf1ef] border border-solid border-[#f0d5d0] rounded-[6px] px-[8px] py-[5px]'
const GF_FOCUS = 'focus-visible:outline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-[#2563eb] motion-reduce:transition-none'
const GF_CANCEL = `flex-none whitespace-nowrap min-w-[56px] rounded-[8px] px-[13px] py-[5px] text-[12.6px] border border-solid border-[#e3e6ea] transition-all duration-[150ms] bg-white text-[#57606a] hover:border-[#8b949e] hover:text-[#1f2328] disabled:opacity-50 disabled:cursor-default ${GF_FOCUS}`
const GF_SUBMIT = `flex-none whitespace-nowrap min-w-[56px] rounded-[8px] px-[13px] py-[5px] text-[12.6px] border border-solid border-transparent transition-all duration-[150ms] bg-[#2563eb] text-white font-semibold hover:brightness-[1.08] disabled:opacity-50 disabled:cursor-default disabled:bg-[#8b949e] disabled:font-normal ${GF_FOCUS}`

function initialModel(): Record<string, FormModelValue> {
  const base = buildInitialValues(props.schema) as Record<string, FormModelValue>
  const values = props.initialValues
  if (!values) {
    return base
  }
  for (const field of props.schema.fields) {
    if (!Object.prototype.hasOwnProperty.call(values, field.key)) {
      continue
    }
    const value = values[field.key]
    if (field.type === 'text') {
      if (typeof value === 'string') {
        base[field.key] = value
      }
    } else if (field.type === 'enum') {
      if (typeof value === 'string' && (field.optionsFrom?.sourceId !== undefined
          || (field.options ?? []).some((option) => option.value === value))) {
        base[field.key] = value
      }
    } else if (field.type === 'multi_select' && isArray(value)) {
      if (field.optionsFrom?.sourceId !== undefined) {
        base[field.key] = value.filter((item): item is string => typeof item === 'string')
      } else {
        const allowed = new Set((field.options ?? []).map((option) => option.value))
        base[field.key] = value.filter((item): item is string => typeof item === 'string' && allowed.has(item))
      }
    } else if (field.type === 'single_select' && isString(value)) {
      const readonly = typeof props.readonly === 'boolean' && props.readonly
      if (readonly || (field.options ?? []).some((option) => option.value === value)) {
        base[field.key] = value
      }
    }
  }
  return base
}

const model = ref<Record<string, FormModelValue>>(initialModel())
const rootRef = ref<HTMLElement | null>(null)
const localIssues = ref<FormValueIssue[]>([])
const touched = reactive(new Set<string>())
const externalOptions = ref<Record<string, readonly FormFieldOption[]>>({})
const sourceRequestSeq = new Map<string, number>()

function rehydrateReadonlyModel(): void {
  if (typeof props.readonly !== 'boolean' || !props.readonly) {
    return
  }
  model.value = initialModel()
  localIssues.value = []
}

watch(
    () => [props.readonly, props.initialValues] as const,
    rehydrateReadonlyModel,
    {deep: true, immediate: true}
)

const isFormDisabled = computed(() => (typeof props.readonly === 'boolean' && props.readonly) || props.submitting || (typeof props.disabled === 'boolean' && props.disabled))

function isSectionStart(field: FormFieldSpec): boolean {
  if (!field.sectionTitle) {
    return false
  }
  const index = props.schema.fields.findIndex((candidate) => candidate.key === field.key)
  return index === 0 || props.schema.fields[index - 1]?.sectionKey !== field.sectionKey
}

function controlIdOfKey(key: string): string {
  return isInteractive ? `gf-field-${key}` : `gf-field-${scope}-${key}`
}

function controlId(field: FormFieldSpec): string {
  return controlIdOfKey(field.key)
}

function controlTestId(field: FormFieldSpec): string {
  return `gf-field-${scope}-${field.key}`
}

function hintId(field: FormFieldSpec): string {
  return `${controlId(field)}-hint`
}

function errorId(field: FormFieldSpec): string {
  return `${controlId(field)}-error`
}

function hintOf(field: FormFieldSpec): string {
  return isRequired(field) ? t('ai.gf.hint.required') : ''
}

function optionStatusId(field: FormFieldSpec): string {
  return `${controlId(field)}-options-status`
}

function describedBy(field: FormFieldSpec): string {
  const ids = [hintId(field)]
  if (optionStatusOf(field) !== null) {
    ids.push(optionStatusId(field))
  }
  if (!isEmpty(fieldIssues(field))) {
    ids.push(errorId(field))
  }
  return join(ids, ' ')
}

function isRequired(field: FormFieldSpec): boolean {
  return typeof field.required === 'boolean' && field.required
}

function isDisabled(): boolean {
  return isFormDisabled.value
}

function textValue(key: string): string {
  const value = model.value[key]
  return typeof value === 'string' ? value : ''
}

function setValue(key: string, value: FormModelValue): void {
  model.value = {...model.value, [key]: value}
  touched.add(key)
  emit('draft', {...model.value})
}

type OptionStatus = 'loading' | 'failed' | 'empty'

const sourceLoading = reactive<Record<string, boolean>>({})
const sourceFailed = reactive<Record<string, boolean>>({})

function isSourceLoading(field: FormFieldSpec): boolean {
  return typeof sourceLoading[field.key] === 'boolean' && sourceLoading[field.key]
}

function hasSourceFailed(field: FormFieldSpec): boolean {
  return typeof sourceFailed[field.key] === 'boolean' && sourceFailed[field.key]
}

function optionStatusOf(field: FormFieldSpec): OptionStatus | null {
  if (field.type !== 'enum' && field.type !== 'multi_select') {
    return null
  }
  if (isSourceLoading(field)) {
    return 'loading'
  }
  if (hasSourceFailed(field)) {
    return 'failed'
  }
  return isEmpty(optionsOf(field)) ? 'empty' : null
}

function optionStatusText(field: FormFieldSpec): string {
  const status = optionStatusOf(field)
  if (status === 'loading') {
    return t('ai.gf.options.loading')
  }
  if (status === 'failed') {
    return t('ai.gf.options.loadFailed')
  }
  if (status === 'empty') {
    return t('ai.gf.options.empty')
  }
  return ''
}

function isTaxUnitField(field: FormFieldSpec): boolean {
  return field.optionsFrom?.sourceId === 'tax-units'
}

const selectionField = computed<FormFieldSpec | null>(() => {
  if (props.schema.purpose !== SELECTION_FORM_PURPOSE) {
    return null
  }
  return props.schema.fields.find((field) => field.key === 'defCodes' && field.type === 'multi_select') ?? null
})
const isSelectionForm = computed(() => selectionField.value !== null)

function isSelectionField(field: FormFieldSpec): boolean {
  return selectionField.value !== null && field.key === selectionField.value.key
}

const selectionLabel = computed(() => t('ai.gf.definitionSelection.label'))

function fieldLabel(field: FormFieldSpec): string {
  return isSelectionField(field) ? selectionLabel.value : field.label
}

const validationSchema = computed<FormSpec>(() => {
  if (!isSelectionForm.value) {
    return props.schema
  }
  const label = selectionLabel.value
  return {
    ...props.schema,
    fields: props.schema.fields.map((field) => isSelectionField(field) ? {...field, label} : field)
  }
})

const selectionRows = ref<ConfigDefinition[]>([])
const selectionLoading = ref(false)
const selectionLoaded = ref(false)
const selectionError = ref(false)
let selectionLoadSeq = 0

const readonlySnapshotRows = computed<ConfigDefinition[]>(() => {
  if (typeof props.readonly !== 'boolean' || !props.readonly || !isSelectionForm.value) {
    return []
  }
  const raw = props.initialValues?.[DEFINITION_DISPLAY_SNAPSHOT_KEY]
  if (!isArray(raw)) {
    return []
  }
  const rows: ConfigDefinition[] = []
  for (const entry of raw) {
    if (entry === null || typeof entry !== 'object') {
      continue
    }
    const item = entry as Record<string, unknown>
    if (typeof item.code !== 'string' || isEmpty(item.code)) {
      continue
    }
    rows.push({
      code: item.code,
      name: typeof item.name === 'string' ? item.name : '',
      level: (typeof item.level === 'string' && !isEmpty(item.level) ? item.level : 'GLOBAL') as ConfigLevel,
      description: typeof item.description === 'string' ? item.description : '',
      sortOrder: size(rows),
      fields: []
    })
  }
  return rows
})

/**
 * 只读选择卡的行来源：快照优先；快照缺失时由 `schema.options` 派生 code/name
 * （无层级/描述 ⇒ DefSelector 隐藏对应列），绝不反查定义、不补假数据。
 */
const readonlyOptionRows = computed<SelectorDefRow[]>(() => {
  if (typeof props.readonly !== 'boolean' || !props.readonly || !isSelectionForm.value) {
    return []
  }
  if (!isEmpty(readonlySnapshotRows.value)) {
    return readonlySnapshotRows.value
  }
  return (selectionField.value?.options ?? []).map((option) => ({
    code: option.value,
    name: option.label ?? option.value
  }))
})

function selectionRowsFor(): readonly SelectorDefRow[] {
  return (typeof props.readonly === 'boolean' && props.readonly) ? readonlyOptionRows.value : selectionRows.value
}

/**
 * 数量口径 = 实际可见的表格行集合：部分定义加载时按已加载行计数，避免 `2/1`；
 * 定义尚未加载（或正在加载）时回退 options；加载失败/已加载为空时不虚报 N/N。
 */
const selectionCountCodes = computed<readonly string[]>(() => {
  if (!isSelectionForm.value) {
    return []
  }
  const rows = selectionRowsFor()
  if (!isEmpty(rows)) {
    return rows.map((row) => row.code)
  }
  const pending = selectionLoading.value || (!selectionLoaded.value && !selectionError.value)
  return pending ? (selectionField.value?.options ?? []).map((option) => option.value) : []
})

/** 已选 = 受控模型与表格行集合的交集：勾选/全选/取消/草稿恢复都实时反映。 */
const selectionSelectedCount = computed(() => {
  const field = selectionField.value
  if (field === null) {
    return 0
  }
  const codes = new Set(selectionCountCodes.value)
  return size(multiValues(field).filter((code) => codes.has(code)))
})

const selectionTotalCount = computed(() => size(selectionCountCodes.value))

const selectionCountText = computed(() => t('ai.gf.definitionSelection.selectedCount', {
  selected: selectionSelectedCount.value,
  total: selectionTotalCount.value
}))

async function loadSelectionDefinitions(): Promise<void> {
  const field = selectionField.value
  if (field === null || (typeof props.readonly === 'boolean' && props.readonly)) {
    return
  }
  const seq = ++selectionLoadSeq
  selectionLoading.value = true
  selectionLoaded.value = false
  selectionError.value = false
  try {
    const all = await definitionsApi.listDefinitions()
    if (seq !== selectionLoadSeq) {
      return
    }
    const byCode = new Map(all.map((definition) => [definition.code, definition]))
    const options = field.options ?? []
    const rows = options
        .map((option) => byCode.get(option.value))
        .filter((definition): definition is ConfigDefinition => definition !== undefined)
    selectionRows.value = rows
    const covered = !isEmpty(options)
        && size(rows) === size(options)
        && multiValues(field).every((code) => byCode.has(code))
    selectionLoaded.value = covered
    selectionError.value = !covered
  } catch (error) {
    if (seq !== selectionLoadSeq) {
      return
    }
    logCaughtError(error, 'components/AiPanel/FormRenderer.vue:selection-defs')
    selectionRows.value = []
    selectionError.value = true
  } finally {
    if (seq === selectionLoadSeq) {
      selectionLoading.value = false
    }
  }
}

const isSelectionEmpty = computed(() => {
  const field = selectionField.value
  return field !== null && (typeof props.readonly !== 'boolean' || !props.readonly) && isEmpty(multiValues(field))
})

const isSelectionSubmitBlocked = computed(() => isSelectionForm.value && (typeof props.readonly !== 'boolean' || !props.readonly)
    && (isSelectionEmpty.value || !selectionLoaded.value || selectionLoading.value || selectionError.value))

const isReviewAssignmentForm = computed(() => props.schema.purpose === ASSIGN_REVIEWER_FORM_PURPOSE)

const isReviewSubmitBlocked = computed(() => {
  if (!isReviewAssignmentForm.value) {
    return false
  }
  return props.schema.fields.some((field) => {
    const options = optionsOf(field)
    if (isEmpty(options)) {
      return true
    }
    const value = textValue(field.key)
    return value !== '' && !options.some((option) => option.value === value)
  })
})

const reviewSummaryRows = computed<Array<{ key: string; label: string; value: string }>>(() => {
  if (!isReviewAssignmentForm.value || typeof props.readonly !== 'boolean' || !props.readonly) {
    return []
  }
  const values = props.initialValues
  if (!values) {
    return []
  }
  const reviewerId = isString(values[REVIEWER_FIELD_KEY]) ? values[REVIEWER_FIELD_KEY] : ''
  if (isEmpty(reviewerId)) {
    return []
  }
  const field = props.schema.fields.find((candidate) => candidate.key === REVIEWER_FIELD_KEY)
  const option = (field?.options ?? []).find((candidate) => candidate.value === reviewerId)
  const reviewerName = isString(values.reviewerName) && !isEmpty(values.reviewerName)
      ? values.reviewerName
      : (option?.label ?? reviewerId)
  const rows: Array<{ key: string; label: string; value: string }> = [{
    key: 'reviewerName',
    label: t('ai.gf.reviewAssignment.reviewerName'),
    value: reviewerName
  }]
  if (isString(values.currentStep) && !isEmpty(values.currentStep)) {
    rows.push({
      key: 'currentStep',
      label: t('ai.gf.reviewAssignment.currentStep'),
      value: t(`ai.gf.reviewAssignment.steps.${values.currentStep}`) === `ai.gf.reviewAssignment.steps.${values.currentStep}`
          ? values.currentStep
          : t(`ai.gf.reviewAssignment.steps.${values.currentStep}`)
    })
  }
  if (isString(values.reviewStatus) && !isEmpty(values.reviewStatus)) {
    rows.push({
      key: 'reviewStatus',
      label: t('ai.gf.reviewAssignment.reviewStatus'),
      value: t(`ai.gf.reviewAssignment.statuses.${values.reviewStatus}`) === `ai.gf.reviewAssignment.statuses.${values.reviewStatus}`
          ? values.reviewStatus
          : t(`ai.gf.reviewAssignment.statuses.${values.reviewStatus}`)
    })
  }
  return rows
})

function freezeSelectionSnapshot(values: Record<string, unknown>): Array<Record<string, unknown>> | null {
  const field = selectionField.value
  if (field === null) {
    return null
  }
  const raw = values[field.key]
  const codes = isArray(raw) ? raw.filter((item): item is string => typeof item === 'string') : []
  const byCode = new Map(selectionRows.value.map((definition) => [definition.code, definition]))
  for (const code of codes) {
    if (!byCode.has(code)) {
      return null
    }
  }
  const selected = new Set(codes)
  return selectionRows.value.map((definition) => ({
    code: definition.code,
    name: definition.name ?? '',
    level: definition.level,
    description: definition.description ?? '',
    selected: selected.has(definition.code)
  }))
}

function multiValues(field: FormFieldSpec): string[] {
  const value = model.value[field.key]
  return isArray(value) ? value.filter((item): item is string => typeof item === 'string') : []
}

function isMultiChecked(field: FormFieldSpec, value: string): boolean {
  const current = model.value[field.key]
  return isArray(current) && includes(current, value)
}

function multiSelectedCount(field: FormFieldSpec): number {
  const current = model.value[field.key]
  if (!isArray(current)) {
    return 0
  }
  const selected = new Set(current)
  return size(optionsOf(field).filter((option) => selected.has(option.value)))
}

function isMultiAllSelected(field: FormFieldSpec): boolean {
  const options = optionsOf(field)
  return !isEmpty(options) && multiSelectedCount(field) === size(options)
}

function isMultiPartiallySelected(field: FormFieldSpec): boolean {
  const selected = multiSelectedCount(field)
  return selected > 0 && selected < size(optionsOf(field))
}

function shouldShowMultiTools(field: FormFieldSpec): boolean {
  const optionCount = size(optionsOf(field))
  return optionCount > 6
      && optionStatusOf(field) === null
      && (typeof props.readonly !== 'boolean' || !props.readonly)
      && !isDisabled()
}

function onMultiSelectAll(field: FormFieldSpec): void {
  if (!shouldShowMultiTools(field)) {
    return
  }
  const values = isMultiAllSelected(field) ? [] : optionsOf(field).map((option) => option.value)
  setValue(field.key, values)
}

function onMultiToggle(key: string, value: string, checked: boolean): void {
  const current = model.value[key]
  const list = isArray(current) ? current : []
  setValue(key, checked ? [...list, value] : list.filter((item) => item !== value))
}

function optionsOf(field: FormFieldSpec): readonly FormFieldOption[] {
  const resolved = resolveFieldOptions(field, externalOptions.value)
  if (typeof props.readonly !== 'boolean' || !props.readonly || !isEmpty(resolved) || field.optionsFrom?.sourceId === undefined) {
    return resolved
  }
  const value = model.value[field.key]
  const values = isArray(value)
      ? value.filter((item): item is string => typeof item === 'string' && !isEmpty(item))
      : typeof value === 'string' && !isEmpty(value) ? [value] : []
  return values.map((item) => ({value: item}))
}

async function refreshSourceOptions(field: FormFieldSpec): Promise<void> {
  const sourceId = field.optionsFrom?.sourceId
  if (!sourceId || !props.optionLoader) {
    return
  }
  const seq = (sourceRequestSeq.get(field.key) ?? 0) + 1
  sourceRequestSeq.set(field.key, seq)
  sourceLoading[field.key] = true
  sourceFailed[field.key] = false
  try {
    const resolved = await props.optionLoader(sourceId)
    if (sourceRequestSeq.get(field.key) !== seq) {
      return
    }
    externalOptions.value = {...externalOptions.value, [field.key]: resolved}
    sourceLoading[field.key] = false
  } catch (error) {
    if (sourceRequestSeq.get(field.key) !== seq) {
      return
    }
    logCaughtError(error, `form-source:${field.key}:${sourceId}`)
    externalOptions.value = {...externalOptions.value, [field.key]: EMPTY_FORM_FIELD_OPTIONS}
    sourceLoading[field.key] = false
    sourceFailed[field.key] = true
  }
}

onMounted(() => {
  if (typeof props.readonly !== 'boolean' || !props.readonly || (typeof props.readonlyOptions === 'boolean' && props.readonlyOptions)) {
    for (const field of props.schema.fields) {
      if (field.optionsFrom?.sourceId) {
        void refreshSourceOptions(field)
      }
    }
  }
  if (isSelectionForm.value && (typeof props.readonly !== 'boolean' || !props.readonly)) {
    void loadSelectionDefinitions()
  }
})

onBeforeUnmount(() => {
  if (draftToolCallId) {
    flushFormDraft(draftToolCallId)
  }
})

function fieldIssues(field: FormFieldSpec): FormValueIssue[] {
  const issues = localIssues.value.filter((issue) => issue.key === field.key)
  for (const issue of props.fieldErrors ?? []) {
    if (issue.key === field.key) {
      issues.push(issue)
    }
  }
  return issues
}

function issueText(field: FormFieldSpec, issue: FormValueIssue): string {
  const key = `ai.gf.errors.${issue.code}`
  if (te(key)) {
    return t(key, {label: field.label, limit: MAX_TEXT_VALUE_CHARS})
  }
  return t('ai.gf.errors.UNKNOWN_ERROR')
}

const liveSummary = computed(() => {
  const parts: string[] = []
  for (const field of props.schema.fields) {
    for (const issue of fieldIssues(field)) {
      parts.push(issueText(field, issue))
    }
  }
  return join(parts, t('ai.gf.hintSeparator'))
})

const canRetry = computed(() => !props.rejected
    && (props.fieldErrors ?? []).every((issue) => isRetryableIssue(issue.code)))

const cardError = computed(() => {
  const hasCardIssue = localIssues.value.some((issue) => !props.schema.fields.some((field) => issue.key === field.key))
      || (props.fieldErrors ?? []).some((issue) => !props.schema.fields.some((field) => issue.key === field.key))
      || !isEmpty(props.error)
  return hasCardIssue ? t('ai.gf.cardError') : ''
})

function fieldClass(field: FormFieldSpec): string {
  const disabledTone = (typeof props.readonly === 'boolean' && props.readonly) ? FI_READONLY : FI_DISABLED
  return `${FI_BASE} ${disabledTone} ${!isEmpty(fieldIssues(field)) ? FI_BAD : FI_IDLE}`
}

async function focusFirstIssue(issues: FormValueIssue[]): Promise<void> {
  await nextTick()
  const first = head(issues)
  if (!first) {
    return
  }
  const element = rootRef.value?.querySelector<HTMLElement>(`[id="${controlIdOfKey(first.key)}"]`)
  if (!element) {
    return
  }
  const field = props.schema.fields.find((candidate) => candidate.key === first.key)
  if (field?.type === 'multi_select') {
    const option = element.querySelector<HTMLInputElement>('input[data-multi-option]:not(:disabled)')
    ;(option ?? element).focus()
    return
  }
  element.focus()
}

function onCancel(): void {
  if (isFormDisabled.value || (typeof props.businessWriteBlocked === 'boolean' && props.businessWriteBlocked)) {
    return
  }
  emit('cancel')
}

function onSubmit(): void {
  if (isFormDisabled.value || (typeof props.businessWriteBlocked === 'boolean' && props.businessWriteBlocked)
      || isSelectionSubmitBlocked.value || isReviewSubmitBlocked.value) {
    return
  }
  const issues = checkFormIssues(validationSchema.value, model.value, externalOptions.value)
  localIssues.value = issues
  if (!isEmpty(issues)) {
    void focusFirstIssue(issues)
    return
  }
  if (draftToolCallId) {
    flushFormDraft(draftToolCallId)
  }
  const values = visibleValues(props.schema, {...model.value})
  if (isSelectionForm.value && (typeof props.readonly !== 'boolean' || !props.readonly)) {
    const snapshot = freezeSelectionSnapshot(values)
    if (snapshot === null) {
      selectionError.value = true
      return
    }
    values[DEFINITION_DISPLAY_SNAPSHOT_KEY] = snapshot
  }
  emit('submit', values)
}
</script>
