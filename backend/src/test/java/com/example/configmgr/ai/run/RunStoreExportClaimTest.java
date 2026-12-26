package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import com.example.configmgr.export.filter.ExportJobInput;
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
 * EXPORT 六键原子认领：claim/pending/fence/cancel/confirmed/latest 同槽校验。
 */
class RunStoreExportClaimTest {

    private static final String RUN_ID = "run-export-claim";
    private static final String TOOL = "call-export-claim";
    private static final long TASK_ID = 7L;

    private final FakeLeaseRedis fake = new FakeLeaseRedis();
    private final AiProperties properties = new AiProperties();
    private final RunStore store = new RunStore(this.fake.redis, this.properties);
    private final List<ExportJobInput.Item> items = List.of(
            new ExportJobInput.Item("MERP_HTAX_SS_030", Map.of("taxCalcCommunityCode", List.of("0021", "0031"))));
    private RequestContextUtils.SafeCloseable identity;
    private String confirmedKey;
    private String latestKey;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        this.fake.enableClusterMode();
        this.confirmedKey = ExportFilterDraftStore.confirmedKey(RUN_ID, TOOL);
        this.latestKey = ExportFilterDraftStore.latestKey(TASK_ID);
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void validConfirmedAndLatestClaimsOnceAndWritesExecutionEvidence() throws Exception {
        seedValid();
        PendingToolCall pending = putPending("inst-a");

        RunStore.ClaimResult won = this.store.tryClaimExportExecution(RUN_ID, TOOL, "inst-a",
                this.confirmedKey, this.latestKey);

        assertThat(won.isWon()).isTrue();
        assertThat(won.outcome()).isEqualTo(RunStore.ClaimOutcome.WON);
        assertThat(this.fake.table(this.store.claimKey(RUN_ID))).containsEntry(TOOL, "0|inst-a");
        PendingToolCall claimed = this.store.pendingRaw(RUN_ID, TOOL);
        assertThat(claimed.isExecuted()).isTrue();
        assertThat(claimed.getExecutedBy()).isEqualTo("inst-a");
        assertThat(claimed.getClaimedAtMs()).isPositive();
        assertThat(this.fake.lastScriptKeys).containsExactly(
                this.store.claimKey(RUN_ID), this.store.pendingKey(RUN_ID), this.store.fenceKey(RUN_ID),
                CancellationRegistry.cancelKey(RUN_ID), this.confirmedKey, this.latestKey);
        assertThat(this.fake.lastScriptSlots).containsOnly(this.fake.lastScriptSlots.getFirst());

        RunStore.ClaimResult second = this.store.tryClaimExportExecution(RUN_ID, TOOL, "inst-b",
                this.confirmedKey, this.latestKey);
        assertThat(second.isWon()).isFalse();
        assertThat(second.outcome()).isEqualTo(RunStore.ClaimOutcome.LOST);
        assertThat(this.fake.table(this.store.claimKey(RUN_ID))).containsEntry(TOOL, "0|inst-a");
    }

    @Test
    void missingOrExpiredLatestReturnsStaleWithoutClaimOrExecution() throws Exception {
        seedConfirmed();
        PendingToolCall pending = putPending("inst-a");

        RunStore.ClaimResult missing = this.store.tryClaimExportExecution(RUN_ID, TOOL, "inst-a",
                this.confirmedKey, this.latestKey);
        assertStaleWithoutWrite(missing, pending);

        this.fake.seedStringWithoutTtl(this.latestKey, latestJson(RUN_ID, TOOL, 1L));
        RunStore.ClaimResult noTtl = this.store.tryClaimExportExecution(RUN_ID, TOOL, "inst-a",
                this.confirmedKey, this.latestKey);
        assertStaleWithoutWrite(noTtl, pending);

        this.fake.seedString(this.latestKey, latestJson(RUN_ID, TOOL, 1L), Duration.ofMinutes(10));
        this.fake.expireKey(this.latestKey);
        RunStore.ClaimResult expired = this.store.tryClaimExportExecution(RUN_ID, TOOL, "inst-a",
                this.confirmedKey, this.latestKey);
        assertStaleWithoutWrite(expired, pending);
        assertThat(this.fake.string(this.latestKey)).isNull();
    }

