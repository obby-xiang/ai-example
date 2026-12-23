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
            :disabled="isDownloadTemplateDisabled"
            @click="downloadTemplate"
        >{{ t('views.excelEditor.downloadTemplate') }}</el-button>
        <el-upload
            :auto-upload="false"
            :show-file-list="false"
            accept=".xlsx"
            :disabled="isUploadDisabled"
            :on-change="handleUpload"
        >
          <el-button
              size="small"
              :loading="uploading"
              :disabled="isUploadDisabled"
          >{{ t('views.excelEditor.uploadExcel') }}</el-button>
        </el-upload>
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
        v-if="activeDraft"
        type="info"
        :closable="false"
        show-icon
        class="mb-3"
        data-testid="excel-editor-draft-hint"
        :title="t('views.excelEditor.draftLoaded')"
    />

    <el-alert
        v-if="activeUploadReadError"
        type="error"
        :closable="false"
        show-icon
        class="mb-3"
        data-testid="excel-editor-upload-read-error"
        :title="activeUploadReadError"
    >
      <el-button
          size="small"
          type="primary"
          class="mt-2"
          :loading="uploading"
          :disabled="uploading"
          data-testid="excel-editor-upload-read-retry"
          @click="retryUploadReadBack"
      >{{ t('views.excelEditor.uploadReadbackRetry') }}</el-button>
    </el-alert>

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

    <div
        v-if="findView"
        class="mb-3 rounded border border-solid border-[#e4e7ed] bg-[#fafafa] px-3 py-2"
        data-testid="excel-find-panel"
    >
      <div class="flex items-center gap-2 text-xs text-[#606266]">
        <span data-testid="excel-find-summary">
          {{ t('views.excelEditor.findSummary', {count: findView.totalMatches, page: findView.page, pages: findView.totalPages}) }}
        </span>
        <el-button size="small" :disabled="findView.page <= 1" data-testid="excel-find-prev" @click="changeFindPage(findView.page - 1)">
          {{ t('views.excelEditor.findPrev') }}
        </el-button>
        <el-button size="small" :disabled="findView.page >= findView.totalPages" data-testid="excel-find-next" @click="changeFindPage(findView.page + 1)">
          {{ t('views.excelEditor.findNext') }}
        </el-button>
      </div>
      <div v-if="findView.totalMatches === 0" class="mt-1 text-xs text-[#909399]" data-testid="excel-find-zero">
        {{ t('views.excelEditor.findZero') }}
      </div>
      <div v-else class="mt-1 flex flex-wrap gap-1">
        <el-button
            v-for="(match, index) in findView.matches"
            :key="`${match.sheetIndex}:${match.row}:${match.col}`"
            size="small"
            text
            data-testid="excel-find-locate"
            @click="locateFindMatch(index)"
        >
          {{ t('views.excelEditor.findLocation', {sheet: match.sheetName, row: match.row + 2, col: match.col + 1}) }}
        </el-button>
      </div>
    </div>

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
            :disabled="switching || loading || saving || uploading"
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
            @active-sheet-changed="onActiveSheetChanged"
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
import {ElMessage, type UploadFile} from 'element-plus'
import {head, isEmpty, join, size, trim} from 'lodash'
import SpreadGrid from '@/components/SpreadGrid.vue'
import {ApiError} from '@/api/http'
import {definitionsApi} from '@/api/definitions'
import {tasksApi} from '@/api/tasks'
import {checkUploadFile, uploadExtensionOf} from '@/constants/upload'
import {downloadBlob, excelIssueText, xlsxFileName, type ExcelRowIssue} from '@/utils/excel'
import {toTaskIdText} from '@/utils/task-id'
import {withTestIdentity} from '@/utils/test-identity'
import {logCaughtError} from '@/utils/log-caught-error'
import {userFacingErrorText} from '@/utils/ui-error'
import type {SheetAdapter} from '@/utils/sheet-tools'
import {
  leaveExcelEditor,
  registerExcelAiTools,
  type ExcelAiHost,
  type ExcelAiSession
} from '@/utils/excel-ai-tools'
import {loadWorkbookStructureOnly} from '@/utils/excel-workbook-preflight'
import {preflightWorkbookStructure} from '@/utils/excel-data-sheets'
import type {LocalQuerySnapshot} from '@/utils/excel-ai-plans'
import {useWorkspaceStore} from '@/stores/workspace'
import type {ConfigDefinition, ConfigField} from '@/types/definition'
import type {ActiveSheetRef, ExcelRange} from '@/types/excel-ai'
import type {Task} from '@/types/task'

