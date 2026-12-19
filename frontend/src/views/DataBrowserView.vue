<template>
  <div>
    <div class="flex justify-between items-center mb-4">
      <div>
        <h2 class="m-0 text-xl text-[#303133]">{{ t('views.data.title') }}</h2>
        <div class="mt-1 text-[13px] text-[#909399]">
          {{ t('views.data.subtitle') }}
        </div>
      </div>
      <div>
        <el-button :icon="Refresh" circle :title="t('views.data.refresh')" @click="reload"/>
        <el-button @click="resetAll">{{ t('views.data.resetFilters') }}</el-button>
      </div>
    </div>

    <el-card shadow="never" class="mb-3">
      <div class="flex items-center gap-2 mb-3">
        <el-select v-model="defCode" :placeholder="t('views.data.selectDefinition')" class="w-[260px]"
                   @change="onDefChange">
          <el-option
              v-for="item in defs"
              :key="item.code"
              :label="`${item.name}（${item.code}）`"
              :value="item.code"
          />
        </el-select>
        <el-select v-model="scopeType" :placeholder="t('views.data.scopePlaceholder')" clearable class="w-[240px]">
          <el-option :label="t('views.data.global')" value="GLOBAL"/>
          <el-option :label="t('views.data.country')" value="COUNTRY"/>
          <el-option :label="t('views.data.taxUnit')" value="TAX_UNIT"/>
        </el-select>
        <el-input
            v-if="scopeType === 'COUNTRY'"
            v-model="scopeKey"
            :placeholder="t('views.data.countryShort')"
            clearable
            class="w-[200px]"
        />
        <el-input
            v-else-if="scopeType === 'TAX_UNIT'"
            v-model="scopeKey"
            :placeholder="t('views.data.taxUnitShort')"
            clearable
            class="w-[220px]"
        />
        <el-button type="primary" :loading="loading" @click="reloadData">{{ t('views.data.search') }}</el-button>
      </div>

      <ConditionForm
          v-if="currentDef"
          :fields="currentDef.fields ?? []"
          :model-value="draftModel"
          :hint="t('views.data.hint')"
          @update:model-value="onModelChange"
      />
      <el-empty v-else :description="t('views.data.emptyPick')" :image-size="60"/>
    </el-card>

    <el-alert
        v-if="conditionOutcome.status !== 'invalid'"
        type="info"
        :closable="false"
        show-icon
        class="mb-3"
        :title="t('views.data.scopeHint')"
        :description="browserNote"
    />

    <div
        v-if="!isEmpty(conditionIssues)"
        role="alert"
        aria-live="polite"
        class="mb-3 rounded-[6px] border border-[#f56c6c] bg-[#fef0f0] px-3 py-2 text-xs leading-5 text-[#f56c6c]"
        data-testid="data-condition-issues"
    >
      <div class="font-semibold">{{ t('conditions.issues.title') }}</div>
      <ul class="mt-1 list-disc pl-4">
        <li v-for="issue in conditionIssues" :key="`${issue.fieldCode}:${issue.code}`">{{ inputIssueText(issue) }}</li>
      </ul>
    </div>

    <el-table v-loading="loading" :data="rows" border>
      <el-table-column type="expand">
        <template #default="{ row }: { row: ConfigDataRow }">
          <el-descriptions :column="2" border size="small" class="my-1 mx-4">
            <el-descriptions-item :label="t('views.data.rowKey')">{{ row.rowKey }}</el-descriptions-item>
            <el-descriptions-item :label="t('views.data.scope')">{{ scopeTypeLabel(row.scopeType) }} / {{ row.scopeKey
              || '—' }}
            </el-descriptions-item>
            <el-descriptions-item :label="t('views.data.version')">{{ row.version ?? '—' }}</el-descriptions-item>
            <el-descriptions-item :label="t('views.data.updatedAt')">{{ formatDateTime(row.updatedAt) }}
            </el-descriptions-item>
            <el-descriptions-item
                v-for="field in currentFields"
                :key="field.code"
                :label="field.label"
            >
              {{ displayFieldValue(field, parseRowData(row)[field.code]) }}
            </el-descriptions-item>
          </el-descriptions>
        </template>
      </el-table-column>
      <el-table-column prop="rowKey" :label="t('views.data.rowKey')" width="160"/>
      <el-table-column
          v-if="scopeType !== 'GLOBAL'"
          :label="t('views.data.scope')"
          width="160"
      >
        <template #default="{ row }: { row: ConfigDataRow }">{{ scopeTypeLabel(row.scopeType) }} / {{ row.scopeKey ||
          '—' }}
        </template>
      </el-table-column>
      <el-table-column
          v-for="field in currentFields"
          :key="field.code"
          :label="field.label"
          min-width="120"
          show-overflow-tooltip
      >
        <template #default="{ row }: { row: ConfigDataRow }">
          <el-tag v-if="field.fieldType === 'BOOLEAN'" size="small"
                  :type="parseRowData(row)[field.code] === 'true' ? 'success' : 'info'">
            {{ displayFieldValue(field, parseRowData(row)[field.code]) }}
          </el-tag>
          <span v-else>{{ displayFieldValue(field, parseRowData(row)[field.code]) }}</span>
        </template>
      </el-table-column>
      <el-table-column prop="version" :label="t('views.data.version')" width="80"/>
      <el-table-column :label="t('views.data.updatedAt')" width="170">
        <template #default="{ row }: { row: ConfigDataRow }">{{ formatDateTime(row.updatedAt) }}</template>
      </el-table-column>
      <template #empty>
        <el-empty :description="defCode ? t('views.data.emptyScope') : t('views.data.emptyPick')"/>
      </template>
    </el-table>

    <div class="flex justify-end mt-3">
      <el-pagination
          layout="total, sizes, prev, pager, next"
          :total="total"
          :current-page="page + 1"
          :page-size="size"
          :page-sizes="[20, 50, 100]"
          @current-change="onPageChange"
          @size-change="onSizeChange"
      />
    </div>
  </div>
