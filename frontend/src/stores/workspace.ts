/**
 * 工作区契约 store（窄接口，AI ⇄ 业务之间唯一的通信层）。
 *
 * 三件事：
 * 1. 状态窄接口：buildContext()（注入每轮 chat/tool-result 的 Agent Context，键集与后端
 *    `AiChatRequest.Context` 一致：page/taskType/step/taskId/taskStatus/extra）与
 *    snapshot()（get_workspace_state 类工具的完整快照）；
 * 2. 页面能力注册表：registerPageHandler()（页面把能力反向暴露给 AI 工具，AI 侧不 import 视图）；
 * 3. ui_event 分发：把 AI 的动作落到与用户点击**同一套 store action**（deepseek 契约形态 + 版本号）。
 *
 * 裁剪性：本文件不 import AiPanel / ai store。移除 AI 栏后，业务页面照常工作。
 *
 * 后端对齐要点（核对 AiChatRequest.Context + AiContext#getContextKey）：
 * - context 只允许 page/taskType/step/taskId/taskStatus/extra 这六个键（白名单外的键会被
 *   `ContextFieldGate` 丢弃 ⇒ 静默失效，所以有消费面的字段一律顶层）；
 * - taskType 与 step **必须成对出现**，否则后端退回 page:* 口径，披露的工具子集就错了；
 * - step 取值必须与 @ToolScope 的标签一致（见 types/task.ts 的 TaskSteps）；
 * - taskStatus 是预检与域层使用的真实业务状态，必须随每轮上报；它不单独决定
 *   `start_export` 的披露或授权 —— 放在 extra 里等于没上报。
 */

import { defineStore } from 'pinia'
import { find, isEmpty, isNil, takeRight, trim, uniq } from 'lodash'
import { isNavigationFailure, NavigationFailureType } from 'vue-router'
import router, { ROUTE_NAMES } from '@/router'
import { saveBlob } from '@/api/http'
import { ElMessage } from 'element-plus'
import { HTTP_TIMEOUT_MS } from '@/utils/time-constants'
import { jobsApi } from '@/api/jobs'
import { useTaskStore } from '@/stores/task'
import { stepLabel } from '@/utils/format'
import { taskStepText } from '@/utils/card-content'
import { listAiRegions } from '@/utils/ai-regions'
import { translate } from '@/composables/useCopy'
import { userFacingErrorText } from '@/utils/ui-error'
import { logCaughtError } from '@/utils/log-caught-error'
import { toTaskIdText } from '@/utils/task-id'
import {
  WORKSPACE_ACTION_LIMIT,
  WORKSPACE_CONTRACT_VERSION,
  normalizeWorkspaceActionSource,
  type UiEvent,
  type WorkspaceActionRecord,
  type WorkspaceActionSource,
  type WorkspacePageId
} from '@/types/tools'
import type { AiChatContext } from '@/types/ai'
import type {ImportMode, TaskStatus, TaskType} from '@/types/task'
import type {
  PageHandler,
  PageHandlerName,
  UiEventLifetime,
  UiEventResult,
  WorkspaceSnapshot
} from '@/types/workspace'

/** 页面 id → 路由名。 */
const PAGE_ROUTES: Record<WorkspacePageId, string> = {
  tasks: ROUTE_NAMES.taskCenter,
  export: ROUTE_NAMES.exportWizard,
  import: ROUTE_NAMES.importWizard,
  definitions: ROUTE_NAMES.definitions,
  data: ROUTE_NAMES.dataBrowser,
  settings_ai: ROUTE_NAMES.aiSettings,
  'excel-editor': ROUTE_NAMES.excelEditor
}

/** 页面 id 的中文名（**回灌给模型的说明文本用**；C5 红线：切 en 后仍须是中文）。 */
const PAGE_LABELS: Record<WorkspacePageId, string> = {
  tasks: '任务中心',
  export: '导出向导',
  import: '导入向导',
  definitions: '配置定义',
  data: '数据浏览',
  settings_ai: 'AI 设置',
  'excel-editor': 'Excel 在线编辑'
}

/**
 * 页面 id → **界面**文案 key。与 {@link PAGE_LABELS} 是两份受众面：
 * 上面那份给模型（C5 锁中文），这里给面板 chip / 上下文摘要（随 UI 语言）。
 */
const PAGE_LABEL_KEYS: Record<WorkspacePageId, string> = {
  tasks: 'ai.workspace.page.tasks',
  export: 'ai.workspace.page.export',
  import: 'ai.workspace.page.import',
  definitions: 'ai.workspace.page.definitions',
  data: 'ai.workspace.page.data',
  settings_ai: 'ai.workspace.page.settings_ai',
  'excel-editor': 'ai.workspace.page.excel_editor'
}

type WorkspacePageState = Pick<WorkspaceSnapshot,
    'taskType' | 'step' | 'taskId' | 'taskStatus' | 'selectedDefs' | 'selectionInitialized' | 'importMode'
    | 'workbookId' | 'workbooks'>

/** AI 任务导航来源（由 frontend_tool_request 的真实轮次现场捕获，随 restore_task 传递）。 */
export interface AiTaskNavigationSource {
    identityFingerprint: string
    sourceSessionId: string
    runId: string
    toolCallId: string
}

/** AI 导航待补切记录：仅在身份、来源会话、run、任务与代次全部匹配时暂缓/补切。 */
export interface PendingAiTaskNavigation extends AiTaskNavigationSource {
    targetTaskId: string
    navigationGeneration: number
}

