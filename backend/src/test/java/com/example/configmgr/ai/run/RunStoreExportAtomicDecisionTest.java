package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import com.example.configmgr.export.filter.ExportJobInput;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * EXPORT 批准五键原子决策：pending/decided/claim/confirmed/latest 同槽。
 */
class RunStoreExportAtomicDecisionTest {

    private static final String RUN_ID = "run-export-decision";
    private static final String OTHER_RUN = "run-export-decision-b";
    private static final String TOOL = "call-export-decision";
    private static final String OTHER_TOOL = "call-export-decision-b";
    private static final long TASK_ID = 7L;

    private final FakeLeaseRedis fake = new FakeLeaseRedis();
    private final AiProperties properties = new AiProperties();
    private final RunStore store = new RunStore(this.fake.redis, this.properties);
    private final List<ExportJobInput.Item> firstItems = List.of(
            new ExportJobInput.Item("MERP_HTAX_SS_030", Map.of("taxCalcCommunityCode", List.of("0021", "0031"))));
    private final List<ExportJobInput.Item> secondItems = List.of(
            new ExportJobInput.Item("MERP_HTAX_SS_030", Map.of("taxCalcCommunityCode", List.of("0099"))));
    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        this.fake.enableClusterMode();
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void approveAtomicallyWritesGuardPendingAndLatestWithSequenceFromOneAndConfirmedPttl() throws Exception {
        PendingToolCall pending = putPending(PendingToolCall.PENDING, TOOL);
        String confirmedKey = ExportFilterDraftStore.confirmedKey(RUN_ID, TOOL);
        String latestKey = ExportFilterDraftStore.latestKey(TASK_ID);
        Duration ttl = Duration.ofMinutes(37);
        this.fake.seedString(confirmedKey, draftJson(firstItems, 2L), ttl);

        RunStore.DecisionClaim claim = this.store.tryApplyExportDecision(RUN_ID,
                approved(pending), confirmedKey, latestKey);

        assertThat(claim.won()).isTrue();
        assertThat(claim.recorded()).startsWith(PendingToolCall.APPROVED + "|");
        assertThat(this.store.pendingRaw(RUN_ID, TOOL).getStatus()).isEqualTo(PendingToolCall.APPROVED);
        assertThat(this.store.decisionOf(RUN_ID, TOOL)).isEqualTo(claim.recorded());
        JsonNode latest = AiJsonUtils.OBJECT_MAPPER.readTree(this.fake.string(latestKey));
        assertThat(latest.path("items")).isEqualTo(AiJsonUtils.OBJECT_MAPPER.valueToTree(firstItems));
        assertThat(latest.path("revision").asText()).isEqualTo("2");
        assertThat(latest.path("ownerRunId").asText()).isEqualTo(RUN_ID);
        assertThat(latest.path("ownerToolCallId").asText()).isEqualTo(TOOL);
        assertThat(latest.path("sequence").asLong()).isEqualTo(1L);
        assertThat(latest.has("confirmationFence")).isFalse();
        assertThat(this.fake.expiry(latestKey)).isEqualTo(this.fake.expiry(confirmedKey));
        assertThat(this.fake.expiry(latestKey)).isEqualTo(ttl);
        assertThat(this.fake.lastScriptKeys).containsExactly(
                this.store.pendingKey(RUN_ID), this.store.decidedKey(RUN_ID), this.store.claimKey(RUN_ID),
                confirmedKey, latestKey);
        assertThat(this.fake.lastScriptSlots).containsOnly(this.fake.lastScriptSlots.getFirst());
    }

