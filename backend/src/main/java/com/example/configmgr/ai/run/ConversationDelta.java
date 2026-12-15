package com.example.configmgr.ai.run;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 会话级事件增量（B6 Batch1）。消息/part 帧必填 {@code messageId/partId/open/closed/replay}；
 * 无消息/part 语义的帧省略这些字段。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ConversationDelta(
        @JsonProperty("conversationId") String conversationId,
        @JsonProperty("version") long version,
        @JsonProperty("eventSeq") long eventSeq,
        @JsonProperty("runId") String runId,
        @JsonProperty("kind") String kind,
        @JsonProperty("payload") Map<String, Object> payload,
        @JsonProperty("messageId") String messageId,
        @JsonProperty("partId") String partId,
        @JsonProperty("open") Boolean open,
        @JsonProperty("closed") Boolean closed,
        @JsonProperty("replay") String replay) {

    public ConversationDelta {
        payload = payload == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(payload));
    }

    @JsonProperty("tabId")
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public String tabId() {
        return null;
    }
}
