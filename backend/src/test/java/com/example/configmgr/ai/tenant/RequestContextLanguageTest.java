package com.example.configmgr.ai.tenant;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

/**
 * 运行上下文（身份 + 语言）的聚焦单测：语言归一、嵌套、原始缺失恢复、显式无身份、幂等与跨线程关闭。
 */
class RequestContextLanguageTest {

	@Test
	void missingContextDefaultsToZhIndependentlyOfJvmDefaultLocale() {
		Locale original = Locale.getDefault();
		Locale.setDefault(Locale.ENGLISH);
		try {
			assertThat(RequestContextUtils.currentLocale()).isEqualTo("ZH");
			assertThat(RequestContextUtils.snapshot()).isEqualTo(new RequestContext(null, "ZH"));
			assertThat(RequestContextUtils.currentOrNull()).isNull();
			assertThatThrownBy(RequestContextUtils::getTenantId).isInstanceOf(IllegalStateException.class);

			try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
				assertThat(RequestContextUtils.currentLocale()).as("JVM 默认英文不得影响缺失语言默认值")
					.isEqualTo("ZH");
			}
			assertThat(rawHolder().get()).as("原始缺失恢复后仍为缺失").isNull();
		}
		finally {
			Locale.setDefault(original);
		}
	}

	@Test
	void languageNormalizationCoversSupportedFallbackAndZeroQuality() {
		assertThat(RequestContext.normalizeLanguage(null)).isEqualTo("ZH");
		assertThat(RequestContext.normalizeLanguage("")).isEqualTo("ZH");
		assertThat(RequestContext.normalizeLanguage("   ")).isEqualTo("ZH");
		assertThat(RequestContext.normalizeLanguage("zh")).isEqualTo("ZH");
		assertThat(RequestContext.normalizeLanguage("zh-CN")).isEqualTo("ZH");
		assertThat(RequestContext.normalizeLanguage("ZH-Hans")).isEqualTo("ZH");
		assertThat(RequestContext.normalizeLanguage("en")).isEqualTo("EN");
		assertThat(RequestContext.normalizeLanguage("en-US")).isEqualTo("EN");
		assertThat(RequestContext.normalizeLanguage("EN-GB")).isEqualTo("EN");
		assertThat(RequestContext.normalizeLanguage("fr-FR")).isEqualTo("ZH");
		assertThat(RequestContext.normalizeLanguage("en;q=0")).isEqualTo("ZH");
		assertThat(RequestContext.normalizeLanguage("en-US; q=0.0")).isEqualTo("ZH");
		assertThat(RequestContext.normalizeLanguage("en-US; q=0.8")).isEqualTo("EN");
		assertThat(RequestContext.normalizeLanguage("en;q=abc")).isEqualTo("ZH");
		assertThat(RequestContext.normalizeLanguage("en;q=")).isEqualTo("ZH");
		assertThat(RequestContext.normalizeLanguage("en;q= ")).isEqualTo("ZH");
		assertThat(RequestContext.normalizeLanguage("en;q=0.8x")).isEqualTo("ZH");
		assertSoftly(softly -> {
			softly.assertThat(RequestContext.normalizeLanguage("en;q=NaN")).isEqualTo("ZH");
			softly.assertThat(RequestContext.normalizeLanguage("en;q=Infinity")).isEqualTo("ZH");
			softly.assertThat(RequestContext.normalizeLanguage("en;q=-Infinity")).isEqualTo("ZH");
			softly.assertThat(RequestContext.normalizeLanguage("en;q=1.1")).isEqualTo("ZH");
			softly.assertThat(RequestContext.normalizeLanguage("en;q=-0.1")).isEqualTo("ZH");
			softly.assertThat(RequestContext.normalizeLanguage("en;q=1.0")).isEqualTo("EN");
		});
	}

	@Test
	void explicitIdentityAndLanguageBindRestoreAndPreserveCurrentLanguage() {
		assertThat(rawHolder().get()).isNull();
		try (RequestContextUtils.SafeCloseable outer = RequestContextUtils.useContext(new TenantUser(1L, 101L), "en-US")) {
			assertThat(RequestContextUtils.currentOrNull()).isEqualTo(new TenantUser(1L, 101L));
			assertThat(RequestContextUtils.currentLocale()).isEqualTo("EN");
			assertThat(RequestContextUtils.snapshot()).isEqualTo(new RequestContext(new TenantUser(1L, 101L), "EN"));

			try (RequestContextUtils.SafeCloseable nested = RequestContextUtils.useContext(2L, 202L)) {
				assertThat(RequestContextUtils.currentOrNull()).isEqualTo(new TenantUser(2L, 202L));
				assertThat(RequestContextUtils.currentLocale()).as("useContext(tenant, user) 保留当前语言")
					.isEqualTo("EN");
			}
			assertThat(RequestContextUtils.currentOrNull()).isEqualTo(new TenantUser(1L, 101L));
			assertThat(RequestContextUtils.currentLocale()).isEqualTo("EN");

			try (RequestContextUtils.SafeCloseable zh =
					RequestContextUtils.useContext(new TenantUser(3L, 303L), "zh-CN")) {
				assertThat(RequestContextUtils.currentOrNull()).isEqualTo(new TenantUser(3L, 303L));
				assertThat(RequestContextUtils.currentLocale()).isEqualTo("ZH");
			}
			assertThat(RequestContextUtils.currentOrNull()).isEqualTo(new TenantUser(1L, 101L));
			assertThat(RequestContextUtils.currentLocale()).as("关闭内层必须恢复外层语言").isEqualTo("EN");
		}
		assertThat(RequestContextUtils.currentOrNull()).isNull();
		assertThat(RequestContextUtils.currentLocale()).isEqualTo("ZH");
		assertThat(rawHolder().get()).isNull();
	}

	@Test
	void explicitIdentityAndLanguageScopeSetsCompleteContext() {
		for (String input : List.of("en-US", "EN")) {
			try (RequestContextUtils.SafeCloseable scope =
					RequestContextUtils.useContext(new TenantUser(1L, 101L), input)) {
				assertThat(RequestContextUtils.currentOrNull()).isEqualTo(new TenantUser(1L, 101L));
				assertThat(RequestContextUtils.currentLocale()).isEqualTo("EN");
			}
			assertThat(rawHolder().get()).isNull();
		}

		for (String input : List.of("fr-FR", " ", "")) {
			try (RequestContextUtils.SafeCloseable scope =
					RequestContextUtils.useContext(new TenantUser(2L, 202L), input)) {
				assertThat(RequestContextUtils.currentOrNull()).isEqualTo(new TenantUser(2L, 202L));
				assertThat(RequestContextUtils.currentLocale()).as("不支持/空白语言回落 ZH").isEqualTo("ZH");
			}
		}

		try (RequestContextUtils.SafeCloseable explicitNone =
				RequestContextUtils.useContext((TenantUser) null, "EN")) {
			assertThat(RequestContextUtils.currentOrNull()).isNull();
			assertThat(RequestContextUtils.currentLocale()).isEqualTo("EN");
			assertThatThrownBy(RequestContextUtils::require).isInstanceOf(IllegalStateException.class);
		}
		assertThat(rawHolder().get()).isNull();
	}

	@Test
	void scopeRestoresRawMissingInsteadOfDefaultedSnapshot() {
		assertThat(rawHolder().get()).isNull();
		assertThat(RequestContextUtils.snapshot()).isEqualTo(new RequestContext(null, "ZH"));

		try (RequestContextUtils.SafeCloseable scope =
				RequestContextUtils.useContext(new TenantUser(1L, 101L), "EN")) {
			assertThat(RequestContextUtils.snapshot()).isEqualTo(new RequestContext(new TenantUser(1L, 101L), "EN"));
		}
		assertThat(rawHolder().get()).as("原始上下文缺失必须恢复为 null，不得写入默认化快照 (null, ZH)").isNull();
		assertThat(RequestContextUtils.currentLocale()).isEqualTo("ZH");

		try (RequestContextUtils.SafeCloseable existingWithoutIdentity =
				RequestContextUtils.useContext((TenantUser) null, "EN")) {
			assertThat(rawHolder().get()).isEqualTo(new RequestContext(null, "EN"));
			try (RequestContextUtils.SafeCloseable inner =
					RequestContextUtils.useContext(new TenantUser(2L, 202L), "ZH")) {
				assertThat(RequestContextUtils.currentLocale()).isEqualTo("ZH");
			}
			assertThat(RequestContextUtils.currentOrNull()).isNull();
			assertThat(RequestContextUtils.currentLocale()).as("存在但无身份的旧上下文必须原样恢复")
				.isEqualTo("EN");
			assertThat(rawHolder().get()).isEqualTo(new RequestContext(null, "EN"));
		}
		assertThat(rawHolder().get()).isNull();
	}

	@Test
	void deniedClearsOnlyIdentityAndKeepsLanguage() {
		try (RequestContextUtils.SafeCloseable outer = RequestContextUtils.useContext(new TenantUser(3L, 303L), "EN")) {
			try (RunContextScope.Scope none = RunContextScope.denied()) {
				assertThat(RequestContextUtils.currentOrNull()).as("denied 只清身份").isNull();
				assertThat(RequestContextUtils.currentLocale()).as("denied 不得清语言").isEqualTo("EN");
				assertThat(RequestContextUtils.snapshot()).isEqualTo(new RequestContext(null, "EN"));
				assertThatThrownBy(RequestContextUtils::getUserId).isInstanceOf(IllegalStateException.class);
			}
			assertThat(RequestContextUtils.currentOrNull()).isEqualTo(new TenantUser(3L, 303L));
			assertThat(RequestContextUtils.currentLocale()).isEqualTo("EN");
		}
		assertThat(rawHolder().get()).isNull();

		try (RunContextScope.Scope noop = RunContextScope.denied()) {
			assertThat(rawHolder().get()).as("原始缺失时 denied 为无副作用句柄").isNull();
			assertThat(RequestContextUtils.currentLocale()).isEqualTo("ZH");
		}
		assertThat(rawHolder().get()).isNull();
	}

	@Test
	void nestedScopesRestoreCompleteContextAndCloseIsIdempotent() {
		try (RequestContextUtils.SafeCloseable outer = RequestContextUtils.useContext(new TenantUser(1L, 101L), "EN")) {
			try (RunContextScope.Scope inherited = RunContextScope.open(2L, 202L)) {
				assertThat(RequestContextUtils.currentOrNull()).isEqualTo(new TenantUser(2L, 202L));
				assertThat(RequestContextUtils.currentLocale()).as("open(identity) 继承当前 EN").isEqualTo("EN");
				try (RequestContextUtils.SafeCloseable explicit =
						RequestContextUtils.useContext(new TenantUser(4L, 404L), "ZH")) {
					assertThat(RequestContextUtils.currentOrNull()).isEqualTo(new TenantUser(4L, 404L));
					assertThat(RequestContextUtils.currentLocale()).isEqualTo("ZH");
				}
				assertThat(RequestContextUtils.currentOrNull()).isEqualTo(new TenantUser(2L, 202L));
				assertThat(RequestContextUtils.currentLocale()).isEqualTo("EN");
			}

			RequestContextUtils.SafeCloseable staleHandle =
					RequestContextUtils.useContext(new TenantUser(9L, 909L), "ZH");
			staleHandle.close();
			try (RequestContextUtils.SafeCloseable fresh =
					RequestContextUtils.useContext(new TenantUser(8L, 808L), "ZH")) {
				staleHandle.close();
				assertThat(RequestContextUtils.currentOrNull()).as("重复关闭旧句柄不得影响后来新开的作用域")
					.isEqualTo(new TenantUser(8L, 808L));
				assertThat(RequestContextUtils.currentLocale()).isEqualTo("ZH");
			}
			assertThat(RequestContextUtils.currentOrNull()).isEqualTo(new TenantUser(1L, 101L));
			assertThat(RequestContextUtils.currentLocale()).isEqualTo("EN");
		}
		assertThat(RequestContextUtils.currentOrNull()).isNull();
		assertThat(RequestContextUtils.currentLocale()).isEqualTo("ZH");
	}

	@Test
	void closeFromAnotherThreadIsRejectedWithoutTouchingContext() throws Exception {
		RequestContextUtils.SafeCloseable scope = RequestContextUtils.useContext(new TenantUser(1L, 101L), "EN");
		AtomicReference<Throwable> thrown = new AtomicReference<>();
		Thread other = new Thread(() -> {
			try {
				scope.close();
			}
			catch (Throwable ex) {
				thrown.set(ex);
			}
		});
		other.start();
		other.join(5_000L);

		assertThat(thrown.get()).as("作用域只能在创建它的线程关闭").isInstanceOf(IllegalStateException.class);
		assertThat(RequestContextUtils.currentOrNull()).isEqualTo(new TenantUser(1L, 101L));
		assertThat(RequestContextUtils.currentLocale()).isEqualTo("EN");

		scope.close();
		assertThat(RequestContextUtils.currentOrNull()).isNull();
		assertThat(RequestContextUtils.currentLocale()).isEqualTo("ZH");
		assertThat(rawHolder().get()).isNull();
	}

	@SuppressWarnings("unchecked")
	private static ThreadLocal<RequestContext> rawHolder() {
		return (ThreadLocal<RequestContext>) ReflectionTestUtils.getField(RequestContextUtils.class, "HOLDER");
	}

}
