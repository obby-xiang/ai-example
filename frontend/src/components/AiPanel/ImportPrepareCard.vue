<template>
  <div class="flex min-w-0 flex-col" data-testid="import-prepare-card">
    <div :data-testid="isReadonlyView ? 'import-prepare-readonly' : undefined" class="min-w-0">
      <div v-if="props.readonly" class="sr-only" data-testid="import-prepare-defs">{{ readonlyDefsLabel }}</div>
      <div
          v-if="props.readonly && readOnlyReasonText"
          class="mb-[8px] whitespace-pre-wrap break-words rounded-[8px] border border-solid px-[10px] py-[7px] text-[11.9px] leading-[1.6]"
          :class="props.readOnlyReasonTone === 'neutral'
            ? 'border-[#e3e6ea] bg-[#f6f7f9] text-[#57606a]'
            : 'border-[#f0d5d0] bg-[#fdf1ef] text-[#c0392b]'"
          data-testid="import-prepare-readonly-reason"
      >{{ readOnlyReasonText }}
      </div>
      <div
          v-if="!isReadonlyView && !isTaskActive"
          class="mb-[8px] text-[12.2px] leading-[1.6] text-[#9a6700]"
          role="status"
          data-testid="import-prepare-stale"
      >{{ t('ai.importPrepare.taskSwitched') }}
      </div>
      <div
          v-if="showNoDefs && !isReadonlyView"
          class="mb-[8px] text-[12.2px] leading-[1.6] text-[#57606a]"
          data-testid="import-prepare-no-defs"
      >{{ t('ai.importPrepare.noDefs') }}
      </div>
      <div
          v-if="!isReadonlyView && isTaskActive && filesState === 'loading'"
          class="mb-[8px] text-[12.2px] leading-[1.6] text-[#57606a]"
          data-testid="import-prepare-reconciling"
      >{{ t('ai.importPrepare.reconciling') }}
      </div>
      <form class="min-w-0" :aria-busy="submitting ? 'true' : 'false'" @submit.prevent="submit">
        <div :class="FORM_FIELDS_SCROLL">
          <div :class="FORM_FIELDS_COLUMN">
            <div :class="INLINE_OPTIONS_ROW" data-testid="import-prepare-options-row">
              <div :class="INLINE_OPTION_GROUP" data-testid="import-prepare-template-field">
                <span
                    id="import-prepare-template-label"
                    :class="INLINE_FIELD_LABEL"
                    data-testid="import-prepare-template-label"
                >{{ t('ai.importPrepare.templateLabel') }}</span>
                <button
                    type="button"
                    :class="TEMPLATE_LINK"
                    :disabled="templateDisabled"
                    :aria-busy="busy === 'templates' ? 'true' : 'false'"
                    data-testid="import-prepare-template"
                    @click="downloadTemplate"
                >
                  <span v-if="busy === 'templates'" :class="SPINNER_CANCEL" aria-hidden="true"></span>
                  {{ busy === 'templates' ? t('ai.importPrepare.downloading') : t('ai.importPrepare.template') }}
                </button>
              </div>
              <div
                  :class="INLINE_OPTION_GROUP"
                  role="radiogroup"
                  aria-labelledby="import-prepare-mode-label"
                  data-testid="import-prepare-mode-field"
              >
                <span
                    id="import-prepare-mode-label"
                    :class="INLINE_FIELD_LABEL"
                    data-testid="import-prepare-mode-label"
                >{{ t('ai.importPrepare.modeLabel') }}</span>
                <span :class="RADIO_GROUP" data-testid="import-prepare-radio-group">
                  <label :class="RADIO_LABEL">
                    <input
                        type="radio"
                        name="import-prepare-mode"
                        value="EXCEL"
                        :class="RADIO_INPUT"
                        :checked="mode === 'EXCEL'"
                        :disabled="modeLocked"
                        data-testid="import-prepare-mode-EXCEL"
                        @change="setMode('EXCEL')"
                    >
                    <span>{{ t('ai.importPrepare.modeExcel') }}</span>
                  </label>
                  <label :class="RADIO_LABEL">
                    <input
                        type="radio"
                        name="import-prepare-mode"
                        value="ZIP"
                        :class="RADIO_INPUT"
                        :checked="mode === 'ZIP'"
                        :disabled="modeLocked"
                        data-testid="import-prepare-mode-ZIP"
                        @change="setMode('ZIP')"
                    >
                    <span>{{ t('ai.importPrepare.modeZip') }}</span>
                  </label>
                </span>
              </div>
            </div>
            <div class="min-w-0">
              <label id="import-file-field-label" for="import-upload-file" class="sr-only">{{
                  t('ai.importPrepare.chooseFile')
                }}</label>
              <div :class="TOOLBAR_ROW">
                <button
                    type="button"
                    :class="GF_COMPACT"
                    :disabled="chooseDisabled"
                    aria-controls="import-upload-file"
                    data-testid="import-prepare-choose"
                    @click="openFilePicker"
                >{{ t('ai.importPrepare.uploadButton') }}
                </button>
                <span :class="FILE_LIST_COUNT" data-testid="import-prepare-count">{{ selectedCountText }}</span>
              </div>
              <input
                  id="import-upload-file"
                  ref="fileInputRef"
                  type="file"
                  :accept="accept"
                  :multiple="isExcelMulti"
                  class="sr-only"
                  tabindex="-1"
                  :disabled="chooseDisabled"
                  aria-labelledby="import-file-field-label"
                  aria-describedby="import-upload-errors"
                  data-testid="import-prepare-file"
                  @change="onFilesPicked"
              >
              <div
                  v-if="activeErrorText"
                  id="import-upload-errors"
                  class="mt-[5px]"
                  :class="FMSG"
                  data-testid="import-prepare-error"
              >
                <p role="alert" class="m-0 min-w-0 break-words [overflow-wrap:anywhere]" tabindex="-1">{{
                    activeErrorText
                  }}</p>
              </div>
            </div>
            <div class="min-w-0" data-testid="import-prepare-files">
              <span id="import-file-list-label" class="sr-only">{{ t('ai.importPrepare.fileListLabel') }}</span>
              <div :class="FILE_LIST_SCROLL" tabindex="0" role="region" aria-labelledby="import-file-list-label">
                <div :class="FILE_LIST_INNER">
                  <div
                      v-if="displayFiles.length === 0"
                      class="rounded-[8px] border border-solid border-[#eef0f3] bg-[#fbfcfd] px-[9px] py-[10px] text-center text-[12.2px] text-[#8b949e]"
                      data-testid="import-prepare-empty"
                  >{{ readonlyWithoutSnapshot ? t('ai.importPrepare.filesFromTaskRecord') : t('ai.importPrepare.emptyFiles') }}
                  </div>
                  <article
                      v-for="file in displayFiles"
                      :key="file.key"
                      :class="FILE_CARD_CLASS"
                      :data-file-status="file.displayStatus"
                      :data-file-key="file.key"
                      data-testid="import-prepare-file-card"
                  >
                    <div :class="FILE_CARD_MAIN">
                      <div :class="FILE_LEFT_ZONE">
                        <button
                            v-if="file.displayStatus === 'UPLOADED' && file.downloadDefCode !== null"
                            type="button"
                            :class="FILE_NAME_LINK"
                            :title="file.name"
                            :disabled="downloadDisabled(file)"
                            data-testid="import-prepare-download"
                            @click="downloadUploadedFile(file)"
                        >{{ file.name }}</button>
                        <span v-else :class="FILE_NAME_TEXT" :title="file.name" data-testid="import-prepare-file-name">{{
                            file.name
                          }}</span>
                        <span v-if="file.size !== null" :class="FILE_SIZE">{{ formatFileSize(file.size) }}</span>
                      </div>
                      <span :class="[FILE_STATUS_BASE, statusTone(file.displayStatus)]" data-testid="import-prepare-file-status">{{
                          statusText(file.displayStatus)
                        }}</span>
                      <button
                          type="button"
                          :class="['flex-none', ICON_BUTTON]"
                          :title="t('ai.importPrepare.remove')"
                          :aria-label="t('ai.importPrepare.remove')"
                          :disabled="!canRemove(file)"
                          data-testid="import-prepare-remove"
                          @click="removeFile(file)"
                      >
                        <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor"
                             stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"
                             focusable="false">
                          <path d="M3 6h18"/>
                          <path d="M8 6V4h8v2"/>
                          <path d="M19 6l-1 14H6L5 6"/>
                          <path d="M10 11v5M14 11v5"/>
                        </svg>
                      </button>
                    </div>
                    <p
                        v-if="fileErrorText(file)"
                        :class="FILE_CARD_ERROR"
                        data-testid="import-prepare-file-error"
                    >{{ fileErrorText(file) }}</p>
                  </article>
                </div>
              </div>
            </div>
          </div>
        </div>
        <div v-if="!isReadonlyView" class="mt-[8px] flex flex-wrap items-center justify-end gap-2">
          <button
              type="button"
              :class="GF_CANCEL"
              :disabled="busy === 'submit' || !isTaskActive"
              data-testid="import-prepare-cancel"
              @click="cancel"
          >{{ t('ai.importPrepare.cancel') }}
          </button>
          <button
              type="button"
              :class="GF_SUBMIT"
              :disabled="!canSubmit"
              :aria-busy="submitting ? 'true' : 'false'"
              data-testid="import-prepare-submit"
              @click="submit"
          >
            <span v-if="submitting" :class="SPINNER" aria-hidden="true"></span>
            {{ submitting ? t('ai.importPrepare.submitting') : t('ai.importPrepare.submit') }}
          </button>
        </div>
      </form>
    </div>
  </div>
