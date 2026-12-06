<template>
  <div
      ref="rootRef"
      :data-testid="`gf-form-${scope}`"
      class="min-w-0"
  >
    <div :class="['min-w-0 p-1', isSelectionForm ? 'overflow-visible' : 'max-h-[min(320px,45vh)] overflow-y-auto', SCROLLBAR_CLASS]"
         data-testid="gf-fields">
      <div class="flex flex-col gap-[8px]">
        <p v-if="fullTitle"
           class="m-0 break-words text-[12.6px] font-semibold leading-[1.55] text-[#1f2328] [overflow-wrap:anywhere]"
           data-testid="gf-full-title">{{ fullTitle }}</p>
        <div v-for="field in visibleFields" :key="field.key">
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
                :class="fieldIssues(field).length > 0 ? 'text-[#c0392b]' : 'text-[#57606a]'"
            >
              {{ field.label }}<span v-if="isRequired(field)" class="text-[#c0392b]" aria-hidden="true"> *</span>
            </label>
            <span :id="hintId(field)" class="sr-only">{{ hintOf(field) }}</span>

            <span v-if="readonly && isSensitiveField(field) && field.type !== 'multi_select'"
                  class="block text-[13px] leading-[normal] text-[#57606a]">{{ MASKED_VALUE }}</span>
            <textarea
                v-else-if="field.type === 'text' && field.variant === 'longText'"
                :id="controlId(field)"
                :data-testid="controlTestId(field)"
                :data-long-text="field.key"
                :class="[fieldClass(field), 'resize-none overflow-y-hidden']"
                :value="textValue(field.key)"
                :placeholder="field.placeholder"
                :maxlength="MAX_LONGTEXT_VALUE_CHARS"
                :disabled="isDisabled(field)"
                :aria-invalid="fieldIssues(field).length > 0"
                :aria-required="isRequired(field)"
                :aria-describedby="describedBy(field)"
                rows="4"
                @input="onLongTextInput(field.key, $event)"
            ></textarea>
            <input
                v-else-if="field.type === 'text'"
                :id="controlId(field)"
                :data-testid="controlTestId(field)"
                :type="inputTypeOf(field)"
                :class="fieldClass(field)"
                :value="textValue(field.key)"
                :placeholder="field.placeholder"
                :maxlength="MAX_TEXT_VALUE_CHARS"
                :disabled="isDisabled(field)"
                :aria-invalid="fieldIssues(field).length > 0"
                :aria-required="isRequired(field)"
                :aria-describedby="describedBy(field)"
                @input="setValue(field.key, ($event.target as HTMLInputElement).value)"
            />
            <input
                v-else-if="field.type === 'number'"
                :id="controlId(field)"
                :data-testid="controlTestId(field)"
                type="number"
                :class="fieldClass(field)"
                :value="numberValue(field.key)"
                :placeholder="field.placeholder"
                :min="numberBound(field.min)"
                :max="numberBound(field.max)"
                :step="field.step"
                :disabled="isDisabled(field)"
                :aria-invalid="fieldIssues(field).length > 0"
                :aria-required="isRequired(field)"
                :aria-describedby="describedBy(field)"
                @input="onNumberInput(field.key, $event)"
            />
            <label v-else-if="field.type === 'boolean'" class="relative inline-flex h-[18px] w-[34px] align-middle">
              <input
                  :id="controlId(field)"
                  :data-testid="controlTestId(field)"
                  type="checkbox"
                  class="absolute inset-0 m-0 h-full w-full cursor-pointer appearance-none rounded-[999px] [outline:none] focus-visible:ring-2 focus-visible:ring-[#2563eb] focus-visible:ring-offset-2 disabled:cursor-default"
                  :checked="model[field.key] === true"
                  :disabled="isDisabled(field)"
                  :aria-invalid="fieldIssues(field).length > 0"
                  :aria-describedby="describedBy(field)"
                  @change="setValue(field.key, ($event.target as HTMLInputElement).checked)"
              />
              <span
                  class="pointer-events-none absolute inset-0 rounded-[999px] transition-colors duration-[150ms]"
                  :class="model[field.key] === true ? 'bg-[#2563eb]' : 'bg-[#e3e6ea]'"
                  aria-hidden="true"
              ></span>
              <span
                  class="pointer-events-none absolute left-[2px] top-[2px] h-[14px] w-[14px] rounded-[50%] bg-white transition-transform duration-[150ms] motion-reduce:transition-none"
                  :class="model[field.key] === true ? 'translate-x-[16px]' : ''"
                  aria-hidden="true"
              ></span>
            </label>
            <input
                v-else-if="field.type === 'date'"
                :id="controlId(field)"
                :data-testid="controlTestId(field)"
                type="date"
                :class="fieldClass(field)"
                :value="textValue(field.key)"
                :min="dateBound(field.min)"
                :max="dateBound(field.max)"
                :disabled="isDisabled(field)"
                :aria-invalid="fieldIssues(field).length > 0"
                :aria-required="isRequired(field)"
                :aria-describedby="describedBy(field)"
                @input="setValue(field.key, ($event.target as HTMLInputElement).value)"
            />
            <fieldset
                v-else-if="field.type === 'enum' && field.variant === 'radio'"
                :id="controlId(field)"
                class="m-0 min-w-0 border-0 p-0"
                :aria-invalid="fieldIssues(field).length > 0"
                :aria-describedby="describedBy(field)"
            >
              <legend
                  class="mb-[4px] block break-words text-[12.2px] [overflow-wrap:anywhere]"
                  :class="fieldIssues(field).length > 0 ? 'text-[#c0392b]' : 'text-[#57606a]'"
              >{{ field.label }}<span v-if="isRequired(field)" class="text-[#c0392b]" aria-hidden="true"> *</span>
              </legend>
              <span class="flex flex-wrap gap-[6px]">
                <label class="inline-flex min-h-[24px] items-center gap-[5px] text-[12.2px] text-[#57606a]">
                  <input
                      type="radio"
                      :name="controlId(field)"
                      value=""
                      class="m-0 accent-[#2563eb]"
                      :checked="textValue(field.key) === ''"
                      :disabled="isDisabled(field)"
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
                      :disabled="isDisabled(field)"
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
                :disabled="isDisabled(field)"
                :aria-invalid="fieldIssues(field).length > 0"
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
            <TaxUnitMultiSelect
                v-else-if="field.type === 'multi_select' && isTaxUnitField(field)"
                :id="controlId(field)"
                :data-testid="controlTestId(field)"
                :model-value="multiValues(field)"
                :options="optionsOf(field)"
                :disabled="isDisabled(field)"
                :aria-invalid="fieldIssues(field).length > 0"
                :aria-describedby="describedBy(field)"
                @update:model-value="setValue(field.key, $event)"
            />
            <fieldset
                v-else-if="field.type === 'multi_select' && isInteractiveSelection(field)"
                :data-testid="`gf-selection-${field.key}`"
                class="m-0 min-w-0 border-0 p-0"
                :aria-label="fieldLabel(field)"
                :aria-invalid="fieldIssues(field).length > 0"
                :aria-describedby="describedBy(field)"
            >
              <DefSelector
                  :model-value="multiValues(field)"
                  :defs="selectionRowsFor()"
                  :loading="!props.readonly && selectionLoading"
                  :disabled="isDisabled(field)"
                  :show-meta="false"
                  :show-index="true"
                  :show-filters="false"
                  @update:model-value="setValue(field.key, $event)"
              />
              <div
                  v-if="selectionError && props.readonly !== true"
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
                :aria-invalid="fieldIssues(field).length > 0"
                :aria-describedby="describedBy(field)"
            >
              <legend
                  class="mb-[4px] block break-words text-[12.2px] [overflow-wrap:anywhere]"
                  :class="fieldIssues(field).length > 0 ? 'text-[#c0392b]' : 'text-[#57606a]'"
              >
                {{ field.label }}<span v-if="isRequired(field)" class="text-[#c0392b]" aria-hidden="true"> *</span>
              </legend>
              <div v-if="showMultiTools(field)"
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
                      :disabled="isDisabled(field)"
                      :aria-describedby="describedBy(field)"
                      @change="onMultiSelectAll(field)"
                  />
                  {{ t('ai.gf.multiSelect.selectAll') }}
                </label>
                <span :data-testid="`${controlTestId(field)}-selected-count`">
                  {{
                    t('ai.gf.multiSelect.selectedCount', {
                      selected: multiSelectedCount(field),
                      total: optionsOf(field).length
                    })
                  }}
                </span>
              </div>
              <span v-if="readonly && isSensitiveField(field)"
                    class="block text-[13px] leading-[normal] text-[#57606a]">{{ MASKED_VALUE }}</span>
              <span v-else-if="optionStatusOf(field) === null" class="flex flex-wrap gap-[6px]">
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
                      :disabled="isDisabled(field)"
                      :aria-invalid="fieldIssues(field).length > 0"
                      :aria-required="isRequired(field)"
                      :aria-describedby="describedBy(field)"
                      @change="onMultiToggle(field.key, option.value, ($event.target as HTMLInputElement).checked)"
                  />
                  {{ option.label ?? option.value }}
                </label>
              </span>
            </fieldset>
            <div v-else-if="field.type === 'attachment'" class="min-w-0">
              <input
                  :id="controlId(field)"
                  :data-testid="controlTestId(field)"
                  type="file"
                  :accept="ATTACHMENT_ACCEPT"
                  :class="['block w-full text-[12.2px] text-[#57606a] file:mr-[8px] file:rounded-[6px] file:border file:border-solid file:border-[#e3e6ea] file:bg-white file:px-[9px] file:py-[3px] file:text-[12px] file:text-[#57606a] disabled:cursor-default', fieldIssues(field).length > 0 ? 'rounded-[6px] border border-solid border-[#c0392b] p-[4px]' : '']"
                  :disabled="isDisabled(field) || businessWriteBlocked || !uploadContext || uploading[field.key] === true"
                  :aria-invalid="fieldIssues(field).length > 0"
                  :aria-required="isRequired(field)"
                  :aria-describedby="describedBy(field)"
                  @change="onAttachmentChange(field, $event)"
              />
              <span v-if="uploading[field.key]"
                    class="mt-[4px] block text-[11.8px] text-[#8b949e]">{{ t('ai.gf.attachment.uploading') }}</span>
              <span v-else-if="attachmentOf(field)"
                    class="mt-[5px] flex flex-wrap items-center gap-[8px] text-[11.8px] text-[#57606a]">
                <span class="break-all">{{ attachmentOf(field)?.fileName }}</span>
                <span class="text-[#8b949e]">{{ formatBytes(attachmentOf(field)?.size) }}</span>
                <button
                    v-if="!readonly"
                    type="button"
                    :data-testid="`gf-attach-remove-${field.key}`"
                    class="rounded-[6px] border border-solid border-[#e3e6ea] bg-white px-[7px] py-[2px] text-[11.8px] text-[#57606a] hover:border-[#8b949e] hover:text-[#1f2328] focus-visible:outline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-[#2563eb]"
                    :disabled="disabled"
                    @click="removeAttachment(field.key)"
                >{{ t('ai.gf.attachment.remove') }}</button>
              </span>
              <span v-else-if="!readonly" class="mt-[4px] block text-[11.4px] text-[#8b949e]">
                {{ t('ai.gf.attachment.choose') }} · {{ t('ai.gf.attachment.hint') }}
              </span>
            </div>
            <span v-else :class="FMSG">
              {{ t('ai.gf.unsupportedType', {label: field.label, type: formFieldTypeText(field.type)}) }}
            </span>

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
                  :disabled="isDisabled(field) || isSourceLoading(field)"
                  @click="refreshSourceOptions(field)"
              >{{ t('ai.gf.options.retry') }}
              </button>
            </div>
            <span v-if="fieldIssues(field).length > 0" :id="errorId(field)" :class="[FMSG, 'mt-[5px]']">
              {{ fieldIssues(field).map((issue) => issueText(field, issue)).join('；') }}
            </span>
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

    <span
        v-if="!readonly && cascadeNotice"
        class="mt-[8px] block rounded-[6px] border border-solid border-[#e3e6ea] bg-[#f6f7f9] px-[8px] py-[5px] text-[11.8px] leading-[1.5] text-[#57606a]"
        data-testid="gf-cascade-notice"
    >{{ cascadeNotice }}</span>

    <div v-if="!readonly" class="mt-[8px] flex flex-wrap items-center justify-end gap-2">
      <span v-if="!canRetry" class="mr-auto text-[11.8px] text-[#57606a]">{{ t('ai.gf.notRetryable') }}</span>
      <button
          type="button"
          data-testid="gf-cancel"
          :class="GF_CANCEL"
          :disabled="disabled || businessWriteBlocked"
          @click="onCancel"
      >{{ t('ai.gf.cancel') }}
      </button>
      <button
          v-if="canRetry"
          type="button"
          data-testid="gf-submit"
          :class="GF_SUBMIT"
          :disabled="disabled || businessWriteBlocked || selectionSubmitBlocked"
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
 * 生成式表单卡体。宿主统一提供业务卡头与卡片外壳。
 * 取值、校验、级联、草稿和附件提交沿用 form-schema 与 store 契约；
 * 控件使用原生元素：普通表单由 `gf-fields` 承担唯一纵向滚动；选择用途下移除其限高滚动，
 * 由 DefSelector 承担唯一纵向滚动。
 */
