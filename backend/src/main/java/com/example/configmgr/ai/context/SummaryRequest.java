package com.example.configmgr.ai.context;

import java.util.List;

/**
 * 摘要请求的纯构造结果：复用主请求的稳定 system、不可变完整 tools schema/options 快照、当前业务前缀、
 * 旧 ACTIVE 摘要与本次新增非 reasoning delta，末尾附固定五段摘要指令。
 * 不包含 reasoning、pending 原始卡或未配对 call。
 */
public record SummaryRequest(String systemRules, ToolSchemaSnapshot tools, String businessPrefix,
                             String previousSummary, List<String> deltaSegments, String tailInstruction) {

    public SummaryRequest {
        tools = tools == null ? ToolSchemaSnapshot.empty() : tools;
        deltaSegments = deltaSegments == null ? List.of() : List.copyOf(deltaSegments);
    }

    public SummaryRequest(String systemRules, List<String> tools, String businessPrefix,
                          String previousSummary, List<String> deltaSegments, String tailInstruction) {
        this(systemRules, ToolSchemaSnapshot.ofNames(tools), businessPrefix, previousSummary,
                deltaSegments, tailInstruction);
    }
}
