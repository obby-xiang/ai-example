package com.example.configmgr.ai.fact;

/**
 * 消息内的有序片段：text / reasoning / tool_call / tool_result / artifact_ref 等。
 */
public record PartFact(String partId, int partSeq, String kind, String payload) {

    public PartFact withPartSeq(int seq) {
        return new PartFact(this.partId, seq, this.kind, this.payload);
    }
}