</template>

<script lang="ts">
interface CachedLocalFile {
  localId: string
  file: File
  name: string
  size: number
  status: 'SELECTED' | 'UPLOADING' | 'UPLOADED' | 'FAILED' | 'UNKNOWN'
  errorKey: 'uploadFailed' | 'uploadUnknown' | 'invalidRequirements' | null
  errorDetail: string | null
  unmatchedFiles: string[]
  coveredDefCodes: string[]
}

interface CachedServerFile {
  defCode: string
  fileName: string
  fileType: string
}

interface CachedCardSnapshot {
  mode: 'EXCEL' | 'ZIP'
  defCodes: string[]
  names: Record<string, string>
  files: CachedLocalFile[]
  serverFiles: CachedServerFile[]
}

const SNAPSHOT_LIMIT = 20
const cardSnapshots = new Map<string, CachedCardSnapshot>()
</script>

<script setup lang="ts">
import {computed, onBeforeUnmount, onMounted, ref, watch} from 'vue'
import {useI18n} from 'vue-i18n'
import {ElMessage} from 'element-plus'
import {get, head, includes, isEmpty, join, size, take, trim, uniq} from 'lodash'
import {ApiError} from '@/api/http'
import {definitionsApi} from '@/api/definitions'
import {tasksApi} from '@/api/tasks'
import {checkUploadFile, uploadExtensionOf} from '@/constants/upload'
import {useAiStore} from '@/stores/ai'
import {useWorkspaceStore} from '@/stores/workspace'
import {downloadBlob, xlsxFileName} from '@/utils/excel'
import {logCaughtError} from '@/utils/log-caught-error'
import {withTestIdentity} from '@/utils/test-identity'
import type {Task, TaskFile} from '@/types/task'

type UploadMode = 'EXCEL' | 'ZIP'
type LocalStatus = 'SELECTED' | 'UPLOADING' | 'UPLOADED' | 'FAILED' | 'UNKNOWN'
type DisplayStatus = 'PENDING' | 'UPLOADING' | 'UPLOADED'
type UploadFailureState = 'failed' | 'unknown'
type LocalErrorKey = 'uploadFailed' | 'uploadUnknown' | 'invalidRequirements'
type GlobalErrorKey = 'loadFailed' | 'errorTooManyFiles' | 'errorModeMismatch' | 'errorLocalInvalid'
  | 'reconcileUnknown' | 'errorUploadFailed' | 'errorPrecheckFailed' | 'errorChooseFile'
type FileErrorKey = 'fileErrorUnsupportedType' | 'fileErrorSizeExceeded' | 'fileErrorEmptyFile'
  | 'fileErrorModeMismatch' | 'fileErrorRequirements' | 'fileErrorUploadFailed'

interface LocalFile {
  localId: string
  file: File
  name: string
  size: number
  status: LocalStatus
  errorKey: LocalErrorKey | null
  errorDetail: string | null
  unmatchedFiles: string[]
  coveredDefCodes: string[]
}

interface CardSnapshot {
  mode: UploadMode
  defCodes: string[]
  names: Record<string, string>
  files: LocalFile[]
  serverFiles: CachedServerFile[]
}

interface DisplayFile {
  key: string
  isLocal: boolean
  localId: string | null
  name: string
  size: number | null
  status: LocalStatus
  displayStatus: DisplayStatus
  errorKey: LocalErrorKey | null
  errorDetail: string | null
  unmatchedFiles: string[]
  downloadDefCode: string | null
}

interface OperationOwner {
  token: object
  key: string
  taskId: string
  workspaceTaskId: string | null
}

interface TemplateOwner {
  token: object
  key: string
  workspaceTaskId: string | null
}

const MAX_FILE_NAME_LENGTH = 255
const TOAST_DURATION_MS = 3000

