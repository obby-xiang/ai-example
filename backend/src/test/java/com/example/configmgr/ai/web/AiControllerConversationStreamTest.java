package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.ConversationDelta;
import com.example.configmgr.ai.run.ConversationEventStore;
import com.example.configmgr.ai.run.ConversationEventStreamService;
import com.example.configmgr.ai.run.ConversationFinalizingException;
import com.example.configmgr.ai.run.ReplayPage;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.session.SessionActivityService;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.common.ErrorBodyFactory;
import com.example.configmgr.common.GlobalExceptionHandler;
import com.example.configmgr.testutil.AiJsonMockMvc;
import com.example.configmgr.job.service.JobWatchdog;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 真实 MockMvc/SSE 会话流契约：X-High-Seq 来自初始同拍权威高水位，先连续回放归档帧，
 * 再实时续流；FINALIZING/失配 503 无头，CURSOR_AHEAD/ARCHIVE_GAP 409 无头；关闭释放会话与调度。
 */
class AiControllerConversationStreamTest {

    private static final String CID = "1001";

    private static final long TENANT = 1L;

    private static final long USER = 101L;

    private static final long INTERVAL_MS = 20L;

    private static final long KEEPALIVE_MS = 80L;

    private final ConversationEventStore events = mock(ConversationEventStore.class);

    private final SessionActivityService activity = mock(SessionActivityService.class);

