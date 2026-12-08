package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.gate.InputSanitizer;
import com.example.configmgr.ai.history.ConversationTranscriptStore;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.ResilientChatService;
import com.example.configmgr.ai.run.ResumeService;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.StartupResumeRunner;
import com.example.configmgr.ai.session.SessionGate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * sessionId 严格边界覆盖所有 {@link AiController} 入参端点：非法值必须在任何 Redis 读/写之前 400。
 *
 * <p>本类只验证入口顺序：非法历史/上下文/当前轮次请求不得触达 transcript、chat memory 或 run store。
 */
class AiControllerSessionIdBoundaryTest {

    private final AiAvailability availability = mock(AiAvailability.class);

    private final RunStore runStore = mock(RunStore.class);

    private final ChatMemory chatMemory = mock(ChatMemory.class);

    private final ConversationTranscriptStore transcript = mock(ConversationTranscriptStore.class);

    private final RedisAvailability redisAvailability = mock(RedisAvailability.class);

    private final AiController controller = controller();

    private final MockMvc mockMvc = com.example.configmgr.testutil.AiJsonMockMvc
            .standaloneSetup(this.controller).build();

    @BeforeEach
    void wireOptionalStores() {
        ReflectionTestUtils.setField(this.controller, "transcript", this.transcript);
        ReflectionTestUtils.setField(this.controller, "contextBreakdownService", null);
    }

    @Test
    void historyRejectsInvalidSessionIdBeforeTranscriptRead() throws Exception {
        this.mockMvc.perform(get("/api/ai/history/{sessionId}", "{1}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));

        verifyNoInteractions(this.transcript);
    }

    @Test
    void contextRejectsInvalidSessionIdBeforeMemoryRead() throws Exception {
        this.mockMvc.perform(get("/api/ai/context/{sessionId}", "1:2"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));

        verifyNoInteractions(this.chatMemory);
        verifyNoInteractions(this.redisAvailability);
    }

    @Test
    void runsCurrentRejectsInvalidSessionIdBeforeRunStoreRead() throws Exception {
        this.mockMvc.perform(get("/api/ai/runs/current").param("sessionId", "01"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));

        verifyNoInteractions(this.runStore);
    }

    @Test
    void chatRejectsInvalidSessionIdBeforeAvailabilityAndConfigReads() throws Exception {
        this.mockMvc.perform(post("/api/ai/chat").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sessionId\":\"{}\",\"message\":\"你好\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));

        verifyNoInteractions(this.availability);
    }

    @Test
    void chatRejectsInvalidSessionIdEvenWhenAvailabilityThrows() throws Exception {
        when(this.availability.isAvailable()).thenThrow(new IllegalStateException("config read failed"));

        this.mockMvc.perform(post("/api/ai/chat").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sessionId\":\"1:2\",\"message\":\"你好\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));

        verify(this.availability, never()).isAvailable();
    }

    @Test
    void chatRejectsBlankMessageBeforeAvailability() throws Exception {
        when(this.availability.isAvailable()).thenReturn(true);
        ReflectionTestUtils.setField(this.controller, "chatService",
                providerOf(mock(ResilientChatService.class)));

        this.mockMvc.perform(post("/api/ai/chat").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sessionId\":\"1001\",\"message\":\"   \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
    }

    @Test
    void chatRejectsMessageThatSanitizesToEmpty() throws Exception {
        when(this.availability.isAvailable()).thenReturn(true);
        when(this.redisAvailability.isAvailable()).thenReturn(true);
        ReflectionTestUtils.setField(this.controller, "chatService",
                providerOf(mock(ResilientChatService.class)));
        ReflectionTestUtils.setField(this.controller, "inputSanitizer", new InputSanitizer());

        this.mockMvc.perform(post("/api/ai/chat").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sessionId\":\"1001\",\"message\":\"\\u200B\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
    }

    @Test
    void confirmAndFrontendResultRejectBlankIdsBeforeStateReads() throws Exception {
        this.mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"runId\":\"   \",\"toolCallId\":\"c-1\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
        this.mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"runId\":\"r-1\",\"toolCallId\":\"   \",\"result\":\"ok\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));

        verifyNoInteractions(this.runStore);
    }

    @Test
    void cancelRejectsBlankClientRequestIdBeforeStateReads() throws Exception {
        this.mockMvc.perform(post("/api/ai/cancel/client-request").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sessionId\":\"1001\",\"clientRequestId\":\"   \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));

        verifyNoInteractions(this.runStore);
    }

    @Test
    void validSessionIdStillFollowsAvailabilityChain() throws Exception {
        when(this.availability.isAvailable()).thenReturn(true);

        this.mockMvc.perform(post("/api/ai/chat").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sessionId\":\"1001\",\"message\":\"你好\"}"))
                .andExpect(status().isServiceUnavailable());

        verify(this.availability).isAvailable();
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> providerOf(T bean) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(bean);
        return provider;
    }

    private AiController controller() {
        return new AiController(this.availability, providerOf((ResilientChatService) null),
                providerOf((ResumeService) null), providerOf((StartupResumeRunner) null), this.chatMemory,
                mock(ChatMemoryRepository.class), mock(SessionGate.class), mock(ConfirmGate.class), this.runStore,
                mock(RunRegistry.class), mock(CancellationRegistry.class), this.redisAvailability,
                mock(ThreadPoolTaskExecutor.class), new AiProperties(), mock(Environment.class),
                mock(com.example.configmgr.job.service.JobWatchdog.class));
    }
}