const GF_FOCUS = 'focus-visible:outline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-[#2563eb] motion-reduce:transition-none'
const GF_CANCEL = `flex-none whitespace-nowrap min-w-[56px] rounded-[8px] px-[13px] py-[5px] text-[12.6px] border border-solid border-[#e3e6ea] transition-all duration-[150ms] bg-white text-[#57606a] hover:border-[#8b949e] hover:text-[#1f2328] disabled:opacity-50 disabled:cursor-default ${GF_FOCUS}`
const GF_SUBMIT = `flex-none whitespace-nowrap min-w-[56px] rounded-[8px] px-[13px] py-[5px] text-[12.6px] border border-solid border-transparent transition-all duration-[150ms] bg-[#2563eb] text-white font-semibold hover:brightness-[1.08] disabled:opacity-50 disabled:cursor-default disabled:bg-[#8b949e] disabled:font-normal ${GF_FOCUS}`
const GF_COMPACT = `min-h-[24px] rounded-[6px] border border-solid border-[#e3e6ea] bg-white px-[8px] py-[2px] text-[11.8px] text-[#57606a] hover:border-[#8b949e] hover:text-[#1f2328] disabled:cursor-default disabled:opacity-50 ${GF_FOCUS}`
const ICON_BUTTON = `inline-flex h-[24px] w-[24px] items-center justify-center rounded-[6px] border border-solid border-[#e3e6ea] bg-white text-[#57606a] hover:border-[#8b949e] hover:text-[#1f2328] disabled:cursor-default disabled:opacity-50 ${GF_FOCUS}`
const FMSG = 'block text-[11.8px] leading-[1.5] text-[#c0392b] bg-[#fdf1ef] border border-solid border-[#f0d5d0] rounded-[6px] px-[8px] py-[5px]'
const INLINE_OPTIONS_ROW = 'flex min-w-0 flex-wrap items-center gap-x-[12px] gap-y-[4px]'
const INLINE_OPTION_GROUP = 'flex flex-none items-center gap-[6px]'
const INLINE_FIELD_LABEL = 'flex-none whitespace-nowrap text-[12.2px] text-[#57606a]'
const FORM_FIELDS_SCROLL = 'min-w-0 overflow-visible p-1'
const FORM_FIELDS_COLUMN = 'flex flex-col gap-[8px]'
const RADIO_GROUP = 'flex items-center gap-[6px]'
const RADIO_LABEL = 'inline-flex min-h-[24px] items-center gap-[5px] whitespace-nowrap text-[12.2px] text-[#57606a]'
const RADIO_INPUT = 'm-0 accent-[#2563eb]'
const TOOLBAR_ROW = 'flex flex-wrap items-center justify-between gap-x-[10px] gap-y-[4px]'
const TEMPLATE_LINK = `inline-flex min-h-[24px] w-fit items-center rounded-[3px] border-0 bg-transparent p-0 font-[inherit] text-[12.2px] font-normal leading-[1.55] text-[#2563eb] no-underline shadow-none hover:text-[#1d4ed8] disabled:cursor-default disabled:opacity-50 ${GF_FOCUS}`
const SCROLLBAR_CLASS = '[&::-webkit-scrollbar]:w-[6px] [&::-webkit-scrollbar]:h-[6px] [&::-webkit-scrollbar-thumb]:rounded-full [&::-webkit-scrollbar-thumb]:bg-[#1f2328]/30 [&::-webkit-scrollbar-thumb:hover]:bg-[#1f2328]/50 [&::-webkit-scrollbar-track]:bg-transparent'
const FILE_LIST_SCROLL = `min-w-0 max-h-[min(320px,45vh)] overflow-auto p-1 ${SCROLLBAR_CLASS}`
const FILE_LIST_INNER = 'flex min-w-[260px] flex-col gap-[8px]'
const FILE_CARD_CLASS = 'flex min-w-0 flex-col gap-[2px] rounded-[8px] border border-solid border-[#eef0f3] bg-white px-[9px] py-[7px]'
const FILE_CARD_MAIN = 'flex min-w-0 items-center gap-[8px]'
const FILE_LEFT_ZONE = 'flex min-w-0 flex-1 flex-col gap-[2px]'
const FILE_NAME_LINK = `block w-full min-w-0 max-w-full truncate appearance-none rounded-[3px] border-0 bg-transparent p-0 text-left font-[inherit] text-[12.6px] font-normal leading-[1.55] text-[#2563eb] no-underline shadow-none hover:text-[#1d4ed8] disabled:cursor-default disabled:opacity-50 ${GF_FOCUS}`
const FILE_NAME_TEXT = 'block w-full min-w-0 max-w-full truncate text-[12.6px] font-normal leading-[1.55] text-[#1f2328]'
const FILE_CARD_ERROR = 'block w-full min-w-0 break-words text-[11.4px] leading-[1.5] text-[#c0392b] [overflow-wrap:anywhere]'
const FILE_SIZE = 'block text-[11.4px] leading-[1.5] text-[#57606a]'
const FILE_STATUS_BASE = 'inline-flex flex-none items-center whitespace-nowrap rounded-[5px] border border-solid px-[5px] py-[1px] text-[10.5px] leading-[1.7]'
const FILE_STATUS_TONES: Record<DisplayStatus, string> = {
  PENDING: 'border-[#e3e6ea] bg-[#f6f7f9] text-[#57606a]',
  UPLOADING: 'border-[#cddcff] bg-[#eff4ff] text-[#2563eb]',
  UPLOADED: 'border-[#bfe3cd] bg-[#edf7f0] text-[#1a7f45]'
}
const FILE_LIST_COUNT = 'flex-none whitespace-nowrap text-[12px] leading-[1.55] text-[#57606a]'
const SPINNER = 'mr-[6px] inline-block h-[11px] w-[11px] rounded-[50%] border-[1.5px] border-solid border-[rgba(255,255,255,.4)] border-t-white align-[-1px] animate-spin motion-reduce:animate-none'
const SPINNER_CANCEL = 'mr-[6px] inline-block h-[11px] w-[11px] rounded-[50%] border-[1.5px] border-solid border-[rgba(87,96,106,.35)] border-t-[#57606a] align-[-1px] animate-spin motion-reduce:animate-none'

const props = withDefaults(defineProps<{
  taskId: string
  toolCallId: string
  /** 唯一提交出口（宿主传入同一 toolCallId 的 decide/ai.confirm）；必需契约，无本地回退出口。 */
  submitHandler: () => Promise<unknown>
  defCodes?: string[]
  readonly?: boolean
  serverError?: string | null
  businessWriteBlocked?: boolean
  readOnlyReason?: string | null
  readOnlyReasonTone?: 'error' | 'neutral'
}>(), {
  defCodes: () => [],
  readonly: false,
  serverError: null,
  businessWriteBlocked: false,
  readOnlyReason: null,
  readOnlyReasonTone: 'error'
})

const emit = defineEmits<{
  cancel: []
}>()

const {t} = useI18n()
const ai = useAiStore()
const workspace = useWorkspaceStore()

function snapshotKeyOf(): string {
  return `${ai.sessionId}|${props.toolCallId}|${props.taskId}`
}

function cloneLocalFile(item: LocalFile): LocalFile {
  return {
    ...item,
    errorDetail: item.errorDetail ?? null,
    unmatchedFiles: [...item.unmatchedFiles],
    coveredDefCodes: [...item.coveredDefCodes]
  }
}

