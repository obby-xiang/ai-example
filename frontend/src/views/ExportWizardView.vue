<template>
  <TaskWizard
      :title="t('views.export.title')"
      :subtitle="taskSubtitle"
      :steps="WIZARD_STEPS"
      :active-index="stepIndex"
      :step-statuses="stepStatuses"
      :read-only="isReadOnly"
      :task-status="task?.status ?? null"
      :prev-disabled="stepIndex === 0"
      :show-prev="!isReadOnly"
      :show-next="!isReadOnly && stepIndex < 1"
      :next-loading="persisting"
      @prev="goStep(stepIndex - 1)"
      @next="nextStep"
      @step-click="viewStep"
  >
    <!-- ============ 第 1 步：选择配置 ============ -->
    <div v-show="stepIndex === 0">
      <el-alert
          v-if="!taskId"
          type="warning"
          :closable="false"
          show-icon
          :title="t('views.export.noTask')"
          :description="t('views.export.noTaskDesc')"
          class="mb-3"
      >
        <el-button size="small" type="primary" :loading="creatingTask" class="mt-2" @click="createAndBindTask">
          {{ t('views.export.createAndEnter') }}
        </el-button>
      </el-alert>
      <div ref="aiExportSelectDefsRef">
        <DefSelector v-model="selectedDefs" :defs="defs" :loading="defsLoading" :disabled="isReadOnly"
                     :show-meta="false"
                     ai-ref-prefix="export.selectDefs"
                     @update:model-value="onUserSelectionChanged"/>
      </div>
      <div class="mt-2.5 text-[13px] text-[#909399]">
        {{ t('views.export.selectedSummary', {count: selectedDefs.length}) }}
      </div>
    </div>

    <!-- ============ 第 2 步：筛选启动与导出结果 ============ -->
    <div v-show="stepIndex === 1">
      <el-alert v-if="listsLoadError" type="error" :closable="false" show-icon class="mb-3">
        <div class="text-[13px]">{{ t('views.export.listsError.text', {reason: listsLoadError}) }}</div>
        <el-button size="small" type="primary" class="mt-2" :loading="retryingLists" @click="retryLoadLists">
          {{ t('views.export.listsError.retry') }}
        </el-button>
      </el-alert>
      <div class="flex items-center mb-3">
        <template v-if="exportResults.length">
          <el-divider direction="vertical"/>
          <el-button v-if="!jobRunning" size="small" :loading="isDownloadingDef(activeTab)"
                     @click="downloadOne(activeTab)">
            {{ t('views.export.downloadCurrent') }}
          </el-button>
          <el-button v-if="!jobRunning" size="small" :disabled="!checkedDefs.length"
                     :loading="isDownloadingPack('checked')" @click="downloadChecked">
            {{ t('views.export.downloadChecked', {count: checkedDefs.length}) }}
          </el-button>
          <el-button v-if="!jobRunning" size="small" :loading="isDownloadingPack('all')" @click="downloadAll">{{
              t('views.export.downloadAll')
            }}
          </el-button>
          <el-button v-if="!isReadOnly" size="small" :loading="savingFiles" @click="saveEdits">{{
              t('views.export.saveEdits')
            }}
          </el-button>
        </template>
      </div>

      <JobProgress
          :job="exportJob"
          :issues="currentIssues"
          :channel="channelState"
          :error-message="jobErrorMessage"
          :read-only="isReadOnly"
          @cancel="cancelJob"
      />

      <el-alert v-if="resultsStale" type="warning" :closable="false" show-icon class="my-3">
        <div class="text-[13px]">{{ staleResultsText }}</div>
      </el-alert>

      <template v-if="exportResults.length">
        <el-alert
            type="info"
            :closable="false"
            show-icon
            class="my-3"
            :title="t('views.export.editorHint')"
        />
        <el-checkbox-group v-model="checkedDefs" class="mb-2">
          <el-checkbox v-for="item in exportResults" :key="item.defCode" :value="item.defCode">
            {{ item.defCode }}
          </el-checkbox>
        </el-checkbox-group>
        <el-tabs v-model="activeTab" type="border-card" @tab-change="onTabChange">
          <el-tab-pane
              v-for="item in exportResults"
              :key="item.defCode"
              :name="item.defCode"
              :label="tabLabel(item)"
          >
            <SpreadGrid
                :ref="(el) => setGridRef(item.defCode, el)"
                height="440px"
                :read-only="isReadOnly"
                :def-code="item.defCode"
                :sheet-name="defName(item.defCode)"
                @data-changed="onGridChanged"
                @selection-changed="onGridSelectionChanged(item.defCode)"
            />
          </el-tab-pane>
        </el-tabs>
      </template>
    </div>
  </TaskWizard>
  <ExportFilterLaunchDialog
      v-if="filterLaunchOpen && taskId !== null"
      :open="filterLaunchOpen"
      :task-id="taskId"
      :restore-draft="restoredFilterDraft"
      @update:open="onFilterDialogOpenChanged"
      @draft-changed="onFilterDraftChanged"
      @draft-cleared="onFilterDraftCleared"
      @draft-rejected="onFilterDraftRejected"
      @launched="onFilterLaunched"
  />
</template>

<script setup lang="ts">
import {useI18n} from 'vue-i18n'
/**
 * 导出配置向导（两步：选择配置 → 筛选启动与结果）。
 *
 * 人工启动由固定筛选弹窗一次提交全部配置的当前值，后端冻结后执行；
 * 不恢复旧任务条件，也不经过旧条件 PUT 或无输入 createJob。
 * 2. 导出结果来自后端已落盘的 EXPORT 文件（`GET /tasks/{id}/files/{code}`）而不是内存行数组，
 *    与后端 ExportJobRunner/发布链路同源；
 * 3. 进度通道为 SSE（`JOB_PROGRESS`/`JOB_DONE`）+ 轮询兜底，蓝本是纯轮询。
 */
import {computed, nextTick, onBeforeUnmount, onMounted, ref, watch} from 'vue'
import {useRoute, useRouter} from 'vue-router'
import {ElMessage} from 'element-plus'
import {debounce, head, uniq} from 'lodash'
import DefSelector from '@/components/wizard/DefSelector.vue'
import ExportFilterLaunchDialog from '@/components/export/ExportFilterLaunchDialog.vue'
import JobProgress from '@/components/JobProgress.vue'
import SpreadGrid from '@/components/SpreadGrid.vue'
import TaskWizard from '@/components/TaskWizard.vue'
import {definitionsApi} from '@/api/definitions'
import {jobsApi} from '@/api/jobs'
import {tasksApi} from '@/api/tasks'
import {useTaskStore} from '@/stores/task'
import {registerPageHandler, unregisterPageHandler, useWorkspaceStore} from '@/stores/workspace'
import {noteAiPage, registerAiRegion, unregisterAiRegion} from '@/utils/ai-regions'
import type {ConfigDefinition, ConfigField} from '@/types/definition'
import type {ExportFilterItemInput} from '@/types/export-filter'
import type {Job, ValidationIssue} from '@/types/job'
import {readSelectionInitialized, TaskSteps, type Task, type TaskFile} from '@/types/task'
import {type WorkspaceActionSource} from '@/types/tools'
import {
  downloadBlob,
  xlsxFileName,
  zipBlobs,
  type ExcelRowIssue
} from '@/utils/excel'
import {
  DOWNLOAD_PREFLIGHT_TIMEOUT_MS,
  makeExecution,
  registerFrontendToolExecutor,
  unregisterFrontendToolExecutor,
  PAGE_HANDLER_OPEN_EXPORT_EDITOR
} from '@/utils/frontend-tools'
import {toTaskIdText} from '@/utils/task-id'
import {formatUiReceipt} from '@/utils/ui-receipt'
import type {SheetAdapter} from '@/utils/sheet-tools'
import {useAiStore} from '@/stores/ai'
import {stepLabel} from '@/utils/format'
import {definitionCodesProblem, normalizeDefinitionCodes} from '@/utils/definition-codes'
import {watchJob, type JobChannelState} from '@/utils/job-watch'
import {userFacingErrorText} from '@/utils/ui-error'
import {logCaughtError} from '@/utils/log-caught-error'
import {confirmIrreversible} from '@/utils/confirm-irreversible'
import {uiAbandonGuard, isUiAbandoned, uiAbandonedReply, uiStepAbandonedReply} from '@/utils/ui-lifetime'
import {clearWizardDraft, loadWizardDraft, saveWizardDraft} from '@/utils/wizard-drafts'

const {t, locale} = useI18n()

/** 表格宿主的最小接口（defineExpose 出来的方法）。 */
interface GridApi {
  loadFromXlsx(blob: Blob, fields: readonly ConfigField[]): Promise<{ missingHeaders: string[] }>

  loadData(fields: readonly ConfigField[], rows?: readonly Record<string, unknown>[]): void

  collectRows(): Array<Record<string, string>>

  toXlsxBlob(): Promise<Blob>

  validateLocal(): ExcelRowIssue[]

  getSheetAdapter(): SheetAdapter

  /** L-115：等表格内容落定（载入在途时挂起，无在途载入立即结算） */
  whenLoaded(): Promise<void>
}

interface ExportResultItem {
  defCode: string
  fileName: string
  rowCount: number
}

/** 步骤 key（与后端 @ToolScope 标签一致） */
const STEP_KEYS = TaskSteps.EXPORT
const WIZARD_STEPS = computed(() => [
  {key: STEP_KEYS[0], label: t('views.export.steps.select')},
  {key: STEP_KEYS[1], label: t('views.export.steps.export')}
])

const route = useRoute()
const router = useRouter()
const workspace = useWorkspaceStore()
const taskStore = useTaskStore()
const ai = useAiStore()

const taskId = ref<string | null>(readTaskId())
const task = ref<Task | null>(null)
const defs = ref<ConfigDefinition[]>([])
const defsLoading = ref(false)
const creatingTask = ref(false)

const stepIndex = ref(0)
const selectedDefs = ref<string[]>([])
/**
 * 选择是否已初始化（本页派生事实，不是新存储）。
 *
 * 恢复自服务端：`settingsJson.selectionInitialized` 或已有非空条目；用户/AI 明确改选、清空后置真。
 * 默认全选**不**置真，也不写库。显式空集因此能在刷新后保持为空，而不会被再次默认全选。
 */
const selectionInitialized = ref(false)
/** 最近一次服务端确认的选中集快照：浏览器镜像据此判断“pending 是否仍建立在该权威之上”。 */
const confirmedSelection = ref<string[]>([])
/**
 * 任务详情是否已**应用**到本页（选中集 / 步骤 / 状态已按服务端事实恢复并 `enterPage`）。
 *
 * 为什么单独成一个事实：`restore_task` / 同页绑定只同步写 `workspace.taskId`，`/tasks/{id}`
 * 还在路上时本页的勾选集仍是空的。契约层据此等（`export.taskDetailReady` 探针，见
 * `utils/frontend-tools.ts` 的 `TASK_DETAIL_READY_PROBES`），否则紧随的 `confirm_step`
 * 会拿空选中集推进并向服务端落库（"AI 说按勾选导出，实际导出全量"）。
 *
 * 口径：只在 `enterPage` **之后**置 true，且不等定义列表 / 结果文件 / 作业 / 表格引擎 / 编辑器。
 */
const taskDetailReady = ref(false)
const persisting = ref(false)
const filterLaunchOpen = ref(false)
/**
 * 刷新后待恢复的未提交筛选草稿（弹窗重新打开时传给 dialog 做 revision/fingerprint 校验）。
 *
 * 只在内存里传递一次；真正落盘的是 {@link onFilterDraftChanged} 写入的 sessionStorage 镜像。
 */
const restoredFilterDraft = ref<{
  values: ExportFilterItemInput[]
  revision: string
  fingerprint: string
} | null>(null)
const savingFiles = ref(false)

/**
 * 下载槽。
 *
 * <p>为什么拆：若用**一个 string** 同时承载"用户勾选打包 / 全部打包 / AI 批量打包"三个哨兵
 * （`'checked'` / `'all'` / `'ai-batch'`）与"某个配置编码"——一个 defCode 恰好叫 `all` 或 `checked`
 * 就与哨兵撞车：按钮 loading 串台、文案张冠李戴、甚至在途防重判错。
 * `kind` 与 `defCode` 分开后，两者永不可能互相冒充（`def` 档才带编码）。
 */
type DownloadSlot =
    | { kind: 'def'; defCode: string }
    | { kind: 'checked' }
    | { kind: 'all' }
    | { kind: 'ai-batch' }

const downloading = ref<DownloadSlot | null>(null)

/** 单配置下载槽。 */
function defSlot(defCode: string): DownloadSlot {
  return {kind: 'def', defCode}
}

/** 当前是否正在下载**该编码**（配置编码与打包哨兵不再同域比较）。 */
function isDownloadingDef(defCode: string): boolean {
  const slot = downloading.value
  return slot !== null && slot.kind === 'def' && slot.defCode === defCode
}

/** 当前是否正在某类**打包**下载。 */
function isDownloadingPack(kind: 'checked' | 'all' | 'ai-batch'): boolean {
  return downloading.value?.kind === kind
}

/** 只有"当前槽就是这一格"才复位（否则别把别人/别的批的槽清掉）。 */
function releaseDownloadSlot(slot: DownloadSlot): void {
  const current = downloading.value
  if (current === null || current.kind !== slot.kind) {
    return
  }
  if (current.kind === 'def' && slot.kind === 'def' && current.defCode !== slot.defCode) {
    return
  }
  downloading.value = null
}

const exportJob = ref<Job | null>(null)
const currentIssues = ref<ValidationIssue[]>([])
const channelState = ref<JobChannelState | null>(null)
const exportResults = ref<ExportResultItem[]>([])
const checkedDefs = ref<string[]>([])
const activeTab = ref('')

/**
 * 导出批次（代次）与"当前展示的是哪一批"。
 *
 * 重导出**不再**在建作业成功时清空结果面（那会让用户在作业跑完前既看不到旧结果、也不知道
 * 下载到的是哪一批文件）：旧结果继续展示，只把 `jobBatch` 推进；`jobBatch > resultsBatch`
 * 即"下面是旧结果"，模板据此标明代次，等新作业完成、`refreshResults` 重新铺开文件后追平。
 */
const jobBatch = ref(1)
const resultsBatch = ref(1)
/**
 * 清单读取失败（fail-closed 判据 + 可见重试入口）。
 *
 * 读取失败只落一条 toast（甚至静默吞成空列表）会让页面拿"空结果"当"确实没有文件"，
 * 接着的保存/建作业会按错误前提写服务端。故失败即置原因：写入口一律拒绝（禁写），
 * 模板给出「重试读取」按钮，读成功才清除。
 */
const filesLoadError = ref<string | null>(null)
const jobsLoadError = ref<string | null>(null)
const retryingLists = ref(false)
const gridRefs: Record<string, GridApi> = {}
/**
 * **已成功载入**的结果表格（内容字节确实在表格里）。
 *
 * 语义严格是"载入成功之后"才置位：`loadGrid` 原先在下载**之前**就 `add`，于是"下载在途"与
 * "已载入"无法区分 —— 在途时点「保存编辑到服务端」会拿 `toXlsxBlob()`（= 空工作簿）覆盖服务端
 * 真实导出结果（C2）。并发去重由 `gridLoads` 承担，不需要这个集合提前置位。
 */
const loadedGrids = new Set<string>()
/**
 * 任务代次（A→B 改绑 = 新一代）：在途的保存/建作业/载入结局一旦发现代次变了就作废。
 *
 * 导出页需要代次：`saveEdits` 在 `await toXlsxBlob()` 之后实时读 `taskId.value` 发 PUT，
 * 统一筛选启动在 `persistStepData()` 的多个 await 之后实时读 `taskId.value` 冻结输入并建作业 ——
 * 换任务发生在这些窗口里时，A 的选中集/筛选输入/表格字节会落到 B（"A 写进 B"的同族）。
 */
let taskGeneration = 0
/**
 * 在途下载的配置编码（同码并发防重）。
 *
 * `downloading` 是**单值**（页面态，只能表示"当前哪一个在下载"），挡不住"同一次工具调用
 * 被重复投递 / 用户连点"这类**同码**并发 —— 后者在即发即回后必须挡住：同一文件被触发两次
 * 会弹出两次保存框。用户点击侧（`downloadOne`）与 AI 侧（`startDownloadInBackground`）共用本集合。
 */
const inFlightDownloads = new Set<string>()
/**
 * AI 批量打包的下载槽（`download_export_files` ≥2 码）。
 *
 * 与用户侧两个打包槽（`{kind:'checked'}` / `{kind:'all'}`）同域：`kind` 已经区分了"AI 发起的一笔
 * 多文件打包"与"哪一批用户勾选"，`downloadingLabel` 各给文案；与配置编码（`{kind:'def'}`）
 * 天然不同域，不会互相冒充。
 */
const AI_BATCH_DOWNLOAD_SLOT: DownloadSlot = {kind: 'ai-batch'}
let stopWatchJob: (() => void) | null = null
let gridDirty = false
/**
 * 这些未保存改动是谁弄脏的：`user` = 用户手改（任一用户改动即归 user）；`ai` = 只有 AI 应用写过。
 *
 * <p>用途：判脏闸回执不得把 AI 的写入说成"用户未保存"（模型会据此把 start_export 当成
 * 用户未决事项）；两者都仍拦下（授权矩阵不变，避免静默丢改动）。
 */
let gridDirtyBy: 'user' | 'ai' = 'user'

const jobRunning = computed(() => exportJob.value !== null && ['PENDING', 'RUNNING'].includes(exportJob.value.status))

/** 下面展示的结果是否属于**上一批**（新作业已启动但还没成功换掉文件）。 */
const resultsStale = computed(() => resultsBatch.value < jobBatch.value)
/** 旧结果横幅（含代次与作业状态；切语言即重算）。 */
const staleResultsText = computed(() =>
    t('views.export.staleResults.text', {
      batch: resultsBatch.value,
      count: exportResults.value.length,
      jobBatch: jobBatch.value,
      jobId: exportJob.value?.id ?? '—',
      status: exportJob.value?.status ?? t('views.export.staleResults.unknownStatus')
    })
)
/** 清单读取失败的可见原因（文件清单优先，两处都失败则并列）。 */
const listsLoadError = computed(() => {
  const parts: string[] = []
  if (filesLoadError.value) {
    parts.push(t('views.export.listsError.files', {reason: filesLoadError.value}))
  }
  if (jobsLoadError.value) {
    parts.push(t('views.export.listsError.jobs', {reason: jobsLoadError.value}))
  }
  return parts.length > 0 ? parts.join('; ') : null
})

