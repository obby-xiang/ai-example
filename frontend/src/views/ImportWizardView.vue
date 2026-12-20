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
      :show-next="!isReadOnly && stepIndex < 2"
      :next-disabled="stepIndex === 1 && !canEnterReviewStage"
      :next-loading="busy === 'persist'"
      @prev="goPrev"
      @next="nextStep"
      @step-click="viewStep"
  >
    <DefSelector
        v-model="selectedDefs"
        :defs="defs"
        :loading="defsLoading"
        :disabled="isInputReadOnly"
        :selection-disabled="stepIndex !== 0 || isInputReadOnly"
        :edit-disabled="isInputReadOnly || stepIndex >= 2"
        :show-edit-action="true"
        :show-status="true"
        :status-label="t('views.import.statusLabel')"
        :show-expand="stepIndex === 3"
        @edit="openExcelEditor"
        @expand-change="onDefExpandChange"
    >
      <template #status="{ row }">
        <div class="def-status-cell" :data-def-code="row.code" data-testid="def-status-cell">
          <template v-if="stepIndex === 0">
            <el-tag size="small" :type="uploadStatusOf(row.code).tagType" class="def-status-upload">
              {{ uploadStatusOf(row.code).label }}
            </el-tag>
          </template>
          <template v-else-if="stepIndex === 1">
            <div class="flex flex-wrap items-center gap-1">
              <el-tag size="small" :type="uploadStatusOf(row.code).tagType" class="def-status-upload">
                {{ uploadStatusOf(row.code).label }}
              </el-tag>
              <el-tag size="small" :type="checkStatusOf(row.code).tagType" class="def-status-check">
                {{ checkStatusOf(row.code).label }}
              </el-tag>
            </div>
            <div v-if="checkErrorTextOf(row.code)" class="mt-1 text-xs text-[#f56c6c] def-status-check-error">
              {{ checkErrorTextOf(row.code) }}
            </div>
          </template>
          <template v-else-if="stepIndex === 2">
            <el-tag size="small" :type="reviewStatusOf().tagType" class="def-status-review">
              {{ reviewStatusOf().label }}
            </el-tag>
          </template>
          <template v-else>
            <div class="flex flex-wrap items-center gap-1">
              <el-tag size="small" :type="importResultOf().tagType" class="def-status-import">
                {{ importResultOf().label }}
              </el-tag>
              <el-tag size="small" :type="publishStatusOf().tagType" class="def-status-publish">
                {{ publishStatusOf().label }}
              </el-tag>
              <el-tag size="small" :type="stagingStatusOf(row.code).tagType" class="def-status-staging">
                {{ stagingStatusOf(row.code).label }}
              </el-tag>
            </div>
          </template>
        </div>
      </template>
      <template #expand="{ row }">
        <div class="p-2" data-testid="staging-detail" :data-def-code="row.code">
          <template v-if="stagingDetailOf(row.code)">
            <div v-if="stagingDetailOf(row.code)?.loading" class="text-xs text-[#909399]" data-testid="staging-detail-loading">
              {{ t('views.import.detail.loading') }}
            </div>
            <el-alert
                v-else-if="stagingDetailOf(row.code)?.error"
                type="error"
                :closable="false"
                show-icon
                data-testid="staging-detail-error"
                :title="stagingDetailOf(row.code)?.error ?? ''"/>
            <template v-else>
              <el-table
                  v-if="!isEmpty(stagingDetailOf(row.code)?.rows ?? [])"
                  :data="stagingDetailOf(row.code)?.rows ?? []"
                  size="small"
                  border
                  max-height="300"
              >
                <el-table-column prop="rowKey" :label="t('views.import.rowKey')" width="150"/>
                <el-table-column prop="opType" :label="t('views.import.actions')" width="90">
                  <template #default="{ row: stagingRow }: { row: ConfigStagingRow }">
                    <el-tag size="small" :type="stagingRow.opType === 'DELETE' ? 'danger' : 'success'">
                      {{ stagingRow.opType === 'DELETE' ? t('views.import.opDelete') : t('views.import.opWrite') }}
                    </el-tag>
                  </template>
                </el-table-column>
                <el-table-column
                    v-for="field in fieldsOf(row.code)"
                    :key="field.code"
                    :label="field.label"
                    min-width="120"
                >
                  <template #default="{ row: stagingRow }: { row: ConfigStagingRow }">{{ cellValue(stagingRow, field.code) }}</template>
                </el-table-column>
              </el-table>
              <el-empty v-else :description="t('views.import.detail.empty')" :image-size="50"/>
              <div v-if="(stagingDetailOf(row.code)?.totalPages ?? 0) > 1" class="flex items-center gap-2 mt-2">
                <el-button
                    size="small"
                    data-testid="staging-detail-prev"
                    :disabled="(stagingDetailOf(row.code)?.loading ?? false) || (stagingDetailOf(row.code)?.page ?? 0) <= 0"
                    @click="loadStagingDetail(row.code, (stagingDetailOf(row.code)?.page ?? 0) - 1)"
                >{{ t('views.import.detail.prev') }}
                </el-button>
                <span class="text-xs text-[#909399]">
                  {{ t('views.import.detail.pageInfo', {
                    page: (stagingDetailOf(row.code)?.page ?? 0) + 1,
                    pages: stagingDetailOf(row.code)?.totalPages ?? 0,
                    total: stagingDetailOf(row.code)?.totalElements ?? 0
                  }) }}
                </span>
                <el-button
                    size="small"
                    data-testid="staging-detail-next"
                    :disabled="(stagingDetailOf(row.code)?.loading ?? false)
                      || (stagingDetailOf(row.code)?.page ?? 0) + 1 >= (stagingDetailOf(row.code)?.totalPages ?? 0)"
                    @click="loadStagingDetail(row.code, (stagingDetailOf(row.code)?.page ?? 0) + 1)"
                >{{ t('views.import.detail.next') }}
                </el-button>
              </div>
            </template>
          </template>
        </div>
      </template>
    </DefSelector>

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

    <!-- ============ 第 1 步：准备配置 ============ -->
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

      <el-alert
          v-if="task?.reviewStatus === 'REJECTED'"
          type="warning"
          :closable="false"
          show-icon
          class="mb-3"
          data-testid="review-rejected-alert"
          :title="task.rejectReason ? t('views.import.review.rejectedReason', {reason: task.rejectReason}) : t('views.import.review.rejected')"
      />

      <div
          class="flex items-center gap-3 my-3"
      >
        <el-button v-if="!isReadOnly" size="small" :disabled="isInputReadOnly || isEmpty(selectedDefs)" :loading="busy === 'templates'"
                   @click="downloadTemplates">
          {{ t('views.import.downloadTemplate', {format: size(selectedDefs) > 1 ? 'zip' : 'xlsx'}) }}
        </el-button>
        <el-upload
            v-if="!isReadOnly"
            :auto-upload="false"
            :show-file-list="false"
            :accept="UPLOAD_ACCEPT"
            :disabled="isInputReadOnly || isEmpty(selectedDefs) || busy === 'upload'"
            :on-change="handleUpload"
        >
          <el-button size="small" type="primary" :loading="busy === 'upload'" :disabled="isInputReadOnly || isEmpty(selectedDefs)">
            {{ t('views.import.upload') }}
          </el-button>
        </el-upload>
        <el-button v-if="!isReadOnly" size="small" :disabled="isInputReadOnly || isEmpty(selectedDefs)" :loading="busy === 'flush'"
                   @click="saveSelectionDraft">
          {{ t('views.import.saveDraft') }}
        </el-button>
        <span class="text-xs text-[#909399]">
          {{ t('views.import.matchHint') }}
        </span>
      </div>
    </div>

    <!-- ============ 第 2 步：检查配置 ============ -->
    <div v-show="stepIndex === 1">
      <el-alert
          v-if="checkJob && isJobRunning(checkJob)"
          type="info"
          :closable="false"
          show-icon
          class="mb-3"
          data-testid="precheck-binding-progress"
          :title="t('views.import.msg.precheckRunning')"
      />
      <el-alert
          v-else-if="checkJob && precheckBindingState === 'loading'"
          type="info"
          :closable="false"
          show-icon
          class="mb-3"
          data-testid="precheck-binding-refreshing"
          :title="t('views.import.msg.precheckBindingRefreshing')"
      />
      <el-alert
          v-else-if="checkJob && !isPrecheckBindingFresh"
          type="warning"
          :closable="false"
          show-icon
          class="mb-3"
          data-testid="precheck-binding-stale"
          :data-binding-reason="precheckBindingReason ?? ''"
          :title="t('views.import.msg.precheckBindingStale')"
      />
      <div class="flex items-center gap-3 mb-3">
        <el-button v-if="!isReadOnly" type="primary" :loading="busy === 'check'"
                   :disabled="isInputReadOnly || !isJobsKnown || isJobRunning(checkJob) || isJobRunning(importJob)"
                   @click="startCheck">
          {{ t('views.import.startPrecheck') }}
        </el-button>
        <span class="text-xs text-[#909399]">{{ t('views.import.precheckHint') }}</span>
      </div>
      <JobProgress
          v-if="isJobsKnown || checkJob"
          :job="checkJob"
          :issues="checkIssues"
          :error-message="errorMessageOf(checkJob, checkIssues)"
          :read-only="isInputReadOnly"
          @cancel="cancelJob(checkJob)"
      />
      <el-alert
          v-if="checkPassed"
          type="success"
          :closable="false"
          show-icon
          class="mt-3"
          data-testid="precheck-passed-alert"
          :title="t('views.import.precheckPassed')"
      />
      <el-alert
          v-else-if="checkJob && (checkJob.status === 'FAILED'
            || (checkJob.status === 'COMPLETED' && !checkPassed))"
          type="warning"
          :closable="false"
          show-icon
          class="mt-3"
          data-testid="precheck-failed-alert"
          :title="t('views.import.precheckFailed')"
      />

      <div class="mt-4" data-testid="import-import-panel">
        <div class="flex items-center gap-3 mb-3">
          <el-button v-if="!isReadOnly" type="primary" :loading="busy === 'import'"
                     :disabled="!canStartImport"
                     @click="startImport">
            {{ t('views.import.startImport') }}
          </el-button>
          <span class="text-xs text-[#909399]">{{ t('views.import.importHint') }}</span>
        </div>
        <JobProgress
            v-if="isJobsKnown || importJob"
            :job="importJob"
            :issues="importIssues"
            :error-message="errorMessageOf(importJob, importIssues)"
            :read-only="isInputReadOnly"
            @cancel="cancelJob(importJob)"
        />
        <el-alert
            v-if="importJob && importJob.status === 'COMPLETED' && importJob.errorCount === 0"
            type="success"
            :closable="false"
            show-icon
            class="mt-3"
            :title="t('views.import.importPassed')"
        />
        <el-alert
            v-else-if="importJob && importJob.status === 'FAILED'"
            type="warning"
            :closable="false"
            show-icon
            class="mt-3"
            :title="t('views.import.importFailed')"
        />
      </div>
    </div>

    <!-- ============ 第 3 步：复核确认 ============ -->
    <div v-show="stepIndex === 2" data-testid="import-review-step">
      <template v-if="task?.reviewStatus === 'PENDING_REVIEW' || task?.reviewStatus === 'APPROVED'">
        <el-alert
            :type="task?.reviewStatus === 'APPROVED' ? 'success' : 'info'"
            :closable="false"
            show-icon
            class="mb-3"
            data-testid="review-status-alert"
            :title="task?.reviewStatus === 'APPROVED'
              ? t('views.import.review.approved')
              : t('views.import.review.pendingTitle', {reviewer: reviewerDisplay})"
        />
        <div v-if="task?.reviewStatus === 'PENDING_REVIEW'" data-testid="review-decision-panel">
          <p class="mb-3 text-[13px] text-[#606266]">
            {{ isDesignatedReviewer ? t('views.import.review.canDecide') : t('views.import.review.readOnly') }}
          </p>
          <el-input
              v-if="isDesignatedReviewer"
              v-model="rejectReason"
              type="textarea"
              :rows="2"
              :placeholder="t('views.import.review.rejectPlaceholder')"
              :disabled="reviewBusy !== null"
              class="mb-3"
          />
          <div class="flex items-center gap-3">
            <el-button
                type="danger"
                :loading="reviewBusy === 'reject'"
                :disabled="!canDecideReview"
                data-testid="review-reject-button"
                @click="rejectReviewAction"
            >{{ t('views.import.review.reject') }}</el-button>
            <el-button
                type="primary"
                :loading="reviewBusy === 'approve' || publishPending"
                :disabled="!canDecideReview"
                data-testid="review-approve-button"
                @click="approveAndPublish"
            >{{ t('views.import.review.approvePublish') }}</el-button>
          </div>
        </div>
        <p v-else class="text-[13px] text-[#606266]">{{ t('views.import.review.readOnly') }}</p>
      </template>
    </div>

    <!-- ============ 第 4 步：发布配置 ============ -->
    <div v-show="stepIndex === 3">
      <el-card shadow="never" class="mb-3.5">
        <template #header>
          <div class="flex justify-between items-center">
            <span>{{ t('views.import.stagingTitle') }}</span>
            <div class="flex items-center gap-2">
              <el-radio-group v-model="importMode" size="small" :disabled="isReadOnly || isReviewLocked" @change="onImportModeChange">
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
        <el-alert
            v-if="stagingCardState === 'error'"
            type="error"
            :closable="false"
            show-icon
            data-testid="staging-summary-error"
            :title="t('views.import.stagingLoadFailed')"
        />
        <el-alert
            v-else-if="stagingCardState === 'unknown'"
            type="warning"
            :closable="false"
            show-icon
            data-testid="staging-summary-unknown"
            :title="t('views.import.stagingUnknown')"
        />
        <el-empty
            v-else-if="stagingCardState === 'empty'"
            :description="t('views.import.emptyStaging')"
            :image-size="60"
        />
        <div
            v-else-if="stagingCardState === 'loading'"
            class="text-xs text-[#909399]"
            data-testid="staging-summary-loading"
        >{{ t('views.import.status.stagingLoading') }}</div>
        <div v-else class="text-xs text-[#909399]">{{ t('views.import.stagingHint') }}</div>
      </el-card>

      <div class="flex items-center gap-3 mb-3">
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
          v-if="isJobsKnown || publishJob"
          :job="publishJob"
          :issues="publishIssues"
          :error-message="errorMessageOf(publishJob, publishIssues)"
          :read-only="isReadOnly"
          @cancel="cancelJob(publishJob)"
      />
    </div>

    <el-dialog
        v-model="reviewDialogVisible"
        :title="t('views.import.review.dialogTitle')"
        width="480px"
        :close-on-click-modal="false"
        :teleported="false"
        @closed="onReviewDialogClosed"
    >
      <div data-testid="review-dialog">
        <p class="mb-3 text-[13px] text-[#606266]">{{ t('views.import.review.dialogHint') }}</p>
        <el-form label-position="top" @submit.prevent>
          <el-form-item :label="t('views.import.review.reviewerLabel')" required :error="reviewerError || undefined">
            <el-radio-group
                v-model="selectedReviewerId"
                role="radiogroup"
                :aria-label="t('views.import.review.reviewerLabel')"
                :disabled="reviewersLoading || reviewBusy === 'assign'"
                @change="reviewerError = ''"
            >
              <el-radio
                  v-for="reviewer in availableReviewers"
                  :key="reviewer.id"
                  :value="reviewer.id"
                  class="block my-1"
              >{{ t('views.import.review.reviewerOption', {name: reviewer.name, id: reviewer.id}) }}</el-radio>
            </el-radio-group>
          </el-form-item>
        </el-form>
        <el-alert
            v-if="reviewersLoadError"
            type="error"
            :closable="false"
            show-icon
            :title="reviewersLoadError"
        />
        <el-alert
            v-else-if="!reviewersLoading && availableReviewers.length === 0"
            type="warning"
            :closable="false"
            show-icon
            :title="t('views.import.review.noCandidates')"
        />
      </div>
      <template #footer>
        <el-button :disabled="reviewBusy === 'assign'" @click="closeReviewDialog">{{ t('views.tasks.cancel') }}</el-button>
        <el-button
            type="primary"
            :loading="reviewBusy === 'assign'"
            :disabled="reviewersLoading"
            data-testid="review-dialog-submit"
            @click="submitReview"
        >{{ t('views.import.review.confirmSubmit') }}</el-button>
      </template>
    </el-dialog>
  </TaskWizard>
