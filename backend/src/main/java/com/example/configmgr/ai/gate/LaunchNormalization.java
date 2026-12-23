package com.example.configmgr.ai.gate;

import com.example.configmgr.export.filter.ExportJobInput;
import org.springframework.lang.NonNull;

import java.util.List;

/**
 * 确认预检与启动共用的归一化结果：最终冻结条目与本次实际丢弃标记。
 */
public record LaunchNormalization(@NonNull List<ExportJobInput.Item> items, boolean conditionsDropped) {

    public LaunchNormalization {
        items = List.copyOf(items);
    }
}
