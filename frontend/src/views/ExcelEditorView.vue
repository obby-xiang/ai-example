<template>
  <div class="excel-editor-view" data-testid="excel-editor-view">
    <div class="flex items-start justify-between gap-3 mb-3">
      <div>
        <h2 class="text-base font-medium">{{ t('views.excelEditor.title') }}</h2>
        <div v-if="task" class="text-xs text-[#909399]">
          {{ t('views.excelEditor.taskHeading', {id: task.id, title: task.title}) }}<span v-if="activeDefCode"> · {{ t('views.excelEditor.defLabel', {name: defName(activeDefCode), code: activeDefCode}) }}</span>
        </div>
      </div>
      <div class="flex items-center gap-2">
        <el-tag v-if="activeDirty" size="small" type="warning">{{ t('views.excelEditor.unsaved') }}</el-tag>
        <el-button
            size="small"
            type="primary"
            :loading="saving"
            :disabled="!canSaveActive"
            @click="saveDraft"
        >{{ t('views.import.saveDraft') }}</el-button>
      </div>
    </div>

    <el-alert
        v-if="rootError"
        type="error"
        :closable="false"
        show-icon
        class="mb-3"
        :title="rootError"
    />

    <el-alert
        v-if="activeMissingUpload"
        type="warning"
        :closable="false"
        show-icon
        class="mb-3"
        data-testid="excel-editor-missing-upload"
        :title="missingUploadMessage"
    />

    <el-alert
        v-if="activeLoadError"
        type="error"
        :closable="false"
        show-icon
        class="mb-3"
        :title="activeLoadError"
    >
      <el-button size="small" type="primary" class="mt-2" @click="reloadActive">{{ t('views.excelEditor.retryLoad') }}</el-button>
    </el-alert>

    <div v-if="selectedCodes.length > 0" class="flex gap-4 items-start">
      <div class="flex flex-col gap-1 w-[260px] shrink-0" role="tablist" :aria-label="t('views.excelEditor.selectedTabsAria')">
        <button
            v-for="code in selectedCodes"
            :key="code"
            type="button"
            role="tab"
            class="excel-editor-tab flex items-center justify-between gap-2 px-3 py-2 rounded border text-left text-sm"
            :class="activeDefCode === code
              ? 'border-[#409eff] bg-[#ecf5ff] text-[#409eff]'
              : 'border-[#e4e7ed] bg-white text-[#303133]'"
            :aria-selected="activeDefCode === code ? 'true' : 'false'"
            :data-def-code="code"
            :disabled="switching || loading || saving"
            @click="switchTo(code)"
        >
          <span class="truncate">{{ t('views.excelEditor.defLabel', {name: defName(code), code}) }}</span>
          <span class="flex items-center gap-1 shrink-0">
            <el-tag v-if="uploadStates[code] === 'ready'" size="small" type="success">{{ t('views.import.uploaded') }}</el-tag>
            <el-tag v-if="dirtyDefs.has(code)" size="small" type="warning">{{ t('views.excelEditor.unsaved') }}</el-tag>
          </span>
        </button>
      </div>

      <div class="flex-1 min-w-0">
        <div v-if="activeLoading" class="mb-2 text-xs text-[#909399]">{{ t('sheet.engineLoading') }}</div>
        <SpreadGrid
            v-if="shouldRenderGrid"
            :key="`${taskId ?? ''}:${activeDefCode}`"
            :ref="setGridRef"
            height="520px"
            :read-only="gridReadOnly"
            :def-code="activeDefCode"
            :sheet-name="defName(activeDefCode)"
            @data-changed="onGridChanged"
        />
        <el-empty v-if="!activeDefCode && !loading" :description="t('views.excelEditor.selectDef')" :image-size="60"/>
      </div>
    </div>

    <el-empty v-else-if="!loading && !rootError" :description="t('views.excelEditor.noSelectedDefs')" :image-size="60"/>
  </div>
</template>

