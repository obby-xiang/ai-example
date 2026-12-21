# export-copy-fixes 交付摘要（2026-12-21）

## 范围

按 `K31-COPY.md` 定稿与 `K31-FINAL.md`（K3.1 Pro 终审 APPROVED）仅提交 6 个定稿文件、本交付摘要与 v4 审查记录，不修改两份 locale JSON，不夹带其它任务。基线 `fbea2d19`。

- 生产：`frontend/src/utils/export-filter-form.ts`、`frontend/src/components/export/ExportFilterFields.vue`、`backend/src/main/java/com/example/configmgr/ai/gate/ToolPreflightService.java`
- 测试：`frontend/tests/export-filter-form.spec.ts`、`frontend/tests/export-filter-fields.spec.ts`、`backend/src/test/java/com/example/configmgr/ai/gate/ToolPreflightServiceTest.java`
- 同批：`docs/delivery/development-standards-review.json` v4 记录、本交付摘要。

## 功能逻辑变化

1. **公共计税单元兜底标签**：删除固定中文常量；schema 未提供 `taxCalcCommunityCode` 字段时经现有 i18n key `ai.values.level.TAX_UNIT` 取词（zh-CN `计税单元`、en-US `Tax unit`）；`ExportFilterFields.vue` 复用同一 `exportFilterCommonTaxUnitField`；schema 自带标签仍优先，key/控件/required/optionsFrom/分组与提交逻辑不变。
2. **EXPORT 续接英文冠词**：`continuationEligibilityFailure` 英文类型不符分支按 `EXPORT ? "an" : "a"` 输出，改为 `Task #<id> is not an EXPORT task; nothing was continued`；IMPORT 仍为 `a`，中文分支、校验与失败关闭不变。

## 验证与边界

- 新增三个契约用例逐用例 RED → GREEN；逐文件回归：`export-filter-form.spec.ts` 15/15、`export-filter-fields.spec.ts` 18/18、`export-filter-launch-dialog.spec.ts` 38/38、`tax-unit-multi-select.spec.ts` 8/8；`export-filter-ai-panel.spec.ts` 与 `export-filter-draft-mirror.spec.ts` 存在与基线 `fbea2d19` 同名同数的既有失败，未掩盖。
- 后端单方法 `continuationTypeMismatchUsesAnBeforeExportInEnglish` GREEN；整类 `ToolPreflightServiceTest` 当前 68 run / 5 failures / 1 error，与基线 67 run / 同 5 failures / 1 error 一致（仅新增本批已通过用例）。
- `npm run typecheck`、定向 ESLint、`npm run build` 通过；后端 `compile`、`checkstyle:check`（0 violations）、`pmd:check` BUILD SUCCESS。
- 未运行前端/后端全量测试、E2E、真实浏览器、真实服务或真实模型；IDEA 格式化与提交门禁实际结果见仓外交付报告 `DELIVERY.md`。