function isNonBlankNavigationPart(value: unknown): value is string {
    return typeof value === 'string' && trim(value) !== ''
}

function resetWorkspacePage(store: WorkspacePageState, init: Partial<WorkspaceSnapshot>): void {
  store.taskType = init.taskType ?? null
  store.step = init.step ?? null
  store.taskId = isNil(init.taskId) ? null : toTaskIdText(init.taskId)
  store.taskStatus = init.taskStatus ?? null
  store.selectedDefs = init.selectedDefs === undefined ? [] : [...init.selectedDefs]
  store.selectionInitialized = typeof init.selectionInitialized === 'boolean' && init.selectionInitialized
  store.importMode = init.importMode ?? null
  store.workbookId = init.workbookId ?? null
  store.workbooks = init.workbooks === undefined ? [] : [...init.workbooks]
}

function patchWorkspacePage(store: WorkspacePageState, init: Partial<WorkspaceSnapshot>): void {
  if (init.taskType !== undefined) {
    store.taskType = init.taskType
  }
  if (init.step !== undefined) {
    store.step = init.step
  }
  if (init.taskId !== undefined) {
    store.taskId = isNil(init.taskId) ? null : toTaskIdText(init.taskId)
  }
  if (init.taskStatus !== undefined) {
    store.taskStatus = init.taskStatus
  }
  if (init.selectedDefs !== undefined) {
    store.selectedDefs = [...init.selectedDefs]
  }
  if (init.selectionInitialized !== undefined) {
    store.selectionInitialized = init.selectionInitialized
  }
  if (init.importMode !== undefined) {
    store.importMode = init.importMode
  }
  if (init.workbookId !== undefined) {
    store.workbookId = init.workbookId
  }
  if (init.workbooks !== undefined) {
    store.workbooks = [...init.workbooks]
  }
}