import {computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch} from 'vue'
import {useI18n} from 'vue-i18n'
import {
  DEFINITION_DISPLAY_SNAPSHOT_KEY,
  EMPTY_FORM_FIELD_OPTIONS,
  MAX_LONGTEXT_VALUE_CHARS,
  MAX_TEXT_VALUE_CHARS,
  SELECTION_FORM_PURPOSE,
  applyDefaultFrom,
  buildInitialValues,
  checkFormIssues,
  clearedCascadeFields,
  isFieldDisabled,
  isFieldRequired,
  isFieldVisible,
  isDecimalText,
  isRetryableIssue,
  pruneCascadeValues,
  resolveFieldOptions,
  visibleValues,
  type FormFieldOption,
  type FormFieldSpec,
  type FormSpec,
  type FormValueIssue
} from '@/types/form-schema'
import {SCROLLBAR_CLASS} from '@/utils/markdown'
import {head} from 'lodash'
import {MASKED_VALUE} from '@/utils/blocks'
import {nextReadonlyFormScope} from '@/utils/form-scope'
import {flushFormDraft} from '@/utils/form-draft'
import {uploadFormAttachment, formOptionSource} from '@/api/ai'
import {definitionsApi} from '@/api/definitions'
import {formFieldTypeText, textFormatText} from '@/utils/card-content'
import {logCaughtError} from '@/utils/log-caught-error'
import TaxUnitMultiSelect from '@/components/export/TaxUnitMultiSelect.vue'
import DefSelector from '@/components/wizard/DefSelector.vue'
import type {ConfigDefinition, ConfigLevel} from '@/types/definition'

