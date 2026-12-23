<template>
  <div class="relative w-full">
    <div
      ref="host"
      class="w-full border border-solid border-[#e4e7ed] rounded overflow-hidden"
      :style="{ height }"
    />
    <div
      v-if="engineState !== 'ready'"
      class="absolute inset-0 flex items-center justify-center bg-white/85 text-[13px] text-[#909399]"
    >
      <span v-if="engineState === 'loading'">{{ t('sheet.engineLoading') }}</span>
      <div v-else class="flex flex-col items-center gap-2">
        <span class="text-[#f56c6c]">{{ engineError }}</span>
        <el-button size="small" data-testid="spread-engine-retry" @click="retryEngine">{{ t('sheet.engineRetry') }}</el-button>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { useI18n } from 'vue-i18n'
/**
 * SpreadJS 表格宿主（向导在线编辑基座）。
 *
 * 懒加载（裁决⑥）：SpreadJS 运行时**不**在模块顶层 import，而是经 `utils/spreadjs`
 * 动态加载 —— 路由 chunk 与首屏 chunk 都不背这 4.7MB。首次真正需要渲染表格时才拉取，
 * 期间显示"表格引擎加载中"。
 *
 * 职责边界（与后端 ExcelReader 对齐）：
 * - 视口第 0 行写表头、数据从第 1 行开始（`utils/excel.ts` 口径）——ExcelIO **不**导出
 *   colHeader 区域，后端又按表头认列，故表头必须是真实单元格（此处与 kimi 蓝本把表头
 *   写进列头区的做法不同，以适配后端 ExcelIO/ExcelReader 往返）；
 * - 动态校验器（ENUM 下拉/数值/日期/布尔）由 `applyColumnsToSheet` 挂到整列；
 * - 上传的 xlsx 用 ExcelIO 打开后按表头映射回字段行，读回用 `readRows`。
 *
 * 就绪等待契约（B-07）：`readyPromise` 在**成功 / 加载失败 / 超时 / 卸载**四条路径上都结算，
 * 调用方不会无限悬挂；失败时 `loadFromJson` 抛出可展示的错误文本（含引擎失败原文）。
 * 失败态提供「重新加载表格」重试（重跑 `loadSpreadCore`），旧一轮晚到结果由代数闸丢弃。
 */
import { onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { debounce, head, isEmpty, size, sortBy } from 'lodash'
import type GC from '@grapecity/spread-sheets'
import {
  applyColumnsToSheet,
  blobToWorkbookJson,
  buildRowsXlsxBlob,
  findDataSheet,
  META_SHEET_NAME,
  readRows,
  setRows,
  validateRows,
  type ExcelRowIssue,
  type SpreadWorksheet
} from '@/utils/excel'
import { loadSpreadCore, type SpreadSheets } from '@/utils/spreadjs'
import { userFacingErrorText } from '@/utils/ui-error'
import { logCaughtError } from '@/utils/log-caught-error'
import { isRegisteredDataSheetEntry } from '@/utils/excel-data-sheets'
import {
  readRegisteredRange,
  structureOfWorkbook,
  worksheetDataRowCount,
  worksheetVisible
} from '@/utils/excel-worksheet-read'
import {
  readWorksheetRangeDirect,
  trustedTemplateHeaderMetadata,
  worksheetSpansDirect
} from '@/utils/excel-state'
import type { ConfigField } from '@/types/definition'
import { parseRowData } from '@/types/data'
import type {
  ExcelWorksheetCellKind,
  ExcelWorksheetRange,
  WorkbookStructure
} from '@/types/excel-ai'
import type { SheetAdapter, SheetCellUpdate, SheetSelection } from '@/utils/sheet-tools'

const { t } = useI18n()

const props = withDefaults(
  defineProps<{
    height?: string
    readOnly?: boolean
    /** 所属配置编码（写回 xlsx 的 `_meta` 用） */
    defCode?: string
    /** 工作表名（后端按定义名优先） */
    sheetName?: string | null
  }>(),
  {
    height: '420px',
    readOnly: false,
    defCode: '',
    sheetName: null
  }
)

const emit = defineEmits<{
  /**
   * 表格内容发生变化。
   *
   * @param origin 来源：`ai` = AI 工具经适配器 `writeCells` 落笔；`user` = 用户在表格里手改。
   *   页面据此把工作区动作记给正确的来源（AI 的写入不得记成"用户未保存编辑"）。
   */
  (event: 'data-changed', origin: 'user' | 'ai'): void
  /** 引擎就绪（含从 xlsx/JSON 载入后的就绪） */
  (event: 'ready'): void
  /**
   * 用户换了选区（B12 收口判据）：只带新选区，不带任何单元格值。
   * `null` = 选区被清空。程序化载入 / 上色期间（`restoring`）不触发。
   */
  (event: 'selection-changed', selection: SheetSelection | null): void
  /** 活动 sheet 变化（含用户手动切换 sheet 页签），供页面即时失效本地查询快照。 */
  (event: 'active-sheet-changed'): void
}>()

const host = ref<HTMLDivElement | null>(null)
const engineState = ref<'loading' | 'ready' | 'failed'>('loading')
const engineError = ref('')

const workbook = shallowRef<GC.Spread.Sheets.Workbook | null>(null)
let spreadNs: SpreadSheets | null = null
let fields: readonly ConfigField[] = []
let restoring = false
let resizeObserver: ResizeObserver | null = null
const refreshAfterResize = debounce(() => workbook.value?.refresh(), 50)
/** 引擎就绪前到来的载入请求（el-tabs 懒渲染时很常见） */
let pendingLoad: { fields: readonly ConfigField[]; rows: readonly Record<string, unknown>[] } | null = null

/**
 * 在途载入计数。
 *
 * <p>用计数而不是布尔：`loadFromXlsx → loadFromJson` 会嵌套，二者各持一层。
 * `whenLoaded()` 靠它把「表格位置已挂载」与「表格内容已就绪」分开 —— 交出适配器前
 * 必须等它归零，否则读到的是空表。
 */
let loadDepth = 0
let loadIdleWaiters: Array<() => void> = []

function beginLoad(): void {
  loadDepth += 1
}

function finishLoad(): void {
  if (loadDepth > 0) {
    loadDepth -= 1
  }
  if (loadDepth > 0) {
    return
  }
  const waiters = loadIdleWaiters
  loadIdleWaiters = []
  waiters.forEach((resolve) => resolve())
}

/** 引擎失败/超时时载入永远不会落定 —— 必须唤醒等待者，否则 `whenLoaded()` 悬挂。 */
function abandonLoads(): void {
  pendingLoad = null
  loadDepth = 0
  const waiters = loadIdleWaiters
  loadIdleWaiters = []
  waiters.forEach((resolve) => resolve())
}

/**
 * 等表格**内容**落定。
 *
 * <p>无在途载入时立即结算 —— 对"表格确实是空的（0 行）"不制造假等待；
 * 只有真有一次载入在飞时才等它，从而区分「空表」与「还没载入」。
 */
async function whenLoaded(): Promise<void> {
  if (loadDepth === 0) {
    return
  }
  await new Promise<void>((resolve) => {
    loadIdleWaiters.push(resolve)
  })
}

/**
 * 等待引擎就绪的兜底上限（B-07 双侧兜底）。
 *
 * 论证（对齐既有常量，非拍脑袋）：这里的等待实质是"同一条网络栈上拉一个 ~4.7MB 的
 * spreadjs chunk（`vite.config.ts` 懒加载口径）+ 模块求值"，与一次 REST 请求同族，故取
 * `api/http.ts` 的 axios 单请求上限同值（60s）；超过它仍未就绪即判卡死。同时 60s 仍明显小于
 * 后端"前端工具"挂起上限（`app.ai.hitl.frontend-tool-timeout`，默认 120s），保证"前端先失败、
 * 先给出可读错误"，不再退化成"沉默到后端超时才收尾"。
 *
 * 该论证只在取值面成立：本常量与服务端键无逻辑绑定（前端工具执行器的预算是另一条折算链，
 * 见 `utils/frontend-tools.ts#deriveFrontendToolBudgetMs`）。若前端工具键下调（数字规格清点 P-1
 * 的前端折算专项），本值与它的差距会同步收窄，须同批复核此处"明显小于"是否仍成立。
 */
const READY_TIMEOUT_MS = 60_000

/**
 * AI 改动格的屏幕底色（AI 表格工具治理 §5.4）。
 *
 * <p>取卡面同族的浅蓝（`#eff4ff`）：只是"这些格是 AI 改的"的视觉标记，不是状态色
 * （四族状态色留给校验/审批），故不新增颜色语义。清标记时按值精确比对，不会误清用户自设底色。
 */
const AI_CHANGED_BACKCOLOR = '#eff4ff'

/**
 * 预览期待改格的屏幕底色：浅琥珀，与已应用态的浅蓝**同形不同色** ——
 * 预览是"还没发生的事"，必须与应用后可区分（同一格两次上色时后者覆盖前者，
 * 不会出现混色；两种底色都不是状态色，不占用校验/审批的四族色）。
 */
const AI_PREVIEW_BACKCOLOR = '#fff4e0'

/** 色调（与 `sheet-tools.ts#SheetMarkTone` 同值；缺省 = applied，既有调用点语义不变）。 */
type MarkTone = 'applied' | 'preview'

/**
 * 已打标记的格（清标记只扫这一份，不扫全表 —— 3 万行应用后 `clearMarks` 若逐格
 * `getCell` 会把主线程卡住；这与写路径"批量 setArray"的取舍同源）。
 */
const markedCells: Array<{ row: number; col: number; tone: MarkTone }> = []

let readyResolve: (() => void) | null = null
let readyTimer: ReturnType<typeof setTimeout> | null = null

/** 引擎初始化代数：重试/卸载后旧一轮 `loadSpreadCore` 的晚到结果必须失效。 */
let engineGeneration = 0
/** 当前这一轮的就绪等待（失败时已结算；重试会换新的一轮）。 */
let readyPromise: Promise<void> = new Promise(() => {})

/** 唤醒所有 `await readyPromise` 的等待者（B-07：成功/失败/超时/卸载四条路径都必须走这里）。 */
function settleReady(): void {
  if (readyTimer !== null) {
    clearTimeout(readyTimer)
    readyTimer = null
  }
  readyResolve?.()
  readyResolve = null
}

/**
 * 失败收尾：置可见错误 + 唤醒等待者。
 *
 * 注意 `readyPromise` 只承担"等待结束"的**唤醒**语义，不代表引擎就绪 —— 就绪与否由调用时的
 * `workbook.value` / `spreadNs` 实况判定（见 {@link waitForReady}）。故失败唤醒后若引擎又补上了
 * （`loadSpreadCore` 不缓存失败，可重试），后续调用仍能走通。
 */
function failReady(message: string): void {
  engineState.value = 'failed'
  engineError.value = message
  // 载入永远不会落定（引擎就绪前 / 引擎挂了）⇒ 先放行 `whenLoaded()` 的等待者，
  // 免得页面能力在失败路径上永久悬挂（与 readyPromise 的四路径结算同一条纪律）。
  abandonLoads()
  settleReady()
}

/** 武装一轮新的就绪等待 + 看门狗（初装与失败重试共用）。 */
function armReadyCycle(): void {
  engineGeneration += 1
  const generation = engineGeneration
  readyPromise = new Promise<void>((resolve) => {
    readyResolve = resolve
  })
  // chunk 拉取没有原生超时，挂起时只能由这里唤醒等待者
  readyTimer = setTimeout(() => {
    if (generation !== engineGeneration) {
      return
    }
    readyTimer = null
    failReady(t('sheet.engineTimeout', { seconds: READY_TIMEOUT_MS / 1000 }))
  }, READY_TIMEOUT_MS)
}

armReadyCycle()

/** 失败态重试：复位状态并重跑 `loadSpreadCore`（旧一轮晚到结果由代数闸丢弃）。 */
function retryEngine(): void {
  if (engineState.value !== 'failed') {
    return
  }
  engineState.value = 'loading'
  engineError.value = ''
  armReadyCycle()
  void initEngine()
}

function bindSheetEvents(gs: SpreadSheets, sheet: SpreadWorksheet): void {
  const events = gs.Spread.Sheets.Events
  const onChanged = (): void => {
    if (!restoring) {
      sheetContentVersion += 1
      emit('data-changed', 'user')
    }
  }
  sheet.bind(events.CellChanged, onChanged)
  sheet.bind(events.RangeChanged, onChanged)
  sheet.bind(events.RowChanged, onChanged)
  sheet.bind(events.SelectionChanged, () => {
    if (!restoring) {
      emit('selection-changed', selectionOf(sheet.getSelections()))
    }
  })
}

/** 公开重绑入口：仅给当前活动工作表绑定既有事件，供业务编辑页在 fromJSON 重建工作表后显式调用。 */
function rebindActiveSheetEvents(): void {
  const sheet = workbook.value?.getActiveSheet()
  if (!spreadNs || !sheet) {
    return
  }
  bindSheetEvents(spreadNs, sheet)
}

function flushPendingLoad(): void {
  if (!pendingLoad) {
    return
  }
  const request = pendingLoad
  pendingLoad = null
  try {
    applyLoad(request.fields, request.rows)
  } finally {
    finishLoad()
  }
}

function observeHostResize(hostElement: HTMLElement): void {
  resizeObserver = new ResizeObserver(() => {
    refreshAfterResize()
  })
  resizeObserver.observe(hostElement)
}

async function initEngine(): Promise<void> {
  const generation = engineGeneration
  try {
    const gs: SpreadSheets = await loadSpreadCore()
    if (generation !== engineGeneration) {
      return
    }
    if (!host.value) {
      // 宿主已卸载（与 onBeforeUnmount 的竞态）：实例无从创建，必须显式结算，
      // 否则 `await readyPromise` 的调用方永久悬挂 —— 整条回灌链（loadTask → 工具执行器）不 settle
      failReady(t('sheet.engineUnmounted'))
      return
    }
    const instance = new gs.Spread.Sheets.Workbook(host.value)
    bindSheetEvents(gs, instance.getActiveSheet())
    if (typeof instance.bind === 'function' && gs.Spread.Sheets.Events.ActiveSheetChanged) {
      instance.bind(gs.Spread.Sheets.Events.ActiveSheetChanged, () => {
        if (!restoring) {
          emit('active-sheet-changed')
        }
      })
    }
    workbook.value = instance
    spreadNs = gs
    applyReadOnly()
    engineState.value = 'ready'
    flushPendingLoad()
    settleReady()
    emit('ready')
    observeHostResize(host.value)
  } catch (error) {
    if (generation !== engineGeneration) {
      return
    }
    // 引擎不可用也必须唤醒等待者（B-07）：否则调用方永久悬挂，回灌链不 settle
    failReady(t('sheet.engineFailed', { error: userFacingErrorText(error, t('sheet.engineNotReady')) }))
  }
}

onMounted(() => {
  void initEngine()
})

onBeforeUnmount(() => {
  // 卸载后旧一轮 chunk 拉取的晚到结果一律作废（代数闸）
  engineGeneration += 1
  // 卸载竞态兜底（B-07）：此刻起宿主必然消失，再等引擎已无意义 —— 立即结算，
  // 让在途的 `await readyPromise` 在 `waitForReady` 处抛出可读错误（调用方已 try/catch）
  if (engineState.value === 'loading') {
    failReady(t('sheet.engineNotReady'))
  } else {
    settleReady()
  }
  refreshAfterResize.cancel()
  resizeObserver?.disconnect()
  resizeObserver = null
  try {
    workbook.value?.destroy()
  } catch (error) {
      logCaughtError(error, 'components/SpreadGrid.vue:335')
    // 销毁失败无需上抛（宿主即将移除）
  }
  workbook.value = null
  // B12：卸载即离开这张表 —— 模块级标记账本一并归零，新实例的 clearMarks 不得去擦旧表坐标
  markedCells.splice(0)
})

function activeSheet(): SpreadWorksheet | null {
  return workbook.value ? workbook.value.getActiveSheet() : null
}

function applyReadOnly(): void {
  const sheet = activeSheet()
  if (sheet) {
    sheet.options.isProtected = props.readOnly
  }
}

// 只读态**场内翻转**（导出完成 ⟹ isReadOnly false→true）时
// 已加载的工作表须即时重保护，否则第 3 步结果表格在只读壳内仍可键盘编辑（内存态，零落库）。
watch(() => props.readOnly, applyReadOnly)

/** 建列（表头 + 校验器 + 冻结）并写数据行（引擎已就绪时调用）。 */
function applyLoad(fieldDefs: readonly ConfigField[], rows: readonly Record<string, unknown>[]): void {
  const sheet = activeSheet()
  if (!sheet || !spreadNs) {
    return
  }
  fields = fieldDefs
  // 程序化落数据（模板/换任务重载/加载占位）同样算一次内容代际
  sheetLoadGeneration += 1
  sheetContentVersion += 1
  restoring = true
  sheet.suspendPaint()
  try {
    const gs = spreadNs
    sheet.clear(
      0,
      0,
      sheet.getRowCount(),
      sheet.getColumnCount(),
      gs.Spread.Sheets.SheetArea.viewport,
      gs.Spread.Sheets.StorageType.data
    )
    applyColumnsToSheet(gs, sheet, fieldDefs)
    setRows(sheet, fieldDefs, rows)
  } finally {
    sheet.resumePaint()
    restoring = false
  }
  applyReadOnly()
}

/** 建列 + 填数据（引擎未就绪时自动挂起，就绪后补做）。 */
function loadData(fieldDefs: readonly ConfigField[], rows: readonly Record<string, unknown>[] = []): void {
  fields = fieldDefs
  if (!workbook.value || !spreadNs) {
    pendingLoad = { fields: fieldDefs, rows }
    // 挂起到引擎就绪也算"在途载入"：`whenLoaded()` 不能在补做之前放行
    beginLoad()
    return
  }
  beginLoad()
  try {
    applyLoad(fieldDefs, rows)
  } finally {
    finishLoad()
  }
}

/**
 * 等引擎可用（B-07）：`readyPromise` 已在成功/失败/超时/卸载四条路径上结算，
 * 这里再按**活体状态**判定一次 —— 失败/超时唤醒时把引擎错误原文抛给调用方，
 * 调用方（`ensureGridLoaded` / `loadEditors`）既有 `try/catch` 会展示并允许重试。
 */
async function waitForReady(): Promise<void> {
  await readyPromise
  if (!workbook.value || !spreadNs) {
    throw new Error(engineError.value || 'Spreadsheet engine is not ready')
  }
}

/** 从工作簿 JSON 载入（模板 JSON / 已保存的编辑结果）。 */
async function loadFromJson(json: string, fieldDefs: readonly ConfigField[]): Promise<void> {
  beginLoad()
  try {
    await waitForReady()
    const instance = workbook.value
    if (!instance || !spreadNs) {
      throw new Error('Spreadsheet engine is not ready')
    }
    // 程序化载入 ⇒ 新一代（旧预览/旧适配器持有者据此判定内容已换）
    sheetLoadGeneration += 1
    sheetContentVersion += 1
    restoring = true
    try {
      instance.fromJSON(json)
      const sheet = findDataSheet(instance)
      if (!sheet) {
        throw new Error(t('sheet.noDataSheet'))
      }
      fields = fieldDefs
      if (!isEmpty(fieldDefs)) {
        applyColumnsToSheet(spreadNs, sheet, fieldDefs)
      }
    } finally {
      restoring = false
    }
    applyReadOnly()
  } finally {
    finishLoad()
  }
}

/**
 * 从 xlsx 字节载入（上传的文件 / 服务端已存的文件）。
 *
 * 返回缺失表头，供页面提示"文件缺少字段列"（不静默丢列）。
 */
async function loadFromXlsx(blob: Blob, fieldDefs: readonly ConfigField[]): Promise<{ missingHeaders: string[] }> {
  beginLoad()
  try {
    const json = await blobToWorkbookJson(blob)
    await loadFromJson(json, fieldDefs)
    const instance = workbook.value
    if (!instance || isEmpty(fieldDefs)) {
      return { missingHeaders: fieldDefs.map((field) => field.label) }
    }
    const sheet = findDataSheet(instance)
    if (!sheet) {
      return { missingHeaders: fieldDefs.map((field) => field.label) }
    }
    return { missingHeaders: readRows(sheet, fieldDefs).missingHeaders }
  } finally {
    finishLoad()
  }
}

/** 读回非空行（字段编码 → 字符串值），全空行自动跳过。 */
function collectRows(): Array<Record<string, string>> {
  const sheet = activeSheet()
  if (!sheet || isEmpty(fields)) {
    return []
  }
  return readRows(sheet, fields).rows
}

/** 工作簿 JSON（回写后端前的中间形态）。 */
function toWorkbookJson(): string | null {
  return workbook.value ? JSON.stringify(workbook.value.toJSON()) : null
}

/**
 * xlsx 字节（PUT /tasks/{id}/files/{defCode} 的载荷）。
 *
 * 用 `buildRowsXlsxBlob` 自产 OOXML：ExcelIO 保存会插入评估版水印表，
 * 后端会把它当数据表读（见 utils/excel.ts 的说明）。
 */
async function toXlsxBlob(): Promise<Blob> {
  if (!spreadNs) {
    throw new Error('Spreadsheet is not ready; cannot export the file')
  }
  return await buildRowsXlsxBlob(fields, collectRows(), { defCode: props.defCode, sheetName: props.sheetName })
}

/** 本地动态校验（必填/类型/枚举/主键重复），与后端预检查同口径但不出网。 */
function validateLocal(): ExcelRowIssue[] {
  return validateRows(fields, collectRows())
}

/**
 * 视口选区 → 数据面选区（行 = 数据行下标；视口第 0 行是表头）。
 * 适配器的 `selection()` 与 B12 的 `selection-changed` 事件共用这一份换算，不写两遍。
 */
function selectionOf(
  ranges: ReadonlyArray<{ row: number; rowCount: number; col: number; colCount: number }> | null | undefined
): SheetSelection | null {
  const first = head(ranges)
  if (!first) {
    return null
  }
  const row = Math.max(0, first.row - 1)
  const rowCount = Math.max(0, first.rowCount - (first.row > 0 ? 0 : 1))
  return { row, col: first.col, rowCount, colCount: first.colCount }
}

/**
 * 适配器按工作表实例缓存：适配器必须与**工作表实例**同寿——每次解析上下文都新建对象，
 * 页面侧持有的适配器就会指向已废弃的引擎实例，读到空表或直接抛错。
 *
 * <p>
 * 用工作表实例作键而不是"组件实例一个单例"：同一组件换工作表时身份随之更换，各表不会串台；
 * `fields` 由 {@link buildSheetAdapter} 闭包读**当前变量**，重载定义不会留旧列数。
 *
 * <p>
 * 缓存的键必须是「当前活着的 worksheet」。`workbook.fromJSON()` 会重建工作表集
 * （旧实例被引擎丢弃），所以重建后 `activeSheet()` 已是新实例 ⇒ 缓存键随之更换；
 * 而重建前取走的适配器由 {@link buildSheetAdapter} 的 live 绑定跟到新实例（见该函数说明）。
 */
const sheetAdapters = new WeakMap<SpreadWorksheet, SheetAdapter>()

/**
 * 程序化载入代数：每次 `fromJSON` / 程序化落数据递增。
 *
 * <p>为什么需要它：预览计划的行值是按"载入完成那一刻"的表格算的；`fromJSON` 可能复用
 * 同一工作表对象之外的路径（重跑导出、上传新文件、换任务重载），仅靠实例身份抓不到
 * "同表换内容"。页面能力把该值交给 AI 侧，`previewId` 与当前代数对不上即拒绝应用。
 */
let sheetLoadGeneration = 0
/**
 * 表内内容版本（适配器 `contentVersion()` 的唯一来源）：载入 / AI 写入 / 用户手改各 +1。
 *
 * <p>与工作区全局 `dataVersion` 无关 —— 后者任何动作都会自增，拿它当"表格版本"会把无关 touch
 * 误判成表被修改（预览硬闸已改为只认身份 + 行指纹，这里的版本只作元数据/摘要过期提示）。
 */
let sheetContentVersion = 0

/** Workbook 级身份：每次组件挂载（每次 Workbook 实例）随机生成，不复用 worksheet 级 ID。 */
const workbookInstanceId = ((): string => {
  const cryptoApi = globalThis.crypto as Crypto | undefined
  const suffix = cryptoApi && typeof cryptoApi.randomUUID === 'function'
    ? cryptoApi.randomUUID()
    : `${Date.now().toString(36)}-${Math.random().toString(36).slice(2)}`
  return `wb-${suffix}`
})()

/** 工作表实例身份（重建换实例 ⇒ 换 id；同一实例稳定）。 */
let sheetInstanceSequence = 0
const sheetInstanceIds = new WeakMap<object, string>()

function sheetInstanceIdOf(sheet: object): string {
  const cached = sheetInstanceIds.get(sheet)
  if (cached) {
    return cached
  }
  sheetInstanceSequence += 1
  const next = `sheet-${sheetInstanceSequence}`
  sheetInstanceIds.set(sheet, next)
  return next
}

/** 表格适配器（AI 表格操作专项 §3.6 的窄接口）：只暴露纯数据面，不把 SpreadJS 类型漏进 store。 */
function getSheetAdapter(): SheetAdapter {
  const sheet = activeSheet()
  if (!sheet) {
    throw new Error('Spreadsheet engine is not ready; cannot provide the sheet adapter')
  }
  const cached = sheetAdapters.get(sheet)
  if (cached) {
    return cached
  }
  const adapter = buildSheetAdapter(sheet)
  sheetAdapters.set(sheet, adapter)
  return adapter
}

/**
 * 工作表实例是否仍被当前工作簿持有。
 *
 * <p>`fromJSON()`（载入 xlsx / 模板 JSON）会**重建工作表集**：旧实例被引擎丢弃，内部引用置空。
 * 此后对旧实例的 `getRowCount()` 抛 `TypeError: Cannot read properties of null`，
 * `getValue/getArray` 读回 `null`。
 */
function isLiveSheet(sheet: SpreadWorksheet): boolean {
  const instance = workbook.value
  if (!instance) {
    return false
  }
  try {
    // 常态：适配器绑的就是活动工作表（O(1) 快路径）
    if (instance.getActiveSheet() === sheet) {
      return true
    }
    const count = instance.getSheetCount()
    for (let index = 0; index < count; index += 1) {
      if (instance.getSheet(index) === sheet) {
        return true
      }
    }
  } catch (error) {
      logCaughtError(error, 'components/SpreadGrid.vue:601')
    return false
  }
  return false
}

/**
 * 行口径：适配器行 = 数据行下标（0 基）⇒ 视口行 = row + 1（视口第 0 行是表头）。
 * 批量写走 `setArray`（逐格 `setValue` 在数千行上会卡主线程），且**只发一次 `data-changed`**
 * （否则一个 N 格操作会打 N 次事件）。
 *
 * <p>**live 绑定**：闭包不再信任建对象那一刻的 sheet，每次操作先 `live()` 解析一次。
 * 适配器可能被调用方持有到重建之后（工具解析上下文 → 引擎重建 → 读取），此时旧实例已不可读：
 * - 仍被工作簿持有（多 sheet 的常规切换）⇒ 照旧用它，不跨表；
 * - 已被引擎丢弃（fromJSON 重建 / 换文件）⇒ 改绑到当前活动表，读到的始终是**活数据**；
 * - 整本工作簿都没了（组件卸载）⇒ 抛可读错误，让调用方按"重新打开表格"处置，而不是读回空值。
 */
function buildSheetAdapter(initial: SpreadWorksheet): SheetAdapter {
  let bound = initial
  const live = (): SpreadWorksheet => {
    if (isLiveSheet(bound)) {
      return bound
    }
    const current = activeSheet()
    if (!current) {
      throw new Error('Spreadsheet was rebuilt or closed; reopen it and retry')
    }
    bound = current
    return bound
  }
  const rowCount = (): number => Math.max(0, live().getRowCount() - 1)
  const colCount = (): number => (!isEmpty(fields) ? size(fields) : live().getColumnCount())
  return {
    rowCount,
    colCount,
    header: (col) => String(live().getValue(0, col) ?? ''),
    getCell: (row, col) => live().getValue(row + 1, col),
    getArray: (row, col, rows, cols) => live().getArray(row + 1, col, rows, cols) as unknown[][],
    writeCells: (updates) => {
      const applied: SheetCellUpdate[] = []
      // live() 也可能抛（表已重建/关闭）—— 契约是"不 throw"，如实回报 error
      let sheet: SpreadWorksheet
      try {
        sheet = live()
      } catch (error) {
          logCaughtError(error, 'components/SpreadGrid.vue:645')
        return { applied, error }
      }
      // 边界只算一次：getRowCount/getColumnCount 与 live() 一样可能在
      // "在册但失活"的引擎上抛错 —— 一并纳入 try，绝不违反"writeCells 不 throw"的契约。
      let rows: number
      let cols: number
      try {
        rows = Math.max(0, sheet.getRowCount() - 1)
        cols = !isEmpty(fields) ? size(fields) : sheet.getColumnCount()
      } catch (error) {
          logCaughtError(error, 'components/SpreadGrid.vue:655')
        return { applied, error }
      }
      const list = updates.filter((update) => update.row >= 0 && update.row < rows && update.col >= 0 && update.col < cols)
      if (isEmpty(list)) {
        return { applied }
      }
      let failed = false
      let failure: unknown
      restoring = true
      let suspended = false
      try {
        sheet.suspendPaint()
        suspended = true
        const byColumn = new Map<number, SheetCellUpdate[]>()
        for (const update of list) {
          const bucket = byColumn.get(update.col) ?? []
          bucket.push(update)
          byColumn.set(update.col, bucket)
        }
        for (const [col, updatesForColumn] of byColumn) {
          const bucket = sortBy(updatesForColumn, 'row')
          let runStart = 0
          for (let index = 1; index <= size(bucket); index += 1) {
            const prev = bucket[index - 1]
            const next = bucket[index]
            if (next && prev && next.row === prev.row + 1) {
              continue
            }
            const run = bucket.slice(runStart, index)
            const first = head(run)
            if (first) {
              try {
                sheet.setArray(first.row + 1, col, run.map((item) => [item.value]))
                applied.push(...run)
              } catch (error) {
                  logCaughtError(error, 'components/SpreadGrid.vue:690')
                // 这一 run 没落成 ⇒ 后面的 run/列都不再写（与"引擎失活"同向），如实回报已落部分
                failed = true
                failure = error
                break
              }
            }
            runStart = index
          }
          if (failed) {
            break
          }
        }
      } catch (error) {
          logCaughtError(error, 'components/SpreadGrid.vue:703')
        // suspendPaint 等前置动作失败：没有任何一格落笔
        failed = true
        failure = error
      } finally {
        // Minor-7：restoring 必须先复位 —— resumePaint 抛错也不能让"程序化写入中"永久为真
        //（否则之后用户手改不再发 data-changed / 不置脏，导出侧判脏闸静默失效）。
        restoring = false
        if (suspended) {
          try {
            sheet.resumePaint()
          } catch (error) {
              logCaughtError(error, 'components/SpreadGrid.vue:714')
            // 绘制失败只是屏幕态问题，不影响"已落笔"的事实与回执
          }
        }
      }
      if (!isEmpty(applied)) {
        // AI 落笔：表内内容版本 +1，事件来源 = ai（页面据此把工作区动作记给 AI）
        sheetContentVersion += 1
        emit('data-changed', 'ai')
      }
      return failed ? { applied, error: failure } : { applied }
    },
    selection: (): SheetSelection | null => selectionOf(live().getSelections()),
    // 预览身份（交互专项）：实例身份跟随 live()；代数读组件级计数。
    instanceId: (): string => sheetInstanceIdOf(live()),
    loadGeneration: (): number => sheetLoadGeneration,
    contentVersion: (): number => sheetContentVersion,
    workbookInstanceId: (): string => workbookInstanceId,
    activeSheetInfo: () => {
      const instance = workbook.value
      if (!instance) {
        return null
      }
      const sheet = instance.getActiveSheet()
      return sheet ? {sheetName: sheet.name(), sheetIndex: instance.getActiveSheetIndex()} : null
    },
    sheetStructure: (): WorkbookStructure => {
      const instance = workbook.value
      if (!instance) {
        throw new Error('Spreadsheet engine is not ready; cannot describe workbook structure')
      }
      return structureOfWorkbook(instance)
    },
    readRange: (sheetName, sheetIndex, range, target, dataRowCount) => {
      const instance = workbook.value
      if (!instance) {
        return null
      }
      try {
        return readRegisteredRange(instance, sheetName, sheetIndex, range, target, dataRowCount)
      } catch (error) {
        logCaughtError(error, 'components/SpreadGrid.vue:readRange')
        return null
      }
    },
    worksheetHeaderMetadata: (sheetName, sheetIndex) => {
      const instance = workbook.value
      if (!instance) {
        return null
      }
      try {
        if (sheetIndex < 0 || sheetIndex >= instance.getSheetCount()) {
          return null
        }
        const sheet = instance.getSheet(sheetIndex)
        if (!sheet || sheet.name() !== sheetName
            || !isRegisteredDataSheetEntry({sheetName, visible: worksheetVisible(sheet)})) {
          return null
        }
        let metaSheet: SpreadWorksheet | null = null
        for (let index = 0; index < instance.getSheetCount(); index += 1) {
          const candidate = instance.getSheet(index)
          if (candidate && candidate.name() === META_SHEET_NAME) {
            metaSheet = candidate
            break
          }
        }
        if (!metaSheet) {
          return null
        }
        return trustedTemplateHeaderMetadata(metaSheet, sheet, props.defCode)
      } catch (error) {
        logCaughtError(error, 'components/SpreadGrid.vue:worksheetHeaderMetadata')
        return null
      }
    },
    worksheetDimensions: (sheetName, sheetIndex) => {
      const instance = workbook.value
      if (!instance) {
        return null
      }
      try {
        if (sheetIndex < 0 || sheetIndex >= instance.getSheetCount()) {
          return null
        }
        const sheet = instance.getSheet(sheetIndex)
        if (!sheet || sheet.name() !== sheetName
            || !isRegisteredDataSheetEntry({sheetName, visible: worksheetVisible(sheet)})) {
          return null
        }
        const rowCount = sheet.getRowCount()
        const colCount = sheet.getColumnCount()
        if (!Number.isInteger(rowCount) || rowCount < 0 || !Number.isInteger(colCount) || colCount < 0) {
          return null
        }
        return {rowCount, colCount}
      } catch (error) {
        logCaughtError(error, 'components/SpreadGrid.vue:worksheetDimensions')
        return null
      }
    },
    worksheetSpans: (sheetName, sheetIndex, range) => {
      const instance = workbook.value
      if (!instance) {
        return null
      }
      try {
        if (sheetIndex < 0 || sheetIndex >= instance.getSheetCount()) {
          return null
        }
        const sheet = instance.getSheet(sheetIndex)
        if (!sheet || sheet.name() !== sheetName
            || !isRegisteredDataSheetEntry({sheetName, visible: worksheetVisible(sheet)})) {
          return null
        }
        const area = (spreadNs as unknown as {Sheets?: {SheetArea?: {viewport?: number}}} | null)
            ?.Sheets?.SheetArea?.viewport ?? 0
        return worksheetSpansDirect(sheet as unknown as Parameters<typeof worksheetSpansDirect>[0], range, area)
      } catch (error) {
        logCaughtError(error, 'components/SpreadGrid.vue:worksheetSpans')
        return null
      }
    },
    readWorksheetRange: (sheetName, sheetIndex, range, target) => {
      const instance = workbook.value
      if (!instance) {
        return null
      }
      try {
        if (sheetIndex < 0 || sheetIndex >= instance.getSheetCount()) {
          return null
        }
        const sheet = instance.getSheet(sheetIndex)
        if (!sheet || sheet.name() !== sheetName
            || !isRegisteredDataSheetEntry({sheetName, visible: worksheetVisible(sheet)})) {
          return null
        }
        return readWorksheetRangeDirect(sheet as unknown as Parameters<typeof readWorksheetRangeDirect>[0],
            range as ExcelWorksheetRange, target)
      } catch (error) {
        logCaughtError(error, 'components/SpreadGrid.vue:readWorksheetRange')
        return null
      }
    },
    worksheetCellKinds: (sheetName, sheetIndex, range) => {
      const instance = workbook.value
      if (!instance) {
        return null
      }
      try {
        if (sheetIndex < 0 || sheetIndex >= instance.getSheetCount()) {
          return null
        }
        const sheet = instance.getSheet(sheetIndex)
        if (!sheet || sheet.name() !== sheetName
            || !isRegisteredDataSheetEntry({sheetName, visible: worksheetVisible(sheet)})) {
          return null
        }
        const rowCount = sheet.getRowCount()
        const colCount = sheet.getColumnCount()
        if (range.row < 0 || range.col < 0 || range.rowCount < 1 || range.colCount < 1
            || range.row + range.rowCount > rowCount || range.col + range.colCount > colCount) {
          return null
        }
        const kinds: ExcelWorksheetCellKind[][] = []
        for (let r = 0; r < range.rowCount; r += 1) {
          const line: ExcelWorksheetCellKind[] = []
          for (let c = 0; c < range.colCount; c += 1) {
            const value = sheet.getValue(range.row + r, range.col + c)
            if (value === null || value === undefined || value === '') {
              line.push('blank')
            } else if (typeof value === 'string') {
              line.push('string')
            } else if (typeof value === 'number') {
              line.push(Number.isFinite(value) ? 'number' : 'other')
            } else if (typeof value === 'boolean') {
              line.push('boolean')
            } else if (value instanceof Date) {
              line.push('date')
            } else if (value instanceof Error) {
              line.push('error')
            } else {
              line.push('other')
            }
          }
          kinds.push(line)
        }
        return kinds
      } catch (error) {
        logCaughtError(error, 'components/SpreadGrid.vue:worksheetCellKinds')
        return null
      }
    },
    writeWorksheetCells: (sheetName, sheetIndex, updates) => {
      const instance = workbook.value
      if (!instance) {
        return null
      }
      try {
        if (sheetIndex < 0 || sheetIndex >= instance.getSheetCount()) {
          return null
        }
        const sheet = instance.getSheet(sheetIndex)
        if (!sheet || sheet.name() !== sheetName
            || !isRegisteredDataSheetEntry({sheetName, visible: worksheetVisible(sheet)})) {
          return null
        }
        const maxRow = sheet.getRowCount()
        const maxCol = sheet.getColumnCount()
        const list = updates.filter((update) =>
          update.row >= 0 && update.row < maxRow && update.col >= 0 && update.col < maxCol)
        if (isEmpty(list)) {
          return {applied: []}
        }
        const applied: Array<{row: number; col: number; value: string}> = []
        let failed = false
        let failure: unknown
        restoring = true
        let suspended = false
        try {
          sheet.suspendPaint()
          suspended = true
          const byColumn = new Map<number, typeof list>()
          for (const update of list) {
            const bucket = byColumn.get(update.col) ?? []
            bucket.push(update)
            byColumn.set(update.col, bucket)
          }
          for (const [col, updatesForColumn] of byColumn) {
            const bucket = sortBy(updatesForColumn, 'row')
            let runStart = 0
            for (let index = 1; index <= size(bucket); index += 1) {
              const prev = bucket[index - 1]
              const next = bucket[index]
              if (next && prev && next.row === prev.row + 1) {
                continue
              }
              const run = bucket.slice(runStart, index)
              const first = head(run)
              if (first) {
                try {
                  sheet.setArray(first.row, col, run.map((item) => [item.value]))
                  applied.push(...run)
                } catch (error) {
                  logCaughtError(error, 'components/SpreadGrid.vue:writeWorksheetCells')
                  failed = true
                  failure = error
                  break
                }
              }
              runStart = index
            }
            if (failed) {
              break
            }
          }
        } catch (error) {
          logCaughtError(error, 'components/SpreadGrid.vue:writeWorksheetCells')
          failed = true
          failure = error
        } finally {
          restoring = false
          if (suspended) {
            try {
              sheet.resumePaint()
            } catch (error) {
              logCaughtError(error, 'components/SpreadGrid.vue:writeWorksheetCells')
            }
          }
        }
        if (!isEmpty(applied)) {
          sheetContentVersion += 1
          emit('data-changed', 'ai')
        }
        return failed ? {applied, error: failure} : {applied}
      } catch (error) {
        logCaughtError(error, 'components/SpreadGrid.vue:writeWorksheetCells')
        return {applied: [], error}
      }
    },
    applyWorksheetRows: (sheetName, sheetIndex, action, row, count) => {
      const instance = workbook.value
      if (!instance) {
        return null
      }
      try {
        if (sheetIndex < 0 || sheetIndex >= instance.getSheetCount()) {
          return null
        }
        const sheet = instance.getSheet(sheetIndex)
        if (!sheet || sheet.name() !== sheetName
            || !isRegisteredDataSheetEntry({sheetName, visible: worksheetVisible(sheet)})) {
          return null
        }
        const rows = sheet.getRowCount()
        if (!Number.isInteger(row) || row < 0 || !Number.isInteger(count) || count < 1
            || (action === 'INSERT_ROWS' && row > rows)
            || (action === 'DELETE_ROWS' && row + count > rows)) {
          return {applied: false, error: new Error('Invalid worksheet row range')}
        }
        let suspended = false
        restoring = true
        try {
          sheet.suspendPaint()
          suspended = true
          if (action === 'INSERT_ROWS') {
            sheet.addRows(row, count)
          } else {
            sheet.deleteRows(row, count)
          }
        } finally {
          restoring = false
          if (suspended) {
            try {
              sheet.resumePaint()
            } catch (error) {
              logCaughtError(error, 'components/SpreadGrid.vue:applyWorksheetRows')
            }
          }
        }
        sheetContentVersion += 1
        emit('data-changed', 'ai')
        return {applied: true}
      } catch (error) {
        logCaughtError(error, 'components/SpreadGrid.vue:applyWorksheetRows')
        return {applied: false, error}
      }
    },
    selectSheet: (sheetName: string, sheetIndex: number): boolean => {
      const instance = workbook.value
      if (!instance || sheetIndex < 0 || sheetIndex >= instance.getSheetCount()) {
        return false
      }
      const sheet = instance.getSheet(sheetIndex)
      if (!sheet || sheet.name() !== sheetName) {
        return false
      }
      const visible = worksheetVisible(sheet)
      if (!isRegisteredDataSheetEntry({sheetName, visible})) {
        return false
      }
      instance.setActiveSheet(sheet.name())
      const finalActive = instance.getActiveSheet()
      if (!finalActive
          || finalActive.name() !== sheetName
          || instance.getActiveSheetIndex() !== sheetIndex) {
        return false
      }
      return true
    },
    selectRange: (range): boolean => {
      const instance = workbook.value
      const sheet = activeSheet()
      if (!instance || !sheet) {
        return false
      }
      const visible = worksheetVisible(sheet)
      if (!isRegisteredDataSheetEntry({sheetName: sheet.name(), visible})) {
        return false
      }
      const rows = worksheetDataRowCount(sheet)
      const cols = !isEmpty(fields) ? size(fields) : sheet.getColumnCount()
      if (range.row < 0 || range.col < 0 || range.rowCount < 1 || range.colCount < 1
          || range.row + range.rowCount > rows || range.col + range.colCount > cols) {
        return false
      }
      sheet.setSelection(range.row + 1, range.col, range.rowCount, range.colCount)
      const view = sheet as unknown as {showCell?: (row: number, col: number, v: number, h: number) => void}
      if (typeof view.showCell === 'function') {
        try {
          view.showCell(range.row + 1, range.col, 0, 0)
        } catch (error) {
          logCaughtError(error, 'components/SpreadGrid.vue:selectRangeScroll')
        }
      }
      return true
    },
    whenLoaded,
    // 屏幕态标记（AI 表格工具治理 §5.4）：只设底色，不碰 cell style 的持久结构、
    // 不调 conditionalFormats —— 后者会进 toWorkbookJson()，而导出链只读值（collectRows）。
    markCells: (cells, tone) => {
      if (isEmpty(cells)) {
        return
      }
      const sheet = live()
      const resolvedTone: MarkTone = tone === 'preview' ? 'preview' : 'applied'
      const color = resolvedTone === 'preview' ? AI_PREVIEW_BACKCOLOR : AI_CHANGED_BACKCOLOR
      restoring = true
      sheet.suspendPaint()
      try {
        for (const cell of cells) {
          if (cell.row < 0 || cell.row >= rowCount() || cell.col < 0 || cell.col >= colCount()) {
            continue
          }
          sheet.getCell(cell.row + 1, cell.col).backColor(color)
          markedCells.push({ row: cell.row, col: cell.col, tone: resolvedTone })
        }
      } finally {
        sheet.resumePaint()
        restoring = false
      }
    },
    clearMarks: (tone) => {
      if (isEmpty(markedCells)) {
        return
      }
      const sheet = live()
      const colors = tone === 'preview'
        ? [AI_PREVIEW_BACKCOLOR]
        : tone === 'applied' ? [AI_CHANGED_BACKCOLOR] : [AI_CHANGED_BACKCOLOR, AI_PREVIEW_BACKCOLOR]
      restoring = true
      sheet.suspendPaint()
      try {
        let kept = 0
        for (const cell of markedCells) {
          if (tone !== undefined && cell.tone !== tone) {
            // 只清指定色调：预览色不能顺手把已应用色一起抹掉
            markedCells[kept++] = cell
            continue
          }
          const target = sheet.getCell(cell.row + 1, cell.col)
          // 按值精确比对：只清自己打的那层底色，不动用户自设的颜色
          if (colors.includes(target.backColor())) {
            target.backColor(undefined)
          }
        }
        markedCells.splice(kept)
      } finally {
        sheet.resumePaint()
        restoring = false
      }
    }
  }
}

/** 从已发布数据行装配表格（只读浏览用）。 */
function loadFromRows(fieldDefs: readonly ConfigField[], rows: readonly { dataJson: string }[]): void {
  loadData(
    fieldDefs,
    rows.map((row) => parseRowData(row))
  )
}

defineExpose({
  loadData,
  loadFromJson,
  loadFromXlsx,
  rebindActiveSheetEvents,
  loadFromRows,
  collectRows,
  toWorkbookJson,
  toXlsxBlob,
  validateLocal,
  getSheetAdapter,
  whenLoaded
})
</script>
