# biz-B23 独立复审（最终：B10 rebase + 前端空选联动）

## 最终结论

**APPROVED**

本报告替代此前仅覆盖后端 4 文件的复审结论。当前完整 diff 已包含 B10 rebase 后的前端联动，后端 4 文件语义与此前批准逐字节一致；可进入 K3 增量终审，但后端与前端必须按 K3 要求原子合入。

## 0. 对象与指纹

- 仓库根：`<REPO_ROOT>`
- 实际 worktree：`<REPO_ROOT>/.worktrees/std-biz-b23`
- HEAD：`9f136104404cd21ba9679564c62aa0d7cdb68f6c`（`合并导出筛选校验与交互整改`，含 B10）
- 文件集合：6 个 `M`（后端 4 + 前端 2），无新增/删除/未跟踪文件
- 规模：13 hunks，`+118/−49`
- `diff/biz-B23.diff` SHA-256：`9373eff2332d22501bb5c3c90337a30b336d8762b0243c4f6d7f975c44cc8b1e`
- `diff/biz-B23.stat` SHA-256：`aa86e1c95a2082f3aeb8b51d00151087f3df4e3e9960738a8a00193d36f3932f`
- 归档 vs 实时：`git diff` 与归档 diff 逐字节一致；`git diff --stat` 与归档 stat 逐字节一致
- `git diff --check`：exit 0
- 后端-only diff：8 hunks，SHA-256 `7417694c3c47afeffb5a8850762b8fc9d13bf0b5b460c719d16ba449d6733cad`，与 rebase 前已批准的后端 diff **逐字节相同**
- 前端-only diff：5 hunks；仅 `ExportWizardView.vue` 与 `export-wizard-selection-initialized.spec.ts`

## 1. 后端 4 文件：维持此前批准

后端-only diff 的 SHA-256 与 rebase 前完全相同，因此以下此前逐 hunk 批准的语义未被 rebase 改变：

- `TaskService.selectDefs`：空集在 `lockForUpdate` + `assertTaskNotFinalized` 之后、任何写之前以 `CodedIllegalArgumentException(BAD_REQUEST)` 拒绝；既有 items/settings/step 不变。
- `TaskService.selectDefs`：`LinkedHashSet` 去重保序，删除与插入共用去重列表；唯一非空选择路径不变。
- `TaskService.setImportMode`：复用 `readSettings`；坏 settings fail-closed（`TASK_SETTINGS_UNREADABLE`），原 JSON 不变；合法模式只覆盖 `importMode`，保留 `aiCreateKey`/`aiCreateRun`。
- `TaskSseService.publish`：`ObjectNode.putNull` 输出显式 `data:null`；非 null 仍 `valueToTree` 同 mapper 序列化；本机扇出/跨实例发布/失败口径不变。
- 冻结项未扩：`RedisTaskEventBus`、`delete` N+1、锁顺序、409、重试、回声、帧终态均无 diff；`deleteAllByTaskId`、下游显式空集、`publish` 的 `type == null` 均未新增处理。

## 2. 前端联动：符合 K3 精确行为

### 2.1 `ExportWizardView.vue`

- `DefSelector` 的 `v-model="selectedDefs"` 改为 `:model-value="selectedDefs"`，保留既有 `@update:model-value="onUserSelectionChanged"`。handler 成为该事件写入 `selectedDefs` 的唯一入口，Vue 不再在 handler 之前把父状态写成空数组。
- `onUserSelectionChanged` 在既有 `isReadOnly || taskId === null` 守卫之后、`selectedDefs.value = [...]` 之前增加 `if (codes.length === 0) { return }`。
- 空数组事件的实际效果：
  - 不取消最后一个已选项（父状态与 `DefSelector` 的 `modelValue` 均保持）；
  - 不写本地 `selectedDefs` / workspace / 草稿；
  - 不置新的 `selectionInitialized` 事实；
  - 不调度 600ms 防抖保存，不调用 `selectDefs`；
  - 不新增 warning/error/toast/提示。
