# 已决卡提示与交互统一设计

## 原则

确认卡、表单卡一旦已决，无论通过、拒绝、取消、停止、失败、过期或上下文失效，只保留原业务结构、已受理数据和状态标签；卡内不再显示原因、结果、影响、错误或技术提示。未决及未受理可编辑失败不套用该规则。

## 数据与结构

- 表格、表单结构始终保留；后端只保存明确提交且已受理的数据，沿用前两个批次的数据边界，不重写。
- 取消、拒绝、停止不展示本次未提交输入：有历史已受理快照则恢复该快照，否则恢复初始/空值；可编辑失败的当前输入仅为本地草稿。
- 已受理后业务执行失败但卡已收口，保留已受理值和原结构，操作按钮统一移除。

## 展示规则

- 使用共享“已决只读”判据统一隐藏 `ro-reason`、`gf-readonly-reason`、`import-prepare-readonly-reason`、`start-review-error`、`ro-consequence`、技术降级/缺失工具名等提示，禁止按文案或卡型逐个打补丁。
- 自动工具的真实业务输出 `tool-output-text` 保留；仅删除与其重复的错误原因行，不把业务结果当提示删除。
- unknown 保持三分支：已受理交互卡 unknown 显示中性“结果未知”；浏览器未决 unknown 继续无标签并保留原组件/操作；普通 BACKEND/FRONTEND 自动工具 unknown 继续无标签并保留真实卡体输出。不得移除现有全局 unknown 抑制或增加恢复机制。
- 覆盖 create_task、GF、start_export、start_precheck、start_review、excel_edit/excel_replace/excel_history 及共享自动工具渲染。共享提示判据直接复用 `isReadOnlyCard` 的受理语义，不能按组件 readonly/单纯终态一刀切；`start_review failed + 无 decision` 等未受理可编辑失败继续显示错误和操作。
- 待决 Excel 卡保留影响规模；已决 Excel 卡移除 `impact` 行及原因/影响提示，保留工作簿、工作表、Range、action 等业务结构。各卡型实时与历史/刷新使用同断言投影，并覆盖连续多卡。

## 验收

先以组件/store 测试覆盖各卡已决、未决、可编辑失败、unknown、刷新和提交值边界，再以真实模型 + Chromium 验证复核、导入、导出和可编辑失败关键路径，观测 console/pageerror 与后端日志。生产实现不通过 CSS 隐藏代替状态判断，不修改前两批数据边界。
