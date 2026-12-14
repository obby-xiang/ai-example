package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.ConversationDelta;
import com.example.configmgr.ai.run.ConversationEventStore;
import com.example.configmgr.ai.run.ConversationFinalizingException;
import com.example.configmgr.ai.run.ReplayPage;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.session.SessionActivityService;
import com.example.configmgr.job.service.JobWatchdog;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 会话事件接口的 {@code X-High-Seq} 传输边界响应头：值取同拍权威 meta.eventSeq 高水位，
 * 不以请求 cursor 猜测；FINALIZING/失配 503 与版本/run 失配页不返回该头且不触发活动续期。
 */
class AiControllerConversationEventsHighSeqTest {

    private static final String CID = "1001";

    private static final String HIGH_SEQ_HEADER = "X-High-Seq";

    private final ConversationEventStore events = mock(ConversationEventStore.class);

    private final SessionActivityService activity = mock(SessionActivityService.class);

    private final AiController controller = controller(this.events, this.activity);

    @Test
    void okReplayReturnsAuthoritativeHighSeqHeaderNotRequestCursor() {
        ReplayPage page = new ReplayPage(ReplayPage.ReplayStatus.OK,
                List.of(delta(6L), delta(7L)), 9L, 1L);
        when(this.events.replay(CID, 5L, 100, null, null)).thenReturn(page);

        ResponseEntity<?> response = this.controller.conversationEvents(CID, 5L, 100, null, null);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getHeaders().getFirst(HIGH_SEQ_HEADER))
                .as("响应头必须取同拍 meta.eventSeq 高水位，不能用请求 cursor").isEqualTo("9");
        assertThat(response.getBody()).isSameAs(page);
        assertThat(page.events()).allMatch(delta -> delta.eventSeq() <= page.highSeq());
        verify(this.events).replay(CID, 5L, 100, null, null);
        verifyNoInteractions(this.activity);
    }

    @Test
    void emptyCaughtUpReplayStillReturnsHighSeqHeader() {
        ReplayPage page = new ReplayPage(ReplayPage.ReplayStatus.OK, List.of(), 9L, 1L);
        when(this.events.replay(CID, 9L, 100, null, null)).thenReturn(page);

        ResponseEntity<?> response = this.controller.conversationEvents(CID, 9L, 100, null, null);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getHeaders().getFirst(HIGH_SEQ_HEADER)).isEqualTo("9");
        assertThat(response.getBody()).isSameAs(page);
        verifyNoInteractions(this.activity);
    }

    @Test
    void httpEndpointExposesHighSeqHeaderBeforeAnyBodyConsumption() throws Exception {
        ReplayPage page = new ReplayPage(ReplayPage.ReplayStatus.OK, List.of(delta(6L)), 6L, 1L);
        when(this.events.replay(CID, 5L, 100, null, null)).thenReturn(page);
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(this.controller).build();

        mockMvc.perform(get("/api/ai/conversations/{conversationId}/events", CID).param("cursor", "5"))
                .andExpect(status().isOk())
                .andExpect(header().string(HIGH_SEQ_HEADER, "6"));
        verifyNoInteractions(this.activity);
    }

    @Test
    void unavailableSteadyStateMismatchReturns503WithoutHighSeqHeader() {
        ReplayPage page = ReplayPage.unavailable(9L, 1L);
        when(this.events.replay(CID, 4L, 100, null, null)).thenReturn(page);

        ResponseEntity<?> response = this.controller.conversationEvents(CID, 4L, 100, null, null);

        assertThat(response.getStatusCode().value()).isEqualTo(503);
        assertThat(response.getHeaders().getFirst(HIGH_SEQ_HEADER)).isNull();
        assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo("1");
        assertThat(response.getBody()).isSameAs(page);
        verifyNoInteractions(this.activity);
    }

    @Test
    void finalizingReplayReturns503WithoutHighSeqHeader() {
        when(this.events.replay(CID, 4L, 100, null, null))
                .thenThrow(new ConversationFinalizingException("FINALIZING conversationId=" + CID));

        ResponseEntity<?> response = this.controller.conversationEvents(CID, 4L, 100, null, null);

        assertThat(response.getStatusCode().value()).isEqualTo(503);
        assertThat(response.getHeaders().getFirst(HIGH_SEQ_HEADER)).isNull();
        assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo("1");
        verifyNoInteractions(this.activity);
    }

    @Test
    void versionMismatchPageDoesNotExposeHighSeqHeader() {
        ReplayPage page = new ReplayPage(ReplayPage.ReplayStatus.VERSION_MISMATCH, List.of(), 9L, 1L);
        when(this.events.replay(CID, 4L, 100, 3L, null)).thenReturn(page);

        ResponseEntity<?> response = this.controller.conversationEvents(CID, 4L, 100, 3L, null);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getHeaders().getFirst(HIGH_SEQ_HEADER)).isNull();
        assertThat(response.getBody()).isSameAs(page);
        verifyNoInteractions(this.activity);
    }

    private static ConversationDelta delta(long seq) {
        return new ConversationDelta(CID, 1L, seq, "run-1", "part_delta", Map.of("content", "x"),
                "m1", "p1", true, false, "delta");
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider() {
        return mock(ObjectProvider.class);
    }

    private static AiController controller(ConversationEventStore eventStore, SessionActivityService activity) {
        AiController built = new AiController(mock(AiAvailability.class), provider(),
                mock(ChatMemory.class), mock(ChatMemoryRepository.class), mock(ConfirmGate.class),
                mock(RunStore.class), mock(RunRegistry.class), mock(CancellationRegistry.class),
                mock(RedisAvailability.class), mock(ThreadPoolTaskExecutor.class), new AiProperties(),
                mock(Environment.class), mock(JobWatchdog.class));
        ReflectionTestUtils.setField(built, "conversationEventStore", eventStore);
        ReflectionTestUtils.setField(built, "sessionActivityService", activity);
        return built;
    }
}
