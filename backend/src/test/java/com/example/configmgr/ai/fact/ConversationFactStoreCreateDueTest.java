package com.example.configmgr.ai.fact;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.session.SessionDueIndex;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * create 生命周期必须接入 due 注册：即使没有后续 touch，会话也进入到期清理面；
 * expiresAt 取权威 meta，due 失败可观测且不回滚、不伪造 meta 结果。
 */
class ConversationFactStoreCreateDueTest {

    private static final String CID = "conv-create-due";

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-13T00:00:00Z"), ZoneOffset.UTC);

    private final FakeFactRedis fake = new FakeFactRedis();

    private ConversationFactStore store;

    private RequestContextUtils.SafeCloseable identity;

    private Logger logger;

    private ListAppender<ILoggingEvent> appender;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        this.store = new ConversationFactStore(this.fake.redis, new AiProperties(), CLOCK);
        this.logger = (Logger) LoggerFactory.getLogger(ConversationFactStore.class);
        this.appender = new ListAppender<>();
        this.appender.start();
        this.logger.addAppender(this.appender);
    }

    @AfterEach
    void tearDown() {
        this.logger.detachAppender(this.appender);
        this.identity.close();
    }

    @Test
    void createRegistersDueWithAuthoritativeMetaExpiresAtWithoutTouch() {
        Instant t0 = CLOCK.instant();
        this.store.create(CID, t0);

        long metaExpiresAt = Long.parseLong(
                this.fake.hash(ConversationFactStore.metaKey(CID)).get("expiresAt"));
        assertThat(this.fake.zsets.get(SessionDueIndex.DUE_KEY))
                .as("create 成功即进入 due，无需等待 touch")
                .isNotNull()
                .containsEntry(CID, (double) metaExpiresAt);
        assertThat(metaExpiresAt)
                .isEqualTo(t0.plus(Duration.ofHours(24)).toEpochMilli());
    }

    @Test
    void existingMetaCreateRegistersAuthoritativeMetaExpiresAtInsteadOfComputed() {
        Instant t0 = CLOCK.instant();
        this.store.create(CID, t0);
        long authoritative = t0.plus(Duration.ofHours(30)).toEpochMilli();
        this.fake.hash(ConversationFactStore.metaKey(CID)).put("expiresAt", String.valueOf(authoritative));

        this.store.create(CID, t0.plus(Duration.ofHours(5)));

        assertThat(this.fake.zsets.get(SessionDueIndex.DUE_KEY))
                .as("已有 meta 时 due 必须取权威 meta.expiresAt，而不是本次 create 的本地计算值")
                .isNotNull()
                .containsEntry(CID, (double) authoritative);
        assertThat(authoritative)
                .isNotEqualTo(t0.plus(Duration.ofHours(5)).plus(Duration.ofHours(24)).toEpochMilli());
    }

    @Test
    void dueRegisterFailureIsObservableAndDoesNotRollbackMeta() {
        this.fake.failDueRegister = true;

        assertThatThrownBy(() -> this.store.create(CID, CLOCK.instant()))
                .isInstanceOf(AiStateUnavailableException.class);

        assertThat(this.fake.exists(ConversationFactStore.metaKey(CID)))
                .as("due 失败不得回滚已写入的 meta").isTrue();
        assertThat(this.fake.hash(ConversationFactStore.metaKey(CID)).get("tenantId")).isEqualTo("1");
        assertThat(this.fake.commands).noneMatch(command -> command.startsWith("DEL "));
        assertThat(this.appender.list).anySatisfy(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.WARN);
            assertThat(event.getFormattedMessage()).contains("due register");
        });
    }

    @Test
    void createFailsClosedWhenAuthoritativeExpiresAtIsMissing() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        HashOperations<String, Object, Object> hashes = mock(HashOperations.class);
        when(redis.opsForHash()).thenReturn(hashes);
        when(hashes.get(ConversationFactStore.metaKey(CID), "expiresAt")).thenReturn(null);
        doReturn(1L).when(redis).execute(any(RedisScript.class), anyList(), any(Object[].class));
        ConversationFactStore mocked = new ConversationFactStore(redis, new AiProperties(), CLOCK);

        assertThatThrownBy(() -> mocked.create(CID, CLOCK.instant()))
                .isInstanceOf(AiStateUnavailableException.class);

        verify(redis, never()).delete(org.mockito.ArgumentMatchers.anyString());
    }
}