const taskSubtitle = computed(() => {
  if (!task.value) {
    return taskId.value ? t('views.export.taskBound', {id: taskId.value}) : ''
  }
  return `#${task.value.id} · ${task.value.title}`
})

/**
 * 步骤条节点级状态（下标与 `WIZARD_STEPS` 对齐）：只有第 2 步（导出）有作业，
 * 按该作业终态给色 —— 失败红 + 「（失败）」文字；取消中性灰（`el-step` 无
 * cancelled 档，用 'wait' 表达）。第 1 步（选择）是纯页面步骤，恒为 ''。
 */
const stepStatuses = computed<('' | 'error' | 'wait')[]>(() => [
  '',
  exportJob.value?.status === 'FAILED' ? 'error' : exportJob.value?.status === 'CANCELLED' ? 'wait' : ''
])

/**
 * 只读态判定：终案「COMPLETED / CANCELLED 即结束」**不能照字面实现** ——
 * 后端 `JobTerminalWriter` 对**任何**作业终态都调 `TaskService.applyJobOutcome`，
 * 导入侧预检查 0 错误即把任务置 COMPLETED。导出侧只有 EXPORT
 * 一种作业，故照字面实现与本口径同值，但仍统一取「该类型的**最终作业**已成功」为收口判据：
 * 导出流程走完 = 最新 EXPORT 作业 COMPLETED。
 *
 * `exportJob` 为 null（作业未恢复 / 绑定的是导入任务）时 `=== 'COMPLETED'` 天然为 false ⇒ 仍视为进行中。
 * `currentStep` 不能当判据：`TaskService.complete()`（唯一写 `DONE` 的方法）在仓内无调用点。
 */
const isReadOnly = computed(
    () =>
        task.value?.status === 'CANCELLED' ||
        (task.value?.type === 'EXPORT' &&
            task.value?.status === 'COMPLETED' &&
            exportJob.value?.status === 'COMPLETED')
)

const jobErrorMessage = computed(() => {
  if (!exportJob.value || exportJob.value.status !== 'FAILED') {
    return null
  }
  const first = currentIssues.value.find((issue) => issue.severity === 'ERROR')
  return first ? first.message : t('views.export.jobFailed', {count: exportJob.value.errorCount})
})

// ── 选中集 → 工作区（本页唯一写入口） ────────────────────────────────────────────

/**
 * 把页面选中集收敛进 workspace（AI 上下文 `extra.selectedDefs` 的唯一来源）。
 *
 * 为什么需要：手动勾选（`DefSelector` 的 v-model）与 AI 的 `select_definitions` 页面 handler
 * 都只改本页 `selectedDefs` ref 时，`workspace.selectedDefs` 仍停在 `enterPage` 时的值 ⇒
 * `buildContext().extra.selectedDefs` 永远滞后，模型看不到"用户刚勾了什么"。
 *
 * **相等短路**（幂等收敛）：程序性恢复时 `loadTask` 在同一同步块内先赋 ref、紧接着
 * `enterPage({selectedDefs})`，watch 回调（flush: 'pre'）必然在其之后执行 ⇒ 此时工作区已等于
 * 页面值 ⇒ 短路，不重复 touch（否则每次恢复任务都会多记一条"界面"假动作、版本多 +1）。
 * 真实变化（手动勾选/减选、AI handler）才写入，并记入 `recentActions` 供模型感知。
 *
 * 比较按**集合**（顺序不敏感，裁决⑤）：同一集合仅顺序不同（表格行序 vs 任务 items 序）不算变化。
 * 本函数**不**直接调 `tasksApi.selectDefs`：选中集由 `scheduleSelectionSave` 的防抖保存与
 * 切步/打开筛选前的 `persistStepData` 统一串行落库；这里只同步工作区展示事实。
 */
function syncSelectedDefsToWorkspace(source: WorkspaceActionSource = 'UI'): void {
  const codes = [...selectedDefs.value]
  const current = new Set(workspace.selectedDefs)
  if (current.size === codes.length && codes.every((code) => current.has(code))) {
    return
  }
  workspace.setSelectedDefs(codes, 'REPLACE', source)
}

/** 用户改选的防抖保存窗口（只服务编辑体验；最终权威仍以保存成功的服务端事实为准）。 */
const SELECTION_SAVE_DEBOUNCE_MS = 500

/**
 * 一次改选保存的结构化结局。
 *
 * <p>区分"服务端已写入的快照"与"完成后页面上的最新编辑"：`savedCodes` 是真正落库的编码快照，
 * `currentCodes`/`hasLaterEdits` 表示保存完成时是否还有更晚的未保存编辑。`persisted` 一旦为真，
 * 调用方不得再声称"未写入"（即使随后任务切换、作废或详情刷新失败）。
 */
interface SelectionPersistResult {
  ok: boolean
  /** HTTP 已成功写入服务端（即使随后任务切换/停止/详情刷新失败）。 */
  persisted?: boolean
  /** 写前因任务/代次变化而跳过，未发请求。 */
  skipped?: boolean
  /** 写入后到完成期间任务已切换。 */
  taskSwitched?: boolean
  /** 写入成功但任务详情刷新失败（服务端事实已保存）。 */
  refreshFailed?: boolean
  /** 已写入的编码快照（按顺序）。 */
  savedCodes?: string[]
  /** 保存完成时页面上的最新编码（可能含更晚的未保存编辑）。 */
  currentCodes?: string[]
  /** 完成后仍有比 `savedCodes` 更晚的未保存编辑。 */
  hasLaterEdits?: boolean
  /** 本次是否把页面/工作区同步为保存快照。 */
  workspaceSynced?: boolean
  /** 本次保存因预算/停止被作废（但 HTTP 可能已成功）。 */
  abandoned?: boolean
  reason?: string
  displayReason?: string
}

function sameCodeSnapshot(left: readonly string[], right: readonly string[]): boolean {
  return left.length === right.length && left.every((code, index) => code === right[index])
}

/** 集合比较（顺序不敏感）：镜像里的 confirmed 与任务 items 顺序可能不同。 */
function sameCodeSet(left: readonly string[], right: readonly string[]): boolean {
  if (left.length !== right.length) {
    return false
  }
  const rightSet = new Set(right)
  return left.every((code) => rightSet.has(code))
}

/** 浏览器镜像里的一笔“未确认选择”。 */
interface SelectionDraftValue {
  confirmed: string[]
  pending: string[]
}

/**
 * 用户本地改选后**立即**写镜像（不等 500ms 防抖，也不等在途请求）：
 * 刷新发生在任何一个窗口里，恢复的都是用户最后看到的选择。
 */
function saveSelectionDraft(forTask: string, pending: readonly string[]): void {
  const saved = saveWizardDraft<SelectionDraftValue>('export-selection', forTask, {
    confirmed: [...confirmedSelection.value],
    pending: [...pending]
  })
  reportDraftMirrorWrite(saved)
}

/**
 * 草稿镜像写入失败只提示一次（同一页面），避免每次键入重复打扰；写入成功后重新武装。
 * 提示的是“刷新可能无法恢复”，不宣称草稿已保存。
 */
const draftMirrorWarned = ref(false)

function reportDraftMirrorWrite(saved: boolean): void {
  if (saved) {
    draftMirrorWarned.value = false
    return
  }
  if (draftMirrorWarned.value) {
    return
  }
  draftMirrorWarned.value = true
  ElMessage.warning(t('views.export.msg.draftMirrorUnavailable'))
}

/**
 * 服务端确认后的镜像收口：确认快照前进；页面已无更晚编辑则清镜像，否则保留“仍待确认”的最新编辑。
 *
 * 服务端始终是唯一权威，镜像只是防刷新的本地兜底，不能反过来覆盖已确认值。
 */
function recordSelectionConfirmed(
    forTask: string,
    savedCodes: readonly string[],
    currentCodes: readonly string[]
): void {
  if (forTask !== taskId.value) {
    return
  }
  confirmedSelection.value = [...savedCodes]
  if (sameCodeSet(savedCodes, currentCodes)) {
    clearWizardDraft('export-selection', forTask)
    return
  }
  saveSelectionDraft(forTask, currentCodes)
}

/**
 * 刷新恢复：仅当镜像里的 confirmed 与服务端快照一致时采用 pending。
 *
 * 服务端已被别处（另一页签 / AI）改动 ⇒ 以服务端为准并丢弃镜像。显式空集（`pending: []`）
 * 原样恢复，不会被默认全选覆盖。
 */
function readRestoredSelection(serverCodes: readonly string[]): string[] | null {
  const forTask = taskId.value
  if (forTask === null) {
    return null
  }
  const envelope = loadWizardDraft<Partial<SelectionDraftValue>>('export-selection', forTask)
  if (envelope === null) {
    return null
  }
  const confirmed = envelope.value?.confirmed
  const pending = envelope.value?.pending
  const valid = Array.isArray(confirmed) && Array.isArray(pending)
      && confirmed.every((code) => typeof code === 'string')
      && pending.every((code) => typeof code === 'string')
  if (!valid) {
    clearWizardDraft('export-selection', forTask)
    return null
  }
  if (!sameCodeSet(confirmed as string[], serverCodes)) {
    clearWizardDraft('export-selection', forTask)
    return null
  }
  return [...(pending as string[])]
}

/** 串行化改选保存；每个排队项固定 task + 代次 + 编码快照。 */
let selectionSaveChain: Promise<void> = Promise.resolve()

/**
 * 保存一个**固定快照**。进入 HTTP 前再复检代次/任务：排队期间已切换则不发请求，
 * 避免把新任务的选择写成旧任务的条目。
 */
async function persistSelectionSnapshot(
    snapshot: { taskId: string; generation: number; codes: string[] },
    guard?: () => boolean
): Promise<SelectionPersistResult> {
  if (snapshot.generation !== taskGeneration || snapshot.taskId !== taskId.value) {
    return {ok: false, skipped: true, reason: '任务已切换，本次未保存'}
  }
  if (!taskDetailReady.value) {
    return {ok: false, reason: '任务详情尚未恢复，本次未保存', displayReason: t('views.export.msg.taskLoadFailed')}
  }
  persisting.value = true
  try {
    try {
      await tasksApi.selectDefs(snapshot.taskId, [...snapshot.codes])
    } catch (error) {
      const displayReason = userFacingErrorText(error, t('api.error.safeUnknown'))
      const switched = snapshot.generation !== taskGeneration || snapshot.taskId !== taskId.value
      if (switched) {
        return {ok: false, taskSwitched: true, reason: '任务已切换，本次保存结局未知', displayReason: t('views.export.msg.saveAborted')}
      }
      ElMessage.error(displayReason)
      return {ok: false, reason: `配置选择保存失败（${displayReason}），本次未完成落库`, displayReason}
    }

    const savedCodes = [...snapshot.codes]
    // 服务端已确认：镜像的 confirmed 基线前进（若仍有更晚编辑，镜像保留最新 pending）。
    recordSelectionConfirmed(snapshot.taskId, savedCodes, [...selectedDefs.value])
    // 每个 await 之后再取页面最新值：getTask 期间用户仍可能继续编辑。
    const stateAfter = (): { currentCodes: string[]; hasLaterEdits: boolean } => {
      const currentCodes = [...selectedDefs.value]
      return {
        currentCodes,
        hasLaterEdits: !sameCodeSnapshot(savedCodes, currentCodes)
      }
    }
    const switchedAfterWrite = snapshot.generation !== taskGeneration || snapshot.taskId !== taskId.value
    if (switchedAfterWrite) {
      return {
        ok: true,
        persisted: true,
        taskSwitched: true,
        workspaceSynced: false,
        savedCodes,
        ...stateAfter()
      }
    }
    try {
      const refreshed = await tasksApi.getTask(snapshot.taskId)
      if (snapshot.generation === taskGeneration && snapshot.taskId === taskId.value) {
        task.value = refreshed
      }
    } catch (error) {
      logCaughtError(error, 'export-wizard:request')
      return {
        ok: true,
        persisted: true,
        refreshFailed: true,
        workspaceSynced: false,
        savedCodes,
        ...stateAfter(),
        reason: '配置选择已保存，但任务详情刷新失败'
      }
    }
    const switchedAfterRefresh = snapshot.generation !== taskGeneration || snapshot.taskId !== taskId.value
    if (switchedAfterRefresh) {
      return {
        ok: true,
        persisted: true,
        taskSwitched: true,
        workspaceSynced: false,
        savedCodes,
        ...stateAfter()
      }
    }
    const {currentCodes, hasLaterEdits} = stateAfter()
    if (guard?.() === true) {
      return {
        ok: true,
        persisted: true,
        abandoned: true,
        workspaceSynced: false,
        savedCodes,
        currentCodes,
        hasLaterEdits
      }
    }
    if (!hasLaterEdits) {
      syncSelectedDefsToWorkspace()
    }
    return {
      ok: true,
      persisted: true,
      workspaceSynced: !hasLaterEdits,
      savedCodes,
      currentCodes,
      hasLaterEdits
    }
  } finally {
    if (snapshot.generation === taskGeneration) {
      persisting.value = false
    }
  }
}

/** 把快照排入统一串行链；执行前再次复检任务/代次。 */
function enqueueSelectionSave(
    snapshot: { taskId: string; generation: number; codes: string[] },
    guard?: () => boolean
): Promise<SelectionPersistResult> {
  const run = selectionSaveChain.then(() => {
    if (snapshot.generation !== taskGeneration || snapshot.taskId !== taskId.value) {
      return {
        ok: false,
        skipped: true,
        reason: '任务已切换，本次未保存'
      } as SelectionPersistResult
    }
    return persistSelectionSnapshot(snapshot, guard)
  })
  selectionSaveChain = run.then(() => undefined, () => undefined)
  return run
}

/**
 * 保存页面当前选择，并在保存期间仍有更晚编辑时补存最新快照（最多 3 轮）。
 * 每轮都先取消待触发的防抖，避免旧防抖在显式保存之后又把更早的编辑写回去。
 */
async function persistCurrentSelectionStable(
    generation: number,
    forTask: string | null,
    guard?: () => boolean
): Promise<SelectionPersistResult> {
  if (forTask === null) {
    return {ok: true}
  }
  let result: SelectionPersistResult = {ok: false, reason: '保存配置选择失败'}
  for (let attempt = 0; attempt < 3; attempt++) {
    cancelScheduledSelectionSave()
    if (generation !== taskGeneration || forTask !== taskId.value) {
      return {ok: false, skipped: true, reason: '任务已切换，本次未保存'}
    }
    result = await enqueueSelectionSave(
        {taskId: forTask, generation, codes: [...selectedDefs.value]},
        guard
    )
    if (!result.ok || !result.hasLaterEdits || result.abandoned || result.taskSwitched) {
      return result
    }
  }
  return result
}

/**
 * 改选后的防抖保存（lodash trailing）：到点才固定当时的 task + 代次 + 编码快照，
 * 之后由统一串行链保存；失败由 `persistSelectionSnapshot` 真实警告并保留本地编辑。
 */
const scheduleSelectionSave = debounce(() => {
  const generation = taskGeneration
  const forTask = taskId.value
  // 只在该步可编辑时落库：执行步或作业在途时改选不得覆盖正在使用的条目。
  if (forTask === null || !taskDetailReady.value || isReadOnly.value || stepIndex.value !== 0 || jobRunning.value) {
    return
  }
  void enqueueSelectionSave({taskId: forTask, generation, codes: [...selectedDefs.value]})
}, SELECTION_SAVE_DEBOUNCE_MS)

function cancelScheduledSelectionSave(): void {
  scheduleSelectionSave.cancel()
}

/** 切步/打开筛选前等在途的改选保存先落定，再按当前最新值保存一次。 */
async function waitForSelectionSave(): Promise<void> {
  cancelScheduledSelectionSave()
  await selectionSaveChain
}

/**
 * 用户手点勾选（`DefSelector` 的 `update:modelValue`）。
 *
 * 程序性恢复与默认全选不经过这里，所以不会把“系统默认”误记成“用户已初始化”。
 * 置真后走防抖真实保存；保存失败保留本地编辑并警告（见 `persistStepData`）。
 */
function onUserSelectionChanged(codes: readonly string[]): void {
  const forTask = taskId.value
  if (isReadOnly.value || forTask === null) {
    return
  }
  selectedDefs.value = [...codes]
  selectionInitialized.value = true
  workspace.setSelectionInitialized(true)
  syncSelectedDefsToWorkspace()
  // 刷新兜底：先落本地镜像，再等 500ms 防抖真正落库。
  saveSelectionDraft(forTask, codes)
  scheduleSelectionSave()
}

/**
 * AI `create_task` 的配置项候选（只作**未首次持久化时的页面默认值**，不是权威、不落库）。
 *
 * <p>只认 `target.taskId` 与本任务一致的工具段：候选与创建它的任务绑定；尚未创建成功（无 target）、
 * 参数不可解析或候选为空一律返回空数组 —— 调用方回落默认全选。已持久化/显式空集由
 * {@link selectionInitialized} 守卫，不会走到这里。
 */
function createTaskCandidateDefCodes(forTask: string): string[] {
  const messages = ai.messages
  for (let index = messages.length - 1; index >= 0; index -= 1) {
    for (const part of messages[index]?.parts ?? []) {
      if (part.kind !== 'tool' || part.name !== 'create_task') {
        continue
      }
      if (toTaskIdText(part.target?.taskId) !== forTask) {
        continue
      }
      try {
        const parsed = JSON.parse(part.args ?? '') as Record<string, unknown>
        if (!Array.isArray(parsed.defCodes)) {
          return []
        }
        const codes = parsed.defCodes
            .map((item) => String(item).trim())
            .filter((code) => code !== '')
        return codes.length > 0 ? [...new Set(codes)] : []
      } catch (error) {
        logCaughtError(error, 'views/ExportWizardView.vue:createTaskCandidateDefCodes')
        return []
      }
    }
  }
  return []
}

/**
 * 未初始化时的页面默认值：**create_task 非空候选优先，未指定才默认全选**。
 * 默认值不写库，也不把 `selectionInitialized` 置真。
 */
function applyDefaultSelectionIfDue(): void {
  if (selectionInitialized.value || taskId.value === null || !taskDetailReady.value) {
    return
  }
  if (isReadOnly.value || defsLoading.value || defs.value.length === 0) {
    return
  }
  if (stepIndex.value !== 0) {
    return
  }
  const allCodes = defs.value.map((definition) => definition.code)
  const known = new Set(allCodes)
  const candidate = createTaskCandidateDefCodes(taskId.value).filter((code) => known.has(code))
  const codes = candidate.length > 0 ? candidate : allCodes
  if (selectedDefs.value.length > 0) {
    // 未初始化时非空选中只可能是本函数上一轮写入的系统默认：候选晚到（刷新后历史/镜像先慢）
    // 时允许把"默认全选"收敛成候选。用户/AI 改选已置 selectionInitialized，不会走到这里。
    if (!sameCodeSnapshot(selectedDefs.value, allCodes)) {
      return
    }
  }
  selectedDefs.value = codes
  // 系统默认不是用户动作：只同步工作区事实，不记 recentActions（watch 随后相等短路）。
  workspace.selectedDefs = [...codes]
}