<script setup lang="ts">
import {computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch} from 'vue'
import {useI18n} from 'vue-i18n'
import {onBeforeRouteLeave, useRoute, useRouter} from 'vue-router'
import {ElMessage} from 'element-plus'
import {head, isEmpty, join, size, trim} from 'lodash'
import SpreadGrid from '@/components/SpreadGrid.vue'
import {ApiError} from '@/api/http'
import {definitionsApi} from '@/api/definitions'
import {tasksApi} from '@/api/tasks'
import {excelIssueText, type ExcelRowIssue} from '@/utils/excel'
import {toTaskIdText} from '@/utils/task-id'
import {withTestIdentity} from '@/utils/test-identity'
import {logCaughtError} from '@/utils/log-caught-error'
import {userFacingErrorText} from '@/utils/ui-error'
import type {SheetAdapter} from '@/utils/sheet-tools'
import type {ConfigDefinition, ConfigField} from '@/types/definition'
import type {Task} from '@/types/task'

interface GridApi {
  loadFromXlsx(blob: Blob, fields: readonly ConfigField[]): Promise<{missingHeaders: string[]}>

  rebindActiveSheetEvents(): void

  toXlsxBlob(): Promise<Blob>

  validateLocal(): ExcelRowIssue[]

  getSheetAdapter(): SheetAdapter
}

type UploadState = 'loading' | 'ready' | 'missing' | 'error'

interface SaveOutcome {
  ok: boolean
  reason?: string
}

const {t} = useI18n()
const route = useRoute()
const router = useRouter()

const taskId = ref<string | null>(null)
const requestedDefCode = ref('')
const task = ref<Task | null>(null)
const defs = ref<ConfigDefinition[]>([])
const selectedCodes = ref<string[]>([])
const activeDefCode = ref('')
const loading = ref(true)
const switching = ref(false)
const saving = ref(false)
const rootError = ref<string | null>(null)
const uploadStates = reactive<Record<string, UploadState>>({})
const loadErrors = reactive<Record<string, string>>({})
const dirtyDefs = reactive(new Set<string>())
const gridRef = ref<GridApi | null>(null)

/** 任务/页面代次：换任务或卸载即递增，在途的保存/切换不得回写新一代状态。 */
let taskGeneration = 0
let routeToken = 0
let loadToken = 0
let switchingToken = 0
let savingToken = 0
let gridEditSequence = 0

function readRequestedDefCode(): string {
  const raw = route.query.defCode
  const value = Array.isArray(raw) ? head(raw) : raw
  return trim(String(value ?? ''))
}

function defOf(code: string): ConfigDefinition | null {
  return defs.value.find((item) => item.code === code) ?? null
}

function defName(code: string): string {
  return defOf(code)?.name ?? code
}

function hasUsableFields(code: string): boolean {
  const def = defOf(code)
  return def !== null && !isEmpty(def.fields)
}

function fieldsProblem(code: string): string {
  return t('views.excelEditor.fieldsUnavailable', {code})
}

function isMissingUploadError(error: unknown): boolean {
  return error instanceof ApiError && error.status === 404
}

function revertRouteToBound(): void {
  if (taskId.value === null) {
    return
  }
  const defCode = activeDefCode.value || requestedDefCode.value
  void router.replace({
    name: 'excel-editor',
    query: defCode === '' ? {taskId: taskId.value} : {taskId: taskId.value, defCode}
  })
}

function syncRouteToActive(defCode: string): void {
  if (taskId.value === null || defCode === '') {
    return
  }
  if (toTaskIdText(route.query.taskId) === taskId.value && readRequestedDefCode() === defCode) {
    return
  }
  void router.replace({
    name: 'excel-editor',
    query: {taskId: taskId.value, defCode}
  })
}

function setGridRef(el: unknown): void {
  gridRef.value = el ? (el as GridApi) : null
}

function gridContentVersion(grid: GridApi | null = gridRef.value): number | null {
  if (!grid) {
    return null
  }
  try {
    const version = grid.getSheetAdapter().contentVersion?.()
    return typeof version === 'number' ? version : null
  } catch (error) {
    logCaughtError(error, 'views/ExcelEditorView.vue:contentVersion')
    return null
  }
}

