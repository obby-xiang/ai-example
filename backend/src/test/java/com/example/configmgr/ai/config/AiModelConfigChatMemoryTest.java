package com.example.configmgr.ai.config;

import com.example.configmgr.ai.fact.ConversationPurgeGuard;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.memory.PerRunChatMemory;
import com.example.configmgr.ai.memory.RedisChatMemoryRepository;
import com.example.configmgr.ai.memory.RunUpsertChatMemoryRepository;
import com.example.configmgr.ai.run.RunStore;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class AiModelConfigChatMemoryTest {

	@Configuration
	static class PlainRepositoryConfig {

		@Bean
		ChatMemoryRepository chatMemoryRepository() {
			return mock(ChatMemoryRepository.class);
		}

		@Bean
		AiConfigService aiConfigService() {
			return mock(AiConfigService.class);
		}
	}

	@Test
	void plainChatMemoryRepositoryFailsApplicationStartupInsteadOfUsingOfficialWindow() {
		new ApplicationContextRunner()
			.withUserConfiguration(PlainRepositoryConfig.class, AiModelConfig.class)
			.run(context -> {
				assertThat(context).as("普通 ChatMemoryRepository 必须让真实启动失败，禁止静默回退官方窗口")
					.hasFailed();
				Throwable root = context.getStartupFailure();
				while (root != null && root.getCause() != null) {
					root = root.getCause();
				}
				assertThat(root).isInstanceOf(IllegalStateException.class);
				assertThat(root.getMessage()).contains("RunUpsertChatMemoryRepository");
			});
	}

	@Test
	void plainChatMemoryRepositoryIsRejectedByChatMemoryBean() {
		AiProperties properties = new AiProperties();
		assertThatThrownBy(() -> new AiModelConfig().chatMemory(mock(ChatMemoryRepository.class), properties))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("RunUpsertChatMemoryRepository");
	}

	@Test
	void runUpsertRepositoryIsWrappedByPerRunChatMemory() {
		AiProperties properties = new AiProperties();
		ChatMemory memory = new AiModelConfig().chatMemory(mock(RunUpsertChatMemoryRepository.class), properties);
		assertThat(memory).isInstanceOf(PerRunChatMemory.class);
	}

	@Test
	void defaultRedisRepositoryAssemblyIsStillWrappedByPerRunChatMemory() {
		AiModelConfig config = new AiModelConfig();
		AiProperties properties = new AiProperties();
		ChatMemoryRepository repository = config.chatMemoryRepository(mock(StringRedisTemplate.class),
				new MessageJsonCodec(), properties, mock(ConversationPurgeGuard.class), mock(RunStore.class));
		assertThat(repository).isInstanceOf(RedisChatMemoryRepository.class);
		assertThat(config.chatMemory(repository, properties)).isInstanceOf(PerRunChatMemory.class);
	}

}