export const useWorkspaceStore = defineStore('workspace', {
  state: () => ({
    /** 契约版本号：两侧按此判定兼容性 */
    contractVersion: WORKSPACE_CONTRACT_VERSION,
    /**
     * 页面标签（ToolScope 的 page:* 口径）：**与 pageId 同值**，即路由页 id 的镜像 ——
     * tasks / export / import / definitions / data / settings_ai。
     * 向导页的披露权威是 taskType+step（ToolScope.java 的 `task:*`）；
     * `page:export` / `page:import` 是保留粒度，当前无任何工具使用。
     */
    page: 'tasks' as string,
    /** 路由级页面 id */
    pageId: 'tasks' as WorkspacePageId,
    /** 当前任务类型（向导页才有） */
    taskType: null as TaskType | null,
    /** 当前步骤 key（与 @ToolScope 标签一致） */
    step: null as string | null,
    /** 当前任务 id */
    taskId: null as string | null,
    /** 当前任务状态 */
    taskStatus: null as TaskStatus | null,
    /** 已选配置项编码 */
    selectedDefs: [] as string[],
    /** 本页派生事实：选择是否已初始化（默认全选不置真；不是持久化存储） */
    selectionInitialized: false,
    /** 导入模式 */
    importMode: null as ImportMode | null,
    /** D0：当前活动 Workbook 与任务条目列表（仅 excel-editor 页面上报）。 */
    workbookId: null as string | null,
    workbooks: [] as Array<{ workbookId: string; defCode: string; name: string }>,
    /** 数据版本号：工作区状态每次变更自增，供 AI 判断是否需要重拉 */
    dataVersion: 0,
    /** 最近的工作区动作（契约事件形态；随下一轮 AI 请求注入上下文，见 buildContext） */
    recentActions: [] as WorkspaceActionRecord[],
    /** AI 导航待补切记录（仅内存；刷新自然失效，不写业务映射） */
    pendingAiTaskNavigation: null as PendingAiTaskNavigation | null,
    /** 待补切记录代次：每次登记/作废递增，迟到收口不得命中新代次 */
    aiNavigationGeneration: 0,
    /** 当前待补切记录是否由 AI 导航本次路由推入且尚未被视图消费（用于区分手动同目标导航） */
    pendingAiTaskNavigationRouteArmed: false,
    /** 已终态消费、正在异步补切的代次令牌（await 后重核路由与代次，条件不符不切） */
    aiTaskNavigationCompletion: null as { targetTaskId: string; navigationGeneration: number } | null
  }),

  getters: {
    /** 后端 AiContext#getContextKey 的前端镜像（便于日志与断言）。 */
    contextKey(state): string {
      if (state.taskType && state.step) {
        return `task:${state.taskType}/${state.step}`
      }
      if (state.page) {
        return `page:${state.page}`
      }
      return '*'
    },
    /** 未进入任何向导时（任务中心/定义页/数据页）AI 只能拿到 page:* 口径的工具。 */
    isInWizard(state): boolean {
      return state.taskType !== null && state.step !== null
    },
    /** 上下文摘要（AI 面板上下文条文案：页面名/deco 走 locale，随 UI 语言）。 */
    contextSummary(state): string {
      const pageText = translate(PAGE_LABEL_KEYS[state.pageId])
      const parts = [pageText]
      if (state.taskId !== null) {
        parts.push(translate('ai.workspace.task', { id: state.taskId }))
      }
      if (state.step) {
        parts.push(translate('ai.workspace.step', { label: taskStepText(state.step) }))
      }
      if (!isEmpty(state.selectedDefs)) {
        parts.push(translate('ai.workspace.defsSelected', { count: state.selectedDefs.length }))
      }
      return parts.join(' · ')
    }
  },

  actions: {
    /** 登记一次 AI 任务导航的待补切记录；同一 run 再次导航以最新记录替换旧记录。 */
    beginPendingAiTaskNavigation(input: AiTaskNavigationSource & { targetTaskId: string | number }): void {
      const targetTaskId = toTaskIdText(input.targetTaskId)
      if (!isNonBlankNavigationPart(input.identityFingerprint)
          || !isNonBlankNavigationPart(input.sourceSessionId)
          || !isNonBlankNavigationPart(input.runId)
          || !isNonBlankNavigationPart(input.toolCallId)
          || targetTaskId === null) {
        return
      }
      this.aiNavigationGeneration += 1
      this.aiTaskNavigationCompletion = null
      this.pendingAiTaskNavigationRouteArmed = true
      this.pendingAiTaskNavigation = {
        identityFingerprint: input.identityFingerprint,
        sourceSessionId: input.sourceSessionId,
        runId: input.runId,
        toolCallId: input.toolCallId,
        targetTaskId,
        navigationGeneration: this.aiNavigationGeneration
      }
    },

    /** 作废待补切记录/补切完成令牌并推进代次（手动导航/身份切换/换会话/失败失效面）。 */
    clearPendingAiTaskNavigation(): void {
      this.aiNavigationGeneration += 1
      this.pendingAiTaskNavigation = null
      this.pendingAiTaskNavigationRouteArmed = false
      this.aiTaskNavigationCompletion = null
    },

    /**
     * 路由任务变化时维护记录：目标不一致即作废；同目标的首次路由到达由 AI 导航的
     * armed 标记消费，返回本次到达对应的真实导航 toolCallId（供视图绑定传给
     * startTaskSession 做 deferral 校验）；armed 已消费后的再次同目标到达视为手动导航并作废旧记录。
     */
    noteRouteTaskChanged(taskId: string | number | null): string | null {
      const pending = this.pendingAiTaskNavigation
      if (pending === null) {
        return null
      }
      const normalized = taskId === null ? null : toTaskIdText(taskId)
      if (normalized === null || pending.targetTaskId !== normalized) {
        this.clearPendingAiTaskNavigation()
        return null
      }
      if (this.pendingAiTaskNavigationRouteArmed) {
        this.pendingAiTaskNavigationRouteArmed = false
        return pending.toolCallId
      }
      this.clearPendingAiTaskNavigation()
      return null
    },

    /** 仅当当前视图绑定与待补切记录完全匹配（含 toolCallId 与仍在活动的 run）时暂缓任务会话切换。 */
    isTaskSessionDeferredForPendingAiNavigation(input: {
      identityFingerprint: string
      sourceSessionId: string
      targetTaskId: string | number
      activeRunId: string | null
      toolCallId: string
    }): boolean {
      const pending = this.pendingAiTaskNavigation
      const targetTaskId = toTaskIdText(input.targetTaskId)
      return pending !== null
        && pending.navigationGeneration === this.aiNavigationGeneration
        && pending.identityFingerprint === input.identityFingerprint
        && pending.sourceSessionId === input.sourceSessionId
        && pending.sourceSessionId !== ''
        && pending.targetTaskId === targetTaskId
        && isNonBlankNavigationPart(input.toolCallId)
        && pending.toolCallId === input.toolCallId
        && input.activeRunId !== null
        && pending.runId === input.activeRunId
    },

    /** 当前补切完成令牌是否仍属于目标 B、属于本次操作的代次且未被新导航/手动导航推进。 */
    isAiTaskNavigationCompletionCurrent(targetTaskId: string | number, navigationGeneration: number): boolean {
      const completion = this.aiTaskNavigationCompletion
      const target = toTaskIdText(targetTaskId)
      return completion !== null
        && target !== null
        && completion.targetTaskId === target
        && completion.navigationGeneration === navigationGeneration
        && completion.navigationGeneration === this.aiNavigationGeneration
    },

    /** 补切成功/失效后收口完成令牌：只清理目标与代次都匹配的本次令牌，旧代次不得清新代次。 */
    finishAiTaskNavigationCompletion(targetTaskId: string | number, navigationGeneration: number): void {
      const completion = this.aiTaskNavigationCompletion
      const target = toTaskIdText(targetTaskId)
      if (completion === null || target === null || completion.targetTaskId !== target
        || completion.navigationGeneration !== navigationGeneration) {
        return
      }
      this.aiTaskNavigationCompletion = null
      this.aiNavigationGeneration += 1
    },

    /**
     * run 终态收口待补切记录：条件全部匹配才返回目标任务并登记补切完成令牌，否则只作废；
     * 异 run 的旧记录直接清除，避免旧记录长期悬挂。
     */
    consumePendingAiTaskNavigationForTerminal(input: {
      identityFingerprint: string
      sourceSessionId: string
      runId: string | null
      routeTaskId: string | number | null
    }): string | null {
      const pending = this.pendingAiTaskNavigation
      if (pending === null) {
        return null
      }
      if (input.runId === null || pending.runId !== input.runId) {
        this.clearPendingAiTaskNavigation()
        return null
      }
      const routeTaskId = input.routeTaskId === null ? null : toTaskIdText(input.routeTaskId)
      const matched = pending.navigationGeneration === this.aiNavigationGeneration
        && pending.identityFingerprint === input.identityFingerprint
        && pending.sourceSessionId === input.sourceSessionId
        && input.sourceSessionId !== ''
        && routeTaskId === pending.targetTaskId
      this.aiNavigationGeneration += 1
      this.pendingAiTaskNavigation = null
      this.pendingAiTaskNavigationRouteArmed = false
      this.aiTaskNavigationCompletion = matched
        ? { targetTaskId: pending.targetTaskId, navigationGeneration: this.aiNavigationGeneration }
        : null
      return matched ? pending.targetTaskId : null
    },

    /**
     * 进入某页（路由守卫/页面 onMounted 调用）。
     *
     * <p><b>声明即全集</b>：带页面身份（`pageId`/`page`）的调用，是把本页的页面级上下文
     * **整体声明**一遍 —— `taskType` / `step` / `taskId` / `taskStatus` / `selectedDefs` /
         * `importMode` 里**没声明的一律回中性值**。理由：这些字段是「当前任务 /
     * 当前页」的事实，跨页残留会让下一轮上下文报错页 ——
     * <ul>
     * <li>残留 `taskType + step` ⇒ 后端披露面按 `task:*` 给工具，模型以为用户还在向导里；</li>
     * <li>残留 `taskStatus`（COMPLETED / CANCELLED）⇒ 只读守卫把**其它页**的写事件当
     * 「任务已结束」误拒（取消作业尤其明显）。</li>
     * </ul>
     * 不带页面身份的调用仍是**增量更新**（只写显式给出的字段），供同一页内补声明使用。
     *
     * <p><b>复位边界（不扩大清空）</b>：只复位页面级事实。任务身份实际变化时作废旧任务的
     * `recentActions`，身份不变时保留；`dataVersion` 与 `contractVersion` 一律不动。本页显式声明的值
     * （例：数据浏览页正在浏览的 `selectedDefs`）原样保留。
     */
    enterPage(init: Partial<WorkspaceSnapshot>): void {
      const previousTaskId = this.taskId
      if (init.pageId !== undefined) {
        this.pageId = init.pageId
      }
      if (init.page !== undefined) {
        this.page = init.page
      } else if (init.pageId !== undefined) {
        this.page = init.pageId
      }
      if (init.pageId !== undefined || init.page !== undefined) {
        resetWorkspacePage(this, init)
      } else {
        patchWorkspacePage(this, init)
      }
      if (previousTaskId !== this.taskId) {
        this.recentActions = []
      }
      this.touch(`进入${PAGE_LABELS[this.pageId] ?? this.page}`, 'UI')
    },

    /** Workbook 专用 D0 patch：只更新 workbookId/workbooks，不重置任务字段、不写 recentActions。 */
    setExcelWorkbookContext(workbookId: string | null, workbooks: ReadonlyArray<{ workbookId: string; defCode: string; name: string }>): void {
      this.workbookId = workbookId
      this.workbooks = workbooks.map((item) => ({...item}))
    },

    /** 离开 Excel 编辑页时清空 Workbook 上下文（只清 D0 这两个键）。 */
    clearExcelWorkbookContext(): void {
      this.workbookId = null
      this.workbooks = []
    },

    /**
     * 身份切换（租户/用户）时的**旧工作区上下文收口**（前端身份专项 F-5）。
     *
         * <p>为什么清：`taskId` / `selectedDefs` / `importMode` / `recentActions`
     * 会随下一轮请求注入模型上下文（`buildContext().extra.recentActions` 等）并出现在
     * `get_workspace_state` 快照里 —— 换了租户/用户还带着上一个身份的这些字段，等于把旧身份
     * 的任务选择、筛选条件与动作时间线交给新身份的模型。身份只作用于 AI 对话域，但这几个字段
     * 恰好是"喂给对话域"的那部分，必须随切换作废。
     *
     * <p>清什么：任务绑定（`taskId` / `taskStatus`）与任务相关的向导作用域（`taskType` / `step`）、
     * 勾选集、查询条件、导入模式、最近动作。**保留**页面身份（`page` / `pageId`）—— 用户仍站
     * 在同一个页面上，这是**位置标签**（模型据此知道用户在哪一页），不是旧身份的业务现场；
     * `contractVersion` 不动，`dataVersion` 自增一格（保持单调，模型据此知道工作区变过）。
     *
     * <p>什么时候清：**只在身份真的变化时** —— 唯一调用点是 `useAiStore().enterIdentity`，
     * 它在写入新身份前捕获旧身份，`prev !== null && !isSameIdentity(prev, next)` 才清。
     * 因此目录兜底换身份（存档身份已不在目录）与用户显式切换走同一口径；本页签第一次落身份
     * （`prev === null`）不清；同一身份重复进入不清；普通「新建对话」不清工作区 ——
     * 换会话不等于换人，用户眼前的页面事实照常有效。
     *
     * <p><b>隔离优先（裁决）</b>：复位是单向作废，**不得**把旧任务 / 旧页面的工作区重新绑定给
     * 新身份 —— 这里只做清空，不做"按旧 `taskId` 重新绑定"或"按旧路由重新 `enterPage` 回填"。
     * 新身份的上下文只能来自新身份下页面自己的重新声明。
     *
     * <p>静默：不弹提示、不记 `recentActions`（记一条就等于刚清掉的东西又回来了），C 端无感。
     */
    resetIdentityScopedContext(): void {
      this.taskId = null
      this.taskStatus = null
      this.taskType = null
      this.step = null
      this.selectedDefs = []
      this.selectionInitialized = false
      this.importMode = null
      this.recentActions = []
      this.dataVersion += 1
    },

    setStep(step: string | null): void {
      this.step = step
      if (step) {
        this.touch(`切换到步骤「${stepLabel(step)}」`, 'UI')
      } else {
        this.touch('退出当前步骤', 'UI')
      }
    },

    /**
     * 任务状态写入（**后端快照驱动的唯一状态入口**）。
     *
     * <p>为什么要有它：`taskStatus` 是预检与域层使用的真实业务状态，而状态变化几乎都来自**服务端**
     * （作业终态联动 ⇒ `GET /tasks/{id}` 快照）。向导页在作业终态后刷新快照，必须把新状态写回
     * 工作区，否则下一轮请求仍携带旧状态，预检与业务展示会使用过期事实。
     *
     * <p>不记 `recentActions`：这是**服务端事实的同步**，不是用户/AI 的动作（记进去会让
     * `extra.recentActions` 被状态刷新刷爆，模型误以为有人在操作）。
     */
    setTaskStatus(status: TaskStatus | null): void {
      this.taskStatus = status
    },

    setTaskId(taskId: number | string | null, taskType?: TaskType | null, status?: TaskStatus | null): void {
      const normalized = taskId === null ? null : toTaskIdText(taskId)
      if (this.taskId !== normalized) {
        this.recentActions = []
      }
      this.taskId = normalized
      this.taskType = taskType === undefined ? this.taskType : taskType
      this.taskStatus = status === undefined ? this.taskStatus : status
      if (normalized === null) {
        this.touch('解除任务绑定', 'UI')
      } else {
        this.touch(`绑定任务 #${normalized}`, 'UI')
      }
    },

    /**
     * 选中集写入（唯一写入口）。
     *
     * @param source 动作来源：页面把用户手点记为「界面」（默认，与改动前一致），
     *   AI 经页面 handler 驱动的写入记「AI」—— `recentActions` 展示该来源，
     *   标错会让模型以为"用户自己点的"。可选参数，既有调用点无需改动。
     */
    setSelectedDefs(codes: readonly string[], mode: 'REPLACE' | 'ADD' = 'REPLACE', source: WorkspaceActionSource = 'UI'): void {
      if (mode === 'ADD') {
        this.selectedDefs = uniq([...this.selectedDefs, ...codes])
      } else {
        this.selectedDefs = [...codes]
      }
      const joined = this.selectedDefs.join('、')
      this.touch(`已选择配置项：${joined || '（空）'}`, source)
    },

    /**
     * 选择初始化事实（本页派生，不是持久化存储）。
     *
     * 服务端恢复/用户或 AI 明确改选、清空后置真；默认全选保持 false。
     * 不记 `recentActions`：它随 `setSelectedDefs` 的动作记录一起展示，不重复。
     */
    setSelectionInitialized(initialized: boolean): void {
      this.selectionInitialized = initialized
    },

    setImportMode(mode: ImportMode | null): void {
      this.importMode = mode
      this.touch(`导入模式设为 ${mode === null ? '未设置' : mode === 'MERGE' ? '增量合并' : '整体替换'}`, 'UI')
    },

    /** 纯版本号自增（消息密集的变更用，例如表格连续编辑，避免动作记录被刷爆）。 */
    bumpVersion(): void {
      this.dataVersion += 1
    },

    /**
     * 记录一次工作区动作（契约联动的心脏）：
     * 1. 数据版本自增；
     * 2. 记入 recentActions（随下一轮 AI 请求注入 `context.extra.recentActions`）。
     *
     * @param summary 中文动作摘要（同时是给模型看的一句话；C5：**不随 UI 语言变**）
     * @param source  数据码：`UI`（用户手点）/ `API` / `AI`（经契约层下发）
     */
    touch(summary: string, source: WorkspaceActionSource = 'UI'): number {
      const record = this.recordAction(summary, source)
      return record.version
    },

    /**
     * 只落时间线（失败/被拒回执与普通动作共用）。
     *
     * <p>为什么仍要记：模型下一轮必须看到「这一手被拒了」（`extra.recentActions`），否则会把
     * 被拒当成已改动继续推进 —— 只读壳里的写事件尤其如此（既有用例锁住这条）。
     * 失败回执另走 `ui_event_result` 到面板回执位（见 {@link dispatchUiEvent}）。
     */
    recordAction(
      summary: string,
      source: WorkspaceActionSource = 'AI'
    ): WorkspaceActionRecord {
      this.dataVersion += 1
      const record: WorkspaceActionRecord = {
        version: this.dataVersion,
        summary,
        at: Date.now(),
        source: normalizeWorkspaceActionSource(source)
      }
      this.recentActions = takeRight([...this.recentActions, record], WORKSPACE_ACTION_LIMIT)
      return record
    },

    /** 清空待同步动作（AI 发消息带上上下文后调用：动作只注入一轮，不重复累积）。 */
    clearRecentActions(): void {
      this.recentActions = []
    },

    /**
     * 注入到每轮 chat/tool-result 的 Agent Context。
     *
     * 键集 = 后端 `AiChatRequest.Context` 的六个顶层字段（page/taskType/step/taskId/taskStatus/extra），
     * 多余信息一律进 extra（`ContextFieldGate` 只把白名单键交给消费方）。`taskStatus` **必须顶层**：
     * 后端预检与域层使用这份真实业务状态，披露面不对 COMPLETED 单独特判 `start_export`。
     */
    buildContext(): AiChatContext {
      return {
        page: this.page,
        taskType: this.taskType,
        step: this.step,
        taskId: this.taskId,
        taskStatus: this.taskStatus,
        extra: {
          pageId: this.pageId,
          selectedDefs: [...this.selectedDefs],
          // 空勾选只有在「任务详情已应用」时才是权威空（用户清空）；未水合窗口按未同步处理，
          // 后端据此决定 [] 是否回落任务条目/历史（见 TaskSlotResolver/ContextBuilder 同一常量）。
          selectionSynced: isTaskDetailApplied(this.pageId, this.taskId),
          importMode: this.importMode,
          dataVersion: this.dataVersion,
          contractVersion: this.contractVersion,
          // 披露标签源 —— 只给后端的工具披露判定用，**刻意不进提示词**
          // （ContextBuilder.ALLOWED_EXTRA_KEYS 不含本键，见那里的刻意例外登记）。
          uiRegionCount: listAiRegions().length,
          // D0 Workbook 上下文：只在 excel-editor 页面上报，其他页面不含这两个键。
          ...(this.pageId === 'excel-editor'
            ? {workbookId: this.workbookId ?? '', workbooks: this.workbooks.map((item) => ({...item}))}
            : {}),
          // 契约联动：把"用户刚刚手点了什么"一并交给模型（只带最近若干条）
          recentActions: this.recentActions.map((record) => `${record.summary}（来源：${record.source}）`)
        }
      }
    },

    /** 完整快照（供 get_workspace_state 口径的展示与诊断）。 */
    snapshot(): WorkspaceSnapshot {
      return {
        page: this.page,
        pageId: this.pageId,
        taskType: this.taskType,
        step: this.step,
        taskId: this.taskId,
        taskStatus: this.taskStatus,
        selectedDefs: [...this.selectedDefs],
        selectionInitialized: this.selectionInitialized,
        importMode: this.importMode,
        workbookId: this.workbookId,
        workbooks: this.workbooks.map((item) => ({...item})),
        dataVersion: this.dataVersion
      }
    }
  }
})