const missingUploadMessage = computed(() => t('views.excelEditor.missingUpload'))

const activeDirty = computed(() => activeDefCode.value !== '' && dirtyDefs.has(activeDefCode.value))

const activeMissingUpload = computed(
    () => activeDefCode.value !== '' && uploadStates[activeDefCode.value] === 'missing'
)

const activeLoadError = computed(
    () => activeDefCode.value === '' ? '' : (loadErrors[activeDefCode.value] ?? '')
)

const activeLoading = computed(
    () => switching.value || loading.value
        || (activeDefCode.value !== '' && uploadStates[activeDefCode.value] === 'loading')
)

const shouldRenderGrid = computed(() => {
  const code = activeDefCode.value
  if (code === '') {
    return false
  }
  const state = uploadStates[code]
  if (state === 'missing' || state === 'error') {
    return false
  }
  return hasUsableFields(code)
})

const canSaveActive = computed(
    () => activeDirty.value
        && activeDefCode.value !== ''
        && uploadStates[activeDefCode.value] === 'ready'
        && !saving.value
        && !switching.value
        && !loading.value
)

const gridReadOnly = computed(
    () => saving.value || switching.value || loading.value
        || activeDefCode.value === ''
        || uploadStates[activeDefCode.value] !== 'ready'
)

function clearTaskScopedState(): void {
  for (const code of [...dirtyDefs]) {
    dirtyDefs.delete(code)
  }
  for (const code of Object.keys(uploadStates)) {
    delete uploadStates[code]
  }
  for (const code of Object.keys(loadErrors)) {
    delete loadErrors[code]
  }
}

function onGridChanged(): void {
  gridEditSequence += 1
  const code = activeDefCode.value
  if (code !== '') {
    dirtyDefs.add(code)
  }
}

async function loadActive(generation: number, code: string): Promise<void> {
  const forTask = taskId.value
  if (forTask === null || code === '') {
    return
  }
  const token = ++loadToken
  const isCurrentLoad = (): boolean =>
      token === loadToken
      && generation === taskGeneration
      && taskId.value === forTask
      && activeDefCode.value === code
  if (!isCurrentLoad()) {
    return
  }
  const editSequenceBeforeLoad = gridEditSequence
  if (!hasUsableFields(code)) {
    uploadStates[code] = 'error'
    loadErrors[code] = fieldsProblem(code)
    ElMessage.warning(loadErrors[code])
    return
  }
  uploadStates[code] = 'loading'
  delete loadErrors[code]
  await nextTick()
  if (!isCurrentLoad()) {
    return
  }
  const grid = gridRef.value
  if (!grid) {
    uploadStates[code] = 'error'
    loadErrors[code] = t('views.excelEditor.gridNotReady')
    return
  }
  let blob: Blob
  try {
    blob = await tasksApi.downloadUploadFile(forTask, code, withTestIdentity())
  } catch (error) {
    if (!isCurrentLoad()) {
      return
    }
    logCaughtError(error, 'views/ExcelEditorView.vue:loadUpload')
    if (isMissingUploadError(error)) {
      // 只有 404/明确缺文件才是“尚未上传 UPLOAD”，禁止回退 EXPORT 或新建模板。
      uploadStates[code] = 'missing'
      delete loadErrors[code]
    } else {
      uploadStates[code] = 'error'
      const message = userFacingErrorText(error, t('views.excelEditor.uploadReadFailed'))
      loadErrors[code] = message
      ElMessage.error(message)
    }
    return
  }
  if (!isCurrentLoad()) {
    return
  }
  try {
    const {missingHeaders} = await grid.loadFromXlsx(blob, defOf(code)?.fields ?? [])
    if (!isCurrentLoad()) {
      return
    }
    grid.rebindActiveSheetEvents()
    if (!isEmpty(missingHeaders)) {
      ElMessage.warning(t('views.import.msg.missingHeaders', {code, headers: join(missingHeaders, ', ')}))
    }
    uploadStates[code] = 'ready'
    delete loadErrors[code]
    if (gridEditSequence === editSequenceBeforeLoad) {
      dirtyDefs.delete(code)
    }
  } catch (error) {
    if (!isCurrentLoad()) {
      return
    }
    logCaughtError(error, 'views/ExcelEditorView.vue:loadGrid')
    uploadStates[code] = 'error'
    const message = userFacingErrorText(error, t('views.import.msg.editorLoadFailed', {code}))
    loadErrors[code] = message
    ElMessage.error(message)
  }
}