</template>

<script setup lang="ts">
import {useI18n} from 'vue-i18n'
/**
 * 数据浏览页（五页之⑤，FR-1.1：按定义 + 范围 + 字段级条件查询）。
 *
 * 口径（S4.4c 修正：后端 P2 已给列表端点补 `conditions` 入参）：
 * - **范围过滤与字段级条件**都是服务端口径（`scopeType`/`scopeKey`/`conditions` 三个后端入参），
 *   分页由后端做，`total` 即命中总数 —— 前端不再做任何"只筛当前页"的镜像求值；
 * - 行数据来自 `dataJson` 字符串，渲染时按定义字段做中文标签转换（ENUM/BOOLEAN）。
 */
import {computed, onMounted, ref} from 'vue'
import {find, head, isEmpty, isSafeInteger, isString} from 'lodash'
import {useRoute} from 'vue-router'
import {ElMessage} from 'element-plus'
import {Refresh} from '@element-plus/icons-vue'
import ConditionForm from '@/components/wizard/ConditionForm.vue'
import {dataApi} from '@/api/data'
import {definitionsApi} from '@/api/definitions'
import {useWorkspaceStore} from '@/stores/workspace'
import {userFacingErrorText} from '@/utils/ui-error'
import {withTestIdentity} from '@/utils/test-identity'
import {
  buildConditionOutcome,
  conditionSummaryText,
  conditionSummaryView,
  displayFieldValue,
  emptyDraftModel,
  stringifyCondition,
  type ConditionDraftModel,
  type ConditionInputIssue
} from '@/types/condition'
import {parseRowData, type ConfigDataRow, type DataQuery, type ScopeType} from '@/types/data'
import type {ConfigDefinition, ConfigField} from '@/types/definition'
import {formatDateTime} from '@/utils/format'

const {t} = useI18n()

const route = useRoute()
const workspace = useWorkspaceStore()

const defs = ref<ConfigDefinition[]>([])
const defCode = ref('')
const draftModel = ref<ConditionDraftModel>(emptyDraftModel())

const scopeType = ref<ScopeType | ''>('')
const scopeKey = ref('')

const rows = ref<ConfigDataRow[]>([])
const total = ref(0)
const page = ref(0)
// 默认页大小 20。依据 = 业界依据 §8「分页大小主流默认」：GitHub 默认 30/上限 100、Stripe 默认 10/上限 100，
// 内网小数据量场景推荐"默认 20，可选 20/50/100"；与后端 DataController 的缺省页大小同值
// （前后端统一为 20）。
// 改本值须连带改后端 DataController 的 defaultValue 与上方 :page-sizes 选项表。
const size = ref(20)
const loading = ref(false)

const currentDef = computed(() => find(defs.value, (item) => item.code === defCode.value) ?? null)
const currentFields = computed<readonly ConfigField[]>(() => currentDef.value?.fields ?? [])

const conditionOutcome = computed(() => buildConditionOutcome(draftModel.value))

const conditionIssues = computed<readonly ConditionInputIssue[]>(() =>
  conditionOutcome.value.status === 'invalid' ? conditionOutcome.value.issues : []
)

const browserNote = computed(() => {
  const outcome = conditionOutcome.value
  if (outcome.status === 'invalid') {
    return ''
  }
  if (outcome.status === 'cleared') {
    return t('views.data.conditionNone')
  }
  return t('views.data.conditionApplied', {
    summary: conditionSummaryText(conditionSummaryView(outcome.condition), t),
    total: total.value
  })
})

function scopeTypeLabel(scopeType: ScopeType | string): string {
  switch (scopeType) {
    case 'GLOBAL':
      return t('views.data.global')
    case 'COUNTRY':
      return t('views.data.country')
    case 'TAX_UNIT':
      return t('views.data.taxUnit')
    default:
      return t('ai.value.unknown')
  }
}

/** 非法条件输入的成文；词条 `conditions.issues.*` 由 B11 locale 同集成提供，不显示技术码。 */
function inputIssueText(issue: ConditionInputIssue): string {
  const field = find(currentFields.value, (item) => item.code === issue.fieldCode)?.label ?? issue.fieldCode
  const key = issue.code === 'EMPTY_IN' ? 'conditions.issues.emptyIn' : 'conditions.issues.emptyValue'
  return t(key, {field})
}