function readTaskId(): string | null {
  return toTaskIdText(route.query.taskId)
}

function defOf(code: string): ConfigDefinition | null {
  return defs.value.find((item) => item.code === code) ?? null
}

function defName(code: string): string {
  return defOf(code)?.name ?? code
}

function fieldsOf(code: string): readonly ConfigField[] {
  return defOf(code)?.fields ?? []
}

/**
 * `select_definitions` 的编码校验（按**当前**定义列表；判据与文案与契约层兜底同源，
 * 见 `utils/definition-codes`）。
 *
 * @returns `null` = 全部编码可用；否则为可直接回灌的失败原因（点名无效码 + 可用码清单）
 */
function selectDefsProblem(codes: readonly string[]): string | null {
  return definitionCodesProblem(codes, defs.value.map((item) => item.code), {loading: defsLoading.value})
}

/**
 * 字段可用性（载入 / 下载 / 保存的公共前置）。
 *
 * 0 字段的含义是「**不知道**列映射」（定义列表未加载/加载失败，或该定义确实没有字段），
 * 不是"一张空表"：`loadFromXlsx(blob, [])` 会按 0 列载入并回报成功，随后 `toXlsxBlob()`
 * 产出的是空工作簿 —— 下载给用户空文件，保存则用空文件覆盖服务端真实导出结果。
 */
function fieldsUnavailableReason(code: string): string | null {
  if (defOf(code) === null) {
    return `配置定义 ${code} 不在当前定义列表里（定义列表可能尚未加载或加载失败）`
  }
  if (fieldsOf(code).length === 0) {
    return `配置定义 ${code} 没有字段`
  }
  return null
}

function fieldsUnavailableUiReason(code: string): string | null {
  if (defOf(code) === null) {
    return t('views.export.msg.definitionMissing', {code})
  }
  if (fieldsOf(code).length === 0) {
    return t('views.export.msg.definitionFieldsEmpty', {code})
  }
  return null
}

/**
 * 结果标签文案：旧批次（新作业已启动、还没换文件）在标签上点明代次，避免把上一批文件当成本次结果。
 */
function tabLabel(item: ExportResultItem): string {
  const base = t('views.export.optionLabel', {name: defName(item.defCode), rows: item.rowCount})
  return resultsStale.value
      ? `${base}${t('views.export.staleResults.tabSuffix', {batch: resultsBatch.value})}`
      : base
}

function setGridRef(code: string, el: unknown): void {
  if (!el) {
    delete gridRefs[code]
    return
  }
  gridRefs[code] = el as GridApi
}

// ── 页面加载 ───────────────────────────────────────────────────────────────────

/**
 * 等待定义列表就绪的上限（毫秒）。
 *
 * <p>页面挂载时 `canLoadDefinitions()` 与 `loadTask()` 并行：任务先回来就会触发结果表格载入，
 * 而此刻定义还在路上。直接按"0 字段"失败会让整页一直空白，且定义到达后无人重试。
 * 这里让载入**等一个上界**：等到就用真实字段载入；到点仍未到 ⇒ 保持 fail-closed（不按 0 字段载入）。
 * 取值与页面就绪等待同量级（10s），只影响"启动瞬间"这一窗，不改变任何判定口径。
 */
const DEFINITIONS_READY_TIMEOUT_MS = 10_000

/** 定义列表是否**成功读到过**（空列表也算成功；失败保持 false）。 */
const defsLoaded = ref(false)
/** 定义列表的在途请求（单飞：载入等待 / 重试 / 挂载共用同一笔）。 */
let defsInFlight: Promise<boolean> | null = null

async function canLoadDefinitions(): Promise<boolean> {
  if (defsInFlight !== null) {
    return await defsInFlight
  }
  defsLoading.value = true
  const run = (async (): Promise<boolean> => {
    try {
      defs.value = await definitionsApi.listDefinitions()
      defsLoaded.value = true
      // 定义晚到：因"0 字段"没能载入的表格自动恢复（不必等用户手动重开标签/刷新整页）
      void recoverGridsAfterDefinitions()
      return true
    } catch (error) {
      defsLoaded.value = false
      ElMessage.error(userFacingErrorText(error, t('views.export.msg.defsLoadFailed')))
      return false
    } finally {
      defsLoading.value = false
    }
  })()
  defsInFlight = run
  try {
    return await run
  } finally {
    if (defsInFlight === run) {
      defsInFlight = null
    }
  }
}

/**
 * 等定义列表就绪（有界）：在途就等它；没在途就按当前事实判定。
 *
 * @returns true = 已成功读到**非空**定义列表（可校验字段）；false = 加载中到点 / 加载失败 / 列表为空
 */
async function canAwaitDefinitionsReady(timeoutMs = DEFINITIONS_READY_TIMEOUT_MS): Promise<boolean> {
  if (defsInFlight === null) {
    return defsLoaded.value && defs.value.length > 0
  }
  let timer: ReturnType<typeof setTimeout> | null = null
  const expired = new Promise<boolean>((resolve) => {
    timer = setTimeout(() => resolve(false), timeoutMs)
  })
  try {
    const ok = await Promise.race([defsInFlight, expired])
    return ok === true && defs.value.length > 0
  } finally {
    if (timer !== null) {
      clearTimeout(timer)
    }
  }
}

/**
 * 定义到达后的自动恢复：把**当前激活标签**的结果表格按真实字段重新载入。
 *
 * 只在导出结果步且有结果时动作；已载入的跳过（不重载用户正在编辑的表）。
 */
async function recoverGridsAfterDefinitions(): Promise<void> {
  if (stepIndex.value !== 1 || exportResults.value.length === 0) {
    return
  }
  const code = activeTab.value || head(exportResults.value)?.defCode || ''
  if (code === '') {
    return
  }
  if (!activeTab.value) {
    activeTab.value = code
    await nextTick()
  }
  if (loadedGrids.has(code)) {
    return
  }
  await ensureGridLoaded(code)
}

/** 任务详情与导出结果的加载结局（跨任务执行器据此区分失败类型，给出不同文案）。 */
interface TaskLoadOutcome {
  /** 任务详情已加载（false ⇒ 任务不存在 / 请求失败） */
  taskOk: boolean
  /** 导出文件列表已读取（false ⇒ 列表请求失败；注意与"列表为空"是两回事） */
  filesOk: boolean
}

let inFlightTaskLoad: { generation: number; taskId: string; promise: Promise<TaskLoadOutcome> } | null = null

function restoreExportTaskState(loaded: Task): void {
  task.value = loaded
  const serverCodes = (loaded.items ?? []).map((item) => item.defCode)
  confirmedSelection.value = [...serverCodes]
  // 刷新前未确认的选择：服务端仍是同一快照时恢复；服务端已变化则以服务端为准。
  const pendingCodes = readRestoredSelection(serverCodes)
  selectedDefs.value = pendingCodes ?? serverCodes
  selectionInitialized.value = pendingCodes !== null
      || readSelectionInitialized(loaded)
      || selectedDefs.value.length > 0
  const restoredStep = STEP_KEYS.indexOf(loaded.currentStep as (typeof STEP_KEYS)[number])
  stepIndex.value = restoredStep >= 0 ? restoredStep : 0
  workspace.enterPage({
    pageId: 'export',
    page: 'export',
    taskType: 'EXPORT',
    step: STEP_KEYS[stepIndex.value],
    taskId: taskId.value,
    taskStatus: loaded.status,
    selectedDefs: [...selectedDefs.value],
    selectionInitialized: selectionInitialized.value
  })
  restoreFilterDraftIfDue()
}

/**
 * 刷新后恢复未提交的筛选弹窗草稿。
 *
 * <p>只在“任务仍停在第 1 步且可编辑”时重开弹窗：已结束/只读任务的草稿没有可提交的落点，
 * 直接清掉，避免残留一份永远用不上的敏感输入。服务端 revision/fingerprint 是否仍然匹配
 * 由弹窗在取得 schema 后判定（不匹配会 `draftRejected`，这里随之清理）。
 */
function restoreFilterDraftIfDue(): void {
  restoredFilterDraft.value = null
  const forTask = taskId.value
  if (forTask === null) {
    return
  }
  const envelope = loadWizardDraft<ExportFilterItemInput[]>('export-filter', forTask)
  if (envelope === null || !Array.isArray(envelope.value)) {
    return
  }
  const revision = envelope.revision
  const fingerprint = envelope.fingerprint
  if (typeof revision !== 'string' || revision === '' || typeof fingerprint !== 'string' || fingerprint === '') {
    clearWizardDraft('export-filter', forTask)
    return
  }
  if (isReadOnly.value || stepIndex.value !== 0) {
    clearWizardDraft('export-filter', forTask)
    return
  }
  restoredFilterDraft.value = {values: envelope.value, revision, fingerprint}
  filterLaunchOpen.value = true
}

function onFilterDraftChanged(draft: {
  values: ExportFilterItemInput[]
  revision: string
  fingerprint: string
}): void {
  const forTask = taskId.value
  if (forTask === null) {
    return
  }
  // 写失败（隐私模式/配额）只提示一次“刷新可能无法恢复”，不宣称草稿已保存。
  reportDraftMirrorWrite(saveWizardDraft('export-filter', forTask, draft.values, {
    revision: draft.revision,
    fingerprint: draft.fingerprint
  }))
}

function onFilterDraftCleared(): void {
  const forTask = taskId.value
  if (forTask !== null) {
    clearWizardDraft('export-filter', forTask)
  }
}

function onFilterDraftRejected(): void {
  restoredFilterDraft.value = null
  onFilterDraftCleared()
}

/**
 * 弹窗关闭：取消与成功启动都应丢弃草稿；两者都不再有“未提交编辑”。
 *
 * 任务切换导致的卸载不走这里（`resetTaskScopedState` 只清内存引用），
 * 旧任务的草稿因键带 taskId 而保留，回到旧任务时仍可恢复。
 */
function onFilterDialogOpenChanged(open: boolean): void {
  filterLaunchOpen.value = open
  if (!open) {
    restoredFilterDraft.value = null
    onFilterDraftCleared()
  }
}

/**
 * 作业创建/同步后按权威任务详情校正页面步骤。
 *
 * <p>服务端在创建导出作业时写入 `currentStep`；页面不能停在旧步骤假装“还没开始”。
 * 详情请求失败只意味着本次校正未确认 —— 作业本身已绑定，不得回判成作业同步失败。
 *
 * @returns `synced` 页面步骤已改；`unchanged` 与服务端一致；`unconfirmed` 未能确认（详情失败/任务切换）
 */
async function syncStepFromAuthoritativeTask(
    generation: number
): Promise<'synced' | 'unchanged' | 'unconfirmed'> {
  const forTask = taskId.value
  if (forTask === null) {
    return 'unconfirmed'
  }
  let refreshed: Task
  try {
    refreshed = await tasksApi.getTask(forTask)
  } catch (error) {
    logCaughtError(error, 'export-wizard:sync-job-step')
    return 'unconfirmed'
  }
  if (generation !== taskGeneration || forTask !== taskId.value) {
    return 'unconfirmed'
  }
  // 防御跨任务错配：详情必须属于本次请求的任务，不能把别的任务详情应用到当前页。
  if (String(refreshed.id) !== forTask) {
    return 'unconfirmed'
  }
  task.value = refreshed
  const index = STEP_KEYS.indexOf(refreshed.currentStep as (typeof STEP_KEYS)[number])
  if (index < 0) {
    return 'unconfirmed'
  }
  if (index === stepIndex.value) {
    return 'unchanged'
  }
  stepIndex.value = index
  workspace.setStep(STEP_KEYS[index] ?? null)
  return 'synced'
}

async function runLoadTask(preloaded?: Task): Promise<TaskLoadOutcome> {
  if (taskId.value === null) {
    taskDetailReady.value = false
    return {taskOk: false, filesOk: false}
  }
  const generation = taskGeneration
  const forTask = taskId.value
  // 详情重新起飞：在 `enterPage` 之前一律不认"已应用"
  taskDetailReady.value = false
  let loaded = preloaded ?? null
  if (loaded === null) {
    try {
      loaded = await tasksApi.getTask(forTask)
    } catch (error) {
      if (generation === taskGeneration) {
        taskDetailReady.value = false
        ElMessage.error(userFacingErrorText(error, t('views.export.msg.taskLoadFailed')))
      }
      return {taskOk: false, filesOk: false}
    }
  }
  // 旧任务的详情晚到：不得覆盖新任务的标题/步骤/勾选
  if (generation !== taskGeneration || taskId.value !== forTask) {
    return {taskOk: false, filesOk: false}
  }
  // 权威响应必须属于本次请求的任务：错配详情 fail-closed，不应用到当前页。
  if (String(loaded.id) !== forTask) {
    logCaughtError(new Error('task detail id mismatch'), 'export-wizard:load-task')
    taskDetailReady.value = false
    ElMessage.error(t('views.export.msg.taskLoadFailed'))
    return {taskOk: false, filesOk: false}
  }
  // 类型相反 ⇒ 本页不是它的向导：**静默**改投对应向导（不弹提示、不回灌"打开失败"），
  // 否则导出页会拿一条导入任务恢复自己的选中集/步骤（"导入任务显示成导出向导"）。
  if (loaded.type === 'IMPORT') {
    taskDetailReady.value = false
    await router.replace({name: 'import-wizard', query: {taskId: forTask}})
    return {taskOk: false, filesOk: false}
  }
  restoreExportTaskState(loaded)
  taskDetailReady.value = true
  await resumeJobs()
  // 恢复作业后才知道的只读结局（如 COMPLETED + 已完成导出作业）：已结束任务不能再提交筛选，
  // 关掉自动重开的弹窗并清掉没有落点的草稿。
  if (isReadOnly.value && filterLaunchOpen.value && restoredFilterDraft.value !== null) {
    filterLaunchOpen.value = false
    restoredFilterDraft.value = null
    if (taskId.value !== null) {
      clearWizardDraft('export-filter', taskId.value)
    }
  }
  if (generation !== taskGeneration) {
    return {taskOk: false, filesOk: false}
  }
  return {taskOk: true, filesOk: await canLoadExistingResults()}
}

async function loadTask(preloaded?: Task): Promise<TaskLoadOutcome> {
  const generation = taskGeneration
  const forTask = taskId.value
  if (forTask === null) {
    return await runLoadTask(preloaded)
  }
  const inFlight = inFlightTaskLoad
  if (inFlight?.generation === generation && inFlight.taskId === forTask) {
    return await inFlight.promise
  }
  const promise = runLoadTask(preloaded)
  inFlightTaskLoad = {generation, taskId: forTask, promise}
  try {
    return await promise
  } finally {
    if (inFlightTaskLoad?.promise === promise) {
      inFlightTaskLoad = null
    }
  }
}

/**
 * 恢复未完成的导出作业（刷新页面后仍能看到进度与明细）。
 *
 * 镜像 `ImportWizardView.vue` 的 `resumeJobs`（O-3）：`listJobs` 是后端 `createdAt DESC, id DESC`
 * 序 ⇒ 取 `head(...)` 即**最近一次** EXPORT 作业。只挂在 `loadTask` 上，**不进** `canLoadExistingResults`
 * （后者被 `refreshResults()` 反复调用，否则每次导出完成都会重挂一轮 watcher）。
 * 终态作业不再 `beginWatchJob`：结果已由 `canLoadExistingResults` 铺开，重复 watch 只会多一轮轮询。
 */
async function resumeJobs(): Promise<void> {
  if (taskId.value === null) {
    return
  }
  const generation = taskGeneration
  let jobs: Job[]
  try {
    jobs = await jobsApi.listJobs(taskId.value)
  } catch (error) {
    // fail-closed：作业清单读不到就不能"当没有作业"——否则页面上既看不出在跑的作业，
    // 又允许再建一个（重复导出）。原因落到可见重试入口，写入口据此禁写。
    if (generation === taskGeneration) {
      jobsLoadError.value = userFacingErrorText(error, t('views.export.msg.jobsListLoadFailed'))
    }
    return
  }
  if (generation !== taskGeneration) {
    return
  }
  jobsLoadError.value = null
  const job = head(jobs.filter((item) => item.jobType === 'EXPORT'))
  if (job) {
    await canAttachJob(job, generation)
  }
}

async function canAttachJob(job: Job, generation: number = taskGeneration): Promise<boolean> {
  const jobId = job.id
  if (generation !== taskGeneration || taskId.value !== String(job.taskId) || job.jobType !== 'EXPORT' || jobId === undefined) {
    return false
  }
  jobsLoadError.value = null
  exportJob.value = job
  try {
    const issues = (await jobsApi.getIssues(jobId)).content ?? []
    if (generation === taskGeneration) {
      currentIssues.value = issues
    }
  } catch (error) {
    logCaughtError(error, 'export-wizard:request')
    // 问题清单拉取失败不阻断主流程（同导入页 refreshIssues 的兜底口径）
  }
  if (generation !== taskGeneration || taskId.value !== String(job.taskId)) {
    return false
  }
  if (job.status === 'PENDING' || job.status === 'RUNNING') {
    // 恢复的是**在途**作业：服务端此刻仍是上一批文件（作业在终态才写文件）⇒ 推进批次号，
    // 让 `resultsStale` 成立。否则刷新/重进页面后，旧文件会被当成"本次结果"展示与下载。
    jobBatch.value = Math.max(jobBatch.value, resultsBatch.value + 1)
    beginWatchJob(jobId, generation)
  } else {
    stopWatchJob?.()
    stopWatchJob = null
    channelState.value = null
  }
  return true
}

/**
 * 恢复：任务里已存在的 EXPORT 文件即导出结果（刷新不丢）。
 *
 * @returns true = 文件列表已成功读取（列表为空也算成功）；false = 未绑定任务或读取失败。
 *   调用方必须分清"目标任务确实没有导出文件"与"文件列表根本没读到"——
 *   后者若被当成空列表，就会给出假阴性（"暂无导出结果文件"）；沿用它任务的旧列表，则更糟。
 */
