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
 * | get_workspace_state | `*` | READ | BACKEND |
 * | read_tool_result | `*` | READ | BACKEND |
 * | create_task | `*` | DANGER | BACKEND |
 * | download_export_files | `task:EXPORT/EXPORT` | READ | FRONTEND |
 * | navigate_to | `*` | READ | FRONTEND |
 * | generative_form | `*` | READ | FRONTEND |
 *
 * 在线导出文件编辑器、AI 表格工具与导入启动工具（`start_precheck` / `start_import` / `start_publish`）
 * 均已退出 AI 注册与披露，模型不可见；人工 SpreadGrid、人工编辑与下载不受影响。
 *
 * 选择经 GF 卡提交并由后端 `TaskService.selectDefs` 写入；导出筛选值只在启动确认卡中编辑并冻结，
 * 下游 `start_export` 的 DANGER 确认卡是人工围栏。
 * 增量执行兜底：越 scope 的调用即使被上游发起，后端也会拦截并回灌结构化错误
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
export type FrontendToolName =
    | 'download_export_files'
    | 'excel_navigate'
    | 'excel_state'
    | 'excel_edit'
    | 'excel_history'
    | 'excel_find'
    | 'excel_replace'

const EXCEL_RANGE_ARG = {
    name: 'range',
    type: 'object' as const,
    required: false,
    description: '可选 Range：row/col 为 0 基数据坐标，rowCount/colCount 必须为正整数'
}

const EXCEL_FIND_ARGS = [
    {name: 'workbookId', type: 'string' as const, required: true, description: '目标 Workbook ID（<taskId>:<defCode>），必须等于当前活动 workbookId'},
    {name: 'sheetName', type: 'string' as const, required: false, description: '可选工作表名称；与 sheetIndex 必须同时提供'},
    {name: 'sheetIndex', type: 'number' as const, required: false, description: '可选工作表索引，0 基；与 sheetName 必须同时提供'},
    EXCEL_RANGE_ARG,
    {name: 'searchString', type: 'string' as const, required: true, description: '必填非空查找字符串'},
    {name: 'matchCase', type: 'boolean' as const, required: false, description: '可选，默认 false'},
    {name: 'wholeCell', type: 'boolean' as const, required: false, description: '可选，默认 false'},
    {name: 'useWildcard', type: 'boolean' as const, required: false, description: '可选，默认 false'},
    {name: 'searchTarget', type: 'string' as const, required: false, description: 'VALUE、TEXT 或 FORMULA，默认 VALUE'},
    {name: 'searchOrder', type: 'string' as const, required: false, description: 'ROW 或 COLUMN，默认 ROW'}
]

/**
 * 交接型前端工具的帧路由集合：用于识别历史/在途 `ui_request_upload` 帧，
 * 不参与 `@Tool` / `ALL` / YAML / 前端工具描述披露。
 */
export const UI_HANDOFF_TOOLS: ReadonlySet<string> = new Set<string>(['ui_request_upload'])

