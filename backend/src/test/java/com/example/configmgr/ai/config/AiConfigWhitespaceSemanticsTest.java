package com.example.configmgr.ai.config;

import com.example.configmgr.ai.config.db.AiProvider;
import com.example.configmgr.ai.config.db.AiProviderModel;
import com.example.configmgr.ai.config.db.AiSetting;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AiConfigWhitespaceSemanticsTest {

	private static final String EM_SPACE = "\u2003";

	private static final String NBSP = "\u00A0";

	private final AiConfigTestFixture fixture = new AiConfigTestFixture();

	private static AiProviderModel model(String id) {
		AiProviderModel model = new AiProviderModel();
		model.setModelId(id);
		model.setDefault(true);
		model.setEnabled(true);
		return model;
	}

	@Test
	void resolverTreatsUnicodeWhitespaceAsBlankAndPreservesNonBreakingSpace() {
		assertThat(AiModelResolver.resolve(null, List.of(), null, EM_SPACE)).isNull();
		assertThat(AiModelResolver.resolve(null, List.of(), EM_SPACE, "env-model")).isEqualTo("env-model");
		assertThat(AiModelResolver.resolve(EM_SPACE, List.of(model("flagged")), null, "env-model"))
			.isEqualTo("flagged");
		assertThat(AiModelResolver.resolve(null, List.of(), null, NBSP)).isEqualTo(NBSP);
		assertThat(AiModelResolver.resolve(null, List.of(), "  \t", "env-model")).isEqualTo("env-model");
		assertThat(AiModelResolver.resolve(null, List.of(), null, null)).isNull();
	}

	@Test
	void configSettingTextTreatsUnicodeWhitespaceAsNullButTrimsAsciiAndKeepsNbsp() {
		this.fixture.settings.put(AiSetting.DEFAULT_MODEL_ID, EM_SPACE);
		assertThat(this.fixture.service().defaults().modelId()).isNull();

		this.fixture.settings.put(AiSetting.DEFAULT_MODEL_ID, "  ascii-model  \t");
		assertThat(this.fixture.service().defaults().modelId()).isEqualTo("ascii-model");

		this.fixture.settings.put(AiSetting.DEFAULT_MODEL_ID, NBSP);
		assertThat(this.fixture.service().defaults().modelId()).isEqualTo(NBSP);
	}

	@Test
	void serviceRequestedModelTreatsUnicodeWhitespaceAsBlankButNotNbsp() {
		AiProvider provider = this.fixture.addEnvProvider("deepseek", "http://placeholder");
		this.fixture.addModel(provider.getId(), "deepseek-flash", true);
		AiConfigService service = this.fixture.service();

		assertThat(service.resolveChatTarget(provider.getId(), EM_SPACE))
			.get()
			.extracting(AiConfigService.ChatTarget::modelId)
			.isEqualTo("deepseek-flash");
		assertThat(service.resolveChatTarget(provider.getId(), "  \t"))
			.get()
			.extracting(AiConfigService.ChatTarget::modelId)
			.isEqualTo("deepseek-flash");
		assertThat(service.resolveChatTarget(provider.getId(), NBSP)).isEmpty();
	}

	@Test
	void bindingStateUsesTheSameBlankSemantics() {
		AiProvider provider = this.fixture.addEnvProvider("deepseek", "http://placeholder");
		this.fixture.addModel(provider.getId(), "deepseek-flash", true);
		AiConfigService service = this.fixture.service();

		assertThat(service.bindingState(provider.getId(), EM_SPACE))
			.isEqualTo(AiConfigService.BindingState.RESOLVED);
		assertThat(service.bindingState(provider.getId(), "  \t"))
			.isEqualTo(AiConfigService.BindingState.RESOLVED);
		assertThat(service.bindingState(provider.getId(), NBSP))
			.isEqualTo(AiConfigService.BindingState.ABSENT);
	}

}