// ── 页面能力注册表（非响应式，页面挂载/卸载时登记） ────────────────────────────

const pageHandlers = new Map<string, PageHandler>()

/**
 * 任务详情就绪探针名（与 `utils/frontend-tools.ts#TASK_DETAIL_READY_PROBES` 同源）：
 * 页面在 `GET /tasks/{id}` 应用完（选中集/条件/步骤/状态已 `enterPage`）后才置 true。
 *
 * 只在这里列两个向导页：其余页没有任务详情可等。本文件不 import utils/frontend-tools
 * （那边 import 本 store，反向依赖会成环），因此直接读注册表。
 */
const TASK_DETAIL_PROBES: Partial<Record<WorkspacePageId, string>> = {
  export: 'export.taskDetailReady'
}

/**
 * 任务详情是否已应用（= 当前的 `selectedDefs` 是页面真值而不是"还没水合"）。
 *
 * 无任务（新建流程）/非向导页/探针未注册或未就绪 ⇒ false = 未同步：此时空的 `selectedDefs`
 * 只是"还不知道"，后端不得把它当用户清空（否则会误抹任务里已落库的勾选）。
 */
function isTaskDetailApplied(pageId: WorkspacePageId, taskId: string | null): boolean {
  if (taskId === null) {
    return false
  }
  const probe = TASK_DETAIL_PROBES[pageId]
  if (!probe) {
    return false
  }
  const handler = pageHandlers.get(probe)
  if (!handler) {
    return false
  }
  try {
    return handler({}) === true
  } catch (error) {
      logCaughtError(error, 'stores/workspace.ts:465')
    return false
  }
}