/** 七型取值并集（number 以十进制字符串承载，"未填"用 undefined 表示；attachment 的值是 fileId 字符串）。 */
type FormModelValue = string | boolean | undefined | string[]

/** 附件扩展名白名单（与后端 `GenerativeFormAttachmentController` 白名单同源，单一事实源）。 */
const ATTACHMENT_EXTENSIONS = ['png', 'jpg', 'jpeg', 'webp', 'pdf', 'txt', 'csv', 'xlsx'] as const

/** 附件选择器的可接受类型（由白名单派生；浏览器 `accept` 只是软过滤，硬拦在 `onAttachmentChange`）。 */
const ATTACHMENT_ACCEPT = ATTACHMENT_EXTENSIONS.map((ext) => `.${ext}`).join(',')

/** 单件上限（与后端 `MAX_ATTACHMENT_BYTES` / `spring.servlet.multipart.max-file-size` 同口径）。 */
const ATTACHMENT_MAX_BYTES = 5 * 1024 * 1024

/** 本地拒绝码（与 `ai.gf.errors.*` 键尾同名，文案走 locales）。 */
type AttachmentRejection = 'ATTACHMENT_TOO_LARGE' | 'ATTACHMENT_TYPE_UNSUPPORTED'

interface UploadContext {
  runId: string
  toolCallId: string
  signal?: AbortSignal
}

interface AttachmentMeta {
  fileId: string
  fileName: string
  size: number | string
}

const props = withDefaults(defineProps<{
  schema: FormSpec
  submitting: boolean
  /** 卡级错误标记（仅触发安全通用文案；字段级见 fieldErrors） */
  error: string | null
  /** 已决只读态：控件原生禁用并回填真实值，不渲染操作区或卡级错误。 */
  readonly?: boolean
  /** 未决表单的过程性禁用：保留字段与操作区，不改变只读回填语义。 */
  disabled?: boolean
  /** 只禁用提交、取消和附件业务动作；本地字段与草稿仍可编辑。 */
  businessWriteBlocked?: boolean
  /** 只读态回填值 / 待填态草稿值（形状不符的键回落初始态，不把脏数据塞进受控控件）。 */
  initialValues?: Record<string, unknown> | null
  /** 兼容旧调用；业务卡头始终由宿主承担。 */
  showHeader?: boolean
  /** 兼容旧调用；卡片外壳始终由宿主承担。 */
  flat?: boolean
  /** 长标题在字段主滚动区内完整显示。 */
  fullTitle?: string
  /** 只读结局原因与字段共用主滚动区。 */
  readOnlyReason?: string | null
  readOnlyReasonTone?: 'neutral' | 'error'
  /** 后端结构化错误按字段归属，与本地复核结果合并渲染。 */
  fieldErrors?: FormValueIssue[] | null
  /** 可选数据源适配；缺省保持 generative_form 的既有 source API。 */
  optionLoader?: (sourceId: string) => Promise<readonly FormFieldOption[]>
  /** 附件上传归属；缺省时上传控件禁用。 */
  uploadContext?: UploadContext | null
}>(), {
  showHeader: false,
  disabled: false,
  businessWriteBlocked: false,
  initialValues: null,
  fullTitle: '',
  readOnlyReason: null,
  readOnlyReasonTone: 'error',
  fieldErrors: null,
  uploadContext: null
})

const emit = defineEmits<{
  (event: 'submit', values: Record<string, unknown>): void
  (event: 'cancel'): void
  /** 草稿镜像（G-B）：每次改动都 emit，由 store 合并落 sessionStorage（永不进模型上下文）。 */
  (event: 'draft', values: Record<string, unknown>): void
}>()