</template>

<script setup lang="ts">
import {useI18n} from 'vue-i18n'
/**
 * 导入配置向导（四步：准备配置 → 检查配置 → 复核确认 → 发布配置）。
 *
 * 与蓝本的关键差别：
 * 1. **预检写暂存、导入消费暂存**：后端 PRECHECK 经 ExcelReader 读取任务下已落盘的 UPLOAD 文件，
 *    校验后按整任务替换写入暂存（失败/取消保留本轮已处理暂存，不混旧轮次）；IMPORT 只消费本轮
 *    暂存的暂存行并推进状态（不重新解析 Excel、不重写 UPLOAD 或暂存）；PUBLISH 按暂存消费发布；
 *    不是请求体里的行数组；Excel 在线编辑已移至独立编辑页（`/excel-editor`），由编辑页通过
 *    UPLOAD 专用接口读写；
 * 2. 准备保存成功后自动启动预检，预检通过且文件/任务绑定一致时自动启动导入；预检绑定摘要与当前文件版本/存储键/
 *    任务项一致且同轮导入完成后，下一步直接打开原复核弹窗，仅指定复核人可驳回或通过并发布
 *    （approve 接口创建 PUBLISH 作业）；
 * 3. 发布冲突按 **Q4 异步形态**处理：`POST .../jobs` 恒 201，冲突表现为作业 FAILED +
 *    `GET /jobs/{id}/issues` 文案 —— 前端只盯作业终态，绝不按同步错误判错；
 * 4. 作业进度按任务快照直接轮询（GET /jobs/{id}，3s）；不建立任务事件通道；
 * 5. 准备/检查/复核/发布共用同一个 `DefSelector` 实例，步骤只切换操作区与状态列；发布步骤只读取
 *    暂存摘要（`GET /jobs/{id}/diff`），展开配置项行时再按需分页读取暂存行明细。
 */
import {computed, h, nextTick, onBeforeUnmount, onMounted, ref, watch} from 'vue'
import {useRoute, useRouter} from 'vue-router'
import {ElMessage, ElMessageBox, type UploadFile} from 'element-plus'
import {filter, find, head, isArray, isEmpty, isNil, isObjectLike, isPlainObject, join, size, some, take, trim} from 'lodash'
import DefSelector from '@/components/wizard/DefSelector.vue'
import JobProgress from '@/components/JobProgress.vue'
import TaskWizard from '@/components/TaskWizard.vue'
import {definitionsApi} from '@/api/definitions'
import {jobsApi} from '@/api/jobs'
import {reviewApi} from '@/api/review'
import {tasksApi} from '@/api/tasks'
import {useTaskStore} from '@/stores/task'
import {registerPageHandler, unregisterPageHandler, useWorkspaceStore} from '@/stores/workspace'
import {downloadBlob, xlsxFileName} from '@/utils/excel'
import {toTaskIdText} from '@/utils/task-id'
import {onTestIdentityChange, readTestIdentity, withTestIdentity} from '@/utils/test-identity'
import {watchJob} from '@/utils/job-watch'
import {userFacingErrorText} from '@/utils/ui-error'
import {logCaughtError} from '@/utils/log-caught-error'
import {shouldConfirmIrreversible, shouldConfirmPublishByMode} from '@/utils/confirm-irreversible'
import {resolvePublishMode} from '@/utils/publish-mode'
import {evaluatePrecheckBinding, type PrecheckBindingFailure} from '@/utils/import-precheck-binding'
import {UPLOAD_ACCEPT, checkUploadFile} from '@/constants/upload'
import type {PublishConflictAsync} from '@/types/api'
import {parseRowData, type ConfigStagingRow} from '@/types/data'
import type {ConfigDefinition, ConfigField, SelectorDefRow} from '@/types/definition'
import {isJobFinal, type Job, type NormalizedJobDiffSummaryItem, type ValidationIssue} from '@/types/job'
import type {Reviewer} from '@/types/review'
import {readImportMode, TaskSteps, type ImportMode, type Task, type TaskFile} from '@/types/task'
import type {WorkspaceActionSource} from '@/types/tools'

const {t, locale} = useI18n()

interface StagingDetailState {
  rows: ConfigStagingRow[]
  page: number
  size: number
  totalElements: number
  totalPages: number
  loading: boolean
  error: string | null
}

interface StatusView {
  label: string
  tagType: 'success' | 'warning' | 'info' | 'danger'
}

type BusyKind = 'persist' | 'templates' | 'upload' | 'flush' | 'check' | 'import' | null
const STAGING_PAGE_SIZE = 50

const STEP_KEYS = TaskSteps.IMPORT
/** 步骤文案（label 由 locale 派生，渲染期读 ⇒ 切语言即重算） */
const WIZARD_STEPS = computed(() => [
  {key: head(STEP_KEYS)!, label: t('views.import.steps.upload')},
  {key: STEP_KEYS[1], label: t('views.import.steps.check')},
  {key: STEP_KEYS[2], label: t('views.import.steps.review')},
  {key: STEP_KEYS[3], label: t('views.import.steps.publish')}
])

const route = useRoute()
const router = useRouter()
const workspace = useWorkspaceStore()
const taskStore = useTaskStore()

const taskId = ref<string | null>(readTaskId())
const currentIdentity = ref(readTestIdentity())
const task = ref<Task | null>(null)
const defs = ref<ConfigDefinition[]>([])
const defsLoading = ref(false)
const creatingTask = ref(false)
const busy = ref<BusyKind>(null)
const jobStartOwners = new Map<'check' | 'import', object>()

const stepIndex = ref(0)
const selectedDefs = ref<string[]>([])

const checkJob = ref<Job | null>(null)
const importJob = ref<Job | null>(null)
const publishJob = ref<Job | null>(null)
const checkIssues = ref<ValidationIssue[]>([])
const importIssues = ref<ValidationIssue[]>([])
const publishIssues = ref<ValidationIssue[]>([])
const publishConflict = ref<PublishConflictAsync | null>(null)
type IssuesLoadState = 'idle' | 'loading' | 'ready' | 'failed'
const checkIssuesState = ref<IssuesLoadState>('idle')
const checkIssuesJobKey = ref<string | null>(null)
const checkIssuesComplete = ref(false)
/** 问题清单请求序号（只增不减，禁复用）。 */
let issuesRequestSeq = 0
const issueRequestSeqs = new Map<'check' | 'import' | 'publish', number>()
const CHECK_ISSUES_PAGE_SIZE = 200
const CHECK_ISSUES_MAX_PAGES = 5
/**
 * 作业清单状态：只有**当前代次**的 `listJobs` 成功才是 `known`；默认与换任务后都是 `loading`，
 * 读取失败为 `unknown`。三个启动按钮与所有 handler 创建入口只认 `known`（fail-closed）。
 */
type JobsListState = 'loading' | 'known' | 'unknown'

/** 作业清单不 known 时的说明（失败原因；loading 时为 null）。 */
const jobsLoadError = ref<string | null>(null)
const jobsListState = ref<JobsListState>('loading')
const isJobsKnown = computed(() => jobsListState.value === 'known')
const retryingJobs = ref(false)
/** 清单请求序号：迟到的旧响应不得覆盖新一次请求的 known/unknown 结局。 */
let jobsListRequestSeq = 0
/** 同一任务内任务快照请求的单调 fence：复核写成功或任务复位时递增，使更早快照失效。 */
let taskSnapshotSeq = 0
/** 复核候选人请求序号：只允许最新请求写回候选人、错误与 loading。 */
let reviewersRequestSeq = 0

const stagingSummary = ref<NormalizedJobDiffSummaryItem[]>([])
const stagingDetails = ref<Record<string, StagingDetailState>>({})
const stagingSummaryState = ref<'idle' | 'loading' | 'ready' | 'error'>('idle')
const stagingSummaryJobKey = ref<string | null>(null)
const latestStagingDetailRequest = new Map<string, number>()
let stagingSummaryRequestSeq = 0
let stagingDetailRequestSeq = 0
const stagingLoading = ref(false)
const currentFiles = ref<TaskFile[] | null>(null)
const bindingRefreshing = ref(false)
const bindingRefreshFailure = ref<PrecheckBindingFailure | null>(null)
/** 绑定刷新请求序号：迟到的旧响应不得覆盖新一次刷新结果。 */
let bindingRequestSeq = 0
const importMode = ref<ImportMode>('MERGE')
/** 通过并发布的确认/请求期间 pending 闸（防双击弹两个确认框）。 */
const publishPending = ref(false)
const reviewBusy = ref<'assign' | 'reject' | 'approve' | null>(null)
const reviewDialogVisible = ref(false)
const reviewersLoading = ref(false)
const reviewersLoadError = ref<string | null>(null)
const reviewers = ref<Reviewer[]>([])
const selectedReviewerId = ref('')
const reviewerError = ref('')
const rejectReason = ref('')
/** 自动导入触发过的预检作业 id（同一轮只自动启动一次 IMPORT）。 */
let autoImportTriggeredFor: string | null = null
/** 驳回后新轮次创建的作业 id，供前端拒绝复用旧轮次作业。 */
const freshRoundJobIds = new Set<string>()
/** 打开独立编辑页的 pending 闸（同步预留页签并提交选择集期间防重复点击）。 */
let editorOpenPending = false
/** 同页测试身份变更订阅的释放柄。 */
let disposeIdentityChange: (() => void) | null = null
/** 保存草稿/上传操作的 owner：旧任务或旧操作的迟到结局不得清除新操作 busy。 */
let flushOwner: object | null = null
let uploadOwner: object | null = null

/**
 * 任务代次（A→B 改绑 = 新一代）：在途的详情/上传结果一旦发现代次变了就作废。
 * 编辑区已移至独立 Excel 编辑页；本页只保留任务绑定、选择集提交与上传保护。
 */
