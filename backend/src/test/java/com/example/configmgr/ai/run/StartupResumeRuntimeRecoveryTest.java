package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiConfigService;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.session.SessionGate;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunKeyScope;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 运行期 sweep 的已决 SUSPENDED 年龄豁免与安全约束边界。
 */
class StartupResumeRuntimeRecoveryTest {

    private static final long TENANT = 1L;
    private static final long USER = 101L;

    private final AiProperties properties = new AiProperties();

    /**
     * 让所有非终态快照都进入候选页，从而直接检验 sweep 的 RunLiveness 年龄门槛
     * （真实 Redis 索引已对 SUSPENDED 外部项把 due 提前到当前时间）。
     */
    private final InMemoryRunStore store = new InMemoryRunStore() {

        @Override
        public List<RunStore.RecoveryCandidate> recoveryDueRecordsAfter(long nowMs, long afterDueAtMs,
                String afterMember, int limit) {
            List<RunStore.RecoveryCandidate> page = new ArrayList<>();
            for (RunKeyScope.IndexRef ref : allRunRecords()) {
                RunSnapshot snapshot = get(ref.runId(), ref.tenantId(), ref.userId());
                if (snapshot == null || RunSnapshot.isTerminal(snapshot.getStatus())) {
                    continue;
                }
                long dueAtMs = 0L;
                if (afterMember != null
                        && (dueAtMs != afterDueAtMs || ref.member().compareTo(afterMember) <= 0)) {
                    continue;
                }
                page.add(new RunStore.RecoveryCandidate(ref, dueAtMs, ref.member()));
            }
            page.sort(Comparator.comparingLong(RunStore.RecoveryCandidate::dueAtMs)
                    .thenComparing(candidate -> candidate.ref().member()));
            return page.size() > limit ? page.subList(0, limit) : page;
        }
    };

    private final MessageJsonCodec codec = new MessageJsonCodec();
    private final CancellationRegistry cancellations = mock(CancellationRegistry.class);
    private final SessionGate sessionGate = mock(SessionGate.class);
    private final ResilientChatService chatService = mock(ResilientChatService.class);
    private final ThreadPoolTaskExecutor executor = mock(ThreadPoolTaskExecutor.class);
    private final ResumeService service = new ResumeService(this.store, mock(RunRegistry.class), this.codec,
            this.chatService, mock(SpToolCallingManager.class), this.executor, this.properties, this.cancellations,
            new ToolResultLimiter(this.properties));
    private final AiAvailability availability = mock(AiAvailability.class);
    private final StartupResumeRunner runner = new StartupResumeRunner(this.service, this.store, this.properties,
            this.availability);

    @BeforeEach
    void setUp() {
        when(this.availability.isAvailable()).thenReturn(true);
        when(this.sessionGate.acquire(anyString(), anyString(), anyString())).thenReturn(null);
        when(this.chatService.systemPromptText(any(AiContext.class))).thenReturn("SYSTEM");
        when(this.chatService.buildResumedPrompt(anyString(), anyString(), any(), any()))
                .thenReturn(new Prompt(List.of(new SystemMessage("SYSTEM"))));
        ReflectionTestUtils.setField(this.service, "sessionGate", this.sessionGate);
    }

    @AfterEach
    void tearDown() {
        this.runner.destroyRuntimeSweep();
    }

    @Test
    void runtimeSweepResumesFreshDecidedSuspendedExternalItemWithoutWaiting180s() {
        PendingToolCall decided = pending("call-decided", PendingToolCall.KIND_CONFIRM, PendingToolCall.APPROVED);
        seed("run-fresh-decided-suspend", RunSnapshot.SUSPENDED, Duration.ofSeconds(5), List.of(decided));

        Map<String, Object> report = this.runner.sweep();

        assertThat(resumedRunIds(report)).as("已决 SUSPENDED 外部项不等待 180 秒年龄门槛").containsExactly(
                "run-fresh-decided-suspend");
        assertThat(resumedOutcomes(report)).containsEntry("run-fresh-decided-suspend", "ACCEPTED");
        assertThat(skippedReasons(report)).doesNotContainKey("run-fresh-decided-suspend");
    }

