package com.example.configmgr.ai.form;

import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.slot.SlotDefinition;
import com.example.configmgr.ai.slot.TaskSlots;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class GenerativeFormGuardImportTest {

    private final GenerativeFormGuard guard = new GenerativeFormGuard(() -> List.of(
            new SlotDefinition("A", "配置A", List.of()),
            new SlotDefinition("B", "配置B", List.of())));

    private static final String RUN_ID = "run-guard-review-assign";

    private static final String SESSION_ID = "session-guard-review-assign";

    private static final long TASK_ID = 61L;

    private static final String REVIEW_FORM_ARGS = "{\"form\":{\"purpose\":\"ASSIGN_REVIEWER\",\"title\":\"提交复核\","
            + "\"fields\":[{\"key\":\"reviewerId\",\"label\":\"审核人\",\"type\":\"single_select\","
            + "\"required\":true,\"options\":[{\"value\":\"102\",\"label\":\"复核人02\"}]}]}}";

    @Test
    void modelIssuedAssignReviewerFormIsRejectedBeforeParking() {
        GenerativeFormGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
                REVIEW_FORM_ARGS, context("import", "IMPORT", "UPLOAD", true));

        assertThat(verdict.accepted()).isFalse();
        assertThat(verdict.code()).isEqualTo(GenerativeFormRules.SCHEMA_REJECTED);
        assertThat(verdict.render()).contains(GenerativeFormRules.PURPOSE_SELECT_DEFINITIONS);
    }

    @Test
    void hostIssuedAssignReviewerResultIsAcceptedOnlyForBoundHostEntryAndIdentity() throws Exception {
        InMemoryRunStore store = new InMemoryRunStore(true);
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            RunSnapshot snapshot = store.seedRun(RUN_ID, SESSION_ID);
            snapshot.setTenantId(1L);
            snapshot.setUserId(101L);
            snapshot.setContext(AiContext.of("import", "IMPORT", "UPLOAD", TASK_ID, "COMPLETED", Map.of()).toMap());
            store.save(snapshot);
            String toolCallId = ReviewAssignmentForm.toolCallId(RUN_ID, TASK_ID);
            PendingToolCall host = hostAssignEntry(toolCallId);
            store.putPending(RUN_ID, host);
            GenerativeFormGuard storeGuard = new GenerativeFormGuard(() -> List.of(), store);

            String result = "{\"reviewerId\":\"102\"}";
            assertThat(storeGuard.inspectResult(RUN_ID, toolCallId, GenerativeFormRules.TOOL_NAME,
                    REVIEW_FORM_ARGS, result, "ok", false).accepted()).isTrue();

            // 模型伪造 hostIssued、错误 toolCallId、跨 run、非宿主来源均拒绝
            PendingToolCall forgedHostFlag = hostAssignEntry(toolCallId);
            forgedHostFlag.setHostIssued(false);
            store.putPending(RUN_ID, forgedHostFlag);
            assertBindingRejected(storeGuard, RUN_ID, toolCallId, REVIEW_FORM_ARGS, result);

            PendingToolCall otherId = hostAssignEntry("host-review-assign-form-other-61");
            store.putPending(RUN_ID, otherId);
            assertBindingRejected(storeGuard, RUN_ID, otherId.getToolCallId(), REVIEW_FORM_ARGS, result);

            PendingToolCall modelPending = hostAssignEntry("call-model-review");
            modelPending.setHostIssued(false);
            modelPending.setToolCallId("call-model-review");
            store.putPending(RUN_ID, modelPending);
            assertBindingRejected(storeGuard, RUN_ID, "call-model-review", REVIEW_FORM_ARGS, result);

            store.putPending(RUN_ID, hostAssignEntry(toolCallId));
            try (RequestContextUtils.SafeCloseable other = RequestContextUtils.useContext(1L, 202L)) {
                assertBindingRejected(storeGuard, RUN_ID, toolCallId, REVIEW_FORM_ARGS, result);
            }
            assertBindingRejected(storeGuard, RUN_ID, toolCallId, REVIEW_FORM_ARGS,
                    "{\"reviewerId\":\"102\",\"definitionDisplaySnapshot\":[]}");
            assertBindingRejected(storeGuard, RUN_ID, toolCallId, REVIEW_FORM_ARGS,
                    "{\"reviewerId\":\"999\"}");
        }
    }

    @Test
    void forgedReviewBindingReusesSchemaUnavailableWithSpecificMessage() {
        InMemoryRunStore store = new InMemoryRunStore(true);
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            RunSnapshot snapshot = store.seedRun(RUN_ID, SESSION_ID);
            snapshot.setTenantId(1L);
            snapshot.setUserId(101L);
            snapshot.setContext(AiContext.of("import", "IMPORT", "UPLOAD", TASK_ID, "COMPLETED", Map.of()).toMap());
            store.save(snapshot);
            String toolCallId = ReviewAssignmentForm.toolCallId(RUN_ID, TASK_ID);
            PendingToolCall forged = hostAssignEntry(toolCallId);
            forged.setHostIssued(false);
            store.putPending(RUN_ID, forged);
            GenerativeFormGuard storeGuard = new GenerativeFormGuard(() -> List.of(), store);

            GenerativeFormGuard.Verdict verdict = storeGuard.inspectResult(RUN_ID, toolCallId,
                    GenerativeFormRules.TOOL_NAME, REVIEW_FORM_ARGS, "{\"reviewerId\":\"102\"}", "ok", false);

            assertThat(verdict.accepted()).isFalse();
            assertThat(verdict.code()).isEqualTo(GenerativeFormRules.RESULT_REJECTED);
            assertThat(verdict.issues()).anySatisfy(issue -> {
                assertThat(issue.code()).isEqualTo(FormIssueCodes.RESULT_SCHEMA_UNAVAILABLE);
                assertThat(issue.message()).contains("宿主复核表单");
            });
        }
    }

    private static void assertBindingRejected(GenerativeFormGuard guard, String runId, String toolCallId,
                                              String arguments, String result) {
        GenerativeFormGuard.Verdict verdict = guard.inspectResult(runId, toolCallId,
                GenerativeFormRules.TOOL_NAME, arguments, result, "ok", false);
        assertThat(verdict.accepted()).isFalse();
        assertThat(verdict.code()).isEqualTo(GenerativeFormRules.RESULT_REJECTED);
    }

    private static PendingToolCall hostAssignEntry(String toolCallId) {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(toolCallId);
        pending.setName(AiToolNames.GENERATIVE_FORM);
        pending.setType("function");
        pending.setArguments(REVIEW_FORM_ARGS);
        pending.setKind(PendingToolCall.KIND_FRONTEND);
        pending.setHostIssued(true);
        pending.setStatus(PendingToolCall.PENDING);
        return pending;
    }

    @Test
    void importUploadWithInitializedSelectionAndCatalogOptionsIsAccepted() {
        GenerativeFormGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
                formArguments(), context("import", "IMPORT", "UPLOAD", true));

        assertThat(verdict.accepted()).isTrue();
    }

    @Test
    void importUninitializedSelectionIsRejected() {
        GenerativeFormGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
                formArguments(), context("import", "IMPORT", "UPLOAD", false));

        assertThat(verdict.accepted()).isFalse();
        assertThat(verdict.code()).isEqualTo("FORM_SLOTS_ALREADY_KNOWN");
    }

    @Test
    void importOutsideUploadStepIsRejected() {
        GenerativeFormGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
                formArguments(), context("import", "IMPORT", "PRECHECK", true));

        assertThat(verdict.accepted()).isFalse();
    }

    @Test
    void exportStepContractIsUnchanged() {
        assertThat(this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME, formArguments(),
                context("export", "EXPORT", "SELECT_DEFS", true)).accepted()).isTrue();
        assertThat(this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME, formArguments(),
                context("export", "EXPORT", "EXPORT", true)).accepted()).isFalse();
        assertThat(this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME, formArguments(),
                context("import", "EXPORT", "UPLOAD", true)).accepted()).isFalse();
    }

    private static AiContext context(String page, String taskType, String step, boolean initialized) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put(TaskSlots.EXTRA_KEY, new TaskSlots(taskType, List.of("A"), false, initialized).toMap());
        return AiContext.of(page, taskType, step, 31L, "ACTIVE", extra);
    }

    private static String formArguments() {
        return "{\"form\":{\"purpose\":\"SELECT_DEFINITIONS\",\"title\":\"选择配置项\","
                + "\"fields\":[{\"key\":\"defCodes\",\"label\":\"配置项\",\"type\":\"multi_select\","
                + "\"required\":true,\"defaultValue\":[\"A\"],"
                + "\"options\":[{\"value\":\"A\",\"label\":\"配置A\"},{\"value\":\"B\",\"label\":\"配置B\"}]}]}}";
    }
}