let taskGeneration = 0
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
/** 每个 kind 当前已登记的 watcher 作业号（绑定刷新重拉作业时避免重复登记同一作业）。 */
const jobWatchIds = new Map<string, string>()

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
const stepStatuses = computed<('' | 'error' | 'wait' | 'success')[]>(() => [
  '',
  checkJob.value?.status === 'FAILED' || importJob.value?.status === 'FAILED'
      ? 'error'
      : checkJob.value?.status === 'CANCELLED' || importJob.value?.status === 'CANCELLED'
          ? 'wait'
          : checkJob.value?.status === 'COMPLETED' && (checkJob.value.errorCount ?? 0) === 0
              && importJob.value?.status === 'COMPLETED' && (importJob.value.errorCount ?? 0) === 0
              ? 'success'
              : '',
  task.value?.reviewStatus === 'REJECTED'
      ? 'error'
      : task.value?.reviewStatus === 'APPROVED'
          ? 'success'
          : '',
  publishJob.value?.status === 'FAILED'
      ? 'error'
      : publishJob.value?.status === 'CANCELLED'
          ? 'wait'
          : publishJob.value?.status === 'COMPLETED'
              ? 'success'
              : ''
])

/**
 * 只读态判定：终案「COMPLETED / CANCELLED 即结束」**不能照字面实现** ——
 * 后端 `JobTerminalWriter` 对**任何**作业终态都调 `TaskService.applyJobOutcome`，`PrecheckJobRunner`
 * 预检查 0 错误即把作业置 COMPLETED ⇒ 任务当场变 COMPLETED。照字面实现会在预检查通过瞬间进入只读、
 * 页脚「下一步 / 启动导入 / 提交复核」全消失，**导入主流程死锁**。
 *
 * 因此"已结束"取「该类型的**最终作业**已成功」为收口判据：导入流程走完 = 最新 PUBLISH 作业 COMPLETED。
 * `publishJob` 为 null（作业未恢复 / 绑定的是导出任务）时 `=== 'COMPLETED'` 天然为 false ⇒ 仍视为进行中。
 * `currentStep` 不能当判据：`TaskService.complete()`（唯一写 `DONE` 的方法）在仓内无调用点。
 */
const isReadOnly = computed(
    () =>
        task.value?.status === 'CANCELLED' ||
        (task.value?.type === 'IMPORT' &&
            task.value?.status === 'COMPLETED' &&
            publishJob.value?.status === 'COMPLETED')
)

const checkPassed = computed(
    () => checkJob.value?.status === 'COMPLETED' && (checkJob.value.errorCount ?? 0) === 0
)

const importPassed = computed(
    () => importJob.value?.status === 'COMPLETED' && (importJob.value.errorCount ?? 0) === 0
)

const isReviewLocked = computed(
    () => task.value?.reviewStatus === 'PENDING_REVIEW' || task.value?.reviewStatus === 'APPROVED'
)

/** 复核锁定态允许返回查看，但准备配置/检查配置的全部写入口必须只读。 */
const isInputReadOnly = computed(() => isReadOnly.value || isReviewLocked.value)

const bindingEvaluation = computed(() => evaluatePrecheckBinding({
  task: task.value ? {items: task.value.items ?? []} : null,
  precheckJob: checkJob.value,
  files: currentFiles.value
}))

/** 预检绑定状态：刷新中或任一来源失败都按非 fresh（fail-closed）。 */
const precheckBindingState = computed<'loading' | 'fresh' | 'stale'>(() => {
  if (bindingRefreshing.value) {
    return 'loading'
  }
  if (bindingRefreshFailure.value !== null) {
    return 'stale'
  }
  return bindingEvaluation.value.isFresh ? 'fresh' : 'stale'
})

const precheckBindingReason = computed<PrecheckBindingFailure | null>(() => {
  if (bindingRefreshing.value) {
    return null
  }
  if (bindingRefreshFailure.value !== null) {
    return bindingRefreshFailure.value
  }
  return bindingEvaluation.value.reason
})

const isPrecheckBindingFresh = computed(() => precheckBindingState.value === 'fresh')

const currentTestUserId = computed(() => currentIdentity.value.userId)

function jobCreatedMs(job: Job): number | null {
  if (!job.createdAt) {
    return null
  }
  const ms = Date.parse(job.createdAt)
  return Number.isNaN(ms) ? null : ms
}

/** 与后端 ReviewService.isBefore 同口径：先比较 createdAt，相等或缺失时再比较 job id。 */
function isJobBefore(earlier: Job | null, later: Job | null): boolean {
  if (!earlier || !later || earlier.id === undefined || later.id === undefined) {
    return false
  }
  const earlierMs = jobCreatedMs(earlier)
  const laterMs = jobCreatedMs(later)
  if (earlierMs !== null && laterMs !== null && earlierMs !== laterMs) {
    return earlierMs < laterMs
  }
  const earlierId = toTaskIdText(earlier.id)
  const laterId = toTaskIdText(later.id)
  if (earlierId === null || laterId === null) {
    return false
  }
  try {
    return BigInt(earlierId) < BigInt(laterId)
  } catch (error) {
    logCaughtError(error, 'views/ImportWizardView.vue:job-order')
    return false
  }
}

/** 当前作业是否属于驳回后的新轮次（旧轮次不得用于提交复核）。 */
function isJobFromCurrentRound(job: Job | null, kind: 'check' | 'import'): boolean {
  if (!job || job.id === undefined) {
    return false
  }
  const currentTask = task.value
  if (!currentTask || currentTask.reviewStatus !== 'REJECTED') {
    return true
  }
  if (kind === 'import' && currentTask.rejectedImportJobId != null
      && String(job.id) === String(currentTask.rejectedImportJobId)) {
    return false
  }
  if (freshRoundJobIds.has(`${kind}:${String(job.id)}`)) {
    return true
  }
  if (currentTask.rejectedAt) {
    const rejectedMs = Date.parse(currentTask.rejectedAt)
    const createdMs = jobCreatedMs(job)
    if (!Number.isNaN(rejectedMs) && createdMs !== null) {
      return createdMs > rejectedMs
    }
  }
  return false
}

const isReviewRoundReady = computed(() => {
  const currentTask = task.value
  if (!currentTask || currentTask.reviewStatus === 'PENDING_REVIEW' || currentTask.reviewStatus === 'APPROVED') {
    return false
  }
  return checkPassed.value
      && importPassed.value
      && isJobFromCurrentRound(checkJob.value, 'check')
      && isJobFromCurrentRound(importJob.value, 'import')
      && isJobBefore(checkJob.value, importJob.value)
      && isPrecheckBindingFresh.value
})

const canEnterReviewStage = computed(() => {
  if (!task.value || isReadOnly.value) {
    return false
  }
  if (isReviewLocked.value) {
    return true
  }
  return isReviewRoundReady.value
})

const canSubmitReview = computed(
    () => isReviewRoundReady.value && !isReadOnly.value && reviewBusy.value === null
)

const canStartImport = computed(
    () => !isInputReadOnly.value
        && isJobsKnown.value
        && checkPassed.value
        && isJobFromCurrentRound(checkJob.value, 'check')
        && isPrecheckBindingFresh.value
        && !isJobRunning(checkJob.value)
        && !isJobRunning(importJob.value)
        && !isReviewRoundReady.value
        && busy.value !== 'import'
)

const isDesignatedReviewer = computed(() => {
  const currentTask = task.value
  if (currentTask?.reviewStatus !== 'PENDING_REVIEW'
      || currentTask.reviewerId == null
      || String(currentTask.reviewerId) !== currentTestUserId.value) {
    return false
  }
  return currentTask.submitterId == null || String(currentTask.submitterId) !== currentTestUserId.value
})

const canDecideReview = computed(
    () => isDesignatedReviewer.value && !isReadOnly.value && reviewBusy.value === null
)

const availableReviewers = computed(
    () => reviewers.value.filter((reviewer) => String(reviewer.id) !== currentTestUserId.value)
)

const reviewerDisplay = computed(() => {
  const currentTask = task.value
  if (!currentTask) {
    return ''
  }
  if (currentTask.reviewerName) {
    return currentTask.reviewerName
  }
  return currentTask.reviewerId != null ? String(currentTask.reviewerId) : ''
})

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
  if (!isObjectLike(row) || typeof row.dataJson !== 'string') {
    return ''
  }
  const data = parseRowData(row)
  const value = data[fieldCode]
  return isNil(value) ? '' : String(value)
}

// ── 共享配置项表格：步骤状态列 ──────────────────────────────────────────────────

function isUploaded(defCode: string): boolean {
  return currentFiles.value !== null
      && some(currentFiles.value, (file) => file.defCode === defCode && file.fileType === 'UPLOAD')
}

function uploadStatusOf(defCode: string): StatusView {
  if (currentFiles.value === null) {
    return {label: t('views.import.status.uploadUnknown'), tagType: 'info'}
  }
  return isUploaded(defCode)
      ? {label: t('views.import.status.uploaded'), tagType: 'success'}
      : {label: t('views.import.status.notUploaded'), tagType: 'info'}
}

function stagingStatusOf(defCode: string): StatusView {
  const currentJobKey = currentJobKeyOf('import')
  const isCurrentJob = currentJobKey !== null && stagingSummaryJobKey.value === currentJobKey
  if (stagingSummaryState.value === 'loading' && isCurrentJob) {
    return {label: t('views.import.status.stagingLoading'), tagType: 'info'}
  }
  if (stagingSummaryState.value === 'error' && isCurrentJob) {
    return {label: t('views.import.status.stagingLoadError'), tagType: 'danger'}
  }
  if (stagingSummaryState.value !== 'ready' || !isCurrentJob) {
    return {label: t('views.import.status.stagingUnknown'), tagType: 'info'}
  }
  const count = stagingRowCountOf(defCode)
  if (count === null) {
    return {label: t('views.import.status.noStagingRows'), tagType: 'info'}
  }
  return {label: t('views.import.status.stagingRows', {count}), tagType: 'info'}
}

const stagingCardState = computed<'loading' | 'ready' | 'empty' | 'error' | 'unknown'>(() => {
  const currentJobKey = currentJobKeyOf('import')
  const isCurrentJob = currentJobKey !== null && stagingSummaryJobKey.value === currentJobKey
  if (stagingSummaryState.value === 'loading' && isCurrentJob) {
    return 'loading'
  }
  if (stagingSummaryState.value === 'error' && isCurrentJob) {
    return 'error'
  }
  if (stagingSummaryState.value !== 'ready' || !isCurrentJob) {
    return 'unknown'
  }
  return isEmpty(stagingSummary.value) ? 'empty' : 'ready'
})

function currentJobOfKind(kind: 'check' | 'import' | 'publish'): Job | null {
  if (kind === 'check') {
    return checkJob.value
  }
  return kind === 'import' ? importJob.value : publishJob.value
}

function jobKeyOfId(raw: number | string | undefined): string | null {
  return raw === undefined ? null : toTaskIdText(raw)
}

function currentJobKeyOf(kind: 'check' | 'import' | 'publish'): string | null {
  return jobKeyOfId(currentJobOfKind(kind)?.id)
}

function isCheckIssuesReadyForJob(job: Job): boolean {
  const jobKey = jobKeyOfId(job.id)
  return jobKey !== null
      && checkIssuesState.value === 'ready'
      && checkIssuesJobKey.value === jobKey
}

function loadedCheckErrorIssues(): ValidationIssue[] {
  return filter(checkIssues.value, (issue) => issue.severity === 'ERROR')
}

function checkErrorIssuesOf(defCode: string): ValidationIssue[] {
  const job = checkJob.value
  if (!job || !isCheckIssuesReadyForJob(job)) {
    return []
  }
  return filter(checkIssues.value, (issue) => issue.defCode === defCode && issue.severity === 'ERROR')
}

function checkStatusOf(defCode: string): StatusView {
  const job = checkJob.value
  if (!job) {
    return {label: t('views.import.status.notChecked'), tagType: 'info'}
  }
  if (isJobRunning(job)) {
    return {label: t('views.import.status.checking'), tagType: 'info'}
  }
  if (job.status !== 'COMPLETED') {
    return {label: t('views.import.status.checkFailed'), tagType: 'danger'}
  }
  const jobKey = jobKeyOfId(job.id)
  if (jobKey === null) {
    return {label: t('views.import.status.checkUnknown'), tagType: 'warning'}
  }
  if (checkIssuesJobKey.value !== jobKey
      || checkIssuesState.value === 'idle'
      || checkIssuesState.value === 'loading') {
    return {label: t('views.import.status.checkVerifying'), tagType: 'info'}
  }
  if (checkIssuesState.value === 'failed') {
    return {label: t('views.import.status.checkUnknown'), tagType: 'warning'}
  }
  const errors = checkErrorIssuesOf(defCode)
  if (!isEmpty(errors)) {
    return {label: t('views.import.status.checkFailed'), tagType: 'danger'}
  }
  const loadedErrorCount = size(loadedCheckErrorIssues())
  const isComplete = checkIssuesComplete.value && loadedErrorCount >= (job.errorCount ?? 0)
  if (!isComplete) {
    return {label: t('views.import.status.checkUnknown'), tagType: 'warning'}
  }
  return {label: t('views.import.status.checkPassed'), tagType: 'success'}
}

