package com.example.configmgr.ai.tenant;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link RunIdentityScope} 的三条语义（恢复型入口的身份基座）。
 *
 * <ol>
 * <li><b>嵌套还原</b>：外层（请求/交棒身份）→ 内层（记录身份）→ 关闭内层必须回到外层，
 *     关闭外层才回到进入前状态；</li>
 * <li><b>任意 long 身份有效</b>：0、负数与正数都按记录身份建立作用域；</li>
 * <li><b>null 身份被拒绝</b>：{@link RunIdentityScope#open(TenantUser)} 传入 null 清空线程身份。</li>
 * </ol>
 */
class RunIdentityScopeTest {

	@Test
	void nestedScopesRestoreTheOuterIdentityInsteadOfClearingIt() {
		try (RequestContextUtils.SafeCloseable outer = RequestContextUtils.useContext(1L, 101L)) {
			try (RunIdentityScope.Scope inner = RunIdentityScope.open(2L, 202L)) {
				assertThat(RequestContextUtils.currentOrNull()).isEqualTo(new TenantUser(2L, 202L));
			}
			assertThat(RequestContextUtils.currentOrNull())
				.as("关闭内层必须回到外层身份（而不是清空）").isEqualTo(new TenantUser(1L, 101L));
		}
		assertThat(RequestContextUtils.currentOrNull()).as("关闭外层才回到进入前（无身份）").isNull();
	}

	@Test
	void zeroAndNegativeIdentitiesBindAndRestoreOnClose() {
		try (RequestContextUtils.SafeCloseable outer = RequestContextUtils.useContext(3L, 303L)) {
			try (RunIdentityScope.Scope zero = RunIdentityScope.open(0L, 0L)) {
				assertThat(RequestContextUtils.currentOrNull())
					.as("0/0 是有效身份").isEqualTo(new TenantUser(0L, 0L));
			}
			try (RunIdentityScope.Scope negative = RunIdentityScope.open(-5L, -7L)) {
				assertThat(RequestContextUtils.currentOrNull())
					.as("负数身份同样有效").isEqualTo(new TenantUser(-5L, -7L));
			}
			assertThat(RequestContextUtils.currentOrNull()).as("关闭后还原调用者身份")
				.isEqualTo(new TenantUser(3L, 303L));
		}
		assertThat(RequestContextUtils.currentOrNull()).as("最外层关闭后清理").isNull();
	}

	@Test
	void nullIdentityClearsTheCallersIdentityAndRestoresItOnClose() {
		try (RequestContextUtils.SafeCloseable outer = RequestContextUtils.useContext(3L, 303L)) {
			try (RunIdentityScope.Scope none = RunIdentityScope.open((TenantUser) null)) {
				assertThat(RequestContextUtils.currentOrNull()).as("null 身份 ⇒ 显式无身份").isNull();
			}
			assertThat(RequestContextUtils.currentOrNull()).as("关闭后还原调用者身份")
				.isEqualTo(new TenantUser(3L, 303L));
		}
		assertThat(RequestContextUtils.currentOrNull()).isNull();
	}

	@Test
	void allLongIdentitiesAreUsableAndScopeCleanupLeavesNoResidue() {
		try (RunIdentityScope.Scope system = RunIdentityScope.open(5L, TenantUser.SYSTEM_USER_ID)) {
			assertThat(RequestContextUtils.currentOrNull())
				.as("系统账号（userId=-1）是合法身份").isEqualTo(new TenantUser(5L, TenantUser.SYSTEM_USER_ID));
		}
		assertThat(RequestContextUtils.currentOrNull()).as("作用域结束不得残留").isNull();
		assertThat(RunIdentityScope.usable(5L, TenantUser.SYSTEM_USER_ID)).isTrue();
		assertThat(RunIdentityScope.usable(0L, 7L)).as("tenantId=0 有效").isTrue();
		assertThat(RunIdentityScope.usable(9L, 0L)).as("userId=0 有效").isTrue();
		assertThat(RunIdentityScope.usable(9L, -2L)).as("负 userId 有效").isTrue();
		assertThat(RunIdentityScope.usable(9L, 201L)).as("正常正数有效").isTrue();
	}

}
