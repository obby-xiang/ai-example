package com.example.configmgr.ai.tenant;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link RunContextScope} 的三条语义（恢复型入口的身份与语言上下文基座）。
 *
 * <ol>
 * <li><b>嵌套还原</b>：外层（请求/交棒上下文）→ 内层（记录上下文）→ 关闭内层必须回到外层完整上下文，
 *     关闭外层才回到进入前状态；</li>
 * <li><b>任意 long 身份有效</b>：0、负数与正数都按记录身份建立作用域；</li>
 * <li><b>null 身份被拒绝</b>：{@link RunContextScope#open(TenantUser)} 传入 null 只清身份，保留语言。</li>
 * </ol>
 */
class RunContextScopeTest {

	@Test
	void nestedScopesRestoreTheOuterIdentityInsteadOfClearingIt() {
		try (RequestContextUtils.SafeCloseable outer = RequestContextUtils.useContext(1L, 101L)) {
			try (RunContextScope.Scope inner = RunContextScope.open(2L, 202L)) {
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
			try (RunContextScope.Scope zero = RunContextScope.open(0L, 0L)) {
				assertThat(RequestContextUtils.currentOrNull())
					.as("0/0 是有效身份").isEqualTo(new TenantUser(0L, 0L));
			}
			try (RunContextScope.Scope negative = RunContextScope.open(-5L, -7L)) {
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
			try (RunContextScope.Scope none = RunContextScope.open((TenantUser) null)) {
				assertThat(RequestContextUtils.currentOrNull()).as("null 身份 ⇒ 显式无身份").isNull();
			}
			assertThat(RequestContextUtils.currentOrNull()).as("关闭后还原调用者身份")
				.isEqualTo(new TenantUser(3L, 303L));
		}
		assertThat(RequestContextUtils.currentOrNull()).isNull();
	}

	@Test
	void allLongIdentitiesAreUsableAndScopeCleanupLeavesNoResidue() {
		try (RunContextScope.Scope negative = RunContextScope.open(5L, -1L)) {
			assertThat(RequestContextUtils.currentOrNull())
				.as("负 userId（-1）同样是合法身份").isEqualTo(new TenantUser(5L, -1L));
		}
		assertThat(RequestContextUtils.currentOrNull()).as("作用域结束不得残留").isNull();
		assertThat(RunContextScope.isUsable(5L, -1L)).isTrue();
		assertThat(RunContextScope.isUsable(0L, 7L)).as("tenantId=0 有效").isTrue();
		assertThat(RunContextScope.isUsable(9L, 0L)).as("userId=0 有效").isTrue();
		assertThat(RunContextScope.isUsable(9L, -2L)).as("负 userId 有效").isTrue();
		assertThat(RunContextScope.isUsable(9L, 201L)).as("正常正数有效").isTrue();
	}

	@Test
	void isUsableRejectsOnlyNullIdentityAndAcceptsZeroAndNegativeValues() {
		assertThat(RunContextScope.isUsable(null, null)).as("双 null = 无身份").isFalse();
		assertThat(RunContextScope.isUsable(null, 7L)).as("缺 tenantId = 无身份").isFalse();
		assertThat(RunContextScope.isUsable(9L, null)).as("缺 userId = 无身份").isFalse();
		assertThat(RunContextScope.isUsable(0L, 0L)).as("显式 0/0 是有效身份").isTrue();
		assertThat(RunContextScope.isUsable(-5L, -7L)).as("负数身份有效").isTrue();
		assertThat(RunContextScope.isUsable(Long.MIN_VALUE, Long.MAX_VALUE)).as("任意 long 值有效").isTrue();
	}

	@Test
	void openWithExplicitLanguageBindsIdentityAndRestoresOuterCompleteContext() {
		try (RequestContextUtils.SafeCloseable outer =
				RequestContextUtils.useContext(new TenantUser(1L, 101L), RequestContext.ZH)) {
			try (RunContextScope.Scope inner =
					RunContextScope.open(new TenantUser(2L, 202L), RequestContext.EN)) {
				assertThat(RequestContextUtils.currentOrNull()).isEqualTo(new TenantUser(2L, 202L));
				assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.EN);
			}
			assertThat(RequestContextUtils.currentOrNull()).isEqualTo(new TenantUser(1L, 101L));
			assertThat(RequestContextUtils.currentLocale()).as("关闭内层必须回到外层语言").isEqualTo(RequestContext.ZH);
		}
		assertThat(RequestContextUtils.currentOrNull()).isNull();
		assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.ZH);
	}

	@Test
	void openWithNullIdentityAndExplicitLanguageCreatesRealNoIdentityLanguageScope() {
		try (RunContextScope.Scope scope = RunContextScope.open((TenantUser) null, RequestContext.EN)) {
			assertThat(RequestContextUtils.currentOrNull()).isNull();
			assertThat(RequestContextUtils.currentLocale())
				.as("identity=null 也必须建立显式无身份+指定语言的作用域，不得走 denied NONE 快捷路径")
				.isEqualTo(RequestContext.EN);
		}
		assertThat(RequestContextUtils.currentOrNull()).isNull();
		assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.ZH);

		try (RequestContextUtils.SafeCloseable outer =
				RequestContextUtils.useContext(new TenantUser(3L, 303L), RequestContext.ZH)) {
			try (RunContextScope.Scope scope = RunContextScope.open((TenantUser) null, RequestContext.EN)) {
				assertThat(RequestContextUtils.currentOrNull()).isNull();
				assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.EN);
			}
			assertThat(RequestContextUtils.currentOrNull()).isEqualTo(new TenantUser(3L, 303L));
			assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.ZH);
		}
	}

	@Test
	void openByIdentityWithoutLanguageDefaultsToZhWhenNoContextExists() {
		try (RunContextScope.Scope scope = RunContextScope.open(new TenantUser(9001L, 7L))) {
			assertThat(RequestContextUtils.currentOrNull()).isEqualTo(new TenantUser(9001L, 7L));
			assertThat(RequestContextUtils.currentLocale())
				.as("启动/跨实例恢复没有语言时统一回落 ZH").isEqualTo(RequestContext.ZH);
		}
		assertThat(RequestContextUtils.currentOrNull()).isNull();
		assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.ZH);
	}

}