    @Test
    void corruptLatestReturnsStaleWithoutClaimOrExecution() throws Exception {
        seedConfirmed();
        PendingToolCall pending = putPending("inst-a");
        this.fake.seedString(this.latestKey, "not-json", Duration.ofMinutes(10));

        assertStaleWithoutWrite(this.store.tryClaimExportExecution(RUN_ID, TOOL, "inst-a",
                this.confirmedKey, this.latestKey), pending);
        assertThat(this.fake.string(this.latestKey)).isEqualTo("not-json");
    }

    @Test
    void latestOwnerMismatchReturnsStaleWithoutClaimOrExecution() throws Exception {
        seedConfirmed();
        PendingToolCall pending = putPending("inst-a");

        this.fake.seedString(this.latestKey, latestJson("other-run", TOOL, 1L), Duration.ofMinutes(10));
        assertStaleWithoutWrite(this.store.tryClaimExportExecution(RUN_ID, TOOL, "inst-a",
                this.confirmedKey, this.latestKey), pending);

        this.fake.seedString(this.latestKey, latestJson(RUN_ID, "other-tool", 1L), Duration.ofMinutes(10));
        assertStaleWithoutWrite(this.store.tryClaimExportExecution(RUN_ID, TOOL, "inst-a",
                this.confirmedKey, this.latestKey), pending);
    }

    @Test
    void latestItemsOrRevisionMismatchConfirmedReturnsStaleWithoutClaimOrExecution() throws Exception {
        seedConfirmed();
        PendingToolCall pending = putPending("inst-a");
        List<ExportJobInput.Item> otherItems = List.of(new ExportJobInput.Item("MERP_HTAX_SS_140", Map.of()));

        this.fake.seedString(this.latestKey, latestJson(RUN_ID, TOOL, 1L, otherItems, 2L),
                Duration.ofMinutes(10));
        assertStaleWithoutWrite(this.store.tryClaimExportExecution(RUN_ID, TOOL, "inst-a",
                this.confirmedKey, this.latestKey), pending);

        this.fake.seedString(this.latestKey, latestJson(RUN_ID, TOOL, 1L, this.items, 3L),
                Duration.ofMinutes(10));
        assertStaleWithoutWrite(this.store.tryClaimExportExecution(RUN_ID, TOOL, "inst-a",
                this.confirmedKey, this.latestKey), pending);
    }

    @Test
    void confirmedMissingCorruptOrExpiredReturnsStaleWithoutClaimOrExecution() throws Exception {
        PendingToolCall pending = putPending("inst-a");
        this.fake.seedString(this.latestKey, latestJson(RUN_ID, TOOL, 1L), Duration.ofMinutes(10));

        assertStaleWithoutWrite(this.store.tryClaimExportExecution(RUN_ID, TOOL, "inst-a",
                this.confirmedKey, this.latestKey), pending);

        this.fake.seedString(this.confirmedKey, "not-json", Duration.ofMinutes(10));
        assertStaleWithoutWrite(this.store.tryClaimExportExecution(RUN_ID, TOOL, "inst-a",
                this.confirmedKey, this.latestKey), pending);

        this.fake.seedStringWithoutTtl(this.confirmedKey, draftJson(2L));
        assertStaleWithoutWrite(this.store.tryClaimExportExecution(RUN_ID, TOOL, "inst-a",
                this.confirmedKey, this.latestKey), pending);
    }

    @Test
    void cancelledAndStaleFenceTakePrecedenceWithoutClaim() throws Exception {
        seedValid();
        PendingToolCall pending = putPending("inst-a");
        this.fake.strings.put(CancellationRegistry.cancelKey(RUN_ID), "inst-x");

        RunStore.ClaimResult cancelled = this.store.tryClaimExportExecution(RUN_ID, TOOL, "inst-a",
                this.confirmedKey, this.latestKey);
        assertThat(cancelled.outcome()).isEqualTo(RunStore.ClaimOutcome.CANCELLED);
        assertThat(this.fake.table(this.store.claimKey(RUN_ID))).doesNotContainKey(TOOL);
        assertThat(this.store.pendingRaw(RUN_ID, TOOL).isExecuted()).isFalse();
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.APPROVED);

        this.fake.strings.remove(CancellationRegistry.cancelKey(RUN_ID));
        LeaseService leases = new LeaseService(this.fake.redis, this.properties, new FakeRenewScheduler(),
                "inst-a");
        RunStore leased = new RunStore(this.fake.redis, this.properties, leases);
        LeaseService.Lease lease = leased.tryAcquireRunLease(RUN_ID).orElseThrow();
        this.fake.strings.put(leased.fenceKey(RUN_ID), String.valueOf(lease.epoch() + 1L));

