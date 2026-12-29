package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.session.AiSessionPurgeService;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 包装身份字段（RunSnapshot.tenantId/userId 为 Long）比较不得拆箱触发 NPE：
 * 三处身份判据必须按 Objects.equals/ObjectUtils.notEqual 值语义给出结果。
 */
class WrapperIdentityComparisonNullSafetyTest {

    private static final long TENANT = 1001L;

    private static final long USER = 1002L;

    @Test
    void sessionPurgeIdentityComparisonToleratesNullSnapshotIdentity() throws Exception {
        RunSnapshot nullTenant = snapshot(RunSnapshot.DONE, null, USER);
        RunSnapshot nullUser = snapshot(RunSnapshot.DONE, TENANT, null);
        RunSnapshot same = snapshot(RunSnapshot.DONE, TENANT, USER);
        RunSnapshot other = snapshot(RunSnapshot.DONE, 2001L, USER);

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT, USER)) {
            assertThat(invokeAiSessionPurgeIdentity(nullTenant)).as("snapshot tenantId=null 不 NPE 且不归属").isFalse();
            assertThat(invokeAiSessionPurgeIdentity(nullUser)).as("snapshot userId=null 不 NPE 且不归属").isFalse();
            assertThat(invokeAiSessionPurgeIdentity(same)).as("同租户同用户按值相等归属").isTrue();
            assertThat(invokeAiSessionPurgeIdentity(other)).as("不同租户不归属").isFalse();
        }
    }

    @Test
    void resilientTerminalRecoveryIdentityToleratesNullSnapshotIdentity() throws Exception {
        ResilientChatService service = new ResilientChatService(mock(AiProviderRegistry.class),
                mock(ChatMemory.class), new MessageJsonCodec(), mock(RunStore.class), mock(RunRegistry.class),
                mock(ToolRegistry.class), mock(ContextBuilder.class), mock(AiSessionService.class),
                new AiProperties(), mock(CancellationRegistry.class), mock(ToolActivityBeacon.class), null);
        RunSnapshot nullTenant = snapshot(RunSnapshot.DONE, null, USER);
        RunSnapshot nullUser = snapshot(RunSnapshot.DONE, TENANT, null);
        RunSnapshot same = snapshot(RunSnapshot.DONE, TENANT, USER);
        RunSnapshot other = snapshot(RunSnapshot.DONE, TENANT, 2002L);

        assertThat(invokeTerminalRecoveryIdentity(service, same)).as("无上下文身份时不匹配").isFalse();
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT, USER)) {
            assertThat(invokeTerminalRecoveryIdentity(service, nullTenant)).as("tenantId=null 不 NPE 且不匹配").isFalse();
            assertThat(invokeTerminalRecoveryIdentity(service, nullUser)).as("userId=null 不 NPE 且不匹配").isFalse();
            assertThat(invokeTerminalRecoveryIdentity(service, same)).as("同身份按值匹配").isTrue();
            assertThat(invokeTerminalRecoveryIdentity(service, other)).as("不同用户不匹配").isFalse();
        }
    }

    @Test
    void resumeCrossIdentityComparisonToleratesNullSnapshotIdentity() throws Exception {
        ResumeService service = new ResumeService(mock(RunStore.class), mock(RunRegistry.class),
                new MessageJsonCodec(), null, null, null, new AiProperties(), mock(CancellationRegistry.class), null);
        RunSnapshot nullTenant = snapshot(RunSnapshot.DONE, null, USER);
        RunSnapshot nullUser = snapshot(RunSnapshot.DONE, TENANT, null);
        RunSnapshot same = snapshot(RunSnapshot.DONE, TENANT, USER);
        RunSnapshot other = snapshot(RunSnapshot.DONE, 2001L, USER);
        RunSnapshot notDone = snapshot(RunSnapshot.RUNNING, null, null);

        assertThat(invokeCrossIdentity(service, nullTenant)).as("无上下文身份时不算跨身份").isFalse();
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT, USER)) {
            assertThat(invokeCrossIdentity(service, nullTenant)).as("tenantId=null 不 NPE 且按不等判跨身份").isTrue();
            assertThat(invokeCrossIdentity(service, nullUser)).as("userId=null 不 NPE 且按不等判跨身份").isTrue();
            assertThat(invokeCrossIdentity(service, same)).as("同身份 DONE 非跨身份").isFalse();
            assertThat(invokeCrossIdentity(service, other)).as("不同身份 DONE 判跨身份").isTrue();
            assertThat(invokeCrossIdentity(service, notDone)).as("非 DONE 不参与跨身份判据").isFalse();
        }
    }

    private static RunSnapshot snapshot(String status, Long tenantId, Long userId) {
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setStatus(status);
        snapshot.setTenantId(tenantId);
        snapshot.setUserId(userId);
        return snapshot;
    }

    private static boolean invokeAiSessionPurgeIdentity(RunSnapshot snapshot) throws Exception {
        return (Boolean) invokePrivate(null, AiSessionPurgeService.class, "isBelongsToCurrentIdentity",
                new Class<?>[]{RunSnapshot.class}, snapshot);
    }

    private static boolean invokeTerminalRecoveryIdentity(ResilientChatService service, RunSnapshot snapshot)
            throws Exception {
        return (Boolean) invokePrivate(service, ResilientChatService.class, "hasTerminalRecoveryIdentity",
                new Class<?>[]{RunSnapshot.class}, snapshot);
    }

    private static boolean invokeCrossIdentity(ResumeService service, RunSnapshot snapshot) throws Exception {
        return (Boolean) invokePrivate(service, ResumeService.class, "isCrossIdentityTerminalRecovery",
                new Class<?>[]{RunSnapshot.class}, snapshot);
    }

    private static Object invokePrivate(Object target, Class<?> owner, String name, Class<?>[] parameterTypes,
                                        Object... args) throws Exception {
        Method method = owner.getDeclaredMethod(name, parameterTypes);
        method.setAccessible(true);
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw ex;
        }
    }
}
