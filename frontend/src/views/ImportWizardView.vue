<template>
  <TaskWizard
      :title="t('views.import.title')"
      :subtitle="taskSubtitle"
      :steps="WIZARD_STEPS"
      :active-index="stepIndex"
      :step-statuses="stepStatuses"
      :read-only="isReadOnly"
      :task-status="task?.status ?? null"
      :prev-disabled="stepIndex === 0"
      :show-prev="!isReadOnly"
      :show-next="!isReadOnly && stepIndex < 3"
      :next-loading="busy === 'persist'"
      @prev="goPrev"
      @next="nextStep"
      @step-click="viewStep"
  >
    <el-alert
        v-if="jobsLoadError !== null"
        type="error"
        :closable="false"
        show-icon
        class="mb-3"
        data-testid="import-jobs-unknown"
    >
      <div class="text-[13px]">{{ t('views.import.jobsUnknown', { reason: jobsLoadError }) }}</div>
      <el-button size="small" type="primary" class="mt-2" :loading="retryingJobs"
                 data-testid="import-jobs-retry" @click="retryJobs">
        {{ t('views.import.jobsUnknownRetry') }}
      </el-button>
    </el-alert>

    <!-- ============ 第 1 步：上传配置 ============ -->
    <div v-show="stepIndex === 0">
      <el-alert
          v-if="!taskId"
          type="warning"
          :closable="false"
          show-icon
          :title="t('views.import.noTask')"
          :description="t('views.import.noTaskDesc')"
          class="mb-3"
      >
        <el-button size="small" type="primary" :loading="creatingTask" class="mt-2" @click="createAndBindTask">
          {{ t('views.import.createAndEnter') }}
        </el-button>
      </el-alert>

      <DefSelector v-model="selectedDefs" :defs="defs" :loading="defsLoading" :disabled="isReadOnly"/>

      <div
          class="flex items-center gap-3 my-3"
      >
        <el-button v-if="!isReadOnly" size="small" :disabled="isEmpty(selectedDefs)" :loading="busy === 'templates'"
                   @click="downloadTemplates">
          {{ t('views.import.downloadTemplate', {format: size(selectedDefs) > 1 ? 'zip' : 'xlsx'}) }}
        </el-button>
        <el-upload
            v-if="!isReadOnly"
            :auto-upload="false"
            :show-file-list="false"
            :accept="UPLOAD_ACCEPT"
            :disabled="isEmpty(selectedDefs) || busy === 'upload'"
            :on-change="handleUpload"
        >
          <el-button size="small" type="primary" :loading="busy === 'upload'" :disabled="isEmpty(selectedDefs)">
            {{ t('views.import.upload') }}
          </el-button>
        </el-upload>
        <el-button v-if="!isReadOnly" size="small" :disabled="isEmpty(selectedDefs)" :loading="busy === 'flush'"
                   @click="flushEditors">
          {{ t('views.import.saveDraft') }}
        </el-button>
        <span class="text-xs text-[#909399]">
          {{ t('views.import.matchHint') }}
        </span>
      </div>

      <template v-if="!isEmpty(editorDefs)">
        <div>
          <el-tabs v-model="activeEditorTab" type="border-card" @tab-change="onEditorTabChange">
            <el-tab-pane v-for="def in editorDefs" :key="def.code" :name="def.code">
              <template #label>
                <span
                    role="tab"
                    :aria-selected="activeEditorTab === def.code ? 'true' : 'false'"
                >{{ def.name }}（{{ def.code }}）</span>
                <el-tag v-if="uploadedFiles[def.code]" size="small" type="success" class="ml-1">
                  {{ t('views.import.uploaded') }}
                </el-tag>
                <el-tag v-else-if="savedDefs.has(def.code)" size="small" type="info" class="ml-1">
                  {{ t('views.import.draftSaved') }}
                </el-tag>
              </template>
              <SpreadGrid
                  :ref="(el) => setGridRef(def.code, el)"
                  height="380px"
                  :read-only="isReadOnly"
                  :def-code="def.code"
                  :sheet-name="def.name"
                  @data-changed="onGridChanged(def.code)"
              />
            </el-tab-pane>
          </el-tabs>
        </div>
      </template>
      <el-empty v-else :description="t('views.import.emptyPick')" :image-size="60"/>
    </div>

    <!-- ============ 第 2 步：检查配置 ============ -->
    <div v-show="stepIndex === 1">
      <div class="flex items-center gap-3 mb-3">
        <el-button v-if="!isReadOnly" type="primary" :loading="busy === 'check'"
                   :disabled="!jobsKnown || isJobRunning(checkJob)"
                   @click="startCheck">
          {{ t('views.import.startPrecheck') }}
        </el-button>
        <span class="text-xs text-[#909399]">{{ t('views.import.precheckHint') }}</span>
      </div>
      <JobProgress
          v-if="jobsKnown || checkJob"
          :job="checkJob"
          :issues="checkIssues"
          :error-message="errorMessageOf(checkJob, checkIssues)"
          :read-only="isReadOnly"
          @cancel="cancelJob(checkJob)"
      />
      <el-alert
          v-if="checkJob && checkJob.status === 'COMPLETED'"
          type="success"
          :closable="false"
          show-icon
          class="mt-3"
          :title="t('views.import.precheckPassed')"
      />
      <el-alert
          v-else-if="checkJob && checkJob.status === 'FAILED'"
          type="warning"
          :closable="false"
          show-icon
          class="mt-3"
          :title="t('views.import.precheckFailed')"
      />
    </div>

    <!-- ============ 第 3 步：导入配置 ============ -->
    <div v-show="stepIndex === 2">
      <div class="flex items-center gap-3 mb-3">
        <el-button v-if="!isReadOnly" type="primary" :loading="busy === 'import'"
                   :disabled="!jobsKnown || isJobRunning(importJob)"
                   @click="startImport">
          {{ t('views.import.startImport') }}
        </el-button>
        <span class="text-xs text-[#909399]">{{ t('views.import.importHint') }}</span>
      </div>
      <JobProgress
          v-if="jobsKnown || importJob"
          :job="importJob"
          :issues="importIssues"
          :error-message="errorMessageOf(importJob, importIssues)"
          :read-only="isReadOnly"
          @cancel="cancelJob(importJob)"
      />
    </div>

    <!-- ============ 第 4 步：发布配置 ============ -->
    <div v-show="stepIndex === 3">
      <el-card shadow="never" class="mb-3.5">
        <template #header>
          <div class="flex justify-between items-center">
            <span>{{ t('views.import.stagingTitle') }}</span>
            <div class="flex items-center gap-2">
              <el-radio-group v-model="importMode" size="small" :disabled="isReadOnly" @change="onImportModeChange">
                <el-radio-button
                    value="MERGE"
                    role="radio"
                    :aria-checked="importMode === 'MERGE' ? 'true' : 'false'"
                >{{ t('views.import.mergeMode') }}
                </el-radio-button>
                <el-radio-button
                    value="REPLACE"
                    role="radio"
                    :aria-checked="importMode === 'REPLACE' ? 'true' : 'false'"
                >{{ t('views.import.replaceMode') }}
                </el-radio-button>
              </el-radio-group>
              <el-button size="small" :loading="stagingLoading" @click="loadStaging">{{
                  t('views.import.refresh')
                }}
              </el-button>
            </div>
          </div>
        </template>
        <el-empty v-if="isEmpty(staging)" :description="t('views.import.emptyStaging')" :image-size="60"/>
        <el-collapse v-else v-model="stagingOpen">
          <el-collapse-item v-for="group in staging" :key="group.defCode" :name="group.defCode">
            <template #title>
              <!-- 行高必须落在这个块级元素上：inline 子元素的小 line-height 会被 el-collapse-item__title 的 48px 行高「撑」回去 -->
              <span class="block whitespace-normal leading-snug">{{
                  t('views.import.groupTitle', {
                    name: defName(group.defCode),
                    code: group.defCode,
                    rows: group.rowCount
                  })
                }}</span>
            </template>
            <el-table :data="group.rows.slice(0, 100)" size="small" border max-height="300">
              <el-table-column prop="rowKey" :label="t('views.import.rowKey')" width="150"/>
              <el-table-column prop="opType" :label="t('views.import.actions')" width="90">
                <template #default="{ row }: { row: ConfigStagingRow }">
                  <el-tag size="small" :type="row.opType === 'DELETE' ? 'danger' : 'success'">
                    {{ row.opType === 'DELETE' ? t('views.import.opDelete') : t('views.import.opWrite') }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column
                  v-for="field in fieldsOf(group.defCode)"
                  :key="field.code"
                  :label="field.label"
                  min-width="120"
              >
                <template #default="{ row }: { row: ConfigStagingRow }">{{ cellValue(row, field.code) }}</template>
              </el-table-column>
            </el-table>
            <div v-if="group.rowCount > 100" class="py-1.5 text-xs text-[#909399]">{{
                t('views.import.first100')
              }}
            </div>
          </el-collapse-item>
        </el-collapse>
      </el-card>

      <div class="flex items-center gap-3 mb-3">
        <el-button v-if="!isReadOnly" type="primary" :loading="busy === 'publish'"
                   :disabled="!jobsKnown || isJobRunning(publishJob)"
                   @click="onStartPublishClick">
          {{ t('views.import.publish') }}
        </el-button>
        <span class="text-xs text-[#909399]">
          {{ importMode === 'REPLACE' ? t('views.import.publishReplace') : t('views.import.publishMerge') }}
        </span>
      </div>

      <!-- Q4 异步形态：发布请求恒 201，冲突只从作业终态 + issues 读出 -->
      <el-alert
          v-if="publishConflict"
          type="error"
          :closable="false"
          show-icon
          class="mb-3"
          :title="t('views.import.conflictTitle', { message: publishConflict.message })"
          :description="t('views.import.conflictDesc', { jobId: publishConflict.jobId, status: publishConflict.jobStatus, keys: join(take(publishConflict.issueKeys, 8), '、'), more: size(publishConflict.issueKeys) > 8 ? t('views.import.conflictMore') : '' })"
      />

      <JobProgress
          v-if="jobsKnown || publishJob"
          :job="publishJob"
          :issues="publishIssues"
          :error-message="errorMessageOf(publishJob, publishIssues)"
          :read-only="isReadOnly"
          @cancel="cancelJob(publishJob)"
      />
    </div>
  </TaskWizard>
</template>

<script setup lang="ts">
import {useI18n} from 'vue-i18n'
/**
 * 导入配置向导（四步：上传配置 → 检查配置 → 导入配置 → 发布配置）。
 *
 * 与蓝本的关键差别（功能差异，理由见证据文档 V6）：
 * 1. **文件即接口**：后端预检查/导入/发布读取的是任务下已落盘的 UPLOAD 文件
 *    （ImportJobRunner/PrecheckJobRunner 经 ExcelReader 读盘），不是请求体里的行数组，
 *    因此在线编辑的结果必须先 `PUT /tasks/{id}/files/{defCode}` 写回（本页在离开第 1 步前自动 flush）；
 * 2. 发布冲突按 **Q4 异步形态**处理：`POST .../jobs` 恒 201，冲突表现为作业 FAILED +
 *    `GET /jobs/{id}/issues` 文案 —— 前端只盯作业终态，绝不按同步错误判错；
 * 3. 作业进度按任务快照直接轮询（GET /jobs/{id}）；不建立任务事件通道。
 */
import {computed, h, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch} from 'vue'
import {onBeforeRouteLeave, useRoute, useRouter} from 'vue-router'
import {ElMessage, ElMessageBox, type UploadFile} from 'element-plus'
import {compact, defaultTo, find, head, isEmpty, isNil, isObjectLike, join, size, take} from 'lodash'
import DefSelector from '@/components/wizard/DefSelector.vue'
import JobProgress from '@/components/JobProgress.vue'
import SpreadGrid from '@/components/SpreadGrid.vue'
import TaskWizard from '@/components/TaskWizard.vue'
import {definitionsApi} from '@/api/definitions'
import {jobsApi} from '@/api/jobs'
import {tasksApi} from '@/api/tasks'
import {useTaskStore} from '@/stores/task'
import {useWorkspaceStore} from '@/stores/workspace'
import {buildTemplateWorkbookJson, downloadBlob, excelIssueText, xlsxFileName, type ExcelRowIssue} from '@/utils/excel'
import {toTaskIdText} from '@/utils/task-id'
import type {SheetAdapter} from '@/utils/sheet-tools'
import {watchJob} from '@/utils/job-watch'
import {userFacingErrorText} from '@/utils/ui-error'
import {logCaughtError} from '@/utils/log-caught-error'
import {confirmIrreversible, confirmPublishByMode} from '@/utils/confirm-irreversible'
import {resolvePublishMode} from '@/utils/publish-mode'
import {UPLOAD_ACCEPT, checkUploadFile} from '@/constants/upload'
import type {PublishConflictAsync} from '@/types/api'
import {parseRowData, type ConfigStagingRow} from '@/types/data'
import type {ConfigDefinition, ConfigField} from '@/types/definition'
import type {Job, ValidationIssue} from '@/types/job'
import {readImportMode, TaskSteps, type ImportMode, type Task} from '@/types/task'
import type {WorkspaceActionSource} from '@/types/tools'

const {t, locale} = useI18n()

interface GridApi {
  loadFromXlsx(blob: Blob, fields: readonly ConfigField[]): Promise<{ missingHeaders: string[] }>

  loadFromJson(json: string, fields: readonly ConfigField[]): Promise<void>

  loadData(fields: readonly ConfigField[], rows?: readonly Record<string, unknown>[]): void

  collectRows(): Array<Record<string, string>>

  toXlsxBlob(): Promise<Blob>

  validateLocal(): ExcelRowIssue[]

  getSheetAdapter(): SheetAdapter

  /** L-115：等表格内容落定（载入在途时挂起，无在途载入立即结算） */
  whenLoaded(): Promise<void>
}

interface StagingGroup {
  defCode: string
  rowCount: number
  rows: ConfigStagingRow[]
}

type BusyKind = 'persist' | 'templates' | 'upload' | 'flush' | 'check' | 'import' | 'publish' | null

const STEP_KEYS = TaskSteps.IMPORT
/** 步骤文案（i18n L-69：label 由 locale 派生，渲染期读 ⇒ 切语言即重算） */
const WIZARD_STEPS = computed(() => [
  {key: head(STEP_KEYS)!, label: t('views.import.steps.upload')},
  {key: STEP_KEYS[1], label: t('views.import.steps.check')},
  {key: STEP_KEYS[2], label: t('views.import.steps.import')},
  {key: STEP_KEYS[3], label: t('views.import.steps.publish')}
])

const route = useRoute()
const router = useRouter()
const workspace = useWorkspaceStore()
const taskStore = useTaskStore()

const taskId = ref<string | null>(readTaskId())
const task = ref<Task | null>(null)
const defs = ref<ConfigDefinition[]>([])
const defsLoading = ref(false)
const creatingTask = ref(false)
const busy = ref<BusyKind>(null)
const jobStartOwners = new Map<'check' | 'import' | 'publish', object>()

const stepIndex = ref(0)
const selectedDefs = ref<string[]>([])
const activeEditorTab = ref('')
const uploadedFiles = reactive<Record<string, string>>({})
const savedDefs = reactive(new Set<string>())

const checkJob = ref<Job | null>(null)
const importJob = ref<Job | null>(null)
const publishJob = ref<Job | null>(null)
const checkIssues = ref<ValidationIssue[]>([])
const importIssues = ref<ValidationIssue[]>([])
const publishIssues = ref<ValidationIssue[]>([])
const publishConflict = ref<PublishConflictAsync | null>(null)
/**
 * 作业清单状态：只有**当前代次**的 `listJobs` 成功才是 `known`；默认与换任务后都是 `loading`，
 * 读取失败为 `unknown`。三个启动按钮与所有 handler 创建入口只认 `known`（fail-closed）。
 */
type JobsListState = 'loading' | 'known' | 'unknown'

/** 作业清单不 known 时的说明（失败原因；loading 时为 null）。 */
const jobsLoadError = ref<string | null>(null)
const jobsListState = ref<JobsListState>('loading')
const jobsKnown = computed(() => jobsListState.value === 'known')
const retryingJobs = ref(false)
/** 清单请求序号：迟到的旧响应不得覆盖新一次请求的 known/unknown 结局。 */
let jobsListRequestSeq = 0

const staging = ref<StagingGroup[]>([])
const stagingLoading = ref(false)
const stagingOpen = ref<string[]>([])
const importMode = ref<ImportMode>('MERGE')
/** 发布确认/读取模式期间的 pending 闸（防双击弹两个确认框）。 */
const publishPending = ref(false)

const gridRefs: Record<string, GridApi> = {}

/**
 * 编辑区当前内容的**来源**（按任务代次记账）。
 *
 * 为什么不是"载入过"的布尔：这里必须回答"表格里现在是什么字节"，否则两类失真无法区分：
 * - `file` = 服务端文件字节（写回它可以覆盖同名文件，内容一致）；
 * - `template` = 客户端空模板 —— 只有**确认过服务端没有该文件**时才允许写回，
 *   否则就是把模板当内容覆盖真文件（换任务、文件清单晚到都会走到这里）。
 * 代次写在记录里：旧代次的记录天然失效，不需要"谁去 delete 谁的标记"这种会误清新标记的操作。
 */
interface EditorState {
  generation: number
  source: 'file' | 'template'
}

const editorState = new Map<string, EditorState>()

/**
 * 第 1 步编辑区的**未保存改动**标记（按配置项编码）。
 *
 * <p>为什么必须记：表格里的字节与「服务端文件」是两回事 —— 整页 `loadEditors(true)`（勾选/上传都会这么做）、
 * 取消勾选（标签页卸载）、换任务复位、离开页面都会用服务端字节
 * （或空模板）覆盖表格，用户刚改的行就此消失。有了这份标记，
 * 重载/复位/卸载前才能"先判脏再决定写回还是确认"。
 *
 * <p>置位 = `@data-changed`（真 `SpreadGrid` 在程序化载入/上色期间（`restoring`）不触发该事件，
 * 所以载入不会把自己标脏）；清零 = 载入成功 / 写回成功 / 上传替换 / 换任务复位。
 */
const dirtyDefs = reactive(new Set<string>())

/** 该配置项的编辑区是否已按**当前代次**载入过内容。 */
function isEditorReady(code: string): boolean {
  return editorState.get(code)?.generation === taskGeneration
}

/**
 * 任务代次（A→B 改绑 = 新一代）：在途的载入/写回结局一旦发现代次变了就作废。
 *
 * 为什么需要：`editorState` / `uploadedFiles` / `savedDefs` 是进程级状态，而任务绑定可以在
 * **同一个组件实例**上换掉（`navigate_to` 只改路由 query）。不换代次，旧任务回来的文件清单、
 * 载入完成标记、甚至整本工作簿字节都会落到新任务的页面上（A 的数据写进 B）。
 */
let taskGeneration = 0
/**
 * 当前任务的服务端文件清单是否读到（`GET /files`）。
 *
 * `false` 的含义是"**不知道**服务端有哪些文件"，不是"没有文件"：把它当空清单会让第 1 步
 * 用客户端空模板 `PUT` 上去，直接覆盖服务端已有文件。所以它是**载入的前置条件**：
 * 清单未知时 `loadEditors` 不构造模板（见 `canEnsureFileList`），写回闸也不放行（`flushEditors`）。
 */
const filesOk = ref(false)
/** 文件清单的在途请求（单飞：清单只拉一次，载入/写回/重试共用同一笔）。 */
let filesInFlight: Promise<boolean> | null = null
/**
 * 作业跟踪 dispose 柄表（check / import / publish 三个 kind 可并存）。
 *
 * 为什么不是裸数组：同 kind 重跑（例如再次「预检查」）时旧 watcher 必须被回收 ——
 * 否则它继续按旧 jobId 打后端，且在途快照会把**上一个作业**的状态写回新作业位
 * （蓝本：ExportWizardView 改绑时的 stopJobWatchForTaskSwitch + beginWatchJob 首行 stopWatchJob?.()）。
 * 回收语义 = 原 createJobWatcherRegistry 的收窄（唯一消费者即本页）：同 kind 先释放旧柄再登记，
 * 卸载/结束全释放；在途快照作废由 job-watch.ts 的 disposed 复检承载（与注册表时代同一道闸）。
 */
const jobWatchDisposes = new Map<string, () => void>()

const editorDefs = computed(() =>
    compact(selectedDefs.value
        .map((code) => find(defs.value, (item) => item.code === code)))
)

const taskSubtitle = computed(() => {
  if (!task.value) {
    return taskId.value ? t('views.import.taskBound', {id: taskId.value}) : ''
  }
  return `#${task.value.id} · ${task.value.title}`
})

/**
 * 步骤条节点级状态（下标与 `WIZARD_STEPS` 对齐）：按**该步作业的终态**逐节点给色，
 * 与当前浏览到哪一步无关。失败步红 + 「（失败）」文字；取消步中性灰（`el-step`
 * 无 cancelled 档，用 'wait' 表达）—— 第 1 步是纯页面步骤、无作业，恒为 ''。
 */
const stepStatuses = computed<('' | 'error' | 'wait')[]>(() => [
  '',
  checkJob.value?.status === 'FAILED' ? 'error' : checkJob.value?.status === 'CANCELLED' ? 'wait' : '',
  importJob.value?.status === 'FAILED' ? 'error' : importJob.value?.status === 'CANCELLED' ? 'wait' : '',
  publishJob.value?.status === 'FAILED' ? 'error' : publishJob.value?.status === 'CANCELLED' ? 'wait' : ''
])

/**
 * 只读态判定：终案「COMPLETED / CANCELLED 即结束」**不能照字面实现** ——
 * 后端 `JobTerminalWriter` 对**任何**作业终态都调 `TaskService.applyJobOutcome`，`PrecheckJobRunner`
 * 预检查 0 错误即把作业置 COMPLETED ⇒ 任务当场变 COMPLETED。照字面实现会在预检查通过瞬间进入只读、
 * 页脚「下一步 / 启动导入 / 确认发布」全消失，**导入主流程死锁**。
 *
 * 因此"已结束"取「该类型的**最终作业**已成功」为收口判据：导入流程走完 = 最新 PUBLISH 作业 COMPLETED。
 * `publishJob` 为 null（作业未恢复 / 绑定的是导出任务）时 `=== 'COMPLETED'` 天然为 false ⇒ 仍视为进行中。
 * `currentStep` 不能当判据：`TaskService.complete()`（唯一写 `DONE` 的方法）在仓内无调用点，
 * `currentStep` 实测永不为 `DONE`。
 */
const isReadOnly = computed(
    () =>
        task.value?.status === 'CANCELLED' ||
        (task.value?.type === 'IMPORT' &&
            task.value?.status === 'COMPLETED' &&
            publishJob.value?.status === 'COMPLETED')
)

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
 * 字段可用性（编辑区载入 / 写回的公共前置）。
 *
 * 0 字段时 `loadFromXlsx` / `loadFromJson` 会"成功"载入一张 0 列的表，`editorState` 被置位，
 * 随后 `toXlsxBlob()` 产出空工作簿 —— 预检查/导入读到的就是这个空文件（覆盖了用户上传的
 * 真实文件），页面上却显示"已保存草稿"。
 */
function fieldsUnavailableReason(code: string): string | null {
  if (defOf(code) === null) {
    return `配置定义 ${code} 不在当前定义列表里（定义列表可能尚未加载或加载失败）`
  }
  if (isEmpty(fieldsOf(code))) {
    return `配置定义 ${code} 没有字段`
  }
  return null
}

function setGridRef(code: string, el: unknown): void {
  if (!el) {
    delete gridRefs[code]
    // 只摘同代次的记录：卸载发生在换任务之后时不得清掉新代次已载入的标记
    if (editorState.get(code)?.generation === taskGeneration) {
      editorState.delete(code)
    }
    return
  }
  gridRefs[code] = el as GridApi
}

function isJobRunning(job: Job | null): boolean {
  return job !== null && ['PENDING', 'RUNNING'].includes(job.status)
}

function errorMessageOf(job: Job | null, issues: readonly ValidationIssue[]): string | null {
  if (!job || job.status !== 'FAILED') {
    return null
  }
  const first = find(issues, (issue) => issue.severity === 'ERROR')
  return first ? first.message : t('views.import.jobFailed', {count: job.errorCount})
}

function cellValue(row: ConfigStagingRow, fieldCode: string): string {
  const data = parseRowData(row)
  const value = data[fieldCode]
  return isNil(value) ? '' : String(value)
}

// ── 选中集 → 工作区（本页唯一写入口） ────────────────────────────────────────────

/**
 * 把页面选中集收敛进 workspace（AI 上下文 `extra.selectedDefs` 的唯一来源）。
 *
 * 手动勾选（`DefSelector` 的 v-model）只改本页 `selectedDefs` ref 时，`workspace.selectedDefs`
 * 要等到 `persistSelection()`（推进步骤等动作）才更新 ⇒ AI 侧 `buildContext()` 读到旧值。
 * 相等短路 ⇒ 恢复任务（`loadTask` 同步块内先赋 ref、紧接着 `enterPage({selectedDefs})`）
 * 不会二次 touch；比较按集合（顺序不敏感，裁决⑤）。
 */
function syncSelectedDefsToWorkspace(source: WorkspaceActionSource = 'UI'): void {
  const codes = [...selectedDefs.value]
  const current = new Set(workspace.selectedDefs)
  if (size(current) === size(codes) && codes.every((code) => current.has(code))) {
    return
  }
  workspace.setSelectedDefs(codes, 'REPLACE', source)
}

// ── 加载 ──────────────────────────────────────────────────────────────────────

/**
 * 等待定义列表就绪的上限（毫秒；与导出向导同口径）。
 *
 * <p>挂载时 `canLoadDefinitions()` 与 `loadTask()` 并行，`selectedDefs` 的 watch 会在定义到达前
 * 触发 `loadEditors()` —— 此刻 `editorDefs` 为空，一次什么都没载入就结束。首轮定义**失败**后
 * 换任务（`canBindTask → loadTask → watch`）也没有任何重试 ⇒ 编辑区永久空白。这里补上与导出
 * 侧同族的"等待 / 补一次 / 到达后恢复"，失败仍 fail-closed（不按 0 字段载入）。
 */
const DEFINITIONS_READY_TIMEOUT_MS = 10_000

/**
 * 定义补请求的**冷却时长**（毫秒）：一次失败后，冷却期内的编辑区载入直接快速失败，
 * 不再为每个 AI 工具调用各发一次 `GET /api/definitions`（挂起/失败时会把 60s 工具预算吃满）。
 * 显式换任务或用户显式重载会重置冷却（= 新的重试意图）。
 */
const DEFINITIONS_RETRY_COOLDOWN_MS = 5_000

/** 定义列表是否成功读到过（空列表也算成功；失败保持 false）。 */
const defsLoaded = ref(false)
/** 定义列表的在途请求（单飞：挂载 / 编辑区等待 / 补载共用同一笔）。 */
let defsInFlight: Promise<boolean> | null = null
/** 本轮定义补请求的冷却截止（毫秒时间戳）。失败后在冷却期内快速失败，不再每个工具调用重发 GET。 */
let definitionsRetryBlockedUntil = 0
/** 本轮定义请求的起始时刻（用于把"等待上界"按**每次请求**计，而不是每次调用各等一轮）。 */
let defsAttemptStartedAt = 0

async function canLoadDefinitions(): Promise<boolean> {
  if (defsInFlight !== null) {
    return await defsInFlight
  }
  defsLoading.value = true
  if (defsAttemptStartedAt === 0) {
    defsAttemptStartedAt = Date.now()
  }
  const run = (async (): Promise<boolean> => {
    try {
      defs.value = await definitionsApi.listDefinitions()
      defsLoaded.value = true
      // 定义晚到：因"没定义"没能载入的编辑区自动补载（不必等用户重开标签 / 刷新整页）
      void recoverEditorsAfterDefinitions()
      return true
    } catch (error) {
      defsLoaded.value = false
      // 失败即进入冷却：AI 工具的连续调用不得各自再发一次 GET（挂起/失败时会把预算吃满）
      definitionsRetryBlockedUntil = Date.now() + DEFINITIONS_RETRY_COOLDOWN_MS
      ElMessage.error(userFacingErrorText(error, t('views.import.msg.defsLoadFailed')))
      return false
    } finally {
      defsLoading.value = false
      defsAttemptStartedAt = 0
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
 * 等待预算是**按本次请求**计的：同一个挂起请求被多次调用等待时，后续调用只等"剩余额度"，
 * 不会每次调用各等满一轮（否则一个挂起请求会被 AI 的连续工具调用反复消费预算）。
 *
 * @returns true = 已成功读到**非空**定义列表（可建编辑区）；false = 加载中到点 / 失败 / 列表为空
 */
async function canAwaitDefinitionsReady(timeoutMs = DEFINITIONS_READY_TIMEOUT_MS): Promise<boolean> {
  if (defsInFlight === null) {
    return defsLoaded.value && !isEmpty(defs.value)
  }
  const elapsed = defsAttemptStartedAt === 0 ? 0 : Date.now() - defsAttemptStartedAt
  const remaining = Math.max(0, timeoutMs - elapsed)
  if (remaining === 0) {
    return false
  }
  let timer: ReturnType<typeof setTimeout> | null = null
  const expired = new Promise<boolean>((resolve) => {
    timer = setTimeout(() => resolve(false), remaining)
  })
  try {
    const ok = await Promise.race([defsInFlight, expired])
    return defaultTo(ok, false) && !isEmpty(defs.value)
  } finally {
    if (timer !== null) {
      clearTimeout(timer)
    }
  }
}

/**
 * 编辑区载入前的定义闸：已有定义 ⇒ 直接过；在途 ⇒ 有界等待；首轮失败 ⇒ **冷却期内快速失败**，
 * 冷却结束（或用户显式换任务 / 重载）后才再补一次请求。
 *
 * 补请求只在 `!defsLoaded` 时发生（成功读到空列表后不再重复）—— 它由"编辑区真的要载入"
 * 这一动作触发，且同一失败后有 5s 冷却（不是轮询、也不是每次工具调用都重发）。
 */
async function ensureDefinitionsForEditors(): Promise<void> {
  if (!isEmpty(defs.value)) {
    return
  }
  if (defsInFlight !== null) {
    await canAwaitDefinitionsReady()
    return
  }
  if (defsLoaded.value) {
    return
  }
  if (Date.now() < definitionsRetryBlockedUntil) {
    return
  }
  await canLoadDefinitions()
}

/** 重置定义补请求冷却（显式换任务 / 用户显式重载 = 新的重试意图）。 */
function resetDefinitionsRetryCooldown(): void {
  definitionsRetryBlockedUntil = 0
}

/**
 * 定义到达后的自动恢复：第 1 步有选中项时补载尚未载入的编辑区（`loadEditors` 只补未载入的）。
 */
async function recoverEditorsAfterDefinitions(): Promise<void> {
  if (stepIndex.value !== 0 || taskId.value === null || isEmpty(selectedDefs.value)) {
    return
  }
  await loadEditors()
}

/**
 * 加载任务详情 + 文件清单 + 作业/暂存面。
 *
 * **顺序纪律（C1 根面）**：文件清单必须在 `selectedDefs` 之前落定。`selectedDefs` 的赋值会
 * 触发 watch → `loadEditors()`，而编辑区走"下载服务端文件"还是"构造空模板"取决于
 * `uploadedFiles`。若先赋选中集再等清单，编辑区必然先构造出模板并置位"已载入"，
 * 清单回来后**没有任何东西会重载它** ⇒ 第 1 步「下一步」就把模板 PUT 覆盖 B 的真实文件。
 */
function applyImportTaskState(loaded: Task): void {
  task.value = loaded
  selectedDefs.value = (loaded.items ?? []).map((item) => item.defCode)
  const mode = readImportMode(loaded)
  if (mode) {
    importMode.value = mode
  }
  const restored = STEP_KEYS.indexOf(loaded.currentStep as (typeof STEP_KEYS)[number])
  stepIndex.value = restored >= 0 ? restored : 0
  activeEditorTab.value = head(selectedDefs.value) ?? ''
  workspace.enterPage({
    pageId: 'import',
    page: 'import',
    taskType: 'IMPORT',
    step: STEP_KEYS[stepIndex.value],
    taskId: taskId.value,
    taskStatus: loaded.status,
    selectedDefs: [...selectedDefs.value],
    importMode: importMode.value
  })
}

async function loadTask(): Promise<void> {
  const generation = taskGeneration
  const forTask = taskId.value
  if (forTask === null) {
    return
  }
  let loaded: Task
  try {
    loaded = await tasksApi.getTask(forTask)
  } catch (error) {
    // 只有仍是同一代次、同一目标任务时才收口；迟到的失败不得改写已切换后的现场。
    if (generation === taskGeneration && forTask === taskId.value) {
      ElMessage.error(userFacingErrorText(error, t('views.import.msg.taskLoadFailed')))
      await resetToPureImport(null)
    }
    return
  }
  // 旧任务的详情晚到：不得覆盖新任务的标题/步骤/勾选（I5）；目标任务号也必须仍是当前任务。
  if (generation !== taskGeneration || forTask !== taskId.value) {
    return
  }
  // 类型相反 ⇒ 本页不是它的向导：**静默**改投导出向导（不弹提示），否则导入页会拿一条
  // 导出任务恢复上传清单与编辑区（"导出任务显示成导入向导"）。
  if (loaded.type === 'EXPORT') {
    await router.replace({name: 'export-wizard', query: {taskId: String(forTask)}})
    return
  }
  task.value = loaded
  // 清单先落定：编辑区的"文件 / 模板"分支只能基于已知清单决定
  await canEnsureFileList()
  if (generation !== taskGeneration || forTask !== taskId.value) {
    return
  }
  applyImportTaskState(loaded)
  // 选择集/清单就绪后参与既有单飞：勾选 watch 已发起载入时等它完成，否则补一次未载入的编辑区。
  // 自动路径不做 force 重置，避免与 watch 重复载入同一配置项。
  if (filesOk.value && stepIndex.value === 0 && !isEmpty(selectedDefs.value)) {
    await loadEditors()
    if (generation !== taskGeneration || forTask !== taskId.value) {
      return
    }
  }
  await resumeJobs()
  if (generation !== taskGeneration || forTask !== taskId.value) {
    return
  }
  if (stepIndex.value === 3) {
    await loadStaging()
  }
}

/**
 * 已上传文件（UPLOAD 类型）→ 标签与编辑区内容来源。
 *
 * @returns 文件清单是否读到。`false` 时页面**不知道**服务端有哪些文件，写回闸必须关闭。
 */
async function canLoadUploadedFiles(): Promise<boolean> {
  if (taskId.value === null) {
    filesOk.value = false
    return false
  }
  const generation = taskGeneration
  try {
    const files = await tasksApi.getFiles(taskId.value)
    // 换任务期间回来的清单属于旧任务：不得挂到新任务的标签上
    if (generation !== taskGeneration) {
      return false
    }
    for (const file of files) {
      if (file.fileType === 'UPLOAD') {
        uploadedFiles[file.defCode] = file.fileName ?? `${file.defCode}.xlsx`
        savedDefs.add(file.defCode)
      }
    }
    filesOk.value = true
    // 清单晚到（首次失败后补读成功 / 迟到的首次清单）：按"无文件"构造的模板不是服务端内容，
    // 必须作废，等调用方按文件重载（`flushEditors` 会 `await loadEditors(true)`）。
    for (const [code, state] of [...editorState]) {
      if (state.generation === generation && state.source === 'template' && uploadedFiles[code] !== undefined) {
        editorState.delete(code)
      }
    }
    return true
  } catch (error) {
    logCaughtError(error, 'import-wizard:request')
    // 文件列表失败不影响向导本身 —— 但"不知道有哪些文件"绝不能当成"没有文件"
    if (generation === taskGeneration) {
      filesOk.value = false
    }
    return false
  }
}

/**
 * 保证文件清单已落定（单飞：并发调用共享同一笔请求）。
 *
 * 这是编辑区载入的**前置条件**：清单未知时不允许构造模板（否则模板会被当成内容写回）。
 */
async function canEnsureFileList(): Promise<boolean> {
  if (filesOk.value) {
    return true
  }
  if (filesInFlight !== null) {
    return await filesInFlight
  }
  const run = canLoadUploadedFiles()
  filesInFlight = run
  try {
    return await run
  } finally {
    if (filesInFlight === run) {
      filesInFlight = null
    }
  }
}

/**
 * 换任务（A→B）时的页面态复位。
 *
 * 与 `ExportWizardView#resetTaskScopedState` 同因同修：下列状态是**跨任务**的进程级状态。
 * 同一路由记录下换成任务 B、而 B 有同名配置项时：
 * 1. `editorState` 仍说"已载入" ⇒ 不重新载入，编辑区里还是 **A 的字节**；
 * 2. `uploadedFiles` 仍是 A 的文件名 ⇒ 载入分支选错（去下载 B 根本没有的文件）；
 * 3. 随后第 1 步的 `flushEditors` 把 A 的字节 `PUT /tasks/B/files/{code}` ⇒ **A 的数据写进 B**。
 * 另外旧任务的作业跟踪（watcher）会继续按旧 jobId 取数、把旧作业的进度/终态写回本页。
 */
function resetTaskScopedState(): void {
  taskGeneration += 1
  filesOk.value = false
  filesInFlight = null
  editorLoadInFlight = null
  // 选择集与步骤也是任务作用域：换任务/回纯 import 时不得把 A 的勾选与步骤留给下一页
  selectedDefs.value = []
  stepIndex.value = 0
  activeEditorTab.value = ''
  for (const code of Object.keys(uploadedFiles)) {
    delete uploadedFiles[code]
  }
  savedDefs.clear()
  editorState.clear()
  // 脏标记是任务级状态：换任务时已经结算（写回或用户确认放弃）过，这里清零
  dirtyDefs.clear()
  // 导入模式是任务设置（settingsJson）：不复位会让 B 继承 A 的模式（界面与 AI 上下文都错）
  importMode.value = 'MERGE'
  // 表格视口里显示的仍是上一个任务的内容：清空，B 的载入成功后才会有内容
  for (const [code, grid] of Object.entries(gridRefs)) {
    try {
      grid.loadData(fieldsOf(code), [])
    } catch (error) {
      logCaughtError(error, 'views/ImportWizardView.vue:649')
      // 引擎未就绪等情形：真正的载入由 loadEditors 覆盖，清屏失败不影响读闸
    }
  }
  for (const dispose of [...jobWatchDisposes.values()]) {
    dispose()
  }
  jobWatchDisposes.clear()
  checkJob.value = null
  importJob.value = null
  publishJob.value = null
  checkIssues.value = []
  importIssues.value = []
  publishIssues.value = []
  publishConflict.value = null
  staging.value = []
  stagingOpen.value = []
  // 作业清单的“未知”是任务级事实：换任务后默认 loading，只有新任务的 listJobs 成功才 known。
  jobsListRequestSeq += 1
  jobsListState.value = 'loading'
  jobsLoadError.value = null
  // 任务级 loading 标志（N1）：在途操作的 finally 有"仅同代次复位"的守卫，换任务后不会自己清；
  // 不在这里复位，新任务的页面上就是永久转圈的按钮（保存草稿/刷新暂存/发布…直到刷新页面）。
  jobStartOwners.clear()
  busy.value = null
  stagingLoading.value = false
  publishPending.value = false
}

/** 恢复未完成的作业（刷新页面后仍能看到进度与明细）。 */
type JobsResumeOutcome = 'known' | 'unknown' | 'stale'

async function resumeJobs(): Promise<JobsResumeOutcome> {
  if (taskId.value === null) {
    return 'stale'
  }
  const generation = taskGeneration
  const forTask = taskId.value
  const requestSeq = jobsListRequestSeq += 1
  jobsListState.value = 'loading'
  let jobs: Job[]
  try {
    jobs = await jobsApi.listJobs(forTask)
  } catch (error) {
    logCaughtError(error, 'import-wizard:request')
    if (isCurrentJobsRequest(generation, requestSeq, forTask)) {
      jobsListState.value = 'unknown'
      jobsLoadError.value = userFacingErrorText(error, t('views.import.msg.jobsListLoadFailed'))
      return 'unknown'
    }
    return 'stale'
  }
  // 旧任务的作业列表晚到：不得挂到新任务的作业面板，更不得为新任务登记旧作业的 watcher（I5）
  if (!isCurrentJobsRequest(generation, requestSeq, forTask)) {
    return 'stale'
  }
  const latest = (type: 'PRECHECK' | 'IMPORT' | 'PUBLISH'): Job | undefined =>
      find(jobs, (job) => job.jobType === type)
  try {
    const check = latest('PRECHECK')
    if (check) {
      await attachJob('check', check, generation)
    }
    const importOne = latest('IMPORT')
    if (importOne) {
      await attachJob('import', importOne, generation)
    }
    const publish = latest('PUBLISH')
    if (publish) {
      await attachJob('publish', publish, generation)
    }
  } catch (error) {
    logCaughtError(error, 'import-wizard:jobs-attach')
    // 恢复未完成不等于“没有作业”：保持 unknown 并给出唯一重试入口，不能发布 known。
    if (isCurrentJobsRequest(generation, requestSeq, forTask)) {
      jobsListState.value = 'unknown'
      jobsLoadError.value = t('views.import.msg.jobsAttachFailed')
      return 'unknown'
    }
    return 'stale'
  }
  // 挂接是多个 await：期间换任务或被新清单请求取代时，本调用已作废。
  // 不得发布 known（创建闸保持关闭），也不得把旧作业当成当前页面的恢复结果。
  if (!isCurrentJobsRequest(generation, requestSeq, forTask)) {
    return 'stale'
  }
  jobsListState.value = 'known'
  jobsLoadError.value = null
  return 'known'
}

/** 本次清单调用是否仍是当前任务代次下的最新一次请求。 */
function isCurrentJobsRequest(generation: number, requestSeq: number, forTask: string): boolean {
  return generation === taskGeneration && requestSeq === jobsListRequestSeq && taskId.value === forTask
}

/** 作业清单未知时的唯一重试入口。 */
async function retryJobs(): Promise<void> {
  retryingJobs.value = true
  try {
    await resumeJobs()
  } finally {
    retryingJobs.value = false
  }
}

async function attachJob(
    kind: 'check' | 'import' | 'publish',
    job: Job,
    generation: number = taskGeneration
): Promise<void> {
  if (generation !== taskGeneration) {
    return
  }
  if (kind === 'check') {
    checkJob.value = job
  } else if (kind === 'import') {
    importJob.value = job
  } else {
    publishJob.value = job
  }
  if (job.id !== undefined) {
    await refreshIssues(kind, job.id, generation)
  }
  if (generation !== taskGeneration) {
    return
  }
  if (isJobRunning(job) && job.id !== undefined) {
    beginWatchJob(kind, job.id, generation)
  } else if (kind === 'publish' && job.status === 'FAILED') {
    await buildPublishConflict(job)
  }
}

// ── 第 1 步：模板 / 上传 / 在线编辑 ────────────────────────────────────────────

/**
 * 选中集落库（默认写到当前绑定任务；换任务在途的调用方传入口捕获的任务号）。
 *
 * <p>**唯一提交点是"下一步"**（`flushEditors`）：配置项选择在页面上是草案，下载模板/上传
 * 只读草案、各自携带编码请求即可（见 {@link downloadTemplates} / {@link uploadOne}），
 * 不得借这两个动作把选择集写进 task_items。
 */
async function persistSelection(forTask: string | null = taskId.value): Promise<void> {
  if (forTask === null || isEmpty(selectedDefs.value)) {
    return
  }
  await tasksApi.selectDefs(forTask, [...selectedDefs.value])
  // 与 watch / AI handler 共用同一收敛点（勾选早已同步时此处短路）
  syncSelectedDefsToWorkspace()
}

/**
 * 下载模板：只按当前草案的选中集取模板字节（`GET /files/templates?codes=…`）。
 *
 * <p>不提交选择集 —— 下载模板不改变服务端任务，选择集的提交点是"下一步"（`flushEditors`）。
 */
async function downloadTemplates(): Promise<void> {
  if (taskId.value === null) {
    ElMessage.warning(t('views.import.msg.noTaskBound'))
    return
  }
  if (isEmpty(selectedDefs.value)) {
    ElMessage.warning(t('views.import.msg.pickDefs'))
    return
  }
  busy.value = 'templates'
  try {
    const blob = await tasksApi.downloadTemplates(taskId.value, [...selectedDefs.value])
    const name = size(selectedDefs.value) === 1
        ? xlsxFileName(head(selectedDefs.value) ?? '', defName(head(selectedDefs.value) ?? ''))
        : `templates-${taskId.value}.zip`
    downloadBlob(blob, name)
    ElMessage.success(t('views.import.msg.templateDownloaded', {name}))
  } catch (error) {
    ElMessage.error(userFacingErrorText(error, t('views.import.msg.templateDownloadFailed')))
  } finally {
    busy.value = null
  }
}

/**
 * 未保存编辑的**确认放弃**对话框（唯一的确认入口）。
 *
 * <p>只问一件事："这些编辑写不回服务端，你还要继续吗？"——调用方按返回值决定是否维持原状
 * （勾选/导航/任务都不动，脏标记保留）。文案全部走 locales（`views.import.msg.*`），
 * 动态内容按完整模板插值（codes / reason / taskId）。
 *
 * @returns true = 用户确认放弃这些编辑；false = 用户取消（调用方必须回滚到原状）
 */
async function canConfirmDiscardEdits(title: string, message: string, confirmText: string): Promise<boolean> {
  try {
    return await ElMessageBox.confirm(message, title, {
      type: 'warning',
      confirmButtonText: confirmText,
      cancelButtonText: t('views.import.dialog.unsavedEditKeep')
    }).then(
        () => true,
        (error) => {
          if (error === 'cancel' || error === 'close') {
            return false
          }
          throw error
        }
    )
  } catch (error) {
    logCaughtError(error, 'views/ImportWizardView.vue:795')
    return false
  }
}

/**
 * 上传前的脏区确认。
 *
 * <p>为什么是"确认"而不是"写回"：上传的文件就是该配置项要落盘的新内容，把编辑区里的旧编辑写回
 * 只会把刚上传的文件盖回旧数据；所以这里只能让用户明确知道"匹配到的编辑区会被刷新"。
 * 未匹配到的配置项不受影响（{@link uploadOne} 只重载被替换的编码）。
 *
 * @returns false = 用户取消本次上传（调用方必须中止，一个字节都不发）
 */
async function canConfirmDirtyBeforeUpload(): Promise<boolean> {
  if (isEmpty(dirtyDefs)) {
    return true
  }
  return await canConfirmDiscardEdits(
      t('views.import.dialog.unsavedUploadTitle'),
      t('views.import.msg.unsavedUploadConfirm', {codes: join([...dirtyDefs], '、')}),
      t('views.import.dialog.unsavedUploadConfirm')
  )
}

/** 上传成功后的匹配回填：文件名标签、草稿状态与编辑区载入标记按服务端事实重置。 */
function applyUploadedMatches(matched: Array<{ defCode: string; fileName: string }>): void {
  for (const item of matched) {
    uploadedFiles[item.defCode] = item.fileName
    savedDefs.add(item.defCode)
    editorState.delete(item.defCode)
    dirtyDefs.delete(item.defCode)
  }
}

async function showUnmatchedFiles(files: string[] | undefined): Promise<void> {
  if (!files || isEmpty(files)) {
    return
  }
  await ElMessageBox.alert(
      h('span', {class: 'whitespace-pre-line'}, join(files, '\n')),
      t('views.import.unmatchedFiles'),
      {type: 'warning'}
  )
}

/**
 * 单个文件的上传（用户手点 el-upload 的唯一链路）：携带当前草案 `defCodes` 上传 →
 * 匹配回填 → 只刷新被替换的编辑区 → 返回一句页面摘要（**不含路径**）。
 *
 * <p>上传**不提交选择集**：落库对象是 `task_files` + 文件存储，文件名匹配由后端按请求携带的
 * `defCodes` 完成（选择集的提交点仍是"下一步"）。
 */
async function uploadOne(file: File): Promise<string> {
  // F9：扩展名 / 大小前置拦截。所有手点入口都汇到本函数，因此**只这一处**就覆盖全部入口：
  // - 扩展名：`.xlsx` / `.zip`（常量与选择器 accept 同源，见 constants/upload）；
  // - 大小：后端 `spring.servlet.multipart.max-file-size: 5MB` 的前置镜像 —— 只是提前给
  //   可行动提示，后端仍是权威（放行不等于受理，拒绝也绝不替它补收）。
  const rejection = checkUploadFile(file)
  if (rejection) {
    const message = t(rejection.key, {name: rejection.name})
    ElMessage.warning(message)
    return `未上传：${message}`
  }
  if (taskId.value === null || isEmpty(selectedDefs.value)) {
    ElMessage.warning(t('views.import.msg.pickDefs'))
    return '未上传：请先勾选配置项'
  }
  // 上传会替换匹配项的编辑区内容 ⇒ 有未保存编辑时先明确确认（确认框期间可能换任务，
  // 故代次/任务号在确认之后才捕获）
  if (!(await canConfirmDirtyBeforeUpload())) {
    return t('views.import.msg.uploadCancelledUnsaved')
  }
  const generation = taskGeneration
  const forTask = taskId.value
  // 草案选择集的快照：上传在途时用户可能继续勾选，匹配口径必须是"发起这一刻"的选中集
  const draftDefCodes = [...selectedDefs.value]
  busy.value = 'upload'
  try {
    const result = await tasksApi.uploadFile(forTask, file, draftDefCodes)
    // 上传在途时换了任务：结果属于旧任务，不得把文件名/标签挂到新任务上（I5）
    if (generation !== taskGeneration) {
      return '上传已提交给原任务，但页面已切换到别的任务，本次结果未应用到当前页面'
    }
    const matched = result.matchedFiles ?? []
    applyUploadedMatches(matched)
    await showUnmatchedFiles(result.unmatchedFiles)
    ElMessage.success(t('views.import.msg.uploadedMatched', {count: size(matched)}))
    // 用服务端刚存下的文件刷新编辑区（保证"所见即服务端所有"）
    await nextTick()
    // **只**重载本次被替换的配置项 —— 整页 `loadEditors(true)` 会把其它配置项
    // 未保存的编辑一并换成服务端旧文件（这正是不该被上传偷偷带走的数据）
    await loadEditors(true, matched.map((item) => item.defCode))
    return `已上传并匹配 ${size(matched)} 个文件`
  } catch (error) {
    logCaughtError(error, 'views/ImportWizardView.vue:891')
    const message = t('views.import.msg.uploadFailed')
    ElMessage.error(message)
    return `上传失败：${message}`
  } finally {
    busy.value = null
  }
}

async function handleUpload(uploadFile: UploadFile): Promise<void> {
  const file = uploadFile.raw
  if (!file) {
    return
  }
  await uploadOne(file)
}

/**
 * 载入各配置项的编辑区：有 UPLOAD 文件用文件，否则用客户端生成的模板。
 *
 * <p>L-115：并发调用会各扫一遍（同一张表被重复 `fromJSON`），用 `editorLoadInFlight` 并到
 * 同一次载入上 —— 手动标签切换等调用方等待的必须是**这一次真的载入**。批次按
 * `taskGeneration + taskId + selectedDefs + only` 记录结构键：非 force 等到在途批次结束后重算
 * 当前键，同键说明当前请求已被覆盖，直接返回；异键且再无在途批次则补跑当前键批次，等待期间
 * 出现新批次继续等待对账 —— 空选择/旧代次的批次不再吞掉换任务后的载入。
 *
 * <p>**前置条件（C1）**：文件清单必须先落定。清单未知时既不能下载（不知道有没有文件），
 * 更不能构造模板（模板会被当成内容写回）。所以这里先 `canEnsureFileList()`；拉不到就不载入，
 * 由写回闸如实拦下并提示重试。
 *
 * @param force `true` = 已载入的也重载（只有**内容确实被替换**时才该这么用：上传新文件）。
 *   默认 `false` 只补未载入的 —— 勾选配置项时若整页强制重载，会把其它配置项未保存的编辑
 *   换成服务端旧文件。
 * @param only 只处理这些配置项（`[]` = 一个都不处理）；省略 = 全部 `editorDefs`。
 */
let editorLoadInFlight: Promise<void> | null = null
let editorLoadKey: string | null = null

/** 在途编辑区批次的结构键：代次 + 任务 + 选择集 + only。 */
function editorBatchKey(only?: readonly string[]): string {
  return join([
    taskGeneration,
    taskId.value ?? '',
    join(selectedDefs.value, '\u0000'),
    only === undefined ? '*' : `only:${join(only, '\u0000')}`
  ], '\u0001')
}

async function loadEditors(force = false, only?: readonly string[]): Promise<void> {
  // 显式重载（force）= 用户重试意图：允许重新尝试定义列表（冷却期不再挡住重试）
  if (force) {
    resetDefinitionsRetryCooldown()
  }
  // 非 force 空目标没有可载入项，不占用单飞
  if (!force && (only === undefined ? isEmpty(selectedDefs.value) : isEmpty(only))) {
    return
  }
  if (editorLoadInFlight !== null) {
    if (force) {
      await editorLoadInFlight
    } else {
      while (editorLoadInFlight !== null) {
        const awaited = editorLoadInFlight
        const awaitedKey = editorLoadKey
        await awaited
        if (awaitedKey === editorBatchKey(only)) {
          return
        }
      }
    }
  }
  const key = editorBatchKey(only)
  const run = loadEditorsNow(force, only)
  editorLoadInFlight = run
  editorLoadKey = key
  try {
    await run
  } finally {
    if (editorLoadInFlight === run) {
      editorLoadInFlight = null
      editorLoadKey = null
    }
  }
}

async function loadEditorsNow(force: boolean, only?: readonly string[]): Promise<void> {
  if (stepIndex.value !== 0 || taskId.value === null) {
    return
  }
  const generation = taskGeneration
  const forTask = taskId.value
  const listed = await canEnsureFileList()
  if (generation !== taskGeneration) {
    return
  }
  if (!listed) {
    // 清单未知：不构造模板（否则模板会被当成 B 的文件内容写回）。用户可见地说明一次。
    ElMessage.warning(t('views.import.msg.fileListRequired'))
    return
  }
  await nextTick()
  // 定义闸：选中项里有人"定义还没到"时，先等（在途）/ 补一次（首轮失败）再算 targets。
  // 否则 `editorDefs` 为空 ⇒ 一次什么都没载入就结束（首轮失败后换任务时还永不重试）。
  if (selectedDefs.value.some((code) => defOf(code) === null) && isEmpty(defs.value)) {
    await ensureDefinitionsForEditors()
    if (generation !== taskGeneration) {
      return
    }
    if (isEmpty(selectedDefs.value)) {
      return
    }
  }
  const targets = only === undefined
      ? editorDefs.value
      : editorDefs.value.filter((def) => only.includes(def.code))
  for (const def of targets) {
    // 换任务后本次载入属于旧任务：直接丢弃，不写标记、不画字节
    if (generation !== taskGeneration) {
      return
    }
    if (isEditorReady(def.code) && !force) {
      continue
    }
    const grid = gridRefs[def.code]
    if (!grid) {
      continue
    }
    // 字段闸（fail-closed）：0 字段的表格会"载入成功"但没有任何列，随后写回就是空文件。
    // 直接不载入、不置位（`editorState` 缺失 ⇒ 写回闸也不放行）。
    const fieldsProblem = fieldsUnavailableReason(def.code)
    if (fieldsProblem !== null) {
      if (generation === taskGeneration) {
        ElMessage.error(t('views.import.msg.editorFieldsUnavailable', {code: def.code}))
      }
      continue
    }
    try {
      if (uploadedFiles[def.code]) {
        const blob = await tasksApi.downloadFile(forTask, def.code)
        // 下载在途时换了任务：A 的字节不得画进 B 的面板（I3）
        if (generation !== taskGeneration) {
          return
        }
        const {missingHeaders} = await grid.loadFromXlsx(blob, def.fields)
        if (!isEmpty(missingHeaders)) {
          ElMessage.warning(t('views.import.msg.missingHeaders', {code: def.code, headers: join(missingHeaders, ', ')}))
        }
        if (generation !== taskGeneration) {
          return
        }
        editorState.set(def.code, {generation, source: 'file'})
      } else {
        // sheetName 是写进 xlsx 的工作表名（数据面，不随 UI 语言变）
        const json = await buildTemplateWorkbookJson(def.fields, {defCode: def.code, sheetName: '数据', sample: false})
        if (generation !== taskGeneration) {
          return
        }
        await grid.loadFromJson(json, def.fields)
        if (generation !== taskGeneration) {
          return
        }
        editorState.set(def.code, {generation, source: 'template'})
      }
      // 表格里现在是服务端文件（或模板）的字节：脏标记随载入清零
      dirtyDefs.delete(def.code)
    } catch (error) {
      if (generation === taskGeneration) {
        ElMessage.error(userFacingErrorText(error, t('views.import.msg.editorLoadFailed', {code: def.code})))
      }
    }
  }
}

/**
 * 人工标签切换：等待可能已在途的载入后，按**点击的 code**复核；仍不就绪则只补载该标签。
 *
 * <p>不能直接 `loadEditors()`：已有在途批次时非 force 调用等待后直接返回，不会重新计算
 * targets，刚点的新标签可能不在旧批次集合里而一直空白。
 */
async function ensureEditorLoaded(code: string): Promise<void> {
  if (isEditorReady(code)) {
    return
  }
  await loadEditors()
  if (isEditorReady(code)) {
    return
  }
  await loadEditors(false, [code])
}

function onEditorTabChange(name: string | number): void {
  void ensureEditorLoaded(String(name))
}

function onGridChanged(defCode: string | undefined): void {
  // 编辑区与「服务端文件」是两回事 —— 记下脏区，重载/换任务/离页前才知道要结算
  if (defCode) {
    dirtyDefs.add(defCode)
  }
  // 契约联动：导入编辑区的内容改动同步进 AI 上下文（表格类改动只递增版本，避免刷爆动作记录）。
  workspace.touch('导入编辑区内容已修改（尚未写回服务端文件）', 'UI')
}

/**
 * 把编辑区内容写回服务端文件（作业读的是文件，不是浏览器内存）。
 *
 * 本地动态校验有问题的配置项**跳过**写回并提示，避免把明显不合法的数据送进检查。
 *
 * 返回**实际写入的配置项**：用户点「下一步」离开第 1 步时会把整表写回服务端文件，
 * 调用方必须按这份结果如实说明，不能一边写盘一边说"未保存、仅在浏览器内存"。
 */
interface FlushOutcome {
  ok: boolean
  savedDefs: string[]
  /** 失败原因（本地人话 / 服务端安全兜底），供回执带出 */
  reason?: string
}

async function flushEditors(): Promise<FlushOutcome> {
  if (taskId.value === null || isEmpty(selectedDefs.value)) {
    ElMessage.warning(t('views.import.msg.pickDefs'))
    return {ok: false, savedDefs: [], reason: t('views.import.msg.pickDefs')}
  }
  const generation = taskGeneration
  const forTask = taskId.value
  const written: string[] = []
  const skipped: string[] = []
  busy.value = 'flush'
  let ok = true
  let failureReason: string | undefined
  try {
    // 写回闸①：文件清单没落定时不得写回 —— 此时编辑区可能什么都没有，或（更糟）是
    // "清单未知期间"留下的模板；PUT 上去就是拿空工作簿覆盖服务端真文件。先补读一次。
    if (!filesOk.value) {
      const listed = await canEnsureFileList()
      if (generation !== taskGeneration || forTask !== taskId.value) {
        return {ok: false, savedDefs: [], reason: '任务已切换，本次写回中止（未把上一个任务的内容写到新任务上）'}
      }
      if (!listed) {
        const reason = `任务 #${forTask} 的服务端文件清单读取失败（GET /files），本次未写回任何文件`
            + '（否则会用空模板覆盖服务端已有文件）'
        ElMessage.error(t('views.import.msg.fileListUnreadable', {taskId: forTask}))
        return {ok: false, savedDefs: [], reason}
      }
      // 清单刚补到：编辑区必须按文件重来（若按"无文件"构造过模板，那内容不是服务端文件）
      await loadEditors(true)
      if (generation !== taskGeneration || forTask !== taskId.value) {
        return {ok: false, savedDefs: [], reason: '任务已切换，本次写回中止（未把上一个任务的内容写到新任务上）'}
      }
    }
    await persistSelection(forTask)
    for (const def of editorDefs.value) {
      // 写回闸②：换任务期间（A→B）一律停手 —— 字节属于 A，任务号已经是 B
      if (generation !== taskGeneration || forTask !== taskId.value) {
        ok = false
        failureReason = '任务已切换，本次写回中止（未把上一个任务的内容写到新任务上）'
        break
      }
      const grid = gridRefs[def.code]
      if (!grid) {
        continue
      }
      // 字段闸（fail-closed）：0 字段的表写回去就是空文件（覆盖用户上传的真实文件）；
      // 这里挡住，并如实说明（不能落进下面"编辑区未载入"的统一话术）。
      const fieldsProblem = fieldsUnavailableReason(def.code)
      if (fieldsProblem !== null) {
        ok = false
        const fieldsReason = `${def.code}：${fieldsProblem}（本次未写回，避免空文件覆盖服务端文件）`
        ElMessage.warning(t('views.import.msg.editorFieldsUnavailable', {code: def.code}))
        failureReason = failureReason ? `${failureReason}；${fieldsReason}` : fieldsReason
        continue
      }
      // 写回闸③：内容来源必须与"服务端文件清单"一致才可写：
      // - `file`：表格里就是服务端文件字节，写回不会改内容；
      // - `template`：只有清单确认过"没有该文件"时才是合法的新建导入，否则一律不写。
      const state = editorState.get(def.code)
      const current = state !== undefined && state.generation === generation ? state : null
      const writable = current !== null
          && (current.source === 'file' || uploadedFiles[def.code] === undefined)
      if (!writable) {
        skipped.push(def.code)
        continue
      }
      const issues = grid.validateLocal()
      if (!isEmpty(issues)) {
        const first = head(issues)
        ElMessage.warning(t('views.import.msg.localIssues', {
          code: def.code,
          count: size(issues),
          row: first?.rowIndex ?? '',
          reason: first ? excelIssueText(first, t) : ''
        }))
        ok = false
        failureReason = `${def.code} 存在 ${size(issues)} 处本地校验问题（如第 ${first?.rowIndex ?? ''} 行：${first?.reason ?? ''}）`
        continue
      }
      const blob = await grid.toXlsxBlob()
      // 序列化期间可能已经换了任务：再确认一次才真正发 PUT
      if (generation !== taskGeneration || forTask !== taskId.value) {
        ok = false
        failureReason = '任务已切换，本次写回中止（未把上一个任务的内容写到新任务上）'
        break
      }
      await tasksApi.saveFile(forTask, def.code, await blob.arrayBuffer())
      savedDefs.add(def.code)
      // 写回成功 = 该配置项与服务端文件重新一致（脏标记清零；否则换任务/离页还会再提醒一次）
      dirtyDefs.delete(def.code)
      written.push(def.code)
    }
    if (!isEmpty(skipped)) {
      ok = false
      const skippedReason = `${join(skipped, '、')} 的编辑区未载入（文件读取失败或载入未完成），本次未写回`
          + ' —— 请先重试打开对应编辑区，再推进'
      ElMessage.warning(t('views.import.msg.editorsNotLoaded', {codes: join(skipped, '、')}))
      failureReason = failureReason ? `${failureReason}；${skippedReason}` : skippedReason
    }
    if (ok) {
      ElMessage.success(t('views.import.msg.draftSaved'))
    }
  } catch (error) {
    const detail = userFacingErrorText(error, t('views.import.msg.draftSaveFailed'))
    ElMessage.error(detail)
    ok = false
    failureReason = detail
  } finally {
    busy.value = null
  }
  return {ok, savedDefs: written, reason: failureReason}
}

/**
 * 把**脏**编辑区写回服务端文件（"重载/换任务前先结算"的唯一实现）。
 *
 * <p>与 {@link flushEditors} 共用同一套写回闸（清单未知不写、内容来源不明不写、本地校验失败不写），
 * 但**只碰脏区**，也不弹「草稿已保存」的成功提示 —— 它是切换/重载前替用户兜底，不是一次显式保存。
 *
 * @param forTask 字节归属的任务号（调用方在改绑前捕获，不能读实时 `taskId`）
 * @returns `ok:false` 时 `reason` 逐项点名没写回的配置项（可直接给用户看；调用方据此决定"确认放弃"）
 */
async function flushDirtyDefs(
    forTask: string,
    codes: readonly string[],
    generation: number
): Promise<{ ok: boolean; reason?: string }> {
  if (isEmpty(codes)) {
    return {ok: true}
  }
  busy.value = 'flush'
  try {
    if (!filesOk.value) {
      const listed = await canEnsureFileList()
      if (generation !== taskGeneration || forTask !== taskId.value) {
        return {ok: false, reason: t('views.import.msg.writeBackAbortedOnSwitch')}
      }
      if (!listed) {
        return {ok: false, reason: t('views.import.msg.fileListUnreadable', {taskId: forTask})}
      }
    }
    const failed: string[] = []
    for (const code of codes) {
      if (generation !== taskGeneration || forTask !== taskId.value) {
        return {ok: false, reason: t('views.import.msg.writeBackAbortedOnSwitch')}
      }
      const grid = gridRefs[code]
      if (!grid) {
        failed.push(t('views.import.msg.editorUnmounted', {code}))
        continue
      }
      // 字段闸（fail-closed）：0 字段的表写回去就是空文件（覆盖服务端真实文件）
      const fieldsProblem = fieldsUnavailableReason(code)
      if (fieldsProblem !== null) {
        failed.push(t('views.import.msg.editorFieldsUnavailable', {code}))
        continue
      }
      const state = editorState.get(code)
      const current = state !== undefined && state.generation === generation ? state : null
      const writable = current !== null
          && (current.source === 'file' || uploadedFiles[code] === undefined)
      if (!writable) {
        failed.push(t('views.import.msg.editorSourceUnknown', {code}))
        continue
      }
      const issues = grid.validateLocal()
      if (!isEmpty(issues)) {
        const first = head(issues)
        failed.push(t('views.import.msg.localIssuesDetail', {
          code,
          count: size(issues),
          row: first?.rowIndex ?? '',
          reason: first ? excelIssueText(first, t) : ''
        }))
        continue
      }
      try {
        const blob = await grid.toXlsxBlob()
        if (generation !== taskGeneration || forTask !== taskId.value) {
          return {ok: false, reason: t('views.import.msg.writeBackAbortedOnSwitch')}
        }
        await tasksApi.saveFile(forTask, code, await blob.arrayBuffer())
        savedDefs.add(code)
        dirtyDefs.delete(code)
      } catch (error) {
        // 单个配置项写失败不拖累其它配置项：能保住几项是几项
        failed.push(t('views.import.msg.writeBackFailedFor', {
          code,
          reason: userFacingErrorText(error, t('views.import.msg.draftSaveFailed'))
        }))
      }
    }
    // 尽量写回后仍失败的那些：把「丢数据」的决定交回用户（reason 逐项点名，不统一甩锅）
    return isEmpty(failed) ? {ok: true} : {ok: false, reason: join(failed, '；')}
  } catch (error) {
    return {ok: false, reason: userFacingErrorText(error, t('views.import.msg.draftSaveFailed'))}
  } finally {
    // 与 N1 同一条纪律：只有代次没变时才由本层复位（换任务后由 resetTaskScopedState 清）
    if (generation === taskGeneration) {
      busy.value = null
    }
  }
}

/**
 * 脏区结算（**统一实现**）：先写回，写不回才让用户明确确认放弃。
 *
 * <p>为什么先写回：三条路径（换任务 / 取消勾选 / 离开页面）都会让未保存的编辑失去载体
 * （复位清屏、标签页卸载、组件销毁），写回是无损的那条路；只有写回真的失败（清单读不到 /
 * 本地校验不过 / PUT 失败 / 内容来源不明）才把"丢数据"的决定交回用户。
 *
 * @param message 由 `reason` 生成正文（各路径文案不同，但都按 locales 完整模板插值）
 * @returns true = 已写回或用户确认放弃；false = 用户取消（调用方必须维持原状：勾选/导航/任务都不动）
 */
async function canSettleDirtyOrConfirm(
    forTask: string,
    codes: readonly string[],
    title: string,
    confirmText: string,
    message: (reason: string) => string
): Promise<boolean> {
  if (isEmpty(codes)) {
    return true
  }
  const generation = taskGeneration
  const outcome = await flushDirtyDefs(forTask, codes, generation)
  if (outcome.ok) {
    return true
  }
  if (generation !== taskGeneration) {
    return false
  }
  return await canConfirmDiscardEdits(
      title,
      message(outcome.reason ?? t('views.import.msg.unknownReason')),
      confirmText
  )
}

/**
 * 换任务前的脏区结算（走 {@link canSettleDirtyOrConfirm}）。
 *
 * @returns false = 用户选择留在原任务（调用方必须中止改绑，连地址栏一起还原）
 */
async function canSettleDirtyBeforeSwitch(from: string): Promise<boolean> {
  const codes = [...dirtyDefs]
  return await canSettleDirtyOrConfirm(
      from,
      codes,
      t('views.import.dialog.unsavedSwitchTitle'),
      t('views.import.dialog.unsavedSwitchConfirm'),
      (reason) => t('views.import.msg.unsavedSwitchConfirm', {
        codes: join(codes, '、'),
        taskId: from,
        reason
      })
  )
}

/**
 * 取消勾选前的脏区结算（走 {@link canSettleDirtyOrConfirm}）。
 *
 * <p>为什么必须在这里写回：取消勾选会让标签页卸载、表格引擎销毁 —— 那时连 `toXlsxBlob()`
 * 都取不到，编辑就真的没了。所以调用方必须**先把勾选回滚**（保持编辑区挂载）再调本函数。
 *
 * @returns true = 已写回，或用户确认放弃（调用方清脏后照常应用新勾选）；false = 用户取消（保持原勾选）
 */
async function canSettleDirtyBeforeDeselect(codes: readonly string[]): Promise<boolean> {
  const forTask = taskId.value
  if (forTask === null) {
    return true
  }
  return await canSettleDirtyOrConfirm(
      forTask,
      codes,
      t('views.import.dialog.unsavedDeselectTitle'),
      t('views.import.dialog.unsavedDeselectConfirm'),
      (reason) => t('views.import.msg.unsavedDeselectConfirm', {
        codes: join(codes, '、'),
        reason
      })
  )
}

// ── 步骤导航 ──────────────────────────────────────────────────────────────────

/**
 * 按步骤下标补齐该步的懒加载数据（写侧切步 `goStep` 与只读查看 `viewStep` 共用同一个钩子）。
 *
 * <b>顺序纪律</b>：调用方必须**先**改 `stepIndex.value` 再调本函数 —— `loadEditors` 在
 * `stepIndex.value !== 0` 时提前 return，顺序反了第 1 步的编辑区就是空白（数据空洞）。
 */
async function ensureStepLoaded(index: number): Promise<void> {
  await nextTick()
  if (index === 0) {
    await loadEditors()
  }
  if (index === 3) {
    await loadStaging()
  }
}

/**
 * 步骤导航（返回"是否真的推进了"）。
 *
 * <p>
 * <b>本方法必须把结局回给调用方</b>。第 1 步的 flushEditors 失败时会**提前返回**
 * （不推进步骤）；若 AI 侧 handler 无条件回"已推进到…"，模型收到成功语义、
 * 用户看到的却是没动的界面（"报已推进但步骤未推进"）。
 */
/** goStep 推进结局（与导出侧 StepAdvanceOutcome 同形）。 */
interface StepAdvanceOutcome {
  /** 是否真的推进了步骤 */
  ok: boolean
  /** 未推进的原因（越界 / 第 1 步 flushEditors 失败） */
  reason?: string
  /** syncStepToBackend 失败 ⇒ 不阻断，调用方须把该中文警告带进模型回灌 */
  syncWarning?: string
  /** 离开第 1 步时**实际写回服务端文件**的配置项（回执必须按事实说明） */
  savedDefs?: string[]
}

/**
 * 推进到目标步骤（界面「上一步 / 下一步」唯一入口）。
 *
 * @param guard 存活判据（AI 通道的预算到点 / 停止）：写回服务端文件是 await，之后若已作废
 *   ⇒ 不切步骤、不写工作区（"超时/已停止"不得被迟到的步骤推进推翻）。
 */
async function goStep(next: number, guard?: () => boolean): Promise<StepAdvanceOutcome> {
  if (next < 0 || next >= size(STEP_KEYS)) {
    return {ok: false, reason: `目标步骤 ${next} 不在导入向导范围内`}
  }
  const generation = taskGeneration
  let writtenDefs: string[] = []
  if (next > stepIndex.value && stepIndex.value === 0) {
    const flushed = await flushEditors()
    // 换任务途中写回已中止：不得把这次推进算到新任务的页面上（步骤/工作区都是任务级状态）
    if (generation !== taskGeneration) {
      return {ok: false, reason: '任务已切换，本次未推进步骤'}
    }
    if (!flushed.ok) {
      ElMessage.warning(t('views.import.msg.unsavedEdits'))
      return {
        ok: false,
        reason: `存在未写回的编辑内容（${flushed.reason ?? '保存草稿失败'}），已中止推进`,
        savedDefs: flushed.savedDefs
      }
    }
    writtenDefs = flushed.savedDefs
  }
  if (defaultTo(guard?.(), false)) {
    return {
      ok: false,
      reason: '前端工具预算已到点或本轮已停止：步骤未推进（工作区与页面步骤均未改动）',
      savedDefs: writtenDefs
    }
  }
  stepIndex.value = next
  workspace.setStep(STEP_KEYS[next] ?? null)
  // 服务端步骤同步失败**不阻断**推进，但警告必须可见（单点 warning 在本函数弹）
  // 且**带进 AI 回灌** —— 只弹 ElMessage 会让回灌文本仍是干净成功文案，
  // 与导出侧不对称。
  const synced = await syncStepToBackend(generation, taskId.value)
  let syncWarning: string | undefined
  if (!synced.ok) {
    syncWarning = '步骤已推进但服务端步骤同步失败，下次切步会重试'
    ElMessage.warning(t('views.import.msg.stepSyncWarning'))
  }
  if (generation === taskGeneration) {
    await ensureStepLoaded(next)
  }
  return {ok: true, syncWarning, savedDefs: writtenDefs}
}

/**
 * 只读态点节点查看：只切本地步骤 + 补齐该步数据，**零服务端写入**。
 *
 * 与 `goStep` 的分工（终案"点节点 = 查看，不是编辑"）：
 * 不调 `flushEditors`（不写文件）、不调 `workspace.setStep`（不把浏览动作写进 AI 渐进披露集）、
 * 不调 `syncStepToBackend`（不发 `PUT /step`）—— 刷新后浏览位置仍以后端 `currentStep` 为准。
 */
async function viewStep(index: number): Promise<void> {
  if (index < 0 || index >= size(STEP_KEYS)) {
    return
  }
  stepIndex.value = index
  await ensureStepLoaded(index)
}

/**
 * 把当前步骤写回任务（`PUT /tasks/{id}/step`）。
 *
 * 后端 `currentStep` 是刷新恢复与 AI 上下文（`task:IMPORT/<step>` 的渐进披露子集）
 * 的唯一权威：只在前端切步不进后端，刷新会退回首步，模型也会读到旧步骤。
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
    logCaughtError(error, 'import-wizard:request')
    // 单点提示 —— 本函数**不自弹**，由调用方
    // goStep 只弹一条 warning（与导出侧同改；全仓仅两个调用方，不留静默路径）。
    // 结构化失败结局照常返回，由 goStep 带进回灌。
    const reason = userFacingErrorText(error, t('api.error.safeUnknown'))
    return {ok: false, reason}
  }
}

/** 上一步（goStep 现在返回"是否真的推进"，模板里包一层避免悬空 Promise）。 */
function goPrev(): void {
  void goStep(stepIndex.value - 1)
}

async function nextStep(): Promise<void> {
  if (stepIndex.value === 0 && isEmpty(selectedDefs.value)) {
    ElMessage.warning(t('views.import.msg.pickAtLeastOne'))
    return
  }
  await goStep(stepIndex.value + 1)
}

// ── 作业：预检查 / 导入 / 发布 ────────────────────────────────────────────────

/**
 * `startJob` 的结局。
 *
 * 判据只有一个：**作业有没有真的被建出来**。只要建出来了，回执就必须以"已发生的事实"叙述
 * （`job` 非空 ⇒ 调用方回成功/信息形，绝不回"未启动"），因为"未启动"会诱发模型重发；
 * `detached`/`attachError` 只说明**本页有没有跟踪它**。
 */
interface JobStartOutcome {
  job: Job | null
  /** 发起时的任务/代次已变：作业确实建在**原任务**上，但不得挂到当前任务的面板/跟踪面 */
  detached: boolean
  /** 发起时绑定的任务号（回执里点明作业归属，换任务后仍能说清） */
  taskId: string | null
  /** 作业已建但本页挂接（问题清单/watcher）失败：仍然不是"未启动" */
  attachError?: string
  /** 固定安全中文模型回执 */
  error?: string
  /** 用户界面错误文案 */
  displayError?: string
  /** 本函数是否已经完成错误提示 */
  errorNotified?: boolean
  /** 作业创建后按权威任务详情校正步骤的结局（未确认必须真实可见/进回执，不得回判作业失败） */
  stepSync?: TaskSnapshotOutcome
}

/**
 * 创建并挂接作业。
 *
 * **代次纪律（N2）**：任务号与代次在**入口捕获**。`createJob` 在途时换任务的话，返回的作业属于
 * 原任务 —— 此时不写 `checkJob/importJob/publishJob`、不拉 issues、不登记 watcher（reset 已经先跑过，
 * 那时登记的 watcher 不会被回收，会一直替旧作业打后端）。回执由调用方按 `detached` 如实说明。
 *
 * **真实性纪律**：`createJob` 一旦成功，后续任何失败（含 `attachJob`/`beginWatchJob` 抛错、或
 * 挂接期间换任务）都**不得**退化成 `job: null` / `detached: false` —— 那会让回执说"未启动"
 * 而作业其实已经在后端跑（同一类"说没发生、其实发生了"的失真）。
 */
async function startJob(kind: 'check' | 'import' | 'publish'): Promise<JobStartOutcome> {
  const modelKind = kind === 'check' ? '预检查' : kind === 'import' ? '导入' : '发布'
  if (!jobsKnown.value) {
    // 权威作业状态尚不确定（读取中/读取失败）：不清空旧面板、不按“没有作业”放行新建。
    if (jobsListState.value === 'loading') {
      return {
        job: null,
        detached: false,
        taskId: taskId.value,
        error: `${modelKind}作业清单尚未读取完成，本次未启动新作业`,
        displayError: t('views.import.msg.jobsLoadingBlocked')
      }
    }
    return {
      job: null,
      detached: false,
      taskId: taskId.value,
      error: `${modelKind}作业状态未知，本次未启动新作业`,
      displayError: t('views.import.msg.jobsUnknownBlocked', {reason: jobsLoadError.value ?? ''})
    }
  }
  if (jobStartOwners.has(kind)) {
    return {
      job: null,
      detached: false,
      taskId: taskId.value,
      error: `${modelKind}作业正在启动，请勿重复发起`,
      displayError: t('views.import.msg.jobStartInFlight', {kind: t(`views.import.kinds.${kind}`)})
    }
  }
  const owner = {}
  jobStartOwners.set(kind, owner)
  busy.value = kind
  try {
    if (taskId.value === null) {
      ElMessage.warning(t('views.import.msg.noTaskBound'))
      return {job: null, detached: false, taskId: null}
    }
    const generation = taskGeneration
    const forTask = taskId.value
    const jobType = kind === 'check' ? 'PRECHECK' : kind === 'import' ? 'IMPORT' : 'PUBLISH'
    let created: Job | null = null
    let attachError: string | undefined
    let displayError: string | undefined
    try {
      const job = await jobsApi.createJob(forTask, jobType)
      created = job
      if (generation !== taskGeneration) {
        return {job, detached: true, taskId: forTask}
      }
      ElMessage.success(t('views.import.msg.jobStarted', {kind: t(`views.import.kinds.${kind}`), id: job.id ?? ''}))
      try {
        await attachJob(kind, job, generation)
        if (job.id !== undefined) {
          beginWatchJob(kind, job.id, generation)
        }
      } catch (error) {
        // 作业已建、只是本页没挂上：带着错误回去，让回执说"已启动但本页未跟踪"
        attachError = `${modelKind}作业已创建，但本页未能跟踪，请勿重复发起`
        displayError = userFacingErrorText(error, t('api.error.safeUnknown'))
      }
      // 作业已创建（服务端事实）：页面步骤按权威任务详情校正；未确认时如实提示，不回判作业失败。
      const stepSync = generation === taskGeneration
          ? await refreshTaskSnapshot(generation, forTask)
          : 'unconfirmed'
      if (generation === taskGeneration && stepSync === 'unconfirmed') {
        ElMessage.warning(t('views.import.msg.jobStepUnconfirmed'))
      }
      // 挂接期间也可能换了任务：返回值必须与真实归属一致（否则回执会说"在本页已启动"）
      return {job, detached: generation !== taskGeneration, taskId: forTask, attachError, displayError, stepSync}
    } catch (error) {
      if (created === null) {
        const displayError = userFacingErrorText(error, t('views.import.msg.jobStartFailed'))
        const errorNotified = generation === taskGeneration
        if (errorNotified) {
          ElMessage.error(displayError)
        }
        return {
          job: null,
          detached: generation !== taskGeneration,
          taskId: forTask,
          error: `${modelKind}作业未能启动，请重试`,
          displayError,
          errorNotified
        }
      }
      return {
        job: created,
        detached: generation !== taskGeneration,
        taskId: forTask,
        attachError: `${modelKind}作业已创建，但本页未能跟踪，请勿重复发起`,
        displayError: userFacingErrorText(error, t('api.error.safeUnknown'))
      }
    }
  } finally {
    if (jobStartOwners.get(kind) === owner) {
      jobStartOwners.delete(kind)
      if (busy.value === kind) {
        busy.value = null
      }
    }
  }
}

async function startCheck(): Promise<void> {
  const outcome = await startJob('check')
  if (!outcome.job && outcome.displayError && !outcome.errorNotified && outcome.taskId === taskId.value) {
    ElMessage.warning(outcome.displayError)
  }
}

async function startImport(): Promise<void> {
  const outcome = await startJob('import')
  if (!outcome.job && outcome.displayError && !outcome.errorNotified && outcome.taskId === taskId.value) {
    ElMessage.warning(outcome.displayError)
  }
}

/** 发布启动结局（按钮 / handler / 旧 run_job 三入口共用同一套确认语义）。 */
type PublishStartOutcome =
    | { kind: 'started'; job: Job; warning?: string }
    | { kind: 'cancelled' }
    /** 确认窗口期间任务被切换：A 的确认不得落到 B（**没有**建任何作业） */
    | { kind: 'switched'; from: string; to: string | null }
    | { kind: 'failed'; reason: string; displayReason: string; notified?: boolean }
    | { kind: 'readonly' }

function syncResolvedPublishMode(mode: ImportMode): void {
  if (importMode.value !== mode) {
    importMode.value = mode
  }
  if (workspace.importMode !== mode) {
    workspace.importMode = mode
  }
}

function publishStartWarning(
    started: Awaited<ReturnType<typeof startJob>> & { job: Job },
    id: string
): string | undefined {
  if (!started.detached && started.attachError === undefined) {
    return undefined
  }
  return `发布作业 #${started.job.id} 已建在任务 #${started.taskId ?? id}`
      + (started.detached ? '（页面已切换到别的任务，本页未跟踪）' : '（本页未能跟踪该作业）')
      + '；作业仍在后端继续，请勿重复发起'
}

async function startPublish(): Promise<PublishStartOutcome> {
  // 只读态不得 createJob
  if (isReadOnly.value) {
    return {kind: 'readonly'}
  }
  // Minor 1：getTask + 确认框都在 startJob 之前，必须在这之前挡住第二次点击
  // （否则快速双击会弹两个对话框，后端只受理一个，另一次变成多余 409/报错）。
  if (publishPending.value) {
    return {
      kind: 'failed',
      reason: '发布请求正在处理中，请勿重复点击',
      displayReason: t('views.import.msg.publishPending')
    }
  }
  // **确认窗口的代次纪律（N2/③）**：模式读取（网络）与用户确认（人）是两个长 await。
  // 用户确认的是**发起时那个任务**；期间换了任务就必须中止 —— 否则会拿 A 的确认在 B 上建发布作业
  // （REPLACE 会删范围内旧行），而用户从未对 B 确认过。
  const generation = taskGeneration
  const forTask = taskId.value
  publishPending.value = true
  busy.value = 'publish'
  try {
    const id = forTask
    if (id === null) {
      const displayReason = t('views.import.msg.noTaskBound')
      ElMessage.warning(displayReason)
      return {
        kind: 'failed',
        reason: '尚未绑定任务，本次未启动发布作业',
        displayReason,
        notified: true
      }
    }
    // C-1：模式判定只认任务服务端权威值。读取失败 / settings 不可解析 ⇒ fail-closed（不建作业）。
    const resolution = await resolvePublishMode(id)
    if (generation !== taskGeneration) {
      return {kind: 'switched', from: id, to: taskId.value}
    }
    if (!resolution.ok) {
      const reason = `${resolution.reason}，本次未启动发布作业`
      ElMessage.error(resolution.displayReason)
      return {
        kind: 'failed',
        reason,
        displayReason: resolution.displayReason,
        notified: true
      }
    }
    syncResolvedPublishMode(resolution.mode)
    // REPLACE 会删除范围内旧行 ⇒ 复用复选框确认；MERGE 增量更新，免确认。
    const confirmed = await confirmPublishByMode(resolution.mode)
    if (generation !== taskGeneration || forTask !== taskId.value) {
      return {kind: 'switched', from: id, to: taskId.value}
    }
    if (!confirmed) {
      return {kind: 'cancelled'}
    }
    publishConflict.value = null
    const started = await startJob('publish')
    if (!started.job) {
      return {
        kind: 'failed',
        reason: started.error ?? '发布作业未能启动，请重试',
        displayReason: started.displayError ?? t('views.import.msg.jobStartFailed'),
        notified: defaultTo(started.errorNotified, false)
      }
    }
    const note = publishStartWarning({...started, job: started.job}, id)
    return {kind: 'started', job: started.job, warning: note}
  } finally {
    publishPending.value = false
    // startJob 自己会清 busy；只有我们这层仍持有 'publish'（取消/读取失败）时才复位。
    if (busy.value === 'publish') {
      busy.value = null
    }
  }
}

async function onStartPublishClick(): Promise<void> {
  const outcome = await startPublish()
  if (outcome.kind === 'failed' && !defaultTo(outcome.notified, false)) {
    ElMessage.warning(outcome.displayReason)
  }
}

function beginWatchJob(
    kind: 'check' | 'import' | 'publish',
    rawJobId: number | string,
    generation: number = taskGeneration
): void {
  const jobId = toTaskIdText(rawJobId)
  if (taskId.value === null || jobId === null || generation !== taskGeneration) {
    return
  }
  const forTask = taskId.value
  // 同 kind 重跑：先回收旧 watcher（不同 kind 互不回收，三者可并存）——原 registry.recycle 语义
  const previous = jobWatchDisposes.get(kind)
  if (previous) {
    jobWatchDisposes.delete(kind)
    previous()
  }
  const dispose = watchJob({
    taskId: forTask,
    jobId,
    // F10：跟踪器自制 dispose（终态）不经登记入口 —— 结束时同步摘柄；对已摘 kind 是幂等空操作，
    // 外部回收路径不会双 dispose。
    onDisposed: () => {
      if (jobWatchDisposes.get(kind) === dispose) {
        jobWatchDisposes.delete(kind)
      }
    },
    onSnapshot: (job) => {
      if (generation !== taskGeneration) {
        return
      }
      setJob(kind, job)
    },
    onFinal: async (job) => {
      if (generation !== taskGeneration) {
        return
      }
      setJob(kind, job)
      await refreshIssues(kind, jobId, generation)
      // 取问题清单也是 await：之后一律按**入口捕获**的 (generation, forTask) 继续，
      // 不得用实时 taskId 去刷新另一个任务的快照（N2）
      if (generation !== taskGeneration) {
        return
      }
      if (kind === 'publish') {
        // Q4：发布恒 201，冲突只能从终态 + issues 读出
        if (job.status === 'FAILED') {
          await buildPublishConflict(job)
          ElMessage.error(t('views.import.msg.publishConflict'))
        } else if (job.status === 'COMPLETED') {
          ElMessage.success(t('views.import.msg.publishDone'))
        } else {
          ElMessage.info(t('views.import.msg.publishCancelled'))
        }
        // 任务状态由后端 JobTerminalWriter 联动作业终态，这里一律刷新快照（失败也要显示 FAILED）
        await refreshTaskSnapshot(generation, forTask)
        return
      }
      if (job.status === 'COMPLETED') {
        ElMessage.success(t('views.import.msg.jobDone', {kind: t(`views.import.kinds.${kind}`)}))
      } else if (job.status === 'FAILED') {
        ElMessage.error(t('views.import.msg.jobFailed', {kind: t(`views.import.kinds.${kind}`)}))
      }
      if (kind === 'import' && job.status === 'COMPLETED') {
        await loadStaging()
      }
      await refreshTaskSnapshot(generation, forTask)
    }
  })
  jobWatchDisposes.set(kind, dispose)
}

/**
 * 刷新任务快照（状态/步骤），失败时不让页面停在旧状态上。
 *
 * **代次纪律（N2）**：用入口捕获的 `(generation, forTask)`。旧作业的 `onFinal` 在换任务后回来时，
 * 实时读 `taskId.value` 会把 A 的状态写到 B 的任务位（`workspace.setTaskId(B, A 的状态)`），
 * 进而让 B 的 `isReadOnly` 判错（按钮消失/出现）。
 */
/**
 * 权威任务快照的校正结局。
 *
 * `unconfirmed` = 详情没读回 / currentStep 无法判定 / 任务已切换：调用方必须把它带进
 * 可见提示或 AI 回执，不能把“没确认”说成“已同步”，也不能据此回判作业失败。
 */
type TaskSnapshotOutcome = 'synced' | 'unchanged' | 'unconfirmed'

async function refreshTaskSnapshot(
    generation: number = taskGeneration,
    forTask: string | null = taskId.value
): Promise<TaskSnapshotOutcome> {
  if (forTask === null) {
    return 'unconfirmed'
  }
  try {
    const snapshot = await tasksApi.getTask(forTask)
    if (generation !== taskGeneration) {
      return 'unconfirmed'
    }
    task.value = snapshot
    workspace.setTaskId(forTask, 'IMPORT')
    // 状态单独写回（`buildContext` 顶层上报 ⇒ 后端获得最新任务状态）。
    // 与导出页同一口径：终态后刷新到的 COMPLETED/CANCELLED/FAILED 必须进工作区，
    // 否则下一轮预检与业务展示会使用过期事实。
    workspace.setTaskStatus(snapshot.status)
    // 作业创建/完成后，页面步骤以权威任务详情的 currentStep 为准（后端在作业推进时写入）。
    const stepFromServer = STEP_KEYS.indexOf(snapshot.currentStep as (typeof STEP_KEYS)[number])
    if (stepFromServer < 0) {
      return 'unconfirmed'
    }
    if (stepFromServer === stepIndex.value) {
      return 'unchanged'
    }
    stepIndex.value = stepFromServer
    workspace.setStep(STEP_KEYS[stepFromServer] ?? null)
    return 'synced'
  } catch (error) {
    logCaughtError(error, 'import-wizard:request')
    // 任务快照刷新失败不阻断作业结果的展示，但结局必须如实标成“未确认”。
    return 'unconfirmed'
  }
}

function setJob(kind: 'check' | 'import' | 'publish', job: Job): void {
  if (kind === 'check') {
    checkJob.value = job
  } else if (kind === 'import') {
    importJob.value = job
  } else {
    publishJob.value = job
  }
}

async function refreshIssues(
    kind: 'check' | 'import' | 'publish',
    jobId: number | string,
    generation: number = taskGeneration
): Promise<void> {
  try {
    const page = await jobsApi.getIssues(jobId, 0, 200)
    // 旧任务的作业问题晚到：不得写进新任务的问题清单
    if (generation !== taskGeneration) {
      return
    }
    const list = page.content ?? []
    if (kind === 'check') {
      checkIssues.value = list
    } else if (kind === 'import') {
      importIssues.value = list
    } else {
      publishIssues.value = list
    }
  } catch (error) {
    logCaughtError(error, 'import-wizard:request')
    // 问题清单拉取失败不阻断主流程
  }
}

/** Q4：作业 FAILED + issues 文案 = 冲突的完整证据链。 */
async function buildPublishConflict(job: Job): Promise<void> {
  const jobId = job.id ?? 0
  const errorIssues = publishIssues.value.filter((issue) => issue.severity === 'ERROR')
  publishConflict.value = {
    jobId,
    jobStatus: 'FAILED',
    issueKeys: errorIssues.map((issue) => `${issue.defCode}#${issue.rowKey ?? issue.rowIndex ?? '-'}`),
    message: head(errorIssues)?.message ?? t('views.import.msg.publishJobFailed')
  }
}

async function cancelJob(job: Job | null): Promise<void> {
  // 只读态守卫。任务 CANCELLED 后 IMPORT/PUBLISH
  // 等异类型作业可同时在途（后端在途互斥按作业类型），只读壳内「取消作业」仍可发出 DELETE —— 拦在此。
  if (isReadOnly.value) {
    ElMessage.info(t('views.import.msg.taskEndedNoCancel'))
    return
  }
  if (!job?.id) {
    return
  }
  const confirmed = await confirmIrreversible({
    title: t('views.import.dialog.cancelTitle'),
    message: t('views.import.dialog.cancelMessage'),
    ack: t('views.import.dialog.cancelAck'),
    confirmText: t('views.import.dialog.cancelConfirm'),
    cancelText: t('views.import.dialog.cancelKeep')
  })
  if (!confirmed) {
    return
  }
  try {
    await jobsApi.cancelJob(job.id)
    ElMessage.info(t('views.import.msg.cancelRequested'))
  } catch (error) {
    ElMessage.warning(userFacingErrorText(error, t('views.import.msg.cancelFailed')))
  }
}

// ── 第 4 步：暂存核查与发布模式 ────────────────────────────────────────────────

async function loadStaging(): Promise<void> {
  const generation = taskGeneration
  const jobId = importJob.value?.id
  if (!jobId) {
    staging.value = []
    return
  }
  stagingLoading.value = true
  try {
    const rows = await jobsApi.getDiff(jobId)
    // 旧任务的暂存行晚到：不得渲染到新任务（I5）
    if (generation !== taskGeneration) {
      return
    }
    const grouped = new Map<string, ConfigStagingRow[]>()
    for (const row of rows) {
      const list = grouped.get(row.defCode) ?? []
      list.push(row)
      grouped.set(row.defCode, list)
    }
    staging.value = [...grouped.entries()].map(([defCode, list]) => ({
      defCode,
      rowCount: size(list),
      rows: list
    }))
    stagingOpen.value = staging.value.map((group) => group.defCode)
  } catch (error) {
    if (generation === taskGeneration) {
      ElMessage.error(userFacingErrorText(error, t('views.import.msg.stagingLoadFailed')))
    }
  } finally {
    if (generation === taskGeneration) {
      stagingLoading.value = false
    }
  }
}

async function onImportModeChange(): Promise<void> {
  if (taskId.value === null) {
    return
  }
  const requested = importMode.value
  // B：PUT 之后的工作区/本地写回必须核对任务代次 —— 请求在途时换了任务，这条模式属于旧任务，
  // 写到新任务上就是"说 A 实际给 B"（服务端已落库的是旧任务，本地却显示成新任务的模式）。
  const generation = taskGeneration
  const forTask = taskId.value
  // C-1：PUT 失败时服务端保持原值；本地 v-model 必须回滚，不能停在“未生效的模式”上。
  const previous = readImportMode(task.value ?? {settingsJson: null}) ?? 'MERGE'
  try {
    const updated = await tasksApi.setImportMode(forTask, requested)
    if (generation !== taskGeneration || taskId.value !== forTask) {
      return
    }
    if (task.value && isObjectLike(updated)) {
      task.value = {...task.value, ...updated}
    }
    workspace.setImportMode(requested)
    ElMessage.success(t('views.import.msg.importModeSet', {
      mode: requested === 'REPLACE' ? t('views.import.replaceMode') : t('views.import.mergeMode')
    }))
  } catch (error) {
    if (generation !== taskGeneration || taskId.value !== forTask) {
      return // 旧任务失败：不回滚当前任务的选择，也不弹错
    }
    importMode.value = previous
    ElMessage.error(userFacingErrorText(error, t('views.import.msg.importModeFailed')))
  }
}

// ── 页面生命周期 ─────────────────────────────────────────────────────────────

onMounted(async () => {
  // 先声明纯页面身份：任务未读取成功前不得把 URL/上一页的任务当成当前任务。
  // 任务读取成功由 applyImportTaskState 再声明完整导入上下文（taskType+step+taskId）。
  workspace.enterPage({pageId: 'import', page: 'import', taskType: null, step: null, taskId: null})
  await Promise.all([canLoadDefinitions(), loadTask()])
  await loadEditors()
})

onBeforeUnmount(() => {
  // 卸载/结束：释放全部在途订阅（原 registry.disposeAll 语义；dispose 会经 onDisposed 摘柄，
  // 先拷贝再迭代避免遍历中改表）
  for (const dispose of [...jobWatchDisposes.values()]) {
    dispose()
  }
  jobWatchDisposes.clear()
})

// ── 离页保护（导航守卫） ──────────────────────────────────────────────────────

/**
 * 离开本页前结算脏区（`onBeforeRouteLeave`：vue-router 既有机制，无新依赖）。
 *
 * <p>为什么不能只靠 `onBeforeUnmount`：卸载钩子跑在**导航已经成立之后** —— 那时只能补一条
 * toast，用户的数据已经没了，也拦不住导航。守卫在导航提交前执行，可以真写回、也可以中止导航：
 * - 写回成功（或用户确认放弃）⇒ 放行；
 * - 用户取消 ⇒ 返回 false 中止导航，页面与编辑区原样保留（脏标记不清）。
 *
 * <p>与换任务 / 取消勾选共用同一套结算（{@link canSettleDirtyOrConfirm} → `flushDirtyDefs`），
 * 只换文案；同路由 query 变化换任务不会触发本守卫（那条路走 `canSettleDirtyBeforeSwitch`），
 * 不会双弹框。
 */
onBeforeRouteLeave(async () => {
  const forTask = taskId.value
  if (forTask === null || isEmpty(dirtyDefs)) {
    return true
  }
  const codes = [...dirtyDefs]
  return await canSettleDirtyOrConfirm(
      forTask,
      codes,
      t('views.import.dialog.unsavedLeaveTitle'),
      t('views.import.dialog.unsavedLeaveConfirm'),
      (reason) => t('views.import.msg.unsavedLeaveConfirm', {
        codes: join(codes, '、'),
        reason
      })
  )
})

/**
 * 回到纯 import 页面身份：结算旧任务脏区 → 递增代次并清空任务作用域 → 清本地绑定 → 声明纯页面上下文。
 *
 * <p>任务读取失败、路由 query 清空都走这里；`taskGeneration` 自增使在途详情/清单的迟到响应失效。
 *
 * @returns false = 用户在脏区结算时选择留在原任务（调用方必须还原地址栏）
 */
async function resetToPureImport(from: string | null): Promise<boolean> {
  const generation = taskGeneration
  if (from !== null && !(await canSettleDirtyBeforeSwitch(from))) {
    return false
  }
  // 结算期间现场已被别的改绑/复位推进：本次不再重复复位
  if (from !== null && (generation !== taskGeneration || taskId.value !== from)) {
    return true
  }
  resetTaskScopedState()
  taskId.value = null
  task.value = null
  workspace.enterPage({pageId: 'import', page: 'import', taskType: null, step: null, taskId: null})
  return true
}

/**
 * 绑定任务（**唯一**的改绑入口）：结算脏区 → 换代次 → 复位页面态 → 声明纯 import → 拉详情/清单/作业。
 *
 * 路由换任务、新建任务两条入口都走这里 —— 之前 `createAndBindTask` 自己赋值 `taskId` 再
 * `router.replace`，而路由 watch 见到 `id === taskId.value` 直接 return ⇒ 既不复位也不换代次，
 * 旧任务的 `uploadedFiles` / `filesOk` / `importMode` 会残留到新任务（新任务里勾同名配置时
 * 会去下载根本不存在的文件，编辑区永远载不进来）。
 *
 * <p>绑定口径：这里**不**提前把目标 id 写进工作区；只有 `loadTask` 成功应用有效 IMPORT 详情后
 * 才由 `applyImportTaskState` 绑定。详情未回来/读取失败期间，工作区保持纯 import 页面身份。
 *
 * @returns false = 用户在有未保存编辑时选择「留在原任务」（调用方不得改地址栏/继续建任务流程）
 */
async function canBindTask(id: string): Promise<boolean> {
  // 复位会清屏并换文件清单 ⇒ 先把 A 的未保存编辑写回 A（写不回才问用户是否放弃）。
  // 必须放在 resetTaskScopedState 之前：那之后 gridRefs 已被清、字节也无从取出。
  const from = taskId.value
  if (from !== null && from !== id && !(await canSettleDirtyBeforeSwitch(from))) {
    return false
  }
  // 交互专项：换任务 ⇒ 旧任务的表格预览一律失效（不允许拿旧计划改新任务的数据）
  // 显式换任务 = 新的重试意图：允许重新尝试定义列表（否则冷却期会把新任务的编辑区也挡掉）
  resetDefinitionsRetryCooldown()
  // 换任务 = 新一代：旧任务的载入态/文件清单/作业跟踪一律作废（否则 A 的字节会写进 B）
  resetTaskScopedState()
  taskId.value = id
  // 详情回来前只声明纯 import 身份：不提前绑定目标任务（防止无效任务/迟到响应污染工作区）
  workspace.enterPage({pageId: 'import', page: 'import', taskType: null, step: null, taskId: null})
  await loadTask()
  return true
}

async function createAndBindTask(): Promise<void> {
  creatingTask.value = true
  try {
    const created = await taskStore.createTask('IMPORT', t('views.tasks.autoName', {
      type: t('views.tasks.importType'),
      // 自动名的时间戳跟随当前 locale（写死 zh-CN 会让 en 界面出中文格式）
      time: new Date().toLocaleString(locale.value)
    }))
    if (!created || created.id === undefined) {
      ElMessage.error(taskStore.actionError ?? t('views.import.msg.taskCreateFailed'))
      return
    }
    // 未保存编辑结算被取消 ⇒ 不切任务、不改地址栏（新任务已建出，可在任务中心打开）
    if (!(await canBindTask(String(created.id)))) {
      ElMessage.info(t('views.import.msg.taskCreated', {id: created.id}))
      return
    }
    await router.replace({name: 'import-wizard', query: {taskId: String(created.id)}})
    ElMessage.success(t('views.import.msg.taskCreated', {id: created.id}))
  } finally {
    creatingTask.value = false
  }
}

// 勾选变化：先收敛进工作区（同步调用放在首行，避免被编辑器加载耗时挤后），再补齐编辑区。
//
// 勾选变化两条纪律：
// ① **不整页强制重载** —— 勾选 B 时把 A 的编辑区也用服务端旧文件重画一遍，就是把 A 未保存的
//    编辑静默丢掉。`loadEditors()` 按 `isEditorReady` 短路，只补新出现的配置项。
// ② **取消勾选含脏项 ⇒ 先写回再卸载** —— 标签页卸载后表格引擎销毁，连 `toXlsxBlob()` 都取不到；
//    所以先同步回滚勾选（DOM 尚未更新 ⇒ 编辑区仍挂载），结算完再决定应用新勾选还是保持原状。
//
// 重入：回滚/复原都会再次触发本 watch（`selectionGuardInFlight` 期间的中间态只同步工作区），
// 不会二次弹框、也不会形成循环。手动勾选（DefSelector v-model）只改 `selectedDefs`，
// 因此走的是同一条保护；`selectionSettle` 供需要等结算落定的调用方使用。
let selectionGuardInFlight = false
/** 在途的勾选结算（需要回灌前等待结算的调用方 await 它）。 */
let selectionSettle: Promise<void> | null = null

/**
 * 勾选变化后的视图收口：激活标签页仍被选中就保留（换回第一页会打断正在编辑的那张表），
 * 否则切到第一个；再补齐未载入的编辑区（`loadEditors()` 只补未载入的，不整页重载）。
 */
async function syncEditorsWithSelection(codes: readonly string[]): Promise<void> {
  if (!codes.includes(activeEditorTab.value)) {
    activeEditorTab.value = head(codes) ?? ''
  }
  await loadEditors()
}

watch(selectedDefs, async (next, previous) => {
  if (selectionGuardInFlight) {
    // 守卫自造的中间态（回滚到 previous / 结算后应用 next）：只收敛工作区，不再走一遍守卫
    syncSelectedDefsToWorkspace()
    return
  }
  syncSelectedDefsToWorkspace()
  const previousCodes = previous ?? []
  const removedDirty = previousCodes.filter((code) => !next.includes(code) && dirtyDefs.has(code))
  if (isEmpty(removedDirty)) {
    await syncEditorsWithSelection(next)
    return
  }
  if (selectionSettle !== null) {
    // 已有一次结算在途（用户在确认框未答时又改了勾选）：不叠加守卫，等前一次落定
    return
  }
  // 先回滚勾选：同步赋值 ⇒ 渲染任务拿到的是 previous，被取消的标签页不会卸载（表格仍可用，
  // 才序列化得出要写回的字节）
  selectedDefs.value = [...previousCodes]
  selectionGuardInFlight = true
  const settle = (async () => {
    if (!(await canSettleDirtyBeforeDeselect(removedDirty))) {
      // 用户取消：保持 previous、脏标记原样保留（编辑内容一行都没动）
      return
    }
    // 已写回，或用户确认放弃 ⇒ 清脏并应用用户真正想要的勾选
    removedDirty.forEach((code) => dirtyDefs.delete(code))
    selectedDefs.value = [...next]
    // 不依赖「复原赋值触发的下一次 watch」：它可能被守卫吞掉（调度先后不确定），这里直接收口
    await syncEditorsWithSelection(next)
  })()
  selectionSettle = settle
  try {
    await settle
  } finally {
    if (selectionSettle === settle) {
      selectionSettle = null
    }
    selectionGuardInFlight = false
  }
})

/**
 * 路由换任务：同一路由记录下本组件不会重建（onMounted 不再执行），任务绑定必须
 * 由本页自己跟上 —— 否则 URL 已带 `?taskId=N` 而 `workspace.taskId` 仍是 null。
 *
 * 先同步绑定 workspace（与 onMounted 同序），再拉任务详情；query 变为无 taskId 时
 * 回到纯 import 页面身份并清空任务绑定，避免把上一个任务留在上下文里。
 */
watch(
    () => route.query.taskId,
    async (raw) => {
      const id = toTaskIdText(raw)
      if (id === null) {
        const from = taskId.value
        if (from === null) {
          workspace.enterPage({pageId: 'import', page: 'import', taskType: null, step: null, taskId: null})
          return
        }
        const reset = await resetToPureImport(from)
        if (!reset && toTaskIdText(route.query.taskId) === null) {
          // 用户选择留在原任务：地址栏已清空，必须还原 —— 否则刷新/复制链接会丢掉任务
          await router.replace({name: 'import-wizard', query: {taskId: String(from)}})
        }
        return
      }
      if (id === taskId.value) {
        return
      }
      const from = taskId.value
      if (await canBindTask(id)) {
        return
      }
      // 用户选择「留在原任务」：地址栏已指向 B，必须还原 —— 否则刷新/复制链接就会跑到 B
      await router.replace({
        name: 'import-wizard',
        query: from === null ? {} : {taskId: String(from)}
      })
    }
)

/**
 * 契约联动：外部改了工作区步骤时，页面跟随。
 * 只读 `workspace.step`，不反向写回（用户切步走 goStep），因此不会形成回环。
 */
watch(
    () => workspace.step,
    (step) => {
      const index = step ? STEP_KEYS.indexOf(step as (typeof STEP_KEYS)[number]) : -1
      if (index >= 0 && index !== stepIndex.value) {
        stepIndex.value = index
        if (index === 3) {
          void loadStaging()
        }
      }
    }
)
</script>
