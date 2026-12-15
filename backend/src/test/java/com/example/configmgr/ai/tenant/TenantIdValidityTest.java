package com.example.configmgr.ai.tenant;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 租户/用户 ID 有效性规则：primitive long 天然非 null，0、负数与正数全部有效；
 * 仅 boxed Long 的 null 组合被拒绝；字符串解析仍只接受十进制长整型。
 */
class TenantIdValidityTest {

	@Test
	void everyLongIdentityIsValidForUsersKeysAndTags() {
		assertThat(new TenantUser(0L, 0L)).isEqualTo(new TenantUser(0L, 0L));
		assertThat(new TenantUser(-5L, -7L).tenantId()).isEqualTo(-5L);
		assertThat(new TenantUser(1L, 101L).userId()).isEqualTo(101L);

		assertThat(TenantKeyScope.segmentOf(0L, 0L)).isEqualTo("0:0:");
		assertThat(TenantKeyScope.segmentOf(-5L, -7L)).isEqualTo("-5:-7:");
		assertThat(TenantKeyScope.segmentOf(1L, 101L)).isEqualTo("1:101:");
		assertThat(TenantKeyScope.scoped("ai:key:", 0L, -5L, "suffix")).isEqualTo("ai:key:0:-5:suffix");
		assertThat(TenantKeyScope.hasIdentity(0L, 0L)).isTrue();
		assertThat(TenantKeyScope.hasIdentity(-5L, -7L)).isTrue();
		assertThat(TenantKeyScope.hasIdentity(1L, 101L)).isTrue();
		assertThat(TenantKeyScope.hasIdentity(null, 101L)).isFalse();
		assertThat(TenantKeyScope.hasIdentity(1L, null)).isFalse();
		assertThat(TenantKeyScope.hasIdentity(null, null)).isFalse();

		assertThat(RunKeyScope.tag(0L, 0L, "run-1")).isEqualTo("{0:0:run:run-1}");
		assertThat(RunKeyScope.tag(-5L, -7L, "run-2")).isEqualTo("{-5:-7:run:run-2}");
		assertThat(RunKeyScope.indexMember(0L, -5L, "run-3")).isEqualTo("0/-5/run-3");
		assertThat(RunKeyScope.scoped("ai:run:", 1L, 101L, "run-4")).isEqualTo("ai:run:{1:101:run:run-4}");
	}

	@Test
	void keyParsingAcceptsZeroAndNegativeLongsButRejectsNonNumericParts() {
		RunKeyScope.IndexRef zero = RunKeyScope.parseIndexMember("0/-5/run-zero");
		assertThat(zero).isNotNull();
		assertThat(zero.tenantId()).isZero();
		assertThat(zero.userId()).isEqualTo(-5L);
		assertThat(zero.identity()).isEqualTo(new TenantUser(0L, -5L));

		RunKeyScope.RunRef negative = RunKeyScope.parseScopedKey("ai:run:", "ai:run:{-5:-7:run:run-neg}");
		assertThat(negative).isNotNull();
		assertThat(negative.tenantId()).isEqualTo(-5L);
		assertThat(negative.userId()).isEqualTo(-7L);
		assertThat(negative.runId()).isEqualTo("run-neg");

		assertThat(RunKeyScope.parseIndexMember("not-a-number/-5/run-x")).isNull();
		assertThat(RunKeyScope.parseIndexMember("1/not-a-number/run-x")).isNull();
		assertThat(RunKeyScope.parseScopedKey("ai:run:", "ai:run:{1:abc:run:run-x}")).isNull();
		assertThat(RunKeyScope.parseIndexMember("1/-5/")).isNull();
	}

	@Test
	void nullIdentityObjectStillFailsClosed() {
		assertThatThrownBy(() -> TenantKeyScope.segmentOf((TenantUser) null))
			.isInstanceOf(IllegalArgumentException.class);
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			try (RunIdentityScope.Scope none = RunIdentityScope.open((TenantUser) null)) {
				assertThat(RequestContextUtils.currentOrNull()).isNull();
			}
			assertThat(RequestContextUtils.currentOrNull()).isEqualTo(new TenantUser(1L, 101L));
		}
	}

}
