/**
 * 工具契约（前端工具描述 + 可用性三级 + ui_event 协议）。
 *
 * 核对源：backend/.../ai/tools/AiTools.java（@Tool name/参数/风险/通道）、
 *         ai/tool/ToolScope.java（渐进披露标签）、ai/tool/ToolMeta.java（RiskLevel/Channel）
 *
 * **后端工具全集**
 *
 * | 工具 | scope | 风险 | 通道 |
 * |---|---|---|---|
 * | list_config_defs | `*` | READ | BACKEND |
 * | get_config_def | `*` | READ | BACKEND |
 * | list_tasks | `*` | READ | BACKEND |
 * | get_workspace_state | `*` | READ | BACKEND |
 * | check_job_status | `page:tasks`, `task:*` | READ | BACKEND |
 * | create_task | `*` | WRITE | BACKEND |
 * | start_export | `page:tasks`, `task:EXPORT/EXPORT` | **DANGER**（确认门） | BACKEND |
 * | download_export_files | `task:EXPORT/EXPORT` | READ | FRONTEND |
 * | navigate_to | `*` | READ | FRONTEND |
 * | select_definitions | `task:EXPORT/SELECT_DEFS` | **WRITE**（勾选即改任务项；不进确认门） | FRONTEND |
 * | confirm_step | `task:EXPORT` | **WRITE**（自动执行，不进确认门） | FRONTEND |
 * | generative_form | `*` | READ | FRONTEND |
 *
 * 在线导出文件编辑器（`open_export_file_editor`）与 AI 表格工具（读 5 / 写 3 + 撤销 1）已退出
 * AI 注册与披露：人工 SpreadGrid、人工编辑与下载不受影响。
 *
 * 导入任务的三个启动工具（`start_precheck` / `start_import` / `start_publish`）已退出 AI 注册与披露；
 * 它们只作为通用作业类型扩展点保留在 `AiToolNames` / `ConfirmTool`，模型不可见。
 *
 * 两处**已过期的旧口径**（勿再沿用）：① 四个 `start_*` 曾标 WRITE/BACKEND 且不进确认门，
 * S4.4e 裁决⑥ 已全部升为 `DANGER`（执行前挂起、前端渲染确认卡片，FR-5.3）；
 * ② `download_export_files` 曾被写成"唯一两个 FRONTEND 工具"之一，
 * S4.4d 起 `navigate_to`/`select_definitions`/`confirm_step` 也是 FRONTEND，
 * DC-15 起 `generative_form` 亦然（前端接入已落地：GF-B 在 `stores/ai.ts` 对 `frontend_tool_request`
 * 特判 + AiPanel 的 `FormRenderer` 渲染）。
 * ③ `confirm_step` 曾标 READ；R3-02 起按事实标 **WRITE**（推进导出向导时会先结算页面草稿）。
 * `select_definitions` 会改变配置选择，按事实标 WRITE；导出筛选值只在启动确认卡中编辑并冻结。
 * 三者仍是 FRONTEND 通道，通道判定优先于风险等级 ⇒ 不会因此新增确认门；
 * 它们的人围栏就是下游 `start_export` 的 DANGER 确认卡。
 * 增量执行兜底（DC-14 T1）：越 scope 的调用即使被上游发起，后端也会拦截并回灌结构化错误
 * （帧里 `tool_result.status=BLOCKED`）。
 */

import type {TaskType} from './task'
import type {ToolOutcome} from './sse'

/** 工具风险等级（ToolMeta.RiskLevel）。 */
export type ToolRiskLevel = 'READ' | 'WRITE' | 'DANGER'

/** 工具执行通道（ToolMeta.Channel）：FRONTEND 的副作用在浏览器，后端方法体只是哨兵桩。 */
export type ToolChannel = 'BACKEND' | 'FRONTEND'