function checkErrorTextOf(defCode: string): string | null {
  const errors = checkErrorIssuesOf(defCode)
  if (isEmpty(errors)) {
    return null
  }
  const first = head(errors)
  const job = checkJob.value
  const loadedErrorCount = size(loadedCheckErrorIssues())
  const isComplete = checkIssuesComplete.value && loadedErrorCount >= (job?.errorCount ?? 0)
  return t(isComplete
      ? 'views.import.status.checkErrorDetail'
      : 'views.import.status.checkErrorDetailAtLeast', {
    count: size(errors),
    message: first?.message ?? ''
  })
}

function reviewStatusOf(): StatusView {
  const status = task.value?.reviewStatus
  if (status === 'PENDING_REVIEW') {
    return {label: t('views.import.status.reviewPending'), tagType: 'warning'}
  }
  if (status === 'APPROVED') {
    return {label: t('views.import.status.reviewApproved'), tagType: 'success'}
  }
  if (status === 'REJECTED') {
    return {label: t('views.import.status.reviewRejected'), tagType: 'danger'}
  }
  return {label: t('views.import.status.notSubmitted'), tagType: 'info'}
}

function importResultOf(): StatusView {
  const job = importJob.value
  if (!job) {
    return {label: t('views.import.status.notImported'), tagType: 'info'}
  }
  if (!isJobFinal(job.status)) {
    return {label: t('views.import.status.importing'), tagType: 'warning'}
  }
  if (job.status === 'COMPLETED' && (job.errorCount ?? 0) === 0) {
    return {label: t('views.import.status.importPassed'), tagType: 'success'}
  }
  if (job.status === 'CANCELLED') {
    return {label: t('views.import.status.importCancelled'), tagType: 'info'}
  }
  return {label: t('views.import.status.importFailed'), tagType: 'danger'}
}

function publishStatusOf(): StatusView {
  const job = publishJob.value
  if (!job) {
    return {label: t('views.import.status.waitingPublish'), tagType: 'info'}
  }
  if (!isJobFinal(job.status)) {
    return {label: t('views.import.status.publishing'), tagType: 'warning'}
  }
  if (job.status === 'COMPLETED') {
    return {label: t('views.import.status.published'), tagType: 'success'}
  }
  if (job.status === 'CANCELLED') {
    return {label: t('views.import.status.publishCancelled'), tagType: 'info'}
  }
  return {label: t('views.import.status.publishFailed'), tagType: 'danger'}
}

const stagingSummaryByDef = computed(() => {
  const map = new Map<string, number>()
  for (const item of stagingSummary.value) {
    map.set(item.defCode, item.rowCount)
  }
  return map
})

function stagingRowCountOf(defCode: string): number | null {
  const count = stagingSummaryByDef.value.get(defCode)
  return count === undefined ? null : count
}

function stagingDetailOf(defCode: string): StagingDetailState | null {
  return stagingDetails.value[defCode] ?? null
}

// ── 选中集 → 工作区（本页唯一写入口） ────────────────────────────────────────────

/**
 * 把页面选中集收敛进 workspace（AI 上下文 `extra.selectedDefs` 的唯一来源）。
 *
 * 手动勾选（`DefSelector` 的 v-model）只改本页 `selectedDefs` ref 时，`workspace.selectedDefs`
 * 要等到 `persistSelection()`（推进步骤、保存草稿、打开独立编辑页等动作）才更新 ⇒ AI 侧 `buildContext()` 读到旧值。
 * 相等短路 ⇒ 恢复任务（`loadTask` 同步块内先赋 ref、紧接着 `enterPage({selectedDefs})`）
 * 不会二次 touch；比较按集合（顺序不敏感，裁决⑤）。
 */
function syncSelectedDefsToWorkspace(source: WorkspaceActionSource = 'UI'): void {
  const codes = [...selectedDefs.value]
  const current = new Set(workspace.selectedDefs)
  if (current.size === size(codes) && codes.every((code) => current.has(code))) {
    return
  }
  workspace.setSelectedDefs(codes, 'REPLACE', source)
}

// ── 加载 ──────────────────────────────────────────────────────────────────────

/** 定义列表的在途请求（单飞：挂载与任务重启共用同一笔）；编辑区已移至独立页面。 */
let defsInFlight: Promise<boolean> | null = null