async function canLoadExistingResults(): Promise<boolean> {
  if (taskId.value === null) {
    return false
  }
  const generation = taskGeneration
  const forTask = taskId.value
  try {
    const files: TaskFile[] = await tasksApi.getFiles(forTask)
    // 旧任务的文件列表晚到：不得渲染到新任务的结果面
    if (generation !== taskGeneration) {
      return false
    }
    exportResults.value = files
        .filter((file) => file.fileType === 'EXPORT')
        .map((file) => ({
          defCode: file.defCode,
          fileName: file.fileName ?? xlsxFileName(file.defCode, defName(file.defCode)),
          rowCount: file.rowCount ?? 0
        }))
    filesLoadError.value = null
    // 作业在途时服务端仍是**上一批**文件（导出作业在终态才写文件）：此时读到的是旧批次，
    // 不能把旧结果贴上"本批"的标签（否则"重导出前保留旧结果 + 标明代次"就名存实亡）。
    resultsBatch.value = jobRunning.value ? Math.max(1, jobBatch.value - 1) : jobBatch.value
    if (exportResults.value.length > 0 && !activeTab.value) {
      activeTab.value = head(exportResults.value)?.defCode ?? ''
      await nextTick()
      await ensureGridLoaded(activeTab.value)
    }
    return true
  } catch (error) {
    // fail-closed：读不到清单 ≠ 没有文件。保留已有结果面（新作业成功前不抹掉旧结果），
    // 但把原因亮出来并禁止写服务端（保存编辑 / 开始导出），由用户点「重试读取」。
    if (generation === taskGeneration) {
      filesLoadError.value = userFacingErrorText(error, t('views.export.msg.filesListLoadFailed'))
    }
    return false
  }
}

/**
 * 可见重试（清单读取 fail-closed 的配套出口）：重读作业清单与文件清单。
 *
 * 只有读成功才会清掉对应错误（`resumeJobs` / `canLoadExistingResults` 内部负责），
 * 失败则原因继续挂在模板上 —— 不允许"点一下就当好了"。
 */
async function retryLoadLists(): Promise<void> {
  if (taskId.value === null) {
    return
  }
  retryingLists.value = true
  try {
    // 定义列表也要重读：它是"字段是否可用"的唯一来源 —— 只重读文件/作业清单的话，
    // 首轮定义失败时页面会永远停在 0 字段（空白结果页无出口）。
    await canLoadDefinitions()
    await resumeJobs()
    await canLoadExistingResults()
  } finally {
    retryingLists.value = false
  }
}

/**
 * 换任务时的页面态清理：上一个任务的导出结果/勾选/激活标签/表格缓存/在途下载集合一律不带到目标任务上。
 *
 * `loadedGrids` 必须清：`ensureGridLoaded` 拿它当"已加载"判据，跨任务遇到同名 defCode
 * （如两个任务都有 CURRENCY）时会直接跳过加载，编辑器里就还是**上一个任务**的字节
 * —— "说 A 实际给 B"。
 *
 * 清之前先看 `gridDirty` —— 未保存的在线编辑会随本次切换**丢弃**，
 * 必须显式提醒（READ 风险级的 open/download 不该静默吃掉用户数据）；只提醒、不阻断
 * （README 语义：READ 工具不加阻断门）。提醒后把 `gridDirty` 归零：内容确实已被丢弃，
 * 留着它只会在组件卸载时再报一次"有未保存编辑"的假警报。
 */
function resetTaskScopedState(): void {
  filterLaunchOpen.value = false
  restoredFilterDraft.value = null
  confirmedSelection.value = []
  draftMirrorWarned.value = false
  // 换任务：旧任务的待触发防抖一律作废，不能在新任务上保存旧任务的选择。
  cancelScheduledSelectionSave()
  taskGeneration += 1
  // 换任务 = 详情重新起飞：在新任务 `enterPage` 之前，本页不得对外的"详情已应用"作任何背书
  taskDetailReady.value = false
  if (gridDirty) {
    ElMessage.warning(t('views.export.msg.unsavedDiscarded'))
    gridDirty = false
    gridDirtyBy = 'user'
  }
  jobBatch.value = 1
  resultsBatch.value = 1
  filesLoadError.value = null
  jobsLoadError.value = null
  retryingLists.value = false
  exportResults.value = []
  checkedDefs.value = []
  activeTab.value = ''
  loadedGrids.clear()
  // 在途载入也是任务级：旧任务的下载/解析不能给新任务的 `sheet.current` 交底（L-115）。
  // 旧 promise 仍会自行收尾（finally 里有 `gridLoads.get(code) === run` 身份守卫），不会误删新条目。
  gridLoads.clear()
  // 在途集合也是任务级状态：跨任务改绑后残留的是**旧任务**的编码，AI 侧 preflight 读到它会把
  // 「旧任务在途的同码下载」当成新任务的在途，回灌 ack 分支②的"无需重试"（同源失真），
  // 用户侧 downloadOne 也会被误拦。复位安全：在途 promise 的 finally 走 `releaseDownloadSlot`
  // （只在"槽还是自己那一格"时复位）、`Set.delete` 幂等，中途清空不会误改新任务的状态。
  inFlightDownloads.clear()
  downloading.value = null
  // 任务级 loading 标志（N1）：在途操作的 finally 有"仅同代次复位"的守卫，换任务后不会自己清；
  // 不复位就是新任务页面上的按钮永久转圈（下一步/保存编辑，直到刷新页面）。
  persisting.value = false
  savingFiles.value = false
}

/**
 * 改绑时停掉**上一个任务**的作业跟踪并清空作业面板。
 *
 * 为什么必须做：`stopWatchJob` 原先只在组件卸载或新作业启动时调用，旧 watcher 会跨改绑继续
 * 轮询旧作业，其 `onFinal → refreshResults` 还会按**新** taskId 重载并 `loadedGrids.clear()`
 * ——既把新任务的未保存编辑冲掉，又在界面上显示另一个任务的作业号/进度。
 */
function stopJobWatchForTaskSwitch(): void {
  stopWatchJob?.()
  stopWatchJob = null
  exportJob.value = null
  currentIssues.value = []
  channelState.value = null
}

/**
 * 在途任务绑定记录。
 *
 * 为什么需要：绑定的"完成"由两方各自判据。`navigate_to` 侧等的是 `waitForTaskBound`
 * （只认 `workspace.taskId`），它在**同步绑定的那一刻**就放行；而本页的 `loadTask` /
 * `canLoadExistingResults` 还在路上。此窗口内同任务的 `open`/`download` 若因
 * `target === taskId.value` 直接放行，读到的就是刚被清空的 `exportResults=[]` ——
 * 报出"该任务现有导出结果：（无）"这种**带着任务号、更具误导性的假阴性**（探针实测）。
 */
let inFlightBinding: { taskId: string; promise: Promise<TaskLoadOutcome> } | null = null

/**
 * 绑定目标任务并**等详情与导出结果加载完**（watch 与跨任务执行器共用这一条链路）。
 *
 * 顺序与 `onMounted` 一致：先同步改绑（workspace + 路由 query），再拉详情与文件列表。
 * 返回加载结局供调用方判定（执行器在读 `exportResults` 之前必须拿到这个结论）；
 * 同时把"在途"登记进 {@link inFlightBinding}，供**由他人发起**绑定的场景（watch 路径）
 * 在紧随的动作里等待。
 */
async function applyTaskBinding(id: string, preloaded?: Task): Promise<TaskLoadOutcome> {
  // 交互专项：换任务 ⇒ 旧任务的表格预览一律失效（不允许拿旧计划改新任务的数据）
  useAiStore().onSheetPageLeft()
  resetTaskScopedState()
  stopJobWatchForTaskSwitch()
  taskId.value = id
  workspace.setTaskId(id, 'EXPORT', null)
  const promise = (async (): Promise<TaskLoadOutcome> => {
    await router.replace({name: 'export-wizard', query: {taskId: String(id)}})
    return await loadTask(preloaded)
  })()
  inFlightBinding = {taskId: id, promise}
  try {
    return await promise
  } finally {
    // 只清理自己那一次登记（交错时会话已被后一次覆盖，不能误清别人）
    if (inFlightBinding?.promise === promise) {
      inFlightBinding = null
    }
  }
}

// ── 步骤导航与持久化 ───────────────────────────────────────────────────────────

/** 按步骤下标补齐该步的懒加载数据（写侧切步 `goStep` 与只读查看 `viewStep` 共用同一个钩子）。 */
async function ensureStepLoaded(index: number): Promise<void> {
  if (index === 1) {
    await refreshResults()
  }
}

/**
 * 步骤推进的结构化结局：goStep **永不 reject**（失败也 resolve，模板 `:14`
 * 直接绑定 `@prev`，reject 会变未处理拒绝）。
 * - persistStepData 失败 ⇒ **阻断推进**（配置选择未落库，不能把未确认的选择当成权威事实）；
 * - syncStepToBackend 失败 ⇒ **不阻断**，但回灌/界面附带警告（网络抖动不得卡死向导）。
 */
interface StepAdvanceOutcome {
  /** 界面步骤是否真的推进了 */
  ok: boolean
  /** persistStepData 失败 ⇒ 阻断推进的原因 */
  reason?: string
  /** persistStepData 失败 ⇒ 阻断推进的用户界面文案 */
  displayReason?: string
  /** syncStepToBackend 失败 ⇒ 不阻断，调用方须把该中文警告带进模型回灌 */
  syncWarning?: string
}

/**
 * 推进到目标步骤（界面「下一步」与 AI `confirm_step` 共用）。
 *
 * @param guard 存活判据（AI 通道的预算到点 / 停止）：落库 await 之后、写步骤之前再问一次 ——
 *   已作废 ⇒ 不切步骤、不写工作区（"超时/已停止"不得被迟到的步骤推进推翻）。
 */
async function goStep(next: number, guard?: () => boolean): Promise<StepAdvanceOutcome> {
  if (next < 0 || next >= STEP_KEYS.length) {
    return {ok: false, reason: `目标步骤 ${next} 不在导出向导范围内`}
  }
  // 代次捕获（N2 导出孪生）：落库与步骤同步都是 await，换任务后不得把 A 的推进/响应算到 B 上
  const generation = taskGeneration
  const forTask = taskId.value
  // D7：先落库当前步数据再切步 —— persist 失败时界面必须停在原步（阻断推进）。
  const persisted = await persistStepData(generation, forTask, guard)
  if (generation !== taskGeneration) {
    return {
      ok: false,
      reason: persisted.persisted
          ? '任务已切换，本次未推进步骤（配置选择已保存到原任务）'
          : '任务已切换，本次未推进步骤'
    }
  }
  if (!persisted.ok) {
    return {
      ok: false,
      reason: persisted.reason ?? '保存配置选择失败',
      displayReason: persisted.displayReason
    }
  }
  if (guard?.() === true) {
    return {ok: false, reason: '前端工具预算已到点或本轮已停止：步骤未推进（工作区与页面步骤均未改动）'}
  }
  stepIndex.value = next
  workspace.setStep(STEP_KEYS[next] ?? null)
  // ensureStepLoaded 不纳入结局（D7）：懒加载/结果刷新失败不改变"步骤已推进"的事实，
  // 由页面自身错误提示承载，发后不管。
  void ensureStepLoaded(next)
  // D7/D8：服务端 currentStep 同步失败不阻断界面，但警告必须可见、可回灌。
  const synced = await syncStepToBackend(generation, forTask)
  if (generation !== taskGeneration) {
    return {ok: false, reason: '任务已切换，本次未推进步骤'}
  }
  if (!synced.ok) {
    const syncWarning = '步骤已推进但服务端步骤同步失败，下次切步会重试'
    ElMessage.warning(t('views.export.msg.stepSyncWarning'))
    return {ok: true, syncWarning}
  }
  return {ok: true}
}

/**
 * 只读态点节点查看：只切本地步骤 + 补齐该步数据，**零服务端写入**。
 *
 * 与 `goStep` 的分工（终案"点节点 = 查看，不是编辑"）：不调 `persistStepData`（不落库配置选择）、
 * 不调 `workspace.setStep`（不把浏览动作写进 AI 渐进披露集）、不调 `syncStepToBackend`（不发 `PUT /step`）
 * —— 刷新后浏览位置仍以后端 `currentStep` 为准。
 * 结果步的标签懒加载仍走 `onTabChange → ensureGridLoaded`（`ensureStepLoaded(1)` 只负责刷结果与首个标签）。
 */
async function viewStep(index: number): Promise<void> {
  if (index < 0 || index >= STEP_KEYS.length) {
    return
  }
  stepIndex.value = index
  await nextTick()
  await ensureStepLoaded(index)
}

/**
 * 把当前步骤写回任务（`PUT /tasks/{id}/step`）。
 *
 * 为什么必须有这一步：后端 `currentStep` 是刷新恢复与 AI 上下文（`task:EXPORT/<step>` 的
 * 渐进披露子集）的唯一权威；只在前端切步不进后端，刷新会退回首步、且模型拿到的是旧步骤。
 *
 * **代次纪律（N2，与导入同形）**：任务号入口捕获、响应写回前复检 —— A 的步骤响应晚到时
 * 不得写进 B 的 `task.value`（那会让 B 的只读态/按钮按 A 的状态算）。
 */
async function syncStepToBackend(
    generation: number = taskGeneration,
    forTask: string | null = taskId.value
): Promise<{ ok: boolean; reason?: string }> {
  if (forTask === null) {
    return {ok: true}
  }
  const step = STEP_KEYS[stepIndex.value]
  if (!step) {
    return {ok: true}
  }
  try {
    const updated = await tasksApi.goToStep(forTask, step)
    if (generation === taskGeneration) {
      task.value = updated
    }
    return {ok: true}
  } catch (error) {
    logCaughtError(error, 'export-wizard:request')
    // 单点提示 —— 本函数**不自弹**，由调用方
    // goStep 只弹一条 warning（全仓仅两个调用方：Export/Import 向导的 goStep，不留静默路径）。
    // 结构化失败结局照常返回，由 goStep 带进回灌/界面。
    const reason = userFacingErrorText(error, t('api.error.safeUnknown'))
    return {ok: false, reason}
  }
}

/**
 * 保存当前选择并立即打开筛选（**不**切步、不发步骤 PUT）。
 *
 * 顺序是硬要求：非空校验 → `persistStepData`/`selectDefs` 成功 → 打开筛选。
 * 保存仍在途或失败时不得打开；取消只关窗，任务仍停在 SELECT_DEFS。
 */
async function saveSelectionAndOpenFilter(guard?: () => boolean): Promise<StepAdvanceOutcome> {
  if (selectedDefs.value.length === 0) {
    return {
      ok: false,
      reason: '未选择任何配置项',
      displayReason: t('views.export.msg.pickAtLeastOne')
    }
  }
  const generation = taskGeneration
  const forTask = taskId.value
  await waitForSelectionSave()
  if (generation !== taskGeneration || forTask !== taskId.value) {
    return {ok: false, reason: '任务已切换，本次未打开筛选'}
  }
  const persisted = await persistCurrentSelectionStable(generation, forTask, guard)
  if (generation !== taskGeneration || forTask !== taskId.value) {
    return {
      ok: false,
      reason: persisted.persisted
          ? '任务已切换，配置选择已保存到原任务，本次未打开筛选'
          : '任务已切换，本次未打开筛选'
    }
  }
  if (!persisted.ok) {
    return {
      ok: false,
      reason: persisted.reason ?? '保存配置选择失败',
      displayReason: persisted.displayReason
    }
  }
  if (persisted.abandoned || guard?.() === true) {
    return {ok: false, reason: '前端工具预算已到点或本轮已停止：选择已保存，筛选未打开'}
  }
  if (persisted.hasLaterEdits) {
    return {ok: false, reason: '选择仍在变化，本次未打开筛选，请重试'}
  }
  selectionInitialized.value = true
  workspace.setSelectionInitialized(true)
  filterLaunchOpen.value = true
  return {ok: true}
}

async function nextStep(): Promise<void> {
  if (!taskDetailReady.value && taskId.value !== null) {
    const generation = taskGeneration
    const loaded = await loadTask()
    if (generation !== taskGeneration) {
      ElMessage.warning(t('views.export.msg.saveAborted'))
      return
    }
    if (!loaded.taskOk || !taskDetailReady.value) {
      ElMessage.warning(t('views.export.msg.taskLoadFailed'))
      return
    }
  }
  if (stepIndex.value === 0) {
    const opened = await saveSelectionAndOpenFilter()
    if (!opened.ok) {
      ElMessage.warning(opened.displayReason ?? opened.reason ?? t('api.error.safeUnknown'))
    }
    return
  }
  const outcome = await goStep(stepIndex.value + 1)
  if (!outcome.ok) {
    ElMessage.warning(outcome.displayReason ?? outcome.reason ?? t('api.error.safeUnknown'))
  }
}

/**
 * 配置选择落库（后端是选中集的权威存储；筛选输入只由启动确认卡冻结）。返回结构化结局。
 *
 * <p>任务号与代次在**入口固定**，并交给统一串行链；每个排队项都带自己的编码快照，写前复检
 * 代次/任务，绝不把新任务的选择写到旧任务。保存期间仍有更晚编辑时补存最新快照，结果用
 * `savedCodes` / `currentCodes` / `hasLaterEdits` 区分"已保存快照"与"后续未保存编辑"。
 *
 * <p>`persisted=true` 表示服务端确实已写入：即使随后任务切换、预算到点或任务详情刷新失败，
 * 调用方也不得再声称"未写入"。
 *
 * @param guard 存活判据（AI 通道的预算到点 / 停止）：写入成功之后只决定是否同步工作区，
 *   不回滚已经落库的事实。
 */
async function persistStepData(
    generation: number = taskGeneration,
    forTask: string | null = taskId.value,
    guard?: () => boolean
): Promise<SelectionPersistResult> {
  if (forTask === null) {
    return {ok: true}
  }
  if (!taskDetailReady.value) {
    return {ok: false, reason: '任务详情尚未恢复，本次未保存或推进', displayReason: t('views.export.msg.taskLoadFailed')}
  }
  return await persistCurrentSelectionStable(generation, forTask, guard)
}

// ── 第 2 步：筛选启动与导出作业 ────────────────────────────────────────────────

/**
 * 真实作业绑定成功后进入导出步骤：先按权威任务详情收口页面步骤，详情未确认时才保留本页可见的
 * 导出步并明确告知未确认；随后后台重读任务对账。AI `export.syncJob` 与人工 `onFilterLaunched`
 * 共用本函数，不各自维护步骤推进。
 *
 * @returns `synced` / `unchanged` / `unconfirmed`；未绑定、旧代次或任务已切换时为 `null`
 */
