package com.example.configmgr.ai.run;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.MapUtils;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 只读恢复视图：消息、执行现场与待决卡。{@code outcome}/{@code code} 承载业务拒绝，
 * 调用方据此区分“现场已变化”与“需重新询问”。
 */
public record RecoveryView(RecoveryOutcome outcome, String code, String conversationId,
                           String runId, long epoch, List<Map<String, Object>> messages,
                           Map<String, Object> scene, List<RecoveryCardView> pendingCards) {

    public RecoveryView {
        messages = List.copyOf(CollectionUtils.emptyIfNull(messages));
        scene = Collections.unmodifiableMap(new LinkedHashMap<>(MapUtils.emptyIfNull(scene)));
        pendingCards = List.copyOf(CollectionUtils.emptyIfNull(pendingCards));
    }
}
