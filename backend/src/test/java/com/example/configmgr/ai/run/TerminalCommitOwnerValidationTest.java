package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class TerminalCommitOwnerValidationTest {

    private static final String CID = "conv-owner-validation";

    private static final String RUN = TestRunIds.of(CID, "owner-validation");

    private static final Instant NOW = Instant.parse("2026-12-14T10:00:00Z");

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

    private final TerminalCommit terminalCommit = new TerminalCommit(this.redis,
            Clock.fixed(NOW, ZoneOffset.UTC));

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void beginFinalizingRejectsBlankClaimOwnerOrRunLeaseOwnerBeforeRedis() {
        assertThatThrownBy(() -> this.terminalCommit.beginFinalizing(CID, RUN, 1L, 11L, " ", "owner",
                "terminal-owner", "DONE", 1L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> this.terminalCommit.beginFinalizing(CID, RUN, 1L, 11L, "claim-owner", " ",
                "terminal-owner", "DONE", 1L)).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(this.redis);
    }

    @Test
    void commitRejectsBlankClaimOwnerOrRunLeaseOwnerBeforeRedis() {
        TerminalCommitCommand missingClaim = commandWithOwners("", "lease-owner");
        TerminalCommitCommand missingLease = commandWithOwners("claim-owner", "");
        assertThatThrownBy(() -> this.terminalCommit.commit(missingClaim))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> this.terminalCommit.commit(missingLease))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(this.redis);
    }

    @Test
    @SuppressWarnings("unchecked")
    void attemptAndCommitScriptsValidateFullClaimAndLeaseOwnerTokensInsteadOfFenceOnly() {
        RedisScript<Object> attempt = (RedisScript<Object>) ReflectionTestUtils.getField(TerminalCommit.class,
                "ATTEMPT_SCRIPT");
        RedisScript<Object> commit = (RedisScript<Object>) ReflectionTestUtils.getField(TerminalCommit.class,
                "COMMIT_SCRIPT");
        assertThat(attempt.getScriptAsString())
                .contains("claimVal ~= ARGV[9] .. '|' .. ARGV[14]")
                .contains("lease ~= ARGV[8] .. '|' .. ARGV[15]");
        assertThat(commit.getScriptAsString())
                .contains("claimVal ~= ARGV[9] .. '|' .. ARGV[26]")
                .contains("lease ~= ARGV[8] .. '|' .. ARGV[27]")
                .contains("'claimOwnerToken') ~= ARGV[26]")
                .contains("'runLeaseOwner') ~= ARGV[27]");
    }

    private TerminalCommitCommand commandWithOwners(String claimOwnerToken, String runLeaseOwner) {
        TurnFact finalTurn = new TurnFact("turn-owner", 0L, 1L, "req-owner", NOW, "FINAL", List.of());
        ConversationViewSnapshot snapshot = new ConversationViewSnapshot(CID, 1L, 1L, null, "IDLE",
                List.of(), List.of(), false);
        return new TerminalCommitCommand(CID, RUN, 1L, 11L, claimOwnerToken, runLeaseOwner, "DONE",
                "terminal-owner", 1L, 1L, 0L, 1L, finalTurn, List.of(), snapshot,
                Map.of("outcome", "DONE"));
    }
}
