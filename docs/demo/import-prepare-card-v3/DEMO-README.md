# 上传配置并启动预检作业 可交互 Demo（V3）

本目录是仓外只读演示夹具，不是生产实现，也不代表新增了生产协议或接口字段。业务文案来自 `DEMO-K31-DESIGN.md` V3 与 `DEMO-V3-REVISION.md` 的 K3 定稿；顶部 `Demo 场景` 控制区、场景选项、重置/语言按钮及 mock 请求计数仅属于 demo，不进入正式卡。

## 文件

- `index.html`：单文件可交互 demo（Tailwind CDN + 原生 HTML/CSS/JS，无构建依赖）。
- `DEMO-README.md`：本说明。

## 启动

直接双击打开 `index.html`，或使用任意静态文件服务器托管本目录后访问 `index.html`。页面需要联网加载 Tailwind CDN（`https://cdn.tailwindcss.com`）。Demo 不调用真实前后端，不上传真实文件到服务器，也不在浏览器解压 ZIP、读取 Excel 内容或按文件名匹配配置编码。

所有场景都在 `Demo 场景` 下拉框切换；`重置场景` 重置当前场景的 phase、文件、删除选择、错误、未匹配、generation、jobId 与 mock 计数；`中文 / EN` 切换全部中英文文案。控制器下方 JSON 为 demo mock 调用计数（`POST /api/files`、`POST /tasks/{taskId}/files/upload`、`GET /api/tasks/{taskId}/files`、`confirm`、`jobId`），用于观察选择/勾选/切换/删除是否零请求、主按钮是否才两段上传、连击是否只产生一次虚拟请求。

## V3 结构要点

- 全卡同一时刻只有一个 `activeError`，位于 `选择文件` 输入框下方、表格上方；优先级：`overLimitZip` → `overLimitExcel` → `modeMismatchFiles` → `emptyFile` → `uploadFailed` → `uploadUnknown` → `reconcileUnknown` → `submitFailed` → `downloadFailed` → `unmatchedFiles` → `taskSwitched`。重试/核对/下载模板动作按钮放在该错误文字旁。
- 卡内字段名称齐全：`文件类型`（可见 legend）、`选择文件`（label）、`待上传文件`（表 caption + aria-label）、`全选`、`删除选中`；表格列严格为复选框 / 序号 / 文件名 / 操作，操作列只有 `删除`。
- 表格右上固定显示 `已选 {selected}/{max}；已上传 {uploaded}/{max}`：`selected` 是本地文件行总数（含超额、不匹配、失败，不是勾选数），`uploaded` 是后端已接受数，`max = ZIP ? 1 : configCount`。
- 空表保留工具栏和表头，显示 `尚未选择文件。`；全选/删除选中禁用，文件选择可用，主按钮禁用。
- 复选框与 `selectedForDeletion` 只服务删除：支持全选、半选（indeterminate）、`删除选中` 与单行 `删除`；不参与上传或 `canSubmit`，不影响主按钮上传范围。选择、勾选、全选、删除、切换模式均零上传请求。
- 模式切换保留全部本地文件与删除选择；超额或模式不匹配保留文件并禁用选择和提交，删除或切回后按统一规则恢复；旧回包由 `generation + localId + opToken` 隔离。
- 不显示成功横幅、“已上传”标签、取消成功提示；取消只关闭业务卡且不虚假回滚；确认卡批准后才进入 PENDING + jobId。

## Demo 场景（文案逐字来自 K3 V3）

