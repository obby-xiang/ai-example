package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.FrameStore;
import com.example.configmgr.ai.run.ResumeService;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.TestRunIds;
import com.example.configmgr.ai.session.SessionGate;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Map;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 归档首帧 seq 的读取口径：{@code AiJsonUtils.OBJECT_MAPPER} 的 Long 契约是十进制字符串，
 * {@code archiveFirstSeq} 不能只认 {@code Number}。
 */
class AiControllerArchiveSeqTest {

    private static final String CID = "conv-archive-seq";

    private static final String RUN_ID = TestRunIds.of(CID, "archive-seq");

    @Test
    void stringifiedSeqIsRecoveredAsArchiveFirstSeq() throws Exception {
        ResumeService resumeService = mock(ResumeService.class);
        when(resumeService.describe(RUN_ID)).thenReturn(Map.<String, Object>of("exists", true));
        @SuppressWarnings("unchecked")
        ObjectProvider<ResumeService> resumeProvider = mock(ObjectProvider.class);
        when(resumeProvider.getIfAvailable()).thenReturn(resumeService);

        FrameStore frameStore = mock(FrameStore.class);
        when(frameStore.readFromWithStatus(RUN_ID, 0L, 1))
                .thenReturn(new FrameStore.ReadResult(List.of(Map.of("seq", "42")), false, false, 0L, 0L));

        RunStore runStore = mock(RunStore.class);
        when(runStore.get(RUN_ID)).thenReturn(ownedSnapshot());

        AiController controller = new AiController(mock(AiAvailability.class), provider(), resumeProvider, provider(),
                mock(ChatMemory.class), mock(ChatMemoryRepository.class), mock(SessionGate.class),
                mock(ConfirmGate.class), runStore, mock(RunRegistry.class),
                mock(CancellationRegistry.class), mock(RedisAvailability.class),
                mock(ThreadPoolTaskExecutor.class), new AiProperties(), mock(Environment.class),
                mock(com.example.configmgr.job.service.JobWatchdog.class));
        ReflectionTestUtils.setField(controller, "frameStore", frameStore);

        MockMvc mvc = com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(controller).build();
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            mvc.perform(get("/api/ai/runs/{runId}", RUN_ID))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.archiveFirstSeq").value(42));
        }
    }

    private static RunSnapshot ownedSnapshot() {
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(RUN_ID);
        snapshot.setSessionId(CID);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setStatus(RunSnapshot.RUNNING);
        return snapshot;
    }

    private static <T> ObjectProvider<T> provider() {
        return mock(ObjectProvider.class);
    }
}