async function canLoadDefinitions(): Promise<boolean> {
  if (defsInFlight !== null) {
    return await defsInFlight
  }
  defsLoading.value = true
  const run = (async (): Promise<boolean> => {
    try {
      defs.value = await definitionsApi.listDefinitions({}, withTestIdentity())
      return true
    } catch (error) {
      ElMessage.error(userFacingErrorText(error, t('views.import.msg.defsLoadFailed')))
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
 * 加载任务详情 + 作业/暂存面。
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

// ── 预检绑定刷新（文件版本 / 存储键 / 任务项 / 最新作业） ──────────────────────────

function latestJobOfType(jobs: readonly Job[], type: Job['jobType']): Job | undefined {
  let selected: Job | undefined
  for (const job of jobs) {
    if (job.jobType !== type) {
      continue
    }
    if (!selected || isJobBefore(selected, job)) {
      selected = job
    }
  }
  return selected
}

function ensureJobWatched(kind: 'check' | 'import' | 'publish', job: Job, generation: number): void {
  if (!isJobRunning(job) || job.id === undefined) {
    return
  }
  const jobId = toTaskIdText(job.id)
  if (jobId === null || jobWatchIds.get(kind) === jobId) {
    return
  }
  beginWatchJob(kind, job.id, generation)
}

function syncJobForBinding(
    kind: 'check' | 'import' | 'publish',
    latest: Job | undefined,
    generation: number
): void {
  if (!latest) {
    return
  }
  const current = kind === 'check' ? checkJob.value : kind === 'import' ? importJob.value : publishJob.value
  if (!current) {
    setJob(kind, latest)
    if (latest.id !== undefined) {
      void refreshIssues(kind, latest.id, generation)
    }
    ensureJobWatched(kind, latest, generation)
    return
  }
  const hasSameId = latest.id !== undefined && current.id !== undefined && String(latest.id) === String(current.id)
  if (hasSameId) {
    const shouldTakeLatest = !isJobFinal(current.status)
        && (isJobFinal(latest.status)
            || latest.status !== current.status
            || (latest.resultJson ?? null) !== (current.resultJson ?? null))
    if (shouldTakeLatest) {
      setJob(kind, latest)
      if (latest.id !== undefined) {
        void refreshIssues(kind, latest.id, generation)
      }
    }
    const effective = kind === 'check' ? checkJob.value : kind === 'import' ? importJob.value : publishJob.value
    if (effective) {
      ensureJobWatched(kind, effective, generation)
    }
    return
  }
  if (isJobBefore(current, latest)) {
    setJob(kind, latest)
    if (latest.id !== undefined) {
      void refreshIssues(kind, latest.id, generation)
    }
    ensureJobWatched(kind, latest, generation)
  }
}

function syncLatestJobsForBinding(jobs: readonly Job[], generation: number): void {
  syncJobForBinding('check', latestJobOfType(jobs, 'PRECHECK'), generation)
  syncJobForBinding('import', latestJobOfType(jobs, 'IMPORT'), generation)
  syncJobForBinding('publish', latestJobOfType(jobs, 'PUBLISH'), generation)
}

interface RefreshBindingOptions {
  refreshTask?: boolean
  refreshJobs?: boolean
}

/**
 * 重新拉取文件清单（聚焦/可见时连同任务详情与最新作业），并重新评估预检绑定。
 * 任一请求失败或其他来源不可用都记为刷新失败（fail-closed）。
 */
async function refreshBinding(
    generation: number = taskGeneration,
    forTask: string | null = taskId.value,
    options: RefreshBindingOptions = {}
): Promise<void> {
  if (generation !== taskGeneration || forTask === null || taskId.value !== forTask) {
    return
  }
  const requestSeq = bindingRequestSeq += 1
  const taskSeqAtStart = taskSnapshotSeq
  bindingRefreshing.value = true
  bindingRefreshFailure.value = null
  const refreshTask = options.refreshTask === true
  const refreshJobs = options.refreshJobs === true
  try {
    const filesPromise: Promise<{ok: boolean; files: TaskFile[] | null}> = tasksApi.getFiles(forTask, withTestIdentity()).then(
        (result) => isArray(result)
            ? {ok: true, files: result}
            : {ok: false, files: null},
        (error) => {
          logCaughtError(error, 'import-wizard:binding-files')
          return {ok: false, files: null}
        }
    )
    const taskPromise: Promise<{ok: boolean; task: Task | null}> = refreshTask
        ? tasksApi.getTask(forTask, withTestIdentity()).then(
            (result) => ({ok: true, task: result}),
            (error) => {
              logCaughtError(error, 'import-wizard:binding-task')
              return {ok: false, task: null}
            }
        )
        : Promise.resolve({ok: true, task: null})
    const jobsPromise: Promise<{ok: boolean; jobs: Job[] | null}> = refreshJobs
        ? jobsApi.listJobs(forTask, withTestIdentity()).then(
            (result) => isArray(result)
                ? {ok: true, jobs: result}
                : {ok: false, jobs: null},
            (error) => {
              logCaughtError(error, 'import-wizard:binding-jobs')
              return {ok: false, jobs: null}
            }
        )
        : Promise.resolve({ok: true, jobs: null})

    const [filesOutcome, taskOutcome, jobsOutcome] = await Promise.all([filesPromise, taskPromise, jobsPromise])

    if (generation !== taskGeneration || taskId.value !== forTask || requestSeq !== bindingRequestSeq) {
      return
    }
    let hasTask = taskOutcome.ok
    if (refreshTask) {
      if (taskSeqAtStart !== taskSnapshotSeq
          || taskOutcome.task === null
          || taskOutcome.task.type !== 'IMPORT') {
        hasTask = false
      } else {
        task.value = taskOutcome.task
        workspace.setTaskStatus(taskOutcome.task.status)
      }
    }
    if (jobsOutcome.ok && jobsOutcome.jobs !== null) {
      syncLatestJobsForBinding(jobsOutcome.jobs, generation)
      jobsListState.value = 'known'
      jobsLoadError.value = null
    }
    currentFiles.value = filesOutcome.ok ? filesOutcome.files : null
    if (!filesOutcome.ok) {
      bindingRefreshFailure.value = 'files-refresh-failed'
    } else if (!hasTask) {
      bindingRefreshFailure.value = refreshTask ? 'task-refresh-failed' : 'task-missing'
    } else if (!jobsOutcome.ok) {
      bindingRefreshFailure.value = 'jobs-refresh-failed'
    } else {
      bindingRefreshFailure.value = null
    }
  } catch (error) {
    logCaughtError(error, 'import-wizard:binding-refresh')
    if (generation === taskGeneration && taskId.value === forTask && requestSeq === bindingRequestSeq) {
      currentFiles.value = null
      bindingRefreshFailure.value = 'refresh-failed'
    }
  } finally {
    if (generation === taskGeneration && taskId.value === forTask && requestSeq === bindingRequestSeq) {
      bindingRefreshing.value = false
    }
  }
}

async function loadTask(): Promise<void> {
  const generation = taskGeneration
  const forTask = taskId.value
  if (forTask === null) {
    return
  }
  let loaded: Task
  try {
    loaded = await tasksApi.getTask(forTask, withTestIdentity())
  } catch (error) {
    // 只有仍是同一代次、同一目标任务时才收口；迟到的失败不得改写已切换后的现场。
    if (generation === taskGeneration && forTask === taskId.value) {
      ElMessage.error(userFacingErrorText(error, t('views.import.msg.taskLoadFailed')))
      isPureImportReset()
    }
    return
  }
  // 旧任务的详情晚到：不得覆盖新任务的标题/步骤/勾选；目标任务号也必须仍是当前任务。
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
  applyImportTaskState(loaded)
  await resumeJobs()
  if (generation !== taskGeneration || forTask !== taskId.value) {
    return
  }
  if (stepIndex.value === 3) {
    await loadStaging()
  }
}

/**
 * 换任务（A→B）时的页面态复位。
 *
 * 同一路由记录下换成任务 B 时，选择集/步骤/导入模式/作业与 watcher 都是任务级状态，
 * 必须换代次并清空，避免旧任务的勾选、作业进度或上传结果落到新任务页面。
 * 未保存的 Excel 编辑由独立编辑页自行按 UPLOAD 结算；本页只保留选择集提交、上传与任务切换保护。
 */
function resetTaskScopedState(): void {
  taskGeneration += 1
  taskSnapshotSeq += 1
  reviewersRequestSeq += 1
  // 选择集与步骤也是任务作用域：换任务/回纯 import 时不得把 A 的勾选与步骤留给下一页
  selectedDefs.value = []
  stepIndex.value = 0
  // 导入模式是任务设置（settingsJson）：不复位会让 B 继承 A 的模式（界面与 AI 上下文都错）
  importMode.value = 'MERGE'
  for (const dispose of [...jobWatchDisposes.values()]) {
    dispose()
  }
  jobWatchDisposes.clear()
  jobWatchIds.clear()
  checkJob.value = null
  importJob.value = null
  publishJob.value = null
  checkIssues.value = []
  importIssues.value = []
  publishIssues.value = []
  invalidateAllIssues()
  publishConflict.value = null
  bindingRequestSeq += 1
  bindingRefreshing.value = false
  bindingRefreshFailure.value = null
  currentFiles.value = null
  resetStagingState()
  // 作业清单的“未知”是任务级事实：换任务后默认 loading，只有新任务的 listJobs 成功才 known。
  jobsListRequestSeq += 1
  jobsListState.value = 'loading'
  jobsLoadError.value = null
  // 任务级 loading 标志：保存草稿/上传在入口捕获任务代次、任务号与操作 owner，只有仍属当前
  // 任务且 owner 匹配的 finally 才复位 busy；换任务时旧操作的迟到结局不会再清新任务 busy。
  // 这里同时兜底复位页面状态与 owner，避免旧任务的 loading 残留到新任务（直到刷新页面）。
  jobStartOwners.clear()
  flushOwner = null
  uploadOwner = null
  autoImportTriggeredFor = null
  freshRoundJobIds.clear()
  reviewBusy.value = null
  reviewDialogVisible.value = false
  reviewers.value = []
  reviewersLoading.value = false
  reviewersLoadError.value = null
  selectedReviewerId.value = ''
  reviewerError.value = ''
  rejectReason.value = ''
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
    jobs = await jobsApi.listJobs(forTask, withTestIdentity())
  } catch (error) {
    logCaughtError(error, 'import-wizard:request')
    if (isCurrentJobsRequest(generation, requestSeq, forTask)) {
      jobsListState.value = 'unknown'
      jobsLoadError.value = userFacingErrorText(error, t('views.import.msg.jobsListLoadFailed'))
      return 'unknown'
    }
    return 'stale'
  }
  // 旧任务的作业列表晚到：不得挂到新任务的作业面板，更不得为新任务登记旧作业的 watcher
  if (!isCurrentJobsRequest(generation, requestSeq, forTask)) {
    return 'stale'
  }
  try {
    const check = latestJobOfType(jobs, 'PRECHECK')
    if (check) {
      await attachJob('check', check, generation)
    }
    const importOne = latestJobOfType(jobs, 'IMPORT')
    if (importOne) {
      await attachJob('import', importOne, generation)
    }
    const publish = latestJobOfType(jobs, 'PUBLISH')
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
  await refreshBinding(generation, forTask, {refreshTask: false, refreshJobs: false})
  if (generation === taskGeneration && taskId.value === forTask && !isInputReadOnly.value) {
    await maybeAutoStartImport(generation, forTask, checkJob.value)
  }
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
  setJob(kind, job)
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
 * <p>选择集提交点包括"下一步"、「保存草稿」以及打开独立 Excel 编辑页前：配置项选择在页面上是草案，
 * 下载模板/上传只读草案、各自携带编码请求即可（见 {@link downloadTemplates} / {@link uploadOne}），
 * 不得借这两个动作把选择集写进 task_items。
 */
async function persistSelection(
    forTask: string | null = taskId.value,
    generation: number = taskGeneration
): Promise<void> {
  if (isInputReadOnly.value) {
    ElMessage.warning(t('views.import.review.inputLocked'))
    return
  }
  if (forTask === null || isEmpty(selectedDefs.value)) {
    return
  }
  await tasksApi.selectDefs(forTask, [...selectedDefs.value], withTestIdentity())
  if (generation !== taskGeneration || taskId.value !== forTask) {
    return
  }
  // 与 watch / AI handler 共用同一收敛点（勾选早已同步时此处短路）
  syncSelectedDefsToWorkspace()
}

/**
 * 下载模板：只按当前草案的选中集取模板字节（`GET /files/templates?codes=…`）。
 *
 * <p>不提交选择集 —— 下载模板不改变服务端任务；选择集由"下一步"、「保存草稿」或打开独立编辑页前提交。
 */
async function downloadTemplates(): Promise<void> {
  if (isInputReadOnly.value) {
    ElMessage.warning(t('views.import.review.inputLocked'))
    return
  }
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
    const blob = await tasksApi.downloadTemplates(taskId.value, [...selectedDefs.value], withTestIdentity())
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

/** 选择集草稿保存（按钮）：只提交当前选择集；内嵌 grid 已移除，文件写回在独立编辑页完成。 */
async function saveSelectionDraft(): Promise<void> {
  if (isInputReadOnly.value) {
    ElMessage.warning(t('views.import.review.inputLocked'))
    return
  }
  const forTask = taskId.value
  if (forTask === null) {
    ElMessage.warning(t('views.import.msg.noTaskBound'))
    return
  }
  if (isEmpty(selectedDefs.value)) {
    ElMessage.warning(t('views.import.msg.pickDefs'))
    return
  }
  const generation = taskGeneration
  const owner = {}
  flushOwner = owner
  busy.value = 'flush'
  try {
    await persistSelection(forTask, generation)
    if (generation !== taskGeneration || taskId.value !== forTask || flushOwner !== owner) {
      return
    }
    ElMessage.success(t('views.import.msg.draftSaved'))
  } catch (error) {
    if (generation !== taskGeneration || taskId.value !== forTask || flushOwner !== owner) {
      return
    }
    ElMessage.error(userFacingErrorText(error, t('views.import.msg.draftSaveFailed')))
  } finally {
    if (flushOwner === owner) {
      flushOwner = null
      if (busy.value === 'flush') {
        busy.value = null
      }
    }
  }
}

/**
 * 打开独立 Excel 编辑页（新页签）：仅当前选中项可打开。
 *
 * <p>点击时同步预留空白页签（避免选择集提交完成后异步 window.open 被弹窗拦截），提交成功后写入目标 URL；
 * 提交失败或任务已切换时关闭预留页并保留当前页；打开期间阻止重复点击。
 */
async function openExcelEditor(defCode: string): Promise<void> {
  if (isInputReadOnly.value) {
    ElMessage.warning(t('views.import.review.inputLocked'))
    return
  }
  if (editorOpenPending) {
    return
  }
  const forTask = taskId.value
  if (forTask === null || !selectedDefs.value.includes(defCode)) {
    return
  }
  editorOpenPending = true
  const generation = taskGeneration
  const reserved = window.open('', '_blank')
  if (reserved === null) {
    editorOpenPending = false
    ElMessage.warning(t('views.import.msg.popupBlocked'))
    return
  }
  reserved.opener = null
  try {
    await persistSelection(forTask, generation)
  } catch (error) {
    reserved.close()
    if (generation === taskGeneration && taskId.value === forTask) {
      ElMessage.error(userFacingErrorText(error, t('views.import.msg.draftSaveFailed')))
    }
    return
  } finally {
    editorOpenPending = false
  }
  if (generation !== taskGeneration || taskId.value !== forTask) {
    reserved.close()
    return
  }
  const target = router.resolve({name: 'excel-editor', query: {taskId: forTask, defCode}})
  reserved.location.href = target.href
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
 * 返回一句页面摘要（**不含路径**）。
 *
 * <p>上传**不提交选择集**：落库对象是 `task_files` + 文件存储，文件名匹配由后端按请求携带的
 * `defCodes` 完成（选择集由"下一步"、「保存草稿」或打开独立编辑页前提交）。编辑区已移至
 * 独立 Excel 编辑页，上传后不需要在本页重载 grid。
 */
async function uploadOne(file: File): Promise<string> {
  if (isInputReadOnly.value) {
    const message = t('views.import.review.inputLocked')
    ElMessage.warning(message)
    return `未上传：${message}`
  }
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
  const generation = taskGeneration
  const forTask = taskId.value
  // 草案选择集的快照：上传在途时用户可能继续勾选，匹配口径必须是"发起这一刻"的选中集
  const draftDefCodes = [...selectedDefs.value]
  const owner = {}
  uploadOwner = owner
  busy.value = 'upload'
  const isCurrentUpload = (): boolean =>
      generation === taskGeneration && taskId.value === forTask && uploadOwner === owner
  try {
    const result = await tasksApi.uploadFile(forTask, file, draftDefCodes, withTestIdentity())
    // 上传在途时换了任务/已有新操作：结果属于旧任务，不得把标签/回执挂到新任务上
    if (!isCurrentUpload()) {
      return '上传已提交给原任务，但页面已切换到别的任务，本次结果未应用到当前页面'
    }
    const matched = result.matchedFiles ?? []
    await refreshBinding(generation, forTask, {refreshTask: true, refreshJobs: true})
    if (!isCurrentUpload()) {
      return '上传已提交给原任务，但页面已切换到别的任务，本次结果未应用到当前页面'
    }
    await showUnmatchedFiles(result.unmatchedFiles)
    if (!isCurrentUpload()) {
      return '上传已提交给原任务，但页面已切换到别的任务，本次结果未应用到当前页面'
    }
    ElMessage.success(t('views.import.msg.uploadedMatched', {count: size(matched)}))
    return `已上传并匹配 ${size(matched)} 个文件`
  } catch (error) {
    logCaughtError(error, 'views/ImportWizardView.vue:891')
    const message = t('views.import.msg.uploadFailed')
    if (isCurrentUpload()) {
      ElMessage.error(message)
    }
    return `上传失败：${message}`
  } finally {
    if (uploadOwner === owner) {
      uploadOwner = null
      if (busy.value === 'upload') {
        busy.value = null
      }
    }
  }
}

async function handleUpload(uploadFile: UploadFile): Promise<void> {
  const file = uploadFile.raw
  if (!file) {
    return
  }
  await uploadOne(file)
}

// ── 步骤导航 ──────────────────────────────────────────────────────────────────

/**
 * 按步骤下标补齐该步的懒加载数据（写侧切步 `goStep` 与只读查看 `viewStep` 共用同一个钩子）。
 */
async function ensureStepLoaded(index: number): Promise<void> {
  await nextTick()
  if (index === 3) {
    await loadStaging()
  }
}

/**
 * 步骤导航（返回"是否真的推进了"）。
 *
 * <p>
 * <b>本方法必须把结局回给调用方</b>。离开第 1 步时选择集提交失败会**提前返回**
 * （不推进步骤）；若 AI 侧 handler 无条件回"已推进到…"，模型收到成功语义、
 * 用户看到的却是没动的界面（"报已推进但步骤未推进"）。
 */
/** goStep 推进结局（与导出侧 StepAdvanceOutcome 同形）。 */
interface StepAdvanceOutcome {
  /** 是否真的推进了步骤 */
  ok: boolean
  /** 未推进的原因（越界 / 第 1 步选择集提交失败） */
  reason?: string
  /** syncStepToBackend 失败 ⇒ 不阻断，调用方须把该中文警告带进模型回灌 */
  syncWarning?: string
  /** 离开第 1 步时**实际写回服务端文件**的配置项（独立编辑页负责，恒为空） */
  savedDefs?: string[]
}

/**
 * 推进到目标步骤（界面「上一步 / 下一步」唯一入口）。
 *
 * @param guard 存活判据（AI 通道的预算到点 / 停止）：提交选择集是 await，之后若已作废
 *   ⇒ 不切步骤、不写工作区（"超时/已停止"不得被迟到的步骤推进推翻）。
 */
async function goStep(next: number, guard?: () => boolean): Promise<StepAdvanceOutcome> {
  if (next < 0 || next >= size(STEP_KEYS)) {
    return {ok: false, reason: `目标步骤 ${next} 不在导入向导范围内`}
  }
  const generation = taskGeneration
  const from = stepIndex.value
  const writtenDefs: string[] = []
  if (next > from) {
    if (from === 0 && next !== 1) {
      ElMessage.warning(t('views.import.review.needImport'))
      return {ok: false, reason: '请先完成预检和导入后再进入复核确认', savedDefs: []}
    }
    if (from === 1 && next > 2) {
      ElMessage.warning(t('views.import.review.approveRequired'))
      return {ok: false, reason: '仅指定复核人通过复核后才能进入发布配置', savedDefs: []}
    }
    if (from === 1 && next === 2 && !canEnterReviewStage.value) {
      ElMessage.warning(t('views.import.review.needImport'))
      return {ok: false, reason: '请先完成预检和导入后再进入复核确认', savedDefs: []}
    }
    if (from === 2) {
      ElMessage.warning(t('views.import.review.approveRequired'))
      return {ok: false, reason: '仅指定复核人通过复核后才能进入发布配置', savedDefs: []}
    }
  }
  if (next > from && from === 0 && !isInputReadOnly.value) {
    const forTask = taskId.value
    if (forTask === null || isEmpty(selectedDefs.value)) {
      ElMessage.warning(t('views.import.msg.pickAtLeastOne'))
      return {ok: false, reason: '请先勾选至少一个配置项', savedDefs: []}
    }
    try {
      await persistSelection(forTask, generation)
    } catch (error) {
      if (generation !== taskGeneration) {
        return {ok: false, reason: '任务已切换，本次未推进步骤'}
      }
      const detail = userFacingErrorText(error, t('views.import.msg.draftSaveFailed'))
      ElMessage.warning(t('views.import.msg.unsavedEdits'))
      return {
        ok: false,
        reason: `配置项选择未能保存（${detail}），已中止推进`,
        savedDefs: []
      }
    }
    // 换任务途中提交已返回：不得把这次推进算到新任务的页面上（步骤/工作区都是任务级状态）
    if (generation !== taskGeneration) {
      return {ok: false, reason: '任务已切换，本次未推进步骤'}
    }
  }
  const guardHit = guard?.()
  if (typeof guardHit === 'boolean' && guardHit) {
    return {
      ok: false,
      reason: '前端工具预算已到点或本轮已停止：步骤未推进（工作区与页面步骤均未改动）',
      savedDefs: writtenDefs
    }
  }
  if (from === 1 && next === 2 && !isReviewLocked.value) {
    if (reviewBusy.value !== null) {
      ElMessage.warning(t('views.import.review.busy'))
      return {ok: false, reason: '复核请求正在处理中，请勿重复点击', savedDefs: writtenDefs}
    }
    openReviewDialog()
    if (!reviewDialogVisible.value) {
      return {ok: false, reason: '复核条件未满足，未打开复核弹窗', savedDefs: writtenDefs}
    }
    return {ok: true, savedDefs: writtenDefs}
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
  if (generation === taskGeneration && from === 0 && next === 1 && !isInputReadOnly.value) {
    await startCheck()
  }
  return {ok: true, syncWarning, savedDefs: writtenDefs}
}

/**
 * 只读态点节点查看：只切本地步骤 + 补齐该步数据，**零服务端写入**。
 *
 * 与 `goStep` 的分工（终案"点节点 = 查看，不是编辑"）：
 * 不调 `workspace.setStep`（不把浏览动作写进 AI 渐进披露集）、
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
  if (!step || step === 'REVIEW' || step === 'PUBLISH' || isReviewLocked.value) {
    return {ok: true}
  }
  try {
    const updated = await tasksApi.goToStep(forTask, step, withTestIdentity())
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
  if (stepIndex.value === 0 && isEmpty(selectedDefs.value) && !isInputReadOnly.value) {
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
 * **代次纪律**：任务号与代次在**入口捕获**。`createJob` 在途时换任务的话，返回的作业属于
 * 原任务 —— 此时不写 `checkJob/importJob/publishJob`、不拉 issues、不登记 watcher（reset 已经先跑过，
 * 那时登记的 watcher 不会被回收，会一直替旧作业打后端）。回执由调用方按 `detached` 如实说明。
 *
 * **真实性纪律**：`createJob` 一旦成功，后续任何失败（含 `attachJob`/`beginWatchJob` 抛错、或
 * 挂接期间换任务）都**不得**退化成 `job: null` / `detached: false` —— 那会让回执说"未启动"
 * 而作业其实已经在后端跑（同一类"说没发生、其实发生了"的失真）。
 */
async function startJob(kind: 'check' | 'import'): Promise<JobStartOutcome> {
  const modelKind = kind === 'check' ? '预检查' : '导入'
  if (!isJobsKnown.value) {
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
    const jobType = kind === 'check' ? 'PRECHECK' : 'IMPORT'
    let created: Job | null = null
    let attachError: string | undefined
    let displayError: string | undefined
    try {
      const job = await jobsApi.createJob(forTask, jobType, withTestIdentity())
      created = job
      if (generation !== taskGeneration) {
        return {job, detached: true, taskId: forTask}
      }
      if (task.value?.reviewStatus === 'REJECTED' && job?.id !== undefined) {
        freshRoundJobIds.add(`${kind}:${String(job.id)}`)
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
  if (isInputReadOnly.value) {
    ElMessage.warning(t('views.import.review.inputLocked'))
    return
  }
  const outcome = await startJob('check')
  if (!outcome.job && outcome.displayError && !outcome.errorNotified && outcome.taskId === taskId.value) {
    ElMessage.warning(outcome.displayError)
  }
}

async function startImport(): Promise<void> {
  if (isInputReadOnly.value) {
    ElMessage.warning(t('views.import.review.inputLocked'))
    return
  }
  if (!isPrecheckBindingFresh.value) {
    ElMessage.warning(t('views.import.msg.precheckBindingStale'))
    return
  }
  if (!isJobFromCurrentRound(checkJob.value, 'check')) {
    const message = task.value?.reviewStatus === 'REJECTED'
        ? t('views.import.review.rejected')
        : t('views.import.review.needImport')
    ElMessage.warning(message)
    return
  }
  const outcome = await startJob('import')
  if (!outcome.job && outcome.displayError && !outcome.errorNotified && outcome.taskId === taskId.value) {
    ElMessage.warning(outcome.displayError)
  }
}

function syncResolvedPublishMode(mode: ImportMode): void {
  if (importMode.value !== mode) {
    importMode.value = mode
  }
  if (workspace.importMode !== mode) {
    workspace.importMode = mode
  }
}

/** 清理当前轮次的作业面板与跟踪器（驳回后旧轮次作废）。 */
function clearRoundJobs(): void {
  for (const dispose of [...jobWatchDisposes.values()]) {
    dispose()
  }
  jobWatchDisposes.clear()
  jobWatchIds.clear()
  checkJob.value = null
  importJob.value = null
  publishJob.value = null
  checkIssues.value = []
  importIssues.value = []
  publishIssues.value = []
  invalidateAllIssues()
  publishConflict.value = null
  resetStagingState()
  autoImportTriggeredFor = null
  freshRoundJobIds.clear()
}

function invalidateReviewerRequests(): void {
  reviewersRequestSeq += 1
  reviewersLoading.value = false
}

async function loadReviewersForDialog(): Promise<void> {
  const generation = taskGeneration
  const forTask = taskId.value
  const requestSeq = reviewersRequestSeq += 1
  reviewersLoading.value = true
  reviewersLoadError.value = null
  try {
    const list = await reviewApi.listReviewers(withTestIdentity())
    if (generation !== taskGeneration || forTask !== taskId.value || requestSeq !== reviewersRequestSeq) {
      return
    }
    reviewers.value = Array.isArray(list) ? list : []
  } catch (error) {
    if (generation !== taskGeneration || forTask !== taskId.value) {
      logCaughtError(error, 'views/ImportWizardView.vue:reviewers:stale')
      return
    }
    if (requestSeq !== reviewersRequestSeq) {
      logCaughtError(error, 'views/ImportWizardView.vue:reviewers:superseded')
      return
    }
    const message = userFacingErrorText(error, t('views.import.review.loadReviewersFailed'))
    reviewersLoadError.value = message
    reviewers.value = []
    ElMessage.error(message)
  } finally {
    if (generation === taskGeneration && forTask === taskId.value && requestSeq === reviewersRequestSeq) {
      reviewersLoading.value = false
    }
  }
}

function openReviewDialog(): void {
  if (!canSubmitReview.value) {
    ElMessage.warning(t('views.import.review.notReady'))
    return
  }
  selectedReviewerId.value = ''
  reviewerError.value = ''
  reviewersLoadError.value = null
  reviewers.value = []
  reviewDialogVisible.value = true
  void loadReviewersForDialog()
}

function closeReviewDialog(): void {
  if (reviewBusy.value === 'assign') {
    return
  }
  reviewDialogVisible.value = false
  invalidateReviewerRequests()
}

function onReviewDialogClosed(): void {
  if (!reviewDialogVisible.value) {
    invalidateReviewerRequests()
  }
  selectedReviewerId.value = ''
  reviewerError.value = ''
  reviewersLoadError.value = null
}

async function submitReview(): Promise<void> {
  if (reviewBusy.value !== null) {
    return
  }
  const forTask = taskId.value
  const generation = taskGeneration
  if (forTask === null) {
    ElMessage.warning(t('views.import.msg.noTaskBound'))
    return
  }
  if (!isReviewRoundReady.value) {
    ElMessage.warning(t('views.import.review.notReady'))
    return
  }
  const reviewerId = trim(selectedReviewerId.value)
  if (reviewerId === '') {
    reviewerError.value = t('views.import.review.reviewerRequired')
    ElMessage.warning(reviewerError.value)
    return
  }
  if (reviewerId === currentTestUserId.value) {
    reviewerError.value = t('views.import.review.selfNotAllowed')
    ElMessage.warning(reviewerError.value)
    return
  }
  reviewBusy.value = 'assign'
  try {
    const updated = await reviewApi.assignReviewer(forTask, reviewerId, withTestIdentity())
    if (generation !== taskGeneration || taskId.value !== forTask) {
      return
    }
    invalidateTaskSnapshots()
    task.value = updated
    const restored = STEP_KEYS.indexOf(updated.currentStep as (typeof STEP_KEYS)[number])
    stepIndex.value = restored >= 0 ? restored : 2
    workspace.setStep(STEP_KEYS[stepIndex.value] ?? null)
    reviewDialogVisible.value = false
    invalidateReviewerRequests()
    selectedReviewerId.value = ''
    reviewerError.value = ''
    ElMessage.success(t('views.import.review.assigned'))
  } catch (error) {
    if (generation !== taskGeneration || taskId.value !== forTask) {
      logCaughtError(error, 'views/ImportWizardView.vue:assign:stale')
      return
    }
    const message = userFacingErrorText(error, t('views.import.review.assignFailed'))
    reviewerError.value = message
    ElMessage.error(message)
  } finally {
    if (generation === taskGeneration) {
      reviewBusy.value = null
    }
  }
}

function onReviewRejected(updated: Task): void {
  clearRoundJobs()
  reviewDialogVisible.value = false
  selectedReviewerId.value = ''
  reviewerError.value = ''
  rejectReason.value = ''
  applyImportTaskState(updated)
}

async function rejectReviewAction(): Promise<void> {
  if (reviewBusy.value !== null) {
    return
  }
  if (!isDesignatedReviewer.value) {
    ElMessage.warning(t('views.import.review.onlyReviewer'))
    return
  }
  if (isReadOnly.value) {
    return
  }
  const forTask = taskId.value
  const generation = taskGeneration
  if (forTask === null) {
    return
  }
  reviewBusy.value = 'reject'
  try {
    const reason = trim(rejectReason.value)
    const updated = await reviewApi.rejectReview(forTask, reason === '' ? undefined : reason, withTestIdentity())
    if (generation !== taskGeneration || taskId.value !== forTask) {
      return
    }
    invalidateTaskSnapshots()
    onReviewRejected(updated)
    ElMessage.info(t('views.import.review.rejected'))
  } catch (error) {
    if (generation !== taskGeneration || taskId.value !== forTask) {
      logCaughtError(error, 'views/ImportWizardView.vue:reject:stale')
      return
    }
    ElMessage.error(userFacingErrorText(error, t('views.import.review.rejectFailed')))
  } finally {
    if (generation === taskGeneration) {
      reviewBusy.value = null
    }
  }
}

async function approveAndPublish(): Promise<void> {
  if (reviewBusy.value !== null || publishPending.value) {
    return
  }
  if (!isDesignatedReviewer.value) {
    ElMessage.warning(t('views.import.review.onlyReviewer'))
    return
  }
  if (isReadOnly.value) {
    return
  }
  const generation = taskGeneration
  const forTask = taskId.value
  if (forTask === null) {
    return
  }
  publishPending.value = true
  reviewBusy.value = 'approve'
  try {
    // 模式判定只认任务服务端权威值；读取失败 / settings 不可解析 ⇒ fail-closed。
    const resolution = await resolvePublishMode(forTask, withTestIdentity())
    if (generation !== taskGeneration || taskId.value !== forTask) {
      return
    }
    if (!resolution.ok) {
      ElMessage.error(resolution.displayReason)
      return
    }
    syncResolvedPublishMode(resolution.mode)
    // REPLACE 会删除范围内旧行 ⇒ 保留复选框确认；MERGE 增量更新，免确认。
    const confirmed = await shouldConfirmPublishByMode(resolution.mode)
    if (generation !== taskGeneration || taskId.value !== forTask) {
      return
    }
    if (!confirmed) {
      return
    }
    const job = await reviewApi.approveReview(forTask, withTestIdentity())
    if (generation !== taskGeneration || taskId.value !== forTask) {
      return
    }
    invalidateTaskSnapshots()
    publishConflict.value = null
    if (task.value) {
      task.value = {...task.value, reviewStatus: 'APPROVED', currentStep: 'PUBLISH'}
    }
    stepIndex.value = 3
    workspace.setStep(STEP_KEYS[3] ?? null)
    await attachJob('publish', job, generation)
    await loadStaging()
    ElMessage.success(t('views.import.review.approved'))
  } catch (error) {
    if (generation !== taskGeneration || taskId.value !== forTask) {
      logCaughtError(error, 'views/ImportWizardView.vue:approve:stale')
      return
    }
    ElMessage.error(userFacingErrorText(error, t('views.import.review.approveFailed')))
  } finally {
    if (generation === taskGeneration) {
      publishPending.value = false
      reviewBusy.value = null
    }
  }
}

async function maybeAutoStartImport(
    generation: number,
    forTask: string,
    precheckJob: Job | null
): Promise<void> {
  if (generation !== taskGeneration || taskId.value !== forTask) {
    return
  }
  if (!precheckJob || precheckJob.status !== 'COMPLETED' || (precheckJob.errorCount ?? 0) !== 0) {
    return
  }
  if (isInputReadOnly.value || !isPrecheckBindingFresh.value
      || !isJobFromCurrentRound(precheckJob, 'check')) {
    return
  }
  if (isJobRunning(importJob.value)) {
    return
  }
  // 只有 IMPORT 缺失或早于当前 PRECHECK（旧轮次）才自动新建；
  // 同一 PRECHECK 轮次内的 FAILED/CANCELLED 留给用户手动重试，避免刷新反复建作业。
  if (importJob.value && !isJobBefore(importJob.value, precheckJob)) {
    return
  }
  const key = precheckJob.id !== undefined ? String(precheckJob.id) : 'auto'
  if (autoImportTriggeredFor === key) {
    return
  }
  autoImportTriggeredFor = key
  await startImport()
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
  // 先登记作业号再建 watcher：watchJob 立即拉快照时 onSnapshot 触发的绑定刷新不得重复登记同一作业
  jobWatchIds.set(kind, jobId)
  let dispose: () => void
  try {
    dispose = watchJob({
      taskId: forTask,
      jobId,
      requestConfig: withTestIdentity(),
      // F10：跟踪器自制 dispose（终态）不经登记入口 —— 结束时同步摘柄；对已摘 kind 是幂等空操作，
      // 外部回收路径不会双 dispose。
      onDisposed: () => {
        if (jobWatchDisposes.get(kind) === dispose) {
          jobWatchDisposes.delete(kind)
        }
        if (jobWatchIds.get(kind) === jobId) {
          jobWatchIds.delete(kind)
        }
      },
      onSnapshot: (job) => {
        if (generation !== taskGeneration || taskId.value !== forTask) {
          return
        }
        setJob(kind, job)
        if (kind !== 'publish') {
          void refreshBinding(generation, forTask, {refreshTask: false, refreshJobs: true})
        }
      },
      onFinal: async (job) => {
        if (generation !== taskGeneration || taskId.value !== forTask) {
          return
        }
        setJob(kind, job)
        if (kind !== 'publish') {
          bindingRequestSeq += 1
          bindingRefreshing.value = true
        }
        await refreshIssues(kind, jobId, generation)
        // 取问题清单也是 await：之后一律按**入口捕获**的 (generation, forTask) 继续，
        // 不得用实时 taskId 去刷新另一个任务的快照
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
        const snapshotOutcome = await refreshTaskSnapshot(generation, forTask)
        if (generation !== taskGeneration || taskId.value !== forTask) {
          return
        }
        await refreshBinding(generation, forTask, {
          refreshTask: snapshotOutcome === 'unconfirmed',
          refreshJobs: true
        })
        if (generation !== taskGeneration || taskId.value !== forTask) {
          return
        }
        if (kind === 'check' && job.status === 'COMPLETED' && (job.errorCount ?? 0) === 0) {
          await maybeAutoStartImport(generation, forTask, job)
        } else if (kind === 'import') {
          await maybeAutoStartImport(generation, forTask, checkJob.value)
        }
      }
    })
  } catch (error) {
    if (jobWatchIds.get(kind) === jobId) {
      jobWatchIds.delete(kind)
    }
    throw error
  }
  jobWatchDisposes.set(kind, dispose)
}

/**
 * 刷新任务快照（状态/步骤），失败时不让页面停在旧状态上。
 *
 * **代次纪律**：用入口捕获的 `(generation, forTask)`。旧作业的 `onFinal` 在换任务后回来时，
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

function invalidateTaskSnapshots(): void {
  taskSnapshotSeq += 1
  bindingRequestSeq += 1
  bindingRefreshing.value = false
}

async function refreshTaskSnapshot(
    generation: number = taskGeneration,
    forTask: string | null = taskId.value
): Promise<TaskSnapshotOutcome> {
  if (forTask === null) {
    return 'unconfirmed'
  }
  const requestSeq = taskSnapshotSeq += 1
  try {
    const snapshot = await tasksApi.getTask(forTask, withTestIdentity())
    if (generation !== taskGeneration || forTask !== taskId.value) {
      return 'unconfirmed'
    }
    if (requestSeq !== taskSnapshotSeq) {
      return 'unchanged'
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

function invalidateIssuesForKind(kind: 'check' | 'import' | 'publish'): void {
  issueRequestSeqs.delete(kind)
  if (kind === 'check') {
    checkIssuesState.value = 'idle'
    checkIssuesJobKey.value = null
    checkIssuesComplete.value = false
    checkIssues.value = []
  } else if (kind === 'import') {
    importIssues.value = []
  } else {
    publishIssues.value = []
  }
}

function invalidateAllIssues(): void {
  issuesRequestSeq += 1
  issueRequestSeqs.clear()
  checkIssuesState.value = 'idle'
  checkIssuesJobKey.value = null
  checkIssuesComplete.value = false
}

function readNonNegativeInteger(raw: unknown): number | null {
  if (typeof raw === 'number') {
    return Number.isSafeInteger(raw) && raw >= 0 ? raw : null
  }
  if (typeof raw === 'string') {
    if (!/^(0|[1-9]\d*)$/.test(raw)) {
      return null
    }
    const parsed = Number(raw)
    return Number.isSafeInteger(parsed) ? parsed : null
  }
  return null
}

interface ParsedIssuesPage {
  content: ValidationIssue[]
  totalElements: number
  totalPages: number
  number: number
  size: number
}

/**
 * 校验 Spring Page 分页页位一致性：totalPages = ceil(totalElements / size)（空集 0 页）、
 * first = (number === 0)、last = (number + 1 >= totalPages)；空集按 Spring Page 约定 last=true。
 */
function isConsistentPagePosition(
    number: number,
    size: number,
    totalElements: number,
    totalPages: number,
    first: boolean,
    last: boolean
): boolean {
  const expectedTotalPages = totalElements === 0 ? 0 : Math.ceil(totalElements / size)
  if (totalPages !== expectedTotalPages) {
    return false
  }
  if (totalPages === 0 && number !== 0) {
    return false
  }
  if (first !== (number === 0)) {
    return false
  }
  return last === (number + 1 >= totalPages)
}

function parseIssuesPage(result: unknown, expectedPage: number, requireCompleteMeta: boolean): ParsedIssuesPage | null {
  if (!isPlainObject(result)) {
    return null
  }
  const source = result as Record<string, unknown>
  if (!isArray(source.content) || some(source.content, (item) => !isPlainObject(item))) {
    return null
  }
  const content = source.content as ValidationIssue[]
  if (!requireCompleteMeta) {
    return {content, totalElements: content.length, totalPages: 1, number: expectedPage, size: content.length}
  }
  const totalElements = readNonNegativeInteger(source.totalElements)
  const totalPages = readNonNegativeInteger(source.totalPages)
  const number = readNonNegativeInteger(source.number)
  const size = readNonNegativeInteger(source.size)
  const numberOfElements = readNonNegativeInteger(source.numberOfElements)
  if (totalElements === null || totalPages === null || number === null || size === null
      || numberOfElements === null
      || typeof source.first !== 'boolean' || typeof source.last !== 'boolean' || typeof source.empty !== 'boolean') {
    return null
  }
  if (size <= 0 || number !== expectedPage || numberOfElements !== content.length
      || source.empty !== (content.length === 0)) {
    return null
  }
  if (!isConsistentPagePosition(number, size, totalElements, totalPages, source.first, source.last)) {
    return null
  }
  if (totalPages > 0 && number >= totalPages) {
    return null
  }
  return {content, totalElements, totalPages, number, size}
}

function isCurrentIssuesRequest(
    kind: 'check' | 'import' | 'publish',
    generation: number,
    forTask: string | null,
    jobKey: string | null,
    seq: number
): boolean {
  if (jobKey === null) {
    return false
  }
  return generation === taskGeneration
      && forTask !== null
      && taskId.value === forTask
      && issueRequestSeqs.get(kind) === seq
      && currentJobKeyOf(kind) === jobKey
}

function setJob(kind: 'check' | 'import' | 'publish', job: Job): void {
  const current = currentJobOfKind(kind)
  const currentKey = jobKeyOfId(current?.id)
  const nextKey = jobKeyOfId(job.id)
  if (currentKey !== nextKey || (current !== null && current.status !== job.status)) {
    invalidateIssuesForKind(kind)
  }
  if (kind === 'import' && currentKey !== nextKey) {
    resetStagingState()
  }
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
  issuesRequestSeq += 1
  const seq = issuesRequestSeq
  issueRequestSeqs.set(kind, seq)
  const forTask = taskId.value
  const jobKey = jobKeyOfId(jobId)
  if (kind === 'check') {
    checkIssuesState.value = 'loading'
    checkIssuesJobKey.value = jobKey
    checkIssuesComplete.value = false
  }
  try {
    if (kind === 'check') {
      const first = await jobsApi.getIssues(jobId, 0, CHECK_ISSUES_PAGE_SIZE, withTestIdentity())
      if (!isCurrentIssuesRequest(kind, generation, forTask, jobKey, seq)) {
        return
      }
      const firstPage = parseIssuesPage(first, 0, true)
      if (firstPage === null) {
        throw new Error('无效的校验问题分页响应')
      }
      let issuesAccum = firstPage.content
      let totalElements = firstPage.totalElements
      let totalPages = firstPage.totalPages
      let lastPage = 0
      let isComplete = totalPages <= 1 && issuesAccum.length >= totalElements
      while (!isComplete && lastPage + 1 < totalPages && lastPage + 1 < CHECK_ISSUES_MAX_PAGES) {
        lastPage += 1
        const next = await jobsApi.getIssues(jobId, lastPage, CHECK_ISSUES_PAGE_SIZE, withTestIdentity())
        if (!isCurrentIssuesRequest(kind, generation, forTask, jobKey, seq)) {
          return
        }
        const parsedNext = parseIssuesPage(next, lastPage, true)
        if (parsedNext === null) {
          throw new Error('无效的校验问题分页响应')
        }
        issuesAccum = [...issuesAccum, ...parsedNext.content]
        totalElements = Math.max(totalElements, parsedNext.totalElements)
        totalPages = parsedNext.totalPages
        isComplete = lastPage + 1 >= totalPages && issuesAccum.length >= totalElements
      }
      checkIssues.value = issuesAccum
      checkIssuesComplete.value = isComplete
      checkIssuesState.value = 'ready'
      checkIssuesJobKey.value = jobKey
      return
    }
    const page = await jobsApi.getIssues(jobId, 0, CHECK_ISSUES_PAGE_SIZE, withTestIdentity())
    if (!isCurrentIssuesRequest(kind, generation, forTask, jobKey, seq)) {
      return
    }
    const parsed = parseIssuesPage(page, 0, false)
    if (parsed === null) {
      throw new Error('无效的校验问题分页响应')
    }
    if (kind === 'import') {
      importIssues.value = parsed.content
    } else {
      publishIssues.value = parsed.content
    }
  } catch (error) {
    logCaughtError(error, `import-wizard:issues:${kind}`)
    if (!isCurrentIssuesRequest(kind, generation, forTask, jobKey, seq)) {
      return
    }
    if (kind === 'check') {
      checkIssues.value = []
      checkIssuesComplete.value = false
      checkIssuesState.value = 'failed'
      checkIssuesJobKey.value = jobKey
    } else if (kind === 'import') {
      importIssues.value = []
    } else {
      publishIssues.value = []
    }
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
  const confirmed = await shouldConfirmIrreversible({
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
    await jobsApi.cancelJob(job.id, withTestIdentity())
    ElMessage.info(t('views.import.msg.cancelRequested'))
  } catch (error) {
    ElMessage.warning(userFacingErrorText(error, t('views.import.msg.cancelFailed')))
  }
}

// ── 第 4 步：暂存核查与发布模式 ────────────────────────────────────────────────

function parseDiffSummary(result: unknown): NormalizedJobDiffSummaryItem[] | null {
  if (!isPlainObject(result)) {
    return null
  }
  const items = (result as {items?: unknown}).items
  if (!isArray(items)) {
    return null
  }
  const parsed: NormalizedJobDiffSummaryItem[] = []
  for (const item of items) {
    if (!isPlainObject(item)) {
      return null
    }
    const source = item as Record<string, unknown>
    const defCode = typeof source.defCode === 'string' ? trim(source.defCode) : ''
    const rowCount = readNonNegativeInteger(source.rowCount)
    if (defCode === '' || rowCount === null) {
      return null
    }
    parsed.push({defCode, rowCount})
  }
  return parsed
}

interface ParsedDiffRowsPage {
  rows: ConfigStagingRow[]
  page: number
  size: number
  totalElements: number
  totalPages: number
}

function parseDiffRowsPage(result: unknown, fallbackPage: number): ParsedDiffRowsPage | null {
  if (!isPlainObject(result)) {
    return null
  }
  const source = result as Record<string, unknown>
  if (!isArray(source.content) || some(source.content, (item) => !isPlainObject(item))) {
    return null
  }
  const rows = source.content as ConfigStagingRow[]
  const totalElements = readNonNegativeInteger(source.totalElements)
  const totalPages = readNonNegativeInteger(source.totalPages)
  const number = readNonNegativeInteger(source.number)
  const size = readNonNegativeInteger(source.size)
  const numberOfElements = readNonNegativeInteger(source.numberOfElements)
  if (totalElements === null || totalPages === null || number === null || size === null
      || numberOfElements === null
      || typeof source.first !== 'boolean' || typeof source.last !== 'boolean' || typeof source.empty !== 'boolean') {
    return null
  }
  if (size <= 0 || number !== fallbackPage || numberOfElements !== rows.length
      || source.empty !== (rows.length === 0)) {
    return null
  }
  if (!isConsistentPagePosition(number, size, totalElements, totalPages, source.first, source.last)) {
    return null
  }
  if (totalPages > 0 && number >= totalPages) {
    return null
  }
  return {rows, page: number, size, totalElements, totalPages}
}

function updateStagingDetail(defCode: string, state: StagingDetailState): void {
  stagingDetails.value = {...stagingDetails.value, [defCode]: state}
}

function invalidateStagingDetails(): void {
  stagingDetailRequestSeq += 1
  latestStagingDetailRequest.clear()
  stagingDetails.value = {}
}

function resetStagingState(): void {
  stagingSummaryRequestSeq += 1
  stagingSummary.value = []
  stagingSummaryState.value = 'idle'
  stagingSummaryJobKey.value = null
  invalidateStagingDetails()
  stagingLoading.value = false
}

function clearStagingSummaryForError(jobKey: string | null): void {
  stagingSummary.value = []
  stagingSummaryState.value = 'error'
  stagingSummaryJobKey.value = jobKey
  invalidateStagingDetails()
}

async function loadStaging(): Promise<void> {
  const generation = taskGeneration
  const forTask = taskId.value
  const jobId = importJob.value?.id
  const jobKey = jobKeyOfId(jobId)
  if (jobId === undefined || jobKey === null || forTask === null) {
    resetStagingState()
    return
  }
  stagingSummaryRequestSeq += 1
  const seq = stagingSummaryRequestSeq
  const isCurrent = (): boolean =>
      generation === taskGeneration
      && taskId.value === forTask
      && stagingSummaryRequestSeq === seq
      && currentJobKeyOf('import') === jobKey
  stagingLoading.value = true
  stagingSummaryState.value = 'loading'
  stagingSummaryJobKey.value = jobKey
  invalidateStagingDetails()
  try {
    const result = await jobsApi.getDiff(jobId, withTestIdentity())
    if (!isCurrent()) {
      return
    }
    const items = parseDiffSummary(result)
    if (items === null) {
      logCaughtError(new Error('无效的暂存摘要响应'), 'import-wizard:staging-summary')
      clearStagingSummaryForError(jobKey)
      ElMessage.error(t('views.import.msg.stagingLoadFailed'))
      return
    }
    stagingSummary.value = items
    stagingSummaryState.value = 'ready'
    stagingSummaryJobKey.value = jobKey
    invalidateStagingDetails()
  } catch (error) {
    logCaughtError(error, 'import-wizard:staging-summary')
    if (!isCurrent()) {
      return
    }
    clearStagingSummaryForError(jobKey)
    ElMessage.error(userFacingErrorText(error, t('views.import.msg.stagingLoadFailed')))
  } finally {
    if (isCurrent()) {
      stagingLoading.value = false
    }
  }
}

async function loadStagingDetail(defCode: string, page: number): Promise<void> {
  const generation = taskGeneration
  const forTask = taskId.value
  const jobId = importJob.value?.id
  const jobKey = jobKeyOfId(jobId)
  if (jobId === undefined || jobKey === null || forTask === null) {
    return
  }
  const safePage = Math.max(0, Math.floor(page))
  stagingDetailRequestSeq += 1
  const seq = stagingDetailRequestSeq
  latestStagingDetailRequest.set(defCode, seq)
  const isCurrent = (): boolean =>
      generation === taskGeneration
      && taskId.value === forTask
      && currentJobKeyOf('import') === jobKey
      && latestStagingDetailRequest.get(defCode) === seq
  const previous = stagingDetailOf(defCode)
  updateStagingDetail(defCode, {
    rows: previous?.rows ?? [],
    page: safePage,
    size: STAGING_PAGE_SIZE,
    totalElements: previous?.totalElements ?? 0,
    totalPages: previous?.totalPages ?? 0,
    loading: true,
    error: null
  })
  try {
    const result = await jobsApi.getDiffRows(jobId, defCode, safePage, STAGING_PAGE_SIZE, withTestIdentity())
    if (!isCurrent()) {
      return
    }
    const parsed = parseDiffRowsPage(result, safePage)
    if (parsed === null) {
      throw new Error('无效的暂存行明细分页响应')
    }
    updateStagingDetail(defCode, {...parsed, loading: false, error: null})
  } catch (error) {
    logCaughtError(error, 'import-wizard:staging-detail')
    const message = userFacingErrorText(error, t('views.import.detail.loadFailed'))
    if (!isCurrent()) {
      return
    }
    updateStagingDetail(defCode, {
      rows: previous?.rows ?? [],
      page: previous?.page ?? 0,
      size: previous?.size ?? STAGING_PAGE_SIZE,
      totalElements: previous?.totalElements ?? 0,
      totalPages: previous?.totalPages ?? 0,
      loading: false,
      error: message
    })
  }
}

function onDefExpandChange(row: SelectorDefRow, expanded: boolean): void {
  if (!expanded || stepIndex.value !== 3) {
    return
  }
  const existing = stagingDetailOf(row.code)
  if (existing && existing.error === null) {
    return
  }
  void loadStagingDetail(row.code, existing?.page ?? 0)
}

async function onImportModeChange(): Promise<void> {
  if (isInputReadOnly.value) {
    importMode.value = readImportMode(task.value ?? {settingsJson: null}) ?? 'MERGE'
    ElMessage.warning(t('views.import.review.inputLocked'))
    return
  }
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
    const updated = await tasksApi.setImportMode(forTask, requested, withTestIdentity())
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

/** 窗口重新聚焦/页面重新可见时重拉文件清单、任务详情与最新作业并重新评估预检绑定。 */
function onWindowFocus(): void {
  if (taskId.value === null) {
    return
  }
  void refreshBinding(taskGeneration, taskId.value, {refreshTask: true, refreshJobs: true})
}

function onDocumentVisibilityChange(): void {
  if (document.visibilityState !== 'visible') {
    return
  }
  onWindowFocus()
}

/**
 * `import.syncJob`：宿主 `start_precheck` 已受理并创建 PRECHECK 作业（PENDING + createdJobId）。
 *
 * 只交一次“任务号 + 作业号”：本页核对当前绑定任务与代次后读取该作业，复用既有
 * `attachJob` / `beginWatchJob` / `refreshTaskSnapshot` 接线 —— 作业进入本页跟踪面，
 * 步骤据后端原子写入的 currentStep 进入 PRECHECK，由本页自己的 watcher 展示进度（AI 不轮询）。
 * 旧任务作业 / 在途切任务（迟到回包）一律拒绝：不绑定、不刷新、不切步。
 */
function registerImportHandlers(): void {
  registerPageHandler('import.syncJob', async (payload) => {
    const jobId = toTaskIdText(payload.jobId)
    const jobTaskId = toTaskIdText(payload.taskId)
    if (jobId === null || jobTaskId === null) {
      return {ok: false, reason: '未同步：作业号无效'}
    }
    if (taskId.value === null || taskId.value !== jobTaskId) {
      return {
        ok: false,
        reason: `未同步：该作业属于任务 #${jobTaskId}，当前导入向导绑定的是任务 #${taskId.value ?? '（无）'}`
      }
    }
    const generation = taskGeneration
    let job: Job
    try {
      job = await jobsApi.getJob(jobId, withTestIdentity())
    } catch (error) {
      const reason = userFacingErrorText(error, t('views.import.msg.jobsListLoadFailed'))
      return {ok: false, reason: `未同步：读取预检作业 #${jobId} 失败（${reason}）`}
    }
    if (generation !== taskGeneration || taskId.value !== jobTaskId) {
      return {ok: false, reason: '未同步：任务已切换或作业未绑定到当前导入向导'}
    }
    if (String(job.taskId) !== jobTaskId || job.jobType !== 'PRECHECK') {
      return {ok: false, reason: `未同步：作业 #${jobId} 不是当前导入任务 #${jobTaskId} 的预检作业`}
    }
    // attachJob 内部已对运行中作业复用既有 beginWatchJob 登记 watcher；此处不再重复登记，
    // 否则同一作业会连续建两次 watcher（旧柄被回收又新建）。
    await attachJob('check', job, generation)
    if (generation !== taskGeneration || taskId.value !== jobTaskId) {
      return {ok: false, reason: '未同步：任务已切换或作业未绑定到当前导入向导'}
    }
    const stepSync = await refreshTaskSnapshot(generation, jobTaskId)
    if (generation !== taskGeneration || taskId.value !== jobTaskId) {
      return {ok: false, reason: '未同步：任务已切换或作业未绑定到当前导入向导'}
    }
    if (stepSync === 'unconfirmed' || stepIndex.value !== STEP_KEYS.indexOf('PRECHECK')) {
      return {ok: false, reason: `预检作业 #${jobId} 已绑定，但页面步骤未能按任务详情进入预检查`}
    }
    return `已同步预检作业 #${jobId}（${job.status}）到导入向导，页面已进入预检查步骤`
  })
}

onMounted(async () => {
  // 先声明纯页面身份：任务未读取成功前不得把 URL/上一页的任务当成当前任务。
  // 任务读取成功由 applyImportTaskState 再声明完整导入上下文（taskType+step+taskId）。
  workspace.enterPage({pageId: 'import', page: 'import', taskType: null, step: null, taskId: null})
  registerImportHandlers()
  disposeIdentityChange = onTestIdentityChange((identity) => {
    currentIdentity.value = identity
    if (selectedReviewerId.value !== '' && selectedReviewerId.value === identity.userId) {
      selectedReviewerId.value = ''
      reviewerError.value = ''
    }
  })
  window.addEventListener('focus', onWindowFocus)
  document.addEventListener('visibilitychange', onDocumentVisibilityChange)
  await Promise.all([canLoadDefinitions(), loadTask()])
})

onBeforeUnmount(() => {
  window.removeEventListener('focus', onWindowFocus)
  document.removeEventListener('visibilitychange', onDocumentVisibilityChange)
  unregisterPageHandler('import.syncJob')
  disposeIdentityChange?.()
  disposeIdentityChange = null
  // 卸载/结束：释放全部在途订阅（原 registry.disposeAll 语义；dispose 会经 onDisposed 摘柄，
  // 先拷贝再迭代避免遍历中改表）
  for (const dispose of [...jobWatchDisposes.values()]) {
    dispose()
  }
  jobWatchDisposes.clear()
  jobWatchIds.clear()
})

// ── 任务绑定 ──────────────────────────────────────────────────────────────────

/**
 * 回到纯 import 页面身份：递增代次并清空任务作用域 → 清本地绑定 → 声明纯页面上下文。
 *
 * <p>任务读取失败、路由 query 清空都走这里；`taskGeneration` 自增使在途详情/清单的迟到响应失效。
 * 未保存的 Excel 编辑由独立编辑页按 UPLOAD 结算，本页没有跨任务的编辑脏区需要结算。
 */
function isPureImportReset(): void {
  resetTaskScopedState()
  taskId.value = null
  task.value = null
  workspace.enterPage({pageId: 'import', page: 'import', taskType: null, step: null, taskId: null})
}

/**
 * 绑定任务（**唯一**的改绑入口）：换代次 → 复位页面态 → 声明纯 import → 拉详情/清单/作业。
 *
 * 路由换任务、新建任务两条入口都走这里。
 *
 * <p>绑定口径：这里**不**提前把目标 id 写进工作区；只有 `loadTask` 成功应用有效 IMPORT 详情后
 * 才由 `applyImportTaskState` 绑定。详情未回来/读取失败期间，工作区保持纯 import 页面身份。
 */
async function canBindTask(id: string): Promise<void> {
  // 换任务 = 新一代：旧任务的载入态/选择集/作业跟踪一律作废（否则 A 的选择集或字节会写进 B）
  resetTaskScopedState()
  // 定义列表为空（首轮加载失败）时在换任务时补一次，避免新任务永远没有可选项
  if (isEmpty(defs.value)) {
    void canLoadDefinitions()
  }
  taskId.value = id
  // 详情回来前只声明纯 import 身份：不提前绑定目标任务（防止无效任务/迟到响应污染工作区）
  workspace.enterPage({pageId: 'import', page: 'import', taskType: null, step: null, taskId: null})
  await loadTask()
}

async function createAndBindTask(): Promise<void> {
  creatingTask.value = true
  try {
    const created = await taskStore.createTask('IMPORT', t('views.tasks.autoName', {
      type: t('views.tasks.importType'),
      // 自动名的时间戳跟随当前 locale（写死 zh-CN 会让 en 界面出中文格式）
      time: new Date().toLocaleString(locale.value)
    }), withTestIdentity())
    if (!created || created.id === undefined) {
      ElMessage.error(taskStore.actionError ?? t('views.import.msg.taskCreateFailed'))
      return
    }
    await canBindTask(String(created.id))
    await router.replace({name: 'import-wizard', query: {taskId: String(created.id)}})
    ElMessage.success(t('views.import.msg.taskCreated', {id: created.id}))
  } finally {
    creatingTask.value = false
  }
}

// 勾选变化：只收敛进工作区；Excel 编辑已移至独立编辑页，本页不再挂载/结算内嵌编辑区。
watch(selectedDefs, () => {
  syncSelectedDefsToWorkspace()
})

// 弹窗关闭（取消按钮、右上角关闭、遮罩/成功后关闭统一走 v-model）即让在途候选人请求失效。
watch(reviewDialogVisible, (visible) => {
  if (!visible) {
    invalidateReviewerRequests()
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
        if (taskId.value === null) {
          workspace.enterPage({pageId: 'import', page: 'import', taskType: null, step: null, taskId: null})
          return
        }
        isPureImportReset()
        return
      }
      if (id === taskId.value) {
        return
      }
      await canBindTask(id)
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
