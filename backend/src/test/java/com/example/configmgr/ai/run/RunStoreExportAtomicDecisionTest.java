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
 * EXPORT 批准六键原子决策：pending/decided/claim/draft/confirmed/latest 同槽；
 * 已校验 draft payload 仅在 guard 获胜时与决策同脚本写入，旧 draft 纳入回滚。
 */
class RunStoreExportAtomicDecisionTest {

    private static final String RUN_ID = "run-export-decision";
    private static final String OTHER_RUN = "run-export-decision-b";
    private static final String SESSION_ID = "session-export-decision";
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
        this.properties.setSessionTtl(Duration.ofMinutes(35));
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void approveAtomicallyWritesDraftConfirmedLatestGuardPendingAndDecidedInOneScript() throws Exception {
        PendingToolCall pending = putPending(PendingToolCall.PENDING, TOOL);
        String draftKey = draftKeyOf(RUN_ID);
        String confirmedKey = ExportFilterDraftStore.confirmedKey(RUN_ID, TOOL);
        String latestKey = ExportFilterDraftStore.latestKey(TASK_ID);
        seedDraft(RUN_ID, firstItems, 1L);
        ExportFilterDraftStore.Draft draft = new ExportFilterDraftStore.Draft(firstItems, 2L);

        RunStore.DecisionClaim claim = this.store.tryApplyExportDecision(RUN_ID, approved(pending), draft,
                draftKey, confirmedKey, latestKey);

        assertThat(claim.won()).isTrue();
        assertThat(claim.recorded()).startsWith(PendingToolCall.APPROVED + "|");
        assertThat(this.store.pendingRaw(RUN_ID, TOOL).getStatus()).isEqualTo(PendingToolCall.APPROVED);
        assertThat(this.store.decisionOf(RUN_ID, TOOL)).isEqualTo(claim.recorded());
        JsonNode draftNode = AiJsonUtils.OBJECT_MAPPER.readTree(this.fake.string(draftKey));
        assertThat(draftNode.path("items")).isEqualTo(AiJsonUtils.OBJECT_MAPPER.valueToTree(firstItems));
        assertThat(draftNode.path("revision").asText()).isEqualTo("2");
        JsonNode confirmed = AiJsonUtils.OBJECT_MAPPER.readTree(this.fake.string(confirmedKey));
        assertThat(confirmed).isEqualTo(draftNode);
        JsonNode latest = AiJsonUtils.OBJECT_MAPPER.readTree(this.fake.string(latestKey));
        assertThat(latest.path("items")).isEqualTo(AiJsonUtils.OBJECT_MAPPER.valueToTree(firstItems));
        assertThat(latest.path("revision").asText()).isEqualTo("2");
        assertThat(latest.path("ownerRunId").asText()).isEqualTo(RUN_ID);
        assertThat(latest.path("ownerToolCallId").asText()).isEqualTo(TOOL);
        assertThat(latest.path("sequence").asLong()).isEqualTo(1L);
        assertThat(latest.has("confirmationFence")).isFalse();
        assertThat(this.fake.expiry(draftKey)).isEqualTo(this.properties.getEffectiveSessionContentTtl());
        assertThat(this.fake.expiry(confirmedKey)).isEqualTo(this.properties.getEffectiveSessionContentTtl());
        assertThat(this.fake.expiry(latestKey)).isEqualTo(this.fake.expiry(confirmedKey));
        assertThat(this.fake.lastScriptKeys).containsExactly(
                this.store.pendingKey(RUN_ID), this.store.decidedKey(RUN_ID), this.store.claimKey(RUN_ID),
                draftKey, confirmedKey, latestKey);
        assertThat(this.fake.lastScriptSlots).containsOnly(this.fake.lastScriptSlots.getFirst());
    }

