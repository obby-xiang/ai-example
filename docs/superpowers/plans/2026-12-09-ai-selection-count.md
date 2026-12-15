# Selection Count Display Plan

**Goal:** 在选择配置项卡片副标题右侧显示实际选择数量，不增加额外行高或新交互。

**Implementation:** 显示 `已选 x/总数 项配置`，勾选、全选、草稿恢复、取消和已提交只读均使用当前实际选择；不改变表格、提交和存储。

### Task 1: 选择数量展示

**Files:**
- Modify: `frontend/src/components/AiPanel/AiPanel.vue`
- Test: 最直接的选择卡片测试文件

**Verification:** 一个具名it覆盖默认全选、部分勾选和已提交只读，先RED后GREEN；`npm run build`；DeepSeek独立审查、K3终审后合入并截图复核。
