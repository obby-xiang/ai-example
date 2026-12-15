package com.example.configmgr.ai.kb;

import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * {@link RedisKbCacheStore} 的脚本契约（不连真 Redis）：
 * TTL 只能经 ARGV 传入、取号与续期必须在同一个脚本内完成。
 */
class RedisKbCacheStoreScriptTest {

    private static final String EXPECTED_TTL_MILLIS = "1800000";

    @Test
    void ttlScriptsNeverHardcodeExpiryAndIncrExpiresInTheSameScript() {
        for (String field : List.of("PUT_HASH_IF_LEASE_AND_GENERATION_AT_MOST",
                "PUT_HASH_IF_GENERATION_AT_MOST", "PUT_INDEX_FIELDS_IF_GENERATION_AT_MOST",
                "PUT_FIELD_IF_PRESENT_AND_GENERATION_AT_MOST")) {
            String script = script(field).getScriptAsString();
            assertThat(script).as(field + " 的 TTL 必须由 ARGV 传入")
                    .doesNotContain(EXPECTED_TTL_MILLIS)
                    .contains("ARGV[#ARGV]");
        }
        String incr = script("INCR_AND_EXPIRE").getScriptAsString();
        assertThat(incr).as("取号与 PEXPIRE 同脚本，避免两步之间中断留下永久键")
                .contains("INCR")
                .contains("PEXPIRE")
                .contains("ARGV[1]")
                .doesNotContain(EXPECTED_TTL_MILLIS);
    }

    @Test
    void incrRenewsTtlInTheSameRedisCall() {
        List<RedisCall> calls = new ArrayList<>();
        StringRedisTemplate redis = recordingRedis(calls);
        RedisKbCacheStore store = new RedisKbCacheStore(redis);

        assertThat(store.incr(KbCache.generationKey(1L))).isEqualTo(1L);

        assertThat(calls).hasSize(1);
        assertThat(calls.get(0).script()).contains("KB_CACHE_INCR_AND_EXPIRE");
        assertThat(calls.get(0).arguments()).containsExactly(EXPECTED_TTL_MILLIS);
        verify(redis, never()).opsForValue();
    }

    @Test
    void generationGuardedWritePassesTtlAsTheLastArgument() {
        List<RedisCall> calls = new ArrayList<>();
        StringRedisTemplate redis = recordingRedis(calls);
        RedisKbCacheStore store = new RedisKbCacheStore(redis);

        assertThat(store.hashPutAllIfGenerationAtMost("kb:cache:doc:a", "generation", 7L,
                Map.of("content", "c", "generation", "7"))).isTrue();

        assertThat(calls).hasSize(1);
        assertThat(calls.get(0).script()).contains("KB_CACHE_PUT_HASH_IF_GENERATION_AT_MOST");
        assertThat(calls.get(0).arguments())
                .endsWith(EXPECTED_TTL_MILLIS)
                .startsWith("generation", "7");
    }

    private static StringRedisTemplate recordingRedis(List<RedisCall> calls) {
        return mock(StringRedisTemplate.class, invocation -> {
            if ("execute".equals(invocation.getMethod().getName())) {
                Object[] raw = invocation.getArguments();
                String script = ((RedisScript<?>) raw[0]).getScriptAsString();
                calls.add(new RedisCall(script, varargsOf(raw)));
                return 1L;
            }
            return Answers.RETURNS_DEFAULTS.answer(invocation);
        });
    }

    /** 兼容 Mockito 对 varargs 的两种暴露方式：打包成数组或展开为尾部参数。 */
    private static Object[] varargsOf(Object[] raw) {
        Object last = raw[raw.length - 1];
        if (last instanceof Object[] packed) {
            return Arrays.copyOf(packed, packed.length);
        }
        return Arrays.copyOfRange(raw, 2, raw.length);
    }

    private static RedisScript<?> script(String field) {
        RedisScript<?> script = (RedisScript<?>) ReflectionTestUtils.getField(RedisKbCacheStore.class, field);
        assertThat(script).as(field).isNotNull();
        return script;
    }

    private record RedisCall(String script, Object[] arguments) {
    }
}
