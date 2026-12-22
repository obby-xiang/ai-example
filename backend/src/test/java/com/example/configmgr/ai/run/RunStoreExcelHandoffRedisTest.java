package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真实 standalone Redis（127.0.0.1:6379）执行 {@code HANDOFF_CONFIRM_TO_FRONTEND_SCRIPT}：
 * 锁定 req/decided 清位、参数/preflight 保留、重复交接幂等与交接后 {@code FRONTEND_RESULT} 可写。
 */
class RunStoreExcelHandoffRedisTest {

    private static final String HOST = "127.0.0.1";

    private static final int PORT = 6379;

    private static final String CALL_ID = "call-excel-handoff";

    private static final String ARGS = "{\"workbookId\":\"7:DEMO\",\"searchString\":\"Alpha\",\"replacement\":\"Beta\"}";

    private static final String HASH = "hash-real-1";

    private LettuceConnectionFactory connectionFactory;

    private StringRedisTemplate redis;

    private RunStore store;

    private RequestContextUtils.SafeCloseable identity;

    private String runId;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        this.connectionFactory = new LettuceConnectionFactory(HOST, PORT);
        this.connectionFactory.afterPropertiesSet();
        this.connectionFactory.start();
        this.redis = new StringRedisTemplate(this.connectionFactory);
        this.redis.afterPropertiesSet();
        this.store = new RunStore(this.redis, new AiProperties());
        this.runId = "excel-handoff-redis-" + UUID.randomUUID();
    }

    @AfterEach
    void tearDown() {
        if (this.redis != null && this.store != null) {
            this.redis.delete(List.of(this.store.pendingKey(this.runId), this.store.reqKey(this.runId),
                    this.store.decidedKey(this.runId), this.store.claimKey(this.runId),
                    RunStore.runScopedKey(RunStore.FENCE_RUN_PREFIX, this.runId)));
        }
        if (this.connectionFactory != null) {
            this.connectionFactory.destroy();
        }
        if (this.identity != null) {
            this.identity.close();
        }
    }

    @Test
    void handoffClearsReqAndDecidedKeepsPayloadIsIdempotentAndAllowsFrontendResult() {
        Map<String, Object> preflight = new LinkedHashMap<>();
        preflight.put("reportHash", HASH);
        preflight.put("target", Map.of("workbookId", "7:DEMO", "searchString", "Alpha", "replacement", "Beta",
                "searchTarget", "VALUE"));
        preflight.put("impact", "批准后将在当前 Workbook 按上述条件执行替换");
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(CALL_ID);
        pending.setName("excel_replace");
        pending.setType("function");
        pending.setKind(PendingToolCall.KIND_CONFIRM);
        pending.setStatus(PendingToolCall.PENDING);
        pending.setArguments(ARGS);
        pending.setPreflight(preflight);
        this.store.putPending(this.runId, pending);

        PendingToolCall marked = this.store.markRequestEmitted(this.runId, CALL_ID, 123456L);
        assertThat(marked.getReq()).isTrue();
        PendingToolCall approved = new PendingToolCall();
        approved.setToolCallId(CALL_ID);
        approved.setName("excel_replace");
        approved.setType("function");
        approved.setKind(PendingToolCall.KIND_CONFIRM);
        approved.setStatus(PendingToolCall.APPROVED);
        approved.setArguments(ARGS);
        approved.setPreflight(preflight);
        assertThat(this.store.tryApplyDecision(this.runId, approved).won()).isTrue();
        assertThat(this.store.pendingRaw(this.runId, CALL_ID).getStatus()).isEqualTo(PendingToolCall.APPROVED);
        assertThat(this.store.decidedStatus(this.runId, CALL_ID)).isEqualTo(PendingToolCall.APPROVED);
        assertThat(this.redis.opsForHash().hasKey(this.store.reqKey(this.runId), CALL_ID)).isTrue();
        assertThat(this.redis.opsForHash().hasKey(this.store.decidedKey(this.runId), CALL_ID)).isTrue();
        assertThat(this.redis.getExpire(this.store.pendingKey(this.runId), TimeUnit.MILLISECONDS)).isPositive();

        RunStore.ConfirmHandoffResult first = this.store.handoffConfirmedToFrontend(this.runId, CALL_ID, ARGS, HASH);

        assertThat(first.outcome()).isEqualTo(RunStore.ConfirmHandoffOutcome.TRANSITIONED);
        PendingToolCall handed = this.store.pendingRaw(this.runId, CALL_ID);
        assertThat(handed.getKind()).isEqualTo(PendingToolCall.KIND_FRONTEND);
        assertThat(handed.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(handed.getArguments()).isEqualTo(ARGS);
        assertThat(handed.getPreflight()).containsEntry("reportHash", HASH)
                .containsKey("target")
                .containsEntry("impact", "批准后将在当前 Workbook 按上述条件执行替换");
        assertThat(handed.getReq()).isNotEqualTo(Boolean.TRUE);
        assertThat(handed.getReqAtMs()).isZero();
        assertThat(this.redis.opsForHash().hasKey(this.store.reqKey(this.runId), CALL_ID)).isFalse();
        assertThat(this.redis.opsForHash().hasKey(this.store.decidedKey(this.runId), CALL_ID)).isFalse();
        assertThat(this.store.decisionOf(this.runId, CALL_ID)).isNull();
        assertThat(this.redis.getExpire(this.store.pendingKey(this.runId), TimeUnit.MILLISECONDS)).isPositive();

        RunStore.ConfirmHandoffResult second = this.store.handoffConfirmedToFrontend(this.runId, CALL_ID, ARGS, HASH);

        assertThat(second.outcome()).isEqualTo(RunStore.ConfirmHandoffOutcome.ALREADY_FRONTEND);
        PendingToolCall afterRepeat = this.store.pendingRaw(this.runId, CALL_ID);
        assertThat(afterRepeat.getKind()).isEqualTo(PendingToolCall.KIND_FRONTEND);
        assertThat(afterRepeat.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(afterRepeat.getArguments()).isEqualTo(ARGS);
        assertThat(afterRepeat.getPreflight()).containsEntry("reportHash", HASH);
        assertThat(this.store.decisionOf(this.runId, CALL_ID)).isNull();
        assertThat(this.redis.opsForHash().hasKey(this.store.reqKey(this.runId), CALL_ID)).isFalse();

        PendingToolCall result = new PendingToolCall();
        result.setToolCallId(CALL_ID);
        result.setName("excel_replace");
        result.setType("function");
        result.setKind(PendingToolCall.KIND_FRONTEND);
        result.setStatus(PendingToolCall.FRONTEND_RESULT);
        result.setArguments(ARGS);
        result.setPreflight(preflight);
        result.setOutcome("ok");
        result.setResultText("{\"status\":\"succeeded\",\"planId\":\"plan-1\",\"contentVersion\":2}");

        assertThat(this.store.tryApplyDecision(this.runId, result).won())
                .as("交接清位后 FRONTEND_RESULT 决策可写").isTrue();
        PendingToolCall done = this.store.pendingRaw(this.runId, CALL_ID);
        assertThat(done.getStatus()).isEqualTo(PendingToolCall.FRONTEND_RESULT);
        assertThat(done.getResultText()).isEqualTo("{\"status\":\"succeeded\",\"planId\":\"plan-1\",\"contentVersion\":2}");
        assertThat(done.getArguments()).isEqualTo(ARGS);
        assertThat(done.getPreflight()).containsEntry("reportHash", HASH);
        assertThat(this.store.decidedStatus(this.runId, CALL_ID)).isEqualTo(PendingToolCall.FRONTEND_RESULT);
        assertThat(this.redis.opsForHash().hasKey(this.store.decidedKey(this.runId), CALL_ID)).isTrue();
        assertThat(this.store.tryApplyDecision(this.runId, result).won())
                .as("重复结果写入被 decision guard 幂等拒绝").isFalse();
    }
}
