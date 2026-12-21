# prompt-only 提示词对齐交付摘要（2026-12-21）

## 范围

按 `PROMPT-ONLY-PROPOSAL.md`（Revision 2 定稿）、`K31-FINAL.md`（APPROVED）、`K31-IMPLEMENTATION-FINAL.md`（I-1/I-2 返修）与 `K31-REREVIEW-IMPLEMENTATION.md`（APPROVED），仅提交 5 个生产文件、9 个测试文件、v4 审查记录与本交付摘要，不夹带其它任务，不修改业务逻辑、方法签名、schema 结构、工具注册、调度、解析器、选择卡或模型配置。已先集成 `origin/main` 的 `7183b403`（保留导出筛选英文兜底、EXPORT 续接英文冠词与创建卡相关修复）。

- 生产：`ResilientChatService.java`、`PromptRulePacks.java`、`KbPromptSection.java`、`KbTools.java`、`AiTools.java`
- 测试：新增 `PromptOnlyAlignmentContractTest.java`、`KbPromptAlignmentContractTest.java`；更新 `PromptRulePacksTest.java`、`CreateTaskOpenWizardPromptContractTest.java`、`SystemPromptNewTaskCreationTest.java`、`SystemPromptHitlConfirmTest.java`、`KbDisclosurePromptTest.java`、`ToolDefinitionConvergenceTest.java`、`KnownInfoToolDescriptionsTest.java`
- 同批：`docs/delivery/development-standards-review.json` v4 记录、本交付摘要。

## 功能逻辑变化

仅模型可见提示词/工具描述文字变化，无 Java 运行逻辑变化：

1. **主提示**（`ResilientChatService.SYSTEM_PROMPT`）：按定稿改为“行动与输出 / 任务边界 / NEW EXPORT 与 IMPORT 条件边界 / 定义层级与 KB 边界”四段，保留确认契约句及既有确认、收尾、进度规则。
2. **规则包**（`PromptRulePacks`）：统一创建总则、IMPORT 独立边界、NEW EXPORT 显式 `defCodes`+`conditions` 与无筛选 `{}`、裸公共计税单元编码仅进 `taxCalcCommunityCode`、目录/层级全部定义并集去重与交集语义、层级名不是 `fieldCode`、防重复目录/KB 查询与每轮最多一次创建；保留续接、确认、收尾原文。
3. **KB 提示段与工具描述**（`KbPromptSection`、`KbTools`）：按定稿替换术语/KB 触发与数据来源边界及三个 `@Tool` 路由描述；保留任务排除行、规则 3–7、所有 KB `@ToolParam` 原文与返回/翻页/未命中说明。
4. **目录/详情/创建工具描述**（`AiTools`）：按定稿更新 `list_config_defs`、`get_config_def`、`create_task` 描述及 5 个 `@ToolParam` 描述（嵌套 `fields`/`defCode`/`fieldCode` 与顶层 `defCodes`/`conditions`）；顶层 `defCodes` 补全别名、具体引用不能唯一匹配传 `[]`、仅指定层级填写全部目标定义与可信编码规则，顶层 `conditions` 首句限定 `NEW EXPORT` 并明确 `IMPORT 不使用 conditions`；record 组件、字段类型、required、工具注册与既有创建/续接/确认流程不变。

## 验证与边界

- 施工阶段已记录真实 RED→GREEN（顶层参数描述与工具 schema 真实 hash 闭合）、逐类直接契约测试、`compile`、`checkstyle:check`（0 violations）、`pmd:check`（BUILD SUCCESS）；详细日志与边界见仓外交付报告。
- 干净 archive 逐类运行 `PromptOnlyAlignmentContractTest`、`KbPromptAlignmentContractTest`、`PromptRulePacksTest`、`SystemPromptNewTaskCreationTest`、`KbDisclosurePromptTest`、`ToolDefinitionConvergenceTest`、`KnownInfoToolDescriptionsTest` 及 `compile`/`checkstyle:check`/`pmd:check`，实际结果见仓外交付报告，未将未运行项目写成通过。
- 未运行全量测试循环、真实模型/后端/前端/数据库/Redis/E2E；`SystemPromptPlainTextTest`、`SystemPromptRuleConflictUnificationTest`、`SystemPromptUntrustedDataTest`、`KbToolsTest` 为与本次无关的基线既有失败/错误，未修改。
