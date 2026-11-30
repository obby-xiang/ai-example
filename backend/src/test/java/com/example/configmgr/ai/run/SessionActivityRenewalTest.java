package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SessionActivityRenewalTest {

    @Test
    @SuppressWarnings("unchecked")
    void renewsExportDraftAndConfirmedKeysWithSessionActivity() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
        when(redis.opsForValue().setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);
        when(redis.opsForValue().get(anyString())).thenReturn(null);
        when(redis.opsForZSet().range(anyString(), anyLong(), anyLong())).thenReturn(Set.of());
        Cursor<String> emptySet = mock(Cursor.class);
        when(emptySet.hasNext()).thenReturn(false);
        when(redis.opsForSet().scan(anyString(), any(ScanOptions.class))).thenReturn(emptySet);
        Cursor<Map.Entry<Object, Object>> pending = mock(Cursor.class);
        when(pending.hasNext()).thenReturn(true, false);
        when(pending.next()).thenReturn(Map.entry("call-a", "{}"));
        when(redis.opsForHash().scan(anyString(), any(ScanOptions.class))).thenReturn(pending);
        List<String> renewedKeys = new ArrayList<>();
        when(redis.executePipelined(any(RedisCallback.class))).thenAnswer(invocation -> {
            RedisCallback<Object> callback = invocation.getArgument(0);
            RedisConnection connection = mock(RedisConnection.class);
            doAnswer(command -> {
                renewedKeys.add(new String(command.getArgument(0), StandardCharsets.UTF_8));
                return true;
            }).when(connection).pExpire(any(byte[].class), anyLong());
            int before = renewedKeys.size();
            callback.doInRedis(connection);
            return Collections.nCopies(renewedKeys.size() - before, Boolean.TRUE);
        });
        SessionActivityRenewal renewal = new SessionActivityRenewal(redis, new AiProperties());

        SessionActivityRenewal.Result result = renewal.renewActivity(1L, 101L, "sess-a", "run-a", "data-key");

        assertThat(result).isEqualTo(SessionActivityRenewal.Result.RENEWED);
        assertThat(renewedKeys).contains(
                "data-key",
                "ai:export:draft:{1:101:session:sess-a:run:run-a}",
                "ai:export:confirmed:{1:101:run:run-a:toolCall:call-a}");
    }

}