/** 页面把能力反向暴露给 AI（AI 侧不 import 任何视图）。 */
export function registerPageHandler(name: PageHandlerName | string, handler: PageHandler): void {
  pageHandlers.set(name, handler)
}

export function unregisterPageHandler(name: PageHandlerName | string): void {
  pageHandlers.delete(name)
}

export function getPageHandler(name: PageHandlerName | string): PageHandler | null {
  return pageHandlers.get(name) ?? null
}

// ── 工作区事件总线（ui_event_result；面板订阅，工作区不反向依赖） ─────────────

type Subscriber = (payload: unknown) => void
const subscribers = new Map<string, Subscriber[]>()

export function onWorkspaceEvent(topic: 'ui_event_result', subscriber: Subscriber): () => void {
  const list = subscribers.get(topic) ?? []
  list.push(subscriber)
  subscribers.set(topic, list)
  return () => {
    const current = subscribers.get(topic)
    if (!current) {
      return
    }
    const index = current.indexOf(subscriber)
    if (index >= 0) {
      current.splice(index, 1)
    }
  }
}

export function emitWorkspaceEvent(topic: 'ui_event_result', payload?: unknown): void {
  for (const subscriber of (subscribers.get(topic) ?? []).slice()) {
    try {
      subscriber(payload)
    } catch (error) {
      logCaughtError(error, 'stores/workspace.ts:509')
    }
  }
}