async function enterExportAfterJob(
    job: Job,
    generation: number = taskGeneration
): Promise<'synced' | 'unchanged' | 'unconfirmed' | null> {
  if (!await canAttachJob(job, generation)) {
    return null
  }
  if (generation !== taskGeneration || taskId.value !== String(job.taskId)) {
    return null
  }
  // 只有在同一任务/代次且真实绑定成功后才推进新任务状态（旧代次迟到必须零写）。
  // 幂等推进：在途 Job 已在 canAttachJob 内推进过一次，这里取同一语义，避免批次跳号。
  jobBatch.value = Math.max(jobBatch.value, resultsBatch.value + 1)
  // 先按权威任务详情收口步骤；详情未确认时才保留本页可见的导出步并明确告知未确认。
  const stepState = await syncStepFromAuthoritativeTask(generation)
  if (generation !== taskGeneration || taskId.value !== String(job.taskId)) {
    return null
  }
  if (stepState === 'unconfirmed') {
    stepIndex.value = 1
    workspace.setStep(STEP_KEYS[1])
    ElMessage.warning(t('views.export.msg.jobStepUnconfirmed'))
  }
  if (stepIndex.value === 1) {
    try {
      await ensureStepLoaded(1)
    } catch (error) {
      logCaughtError(error, 'export-wizard:request')
    }
  }
  // 等待结果刷新期间可能已切换任务：仅同代次/同任务才启动权威对账并回灌成功。
  if (generation !== taskGeneration || taskId.value !== String(job.taskId)) {
    return null
  }
  // 后台对账：服务端在建作业事务内已写 EXPORT；刷新任务快照与结果面。
  void loadTask().catch((error) => {
    logCaughtError(error, 'export-wizard:request')
  })
  return stepState
}

/**
 * 筛选弹窗返回**真实 Job** 后才进入执行步骤：关窗、本地切到 EXPORT 并同步工作区、
 * 接入既有作业跟踪，再后台重读任务按服务端状态对账。
 *
 * 作业尚未创建（取消/校验失败/拒绝）时走不到这里，任务保持 SELECT_DEFS。
 */
async function onFilterLaunched(job: Job): Promise<void> {
  filterLaunchOpen.value = false
  if (job.id === undefined || taskId.value === null || taskId.value !== String(job.taskId)
      || job.jobType !== 'EXPORT') {
    return
  }
  await enterExportAfterJob(job, taskGeneration)
}

function beginWatchJob(rawJobId: number | string, generation: number = taskGeneration): void {
  stopWatchJob?.()
  currentIssues.value = []
  const jobId = toTaskIdText(rawJobId)
  if (taskId.value === null || jobId === null || generation !== taskGeneration) {
    return
  }
  const forTask = taskId.value
  stopWatchJob = watchJob({
    taskId: forTask,
    jobId,
    onProgress: (payload) => {
      if (generation !== taskGeneration || exportJob.value?.id !== jobId) {
        return
      }
      if (exportJob.value) {
        exportJob.value = {...exportJob.value, status: 'RUNNING', progress: payload.processed, total: payload.total}
      }
    },
    onSnapshot: (job) => {
      if (generation !== taskGeneration || exportJob.value?.id !== jobId) {
        return
      }
      exportJob.value = job
    },
    onChannel: (state) => {
      if (generation !== taskGeneration || exportJob.value?.id !== jobId) {
        return
      }
      channelState.value = state
    },
    onFinal: async (job) => {
      if (generation !== taskGeneration || exportJob.value?.id !== jobId) {
        return
      }
      exportJob.value = job
      try {
        const issues = (await jobsApi.getIssues(jobId)).content ?? []
        if (generation === taskGeneration && exportJob.value?.id === jobId) {
          currentIssues.value = issues
        }
      } catch (error) {
        logCaughtError(error, 'export-wizard:request')
        // 问题清单失败不阻断结果文件与任务状态刷新
      }
      if (generation !== taskGeneration || exportJob.value?.id !== jobId) {
        return
      }
      if (job.status === 'COMPLETED') {
        ElMessage.success(t('views.export.msg.exportDone'))
        await refreshResults()
        if (generation !== taskGeneration || exportJob.value?.id !== jobId) {
          return
        }
      } else if (job.status === 'FAILED') {
        ElMessage.error(t('views.export.msg.exportFailed'))
      } else {
        ElMessage.info(t('views.export.msg.exportCancelled'))
      }
      // 任务状态由后端 JobTerminalWriter 联动作业终态，这里一律刷新快照（失败也要显示 FAILED），
      // 与导入页 refreshTaskSnapshot 同口径（补上 workspace.setTaskId 状态同步与
      // try/catch 兜底 —— getTask 失败时不再裸 reject）；刷新后 isReadOnly 才能在场内随导出成功翻为 true。
      if (forTask !== null && generation === taskGeneration) {
        try {
          const snapshot = await tasksApi.getTask(forTask)
          if (generation === taskGeneration) {
            task.value = snapshot
            workspace.setTaskId(forTask, 'EXPORT')
            // 状态单独写回（`buildContext` 顶层上报 ⇒ 后端获得最新任务状态）。
            // 不能只靠 setTaskId 的第三参：那条路径只在"绑定任务时"带一次状态，终态后刷新到的
            // COMPLETED/FAILED 就丢在这里，下一轮预检与业务展示会使用过期事实。
            workspace.setTaskStatus(snapshot.status)
          }
        } catch (error) {
          logCaughtError(error, 'export-wizard:request')
          // 任务快照刷新失败不阻断作业结果的展示（同导入页 refreshTaskSnapshot 口径）
        }
      }
    }
  })
}

async function refreshResults(): Promise<void> {
  const generation = taskGeneration
  loadedGrids.clear()
  // 结果面被整批重载（作业完成 / 重新进入导出步）⇒ 表格内容会被服务端文件替换，
  // 之前"未保存"的在线编辑事实上已不存在。脏标记必须同时归零：否则新加的判脏闸会
  // 把每次重导出都拦成"有未保存编辑"，而用户根本没有可保存的内容。
  gridDirty = false
  gridDirtyBy = 'user'
  await canLoadExistingResults()
  if (generation !== taskGeneration) {
    return
  }
  const first = head(exportResults.value)?.defCode ?? ''
  if (first) {
    activeTab.value = first
    await nextTick()
    await ensureGridLoaded(first)
  }
}

async function cancelJob(): Promise<void> {
  // 纵深防御 —— 导出侧不可达
  // （EXPORT 单作业类型，任务 CANCELLED ⟹ 该作业同事务 CANCELLED，无「在途残留」窗口），
  // 本守卫与同形未守卫代码对称收口，非「修复可达漏洞」。
  if (isReadOnly.value) {
    ElMessage.info(t('views.export.msg.taskEndedNoCancel'))
    return
  }
  const jobId = exportJob.value?.id
  if (jobId === undefined) {
    return
  }
  const confirmed = await confirmIrreversible({
    title: t('views.export.dialog.cancelTitle'),
    message: t('views.export.dialog.cancelMessage'),
    ack: t('views.export.dialog.cancelAck'),
    confirmText: t('views.export.dialog.cancelConfirm'),
    cancelText: t('views.export.dialog.cancelKeep')
  })
  if (!confirmed) {
    return
  }
  try {
    await jobsApi.cancelJob(jobId)
    ElMessage.info(t('views.export.msg.cancelRequested'))
  } catch (error) {
    ElMessage.warning(userFacingErrorText(error, t('views.export.msg.cancelFailed')))
  }
}

// ── 结果表格（懒加载 + 编辑） ──────────────────────────────────────────────────

/**
 * S2-1：本函数**返回真实结局**，不再把失败只吞进 `ElMessage` —— 调用方
 * `PAGE_HANDLER_OPEN_EXPORT_EDITOR` 的 handler 必须据此回灌，否则引擎加载失败时会向模型
 * 谎报"已打开在线编辑器"（B-07 让 `waitForReady` 必结算后，这条吞错路径由不可达变可达）。
 * `error` 使用安全 i18n 兜底，异常原文只进脱敏日志。
 * `ElMessage.error`（用户可见）与 `loadedGrids` 回滚（允许重试）保留不变。
 *
 * 与预算的关系（S2-2 后同值，如实登记）：`SpreadGrid` 的就绪看门狗同为 60s
 * （`READY_TIMEOUT_MS`），而前端工具预算折算后也是 60s（120s − 60s）——两者同值时预算可能
 * 先到，那次回灌会是**通用超时文案**（同样声明"结局未知"、不谎报），本函数的失败结局来不及
 * 被回灌；只有预算后到时才会回灌下面 handler 产出的"表格未就绪 + 安全兜底"。
 *
 * <p>**L-115 并发去重**：并发调用会拿到"已加载"的假肯定 —— 后来者若据此提前放行，读到的是
 * 还没载入的空表。故这里按 code 记住在途 promise：后来者**等同一个结局**，而不是提前放行；
 * `loadedGrids` 只在 `loadFromXlsx` **成功之后**置位（"在途"≠"已载入"，见 C2）。
 */
const gridLoads = new Map<string, Promise<{ ok: boolean; error: string }>>()

function ensureGridLoaded(code: string): Promise<{ ok: boolean; error: string }> {
  if (!code) {
    return Promise.resolve({ok: false, error: '缺少配置编码'})
  }
  const inFlight = gridLoads.get(code)
  if (inFlight) {
    return inFlight
  }
  if (loadedGrids.has(code)) {
    return Promise.resolve({ok: true, error: ''})
  }
  const run = loadGrid(code)
  gridLoads.set(code, run)
  void run.finally(() => {
    if (gridLoads.get(code) === run) {
      gridLoads.delete(code)
    }
  })
  return run
}

async function loadGrid(code: string): Promise<{ ok: boolean; error: string }> {
  if (taskId.value === null) {
    return {ok: false, error: '当前未绑定任务，无法读取结果文件'}
  }
  const generation = taskGeneration
  const forTask = taskId.value
  const grid = gridRefs[code]
  if (!grid) {
    return {ok: false, error: `${code} 的结果表格组件未挂载（请重开该标签页重试）`}
  }
  let fieldsProblem = fieldsUnavailableReason(code)
  // 启动窗：定义列表在途时等它就绪再判定（否则"定义还没回来"会被当成"0 字段"直接失败，
  // 且定义到达后没人重试 ⇒ 整页空白）。到点仍未就绪 ⇒ 仍按 fail-closed 失败。
  if (fieldsProblem !== null && defOf(code) === null && defsInFlight !== null) {
    await canAwaitDefinitionsReady()
    if (generation !== taskGeneration) {
      return {ok: false, error: '任务已切换，本次结果未载入'}
    }
    fieldsProblem = fieldsUnavailableReason(code)
  }
  // 字段闸（fail-closed）：0 字段时 `loadFromXlsx` 会"成功"载入一张 0 列的表，随后
  // `toXlsxBlob()` 是空工作簿 —— 下载给用户空文件、保存则覆盖服务端真实结果。
  if (fieldsProblem !== null) {
    const reason = `${fieldsProblem}：无法把结果文件映射成表格列，本次未按 0 字段载入（否则会产出空文件）`
        + '。请确认定义列表已加载后重试'
    ElMessage.error(reason)
    return {ok: false, error: reason}
  }
  try {
    const blob = await tasksApi.downloadFile(forTask, code)
    // 下载在途时换了任务：旧任务的字节不得画进新任务的面板
    if (generation !== taskGeneration) {
      return {ok: false, error: '任务已切换，本次结果未载入'}
    }
    const {missingHeaders} = await grid.loadFromXlsx(blob, fieldsOf(code))
    if (generation !== taskGeneration) {
      return {ok: false, error: '任务已切换，本次结果未载入'}
    }
    // 内容真的进了表格才置位（在下载前就置位会让在途保存写空工作簿）
    loadedGrids.add(code)
    if (missingHeaders.length > 0) {
      ElMessage.warning(t('views.export.msg.missingHeaders', {code, headers: missingHeaders.join(', ')}))
    }
    // 交互专项：重跑导出 / 换任务重载 ⇒ 旧预览立即失效（硬闸仍是 previewId）
    useAiStore().onSheetReloaded(code)
    return {ok: true, error: ''}
  } catch (error) {
    if (generation === taskGeneration) {
      loadedGrids.delete(code)
      const reason = userFacingErrorText(error, t('api.error.safeUnknown'))
      ElMessage.error(reason)
      return {ok: false, error: reason}
    }
    return {ok: false, error: '任务已切换，本次结果未载入'}
  }
}

function onTabChange(name: string | number): void {
  // B12：换到另一张表 ⇒ 旧预览计划失效（切回同一张表不动）
  useAiStore().onSheetTabChanged(String(name))
  void ensureGridLoaded(String(name))
}

/** B12：用户换选区 ⇒ 选区作用域的预览计划失效（整表/条件计划不受影响）。 */
function onGridSelectionChanged(defCode: string): void {
  useAiStore().onSheetSelectionChanged(defCode)
}

/**
 * 表格内容变化（来源见 `SpreadGrid` 的 `data-changed` 载荷）。
 *
 * `origin === 'ai'` = AI 在预览卡上应用后的落笔：工作区动作记给 `AI`，判脏闸回执点名
 * "AI 的改动尚未保存"，不再把模型自己的写入说成"用户未保存编辑"。
 */
function onGridChanged(origin: 'user' | 'ai' = 'user'): void {
  const wasDirty = gridDirty
  const wasAiOnly = wasDirty && gridDirtyBy === 'ai'
  gridDirty = true
  if (origin === 'user') {
    gridDirtyBy = 'user'
  } else if (!wasDirty) {
    gridDirtyBy = 'ai'
  }
  workspace.bumpVersion()
  if (!wasDirty) {
    // 契约联动：同一批编辑只记一次；来源按实际写入者记（AI 的写入不得冒充用户动作）
    workspace.touch(
        origin === 'ai'
            ? 'AI 已把改动写入导出结果表格（尚未保存到服务端文件）'
            : '导出结果表格内容已修改（尚未保存到服务端文件）',
        origin === 'ai' ? 'AI' : 'UI'
    )
  } else if (origin === 'user' && wasAiOnly) {
    // 之前只有 AI 写过，现在用户也改了：补一条「界面」来源，别让用户改动挂在 AI 名下
    workspace.touch('导出结果表格内容已修改（尚未保存到服务端文件）', 'UI')
  }
  // AI 表格工具治理 §5.4：手改之后重算「AI 改动 / 你的改动」的现算部分（只计数，不记坐标）
  void useAiStore().refreshSheetApplied(activeTab.value)
}

/**
 * 一次取字节的结局：字节来源（在线编辑表格 / 服务端导出文件）+ 服务端记录行数。
 *
 * `source` 是"真实 0 行 / 未载入 / 失败"三态可区分的载体：
 * - `grid` = 表格里确实是这个文件（含在线编辑）⇒ 行数以表格为准，`rowCount` 仅作服务端参考；
 * - `server` = 该标签未载入（或载入失败）⇒ 回落服务端导出文件字节；`rowCount === 0` 是
 *   **真实的空结果**，不是"没载入"；
 * - 失败一律 throw（调用方必须显式失败，不允许产出空文件）。
 */
interface XlsxSource {
  blob: Blob
  fileName: string
  source: 'grid' | 'server'
  /** 服务端记录的行数（file.rowCount；缺失记 0） */
  rowCount: number
}

class SafeDownloadError extends Error {
}

function downloadErrorText(error: unknown, fallback: string): string {
  if (error instanceof SafeDownloadError) {
    logCaughtError(error, 'export-wizard:download')
    return error.message
  }
  return userFacingErrorText(error, fallback)
}

/**
 * 取某配置项的下载用 xlsx：**先确保表格已载入**，载入不了才回落服务端字节。
 *
 * 修复面：只要表格组件在就直接 `toXlsxBlob()` 时，未载入的标签返回的是**空工作簿**，
 * 于是"下载"静默产出空文件（用户以为拿到了导出结果）。现在：
 * 1. 表格已载入 ⇒ 用表格当前内容（在线编辑不丢）；
 * 2. 表格未载入/载入失败 ⇒ 回落 `GET /tasks/{id}/files/{code}` 的服务端字节；
 * 3. 回落也失败 ⇒ 抛错点名"未载入原因 + 回落失败原因"，批量调用方整批不下载。
 */
async function buildGridXlsx(
    grid: GridApi,
    code: string,
    forTask: string | null,
    fileName: string,
    rowCount: number,
    isSwitched: () => boolean
): Promise<XlsxSource> {
  const loaded = await ensureGridLoaded(code)
  if (isSwitched()) {
    throw new SafeDownloadError(t('views.export.msg.taskSwitchedNoDownload'))
  }
  if (loaded.ok) {
    const blob = await grid.toXlsxBlob()
    if (isSwitched()) {
      throw new SafeDownloadError(t('views.export.msg.taskSwitchedNoDownload'))
    }
    return {blob, fileName, source: 'grid', rowCount}
  }
  const loadReason = loaded.error || t('views.export.msg.gridNotLoaded')
  if (forTask === null) {
    throw new SafeDownloadError(t('views.export.msg.downloadNotLoadedNoTask', {code, reason: loadReason}))
  }
  let fallback: Blob
  try {
    fallback = await tasksApi.downloadFile(forTask, code)
  } catch (error) {
    throw new SafeDownloadError(t('views.export.msg.downloadFallbackFailed', {
      code,
      reason: loadReason,
      error: userFacingErrorText(error, t('views.export.msg.downloadFailed'))
    }))
  }
  if (isSwitched()) {
    throw new SafeDownloadError(t('views.export.msg.taskSwitchedNoDownload'))
  }
  return {blob: fallback, fileName, source: 'server', rowCount}
}

async function buildXlsx(code: string): Promise<XlsxSource> {
  const item = exportResults.value.find((entry) => entry.defCode === code)
  const fileName = item?.fileName ?? xlsxFileName(code, defName(code))
  const rowCount = item?.rowCount ?? 0
  // 字段闸（fail-closed）：0 字段时表格里没有任何列，`toXlsxBlob()` 是空工作簿；服务端回落
  // 也无法确认内容口径 ⇒ 一律失败，绝不产出空文件（否则"下载"给用户一个空 xlsx，
  // 或让上游把这批空字节当成新结果）。
  const fieldsProblem = fieldsUnavailableUiReason(code)
  if (fieldsProblem !== null) {
    throw new SafeDownloadError(t('views.export.msg.cannotBuildExportFile', {code, problem: fieldsProblem}))
  }
  // 任务号与代次在**入口**捕获：`ensureGridLoaded` / `toXlsxBlob` / 回落下载都是 await，
  // 期间换任务会把 A 的表格字节（或 A 的结果文件）当成 B 的文件交出去。代次一变即中止。
  const generation = taskGeneration
  const forTask = taskId.value
  const isSwitched = (): boolean => generation !== taskGeneration || forTask !== taskId.value
  const grid = gridRefs[code]
  if (grid) {
    return await buildGridXlsx(grid, code, forTask, fileName, rowCount, isSwitched)
  }
  if (forTask === null) {
    throw new SafeDownloadError(t('views.export.msg.noTask'))
  }
  const blob = await tasksApi.downloadFile(forTask, code)
  if (isSwitched()) {
    throw new SafeDownloadError(t('views.export.msg.taskSwitchedNoDownload'))
  }
  return {blob, fileName, source: 'server', rowCount}
}

