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
          v-if="visibleLaunchError !== ''"
          class="pt-[10px] text-[12.5px] text-[#c0392b]"
          role="alert"
          data-testid="export-filter-launch-error"
      >{{ visibleLaunchError }}</p>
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
            :disabled="launching || activeRevision === null"
            data-testid="export-filter-submit"
            @click="submit"
        >{{ launching ? t('exportFilter.launching') : t('exportFilter.launch') }}
        </button>
      </div>
    </form>
  </component>
</template>

<script setup lang="ts">
import {computed, nextTick, onMounted, ref, watch} from 'vue'
import {isEqual} from 'lodash'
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
  inline?: boolean
  serverError?: string | null
  launchHandler?: (input: ExportJobInput) => Promise<unknown>
  readonly?: boolean
  businessWriteBlocked?: boolean
  readOnlyReason?: string | null
  readOnlyReasonTone?: 'neutral' | 'error'
}>(), {
  schema: undefined,
  currentValues: () => [],
  revision: null,
  fingerprint: '',
  inline: false,
  serverError: null,
  launchHandler: undefined,
  readonly: false,
  businessWriteBlocked: false,
  readOnlyReason: null,
  readOnlyReasonTone: 'error'
})

const emit = defineEmits<{
  'update:open': [value: boolean]
  'update:modelValue': [value: ExportFilterItemInput[]]
  launched: [job: Job]
  confirmed: []
  cancel: [input?: ExportJobInput]
}>()

const {t} = useI18n()
const dialogRef = ref<HTMLDialogElement | null>(null)
const popperContainer = ref<HTMLElement | null>(null)
const fieldsRef = ref<InstanceType<typeof ExportFilterFields> | null>(null)
const draft = ref<ExportFilterItemInput[]>(props.currentValues.map((item) => ({
  defCode: item.defCode,
  conditions: {...item.conditions}
})))
const activeSchema = ref<ExportFilterSchema[]>(props.schema ?? [])
const schemaGeneration = ref(0)
const activeRevision = ref<string | null>(props.revision ?? null)
const activeFingerprint = ref(props.fingerprint)
const launching = ref(false)
const launchError = ref('')
const visibleLaunchError = computed(() => launchError.value || props.serverError || '')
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
  draft.value = props.currentValues.map((item) => ({
    defCode: item.defCode,
    conditions: {...item.conditions}
  }))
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
        const nextSchema = schema ?? []
        if (!isEqual(nextSchema, activeSchema.value)) {
          activeSchema.value = nextSchema
          schemaGeneration.value += 1
        }
        return
      }
      schemaLoaded = schema !== undefined
      activeSchema.value = schema ?? []
      draft.value = currentValues.map((item) => ({
        defCode: item.defCode,
        conditions: {...item.conditions}
      }))
      activeRevision.value = revision ?? null
      activeFingerprint.value = fingerprint
      launchError.value = ''
    }
)
watch(draft, (value) => emit('update:modelValue', value), {deep: true})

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
    draft.value = response.currentValues
    activeRevision.value = response.revision ?? null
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

function currentInput(): ExportJobInput | null {
  if (activeRevision.value === null) {
    return null
  }
  return {
    taskId: props.taskId,
    items: draft.value,
    revision: activeRevision.value,
    fingerprint: activeFingerprint.value
  }
}

function submitInline(items: ExportFilterItemInput[]): void {
  draft.value = items
  void submit()
}

async function submit(): Promise<void> {
  if (props.readonly || launchOwner !== null || (!props.inline && fieldsRef.value?.validate() !== true)) {
    return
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