/**
 * 前端工具可用性三级（kimi 蓝本 utils/frontend-tools 的三级兜底，TS 化）：
 * - available：当前页面 handler 已注册，工具可真执行（打开编辑器/触发下载/页面跳转）；
 * - degraded：handler 缺失但存在降级路径（返回说明文本让模型改用后端工具或提示用户手点）；
 * - unavailable：当前页面根本不该出现该工具，或参数不合法（返回明确失败说明，不静默）；
 */
export type ToolAvailability = 'available' | 'degraded' | 'unavailable'

/** 工具参数声明（用于执行前校验与说明文本生成）。 */
export interface ToolArgSpec {
    name: string
    /** 与后端 @ToolParam 一致的基本类型（`string[]` = 后端 `String[]`；object = 嵌套契约对象） */
    type: 'string' | 'number' | 'boolean' | 'string[]' | 'object' | 'object[]'
    required: boolean
    description: string
}

/** 前端工具描述（只描述前端工具；后端工具由后端自动披露）。 */
export interface FrontendToolDescriptor {
    name: FrontendToolName
    displayName: string
    description: string
    channel: 'FRONTEND'
    riskLevel: ToolRiskLevel
    /** @ToolScope 标签，决定在哪些页面/步骤可用 */
    scopePatterns: string[]
    args: ToolArgSpec[]
}

/** 前端工具名（与后端 @Tool(name=...) 严格同名）。 */
export type FrontendToolName = 'download_export_files'

/**
 * 交接型前端工具的帧路由集合（当前 AI 工具集已无生产者；保留为未来重新登记时的扩展点，
 * 不参与 `@Tool` / `ALL` / YAML / 前端工具描述披露）。
 */
export const UI_HANDOFF_TOOLS: ReadonlySet<string> = new Set<string>(['ui_request_upload'])

/** 前端工具注册表。 */
export const FRONTEND_TOOLS: readonly FrontendToolDescriptor[] = [
    {
        name: 'download_export_files',
        displayName: '下载导出文件',
        description: '下载指定配置项的既有导出文件（前端执行）：1 个编码直出单文件 xlsx，2 个及以上编码打包为单个 zip；不打开在线编辑器，也不启动新的导出。'
            + '前置：EXPORT 任务已有成功导出作业/导出文件。只在用户明确提出下载/获取文件意图时调用。'
            + '任务已完成（COMPLETED）本身不是授权，不要用它替代 start_export，也不要仅凭状态自动下载。浏览器下载结局未确认时如实说明，不把已发起当作已保存。',
        channel: 'FRONTEND',
        riskLevel: 'READ',
        scopePatterns: ['task:EXPORT/EXPORT'],
        args: [
            {name: 'taskId', type: 'number', required: true, description: '任务ID'},
            {name: 'defCodes', type: 'string[]', required: true, description: '配置定义编码列表（必填非空）'}
        ]
    }
] as const

/** 按名字取前端工具描述。 */
export function findFrontendTool(name: string): FrontendToolDescriptor | null {
    return FRONTEND_TOOLS.find((tool) => tool.name === name) ?? null
}

/**
 * 前端工具执行结局（批 A：由 3 态**加宽**为线缆既有的 8 态，与 `types/sse.ts` 的
 * `ToolOutcome` 同源别名，不新造枚举）：真实结局维度，与 `ToolAvailability`
 * （可用性：available/degraded/unavailable）**正交**。
 * - ok：已确认成功；
 * - failed：**确定性失败** —— 执行器 throw、handler 结构化 `{ok:false}`、契约层/守卫拒绝；
 * - rejected：被规则拒绝执行（未做任何副作用，如快照闸 / 写前前置条件失效）；
 * - blocked：越权限/越上下文，未执行；
 * - timeout：预算到期且**可判定未完成**（非下载类）；
 * - cancelled：用户/整轮取消；
 * - unknown：**结局未知** —— 已发起/已受理但时限内无法确认真实结局（仅下载类白名单）；
 * - skipped：上游确定性失败导致本工具未执行。
 */
export type FrontendToolOutcome = ToolOutcome