/** 逐码的字节来源说明（AI 回执用：发起时即可区分"在线编辑内容 / 回落服务端 / 0 行"）。 */
function describeDownloadSource(code: string): string {
  const item = exportResults.value.find((entry) => entry.defCode === code)
  const rows = item === undefined
      ? '服务端行数未知'
      : item.rowCount === 0
          ? t('views.export.msg.serverRowsZero')
          : t('views.export.msg.serverRows', {count: item.rowCount})
  return gridRefs[code] && loadedGrids.has(code) ? `${code} = 在线编辑后的当前表格（${rows}）` : `${code} = 标签未载入，回落服务端导出文件字节（${rows}）`
}

function describeDownloadSources(codes: readonly string[]): string {
  return codes.map(describeDownloadSource).join('；')
}

/** 下载成功 toast 的成文（含字节来源与真实行数 —— 三态可区分，文案全部走 locale）。 */
function downloadedText(info: XlsxSource): string {
  return t('views.export.msg.downloadedWithNote', {
    name: info.fileName,
    origin: info.source === 'grid'
        ? t('views.export.msg.sourceGrid')
        : t('views.export.msg.sourceServerFallback'),
    rows: info.rowCount === 0
        ? t('views.export.msg.serverRowsZero')
        : t('views.export.msg.serverRows', {count: info.rowCount})
  })
}

/** 一次下载的结局（确定性面：字节构建 + 交给浏览器下载链路这一步是否成功）。 */
type DownloadOutcome =
    | { ok: true; fileName: string; source: 'grid' | 'server'; rowCount: number }
    | { ok: false; reason: string }

/**
 * 一次下载**发起时**的「结果批次绑定」：批次号 + 任务代次 + 任务号。
 *
 * 为什么需要：`buildXlsx`（表格载入 / 服务端回落）与 `zipBlobs` 都是 await —— 期间一个导出作业
 * 完成会把**新一批**结果整批铺开（`resultsBatch` 前进、`exportResults` 整体替换）。没有这道绑定，
 * 构建晚到的字节照样交给浏览器 ⇒ 用户 / AI 拿到的是"上一批"的导出文件，而页面已显示新批次。
 */
interface DownloadBinding {
  batch: number
  generation: number
  task: string | null
}

function captureDownloadBinding(): DownloadBinding {
  return {batch: resultsBatch.value, generation: taskGeneration, task: taskId.value}
}

/** 本次下载的绑定是否已失效（批次被换掉 / 任务被换掉 ⇒ 已构建的字节不属于当前结果面）。 */
function isDownloadBindingBroken(binding: DownloadBinding): boolean {
  return binding.batch !== resultsBatch.value
      || binding.generation !== taskGeneration
      || binding.task !== taskId.value
}

/**
 * 下载在构建/打包期间被换批**作废**（不是失败）：不触发 `link.click`、不下载旧批次字节。
 *
 * 用独立错误类型而不是普通 `Error`：两侧 `catch` 要把"作废"与"真失败"分开 —— 前者只给一句
 * 简短提示（实际冲突才提示，不新增常驻横幅），也不计入"打包下载失败"。
 */
class DownloadSuperseded extends Error {
  constructor() {
    super(t('views.export.msg.downloadSuperseded', {batch: resultsBatch.value}))
    this.name = 'DownloadSuperseded'
  }
}

/**
 * 「发起」一次下载（**不吞异常**）：取该配置项的当前内容并交给浏览器下载链路。
 *
 * 与 {@link downloadOne} 的分工：本函数不捕获任何异常（`buildXlsx` 的引擎/网络错误、
 * 未绑定任务一律向调用方传播），页面态与 toast 由调用方决定 —— 因此既能支撑用户点击侧的
 * 结局 toast，也能支撑 AI 侧「即发即回」（{@link startDownloadInBackground}）。
 */
async function startDownload(code: string): Promise<XlsxSource> {
  // 发起时绑定结果批次：`buildXlsx` 的 await 期间新一批结果可能已经铺开 ⇒ 作废本次下载
  const binding = captureDownloadBinding()
  const built = await buildXlsx(code)
  if (isDownloadBindingBroken(binding)) {
    throw new DownloadSuperseded()
  }
  downloadBlob(built.blob, built.fileName)
  return built
}

/**
 * 用户侧下载入口（按钮 / 勾选下载 / 全部下载）：在途防重 + 结局 toast。
 *
 * 结局以 {@link DownloadOutcome} 如实捎回 —— 失败不再只是"一条 toast"，而是可被调用方
 * 判读的结构化结局（旧版返回 `void` + 只 toast，是"下载失败却回灌成功"的一半成因，见 W-02）。
 */
async function downloadOne(code: string): Promise<DownloadOutcome> {
  if (!code) {
    ElMessage.warning(t('views.export.msg.pickDownload'))
    return {ok: false, reason: '未提供配置编码'}
  }
  if (inFlightDownloads.has(code)) {
    ElMessage.info(t('views.export.msg.downloadInFlight', {code}))
    return {ok: false, reason: `${code} 的下载已在进行中`}
  }
  inFlightDownloads.add(code)
  const slot = defSlot(code)
  downloading.value = slot
  try {
    const built = await startDownload(code)
    ElMessage.success(downloadedText(built))
    return {ok: true, fileName: built.fileName, source: built.source, rowCount: built.rowCount}
  } catch (error) {
    if (error instanceof DownloadSuperseded) {
      // 批次在构建期间被换掉：只提示一句，不当成失败（也确实没有文件被下载）
      ElMessage.info(error.message)
      return {ok: false, reason: error.message}
    }
    // 服务端异常原文不上屏；本地明确构造的人话错误保留。
    const reason = downloadErrorText(error, t('api.error.safeUnknown'))
    ElMessage.error(reason)
    return {ok: false, reason}
  } finally {
    inFlightDownloads.delete(code)
    releaseDownloadSlot(slot)
  }
}

/**
 * AI 侧「即发即回」：发起下载后**不等**浏览器下载链路的结局。
 *
 * 为什么可以不等：AI 不消费这个结局（`download_export_files` 的回灌只需"已发起"这一事实），
 * 而 `await` 它的代价是回灌被链路拖住 —— 宿主浏览器弹出保存框时回灌 POST
 * 可能 130 秒仍未发出，后端按超时收尾并回"本次调用未获得数据"（假失败，文件其实已落盘）。
 *
 * 迟到的结局只落在**用户侧**：toast + `downloading` 复位 + 在途集合清理。**不新增
 * "迟到结局二次回灌"通道**（`ConfirmGate#submitFrontendResult` 对已决条目一律 409 幂等丢弃），
 * 故下面的 `.catch` 只把真实原因 toast 给用户，绝不再产出一份回执。
 */
function startDownloadInBackground(code: string): void {
  inFlightDownloads.add(code)
  const slot = defSlot(code)
  downloading.value = slot
  startDownload(code)
      .then((built) => {
        ElMessage.success(downloadedText(built))
      })
      .catch((error: unknown) => {
        if (error instanceof DownloadSuperseded) {
          // 换批作废：一句提示即可（不弹错误、也不产出回执）
          ElMessage.info(error.message)
          return
        }
        ElMessage.error(downloadErrorText(error, t('api.error.safeUnknown')))
      })
      .finally(() => {
        inFlightDownloads.delete(code)
        releaseDownloadSlot(slot)
      })
}

/**
 * AI 侧批量打包（`download_export_files` 的 ≥2 码分支）：逐码取当前表格字节 →
 * `zipBlobs` 合成**一个** zip → `downloadBlob` **单次**浏览器下载。
 *
 * 与 {@link startDownloadInBackground} 同一条「即发即回」口径：本函数不 `await`（调用方
 * 立即回灌 ack），落盘成败只落在用户侧（toast + 在途集合清理）—— 即 N 个文件也只产生
 * 一次下载，绕过浏览器对"自动连续下载"的拦截。打包链路与用户侧
 * 「全部打包 zip」完全同源（`buildXlsx` 取在线编辑后的表格 + `zipBlobs`），未保存的编辑不丢。
 */
function startBatchDownloadInBackground(codes: readonly string[]): void {
  const batch = [...codes]
  const task = taskId.value ?? 0
  // 同 `startDownload`：逐码取字节与 `zipBlobs` 都是 await，期间换批即作废整包
  // （否则会把上一批的字节打成 zip 交给浏览器，而页面已显示新一批结果）
  const binding = captureDownloadBinding()
  for (const code of batch) {
    inFlightDownloads.add(code)
  }
  downloading.value = AI_BATCH_DOWNLOAD_SLOT
  Promise.all(batch.map(async (code) => {
    const {blob, fileName} = await buildXlsx(code)
    return {name: fileName, blob}
  }))
      .then((entries) => {
        // 逐码取字节这一段是 await：换批就到此为止，连 zip 都不必合成
        if (isDownloadBindingBroken(binding)) {
          throw new DownloadSuperseded()
        }
        return zipBlobs(entries)
      })
      .then((zipped) => {
        // `zipBlobs` 也是异步：交付浏览器前再复检一次，绝不把上一批的 zip 交出去
        if (isDownloadBindingBroken(binding)) {
          throw new DownloadSuperseded()
        }
        downloadBlob(zipped, `export-${task}.zip`)
        ElMessage.success(t('views.export.msg.zipDownloaded', {count: batch.length}))
      })
      .catch((error: unknown) => {
        if (error instanceof DownloadSuperseded) {
          // 换批作废 ≠ 打包失败：一句提示，且确实一个字节都没交给浏览器
          ElMessage.info(error.message)
          return
        }
        // 整批显式失败：不产出残缺 zip、不下载一部分（否则用户以为拿到了全部文件）
        ElMessage.error(t('views.export.msg.zipBatchFailed', {
          count: batch.length,
          reason: downloadErrorText(error, t('api.error.safeUnknown'))
        }))
      })
      .finally(() => {
        for (const code of batch) {
          inFlightDownloads.delete(code)
        }
        releaseDownloadSlot(AI_BATCH_DOWNLOAD_SLOT)
      })
}

async function downloadChecked(): Promise<void> {
  if (checkedDefs.value.length === 0) {
    ElMessage.warning(t('views.export.msg.pickZipDefs'))
    return
  }
  const batch = [...checkedDefs.value]
  const slot: DownloadSlot = {kind: 'checked'}
  downloading.value = slot
  try {
    if (batch.length === 1) {
      // 单文件：结局（含失败原因）由 `downloadOne` 自己 toast，此处不判读返回值、也不重复报错
      await downloadOne(head(batch) ?? '')
      return
    }
    const entries = await Promise.all(batch.map(async (code) => {
      const {blob, fileName} = await buildXlsx(code)
      return {name: fileName, blob}
    }))
    downloadBlob(await zipBlobs(entries), `export-selected-${taskId.value ?? 0}.zip`)
    ElMessage.success(t('views.export.msg.zipDownloaded', {count: entries.length}))
  } catch (error) {
    ElMessage.error(t('views.export.msg.zipBatchFailed', {
      count: batch.length,
      reason: downloadErrorText(error, t('api.error.safeUnknown'))
    }))
  } finally {
    releaseDownloadSlot(slot)
  }
}

async function downloadAll(): Promise<void> {
  if (exportResults.value.length === 0) {
    ElMessage.warning(t('views.export.msg.noResults'))
    return
  }
  const batch = exportResults.value.map((item) => item.defCode)
  const slot: DownloadSlot = {kind: 'all'}
  downloading.value = slot
  try {
    if (batch.length === 1) {
      // 单文件：结局（含失败原因）由 `downloadOne` 自己 toast，此处不判读返回值、也不重复报错
      await downloadOne(head(batch) ?? '')
      return
    }
    const entries = await Promise.all(batch.map(async (code) => {
      const {blob, fileName} = await buildXlsx(code)
      return {name: fileName, blob}
    }))
    downloadBlob(await zipBlobs(entries), `export-${taskId.value ?? 0}.zip`)
    ElMessage.success(t('views.export.msg.zipDownloaded', {count: entries.length}))
  } catch (error) {
    ElMessage.error(t('views.export.msg.zipBatchFailed', {
      count: batch.length,
      reason: downloadErrorText(error, t('api.error.safeUnknown'))
    }))
  } finally {
    releaseDownloadSlot(slot)
  }
}

/**
 * 把在线编辑结果写回服务端文件（`PUT /tasks/{id}/files/{defCode}`）。
 *
 * 为什么要这一步：后端后续步骤（导入/发布/AI 工具）读的是**服务端文件**，
 * 只在浏览器里改 excel 不回写，别的入口看到的还是旧内容。
 *
 * **读闸**：只写 `loadedGrids` 里的配置项（= `loadFromXlsx` 已成功，表格里确实是这个文件的内容；
 * "下载在途"不在其中）。未载入的表格 `toXlsxBlob()` 是一本空工作簿 —— PUT 上去就是拿空文件
 * 覆盖服务端已有导出结果（下载失败 / 在途 / 只打开部分标签页都会走到这条路径）。
 *
 * **代次闸**：任务号与代次入口捕获，逐项复检 —— `toXlsxBlob()` 是 await，期间换任务时
 * A 的表格字节不得写到 B。
 *
 * **结局口径**：只有"每一个结果文件都成功写回"才算成功并清掉脏标记。校验不过、未载入、
 * 写回失败、任务切换一律算**失败**（如实回报 + 脏标记保留）—— 校验失败只是 `continue` 时，
 * 最后照样 `gridDirty = false` + 成功 toast，等于把"没保存"说成"已保存"。
 */
interface SaveOutcome {
  ok: boolean
  saved: string[]
  skipped: string[]
  invalid: string[]
  /** 定义字段不可用（0 字段）而拒绝写回的配置项 —— 与"未载入"分开，原因不同 */
  unsupported?: string[]
  reason?: string
}

async function saveEdits(): Promise<SaveOutcome> {
  if (taskId.value === null) {
    ElMessage.warning(t('views.export.msg.noTask'))
    return {ok: false, saved: [], skipped: [], invalid: [], reason: t('views.export.msg.noTask')}
  }
  if (listsLoadError.value) {
    // fail-closed：清单都没读到，无法确认服务端现有文件是否就是要写的这份
    const reason = t('views.export.msg.saveBlockedByLists', {reason: listsLoadError.value})
    ElMessage.warning(reason)
    return {ok: false, saved: [], skipped: [], invalid: [], reason}
  }
  const generation = taskGeneration
  const forTask = taskId.value
  savingFiles.value = true
  const saved: string[] = []
  const skipped: string[] = []
  const invalid: string[] = []
  const unsupported: string[] = []
  let aborted = false
  let failed: string | null = null
  try {
    for (const item of exportResults.value) {
      if (generation !== taskGeneration || forTask !== taskId.value) {
        aborted = true
        break
      }
      const grid = gridRefs[item.defCode]
      if (!grid || !loadedGrids.has(item.defCode)) {
        skipped.push(item.defCode)
        continue
      }
      // 字段闸（fail-closed）：0 字段的表 `toXlsxBlob()` 是空工作簿，PUT 上去就是用空文件
      // 覆盖服务端真实导出结果。载入闸已挡住这种表格，这里是写回前的最后一道。
      const fieldsProblem = fieldsUnavailableReason(item.defCode)
      if (fieldsProblem !== null) {
        unsupported.push(item.defCode)
        ElMessage.warning(`${fieldsProblem}：本次未写回 ${item.defCode}（否则会用空文件覆盖服务端导出结果）`)
        continue
      }
      const issues = grid.validateLocal()
      if (issues.length > 0) {
        invalid.push(item.defCode)
        const first = head(issues)
        ElMessage.warning(t('views.export.msg.localIssues', {
          code: item.defCode,
          count: issues.length,
          row: first?.rowIndex ?? '',
          reason: first?.reason ?? ''
        }))
        continue
      }
      const blob = await grid.toXlsxBlob()
      if (generation !== taskGeneration || forTask !== taskId.value) {
        aborted = true
        break
      }
      await tasksApi.saveFile(forTask, item.defCode, await blob.arrayBuffer())
      saved.push(item.defCode)
    }
  } catch (error) {
    failed = userFacingErrorText(error, t('api.error.safeUnknown'))
    if (generation === taskGeneration) {
      ElMessage.error(failed)
    }
  } finally {
    if (generation === taskGeneration) {
      savingFiles.value = false
    }
  }
  if (aborted) {
    ElMessage.warning(t('views.export.msg.saveAborted'))
    return {ok: false, saved, skipped, invalid, unsupported, reason: t('views.export.msg.saveAborted')}
  }
  const incomplete = skipped.length + invalid.length + unsupported.length
  if (failed !== null || incomplete > 0) {
    const parts: string[] = []
    if (saved.length > 0) {
      parts.push(t('views.export.msg.savePartSaved', {count: saved.length, codes: saved.join('、')}))
    }
    if (unsupported.length > 0) {
      parts.push(`${unsupported.join('、')} 的配置定义字段不可用（未写回，避免空文件覆盖服务端导出结果）`)
    }
    if (invalid.length > 0) {
      parts.push(t('views.export.msg.savePartInvalid', {count: invalid.length, codes: invalid.join('、')}))
    }
    if (skipped.length > 0) {
      parts.push(t('views.export.msg.savePartSkipped', {count: skipped.length, codes: skipped.join('、')}))
    }
    if (failed !== null) {
      parts.push(t('views.export.msg.savePartWriteFailed', {reason: failed}))
    }
    const reason = t('views.export.msg.saveIncomplete', {parts: parts.join('; ')})
    ElMessage.warning(reason)
    return {ok: false, saved, skipped, invalid, unsupported, reason}
  }
  gridDirty = false
  gridDirtyBy = 'user'
  ElMessage.success(t('views.export.msg.savedToServer'))
  return {ok: true, saved, skipped: [], invalid: []}
}

// ── AI 页面能力（裁剪性：这些登记只影响 AI，手工操作不依赖它） ────────────────