function displayStatusOf(status: LocalStatus): DisplayStatus {
  if (status === 'UPLOADING') {
    return 'UPLOADING'
  }
  if (status === 'UPLOADED') {
    return 'UPLOADED'
  }
  return 'PENDING'
}

function isModeMatch(name: string, currentMode: UploadMode): boolean {
  const extension = uploadExtensionOf(name)
  return currentMode === 'ZIP' ? extension === '.zip' : extension === '.xlsx'
}

function formatFileSize(bytes: number): string {
  if (bytes >= 1048576) {
    return `${(bytes / 1048576).toFixed(bytes % 1048576 === 0 ? 0 : 1)} MB`
  }
  if (bytes >= 1024) {
    return `${(bytes / 1024).toFixed(bytes % 1024 === 0 ? 0 : 1)} KB`
  }
  return `${bytes} B`
}

const SAFE_ERROR_DETAIL_FIELDS = ['message', 'error', 'detail'] as const

function backendErrorDetailOf(error: unknown): string | null {
  if (!(error instanceof ApiError)) {
    return null
  }
  const body = error.bodyAs<Record<string, unknown>>()
  if (body === null) {
    return null
  }
  for (const field of SAFE_ERROR_DETAIL_FIELDS) {
    const value = get(body, field)
    if (typeof value === 'string') {
      const detail = trim(value)
      if (!isEmpty(detail)) {
        return detail
      }
    }
  }
  return null
}

const restoredReadonly = props.readonly && cardSnapshots.has(snapshotKeyOf())
const readonlyWithoutSnapshot = props.readonly && !restoredReadonly
const initialSnapshot = restoredReadonly ? cardSnapshots.get(snapshotKeyOf()) : undefined

const task = ref<Task | null>(null)
const files = ref<TaskFile[]>((initialSnapshot?.serverFiles ?? []).map((file, index) => ({
  id: `snapshot-${index}`,
  taskId: props.taskId,
  defCode: file.defCode,
  fileType: file.fileType,
  fileName: file.fileName
})))
const names = ref<Record<string, string>>(initialSnapshot ? {...initialSnapshot.names} : {})
const cachedDefCodes = ref<string[]>(initialSnapshot ? [...initialSnapshot.defCodes] : [])
const filesState = ref<'loading' | 'known' | 'unknown'>(props.readonly ? 'known' : 'loading')
const mode = ref<UploadMode>(initialSnapshot?.mode ?? 'EXCEL')
const busy = ref<'templates' | 'upload' | 'submit' | null>(null)
const localFiles = ref<LocalFile[]>(initialSnapshot ? initialSnapshot.files.map(cloneLocalFile) : [])
const submitted = ref(false)
const loadFailed = ref(false)
const precheckFailed = ref(false)
const precheckErrorDetail = ref<string | null>(null)
const emptyPick = ref(false)
const downloadingFileKey = ref<string | null>(null)
const fileInputRef = ref<HTMLInputElement | null>(null)

let mounted = false
let localSeq = 0
/** 代次：切任务 / 重新加载 / 卸载 / 新主操作都会推进，旧代次的 await 结果一律丢弃。 */
let generation = 0
/** 当前唯一在途主操作 token（加载/提交/文件下载）；新主操作直接替换它（旧操作随即作废）。 */
let operationToken: object | null = null
/** 模板下载独立 token：与初始加载/主操作隔离，避免无关下载作废任务与文件加载。 */
let templateToken: object | null = null

function baseOwnerKey(): string {
  return `${ai.sessionId}|${ai.activeRunId ?? ''}|${props.toolCallId}|${props.taskId}`
}

function ownerKey(): string {
  return `${baseOwnerKey()}|${generation}`
}

function beginOperation(): OperationOwner {
  generation += 1
  const token = {}
  operationToken = token
  return {token, key: ownerKey(), taskId: props.taskId, workspaceTaskId: workspace.taskId}
}

function isCurrent(owner: OperationOwner): boolean {
  return mounted && operationToken === owner.token && ownerKey() === owner.key
    && workspace.taskId === owner.workspaceTaskId
}

function beginTemplateOperation(): TemplateOwner {
  const token = {}
  templateToken = token
  return {token, key: baseOwnerKey(), workspaceTaskId: workspace.taskId}
}

function isTemplateCurrent(owner: TemplateOwner): boolean {
  return mounted && templateToken === owner.token && baseOwnerKey() === owner.key
    && workspace.taskId === owner.workspaceTaskId
}

function invalidateOperations(): void {
  generation += 1
  operationToken = null
  templateToken = null
}

/** 已选配置：任务条目（权威）优先，未读到任务时回落到宿主 pending 携带的编码，只读快照最后兜底。 */
const defCodes = computed<string[]>(() => {
  const items = task.value?.items
  if (Array.isArray(items) && items.length > 0) {
    return uniq(items.map((item) => trim(String(item.defCode ?? ''))).filter((code) => code !== ''))
  }
  const propCodes = uniq(props.defCodes.map((code) => trim(String(code))).filter((code) => code !== ''))
  if (propCodes.length > 0) {
    return propCodes
  }
  return cachedDefCodes.value
})

/** 当前工作区仍绑定这张卡所属任务：切到别的任务后旧卡不得再发起任何操作。 */
const isTaskActive = computed(() => workspace.taskId !== null && String(workspace.taskId) === props.taskId)
const isReadonlyView = computed(() => props.readonly || submitted.value)
const isMultiDef = computed(() => size(defCodes.value) > 1)
const isExcelMulti = computed(() => mode.value === 'EXCEL' && isMultiDef.value)
const accept = computed(() => mode.value === 'ZIP' ? '.zip' : '.xlsx')
const maxFiles = computed(() => mode.value === 'ZIP' ? 1 : defCodes.value.length)

const coveredDefCodes = computed(() => {
  const covered = new Set<string>()
  for (const item of localFiles.value) {
    if (item.status === 'UPLOADED') {
      for (const code of item.coveredDefCodes) {
        covered.add(code)
      }
    }
  }
  return covered
})

const serverOnlyFiles = computed<TaskFile[]>(() => files.value.filter((file) => {
  if (file.fileType !== 'UPLOAD') {
    return false
  }
  return !coveredDefCodes.value.has(trim(String(file.defCode ?? '')))
}))

