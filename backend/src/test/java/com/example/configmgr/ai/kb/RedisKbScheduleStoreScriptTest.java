package com.example.configmgr.ai.kb;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link RedisKbScheduleStore} 脚本契约（不连真实 Redis）：裸 active 不写字段、TTL 只增不减。
 */
class RedisKbScheduleStoreScriptTest {

    @Test
    void touchLastRefreshRequiresPositiveActiveTtlBeforeWritingAndOnlyExtendsHashTtl() {
        String script = script("TOUCH_LAST_REFRESH").getScriptAsString();
        int guard = script.indexOf("ttl <= 0");
        int hset = script.indexOf("redis.call('HSET'");
        assertThat(guard).isGreaterThanOrEqualTo(0);
        assertThat(hset).isGreaterThan(guard);
        assertThat(script)
                .contains("local ttl = redis.call('PTTL', KEYS[1])")
                .contains("local current = redis.call('PTTL', KEYS[2])")
                .contains("if (not current) or current < ttl then");
    }

    @Test
    void registerActivityOnlyExtendsLastRefreshTtlWhenShorter() {
        String script = script("REGISTER_ACTIVITY").getScriptAsString();
        assertThat(script)
                .contains("if redis.call('EXISTS', KEYS[3]) == 1 then")
                .contains("local current = redis.call('PTTL', KEYS[3])")
                .contains("if (not current) or current < tonumber(ARGV[3]) then");
    }

    private static RedisScript<?> script(String field) {
        RedisScript<?> script = (RedisScript<?>) ReflectionTestUtils.getField(RedisKbScheduleStore.class, field);
        assertThat(script).as(field).isNotNull();
        return script;
    }
}
