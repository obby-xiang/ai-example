package com.example.configmgr.ai.session;

import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B4a：唯一用户活动入口。活动链只读 meta，不读取 turn 正文；due 使用 touch 返回的权威
 * {@code meta.expiresAt}；失败必须失败关闭。
 */
class SessionActivityServiceTest {

    private static final String CID = "conv-activity";

    private static final Instant NOW = Instant.parse("2026-12-14T00:00:00Z");

    private final ConversationFactStore facts = mock(ConversationFactStore.class);

    private final SessionDueIndex due = mock(SessionDueIndex.class);

    private final RedisSessionClock clock = new RedisSessionClock(() -> NOW.toEpochMilli());

    private SessionActivityService service;

    private ch.qos.logback.classic.Logger logger;

    private ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender;

    @BeforeEach
    void setUp() {
        this.service = new SessionActivityService(this.facts, this.due, this.clock);
        this.logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory
                .getLogger(SessionActivityService.class);
        this.appender = new ch.qos.logback.core.read.ListAppender<>();
        this.appender.start();
        this.logger.addAppender(this.appender);
    }

    @AfterEach
    void tearDown() {
        this.logger.detachAppender(this.appender);
    }

    @Test
    void renewedActivityMovesDueToAuthoritativeTouchDeadline() {
        Instant actual = NOW.plus(Duration.ofHours(30));
        when(this.facts.ownerAccess(CID, NOW)).thenReturn(ConversationFactStore.OwnerAccess.OWNED);
        when(this.facts.touchActivity(CID, NOW, NOW))
                .thenReturn(new ConversationFactStore.TouchResult(
                        ConversationFactStore.TouchOutcome.RENEWED, actual, true));

        SessionActivityService.ActivityOutcome outcome = this.service.recordUserActivity(CID, NOW);

        assertThat(outcome).isEqualTo(SessionActivityService.ActivityOutcome.RENEWED);
        verify(this.due).rescheduleForward(CID, actual);
        verify(this.facts, never()).load(anyString());
        assertThat(actual).isNotEqualTo(NOW.plus(Duration.ofHours(24)));
    }

    @Test
    void throttledTouchKeepsDueAndReportsThrottled() {
        Instant actual = NOW.plus(Duration.ofHours(2));
        when(this.facts.ownerAccess(CID, NOW)).thenReturn(ConversationFactStore.OwnerAccess.OWNED);
        when(this.facts.touchActivity(CID, NOW, NOW))
                .thenReturn(new ConversationFactStore.TouchResult(
                        ConversationFactStore.TouchOutcome.THROTTLED, actual, false));

        SessionActivityService.ActivityOutcome outcome = this.service.recordUserActivity(CID, NOW);

        assertThat(outcome).isEqualTo(SessionActivityService.ActivityOutcome.THROTTLED);
        verify(this.due, never()).rescheduleForward(anyString(), any(Instant.class));
        verify(this.facts, never()).load(anyString());
    }

    @Test
    void definitiveOwnerStatesNeverTouchOrReschedule() {
        when(this.facts.ownerAccess(CID, NOW)).thenReturn(ConversationFactStore.OwnerAccess.EXPIRED);
        assertThat(this.service.recordUserActivity(CID, NOW))
                .isEqualTo(SessionActivityService.ActivityOutcome.EXPIRED);
        when(this.facts.ownerAccess(CID, NOW)).thenReturn(ConversationFactStore.OwnerAccess.PURGING);
        assertThat(this.service.recordUserActivity(CID, NOW))
                .isEqualTo(SessionActivityService.ActivityOutcome.PURGING);
        when(this.facts.ownerAccess(CID, NOW)).thenReturn(ConversationFactStore.OwnerAccess.NOT_FOUND);
        assertThat(this.service.recordUserActivity(CID, NOW))
                .isEqualTo(SessionActivityService.ActivityOutcome.NOT_FOUND);

        verify(this.facts, never()).touchActivity(anyString(), any(Instant.class), any(Instant.class));
        verify(this.due, never()).rescheduleForward(anyString(), any(Instant.class));
    }