const displayFiles = computed<DisplayFile[]>(() => {
  const serverItems: DisplayFile[] = serverOnlyFiles.value.map((file, index) => {
    const defCode = trim(String(file.defCode ?? ''))
    const fileName = trim(String(file.fileName ?? ''))
    return {
      key: `server:${defCode}:${fileName}:${index}`,
      isLocal: false,
      localId: null,
      name: fileName !== '' ? fileName : defCode,
      size: null,
      status: 'UPLOADED',
      displayStatus: 'UPLOADED',
      errorKey: null,
      errorDetail: null,
      unmatchedFiles: [],
      downloadDefCode: defCode !== '' ? defCode : null
    }
  })
  const localItems: DisplayFile[] = localFiles.value.map((item) => ({
    key: item.localId,
    isLocal: true,
    localId: item.localId,
    name: item.name,
    size: item.size,
    status: item.status,
    displayStatus: displayStatusOf(item.status),
    errorKey: item.errorKey,
    errorDetail: item.errorDetail,
    unmatchedFiles: item.unmatchedFiles,
    downloadDefCode: item.status === 'UPLOADED' ? (item.coveredDefCodes[0] ?? null) : null
  }))
  return [...serverItems, ...localItems].reverse()
})

const duplicateLocalIds = computed(() => {
  const counts = new Map<string, number>()
  for (const item of localFiles.value) {
    const key = `${item.name}\u0000${item.size}`
    counts.set(key, (counts.get(key) ?? 0) + 1)
  }
  const duplicates = new Set<string>()
  for (const item of localFiles.value) {
    const key = `${item.name}\u0000${item.size}`
    if ((counts.get(key) ?? 0) > 1) {
      duplicates.add(item.localId)
    }
  }
  return duplicates
})

const validation = computed(() => {
  const duplicates = duplicateLocalIds.value
  const localViews = displayFiles.value.filter((file) => file.isLocal)
  const mismatched = localViews.filter((file) => {
    const fileSize = file.size ?? 0
    return checkUploadFile({name: file.name, size: fileSize}) === null && !isModeMatch(file.name, mode.value)
  })
  const localInvalid = localViews.filter((file) => {
    const fileSize = file.size ?? 0
    return checkUploadFile({name: file.name, size: fileSize}) !== null
      || fileSize === 0
      || file.name.length > MAX_FILE_NAME_LENGTH
      || (file.localId !== null && duplicates.has(file.localId))
      || file.errorKey === 'invalidRequirements'
      || file.unmatchedFiles.length > 0
  })
  return {
    mismatched,
    localInvalid,
    overLimit: displayFiles.value.length > maxFiles.value,
    failed: localViews.some((file) => file.status === 'FAILED' || file.status === 'UNKNOWN'),
    uploading: localViews.some((file) => file.status === 'UPLOADING'),
    retryable: localViews.some((file) => file.status === 'SELECTED' || file.status === 'FAILED' || file.status === 'UNKNOWN')
  }
})

const hasMismatch = computed(() => validation.value.mismatched.length > 0)
const hasLocalInvalid = computed(() => validation.value.localInvalid.length > 0)
const hasInFlight = computed(() => validation.value.uploading || busy.value !== null || downloadingFileKey.value !== null)
const submitting = computed(() => busy.value === 'upload' || busy.value === 'submit')

const uploadedDefCodes = computed<string[]>(() => uniq(files.value
  .filter((file) => file.fileType === 'UPLOAD' && trim(String(file.defCode ?? '')) !== '')
  .map((file) => trim(String(file.defCode ?? '')))))

const missingDefCodes = computed(() => {
  if (!isTaskActive.value || filesState.value !== 'known') {
    return []
  }
  return defCodes.value.filter((code) => !includes(uploadedDefCodes.value, code))
})

const defsSummary = computed(() => join(defCodes.value.map((code) => {
  const name = names.value[code]
  return name ? `${code}（${name}）` : code
}), '、'))

/**
 * 只读卡（已决 / 会话过期 / 历史恢复）不读取当前任务：参数只带 taskId 时配置项不可知，
 * 必须给中性准确的“以任务记录为准”，不得冒充“尚未选择配置项”，也不为该历史卡误加载当前任务。
 */
const readonlyDefsLabel = computed(() => defCodes.value.length > 0
  ? defsSummary.value
  : t('ai.importPrepare.defsFromTaskRecord'))

const readOnlyReasonText = computed(() => props.readOnlyReason ?? '')
const showNoDefs = computed(() => isTaskActive.value && filesState.value === 'known' && isEmpty(defCodes.value))

const selectedCountText = computed(() => readonlyWithoutSnapshot
  ? '—'
  : t('ai.importPrepare.selectedCount', {
    selected: displayFiles.value.length,
    max: maxFiles.value
  }))

const canChooseMore = computed(() => !props.readonly && !submitted.value && isTaskActive.value
  && !props.businessWriteBlocked && filesState.value === 'known' && !isEmpty(defCodes.value)
  && !hasInFlight.value && !validation.value.overLimit && displayFiles.value.length < maxFiles.value
  && !hasMismatch.value && !hasLocalInvalid.value)

const chooseDisabled = computed(() => props.readonly || submitted.value || !isTaskActive.value
  || props.businessWriteBlocked || !canChooseMore.value)

const modeLocked = computed(() => props.readonly || submitted.value || !isTaskActive.value
  || props.businessWriteBlocked || hasInFlight.value)

const canSubmit = computed(() => !props.readonly && !submitted.value && isTaskActive.value
  && !props.businessWriteBlocked && busy.value === null && downloadingFileKey.value === null
  && filesState.value === 'known' && !isEmpty(defCodes.value)
  && displayFiles.value.length > 0
  && !validation.value.overLimit && !hasMismatch.value && !hasLocalInvalid.value
  && !validation.value.uploading
  && (missingDefCodes.value.length === 0 || validation.value.retryable))

const templateDisabled = computed(() => !isTaskActive.value || isEmpty(defCodes.value)
  || busy.value !== null || downloadingFileKey.value !== null
  || (props.readonly && !restoredReadonly && localFiles.value.length === 0))

const activeErrorKey = computed<GlobalErrorKey | null>(() => {
  if (props.readonly || submitted.value || !isTaskActive.value) {
    return null
  }
  if (loadFailed.value) {
    return 'loadFailed'
  }
  if (validation.value.overLimit) {
    return 'errorTooManyFiles'
  }
  if (hasMismatch.value) {
    return 'errorModeMismatch'
  }
  if (hasLocalInvalid.value) {
    return 'errorLocalInvalid'
  }
  if (filesState.value === 'unknown') {
    return 'reconcileUnknown'
  }
  if (validation.value.failed) {
    return 'errorUploadFailed'
  }
  if (precheckFailed.value || !isEmpty(trim(props.serverError ?? ''))) {
    return 'errorPrecheckFailed'
  }
  if (emptyPick.value) {
    return 'errorChooseFile'
  }
  return null
})

const uploadFailureDetail = computed(() => {
  for (const file of displayFiles.value) {
    if (!file.isLocal || (file.status !== 'FAILED' && file.status !== 'UNKNOWN')) {
      continue
    }
    const detail = trim(file.errorDetail ?? '')
    if (!isEmpty(detail)) {
      return detail
    }
  }
  return ''
})