const HANDLER_NAMES = [
  'export.selectDefs',
  'export.nextStep',
  PAGE_HANDLER_OPEN_EXPORT_EDITOR,
  'sheet.current',
  // AI 触发 start_export 后把作业绑进本页跟踪面
  'export.syncJob',
  // 任务详情就绪探针（只读）：契约层导航/幂等判据据此等"选中集/步骤已恢复"
  'export.taskDetailReady'
]

/** AI 配置选择区域的根节点。 */
const aiExportSelectDefsRef = ref<HTMLElement | null>(null)

/** 跨任务绑定的结局（供两个执行器给出互相可区分、对 AI 可行动的文案）。 */
type ToolTaskGate = { ok: true; isSwitched: boolean } | { ok: false; message: string }

/**
 * AI 传进来的 `taskId` 可能**不是**当前页面绑定的任务（"帮我打开任务 1 的导出文件编辑器"）。
 *
 * 执行器若直接读 `exportResults`，读到的永远是**当前任务**的页面状态，于是同一句调用有两种坏结局
 * （均已在真实浏览器探针里复现）：
 * - 目标任务有文件、当前任务没有 ⇒ 假阴性："暂无导出结果文件，请先完成导出"；
 * - 当前任务恰好有**同名配置**的导出文件 ⇒ 张冠李戴：打开了另一个任务的同名文件却回灌成功。
 *
 * 因此：不一致时先完成绑定与导出结果加载（复用绑定链路 {@link applyTaskBinding}），
 * 再做 `exportResults` 检查。三类失败互不相同：
 * 1. 未提供有效 taskId ⇒ 沿用当前绑定（与改动前一致，不误伤只传 defCode 的调用）；
 * 2. 任务不存在/加载不了 ⇒ **不改绑、不改路由**，向导停在原任务，AI 应改用 list_tasks 核对；
 * 3. 已切换但文件列表读取失败 ⇒ 已改绑，但结论不可用，AI 应稍后重试或让用户在界面上确认。
 *
 * `target === taskId.value` **不代表加载已完成** —— 同一 id 的绑定可能是
 * 由 watch（`navigate_to`）刚发起的、仍在途；此处先 `await` 那次在途绑定再放行。
 * 异 id 的在途绑定按既有竞态口径处理（不新增序号守卫）。
 */
async function ensureTaskBoundForTool(rawTaskId: unknown): Promise<ToolTaskGate> {
  const target = toTaskIdText(rawTaskId)
  if (target === null || target === taskId.value) {
    const pending = inFlightBinding
    if (pending !== null && pending.taskId === target) {
      const outcome = await pending.promise
      if (!outcome.taskOk) {
        return {
          ok: false,
          message: `任务 #${target} 的绑定没有完成（任务不可加载）：未执行本动作`
              + `。请用 list_tasks 核对任务号后重试，或提示用户在任务中心打开目标任务`
        }
      }
      if (!outcome.filesOk) {
        return {ok: false, message: filesLoadFailedMessage(target)}
      }
    }
    return {ok: true, isSwitched: false}
  }
  let preloaded: Task
  try {
    preloaded = await tasksApi.getTask(target)
  } catch (error) {
    const reason = userFacingErrorText(error, t('views.export.msg.taskLoadFailed'))
    const current = taskId.value === null ? '未绑定任务' : `绑定任务 #${taskId.value}`
    return {
      ok: false,
      message: `任务 #${target} 无法加载（${reason}）：未切换向导，当前仍${current}。`
          + `请用 list_tasks 核对任务号后重试，或提示用户在任务中心打开目标任务`
    }
  }
  const outcome = await applyTaskBinding(target, preloaded)
  if (!outcome.filesOk) {
    return {ok: false, message: filesLoadFailedMessage(target)}
  }
  return {ok: true, isSwitched: true}
}

/** 文件列表读取失败（"已切换但结论不可用"）的统一文案。 */
function filesLoadFailedMessage(taskId: string): string {
  return `已切换到任务 #${taskId}，但它的导出文件列表读取失败（无法确认文件是否就绪）`
      + '。请稍后重试，或提示用户在任务中心打开该任务确认导出结果'
}

/** 目标任务里没有该配置的导出结果时的可区分文案（带上究竟是哪个任务、现有结果有哪些）。 */
function noResultMessage(defCode: string): string {
  const existing = exportResults.value.map((item) => item.defCode).join('、')
  return `任务 #${taskId.value} 里没有 ${defCode} 的导出结果文件（该任务现有导出结果：${existing || '（无）'}）`
}

/**
 * 下载槽的中文口径（**送模型**的回执文本用；C5：不随 UI 语言变）。
 *
 * <p>按 `kind` 分档，配置编码只在 `def` 档参与 —— 因此不会出现"编码叫 all 就被说成全部打包"。
 */
function downloadingLabel(slot: DownloadSlot): string {
  switch (slot.kind) {
    case 'checked':
      return '勾选项打包下载'
    case 'all':
      return '全部打包下载'
    case 'ai-batch':
      return 'AI 批量打包下载'
    case 'def':
      return `${slot.defCode} 的下载`
    default:
      return ''
  }
}

/**
 * `download_export_files` 的前置校验（方案 A 的"AI 真正该等的那一段"，**逐码**）：参数 →
 * 任务绑定闸门 → 结果存在性，外加切页（让用户看到下载发生的位置；只读态走零写的 `viewStep`，
 * 非只读态 `goStep` —— 见 §S3e）。
 *
 * 为什么这一段必须 `await` 且必须失败即回灌失败：三者任一不成立都**确定"未触发下载"**，
 * 可以如实回灌 `failed`（卡片显示原因）；而浏览器侧下载链路的结局是"可能已发生但不可知"，
 * 不在这段里等（见执行器与 {@link startDownloadInBackground}）。
 *
 * 无效码**整体失败**：只要有一个码不在当前可导出清单里就整批不下，
 * 回执点名无效码并给出可用码清单 —— 只下"能下的那几个"会让模型以为整批都已完成，
 * 而用户拿到的文件不全（静默丢弃）。
 *
 * 切页（非只读态 `goStep(1)`）的同步失败不由本函数处理。
 */
function downloadCodesProblem(defCodes: readonly string[]): string | null {
  const available = exportResults.value.map((item) => item.defCode)
  if (available.length === 0 && filesLoadError.value) {
    return `任务 #${taskId.value} 的导出文件清单读取失败（${filesLoadError.value}），无法确认 ${defCodes.join('、')} 是否有导出文件。请稍后重试（或让用户点导出向导里的「重试读取」）；本次未触发下载`
  }
  const invalid = defCodes.filter((code) => !available.includes(code))
  if (invalid.length > 0) {
    return `无效码 ${invalid.join('、')}；可用码清单 = ${available.join('、') || '（无）'}。`
        + `请在任务 #${taskId.value} 上完成上述配置的导出后重试，或核对传入的 taskId 与 defCodes；本次未触发下载`
  }
  const unusable = defCodes
      .map((code) => [code, fieldsUnavailableReason(code)] as const)
      .filter((entry): entry is readonly [string, string] => entry[1] !== null)
  if (unusable.length > 0) {
    return `${unusable.map(([code, reason]) => `${code}：${reason}`).join('；')}。`
        + '没有字段就无法确认导出文件的表格列，无法构建文件（不产出空文件）；本次未触发下载'
  }
  return null
}

async function ensureDownloadStep(): Promise<string | null> {
  if (isReadOnly.value) {
    await viewStep(1)
    return null
  }
  const advanced = await goStep(1)
  return advanced.ok ? null : `已预检通过，但无法切换到导出结果步骤：${advanced.reason}。本次未触发下载`
}

async function preflightDownload(
    args: Record<string, unknown>
): Promise<{ ok: true; defCodes: string[] } | { ok: false; message: string }> {
  const rawCodes = Array.isArray(args.defCodes)
      ? args.defCodes.map((item) => String(item)).filter((item) => item !== '')
      : []
  // 去重：同一编码重复传入（模型抖动）不该退化成"2 个码"的 zip 分支，更不该在 zip 里出现
  // DEMO.xlsx / DEMO(2).xlsx 两份同源文件。
  const defCodes = uniq(rawCodes)
  if (defCodes.length === 0) {
    return {ok: false, message: '缺少 defCodes（本工具必填非空）：请传入至少一个配置定义编码'}
  }
  // 与 open 执行器同因同修 —— 否则会拿**当前任务**（或当前任务里同名配置）的文件去下载
  const gate = await ensureTaskBoundForTool(args.taskId)
  if (!gate.ok) {
    return {ok: false, message: `${gate.message}。${defCodes.join('、')} 的导出文件未下载`}
  }
  if (jobRunning.value) {
    return {ok: false, message: `导出作业 #${exportJob.value?.id ?? ''} 尚未完成，本次未触发下载；请等待完成后再试`}
  }
  const problem = downloadCodesProblem(defCodes)
  if (problem !== null) {
    return {ok: false, message: problem}
  }
  const stepProblem = await ensureDownloadStep()
  if (stepProblem !== null) {
    return {ok: false, message: stepProblem}
  }
  return {ok: true, defCodes}
}

/** 前置校验的结局（L-82）：正常落地 vs 显式上限到点。 */
type GatedPreflight =
    | { kind: 'settled'; result: { ok: true; defCodes: string[] } | { ok: false; message: string } }
    | { kind: 'timeout' }

/**
 * L-82：给 {@link preflightDownload} 加**显式等待上限**。
 *
 * <p>为什么要这一层：前置里的任务绑定 / 结果清单是串行 HTTP，编辑器未预热时可能长时间不落地
 * （真机 VL 域实测 >90s 无结局）。外层统一预算（`FRONTEND_TOOL_TIMEOUT_BUDGET_MS`）虽是最终兜底，
 * 但它按"服务端上限 − 回灌余量"折算（默认 60s），且下载类到点只给"**结局未知**"（副作用可能已发生）；
 * 而前置卡住时其实**一次下载都没发起**，可以、也应该给确定性 `timeout` 结局。
 *
 * <p>上限取 {@link DOWNLOAD_PREFLIGHT_TIMEOUT_MS}（30s）：先于外层默认预算收口，又给"前置通过后
 * 真正发起下载"留足余量。计时器是唯一判定源（不依赖 preflight 是否 settle）。
 */
async function preflightWithDeadline(args: Record<string, unknown>): Promise<GatedPreflight> {
  let timer: ReturnType<typeof setTimeout> | null = null
  const expired = new Promise<GatedPreflight>((resolve) => {
    timer = setTimeout(() => resolve({kind: 'timeout'}), DOWNLOAD_PREFLIGHT_TIMEOUT_MS)
  })
  try {
    return await Promise.race([
      preflightDownload(args).then((result): GatedPreflight => ({kind: 'settled', result})),
      expired
    ])
  } finally {
    if (timer !== null) {
      clearTimeout(timer)
    }
  }
}

