package com.example.configmgr.ai.projection;

import com.example.configmgr.ai.context.ToolSchemaSnapshot;
import com.example.configmgr.ai.fact.PendingCard;
import com.example.configmgr.ai.fact.TurnFact;

import java.util.List;
import java.util.Set;

/**
 * 投影输入：稳定 systemRules、业务现场、待决卡、全量历史轮次（无 10 轮截断）、
 * 有界工具结果视图、待决轮 id、主请求不可变完整工具 schema/options 快照，以及可选 ACTIVE 摘要视图。
 */
public record ProjectionInput(String systemRules, String taskView, List<PendingCard> pendingCards,
                              List<TurnFact> recentTurns, List<ToolResultView> toolResults,
                              Set<String> pendingTurnIds, ToolSchemaSnapshot tools,
                              ProjectionSummary summary, List<TurnFact> turns) {

    public ProjectionInput {
        pendingCards = pendingCards == null ? List.of() : List.copyOf(pendingCards);
        recentTurns = recentTurns == null ? List.of() : List.copyOf(recentTurns);
        toolResults = toolResults == null ? List.of() : List.copyOf(toolResults);
        pendingTurnIds = pendingTurnIds == null ? Set.of() : Set.copyOf(pendingTurnIds);
        tools = tools == null ? ToolSchemaSnapshot.empty() : tools;
        turns = turns == null ? recentTurns : List.copyOf(turns);
    }

    public ProjectionInput(String systemRules, String taskView, List<PendingCard> pendingCards,
                           List<TurnFact> recentTurns, List<ToolResultView> toolResults,
                           Set<String> pendingTurnIds, ToolSchemaSnapshot tools) {
        this(systemRules, taskView, pendingCards, recentTurns, toolResults, pendingTurnIds, tools, null,
                recentTurns);
    }

    public ProjectionInput(String systemRules, String taskView, List<PendingCard> pendingCards,
                           List<TurnFact> recentTurns, List<ToolResultView> toolResults,
                           Set<String> pendingTurnIds, ToolSchemaSnapshot tools, ProjectionSummary summary) {
        this(systemRules, taskView, pendingCards, recentTurns, toolResults, pendingTurnIds, tools, summary,
                recentTurns);
    }

    public ProjectionInput(String systemRules, String taskView, List<PendingCard> pendingCards,
                           List<TurnFact> recentTurns, List<ToolResultView> toolResults,
                           Set<String> pendingTurnIds, List<String> toolNames) {
        this(systemRules, taskView, pendingCards, recentTurns, toolResults, pendingTurnIds,
                ToolSchemaSnapshot.ofNames(toolNames), null, recentTurns);
    }

    public ProjectionInput(String systemRules, String taskView, List<PendingCard> pendingCards,
                           List<TurnFact> recentTurns, List<ToolResultView> toolResults,
                           Set<String> pendingTurnIds, List<String> toolNames, ProjectionSummary summary) {
        this(systemRules, taskView, pendingCards, recentTurns, toolResults, pendingTurnIds,
                ToolSchemaSnapshot.ofNames(toolNames), summary, recentTurns);
    }

    public ProjectionInput(String systemRules, String taskView, List<PendingCard> pendingCards,
                           List<TurnFact> recentTurns, List<ToolResultView> toolResults) {
        this(systemRules, taskView, pendingCards, recentTurns, toolResults, Set.of(), ToolSchemaSnapshot.empty(),
                null, recentTurns);
    }

    public ProjectionInput(String systemRules, String taskView, List<PendingCard> pendingCards,
                           List<TurnFact> recentTurns) {
        this(systemRules, taskView, pendingCards, recentTurns, List.of(), Set.of(), ToolSchemaSnapshot.empty(),
                null, recentTurns);
    }
}
