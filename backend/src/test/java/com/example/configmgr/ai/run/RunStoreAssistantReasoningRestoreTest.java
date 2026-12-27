package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.ProtocolJson;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 挂起收尾的 reasoning 回填：按原 park toolCallId、取消状态与原文 CAS 写入，只改
 * {@code assistantMetadata.reasoningContent} 与 {@code assistantMetadataPresent}，不经过整快照 save。
 */
class RunStoreAssistantReasoningRestoreTest {

    private static final String RUN_ID = "run-reasoning-restore";

    private static final String TOOL_CALL_ID = "call-original";

    private final FakeLeaseRedis fake = new FakeLeaseRedis();

    private final AiProperties properties = new AiProperties();

    private final RunStore storeA = new RunStore(this.fake.redis, this.properties);

    private final RunStore storeB = new RunStore(this.fake.redis, this.properties);

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void openIdentity() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
    }

    @AfterEach
    void closeIdentity() {
        if (this.identity != null) {
            this.identity.close();
        }
        this.fake.afterValueGet = null;
    }

    @Test
    void restoresReasoningOnOriginalParkToolCallAndPreservesProtocolFieldsAndPttl() throws Exception {
        String raw = richSuspendedRaw(RUN_ID, TOOL_CALL_ID,
                "{\"encryptedContent\":\"opaque==\",\"thinking\":{\"budget\":1024,\"ratio\":0.2500,"
                        + "\"flag\":true,\"none\":null,\"emptyObj\":{},\"emptyArr\":[]},"
                        + "\"reasoningContent\":null,\"unknownBig\":123456789012345678901234567890}");
        seedSnapshot(RUN_ID, raw, Duration.ofHours(26));
        seedAuxKeys(RUN_ID);
        this.fake.advanceTime(Duration.ofMinutes(5));
        String snapshotKey = this.storeA.runKey(RUN_ID);
        String stateKey = this.storeA.runStateKey(RUN_ID);
        String fenceKey = this.storeA.fenceKey(RUN_ID);
        String leaseKey = this.storeA.runLeaseKey(RUN_ID);
        long pttlBefore = this.fake.pttlMs(snapshotKey);
        Duration stateExpiryBefore = this.fake.expiry(stateKey);
        Duration fenceExpiryBefore = this.fake.expiry(fenceKey);
        Duration leaseExpiryBefore = this.fake.expiry(leaseKey);
        this.fake.scriptBodies.clear();
        this.fake.getCounts.clear();

        boolean restored = this.storeA.isAssistantReasoningRestoredIfSuspended(RUN_ID, TOOL_CALL_ID, "完整思考");

        assertThat(restored).isTrue();
        String after = this.fake.string(snapshotKey);
        assertThat(after).as("大整数、decimal scale、null、空容器与未知嵌套原样保留")
                .contains("\"bigInt\":123456789012345678901234567890")
                .contains("\"decimalScale\":1.2300")
                .contains("\"ratio\":0.2500")
                .contains("\"decimal\":0.1000")
                .contains("\"big\":9007199254740993")
                .contains("\"nullField\":null")
                .contains("\"none\":null")
                .contains("\"emptyObj\":{}")
                .contains("\"emptyArr\":[]")
                .contains("\"encryptedContent\":\"opaque==\"")
                .contains("\"reasoningContent\":\"完整思考\"");
        JsonNode tree = ProtocolJson.EXTRA_BODY_READER.with(JsonNodeFactory.withExactBigDecimals(true))
                .readTree(after);
        assertThat(tree.path("decimalScale").decimalValue().toPlainString()).isEqualTo("1.2300");
        assertThat(tree.path("assistantMetadata").path("thinking").path("ratio").decimalValue().toPlainString())
                .isEqualTo("0.2500");
        assertThat(tree.path("assistantMetadata").path("reasoningContent").asText()).isEqualTo("完整思考");
        assertThat(tree.path("assistantMetadataPresent").asBoolean()).isTrue();
        assertThat(tree.path("status").asText()).isEqualTo(RunSnapshot.SUSPENDED);
        assertThat(tree.path("runEpoch").asText()).isEqualTo("2");
        assertThat(tree.path("updatedAtMs").asLong()).isEqualTo(1000L);
        assertThat(this.fake.pttlMs(snapshotKey)).as("有效 PTTL 保持").isEqualTo(pttlBefore);
        assertThat(this.fake.string(stateKey)).as("runstate 不推进").isEqualTo(RunSnapshot.SUSPENDED);
        assertThat(this.fake.expiry(stateKey)).as("runstate TTL 不动").isEqualTo(stateExpiryBefore);
        assertThat(this.fake.string(fenceKey)).as("fence 不推进").isEqualTo("7");
        assertThat(this.fake.expiry(fenceKey)).isEqualTo(fenceExpiryBefore);
        assertThat(this.fake.string(leaseKey)).as("lease 不动").isEqualTo("3|inst-a");
        assertThat(this.fake.expiry(leaseKey)).isEqualTo(leaseExpiryBefore);
        assertThat(this.fake.getCounts.get(snapshotKey)).as("原始 JSON 只读一次").isEqualTo(1);
        assertThat(this.fake.getCounts.get(stateKey)).isEqualTo(1);
        assertThat(this.fake.scriptBodies).as("只走单条 reasoning 回填脚本，不调用 afterSnapshotWrite")
                .hasSize(1)
                .allSatisfy(body -> assertThat(body).contains("RUN_REASONING_RESTORE_IF_SUSPENDED"));
    }

    @Test
    void createsAssistantMetadataWhenMissingAndSyncsPresence() throws Exception {
        String raw = minimalRaw(RUN_ID, RunSnapshot.SUSPENDED, false, TOOL_CALL_ID, null, false);
        seedSnapshot(RUN_ID, raw, Duration.ofHours(26));
        seedRunState(RUN_ID, RunSnapshot.SUSPENDED);

        boolean restored = this.storeA.isAssistantReasoningRestoredIfSuspended(RUN_ID, TOOL_CALL_ID, "只有这一段");

        assertThat(restored).isTrue();
        JsonNode tree = ProtocolJson.EXTRA_BODY_READER.readTree(this.fake.string(this.storeA.runKey(RUN_ID)));
        assertThat(tree.path("assistantMetadata").path("reasoningContent").asText()).isEqualTo("只有这一段");
        assertThat(tree.path("assistantMetadataPresent").asBoolean()).isTrue();
        assertThat(this.storeA.get(RUN_ID).getAssistantMetadata()).containsEntry("reasoningContent", "只有这一段");
        assertThat(this.storeA.get(RUN_ID).isAssistantMetadataPresent()).isTrue();
    }

    @Test
    void replacesEmptyStringOrNonStringExistingReasoning() throws Exception {
        String raw = minimalRaw(RUN_ID, RunSnapshot.SUSPENDED, false, TOOL_CALL_ID,
                "{\"reasoningContent\":\"\",\"other\":\"keep\"}", true);
        seedSnapshot(RUN_ID, raw, Duration.ofHours(26));
        seedRunState(RUN_ID, RunSnapshot.SUSPENDED);

        boolean restored = this.storeA.isAssistantReasoningRestoredIfSuspended(RUN_ID, TOOL_CALL_ID, "补上");

        assertThat(restored).isTrue();
        JsonNode tree = ProtocolJson.EXTRA_BODY_READER.readTree(this.fake.string(this.storeA.runKey(RUN_ID)));
        assertThat(tree.path("assistantMetadata").path("reasoningContent").asText()).isEqualTo("补上");
        assertThat(tree.path("assistantMetadata").path("other").asText()).isEqualTo("keep");

        String numeric = minimalRaw(RUN_ID, RunSnapshot.SUSPENDED, false, TOOL_CALL_ID,
                "{\"reasoningContent\":42}", true);
        seedSnapshot(RUN_ID, numeric, Duration.ofHours(26));
        boolean replaced = this.storeA.isAssistantReasoningRestoredIfSuspended(RUN_ID, TOOL_CALL_ID, "补上");
        assertThat(replaced).isTrue();
        JsonNode numericTree = ProtocolJson.EXTRA_BODY_READER.readTree(this.fake.string(this.storeA.runKey(RUN_ID)));
        assertThat(numericTree.path("assistantMetadata").path("reasoningContent").asText()).isEqualTo("补上");
    }

    @Test
    void extendsReasoningOnlyWhenIncomingIsStrictPrefixAndPreservesRunFieldsAndPttl() throws Exception {
        String raw = minimalRaw(RUN_ID, RunSnapshot.SUSPENDED, false, TOOL_CALL_ID,
                "{\"reasoningContent\":\"R-head\",\"other\":\"keep\"}", true);
        seedSnapshot(RUN_ID, raw, Duration.ofHours(26));
        seedAuxKeys(RUN_ID);
        this.fake.advanceTime(Duration.ofMinutes(5));
        String snapshotKey = this.storeA.runKey(RUN_ID);
        String stateKey = this.storeA.runStateKey(RUN_ID);
        String fenceKey = this.storeA.fenceKey(RUN_ID);
        String leaseKey = this.storeA.runLeaseKey(RUN_ID);
        long pttlBefore = this.fake.pttlMs(snapshotKey);
        Duration stateExpiryBefore = this.fake.expiry(stateKey);
        Duration fenceExpiryBefore = this.fake.expiry(fenceKey);
        Duration leaseExpiryBefore = this.fake.expiry(leaseKey);
        this.fake.scriptBodies.clear();

        boolean restored = this.storeA.isAssistantReasoningRestoredIfSuspended(RUN_ID, TOOL_CALL_ID, "R-head-tail");

        assertThat(restored).isTrue();
        JsonNode tree = ProtocolJson.EXTRA_BODY_READER.readTree(this.fake.string(snapshotKey));
        assertThat(tree.path("assistantMetadata").path("reasoningContent").asText()).isEqualTo("R-head-tail");
        assertThat(tree.path("assistantMetadata").path("other").asText()).isEqualTo("keep");
        assertThat(tree.path("runEpoch").asText()).isEqualTo("2");
        assertThat(tree.path("updatedAtMs").asLong()).isEqualTo(1000L);
        assertThat(this.fake.pttlMs(snapshotKey)).as("有效 PTTL 保持").isEqualTo(pttlBefore);
        assertThat(this.fake.string(stateKey)).as("runstate 不推进").isEqualTo(RunSnapshot.SUSPENDED);
        assertThat(this.fake.expiry(stateKey)).isEqualTo(stateExpiryBefore);
        assertThat(this.fake.string(fenceKey)).as("fence 不推进").isEqualTo("7");
        assertThat(this.fake.expiry(fenceKey)).isEqualTo(fenceExpiryBefore);
        assertThat(this.fake.string(leaseKey)).as("lease 不动").isEqualTo("3|inst-a");
        assertThat(this.fake.expiry(leaseKey)).isEqualTo(leaseExpiryBefore);
        assertThat(this.fake.scriptBodies).hasSize(1);
    }

    @Test
    void rejectsEqualDifferentShorterAndBlankExistingReasoning() {
        assertRestoreRejected("同一思考", "同一思考");
        assertRestoreRejected("R-head", "R-heaX");
        assertRestoreRejected("已有思考", "新思考");
        assertRestoreRejected("R-head-tail", "R-head");
        assertRestoreRejected("   ", "   后续");
    }

    private void assertRestoreRejected(String existingReasoning, String incomingReasoning) {
        String raw = minimalRaw(RUN_ID, RunSnapshot.SUSPENDED, false, TOOL_CALL_ID,
                "{\"reasoningContent\":\"" + existingReasoning + "\",\"other\":\"keep\"}", true);
        seedSnapshot(RUN_ID, raw, Duration.ofHours(26));
        seedRunState(RUN_ID, RunSnapshot.SUSPENDED);

        boolean restored = this.storeA.isAssistantReasoningRestoredIfSuspended(RUN_ID, TOOL_CALL_ID,
                incomingReasoning);

        assertThat(restored).as("existing=%s incoming=%s", existingReasoning, incomingReasoning).isFalse();
        assertThat(this.fake.string(this.storeA.runKey(RUN_ID))).isEqualTo(raw);
    }

    @Test
    void rejectsNewerParkWithDifferentToolCallId() {
        String raw = minimalRaw(RUN_ID, RunSnapshot.SUSPENDED, false, "call-newer", null, false);
        seedSnapshot(RUN_ID, raw, Duration.ofHours(26));
        seedRunState(RUN_ID, RunSnapshot.SUSPENDED);

        boolean restored = this.storeA.isAssistantReasoningRestoredIfSuspended(RUN_ID, "call-older", "旧思考");

        assertThat(restored).isFalse();
        assertThat(this.fake.string(this.storeA.runKey(RUN_ID))).isEqualTo(raw);
    }

    @Test
    void rejectsWhenInFlightToolCallsDoNotContainToolCallId() {
        String raw = minimalRaw(RUN_ID, RunSnapshot.SUSPENDED, false, TOOL_CALL_ID, null, false)
                .replace("\"inFlightToolCalls\":[{\"toolCallId\":\"" + TOOL_CALL_ID
                        + "\",\"name\":\"create_task\",\"kind\":\"CONFIRM\",\"status\":\"PENDING\"}]",
                        "\"inFlightToolCalls\":[]");
        seedSnapshot(RUN_ID, raw, Duration.ofHours(26));
        seedRunState(RUN_ID, RunSnapshot.SUSPENDED);

        assertThat(this.storeA.isAssistantReasoningRestoredIfSuspended(RUN_ID, TOOL_CALL_ID, "思考")).isFalse();
        assertThat(this.fake.string(this.storeA.runKey(RUN_ID))).isEqualTo(raw);
    }

    @Test
    void rejectsAllNonSuspendedStatuses() {
        for (String status : List.of(RunSnapshot.RUNNING, RunSnapshot.DONE, RunSnapshot.FAILED,
                RunSnapshot.CANCELLED)) {
            String raw = minimalRaw(RUN_ID, status, false, TOOL_CALL_ID, null, false);
            seedSnapshot(RUN_ID, raw, Duration.ofHours(26));
            seedRunState(RUN_ID, status);
            assertThat(this.storeA.isAssistantReasoningRestoredIfSuspended(RUN_ID, TOOL_CALL_ID, "思考"))
                    .as(status)
                    .isFalse();
            assertThat(this.fake.string(this.storeA.runKey(RUN_ID))).as(status).isEqualTo(raw);
        }
    }

    @Test
    void rejectsWhenRunStateAlreadyCancelledWhileSnapshotStillSuspended() {
        String raw = minimalRaw(RUN_ID, RunSnapshot.SUSPENDED, false, TOOL_CALL_ID, null, false);
        seedSnapshot(RUN_ID, raw, Duration.ofHours(26));
        seedRunState(RUN_ID, RunSnapshot.CANCELLED);

        assertThat(this.storeA.isAssistantReasoningRestoredIfSuspended(RUN_ID, TOOL_CALL_ID, "思考")).isFalse();
        assertThat(this.fake.string(this.storeA.runKey(RUN_ID))).isEqualTo(raw);
    }

    @Test
    void rejectsSnapshotCancelledTrueEvenWhenStatusIsSuspended() {
        String raw = minimalRaw(RUN_ID, RunSnapshot.SUSPENDED, true, TOOL_CALL_ID, null, false);
        seedSnapshot(RUN_ID, raw, Duration.ofHours(26));
        seedRunState(RUN_ID, RunSnapshot.SUSPENDED);

        assertThat(this.storeA.isAssistantReasoningRestoredIfSuspended(RUN_ID, TOOL_CALL_ID, "思考")).isFalse();
        assertThat(this.fake.string(this.storeA.runKey(RUN_ID))).isEqualTo(raw);
    }

    @Test
    void rejectsWhenReasoningAlreadyPresent() {
        String raw = minimalRaw(RUN_ID, RunSnapshot.SUSPENDED, false, TOOL_CALL_ID,
                "{\"reasoningContent\":\"已有思考\"}", true);
        seedSnapshot(RUN_ID, raw, Duration.ofHours(26));
        seedRunState(RUN_ID, RunSnapshot.SUSPENDED);

        assertThat(this.storeA.isAssistantReasoningRestoredIfSuspended(RUN_ID, TOOL_CALL_ID, "新思考")).isFalse();
        assertThat(this.fake.string(this.storeA.runKey(RUN_ID))).isEqualTo(raw);
    }

    @Test
    void rejectsEmptyReasoningAndBlankToolCallId() {
        String raw = minimalRaw(RUN_ID, RunSnapshot.SUSPENDED, false, TOOL_CALL_ID, null, false);
        seedSnapshot(RUN_ID, raw, Duration.ofHours(26));
        seedRunState(RUN_ID, RunSnapshot.SUSPENDED);

        assertThat(this.storeA.isAssistantReasoningRestoredIfSuspended(RUN_ID, TOOL_CALL_ID, "")).isFalse();
        assertThat(this.storeA.isAssistantReasoningRestoredIfSuspended(RUN_ID, "   ", "思考")).isFalse();
        assertThat(this.fake.string(this.storeA.runKey(RUN_ID))).isEqualTo(raw);
    }

    @Test
    void rejectsMissingExpiredOrNoTtlSnapshot() {
        seedRunState(RUN_ID, RunSnapshot.SUSPENDED);
        assertThat(this.storeA.isAssistantReasoningRestoredIfSuspended(RUN_ID, TOOL_CALL_ID, "思考")).isFalse();

        String raw = minimalRaw(RUN_ID, RunSnapshot.SUSPENDED, false, TOOL_CALL_ID, null, false);
        seedSnapshot(RUN_ID, raw, Duration.ofHours(26));
        this.fake.advanceTime(Duration.ofHours(27));
        assertThat(this.storeA.isAssistantReasoningRestoredIfSuspended(RUN_ID, TOOL_CALL_ID, "思考")).isFalse();

        this.fake.seedStringWithoutTtl(this.storeA.runKey(RUN_ID), raw);
        assertThat(this.storeA.isAssistantReasoningRestoredIfSuspended(RUN_ID, TOOL_CALL_ID, "思考")).isFalse();
        assertThat(this.fake.string(this.storeA.runKey(RUN_ID))).isEqualTo(raw);
    }

    @Test
    void rejectsBadJsonAndTrailingTokensThroughExceptionPath() {
        String bad = "{\"runId\":\"" + RUN_ID + "\",";
        seedSnapshot(RUN_ID, bad, Duration.ofHours(26));
        seedRunState(RUN_ID, RunSnapshot.SUSPENDED);
        assertThatThrownBy(() -> this.storeA.isAssistantReasoningRestoredIfSuspended(RUN_ID, TOOL_CALL_ID, "思考"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(RUN_ID);
        assertThat(this.fake.string(this.storeA.runKey(RUN_ID))).isEqualTo(bad);

        String raw = minimalRaw(RUN_ID, RunSnapshot.SUSPENDED, false, TOOL_CALL_ID, null, false);
        String trailing = raw + " {\"trailing\":true}";
        seedSnapshot(RUN_ID, trailing, Duration.ofHours(26));
        assertThatThrownBy(() -> this.storeA.isAssistantReasoningRestoredIfSuspended(RUN_ID, TOOL_CALL_ID, "思考"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(RUN_ID);
        assertThat(this.fake.string(this.storeA.runKey(RUN_ID))).isEqualTo(trailing);
    }

    @Test
    void rejectsInvalidLanguageAndRecordIdentityMismatchThroughExceptionPath() {
        String invalidLanguage = minimalRaw(RUN_ID, RunSnapshot.SUSPENDED, false, TOOL_CALL_ID, null, false)
                .replace("\"language\":\"ZH\"", "\"language\":\"FR\"");
        seedSnapshot(RUN_ID, invalidLanguage, Duration.ofHours(26));
        seedRunState(RUN_ID, RunSnapshot.SUSPENDED);
        assertThatThrownBy(() -> this.storeA.isAssistantReasoningRestoredIfSuspended(RUN_ID, TOOL_CALL_ID, "思考"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(RUN_ID);
        assertThat(this.fake.string(this.storeA.runKey(RUN_ID))).isEqualTo(invalidLanguage);

        String wrongOwner = minimalRaw(RUN_ID, RunSnapshot.SUSPENDED, false, TOOL_CALL_ID, null, false)
                .replace("\"tenantId\":1,\"userId\":101", "\"tenantId\":2,\"userId\":202");
        seedSnapshot(RUN_ID, wrongOwner, Duration.ofHours(26));
        assertThatThrownBy(() -> this.storeA.isAssistantReasoningRestoredIfSuspended(RUN_ID, TOOL_CALL_ID, "思考"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(RUN_ID);
        assertThat(this.fake.string(this.storeA.runKey(RUN_ID))).isEqualTo(wrongOwner);
    }

    @Test
    void rejectsWhenRawDriftsAfterReadInSameStore() throws Exception {
        String raw = minimalRaw(RUN_ID, RunSnapshot.SUSPENDED, false, TOOL_CALL_ID, null, false);
        seedSnapshot(RUN_ID, raw, Duration.ofHours(26));
        seedRunState(RUN_ID, RunSnapshot.SUSPENDED);
        String snapshotKey = this.storeA.runKey(RUN_ID);
        AtomicBoolean fired = new AtomicBoolean();
        this.fake.afterValueGet = (key, value) -> {
            if (snapshotKey.equals(key) && fired.compareAndSet(false, true)) {
                assertThat(this.storeA.isResumeRunningSavedUnlessCancelled(takeoverSnapshot())).isTrue();
            }
        };

        boolean restored = this.storeA.isAssistantReasoningRestoredIfSuspended(RUN_ID, TOOL_CALL_ID, "旧思考");

        assertThat(fired).isTrue();
        assertThat(restored).as("读取后原文漂移必须由 SHA-1 CAS 拒绝").isFalse();
        String stored = this.fake.string(snapshotKey);
        assertThat(stored).contains("\"status\":\"RUNNING\"").doesNotContain("旧思考");
    }

    @Test
    void rejectsWhenAnotherRunStoreInstanceTakesOverAfterRead() throws Exception {
        String raw = minimalRaw(RUN_ID, RunSnapshot.SUSPENDED, false, TOOL_CALL_ID, null, false);
        seedSnapshot(RUN_ID, raw, Duration.ofHours(26));
        seedRunState(RUN_ID, RunSnapshot.SUSPENDED);
        String snapshotKey = this.storeA.runKey(RUN_ID);
        AtomicBoolean fired = new AtomicBoolean();
        this.fake.afterValueGet = (key, value) -> {
            if (snapshotKey.equals(key) && fired.compareAndSet(false, true)) {
                assertThat(this.storeB.isResumeRunningSavedUnlessCancelled(takeoverSnapshot())).isTrue();
            }
        };

        boolean restored = this.storeA.isAssistantReasoningRestoredIfSuspended(RUN_ID, TOOL_CALL_ID, "旧思考");

        assertThat(fired).isTrue();
        assertThat(restored).as("另一实例接管后旧实例的 reasoning 回填必须被拒").isFalse();
        String stored = this.fake.string(snapshotKey);
        assertThat(stored).contains("\"status\":\"RUNNING\"").doesNotContain("旧思考");
    }

    @Test
    void redisFailureIsThrownAsInfrastructureExceptionInsteadOfFalse() {
        String raw = minimalRaw(RUN_ID, RunSnapshot.SUSPENDED, false, TOOL_CALL_ID, null, false);
        seedSnapshot(RUN_ID, raw, Duration.ofHours(26));
        seedRunState(RUN_ID, RunSnapshot.SUSPENDED);
        this.fake.goDown();

        assertThatThrownBy(() -> this.storeA.isAssistantReasoningRestoredIfSuspended(RUN_ID, TOOL_CALL_ID, "思考"))
                .isInstanceOf(com.example.configmgr.common.AiStateUnavailableException.class);
    }

    // ── 语料与辅助 ────────────────────────────────────────────────────────────

    private RunSnapshot takeoverSnapshot() {
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(RUN_ID);
        snapshot.setSessionId("s-" + RUN_ID);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setLanguage(RequestContextUtils.currentLocale());
        snapshot.setStatus(RunSnapshot.RUNNING);
        snapshot.setAssistantMetadata(null);
        snapshot.setInFlightToolCalls(new ArrayList<>(List.of(pending(TOOL_CALL_ID))));
        snapshot.setFinalText("new-owner-running");
        return snapshot;
    }

    private static PendingToolCall pending(String toolCallId) {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(toolCallId);
        pending.setName("create_task");
        pending.setKind(PendingToolCall.KIND_CONFIRM);
        pending.setStatus(PendingToolCall.PENDING);
        return pending;
    }

    private void seedSnapshot(String runId, String raw, Duration ttl) {
        this.fake.seedString(this.storeA.runKey(runId), raw, ttl);
    }

    private void seedRunState(String runId, String state) {
        this.fake.seedString(this.storeA.runStateKey(runId), state, Duration.ofHours(2));
    }

    private void seedAuxKeys(String runId) {
        this.fake.seedString(this.storeA.fenceKey(runId), "7", Duration.ofHours(2));
        this.fake.seedString(this.storeA.runLeaseKey(runId), "3|inst-a", Duration.ofHours(2));
        seedRunState(runId, RunSnapshot.SUSPENDED);
    }

    private static String minimalRaw(String runId, String status, boolean cancelled, String toolCallId,
                                    String metadataJson, boolean metadataPresent) {
        String metadataField = metadataJson == null ? "" : "\"assistantMetadata\":" + metadataJson + ",";
        return "{\"runId\":\"" + runId + "\",\"sessionId\":\"s-" + runId + "\",\"tenantId\":1,\"userId\":101,"
                + "\"language\":\"ZH\",\"status\":\"" + status + "\",\"cancelled\":" + cancelled + ","
                + "\"runEpoch\":\"2\",\"updatedAtMs\":1000,"
                + "\"inFlightToolCalls\":[{\"toolCallId\":\"" + toolCallId
                + "\",\"name\":\"create_task\",\"kind\":\"CONFIRM\",\"status\":\"PENDING\"}],"
                + "\"inFlightToolCallsPresent\":true," + metadataField
                + "\"assistantMetadataPresent\":" + metadataPresent + ",\"messageJson\":[],\"context\":{}}";
    }

    private static String richSuspendedRaw(String runId, String toolCallId, String metadataJson) {
        return "{\"runId\":\"" + runId + "\",\"sessionId\":\"s-" + runId + "\",\"tenantId\":1,\"userId\":101,"
                + "\"language\":\"ZH\",\"status\":\"SUSPENDED\",\"cancelled\":false,"
                + "\"runEpoch\":\"2\",\"updatedAtMs\":1000,\"round\":4,\"finalText\":\"keep\","
                + "\"messageJson\":[\"m1\"],"
                + "\"inFlightToolCalls\":[{\"toolCallId\":\"" + toolCallId
                + "\",\"name\":\"create_task\",\"kind\":\"CONFIRM\",\"status\":\"PENDING\"}],"
                + "\"inFlightToolCallsPresent\":true,"
                + "\"assistantMetadata\":" + metadataJson + ",\"assistantMetadataPresent\":true,"
                + "\"context\":{},"
                + "\"bigInt\":123456789012345678901234567890,\"decimalScale\":1.2300,\"nullField\":null,"
                + "\"unknownNested\":{\"obj\":{},\"arr\":[],\"decimal\":0.1000,\"nested\":{\"big\":9007199254740993}},"
                + "\"emptyObj\":{},\"emptyArr\":[]}";
    }

}
