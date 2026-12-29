package com.example.configmgr.ai.history;

import com.example.configmgr.ai.run.SessionActivityRenewal;
import com.example.configmgr.ai.session.AiConversationVersionException;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.ErrorCodes;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ConversationTranscriptStoreConversationVersionTest {

    private static final long TENANT = 1L;

    private static final long USER = 101L;

    private static final String SESSION = "1001";

    private static final Duration TTL = Duration.ofHours(26);

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> values = mock(ValueOperations.class);

    private final SessionActivityRenewal activityRenewal = mock(SessionActivityRenewal.class);

    private final ConversationTranscriptStore store = new ConversationTranscriptStore(this.redis, TTL);

    private void stubPageAndAnchor(String raw) {
        when(this.redis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenReturn(new ArrayList<>(List.of("7", "3", "0", "", "0")));
        when(this.redis.hasKey(anyString())).thenReturn(false);
        when(this.redis.opsForValue()).thenReturn(this.values);
        when(this.values.get(AiSessionService.keyFor(SESSION, TENANT, USER))).thenReturn(raw);
        this.store.setActivityRenewal(this.activityRenewal);
    }

    @Test
    void oldVersionReadPageKeepsProjectionAndSkipsActivityRenewal() {
        stubPageAndAnchor("{\"sessionId\":\"1001\",\"conversationVersion\":0}");

        ConversationTranscriptStore.ReadPage page = this.store.readPage(SESSION, TENANT, USER, null, 10);

        assertThat(page.revision()).isEqualTo(7L);
        assertThat(page.total()).isEqualTo(3L);
        assertThat(page.hasMore()).isFalse();
        verify(this.activityRenewal, never()).isActivityRenewed(
                any(Long.class), any(Long.class), anyString(), any(), anyString());
    }

    @Test
    void invalidVersionReadPageFailsInvalidWithZeroWrites() {
        stubPageAndAnchor("{\"sessionId\":\"1001\"}");

        assertThatThrownBy(() -> this.store.readPage(SESSION, TENANT, USER, null, 10))
                .isInstanceOfSatisfying(AiConversationVersionException.class, ex -> {
                    assertThat(ex.getCode()).isEqualTo(ErrorCodes.AI_CONVERSATION_VERSION_INVALID);
                    assertThat(ex.httpStatus().value()).isEqualTo(503);
                });
        verify(this.redis, never()).execute(any(RedisScript.class), anyList(), any(Object[].class));
        verify(this.activityRenewal, never()).isActivityRenewed(
                any(Long.class), any(Long.class), anyString(), any(), anyString());
    }

    @Test
    void unavailableVersionReadPageFailsRedisUnavailableWithZeroWrites() {
        stubPageAndAnchor(null);
        when(this.redis.hasKey(anyString())).thenThrow(new IllegalStateException("redis down"));

        assertThatThrownBy(() -> this.store.readPage(SESSION, TENANT, USER, null, 10))
                .isInstanceOf(AiStateUnavailableException.class);
        verify(this.redis, never()).execute(any(RedisScript.class), anyList(), any(Object[].class));
        verify(this.activityRenewal, never()).isActivityRenewed(
                any(Long.class), any(Long.class), anyString(), any(), anyString());
    }

    @Test
    void currentVersionReadPageRenewsActivity() {
        stubPageAndAnchor("{\"sessionId\":\"1001\",\"conversationVersion\":1}");

        this.store.readPage(SESSION, TENANT, USER, null, 10);

        verify(this.activityRenewal).isActivityRenewed(TENANT, USER, SESSION, null,
                ConversationTranscriptStore.dataKey(SESSION, TENANT, USER));
    }

    @Test
    void notFoundReadPageKeepsProjectionAndSkipsActivityRenewal() {
        stubPageAndAnchor(null);

        ConversationTranscriptStore.ReadPage page = this.store.readPage(SESSION, TENANT, USER, null, 10);

        assertThat(page.revision()).isEqualTo(7L);
        assertThat(page.total()).isEqualTo(3L);
        verify(this.activityRenewal, never()).isActivityRenewed(
                any(Long.class), any(Long.class), anyString(), any(), anyString());
    }

    @Test
    void invalidSessionIdReadPageFailsUnifiedValidation() {
        stubPageAndAnchor("{\"sessionId\":\"1001\",\"conversationVersion\":1}");

        assertThatThrownBy(() -> this.store.readPage("not-a-number", TENANT, USER, null, 10))
                .isInstanceOf(CodedIllegalArgumentException.class);
    }

}