    @Test
    void secondApprovalIncrementsSequenceAndReplacesOwnerAndItems() throws Exception {
        String latestKey = ExportFilterDraftStore.latestKey(TASK_ID);
        String confirmedA = ExportFilterDraftStore.confirmedKey(RUN_ID, TOOL);
        this.fake.seedString(confirmedA, draftJson(firstItems, 2L), Duration.ofMinutes(37));
        assertThat(this.store.tryApplyExportDecision(RUN_ID, approved(putPending(PendingToolCall.PENDING, TOOL)),
                confirmedA, latestKey).won()).isTrue();

        String confirmedB = ExportFilterDraftStore.confirmedKey(OTHER_RUN, OTHER_TOOL);
        this.fake.seedString(confirmedB, draftJson(secondItems, 3L), Duration.ofMinutes(20));
        RunStore.DecisionClaim second = this.store.tryApplyExportDecision(OTHER_RUN,
                approved(putPending(OTHER_RUN, PendingToolCall.PENDING, OTHER_TOOL)), confirmedB, latestKey);

        assertThat(second.won()).isTrue();
        JsonNode latest = AiJsonUtils.OBJECT_MAPPER.readTree(this.fake.string(latestKey));
        assertThat(latest.path("sequence").asLong()).isEqualTo(2L);
        assertThat(latest.path("ownerRunId").asText()).isEqualTo(OTHER_RUN);
        assertThat(latest.path("ownerToolCallId").asText()).isEqualTo(OTHER_TOOL);
        assertThat(latest.path("items")).isEqualTo(AiJsonUtils.OBJECT_MAPPER.valueToTree(secondItems));
        assertThat(latest.path("revision").asText()).isEqualTo("3");
        assertThat(this.fake.string(confirmedA)).isNotBlank();
    }

    @Test
    void guardLostReturnsExistingGuardAndNeverWritesLatest() throws Exception {
        PendingToolCall pending = putPending(PendingToolCall.PENDING, TOOL);
        String confirmedKey = ExportFilterDraftStore.confirmedKey(RUN_ID, TOOL);
        String latestKey = ExportFilterDraftStore.latestKey(TASK_ID);
        this.fake.seedString(confirmedKey, draftJson(firstItems, 2L), Duration.ofMinutes(37));
        String existing = PendingToolCall.APPROVED + "|1|inst-other";
        this.fake.table(this.store.decidedKey(RUN_ID)).put(TOOL, existing);

        RunStore.DecisionClaim claim = this.store.tryApplyExportDecision(RUN_ID,
                approved(pending), confirmedKey, latestKey);

        assertThat(claim.won()).isFalse();
        assertThat(claim.recorded()).isEqualTo(existing);
        assertThat(this.fake.string(latestKey)).isNull();
        assertThat(this.store.pendingRaw(RUN_ID, TOOL).getStatus()).isEqualTo(PendingToolCall.PENDING);
    }

    @Test
    void statusAndClaimConflictsReturnNotWonWithoutLatestWrite() throws Exception {
        String latestKey = ExportFilterDraftStore.latestKey(TASK_ID);
        String confirmedKey = ExportFilterDraftStore.confirmedKey(RUN_ID, TOOL);
        this.fake.seedString(confirmedKey, draftJson(firstItems, 2L), Duration.ofMinutes(37));
        PendingToolCall alreadyApproved = putPending(PendingToolCall.APPROVED, TOOL);

        RunStore.DecisionClaim statusConflict = this.store.tryApplyExportDecision(RUN_ID,
                approved(alreadyApproved), confirmedKey, latestKey);
        assertThat(statusConflict.won()).isFalse();
        assertThat(this.fake.string(latestKey)).isNull();

        PendingToolCall claimed = putPending(PendingToolCall.PENDING, TOOL);
        this.fake.table(this.store.claimKey(RUN_ID)).put(TOOL, "0|other-instance");
        RunStore.DecisionClaim claimConflict = this.store.tryApplyExportDecision(RUN_ID,
                approved(claimed), confirmedKey, latestKey);
        assertThat(claimConflict.won()).isFalse();
        assertThat(this.fake.string(latestKey)).isNull();
        assertThat(this.store.pendingRaw(RUN_ID, TOOL).getStatus()).isEqualTo(PendingToolCall.PENDING);
    }