- 非空改选继续走原顺序：`selectedDefs` → `selectionInitialized` → workspace → `syncSelectedDefsToWorkspace` → `saveSelectionDraft` → `scheduleSelectionSave`；保存链、防抖和串行队列未改。
- `selectionInitialized` 注释同步为：用户取消最后一项不发空数组、保持最后已选；服务端显式空集仍可恢复并保持为空。没有扩展下游显式空集分支。

### 2.2 测试 `export-wizard-selection-initialized.spec.ts`

- 旧用例 `用户清空后防抖保存空集（真实落库）` 被替换为 K3 指定的单 `it`：
  `用户取消最后一项时保持已选状态且不发送空自动保存`。
- 该 `it` 沿用 `.def-selector-stub` 发出 `[]`、推进 600ms，断言：
  - `DefSelector` 的 `modelValue` 仍为 `['DEF_A']`；
  - `workspace.selectedDefs` 仍为 `['DEF_A']`；
  - `api.selectDefs` 未被调用；
  - `ElMessage.warning` / `ElMessage.error` 无新增调用。
- 测试没有 mock `logCaughtError` 或保存队列；旧“清空即落库”的测试已删除，没有保留旧语义兼容用例。
- 施工报告记录该单 `it` 先 RED（无守卫时 `expected [] to deeply equal ['DEF_A']`）后 GREEN（1 passed / 13 skipped），并说明只跑该 `it`、未整 spec/批量。

## 3. B10 修复未丢

- HEAD `9f136104` 即 B10 合入提交；`ExportWizardView.vue` 的 B10 相关代码仍在（如 `excelIssueText` 的导入与使用），前端 diff 只叠加 11 行选择绑定/守卫/注释，没有回退 B10 的导出筛选校验或交互整改。
- rebase 后后端-only diff 指纹未变，前端仅 2 文件；`git status` 无 B10 文件被覆盖或删除。

## 4. 验证与证据

| 项 | 结果 |
| --- | --- |
| 后端 `test-compile` | 源码 08:21:40；`target/classes` 08:25:15、`target/test-classes` 08:25:48，晚于源码；施工报告称 EXIT=0 |
| 前端 `typecheck` / `lint` / `build` | 施工报告称均 EXIT=0；`ExportWizardView.vue` 08:23:10、`frontend/dist/index.html` 08:24:46，build 产物晚于源码 |
| 前端单 `it` | 施工报告：RED 1 failed / 13 skipped，GREEN 1 passed / 13 skipped；未整 spec、未批量 |
| 后端既有 surefire | `validModesUpdateOnlyImportModeAndPreserveMarkers` 与 `nullDataPublishesExplicitJsonNull` 的 XML 仍为 1 test / 0 failure/error（生成于 rebase 前） |
| 基线红测试 | `TaskSseServiceTest#taskFrameFormatIsUnchanged` 仍为基线红（Long→字符串断言），**未写成 PASS**，未修改 |
| `git diff --check` | EXIT=0 |

**NOT_RUN**：真实浏览器中的取消最后一项/筛选提交/步骤推进/作业创建/下载；真实 HTTP `POST /select-defs`、`PUT /import-mode`；真实 SSE/Redis/Cluster/多实例；PostgreSQL；全量测试套件。后端 4 个行为测试在 rebase 后未重跑（仅 test-compile），但其 diff 与 rebase 前逐字节一致。

## Strengths

- 后端 4 文件在 rebase 后保持逐字节不变，此前对空选拒绝、去重保序、settings fail-closed、SSE 显式 null 的批准仍然成立；冻结项没有被顺手扩大。
- 前端修复精确命中 K3 的跨层问题：单向 `:model-value` 消除 Vue 在 handler 前的自动写入，空数组守卫位于所有本地/workspace/草稿/初始化/保存副作用之前。
- 空选路径做到“保持最后已选 + 不写空态 + 不发 API + 不加提示”；非空路径的赋值、workspace 同步、草稿与防抖顺序未变。
- 测试替换而非叠加：旧“清空即落库”用例被 K3 指定的单 `it` 取代，断言覆盖 modelValue、workspace、API 未调用与无新增 warning/error，未降低其他用例。
- B10 的 `ExportWizardView` 整改保留，未被 rebase 或本批前端改动回退。
- 证据边界诚实：基线红帧测试未写成 PASS；真实浏览器/HTTP/SSE/Redis/PostgreSQL 均标 `NOT_RUN`。

