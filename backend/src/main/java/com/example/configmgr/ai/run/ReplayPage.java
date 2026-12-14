package com.example.configmgr.ai.run;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/**
 * 会话事件回放页（B6 Batch1）。由一次只读 Lua 同拍读取 meta/eventTrim/Snapshot/事件页后判定。
 */
public record ReplayPage(
        @JsonProperty("status") ReplayStatus status,
        @JsonProperty("events") List<ConversationDelta> events,
        @JsonProperty("highSeq") long highSeq,
        @JsonProperty("lowSeq") long lowSeq) {

    /**
     * 回放状态；{@code UNAVAILABLE} 表示读失败、低水位损坏或稳态失配，不得吞成空页。
     */
    public enum ReplayStatus {
        OK,
        ARCHIVE_GAP,
        CURSOR_AHEAD,
        VERSION_MISMATCH,
        RUN_SWITCH,
        UNAVAILABLE
    }

    public ReplayPage {
        events = List.copyOf(events == null ? List.of() : events);
    }

    /**
     * 失配/读失败页；不携带任何事件，调用方必须按不可确认处理。
     */
    public static ReplayPage unavailable(long highSeq, long lowSeq) {
        return new ReplayPage(ReplayStatus.UNAVAILABLE, List.of(), highSeq, lowSeq);
    }
}
