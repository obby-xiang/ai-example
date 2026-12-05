package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.context.ContextStateStore;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.session.SessionGate;
import com.example.configmgr.job.service.JobWatchdog;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 压缩事件排序：有效 {@code atMs} 精确升序，非法/缺失时间排最后（nullsLast），不折成 0。
 *
 * <p>判据在 {@code /history} 的 {@code events[]}：客户端按这个顺序插入压缩节点；若把 {@code "abc"}
 * 或 {@code 1.9} 折成 0，它们会排到所有真实时间之前，历史恢复时压缩事实的位置就错了。
 */
class AiControllerCompactionOrderTest {

    private static final String SESSION = "1001";

    @Test
    void compactionEventsSortByExactAtMsAndPutInvalidTimesLast() {
        ContextStateStore store = mock(ContextStateStore.class);
        when(store.events(SESSION)).thenReturn(List.of(
                event("e-null", null),
                event("e-fraction", 1.9d),
                event("e-text", "not-a-time"),
                event("e-late", "200"),
                event("e-early", 100L),
                event("e-overflow", new BigInteger("18446744073709551621")),
                event("e-big2", 9007199254740995L),
                event("e-big1", 9007199254740993L)));
        AiController controller = controller();
        ReflectionTestUtils.setField(controller, "contextStateStore", store);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> sorted = ReflectionTestUtils.invokeMethod(
                controller, "historyCompactionEvents", SESSION);

        assertThat(sorted).extracting(item -> item.get("eventId"))
                .containsExactly("e-early", "e-late", "e-big1", "e-big2",
                        "e-fraction", "e-null", "e-overflow", "e-text");
    }

    private static Map<String, Object> event(String eventId, Object atMs) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("eventId", eventId);
        event.put("runId", "run-1");
        event.put("atMs", atMs);
        event.put("anchorToolCallId", null);
        return event;
    }

    private static AiController controller() {
        return new AiController(mock(AiAvailability.class), provider(), provider(), provider(),
                mock(ChatMemory.class), mock(ChatMemoryRepository.class), mock(SessionGate.class),
                mock(ConfirmGate.class), mock(RunStore.class), mock(RunRegistry.class),
                mock(CancellationRegistry.class), mock(RedisAvailability.class),
                mock(ThreadPoolTaskExecutor.class), new AiProperties(), mock(Environment.class),
                mock(JobWatchdog.class));
    }

    private static <T> ObjectProvider<T> provider() {
        @SuppressWarnings("unchecked")
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        return provider;
    }
}