    @Test
    void secondApprovalIncrementsSequenceAndReplacesOwnerAndItemsWhileKeepingOldConfirmed() throws Exception {
        String latestKey = ExportFilterDraftStore.latestKey(TASK_ID);
        String confirmedA = ExportFilterDraftStore.confirmedKey(RUN_ID, TOOL);
        seedDraft(RUN_ID, firstItems, 1L);
        assertThat(this.store.tryApplyExportDecision(RUN_ID, approved(putPending(PendingToolCall.PENDING, TOOL)),
                new ExportFilterDraftStore.Draft(firstItems, 2L), draftKeyOf(RUN_ID), confirmedA, latestKey).won())
                .isTrue();

        String confirmedB = ExportFilterDraftStore.confirmedKey(OTHER_RUN, OTHER_TOOL);
        seedDraft(OTHER_RUN, secondItems, 2L);
        RunStore.DecisionClaim second = this.store.tryApplyExportDecision(OTHER_RUN,
                approved(putPending(OTHER_RUN, PendingToolCall.PENDING, OTHER_TOOL)),
                new ExportFilterDraftStore.Draft(secondItems, 3L), draftKeyOf(OTHER_RUN), confirmedB, latestKey);

        assertThat(second.won()).isTrue();
        JsonNode latest = AiJsonUtils.OBJECT_MAPPER.readTree(this.fake.string(latestKey));
        assertThat(latest.path("sequence").asLong()).isEqualTo(2L);
        assertThat(latest.path("ownerRunId").asText()).isEqualTo(OTHER_RUN);
        assertThat(latest.path("ownerToolCallId").asText()).isEqualTo(OTHER_TOOL);
        assertThat(latest.path("items")).isEqualTo(AiJsonUtils.OBJECT_MAPPER.valueToTree(secondItems));
        assertThat(latest.path("revision").asText()).isEqualTo("3");
        assertThat(this.fake.string(confirmedA)).isNotBlank();
        assertThat(this.fake.string(confirmedB)).isNotBlank();
    }

    @Test
    void guardLostReturnsExistingGuardAndLeavesDraftConfirmedLatestUntouched() throws Exception {
        PendingToolCall pending = putPending(PendingToolCall.PENDING, TOOL);
        String draftKey = draftKeyOf(RUN_ID);
        String confirmedKey = ExportFilterDraftStore.confirmedKey(RUN_ID, TOOL);
        String latestKey = ExportFilterDraftStore.latestKey(TASK_ID);
        seedDraft(RUN_ID, firstItems, 1L);
        String draftBefore = this.fake.string(draftKey);
        String existing = PendingToolCall.APPROVED + "|1|inst-other";
        this.fake.table(this.store.decidedKey(RUN_ID)).put(TOOL, existing);

        RunStore.DecisionClaim claim = this.store.tryApplyExportDecision(RUN_ID, approved(pending),
                new ExportFilterDraftStore.Draft(secondItems, 2L), draftKey, confirmedKey, latestKey);

        assertThat(claim.won()).isFalse();
        assertThat(claim.recorded()).isEqualTo(existing);
        assertThat(this.fake.string(draftKey)).isEqualTo(draftBefore);
        assertThat(this.fake.string(confirmedKey)).isNull();
        assertThat(this.fake.string(latestKey)).isNull();
        assertThat(this.store.pendingRaw(RUN_ID, TOOL).getStatus()).isEqualTo(PendingToolCall.PENDING);
    }

    @Test
    void statusAndClaimConflictsReturnNotWonWithoutDraftConfirmedOrLatestWrite() throws Exception {
        String draftKey = draftKeyOf(RUN_ID);
        String latestKey = ExportFilterDraftStore.latestKey(TASK_ID);
        String confirmedKey = ExportFilterDraftStore.confirmedKey(RUN_ID, TOOL);
        seedDraft(RUN_ID, firstItems, 1L);
        String draftBefore = this.fake.string(draftKey);
        PendingToolCall alreadyApproved = putPending(PendingToolCall.APPROVED, TOOL);
        ExportFilterDraftStore.Draft draft = new ExportFilterDraftStore.Draft(secondItems, 2L);

        RunStore.DecisionClaim statusConflict = this.store.tryApplyExportDecision(RUN_ID,
                approved(alreadyApproved), draft, draftKey, confirmedKey, latestKey);
        assertThat(statusConflict.won()).isFalse();
        assertThat(this.fake.string(draftKey)).isEqualTo(draftBefore);
        assertThat(this.fake.string(confirmedKey)).isNull();
        assertThat(this.fake.string(latestKey)).isNull();

        PendingToolCall claimed = putPending(PendingToolCall.PENDING, TOOL);
        this.fake.table(this.store.claimKey(RUN_ID)).put(TOOL, "0|other-instance");
        RunStore.DecisionClaim claimConflict = this.store.tryApplyExportDecision(RUN_ID,
                approved(claimed), draft, draftKey, confirmedKey, latestKey);
        assertThat(claimConflict.won()).isFalse();
        assertThat(this.fake.string(draftKey)).isEqualTo(draftBefore);
        assertThat(this.fake.string(confirmedKey)).isNull();
        assertThat(this.fake.string(latestKey)).isNull();
        assertThat(this.store.pendingRaw(RUN_ID, TOOL).getStatus()).isEqualTo(PendingToolCall.PENDING);
    }

