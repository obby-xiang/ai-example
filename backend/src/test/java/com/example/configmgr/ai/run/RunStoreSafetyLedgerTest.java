package com.example.configmgr.ai.run;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RunStoreSafetyLedgerTest {

    private static final long TENANT = 1L;

    private static final long USER = 101L;

    private static final String SESSION = "sess-safety";

    private static final String KEY = "ai:safety:1:101:sess-safety";

    /**
     * 安全台账写入必须是单键原子脚本：LPUSH + LTRIM 20 + PEXPIRE 同一次执行。
     *
     * <p>第一次调用模拟"服务端已执行、回包丢失"：列表与 TTL 都已在服务端成立，客户端只看到异常；
     * 第二次调用模拟"脚本执行前失败"：服务端状态不变。两种情况都只 WARN，不得伪成功，
     * 也不得回退到会留下无 TTL 新键的分步命令。
     */
    @Test
    void appendSafetyEventRunsOneAtomicScriptAndKeepsTtlWhenTheReplyIsLost() throws Exception {
        StringRedisTemplate template = mock(StringRedisTemplate.class);
        AiProperties properties = new AiProperties();
        List<String> serverList = new ArrayList<>();
        AtomicLong serverTtlMs = new AtomicLong(-1L);
        AtomicInteger scriptCalls = new AtomicInteger();
        AtomicInteger callsToExecute = new AtomicInteger(1);
        AtomicReference<String> scriptBody = new AtomicReference<>();
        AtomicReference<List<?>> scriptKeys = new AtomicReference<>();
        AtomicReference<Object[]> firstArgs = new AtomicReference<>();
        when(template.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenAnswer(invocation -> {
            Object[] raw = invocation.getArguments();
            RedisScript<?> script = (RedisScript<?>) raw[0];
            List<?> keys = (List<?>) raw[1];
            Object[] args = new Object[raw.length - 2];
            System.arraycopy(raw, 2, args, 0, args.length);
            int call = scriptCalls.incrementAndGet();
            scriptBody.set(script.getScriptAsString());
            scriptKeys.set(keys);
            if (call == 1) {
                firstArgs.set(args);
            }
            if (callsToExecute.getAndDecrement() <= 0) {
                throw new RedisConnectionFailureException("redis unavailable before script execution");
            }
            serverList.add(0, String.valueOf(args[0]));
            int max = Integer.parseInt(String.valueOf(args[1]));
            while (serverList.size() > max) {
                serverList.remove(serverList.size() - 1);
            }
            serverTtlMs.set(Long.parseLong(String.valueOf(args[2])));
            throw new RedisConnectionFailureException("reply lost after the script executed");
        });
        RunStore store = new RunStore(template, properties);
        Logger logger = (Logger) LoggerFactory.getLogger(RunStore.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT, USER)) {
            store.appendSafetyEvent(SESSION, Map.of("ruleId", "rule-a"));
            assertThat(serverList).as("回包丢失时服务端已写入的列表保留").hasSize(1);
            assertThat(AiJsonUtils.OBJECT_MAPPER.readTree(serverList.getFirst()).path("ruleId").asText())
                    .isEqualTo("rule-a");
            assertThat(serverTtlMs.get()).as("列表写入与 TTL 在同一次脚本里成立")
                    .isEqualTo(properties.getEffectiveSessionContentTtl().toMillis());
            store.appendSafetyEvent(SESSION, Map.of("ruleId", "rule-b"));
        } finally {
            logger.detachAppender(appender);
        }
        assertThat(scriptCalls.get()).as("两次调用都只走同一个单键脚本").isEqualTo(2);
        assertThat(scriptBody.get()).contains("LPUSH").contains("LTRIM").contains("PEXPIRE");
        assertThat(scriptKeys.get()).hasSize(1);
        assertThat(String.valueOf(scriptKeys.get().getFirst())).isEqualTo(KEY);
        assertThat(String.valueOf(firstArgs.get()[0])).contains("\"ruleId\":\"rule-a\"");
        assertThat(String.valueOf(firstArgs.get()[1])).isEqualTo("20");
        assertThat(Long.parseLong(String.valueOf(firstArgs.get()[2])))
                .isEqualTo(properties.getEffectiveSessionContentTtl().toMillis());
        assertThat(serverList).as("执行前失败不改变服务端状态").hasSize(1);
        assertThat(appender.list).anySatisfy(logged -> {
            assertThat(logged.getLevel()).isEqualTo(Level.WARN);
            assertThat(logged.getFormattedMessage()).contains("safety ledger append failed");
        });
        verify(template, never()).opsForList();
        verify(template, never()).expire(anyString(), any(Duration.class));
    }
}
