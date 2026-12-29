package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunKeyScope;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ResumeRecoveryPolicyTest {

    private static final long TENANT = 1L;
    private static final long USER = 101L;
    private static final String SESSION = "1001";

    private final AiProperties properties = new AiProperties();
    private final FakeLeaseRedis fake = new FakeLeaseRedis();
    private final RunStore store = new RunStore(this.fake.redis, this.properties);
    private final MessageJsonCodec codec = new MessageJsonCodec();

    @org.junit.jupiter.api.BeforeEach
    void seedCurrentAnchor() {
        this.fake.strings.put(AiSessionService.keyFor(SESSION, TENANT, USER),
                "{\"sessionId\":\"" + SESSION + "\",\"conversationVersion\":1}");
    }

    @Test
    void globalDueRegistrationUsesCompleteMemberAndOnlyAdvancesEarlierScore() {
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT, USER)) {
            String runId = "run-global-due";
            createRun(runId);
            String member = RunKeyScope.indexMember(TENANT, USER, runId);
            Map<String, Double> global = this.fake.zsetsByKey.computeIfAbsent(
                    RunStore.RECOVERY_DUE_INDEX, ignoredKey -> new java.util.concurrent.ConcurrentHashMap<>());
            long future = System.currentTimeMillis() + 500_000L;
            global.put(member, (double) future);

            this.store.markDecidedSuspendedRecoveryDue(SESSION, runId);

            assertThat(global).containsKey(member);
            assertThat(global.get(member)).isLessThanOrEqualTo((double) (System.currentTimeMillis() + 2_000L));
            global.put(member, 1.0);
            this.store.markDecidedSuspendedRecoveryDue(SESSION, runId);
            assertThat(global.get(member)).isEqualTo(1.0);
        }
    }

    @Test
    void globalDueRegistrationFailureIsFailClosed() {
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT, USER)) {
            this.fake.goDown();
            assertThatThrownBy(() -> this.store.markDecidedSuspendedRecoveryDue(SESSION, "run-due-fail"))
                    .isInstanceOf(AiStateUnavailableException.class);
        }
    }

    @Test
    void identityDueCompensationWritesOnlyRunIdAndFailureIsWarnOnly() {
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT, USER)) {
            String runId = "run-identity-due";
            createRun(runId);
            this.store.compensateIdentityRecoveryDue(runId);

            String identityKey = RunStore.RECOVERY_DUE_IDENTITY_PREFIX + TENANT + ":" + USER;
            assertThat(this.fake.zsetsByKey.getOrDefault(identityKey, Map.of())).containsKey(runId);
            assertThat(this.fake.zsetsByKey.getOrDefault(RunStore.RECOVERY_DUE_INDEX, Map.of()))
                    .containsKey(RunKeyScope.indexMember(TENANT, USER, runId));

            this.fake.goDown();
            assertThatCode(() -> this.store.compensateIdentityRecoveryDue("run-identity-due-fail"))
                    .doesNotThrowAnyException();
        }
    }

    @Test
    void suspendedExternalItemNeverPostponesDueButOrdinaryRunningKeeps180s() {
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT, USER)) {
            long now = System.currentTimeMillis();
            String confirmRun = "run-suspended-confirm";
            createRun(confirmRun);
            PendingToolCall confirm = pending("call-confirm", PendingToolCall.KIND_CONFIRM, PendingToolCall.PENDING);
            this.store.saveSuspended(confirmRun, "", List.of(confirm), List.of(new UserMessage("hi")), this.codec);
            String confirmMember = RunKeyScope.indexMember(TENANT, USER, confirmRun);
            assertThat(this.fake.zsetsByKey.get(RunStore.RECOVERY_DUE_INDEX).get(confirmMember))
                    .as("SUSPENDED + 外部项（即使 PENDING）禁止 180s defer")
                    .isLessThanOrEqualTo((double) (now + 5_000L));

            String decidedRun = "run-suspended-decided";
            createRun(decidedRun);
            PendingToolCall decided = pending("call-decided", PendingToolCall.KIND_FRONTEND,
                    PendingToolCall.APPROVED);
            this.store.saveSuspended(decidedRun, "", List.of(decided), List.of(new UserMessage("hi")), this.codec);
            String decidedMember = RunKeyScope.indexMember(TENANT, USER, decidedRun);
            assertThat(this.fake.zsetsByKey.get(RunStore.RECOVERY_DUE_INDEX).get(decidedMember))
                    .as("SUSPENDED + 已决外部项同样禁止 defer")
                    .isLessThanOrEqualTo((double) (now + 5_000L));

            String backendRun = "run-suspended-backend";
            createRun(backendRun);
            PendingToolCall backend = pending("call-backend", PendingToolCall.KIND_BACKEND, PendingToolCall.PENDING);
            this.store.saveSuspended(backendRun, "", List.of(backend), List.of(new UserMessage("hi")), this.codec);
            String backendMember = RunKeyScope.indexMember(TENANT, USER, backendRun);
            assertThat(this.fake.zsetsByKey.get(RunStore.RECOVERY_DUE_INDEX).get(backendMember))
                    .as("没有非 BACKEND 外部项的 SUSPENDED 保持原 180 秒窗口")
                    .isGreaterThanOrEqualTo((double) (now + 170_000L));

            String runningRun = "run-running";
            createRun(runningRun);
            String runningMember = RunKeyScope.indexMember(TENANT, USER, runningRun);
            assertThat(this.fake.zsetsByKey.get(RunStore.RECOVERY_DUE_INDEX).get(runningMember))
                    .as("普通 RUNNING 保持原 180 秒窗口")
                    .isGreaterThanOrEqualTo((double) (now + 170_000L));
        }
    }

    @Test
    void multipleExternalCardsAndEveryDecidedStatusPreventDeferAndAllowResume() {
        String[] decidedStatuses = {PendingToolCall.APPROVED, PendingToolCall.REJECTED,
                PendingToolCall.FRONTEND_RESULT, PendingToolCall.FRONTEND_CANCELLED};
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT, USER)) {
            long now = System.currentTimeMillis();
            for (String status : decidedStatuses) {
                String runId = "run-decided-" + status;
                createRun(runId);
                List<PendingToolCall> pendings = List.of(
                        pending("call-decided-" + status, PendingToolCall.KIND_FRONTEND, status),
                        pending("call-second-" + status, PendingToolCall.KIND_CONFIRM, PendingToolCall.REJECTED),
                        pending("call-backend-" + status, PendingToolCall.KIND_BACKEND, PendingToolCall.PENDING));
                this.store.saveSuspended(runId, "", pendings, List.of(new UserMessage("hi")), this.codec);
                String member = RunKeyScope.indexMember(TENANT, USER, runId);
                assertThat(this.fake.zsetsByKey.get(RunStore.RECOVERY_DUE_INDEX).get(member))
                        .as("多卡片已决外部项禁止 defer: %s", status)
                        .isLessThanOrEqualTo((double) (now + 5_000L));
                RunSnapshot snapshot = this.store.get(runId, TENANT, USER);
                assertThat(ResumeRecoveryPolicy.isResumeAllowed(snapshot, pendings))
                        .as("全部外部项已决才允许续跑: %s", status).isTrue();
                assertThat(ResumeRecoveryPolicy.hasNonBackendExternalItem(pendings)).isTrue();
            }
            String pendingRun = "run-mixed-pending";
            createRun(pendingRun);
            List<PendingToolCall> mixed = List.of(
                    pending("call-mixed-decided", PendingToolCall.KIND_CONFIRM, PendingToolCall.APPROVED),
                    pending("call-mixed-pending", PendingToolCall.KIND_FRONTEND, PendingToolCall.PENDING));
            this.store.saveSuspended(pendingRun, "", mixed, List.of(new UserMessage("hi")), this.codec);
            RunSnapshot mixedSnapshot = this.store.get(pendingRun, TENANT, USER);
            assertThat(ResumeRecoveryPolicy.isResumeAllowed(mixedSnapshot, mixed)).isFalse();
            assertThat(ResumeRecoveryPolicy.hasPendingExternalItem(mixed)).isTrue();
        }
    }

    @Test
    void unresolvedScanDoesNotDeferAndRepairsMissingIdentityDue() {
        String runId = "run-unresolved-nodefer";
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT, USER)) {
            createRun(runId);
            PendingToolCall confirm = pending("call-unresolved", PendingToolCall.KIND_CONFIRM,
                    PendingToolCall.PENDING);
            this.store.saveSuspended(runId, "", List.of(confirm), List.of(new UserMessage("hi")), this.codec);
        }
        String member = RunKeyScope.indexMember(TENANT, USER, runId);
        long now = System.currentTimeMillis();
        this.fake.zsetsByKey.get(RunStore.RECOVERY_DUE_INDEX).put(member, (double) now);
        String identityKey = RunStore.RECOVERY_DUE_IDENTITY_PREFIX + TENANT + ":" + USER;
        if (this.fake.zsetsByKey.containsKey(identityKey)) {
            this.fake.zsetsByKey.get(identityKey).remove(runId);
        }

        ResumeService service = resumeService();
        List<Map<String, Object>> discovered = service.listRunsForRecovery();

        assertThat(discovered).extracting(item -> item.get("runId")).contains(runId);
        assertThat((List<?>) discovered.stream().filter(item -> runId.equals(item.get("runId"))).findFirst()
                .orElseThrow().get("unresolvedExternal")).isNotEmpty();
        assertThat(this.fake.zsetsByKey.get(RunStore.RECOVERY_DUE_INDEX).get(member))
                .as("未决扫描不得把先行 score 推迟到 now+180s")
                .isLessThanOrEqualTo((double) (System.currentTimeMillis() + 2_000L));
        assertThat(this.fake.zsetsByKey.getOrDefault(identityKey, Map.of()))
                .as("全局索引发现后补建缺失的身份 due member")
                .containsKey(runId);
    }

    @Test
    void pendingReadFailureNeitherDefersNorExecutesAcrossGlobalRegisterDecisionAndExit() {
        String runId = "run-pending-unknown";
        String sessionId = SESSION;
        String callId = "call-pending-unknown";
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT, USER)) {
            createRun(runId);
            PendingToolCall confirm = pending(callId, PendingToolCall.KIND_CONFIRM, PendingToolCall.PENDING);
            this.store.saveSuspended(runId, "", List.of(confirm), List.of(new UserMessage("hi")), this.codec);
            this.store.markDecidedSuspendedRecoveryDue(sessionId, runId);
        }
        String member = RunKeyScope.indexMember(TENANT, USER, runId);
        boolean[] failPendingRead = {true};
        RunStore flaky = new RunStore(this.fake.redis, this.properties) {
            @Override
            public List<PendingToolCall> pendingsLenient(String runIdArg) {
                if (failPendingRead[0]) {
                    return List.of();
                }
                return super.pendingsLenient(runIdArg);
            }

            @Override
            public List<PendingToolCall> pendings(String runIdArg) {
                if (failPendingRead[0]) {
                    throw new AiStateUnavailableException("pending read unavailable");
                }
                return super.pendings(runIdArg);
            }
        };
        CancellationRegistry cancellations = new CancellationRegistry(this.fake.redis, this.properties);
        ResumeService scanService = new ResumeService(flaky, null, this.codec, null, null, null,
                this.properties, cancellations, null);
        List<Map<String, Object>> discovered = scanService.listRunsForRecovery();
        Map<String, Object> item = discovered.stream().filter(entry -> runId.equals(entry.get("runId")))
                .findFirst().orElseThrow();
        assertThat(item).containsEntry("pendingUnknown", true);
        assertThat(this.fake.zsetsByKey.get(RunStore.RECOVERY_DUE_INDEX).get(member))
                .as("pending 读失败时不得 defer 到 now+180s")
                .isLessThanOrEqualTo((double) (System.currentTimeMillis() + 2_000L));

        StartupResumeRunner runner = new StartupResumeRunner(scanService, flaky, this.properties,
                alwaysAvailable());
        Map<String, Object> report = runner.sweep();
        assertThat(resumedRunIds(report)).doesNotContain(runId);
        assertThat(skippedReasons(report)).containsEntry(runId, "PENDING_UNKNOWN");
        assertThat(this.fake.zsetsByKey.get(RunStore.RECOVERY_DUE_INDEX).get(member))
                .as("sweep 遇 UNKNOWN 也不得 defer")
                .isLessThanOrEqualTo((double) (System.currentTimeMillis() + 2_000L));

        failPendingRead[0] = false;
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT, USER)) {
            PendingToolCall decided = pending(callId, PendingToolCall.KIND_CONFIRM, PendingToolCall.APPROVED);
            this.store.tryApplyDecision(runId, decided);
        }
        // 模拟进程退出：使用新实例重新发现，决策已成功且没有 180 秒空窗。
        ResumeService afterExit = resumeService();
        List<Map<String, Object>> afterDiscovered = afterExit.listRunsForRecovery();
        Map<String, Object> afterItem = afterDiscovered.stream().filter(entry -> runId.equals(entry.get("runId")))
                .findFirst().orElseThrow();
        assertThat(afterItem.get("pendingUnknown")).isNotEqualTo(Boolean.TRUE);
        assertThat((List<?>) afterItem.get("unresolvedExternal")).isEmpty();
        assertThat(this.fake.zsetsByKey.get(RunStore.RECOVERY_DUE_INDEX).get(member))
                .as("决策成功且进程退出后候选仍立即可发现（无 180s 空窗）")
                .isLessThanOrEqualTo((double) (System.currentTimeMillis() + 2_000L));
    }

    @Test
    void concurrentSuspendedSnapshotWriteIsNotPostponedByStaleDefer() {
        String runId = "run-suspended-defer-race";
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT, USER)) {
            createRun(runId);
        }
        String member = RunKeyScope.indexMember(TENANT, USER, runId);
        long now = System.currentTimeMillis();
        this.fake.zsetsByKey.computeIfAbsent(RunStore.RECOVERY_DUE_INDEX,
                ignoredKey -> new java.util.concurrent.ConcurrentHashMap<>()).put(member, (double) now);
        boolean[] injected = {false};
        RunStore racingStore = new RunStore(this.fake.redis, this.properties) {
            @Override
            public boolean isRecoveryCandidateDeferred(String runIdArg, long tenantId, long userId,
                                                   long expectedDueAtMs, long nextDueAtMs) {
                if (!injected[0]) {
                    injected[0] = true;
                    try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT, USER)) {
                        PendingToolCall confirm = ResumeRecoveryPolicyTest.pending("call-race",
                                PendingToolCall.KIND_CONFIRM, PendingToolCall.PENDING);
                        ResumeRecoveryPolicyTest.this.store.saveSuspended(runIdArg, "", List.of(confirm),
                                List.of(new UserMessage("hi")), ResumeRecoveryPolicyTest.this.codec);
                    }
                }
                return super.isRecoveryCandidateDeferred(runIdArg, tenantId, userId, expectedDueAtMs, nextDueAtMs);
            }
        };
        CancellationRegistry cancellations = new CancellationRegistry(this.fake.redis, this.properties);
        ResumeService service = new ResumeService(racingStore, null, this.codec, null, null, null,
                this.properties, cancellations, null);

        service.listRunsForRecovery();

        assertThat(injected[0]).isTrue();
        assertThat(this.fake.zsetsByKey.get(RunStore.RECOVERY_DUE_INDEX).get(member))
                .as("快照写与 defer 并发后，SUSPENDED 外部项不得被重新推迟")
                .isLessThanOrEqualTo((double) (System.currentTimeMillis() + 2_000L));
    }

    @Test
    void agingRunningCandidateStillDefersTo180s() {
        String runId = "run-running-defer";
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT, USER)) {
            createRun(runId);
        }
        String member = RunKeyScope.indexMember(TENANT, USER, runId);
        long now = System.currentTimeMillis();
        this.fake.zsetsByKey.get(RunStore.RECOVERY_DUE_INDEX).put(member, (double) now);

        resumeService().listRunsForRecovery();

        assertThat(this.fake.zsetsByKey.get(RunStore.RECOVERY_DUE_INDEX).get(member))
                .as("普通 RUNNING 仍按 180 秒 defer")
                .isGreaterThan((double) (now + 170_000L));
    }

    private ResumeService resumeService() {
        CancellationRegistry cancellations = new CancellationRegistry(this.fake.redis, this.properties);
        return new ResumeService(this.store, null, this.codec, null, null, null, this.properties, cancellations, null);
    }

    private void createRun(String runId) {
        this.store.create(runId, SESSION, AiContext.empty(), List.of(), this.codec, 1L, "test-model",
                new RunSnapshot.FrozenParams(null, null, 4096, false), "client-test", "请求文本", 1000L);
    }

    private static com.example.configmgr.ai.config.AiAvailability alwaysAvailable() {
        com.example.configmgr.ai.config.AiConfigService configService =
                org.mockito.Mockito.mock(com.example.configmgr.ai.config.AiConfigService.class);
        org.mockito.Mockito.when(configService.availability()).thenReturn(
                new com.example.configmgr.ai.config.AiConfigService.Availability(true, "AI_AVAILABLE", "ok"));
        return new com.example.configmgr.ai.config.AiAvailability(configService);
    }

    private static List<String> resumedRunIds(Map<String, Object> report) {
        return ((List<?>) report.getOrDefault("resumed", List.of())).stream()
                .map(item -> String.valueOf(((Map<?, ?>) item).get("runId")))
                .toList();
    }

    private static Map<String, String> skippedReasons(Map<String, Object> report) {
        Map<String, String> out = new java.util.LinkedHashMap<>();
        for (Object item : (List<?>) report.getOrDefault("skipped", List.of())) {
            Map<?, ?> map = (Map<?, ?>) item;
            out.put(String.valueOf(map.get("runId")), String.valueOf(map.get("reason")));
        }
        return out;
    }

    private static PendingToolCall pending(String toolCallId, String kind, String status) {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(toolCallId);
        pending.setName("create_task");
        pending.setType("function");
        pending.setArguments("{}");
        pending.setKind(kind);
        pending.setStatus(status);
        return pending;
    }

}
