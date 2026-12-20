<template>
  <div class="flex min-w-0 flex-col gap-[8px]" data-testid="import-prepare-card">
    <template v-if="!readonly">
      <div
          class="rounded-[8px] border border-solid border-[#eef0f3] bg-white px-[10px] py-[7px] text-[12.6px] leading-[1.6] text-[#1f2328]"
          data-testid="import-prepare-defs"
      >
        <div class="text-[12px] text-[#8b949e]">{{ t('ai.importPrepare.selectedDefs') }}</div>
        <div class="break-words">{{ defsLabel }}</div>
      </div>
      <div
          v-if="!isTaskActive"
          class="text-[12.2px] leading-[1.6] text-[#9a6700]"
          role="status"
          data-testid="import-prepare-stale"
      >{{ t('ai.importPrepare.taskSwitched') }}
      </div>
      <div
          v-if="missingDefCodes.length > 0"
          class="text-[12.2px] leading-[1.6] text-[#9a6700]"
          data-testid="import-prepare-missing"
      >{{ t('ai.importPrepare.missingUploads', { codes: join(missingDefCodes, '、') }) }}
      </div>
      <div
          v-else-if="isAllUploaded"
          class="text-[12.2px] leading-[1.6] text-[#1a7f37]"
          data-testid="import-prepare-all-uploaded"
      >{{ t('ai.importPrepare.allUploaded') }}
      </div>

      <div class="flex flex-wrap items-center gap-[8px]">
        <button
            type="button"
            class="min-h-[32px] rounded-[8px] border border-solid border-[#8b949e] bg-white px-[11px] text-[12.5px] text-[#57606a] disabled:opacity-50"
            :disabled="busy !== null || defCodes.length === 0 || !isTaskActive"
            data-testid="import-prepare-template"
            @click="downloadTemplate"
        >{{ busy === 'templates' ? t('ai.importPrepare.downloading') : t('ai.importPrepare.template') }}
        </button>
        <div v-if="isMultiDef" class="flex items-center gap-[6px]" data-testid="import-prepare-modes">
          <button
              type="button"
              class="min-h-[32px] rounded-[8px] border border-solid px-[11px] text-[12.5px]"
              :class="mode === 'EXCEL' ? 'border-[#2563eb] bg-[#eff6ff] text-[#1d4ed8]' : 'border-[#e3e6ea] bg-white text-[#57606a]'"
              :disabled="busy !== null || !isTaskActive"
              data-testid="import-prepare-mode-EXCEL"
              @click="setMode('EXCEL')"
          >{{ t('ai.importPrepare.modeExcel') }}
          </button>
          <button
              type="button"
              class="min-h-[32px] rounded-[8px] border border-solid px-[11px] text-[12.5px]"
              :class="mode === 'ZIP' ? 'border-[#2563eb] bg-[#eff6ff] text-[#1d4ed8]' : 'border-[#e3e6ea] bg-white text-[#57606a]'"
              :disabled="busy !== null || !isTaskActive"
              data-testid="import-prepare-mode-ZIP"
              @click="setMode('ZIP')"
          >{{ t('ai.importPrepare.modeZip') }}
          </button>
        </div>
      </div>

      <label class="flex flex-col gap-[4px] text-[12.4px] text-[#57606a]">
        <span>{{ filePickerLabel }}</span>
        <input
            ref="fileInputRef"
            type="file"
            class="text-[12.2px]"
            :accept="accept"
            :multiple="isExcelMulti"
            :disabled="busy !== null || businessWriteBlocked || !isTaskActive"
            data-testid="import-prepare-file"
            @change="onFilesPicked"
        >
      </label>

      <div
          v-if="busy === 'upload'"
          class="text-[12.2px] text-[#57606a]"
          data-testid="import-prepare-uploading"
      >{{ t('ai.importPrepare.uploading') }}
      </div>
      <div
          v-if="isTaskActive && filesState === 'loading'"
          class="text-[12.2px] text-[#57606a]"
          data-testid="import-prepare-reconciling"
      >{{ t('ai.importPrepare.reconciling') }}
      </div>
      <div
          v-if="isTaskActive && filesState === 'unknown'"
          class="text-[12.2px] leading-[1.6] text-[#c0392b]"
          role="alert"
          data-testid="import-prepare-unknown"
      >{{ t('ai.importPrepare.reconcileUnknown') }}
      </div>
      <div
          v-for="failure in uploadFailures"
          :key="failure.name"
          class="text-[12.2px] leading-[1.6] text-[#c0392b]"
          data-testid="import-prepare-upload-failure"
      >{{ uploadFailureText(failure) }}
      </div>
      <div
          v-for="message in invalidFileMessages"
          :key="message"
          class="text-[12.2px] leading-[1.6] text-[#c0392b]"
          data-testid="import-prepare-file-error"
      >{{ message }}
      </div>
      <div
          v-if="unmatchedFiles.length > 0"
          class="text-[12.2px] leading-[1.6] text-[#9a6700]"
          data-testid="import-prepare-unmatched"
      >{{ t('ai.importPrepare.unmatchedFiles', { names: join(unmatchedFiles, '、') }) }}
      </div>
      <div v-if="isTaskActive && uploadedFiles.length > 0" class="text-[12.2px] leading-[1.6] text-[#57606a]" data-testid="import-prepare-files">
        <div class="text-[12px] text-[#8b949e]">{{ t('ai.importPrepare.fileList') }}</div>
        <div v-for="file in uploadedFiles" :key="`${file.defCode}:${file.fileName ?? ''}`" class="break-words">
          {{ file.defCode }} · {{ file.fileName ?? '' }}
        </div>
      </div>
      <p
          v-if="visibleError"
          class="text-[12.5px] text-[#c0392b]"
          role="alert"
          data-testid="import-prepare-error"
      >{{ visibleError }}
      </p>
      <div class="flex justify-end gap-[8px]">
        <button
            type="button"
            class="min-h-[34px] rounded-[8px] border border-solid border-[#8b949e] bg-white px-[13px] text-[12.6px] text-[#57606a] disabled:opacity-50"
            :disabled="busy === 'submit' || !isTaskActive"
            data-testid="import-prepare-cancel"
            @click="cancel"
        >{{ t('ai.importPrepare.cancel') }}
        </button>
        <button
            type="button"
            class="min-h-[34px] rounded-[8px] bg-[#2563eb] px-[13px] text-[12.6px] font-semibold text-white disabled:bg-[#8b949e] disabled:font-normal"
            :disabled="!canSubmit"
            :aria-busy="busy === 'submit'"
            data-testid="import-prepare-submit"
            @click="submit"
        >{{ busy === 'submit' ? t('ai.importPrepare.submitting') : t('ai.importPrepare.submit') }}
        </button>
      </div>
      <div
          v-if="!canSubmit && busy === null && filesState === 'known' && missingDefCodes.length > 0"
          class="text-[11.9px] leading-[1.6] text-[#57606a]"
          data-testid="import-prepare-submit-blocked"
      >{{ t('ai.importPrepare.submitBlockedMissing') }}
      </div>
    </template>
    <div v-else class="text-[12.4px] leading-[1.6] text-[#57606a]" data-testid="import-prepare-readonly">
      <div data-testid="import-prepare-defs">{{ readonlyDefsLabel }}</div>
      <div v-if="readOnlyReasonText" class="whitespace-pre-wrap break-words">{{ readOnlyReasonText }}</div>
    </div>
  </div>