    @Test
    void duplicateRequestDoesNotIncreaseDraftConfirmedRevisionOrLatestSequence() throws Exception {
        String draftKey = draftKeyOf(RUN_ID);
        String confirmedKey = ExportFilterDraftStore.confirmedKey(RUN_ID, TOOL);
        String latestKey = ExportFilterDraftStore.latestKey(TASK_ID);
        seedDraft(RUN_ID, firstItems, 1L);
        PendingToolCall pending = putPending(PendingToolCall.PENDING, TOOL);
        ExportFilterDraftStore.Draft draft = new ExportFilterDraftStore.Draft(firstItems, 2L);
        RunStore.DecisionClaim first = this.store.tryApplyExportDecision(RUN_ID, approved(pending), draft,
                draftKey, confirmedKey, latestKey);
        String draftAfterFirst = this.fake.string(draftKey);
        String confirmedAfterFirst = this.fake.string(confirmedKey);
        String latestAfterFirst = this.fake.string(latestKey);

        RunStore.DecisionClaim duplicate = this.store.tryApplyExportDecision(RUN_ID, approved(pending),
                new ExportFilterDraftStore.Draft(secondItems, 9L), draftKey, confirmedKey, latestKey);

        assertThat(first.won()).isTrue();
        assertThat(duplicate.won()).isFalse();
        assertThat(this.fake.string(draftKey)).isEqualTo(draftAfterFirst);
        assertThat(this.fake.string(confirmedKey)).isEqualTo(confirmedAfterFirst);
        assertThat(this.fake.string(latestKey)).isEqualTo(latestAfterFirst);
        assertThat(AiJsonUtils.OBJECT_MAPPER.readTree(this.fake.string(latestKey)).path("sequence").asLong())
                .isEqualTo(1L);
        assertThat(AiJsonUtils.OBJECT_MAPPER.readTree(this.fake.string(confirmedKey)).path("revision").asText())
                .isEqualTo("2");
    }

    @Test
    void invalidDraftPayloadFailsClosedWithoutPartialWriteAndKeepsOldDraftHistoricalValues() throws Exception {
        String draftKey = draftKeyOf(RUN_ID);
        String confirmedKey = ExportFilterDraftStore.confirmedKey(RUN_ID, TOOL);
        String latestKey = ExportFilterDraftStore.latestKey(TASK_ID);
        seedDraft(RUN_ID, firstItems, 1L);
        String oldDraft = this.fake.string(draftKey);
        String oldConfirmed = draftJson(secondItems, 5L);
        String oldLatest = latestJson(firstItems, 1L, "owner-run", "owner-tool", 4L);
        this.fake.seedString(confirmedKey, oldConfirmed, Duration.ofMinutes(37));
        this.fake.seedString(latestKey, oldLatest, Duration.ofMinutes(40));
        PendingToolCall pending = putPending(PendingToolCall.PENDING, TOOL);

        assertThatThrownBy(() -> this.store.tryApplyExportDecision(RUN_ID, approved(pending), null,
                draftKey, confirmedKey, latestKey))
                .isInstanceOf(IllegalArgumentException.class);
        for (ExportFilterDraftStore.Draft invalid : List.of(
                new ExportFilterDraftStore.Draft(firstItems, 0L),
                new ExportFilterDraftStore.Draft(List.of(new ExportJobInput.Item("", Map.of())), 2L))) {
            assertThatThrownBy(() -> this.store.tryApplyExportDecision(RUN_ID, approved(pending), invalid,
                    draftKey, confirmedKey, latestKey))
                    .isInstanceOf(AiStateUnavailableException.class);
            assertUntouched(draftKey, oldDraft, confirmedKey, latestKey, oldConfirmed, oldLatest);
        }
    }

