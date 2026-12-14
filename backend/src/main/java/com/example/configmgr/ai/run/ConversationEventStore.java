package com.example.configmgr.ai.run;

import java.util.List;

/**
 * B6 Batch1 会话事件唯一写口与只读投影口；不接生产流量。
 */
public interface ConversationEventStore {

    /**
     * 归档一条会话事件；候选校验、发号、XADD、Snapshot、coveredSeq 与 lowSeq 在同一 Lua 内完成。
     */
    AppendResult append(ConversationEventCandidate candidate);

    /**
     * 按游标读取回放页；单次只读 Lua 同拍判定状态与低水位。
     */
    ReplayPage replay(String conversationId, long cursor, int limit);

    /**
     * 带活动代次/当前 run 期望的只读回放；不匹配返回 VERSION_MISMATCH / RUN_SWITCH。
     */
    ReplayPage replay(String conversationId, long cursor, int limit, Long expectedVersion, String expectedRunId);

    /**
     * 为仅完成会话登记的初始会话物化空 Snapshot（version=0/coveredSeq=0/activeRunId=null/IDLE，
     * 空 messages/pendingCards）；不创建 run、不推进 eventSeq/version、不触发活动续期。
     */
    void materializeEmptySnapshot(String conversationId);

    /**
     * 读取单个已物化 Snapshot JSON，并按稳态不变量失败关闭。
     */
    ConversationViewSnapshot snapshot(String conversationId);

    /**
     * 原子切换活动 run 代次：推进 meta.runVersion、activeRunId、runStatus 与 Snapshot。
     */
    ConversationViewSnapshot switchActiveRun(String conversationId, String runId, long runEpoch, long claimFence,
                                             long expectedVersion, String runStatus,
                                             ConversationViewSnapshot snapshotBase);

    /**
     * 只读会话事件头信息（供 Snapshot 投影重建使用）。
     */
    ConversationHead head(String conversationId);

    /**
     * 有界读取指定 run 的最近事件（供投影当前活动 run 未落 B1 的进行中 parts）。
     */
    List<ConversationDelta> activeRunEvents(String conversationId, String runId, int limit);

    /**
     * 裁剪归档最旧事件；只有幸存首条真实前移时推进 eventTrim，绝不 XDEL 或重发 eventSeq。
     */
    long trim(String conversationId, int keepEntries);

    /**
     * 会话事件头（meta.eventSeq/runVersion/activeRunId/runStatus 及 B1 fact epoch/version）。
     */
    record ConversationHead(long version, long coveredSeq, String activeRunId, String runStatus,
                            long factEpoch, long factVersion) {
    }
}