</template>

<script setup lang="ts">
import {computed, onBeforeUnmount, onMounted, ref, watch} from 'vue'
import {useI18n} from 'vue-i18n'
import {drop, head, includes, isEmpty, join, size, take, trim, uniq} from 'lodash'
import {ApiError} from '@/api/http'
import {definitionsApi} from '@/api/definitions'
import {tasksApi} from '@/api/tasks'
import {checkUploadFile, uploadExtensionOf, UPLOAD_MSG_KEYS} from '@/constants/upload'
import {useAiStore} from '@/stores/ai'
import {useWorkspaceStore} from '@/stores/workspace'
import {downloadBlob, xlsxFileName} from '@/utils/excel'
import {logCaughtError} from '@/utils/log-caught-error'
import {withTestIdentity} from '@/utils/test-identity'
import {userFacingErrorText} from '@/utils/ui-error'
import type {Task, TaskFile} from '@/types/task'

type UploadMode = 'EXCEL' | 'ZIP'
type UploadFailureState = 'failed' | 'unknown'
interface UploadFailure {
  name: string
  state: UploadFailureState
}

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
}>(), {
  defCodes: () => [],
  readonly: false,
  serverError: null,
  businessWriteBlocked: false,
  readOnlyReason: null
})

const emit = defineEmits<{
  cancel: []
}>()

