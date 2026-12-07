/**
 * AI 可视可操作专项：上传交接的活动态（设计稿 §3.9）。
 *
 * 上传交接只依赖"页面入口是否还在"，刷新后**可以继续**（`status` 由区域是否仍注册决定）。
 *
 * 只活在浏览器内存（不进镜像）：`toolCallId/runId` 是重建所需的全部身份信息。
 *
 * <p>活动态只有四种；`uploaded/failed/cancelled` 是 ToolPart 的展示派生态，由 B08 组件通过
 * `UploadHandoffDisplayStatus` 呈现，不写入本接口或 store。
 */
export type ActiveUploadHandoffStatus = 'waiting' | 'uploading' | 'unsupported' | 'missing'

/** 上传交接的展示态：活动四态 + 只从 ToolPart 派生的终态。 */
export type UploadHandoffDisplayStatus =
  | ActiveUploadHandoffStatus
  | 'uploaded'
  | 'failed'
  | 'cancelled'

export interface ActiveUploadHandoff {
    toolCallId: string
    runId: string | null
    /**
     * 上传入口的 ref（区域声明的 `uploadEntry` 或模型显式给的 ref）。
     *
     * <p>`null` = 模型没指定入口，且重建那一刻区域尚未注册（刷新时路由页是懒加载的）。
     * 这种交接**不是死卡**：落点按区域实况惰性解析（`resolveUploadRegion(null)` 取区域声明的
     * `uploadEntry`），区域注册后判据自动复原（A09）。
     */
    ref: string | null
    /** 收窄后的扩展名（缺省 = 页面允许的 .xlsx/.zip） */
    accept: string[] | null
    /**
     * - waiting：主按钮可点（含取消或失败后的真实重试）
     * - uploading：picker 已同步打开，选择或文件交接仍在途
     * - unsupported：浏览器不支持 picker（主按钮禁用）
     * - missing：刷新后区域已不在该页（主按钮禁用，只能放弃）
     */
    status: ActiveUploadHandoffStatus
    /** 状态原因（展示给用户的一句话） */
    reason: string | null
    /** 已选文件名（只回 basename，≤64 字符） */
    filename: string | null
}