    @Test
    void staleRunningWithoutDriverIsForceTakenOverByZombieScan() {
        seed("run-stale-running", RunSnapshot.RUNNING, Duration.ofMinutes(10), List.of());

        Map<String, Object> report = this.runner.sweep();

        assertThat(resumedRunIds(report)).containsExactly("run-stale-running");
        assertThat(resumedOutcomes(report)).containsEntry("run-stale-running", "ACCEPTED");
        assertThat(resumed(report).get(0)).as("僵尸 RUNNING 由既有扫描强制接管，不由 ConfirmGate 强行抢租")
                .containsEntry("zombieTakeover", true);
    }

    @Test
    void runtimeSweepKeeps180sAndSafetyGatesForNonExemptCandidates() {
        seed("run-fresh-running", RunSnapshot.RUNNING, Duration.ofSeconds(5), List.of());
        seed("run-fresh-backend", RunSnapshot.SUSPENDED, Duration.ofSeconds(5),
                List.of(pending("call-backend", PendingToolCall.KIND_BACKEND, PendingToolCall.PENDING)));
        seed("run-fresh-pending-external", RunSnapshot.SUSPENDED, Duration.ofSeconds(5),
                List.of(pending("call-pending", PendingToolCall.KIND_CONFIRM, PendingToolCall.PENDING)));

        Map<String, Object> report = this.runner.sweep();

        assertThat(resumedRunIds(report)).isEmpty();
        assertThat(skippedReasons(report))
                .containsEntry("run-fresh-running", "ACTIVE")
                .containsEntry("run-fresh-backend", "ACTIVE")
                .containsEntry("run-fresh-pending-external", "PENDING_UNRESOLVED");
    }

    private RunSnapshot seed(String runId, String status, Duration businessAge, List<PendingToolCall> pendings) {
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT, USER)) {
            RunSnapshot snapshot = this.store.create(runId, "s-" + runId, AiContext.empty(), List.of(),
                    this.codec, null, "sweep-test-model", new RunSnapshot.FrozenParams(null, null, 4096, false));
            snapshot.setTenantId(TENANT);
            snapshot.setUserId(USER);
            snapshot.setStatus(status);
            snapshot.setMessageJson(this.codec.serializeAll(List.of(new UserMessage("继续"))));
            snapshot.setInFlightToolCalls(new ArrayList<>(pendings));
            for (PendingToolCall pending : pendings) {
                this.store.seedPending(runId, pending);
            }
            this.store.save(snapshot);
            long atMs = System.currentTimeMillis() - businessAge.toMillis();
            snapshot.setUpdatedAtMs(atMs);
            this.store.appendEvent(runId, Map.of("type", "tool_start", "seq", 1L, "atMs", atMs));
            return snapshot;
        }
    }

    private static PendingToolCall pending(String callId, String kind, String status) {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(callId);
        pending.setName("create_task");
        pending.setType("function");
        pending.setArguments("{}");
        pending.setKind(kind);
        pending.setStatus(status);
        return pending;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> resumed(Map<String, Object> report) {
        return (List<Map<String, Object>>) report.getOrDefault("resumed", List.of());
    }

    private static List<String> resumedRunIds(Map<String, Object> report) {
        return resumed(report).stream().map(item -> String.valueOf(item.get("runId"))).toList();
    }

    private static Map<String, String> resumedOutcomes(Map<String, Object> report) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Map<String, Object> item : resumed(report)) {
            out.put(String.valueOf(item.get("runId")), String.valueOf(item.get("outcome")));
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> skippedReasons(Map<String, Object> report) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Map<String, Object> item : (List<Map<String, Object>>) report.getOrDefault("skipped", List.of())) {
            out.put(String.valueOf(item.get("runId")), String.valueOf(item.get("reason")));
        }
        return out;
    }

}