const {t, te} = useI18n()

/**
 * 卡作用域（L-92）：同一页面里可以同时出现**上一轮已决的只读卡**与**本轮待填卡**，两卡 schema 同形，
 * 字段 DOM id 必撞车（`label for` / `aria-describedby` / 首错聚焦都是按 id 取第一个命中）。
 * 口径：
 * - 轮次作用域 = 本轮挂起的 `toolCallId`（上传归属已带同一值，无需新增宿主入参）；
 * - 只读回放卡没有挂起归属 ⇒ 模块级自增序号（同页任意多卡、含多 app 实例都互不相同；
 *   非交互面无需可预测）；
 * - **交互卡的 DOM id 保持 `gf-field-<key>` 历史形态**（`#gf-field-*` 的既有用例与外部锚点零变更），
 *   轮次唯一的定位一律走 `data-testid="gf-field-<scope>-<key>"`。
 */
const scope = props.uploadContext?.toolCallId ?? nextReadonlyFormScope()
/** 本卡的草稿归属（只读回放卡没有挂起归属 ⇒ 无草稿可 flush）。 */
const draftToolCallId = props.uploadContext?.toolCallId
const interactive = props.readonly !== true

const FI_BASE = 'w-full border rounded-[8px] px-[9px] py-[6px] font-[inherit] text-[13px] leading-[normal] text-[#1f2328] [outline:none] transition-colors duration-[150ms] motion-reduce:transition-none focus:border-[#2563eb] focus-visible:ring-2 focus-visible:ring-[#2563eb] focus-visible:ring-offset-1 disabled:cursor-default'
const FI_DISABLED = 'disabled:bg-[#f6f7f9] disabled:text-[#8b949e]'
const FI_READONLY = 'disabled:bg-white disabled:text-[#57606a]'
const FI_IDLE = 'border-solid border-[#e3e6ea] bg-white'
const FI_BAD = 'border-solid border-[#c0392b] bg-[#fdf1ef]'
const FMSG = 'block text-[11.8px] leading-[1.5] text-[#c0392b] bg-[#fdf1ef] border border-solid border-[#f0d5d0] rounded-[6px] px-[8px] py-[5px]'
const GF_FOCUS = 'focus-visible:outline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-[#2563eb] motion-reduce:transition-none'
const GF_CANCEL = `flex-none whitespace-nowrap min-w-[56px] rounded-[8px] px-[13px] py-[5px] text-[12.6px] border border-solid border-[#e3e6ea] transition-all duration-[150ms] bg-white text-[#57606a] hover:border-[#8b949e] hover:text-[#1f2328] disabled:opacity-50 disabled:cursor-default ${GF_FOCUS}`
const GF_SUBMIT = `flex-none whitespace-nowrap min-w-[56px] rounded-[8px] px-[13px] py-[5px] text-[12.6px] border border-solid border-transparent transition-all duration-[150ms] bg-[#2563eb] text-white font-semibold hover:brightness-[1.08] disabled:opacity-50 disabled:cursor-default disabled:bg-[#8b949e] disabled:font-normal ${GF_FOCUS}`

/** schema 默认值（枚举初值合法默认）：不含任何用户数据，是"用户是否填过"的对照基线。 */
function schemaDefaults(): Record<string, FormModelValue> {
  return buildInitialValues(props.schema) as Record<string, FormModelValue>
}

/** 草稿和只读回填只接受与字段类型相符的值。 */
function initialModel(): Record<string, FormModelValue> {
  const base = schemaDefaults()
  const values = props.initialValues
  if (!values) {
    return base
  }
  for (const field of props.schema.fields) {
    if (!Object.prototype.hasOwnProperty.call(values, field.key)) {
      continue
    }
    const value = values[field.key]
    if (field.type === 'text' || field.type === 'date' || field.type === 'attachment') {
      if (typeof value === 'string') {
        base[field.key] = value
      }
    } else if (field.type === 'enum') {
      if (typeof value === 'string' && (field.optionsFrom?.sourceId !== undefined
          || (field.options ?? []).some((option) => option.value === value))) {
        base[field.key] = value
      }
    } else if (field.type === 'number') {
      if (typeof value === 'string' && isDecimalText(value)) {
        base[field.key] = value
      }
    } else if (field.type === 'boolean') {
      if (typeof value === 'boolean') {
        base[field.key] = value
      }
    } else if (field.type === 'multi_select') {
      if (Array.isArray(value)) {
        if (field.optionsFrom?.sourceId !== undefined) {
          base[field.key] = value.filter((item): item is string => typeof item === 'string')
        } else {
          const allowed = new Set((field.options ?? []).map((option) => option.value))
          base[field.key] = value.filter((item): item is string => typeof item === 'string' && allowed.has(item))
        }
      }
    }
  }
  return base
}

const model = ref<Record<string, FormModelValue>>(initialModel())
const rootRef = ref<HTMLElement | null>(null)
const localIssues = ref<FormValueIssue[]>([])
const touched = reactive(new Set<string>())
const attachments = ref<Record<string, AttachmentMeta>>({})
const uploading = reactive<Record<string, boolean>>({})
const uploadErrors = reactive<Record<string, string>>({})
const attachmentOperationSeq = new Map<string, number>()
const attachmentControllers = new Map<string, AbortController>()
let attachmentsDisposed = false
const attachmentRejections = reactive<Record<string, AttachmentRejection>>({})
const externalOptions = ref<Record<string, readonly FormFieldOption[]>>({})
const sourceRequestSeq = new Map<string, number>()

function resizeLongTextarea(textarea: HTMLTextAreaElement): void {
  textarea.style.height = 'auto'
  textarea.style.height = `${textarea.scrollHeight}px`
}

function resizeLongTextareas(): void {
  rootRef.value?.querySelectorAll<HTMLTextAreaElement>('textarea[data-long-text]').forEach(resizeLongTextarea)
}

function onLongTextInput(key: string, event: Event): void {
  const textarea = event.target as HTMLTextAreaElement
  setValue(key, textarea.value)
  resizeLongTextarea(textarea)
}

