# 全仓开发规范逐文件整改实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 对全部纳管生产代码、非测试脚本、CI 配置和非测试文档逐文件、逐行、逐分支落实开发规范，在不新增功能、不改变合法正常路径业务语义的前提下消除规范偏离、死代码和明确缺陷。

**Architecture:** 以四份互斥文件清单为分片事实源，每片由 DeepSeek 施工者完成全文件与调用链审查及精确 Edit 整改，再由不同 DeepSeek 上下文独立逐 hunk 复审；DeepSeek 批准后才交 K3。分片文件所有权互斥，共享文件单独成批，按依赖顺序集成。

**Tech Stack:** Java 21、Spring Boot 3.5.14、Apache Commons、Guava、Spring 固定版本、TypeScript/Vue、项目现有 lodash、Checkstyle/PMD、IDEA Reformat。

**Spec:** `docs/delivery/development-standards.md`、`AGENTS.md`、用户本次严格判空/工具方法/全文件/精确 Edit 补充口径。

## Global Constraints

- 覆盖全部纳管非测试文件；测试代码不套风格规范，仅在生产签名或行为修复需要时适配，测试证据不得降低。
- 公共能力顺序固定：Apache Commons → Guava → Spring → 项目已有其他成熟通用组件 → 手搓；前端复用现有 lodash。无用户批准不得新增或升级依赖。
- 字符串、集合、Map、数组、Boolean、包装类型及外部结果必须显式处理 `null`、空值、空白值和拆箱边界；不得凭调用惯例跳过。合法正常路径行为不变，缺陷与非法输入分支按规范修正并记录实际影响。
- 所有源代码修改只能使用 Read + Edit 精确替换；禁止脚本、正则替换、`replace_all`、codemod、IDEA `apply_patch` 和批量自动重构。Grep 仅定位，合并冲突用 Edit。IDEA Reformat 仅用于后端提交前格式化并复核差异。
- 禁止自写脚本或正则解析器进行源代码方法识别、行数统计、复杂度计算、语法分析或自动修改；静态分析只使用批准的成熟组件。
- 禁止废弃引用、兼容死分支、无消费者参数/方法/字段及冗余注释；删除前必须核对直接、间接、框架、序列化和公开契约消费者。
- 每片逐单方法测试，禁止整类、整 spec、批量、循环测试；实际编译/构建是独立硬门槛。
- 每片报告必须列完整文件、逐 hunk 结论、库能力/弃用证据、调用链、正常行为不变依据、行为缺陷修正、测试与 NOT_RUN。
- DeepSeek 独立复审者不得是施工者，不得只复述报告；拒绝后才允许返修。DeepSeek 批准后才允许 K3 审查。
- K3 批准后执行 IDEA Reformat、暂存区逐 hunk、standards、pre-commit、中文提交和推送；运行变更按范围做真实复测。
- 用户此前明确取消的“全局模型并发闸”与规范 §6.3 存在口径冲突，不擅自新增；单列为待用户裁决项，其余整改继续。
- 现有 lodash 供应链版本不擅自变更；只核对现有 API 语义与安全性。

## Review Focus

- 外部输入、JSON/Redis/JPA 投影中的 `null`、空集合、重复键和包装拆箱： owning shard 必须补对应单方法与真实边界证据。
- 不可变集合、外部对象所有权和 defensive copy： owning shard 必须验证修改/只读/空返回契约。
- 异步、重试、取消、资源释放与租户上下文： owning shard 必须沿调用链验证清理、异常保序和跨实例边界。
- 非法输入不得静默变成全量操作、部分成功或伪终态： owning shard 先写缺陷单方法，再最小修正非法分支。
- 死代码删除可能破坏 Jackson/JPA/框架/公开 API： owning shard 必须检查实际消费者和序列化投影，证据不足不得删除。

---

### Task 1: 冻结统一基线与分片简报

**Files:**
- Read: `.superpowers/sdd/full-standards-audit/backend-ai-inventory.md`
- Read: `.superpowers/sdd/full-standards-audit/backend-business-inventory.md`
- Read: `.superpowers/sdd/full-standards-audit/frontend-inventory.md`
- Read: `.superpowers/sdd/full-standards-audit/scripts-config-inventory.md`

