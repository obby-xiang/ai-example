<template>
  <component
      :is="inline ? 'div' : 'dialog'"
      ref="dialogRef"
      v-bind="inline
      ? { 'data-testid': 'export-filter-inline' }
      : {
        class: 'w-[min(680px,calc(100vw-32px))] max-h-[calc(100vh-32px)] overflow-visible rounded-[10px] border border-solid border-[#e3e6ea] p-[16px]',
        'aria-labelledby': 'export-filter-launch-title',
        closedby: 'closerequest'
      }"
      @cancel.prevent="cancel"
  >
    <h1 v-if="!inline" id="export-filter-launch-title" class="pb-[12px] text-[16px] font-semibold text-[#1f2328]">
      {{ t('exportFilter.launchTitle') }}
    </h1>
    <div v-if="!inline" ref="popperContainer" data-testid="export-filter-popper"></div>
    <ExportFilterForm
        v-if="inline"
        :key="`${activeRevision}:${schemaGeneration}`"
        v-model="draft"
        :schema="activeSchema"
        :submitting="launching"
        :error="visibleLaunchError || null"
        :readonly="readonly"
        :business-write-blocked="businessWriteBlocked"
        :read-only-reason="readOnlyReason"
        :read-only-reason-tone="readOnlyReasonTone"
        :action-hint="actionHintText"
        @submit="submitInline"
        @cancel="cancel"
    />
    <form v-else class="flex flex-col" @submit.prevent="submit">
      <div class="max-h-[calc(100vh-200px)] overflow-y-auto" data-testid="export-filter-scroll">
        <ExportFilterFields
            ref="fieldsRef"
            v-model="draft"
            :schema="activeSchema"
            :append-to="popperContainer ?? 'body'"
        />
      </div>
      <p
          v-if="!isEmpty(visibleLaunchError)"
          class="pt-[10px] text-[12.5px] text-[#c0392b]"
          role="alert"
          data-testid="export-filter-launch-error"
      >{{ visibleLaunchError }}</p>
      <p
          v-if="!isEmpty(actionHintText)"
          class="pt-[10px] text-[12px] leading-[1.55] text-[#57606a]"
          data-testid="export-filter-action-hint"
      >{{ actionHintText }}</p>
      <div class="flex justify-end gap-[8px] pt-[14px]">
        <button
            type="button"
            class="min-h-[36px] rounded-[8px] border border-solid border-[#8b949e] bg-white px-[13px] text-[13px] text-[#57606a]"
            data-testid="export-filter-cancel"
            @click="cancel"
        >{{ t('exportFilter.cancel') }}
        </button>
        <button
            type="submit"
            class="min-h-[36px] rounded-[8px] bg-[#2563eb] px-[13px] text-[13px] font-semibold text-white disabled:bg-[#8b949e]"
            :disabled="launching || activeRevision === null || businessWriteBlocked"
            data-testid="export-filter-submit"
        >{{ launching ? t('exportFilter.launching') : t('exportFilter.launch') }}
        </button>
      </div>
    </form>
    <p
        v-if="props.readonly && finalFactText"
        class="mt-[8px] whitespace-pre-wrap break-words rounded-[8px] border border-solid border-[#eef0f3] bg-[#f6f7f9] px-[10px] py-[7px] text-[12.1px] leading-[1.6] text-[#606266] [overflow-wrap:anywhere]"
        data-testid="export-filter-final-fact"
    >{{ finalFactText }}</p>
  </component>
</template>

<script setup lang="ts">
import {computed, nextTick, onMounted, ref, watch} from 'vue'
import {cloneDeep, isEmpty, isArray, isEqual, trim, uniq} from 'lodash'
import {useI18n} from 'vue-i18n'
import ExportFilterFields from './ExportFilterFields.vue'
import ExportFilterForm from './ExportFilterForm.vue'
import {exportFilterApi} from '@/api/export-filter'
import type {ExportFilterItemInput, ExportFilterSchema, ExportJobInput} from '@/types/export-filter'
import type {Job} from '@/types/job'
import {userFacingErrorText} from '@/utils/ui-error'