interface GridApi {
  loadFromXlsx(blob: Blob, fields: readonly ConfigField[]): Promise<{missingHeaders: string[]}>

  rebindActiveSheetEvents(): void

  toXlsxBlob(): Promise<Blob>

  validateLocal(): ExcelRowIssue[]

  getSheetAdapter(): SheetAdapter

  whenLoaded(): Promise<void>
}

type UploadState = 'loading' | 'ready' | 'draft' | 'missing' | 'error'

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
const uploading = ref(false)
const rootError = ref<string | null>(null)
const uploadStates = reactive<Record<string, UploadState>>({})
const loadErrors = reactive<Record<string, string>>({})
const uploadReadErrors = reactive<Record<string, string>>({})
const dirtyDefs = reactive(new Set<string>())
const gridRef = ref<GridApi | null>(null)

/** 任务/页面代次：换任务或卸载即递增，在途的保存/切换不得回写新一代状态。 */
let taskGeneration = 0
let routeToken = 0
let loadToken = 0
let switchingToken = 0
let savingToken = 0
let gridEditSequence = 0
let uploadOwner: object | null = null

const workspace = useWorkspaceStore()
let excelAiSession: ExcelAiSession | null = null
let unsubscribeExcelQuery: (() => void) | null = null

interface FindViewState {
  localQueryId: string
  totalMatches: number
  page: number
  pageSize: number
  totalPages: number
  matches: Array<{sheetName: string; sheetIndex: number; row: number; col: number}>
}

const findView = ref<FindViewState | null>(null)

function projectFindView(snapshot: LocalQuerySnapshot | null): FindViewState | null {
  if (!snapshot) {
    return null
  }
  return {
    localQueryId: snapshot.localQueryId,
    totalMatches: snapshot.totalMatches,
    page: snapshot.page,
    pageSize: snapshot.pageSize,
    totalPages: Math.max(1, Math.ceil(snapshot.totalMatches / snapshot.pageSize)),
    matches: snapshot.matches.map((match) => ({...match}))
  }
}

function changeFindPage(page: number): void {
  if (!findView.value) {
    return
  }
  excelAiSession?.showQueryPage(findView.value.localQueryId, page)
}

function locateFindMatch(index: number): void {
  if (!findView.value) {
    return
  }
  void excelAiSession?.locateQueryMatch(findView.value.localQueryId, index)
}

function excelWorkbookId(): string | null {
  if (taskId.value === null || activeDefCode.value === '') {
    return null
  }
  return `${taskId.value}:${activeDefCode.value}`
}

function enterExcelPageContext(): void {
  if (taskId.value === null) {
    return
  }
  workspace.enterPage({
    pageId: 'excel-editor',
    page: 'excel-editor',
    taskType: task.value?.type ?? null,
    step: task.value?.currentStep ?? null,
    taskId: taskId.value
  })
}

function syncExcelWorkspace(): void {
  if (taskId.value === null || activeDefCode.value === '') {
    return
  }
  workspace.setExcelWorkbookContext(excelWorkbookId(), selectedCodes.value.map((code) => ({
    workbookId: `${taskId.value}:${code}`,
    defCode: code,
    name: defName(code)
  })))
}

function clearExcelAiState(): void {
  excelAiSession?.clearState()
}

function excelAdapter(): SheetAdapter | null {
  try {
    return gridRef.value?.getSheetAdapter() ?? null
  } catch (error) {
    logCaughtError(error, 'views/ExcelEditorView.vue:excelAdapter')
    return null
  }
}