// ── ui_event 统一分发（AI → 业务，与用户点击同一套 action） ───────────────────

/**
 * `ui_event download` 的下载请求上限（毫秒）：<b>代码同源</b> = `utils/time-constants.ts` 的
 * {@link HTTP_TIMEOUT_MS}（axios 单请求上限）。两者都是"拉字节"类请求、延迟分布同类，
 * 故不各写一个字面量。
 *
 * 为什么必须有上限：下载分支没有上界时，上游不响应会让这一步永久挂住 —— 它在
 * `dispatchUiEvent` 的 await 链上，于是"回灌给模型的结果"也一起被拖住
 * （等待没有上界、结局没人消费）。
 */
const DOWNLOAD_FETCH_TIMEOUT_MS = HTTP_TIMEOUT_MS

function ok(message: string): UiEventResult {
  return { handled: true, message }
}

function fail(message: string, userTextCode?: string): UiEventResult {
  return { handled: false, message, ...(userTextCode ? { userTextCode } : {}) }
}

/**
 * 异步终态结果（发布冲突明细）的回灌出口，与 {@link dispatchUiEvent} 同形同通道：
 * (1) 记入工作区动作（source=AI，随下一轮请求回到模型 = AI 保证通道）；
 * (2) `ui_event_result` 事件广播（AI 面板回执位，既有渲染位）。
 *
 * 为什么不在 run_job 的同步返回里等明细：发布作业分钟级才出终态，而 dispatch 链上有界等待
 * 是既有红线（与 download 分支同族），故冲突检出时（终态后）经本出口异步回灌。
 * 晚到结果只在发起任务仍是当前任务时写入工作区动作，避免切换后污染新任务上下文。
 */