    @Test
    void touchDefinitiveStatesAreReturnedWithoutDueMove() {
        when(this.facts.ownerAccess(CID, NOW)).thenReturn(ConversationFactStore.OwnerAccess.OWNED);
        when(this.facts.touchActivity(CID, NOW, NOW))
                .thenReturn(new ConversationFactStore.TouchResult(
                        ConversationFactStore.TouchOutcome.EXPIRED, NOW, false));

        assertThat(this.service.recordUserActivity(CID, NOW))
                .isEqualTo(SessionActivityService.ActivityOutcome.EXPIRED);
        verify(this.due, never()).rescheduleForward(anyString(), any(Instant.class));
    }

    @Test
    void touchFailureIsObservableAndFailsClosedWithoutDueMove() {
        when(this.facts.ownerAccess(CID, NOW)).thenReturn(ConversationFactStore.OwnerAccess.OWNED);
        when(this.facts.touchActivity(CID, NOW, NOW))
                .thenThrow(new AiStateUnavailableException("touch failed"));

        assertThatThrownBy(() -> this.service.recordUserActivity(CID, NOW))
                .isInstanceOf(AiStateUnavailableException.class);

        verify(this.due, never()).rescheduleForward(anyString(), any(Instant.class));
        assertThat(this.appender.list).anySatisfy(event -> {
            assertThat(event.getLevel()).isEqualTo(ch.qos.logback.classic.Level.WARN);
            assertThat(event.getFormattedMessage()).contains("user activity renewal failed");
            assertThat(event.getThrowableProxy()).isNotNull();
        });
    }

    @Test
    void dueFailureIsObservableAndFailsClosed() {
        Instant actual = NOW.plus(Duration.ofHours(30));
        when(this.facts.ownerAccess(CID, NOW)).thenReturn(ConversationFactStore.OwnerAccess.OWNED);
        when(this.facts.touchActivity(CID, NOW, NOW))
                .thenReturn(new ConversationFactStore.TouchResult(
                        ConversationFactStore.TouchOutcome.RENEWED, actual, true));
        doThrow(new AiStateUnavailableException("due failed"))
                .when(this.due).rescheduleForward(eq(CID), eq(actual));

        assertThatThrownBy(() -> this.service.recordUserActivity(CID, NOW))
                .isInstanceOf(AiStateUnavailableException.class);

        assertThat(this.appender.list).anySatisfy(event -> {
            assertThat(event.getLevel()).isEqualTo(ch.qos.logback.classic.Level.WARN);
            assertThat(event.getFormattedMessage()).contains("user activity renewal failed");
            assertThat(event.getThrowableProxy()).isNotNull();
        });
    }

    @Test
    void emptyTouchDeadlineFailsClosedInsteadOfMovingDueToNull() {
        when(this.facts.ownerAccess(CID, NOW)).thenReturn(ConversationFactStore.OwnerAccess.OWNED);
        when(this.facts.touchActivity(CID, NOW, NOW))
                .thenReturn(new ConversationFactStore.TouchResult(
                        ConversationFactStore.TouchOutcome.RENEWED, null, true));

        assertThatThrownBy(() -> this.service.recordUserActivity(CID, NOW))
                .isInstanceOf(AiStateUnavailableException.class);
        verify(this.due, never()).rescheduleForward(anyString(), any(Instant.class));
    }

    @Test
    void touchFailureReleasesThrottleByToken() {
        when(this.facts.ownerAccess(CID, NOW)).thenReturn(ConversationFactStore.OwnerAccess.OWNED);
        when(this.facts.touchActivity(CID, NOW, NOW))
                .thenThrow(new ConversationFactStore.ActivityTouchException("touch failed",
                        new IllegalStateException("script"), "token-touch"));

        assertThatThrownBy(() -> this.service.recordUserActivity(CID, NOW))
                .isInstanceOf(AiStateUnavailableException.class);
        verify(this.facts).releaseActivityThrottle(CID, "token-touch");
    }

