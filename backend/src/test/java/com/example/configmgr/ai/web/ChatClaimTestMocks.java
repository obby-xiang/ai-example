package com.example.configmgr.ai.web;

import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.run.ClaimCoordinator;
import com.example.configmgr.ai.run.ClaimToken;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 旧 chat 控制器测试的 B3d 夹具：注入 B1 事实存储与会话 claim。
 */
final class ChatClaimTestMocks {

    static final ClaimToken TOKEN = new ClaimToken("test-owner", 1L, Instant.now().plusSeconds(60));

    private ChatClaimTestMocks() {
    }

    static void install(AiController controller) {
        install(controller, true);
    }

    static void install(AiController controller, boolean claimAvailable) {
        ConversationFactStore facts = mock(ConversationFactStore.class);
        ClaimCoordinator claims = mock(ClaimCoordinator.class);
        when(claims.tryClaim(any())).thenReturn(claimAvailable ? Optional.of(TOKEN) : Optional.empty());
        when(claims.release(anyString(), any())).thenReturn(true);
        ReflectionTestUtils.setField(controller, "conversationFactStore", facts);
        ReflectionTestUtils.setField(controller, "claimCoordinator", claims);
    }
}