    @Test
    void confirmedMissingCorruptOrExpiredFailsClosedWithoutAnyPartialWrite() throws Exception {
        String latestKey = ExportFilterDraftStore.latestKey(TASK_ID);
        String latestBefore = latestJson(firstItems, 1L, "owner-run", "owner-tool", 4L);
        this.fake.seedString(latestKey, latestBefore, Duration.ofMinutes(50));
        PendingToolCall pending = putPending(PendingToolCall.PENDING, TOOL);
        String confirmedKey = ExportFilterDraftStore.confirmedKey(RUN_ID, TOOL);

        assertThatThrownBy(() -> this.store.tryApplyExportDecision(RUN_ID, approved(pending),
                confirmedKey, latestKey))
                .isInstanceOf(AiStateUnavailableException.class);
        assertUntouched(latestKey, latestBefore);

        this.fake.seedString(confirmedKey, "not-json", Duration.ofMinutes(37));
        assertThatThrownBy(() -> this.store.tryApplyExportDecision(RUN_ID, approved(pending),
                confirmedKey, latestKey))
                .isInstanceOf(AiStateUnavailableException.class);
        assertUntouched(latestKey, latestBefore);

        this.fake.seedStringWithoutTtl(confirmedKey, draftJson(firstItems, 2L));
        assertThatThrownBy(() -> this.store.tryApplyExportDecision(RUN_ID, approved(pending),
                confirmedKey, latestKey))
                .isInstanceOf(AiStateUnavailableException.class);
        assertUntouched(latestKey, latestBefore);

        this.fake.expireKey(confirmedKey);
        assertThatThrownBy(() -> this.store.tryApplyExportDecision(RUN_ID, approved(pending),
                confirmedKey, latestKey))
                .isInstanceOf(AiStateUnavailableException.class);
        assertUntouched(latestKey, latestBefore);
    }