const {t} = useI18n()
const ai = useAiStore()
const workspace = useWorkspaceStore()

const task = ref<Task | null>(null)
const files = ref<TaskFile[]>([])
const names = ref<Record<string, string>>({})
const filesState = ref<'loading' | 'known' | 'unknown'>('loading')
const mode = ref<UploadMode>('EXCEL')
const busy = ref<'templates' | 'upload' | 'submit' | null>(null)
const uploadFailures = ref<UploadFailure[]>([])
const invalidFileMessages = ref<string[]>([])
const unmatchedFiles = ref<string[]>([])
const loadError = ref('')
const downloadError = ref('')
const submitError = ref('')
const fileInputRef = ref<HTMLInputElement | null>(null)

let mounted = false
/** 代次：切任务 / 换模式 / 重新选文件 / 卸载 / 新操作都会推进，旧代次的 await 结果一律丢弃。 */
let generation = 0
/** 当前唯一在途操作 token；新操作直接替换它（旧操作随即作废）。 */
let operationToken: object | null = null

interface OperationOwner {
  token: object
  key: string
  taskId: string
  workspaceTaskId: string | null
}

function ownerKey(): string {
  return `${ai.sessionId}|${ai.activeRunId ?? ''}|${props.toolCallId}|${props.taskId}|${generation}`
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

function invalidateOperations(): void {
  generation += 1
  operationToken = null
}

/** 已选配置：任务条目（权威）优先，未读到任务时回落到宿主 pending 携带的编码。 */
const defCodes = computed<string[]>(() => {
  const items = task.value?.items
  if (Array.isArray(items) && items.length > 0) {
    return uniq(items.map((item) => trim(String(item.defCode ?? ''))).filter((code) => code !== ''))
  }
  return uniq(props.defCodes.map((code) => trim(String(code))).filter((code) => code !== ''))
})

/** 当前工作区仍绑定这张卡所属任务：切到别的任务后旧卡不得再发起任何操作。 */
const isTaskActive = computed(() => workspace.taskId !== null && String(workspace.taskId) === props.taskId)

const isMultiDef = computed(() => size(defCodes.value) > 1)
const isExcelMulti = computed(() => mode.value === 'EXCEL' && isMultiDef.value)
const accept = computed(() => mode.value === 'ZIP' ? '.zip' : '.xlsx')

const uploadedDefCodes = computed<string[]>(() => uniq(files.value
  .filter((file) => file.fileType === 'UPLOAD' && trim(String(file.defCode ?? '')) !== '')
  .map((file) => trim(String(file.defCode ?? '')))))

const uploadedFiles = computed(() => files.value.filter((file) => file.fileType === 'UPLOAD'))

const missingDefCodes = computed(() => {
  // 只有权威对账成功（known）且任务仍绑定才谈得上“缺少已上传文件”；loading / unknown 是结局未定，
  // 不得写成“未上传/缺失”（PLAN §4.3 对账失败保持“结果未知”）。
  if (!isTaskActive.value || filesState.value !== 'known') {
    return []
  }
  return defCodes.value.filter((code) => !includes(uploadedDefCodes.value, code))
})

const defsLabel = computed(() => {
  if (defCodes.value.length > 0) {
    return join(defCodes.value.map((code) => {
      const name = names.value[code]
      return name ? `${code}（${name}）` : code
    }), '、')
  }
  if (!isTaskActive.value) {
    return t('ai.importPrepare.defsFromTaskRecord')
  }
  if (filesState.value === 'loading') {
    return t('ai.importPrepare.loadingDefs')
  }
  return t('ai.importPrepare.noDefs')
})

/** “全部已上传”必须同时满足：任务仍激活、对账 known、已选非空且无缺失（互斥于 missing）。 */
const isAllUploaded = computed(() => isTaskActive.value && filesState.value === 'known'
  && defCodes.value.length > 0 && missingDefCodes.value.length === 0)

/**
 * 只读卡（已决 / 会话过期 / 历史恢复）不读取当前任务：参数只带 taskId 时配置项不可知，
 * 必须给中性准确的“以任务记录为准”，不得冒充“尚未选择配置项”，也不为该历史卡误加载当前任务。
 */
const readonlyDefsLabel = computed(() => defCodes.value.length > 0
  ? defsLabel.value
  : t('ai.importPrepare.defsFromTaskRecord'))

const filePickerLabel = computed(() => {
  if (mode.value === 'ZIP') {
    return t('ai.importPrepare.chooseZip')
  }
  return isMultiDef.value ? t('ai.importPrepare.chooseExcelMultiple') : t('ai.importPrepare.chooseExcelSingle')
})

const visibleError = computed(() => submitError.value || downloadError.value || props.serverError || loadError.value)

const canSubmit = computed(() => !props.readonly && !props.businessWriteBlocked && isTaskActive.value
  && busy.value === null && filesState.value === 'known'
  && defCodes.value.length > 0 && missingDefCodes.value.length === 0)

const readOnlyReasonText = computed(() => props.readOnlyReason ?? '')

function uploadFailureText(failure: UploadFailure): string {
  return failure.state === 'failed'
    ? t('ai.importPrepare.uploadFailed', { name: failure.name })
    : t('ai.importPrepare.uploadUnknown', { name: failure.name })
}

function applyFiles(next: TaskFile[]): void {
  files.value = Array.isArray(next) ? next : []
  filesState.value = 'known'
  loadError.value = ''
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
    // 只读卡面（已决 / 会话过期）：不做任何读取，只展示已知参数与只读原因。
    filesState.value = 'known'
    return
  }
  if (!isTaskActive.value) {
    // 非激活卡（workspace 已切到别的任务或未绑定）：不读取当前任务/文件/定义，
    // 也不保留旧任务文件；只展示 stale 提示，等待任务切回后再按权威结果重载。
    task.value = null
    files.value = []
    filesState.value = 'unknown'
    loadError.value = ''
    return
  }
  const owner = beginOperation()
  filesState.value = 'loading'
  loadError.value = ''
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
    loadError.value = t('ai.importPrepare.loadFailed')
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
    loadError.value = ''
  }
}