- [ ] 合入并验证当前三个独立问题批次，记录最终 `main` SHA 为统一基线。
- [ ] 将四份清单中的每个批次生成独立 brief，包含精确文件列表、适用规范、共享接口、调用链和审查重点；任何文件不得出现在两个并行施工批次。
- [ ] 对盘点中未逐行覆盖的大文件建立单独续审简报，施工前必须完成逐行审查，不得以抽查替代。

### Task 2: 后端 AI 分片 A01–A24

**Files:** 精确列表由 `backend-ai-inventory.md` 的 A01–A24 批次表逐项提供；共享大文件按清单独立成批。

- [ ] 每片先完成全文件、全分支和调用链审查，并确认库 API 当前版本语义及弃用状态。
- [ ] 对明确缺陷先逐单方法 RED；纯工具/注释/死代码整改使用既有相关单方法保护正常行为。
- [ ] 仅用 Read + Edit 完成本批文件整改，清理无效参数、死代码、废弃引用和冗余注释。
- [ ] 逐单方法 GREEN，并执行后端 `-DskipTests test-compile`。
- [ ] 不同 DeepSeek 独立逐 hunk 复审；未批准则回原施工者返修。
- [ ] DeepSeek 批准后交 K3；随后 IDEA、standards、提交推送和按范围真实复测。

### Task 3: 后端业务与资源分片 B01–B23、R01–R02

**Files:** 精确列表由 `backend-business-inventory.md` 的 B01–B23、R01–R02 批次表提供。

- [ ] 按 Task 2 相同门禁逐片完成工具方法、空值/可变性、JSON/Lombok、日志异常、注释和死代码整改。
- [ ] GLOBAL 唯一性、依赖环、非法筛选、部分提交、ZIP 限额、异常原文等明确缺陷必须先写非法路径单方法；合法正常路径不得改变。
- [ ] Redis Cluster、TTL、多实例和资源释放必须沿真实调用链审查；无真实环境时明确 NOT_RUN，不能静态冒充。
- [ ] 每片执行 DeepSeek 独立复审、K3、编译、IDEA、提交推送和按范围真实复测。

### Task 4: 前端分片 F01–F11

**Files:** 精确列表由 `frontend-inventory.md` 的 B1–B11 批次表提供；执行时统一重命名为 F01–F11，文件不变。

- [ ] 逐文件审查并复用现有 lodash 正确语义，处理 null/undefined/空值、类型、集合、深拷贝、防抖和排序，禁止误用 `isEmpty`。
- [ ] 修正无大括号、废弃字段/API、无消费者代码、硬编码文案和冗余注释；正常渲染与交互不变。
- [ ] 巨型共享文件独立施工，禁止与其他前端批次并行修改同一文件。
- [ ] 行为缺陷先单方法 RED→GREEN；每片执行 `npm run build`、DeepSeek 独立复审和 K3。

### Task 5: 脚本、CI、配置与 spike 分片 S01–S14

**Files:** 精确列表由 `scripts-config-inventory.md` 的 14 个批次表提供；v3 明确排除的测试/验证/perf/stub 文件不纳入风格整改。

- [ ] 删除可批量改写源码的 codemod 和无消费者死实现；所有保留脚本不得承担被禁止的源代码解析/修改职责。
- [ ] 修正 CI 上下文、pre-commit fail-closed、配置事实漂移、废弃引用和日志/安全问题；正常构建与发布语义不变。
- [ ] spike 按纳管生产文件同规整改，不得整体跳过；ObjectMapper Bean、直接线程、敏感日志等必须消除。
- [ ] 每片用实际语法/构建/单点命令验证，执行 DeepSeek 独立复审和 K3。

### Task 6: 全仓最终独立审查与交付

- [ ] 对照四份完整文件清单核验无遗漏、无重复所有权、无未审查生产变更。
- [ ] 汇总所有待用户裁决项；未裁决项不得伪写已满足对应规范。
- [ ] 由未参与施工的 DeepSeek 做全仓差异独立审查，再由 K3 做最终整体审查。
- [ ] 最终后端 test-compile/package、前端 build 和真实服务日志检查；按变更范围完成真实 API、Redis、Chromium 回归，未执行项全部 NOT_RUN。
- [ ] 中文提交并推送最终报告；明确已完成范围和仍阻塞事项。
