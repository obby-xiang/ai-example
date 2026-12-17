package com.example.configmgr.ai.config;

import com.example.configmgr.ai.config.db.AiProvider;
import com.example.configmgr.ai.config.db.AiProviderModel;
import com.example.configmgr.ai.config.db.AiSetting;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * B6（KEK 错误/变更 ⇒ {@code KEY_UNREADABLE}，<b>不</b>回落 env）＋ 读路径的解析与"空表 + env"等价性。
 *
 * <p>
 * <b>证红</b>
 * <ul>
 * <li>B6：在 {@code AiConfigService#resolveKey} 的 {@code KEY_REF_DB} 分支里加一句"解不开就用 env key
 * 兜底" ⇒ {@code dbKeyWithAnotherKekDoesNotFallBackToEnv} 立刻变红；</li>
 * <li>空表 + env 等价性：把合成行改成"baseUrl 用 hard-code"或"model 取硬编码 deepseek-flash"
 * ⇒ {@code emptyTableWithEnvResolvesToTheSameValuesAsToday} 变红；</li>
 * <li>版本热生效：把 {@code shouldReload} 恒 false ⇒ {@code versionBumpReloadsTheSnapshot} 变红。</li>
 * </ul>
 */
class AiConfigServiceTest {

	private final AiConfigTestFixture fixture = new AiConfigTestFixture();

	@Test
	void cachedAvailabilityReadsOnlyInMemorySnapshotWithoutRepositories() {
		AiConfigService service = this.fixture.service();
		clearInvocations(this.fixture.providerRepository, this.fixture.modelRepository,
				this.fixture.settingRepository);

		AiConfigService.Availability beforeLoad = service.cachedAvailability();

		assertThat(beforeLoad.available()).isFalse();
		assertThat(beforeLoad.code()).isEqualTo("AI_UNAVAILABLE");
		assertThat(beforeLoad.reason()).contains("not-loaded");
		verifyNoInteractions(this.fixture.providerRepository, this.fixture.modelRepository,
				this.fixture.settingRepository);

		assertThat(service.availability().available()).isTrue();
		clearInvocations(this.fixture.providerRepository, this.fixture.modelRepository,
				this.fixture.settingRepository);
		AiConfigService.Availability cached = service.cachedAvailability();

		assertThat(cached.available()).isTrue();
		assertThat(cached.code()).isEqualTo("AI_AVAILABLE");
		verifyNoInteractions(this.fixture.providerRepository, this.fixture.modelRepository,
				this.fixture.settingRepository);
	}

	// ── B6：KEK 错误/变更 ────────────────────────────────────────────────────

	@Test
	void dbKeyWithAnotherKekIsUnreadableAndDoesNotFallBackToEnv() {
		// 密文由 KEK_B 产生，服务持有 KEK_A；同时 env 里<b>有</b>一个可用 key（回落诱惑）
		String envelope = new AiKeyCipher(AiConfigTestFixture.KEK_B).encrypt("db-key-probe-abcd", "deepseek",
				AiProvider.KEY_REF_DB);
		this.fixture.addDbProvider("deepseek", "http://db-endpoint", envelope);
		AiConfigService service = this.fixture.service(AiConfigTestFixture.KEK_A);

		assertThat(service.availability().available()).isFalse();
		assertThat(service.availability().code()).isEqualTo(AiConfigService.CODE_KEY_UNREADABLE);
		assertThat(service.availability().reason()).contains("设置 → AI").contains("重新录入");
		assertThat(service.availability().reason()).as("I-1：变量名/机制词不上屏")
			.doesNotContain("AI_API_KEY", "DEEPSEEK_API_KEY", "AI_SECRET_KEK", "KEK", "provider")
			.contains("设置 → AI");
		// 绝不静默回落到 env key（否则"为什么突然用错 key"无从排查）
		assertThat(service.resolveDefault()).isEmpty();
		assertThat(service.resolveKey(this.fixture.providers.get(0)).status())
			.isEqualTo(AiConfigService.KeyStatus.UNREADABLE);
	}

	@Test
	void dbKeyWithTheRightKekResolvesToTheDecryptedValue() {
		String envelope = new AiKeyCipher(AiConfigTestFixture.KEK_A).encrypt("db-key-probe-abcd", "deepseek",
				AiProvider.KEY_REF_DB);
		AiProvider provider = this.fixture.addDbProvider("deepseek", "http://db-endpoint", envelope);
		this.fixture.addModel(provider.getId(), "db-model", true);
		AiConfigService service = this.fixture.service(AiConfigTestFixture.KEK_A);

		assertThat(service.resolveDefault()).get().satisfies(resolved -> {
			assertThat(resolved.apiKey()).isEqualTo("db-key-probe-abcd");
			assertThat(resolved.baseUrl()).isEqualTo("http://db-endpoint");
			assertThat(resolved.envBacked()).isFalse();
		});
		assertThat(service.availability().available()).isTrue();
	}

	@Test
	void providerWithoutAnyKeyMakesTheEndpointUnavailableWithKeyMissingCode() {
		AiProvider provider = this.fixture.addDbProvider("custom", "http://custom", null);
		provider.setKeyRef(AiProvider.KEY_REF_NONE);
		this.fixture.connectionProperties.setApiKey("");
		this.fixture.chatProperties.setApiKey("");
		AiConfigService service = this.fixture.service();

		assertThat(service.availability().available()).isFalse();
		assertThat(service.availability().code()).isEqualTo(AiConfigService.CODE_KEY_MISSING);
		// I-1 / R-12：用户面只给可操作指引；变量名/机制词不上屏（只在 /health 诊断面）
		assertThat(service.availability().reason()).contains("设置 → AI")
			.doesNotContain("AI_API_KEY", "DEEPSEEK_API_KEY", "AI_SECRET_KEK", "KEK", "provider");
	}

	// ── 空表 + 无 env / 空表 + env ───────────────────────────────────────────

	@Test
	void emptyTableWithoutEnvKeepsTheLegacyUnavailableContract() {
		this.fixture.connectionProperties.setApiKey("");
		this.fixture.chatProperties.setApiKey("");
		AiConfigService service = this.fixture.service();

		assertThat(service.availability().available()).isFalse();
		assertThat(service.availability().code()).isEqualTo("AI_UNAVAILABLE");
		// 与批①之前<b>逐字相同</b>的文案（前端降级提示与 E2E 的兼容基线）
		assertThat(service.availability().reason())
			.isEqualTo("AI 能力未启用：请在「设置 → AI」配置供应商与 API Key");
		assertThat(service.listProviders()).isEmpty();
		assertThat(service.describeProviders()).isEmpty();
	}

	@Test
	void emptyTableWithEnvResolvesToTheSameValuesAsToday() {
		AiConfigService service = this.fixture.service();

		// 种子尚未落库时的合成行 = 今天 spring.ai.openai.* 的三键，逐值相同
		assertThat(service.availability().available()).isTrue();
		assertThat(service.resolveDefault()).get().satisfies(resolved -> {
			assertThat(resolved.providerId()).isNull();
			assertThat(resolved.providerCode()).isEqualTo(AiConfigService.ENV_PROVIDER_CODE);
			assertThat(resolved.baseUrl()).isEqualTo("http://env-endpoint:1234");
			assertThat(resolved.completionsPath()).isEqualTo("/chat/completions");
			assertThat(resolved.modelId()).isEqualTo("deepseek-flash");
			assertThat(resolved.apiKey()).isEqualTo("env-probe-1111");
			assertThat(resolved.envBacked()).isTrue();
		});
		// 合成行不进"库里的 provider 列表"（/api/ai/providers 只回真行）
		assertThat(service.listProviders()).isEmpty();
	}

	// ── 模型解析优先级 ───────────────────────────────────────────────────────

	@Test
	void defaultModelFlagWinsOverOrderAndSettings() {
		AiProvider provider = this.fixture.addEnvProvider("deepseek", "http://env-endpoint:1234");
		this.fixture.addModel(provider.getId(), "first-model", false);
		this.fixture.addModel(provider.getId(), "flagged-model", true);
		this.fixture.settings.put(AiSetting.DEFAULT_MODEL_ID, "setting-model");
		AiConfigService service = this.fixture.service();

		assertThat(service.resolveDefault()).get().extracting(AiConfigService.ResolvedProvider::modelId)
			.isEqualTo("flagged-model");
	}

	@Test
	void firstEnabledModelWinsAndMissingOwnModelsDoNotFallBackAcrossProviders() {
		AiProvider provider = this.fixture.addEnvProvider("deepseek", "http://env-endpoint:1234");
		this.fixture.addModel(provider.getId(), "disabled-model", false, false);
		this.fixture.addModel(provider.getId(), "enabled-model", false);
		AiConfigService service = this.fixture.service();
		assertThat(service.resolveDefault()).get().extracting(AiConfigService.ResolvedProvider::modelId)
			.isEqualTo("enabled-model");

		// 全部停用且 default.modelId 不是这一家的模型 ⇒ 不再借别家/env 的模型名，明确"缺模型"
		this.fixture.models.forEach(model -> model.setEnabled(false));
		this.fixture.settings.put(AiSetting.DEFAULT_MODEL_ID, "setting-model");
		this.fixture.bumpVersion();
		assertThat(service.resolveDefault()).isEmpty();
		assertThat(service.availability().code()).isEqualTo(AiConfigService.CODE_NO_MODEL_CONFIGURED);

		// 把 setting-model 登记成这一家自己的模型后，default.modelId 才能在这家生效
		this.fixture.addModel(provider.getId(), "setting-model", false);
		this.fixture.bumpVersion();
		assertThat(service.resolveDefault()).get().extracting(AiConfigService.ResolvedProvider::modelId)
			.isEqualTo("setting-model");
		assertThat(service.availability().available()).as("自己的模型回来了 ⇒ 恢复可用").isTrue();
	}

	@Test
	void disabledProviderIsSkipped() {
		AiProvider disabled = this.fixture.addEnvProvider("custom", "http://custom");
		disabled.setEnabled(false);
		AiProvider enabled = this.fixture.addEnvProvider("deepseek", "http://env-endpoint:1234");
		this.fixture.addModel(enabled.getId(), "deepseek-flash", true);
		AiConfigService service = this.fixture.service();

		assertThat(service.resolveDefault()).get().extracting(AiConfigService.ResolvedProvider::providerCode)
			.isEqualTo("deepseek");
	}

	@Test
	void firstUsableProviderWinsInSortOrder() {
		AiProvider broken = this.fixture.addDbProvider("broken", "http://broken", null);
		broken.setSortOrder(0);
		AiProvider good = this.fixture.addEnvProvider("deepseek", "http://env-endpoint:1234");
		good.setSortOrder(1);
		this.fixture.addModel(good.getId(), "deepseek-flash", true);
		AiConfigService service = this.fixture.service();

		assertThat(service.resolveDefault()).get().extracting(AiConfigService.ResolvedProvider::providerCode)
			.isEqualTo("deepseek");
	}

	// ── 版本号热生效（读路径） ───────────────────────────────────────────────

	@Test
	void versionBumpReloadsTheSnapshot() {
		AiProvider provider = this.fixture.addEnvProvider("deepseek", "http://old-endpoint");
		this.fixture.addModel(provider.getId(), "deepseek-flash", true);
		AiConfigService service = this.fixture.service();
		assertThat(service.resolveDefault()).get().extracting(AiConfigService.ResolvedProvider::baseUrl)
			.isEqualTo("http://old-endpoint");

		// 写路径（批②）会同时改 DB 版本号与 Redis ai:cfg:ver；这里只模拟 DB 真源那一半
		provider.setBaseUrl("http://new-endpoint");
		this.fixture.bumpVersion();

		assertThat(service.current().version()).isEqualTo(2);
		assertThat(service.resolveDefault()).get().extracting(AiConfigService.ResolvedProvider::baseUrl)
			.isEqualTo("http://new-endpoint");
	}

	@Test
	void runtimeKeyIsStableForTheSameRowAndChangesWithBaseUrlOrFingerprint() {		AiProvider provider = this.fixture.addEnvProvider("deepseek", "http://old-endpoint");
		this.fixture.addModel(provider.getId(), "deepseek-flash", true);
		AiConfigService service = this.fixture.service();

		String before = service.resolveDefault().orElseThrow().runtimeKey();
		assertThat(service.resolveDefault().orElseThrow().runtimeKey()).isEqualTo(before);

		provider.setBaseUrl("http://new-endpoint");
		this.fixture.bumpVersion();
		String after = service.resolveDefault().orElseThrow().runtimeKey();
		assertThat(after).isNotEqualTo(before).contains("http://new-endpoint").doesNotContain("env-probe-1111");
	}

	// ── M2（复审）：加载失败必须可重试 ─────────────────────────────────────────

	/**
	 * Redis 版本信号路径上的漏洞：旧实现"看到新版本就把 lastRedisVersion 推进，再去读库"。
	 * 若这次读库失败而版本号不再变化，坏快照会被永久冻住（下一个 tick 以为"已处理过该版本"）。
	 *
	 * <p><b>证红</b>：把 {@code lastRedisVersion} 的推进挪回 {@code checkReload} 里（旧实现）⇒ 本用例红。
	 */
	@Test
	void failedLoadIsRetriedAtTheNextTickEvenWhenTheRedisVersionDoesNotChangeAgain() {
		AiProvider provider = this.fixture.addEnvProvider("deepseek", "http://old-endpoint");
		this.fixture.addModel(provider.getId(), "deepseek-flash", true);
		java.util.concurrent.atomic.AtomicReference<String> redisVersion =
				new java.util.concurrent.atomic.AtomicReference<>("1");
		AiConfigService service = this.fixture.serviceWithRedis(
				AiConfigTestFixture.redisReturning(redisVersion));
		assertThat(service.resolveDefault()).get()
			.extracting(AiConfigService.ResolvedProvider::baseUrl)
			.isEqualTo("http://old-endpoint");

		// 写路径语义：改行 + 版本号 +1（DB 与 Redis 两侧）；这一次读库失败
		provider.setBaseUrl("http://new-endpoint");
		this.fixture.bumpVersion();
		redisVersion.set("2");
		this.fixture.pendingProviderLoadFailures.set(1);

		assertThat(service.resolveDefault()).get()
			.as("加载失败 ⇒ 保留上一份好快照")
			.extracting(AiConfigService.ResolvedProvider::baseUrl)
			.isEqualTo("http://old-endpoint");

		// 版本号<b>没有</b>再变（Redis 仍是 "2"）：必须重试，而不是把这次失败当成"该版本已处理"
		assertThat(service.current().version()).isEqualTo(2);
		assertThat(service.resolveDefault()).get()
			.as("下一次版本比对无条件重试")
			.extracting(AiConfigService.ResolvedProvider::baseUrl)
			.isEqualTo("http://new-endpoint");
	}

	/** 无 Redis（退化本地版本比对）时同理：第一次加载就失败，也必须在版本不变的情况下重试成功。 */
	@Test
	void failedFirstLoadIsRetriedWithoutAnyVersionChange() {
		AiProvider provider = this.fixture.addEnvProvider("deepseek", "http://deepseek-endpoint");
		this.fixture.addModel(provider.getId(), "deepseek-flash", true);
		this.fixture.pendingProviderLoadFailures.set(1);
		AiConfigService service = this.fixture.service();

		assertThat(service.listProviders()).as("首次加载失败 ⇒ 空快照（端点按不可用降级）").isEmpty();
		assertThat(service.listProviders()).as("版本没变也重试").hasSize(1);
	}

	/**
	 * M5（批① 复审登记，批② 收口）：表为空 + env 有 key 时，{@code /health.providers} 会多出一行
	 * "env 兜底合成行"。设置页据此提示"还没落库"——判据必须是 {@code synthetic}（布尔，恒出现），
	 * 不能靠 {@code id} 键是否存在（全局 Jackson {@code non_null} 可能把它省掉）。
	 */
	@Test
	void envFallbackRowIsMarkedSyntheticUntilItIsPersisted() {
		AiConfigService service = this.fixture.service();

		List<Map<String, Object>> rows = service.describeProviders();
		assertThat(rows).hasSize(1);
		assertThat(rows.get(0)).containsEntry("synthetic", true)
			.containsEntry("source", AiProvider.SOURCE_ENV_SEED)
			.containsEntry("id", null)
			.containsKeys("id", "code", "name", "baseUrl", "enabled", "keyConfigured", "keyRef", "source",
					"synthetic", "status");

		// 落库之后（有 id）就不再是合成行
		AiProvider persisted = this.fixture.addEnvProvider("deepseek", "http://deepseek-endpoint");
		this.fixture.bumpVersion();
		assertThat(service.describeProviders()).hasSize(1);
		assertThat(service.describeProviders().get(0)).containsEntry("synthetic", false)
			.containsEntry("id", persisted.getId());
	}

	/**
	 * 请求扩展必须<b>直接</b>从 JSON 文本读成 Map：大整数保持精确、小数保留原始位数、嵌套数值仍是 number。
	 *
	 * <p>证红：先 {@code readTree} 再 {@code convertValue} 时，全局
	 * {@code JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES} 会在树节点阶段去掉尾零
	 * （{@code 1.2300 → 1.23}），本用例的 scale 断言变红。
	 */
	@Test
	void requestExtraBodyPreservesNumberTypesAndDecimalScale() {
		AiProvider provider = this.fixture.addDbProvider("deepseek", "http://db-endpoint", null);
		AiProviderModel model = this.fixture.addModel(provider.getId(), "probe-model", true);
		model.setRequestExtraBody(
				"{\"big\":900719925474099312345678901,\"decimal\":1.2300,\"nested\":{\"d\":2.5000},\"list\":[3,4.5000]}");
		AiConfigService service = this.fixture.service();

		Map<String, Object> body = service.requestExtraBody(provider.getId(), model.getModelId());

		assertThat(body.get("big")).isInstanceOf(java.math.BigInteger.class)
			.isEqualTo(new java.math.BigInteger("900719925474099312345678901"));
		assertThat(body.get("decimal")).isInstanceOf(java.math.BigDecimal.class);
		assertThat(((java.math.BigDecimal) body.get("decimal")).scale())
			.as("小数保持原始位数（不经 JsonNode 去尾零）").isEqualTo(4);
		Map<?, ?> nested = (Map<?, ?>) body.get("nested");
		assertThat(((java.math.BigDecimal) nested.get("d")).scale()).isEqualTo(4);
		List<?> list = (List<?>) body.get("list");
		assertThat(((java.math.BigDecimal) list.get(1)).scale()).isEqualTo(4);
	}

	@Test
	void numericDefaultsKeepStrictParsingAndJavaTrimFallbacks() {
		AiConfigTestFixture fixture = new AiConfigTestFixture();
		fixture.settings.put(AiSetting.DEFAULT_TEMPERATURE, " 0.25 ");
		fixture.settings.put(AiSetting.DEFAULT_TOP_P, "NaN");
		fixture.settings.put(AiSetting.DEFAULT_MAX_TOKENS, " 4096 ");
		fixture.settings.put(AiSetting.DEFAULT_PROVIDER_ID, " 42 ");
		AiConfigService service = fixture.service();

		AiConfigService.Defaults valid = service.defaults();
		assertThat(valid.temperature()).isEqualTo(0.25d);
		assertThat(valid.topP()).as("NaN is rejected after parsing").isNull();
		assertThat(valid.maxTokens()).isEqualTo(4096);
		assertThat(valid.providerId()).isEqualTo(42L);

		fixture.settings.put(AiSetting.DEFAULT_TEMPERATURE, "1e999");
		fixture.settings.put(AiSetting.DEFAULT_TOP_P, "0.9");
		fixture.settings.put(AiSetting.DEFAULT_MAX_TOKENS, "2147483648");
		fixture.settings.put(AiSetting.DEFAULT_PROVIDER_ID, "9223372036854775808");
		fixture.bumpVersion();
		AiConfigService.Defaults invalid = service.defaults();
		assertThat(invalid.temperature()).as("infinite double is rejected after parsing").isNull();
		assertThat(invalid.topP()).isEqualTo(0.9d);
		assertThat(invalid.maxTokens()).as("int overflow falls back to null").isNull();
		assertThat(invalid.providerId()).as("long overflow falls back to null").isNull();

		fixture.settings.put(AiSetting.DEFAULT_TEMPERATURE, "0.0");
		fixture.settings.put(AiSetting.DEFAULT_TOP_P, "-1");
		fixture.settings.put(AiSetting.DEFAULT_MAX_TOKENS, "0");
		fixture.settings.put(AiSetting.DEFAULT_PROVIDER_ID, "-1");
		fixture.bumpVersion();
		AiConfigService.Defaults boundary = service.defaults();
		assertThat(boundary.temperature()).isEqualTo(0.0d);
		assertThat(boundary.topP()).isEqualTo(-1.0d);
		assertThat(boundary.maxTokens()).as("non-positive maxTokens is rejected").isNull();
		assertThat(boundary.providerId()).isEqualTo(-1L);
	}

	@Test
	void sanitizeBaseUrlAndEnvModelIdKeepJavaTrimSemantics() {
		assertThat(AiConfigService.sanitizeBaseUrl("  https://api.example.com/v1  "))
			.isEqualTo("https://api.example.com/v1");
		assertThat(AiConfigService.sanitizeBaseUrl("\u2003https://api.example.com"))
			.as("em space is not stripped by Java trim / StringUtils.trim")
			.isNull();

		this.fixture.chatProperties.getOptions().setModel("  deepseek-flash  ");
		assertThat(this.fixture.service().resolveEnvModelId()).isEqualTo("deepseek-flash");
	}

}
