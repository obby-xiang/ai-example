package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiConfigService;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.context.ContextBreakdown;
import com.example.configmgr.ai.context.CompactionPlanner;
import com.example.configmgr.ai.context.ContextEstimator;
import com.example.configmgr.ai.context.ContextLimitResolver;
import com.example.configmgr.ai.context.ToolSchemaSnapshot;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.ConversationSnapshot;
import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.SummaryView;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.projection.ProjectionBuilder;
import com.example.configmgr.ai.projection.ProjectionInput;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.MessageTurnFactAdapter;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.job.service.JobWatchdog;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Method;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class B7ContextEndpointTest {

    private static final Instant T0 = Instant.parse("2026-12-13T00:00:00Z");

    @SuppressWarnings("unchecked")
    private AiController controller(ConversationFactStore factStore) {
        AiAvailability availability = mock(AiAvailability.class);
        when(availability.isAvailable()).thenReturn(true);
        when(availability.code()).thenReturn("AI_AVAILABLE");
        RedisAvailability redis = mock(RedisAvailability.class);
        when(redis.isAvailable()).thenReturn(true);
        when(redis.describe()).thenReturn(Map.of("available", true));
        CancellationRegistry cancellations = mock(CancellationRegistry.class);
        when(cancellations.registeredRuns()).thenReturn(0);
        when(cancellations.polls()).thenReturn(0L);
        when(cancellations.degraded()).thenReturn(false);
        RunStore runStore = mock(RunStore.class);
        when(runStore.instanceId()).thenReturn("instance-a");
        JobWatchdog watchdog = mock(JobWatchdog.class);
        when(watchdog.metrics()).thenReturn(Map.of());
        AiConfigService configService = mock(AiConfigService.class);
        when(configService.resolveDefault()).thenReturn(Optional.of(new AiConfigService.ResolvedProvider(
                1L, "test", "http://localhost", "/chat/completions", "model-a", "", "fp", false)));
        when(configService.describeProviders()).thenReturn(List.of());
        AiProperties properties = new AiProperties();
        ObjectProvider<com.example.configmgr.ai.run.ResilientChatService> provider = mock(ObjectProvider.class);
        AiController controller = new AiController(availability, provider,
                mock(ChatMemory.class), mock(ChatMemoryRepository.class), mock(ConfirmGate.class), runStore,
                mock(RunRegistry.class), cancellations, redis, mock(ThreadPoolTaskExecutor.class), properties,
                mock(Environment.class), watchdog);
        ReflectionTestUtils.setField(controller, "conversationFactStore", factStore);
        ReflectionTestUtils.setField(controller, "projectionBuilder", new ProjectionBuilder());
        ReflectionTestUtils.setField(controller, "contextBuilder", new ContextBuilder(mock(TaskService.class)));
        ReflectionTestUtils.setField(controller, "contextLimitResolver",
                new ContextLimitResolver((providerId, modelId) -> 128_000));
        ReflectionTestUtils.setField(controller, "aiConfigService", configService);
        return controller;
    }

    @Test
    void contextEndpointHasBudgetWindowSourceBreakdownCompactionScalarsWithoutLedger() throws Exception {
        TurnFact turn = new TurnFact("turn-1", 1L, 2L, null, T0, "DONE",
                List.of(new MessageFact("m1", 1L, "user", "FINAL",
                        List.of(new PartFact("p1", 1, "text", "hello")))));
        ConversationFactStore factStore = mock(ConversationFactStore.class);
        when(factStore.load("1001")).thenReturn(new ConversationSnapshot("1001", 1L, 101L, T0, T0,
                T0.plusSeconds(86400), "ACTIVE", 1, 3L, List.of(turn), null, List.of(), false));
        when(factStore.listPending("1001")).thenReturn(List.of());
        AiController controller = controller(factStore);

        ResponseEntity<Map<String, Object>> response = controller.context("1001");

        Map<String, Object> body = response.getBody();
        assertThat(body).isNotNull();
        assertThat(body).doesNotContainKey("ledger");
        assertThat(body).containsKeys("sessionId", "limitTokens", "limitSource", "usedTokens", "source",
                "estimated", "breakdown", "budget", "compaction");
        assertThat(body.get("limitSource")).isEqualTo("schema");
        assertThat(body.get("source")).isEqualTo("estimate");
        assertThat((Integer) body.get("limitTokens")).isEqualTo(128_000);
        @SuppressWarnings("unchecked")
        Map<String, Object> budget = (Map<String, Object>) body.get("budget");
        assertThat(budget).containsKeys("P", "T", "B", "q", "h", "m", "needsRecalibration");
        assertThat(budget.get("q")).isEqualTo(1.0d);
        assertThat(budget.get("m")).isEqualTo(10);
        @SuppressWarnings("unchecked")
        Map<String, Object> compaction = (Map<String, Object>) body.get("compaction");
        assertThat(compaction).containsKeys("level", "compacted", "summaryId", "version", "summaryCoveredSeq",
                "coveredHash", "inputTokens", "outputTokens", "reason");
        assertThat(compaction.get("level")).isEqualTo("none");
        assertThat((List<?>) body.get("breakdown")).hasSize(7);

        assertThat(hasContextMethodWithLedger()).isFalse();
    }

    private static boolean hasContextMethodWithLedger() {
        for (Method method : AiController.class.getDeclaredMethods()) {
            if ("context".equals(method.getName()) && method.getParameterCount() > 1) {
                return true;
            }
        }
        return false;
    }

    @Test
    void contextUsedTokensCountsEachNonSystemBodyOnceAndAddsSystemSeparately() {
        TurnFact userTurn = new TurnFact("turn-1", 1L, 2L, null, T0, "DONE",
                List.of(new MessageFact("m-user", 1L, "user", "FINAL",
                        List.of(new PartFact("p1", 1, "text", "U".repeat(40))))));
        Map<String, Object> assistantMetadata = new java.util.LinkedHashMap<>();
        assistantMetadata.put(ContextEstimator.REASONING_CONTENT_KEY, "R".repeat(16));
        assistantMetadata.put(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "model-call-1");
        TurnFact assistantTurn = new TurnFact("turn-2", 2L, 2L, null, T0, "DONE",
                List.of(new MessageFact("m-assistant", 1L, "assistant", "FINAL",
                                List.of(new PartFact("p2", 1, "text", "A".repeat(20)),
                                        new PartFact("call-1", 2, "tool_call", "tool\u0000{}")),
                                assistantMetadata),
                        new MessageFact("m-tool", 1L, "tool", "FINAL",
                                List.of(new PartFact("call-1", 1, "tool_result", "T".repeat(8))),
                                Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "model-call-1"))));
        ConversationFactStore factStore = mock(ConversationFactStore.class);
        when(factStore.load("1001")).thenReturn(new ConversationSnapshot("1001", 1L, 101L, T0, T0,
                T0.plusSeconds(86400), "ACTIVE", 1, 3L, List.of(userTurn, assistantTurn), null, List.of(), false));
        when(factStore.listPending("1001")).thenReturn(List.of());
        AiController controller = controller(factStore);
        ContextBuilder contextBuilder = mock(ContextBuilder.class);
        when(contextBuilder.buildBoundedBusiness(any(AiContext.class), any()))
                .thenReturn(new ContextBuilder.BoundedBusiness("SYSTEM-BODY", false, 3));
        ReflectionTestUtils.setField(controller, "contextBuilder", contextBuilder);

        ResponseEntity<Map<String, Object>> response = controller.context("1001");

        Map<String, Object> body = response.getBody();
        assertThat(body).isNotNull();
        assertThat(body.get("usedTokens")).isEqualTo(27);
        assertThat(body.get("percent")).isEqualTo(ContextBreakdown.percent(27, 128_000));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> breakdown = (List<Map<String, Object>>) body.get("breakdown");
        assertThat(breakdown).extracting(item -> item.get("key"))
                .containsExactly("history", "toolResults", "summary", "system", "tools", "input", "free");
        assertThat(breakdown).extracting(item -> item.get("tokens"))
                .containsExactly(11, 3, 0, 3, 0, 10, 128_000 - 27);
    }

    @Test
    void healthCarriesNewBudgetScalarsAndNoLegacyLedger() {
        ConversationFactStore factStore = mock(ConversationFactStore.class);
        when(factStore.load(anyString())).thenReturn(ConversationSnapshot.empty("1001"));
        AiController controller = controller(factStore);

        Map<String, Object> body = controller.health().getBody();

        assertThat(body).isNotNull();
        assertThat(body).doesNotContainKey("ledger");
        assertThat(body).containsKey("contextBudget");
        @SuppressWarnings("unchecked")
        Map<String, Object> budget = (Map<String, Object>) body.get("contextBudget");
        assertThat(budget).containsEntry("outputReserve", 8192).containsEntry("safeTokens", 8192)
                .containsEntry("businessMaxTokens", 8192).containsEntry("q", 1.0d).containsEntry("m", 10)
                .containsKey("costConfigured");
    }
}