async function preflightExcelNavigation(target: {
  workbookId: string
  sheetName?: string
  sheetIndex?: number
  range?: ExcelRange
}): Promise<boolean> {
  if (target.workbookId === excelWorkbookId()) {
    const adapter = excelAdapter()
    let structure = null
    try {
      structure = adapter?.sheetStructure?.() ?? null
    } catch (error) {
      logCaughtError(error, 'views/ExcelEditorView.vue:preflightLiveStructure')
      return false
    }
    return structure !== null && preflightWorkbookStructure(structure, adapter?.activeSheetInfo?.() ?? null, target)
  }
  const generation = taskGeneration
  const structure = await loadWorkbookStructureOnly(target.workbookId, {
    generation: () => taskGeneration,
    downloadUploadFile: (targetTaskId, defCode) =>
      tasksApi.downloadUploadFile(targetTaskId, defCode, withTestIdentity()),
    downloadTemplate: (defCode) => definitionsApi.downloadTemplate(defCode, withTestIdentity()),
    isMissingUploadError,
    logError: (error, location) => logCaughtError(error, location)
  })
  if (!structure || generation !== taskGeneration) {
    return false
  }
  const activeEntry = structure.activeSheetIndex === null
    ? null
    : structure.sheets.find((sheet) => sheet.sheetIndex === structure.activeSheetIndex) ?? null
  const active: ActiveSheetRef | null = activeEntry
    ? {sheetName: activeEntry.sheetName, sheetIndex: activeEntry.sheetIndex}
    : null
  return preflightWorkbookStructure(structure, active, target)
}

function buildExcelHost(): ExcelAiHost {
  return {
    workbooks: () => selectedCodes.value.map((code) => ({
      workbookId: `${taskId.value}:${code}`,
      defCode: code,
      name: defName(code)
    })),
    currentWorkbookId: () => excelWorkbookId(),
    workbookName: (defCode) => defName(defCode),
    workbookInstanceId: () => excelAdapter()?.workbookInstanceId?.() ?? '',
    loadGeneration: () => excelAdapter()?.loadGeneration?.() ?? 0,
    contentVersion: () => excelAdapter()?.contentVersion?.() ?? 0,
    activeSheet: () => excelAdapter()?.activeSheetInfo?.() ?? null,
    structure: () => {
      try {
        return excelAdapter()?.sheetStructure?.() ?? null
      } catch (error) {
        logCaughtError(error, 'views/ExcelEditorView.vue:hostStructure')
        return null
      }
    },
    readRange: (sheet, range, target, dataRowCount) =>
      excelAdapter()?.readRange?.(sheet.sheetName, sheet.sheetIndex, range, target, dataRowCount) ?? null,
    headerMetadata: (sheet) =>
      excelAdapter()?.worksheetHeaderMetadata?.(sheet.sheetName, sheet.sheetIndex) ?? null,
    worksheetSpans: (sheet, range) =>
      excelAdapter()?.worksheetSpans?.(sheet.sheetName, sheet.sheetIndex, range) ?? null,
    worksheetDimensions: (sheet) =>
      excelAdapter()?.worksheetDimensions?.(sheet.sheetName, sheet.sheetIndex) ?? null,
    readWorksheetRange: (sheet, range, target) =>
      excelAdapter()?.readWorksheetRange?.(sheet.sheetName, sheet.sheetIndex, range, target) ?? null,
    worksheetCellKinds: (sheet, range) =>
      excelAdapter()?.worksheetCellKinds?.(sheet.sheetName, sheet.sheetIndex, range) ?? null,
    writeWorksheetCells: (sheet, updates) =>
      excelAdapter()?.writeWorksheetCells?.(sheet.sheetName, sheet.sheetIndex, updates) ?? null,
    applyWorksheetRows: (sheet, action, row, count) =>
      excelAdapter()?.applyWorksheetRows?.(sheet.sheetName, sheet.sheetIndex, action, row, count) ?? null,
    navigateToWorkbook: async (defCode) => {
      const switched = await switchTo(defCode)
      if (!switched) {
        throw new Error('workbook switch rejected')
      }
      await nextTick()
      await gridRef.value?.whenLoaded()
      syncExcelWorkspace()
    },
    preflightNavigation: (target) => preflightExcelNavigation(target),
    selectSheet: async (ref) => {
      const selected = excelAdapter()?.selectSheet?.(ref.sheetName, ref.sheetIndex) ?? false
      if (selected) {
        excelAiSession?.invalidateQueries()
      }
      return selected
    },
    selectRange: (range) => excelAdapter()?.selectRange?.(range) ?? false,
    writeCells: (updates) => excelAdapter()?.writeCells(updates) ?? {applied: [], error: new Error('grid not ready')},
    writeGuard: () => gridReadOnly.value || isReviewLocked.value || saving.value || loading.value
      || switching.value || uploading.value
  }
}