async function downloadTemplate(): Promise<void> {
  if (props.readonly || busy.value !== null || isEmpty(defCodes.value) || !isTaskActive.value) {
    return
  }
  const codes = [...defCodes.value]
  const owner = beginOperation()
  busy.value = 'templates'
  downloadError.value = ''
  const taskId = props.taskId
  try {
    const blob = await tasksApi.downloadTemplates(taskId, codes)
    if (!isCurrent(owner)) {
      return
    }
    const name = size(codes) === 1
      ? xlsxFileName(head(codes) ?? '', names.value[head(codes) ?? ''] ?? '')
      : `templates-${taskId}.zip`
    downloadBlob(blob, name)
  } catch (error) {
    if (!isCurrent(owner)) {
      return
    }
    logCaughtError(error, 'ImportPrepareCard:template')
    downloadError.value = t('ai.importPrepare.downloadFailed')
  } finally {
    if (isCurrent(owner)) {
      busy.value = null
    }
  }
}

function setMode(next: UploadMode): void {
  if (busy.value !== null || mode.value === next || !isTaskActive.value) {
    return
  }
  // 切模式作废旧代次：在途上传/对账的回包不得再写回当前卡片；同时清空上一批的本地反馈
  invalidateOperations()
  mode.value = next
  invalidFileMessages.value = []
  uploadFailures.value = []
  unmatchedFiles.value = []
  downloadError.value = ''
  submitError.value = ''
  if (fileInputRef.value) {
    fileInputRef.value.value = ''
  }
}

function validatePicked(picked: File[]): File[] {
  const messages: string[] = []
  let accepted: File[] = []
  for (const file of picked) {
    const rejection = checkUploadFile(file)
    if (rejection) {
      messages.push(t(rejection.key, {name: rejection.name}))
      continue
    }
    const wantZip = mode.value === 'ZIP'
    const isZip = uploadExtensionOf(file.name) === '.zip'
    if (wantZip !== isZip) {
      messages.push(t(UPLOAD_MSG_KEYS.unsupportedType, {name: file.name}))
      continue
    }
    accepted.push(file)
  }
  if (mode.value === 'ZIP' || !isMultiDef.value) {
    // ZIP 与单配置 EXCEL 只接受一个文件：保留首个，其余逐个给出明确原因且不上传（不静默丢弃）。
    for (const extra of drop(accepted, 1)) {
      messages.push(t('ai.importPrepare.singleFileOnly', {name: extra.name}))
    }
    accepted = take(accepted, 1)
  }
  invalidFileMessages.value = messages
  return accepted
}