    @Test
    void dueFailureReleasesThrottleByToken() {
        Instant actual = NOW.plus(Duration.ofHours(30));
        when(this.facts.ownerAccess(CID, NOW)).thenReturn(ConversationFactStore.OwnerAccess.OWNED);
        when(this.facts.touchActivity(CID, NOW, NOW))
                .thenReturn(new ConversationFactStore.TouchResult(
                        ConversationFactStore.TouchOutcome.RENEWED, actual, true, "token-due", true));
        doThrow(new AiStateUnavailableException("due failed"))
                .when(this.due).rescheduleForward(eq(CID), eq(actual));

        assertThatThrownBy(() -> this.service.recordUserActivity(CID, NOW))
                .isInstanceOf(AiStateUnavailableException.class);
        verify(this.facts).releaseActivityThrottle(CID, "token-due");
    }

    @Test
    void releaseFailureKeepsOriginalDueExceptionAndWarns() {
        Instant actual = NOW.plus(Duration.ofHours(30));
        when(this.facts.ownerAccess(CID, NOW)).thenReturn(ConversationFactStore.OwnerAccess.OWNED);
        when(this.facts.touchActivity(CID, NOW, NOW))
                .thenReturn(new ConversationFactStore.TouchResult(
                        ConversationFactStore.TouchOutcome.RENEWED, actual, true, "token-release", true));
        AiStateUnavailableException dueFailure = new AiStateUnavailableException("due failed");
        doThrow(dueFailure).when(this.due).rescheduleForward(eq(CID), eq(actual));
        when(this.facts.releaseActivityThrottle(CID, "token-release"))
                .thenThrow(new AiStateUnavailableException("release null"));

        assertThatThrownBy(() -> this.service.recordUserActivity(CID, NOW))
                .satisfies(ex -> {
                    assertThat(ex.getCause()).isSameAs(dueFailure);
                    assertThat(ex.getCause().getSuppressed()).hasSize(1);
                });
        assertThat(this.appender.list).anySatisfy(event -> {
            assertThat(event.getLevel()).isEqualTo(ch.qos.logback.classic.Level.WARN);
            assertThat(event.getFormattedMessage()).contains("throttle release failed");
        });
    }

    @Test
    void throttledAfterExecutedScriptReconcilesDueWithAuthoritativeDeadline() {
        Instant actual = NOW.plus(Duration.ofHours(30));
        when(this.facts.ownerAccess(CID, NOW)).thenReturn(ConversationFactStore.OwnerAccess.OWNED);
        when(this.facts.touchActivity(CID, NOW, NOW))
                .thenReturn(new ConversationFactStore.TouchResult(
                        ConversationFactStore.TouchOutcome.THROTTLED, actual, false, "token-retry", true));

        assertThat(this.service.recordUserActivity(CID, NOW))
                .isEqualTo(SessionActivityService.ActivityOutcome.THROTTLED);
        verify(this.due).rescheduleForward(CID, actual);
        verify(this.facts, never()).releaseActivityThrottle(anyString(), anyString());
    }

    @Test
    void firstBatchAdvanceThenFailureRetryCompensatesDue() {
        Instant actual = NOW.plus(Duration.ofHours(30));
        when(this.facts.ownerAccess(CID, NOW)).thenReturn(ConversationFactStore.OwnerAccess.OWNED);
        when(this.facts.touchActivity(CID, NOW, NOW))
                .thenThrow(new ConversationFactStore.ActivityTouchException("second batch failed",
                        new IllegalStateException("partial"), "token-first"))
                .thenReturn(new ConversationFactStore.TouchResult(
                        ConversationFactStore.TouchOutcome.THROTTLED, actual, false, "token-second", true));

        assertThatThrownBy(() -> this.service.recordUserActivity(CID, NOW))
                .isInstanceOf(AiStateUnavailableException.class);
        verify(this.facts).releaseActivityThrottle(CID, "token-first");
        assertThat(this.service.recordUserActivity(CID, NOW))
                .isEqualTo(SessionActivityService.ActivityOutcome.THROTTLED);
        verify(this.due).rescheduleForward(CID, actual);
    }
}