async function reloadActive(): Promise<void> {
  if (switching.value || loading.value || saving.value) {
    return
  }
  const generation = taskGeneration
  const code = activeDefCode.value
  if (code === '') {
    return
  }
  const token = ++switchingToken
  switching.value = true
  try {
    await loadActive(generation, code)
  } finally {
    if (switchingToken === token) {
      switching.value = false
    }
  }
}

async function initializeFromRoute(): Promise<void> {
  const token = ++routeToken
  const generation = ++taskGeneration
  loadToken += 1
  switchingToken += 1
  switching.value = false
  const targetTaskId = toTaskIdText(route.query.taskId)
  const targetDefCode = readRequestedDefCode()
  const hasBoundTask = taskId.value !== null
  loading.value = true
  rootError.value = null
  try {
    if (targetTaskId === null || targetDefCode === '') {
      const message = targetTaskId === null
          ? t('views.excelEditor.missingTaskId')
          : t('views.excelEditor.missingDefCode')
      if (hasBoundTask) {
        ElMessage.error(message)
        revertRouteToBound()
      } else {
        taskId.value = null
        rootError.value = message
      }
      return
    }
    if (hasBoundTask && targetTaskId === taskId.value && targetDefCode === requestedDefCode.value) {
      return
    }
    if (hasBoundTask && targetTaskId === taskId.value) {
      if (!selectedCodes.value.includes(targetDefCode)) {
        ElMessage.error(t('views.excelEditor.defNotSelected', {code: targetDefCode}))
        revertRouteToBound()
        return
      }
      if (dirtyDefs.size > 0) {
        const outcome = await saveCurrent(false)
        if (token !== routeToken) {
          return
        }
        if (!outcome.ok) {
          revertRouteToBound()
          return
        }
      }
      if (token !== routeToken) {
        return
      }
      requestedDefCode.value = targetDefCode
      activeDefCode.value = targetDefCode
      await nextTick()
      if (token !== routeToken) {
        return
      }
      await loadActive(generation, targetDefCode)
      return
    }
    let loadedTask: Task
    try {
      loadedTask = await tasksApi.getTask(targetTaskId, withTestIdentity())
    } catch (error) {
      if (token !== routeToken) {
        return
      }
      const message = userFacingErrorText(error, t('views.excelEditor.loadFailed'))
      if (hasBoundTask) {
        ElMessage.error(message)
        revertRouteToBound()
      } else {
        taskId.value = null
        task.value = null
        rootError.value = message
        ElMessage.error(message)
      }
      return
    }
    if (token !== routeToken) {
      return
    }
    if (loadedTask.type !== 'IMPORT') {
      const message = t('views.excelEditor.notImportTask')
      if (hasBoundTask) {
        ElMessage.error(message)
        revertRouteToBound()
      } else {
        taskId.value = null
        rootError.value = message
      }
      return
    }
    let loadedDefs: ConfigDefinition[]
    try {
      loadedDefs = await definitionsApi.listDefinitions({}, withTestIdentity())
    } catch (error) {
      if (token !== routeToken) {
        return
      }
      const message = userFacingErrorText(error, t('views.excelEditor.loadFailed'))
      if (hasBoundTask) {
        ElMessage.error(message)
        revertRouteToBound()
      } else {
        taskId.value = null
        rootError.value = message
        ElMessage.error(message)
      }
      return
    }
    if (token !== routeToken) {
      return
    }
    const codes: string[] = []
    for (const item of loadedTask.items ?? []) {
      if (!isEmpty(item.defCode) && !codes.includes(item.defCode)) {
        codes.push(item.defCode)
      }
    }
    if (!codes.includes(targetDefCode)) {
      const message = t('views.excelEditor.defNotSelected', {code: targetDefCode})
      if (hasBoundTask) {
        ElMessage.error(message)
        revertRouteToBound()
      } else {
        taskId.value = null
        task.value = null
        rootError.value = message
      }
      return
    }
    if (hasBoundTask && dirtyDefs.size > 0) {
      const outcome = await saveCurrent(false)
      if (token !== routeToken) {
        return
      }
      if (!outcome.ok) {
        revertRouteToBound()
        return
      }
    }
    if (token !== routeToken) {
      return
    }
    taskId.value = targetTaskId
    requestedDefCode.value = targetDefCode
    task.value = loadedTask
    defs.value = loadedDefs
    selectedCodes.value = codes
    clearTaskScopedState()
    activeDefCode.value = targetDefCode
    rootError.value = null
    await nextTick()
    if (token !== routeToken) {
      return
    }
    await loadActive(generation, targetDefCode)
  } finally {
    if (token === routeToken) {
      loading.value = false
    }
  }
}

