# degraded/64键续期返修方案（K3 修订稿）

证据：`<REPO_ROOT>/.superpowers/sdd/2026-12-12-ai-dialogue-target-implementation/remediation-degraded-ds-review.md` 与首次独立 K3 `remediation-degraded-fix-k3-review.md`。

1. **读取失败与内容缺失分开**
   - `zCard/range/reverseRange/pipelined` 整体 null、预期非空页为空、pipeline短结果、单项畸形、损坏JSON、Redis/guard/owner异常全部 fail-closed；不得返回空历史或degraded成功。
   - 只有索引明确给出turn id，且正常HMGET证明该turn HASH/fact字段不存在时，才返回已有内容+degraded；真实零turn空索引是合法空历史，owner mismatch维持不可见契约。
   - 分别测试整体null、预期非空页为空、短pipeline、单项畸形、缺HASH、缺fact、损坏JSON、Redis异常、owner/guard异常和版本冲突。

2. **Snapshot 物化时同源与读取预算**
   - Snapshot GET 继续调用 `ConversationEventStore.snapshot`，读取单个已物化JSON并执行既有owner/schema/guard/expiry/FINALIZING/meta/Stream同拍校验；禁止改为全量重新投影或逐turn完整性探测。
   - `degraded` 在B1读取和canonical物化时产生，表示对应 `(version,coveredSeq)` 时点的完整性；applyCandidate/withPosition/terminal/switch/snapshotTemplate必须保留。/history仍按当次B1 load返回当次degraded。
   - 不得让同一 `(version,coveredSeq)` 因GET重投影出现不同canonical内容；append/replay/heartbeat保持O(delta)。Snapshot投影读取只做常数个Redis键/命令检查；真实用户主动刷新成功后按R34执行的活动续期是独立职责，允许既有ZCARD+64键分批续期命令，单独计量，不读取turn fact正文，不得借预算名义删除。
   - 测试物化前turn缺失沿 B1→projector→事件库→Snapshot API 传播且幸存messages保留；完整事实为false。另验GET不调用全量B1、不新增事件、不改变 `(version,coveredSeq)`。删除“物化后turn缺失须立即翻转degraded”的要求。

3. **零turn的turns键TTL**
   - 零turn时允许缺失与TTL档位分离：turns可缺失的optional语义保留，但只要存在就使用meta/turn/turns的+5min档，裸键修复也只写+5min，不得进入+30min contentGrace。
   - 覆盖零turn turns存在/缺失/裸键、非零turn turns缺失、optional存在/缺失/裸键及PTTL只增不减。报告如实写明旧公式曾错分+30min，不称旧公式未变。

4. **证据与交付**
   - 优先确认隔离Redis 6391 PONG后运行ConversationFactStoreRealRedisTest及分批、optional/零turn turns、裸键和并发-8真实Lua用例；不可用则逐项NOT_RUN，禁止6379。
   - 重跑全部受影响测试与实际编译，覆盖生产代码和全部构造迁移；其他域失败逐项归类，不外推全量。
   - 审查包补齐3个原未跟踪新测试、新增负向/真实链测试和26个机械迁移文件；提交时逐hunk覆盖全部并核对standards指纹。

除上述外不改64键/expectedTotal/逐键结果/失败页不推进的已确认实现，不扩展到append CAS或消息身份。