function onModelChange(value: ConditionDraftModel): void {
  draftModel.value = value
}

async function fetchDefinitions(): Promise<ConfigDefinition[] | null> {
  try {
    return await definitionsApi.listDefinitions({}, withTestIdentity())
  } catch (error) {
    ElMessage.error(userFacingErrorText(error, t('views.data.msg.defsLoadFailed')))
    return null
  }
}

/** 选中定义后重置范围/条件/分页（不触发请求，由调用方决定拉列表还是只拉数据）。 */
function applyDefSelection(code: string): void {
  const def = defs.value.find((item) => item.code === code)
  scopeType.value = def ? (def.level as ScopeType) : ''
  scopeKey.value = ''
  draftModel.value = emptyDraftModel()
  page.value = 0
  // 页面级上下文「声明即全集」。数据页只拥有「正在浏览哪个定义」（selectedDefs），
  // 任务态（taskId / taskStatus / step / 查询条件 / 导入模式）显式声明为中性值 ——
  // 从向导点进数据页时，残留的任务上下文会让后端按 task:* 披露工具、还会让只读守卫误拒写事件。
  workspace.enterPage({
    pageId: 'data',
    page: 'data',
    taskType: null,
    step: null,
    taskId: null,
    taskStatus: null,
    selectedDefs: code ? [code] : [],
    importMode: null
  })
}

function onDefChange(code: string): void {
  applyDefSelection(code)
  void loadData()
}

/**
 * 数据列表拉取的序号（last-wins）：翻页/改条件/换定义都可能并发。
 *
 * 没有序号时"谁后回来谁写" —— 快速翻页后把旧页的行贴到新页码下，是本页最容易出现的
 * 错配（行数与 total 对不上，用户以为数据错了）。只让最新一次请求写 rows/total。
 */
let loadSeq = 0

async function loadData(): Promise<void> {
  if (!defCode.value) {
    return
  }
  const outcome = buildConditionOutcome(draftModel.value)
  if (outcome.status === 'invalid') {
    // 非法空输入不得发查询：使旧在途请求失效并收口 loading，保留用户草案与既有行。
    loadSeq += 1
    loading.value = false
    return
  }
  const seq = ++loadSeq
  const forDef = defCode.value
  loading.value = true
  try {
    const params: DataQuery = {
      page: page.value,
      size: size.value
    }
    if (scopeType.value) {
      params.scopeType = scopeType.value
    }
    if (scopeKey.value) {
      params.scopeKey = scopeKey.value
    }
    if (outcome.status === 'ok') {
      params.conditions = stringifyCondition(outcome.condition)
    }
    const result = await dataApi.listData(forDef, params, withTestIdentity())
    if (seq !== loadSeq) {
      return
    }
    rows.value = result.content ?? []
    const totalElements = Number(result.totalElements)
    total.value = isSafeInteger(totalElements) && totalElements >= 0 ? totalElements : 0
  } catch (error) {
    if (seq !== loadSeq) {
      return
    }
    ElMessage.error(userFacingErrorText(error, t('views.data.msg.dataLoadFailed')))
  } finally {
    if (seq === loadSeq) {
      loading.value = false
    }
  }
}

/**
 * 重拉定义列表：当前 defCode 仍有效时**不动**范围/条件/页码（查询/刷新共用）；
 * 只有失效或未选时才按 route/首项初始化。失败直接返回，不回退任何用户状态。
 */
async function refreshDefinitions(): Promise<void> {
  const list = await fetchDefinitions()
  if (!list) {
    return
  }
  defs.value = list
  if (defCode.value && list.some((item) => item.code === defCode.value)) {
    return
  }
  const queryDef = isString(route.query.defCode) ? route.query.defCode : ''
  const next = queryDef || head(list)?.code || ''
  defCode.value = next
  applyDefSelection(next)
}

/** 只按当前筛选拉数据（不重拉定义、不隐式重置页码）。 */
async function reloadData(): Promise<void> {
  if (defCode.value) {
    await loadData()
  }
}

/** 右上「刷新」：补拉定义 + 按当前筛选重拉数据。 */
async function reload(): Promise<void> {
  await refreshDefinitions()
  await reloadData()
}

function resetAll(): void {
  draftModel.value = emptyDraftModel()
  scopeKey.value = ''
  page.value = 0
  void reloadData()
}

function onPageChange(next: number): void {
  page.value = next - 1
  void loadData()
}

function onSizeChange(next: number): void {
  size.value = next
  page.value = 0
  void loadData()
}

onMounted(async () => {
  // 进页即复位页面级上下文（未声明的一律回中性值）。定义选中集由 refreshDefinitions →
  // applyDefSelection 随后声明（数据页拥有「正在浏览哪个定义」这一项），此处不预置。
  workspace.enterPage({
    pageId: 'data',
    page: 'data',
    taskType: null,
    step: null,
    taskId: null,
    taskStatus: null,
    selectedDefs: [],
    importMode: null
  })
  await reload()
})
</script>
