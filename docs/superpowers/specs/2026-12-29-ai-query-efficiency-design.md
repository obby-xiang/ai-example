# AI 任务读取与快照失败处理设计

## 目标

在不改变业务语义和跨操作实时性的前提下，消除同操作重复任务查询，并根治目录快照读取失败后的逐码全量查询放大。

## 已选方案

采用同操作显式传递只读快照，不采用跨请求缓存、持久化 extra、ThreadLocal 或全局缓存。

### Z4：chat 与续跑复用任务详情

- 单次 chat 请求只读取一次 Task，通过显式参数/重载贯穿 `ResilientChatService` 装配，传给 `TaskSlotResolver` 与 `ContextBuilder`。
- `ResumeService` 续跑同样复用同操作 Task，并覆盖实际执行首次读取的 `RunContextRefresher`、完整 SYSTEM 重建及 fallback 分支，不只修首轮。
- 同操作读取结果明确区分“无需读取、读取成功、任务不存在”；读取异常在原读取边界直接抛出，绝不转换成“任务不存在”或空 Task 继续装配。无需读取不触发查询，成功复用同一 Task，任务不存在沿用原有失败语义。
- 保持 `MetaContextUtils.getLang()` 与缺省中文口径、提示词内容、异常语义及持久化 extra 不变。

### Z6：只合并 ExportStartForm 挂起操作内三次读取

- `ExportStartForm` 已读取的 Task 通过新增重载传给 `ToolPreflightService.prepareExport` 和 `inspect`。
- `ConfirmGate`、`SpToolCallingManager` 等其他操作继续使用原签名自行读取，不改变通用主流程。
- 批准执行前 fresh inspect 始终独立新读，禁止复用挂起时快照。

### D-1：两个类同时失败关闭

- 删除 `ToolPreflightService` 与 `ExportFilterConditionValidator` 的 `null → 单参逐码查询`回退。
- 快照读取异常在读取处保留并抛出，由预检、执行、超时对账、续跑落草案等各自统一边界承接，不再吞异常降级。
- 同步删除 `ToolPreflightService.configSummaryPart` 与 `conditionFieldLabel` 对快照读取异常的二次吞掉和降级，保证失败真正到达各操作统一边界。
- 装配缺失仍走现有功能未装配 guard；配置项不存在仍走正常缺失语义，二者不冒充读取异常。
- 单参 `ExportFilterSchemaService.schemaFor/displayNameFor/levelFor` 仍被 `JobController` 使用，按“无消费者才删除”的规格本批保留，不扩改 `JobController`。
- 行为变化明确为目录读取失败时直接阻断，这是预期的失败关闭，不再降级硬撑。

## 不做

- 不改 Z2 跨操作快照策略，操作内单次快照和跨操作实时性保留。
- 不合并其他操作的 prepareExport/inspect，不修改 fresh inspect。
- 不把任务或目录快照写入 Redis、持久化 extra、ThreadLocal 或跨请求缓存。
- 不用捕获后换异常、静默返回空集合或逐码重试掩盖基础设施失败。
- 不删除仍有 `JobController` 消费者的单参方法。

## 验收

- Z4 chat 与 ResumeService/RunContextRefresher 续跑同操作仅读取一次 Task，提示词和槽位结果不变；无需读取、成功、任务不存在和读取异常不混淆。
- Z6 挂起操作只读取一次 Task，且同时核对 `TaskService.findById` 与 `JobService.findTask` 计数；传递的是选择写回后的同一个 readyTask。`SpToolCallingManager.verifyApprovedReport` 必须用不同 Task/预检结果证明 fresh inspect 独立新读。
- 两个类及 configSummaryPart/conditionFieldLabel 在目录读取失败后直接失败关闭，预检、执行、超时、续跑路径均无单参逐码查询；装配缺失和配置缺失行为不变。
- 单参方法因有 JobController 消费者而保留；生产编译和相关测试通过，既有 BASE 失败不得冒称本批新增或通过。
