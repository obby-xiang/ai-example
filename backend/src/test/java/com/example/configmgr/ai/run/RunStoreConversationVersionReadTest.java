package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunKeyScope;
import com.example.configmgr.common.CodedIllegalArgumentException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RunStoreConversationVersionReadTest {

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
    }

    private static final long TENANT = 1L;

    private static final long USER = 101L;

    private static final String SESSION = "1001";

    private static final String RUN_ID = "run-version";

    private static final String OLD_ANCHOR = "{\"sessionId\":\"1001\",\"conversationVersion\":0}";

    private static final String INVALID_ANCHOR = "{\"sessionId\":\"1001\"}";

    private static final String CURRENT_ANCHOR = "{\"sessionId\":\"1001\",\"conversationVersion\":1}";

    private final AiProperties properties = new AiProperties();

    private final FakeLeaseRedis fake = new FakeLeaseRedis();

    private final RunStore store = new RunStore(this.fake.redis, this.properties);

    private void seedAnchor(String raw) {
        this.fake.strings.put(AiSessionService.keyFor(SESSION, TENANT, USER), raw);
    }

    private void seedSnapshot(String runId, String status) {
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(runId);
        snapshot.setSessionId(SESSION);
        snapshot.setStatus(status);
        snapshot.setTenantId(TENANT);
        snapshot.setUserId(USER);
        snapshot.setLanguage("ZH");
        snapshot.setModelId("test-model");
        this.store.save(snapshot);
    }

    private String snapshotKey(String runId) {
        return RunStore.runScopedKey(RunStore.RUN_PREFIX, TENANT, USER, runId);
    }

    private String runListKey() {
        return RunStore.RUN_LIST_INDEX_PREFIX + TENANT + ":" + USER;
    }

    private String identityDueKey() {
        return RunStore.RECOVERY_DUE_IDENTITY_PREFIX + TENANT + ":" + USER;
    }

    private String member(String runId) {
        return RunKeyScope.indexMember(TENANT, USER, runId);
    }

    private void seedDue(String runId, long score) {
        this.fake.zsetsByKey.computeIfAbsent(RunStore.RECOVERY_DUE_INDEX,
                ignored -> new ConcurrentHashMap<>()).put(member(runId), (double) score);
        this.fake.zsetsByKey.computeIfAbsent(identityDueKey(),
                ignored -> new ConcurrentHashMap<>()).put(runId, (double) score);
    }

    private void assertNoExpiryChanged() {
        assertThat(this.fake.expiries.values())
                .as("旧版/不可知读取不得续期任何 TTL")
                .allMatch(Duration.ofSeconds(1)::equals);
    }

    @Test
    void oldVersionTouchIsSkippedWithZeroWrites() throws Exception {
        seedSnapshot(RUN_ID, RunSnapshot.RUNNING);
        seedAnchor(OLD_ANCHOR);
        this.fake.expiries.replaceAll((key, value) -> Duration.ofSeconds(1));

        assertThat(this.store.isActiveRunTouched(RUN_ID)).isFalse();

        assertNoExpiryChanged();
        assertThat(this.fake.expiry(snapshotKey(RUN_ID))).isEqualTo(Duration.ofSeconds(1));
    }

    @Test
    void invalidVersionTouchIsSkippedWithZeroWrites() throws Exception {
        seedSnapshot(RUN_ID, RunSnapshot.RUNNING);
        seedAnchor(INVALID_ANCHOR);
        this.fake.expiries.replaceAll((key, value) -> Duration.ofSeconds(1));

        assertThat(this.store.isActiveRunTouched(RUN_ID)).isFalse();

        assertNoExpiryChanged();
    }

    @Test
    void unavailableVersionTouchIsSkippedWithZeroWrites() throws Exception {
        seedSnapshot(RUN_ID, RunSnapshot.RUNNING);
        RunSnapshot snapshot = this.store.get(RUN_ID);
        this.fake.goDown();

        assertThat(this.store.isActiveRunTouched(snapshot)).isFalse();
    }

    @Test
    void notFoundVersionTouchIsSkippedWithZeroWrites() throws Exception {
        seedSnapshot(RUN_ID, RunSnapshot.RUNNING);
        this.fake.expiries.replaceAll((key, value) -> Duration.ofSeconds(1));

        assertThat(this.store.isActiveRunTouched(RUN_ID)).isFalse();

        assertNoExpiryChanged();
        assertThat(this.fake.expiry(snapshotKey(RUN_ID))).isEqualTo(Duration.ofSeconds(1));
    }

    @Test
    void invalidSessionIdTouchFailsUnifiedValidation() {
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(RUN_ID);
        snapshot.setSessionId("not-a-number");
        snapshot.setStatus(RunSnapshot.RUNNING);
        snapshot.setTenantId(TENANT);
        snapshot.setUserId(USER);
        snapshot.setLanguage("ZH");

        assertThatThrownBy(() -> this.store.isActiveRunTouched(snapshot))
                .isInstanceOf(CodedIllegalArgumentException.class);
    }

    @Test
    void currentVersionTouchIsKept() throws Exception {
        seedSnapshot(RUN_ID, RunSnapshot.RUNNING);
        seedAnchor(CURRENT_ANCHOR);
        this.fake.expiries.replaceAll((key, value) -> Duration.ofSeconds(1));

        assertThat(this.store.isActiveRunTouched(RUN_ID)).isTrue();

        assertThat(this.fake.expiry(snapshotKey(RUN_ID))).isGreaterThan(Duration.ofSeconds(1));
    }

    @Test
    void runListDeadMemberIsNotZremAndCleanupIsNotReported() throws Exception {
        this.fake.zsetsByKey.computeIfAbsent(runListKey(), ignored -> new ConcurrentHashMap<>())
                .put("run-dead", 0.0);

        RunStore.RunListPage page = this.store.runListPage(TENANT, USER, 0L, 64);

        assertThat(page.entries()).isEmpty();
        assertThat(page.nextOffset()).as("未实际摘除不得扣减推进量").isEqualTo(1L);
        assertThat(this.fake.zsetsByKey.get(runListKey())).containsKey("run-dead");
    }

    @Test
    void runListKeepsOldVersionMemberInReadProjection() throws Exception {
        seedSnapshot(RUN_ID, RunSnapshot.RUNNING);
        seedAnchor(OLD_ANCHOR);
        this.fake.zsetsByKey.computeIfAbsent(runListKey(), ignored -> new ConcurrentHashMap<>())
                .put(RUN_ID, 0.0);

        RunStore.RunListPage page = this.store.runListPage(TENANT, USER, 0L, 64);

        assertThat(page.runIds()).containsExactly(RUN_ID);
        assertThat(this.fake.zsetsByKey.get(runListKey())).containsKey(RUN_ID);
    }

    @Test
    void pruneSkipsMissingSnapshotAndIllegalMember() {
        this.fake.zsetsByKey.computeIfAbsent(RunStore.RECOVERY_DUE_INDEX, ignored -> new ConcurrentHashMap<>())
                .put(member("run-dead"), 500.0);
        this.fake.zsetsByKey.get(RunStore.RECOVERY_DUE_INDEX).put("run-legacy", 500.0);
        this.fake.zsetsByKey.computeIfAbsent(runListKey(), ignored -> new ConcurrentHashMap<>())
                .put("run-dead", 0.0);

        assertThat(this.store.pruneRunIndex()).isZero();

        assertThat(this.fake.zsetsByKey.get(RunStore.RECOVERY_DUE_INDEX))
                .containsKeys(member("run-dead"), "run-legacy");
        assertThat(this.fake.zsetsByKey.get(runListKey())).containsKey("run-dead");
    }

    @Test
    void isRecoveryCandidateRemovedSkipsMissingSnapshotAndOldVersion() throws Exception {
        seedSnapshot(RUN_ID, RunSnapshot.RUNNING);
        seedAnchor(OLD_ANCHOR);
        seedDue(RUN_ID, 500L);

        assertThat(this.store.isRecoveryCandidateRemoved(RUN_ID, TENANT, USER, 500L)).isFalse();

        assertThat(this.fake.zsetsByKey.get(RunStore.RECOVERY_DUE_INDEX)).containsKey(member(RUN_ID));
        assertThat(this.fake.zsetsByKey.get(identityDueKey())).containsKey(RUN_ID);

        assertThat(this.store.isRecoveryCandidateRemoved("run-missing", TENANT, USER, 500L)).isFalse();
    }

    @Test
    void isRecoveryCandidateRemovedCurrentVersionStillRemoves() throws Exception {
        seedSnapshot(RUN_ID, RunSnapshot.RUNNING);
        seedAnchor(CURRENT_ANCHOR);
        seedDue(RUN_ID, 500L);

        assertThat(this.store.isRecoveryCandidateRemoved(RUN_ID, TENANT, USER, 500L)).isTrue();

        assertThat(this.fake.zsetsByKey.getOrDefault(RunStore.RECOVERY_DUE_INDEX, Map.of()))
                .doesNotContainKey(member(RUN_ID));
        assertThat(this.fake.zsetsByKey.getOrDefault(identityDueKey(), Map.of())).doesNotContainKey(RUN_ID);
    }

    @Test
    void isRecoveryCandidateDeferredSkipsOldVersionAndMissingSnapshot() throws Exception {
        seedSnapshot(RUN_ID, RunSnapshot.RUNNING);
        seedAnchor(OLD_ANCHOR);
        seedDue(RUN_ID, 500L);

        assertThat(this.store.isRecoveryCandidateDeferred(RUN_ID, TENANT, USER, 500L, 9_000L)).isFalse();
        assertThat(this.fake.zsetsByKey.get(RunStore.RECOVERY_DUE_INDEX).get(member(RUN_ID))).isEqualTo(500.0);
        assertThat(this.fake.zsetsByKey.get(identityDueKey()).get(RUN_ID)).isEqualTo(500.0);

        assertThat(this.store.isRecoveryCandidateDeferred("run-missing", TENANT, USER, 500L, 9_000L)).isFalse();
    }

    @Test
    void isRecoveryCandidateDeferredCurrentVersionStillDefers() throws Exception {
        seedSnapshot(RUN_ID, RunSnapshot.RUNNING);
        seedAnchor(CURRENT_ANCHOR);
        seedDue(RUN_ID, 500L);

        assertThat(this.store.isRecoveryCandidateDeferred(RUN_ID, TENANT, USER, 500L, 9_000L)).isTrue();
        assertThat(this.fake.zsetsByKey.get(RunStore.RECOVERY_DUE_INDEX).get(member(RUN_ID))).isEqualTo(9_000.0);
        assertThat(this.fake.zsetsByKey.get(identityDueKey()).get(RUN_ID)).isEqualTo(9_000.0);
    }

    @Test
    void advanceSkipsOldVersionAndCurrentVersionAdvances() throws Exception {
        seedSnapshot(RUN_ID, RunSnapshot.SUSPENDED);
        seedAnchor(OLD_ANCHOR);
        seedDue(RUN_ID, 5_000_000_000_000L);

        this.store.advanceSuspendedRecoveryDueBestEffort(RUN_ID, TENANT, USER);

        assertThat(this.fake.zsetsByKey.get(RunStore.RECOVERY_DUE_INDEX).get(member(RUN_ID)))
                .isEqualTo(5_000_000_000_000.0);
        assertThat(this.fake.zsetsByKey.get(identityDueKey()).get(RUN_ID)).isEqualTo(5_000_000_000_000.0);

        seedAnchor(CURRENT_ANCHOR);
        this.store.advanceSuspendedRecoveryDueBestEffort(RUN_ID, TENANT, USER);

        assertThat(this.fake.zsetsByKey.get(RunStore.RECOVERY_DUE_INDEX).get(member(RUN_ID)))
                .isLessThan(5_000_000_000_000.0);
        assertThat(this.fake.zsetsByKey.get(identityDueKey()).get(RUN_ID)).isLessThan(5_000_000_000_000.0);
    }

    @Test
    void ensureSkipsOldVersionAndCreatesForCurrentVersion() throws Exception {
        seedSnapshot(RUN_ID, RunSnapshot.RUNNING);
        seedAnchor(OLD_ANCHOR);
        this.fake.zsetsByKey.remove(identityDueKey());

        this.store.ensureIdentityRecoveryDueBestEffort(RUN_ID, TENANT, USER, 700L);
        assertThat(this.fake.zsetsByKey.get(identityDueKey())).isNull();

        seedAnchor(CURRENT_ANCHOR);
        this.store.ensureIdentityRecoveryDueBestEffort(RUN_ID, TENANT, USER, 700L);
        assertThat(this.fake.zsetsByKey.get(identityDueKey())).containsEntry(RUN_ID, 700.0);
    }

    @Test
    void terminalCandidateRemovalSkipsOldVersionAndMissingSnapshot() throws Exception {
        seedSnapshot(RUN_ID, RunSnapshot.DONE);
        seedAnchor(OLD_ANCHOR);
        seedDue(RUN_ID, 500L);

        this.store.removeTerminalRecoveryCandidateBestEffort(RUN_ID, TENANT, USER);
        assertThat(this.fake.zsetsByKey.get(RunStore.RECOVERY_DUE_INDEX)).containsKey(member(RUN_ID));
        assertThat(this.fake.zsetsByKey.get(identityDueKey())).containsKey(RUN_ID);

        seedDue("run-missing", 500L);
        this.store.removeTerminalRecoveryCandidateBestEffort("run-missing", TENANT, USER);
        assertThat(this.fake.zsetsByKey.get(RunStore.RECOVERY_DUE_INDEX)).containsKey(member("run-missing"));
    }

}
