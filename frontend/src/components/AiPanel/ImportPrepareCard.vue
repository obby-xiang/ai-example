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
            <div class="min-w-0">
              <label id="import-file-field-label" for="import-upload-file" class="sr-only">{{
                  t('ai.importPrepare.chooseFile')
                }}</label>
              <div class="flex min-w-0 flex-col gap-[4px]">
                <span
                    id="import-prepare-mode-label"
                    :class="INLINE_FIELD_LABEL"
                    data-testid="import-prepare-mode-label"
                >{{ t('ai.importPrepare.modeLabel') }}</span>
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
                  <div
                      :class="INLINE_OPTION_GROUP"
                      role="radiogroup"
                      aria-labelledby="import-prepare-mode-label"
                      data-testid="import-prepare-mode-field"
                  >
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
                  <span :class="FILE_LIST_COUNT" data-testid="import-prepare-count">{{ selectedCountText }}</span>
                </div>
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
        <p
            v-if="!isReadonlyView"
            class="mt-[8px] text-[12px] leading-[1.55] text-[#57606a]"
            data-testid="import-prepare-action-hint"
        >{{ t('ai.importPrepare.actionHint') }}</p>
        <div v-if="!isReadonlyView" class="mt-[8px] flex flex-wrap items-center justify-end gap-2">
          <button
              type="button"
              :class="GF_CANCEL"
              :disabled="cancelDisabled"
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

<script setup lang="ts">
import {computed, nextTick, onBeforeUnmount, onMounted, ref, watch} from 'vue'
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
import type {Task, TaskFile} from '@/types/task'
import type {
  ImportPrepareSubmission,
  ImportPrepareSubmissionFile
} from '@/types/ai'

type UploadMode = 'EXCEL' | 'ZIP'
type LocalStatus = 'SELECTED' | 'UPLOADING' | 'UPLOADED' | 'FAILED' | 'UNKNOWN'
type DisplayStatus = 'PENDING' | 'UPLOADING' | 'UPLOADED'
type UploadFailureState = 'failed' | 'unknown'
type LocalErrorKey = 'uploadFailed' | 'uploadUnknown' | 'invalidRequirements'
type GlobalErrorKey = 'loadFailed' | 'errorTooManyFiles' | 'errorModeMismatch' | 'errorLocalInvalid'
  | 'reconcileUnknown' | 'errorUploadFailed' | 'errorPrecheckFailed' | 'errorChooseFile'
  | 'errorMissingDefCodes'
type FileErrorKey = 'fileErrorUnsupportedType' | 'fileErrorSizeExceeded' | 'fileErrorEmptyFile'
  | 'fileErrorModeMismatch' | 'fileErrorRequirements' | 'fileErrorUploadFailed'
type UploadResult = Awaited<ReturnType<typeof tasksApi.uploadFile>>