export function reportUiEventResult(event: string, message: string, taskId: number | string): void {
  const workspace = useWorkspaceStore()
  if (workspace.taskId === toTaskIdText(taskId)) {
    workspace.touch(message, 'AI')
  }
  emitWorkspaceEvent('ui_event_result', { event, handled: true, message })
}

/**
 * 一次前端工具执行的**存活标记**（定义与完整说明见 `types/workspace.ts#UiEventLifetime`）。
 *
 * <p>本文件是既有 import 面（`@/stores/workspace` 的 `UiEventLifetime`）的再导出点；
 * 契约层（`dispatchUiEvent` / `runUiEvent`）在每次 await 之后读它，已作废的续体不再落
 * 任何工作区写入口。
 */
export type { UiEventLifetime } from '@/types/workspace'

/**
 * 只读态公共判据：与两向导 `isReadOnly` 同口径的契约层版，
 * 供 ui_event 写事件共用（守卫逻辑只此一份，各分支只传文案）。
 *
 * CANCELLED 必为只读；COMPLETED 须按类型核「最终作业」——导入侧预检查 0 错误即置 COMPLETED、
 * 但流程仍可继续，单看任务状态会把「预检查后继续导入」误判为只读而误伤 AI 驱动，故拉一次
 * 作业列表复核（GET，非写；仅在任务已 COMPLETED/CANCELLED 时才会触发这一跳）。
 */
async function isCurrentTaskReadOnly(workspace: ReturnType<typeof useWorkspaceStore>): Promise<boolean> {
  const status = workspace.taskStatus
  if (status === 'CANCELLED') {
    return true
  }
  if (status !== 'COMPLETED' || workspace.taskId === null || workspace.taskType === null) {
    return false
  }
  // 口径差明示：此处判「该类型**最近一条**作业 COMPLETED」；后端终态守卫
  // （JobService/TaskService 的 assertTaskNotFinalized）判「**存在任一** COMPLETED 最终作业」。
  // 发散方向仅「后端拒而前端放行」，且该状态在终态机下不可达（最终作业成功后任务即 COMPLETED、
  // 守卫拒新建；失败/取消均经 applyJobOutcome 联动改任务态），实际影响仅限遗留脏数据窗口。
  // 统一 finder 口径留待后续清理（本注释不改判定逻辑）。
  const finalJobType = workspace.taskType === 'IMPORT' ? 'PUBLISH' : 'EXPORT'
  const jobs = await jobsApi.listJobs(workspace.taskId).catch((error) => {
    logCaughtError(error, 'workspace:jobs:list')
    return null
  })
  const latest = find(jobs, (job) => job.jobType === finalJobType)
  return latest?.status === 'COMPLETED'
}

/** `undefined` 表示非任务作用域事件；`null` 是有效的空任务身份，二者不能合并。 */
function taskIdentityOfUiEvent(event: UiEvent, currentTaskId: string | null): string | null | undefined {
  switch (event.type) {
    case 'cancel_job':
      return currentTaskId
    default:
      return undefined
  }
}

/**
 * 分发 AI 侧发来的 ui_event。
 *
 * 每个分支都落到**与用户手点相同**的 API/action 上，因此 AI 驱动与手工操作
 * 的后端副作用完全一致（不新建"AI 专用后门"）。
 *
 * <p>模型代选/步骤推进事件已随对应工具删除；导航类
 * （`open_page` / `restore_task` / `export_started` …）、取消作业与刷新类不受影响。
 *
 * 契约联动：
 * - **成功/失败都记入工作区时间线**（`source=AI`，随下一轮请求回到模型）；任务作用域事件
 *   在等待后身份已切换时除外，避免旧任务结果写入新任务；
 * - 失败回执另经 `ui_event_result` 送面板回执位（`handled=false` + 原因文案）。身份切换只跳过
 *   工作区动作，业务结果与广播照常保留。
 *
 * @param lifetime 前端工具执行的存活标记（见 {@link UiEventLifetime}）。到点作废 ⇒ **不记动作、
 *   不回执**（时间线不得替一次已经回灌"超时"的动作背书）；缺省不传 = 行为不变。
 */