async function saveCurrent(force = false): Promise<SaveOutcome> {
  if (saving.value) {
    return {ok: false, reason: t('views.excelEditor.msg.saveInProgress')}
  }
  const code = activeDefCode.value
  const forTask = taskId.value
  if (forTask === null) {
    const message = t('views.excelEditor.noTaskBound')
    ElMessage.warning(message)
    return {ok: false, reason: message}
  }
  if (code === '' || (!force && !dirtyDefs.has(code))) {
    return {ok: true}
  }
  if (uploadStates[code] !== 'ready') {
    const message = uploadStates[code] === 'missing'
        ? missingUploadMessage.value
        : t('views.excelEditor.uploadNotReady', {code})
    ElMessage.warning(message)
    return {ok: false, reason: message}
  }
  if (!hasUsableFields(code)) {
    const message = fieldsProblem(code)
    ElMessage.warning(message)
    return {ok: false, reason: message}
  }
  const grid = gridRef.value
  if (!grid) {
    const message = t('views.excelEditor.gridNotReadyToSave', {code})
    ElMessage.warning(message)
    return {ok: false, reason: message}
  }
  const generation = taskGeneration
  const token = ++savingToken
  const capturedVersion = gridContentVersion(grid)
  const capturedEditSequence = gridEditSequence
  saving.value = true
  const isCurrentSave = (): boolean =>
      generation === taskGeneration
      && forTask === taskId.value
      && activeDefCode.value === code
      && gridRef.value === grid
  try {
    // 写回顺序固定：validateLocal → toXlsxBlob → saveUploadFile。
    const issues = grid.validateLocal()
    if (!isEmpty(issues)) {
      const first = head(issues)
      const issueText = first ? excelIssueText(first, t) : ''
      ElMessage.warning(t('views.import.msg.localIssues', {
        code,
        count: size(issues),
        row: first?.rowIndex ?? '',
        reason: issueText
      }))
      const reason = t('views.import.msg.localIssuesDetail', {
        code,
        count: size(issues),
        row: first?.rowIndex ?? '',
        reason: issueText
      })
      return {ok: false, reason}
    }
    if (!isCurrentSave()) {
      return {ok: false, reason: t('views.import.msg.writeBackAbortedOnSwitch')}
    }
    let blob: Blob
    try {
      blob = await grid.toXlsxBlob()
    } catch (error) {
      logCaughtError(error, 'views/ExcelEditorView.vue:toXlsxBlob')
      const reason = userFacingErrorText(error, t('views.import.msg.draftSaveFailed'))
      ElMessage.error(reason)
      return {ok: false, reason}
    }
    if (!isCurrentSave()) {
      return {ok: false, reason: t('views.import.msg.writeBackAbortedOnSwitch')}
    }
    let payload: ArrayBuffer
    try {
      payload = await blob.arrayBuffer()
    } catch (error) {
      logCaughtError(error, 'views/ExcelEditorView.vue:blobArrayBuffer')
      const reason = userFacingErrorText(error, t('views.import.msg.draftSaveFailed'))
      ElMessage.error(reason)
      return {ok: false, reason}
    }
    if (!isCurrentSave()) {
      return {ok: false, reason: t('views.import.msg.writeBackAbortedOnSwitch')}
    }
    try {
      await tasksApi.saveUploadFile(forTask, code, payload, withTestIdentity())
    } catch (error) {
      logCaughtError(error, 'views/ExcelEditorView.vue:saveUpload')
      const reason = userFacingErrorText(error, t('views.import.msg.draftSaveFailed'))
      ElMessage.error(reason)
      return {ok: false, reason}
    }
    if (!isCurrentSave()) {
      // 保存已发出但任务代次/活动项/表格已变：不得清 dirty、不得更新活动项。
      return {ok: false, reason: t('views.import.msg.writeBackAbortedOnSwitch')}
    }
    const currentVersion = gridContentVersion(grid)
    const versionChanged = capturedVersion !== null && currentVersion !== null
        ? currentVersion !== capturedVersion
        : gridEditSequence !== capturedEditSequence
    if (versionChanged) {
      const reason = t('views.excelEditor.msg.editsChangedDuringSave')
      ElMessage.warning(reason)
      return {ok: false, reason}
    }
    dirtyDefs.delete(code)
    return {ok: true}
  } finally {
    if (savingToken === token) {
      saving.value = false
    }
  }
}

