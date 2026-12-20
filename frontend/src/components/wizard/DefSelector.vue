<template>
  <div>
    <div v-if="props.showFilters" class="flex gap-3 mb-2.5">
      <el-radio-group v-model="levelFilter" size="small" :disabled="isSelectionDisabled()">
        <el-radio-button
            v-for="level in LEVEL_FILTERS"
            :key="level.value"
            :value="level.value"
            v-bind="aiAttrs(`level.${level.value || 'all'}`, {
            role: 'radio',
            'aria-checked': levelFilter === level.value ? 'true' : 'false',
            'data-ai-risk': 'mutate-local',
            'data-ai-verbs': 'click,highlight',
            'data-ai-label': level.label
          })"
        >{{ level.label }}
        </el-radio-button>
      </el-radio-group>
      <el-input
          v-model="keyword"
          size="small"
          :placeholder="t('wizard.defs.searchPlaceholder')"
          clearable
          class="w-[220px]"
          :disabled="isSelectionDisabled()"
          v-bind="aiAttrs('search', {
          'data-ai-fill': 'allow',
          'data-ai-risk': 'mutate-local',
          'data-ai-verbs': 'fill,highlight,scroll',
          'data-ai-label': '搜索配置项'
        })"
      />
    </div>
    <el-table
        v-loading="loading"
        :data="filteredDefs"
        size="small"
        border
        :height="height"
        @expand-change="onExpandChange"
    >
      <el-table-column v-if="props.showExpand" type="expand" width="48">
        <template #default="{ row }">
          <slot name="expand" :row="row"/>
        </template>
      </el-table-column>
      <el-table-column width="48">
        <template #header>
          <el-checkbox
              :model-value="isAllVisibleSelected"
              :indeterminate="isPartiallyVisibleSelected"
              :disabled="isSelectionDisabled() || isEmpty(filteredDefs)"
              :aria-label="t('wizard.defs.selectAllAria')"
              @change="toggleAllVisible"
          />
        </template>
        <template #default="{ row }">
          <el-checkbox
              :model-value="isSelected(row)"
              :disabled="isSelectionDisabled()"
              :aria-label="t('wizard.defs.selectAria', { name: row.name, code: row.code })"
              v-bind="aiAttrs(row.code, {
              role: 'checkbox',
              'aria-checked': isSelected(row) ? 'true' : 'false',
              'data-ai-risk': 'mutate-local',
              'data-ai-verbs': 'click,highlight',
              'data-ai-label': `${row.name}（${row.code}）`
            })"
              @change="toggleRow(row)"
          />
        </template>
      </el-table-column>
      <el-table-column v-if="props.showIndex" type="index" :label="t('wizard.defs.index')" width="64"/>
      <el-table-column prop="code" :label="t('wizard.defs.code')" width="160"/>
      <el-table-column prop="name" :label="t('wizard.defs.name')" min-width="140"/>
      <el-table-column v-if="hasLevel" :label="t('wizard.defs.level')" width="90">
        <template #default="{ row }">
          <el-tag size="small" :type="levelType(row.level)">{{ levelLabel(row.level) }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column v-if="props.showMeta" :label="t('wizard.defs.fieldCount')" width="90">
        <template #default="{ row }">{{ size(row.fields) }}</template>
      </el-table-column>
      <el-table-column v-if="props.showMeta" :label="t('wizard.defs.dependencies')" min-width="140">
        <template #default="{ row }">
          <span v-if="!isEmpty(dependenciesOf(row))">{{ join(dependenciesOf(row), ', ') }}</span>
          <span v-else class="text-[#c0c4cc]">{{ t('wizard.defs.none') }}</span>
        </template>
      </el-table-column>
      <el-table-column v-if="hasDescription" prop="description" :label="t('wizard.defs.description')" min-width="160" show-overflow-tooltip/>
      <el-table-column v-if="props.showStatus" :label="props.statusLabel" min-width="180">
        <template #default="{ row }">
          <slot name="status" :row="row"/>
        </template>
      </el-table-column>
      <el-table-column v-if="props.showEditAction" :label="t('views.import.actions')" width="90">
        <template #default="{ row }">
          <el-button
              link
              type="primary"
              size="small"
              class="def-edit-action"
              :data-def-code="row.code"
              :disabled="isEditDisabled() || !isSelected(row)"
              :aria-label="t('views.import.editAria', {name: row.name, code: row.code})"
              @click="openEdit(row)"
          >{{ t('views.import.edit') }}</el-button>
        </template>
      </el-table-column>
      <template #empty>
        <el-empty :description="t('wizard.defs.empty')" :image-size="60"/>
      </template>
    </el-table>
  </div>
</template>

<script setup lang="ts">
import {useI18n} from 'vue-i18n'
/**
 * 配置项选择器：导出/导入向导第 1 步与 AI 选择卡的 `defCodes` 字段共用。
 *
 * 依赖列的来源：`ConfigDefinition.fields` 里 fieldType=REFERENCE 的 refDefCode
 * （后端依赖顺序由 DependencyResolver 按同一份字段定义推导，前端只做展示）。
 * 勾选语义：筛选隐藏的行**保留**已选状态（导出/导入的选中集不因筛选而丢）。
 *
 * AI 标注（visop 批 B）：传入 `aiRefPrefix`（区域 id）时，搜索框 / 层级单选 / 行勾选框
 * 带 `data-ai-*`；行勾选框与表头全选由本组件渲染，选中集以 `modelValue` 为权威。
 *
 * 共享配置项表格扩展：`showStatus` 渲染 `#status` 作用域插槽列，`showExpand` 渲染 `#expand`
 * 展开行并向外发出 `expand-change`；`selectionDisabled` 仅关闭筛选/勾选，`editDisabled` 仅关闭编辑。
 */
import {computed, nextTick, ref, watch} from 'vue'
import {includes, isObjectLike, isEmpty, join, size, some, toLower, trim} from 'lodash'
import type {ConfigLevel, SelectorDefRow} from '@/types/definition'

const {t} = useI18n()

const props = withDefaults(
    defineProps<{
      defs: readonly SelectorDefRow[]
      /** 已选配置项编码（v-model） */
      modelValue: readonly string[]
      loading?: boolean
      height?: string | number
      /** 只读态：禁止改选、筛选与编辑（只读查看用） */
      disabled?: boolean
      /** 仅禁止改选与筛选（不关闭编辑操作） */
      selectionDisabled?: boolean
      /** 仅禁止行内编辑入口（不关闭筛选与勾选） */
      editDisabled?: boolean
      /** 状态列（由宿主通过 `#status` 插槽渲染） */
      showStatus?: boolean
      statusLabel?: string
      /** 展开列（由宿主通过 `#expand` 插槽渲染，并通过 `expand-change` 感知展开） */
      showExpand?: boolean
      /**
       * AI 标注前缀（形如 `export.selectDefs`）：给出时本组件的搜索框 / 层级单选 /
       * 行勾选框才带 `data-ai-*`，缺省不标注（数据浏览等未扩面用途零变化）。
       */
      aiRefPrefix?: string
      /** 字段数与依赖两列（导入默认展示；AI 选择卡与人工导出隐藏）。 */
      showMeta?: boolean
      /** 序号列（AI 选择卡展示；人工导入/导出默认不展示）。 */
      showIndex?: boolean
      /**
       * 层级按钮组与搜索框（人工导入/导出默认展示；AI 选择卡只保留表格，DOM 不渲染工具条）。
       */
      showFilters?: boolean
      /** 操作列（行内编辑入口；仅导入向导启用，其他使用方默认不渲染该列）。 */
      showEditAction?: boolean
    }>(),
    {
      loading: false,
      height: 380,
      disabled: false,
      selectionDisabled: false,
      editDisabled: false,
      showStatus: false,
      statusLabel: '',
      showExpand: false,
      aiRefPrefix: '',
      showMeta: true,
      showIndex: false,
      showFilters: true,
      showEditAction: false
    }
)

const emit = defineEmits<{
  (event: 'update:modelValue', value: string[]): void
  (event: 'edit', code: string): void
  (event: 'expand-change', row: SelectorDefRow, expanded: boolean): void
}>()

const LEVEL_FILTERS = computed<ReadonlyArray<{ value: '' | ConfigLevel; label: string }>>(() => [
  {value: '', label: t('views.definitions.allLevels')},
  {value: 'GLOBAL', label: t('views.definitions.global')},
  {value: 'COUNTRY', label: t('views.definitions.country')},
  {value: 'TAX_UNIT', label: t('views.definitions.tax_unit')}
])

/**
 * 标注属性（设计稿 §3.4.2）：`data-ai-ref` 是唯一「可被看见」的钥匙，
 * 因此未给前缀时**一个属性都不挂**（不留半套标注）。
 */
function aiAttrs(suffix: string, extra: Record<string, string> = {}): Record<string, string> {
  if (!props.aiRefPrefix) {
    return {}
  }
  // 只读态：el-checkbox / el-radio-button 的 root 是 label，原生 disabled 落在内层 input 上，
  // 快照的 state 推导读不到 ⇒ 补 aria-disabled（否则禁用控件会被显示成 enabled）。
  const attrs: Record<string, string> = isSelectionDisabled() ? {'aria-disabled': 'true', ...extra} : {...extra}
  attrs['data-ai-ref'] = `${props.aiRefPrefix}.${suffix}`
  return attrs
}

const levelFilter = ref<'' | ConfigLevel>('')
const keyword = ref('')

/**
 * 同一渲染周期内连续勾选的本地事实：多次 change 先累积在这里，
 * 父组件采纳新的 `modelValue` 前用于同 tick 连续选择；当前渲染周期结束后清空，
 * 若父级未采纳则自然回滚到 `props.modelValue`。`props` 始终是最终权威。
 */
const pendingSelection = ref<readonly string[] | null>(null)

const effectiveSelection = computed<readonly string[]>(() => pendingSelection.value ?? props.modelValue)

watch(() => props.modelValue, () => {
  pendingSelection.value = null
})

/** 当前渲染周期结束后丢弃 pending：父级采纳时 props 已是新值，拒绝时回滚到原 props。 */
function clearPendingAfterRender(): void {
  void nextTick(() => {
    pendingSelection.value = null
  })
}

const selectedSet = computed(() => new Set(effectiveSelection.value))

/** 行里没有层级/描述（AI 只读卡由 options 派生）⇒ 隐藏对应列，不补假值。 */
const hasLevel = computed(() => props.defs.some((def) => def.level !== undefined))
const hasDescription = computed(() => props.defs.some((def) => !isEmpty(def.description)))


function isSelected(row: SelectorDefRow): boolean {
  return selectedSet.value.has(row.code)
}

function isSelectionDisabled(): boolean {
  return props.disabled || props.selectionDisabled
}

function isEditDisabled(): boolean {
  return props.disabled || props.editDisabled
}

const filteredDefs = computed(() => {
  const kw = toLower(trim(keyword.value))
  return props.defs.filter((item) => {
    if (levelFilter.value && item.level !== levelFilter.value) {
      return false
    }
    if (kw && !includes(toLower(item.code), kw) && !includes(toLower(item.name), kw)
        && !includes(toLower(item.keyword ?? ''), kw)) {
      return false
    }
    return true
  })
})

const visibleCodes = computed(() => filteredDefs.value.map((item) => item.code))

const isAllVisibleSelected = computed(() => !isEmpty(visibleCodes.value)
    && visibleCodes.value.every((code) => selectedSet.value.has(code)))

const isPartiallyVisibleSelected = computed(() => {
  const selected = size(visibleCodes.value.filter((code) => selectedSet.value.has(code)))
  return selected > 0 && selected < size(visibleCodes.value)
})

/**
 * 行勾选框：选中集由 `effectiveSelection` 决定（同 tick 内先读待落盘的
 * `pendingSelection`），筛选隐藏的行保留原状态。
 */
function toggleRow(row: SelectorDefRow): void {
  if (isSelectionDisabled()) {
    return
  }
  const current = effectiveSelection.value
  const next = current.includes(row.code)
      ? current.filter((code) => code !== row.code)
      : [...current, row.code]
  pendingSelection.value = next
  emit('update:modelValue', next)
  clearPendingAfterRender()
}

/** 表头全选：只作用于当前可见行；隐藏行保留原状态。 */
function toggleAllVisible(): void {
  if (isSelectionDisabled()) {
    return
  }
  const visible = new Set(visibleCodes.value)
  const kept = effectiveSelection.value.filter((code) => !visible.has(code))
  const next = isAllVisibleSelected.value ? kept : [...kept, ...visibleCodes.value]
  pendingSelection.value = next
  emit('update:modelValue', next)
  clearPendingAfterRender()
}

/** 行内编辑：仅在已选中且非禁用时发出，由宿主页面按任务/配置打开独立编辑页。 */
function openEdit(row: SelectorDefRow): void {
  if (isEditDisabled() || !isSelected(row)) {
    return
  }
  emit('edit', row.code)
}

function onExpandChange(row: SelectorDefRow, expandedRows: unknown): void {
  const expanded = Array.isArray(expandedRows)
      ? some(expandedRows, (item) => item === row
          || (isObjectLike(item) && (item as SelectorDefRow).code === row.code))
      : Boolean(expandedRows)
  emit('expand-change', row, expanded)
}

/** 依赖：REFERENCE 字段引用的配置编码（去重、排除自身） */
function dependenciesOf(def: SelectorDefRow): string[] {
  const codes = new Set<string>()
  if (def.deps && def.deps !== def.code) {
    codes.add(def.deps)
  }
  for (const field of def.fields ?? []) {
    if (field.fieldType === 'REFERENCE' && field.refDefCode && field.refDefCode !== def.code) {
      codes.add(field.refDefCode)
    }
  }
  return [...codes]
}

function levelType(level?: ConfigLevel): 'success' | 'warning' | 'primary' | 'info' {
  return level === 'GLOBAL' ? 'success' : level === 'COUNTRY' ? 'warning' : 'primary'
}

function levelLabel(level?: ConfigLevel): string {
  return level ? t(`views.definitions.${toLower(level)}`) : ''
}
</script>