const activeErrorText = computed(() => {
  const key = activeErrorKey.value
  if (key === null) {
    return ''
  }
  if ((key === 'errorUploadFailed' || key === 'errorLocalInvalid')
      && !isEmpty(uploadFailureDetail.value)) {
    return uploadFailureDetail.value
  }
  if (key === 'errorPrecheckFailed') {
    const submitDetail = trim(precheckErrorDetail.value ?? '')
    const serverDetail = trim(props.serverError ?? '')
    const detail = isEmpty(submitDetail) ? serverDetail : submitDetail
    if (!isEmpty(detail)) {
      return detail
    }
  }
  return t(`ai.importPrepare.${key}`)
})

const FILE_ERROR_KEY_BY_KIND: Record<FileErrorKey, FileErrorKey> = {
  fileErrorUnsupportedType: 'fileErrorUnsupportedType',
  fileErrorSizeExceeded: 'fileErrorSizeExceeded',
  fileErrorEmptyFile: 'fileErrorEmptyFile',
  fileErrorModeMismatch: 'fileErrorModeMismatch',
  fileErrorRequirements: 'fileErrorRequirements',
  fileErrorUploadFailed: 'fileErrorUploadFailed'
}

function fileErrorKeyOf(file: DisplayFile): FileErrorKey | null {
  if (!file.isLocal) {
    return null
  }
  const fileSize = file.size ?? 0
  const rejection = checkUploadFile({name: file.name, size: fileSize})
  if (rejection?.kind === 'type') {
    return FILE_ERROR_KEY_BY_KIND.fileErrorUnsupportedType
  }
  if (rejection?.kind === 'size') {
    return FILE_ERROR_KEY_BY_KIND.fileErrorSizeExceeded
  }
  if (fileSize === 0) {
    return FILE_ERROR_KEY_BY_KIND.fileErrorEmptyFile
  }
  if (!isModeMatch(file.name, mode.value)) {
    return FILE_ERROR_KEY_BY_KIND.fileErrorModeMismatch
  }
  if (file.name.length > MAX_FILE_NAME_LENGTH
      || (file.localId !== null && duplicateLocalIds.value.has(file.localId))
      || file.errorKey === 'invalidRequirements'
      || file.unmatchedFiles.length > 0) {
    return FILE_ERROR_KEY_BY_KIND.fileErrorRequirements
  }
  if (file.status === 'FAILED' || file.status === 'UNKNOWN'
      || file.errorKey === 'uploadFailed' || file.errorKey === 'uploadUnknown') {
    return FILE_ERROR_KEY_BY_KIND.fileErrorUploadFailed
  }
  return null
}

function fileErrorText(file: DisplayFile): string {
  const key = fileErrorKeyOf(file)
  if (key === null) {
    return ''
  }
  const detail = trim(file.errorDetail ?? '')
  const isUploadError = key === FILE_ERROR_KEY_BY_KIND.fileErrorUploadFailed
    || (key === FILE_ERROR_KEY_BY_KIND.fileErrorRequirements
      && (file.errorKey === 'invalidRequirements' || file.status === 'FAILED' || file.status === 'UNKNOWN'))
  if (isUploadError && !isEmpty(detail)) {
    return detail
  }
  return t(`ai.importPrepare.${key}`)
}

function statusText(status: DisplayStatus): string {
  if (status === 'UPLOADING') {
    return t('ai.importPrepare.statusUploading')
  }
  if (status === 'UPLOADED') {
    return t('ai.importPrepare.statusUploaded')
  }
  return t('ai.importPrepare.statusPending')
}

function statusTone(status: DisplayStatus): string {
  return FILE_STATUS_TONES[status]
}

function canRemove(file: DisplayFile): boolean {
  return file.isLocal && !props.readonly && !submitted.value && isTaskActive.value
    && !props.businessWriteBlocked && !hasInFlight.value
}

function downloadDisabled(file: DisplayFile): boolean {
  return !isTaskActive.value || busy.value !== null || downloadingFileKey.value !== null
    || file.downloadDefCode === null
}

function persistSnapshot(): void {
  if (props.readonly) {
    return
  }
  const key = snapshotKeyOf()
  const snapshot: CardSnapshot = {
    mode: mode.value,
    defCodes: [...defCodes.value],
    names: {...names.value},
    files: localFiles.value.map(cloneLocalFile),
    serverFiles: files.value
      .filter((file) => file.fileType === 'UPLOAD')
      .map((file) => ({
        defCode: trim(String(file.defCode ?? '')),
        fileName: trim(String(file.fileName ?? '')),
        fileType: trim(String(file.fileType ?? ''))
      }))
  }
  cardSnapshots.delete(key)
  cardSnapshots.set(key, snapshot)
  if (cardSnapshots.size > SNAPSHOT_LIMIT) {
    const oldest = cardSnapshots.keys().next().value
    if (oldest !== undefined) {
      cardSnapshots.delete(oldest)
    }
  }
}

function markLocalItemUploaded(item: LocalFile, matched: TaskFile[], usedDefCodes: Set<string>): void {
  const matchedCodes = uniq(matched
    .map((file) => trim(String(file.defCode ?? '')))
    .filter((code) => code !== ''))
  if (isEmpty(matchedCodes)) {
    return
  }
  item.status = 'UPLOADED'
  item.errorKey = null
  item.errorDetail = null
  item.unmatchedFiles = []
  item.coveredDefCodes = matchedCodes
  for (const code of matchedCodes) {
    usedDefCodes.add(code)
  }
}

/**
 * 对账以服务端为准：服务端已出现同名文件时，把本地 UNKNOWN/FAILED 收口为已上传，
 * 避免同一逻辑文件重复计卡；服务端未确认的真正未知/失败项保持待上传与错误。
 */
function reconcileLocalItems(serverFiles: TaskFile[]): void {
  const uploadFiles = serverFiles.filter((file) => (
    file.fileType === 'UPLOAD' && trim(String(file.defCode ?? '')) !== ''
  ))
  if (isEmpty(uploadFiles)) {
    return
  }
  const usedDefCodes = new Set<string>()
  for (const item of localFiles.value) {
    if (item.status === 'UPLOADED') {
      for (const code of item.coveredDefCodes) {
        usedDefCodes.add(code)
      }
    }
  }
  const unresolved = localFiles.value.filter((item) => (
    (item.status === 'UNKNOWN' && item.errorKey === 'uploadUnknown')
    || (item.status === 'FAILED' && item.errorKey === 'uploadFailed')
  ))
  for (const item of unresolved) {
    const matched = uploadFiles.filter((file) => (
      !usedDefCodes.has(trim(String(file.defCode ?? '')))
      && trim(String(file.fileName ?? '')) === item.name
    ))
    if (!isEmpty(matched)) {
      markLocalItemUploaded(item, matched, usedDefCodes)
    }
  }
  for (const item of localFiles.value) {
    if (item.status !== 'UNKNOWN' || item.errorKey !== 'uploadUnknown'
        || uploadExtensionOf(item.name) !== '.zip') {
      continue
    }
    const remaining = uploadFiles.filter((file) => !usedDefCodes.has(trim(String(file.defCode ?? ''))))
    if (!isEmpty(remaining)) {
      markLocalItemUploaded(item, remaining, usedDefCodes)
    }
  }
}

