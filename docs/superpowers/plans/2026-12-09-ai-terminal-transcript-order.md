# AI Terminal Transcript Ordering Repair Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement task-by-task. Steps use checkbox syntax.

**Goal:** 消除 DONE 已对外可见且 current 索引已清，但 transcript 尚未落盘或失败时刷新丢失整轮的不可恢复窗口。

**Architecture:** 让完整 transcript 的幂等提交成为对外发布 DONE、清 current、放租的前置条件；保留取消/fence、崩溃重入和终帧语义。不得机械交换两行造成取消 race，也不得把 includeLastAssistant=false 的工具补写函数当正文回退。

**Tech Stack:** Java 21、Spring Boot、Spring AI、Redis、JUnit。

**Spec:** K3 后端链审查确认 P0；证据 `<SESSION evidence>` code-chain-backend-sse。

## Global Constraints

- 仅改后端终态写序直接代码、直接测试和本计划；不改前端。
- 每次只运行一个测试方法；禁止整类、多方法、循环或全量测试。
- 只能 Read + Edit；后端仅在主仓合并后 IDEA Reformat。
- 不新增旧数据兼容或第二套恢复协议。

## Review Focus

- transcript 成功前不得对外 DONE/清 current。
- transcript 失败必须可恢复，不得暴露无入口 DONE。
- 取消优先/fence 不被成功提交覆盖。
- 重入幂等，不重复 assistant/tool，不重复 done。
- UNCONFIRMED/CANCELLED/FAILED 既有路径保持。

### Task 1: 终态提交顺序

**Files:**
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/ResilientChatService.java`
- Modify only if required by existing write hook: `backend/src/main/java/com/example/configmgr/ai/run/RunStore.java`
- Test: 最直接现有 ResilientChatService 终态测试文件

- [ ] 先写“transcript 未完成时不得发布 DONE/清 current”具名测试并单独 RED。
- [ ] 写 transcript 失败可恢复与取消/fence 保护测试，各自单独 RED。
- [ ] 最小调整终态提交边界，保留现有取消、重入和终帧顺序。
- [ ] 各新用例单独 GREEN，再分别运行一个成功终态和一个取消优先既有单方法。
- [ ] 后端编译；归档日志、功能逻辑变化与 NOT_RUN，DeepSeek 独立复审、K3 终审，合入后 IDEA 格式化、编译并推送。