interface LocalFile {
  localId: string
  /** 提交前只保留本组件内存里的 File；只读恢复（无本地文件）时为 null。 */
  file: File | null
  /** 来源上传文件 id（第一段上传返回）；UNKNOWN 对账与提交值身份用。 */
  uploadFileId: string | null
  name: string
  size: number | null
  status: LocalStatus
  errorKey: LocalErrorKey | null
  errorDetail: string | null
  unmatchedFiles: string[]
  coveredDefCodes: string[]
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

interface ServerOnlyUnit {
  key: string
  name: string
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
const INLINE_OPTION_GROUP = 'flex flex-none items-center gap-[6px]'
const INLINE_FIELD_LABEL = 'flex-none whitespace-nowrap text-[12.2px] text-[#57606a]'
const FORM_FIELDS_SCROLL = 'min-w-0 overflow-visible p-1'
const FORM_FIELDS_COLUMN = 'flex flex-col gap-[8px]'
const RADIO_GROUP = 'flex flex-none items-center gap-[6px]'
const RADIO_LABEL = 'inline-flex min-h-[24px] items-center gap-[5px] whitespace-nowrap text-[12.2px] text-[#57606a]'
const RADIO_INPUT = 'm-0 accent-[#2563eb]'
const TOOLBAR_ROW = 'flex flex-wrap items-center gap-x-[10px] gap-y-[4px]'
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
const FILE_LIST_COUNT = 'ml-auto flex-none whitespace-nowrap text-[12px] leading-[1.55] text-[#57606a]'
const SPINNER = 'mr-[6px] inline-block h-[11px] w-[11px] rounded-[50%] border-[1.5px] border-solid border-[rgba(255,255,255,.4)] border-t-white align-[-1px] animate-spin motion-reduce:animate-none'
const SPINNER_CANCEL = 'mr-[6px] inline-block h-[11px] w-[11px] rounded-[50%] border-[1.5px] border-solid border-[rgba(87,96,106,.35)] border-t-[#57606a] align-[-1px] animate-spin motion-reduce:animate-none'

const props = withDefaults(defineProps<{
  taskId: string
  toolCallId: string
  /** 唯一提交出口（宿主传入同一 toolCallId 的 decide/ai.confirm）；必需契约，无本地回退出口。 */
  submitHandler: (submission: ImportPrepareSubmission) => Promise<unknown>
  defCodes?: string[]
  /** 只读卡恢复用提交值（来自段上的 submittedValues 严格解析）；无快照保持中性展示。 */
  submission?: ImportPrepareSubmission | null
  readonly?: boolean
  serverError?: string | null
  businessWriteBlocked?: boolean
  /** 浏览器未收到确认响应的本地未知态：仅禁用且不允许把本次提交标成已提交。 */
  browserUnknown?: boolean
  readOnlyReason?: string | null
  readOnlyReasonTone?: 'error' | 'neutral'
}>(), {
  defCodes: () => [],
  submission: null,
  readonly: false,
  serverError: null,
  businessWriteBlocked: false,
  browserUnknown: false,
  readOnlyReason: null,
  readOnlyReasonTone: 'error'
})

const emit = defineEmits<{
  cancel: []
}>()

const {t} = useI18n()
const ai = useAiStore()
const workspace = useWorkspaceStore()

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

function submissionTaskFiles(source: ImportPrepareSubmission | null): TaskFile[] {
  if (source === null) {
    return []
  }
  return source.serverFiles.map((file, index) => ({
    id: `submission-server-${index}`,
    taskId: props.taskId,
    defCode: file.defCode,
    fileType: file.fileType,
    fileName: file.fileName,
    storageKey: file.storageKey
  }))
}

function submissionLocalFiles(source: ImportPrepareSubmission | null): LocalFile[] {
  if (source === null) {
    return []
  }
  return source.files.map((file, index) => ({
    localId: `submission-${index}`,
    file: null,
    uploadFileId: file.uploadFileId ?? file.fileId ?? null,
    name: file.fileName,
    size: file.size ?? null,
    status: 'UPLOADED' as LocalStatus,
    errorKey: null,
    errorDetail: null,
    unmatchedFiles: [],
    coveredDefCodes: [...file.coveredDefCodes]
  }))
}

const initialSubmission = props.readonly ? (props.submission ?? null) : null
const submissionRestored = ref(initialSubmission !== null)
const readonlyWithoutSnapshot = computed(() => props.readonly && !submissionRestored.value)

const task = ref<Task | null>(null)
const files = ref<TaskFile[]>(submissionTaskFiles(initialSubmission))
const names = ref<Record<string, string>>({})
const cachedDefCodes = ref<string[]>(initialSubmission ? [...initialSubmission.defCodes] : [])
const filesState = ref<'loading' | 'known' | 'unknown'>(props.readonly ? 'known' : 'loading')
const mode = ref<UploadMode>(initialSubmission?.mode ?? 'EXCEL')
const busy = ref<'templates' | 'upload' | 'submit' | null>(null)
const localFiles = ref<LocalFile[]>(submissionLocalFiles(initialSubmission))
const submitted = ref(false)
const loadFailed = ref(false)
const precheckFailed = ref(false)
const precheckErrorDetail = ref<string | null>(null)
const emptyPick = ref(false)
const downloadingFileKey = ref<string | null>(null)
const fileInputRef = ref<HTMLInputElement | null>(null)

/** 只读卡从提交值恢复：直接应用解析后的白名单快照（不读任务列表/新 API）。 */
function applySubmission(source: ImportPrepareSubmission | null): void {
  if (source === null || !props.readonly) {
    return
  }
  submissionRestored.value = true
  mode.value = source.mode
  cachedDefCodes.value = [...source.defCodes]
  files.value = submissionTaskFiles(source)
  localFiles.value = submissionLocalFiles(source)
  filesState.value = 'known'
}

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

/**
 * 服务端已有行的展示文件名：组内文件名一致且有界时取该名，否则取组身份（uploadFileId）；
 * 缺失或越界返回 null（不伪造展示名）。
 */
function serverUnitFileName(rows: TaskFile[], fallbackId: string): string | null {
  const names = uniq(rows
    .map((row) => trim(String(row.fileName ?? '')))
    .filter((name) => name !== ''))
  const candidate = size(names) === 1 ? (head(names) ?? '') : fallbackId
  if (isEmpty(candidate) || candidate.length > MAX_FILE_NAME_LENGTH) {
    return null
  }
  return candidate
}

/**
 * server-only UPLOAD 行的展示单元：ZIP 模式按来源 uploadFileId 聚合为权威组（同一上传的多个配置项行
 * 只对应一个来源包），缺 id 的行单独成组；EXCEL 模式按行展示。
 */
const serverOnlyUnits = computed<ServerOnlyUnit[]>(() => {
  const rows = serverOnlyFiles.value
  if (mode.value !== 'ZIP') {
    return rows.map((row, index) => {
      const defCode = trim(String(row.defCode ?? ''))
      const fileName = trim(String(row.fileName ?? ''))
      return {
        key: `server:${defCode}:${fileName}:${index}`,
        name: fileName !== '' ? fileName : defCode,
        downloadDefCode: defCode !== '' ? defCode : null
      }
    })
  }
  const groups = new Map<string, TaskFile[]>()
  const identities: string[] = []
  for (const row of rows) {
    const uploadFileId = trim(String(row.uploadFileId ?? ''))
    const identity = uploadFileId !== '' ? `id:${uploadFileId}` : `row:${identities.length}`
    const existing = groups.get(identity)
    if (existing === undefined) {
      groups.set(identity, [row])
      identities.push(identity)
    } else {
      existing.push(row)
    }
  }
  return identities.map((identity, index) => {
    const groupRows = groups.get(identity) ?? []
    const uploadFileId = trim(String(head(groupRows)?.uploadFileId ?? ''))
    const groupCodes = uniq(groupRows
      .map((row) => trim(String(row.defCode ?? '')))
      .filter((code) => code !== ''))
    const fileName = serverUnitFileName(groupRows, uploadFileId)
    const rowFileName = trim(String(head(groupRows)?.fileName ?? ''))
    const downloadDefCode = head(groupCodes) ?? ''
    return {
      key: `server:${uploadFileId !== '' ? uploadFileId : rowFileName}:${join(groupCodes, ',')}:${index}`,
      name: fileName ?? (rowFileName !== '' ? rowFileName : downloadDefCode),
      downloadDefCode: downloadDefCode !== '' ? downloadDefCode : null
    }
  })
})

const displayFiles = computed<DisplayFile[]>(() => {
  const serverItems: DisplayFile[] = serverOnlyUnits.value.map((unit) => ({
    key: unit.key,
    isLocal: false,
    localId: null,
    name: unit.name,
    size: null,
    status: 'UPLOADED',
    displayStatus: 'UPLOADED',
    errorKey: null,
    errorDetail: null,
    unmatchedFiles: [],
    downloadDefCode: unit.downloadDefCode
  }))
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
/** 恢复/业务阻塞、提交中、上传中、对账中（含初始核对）整卡操作统一禁用。 */
const cardOperationLocked = computed(() => props.businessWriteBlocked || props.browserUnknown || busy.value !== null
  || validation.value.uploading || downloadingFileKey.value !== null || filesState.value === 'loading')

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

const selectedCountText = computed(() => readonlyWithoutSnapshot.value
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
  || cardOperationLocked.value || !canChooseMore.value)

const modeLocked = computed(() => props.readonly || submitted.value || !isTaskActive.value
  || cardOperationLocked.value)

const canSubmit = computed(() => !props.readonly && !submitted.value && isTaskActive.value
  && !cardOperationLocked.value && filesState.value === 'known' && !isEmpty(defCodes.value)
  && displayFiles.value.length > 0
  && !validation.value.overLimit && !hasMismatch.value && !hasLocalInvalid.value
  && (missingDefCodes.value.length === 0 || validation.value.retryable))

const templateDisabled = computed(() => !isTaskActive.value || isEmpty(defCodes.value)
  || cardOperationLocked.value
  || (props.readonly && readonlyWithoutSnapshot.value && localFiles.value.length === 0))

const cancelDisabled = computed(() => props.readonly || submitted.value || !isTaskActive.value
  || cardOperationLocked.value)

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
  if (displayFiles.value.length > 0 && missingDefCodes.value.length > 0 && !validation.value.retryable
      && !validation.value.uploading && busy.value !== 'upload') {
    return 'errorMissingDefCodes'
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
  if (key === 'errorMissingDefCodes') {
    return t(`ai.importPrepare.${key}`, {codes: join(missingDefCodes.value, '、')})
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
    && !cardOperationLocked.value
}

function downloadDisabled(file: DisplayFile): boolean {
  return !isTaskActive.value || cardOperationLocked.value || file.downloadDefCode === null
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
  const matchedUploadIds = uniq(matched
    .map((file) => trim(String(file.uploadFileId ?? '')))
    .filter((uploadFileId) => uploadFileId !== ''))
  if (matchedUploadIds.length === 1) {
    item.uploadFileId = head(matchedUploadIds) ?? item.uploadFileId
  }
  for (const code of matchedCodes) {
    usedDefCodes.add(code)
  }
}

/**
 * 对账以服务端为准：本地 UNKNOWN/FAILED 行按「来源上传文件 id + 覆盖配置项」权威组收口为已上传
 * （同一上传的 UPLOAD 行共享 uploadFileId，其 defCode 集合即覆盖集合，ZIP 尤其不能靠猜剩余项）；
 * 缺少来源 id 时只按同名行匹配，服务端未确认的真正未知/失败项保持待上传与错误。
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
    const byAuthority = item.uploadFileId === null
      ? []
      : uploadFiles.filter((file) => trim(String(file.uploadFileId ?? '')) === item.uploadFileId)
    const matched = !isEmpty(byAuthority)
      ? byAuthority
      : uploadFiles.filter((file) => (
        !usedDefCodes.has(trim(String(file.defCode ?? '')))
        && trim(String(file.fileName ?? '')) === item.name
      ))
    if (!isEmpty(matched)) {
      markLocalItemUploaded(item, matched, usedDefCodes)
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
  if (chooseDisabled.value) {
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
      uploadFileId: null,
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
}

function removeFile(file: DisplayFile): void {
  if (!canRemove(file) || file.localId === null) {
    return
  }
  localFiles.value = localFiles.value.filter((item) => item.localId !== file.localId)
  precheckFailed.value = false
  precheckErrorDetail.value = null
  emptyPick.value = false
}

function setMode(next: UploadMode): void {
  if (modeLocked.value || mode.value === next) {
    return
  }
  mode.value = next
  precheckFailed.value = false
  precheckErrorDetail.value = null
  emptyPick.value = false
}

async function downloadTemplate(): Promise<void> {
  if (templateDisabled.value) {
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
  if (defCode === null || downloadDisabled(file)) {
    return
  }
  const owner = beginOperation()
  downloadingFileKey.value = file.key
  try {
    const blob = await tasksApi.downloadUploadFile(props.taskId, defCode)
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
    const file = item.file
    if (file === null) {
      item.status = 'FAILED'
      item.errorKey = 'uploadFailed'
      continue
    }
    try {
      const result = await tasksApi.uploadFile(owner.taskId, file, codes, {}, {
        onFileId: (fileId) => {
          if (isCurrent(owner)
              || (mounted && localFiles.value.includes(item) && operationToken === null)) {
            item.uploadFileId = fileId
          }
        }
      })
      if (!mounted || !localFiles.value.includes(item)) {
        return hadUploadFailure
      }
      if (!isCurrent(owner)) {
        if (operationToken === null) {
          applyUploadSuccess(item, result)
        }
        return hadUploadFailure
      }
      applyUploadSuccess(item, result)
    } catch (error) {
      if (!mounted || !localFiles.value.includes(item)) {
        return hadUploadFailure
      }
      if (!isCurrent(owner)) {
        if (operationToken === null) {
          logCaughtError(error, 'ImportPrepareCard:upload')
          applyUploadFailure(item, error)
        }
        return hadUploadFailure
      }
      logCaughtError(error, 'ImportPrepareCard:upload')
      hadUploadFailure = true
      applyUploadFailure(item, error)
    }
  }
  return hadUploadFailure
}

function applyUploadSuccess(item: LocalFile, result: UploadResult): void {
  const resultFileId = trim(String(result?.fileId ?? ''))
  if (resultFileId !== '') {
    item.uploadFileId = resultFileId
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
}

function applyUploadFailure(item: LocalFile, error: unknown): void {
  const state = failureStateOf(error)
  item.status = state === 'failed' ? 'FAILED' : 'UNKNOWN'
  item.errorKey = error instanceof ApiError && error.status === 409
    ? 'invalidRequirements'
    : (state === 'failed' ? 'uploadFailed' : 'uploadUnknown')
  item.errorDetail = backendErrorDetailOf(error)
  item.unmatchedFiles = []
}

/** 上传被只读/停止作废时立即收口为未知结局，迟到响应再按实际结果落位，避免永久停在“上传中…”。 */
function settleInterruptedUploads(): void {
  for (const item of localFiles.value) {
    if (item.status !== 'UPLOADING') {
      continue
    }
    item.status = 'UNKNOWN'
    item.errorKey = 'uploadUnknown'
    item.errorDetail = null
    item.unmatchedFiles = []
  }
}

function submissionFileTypeOf(name: string): string {
  return uploadExtensionOf(name) === '.zip' ? 'zip' : 'xlsx'
}

function serverOnlySubmissionFile(row: TaskFile): ImportPrepareSubmissionFile | null {
  const defCode = trim(String(row.defCode ?? ''))
  const fileName = trim(String(row.fileName ?? ''))
  const uploadFileId = trim(String(row.uploadFileId ?? ''))
  if (defCode === '' || fileName === '' || uploadFileId === '') {
    return null
  }
  return {
    uploadFileId,
    fileName,
    type: submissionFileTypeOf(fileName),
    coveredDefCodes: [defCode]
  }
}

/**
 * ZIP 模式的 server-only 权威候选：同一 uploadFileId 的多条 UPLOAD 行聚合为一个来源包，
 * coveredDefCodes 取组内有序去重并集；缺来源身份、混合上传组或未覆盖全部配置项返回 null（不猜测）。
 */
function serverOnlyZipSubmissionFile(): ImportPrepareSubmissionFile | null {
  const rows = serverOnlyFiles.value
  if (isEmpty(rows)) {
    return null
  }
  const uploadIds: string[] = []
  for (const row of rows) {
    const uploadFileId = trim(String(row.uploadFileId ?? ''))
    if (uploadFileId === '') {
      return null
    }
    uploadIds.push(uploadFileId)
  }
  const distinctUploadIds = uniq(uploadIds)
  const uploadFileId = head(distinctUploadIds) ?? ''
  if (size(distinctUploadIds) !== 1 || uploadFileId === '') {
    return null
  }
  const covered = uniq(rows
    .map((row) => trim(String(row.defCode ?? '')))
    .filter((code) => code !== ''))
  if (isEmpty(covered) || size(covered) !== size(defCodes.value)
      || covered.some((code) => !includes(defCodes.value, code))) {
    return null
  }
  const fileName = serverUnitFileName(rows, uploadFileId)
  if (fileName === null) {
    return null
  }
  return {
    uploadFileId,
    fileName,
    type: 'zip',
    coveredDefCodes: covered
  }
}

/**
 * 点击提交时的白名单候选：本地已上传文件 + 服务端已有 UPLOAD 行（权威元数据）。
 * 提交前不写任何存储，仅提交时随同一 /api/ai/confirm 发出；缺来源身份时返回 null（不提交假候选）。
 */
function buildSubmissionCandidate(): ImportPrepareSubmission | null {
  const submissionFiles: ImportPrepareSubmissionFile[] = []
  for (const item of localFiles.value) {
    if (item.status !== 'UPLOADED' || item.errorKey === 'invalidRequirements' || !isEmpty(item.unmatchedFiles)) {
      continue
    }
    if (item.uploadFileId === null) {
      return null
    }
    submissionFiles.push({
      uploadFileId: item.uploadFileId,
      fileName: item.name,
      ...(item.size !== null ? {size: item.size} : {}),
      type: submissionFileTypeOf(item.name),
      coveredDefCodes: [...item.coveredDefCodes]
    })
  }
  if (mode.value === 'ZIP' && !isEmpty(serverOnlyFiles.value)) {
    const zipEntry = serverOnlyZipSubmissionFile()
    if (zipEntry === null) {
      return null
    }
    submissionFiles.push(zipEntry)
  } else {
    for (const row of serverOnlyFiles.value) {
      const entry = serverOnlySubmissionFile(row)
      if (entry === null) {
        return null
      }
      submissionFiles.push(entry)
    }
  }
  const serverFiles = files.value
    .filter((file) => file.fileType === 'UPLOAD' && trim(String(file.defCode ?? '')) !== '')
    .map((file) => ({
      defCode: trim(String(file.defCode ?? '')),
      fileName: trim(String(file.fileName ?? '')),
      fileType: 'UPLOAD',
      storageKey: trim(String(file.storageKey ?? ''))
    }))
  if (isEmpty(submissionFiles) || isEmpty(serverFiles) || serverFiles.some((file) => file.storageKey === '')) {
    return null
  }
  return {mode: mode.value, defCodes: [...defCodes.value], files: submissionFiles, serverFiles}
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
    const submission = buildSubmissionCandidate()
    if (submission === null) {
      precheckFailed.value = true
      precheckErrorDetail.value = null
      return
    }
    busy.value = 'submit'
    try {
      await props.submitHandler(submission)
      await nextTick()
      if (!isCurrent(owner)) {
        return
      }
      // 网络/5xx 未知时 confirm 正常返回但并非权威受理：由宿主 prop 判定，不能凭 resolve 记已提交。
      if (props.browserUnknown) {
        precheckFailed.value = false
        precheckErrorDetail.value = null
        return
      }
      submitted.value = true
      precheckFailed.value = false
      precheckErrorDetail.value = null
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
  if (cancelDisabled.value) {
    return
  }
  invalidateOperations()
  busy.value = null
  downloadingFileKey.value = null
  emit('cancel')
}

watch(() => props.readonly, (value) => {
  if (!value) {
    return
  }
  invalidateOperations()
  busy.value = null
  downloadingFileKey.value = null
  settleInterruptedUploads()
  applySubmission(props.submission ?? null)
})

watch(() => props.submission, (value) => {
  applySubmission(value ?? null)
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
  if (props.readonly) {
    applySubmission(props.submission ?? null)
  }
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
  if (props.readonly) {
    applySubmission(props.submission ?? null)
  }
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
})

onMounted(() => {
  mounted = true
  void loadState()
})

onBeforeUnmount(() => {
  mounted = false
  invalidateOperations()
})
</script>
