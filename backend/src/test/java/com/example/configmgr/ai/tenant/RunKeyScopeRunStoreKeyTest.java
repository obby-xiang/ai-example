package com.example.configmgr.ai.tenant;

import com.example.configmgr.ai.run.AiTaskCreationStore;
import com.example.configmgr.ai.run.RunStore;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * RunStore 新键形 {@code prefix{tenantId:userId}:run:<runId>} 与旧 RunKeyScope 能力并存。
 *
 * <p>旧 {@code {<tenantId>:<userId>:run:<runId>}} 仍供 RecoveryWorkStore/LocalRunKey 等无关模块使用；
 * 只有 RunStore.runScopedKey 与 AiTaskCreationStore.runSlotKey 走新键形。
 */
class RunKeyScopeRunStoreKeyTest {

    @Test
    void tenantUserScopedBuildsRunStoreShapeAndKeepsOldShapeUnchanged() {
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            assertThat(RunKeyScope.tenantUserScoped("ai:run:", "run-4"))
                    .isEqualTo("ai:run:{1:101}:run:run-4");
            assertThat(RunKeyScope.tenantUserScoped("ai:run:", 1L, 101L, "run-4"))
                    .isEqualTo("ai:run:{1:101}:run:run-4");
            assertThat(RunKeyScope.tenantUserScoped("ai:run:", new TenantUser(2L, 202L), "run-4"))
                    .isEqualTo("ai:run:{2:202}:run:run-4");
            assertThat(RunStore.runScopedKey("ai:run:", "run-4")).isEqualTo("ai:run:{1:101}:run:run-4");
            assertThat(RunStore.runScopedKey("ai:run:", 2L, 202L, "run-4"))
                    .isEqualTo("ai:run:{2:202}:run:run-4");
            assertThat(AiTaskCreationStore.runSlotKey("r1")).isEqualTo("ai:task:create:{1:101}:run:r1");
        }
        assertThat(RunKeyScope.tenantUserScoped("ai:run:", -5L, -7L, "run-2"))
                .isEqualTo("ai:run:{-5:-7}:run:run-2");

        assertThat(RunKeyScope.tag(1L, 101L, "run-4")).isEqualTo("{1:101:run:run-4}");
        assertThat(RunKeyScope.scoped("ai:recovery:work:", 1L, 101L, "run-4"))
                .isEqualTo("ai:recovery:work:{1:101:run:run-4}");
    }

    @Test
    void tenantUserScopedRequiresSafeRunIdAndIdentity() {
        assertThatThrownBy(() -> RunKeyScope.tenantUserScoped("ai:run:", 1L, 101L, " "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RunKeyScope.tenantUserScoped("ai:run:", 1L, 101L, "bad{run"))
                .isInstanceOf(IllegalArgumentException.class);
        try (RunContextScope.Scope ignored = RunContextScope.denied()) {
            assertThatThrownBy(() -> RunKeyScope.tenantUserScoped("ai:run:", "run-1"))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void parseTenantUserScopedKeyRecoversIdentityAndRunIdOnlyFromNewShape() {
        RunKeyScope.RunRef ref = RunKeyScope.parseTenantUserScopedKey("ai:lease:run:",
                "ai:lease:run:{1:101}:run:abc:run:def");
        assertThat(ref).isNotNull();
        assertThat(ref.tenantId()).isEqualTo(1L);
        assertThat(ref.userId()).isEqualTo(101L);
        assertThat(ref.runId()).isEqualTo("abc:run:def");
        assertThat(RunStore.runRefFromLeaseKey("ai:lease:run:{-5:-7}:run:run-neg"))
                .isEqualTo(new RunKeyScope.RunRef(-5L, -7L, "run-neg"));
        assertThat(RunStore.runIdFromLeaseKey("ai:lease:run:{1:101}:run:rid")).isEqualTo("rid");

        assertThat(RunKeyScope.parseTenantUserScopedKey("ai:lease:run:", "ai:lease:run:{1:101:run:rid}"))
                .as("旧 identity+runId tag 不是新键形").isNull();
        assertThat(RunKeyScope.parseTenantUserScopedKey("ai:lease:run:", "ai:lease:run:{run:rid}")).isNull();
        assertThat(RunKeyScope.parseTenantUserScopedKey("ai:lease:run:", "ai:lease:run:rid")).isNull();
        assertThat(RunKeyScope.parseTenantUserScopedKey("ai:run:", "ai:lease:run:{1:101}:run:rid")).isNull();
        assertThat(RunKeyScope.parseTenantUserScopedKey("ai:lease:run:", "ai:lease:run:{1:2:3}:run:rid")).isNull();
        assertThat(RunKeyScope.parseTenantUserScopedKey("ai:lease:run:", "ai:lease:run:{1:101}:rid")).isNull();
        assertThat(RunKeyScope.parseTenantUserScopedKey("ai:lease:run:", "ai:lease:run:{1:101}:run:")).isNull();
        assertThat(RunKeyScope.parseTenantUserScopedKey("ai:lease:run:", "ai:lease:run:{1:abc}:run:rid")).isNull();
        assertThat(RunKeyScope.parseTenantUserScopedKey("ai:lease:run:", "ai:lease:run:{:101}:run:rid")).isNull();
        assertThat(RunKeyScope.parseTenantUserScopedKey("ai:lease:run:", "ai:lease:run:{1:}:run:rid")).isNull();
        assertThat(RunStore.runIdFromLeaseKey("ai:lease:run:rid")).isNull();
    }
}