function disposeExcelAi(): void {
  unsubscribeExcelQuery?.()
  unsubscribeExcelQuery = null
  excelAiSession?.dispose()
  excelAiSession = null
  findView.value = null
}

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

const activeDirty = computed(() => activeDefCode.value !== '' && dirtyDefs.has(activeDefCode.value))

const activeDraft = computed(
    () => activeDefCode.value !== '' && uploadStates[activeDefCode.value] === 'draft'
)

const activeUploadReadError = computed(
    () => activeDefCode.value === '' ? '' : (uploadReadErrors[activeDefCode.value] ?? '')
)

const isReviewLocked = computed(
    () => task.value?.reviewStatus === 'PENDING_REVIEW' || task.value?.reviewStatus === 'APPROVED'
)

const activeLoadError = computed(
    () => activeDefCode.value === '' ? '' : (loadErrors[activeDefCode.value] ?? '')
)

const activeLoading = computed(() => {
  const state = activeDefCode.value === '' ? undefined : uploadStates[activeDefCode.value]
  return switching.value || loading.value || state === 'loading' || state === 'missing'
})

const shouldRenderGrid = computed(() => {
  const code = activeDefCode.value
  if (code === '') {
    return false
  }
  const state = uploadStates[code]
  if (state === 'error') {
    return false
  }
  return hasUsableFields(code)
})

const canSaveActive = computed(
    () => activeDirty.value
        && activeDefCode.value !== ''
        && ['ready', 'draft'].includes(uploadStates[activeDefCode.value] ?? '')
        && !saving.value
        && !switching.value
        && !loading.value
        && !uploading.value
        && !isReviewLocked.value
        && activeUploadReadError.value === ''
)

const gridReadOnly = computed(
    () => saving.value || switching.value || loading.value || uploading.value || isReviewLocked.value
        || activeDefCode.value === ''
        || !['ready', 'draft'].includes(uploadStates[activeDefCode.value] ?? '')
        || activeUploadReadError.value !== ''
)

const isDownloadTemplateDisabled = computed(
    () => activeDefCode.value === '' || loading.value || switching.value || saving.value || uploading.value
)

const isUploadDisabled = computed(
    () => loading.value || switching.value || saving.value || uploading.value || isReviewLocked.value
        || activeDefCode.value === '' || uploadStates[activeDefCode.value] === 'error'
        || activeUploadReadError.value !== ''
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
  for (const code of Object.keys(uploadReadErrors)) {
    delete uploadReadErrors[code]
  }
}

function resetUploadScope(): void {
  uploadOwner = null
  uploading.value = false
}

function onGridChanged(): void {
  gridEditSequence += 1
  const code = activeDefCode.value
  if (code !== '') {
    dirtyDefs.add(code)
  }
  excelAiSession?.invalidateQueries()
}

function onActiveSheetChanged(): void {
  excelAiSession?.invalidateQueries()
}

