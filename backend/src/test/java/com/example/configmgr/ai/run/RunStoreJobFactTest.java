package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class RunStoreJobFactTest {

    private final FakeLeaseRedis fake = new FakeLeaseRedis();
    private final RunStore store = new RunStore(this.fake.redis, new AiProperties());

    @Test
    void executionLedgerRoundTripPreservesStructuredJobStatus() throws Exception {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId("call-job-status");
        pending.setName("check_job_status");
        pending.setKind(PendingToolCall.KIND_BACKEND);
        pending.setArguments("{\"jobId\":41}");
        pending.setOutcome(ToolOutcome.OK.wire());
        pending.setExecuted(true);
        com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER.readerForUpdating(pending)
                .readValue("{\"jobStatus\":\"FAILED\"}");

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 7L)) {
            this.store.appendLedger("run-job-status-ledger", pending,
                    "作业 #41 [EXPORT] 状态:RUNNING 进度:1/4 错误:0");

            assertThat(this.store.ledger("run-job-status-ledger")).singleElement().satisfies(record ->
                    assertThat(record).containsEntry("jobStatus", "FAILED"));
        }
    }

    @Test
    void executionLedgerRoundTripPreservesFinalFactAndStartJobStatus() {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId("call-host-start");
        pending.setName("start_export");
        pending.setKind(PendingToolCall.KIND_CONFIRM);
        pending.setArguments("{\"taskId\":7}");
        pending.setOutcome(ToolOutcome.OK.wire());
        pending.setExecuted(true);
        pending.setCreatedJobId(501L);
        pending.setJobStatus("RUNNING");
        Map<String, Object> target = new java.util.LinkedHashMap<>();
        target.put("taskId", "7");
        target.put("jobId", "501");
        target.put("conditionSummary", "不筛选（全部数据）");
        Map<String, Object> preflight = new java.util.LinkedHashMap<>();
        preflight.put("reportHash", "approved-hash");
        preflight.put("finalFact", Map.of("target", target, "message", "导出作业已创建"));
        pending.setPreflight(preflight);

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 7L)) {
            this.store.appendLedger("run-final-fact-ledger", pending, "导出作业已创建");

            assertThat(this.store.ledger("run-final-fact-ledger")).singleElement().satisfies(record -> {
                assertThat(record)
                        .containsEntry("preflightHash", "approved-hash")
                        .containsEntry("jobStatus", "RUNNING")
                        .containsEntry("finalFact", Map.of("target", target, "message", "导出作业已创建"));
                assertThat(record).doesNotContainKey("preflight");
            });
        }
    }

    @Test
    void executionLedgerRoundTripPreservesCreatedJobIdAsAString() {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId("call-job");
        pending.setName("create_task");
        pending.setKind(PendingToolCall.KIND_CONFIRM);
        pending.setArguments("{\"taskId\":7}");
        pending.setOutcome(ToolOutcome.OK.wire());
        pending.setExecuted(true);
        assertThat(PendingToolCall.class.getDeclaredFields())
                .as("PendingToolCall 必须先有持久化 createdJobId 字段")
                .anyMatch(field -> "createdJobId".equals(field.getName()));
        try {
            Field field = PendingToolCall.class.getDeclaredField("createdJobId");
            field.setAccessible(true);
            field.set(pending, 9007199254740991L);
        } catch (ReflectiveOperationException ex) {
            throw new AssertionError(ex);
        }

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 7L)) {
            this.store.appendLedger("run-job-ledger", pending, "发布作业已启动（作业 #1）");

            assertThat(this.store.ledger("run-job-ledger")).singleElement().satisfies(record ->
                    assertThat(record).containsEntry("createdJobId", "9007199254740991"));
        }
    }
}