    @Test
    void wrongDraftRevisionFailsClosedWithoutWrites() throws Exception {
        String draftKey = draftKeyOf(RUN_ID);
        String confirmedKey = ExportFilterDraftStore.confirmedKey(RUN_ID, TOOL);
        String latestKey = ExportFilterDraftStore.latestKey(TASK_ID);
        seedDraft(RUN_ID, firstItems, 1L);
        String oldDraft = this.fake.string(draftKey);
        PendingToolCall pending = putPending(PendingToolCall.PENDING, TOOL);

        assertThatThrownBy(() -> this.store.tryApplyExportDecision(RUN_ID, approved(pending),
                new ExportFilterDraftStore.Draft(secondItems, 3L), draftKey, confirmedKey, latestKey))
                .isInstanceOf(AiStateUnavailableException.class);

        assertThat(this.fake.string(draftKey)).isEqualTo(oldDraft);
        assertThat(this.fake.string(confirmedKey)).isNull();
        assertThat(this.fake.string(latestKey)).isNull();
        assertThat(this.store.pendingRaw(RUN_ID, TOOL).getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(this.fake.table(this.store.decidedKey(RUN_ID))).doesNotContainKey(TOOL);
    }

    @Test
    void corruptExistingLatestFailsClosedWithoutPartialWriteAndKeepsOldDraftConfirmed() throws Exception {
        PendingToolCall pending = putPending(PendingToolCall.PENDING, TOOL);
        String draftKey = draftKeyOf(RUN_ID);
        String confirmedKey = ExportFilterDraftStore.confirmedKey(RUN_ID, TOOL);
        String latestKey = ExportFilterDraftStore.latestKey(TASK_ID);
        seedDraft(RUN_ID, firstItems, 1L);
        String oldDraft = this.fake.string(draftKey);
        String oldConfirmed = draftJson(secondItems, 5L);
        this.fake.seedString(confirmedKey, oldConfirmed, Duration.ofMinutes(37));

        this.fake.seedString(latestKey, "{\"items\":[]}", Duration.ofMinutes(50));
        assertThatThrownBy(() -> this.store.tryApplyExportDecision(RUN_ID, approved(pending),
                new ExportFilterDraftStore.Draft(secondItems, 2L), draftKey, confirmedKey, latestKey))
                .isInstanceOf(AiStateUnavailableException.class);
        assertThat(this.fake.string(latestKey)).isEqualTo("{\"items\":[]}");
        assertThat(this.fake.string(confirmedKey)).isEqualTo(oldConfirmed);
        assertThat(this.fake.string(draftKey)).isEqualTo(oldDraft);
        assertThat(this.store.pendingRaw(RUN_ID, TOOL).getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(this.fake.table(this.store.decidedKey(RUN_ID))).doesNotContainKey(TOOL);

        this.fake.seedString(latestKey, "{\"items\":[],\"revision\":\"1\",\"sequence\":0}", Duration.ofMinutes(50));
        assertThatThrownBy(() -> this.store.tryApplyExportDecision(RUN_ID, approved(pending),
                new ExportFilterDraftStore.Draft(secondItems, 2L), draftKey, confirmedKey, latestKey))
                .isInstanceOf(AiStateUnavailableException.class);
        assertThat(this.fake.string(confirmedKey)).isEqualTo(oldConfirmed);
        assertThat(this.fake.string(draftKey)).isEqualTo(oldDraft);
        assertThat(this.store.pendingRaw(RUN_ID, TOOL).getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(this.fake.table(this.store.decidedKey(RUN_ID))).doesNotContainKey(TOOL);
    }

    @Test
    void schemaInvalidExistingLatestFailsClosedWithoutPartialWrite() throws Exception {
        String draftKey = draftKeyOf(RUN_ID);
        String confirmedKey = ExportFilterDraftStore.confirmedKey(RUN_ID, TOOL);
        String latestKey = ExportFilterDraftStore.latestKey(TASK_ID);
        seedDraft(RUN_ID, firstItems, 1L);
        String oldDraft = this.fake.string(draftKey);
        PendingToolCall pending = putPending(PendingToolCall.PENDING, TOOL);
        List<String> invalidLatest = List.of(
                "{\"items\":{},\"revision\":\"1\",\"sequence\":1,\"ownerRunId\":\"r\",\"ownerToolCallId\":\"t\"}",
                "{\"items\":[],\"revision\":\"0\",\"sequence\":1,\"ownerRunId\":\"r\",\"ownerToolCallId\":\"t\"}",
                "{\"items\":[],\"revision\":\"1\",\"sequence\":1,\"ownerRunId\":\"\",\"ownerToolCallId\":\"t\"}");
        for (String raw : invalidLatest) {
            this.fake.seedString(latestKey, raw, Duration.ofMinutes(50));
            assertThatThrownBy(() -> this.store.tryApplyExportDecision(RUN_ID, approved(pending),
                    new ExportFilterDraftStore.Draft(secondItems, 2L), draftKey, confirmedKey, latestKey))
                    .as("schema-invalid latest must fail closed: " + raw)
                    .isInstanceOf(AiStateUnavailableException.class);
            assertThat(this.fake.string(latestKey)).isEqualTo(raw);
            assertThat(this.fake.string(confirmedKey)).isNull();
            assertThat(this.fake.string(draftKey)).isEqualTo(oldDraft);
            assertThat(this.store.pendingRaw(RUN_ID, TOOL).getStatus()).isEqualTo(PendingToolCall.PENDING);
            assertThat(this.fake.table(this.store.decidedKey(RUN_ID))).doesNotContainKey(TOOL);
        }
    }

    @Test
    void writeFailureOutcomesAreInfrastructureErrorsWithoutPartialWriteAndKeepOldDraftHistoricalValues()
            throws Exception {
        String draftKey = draftKeyOf(RUN_ID);
        String confirmedKey = ExportFilterDraftStore.confirmedKey(RUN_ID, TOOL);
        String latestKey = ExportFilterDraftStore.latestKey(TASK_ID);
        seedDraft(RUN_ID, firstItems, 1L);
        PendingToolCall pending = putPending(PendingToolCall.PENDING, TOOL);
        String oldDraft = this.fake.string(draftKey);
        String oldConfirmed = draftJson(secondItems, 5L);
        String oldLatest = latestJson(firstItems, 2L, OTHER_RUN, OTHER_TOOL, 4L);
        this.fake.seedString(confirmedKey, oldConfirmed, Duration.ofMinutes(37));
        this.fake.seedString(latestKey, oldLatest, Duration.ofMinutes(50));
        for (String outcome : List.of("WRITE_FAILED", "ROLLBACK_FAILED")) {
            this.fake.failExportDecisionWith(outcome);
            assertThatThrownBy(() -> this.store.tryApplyExportDecision(RUN_ID, approved(pending),
                    new ExportFilterDraftStore.Draft(secondItems, 2L), draftKey, confirmedKey, latestKey))
                    .as("decision failure outcome must be infrastructure error: " + outcome)
                    .isInstanceOf(AiStateUnavailableException.class);
            assertThat(this.fake.string(latestKey)).isEqualTo(oldLatest);
            assertThat(this.fake.string(confirmedKey)).isEqualTo(oldConfirmed);
            assertThat(this.fake.string(draftKey)).isEqualTo(oldDraft);
            assertThat(this.store.pendingRaw(RUN_ID, TOOL).getStatus()).isEqualTo(PendingToolCall.PENDING);
            assertThat(this.fake.table(this.store.decidedKey(RUN_ID))).doesNotContainKey(TOOL);
        }
    }

    @Test
    void failedDecisionThenCancelLeavesNoConfirmedLatestAndKeepsDraftUnchanged() throws Exception {
        String draftKey = draftKeyOf(RUN_ID);
        String confirmedKey = ExportFilterDraftStore.confirmedKey(RUN_ID, TOOL);
        String latestKey = ExportFilterDraftStore.latestKey(TASK_ID);
        seedDraft(RUN_ID, firstItems, 1L);
        String oldDraft = this.fake.string(draftKey);
        PendingToolCall pending = putPending(PendingToolCall.PENDING, TOOL);
        this.fake.failExportDecisionWith("WRITE_FAILED");

        assertThatThrownBy(() -> this.store.tryApplyExportDecision(RUN_ID, approved(pending),
                new ExportFilterDraftStore.Draft(secondItems, 2L), draftKey, confirmedKey, latestKey))
                .isInstanceOf(AiStateUnavailableException.class);
        this.store.cancelPendings(RUN_ID);

        assertThat(this.store.pendingRaw(RUN_ID, TOOL).getStatus()).isEqualTo(PendingToolCall.CANCELLED);
        assertThat(this.fake.string(confirmedKey)).isNull();
        assertThat(this.fake.string(latestKey)).isNull();
        assertThat(this.fake.string(draftKey)).isEqualTo(oldDraft);
        assertThat(this.fake.table(this.store.decidedKey(RUN_ID))).containsKey(TOOL);
    }

    private void assertUntouched(String draftKey, String oldDraft, String confirmedKey, String latestKey,
                                 String oldConfirmed, String oldLatest) {
        assertThat(this.fake.string(draftKey)).isEqualTo(oldDraft);
        assertThat(this.fake.string(confirmedKey)).isEqualTo(oldConfirmed);
        assertThat(this.fake.string(latestKey)).isEqualTo(oldLatest);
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

    private static String draftKeyOf(String runId) {
        return ExportFilterDraftStore.draftKey(SESSION_ID, runId);
    }

    private void seedDraft(String runId, List<ExportJobInput.Item> items, long revision) throws Exception {
        this.fake.seedString(draftKeyOf(runId), draftJson(items, revision),
                Duration.ofMinutes(35).plusMinutes(2));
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