function applyFiles(next: TaskFile[]): void {
  const nextFiles = Array.isArray(next) ? next : []
  files.value = nextFiles
  reconcileLocalItems(nextFiles)
  filesState.value = 'known'
  loadFailed.value = false
}

function failureStateOf(error: unknown): UploadFailureState {
  if (error instanceof ApiError && error.status >= 400 && error.status < 500
      && error.status !== 408 && error.status !== 429) {
    return 'failed'
  }
  return 'unknown'
}

async function loadState(): Promise<void> {
  if (props.readonly) {
    // 只读卡面（已决 / 会话过期 / 历史恢复）：不做任何读取，只展示快照或中性参数。
    filesState.value = 'known'
    return
  }
  if (!isTaskActive.value) {
    task.value = null
    files.value = []
    filesState.value = 'unknown'
    loadFailed.value = false
    return
  }
  const owner = beginOperation()
  filesState.value = 'loading'
  loadFailed.value = false
  const taskId = owner.taskId
  try {
    const [loadedTask, loadedFiles] = await Promise.all([
      tasksApi.getTask(taskId),
      tasksApi.getFiles(taskId)
    ])
    if (!isCurrent(owner)) {
      return
    }
    task.value = loadedTask ?? null
    applyFiles(loadedFiles)
    persistSnapshot()
    void loadDefinitionNames(owner, taskId)
  } catch (error) {
    if (!isCurrent(owner)) {
      return
    }
    logCaughtError(error, 'ImportPrepareCard:load')
    filesState.value = 'unknown'
    loadFailed.value = true
  }
}

async function loadDefinitionNames(owner: OperationOwner, taskId: string): Promise<void> {
  try {
    const defs = await definitionsApi.listDefinitions({})
    if (!isCurrent(owner) || props.taskId !== taskId) {
      return
    }
    const next: Record<string, string> = {}
    for (const def of defs ?? []) {
      const code = trim(String(def.code ?? ''))
      if (code !== '' && trim(String(def.name ?? '')) !== '') {
        next[code] = trim(String(def.name))
      }
    }
    names.value = next
    persistSnapshot()
  } catch (error) {
    // 名称只是展示增强：读不到仍可只用编码展示，不阻断准备流程。
    logCaughtError(error, 'ImportPrepareCard:definitions')
  }
}

async function reconcileFiles(owner: OperationOwner): Promise<void> {
  filesState.value = 'loading'
  try {
    const loadedFiles = await tasksApi.getFiles(owner.taskId)
    if (!isCurrent(owner)) {
      return
    }
    applyFiles(loadedFiles)
    persistSnapshot()
  } catch (error) {
    if (!isCurrent(owner)) {
      return
    }
    logCaughtError(error, 'ImportPrepareCard:reconcile')
    // 对账失败保持“结果未知”：不得写成未上传 / 失败 / 成功
    filesState.value = 'unknown'
    loadFailed.value = false
  }
}

function openFilePicker(): void {
  if (chooseDisabled.value) {
    return
  }
  fileInputRef.value?.click()
}

async function onFilesPicked(event: Event): Promise<void> {
  const input = event.target as HTMLInputElement | null
  const picked = Array.from(input?.files ?? [])
  if (input) {
    input.value = ''
  }
  if (props.readonly || submitted.value || props.businessWriteBlocked || busy.value !== null
      || downloadingFileKey.value !== null || !isTaskActive.value) {
    return
  }
  if (isEmpty(picked)) {
    emptyPick.value = true
    return
  }
  if (!canChooseMore.value) {
    return
  }
  precheckFailed.value = false
  precheckErrorDetail.value = null
  emptyPick.value = false
  const room = Math.max(0, maxFiles.value - displayFiles.value.length)
  const accepted = take(picked, room)
  for (const file of accepted) {
    localFiles.value.push({
      localId: `local-${++localSeq}`,
      file,
      name: file.name,
      size: file.size,
      status: 'SELECTED',
      errorKey: null,
      errorDetail: null,
      unmatchedFiles: [],
      coveredDefCodes: []
    })
  }
  if (size(picked) > size(accepted)) {
    ElMessage.warning({
      message: t('ai.importPrepare.errorTooManyFiles'),
      duration: TOAST_DURATION_MS,
      showClose: false
    })
  }
  persistSnapshot()
}

function removeFile(file: DisplayFile): void {
  if (!canRemove(file) || file.localId === null) {
    return
  }
  localFiles.value = localFiles.value.filter((item) => item.localId !== file.localId)
  precheckFailed.value = false
  precheckErrorDetail.value = null
  emptyPick.value = false
  persistSnapshot()
}

function setMode(next: UploadMode): void {
  if (props.readonly || submitted.value || busy.value !== null || downloadingFileKey.value !== null
      || mode.value === next || !isTaskActive.value || props.businessWriteBlocked) {
    return
  }
  mode.value = next
  precheckFailed.value = false
  precheckErrorDetail.value = null
  emptyPick.value = false
  persistSnapshot()
}

async function downloadTemplate(): Promise<void> {
  if (isEmpty(defCodes.value) || !isTaskActive.value || busy.value !== null
      || downloadingFileKey.value !== null
      || (props.readonly && !restoredReadonly && localFiles.value.length === 0)) {
    return
  }
  const codes = [...defCodes.value]
  const owner = beginTemplateOperation()
  busy.value = 'templates'
  const taskId = props.taskId
  try {
    const blob = await tasksApi.downloadTemplates(taskId, codes)
    if (!isTemplateCurrent(owner)) {
      return
    }
    const name = size(codes) === 1
      ? xlsxFileName(head(codes) ?? '', names.value[head(codes) ?? ''] ?? '')
      : `templates-${taskId}.zip`
    downloadBlob(blob, name)
  } catch (error) {
    if (!isTemplateCurrent(owner)) {
      return
    }
    logCaughtError(error, 'ImportPrepareCard:template')
  } finally {
    if (isTemplateCurrent(owner)) {
      templateToken = null
      busy.value = null
    }
  }
}

async function downloadUploadedFile(file: DisplayFile): Promise<void> {
  const defCode = file.downloadDefCode
  if (defCode === null || !isTaskActive.value || busy.value !== null
      || downloadingFileKey.value !== null) {
    return
  }
  const owner = beginOperation()
  downloadingFileKey.value = file.key
  try {
    const blob = await tasksApi.downloadUploadFile(props.taskId, defCode, withTestIdentity())
    if (!isCurrent(owner)) {
      return
    }
    const name = trim(file.name) !== ''
      ? file.name
      : xlsxFileName(defCode, names.value[defCode] ?? '')
    downloadBlob(blob, name)
  } catch (error) {
    if (!isCurrent(owner)) {
      return
    }
    logCaughtError(error, 'ImportPrepareCard:downloadFile')
  } finally {
    if (isCurrent(owner)) {
      downloadingFileKey.value = null
    }
  }
}

