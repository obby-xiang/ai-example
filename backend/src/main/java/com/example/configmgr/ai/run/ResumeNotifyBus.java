package com.example.configmgr.ai.run;

import com.example.configmgr.ai.tenant.TenantUser;
import org.apache.commons.lang3.StringUtils;

import java.util.function.Consumer;

/**
 * 续跑通知专用总线：频道固定为 {@code ai:resume-notify:<tenant>:<user>:<runId>}。
 *
 * <p>通知只承担调度提示职责，不是执行事实；载荷仅允许 runId 或空调度标记。
 * 频道独立于 {@code ai:wake}（后者只负责 SSE 补帧）。
 */
public interface ResumeNotifyBus {

    String CHANNEL_PREFIX = "ai:resume-notify:";

    interface Subscription extends AutoCloseable {

        @Override
        void close();

        /**
         * 订阅句柄是否已确认关闭；退订被拒绝时应返回 false 以便调用方重试。
         */
        default boolean isClosed() {
            return true;
        }

    }

    /**
     * 发布一次续跑通知；失败只记录 WARN，不影响已落库决策与 POST 结果。
     */
    void publish(TenantUser identity, String runId);

    /**
     * 订阅指定身份与 run 的通知；订阅失败返回 {@code null}，不得抛出或阻塞取租。
     */
    Subscription subscribe(TenantUser identity, String runId, Consumer<String> onNotify);

    static String channel(TenantUser identity, String runId) {
        if (identity == null) {
            throw new IllegalArgumentException("resume notify channel requires explicit tenant/user identity");
        }
        if (StringUtils.isBlank(runId)) {
            throw new IllegalArgumentException("resume notify channel requires runId");
        }
        return CHANNEL_PREFIX + identity.tenantId() + ":" + identity.userId() + ":" + runId;
    }

}