async function onFilesPicked(event: Event): Promise<void> {
  const input = event.target as HTMLInputElement | null
  const picked = Array.from(input?.files ?? [])
  if (input) {
    input.value = ''
  }
  if (props.readonly || props.businessWriteBlocked || busy.value !== null || !isTaskActive.value
      || isEmpty(picked)) {
    return
  }
  if (isEmpty(defCodes.value)) {
    invalidFileMessages.value = [t('ai.importPrepare.noDefs')]
    return
  }
  const accepted = validatePicked(picked)
  if (isEmpty(accepted)) {
    return
  }
  await uploadBatch(accepted)
}

async function uploadBatch(picked: File[]): Promise<void> {
  if (props.readonly || props.businessWriteBlocked || !isTaskActive.value) {
    return
  }
  const owner = beginOperation()
  const taskId = props.taskId
  const codes = [...defCodes.value]
  busy.value = 'upload'
  uploadFailures.value = []
  unmatchedFiles.value = []
  downloadError.value = ''
  submitError.value = ''
  const failures: UploadFailure[] = []
  try {
    for (const file of picked) {
      if (!isCurrent(owner)) {
        return
      }
      try {
        // POST /files 不在 AI 身份自动补头路径；显式传测试身份 opt-in，与两段配置上传共享同一 config。
        const result = await tasksApi.uploadFile(taskId, file, codes, withTestIdentity())
        if (!isCurrent(owner)) {
          return
        }
        // lodash 4.18.1 未提供 isNotEmpty（仅 isEmpty），按规范正向判断用 size(...) > 0，行为与 !isEmpty 等价。
        if (size(result.unmatchedFiles) > 0) {
          unmatchedFiles.value = uniq([...unmatchedFiles.value, ...(result.unmatchedFiles ?? [])])
        }
      } catch (error) {
        if (!isCurrent(owner)) {
          return
        }
        logCaughtError(error, 'ImportPrepareCard:upload')
        failures.push({name: file.name, state: failureStateOf(error)})
      }
    }
    if (!isCurrent(owner)) {
      return
    }
    uploadFailures.value = failures
    await reconcileFiles(owner)
  } finally {
    if (isCurrent(owner)) {
      busy.value = null
    }
  }
}

async function submit(): Promise<void> {
  if (!canSubmit.value || !isTaskActive.value) {
    return
  }
  const owner = beginOperation()
  busy.value = 'submit'
  submitError.value = ''
  try {
    await props.submitHandler()
  } catch (error) {
    if (!isCurrent(owner)) {
      return
    }
    submitError.value = userFacingErrorText(error, t('ai.importPrepare.submitFailed'))
  } finally {
    if (isCurrent(owner)) {
      busy.value = null
    }
  }
}

function cancel(): void {
  if (busy.value === 'submit' || !isTaskActive.value) {
    return
  }
  invalidateOperations()
  emit('cancel')
}

watch(() => props.taskId, () => {
  invalidateOperations()
  busy.value = null
  task.value = null
  files.value = []
  uploadFailures.value = []
  unmatchedFiles.value = []
  invalidFileMessages.value = []
  void loadState()
})

watch(() => props.toolCallId, () => {
  invalidateOperations()
  busy.value = null
  void loadState()
})

watch(() => workspace.taskId, (current, previous) => {
  if (current === previous) {
    return
  }
  if (current !== null && String(current) === props.taskId) {
    // 切回本任务：清空上一批反馈并重新 loadState（加载中禁用提交，完成后按 getTask/getFiles
    // 权威结果恢复配置/文件/缺失，不能停留在 unknown 或“尚未选择配置项”）。
    if (props.readonly) {
      return
    }
    invalidateOperations()
    busy.value = null
    uploadFailures.value = []
    unmatchedFiles.value = []
    invalidFileMessages.value = []
    downloadError.value = ''
    submitError.value = ''
    loadError.value = ''
    void loadState()
    return
  }
  // 切任务：在途模板/上传/对账一律作废，并清空旧任务/文件与本地反馈；
  // 旧卡此后对所有新上传/模板/提交入口统一禁止（isTaskActive=false）。
  invalidateOperations()
  busy.value = null
  task.value = null
  files.value = []
  uploadFailures.value = []
  unmatchedFiles.value = []
  invalidFileMessages.value = []
  downloadError.value = ''
  submitError.value = ''
  loadError.value = ''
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
