# AI 会话 Redis 生命周期：R1 / R1b / R2 实施计划（2026-12-08）

> 依据：`.superpowers/sdd/session-feedback-redis/k3-implementation-preflight.md` §2–§6。
> 目标 worktree：`.worktrees/ai-session-content-ttl`，基线 `6d9961d3`。

## 1. 顺序（强制）

```text
R1 核心会话 TTL（本批）
  ├─ R1b：跨 epoch 续租返修合入后，仅补 ai:lease:epoch 写时内容 TTL
  └─ R2：基于 R1 结果做反馈 Redis-only 与列表/入口删除
```

R1 与 R2 不得并行改共享文件（`AiController` / `SessionActivityRenewal` / `SessionKeyRegistry`）。
R1b 被前置返修阻塞期间保持待办，不得把 `LeaseService` 并入 R1/R2。

## 2. R1 范围与状态

| 项 | 文件 | 状态 |
| --- | --- | --- |
| 内容 TTL 派生（口子 +2h，固定、无新配置键） | `ai/config/AiProperties.java` | 已改 |
| 全量续期 / 口子最后 / 失败 owner 释放 / xtrim | `ai/run/SessionActivityRenewal.java` | 已改并单跑绿 |
| xtrim 登记（RUN 16→17、总 22→23） | `ai/run/SessionKeyRegistry.java` | 已改 |
| run 写时 TTL / sessionCurrent / 索引 | `ai/run/RunStore.java` | 已改 |
| 持久取消事实 24h→26h | `ai/run/CancellationRegistry.java` | 已改 |
| transcript / 记忆 / 上下文 / 帧 / 草案 / 客户端请求 / 导出草稿 / 结算观测写时 TTL | 对应 8 个 store | 已改 |
| 取消×2 + resume 接统一活动原语 | `ai/web/AiController.java` | 已改 |
| 登记计数断言（23/17/6） | `SessionKeyRegistryTest.java` | 已改并单跑绿 |
| T1–T5 测试 | 见 brief §4 | **已按单方法执行并留日志**（`runtime-logs/r1-session-content-ttl/`）；真实 Redis/Cluster/自然过期/多实例/服务/完整回归仍 NOT_RUN |

## 3. 未完成边界（不得被整体"全量"掩盖）

- **R1b 未做**：`ai:lease:epoch` 写时 TTL 仍是口子 24h；等跨 epoch 续租返修合入后单独补。
- **R2 未做**：反馈仍落 `ai_feedback` 表，反馈 POST 不触发续期，GET/列表入口仍在。
- **动态验证边界**：单方法证据已齐（Maven 3.9.16 实跑）；真实 Redis TTL、Redis Cluster、24h/26h 自然过期、真实多实例、服务启动与完整回归保持 **NOT_RUN**，不得以内存替身冒充。