/** 前端工具注册表。 */
export const FRONTEND_TOOLS: readonly FrontendToolDescriptor[] = [
    {
        name: 'download_export_files',
        displayName: '下载导出文件',
        description: '下载当前 EXPORT 任务已有导出文件：1 个编码生成单文件 xlsx，2 个及以上编码打包为一个 zip，不启动新导出。'
            + '调用前先读取 get_workspace_state 核对当前任务类型、导出文件清单与最近作业；仅当当前任务为 EXPORT、导出文件清单非空且包含全部请求 defCodes、最近作业不是 PENDING/RUNNING 时才调用；任一条件不满足时不得调用，直接说明当前状态、可用编码与下一步（无导出文件、作业尚未完成或可用编码）。'
            + '可用性以当前导出文件清单和预检回执为准；FAILED 任务已生成的部分文件可能可下载。'
            + '仅在用户明确下载既有文件时调用；浏览器已发起不等于已保存。',
        channel: 'FRONTEND',
        riskLevel: 'READ',
        scopePatterns: ['task:EXPORT/EXPORT'],
        args: [
            {name: 'taskId', type: 'string', required: true, description: '任务 ID 十进制字符串'},
            {name: 'defCodes', type: 'string[]', required: true, description: '配置定义编码列表（必填非空）'}
        ]
    },
    {
        name: 'excel_navigate',
        displayName: '导航 Excel',
        description: '仅在 excel-editor 页面切换当前任务条目内的 Excel 工作簿、工作表或选区。',
        channel: 'FRONTEND',
        riskLevel: 'READ',
        scopePatterns: ['page:excel-editor'],
        args: [
            {name: 'workbookId', type: 'string', required: true, description: '目标 Workbook ID（<taskId>:<defCode>）'},
            {name: 'sheetName', type: 'string', required: false, description: '可选目标工作表名称'},
            {name: 'sheetIndex', type: 'number', required: false, description: '可选目标工作表索引，0 基'},
            EXCEL_RANGE_ARG
        ]
    },
    {
        name: 'excel_state',
        displayName: '读取 Excel 结构',
        description: '仅在 excel-editor 页面读取当前活动 Workbook 与注册数据 sheet 的可信结构、表头列映射、合并区域和少量只读样本。',
        channel: 'FRONTEND',
        riskLevel: 'READ',
        scopePatterns: ['page:excel-editor'],
        args: [
            {name: 'workbookId', type: 'string', required: true, description: '目标 Workbook ID（<taskId>:<defCode>），必须等于当前活动 workbookId'},
            {name: 'sheetName', type: 'string', required: false, description: '可选目标工作表名称；与 sheetIndex 必须同时提供并匹配当前活动注册数据 sheet'},
            {name: 'sheetIndex', type: 'number', required: false, description: '可选目标工作表索引，0 基；与 sheetName 必须同时提供并匹配当前活动注册数据 sheet'},
            {
                name: 'range',
                type: 'object',
                required: false,
                description: '可选样本范围 ExcelWorksheetRange：包含表头的真实 0 基行列坐标'
            },
            {name: 'target', type: 'string', required: false, description: 'VALUE、TEXT 或 FORMULA，默认 VALUE，仅用于只读样本'},
            {name: 'maxRows', type: 'number', required: false, description: '样本最大行数，默认 10，范围 0..20'}
        ]
    },
    {
        name: 'excel_edit',
        displayName: '编辑 Excel 内容',
        description: '仅在 excel-editor 页面按真实工作表坐标顺序编辑普通数据。',
        channel: 'FRONTEND',
        riskLevel: 'WRITE',
        scopePatterns: ['page:excel-editor'],
        args: [
            {name: 'workbookId', type: 'string', required: true, description: '目标 Workbook ID（<taskId>:<defCode>），必须等于当前活动 workbookId'},
            {name: 'sheetName', type: 'string', required: false, description: '可选目标工作表名称；与 sheetIndex 必须同时提供并匹配当前活动注册数据 sheet'},
            {name: 'sheetIndex', type: 'number', required: false, description: '可选目标工作表索引，0 基；与 sheetName 必须同时提供并匹配当前活动注册数据 sheet'},
            {name: 'operations', type: 'object[]', required: true, description: '编辑操作数组（最多 50 个）；支持 SET_VALUES/CLEAR_VALUES/INSERT_ROWS/DELETE_ROWS/PAD/UPPER/LOWER/FILL_DOWN/COPY_RANGE'}
        ]
    },
    {
        name: 'excel_history',
        displayName: 'Excel 编辑历史',
        description: '仅在 excel-editor 页面撤销或恢复当前活动 Workbook 中已确认的 AI 编辑计划。',
        channel: 'FRONTEND',
        riskLevel: 'WRITE',
        scopePatterns: ['page:excel-editor'],
        args: [
            {name: 'action', type: 'string', required: true, description: 'UNDO 或 REDO'},
            {name: 'steps', type: 'number', required: false, description: '正整数，默认 1'}
        ]
    },
    {
        name: 'excel_find',
        displayName: '查找 Excel 内容',
        description: '仅在 excel-editor 页面的当前挂载 Workbook 内查找。',
        channel: 'FRONTEND',
        riskLevel: 'READ',
        scopePatterns: ['page:excel-editor'],
        args: EXCEL_FIND_ARGS
    },
    {
        name: 'excel_replace',
        displayName: '替换 Excel 内容',
        description: '使用与 excel_find 完全相同的查找条件并额外提供 replacement，由浏览器内部查找、预览并确认后才替换。',
        channel: 'FRONTEND',
        riskLevel: 'WRITE',
        scopePatterns: ['page:excel-editor'],
        args: [
            ...EXCEL_FIND_ARGS,
            {name: 'replacement', type: 'string', required: true, description: '必填替换文本，允许空字符串'}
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
 * - rejected：被规则拒绝执行（未做任何副作用，如写前前置条件失效）；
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
export type WorkspacePageId = 'tasks' | 'export' | 'import' | 'definitions' | 'data' | 'settings_ai' | 'excel-editor'

/** 一键恢复向导的目标（任务中心 → 导出向导）。 */
export type UiEvent =
    | { type: 'open_page'; page: WorkspacePageId }
    | { type: 'restore_task'; taskId: number | string; taskType?: TaskType }
    | { type: 'cancel_job'; jobId: number | string }
    | { type: 'export_started'; taskId: number | string }
    | { type: 'download'; url: string; filename?: string }
    | { type: 'refresh_tasks' }

/** ui_event 的 type 白名单（运行时校验用）。 */
export const UI_EVENT_TYPES: readonly UiEvent['type'][] = [
    'open_page',
    'restore_task',
    'cancel_job',
    'export_started',
    'download',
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
