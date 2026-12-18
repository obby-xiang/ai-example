package com.example.configmgr.ai.session;

import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.memory.RedisChatMemoryRepository;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunIdentityScope;
import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * staging 索引读取的按 key 路由有界 SSCAN：1024 上限、blank 不计上限、失效 token 仍映射、
 * 失败关闭且不触发 SMEMBERS/EXISTS。
 */
class RedisChatMemoryStagingKeysScanTest {

	private static final String CONVERSATION = "1001";

	private final PurgeFakeRedis fake = new PurgeFakeRedis();

	private final RedisChatMemoryRepository repository = new RedisChatMemoryRepository(this.fake.redis,
			new MessageJsonCodec(), Duration.ofHours(24));

	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void bindIdentity() {
		this.identity = RequestContextUtils.useContext(1L, 101L);
	}

	@AfterEach
	void releaseIdentity() {
		if (this.identity != null) {
			this.identity.close();
		}
	}

	@Test
	void stagingKeysMaps1024UniqueNonBlankTokensAcrossPagesIncludingStaleTokensWithoutMembersOrExists() {
		String indexKey = RedisChatMemoryRepository.stagingIndexKey(CONVERSATION);
		String prefix = RedisChatMemoryRepository.stagingKeyPrefix(CONVERSATION);
		List<String> firstPage = new ArrayList<>();
		for (int i = 0; i < 512; i++) {
			firstPage.add("tok-" + i);
		}
		firstPage.add(" ");
		firstPage.add("tok-0");
		firstPage.add("");
		List<String> secondPage = new ArrayList<>();
		for (int i = 512; i <= 1022; i++) {
			secondPage.add("tok-" + i);
		}
		secondPage.add("stale-token");
		secondPage.add("\t");
		secondPage.add("tok-511");
		List<List<String>> pages = new ArrayList<>();
		pages.add(firstPage);
		pages.add(secondPage);
		this.fake.setScanPages.put(indexKey, pages);

		List<String> expected = new ArrayList<>();
		for (int i = 0; i <= 1022; i++) {
			expected.add(prefix + "tok-" + i);
		}
		expected.add(prefix + "stale-token");
		clearInvocations(this.fake.setOps, this.fake.redis);

		List<String> keys = this.repository.stagingKeys(CONVERSATION);

		assertThat(keys).hasSize(1024).containsExactlyElementsOf(expected);
		assertThat(this.fake.nativeSetScanCalls.get()).isEqualTo(2);
		assertThat(this.fake.nativeSetScanKeys).containsOnly(indexKey);
		assertThat(this.fake.nativeSetScanCursors).containsExactly("0", "1");
		verify(this.fake.setOps, never()).members(anyString());
		verify(this.fake.redis, never()).opsForSet();
		verify(this.fake.redis, never()).hasKey(anyString());
	}

	@Test
	void stagingKeysRejects1025UniqueNonBlankTokensWithoutPartialResult() {
		String indexKey = RedisChatMemoryRepository.stagingIndexKey(CONVERSATION);
		List<String> members = new ArrayList<>();
		for (int i = 0; i < 1025; i++) {
			members.add("too-many-" + i);
		}
		this.fake.setScanPages.put(indexKey, List.of(members));
		clearInvocations(this.fake.setOps, this.fake.redis);

		assertThatThrownBy(() -> this.repository.stagingKeys(CONVERSATION))
			.isInstanceOf(AiStateUnavailableException.class)
			.hasMessageContaining("Failed to read staging index")
			.satisfies(ex -> {
				assertThat(ex.getCause()).isInstanceOf(AiStateUnavailableException.class);
				assertThat(ex.getCause().getMessage()).contains("limit");
			});

		assertThat(this.fake.nativeSetScanCalls.get()).isEqualTo(1);
		assertThat(this.fake.nativeSetScanKeys).containsOnly(indexKey);
		verify(this.fake.setOps, never()).members(anyString());
		verify(this.fake.redis, never()).hasKey(anyString());
	}

	@Test
	void stagingKeysReadFailureWrapsAiStateUnavailableWithCause() {
		this.fake.failNativeSetScan = new IllegalStateException("sscan down");
		clearInvocations(this.fake.setOps, this.fake.redis);

		assertThatThrownBy(() -> this.repository.stagingKeys(CONVERSATION))
			.isInstanceOf(AiStateUnavailableException.class)
			.hasMessageContaining("Failed to read staging index")
			.hasRootCauseInstanceOf(IllegalStateException.class)
			.satisfies(ex -> assertThat(ex.getCause()).isInstanceOf(AiStateUnavailableException.class));

		assertThat(this.fake.nativeSetScanCalls.get()).isEqualTo(1);
		assertThat(this.fake.nativeSetScanKeys).containsOnly(
				RedisChatMemoryRepository.stagingIndexKey(CONVERSATION));
		verify(this.fake.setOps, never()).members(anyString());
	}

	@Test
	void emptyOrBlankOnlyIndexReturnsEmptyListWithOneRequest() {
		String indexKey = RedisChatMemoryRepository.stagingIndexKey(CONVERSATION);
		clearInvocations(this.fake.setOps, this.fake.redis);

		assertThat(this.repository.stagingKeys(CONVERSATION)).isEmpty();
		assertThat(this.fake.nativeSetScanCalls.get()).isEqualTo(1);

		this.fake.nativeSetScanCalls.set(0);
		this.fake.setScanPages.put(indexKey, List.of(List.of("", " ", "\t")));
		assertThat(this.repository.stagingKeys(CONVERSATION)).isEmpty();
		assertThat(this.fake.nativeSetScanCalls.get()).isEqualTo(1);
		verify(this.fake.setOps, never()).members(anyString());
	}

	@Test
	void keyConstructionFailuresKeepOriginalExceptionTypeAndDoNotBecomeAiStateUnavailable() {
		clearInvocations(this.fake.setOps, this.fake.redis);

		assertThatThrownBy(() -> this.repository.stagingKeys(null))
			.isInstanceOf(IllegalArgumentException.class)
			.isNotInstanceOf(AiStateUnavailableException.class);
		assertThatThrownBy(() -> this.repository.stagingKeys("  "))
			.isInstanceOf(IllegalArgumentException.class)
			.isNotInstanceOf(AiStateUnavailableException.class);
		assertThat(this.fake.nativeSetScanCalls.get()).isZero();

		try (RunIdentityScope.Scope ignored = RunIdentityScope.denied()) {
			assertThatThrownBy(() -> this.repository.stagingKeys(CONVERSATION))
				.isInstanceOf(IllegalStateException.class)
				.isNotInstanceOf(AiStateUnavailableException.class);
		}

		assertThat(this.fake.nativeSetScanCalls.get()).isZero();
		verify(this.fake.setOps, never()).members(anyString());
		verify(this.fake.redis, never()).opsForSet();
	}

}
