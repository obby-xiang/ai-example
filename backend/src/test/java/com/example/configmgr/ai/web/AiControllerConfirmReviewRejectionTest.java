package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.gate.InputSanitizer;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.session.SessionGate;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.FrontendToolGuard;
import com.example.configmgr.common.RequestLocaleAdapter;
import com.example.configmgr.common.WebI18nConfig;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AiControllerConfirmReviewRejectionTest {

    private static final String RUN = "r-review-confirm";

    private static final String CALL = "c-start-review";

    private final ConfirmGate gate = mock(ConfirmGate.class);

    private final RunStore runStore = mock(RunStore.class);

    private final AiController controller = controller();

    private final MockMvc mockMvc = com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(this.controller)
            .setLocaleResolver(new WebI18nConfig().localeResolver())
            .addInterceptors(new RequestLocaleAdapter())
            .build();

    @Test
    void reviewSubmissionIsForwardedToConfirmGateAndSelfNominationMapsTo400() throws Exception {
        PendingToolCall pending = pending();
        when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
        when(this.gate.submitDecision(eq(RUN), eq(CALL), eq(true), isNull(), isNull(), isNull(),
                any(ReviewSubmission.class)))
                .thenReturn(rejected(pending, "REVIEWER_SELF_NOT_ALLOWED"));

        mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
                        .content(body()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("REVIEWER_SELF_NOT_ALLOWED"));

        verify(this.gate).submitDecision(eq(RUN), eq(CALL), eq(true), isNull(), isNull(), isNull(),
                org.mockito.ArgumentMatchers.argThat(submission -> submission != null
                        && "102".equals(submission.reviewerId())));
    }

    @Test
    void reviewStateAndStaleCodesMapToConflictInsteadOfPrecheckStale() throws Exception {
        PendingToolCall pending = pending();
        when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
        when(this.gate.submitDecision(eq(RUN), eq(CALL), eq(true), isNull(), isNull(), isNull(),
                any(ReviewSubmission.class)))
                .thenReturn(rejected(pending, "REVIEW_STATE_INVALID"))
                .thenReturn(rejected(pending, "REVIEW_IMPORT_STALE"));

        mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
                        .content(body()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_STATE_INVALID"));
        mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
                        .content(body()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_IMPORT_STALE"));
    }

    private static String body() {
        return "{\"runId\":\"" + RUN + "\",\"toolCallId\":\"" + CALL + "\",\"approved\":true,"
                + "\"reviewSubmission\":{\"reviewerId\":\"102\"}}";
    }

    private static PendingToolCall pending() {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(CALL);
        pending.setName(AiToolNames.START_REVIEW);
        pending.setType("function");
        pending.setArguments("{\"reviewerId\":\"102\"}");
        pending.setKind(PendingToolCall.KIND_CONFIRM);
        pending.setStatus(PendingToolCall.PENDING);
        return pending;
    }

    private static ConfirmGate.Submission rejected(PendingToolCall pending, String code) {
        FrontendToolGuard.Verdict verdict = new FrontendToolGuard.Verdict(false, code, "rejected",
                List.of("rejected"), List.of());
        return new ConfirmGate.Submission(ConfirmGate.Outcome.REJECTED, pending, false, verdict);
    }

    private AiController controller() {
        AiController built = new AiController(mock(AiAvailability.class), provider(), provider(), provider(),
                mock(ChatMemory.class), mock(SessionGate.class), this.gate, this.runStore, mock(RunRegistry.class),
                mock(CancellationRegistry.class), mock(RedisAvailability.class), mock(ThreadPoolTaskExecutor.class),
                new AiProperties(), mock(Environment.class),
                mock(com.example.configmgr.job.service.JobWatchdog.class));
        ReflectionTestUtils.setField(built, "inputSanitizer", new InputSanitizer());
        return built;
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider() {
        return mock(ObjectProvider.class);
    }
}