    @Test
    void corruptLatestFailsClosedWithoutAnyPartialWrite() throws Exception {
        PendingToolCall pending = putPending(PendingToolCall.PENDING, TOOL);
        String confirmedKey = ExportFilterDraftStore.confirmedKey(RUN_ID, TOOL);
        String latestKey = ExportFilterDraftStore.latestKey(TASK_ID);
        this.fake.seedString(confirmedKey, draftJson(firstItems, 2L), Duration.ofMinutes(37));

        this.fake.seedString(latestKey, "{\"items\":[]}", Duration.ofMinutes(50));
        assertThatThrownBy(() -> this.store.tryApplyExportDecision(RUN_ID, approved(pending),
                confirmedKey, latestKey))
                .isInstanceOf(AiStateUnavailableException.class);
        assertThat(this.fake.string(latestKey)).isEqualTo("{\"items\":[]}");

        this.fake.seedString(latestKey, "{\"items\":[],\"revision\":\"1\",\"sequence\":0}", Duration.ofMinutes(50));
        assertThatThrownBy(() -> this.store.tryApplyExportDecision(RUN_ID, approved(pending),
                confirmedKey, latestKey))
                .isInstanceOf(AiStateUnavailableException.class);
        assertThat(this.store.pendingRaw(RUN_ID, TOOL).getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(this.fake.table(this.store.decidedKey(RUN_ID))).doesNotContainKey(TOOL);
    }

    @Test
    void schemaInvalidConfirmedFailsClosedWithoutPartialWrite() throws Exception {
        String confirmedKey = ExportFilterDraftStore.confirmedKey(RUN_ID, TOOL);
        String latestKey = ExportFilterDraftStore.latestKey(TASK_ID);
        PendingToolCall pending = putPending(PendingToolCall.PENDING, TOOL);
        List<String> invalidConfirmed = List.of(
                "{\"items\":{},\"revision\":\"1\"}",
                "{\"items\":[{\"defCode\":\"MERP_HTAX_SS_030\",\"conditions\":[]}],\"revision\":\"1\"}",
                "{\"items\":[{\"defCode\":\"\",\"conditions\":{}}],\"revision\":\"1\"}",
                "{\"items\":[{\"defCode\":\"MERP_HTAX_SS_030\",\"conditions\":{}}],\"revision\":\"0\"}",
                "{\"items\":[{\"defCode\":7,\"conditions\":{}}],\"revision\":\"1\"}");
        for (String raw : invalidConfirmed) {
            this.fake.seedString(confirmedKey, raw, Duration.ofMinutes(37));
            assertThatThrownBy(() -> this.store.tryApplyExportDecision(RUN_ID, approved(pending),
                    confirmedKey, latestKey))
                    .as("schema-invalid confirmed must fail closed: " + raw)
                    .isInstanceOf(AiStateUnavailableException.class);
            assertThat(this.fake.string(latestKey)).isNull();
            assertThat(this.fake.string(confirmedKey)).isEqualTo(raw);
            assertThat(this.store.pendingRaw(RUN_ID, TOOL).getStatus()).isEqualTo(PendingToolCall.PENDING);
            assertThat(this.fake.table(this.store.decidedKey(RUN_ID))).doesNotContainKey(TOOL);
        }
    }

    @Test
    void schemaInvalidExistingLatestFailsClosedWithoutPartialWrite() throws Exception {
        String confirmedKey = ExportFilterDraftStore.confirmedKey(RUN_ID, TOOL);
        String latestKey = ExportFilterDraftStore.latestKey(TASK_ID);
        PendingToolCall pending = putPending(PendingToolCall.PENDING, TOOL);
        this.fake.seedString(confirmedKey, draftJson(firstItems, 2L), Duration.ofMinutes(37));
        List<String> invalidLatest = List.of(
                "{\"items\":{},\"revision\":\"1\",\"sequence\":1,\"ownerRunId\":\"r\",\"ownerToolCallId\":\"t\"}",
                "{\"items\":[],\"revision\":\"0\",\"sequence\":1,\"ownerRunId\":\"r\",\"ownerToolCallId\":\"t\"}",
                "{\"items\":[],\"revision\":\"1\",\"sequence\":1,\"ownerRunId\":\"\",\"ownerToolCallId\":\"t\"}");
        for (String raw : invalidLatest) {
            this.fake.seedString(latestKey, raw, Duration.ofMinutes(50));
            assertThatThrownBy(() -> this.store.tryApplyExportDecision(RUN_ID, approved(pending),
                    confirmedKey, latestKey))
                    .as("schema-invalid latest must fail closed: " + raw)
                    .isInstanceOf(AiStateUnavailableException.class);
            assertThat(this.fake.string(latestKey)).isEqualTo(raw);
            assertThat(this.store.pendingRaw(RUN_ID, TOOL).getStatus()).isEqualTo(PendingToolCall.PENDING);
            assertThat(this.fake.table(this.store.decidedKey(RUN_ID))).doesNotContainKey(TOOL);
        }
    }

    @Test
    void writeFailureOutcomesAreInfrastructureErrorsWithoutPartialWrite() throws Exception {
        String confirmedKey = ExportFilterDraftStore.confirmedKey(RUN_ID, TOOL);
        String latestKey = ExportFilterDraftStore.latestKey(TASK_ID);
        PendingToolCall pending = putPending(PendingToolCall.PENDING, TOOL);
        this.fake.seedString(confirmedKey, draftJson(firstItems, 2L), Duration.ofMinutes(37));
        String oldLatest = latestJson(firstItems, 2L, OTHER_RUN, OTHER_TOOL, 4L);
        this.fake.seedString(latestKey, oldLatest, Duration.ofMinutes(50));
        for (String outcome : List.of("WRITE_FAILED", "ROLLBACK_FAILED")) {
            this.fake.failExportDecisionWith(outcome);
            assertThatThrownBy(() -> this.store.tryApplyExportDecision(RUN_ID, approved(pending),
                    confirmedKey, latestKey))
                    .as("decision failure outcome must be infrastructure error: " + outcome)
                    .isInstanceOf(AiStateUnavailableException.class);
            assertThat(this.fake.string(latestKey)).isEqualTo(oldLatest);
            assertThat(this.store.pendingRaw(RUN_ID, TOOL).getStatus()).isEqualTo(PendingToolCall.PENDING);
            assertThat(this.fake.table(this.store.decidedKey(RUN_ID))).doesNotContainKey(TOOL);
        }
    }

    @Test
    void confirmedWithServerOwnedFieldsIsRejectedWithoutPartialWrite() throws Exception {
        String confirmedKey = ExportFilterDraftStore.confirmedKey(RUN_ID, TOOL);
        String latestKey = ExportFilterDraftStore.latestKey(TASK_ID);
        PendingToolCall pending = putPending(PendingToolCall.PENDING, TOOL);
        String oldLatest = latestJson(firstItems, 2L, OTHER_RUN, OTHER_TOOL, 4L);
        List<String> invalidConfirmed = List.of(
                "{\"items\":[],\"revision\":\"1\",\"ownerRunId\":\"preset-owner\"}",
                "{\"items\":[],\"revision\":\"1\",\"ownerToolCallId\":\"preset-tool\"}",
                "{\"items\":[],\"revision\":\"1\",\"sequence\":0}",
                "{\"items\":[],\"revision\":\"1\",\"sequence\":null}",
                "{\"items\":[{\"defCode\":\"MERP_HTAX_SS_030\",\"conditions\":{}}],\"revision\":\"1\","
                        + "\"ownerRunId\":\"preset-owner\",\"ownerToolCallId\":\"preset-tool\",\"sequence\":9}",
                "{\"items\":[],\"revision\":\"1\",\"sequence\":1,\"sequence\":2}");
        for (String raw : invalidConfirmed) {
            this.fake.seedString(confirmedKey, raw, Duration.ofMinutes(37));
            this.fake.seedString(latestKey, oldLatest, Duration.ofMinutes(50));
            Duration latestTtl = this.fake.expiry(latestKey);
            String pendingBefore = this.store.pendingRaw(RUN_ID, TOOL).getStatus();
            assertThatThrownBy(() -> this.store.tryApplyExportDecision(RUN_ID, approved(pending),
                    confirmedKey, latestKey))
                    .as("confirmed must not predefine server-owned fields: " + raw)
                    .isInstanceOf(AiStateUnavailableException.class);
            assertThat(this.fake.string(latestKey)).isEqualTo(oldLatest);
            assertThat(this.fake.expiry(latestKey)).isEqualTo(latestTtl);
            assertThat(this.store.pendingRaw(RUN_ID, TOOL).getStatus()).isEqualTo(pendingBefore);
            assertThat(this.fake.table(this.store.decidedKey(RUN_ID))).doesNotContainKey(TOOL);
            assertThat(this.fake.table(this.store.claimKey(RUN_ID))).doesNotContainKey(TOOL);
        }
    }

    private void assertUntouched(String latestKey, String latestBefore) {
        assertThat(this.fake.string(latestKey)).isEqualTo(latestBefore);
        assertThat(this.store.pendingRaw(RUN_ID, TOOL).getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(this.fake.table(this.store.decidedKey(RUN_ID))).doesNotContainKey(TOOL);
    }

    private PendingToolCall putPending(String status, String toolCallId) {
        return putPending(RUN_ID, status, toolCallId);
    }

    private PendingToolCall putPending(String runId, String status, String toolCallId) {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(toolCallId);
        pending.setName(AiToolNames.START_EXPORT);
        pending.setKind(PendingToolCall.KIND_CONFIRM);
        pending.setStatus(status);
        pending.setArguments("{\"taskId\":\"" + TASK_ID + "\"}");
        this.store.putPending(runId, pending);
        return pending;
    }

    private static PendingToolCall approved(PendingToolCall pending) {
        PendingToolCall approved = new PendingToolCall();
        approved.setToolCallId(pending.getToolCallId());
        approved.setName(pending.getName());
        approved.setKind(pending.getKind());
        approved.setStatus(PendingToolCall.APPROVED);
        approved.setReason("用户批准");
        approved.setArguments(pending.getArguments());
        return approved;
    }

    private static String draftJson(List<ExportJobInput.Item> items, long revision) throws Exception {
        return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(new ExportFilterDraftStore.Draft(items, revision));
    }

    private static String latestJson(List<ExportJobInput.Item> items, long revision, String ownerRunId,
                                     String ownerToolCallId, long sequence) throws Exception {
        ObjectNode latest = (ObjectNode) AiJsonUtils.OBJECT_MAPPER.readTree(draftJson(items, revision));
        latest.put("ownerRunId", ownerRunId);
        latest.put("ownerToolCallId", ownerToolCallId);
        latest.put("sequence", sequence);
        return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(latest);
    }
}