function rehydrateReadonlyModel(): void {
  if (props.readonly !== true) {
    return
  }
  model.value = initialModel()
  localIssues.value = []
  void nextTick(resizeLongTextareas)
}

watch(
    () => [props.readonly, props.initialValues] as const,
    rehydrateReadonlyModel,
    {deep: true, immediate: true}
)

watch(
    () => model.value,
    (values) => {
      for (const field of props.schema.fields) {
        if (field.type !== 'attachment') {
          continue
        }
        const value = values[field.key]
        if (typeof value === 'string' && value !== '' && !attachments.value[field.key]) {
          attachments.value[field.key] = {fileId: value, fileName: t('ai.gf.attachment.unknownName'), size: 0}
        }
      }
      void nextTick(resizeLongTextareas)
    },
    {immediate: true}
)

const disabled = computed(() => props.readonly === true || props.submitting || props.disabled === true)
const visibleFields = computed(() => props.schema.fields.filter((field) => isFieldVisible(field, model.value)))

function isSectionStart(field: FormFieldSpec): boolean {
  if (!field.sectionTitle) {
    return false
  }
  const index = visibleFields.value.findIndex((candidate) => candidate.key === field.key)
  return index === 0 || visibleFields.value[index - 1]?.sectionKey !== field.sectionKey
}

/**
 * 级联清值的一次性提示（AR-07）：本次父值变化清掉了哪些字段（null = 没清）。
 * 一次改动最多一句说明，不逐字段弹条 —— 清值是**一个动作的后果**，不是 N 个独立事件。
 */
const cascadeNotice = ref<string | null>(null)

/** 控件 DOM id：交互卡保持历史形态；只读回放卡按卡作用域分段（同页多卡不撞车）。 */
function controlIdOfKey(key: string): string {
  return interactive ? `gf-field-${key}` : `gf-field-${scope}-${key}`
}

function controlId(field: FormFieldSpec): string {
  return controlIdOfKey(field.key)
}

/** 轮次唯一的 testid（L-92）：同页多卡时定位只看它，不依赖 DOM id 的唯一性。 */
function controlTestId(field: FormFieldSpec): string {
  return `gf-field-${scope}-${field.key}`
}

function hintId(field: FormFieldSpec): string {
  return `${controlId(field)}-hint`
}

function errorId(field: FormFieldSpec): string {
  return `${controlId(field)}-error`
}

/** 说明文本（sr-only）：给出必填/格式/边界的提示，读屏可读。 */
function hintOf(field: FormFieldSpec): string {
  const parts: string[] = []
  if (isFieldRequired(field, model.value)) {
    parts.push(t('ai.gf.hint.required'))
  }
  if (field.format) {
    parts.push(t('ai.gf.hint.format', {format: textFormatText(field.format)}))
  }
  if (field.type === 'attachment') {
    parts.push(t('ai.gf.attachment.hint'))
  }
  return parts.join(t('ai.gf.hintSeparator'))
}

function optionStatusId(field: FormFieldSpec): string {
  return `${controlId(field)}-options-status`
}

function describedBy(field: FormFieldSpec): string {
  const ids = [hintId(field)]
  if (optionStatusOf(field) !== null) {
    ids.push(optionStatusId(field))
  }
  if (fieldIssues(field).length > 0) {
    ids.push(errorId(field))
  }
  return ids.join(' ')
}

function isRequired(field: FormFieldSpec): boolean {
  return isFieldRequired(field, model.value)
}

/** 字段禁用：只读态 / 提交中 / 联动 disabledWhen。 */
function isDisabled(field: FormFieldSpec): boolean {
  return disabled.value || isFieldDisabled(field, model.value)
}

const SENSITIVE_FIELD_KEY_RE = /pass(word)?|secret|token|api_?key|id_?card/i

function isSensitiveField(field: FormFieldSpec): boolean {
  return field.format === 'idcard' || SENSITIVE_FIELD_KEY_RE.test(field.key)
}

function inputTypeOf(field: FormFieldSpec): string {
  if (field.type !== 'text') {
    return 'text'
  }
  switch (field.format) {
    case 'email':
      return 'email'
    case 'tel':
      return 'tel'
    case 'url':
      return 'url'
    default:
      return 'text'
  }
}

function numberBound(value: number | string | undefined): number | string | undefined {
  return typeof value === 'number' ? value : undefined
}

function dateBound(value: number | string | undefined): string | undefined {
  return typeof value === 'string' ? value : undefined
}

function textValue(key: string): string {
  const field = props.schema.fields.find((candidate) => candidate.key === key)
  if (props.readonly === true && field && isSensitiveField(field)) {
    return MASKED_VALUE
  }
  const value = model.value[key]
  return typeof value === 'string' ? value : ''
}

function numberValue(key: string): string {
  const field = props.schema.fields.find((candidate) => candidate.key === key)
  if (props.readonly === true && field && isSensitiveField(field)) {
    return MASKED_VALUE
  }
  const value = model.value[key]
  return typeof value === 'string' ? value : ''
}

/**
 * 改值：写模型 → 套用 defaultFrom（父值变化时给未被碰过的子字段补默认）→ 抛 draft。
 */
function setValue(key: string, value: FormModelValue): void {
  // 级联裁剪（I2）：父值一变，依赖它的子值里"按新选项已经不合法"的先清掉 —— 否则多选级联的
  // 复选框整组消失后模型仍带旧值，用户连取消勾选都做不到（提交必被判不在选项内）。
  const before = model.value
  const changed = pruneCascadeValues(props.schema, {...before, [key]: value}, key)
  model.value = changed as Record<string, FormModelValue>
  // AR-07：清值必须**告知**（否则用户以为值还在）—— 一次改动聚成一句，覆盖本次被清掉的每个字段
  const cleared = clearedCascadeFields(props.schema, before, changed)
  cascadeNotice.value = cleared.length > 0
      ? t('ai.gf.cascadeCleared', {fields: cleared.map((field) => field.label).join(t('ai.gf.hintSeparator'))})
      : null
  touched.add(key)
  const withDefaults = applyDefaultFrom(props.schema, changed, key, {touched})
  model.value = withDefaults as Record<string, FormModelValue>
  delete uploadErrors[key]
  delete attachmentRejections[key]
  // 数据源级联：父值变了就重取（静态 map 分支由 resolveFieldOptions 同步解析）
  for (const field of props.schema.fields) {
    if (field.optionsFrom?.sourceId && field.optionsFrom.dependsOn === key) {
      void refreshSourceOptions(field)
    }
  }
  emit('draft', {...model.value})
}

