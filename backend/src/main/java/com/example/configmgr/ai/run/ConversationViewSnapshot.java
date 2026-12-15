package com.example.configmgr.ai.run;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.apache.commons.lang3.StringUtils;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 会话级 canonical 全量快照（B6 Batch1 wire 对象）。
 *
 * <p>活动 run 代次 {@code version} 只由活动 run 切换推进；{@code coveredSeq} 是会话级连续
 * {@code eventSeq} 的已覆盖末值。已完成消息来自 B1 turn 事实，进行中消息来自同一会话事件投影。
 */
public record ConversationViewSnapshot(
        @JsonProperty("conversationId") String conversationId,
        @JsonProperty("version") long version,
        @JsonProperty("coveredSeq") long coveredSeq,
        @JsonProperty("activeRunId") @JsonInclude(JsonInclude.Include.ALWAYS) String activeRunId,
        @JsonProperty("runStatus") String runStatus,
        @JsonProperty("messages") List<ViewMessage> messages,
        @JsonProperty("pendingCards") List<ViewPendingCard> pendingCards,
        @JsonProperty("degraded") boolean degraded) {

    public ConversationViewSnapshot {
        messages = List.copyOf(messages == null ? List.of() : messages);
        pendingCards = List.copyOf(pendingCards == null ? List.of() : pendingCards);
    }

    @JsonProperty("tabId")
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public String tabId() {
        return null;
    }

    /**
     * 组装一个带新版本/覆盖序号的快照副本，消息与待决卡列表保持不可变。
     */
    public ConversationViewSnapshot withPosition(long nextVersion, long nextCoveredSeq) {
        return new ConversationViewSnapshot(this.conversationId, nextVersion, nextCoveredSeq,
                this.activeRunId, this.runStatus, this.messages, this.pendingCards, this.degraded);
    }

    /**
     * 一条 canonical 消息的展示形态。
     */
    public record ViewMessage(
            @JsonProperty("messageId") String messageId,
            @JsonProperty("role") String role,
            @JsonProperty("status") String status,
            @JsonProperty("parts") List<ViewPart> parts,
            @JsonProperty("metadata") Map<String, Object> metadata) {

        public ViewMessage {
            parts = List.copyOf(parts == null ? List.of() : parts);
            metadata = metadata == null
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
        }

        /**
         * 返回替换 parts 后的新消息，保留身份与 metadata。
         */
        public ViewMessage withParts(List<ViewPart> nextParts) {
            return new ViewMessage(this.messageId, this.role, this.status, nextParts, this.metadata);
        }
    }

    /**
     * 消息内有序 part；{@code open/closed} 描述流式开合状态。
     */
    public record ViewPart(
            @JsonProperty("partId") String partId,
            @JsonProperty("kind") String kind,
            @JsonProperty("payload") String payload,
            @JsonProperty("open") boolean open,
            @JsonProperty("closed") boolean closed) {

        public ViewPart {
            payload = StringUtils.defaultString(payload);
        }
    }

    /**
     * 会话级待决卡展示事实（事实源仅 B1 pending HASH）。
     */
    public record ViewPendingCard(
            @JsonProperty("cardId") String cardId,
            @JsonProperty("type") String type,
            @JsonProperty("runId") String runId,
            @JsonProperty("turnId") String turnId,
            @JsonProperty("schemaVersion") int schemaVersion,
            @JsonProperty("version") int version,
            @JsonProperty("status") String status,
            @JsonProperty("decision") String decision,
            @JsonProperty("toolCallId") String toolCallId,
            @JsonProperty("createdAtMs") long createdAtMs) {
    }
}