async function uploadPendingTargets(owner: OperationOwner, codes: string[]): Promise<boolean> {
  let hadUploadFailure = false
  const targets = localFiles.value.filter((item) => (
    item.status === 'SELECTED' || item.status === 'FAILED' || item.status === 'UNKNOWN'
  ))
  for (const item of targets) {
    if (!isCurrent(owner)) {
      return hadUploadFailure
    }
    item.status = 'UPLOADING'
    item.errorKey = null
    item.errorDetail = null
    item.unmatchedFiles = []
    persistSnapshot()
    try {
      // POST /files 不在 AI 身份自动补头路径；显式传测试身份 opt-in，与两段配置上传共享同一 config。
      const result = await tasksApi.uploadFile(owner.taskId, item.file, codes, withTestIdentity())
      if (!isCurrent(owner)) {
        return hadUploadFailure
      }
      const matchedDefCodes = uniq((result?.matchedFiles ?? [])
        .map((matched) => trim(String(matched?.defCode ?? '')))
        .filter((code) => code !== ''))
      const unmatched = uniq((result?.unmatchedFiles ?? [])
        .map((name) => trim(String(name ?? '')))
        .filter((name) => name !== ''))
      item.status = 'UPLOADED'
      item.errorDetail = null
      item.coveredDefCodes = matchedDefCodes
      if (matchedDefCodes.length === 0 || !isEmpty(unmatched)) {
        item.errorKey = 'invalidRequirements'
        item.unmatchedFiles = unmatched
      } else {
        item.errorKey = null
        item.unmatchedFiles = []
      }
    } catch (error) {
      if (!isCurrent(owner)) {
        return hadUploadFailure
      }
      logCaughtError(error, 'ImportPrepareCard:upload')
      hadUploadFailure = true
      const state = failureStateOf(error)
      item.status = state === 'failed' ? 'FAILED' : 'UNKNOWN'
      item.errorKey = error instanceof ApiError && error.status === 409
        ? 'invalidRequirements'
        : (state === 'failed' ? 'uploadFailed' : 'uploadUnknown')
      item.errorDetail = backendErrorDetailOf(error)
      item.unmatchedFiles = []
    }
    persistSnapshot()
  }
  return hadUploadFailure
}

async function submit(): Promise<void> {
  if (!canSubmit.value || !isTaskActive.value || props.readonly || submitted.value) {
    return
  }
  const owner = beginOperation()
  const codes = [...defCodes.value]
  precheckFailed.value = false
  precheckErrorDetail.value = null
  emptyPick.value = false
  busy.value = 'upload'
  try {
    const hadUploadFailure = await uploadPendingTargets(owner, codes)
    if (!isCurrent(owner)) {
      return
    }
    await reconcileFiles(owner)
    if (!isCurrent(owner)) {
      return
    }
    if (hadUploadFailure) {
      // 本轮上传响应失败/未知：即使对账确认服务端已收口，也不在同一轮直接批准；由用户看到“已上传”后显式重试提交。
      return
    }
    const allUploadedLocally = localFiles.value.every((item) => (
      item.status === 'UPLOADED' && item.errorKey !== 'invalidRequirements' && isEmpty(item.unmatchedFiles)
    ))
    if (!allUploadedLocally || filesState.value !== 'known' || missingDefCodes.value.length > 0
        || isEmpty(defCodes.value) || props.readonly || props.businessWriteBlocked) {
      return
    }
    busy.value = 'submit'
    try {
      await props.submitHandler()
      if (!isCurrent(owner)) {
        return
      }
      submitted.value = true
      precheckFailed.value = false
      precheckErrorDetail.value = null
      persistSnapshot()
    } catch (error) {
      if (!isCurrent(owner)) {
        return
      }
      logCaughtError(error, 'ImportPrepareCard:submit')
      precheckFailed.value = true
      precheckErrorDetail.value = backendErrorDetailOf(error)
    }
  } finally {
    if (isCurrent(owner)) {
      busy.value = null
    }
  }
}

function cancel(): void {
  if (props.readonly || submitted.value || !isTaskActive.value || busy.value === 'submit') {
    return
  }
  invalidateOperations()
  busy.value = null
  downloadingFileKey.value = null
  cardSnapshots.delete(snapshotKeyOf())
  emit('cancel')
}

watch(() => props.readonly, (value) => {
  if (!value) {
    return
  }
  invalidateOperations()
  busy.value = null
  downloadingFileKey.value = null
})

watch(() => props.taskId, () => {
  invalidateOperations()
  busy.value = null
  downloadingFileKey.value = null
  task.value = null
  files.value = []
  names.value = {}
  cachedDefCodes.value = []
  localFiles.value = []
  submitted.value = false
  loadFailed.value = false
  precheckFailed.value = false
  precheckErrorDetail.value = null
  emptyPick.value = false
  filesState.value = 'loading'
  persistSnapshot()
  void loadState()
})

watch(() => props.toolCallId, () => {
  invalidateOperations()
  busy.value = null
  downloadingFileKey.value = null
  task.value = null
  files.value = []
  names.value = {}
  cachedDefCodes.value = []
  localFiles.value = []
  submitted.value = false
  loadFailed.value = false
  precheckFailed.value = false
  precheckErrorDetail.value = null
  emptyPick.value = false
  filesState.value = 'loading'
  persistSnapshot()
  void loadState()
})

watch(() => workspace.taskId, (current, previous) => {
  if (current === previous) {
    return
  }
  if (current !== null && String(current) === props.taskId) {
    // 切回本任务：清空上一批反馈并重新 loadState（加载中禁用提交，完成后按 getTask/getFiles
    // 权威结果恢复配置/文件，不能停留在 unknown）。
    if (props.readonly) {
      return
    }
    invalidateOperations()
    busy.value = null
    downloadingFileKey.value = null
    loadFailed.value = false
    precheckFailed.value = false
    precheckErrorDetail.value = null
    emptyPick.value = false
    void loadState()
    return
  }
  // 切任务：在途模板/上传/对账一律作废，并清空旧任务/文件与本地反馈；
  // 旧卡此后对所有新上传/模板/提交入口统一禁止（isTaskActive=false）。
  invalidateOperations()
  busy.value = null
  downloadingFileKey.value = null
  task.value = null
  files.value = []
  localFiles.value = []
  submitted.value = false
  loadFailed.value = false
  precheckFailed.value = false
  precheckErrorDetail.value = null
  emptyPick.value = false
  filesState.value = 'unknown'
  persistSnapshot()
})

onMounted(() => {
  mounted = true
  if (!props.readonly) {
    cardSnapshots.delete(snapshotKeyOf())
    persistSnapshot()
  }
  void loadState()
})

onBeforeUnmount(() => {
  mounted = false
  invalidateOperations()
})
</script>
