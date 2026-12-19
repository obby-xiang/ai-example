package com.example.configmgr.ai.session;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.run.SessionActivityRenewal;
import com.example.configmgr.common.CodedIllegalArgumentException;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.support.ServletRequestHandledEvent;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 会话号边界：只有正十进制 {@code long} 字符串可以进入会话服务。
 *
 * <p>非法号（空白、花括号/冒号等键形注入、非数字、0、负数、long 越界）必须在任何 Redis
 * 写入之前失败；后端发号生成的合法十进制字符串不受影响。
 */
class AiSessionIdBoundaryTest {

    private final PurgeFakeRedis fake = new PurgeFakeRedis();

    private final AiSessionService sessions = new AiSessionService(this.fake.redis, new AiProperties());

    @Test
    void acceptsOnlyPositiveDecimalLongStrings() {
        List<String> valid = List.of("1", "1700000000000", "9223372036854775807", "1731234567890123456");
        for (String value : valid) {
            assertThat(AiSessionService.isValidSessionId(value)).as("合法号 %s", value).isTrue();
            assertThat(AiSessionService.requireValidSessionId(value)).isEqualTo(value);
        }

        List<String> invalid = List.of(
                "", " ", "  1 ", "{}", "{1}", "1:2", "abc", "1.0", "+1", "-1", "0", "01",
                "9223372036854775808", "1e3", "１");
        for (String value : invalid) {
            assertThat(AiSessionService.isValidSessionId(value)).as("非法号 %s", value).isFalse();
            assertThatThrownBy(() -> AiSessionService.requireValidSessionId(value))
                    .as("非法号 %s 必须 400", value)
                    .isInstanceOf(CodedIllegalArgumentException.class);
        }
        assertThat(AiSessionService.isValidSessionId(null)).isFalse();
    }

    @Test
    void serviceRejectsInvalidSessionIdBeforeAnyRedisWrite() {
        assertThatThrownBy(() -> this.sessions.register("{}", 1L, 101L))
                .isInstanceOf(CodedIllegalArgumentException.class);
        assertThatThrownBy(() -> this.sessions.register("1:2", 1L, 101L))
                .isInstanceOf(CodedIllegalArgumentException.class);

        assertThat(this.fake.strings).as("非法号不得写会话记录").isEmpty();
        assertThat(this.fake.ttls).as("非法号不得写 TTL").isEmpty();
        assertThat(this.fake.deleted).as("非法号不得触发任何键操作").isEmpty();
    }

    @Test
    void requestCompletionListenerSkipsInvalidSessionIdBeforeRenewal() {
        SessionActivityRenewal renewal = mock(SessionActivityRenewal.class);
        ReflectionTestUtils.setField(this.sessions, "activityRenewal", renewal);
        ServletRequestHandledEvent event = mock(ServletRequestHandledEvent.class);
        when(event.getMethod()).thenReturn("GET");
        when(event.getFailureCause()).thenReturn(null);
        when(event.getStatusCode()).thenReturn(200);
        when(event.getRequestUrl()).thenReturn("/api/ai/history/%7B%7D");
        when(event.getSource()).thenReturn(null);

        this.sessions.onUserSessionRead(event);

        verifyNoInteractions(renewal);
        assertThat(this.fake.strings).as("非法号不得触发任何 Redis 读写").isEmpty();
        assertThat(this.fake.ttls).isEmpty();
    }

    @Test
    void backendIssuedPositiveLongIsRegistered() {
        assertThat(this.sessions.register("1731234567890123456", 1L, 101L))
                .isEqualTo(AiSessionService.Registration.CREATED);
        assertThat(this.fake.strings).containsKey(
                AiSessionService.keyFor("1731234567890123456", 1L, 101L));
    }
}