const props = withDefaults(defineProps<{
  open: boolean
  taskId: string
  schema?: ExportFilterSchema[]
  currentValues?: ExportFilterItemInput[]
  /** 未取得权威值 = null：保持未初始化并禁止提交，不以 0 占位。 */
  revision?: string | null
  fingerprint?: string
  /**
   * 刷新前未提交的本地草稿。仅当服务端返回的 revision + fingerprint 与草稿信封一致时才采用；
   * 不一致 = 服务端筛选方案已变化，草稿作废（emit `draftRejected` 让父级清存储）。
   */
  restoreDraft?: { values: ExportFilterItemInput[]; revision: string; fingerprint: string } | null
  inline?: boolean
  serverError?: string | null
  launchHandler?: (input: ExportJobInput) => Promise<unknown>
  readonly?: boolean
  businessWriteBlocked?: boolean
  readOnlyReason?: string | null
  readOnlyReasonTone?: 'neutral' | 'error'
  /** 已受理成功启动的最终事实回执（仅只读且无后续 AI 正文时由宿主传入）。 */
  finalFactMessage?: string | null
}>(), {
  schema: undefined,
  currentValues: () => [],
  revision: null,
  fingerprint: '',
  restoreDraft: null,
  inline: false,
  serverError: null,
  launchHandler: undefined,
  readonly: false,
  businessWriteBlocked: false,
  readOnlyReason: null,
  readOnlyReasonTone: 'error',
  finalFactMessage: null
})

const emit = defineEmits<{
  'update:open': [value: boolean]
  'update:modelValue': [value: ExportFilterItemInput[]]
  /** 用户编辑后的非空草稿（与服务端基线不同）；父级据此落浏览器镜像。 */
  draftChanged: [draft: { values: ExportFilterItemInput[]; revision: string; fingerprint: string }]
  /** 草稿已回到服务端基线（用户撤销干净）；父级据此清镜像。 */
  draftCleared: []
  /** 提供了 restoreDraft，但服务端 revision/fingerprint 已变化；父级据此清镜像。 */
  draftRejected: []
  launched: [job: Job]
  confirmed: []
  cancel: [input?: ExportJobInput]
}>()

const {t} = useI18n()
const dialogRef = ref<HTMLDialogElement | null>(null)
const popperContainer = ref<HTMLElement | null>(null)
const fieldsRef = ref<InstanceType<typeof ExportFilterFields> | null>(null)
function cloneItems(items: readonly ExportFilterItemInput[]): ExportFilterItemInput[] {
  return cloneDeep(items as ExportFilterItemInput[])
}

const draft = ref<ExportFilterItemInput[]>(cloneItems(props.currentValues))
/** 服务端返回（或父级提供）的权威值：草稿与它相等即视为“没有未提交编辑”。 */
const baselineValues = ref<ExportFilterItemInput[]>(cloneItems(props.currentValues))
const activeSchema = ref<ExportFilterSchema[]>(props.schema ?? [])
const schemaGeneration = ref(0)
const activeRevision = ref<string | null>(props.revision ?? null)
const activeFingerprint = ref(props.fingerprint)
const launching = ref(false)
const launchError = ref('')
const visibleLaunchError = computed(() => launchError.value || props.serverError || '')
const actionHintText = computed(() => props.readonly ? '' : t('exportFilter.actionHint'))
const finalFactText = computed(() => trim(props.finalFactMessage ?? ''))
let launchOwner: object | null = null
let schemaLoaded = props.schema !== undefined
let schemaRequestSeq = 0

onMounted(() => {
  void initializeSchema()
  void syncOpenState()
})
watch(() => props.open, (open) => {
  if (open) {
    void initializeSchema()
  }
  void syncOpenState()
})
watch(() => props.taskId, () => {
  schemaLoaded = props.schema !== undefined
  activeSchema.value = props.schema ?? []
  baselineValues.value = cloneItems(props.currentValues)
  draft.value = cloneItems(props.currentValues)
  activeRevision.value = props.revision ?? null
  activeFingerprint.value = props.fingerprint
  launchError.value = ''
  void initializeSchema()
})
watch(
    () => [props.schema, props.currentValues, props.revision, props.fingerprint] as const,
    ([schema, currentValues, revision, fingerprint], [, , previousRevision]) => {
      if (launchOwner !== null) {
        return
      }
      if (revision === previousRevision) {
        // 只读实例（已决/提交在途）：同一 revision 下 currentValues 变化也要重新水合，
        // 让 submittedValues/权威值在提交回包前后都能落到卡体；可编辑实例保持本地草稿。
        if (typeof props.readonly === 'boolean' && props.readonly && !isEqual(currentValues, draft.value)) {
          baselineValues.value = cloneItems(currentValues)
          draft.value = cloneItems(currentValues)
          activeFingerprint.value = fingerprint
        }
        const nextSchema = schema ?? []
        if (!isEqual(nextSchema, activeSchema.value)) {
          activeSchema.value = nextSchema
          schemaGeneration.value += 1
        }
        return
      }
      schemaLoaded = schema !== undefined
      activeSchema.value = schema ?? []
      baselineValues.value = cloneItems(currentValues)
      draft.value = cloneItems(currentValues)
      activeRevision.value = revision ?? null
      activeFingerprint.value = fingerprint
      launchError.value = ''
    }
)
watch(draft, (value) => {
  emit('update:modelValue', value)
  const revision = activeRevision.value
  if (revision === null) {
    return
  }
  if (isEqual(value, baselineValues.value)) {
    emit('draftCleared')
    return
  }
  emit('draftChanged', {
    values: cloneDeep(value),
    revision,
    fingerprint: activeFingerprint.value
  })
}, {deep: true})