export async function dispatchUiEvent(
    event: UiEvent,
    lifetime?: UiEventLifetime,
    navigation?: AiTaskNavigationSource
): Promise<UiEventResult> {
  const workspace = useWorkspaceStore()
  const taskIdentity = taskIdentityOfUiEvent(event, workspace.taskId)
  const result = await runUiEvent(event, lifetime, navigation)
  if (typeof lifetime?.abandoned === 'boolean' && lifetime?.abandoned) {
    return result
  }
  if (taskIdentity === undefined || workspace.taskId === taskIdentity) {
    if (result.handled) {
      workspace.touch(result.message, 'AI')
    } else {
      workspace.recordAction(result.message, 'AI')
    }
  }
  emitWorkspaceEvent('ui_event_result', { event: event.type, ...result })
  return result
}

/**
 * `router.push` 的 NavigationFailure 收口。
 *
 * Vue Router 对"中止 / 取消 / 重复导航"**不 reject**，而是 resolve 一个 NavigationFailure：
 * - `aborted` / `cancelled` 是真实导航失败（浏览器取消、守卫拦截、被替换）⇒ `handled=false`；
 * - `duplicated` 表示目标已经一致 ⇒ 幂等成功，由调用方随后的身份复核继续把关。
 *
 * 不能因为 `workspace.taskId` 没变就把中止当成功：任务号相同不等于路由动作被执行过。
 */
function isNavigationPushFailed(result: unknown): boolean {
    if (!isNavigationFailure(result)) {
        return false
    }
    return !isNavigationFailure(result, NavigationFailureType.duplicated)
}

async function runUiEvent(
    event: UiEvent,
    _lifetime?: UiEventLifetime,
    navigation?: AiTaskNavigationSource
): Promise<UiEventResult> {
  const workspace = useWorkspaceStore()
  const taskStore = useTaskStore()
  try {
    switch (event.type) {
      case 'open_page': {
        const routeName = PAGE_ROUTES[event.page]
        if (isNavigationPushFailed(await router.push({ name: routeName }))) {
          return fail(`导航被中止（浏览器取消或路由守卫拦截），未进入${PAGE_LABELS[event.page]}`)
        }
        return ok(`已打开${PAGE_LABELS[event.page]}`)
      }
      case 'restore_task': {
        // 类型优先用事件里带的**权威值**（导航侧已由 `ensureTaskType` 钉过）；没带就当场补一次
        // 缓存优先的查询（未命中 GET）。查不到即 fail-closed：按列表兜底成 EXPORT 正是
        // "冷缓存下导入任务被送进导出向导"的根因。
        const taskType = event.taskType ?? (await taskStore.ensureTaskType(event.taskId))
        if (taskType === null) {
          return fail(`无法确认任务 #${event.taskId} 的类型（任务不存在或读取失败），未导航`)
        }
        const target = taskStore.resolveWizardRoute(event.taskId, taskType)
        if (navigation !== undefined) {
          workspace.beginPendingAiTaskNavigation({...navigation, targetTaskId: event.taskId})
        }
        if (isNavigationPushFailed(await router.push(target))) {
          if (navigation !== undefined) {
            workspace.clearPendingAiTaskNavigation()
          }
          return fail(`恢复任务 #${event.taskId} 的导航被中止（浏览器取消或路由守卫拦截），未进入向导`)
        }
        const isImport = target.name === ROUTE_NAMES.importWizard
        return ok(`已恢复到任务 #${event.taskId} 的向导（${isImport ? '导入' : '导出'}）`)
      }
      case 'cancel_job': {
        // 只读态守卫 —— 与页面侧「取消作业」守卫同根同口径
        // （异类型并发态下任务 CANCELLED 仍可能有在途作业，只读壳内不得再发取消）。
        if (await isCurrentTaskReadOnly(workspace)) {
          return fail('任务已结束，仅供查看，未取消作业')
        }
        const outcome = await taskStore.cancelJob(event.jobId)
        return outcome.handled ? ok(outcome.message) : fail(outcome.message)
      }
      case 'export_started': {
        if (isNavigationPushFailed(await router.push({
          name: ROUTE_NAMES.exportWizard,
          query: { taskId: String(event.taskId) }
        }))) {
          return fail('进入导出向导的导航被中止（浏览器取消或路由守卫拦截）')
        }
        return ok(`已进入导出向导（任务 #${event.taskId}）`)
      }
      case 'download': {
        const controller = new AbortController()
        const timer = setTimeout(() => controller.abort(), DOWNLOAD_FETCH_TIMEOUT_MS)
        void (async () => {
          try {
            const response = await fetch(event.url, { signal: controller.signal })
            if (!response.ok) {
              throw new Error(`Download failed: HTTP ${response.status}`)
            }
            saveBlob(await response.blob(), event.filename ?? 'download')
          } catch (error) {
            logCaughtError(error, 'workspace:ui-event:download')
            const reason = controller.signal.aborted
              ? `下载失败：${DOWNLOAD_FETCH_TIMEOUT_MS / 1000} 秒内未取回文件（已中止本次请求），未写入任何文件`
              : userFacingErrorText(error, translate('views.export.msg.downloadFailed'))
            ElMessage.error(reason)
          } finally {
            clearTimeout(timer)
          }
        })()
        return ok(`已发起下载 ${event.filename ?? event.url}`)
      }
      case 'refresh_tasks': {
        await taskStore.load()
        return ok('任务列表已刷新')
      }
      default: {
        const exhaustive: never = event
        return fail(`未支持的 ui_event：${JSON.stringify(exhaustive)}`)
      }
    }
  } catch (error) {
    return fail(`ui_event 处理失败：${userFacingErrorText(error, '请稍后重试')}`)
  }
}
