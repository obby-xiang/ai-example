package com.example.configmgr.ai.web;

import com.example.configmgr.ai.observe.LogSampling;
import com.example.configmgr.ai.resultview.ResultView;
import com.example.configmgr.ai.resultview.ToolResultViewProvider;
import com.example.configmgr.ai.run.RecoveryViewMapper;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;

import java.util.List;
import java.util.Map;

/**
 * 历史归档的结果视图投影：controller 与 RecoveryCoordinator 共用同一实现。
 *
 * <p>历史是"重放"，不是"重新查库"：投影器必须使用那次调用的结果原文，禁止用当前业务库改写
 * 过去的卡面。未声明投影的工具不产 {@code resultView} 键；投影器异常只 WARN，不影响历史/恢复响应。
 */
@Slf4j
public class HistoryResultViewResolver implements RecoveryViewMapper.ResultViewResolver {

    private final List<ToolResultViewProvider> providers;

    public HistoryResultViewResolver(List<ToolResultViewProvider> providers) {
        this.providers = List.copyOf(CollectionUtils.emptyIfNull(providers));
    }

    @Override
    public Map<String, Object> resolve(String toolCallId, String toolName, String resultText) {
        if (CollectionUtils.isEmpty(this.providers) || toolName == null || toolCallId == null) {
            return Map.of();
        }
        for (ToolResultViewProvider provider : this.providers) {
            if (!provider.isSupported(toolName)) {
                continue;
            }
            try {
                ResultView view = provider.build(toolCallId, toolName, resultText, true);
                return view == null ? Map.of() : view.toMap();
            } catch (RuntimeException ex) {
                if (LogSampling.canAcquire("history-result-view-build")) {
                    log.warn("history resultView build failed (no view this time, card shape without view) tool={} toolCallId={}",
                            toolName, toolCallId, ex);
                }
                return Map.of();
            }
        }
        return Map.of();
    }
}