async function loadTemplateDraft(
    code: string,
    grid: GridApi,
    isCurrentLoad: () => boolean
): Promise<void> {
  uploadStates[code] = 'missing'
  let blob: Blob
  try {
    blob = await definitionsApi.downloadTemplate(code, withTestIdentity())
  } catch (error) {
    if (!isCurrentLoad()) {
      return
    }
    logCaughtError(error, 'views/ExcelEditorView.vue:downloadTemplate')
    uploadStates[code] = 'error'
    const message = userFacingErrorText(error, t('views.excelEditor.templateLoadFailed', {code}))
    loadErrors[code] = message
    ElMessage.error(message)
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
    clearExcelAiState()
    if (!isEmpty(missingHeaders)) {
      ElMessage.warning(t('views.import.msg.missingHeaders', {code, headers: join(missingHeaders, ', ')}))
    }
    uploadStates[code] = 'draft'
    delete loadErrors[code]
    dirtyDefs.add(code)
  } catch (error) {
    if (!isCurrentLoad()) {
      return
    }
    logCaughtError(error, 'views/ExcelEditorView.vue:loadTemplateGrid')
    uploadStates[code] = 'error'
    const message = userFacingErrorText(error, t('views.excelEditor.templateLoadFailed', {code}))
    loadErrors[code] = message
    ElMessage.error(message)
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
  clearExcelAiState()
  if (!hasUsableFields(code)) {
    uploadStates[code] = 'error'
    loadErrors[code] = fieldsProblem(code)
    ElMessage.warning(loadErrors[code])
    return
  }
  const hasPendingReadError = uploadReadErrors[code] !== undefined
  if (!hasPendingReadError) {
    uploadStates[code] = 'loading'
    delete loadErrors[code]
  }
  await nextTick()
  if (!isCurrentLoad()) {
    return
  }
  const grid = gridRef.value
  if (!grid) {
    if (hasPendingReadError) {
      uploadReadErrors[code] = t('views.excelEditor.uploadReadbackFailed')
      return
    }
    uploadStates[code] = 'error'
    loadErrors[code] = t('views.excelEditor.gridNotReady')
    return
  }
  if (hasPendingReadError) {
    await readBackUploadedFile(code, forTask, grid, isCurrentLoad)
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
      await loadTemplateDraft(code, grid, isCurrentLoad)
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
    clearExcelAiState()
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
  if (switching.value || loading.value || saving.value || uploading.value) {
    return
  }
  const generation = taskGeneration
  const code = activeDefCode.value
  if (code === '') {
    return
  }
  const token = ++switchingToken
  switching.value = true
  clearExcelAiState()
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
  resetUploadScope()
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
      if (dirtyDefs.size > 0 && !isReviewLocked.value) {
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
      clearExcelAiState()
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
    if (hasBoundTask && dirtyDefs.size > 0 && !isReviewLocked.value) {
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
    enterExcelPageContext()
    clearExcelAiState()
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
  if (isReviewLocked.value) {
    const message = t('views.excelEditor.reviewLocked')
    ElMessage.warning(message)
    return {ok: false, reason: message}
  }
  if (uploading.value) {
    const message = t('views.excelEditor.msg.uploadInProgress')
    ElMessage.warning(message)
    return {ok: false, reason: message}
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
  const uploadState = uploadStates[code]
  if (uploadState !== 'ready' && uploadState !== 'draft') {
    const message = t('views.excelEditor.uploadNotReady', {code})
    ElMessage.warning(message)
    return {ok: false, reason: message}
  }
  if (activeUploadReadError.value !== '') {
    const message = activeUploadReadError.value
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
    const isDraft = uploadState === 'draft'
    try {
      if (isDraft) {
        const file = new File([blob], `${code}.xlsx`, {
          type: blob.type || 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet'
        })
        await tasksApi.uploadFile(forTask, file, [code], withTestIdentity())
      } else {
        await tasksApi.saveUploadFile(forTask, code, payload, withTestIdentity())
      }
    } catch (error) {
      logCaughtError(error, 'views/ExcelEditorView.vue:saveUpload')
      const fallback = isDraft
          ? t('views.excelEditor.uploadFailed')
          : t('views.import.msg.draftSaveFailed')
      const reason = userFacingErrorText(error, fallback)
      ElMessage.error(reason)
      return {ok: false, reason}
    }
    if (!isCurrentSave()) {
      // 保存已发出但任务代次/活动项/表格已变：不得清 dirty、不得更新活动项。
      return {ok: false, reason: t('views.import.msg.writeBackAbortedOnSwitch')}
    }
    if (isDraft) {
      uploadStates[code] = 'ready'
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

async function downloadTemplate(): Promise<void> {
  if (isDownloadTemplateDisabled.value) {
    return
  }
  const code = activeDefCode.value
  try {
    const blob = await definitionsApi.downloadTemplate(code, withTestIdentity())
    const fileName = xlsxFileName(code, defName(code))
    downloadBlob(blob, fileName)
    ElMessage.success(t('views.import.msg.templateDownloaded', {name: fileName}))
  } catch (error) {
    logCaughtError(error, 'views/ExcelEditorView.vue:downloadTemplate')
    ElMessage.error(userFacingErrorText(error, t('views.import.msg.templateDownloadFailed')))
  }
}

async function readBackUploadedFile(
    code: string,
    forTask: string,
    grid: GridApi,
    isCurrentUpload: () => boolean
): Promise<void> {
  let blob: Blob
  try {
    blob = await tasksApi.downloadUploadFile(forTask, code, withTestIdentity())
  } catch (error) {
    if (!isCurrentUpload()) {
      return
    }
    logCaughtError(error, 'views/ExcelEditorView.vue:uploadReadBack')
    const message = t('views.excelEditor.uploadReadbackFailed')
    uploadReadErrors[code] = message
    ElMessage.error(message)
    return
  }
  if (!isCurrentUpload()) {
    return
  }
  try {
    const {missingHeaders} = await grid.loadFromXlsx(blob, defOf(code)?.fields ?? [])
    if (!isCurrentUpload()) {
      return
    }
    grid.rebindActiveSheetEvents()
    clearExcelAiState()
    if (!isEmpty(missingHeaders)) {
      ElMessage.warning(t('views.import.msg.missingHeaders', {code, headers: join(missingHeaders, ', ')}))
    }
    uploadStates[code] = 'ready'
    delete uploadReadErrors[code]
    delete loadErrors[code]
    dirtyDefs.delete(code)
  } catch (error) {
    if (!isCurrentUpload()) {
      return
    }
    logCaughtError(error, 'views/ExcelEditorView.vue:uploadReadBackGrid')
    const message = t('views.excelEditor.uploadReadbackFailed')
    uploadReadErrors[code] = message
    ElMessage.error(message)
  }
}

async function retryUploadReadBack(): Promise<void> {
  if (uploading.value || saving.value || switching.value || loading.value) {
    return
  }
  const code = activeDefCode.value
  const forTask = taskId.value
  const grid = gridRef.value
  if (forTask === null || code === '' || grid === null) {
    return
  }
  const generation = taskGeneration
  const owner = {}
  uploadOwner = owner
  uploading.value = true
  const isCurrentUpload = (): boolean =>
      generation === taskGeneration
      && forTask === taskId.value
      && activeDefCode.value === code
      && gridRef.value === grid
      && uploadOwner === owner
  try {
    await readBackUploadedFile(code, forTask, grid, isCurrentUpload)
  } finally {
    if (uploadOwner === owner) {
      uploadOwner = null
      uploading.value = false
    }
  }
}

async function uploadLocalFile(file: File): Promise<void> {
  if (isReviewLocked.value) {
    ElMessage.warning(t('views.excelEditor.reviewLocked'))
    return
  }
  if (uploading.value || saving.value || switching.value || loading.value) {
    ElMessage.warning(t('views.excelEditor.msg.uploadInProgress'))
    return
  }
  if (activeUploadReadError.value !== '') {
    ElMessage.warning(activeUploadReadError.value)
    return
  }
  const code = activeDefCode.value
  const forTask = taskId.value
  if (forTask === null || code === '') {
    ElMessage.warning(t('views.excelEditor.noTaskBound'))
    return
  }
  if (dirtyDefs.has(code)) {
    ElMessage.warning(t('views.excelEditor.uploadDirtyBlocked'))
    return
  }
  if (uploadExtensionOf(file.name) !== '.xlsx') {
    ElMessage.warning(t('views.excelEditor.msg.xlsxOnly', {name: file.name}))
    return
  }
  const rejection = checkUploadFile(file)
  if (rejection !== null) {
    ElMessage.warning(t(rejection.key, {name: rejection.name}))
    return
  }
  const grid = gridRef.value
  if (grid === null || !shouldRenderGrid.value || uploadStates[code] !== 'ready') {
    ElMessage.warning(t('views.excelEditor.gridNotReady'))
    return
  }
  const generation = taskGeneration
  const owner = {}
  uploadOwner = owner
  uploading.value = true
  delete uploadReadErrors[code]
  const isCurrentUpload = (): boolean =>
      generation === taskGeneration
      && forTask === taskId.value
      && activeDefCode.value === code
      && gridRef.value === grid
      && uploadOwner === owner
  try {
    const wrapped = new File([file], `${code}.xlsx`, {
      type: file.type || 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet'
    })
    try {
      await tasksApi.uploadFile(forTask, wrapped, [code], withTestIdentity())
    } catch (error) {
      logCaughtError(error, 'views/ExcelEditorView.vue:uploadFile')
      if (isCurrentUpload()) {
        ElMessage.error(userFacingErrorText(error, t('views.excelEditor.uploadFailed')))
      }
      return
    }
    if (!isCurrentUpload()) {
      return
    }
    await readBackUploadedFile(code, forTask, grid, isCurrentUpload)
  } finally {
    if (uploadOwner === owner) {
      uploadOwner = null
      uploading.value = false
    }
  }
}

async function handleUpload(uploadFile: UploadFile): Promise<void> {
  const file = uploadFile.raw
  if (file === undefined) {
    return
  }
  await uploadLocalFile(file)
}

async function switchTo(code: string): Promise<boolean> {
  if (code === activeDefCode.value) {
    return true
  }
  if (!selectedCodes.value.includes(code) || switching.value || loading.value || saving.value || uploading.value) {
    return false
  }
  const generation = taskGeneration
  const forTask = taskId.value
  const token = ++switchingToken
  switching.value = true
  try {
    const oldCode = activeDefCode.value
    if (oldCode !== '' && dirtyDefs.has(oldCode) && !isReviewLocked.value) {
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
    clearExcelAiState()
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
  if (isReviewLocked.value || (dirtyDefs.size === 0 && !uploading.value)) {
    return undefined
  }
  event.preventDefault()
  event.returnValue = ''
  return ''
}

onMounted(() => {
  window.addEventListener('beforeunload', handleBeforeUnload)
  excelAiSession = registerExcelAiTools(buildExcelHost())
  unsubscribeExcelQuery = excelAiSession.subscribeQuery((snapshot) => {
    findView.value = projectFindView(snapshot)
  })
  void initializeFromRoute()
})

onBeforeUnmount(() => {
  taskGeneration += 1
  routeToken += 1
  loadToken += 1
  switchingToken += 1
  savingToken += 1
  disposeExcelAi()
  resetUploadScope()
  if (workspace.pageId === 'excel-editor') {
    workspace.clearExcelWorkbookContext()
  }
  window.removeEventListener('beforeunload', handleBeforeUnload)
})

onBeforeRouteLeave(async () => leaveExcelEditor({
  uploading: uploading.value,
  locked: isReviewLocked.value,
  dirty: dirtyDefs.size > 0,
  busy: switching.value || loading.value || saving.value,
  save: async () => (await saveCurrent(false)).ok
}, disposeExcelAi))

watch(
    () => [taskId.value, activeDefCode.value, selectedCodes.value.join(','), defs.value.length],
    () => syncExcelWorkspace()
)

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