/** number：原生 input[type=number] 的字符串值按"空 = undefined"折算；不做 Number 转换。 */
function onNumberInput(key: string, event: Event): void {
  const raw = (event.target as HTMLInputElement).value
  setValue(key, raw === '' ? undefined : raw)
}

type OptionStatus = 'loading' | 'failed' | 'empty'

const sourceLoading = reactive<Record<string, boolean>>({})
const sourceFailed = reactive<Record<string, boolean>>({})

function isSourceLoading(field: FormFieldSpec): boolean {
  return sourceLoading[field.key] === true
}

function hasSourceFailed(field: FormFieldSpec): boolean {
  return sourceFailed[field.key] === true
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
  return optionsOf(field).length === 0 ? 'empty' : null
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

/** 选择用途下的 `defCodes/multi_select` 字段（不新增卡，只替换该字段控件）。 */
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

/** 选择字段的展示标签固定走业务 i18n，绝不回显模型给的 codes/defCodes 原始键名。 */
const selectionLabel = computed(() => t('ai.gf.definitionSelection.label'))

function fieldLabel(field: FormFieldSpec): string {
  return isSelectionField(field) ? selectionLabel.value : field.label
}

/** 本地复核用同一套业务标签，避免校验错误里出现原始键名。 */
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

/** 已决只读卡：只用提交时冻结的快照，不实时反查定义。 */
const readonlySnapshotRows = computed<ConfigDefinition[]>(() => {
  if (props.readonly !== true || !isSelectionForm.value) {
    return []
  }
  const raw = props.initialValues?.[DEFINITION_DISPLAY_SNAPSHOT_KEY]
  if (!Array.isArray(raw)) {
    return []
  }
  const rows: ConfigDefinition[] = []
  for (const entry of raw) {
    if (entry === null || typeof entry !== 'object') {
      continue
    }
    const item = entry as Record<string, unknown>
    if (typeof item.code !== 'string' || item.code === '') {
      continue
    }
    rows.push({
      code: item.code,
      name: typeof item.name === 'string' ? item.name : '',
      level: (typeof item.level === 'string' && item.level !== '' ? item.level : 'GLOBAL') as ConfigLevel,
      description: typeof item.description === 'string' ? item.description : '',
      sortOrder: rows.length,
      fields: []
    })
  }
  return rows
})

const useSnapshotTable = computed(() => props.readonly === true && isSelectionForm.value
    && readonlySnapshotRows.value.length > 0)

function isInteractiveSelection(field: FormFieldSpec): boolean {
  return isSelectionField(field) && (props.readonly !== true || useSnapshotTable.value)
}

function selectionRowsFor(): readonly ConfigDefinition[] {
  return props.readonly === true ? readonlySnapshotRows.value : selectionRows.value
}

/**
 * 加载与人工导出同源的定义，并校验加载集合覆盖表单 options 与当前选中项。
 * 失败/不覆盖时保留错误提示并禁用提交，不回退胶囊列表。
 */
async function loadSelectionDefinitions(): Promise<void> {
  const field = selectionField.value
  if (field === null || props.readonly === true) {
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
    const covered = options.length > 0
        && rows.length === options.length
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

/** 定义未加载/加载失败/不覆盖表单选项时禁用提交（选择卡不能带残缺集合提交）。 */
const selectionSubmitBlocked = computed(() => isSelectionForm.value && props.readonly !== true
    && (!selectionLoaded.value || selectionLoading.value || selectionError.value))

/**
 * 按表格行序冻结**全部展示行**（含未选行）及当次选择状态；`defCodes` 仍是实际选中值。
 * 选中项缺行/缺定义时返回 null（fail-closed）。
 */
function freezeSelectionSnapshot(values: Record<string, unknown>): Array<Record<string, unknown>> | null {
  const field = selectionField.value
  if (field === null) {
    return null
  }
  const raw = values[field.key]
  const codes = Array.isArray(raw) ? raw.filter((item): item is string => typeof item === 'string') : []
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
  return Array.isArray(value) ? value.filter((item): item is string => typeof item === 'string') : []
}

function isMultiChecked(field: FormFieldSpec, value: string): boolean {
  if (props.readonly === true && isSensitiveField(field)) {
    return false
  }
  const current = model.value[field.key]
  return Array.isArray(current) && current.includes(value)
}

function multiSelectedCount(field: FormFieldSpec): number {
  const current = model.value[field.key]
  if (!Array.isArray(current)) {
    return 0
  }
  const selected = new Set(current)
  return optionsOf(field).filter((option) => selected.has(option.value)).length
}

function isMultiAllSelected(field: FormFieldSpec): boolean {
  const options = optionsOf(field)
  return options.length > 0 && multiSelectedCount(field) === options.length
}

function isMultiPartiallySelected(field: FormFieldSpec): boolean {
  const selected = multiSelectedCount(field)
  return selected > 0 && selected < optionsOf(field).length
}

function showMultiTools(field: FormFieldSpec): boolean {
  const optionCount = optionsOf(field).length
  return optionCount > 6
      && (field.maxItems === undefined || field.maxItems >= optionCount)
      && optionStatusOf(field) === null
      && props.readonly !== true
      && !isDisabled(field)
}

function onMultiSelectAll(field: FormFieldSpec): void {
  if (!showMultiTools(field)) {
    return
  }
  const values = isMultiAllSelected(field) ? [] : optionsOf(field).map((option) => option.value)
  setValue(field.key, values)
}

function onMultiToggle(key: string, value: string, checked: boolean): void {
  const current = model.value[key]
  const list = Array.isArray(current) ? current : []
  setValue(key, checked ? [...list, value] : list.filter((item) => item !== value))
}

/** 选项级联：静态 options → optionsFrom.map 父值分支 → 数据源解析结果（sourceId 分支）。 */
function optionsOf(field: FormFieldSpec): readonly FormFieldOption[] {
  const resolved = resolveFieldOptions(field, model.value, externalOptions.value)
  if (props.readonly !== true || resolved.length > 0 || field.optionsFrom?.sourceId === undefined) {
    return resolved
  }
  // 只读卡不重取动态选项：按提交快照里的真实值兜底展示，选项源后续变化/不可用都不影响已决内容。
  const value = model.value[field.key]
  const values = Array.isArray(value)
      ? value.filter((item): item is string => typeof item === 'string' && item !== '')
      : typeof value === 'string' && value !== '' ? [value] : []
  return values.map((item) => ({value: item}))
}

/**
 * 数据源级联（optionsFrom.sourceId）：父值变化时向后端注册的数据源取选项。
 * `<b>sourceId 是闭集</b>`：这里的 id 已在 schema 闸门校验过，前端不做任何自由请求。
 */
async function refreshSourceOptions(field: FormFieldSpec): Promise<void> {
  const from = field.optionsFrom
  if (!from?.sourceId) {
    return
  }
  // 序号先行推进（含空父值分支）：清空父值同样让在途请求失效，慢响应不得回填
  const seq = (sourceRequestSeq.get(field.key) ?? 0) + 1
  sourceRequestSeq.set(field.key, seq)
  const requiresParent = from.dependsOn !== ''
  const parent = requiresParent ? model.value[from.dependsOn] : ''
  const isCurrent = (): boolean => sourceRequestSeq.get(field.key) === seq
      && (!requiresParent || model.value[from.dependsOn] === parent)
  if (requiresParent && (typeof parent !== 'string' || parent === '')) {
    externalOptions.value = {...externalOptions.value, [field.key]: EMPTY_FORM_FIELD_OPTIONS}
    sourceLoading[field.key] = false
    sourceFailed[field.key] = false
    return
  }
  sourceLoading[field.key] = true
  sourceFailed[field.key] = false
  const failureKey = `${field.key}:${parent}`
  try {
    const resolved = props.optionLoader
        ? {options: await props.optionLoader(from.sourceId)}
        : await formOptionSource(from.sourceId, parent as string)
    if (!isCurrent()) {
      return
    }
    externalOptions.value = {...externalOptions.value, [field.key]: resolved.options}
    sourceLoading[field.key] = false
  } catch (error) {
    if (!isCurrent()) {
      return
    }
    logCaughtError(error, `form-source:${failureKey}`)
    externalOptions.value = {...externalOptions.value, [field.key]: EMPTY_FORM_FIELD_OPTIONS}
    sourceLoading[field.key] = false
    sourceFailed[field.key] = true
  }
}

onMounted(() => {
  // 只读回放卡不反查动态选项：复用提交快照，避免选项源变化/不可用导致已决内容漂移或缺失。
  if (props.readonly !== true) {
    for (const field of props.schema.fields) {
      if (field.optionsFrom?.sourceId) {
        void refreshSourceOptions(field)
      }
    }
  }
  if (isSelectionForm.value && props.readonly !== true) {
    void loadSelectionDefinitions()
  }
  void nextTick(resizeLongTextareas)
})

/**
 * 卸载出口（F-1 草稿）：卡被拆掉之前把合并窗口里的**最终值**写实。
 *
 * <p>提交 / 取消由 store 收口（提交先 flush、成功/取消再清待写值）；这里兜的是
 * "面板关闭 / 路由切换 / 宿主重渲染"这类卸载 —— 不做这一步，用户最后 250ms 内的输入
 * 会随组件一起消失。只读回放卡没有挂起归属（无待写值），无副作用。
 */
onBeforeUnmount(() => {
  attachmentsDisposed = true
  invalidateAllAttachments()
  if (draftToolCallId) {
    flushFormDraft(draftToolCallId)
  }
})

// ── 附件（G-E） ────────────────────────────────────────────────────────────

function attachmentOf(field: FormFieldSpec): AttachmentMeta | null {
  return attachments.value[field.key] ?? null
}

/** 本地拒绝判定：大小先于类型（用户最可能踩的是大小），返回 null = 放行。 */
function rejectAttachment(file: File): AttachmentRejection | null {
  if (file.size > ATTACHMENT_MAX_BYTES) {
    return 'ATTACHMENT_TOO_LARGE'
  }
  const dot = file.name.lastIndexOf('.')
  const ext = dot < 0 ? '' : file.name.slice(dot + 1).toLowerCase()
  return (ATTACHMENT_EXTENSIONS as readonly string[]).includes(ext) ? null : 'ATTACHMENT_TYPE_UNSUPPORTED'
}

function nextAttachmentOperation(key: string): number {
  const seq = (attachmentOperationSeq.get(key) ?? 0) + 1
  attachmentOperationSeq.set(key, seq)
  return seq
}

function invalidateAttachment(key: string): number {
  const seq = nextAttachmentOperation(key)
  attachmentControllers.get(key)?.abort()
  attachmentControllers.delete(key)
  uploading[key] = false
  return seq
}

function invalidateAllAttachments(): void {
  const keys = new Set([...attachmentOperationSeq.keys(), ...attachmentControllers.keys()])
  for (const key of keys) {
    invalidateAttachment(key)
  }
}

watch(
    () => props.uploadContext?.signal,
    (current, previous) => {
      if (current !== previous) {
        invalidateAllAttachments()
      }
    }
)

async function uploadAttachment(
    field: FormFieldSpec,
    file: File,
    uploadContext: NonNullable<typeof props.uploadContext>,
    isCurrent: () => boolean,
    controller: AbortController
): Promise<void> {
  if (!isCurrent() || uploadContext.signal?.aborted || props.businessWriteBlocked === true) {
    return
  }
  const uploaded = await uploadFormAttachment(file, {
    runId: uploadContext.runId,
    toolCallId: uploadContext.toolCallId,
    signal: controller.signal
  })
  if (!isCurrent()) {
    return
  }
  attachments.value = {...attachments.value, [field.key]: uploaded}
  setValue(field.key, uploaded.fileId)
  localIssues.value = localIssues.value.filter((issue) => issue.key !== field.key)
}

async function onAttachmentChange(field: FormFieldSpec, event: Event): Promise<void> {
  if (props.businessWriteBlocked === true) {
    return
  }
  const seq = invalidateAttachment(field.key)
  const input = event.target as HTMLInputElement
  const file = head(input.files)
  const uploadContext = props.uploadContext
  if (!file || !uploadContext || attachmentsDisposed) {
    return
  }
  delete attachmentRejections[field.key]
  delete uploadErrors[field.key]
  const rejection = rejectAttachment(file)
  if (rejection !== null) {
    attachmentRejections[field.key] = rejection
    input.value = ''
    return
  }
  if (uploadContext.signal?.aborted) {
    return
  }
  const controller = new AbortController()
  attachmentControllers.set(field.key, controller)
  const externalSignal = uploadContext.signal
  const isCurrent = (): boolean => !attachmentsDisposed
      && attachmentOperationSeq.get(field.key) === seq
      && attachmentControllers.get(field.key) === controller
  const onExternalAbort = (): void => {
    if (isCurrent()) {
      invalidateAttachment(field.key)
    }
  }
  externalSignal?.addEventListener('abort', onExternalAbort, {once: true})
  uploading[field.key] = true
  try {
    await uploadAttachment(field, file, uploadContext, isCurrent, controller)
  } catch (error) {
    logCaughtError(error, 'components/AiPanel/FormRenderer.vue:647')
    if (isCurrent()) {
      uploadErrors[field.key] = t('ai.gf.attachment.failed')
    }
  } finally {
    externalSignal?.removeEventListener('abort', onExternalAbort)
    if (isCurrent()) {
      attachmentControllers.delete(field.key)
      uploading[field.key] = false
      input.value = ''
    }
  }
}

function removeAttachment(key: string): void {
  invalidateAttachment(key)
  if (attachmentsDisposed) {
    return
  }
  const next = {...attachments.value}
  delete next[key]
  attachments.value = next
  setValue(key, '')
  delete uploadErrors[key]
  delete attachmentRejections[key]
}

function formatBytes(size: number | string | undefined): string {
  const bytes = typeof size === 'string' ? Number(size) : size
  if (!bytes || bytes <= 0) {
    return ''
  }
  if (bytes < 1024) {
    return `${bytes} B`
  }
  if (bytes < 1024 * 1024) {
    return `${(bytes / 1024).toFixed(1)} KB`
  }
  return `${(bytes / (1024 * 1024)).toFixed(1)} MB`
}

// ── 错误（G-A / G-G） ──────────────────────────────────────────────────────

/** 合并本地复核 + 后端结构化错误；同一字段多个问题按出现顺序保留。 */
function fieldIssues(field: FormFieldSpec): FormValueIssue[] {
  const issues: FormValueIssue[] = localIssues.value.filter((issue) => issue.key === field.key)
  for (const issue of props.fieldErrors ?? []) {
    if (issue.key === field.key) {
      issues.push(issue)
    }
  }
  if (attachmentRejections[field.key]) {
    const code = attachmentRejections[field.key]
    issues.push({key: field.key, code, message: t(`ai.gf.errors.${code}`, {label: field.label})})
  }
  if (uploadErrors[field.key]) {
    issues.push({key: field.key, code: 'ATTACHMENT_UPLOAD_FAILED', message: uploadErrors[field.key]})
  }
  return issues
}

/** 已识别错误码使用安全命名参数；未识别错误码使用完整通用文案，不回显原始 message。 */
function issueText(field: FormFieldSpec, issue: FormValueIssue): string {
  const key = `ai.gf.errors.${issue.code}`
  if (te(key)) {
    return t(key, {
      label: field.label,
      limit: field.maxLength ?? (field.variant === 'longText' ? MAX_LONGTEXT_VALUE_CHARS : MAX_TEXT_VALUE_CHARS),
      min: field.minLength ?? field.minItems ?? field.min,
      max: field.maxItems ?? field.max,
      format: textFormatText(field.format)
    })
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
  return parts.join(t('ai.gf.hintSeparator'))
})

/**
 * 可重试判定（G-A）：后端的 `code` 决定 —— 出现不可重试码时只保留"取消"，
 * 避免用户对着同一张注定失败的表反复点提交。
 */
const canRetry = computed(() => (props.fieldErrors ?? []).every((issue) => isRetryableIssue(issue.code)))

/** 卡级问题只触发完整通用文案，不展示后端或本地原始说明。 */
const cardError = computed(() => {
  const hasCardIssue = localIssues.value.some((issue) => !props.schema.fields.some((field) => issue.key === field.key))
      || (props.fieldErrors ?? []).some((issue) => !props.schema.fields.some((field) => issue.key === field.key))
      || Boolean(props.error)
  return hasCardIssue ? t('ai.gf.cardError') : ''
})

function fieldClass(field: FormFieldSpec): string {
  // 已决只读按**只读配色**：字段仍可读、不落"禁用灰"，但原生不可编辑
  const disabledTone = props.readonly === true ? FI_READONLY : FI_DISABLED
  return `${FI_BASE} ${disabledTone} ${fieldIssues(field).length > 0 ? FI_BAD : FI_IDLE}`
}

/**
 * 提交失败聚焦首个错误字段（a11y 硬要求：错误不能只靠视觉颜色）。
 * 只在本卡子树里找 —— 同页多卡时 `document.getElementById` 会取到**别卡**的同名控件（L-92）。
 */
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
  if (disabled.value || props.businessWriteBlocked === true) {
    return
  }
  emit('cancel')
}

function onSubmit(): void {
  if (disabled.value || props.businessWriteBlocked === true || selectionSubmitBlocked.value) {
    return
  }
  const issues = checkFormIssues(validationSchema.value, model.value)
  localIssues.value = issues
  if (issues.length > 0) {
    void focusFirstIssue(issues)
    return
  }
  // 提交出口（F-1）：先把合并窗口里的最终值写实（请求被拒/失败回到可填态时草稿仍是最新的；
  // 成功路径由 store 的 clearFormDraft 连待写值一起清掉，不会留下"已提交的草稿"）。
  if (draftToolCallId) {
    flushFormDraft(draftToolCallId)
  }
  const values = visibleValues(props.schema, {...model.value})
  if (isSelectionForm.value && props.readonly !== true) {
    // 展示元数据只进最终提交结果，不改变 defCodes 的形状与业务校验。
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