function registerHandlers(): void {
  // 任务详情就绪探针（只读，返回布尔）：契约层在导航/幂等早退处等它变 true 才放行后续动作。
  // 与 `PAGE_READY_PROBES` 在同一处注册 —— 页面挂载即存在，不会出现"页面就绪但探针缺席"。
  registerPageHandler('export.taskDetailReady', () => taskDetailReady.value)
  // AI 触发 start_export 后把作业绑进本页的跟踪面。
  // 与既有 resumeJobs() 同一条恢复链（刷新/回页时也走它）——不重复一套绑定逻辑；
  // taskId 对不上就不动本页（别的任务的作业显示在这里 = 说 A 实际给 B）。
  // 失败分支返回**结构化** `{ ok:false, reason }` —— store 侧据此把"没同步上"
  // 落成可见回执（字符串一律按成功解读，避免静默失败）。
  registerPageHandler('export.syncJob', async (payload) => {
    const jobId = toTaskIdText(payload.jobId)
    const jobTaskId = toTaskIdText(payload.taskId)
    if (jobId === null || jobTaskId === null) {
      return {ok: false, reason: '未同步：作业号无效'}
    }
    if (taskId.value === null || taskId.value !== jobTaskId) {
      return {
        ok: false,
        reason: `未同步：该作业属于任务 #${jobTaskId}，当前导出向导绑定的是任务 #${taskId.value ?? '（无）'}`
      }
    }
    const generation = taskGeneration
    let job: Job
    try {
      job = await jobsApi.getJob(jobId)
    } catch (error) {
      const reason = userFacingErrorText(error, t('views.export.msg.jobsListLoadFailed'))
      return {ok: false, reason: `未同步：读取作业 #${jobId} 失败（${reason}）`}
    }
    if (String(job.taskId) !== jobTaskId || job.jobType !== 'EXPORT') {
      return {ok: false, reason: `未同步：作业 #${jobId} 不属于当前导出任务 #${jobTaskId}`}
    }
    const stepState = await enterExportAfterJob(job, generation)
    if (stepState === null || generation !== taskGeneration || taskId.value !== jobTaskId) {
      return {ok: false, reason: '未同步：任务已切换或作业未绑定到当前导出向导'}
    }
    const stepNote = stepState === 'synced'
        ? `，页面已同步到「${stepLabel(STEP_KEYS[stepIndex.value] ?? '')}」`
        : stepState === 'unchanged'
            ? `，页面步骤保持「${stepLabel(STEP_KEYS[stepIndex.value] ?? '')}」`
            : '，页面步骤未能按任务详情校正（作业本身已绑定，刷新后可恢复）'
    return `已同步导出作业 #${jobId}（${job.status}）到导出向导${stepNote}`
  })

  // 补丁②：AI 工作区动作 confirm_step 的页面实现（推进到下一步；与用户点「下一步」同路径）
  registerPageHandler('export.nextStep', async (payload, lifetime) => {
    // 只读态拦在 goStep 之前 —— 已结束任务不得借 AI 通道推进步骤（零写）
    if (isReadOnly.value) {
      return {ok: false, reason: '任务已结束，仅供查看，不能推进步骤'}
    }
    // 预算到点 / 本轮已停止 ⇒ 本 handler 一律零写（步骤、工作区都不动）
    if (isUiAbandoned(lifetime)) {
      return uiAbandonedReply('推进步骤')
    }
    const target = typeof payload.step === 'string' && payload.step !== '' ? payload.step : null
    const index = target ? STEP_KEYS.indexOf(target as (typeof STEP_KEYS)[number]) : stepIndex.value + 1
    if (index < 0 || index >= STEP_KEYS.length) {
      return {ok: false, reason: `步骤 ${payload.step ?? index} 不在导出向导范围内（可选：${STEP_KEYS.join('、')}）`}
    }
    if (index === stepIndex.value) {
      return `步骤未改变：当前已在「${stepLabel(STEP_KEYS[index])}」步骤，本次未重复推进，也未触发写回。`
    }
    // SELECT_DEFS → EXPORT：与人工「下一步」同一条路径 —— 保存选择成功后打开筛选，
    // 不提前切步；作业由确认后的真实启动创建，步骤再由服务端写入 EXPORT。
    if (stepIndex.value === 0 && index === 1) {
      const opened = await saveSelectionAndOpenFilter(uiAbandonGuard(lifetime))
      if (!opened.ok) {
        if (isUiAbandoned(lifetime)) {
          return uiStepAbandonedReply(opened.reason)
        }
        return {
          ok: false,
          reason: `筛选未打开：${opened.reason ?? '保存当前配置选择失败'}。选择仍保留在`
              + `「${stepLabel(STEP_KEYS[0])}」，请提示用户核对后重试。`
        }
      }
      return '已保存配置选择并打开筛选设置（导出作业尚未启动，需用户确认后才会创建）'
    }
    // 取 goStep 真实结局再回灌 —— persist 失败阻断推进
    // 时必须如实说"未推进"，否则模型会带着假的成功语义继续往下走。
    // guard：落库 await 之后若已作废（超时/停止），goStep 停在原步、不写工作区。
    const advanced = await goStep(index, uiAbandonGuard(lifetime))
    if (!advanced.ok) {
      // 作废（预算到点/停止）不是"数据/网络问题" —— 不得追加重试/改数据的指引；
      // 但也不得丢掉 goStep/persist 已经给出的真实原因（"已提交、未写工作区"）。
      if (isUiAbandoned(lifetime)) {
        return uiStepAbandonedReply(advanced.reason)
      }
      // 结构化失败原样上报（A3 解读支）——不得返回字符串：字符串走「兼容⇒ok」会让卡面 tag
      // 显示「已成功」而卡内文写「步骤未推进」，卡面与回灌自相矛盾（复核 I1）。
      return {
        ok: false,
        reason: `步骤未推进：${advanced.reason ?? '保存当前步骤数据失败'}。界面仍停在「${stepLabel(STEP_KEYS[stepIndex.value] ?? '')}」，`
            + '请提示用户核对网络后重试，或手动在界面上操作。'
      }
    }
    if (advanced.syncWarning) {
      return `已推进到导出向导步骤「${stepLabel(STEP_KEYS[index])}」（${advanced.syncWarning}）。`
    }
    return `已推进到导出向导步骤「${stepLabel(STEP_KEYS[index])}」`
  })
  registerPageHandler('export.selectDefs', async (payload, lifetime) => {
    // 只读态不改变所选配置项 —— 与导入侧 `import.selectDefs` 守卫对称；
    // 只读态下选中集与工作区均不再写入。
    if (isReadOnly.value) {
      return {ok: false, reason: '任务已结束，仅供查看，未变更所选配置项'}
    }
    // 预算到点 / 本轮已停止 ⇒ 选中集与工作区都不得再写
    if (isUiAbandoned(lifetime)) {
      return uiAbandonedReply('变更所选配置项')
    }
    const forTask = taskId.value
    if (forTask === null) {
      return {ok: false, reason: '当前没有进行中的任务，未保存所选配置项'}
    }
    const codes = normalizeDefinitionCodes(Array.isArray(payload.defCodes) ? payload.defCodes : [])
    // 编码必须存在于**当前**定义列表（空清单 = 不知道可用编码，同样拒绝）：非法码不写
    // 选中集、不收敛工作区、不落库
    const problem = selectDefsProblem(codes)
    if (problem !== null) {
      return {ok: false, reason: problem}
    }
    const generation = taskGeneration
    // 固定本次编码快照（ADD 也基于调用瞬间的页面选择一次算定），后续用户编辑不得改写这次落库内容。
    const snapshotCodes = payload.mode === 'ADD' ? uniq([...selectedDefs.value, ...codes]) : [...codes]
    selectedDefs.value = snapshotCodes
    selectionInitialized.value = true
    workspace.setSelectionInitialized(true)
    // 与用户手点同一条刷新兜底：AI 改选先落镜像，再等真实保存确认。
    saveSelectionDraft(forTask, snapshotCodes)
    // AI 走的是 handler 分支（`runPageHandler` 无 store 副作用），必须显式收敛；
    // 用 'AI' 保住来源（watch 随后比较已相等 ⇒ 短路，不会多记一条"界面"假动作）。
    syncSelectedDefsToWorkspace('AI')
    // 显式动作优先于尚在防抖窗口里的旧编辑；统一串行链保证保存顺序与页面动作顺序一致。
    cancelScheduledSelectionSave()
    const persisted = await enqueueSelectionSave(
        {taskId: forTask, generation, codes: [...snapshotCodes]},
        uiAbandonGuard(lifetime)
    )
    if (generation !== taskGeneration || forTask !== taskId.value) {
      if (persisted.persisted) {
        return `配置选择已保存到原任务 #${forTask}；任务已切换，当前页面未同步`
      }
      return isUiAbandoned(lifetime)
          ? uiAbandonedReply('变更所选配置项')
          : {ok: false, reason: '任务已切换，本次未保存'}
    }
    if (isUiAbandoned(lifetime)) {
      return persisted.persisted
          ? `配置选择已保存到任务 #${forTask}，但本轮已停止，当前页面未同步`
          : uiAbandonedReply('变更所选配置项')
    }
    if (!persisted.ok) {
      return {ok: false, reason: persisted.reason ?? '配置选择保存失败，所选配置项未写入任务'}
    }
    const savedCodes = persisted.savedCodes ?? snapshotCodes
    const currentCodes = [...selectedDefs.value]
    if (sameCodeSnapshot(savedCodes, currentCodes)) {
      return `已选择配置项：${currentCodes.join('、') || '（空）'}`
    }
    return `已保存配置项：${savedCodes.join('、') || '（空）'}；此后用户又改为：`
        + `${currentCodes.join('、') || '（空）'}（尚未保存）`
  })

  // AI 表格操作专项：把**当前激活结果标签页**的表格适配器反向暴露给 AI 工具。
  // 只作用于当前标签页（设计稿 §7-裁 5）；非激活/未挂载一律给出可行动文案，不代开标签。
  registerPageHandler('sheet.current', async (payload) => {
    const code = String(payload.defCode ?? activeTab.value ?? '')
    if (!code) {
      return {ok: false, reason: '当前没有激活的表格标签页。请先切到导出结果步骤并打开对应配置的标签。'}
    }
    if (code !== activeTab.value) {
      return {
        ok: false,
        reason: `当前激活的表格是 ${activeTab.value || '无'}，不是 ${code}。请先切换到该配置的结果标签页。`
      }
    }
    // 字段闸（fail-closed）：0 字段 = 表格没有任何可映射的列，交出适配器等于让工具在"空表"上
    // 读成 0 行、写进不存在的列。先如实拒绝。
    const fieldsProblem = fieldsUnavailableReason(code)
    if (fieldsProblem !== null) {
      return {ok: false, reason: `${fieldsProblem}：表格列映射不可用，本次不交出表格能力。请确认定义列表已加载后重试。`}
    }
    const grid = gridRefs[code]
    if (!grid || typeof grid.getSheetAdapter !== 'function') {
      return {ok: false, reason: `${code} 的结果表格未挂载（请重开该标签页后重试）。`}
    }
    try {
      // L-115：表格可能仍在载入（首次进入该步 / 换任务重载）—— 必须等**内容**落定再交出适配器，
      // 否则工具读到空表（T05 的「0 行」/ T13 的「0 组」）。`ensureGridLoaded` 会并入同一在途载入，
      // 不会重复下载；`whenLoaded()` 覆盖"已过下载、还在 fromJSON/写行"的那一段。
      const loaded = await ensureGridLoaded(code)
      if (!loaded.ok) {
        return {ok: false, reason: `${code} 的结果表格未就绪：${loaded.error}`}
      }
      await grid.whenLoaded()
      return {
        ok: true,
        defCode: code,
        sheetName: defName(code),
        readOnly: isReadOnly.value,
        // 表内版本由 `resolveSheetContext` 从适配器取（`contentVersion` / loadGeneration 派生）；
        // 这里**不得**回报 `workspace.dataVersion` —— 全局工作区计数会把无关 touch 误判成表被改。
        fields: fieldsOf(code),
        adapter: grid.getSheetAdapter()
      }
    } catch (error) {
      logCaughtError(error, 'export-wizard:request')
      return {ok: false, reason: `${code} 的表格未就绪，请重试`}
    }
  })

  registerPageHandler(PAGE_HANDLER_OPEN_EXPORT_EDITOR, async (payload, lifetime) => {
    const defCode = String(payload.defCode ?? '')
    // 预算到点 / 停止 ⇒ 不切步骤、不切标签页（本次执行已回灌为超时/已停止）
    if (isUiAbandoned(lifetime)) {
      return uiAbandonedReply('打开在线编辑器')
    }
    if (!defCode) {
      // 参数错误必须结构化失败 —— 字符串会被 `interpretHandlerOutcome` 当成功（假成功）。
      // 其它刻意信息型回执（如只读态的「任务已结束，仅供查看…」）保持字符串不动。
      return {ok: false, reason: '缺少 defCode，无法打开在线编辑器（未执行）'}
    }
    // payload.taskId 可能不是当前绑定的任务，先把目标任务绑定好再读 exportResults
    const gate = await ensureTaskBoundForTool(payload.taskId)
    if (!gate.ok) {
      throw new Error(`${gate.message}。${defCode} 的在线编辑器未打开`)
    }
    // 绑定可能是 await 的（在途绑定 / 换任务）—— 恢复后先复查作废，
    // 不得在"已回灌超时/已停止"之后再去切标签页（activeTab 是页面态写）。
    if (isUiAbandoned(lifetime)) {
      return uiAbandonedReply('打开在线编辑器')
    }
    if (!exportResults.value.some((item) => item.defCode === defCode)) {
      throw new Error(`${noResultMessage(defCode)}。请在任务 #${taskId.value} 上完成 ${defCode} 的导出后重试，或核对传入的 taskId 与 defCode；本次未打开在线编辑器`)
    }
    // 切页同 `preflightDownload` —— 只读态走零写的 `viewStep`，非只读态取 goStep 结局
    if (stepIndex.value !== 1) {
      if (isReadOnly.value) {
        await viewStep(1)
      } else {
        // persist 失败阻断推进时结构化如实上报，
        // 不得谎报"已打开在线编辑器"。
        const advanced = await goStep(1, uiAbandonGuard(lifetime))
        if (!advanced.ok) {
          return {
            ok: false,
            reason: `无法推进到导出结果步骤：${advanced.reason}。${defCode} 的在线编辑器未打开。`
          }
        }
      }
    }
    activeTab.value = defCode
    await nextTick()
    // 回灌前校验真实结局 —— 引擎加载失败时 `ensureGridLoaded` 如实返回失败，
    // 不能再无条件回灌"已打开在线编辑器"（`waitForReady` 必结算后，这条吞错路径
    // 由不可达变为可达）。`loadedGrids` 命中即"已加载成功"的等价判据：引擎一旦失败过，
    // 再要成功必须重挂组件，而重挂会重建本页状态、`loadedGrids` 随之清空。
    const loaded = await ensureGridLoaded(defCode)
    if (!loaded.ok) {
      // 这是**确定性失败**（引擎加载失败，可判定未完成）——结构化 {ok:false}
      // 原样上报（文案逐字保留），不得再经字符串兼容支被包装层折成"已成功"。
      return {
        ok: false,
        reason: `${defCode} 的在线编辑器表格未就绪（任务 #${taskId.value}）：${loaded.error}。`
            + '导出结果步骤与该配置标签已切到前台，但表格位置是加载错误提示，没有可编辑的数据；'
            + '请提示用户核对网络后重试，在此之前不要假设编辑器可用。'
      }
    }
    return `已打开任务 #${taskId.value} 的 ${defCode} 在线编辑器（导出结果表格）`
  })

  // 前端工具 download_export_files：副作用在浏览器，必须由页面执行器完成（单工具按数量分流）
  //
  // 即发即回：AI 侧只等**前置校验**（{@link preflightDownload}：
  // 参数 / 任务绑定 / 结果存在性 / 切页）—— 校验失败 ⇒ 抛错（回灌确定性失败、卡片 failed）；
  // 校验通过 ⇒ **发起下载后立即返回**，不 `await` 浏览器下载链路。若写成
  // `await downloadOne(defCode)`：宿主浏览器拖住链路时回灌迟到 ⇒ 后端按超时收尾并回
  // "本次调用未获得数据"（假失败，而文件其实已落盘）。
  //
  // 数量分流：逐个调用单文件工具 = N 次独立浏览器下载，会被浏览器的连续
  // 下载拦截挡掉。**1 个码**走既有单文件 xlsx 路径（同文案）；**≥2 个码**
  // 逐码 `buildXlsx` → `zipBlobs` → **单次 zip 下载**（复用用户侧「全部打包 zip」链路，
  // 字节同样取自在线编辑后的表格，未保存的编辑不丢）。
  //
  // 回灌文案口径（只陈述已发生的事 + 显式交代浏览器侧不确定性）—— 分三种场景，措辞不得互相串用：
  // ① 发起成功 ⇒ 「已发起下载…无需重试」；② 在途目标就是本次请求的编码 ⇒ 「本次未重复发起…无需重试」；
  // ③ 在途目标是**别的**文件/打包 ⇒ 本次从未发起，必须如实说「本次未发起 <编码> 的下载」并允许
  // 「可稍后重试本项」—— 否则模型会以为该文件已在下载、不再补发，而用户实际拿不到它（复核 N-1）。
  // 三处共同纪律：**禁止失败暗示**（不得读作「下载成功」或「下载失败」）。
  registerFrontendToolExecutor('download_export_files', async (call) => {
    const gated = await preflightWithDeadline(call.args)
    if (gated.kind === 'timeout') {
      // L-82：前置校验在显式上限内没落地 ⇒ 确定性 timeout 结局（8 态回执 + 三段式人话），
      // 不再把"卡住"留给外层预算（真机实测 >90s 回执悬空）。此时**未发起任何下载**，
      // 文案必须如实这么说 —— 不暗示"已下载"、也不诱导"重复触发"。
      return makeExecution({
        outcome: 'timeout',
        availability: 'degraded',
        code: 'UI_DOWNLOAD_TIMEOUT',
        result: formatUiReceipt({
          tool: '下载导出文件（download_export_files）',
          conclusion: `前置校验超时，本次未完成（等待 ${Math.round(DOWNLOAD_PREFLIGHT_TIMEOUT_MS / 1000)} 秒）`,
          reason: '任务绑定 / 导出结果清单没有在时限内返回（编辑器或后端链路可能仍在加载）',
          next: '提示用户核对任务与导出结果是否就绪后重试；本次未触发下载，不需要去下载目录确认'
        })
      })
    }
    const preflight = gated.result
    if (!preflight.ok) {
      throw new Error(preflight.message)
    }
    const {defCodes} = preflight
    // 内容来源在**发起时**就如实交代（"在线编辑内容 / 标签未载入回落服务端 / 0 行"三态可区分）；
    // 失败只能落在异步侧（toast 点名"表格未载入 + 回落失败"），回执不预设成败。
    const sources = describeDownloadSources(defCodes)
    const busy = downloading.value
    if (defCodes.length === 1) {
      const defCode = head(defCodes) ?? ''
      const requestedInFlight = inFlightDownloads.has(defCode)
      if (requestedInFlight || isDownloadingDef(defCode)) {
        return `任务 #${taskId.value} 的 ${defCode} 导出文件：页面上已有一次下载在进行中`
            + `（${downloadingLabel(busy ?? defSlot(defCode))}），本次未重复发起。`
            + '下载由浏览器执行，文件落盘以浏览器下载目录为准；本次调用到此结束，无需重试。'
      }
      if (busy !== null) {
        return `任务 #${taskId.value} 的 ${defCode} 导出文件：本次未发起 ${defCode} 的下载`
            + `（页面正有 ${downloadingLabel(busy)}在进行中），可稍后重试本项。`
      }
      startDownloadInBackground(defCode)
      return `已发起下载：任务 #${taskId.value} 的 ${defCode} 导出文件（${sources}）。`
          + '下载由浏览器执行 —— 若弹出保存位置选择框或提示被拦截，请让用户在浏览器侧放行并确认；'
          + '文件落盘以浏览器下载目录为准。本次调用到此结束，无需重试。'
    }
    const codeList = defCodes.join('、')
    // 场景②的判据：**本次请求的每个码都已在途**才算"重复投递"（同一笔打包被投递两次）。
    // 只重叠一部分（或页面上在途的是别的打包）走场景③ —— 否则会把"没在下的那几个"也说成
    // "已在下载"，模型随即不再补发，而用户实际拿不到它们（复核 N-1 的同型失真）。
    const requestedInFlight = defCodes.every((code) => inFlightDownloads.has(code))
    if (requestedInFlight) {
      return `任务 #${taskId.value} 的 ${codeList} 导出文件（共 ${defCodes.length} 个）：页面上已有一次下载在进行中`
          + `（${downloadingLabel(busy ?? defSlot(head(defCodes) ?? ''))}），本次未重复发起。`
          + '下载由浏览器执行，文件落盘以浏览器下载目录为准；本次调用到此结束，无需重试。'
    }
    if (busy !== null) {
      return `任务 #${taskId.value} 的 ${codeList} 导出文件（共 ${defCodes.length} 个）：本次未发起这笔打包下载`
          + `（页面正有 ${downloadingLabel(busy)}在进行中），可稍后重试本项。`
    }
    startBatchDownloadInBackground(defCodes)
    return `已发起打包下载：任务 #${taskId.value} 的 ${defCodes.length} 个导出文件（${codeList}）`
        + `将合并为单个 zip（内容来源：${sources}）。`
        + '下载由浏览器执行 —— 若弹出保存位置选择框或提示被拦截，请让用户在浏览器侧放行并确认；'
        + '文件落盘以浏览器下载目录为准。本次调用到此结束，无需重试。'
  })
}

onMounted(async () => {
  workspace.enterPage({pageId: 'export', page: 'export', taskType: 'EXPORT', step: STEP_KEYS[0], taskId: taskId.value})
  // 声明 AI 当前页（换页才推进 epoch），再注册两个新区域
  noteAiPage('export')
  registerHandlers()
  await Promise.all([canLoadDefinitions(), loadTask()])
  await nextTick()
  registerAiExportRegions()
})

/** 导出向导的配置选择区域；筛选值只在统一启动弹窗中编辑。 */
function registerAiExportRegions(): void {
  const selectDefsRoot = aiExportSelectDefsRef.value
  if (selectDefsRoot) {
    registerAiRegion({
      id: 'export.selectDefs',
      root: selectDefsRoot,
      risk: 'mutate-local',
      page: 'export',
      label: '配置项选择（导出向导第 1 步）',
      readOnly: () => isReadOnly.value
    })
  }
}

onBeforeUnmount(() => {
  // 离开页面后不再按旧任务补发改选保存（在途请求仍会自行收口）。
  cancelScheduledSelectionSave()
  // B12：离开承载表格的页面 ⇒ 预览计划失效（屏幕色同步清），不回灌（用户没点应用/取消）
  useAiStore().onSheetPageLeft()
  stopWatchJob?.()
  stopWatchJob = null
  HANDLER_NAMES.forEach(unregisterPageHandler)
  unregisterFrontendToolExecutor('download_export_files')
  unregisterAiRegion('export.selectDefs')
  if (gridDirty) {
    ElMessage.warning(t('views.export.msg.unsavedEdits'))
  }
})

/**
 * 新建并绑定任务：与路由换任务走**同一条**绑定链路（{@link applyTaskBinding}）。
 *
 * 之前这里自己赋值 `taskId` 再 `router.replace`，路由 watch 因 `id === taskId.value` 直接 return
 * ⇒ 既不复位页面态也不换代次：上一个任务的导出结果/勾选/在途下载集合会残留到新任务上。
 */
async function createAndBindTask(): Promise<void> {
  creatingTask.value = true
  try {
    const created = await taskStore.createTask('EXPORT', t('views.tasks.autoName', {
      type: t('views.tasks.exportType'),
      // 自动名的时间戳**跟随当前 locale**（写死 zh-CN 会让 en 界面出中文格式）
      time: new Date().toLocaleString(locale.value)
    }))
    if (!created || created.id === undefined) {
      ElMessage.error(taskStore.actionError ?? t('views.export.msg.taskCreateFailed'))
      return
    }
    await applyTaskBinding(String(created.id))
    ElMessage.success(t('views.export.msg.taskCreated', {id: created.id}))
  } finally {
    creatingTask.value = false
  }
}

/**
 * 契约联动：AI 侧 `navigate_to(page="export", taskId=N)` 经 `restore_task`
 * **只改路由 query**；同一路由记录下本组件不会重建（onMounted 不再执行），于是任务绑定
 * 必须由本页自己跟上 —— 否则 URL 已带 `?taskId=N` 而 `workspace.taskId` 仍是 null，
 * 紧随的 `select_definitions` 会被 needsTask 判成"当前没有进行中的任务"（实测复现）。
 *
 * 绑定走 {@link applyTaskBinding}（与跨任务执行器同一条链路）：先同步绑 workspace
 * （与 onMounted 同序），再拉详情与导出结果；AI 侧的"绑定完成"判据因此立刻成立，
 * 不必等 `/tasks/{id}` 回来（详情慢或失败时，向导自身的空/错误态照旧展示）。
 * query 变为无 taskId 时不动绑定（导航回同一向导不该把已打开的任务清掉）。
 */
watch(
    () => route.query.taskId,
    async (raw) => {
      const id = toTaskIdText(raw)
      if (id === null || id === taskId.value) {
        return
      }
      await applyTaskBinding(id)
    }
)

// 选中集变化收敛进工作区
watch(selectedDefs, () => {
  syncSelectedDefsToWorkspace()
})

// 未初始化时的默认值（候选优先，其次全选；不写库）；恢复/切换任务或 AI 候选晚到后重新判定。
watch([taskDetailReady, defs, defsLoading, isReadOnly, stepIndex, () => ai.messages], () => {
  applyDefaultSelectionIfDue()
})

/**
 * 契约联动：外部（AI 经 `ui_event.goto_step` → 契约层）改了工作区步骤时，页面跟随。
 *
 * 只读 `workspace.step`，不反向写回（用户切步走 goStep），因此不会形成回环。
 */
watch(
    () => workspace.step,
    (step) => {
      const index = step ? STEP_KEYS.indexOf(step as (typeof STEP_KEYS)[number]) : -1
      if (index >= 0 && index !== stepIndex.value) {
        stepIndex.value = index
        if (index === 1) {
          void refreshResults()
        }
      }
    }
)
</script>