/**
 * 前端工具的执行结果（回灌给后端的文本 + 本地痕迹）。
 *
 * `outcome` 是结局的唯一权威维度（8 态；未知不等于失败），不另存布尔 ok 镜像。
 */
export interface FrontendToolExecution {
    availability: ToolAvailability
    /** 执行结局（8 态，批 A 加宽；未知不等于失败）。 */
    outcome: FrontendToolOutcome
    /** 机器码（批 A additive；闭集见 `utils/ui-receipt.ts#UI_CODES`，只在前后端/台账流动）。 */
    code?: string
    /** 结局补充说明（unknown 的原因 / failed 的原因），可选。 */
    reason?: string
    /**
     * 回灌给模型的说明文本（POST /api/ai/frontend-tool-result 的 result）。
     * 结局信息走 `outcome` 字段而非文本编码（D11：不加 `[unknown]` 类机器前缀）。
     */
    result: string
    /** 用户摘要与模型 result 分离，不随前端结果回灌。 */
    userTextCode?: string
    userTextArgs?: Record<string, string | number>
}

// ── ui_event 协议（AI → 工作区，deepseek 蓝本 workspaceContract 的形态 + 版本号） ──

/** 契约版本号：AI 面板与工作区各自演进时用于兼容判定。 */
export const WORKSPACE_CONTRACT_VERSION = 1

/** 可被 AI 驱动的页面标识（与 ToolScope 的 page:* 标签一致）。 */
export type WorkspacePageId = 'tasks' | 'export' | 'import' | 'definitions' | 'data'

/** 一键恢复向导的目标（任务中心 → 导出向导）。 */
export type UiEvent =
    | { type: 'open_page'; page: WorkspacePageId }
    | { type: 'restore_task'; taskId: number | string; taskType?: TaskType }
    | { type: 'goto_step'; step: string }
    | { type: 'select_defs'; task: 'export'; defCodes: readonly string[] }
    | { type: 'cancel_job'; jobId: number | string }
    | { type: 'export_started'; taskId: number | string }
    | { type: 'download'; url: string; filename?: string }
    | { type: 'refresh_defs' }
    | { type: 'refresh_data'; defCode?: string }
    | { type: 'refresh_tasks' }

/** ui_event 的 type 白名单（运行时校验用）。 */
export const UI_EVENT_TYPES: readonly UiEvent['type'][] = [
    'open_page',
    'restore_task',
    'goto_step',
    'select_defs',
    'cancel_job',
    'export_started',
    'download',
    'refresh_defs',
    'refresh_data',
    'refresh_tasks'
]

/**
 * 工作区动作来源的数据码（契约事件与 AI 上下文标注用）。
 *
 * <p>统一为 `UI` / `API` / `AI`；旧中文码 `'界面'` 已退场（读入侧不再识别）。
 */
export type WorkspaceActionSource = 'UI' | 'API' | 'AI'

/** 任意来源取值 → 数据码。缺失/未知一律归一为 `UI`（与旧默认同义）。 */
export function normalizeWorkspaceActionSource(raw: unknown): WorkspaceActionSource {
    if (raw === 'API') {
        return 'API'
    }
    if (raw === 'AI') {
        return 'AI'
    }
    return 'UI'
}

/**
 * 一次工作区动作记录（deepseek 蓝本 workspaceContract 的事件形态 + 版本号）。
 *
 * 唯一用途：下一轮 AI 请求的 `context.extra.recentActions` —— 让模型知道用户刚刚手点了什么
 * （契约联动：工作区动作经契约层同步进 AI 上下文）。
 */
export interface WorkspaceActionRecord {
    /** 动作发生后的数据版本号（单调自增，与 dataVersion 同源） */
    version: number
    /** 中文动作摘要（展示文案，同时也是给模型看的一句话） */
    summary: string
    /** 时刻（epoch 毫秒） */
    at: number
    source: WorkspaceActionSource
}

/** 一轮对话最多携带的历史动作条数（只带最近若干条，避免上下文膨胀）。 */
export const WORKSPACE_ACTION_LIMIT = 5