    private final ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1);

    private final ConversationEventStreamService streams = new ConversationEventStreamService(
            this.events, this.scheduler, INTERVAL_MS, KEEPALIVE_MS);

    private final AiController controller = controller(this.events, this.streams, this.activity);

    private MockMvc mvc;

    private RequestContextUtils.SafeCloseable identityScope;

    @BeforeEach
    void setUp() {
        this.scheduler.setRemoveOnCancelPolicy(true);
        this.mvc = AiJsonMockMvc.standaloneSetup(this.controller)
                .setControllerAdvice(new GlobalExceptionHandler(new ErrorBodyFactory(provider())))
                .build();
        this.identityScope = RequestContextUtils.useContext(TENANT, USER);
    }

    @AfterEach
    void tearDown() {
        if (this.identityScope != null) {
            this.identityScope.close();
        }
        this.scheduler.shutdownNow();
    }

    @Test
    void streamSendsArchiveFirstThenLiveWithInitialAuthoritativeHighSeqHeader() throws Exception {
        when(this.events.head(CID)).thenReturn(
                new ConversationEventStore.ConversationHead(1L, 3L, null, "IDLE", 1L, 0L));
        AtomicLong highSeq = new AtomicLong(1L);
        List<ConversationDelta> archived = new CopyOnWriteArrayList<>();
        archived.add(partDelta(1L, "archive"));
        when(this.events.replay(eq(CID), anyLong(), anyInt(), any(), any())).thenAnswer(invocation -> {
            long cursor = invocation.getArgument(1, Long.class);
            int limit = invocation.getArgument(2, Integer.class);
            long high = highSeq.get();
            List<ConversationDelta> pageEvents = archived.stream()
                    .filter(delta -> delta.eventSeq() > cursor && delta.eventSeq() <= cursor + limit)
                    .sorted(Comparator.comparingLong(ConversationDelta::eventSeq))
                    .toList();
            return new ReplayPage(ReplayPage.ReplayStatus.OK, pageEvents, high, 1L);
        });

        MvcResult result = this.mvc.perform(get("/api/ai/conversations/{conversationId}/stream", CID)
                        .param("cursor", "0")
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isOk())
                .andExpect(header().stringValues("X-High-Seq", "1"))
                .andReturn();
        assertThat(result.getResponse().getContentType()).contains(MediaType.TEXT_EVENT_STREAM_VALUE);

        awaitFrames(result, 1);
        JsonNode first = frames(result).getFirst();
        assertThat(first.path("conversationId").asText()).isEqualTo(CID);
        assertThat(first.path("version").asText()).isEqualTo("1");
        assertThat(first.path("eventSeq").asText()).isEqualTo("1");
        assertThat(first.path("runId").asText()).isEqualTo("run-1");
        assertThat(first.path("kind").asText()).isEqualTo("part_delta");
        assertThat(first.has("payload")).isTrue();
        assertThat(first.path("messageId").asText()).isEqualTo("assistant-run-1");
        assertThat(first.path("partId").asText()).isEqualTo("p-1");
        assertThat(first.path("open").asBoolean()).isTrue();
        assertThat(first.path("closed").asBoolean()).isFalse();
        assertThat(first.path("replay").asText()).isEqualTo("delta");

        archived.add(partDelta(2L, "live"));
        highSeq.set(2L);
        awaitFrames(result, 2);
        JsonNode live = frames(result).get(2 - 1);
        assertThat(live.path("eventSeq").asText()).isEqualTo("2");
        assertThat(live.path("payload").path("content").asText()).isEqualTo("live");
        assertThat(Long.parseLong(live.path("eventSeq").asText()))
                .isGreaterThan(Long.parseLong(result.getResponse().getHeader("X-High-Seq")));

        archived.add(terminalDelta(3L));
        highSeq.set(3L);
        awaitFrames(result, 3);
        awaitCondition(() -> this.streams.activeSessionCount() == 0);
        assertThat(this.scheduler.getQueue()).isEmpty();
        verify(this.events, org.mockito.Mockito.atLeastOnce())
                .replay(eq(CID), eq(1L), eq(100), any(), any());
        verifyNoInteractions(this.activity);
    }

    @Test
    void streamControllerWritesHighSeqHeaderOnlyToServletResponse() throws Exception {
        when(this.events.replay(CID, 3L, 100, null, null))
                .thenReturn(new ReplayPage(ReplayPage.ReplayStatus.OK, List.of(), 3L, 1L));
        MockHttpServletResponse rawResponse = new MockHttpServletResponse();

        ResponseEntity<?> response = this.controller.conversationStream(CID, 3L, 100, null, null, rawResponse);

        assertThat(rawResponse.getHeaders("X-High-Seq")).containsExactly("3");
        assertThat(response.getHeaders().get("X-High-Seq")).isNull();
        ((SseEmitter) response.getBody()).complete();
        awaitCondition(() -> this.streams.activeSessionCount() == 0);
    }

    @Test
    void finalizingRejectsWith503RetryAfterNoHighSeqHeader() throws Exception {
        when(this.events.replay(CID, 5L, 100, null, null))
                .thenThrow(new ConversationFinalizingException("FINALIZING conversationId=" + CID));

        this.mvc.perform(get("/api/ai/conversations/{conversationId}/stream", CID)
                        .param("cursor", "5")
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Retry-After", "1"))
                .andExpect(header().doesNotExist("X-High-Seq"))
                .andExpect(jsonPath("$.message").value("正在收尾，可稍后刷新"));
        assertThat(this.streams.activeSessionCount()).isZero();
        verifyNoInteractions(this.activity);
    }

    @Test
    void unavailableSteadyStateMismatchRejectsWith503RetryAfterNoHighSeqHeader() throws Exception {
        when(this.events.replay(CID, 5L, 100, null, null))
                .thenReturn(ReplayPage.unavailable(7L, 1L));

        this.mvc.perform(get("/api/ai/conversations/{conversationId}/stream", CID)
                        .param("cursor", "5")
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Retry-After", "1"))
                .andExpect(header().doesNotExist("X-High-Seq"))
                .andExpect(jsonPath("$.status").value("UNAVAILABLE"))
                .andExpect(jsonPath("$.highSeq").value(7));
        assertThat(this.streams.activeSessionCount()).isZero();
        verifyNoInteractions(this.activity);
    }

    @Test
    void versionMismatchRejectsWith503RetryAfterNoHighSeqHeader() throws Exception {
        when(this.events.replay(CID, 5L, 100, 3L, null))
                .thenReturn(new ReplayPage(ReplayPage.ReplayStatus.VERSION_MISMATCH, List.of(), 7L, 1L));

        this.mvc.perform(get("/api/ai/conversations/{conversationId}/stream", CID)
                        .param("cursor", "5")
                        .param("expectedVersion", "3")
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Retry-After", "1"))
                .andExpect(header().doesNotExist("X-High-Seq"))
                .andExpect(jsonPath("$.status").value("VERSION_MISMATCH"));
        assertThat(this.streams.activeSessionCount()).isZero();
    }

    @Test
    void cursorAheadAndArchiveGapRejectWith409WithoutHighSeqHeader() throws Exception {
        when(this.events.replay(CID, 9L, 100, null, null))
                .thenReturn(new ReplayPage(ReplayPage.ReplayStatus.CURSOR_AHEAD, List.of(), 3L, 1L));
        when(this.events.replay(CID, 0L, 100, null, null))
                .thenReturn(new ReplayPage(ReplayPage.ReplayStatus.ARCHIVE_GAP, List.of(), 5L, 3L));

        this.mvc.perform(get("/api/ai/conversations/{conversationId}/stream", CID)
                        .param("cursor", "9")
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isConflict())
                .andExpect(header().doesNotExist("X-High-Seq"))
                .andExpect(jsonPath("$.status").value("CURSOR_AHEAD"));
        this.mvc.perform(get("/api/ai/conversations/{conversationId}/stream", CID)
                        .param("cursor", "0")
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isConflict())
                .andExpect(header().doesNotExist("X-High-Seq"))
                .andExpect(jsonPath("$.status").value("ARCHIVE_GAP"));
        assertThat(this.streams.activeSessionCount()).isZero();
        verifyNoInteractions(this.activity);
    }

    @ParameterizedTest
    @EnumSource(value = ReplayPage.ReplayStatus.class, names = {"VERSION_MISMATCH", "RUN_SWITCH"})
    void terminalMismatchClosesWithoutHttp500(ReplayPage.ReplayStatus mismatch) throws Exception {
        when(this.events.replay(CID, 3L, 100, 1L, "run-1"))
                .thenReturn(new ReplayPage(ReplayPage.ReplayStatus.OK, List.of(), 3L, 1L))
                .thenReturn(new ReplayPage(mismatch, List.of(), 3L, 1L));
        when(this.events.head(CID)).thenReturn(
                new ConversationEventStore.ConversationHead(2L, 3L, null, "IDLE", 1L, 0L));

        MvcResult result = this.mvc.perform(get("/api/ai/conversations/{conversationId}/stream", CID)
                        .param("cursor", "3")
                        .param("expectedVersion", "1")
                        .param("expectedRunId", "run-1")
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isOk())
                .andReturn();
        awaitCondition(() -> this.streams.activeSessionCount() == 0);
        MvcResult completed = this.mvc.perform(asyncDispatch(result)).andReturn();

        assertThat(completed.getResponse().getStatus()).isEqualTo(200);
        assertThat(completed.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(value = ReplayPage.ReplayStatus.class, names = {"VERSION_MISMATCH", "RUN_SWITCH"})
    void activeMismatchClosesForSnapshotReconnectWithoutHttp500(ReplayPage.ReplayStatus mismatch) throws Exception {
        when(this.events.replay(CID, 1L, 100, 1L, "run-1"))
                .thenReturn(new ReplayPage(ReplayPage.ReplayStatus.OK, List.of(), 1L, 1L))
                .thenReturn(new ReplayPage(mismatch, List.of(), 3L, 1L))
                .thenReturn(new ReplayPage(mismatch, List.of(), 3L, 1L));
        when(this.events.head(CID)).thenReturn(
                new ConversationEventStore.ConversationHead(2L, 3L, "run-2", "RUNNING", 1L, 0L));

        MvcResult result = this.mvc.perform(get("/api/ai/conversations/{conversationId}/stream", CID)
                        .param("cursor", "1")
                        .param("expectedVersion", "1")
                        .param("expectedRunId", "run-1")
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isOk())
                .andReturn();
        awaitCondition(() -> this.streams.activeSessionCount() == 0);
        this.mvc.perform(asyncDispatch(result)).andExpect(status().isOk());

        this.mvc.perform(get("/api/ai/conversations/{conversationId}/stream", CID)
                        .param("cursor", "1")
                        .param("expectedVersion", "1")
                        .param("expectedRunId", "run-1")
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Retry-After", "1"))
                .andExpect(jsonPath("$.status").value(mismatch.name()));
    }

    @Test
    void unavailableReplayKeeps503WithoutJsonBody() throws Exception {
        when(this.events.replay(CID, 1L, 100, 1L, "run-1"))
                .thenReturn(new ReplayPage(ReplayPage.ReplayStatus.OK, List.of(), 1L, 1L))
                .thenReturn(ReplayPage.unavailable(1L, 1L));

        MvcResult result = this.mvc.perform(get("/api/ai/conversations/{conversationId}/stream", CID)
                        .param("cursor", "1")
                        .param("expectedVersion", "1")
                        .param("expectedRunId", "run-1")
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isOk())
                .andReturn();
        awaitCondition(() -> this.streams.activeSessionCount() == 0);
        MvcResult completed = this.mvc.perform(asyncDispatch(result)).andReturn();

        assertThat(completed.getResponse().getStatus()).isEqualTo(503);
        assertThat(completed.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEmpty();
    }

    @Test
    void initialEmptyPageStaysOpenWithHeartbeatWithoutBusinessFrames() throws Exception {
        when(this.events.replay(CID, 0L, 100, null, null))
                .thenReturn(new ReplayPage(ReplayPage.ReplayStatus.OK, List.of(), 0L, 1L));

        MvcResult result = this.mvc.perform(get("/api/ai/conversations/{conversationId}/stream", CID)
                        .param("cursor", "0")
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isOk())
                .andExpect(header().string("X-High-Seq", "0"))
                .andReturn();
        awaitCondition(() -> heartbeats(result).size() >= 2);

        assertThat(frames(result)).as("空页不产生业务 Delta").isEmpty();
        assertThat(heartbeats(result)).allMatch(node -> !node.has("eventSeq")
                && "heartbeat".equals(node.path("kind").asText()));
        assertThat(this.streams.activeSessionCount()).isEqualTo(1);
        verify(this.events, org.mockito.Mockito.atLeastOnce()).replay(CID, 0L, 100, null, null);
        verifyNoInteractions(this.activity);

        result.getRequest().getAsyncContext().complete();
        awaitCondition(() -> this.streams.activeSessionCount() == 0);
    }

    @Test
    void caughtUpIdleStreamStaysOpenPastKeepaliveIntervalWithoutAdvancingCursor() throws Exception {
        AtomicLong highSeq = new AtomicLong(1L);
        List<ConversationDelta> archived = new CopyOnWriteArrayList<>();
        archived.add(partDelta(1L, "archive"));
        List<Long> replayCursors = new CopyOnWriteArrayList<>();
        when(this.events.replay(eq(CID), anyLong(), anyInt(), any(), any())).thenAnswer(invocation -> {
            long cursor = invocation.getArgument(1, Long.class);
            int limit = invocation.getArgument(2, Integer.class);
            replayCursors.add(cursor);
            long high = highSeq.get();
            List<ConversationDelta> pageEvents = archived.stream()
                    .filter(delta -> delta.eventSeq() > cursor && delta.eventSeq() <= cursor + limit)
                    .sorted(Comparator.comparingLong(ConversationDelta::eventSeq))
                    .toList();
            return new ReplayPage(ReplayPage.ReplayStatus.OK, pageEvents, high, 1L);
        });

        MvcResult result = this.mvc.perform(get("/api/ai/conversations/{conversationId}/stream", CID)
                        .param("cursor", "0")
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isOk())
                .andExpect(header().string("X-High-Seq", "1"))
                .andReturn();
        awaitFrames(result, 1);
        awaitCondition(() -> heartbeats(result).size() >= 2);

        assertThat(frames(result)).hasSize(1);
        assertThat(frames(result).getFirst().path("eventSeq").asText()).isEqualTo("1");
        assertThat(heartbeats(result)).allMatch(node -> !node.has("eventSeq")
                && "heartbeat".equals(node.path("kind").asText()));
        assertThat(this.streams.activeSessionCount()).isEqualTo(1);
        assertThat(replayCursors).allMatch(cursor -> cursor <= 1L);
        verifyNoInteractions(this.activity);

        result.getRequest().getAsyncContext().complete();
        awaitCondition(() -> this.streams.activeSessionCount() == 0);
    }

    @Test
    void closingEmitterReleasesSessionAndCancelsScheduledTask() throws Exception {
        when(this.events.replay(CID, 0L, 100, null, null))
                .thenReturn(new ReplayPage(ReplayPage.ReplayStatus.OK, List.of(), 0L, 1L));

        MvcResult result = this.mvc.perform(get("/api/ai/conversations/{conversationId}/stream", CID)
                        .param("cursor", "0")
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isOk())
                .andExpect(header().string("X-High-Seq", "0"))
                .andReturn();
        awaitCondition(() -> this.streams.activeSessionCount() == 1);

        result.getRequest().getAsyncContext().complete();

        awaitCondition(() -> this.streams.activeSessionCount() == 0);
        awaitCondition(() -> this.scheduler.getQueue().isEmpty());
        verifyNoInteractions(this.activity);
    }

    private static ConversationDelta partDelta(long seq, String content) {
        return new ConversationDelta(CID, 1L, seq, "run-1", "part_delta",
                Map.of("content", content, "role", "ASSISTANT", "partKind", "text"),
                "assistant-run-1", "p-1", true, false, "delta");
    }

    private static ConversationDelta terminalDelta(long seq) {
        return new ConversationDelta(CID, 1L, seq, "run-1", "terminal", Map.of("status", "DONE"),
                null, null, null, null, null);
    }

    private static List<JsonNode> frames(MvcResult result) throws Exception {
        return rawFrames(result).stream()
                .filter(node -> !"heartbeat".equals(node.path("kind").asText()))
                .toList();
    }

    private static List<JsonNode> heartbeats(MvcResult result) throws Exception {
        return rawFrames(result).stream()
                .filter(node -> "heartbeat".equals(node.path("kind").asText()))
                .toList();
    }

    private static List<JsonNode> rawFrames(MvcResult result) throws Exception {
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8)
                .replace("\r\n", "\n");
        List<JsonNode> parsed = new ArrayList<>();
        for (String line : body.split("\n")) {
            String value = line.trim();
            if (value.startsWith("data:")) {
                value = value.substring("data:".length()).trim();
            }
            if (value.startsWith("{")) {
                parsed.add(AiJsonUtils.OBJECT_MAPPER.readTree(value));
            }
        }
        return parsed;
    }

    private static void awaitFrames(MvcResult result, int expected) throws Exception {
        awaitCondition(() -> {
            try {
                return frames(result).size() >= expected;
            } catch (Exception ex) {
                return false;
            }
        });
        assertThat(frames(result)).hasSizeGreaterThanOrEqualTo(expected);
    }

    private static void awaitCondition(BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(10L);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    @FunctionalInterface
    private interface BooleanSupplier {
        boolean getAsBoolean() throws Exception;
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider() {
        return mock(ObjectProvider.class);
    }

    private static AiController controller(ConversationEventStore events,
                                           ConversationEventStreamService streams,
                                           SessionActivityService activity) {
        AiController built = new AiController(mock(AiAvailability.class), provider(),
                mock(ChatMemory.class), mock(ChatMemoryRepository.class), mock(ConfirmGate.class),
                mock(RunStore.class), mock(RunRegistry.class), mock(CancellationRegistry.class),
                mock(RedisAvailability.class), mock(ThreadPoolTaskExecutor.class), new AiProperties(),
                mock(Environment.class), mock(JobWatchdog.class));
        ReflectionTestUtils.setField(built, "conversationEventStore", events);
        ReflectionTestUtils.setField(built, "conversationEventStreamService", streams);
        ReflectionTestUtils.setField(built, "sessionActivityService", activity);
        return built;
    }
}
