package com.example.configmgr.ai.projection;

import com.example.configmgr.ai.fact.PendingCard;
import com.example.configmgr.ai.fact.TurnFact;

import java.util.List;
import java.util.Set;

/**
 * 投影输入。只包含当前请求需要的业务现场、待决卡与最近轮次，不读取全历史。
 */
public record ProjectionInput(String systemRules, String taskView, List<PendingCard> pendingCards,
                              List<TurnFact> recentTurns, List<ToolResultView> toolResults,
                              Set<String> pendingTurnIds, List<String> tools) {

    public ProjectionInput {
        pendingCards = pendingCards == null ? List.of() : List.copyOf(pendingCards);
        recentTurns = recentTurns == null ? List.of() : List.copyOf(recentTurns);
        toolResults = toolResults == null ? List.of() : List.copyOf(toolResults);
        pendingTurnIds = pendingTurnIds == null ? Set.of() : Set.copyOf(pendingTurnIds);
        tools = tools == null ? List.of() : List.copyOf(tools);
    }

    public ProjectionInput(String systemRules, String taskView, List<PendingCard> pendingCards,
                           List<TurnFact> recentTurns, List<ToolResultView> toolResults) {
        this(systemRules, taskView, pendingCards, recentTurns, toolResults, Set.of(), List.of());
    }

    public ProjectionInput(String systemRules, String taskView, List<PendingCard> pendingCards,
                           List<TurnFact> recentTurns) {
        this(systemRules, taskView, pendingCards, recentTurns, List.of(), Set.of(), List.of());
    }
}