## Issues

### Critical

无。

### Important

无。此前报告中的“前端空选自动保存会 400”跨层问题已由本次前端联动关闭。

### Minor

1. **前端单 `it` 的 RED/GREEN 目前只有施工报告记录**，没有保留终端日志或独立报告；测试代码与当前实现静态上符合预期，但独立证据强度弱于后端 surefire。K3 增量终审可接受报告，或要求补一份单 `it` 输出留档。
2. **后端 4 个行为测试在 rebase 后未重跑**；最终证据是 test-compile + 与 rebase 前逐字节相同的后端 diff。后端 diff 未变，风险低，但 rebase 引入的 main 周边变化未被这些测试重新覆盖。
3. **前端测试未直接断言草稿与 `workspace.selectionInitialized`**：当前守卫位置在二者之前，静态代码可证；K3 指定的四个断言（modelValue、workspace.selectedDefs、API 未调用、无新增提示）已满足，测试仍可再增强。
4. **`persistStepData`/`goStep` 等其他保存路径在“服务端显式空集”状态下仍可能落 `[]`**：这是 K3 明确未扩的下游显式空集问题；当前手动选空路径已被 handler 拦截，真实 HTTP 未运行，本批不要求扩大。
5. **前端 `typecheck`/`lint` 无保留日志**；build 产物时间戳晚于源码，报告称 exit 0，证据以报告为主。

## Recommendations

1. 按 K3 要求将后端与前端**原子合入**，不得单独合入后端 4 文件。
2. 进入 K3 增量终审时携带本报告、完整 6 文件 diff/stat、前端单 `it` 的 RED/GREEN 输出；如 K3 要求，可补留单 `it` 日志（不要整 spec 或批量）。
3. 真实浏览器/HTTP/SSE/Redis/PostgreSQL 联调仍应独立执行；本批只批准静态与定向单测边界。
4. `deleteAllByTaskId` 死方法、下游显式空集分支、`type == null` 防御仍按 K3 留待后续批次，不并入本批。
5. 基线红测试 `taskFrameFormatIsUnchanged` 另项处理，不得在本批修改或写成 PASS。

## Assessment

**APPROVED**。

- 完整 diff 为 6 文件、13 hunks、`+118/−49`；后端 4 文件 diff 与 rebase 前批准逐字节一致，前端联动符合 K3 指定的单向绑定、空数组守卫、保持最后已选、不发空自动保存、无新增提示。
- 测试已替换为指定的单 `it`，覆盖 modelValue、workspace、API 未调用与无新增 warning/error；B10 修复未丢；冻结项与下游范围未扩大。
- 无 Critical/Important 阻断。可进入 K3 增量终审；本结论不替代真实浏览器/HTTP/SSE/Redis 验收，也不把基线红测试写成 PASS。
- 本次复审未修改代码/测试/报告，未运行测试、构建或服务，未派子 agent。

## declined to judge

- 真实浏览器中取消最后一项的渲染、toast/交互表现与 B10 导出筛选全流程：`NOT_RUN`。
- 真实 HTTP `POST /api/tasks/{id}/select-defs`、`PUT /api/tasks/{id}/import-mode` 的状态码与前端提示：`NOT_RUN`。
- 真实 SSE/Redis/Cluster、多实例、PostgreSQL：`NOT_RUN`。
- 后端 4 个行为测试在 rebase 后重跑、前端单 `it` 的独立日志留档：未执行，由 K3 增量终审决定是否补证。
- `deleteAllByTaskId` 死方法、下游显式空集、`publish` 的 `type == null`：K3 明确不扩，本复审不裁决其后续归属。
- 既有 `taskFrameFormatIsUnchanged` 基线红的独立修复方案：不在本批范围。