        RunStore.ClaimResult staleFence = leased.tryClaimExportExecution(RUN_ID, TOOL, "inst-a",
                this.confirmedKey, this.latestKey);
        assertThat(staleFence.outcome()).isEqualTo(RunStore.ClaimOutcome.STALE_FENCE);
        assertThat(this.fake.table(leased.claimKey(RUN_ID))).doesNotContainKey(TOOL);
        assertThat(leased.pendingRaw(RUN_ID, TOOL).isExecuted()).isFalse();
    }

    @Test
    void infrastructureFailureFailsUnavailableWithoutClaimOrExecution() throws Exception {
        seedValid();
        PendingToolCall pending = putPending("inst-a");
        this.fake.goDown();

        assertThatThrownBy(() -> this.store.tryClaimExportExecution(RUN_ID, TOOL, "inst-a",
                this.confirmedKey, this.latestKey))
                .isInstanceOf(AiStateUnavailableException.class);

        this.fake.heal();
        assertThat(this.fake.table(this.store.claimKey(RUN_ID))).doesNotContainKey(TOOL);
        PendingToolCall raw = this.store.pendingRaw(RUN_ID, TOOL);
        assertThat(raw.isExecuted()).isFalse();
        assertThat(raw.getStatus()).isEqualTo(PendingToolCall.APPROVED);
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.APPROVED);
    }

    @Test
    void ordinaryToolClaimDoesNotRequireConfirmedOrLatest() {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId("call-ordinary");
        pending.setName("check_job_status");
        pending.setKind(PendingToolCall.KIND_CONFIRM);
        pending.setStatus(PendingToolCall.APPROVED);
        pending.setArguments("{}");
        this.store.putPending(RUN_ID, pending);

        RunStore.ClaimResult claim = this.store.tryClaimExecution(RUN_ID, "call-ordinary", "inst-a");

        assertThat(claim.outcome()).isEqualTo(RunStore.ClaimOutcome.WON);
        assertThat(this.store.pendingRaw(RUN_ID, "call-ordinary").isExecuted()).isTrue();
    }

    @Test
    void jsonContainerTypeAndSchemaMismatchReturnsStaleWithoutClaimOrExecution() throws Exception {
        PendingToolCall pending = putPending("inst-a");
        List<String[]> cases = List.of(
                new String[]{"{\"items\":[],\"revision\":\"1\"}",
                        "{\"items\":{},\"revision\":\"1\",\"sequence\":1,\"ownerRunId\":\"run-export-claim\","
                                + "\"ownerToolCallId\":\"call-export-claim\"}"},
                new String[]{"{\"items\":[{\"defCode\":\"MERP_HTAX_SS_030\",\"conditions\":{}}],\"revision\":\"1\"}",
                        "{\"items\":[{\"defCode\":\"MERP_HTAX_SS_030\",\"conditions\":[]}],\"revision\":\"1\","
                                + "\"sequence\":1,\"ownerRunId\":\"run-export-claim\","
                                + "\"ownerToolCallId\":\"call-export-claim\"}"},
                new String[]{"{\"items\":{},\"revision\":\"1\"}",
                        "{\"items\":{},\"revision\":\"1\",\"sequence\":1,\"ownerRunId\":\"run-export-claim\","
                                + "\"ownerToolCallId\":\"call-export-claim\"}"},
                new String[]{"{\"items\":[],\"revision\":\"0\"}",
                        "{\"items\":[],\"revision\":\"0\",\"sequence\":1,\"ownerRunId\":\"run-export-claim\","
                                + "\"ownerToolCallId\":\"call-export-claim\"}"});
        for (String[] pair : cases) {
            this.fake.seedString(this.confirmedKey, pair[0], Duration.ofMinutes(10));
            this.fake.seedString(this.latestKey, pair[1], Duration.ofMinutes(10));
            assertStaleWithoutWrite(this.store.tryClaimExportExecution(RUN_ID, TOOL, "inst-a",
                    this.confirmedKey, this.latestKey), pending);
        }
    }

    @Test
    void writeFailureOutcomesAreInfrastructureErrorsWithoutClaimOrExecution() throws Exception {
        seedValid();
        PendingToolCall pending = putPending("inst-a");
        for (String outcome : List.of("WRITE_FAILED", "ROLLBACK_FAILED")) {
            this.fake.failExportClaimWith(outcome);
            assertThatThrownBy(() -> this.store.tryClaimExportExecution(RUN_ID, TOOL, "inst-a",
                    this.confirmedKey, this.latestKey))
                    .as("claim failure outcome must be infrastructure error: " + outcome)
                    .isInstanceOf(AiStateUnavailableException.class);
            assertThat(this.fake.table(this.store.claimKey(RUN_ID))).doesNotContainKey(TOOL);
            PendingToolCall raw = this.store.pendingRaw(RUN_ID, TOOL);
            assertThat(raw.isExecuted()).isFalse();
            assertThat(raw.getExecutedBy()).isNull();
            assertThat(pending.getStatus()).isEqualTo(PendingToolCall.APPROVED);
        }
    }

    @Test
    void duplicateServerOwnedLatestFieldsReturnStaleWithoutClaimOrExecution() throws Exception {
        PendingToolCall pending = putPending("inst-a");
        this.fake.seedString(this.confirmedKey, "{\"items\":[],\"revision\":\"1\"}", Duration.ofMinutes(10));
        String duplicateLatest = "{\"items\":[],\"revision\":\"1\",\"sequence\":0,\"ownerRunId\":\"old\","
                + "\"ownerToolCallId\":\"old\",\"sequence\":1,\"ownerRunId\":\"run-export-claim\","
                + "\"ownerToolCallId\":\"call-export-claim\"}";
        this.fake.seedString(this.latestKey, duplicateLatest, Duration.ofMinutes(10));

        assertStaleWithoutWrite(this.store.tryClaimExportExecution(RUN_ID, TOOL, "inst-a",
                this.confirmedKey, this.latestKey), pending);
        assertThat(this.fake.string(this.latestKey)).isEqualTo(duplicateLatest);
    }

    private void assertStaleWithoutWrite(RunStore.ClaimResult result, PendingToolCall pending) {
        assertThat(result.outcome()).isEqualTo(RunStore.ClaimOutcome.STALE);
        assertThat(result.isWon()).isFalse();
        assertThat(this.fake.table(this.store.claimKey(RUN_ID))).doesNotContainKey(TOOL);
        PendingToolCall raw = this.store.pendingRaw(RUN_ID, TOOL);
        assertThat(raw.isExecuted()).isFalse();
        assertThat(raw.getExecutedBy()).isNull();
        assertThat(raw.getStatus()).isEqualTo(PendingToolCall.APPROVED);
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.APPROVED);
    }

    private void seedValid() throws Exception {
        seedConfirmed();
        this.fake.seedString(this.latestKey, latestJson(RUN_ID, TOOL, 1L), Duration.ofMinutes(10));
    }

    private void seedConfirmed() throws Exception {
        this.fake.seedString(this.confirmedKey, draftJson(2L), Duration.ofMinutes(10));
    }

    private PendingToolCall putPending(String instance) {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(TOOL);
        pending.setName(AiToolNames.START_EXPORT);
        pending.setKind(PendingToolCall.KIND_CONFIRM);
        pending.setStatus(PendingToolCall.APPROVED);
        pending.setArguments("{\"taskId\":\"" + TASK_ID + "\"}");
        this.store.putPending(RUN_ID, pending);
        return pending;
    }

    private String draftJson(long revision) throws Exception {
        return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(new ExportFilterDraftStore.Draft(this.items, revision));
    }

    private String latestJson(String ownerRunId, String ownerToolCallId, long sequence) throws Exception {
        return latestJson(ownerRunId, ownerToolCallId, sequence, this.items, 2L);
    }

    private String latestJson(String ownerRunId, String ownerToolCallId, long sequence,
                              List<ExportJobInput.Item> latestItems, long revision) throws Exception {
        ObjectNode latest = (ObjectNode) AiJsonUtils.OBJECT_MAPPER.readTree(
                AiJsonUtils.OBJECT_MAPPER.writeValueAsString(
                        new ExportFilterDraftStore.Draft(latestItems, revision)));
        latest.put("ownerRunId", ownerRunId);
        latest.put("ownerToolCallId", ownerToolCallId);
        latest.put("sequence", sequence);
        return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(latest);
    }
}