async function saveDraft(): Promise<void> {
  const outcome = await saveCurrent(true)
  if (outcome.ok) {
    ElMessage.success(t('views.import.msg.draftSaved'))
  }
}

async function switchTo(code: string): Promise<boolean> {
  if (code === activeDefCode.value) {
    return true
  }
  if (!selectedCodes.value.includes(code) || switching.value || loading.value || saving.value) {
    return false
  }
  const generation = taskGeneration
  const forTask = taskId.value
  const token = ++switchingToken
  switching.value = true
  try {
    const oldCode = activeDefCode.value
    if (oldCode !== '' && dirtyDefs.has(oldCode)) {
      const outcome = await saveCurrent(false)
      if (!outcome.ok) {
        return false
      }
      if (generation !== taskGeneration || forTask !== taskId.value || dirtyDefs.has(oldCode)) {
        return false
      }
    }
    if (generation !== taskGeneration || forTask !== taskId.value) {
      return false
    }
    requestedDefCode.value = code
    activeDefCode.value = code
    syncRouteToActive(code)
    await nextTick()
    if (generation !== taskGeneration || forTask !== taskId.value) {
      return false
    }
    await loadActive(generation, code)
    return true
  } finally {
    if (switchingToken === token) {
      switching.value = false
    }
  }
}

function handleBeforeUnload(event: BeforeUnloadEvent): string | undefined {
  if (dirtyDefs.size === 0) {
    return undefined
  }
  event.preventDefault()
  event.returnValue = ''
  return ''
}

onMounted(() => {
  window.addEventListener('beforeunload', handleBeforeUnload)
  void initializeFromRoute()
})

onBeforeUnmount(() => {
  taskGeneration += 1
  routeToken += 1
  loadToken += 1
  switchingToken += 1
  savingToken += 1
  window.removeEventListener('beforeunload', handleBeforeUnload)
})

onBeforeRouteLeave(async () => {
  if (dirtyDefs.size === 0) {
    return true
  }
  if (switching.value || loading.value || saving.value) {
    return false
  }
  const outcome = await saveCurrent(false)
  return outcome.ok
})

watch(
    () => [route.query.taskId, route.query.defCode],
    () => {
      const nextTask = toTaskIdText(route.query.taskId)
      const nextDef = readRequestedDefCode()
      if (nextTask === taskId.value && nextDef === requestedDefCode.value) {
        return
      }
      void initializeFromRoute()
    }
)
</script>