async function initializeSchema(): Promise<void> {
  if (schemaLoaded || props.schema !== undefined || props.inline) {
    return
  }
  const taskId = props.taskId
  schemaRequestSeq += 1
  const requestSeq = schemaRequestSeq
  try {
    const response = await exportFilterApi.schema(taskId)
    if (requestSeq !== schemaRequestSeq || taskId !== props.taskId) {
      return
    }
    activeSchema.value = response.schema
    baselineValues.value = cloneItems(response.currentValues)
    const revision = response.revision ?? null
    const restore = props.restoreDraft
    if (restore !== null && revision === restore.revision && response.fingerprint === restore.fingerprint) {
      draft.value = cloneItems(restore.values)
    } else {
      draft.value = cloneItems(response.currentValues)
      if (restore !== null) {
        // 服务端筛选方案已变化：草稿不再适用，回落到权威值并让父级清镜像。
        emit('draftRejected')
      }
    }
    activeRevision.value = revision
    activeFingerprint.value = response.fingerprint
    schemaLoaded = true
    launchError.value = ''
  } catch (error) {
    if (requestSeq === schemaRequestSeq && taskId === props.taskId) {
      launchError.value = userFacingErrorText(error, t('exportFilter.schemaLoadFailed'))
    }
  }
}

async function syncOpenState(): Promise<void> {
  await nextTick()
  if (props.inline) {
    return
  }
  if (props.open && !dialogRef.value?.open) {
    dialogRef.value?.showModal()
  }
}

function cancel(): void {
  if (props.readonly || launchOwner !== null) {
    return
  }
  if (!props.inline) {
    dialogRef.value?.close()
    emit('update:open', false)
  }
  if (props.inline) {
    emit('cancel', currentInput() ?? undefined)
    return
  }
  emit('cancel')
}

function taxUnitDefCodes(): Set<string> {
  return new Set(activeSchema.value
      .filter((entry) => entry.level === 'TAX_UNIT')
      .map((entry) => entry.defCode))
}

function sharedTaxUnitValue(taxUnitCodes: Set<string>): string[] {
  for (const item of draft.value) {
    if (!taxUnitCodes.has(item.defCode)) {
      continue
    }
    const value = item.conditions.taxCalcCommunityCode
    if (isArray(value) && !isEmpty(value)) {
      return uniq(value)
    }
  }
  return []
}

function submittedItems(): ExportFilterItemInput[] {
  const taxUnitCodes = taxUnitDefCodes()
  const shared = sharedTaxUnitValue(taxUnitCodes)
  return draft.value.map((item) => {
    const conditions = {...item.conditions}
    if (taxUnitCodes.has(item.defCode)) {
      if (isEmpty(shared)) {
        delete conditions.taxCalcCommunityCode
      } else {
        conditions.taxCalcCommunityCode = [...shared]
      }
    } else {
      delete conditions.taxCalcCommunityCode
    }
    return {defCode: item.defCode, conditions}
  })
}

function currentInput(): ExportJobInput | null {
  if (activeRevision.value === null) {
    return null
  }
  return {
    taskId: props.taskId,
    items: submittedItems(),
    revision: activeRevision.value,
    fingerprint: activeFingerprint.value
  }
}

function submitInline(items: ExportFilterItemInput[]): void {
  draft.value = items
  void submit()
}

async function submit(): Promise<void> {
  if (props.readonly || props.businessWriteBlocked || launchOwner !== null) {
    return
  }
  if (!props.inline) {
    const fieldsValidation = fieldsRef.value?.validate()
    if (typeof fieldsValidation !== 'boolean' || !fieldsValidation) {
      return
    }
  }
  const input = currentInput()
  if (input === null) {
    return // 版本尚未取得权威值：保持未初始化，禁止提交
  }
  const owner = {}
  launchOwner = owner
  launching.value = true
  launchError.value = ''
  try {
    const result = props.launchHandler
        ? await props.launchHandler(input)
        : await exportFilterApi.launch(props.taskId, input)
    if (launchOwner !== owner) {
      return
    }
    if (props.inline) {
      emit('confirmed')
      return
    }
    dialogRef.value?.close()
    emit('update:open', false)
    emit('launched', result as Job)
  } catch (error) {
    launchError.value = userFacingErrorText(error, t('exportFilter.launchFailed'))
  } finally {
    if (launchOwner === owner) {
      launchOwner = null
      launching.value = false
    }
  }
}
</script>

<style>
dialog:modal,
dialog::backdrop {
  overscroll-behavior: contain;
}
</style>