| 场景选项（中文） | Scenario（English） | 演示方式 |
| --- | --- | --- |
| 单配置：Excel 单文件 | Single definition: one Excel file | 默认 EXCEL；选择 `.xlsx` 仅本地追加、零请求；点 `上传并继续` 两段上传成功后出现独立确认卡 |
| 单配置：ZIP 单文件 | Single definition: one ZIP archive | 单配置同样显示 ZIP；选择一个 `.zip`，浏览器不解压，主按钮上传 ZIP 本身 |
| 多配置：Excel 多文件 | Multiple definitions: multiple Excel files | 多配置 EXCEL `multiple=true`；可一次选择多个文件，全部本地暂存，主按钮逐文件独立上传，全部接受后出确认卡 |
| 多配置：ZIP 单文件 | Multiple definitions: one ZIP archive | 多配置切 ZIP 后 `multiple=false`、最多一个；后端 mock 返回 matched/unmatched，前端不计算 |
| 空文件：后端拒绝 | Empty file: rejected by backend | fixture 预置 0 B 本地文件；点主按钮仍由后端拒绝，唯一错误区显示空文件错误并禁用提交，可删除后重选 |
| 选择后未发请求 | No request after selection | 空选择开始；选择文件、切换模式、删除文件后 mock 文件服务/任务上传计数均保持 0 |
| 提交才执行上传 | Upload starts only on submit | fixture 预置本地 `.xlsx` 待上传，选择时零请求；点主按钮才出现两段上传请求 |
| 超过配置项数量 | More files than configuration items | 两配置 EXCEL 预置 3 个本地文件；全部保留，右上如实显示 `已选 3/2`，唯一错误区显示超过配置项数量错误；删除至 2 个恢复提交 |
| 单配置多选 | Multiple selections for one definition | 单配置预置 2 个 `.xlsx`，不静默取首个；全部保留并判超额，删除到 1 个后提交恢复 |
| ZIP 多选 | Multiple ZIP archives | ZIP 模式预置 2 个 `.zip`，全部保留并显示 ZIP 最多一个，删除到 1 个后提交恢复 |
| 模式切换保留本地文件 | Switch mode and keep local files | 预置 2 个本地 `.xlsx`；切换 ZIP 后文件全部保留，按新模式重新判定；切回 EXCEL 恢复合法 |
| 切换后模式不匹配 | Mode mismatch after switching | 预置本地 `.zip` 在 EXCEL 模式；唯一错误区显示不匹配文件名，禁用选择与提交；删除该行或切到 ZIP 可恢复 |
| 删除后恢复选择与提交 | Restore selection and submission after removal | 两配置预置 1 个合法 `.xlsx` 与 1 个不匹配 `.zip`；删除不匹配行后选择与提交自动恢复 |
| 移除后重新选择 | Remove and reselect | 预置本地 `.xlsx`；删除后本地行消失（无删除请求），重新选择新文件产生新 localId 与新代次 |
| 上传中 | Upload in progress | 两配置预置 2 个慢上传本地文件；点主按钮后文件名格显示上传中…，主按钮 spinner 且禁用，模式/复选框/删除/提交禁用，取消可用 |
| 部分失败保留成功文件 | Partial failure with successful files kept | 预置一成功一失败；主按钮上传后成功文件保留，唯一错误区聚合显示失败文件名并提供重试动作；不出现确认卡 |
| 全部失败 | All uploads failed | 预置两个必失败文件；主按钮上传后唯一错误区聚合显示全部失败文件名并提供重试；重试成功后按当前集合恢复可提交 |
| 失败重试与未知结果核对 | Retry failure and reconcile unknown result | 预置失败行与两个未知行；重试失败文件、重新核对未知文件：存在则完成，不存在才转为失败并可重试 |
| 重选代次隔离 | Generation isolation after reselection | 预置慢上传本地文件；主按钮上传中点取消/重置/切换场景，旧回包到达被 generation + localId + opToken 丢弃 |
| 后端返回未匹配文件 | Backend returns unmatched files | fixture 为已接受 ZIP 并携带后端 `unmatchedFiles`；唯一错误区显示后端名称且不宣称用于预检；主按钮直接进入确认卡 |
| 上传完成可提交 | Upload complete and ready to submit | fixture 文件已全部上传；无成功横幅、无已上传标签；主按钮直接进入独立确认卡，不再发上传请求 |
| 提交中防重复 | Prevent duplicate submissions | 预置 2 个本地文件；连击主按钮只产生一轮文件服务/任务上传；确认卡连击 `启动预检作业` 只产生一次 confirm 请求和一个 jobId |
| 独立确认预检作业 | Independent precheck confirmation | 已上传文件点主按钮出现独立确认卡；确认卡点 `启动预检作业` 后才进入 PENDING + jobId |
| 上传卡取消 | Cancel upload form | 预置慢上传文件；主按钮上传中或编辑态点 `取消`，业务卡关闭，不出现确认卡、不启动作业、无取消成功提示 |
| 确认卡取消 | Cancel precheck confirmation | 进入独立确认卡后点 `取消`，业务卡关闭、无 jobId、不启动预检，已上传事实保留 |
| PENDING 收尾 | PENDING completion | 主按钮进入确认卡，确认启动成功后显示 `预检作业已启动`、jobId 与 PENDING，无后续按钮、无轮询 |
| 同类错误仅提示一次 | One message per error category | 单配置预置 2 个超额 `.xlsx` 与 1 个不匹配 `.zip`；唯一错误区只显示最高优先级超额错误，修复后才显示不匹配错误 |
| 错误位于文件选择下方 | Error below file chooser | 预置失败文件；唯一错误区位于文件输入下方、表格上方，错误动作 `重试` 也在该区，文件行不重复错误文本 |
| 表格字段与列定义 | Table fields and columns | fixture 2 个本地文件；查看 `文件类型`、`选择文件`、`待上传文件`、`全选`、`删除选中` 以及复选框/序号/文件名/操作四列 |
| 全选与批量删除 | Select-all and bulk delete | 预置 3 个本地文件；勾选多行或全选后点 `删除选中`，只删除勾选行，无删除 API，其余文件保留、序号重排、计数与按钮重算 |
| 空表与计数 | Empty table and counters | 初始空选择：显示 `尚未选择文件。` 与 `已选 0/2；已上传 0/2`；全选/删除选中禁用，文件选择可用，主按钮禁用 |
| 已选与已上传计数 | Selected and uploaded counters | 预置 1 个已上传 + 1 个待上传；观察 `已选 2/2；已上传 1/2`；主按钮重试待上传文件后计数变化，切换 ZIP 时 max 变 1 且计数如实保留 |

## 额外失败夹具（使用 K3 V3 错误文案逐字标识）

| 场景选项 | 说明 |
| --- | --- |
| 上传失败，请重试失败文件。 | `ai.importPrepare.submitFailed`；首次点主按钮模拟上传请求失败，保留本地文件并显示唯一错误区错误，错误区 `重试` 或主按钮重试 |
| 预检作业启动失败，请重试。 | `ai.importPrecheckConfirm.failed`；首次点 `启动预检作业` 失败并留在确认卡正文下方显示唯一失败提示，重试成功后进入 PENDING |

## 边界

- 页面 `Demo 场景` 区域与 mock 计数仅为 demo fixture，不代表生产已存在新协议字段或新接口。
- 前端只暂存本地候选文件，不解压、不读取 Excel 内容、不做内容匹配；仅做 V3 规定的数量上限、扩展名模式不匹配判定、表格字段/计数/删除选择与唯一错误呈现，具体上传结果由 mock 后端返回。
- 无成功横幅、无“已上传”状态标签、无取消成功提示；取消只关闭业务卡，不宣称删除或回滚服务端文件。
- 额外两个失败夹具直接采用 K3 V3 错误文案作为选项标签，未新造产品文案。
- 该 demo 不修改仓库、不提交、不连接真实后端/模型。
