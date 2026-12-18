package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.observe.RedisDegradation;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * session→runs 索引的按 key 路由有界 SSCAN 与调用方降级语义。
 */
class RunStoreSessionRunIndexScanTest {

	private static final String SESSION = "s-run-scan";

	private final FakeLeaseRedis fake = new FakeLeaseRedis();

	private final RunStore store = new RunStore(this.fake.redis, new AiProperties());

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
	void sessionRunIdsReturnsAll1024MembersAcrossPagesWithoutSetMembers() {
		String key = this.store.sessionRunsKey(SESSION);
		List<String> firstPage = new ArrayList<>();
		for (int i = 0; i < 512; i++) {
			firstPage.add("run-" + i);
		}
		List<String> secondPage = new ArrayList<>();
		for (int i = 512; i < 1024; i++) {
			secondPage.add("run-" + i);
		}
		this.fake.setScanPages.put(key, List.of(firstPage, secondPage));
		Set<String> expected = new LinkedHashSet<>(firstPage);
		expected.addAll(secondPage);
		clearInvocations(this.fake.setOps);

		Set<String> members = this.store.sessionRunIds(SESSION);

		assertThat(members).hasSize(1024).containsExactlyInAnyOrderElementsOf(expected);
		assertThat(this.fake.nativeSetScanCalls.get()).isEqualTo(2);
		assertThat(this.fake.nativeSetScanKeys).containsOnly(key);
		assertThat(this.fake.nativeSetScanCursors).containsExactly("0", "1");
		verify(this.fake.setOps, never()).members(anyString());
	}

	@Test
	void sessionRunIdsRejects1025MembersWithSingleDegradationRecordAndNoPartialResult() {
		String key = this.store.sessionRunsKey(SESSION);
		List<String> over = new ArrayList<>();
		for (int i = 0; i < 1025; i++) {
			over.add("run-over-" + i);
		}
		this.fake.setScanPages.put(key, List.of(over));
		clearInvocations(this.fake.setOps);
		long before = RedisDegradation.count(RedisDegradation.C1_RUN_INDEX_PRUNE);

		assertThatThrownBy(() -> this.store.sessionRunIds(SESSION))
			.isInstanceOf(AiStateUnavailableException.class)
			.hasMessageContaining("Failed to read session->run index")
			.satisfies(ex -> {
				assertThat(ex.getCause()).isInstanceOf(AiStateUnavailableException.class);
				assertThat(ex.getCause().getMessage()).contains("limit");
			});

		assertThat(RedisDegradation.count(RedisDegradation.C1_RUN_INDEX_PRUNE)).isEqualTo(before + 1);
		assertThat(this.fake.nativeSetScanCalls.get()).isEqualTo(1);
		assertThat(this.fake.nativeSetScanKeys).containsOnly(key);
		verify(this.fake.setOps, never()).members(anyString());
	}

	@Test
	void sessionRunIdsReadFailureRecordsC1OnceAndPreservesCause() {
		this.fake.failNativeSetScan = new IllegalStateException("run index down");
		clearInvocations(this.fake.setOps);
		long before = RedisDegradation.count(RedisDegradation.C1_RUN_INDEX_PRUNE);

		assertThatThrownBy(() -> this.store.sessionRunIds(SESSION))
			.isInstanceOf(AiStateUnavailableException.class)
			.hasMessageContaining("Failed to read session->run index")
			.hasRootCauseInstanceOf(IllegalStateException.class)
			.satisfies(ex -> assertThat(ex.getCause()).isInstanceOf(AiStateUnavailableException.class));

		assertThat(RedisDegradation.count(RedisDegradation.C1_RUN_INDEX_PRUNE)).isEqualTo(before + 1);
		assertThat(this.fake.nativeSetScanCalls.get()).isEqualTo(1);
		assertThat(this.fake.nativeSetScanKeys).containsOnly(this.store.sessionRunsKey(SESSION));
		verify(this.fake.setOps, never()).members(anyString());
	}

	@Test
	void sessionRunIdsFailsClosedOnNullPageOrIllegalCursorFromNativeScan() {
		clearInvocations(this.fake.setOps);
		long before = RedisDegradation.count(RedisDegradation.C1_RUN_INDEX_PRUNE);
		this.fake.nativeSetScanReturnsNullPage = true;

		assertThatThrownBy(() -> this.store.sessionRunIds(SESSION))
			.isInstanceOf(AiStateUnavailableException.class)
			.hasMessageContaining("Failed to read session->run index");

		assertThat(RedisDegradation.count(RedisDegradation.C1_RUN_INDEX_PRUNE)).isEqualTo(before + 1);
		this.fake.nativeSetScanReturnsNullPage = false;
		this.fake.nativeSetScanCursorOverride = "00";
		long beforeCursor = RedisDegradation.count(RedisDegradation.C1_RUN_INDEX_PRUNE);

		assertThatThrownBy(() -> this.store.sessionRunIds(SESSION))
			.isInstanceOf(AiStateUnavailableException.class)
			.hasMessageContaining("Failed to read session->run index");

		assertThat(RedisDegradation.count(RedisDegradation.C1_RUN_INDEX_PRUNE)).isEqualTo(beforeCursor + 1);
		assertThat(this.fake.nativeSetScanCalls.get()).isEqualTo(2);
		assertThat(this.fake.nativeSetScanKeys).containsOnly(this.store.sessionRunsKey(SESSION));
		verify(this.fake.setOps, never()).members(anyString());
	}

	@Test
	void blankSessionIdReturnsEmptyWithoutTouchingRedis() {
		clearInvocations(this.fake.setOps);

		assertThat(this.store.sessionRunIds("  ")).isEmpty();
		assertThat(this.store.sessionRunIds(null)).isEmpty();

		assertThat(this.fake.nativeSetScanCalls.get()).isZero();
		verify(this.fake.setOps, never()).members(anyString());
	}

	@Test
	void activeRunIdsTreatsSessionRunIndexFailureAsEmptyCandidateFallback() {
		this.fake.failNativeSetScan = new IllegalStateException("run index down");
		clearInvocations(this.fake.setOps);
		long before = RedisDegradation.count(RedisDegradation.C1_RUN_INDEX_PRUNE);

		Set<String> active = this.store.activeRunIds(SESSION);

		assertThat(active).isEmpty();
		assertThat(RedisDegradation.count(RedisDegradation.C1_RUN_INDEX_PRUNE)).isEqualTo(before + 1);
		assertThat(this.fake.nativeSetScanCalls.get()).isEqualTo(1);
		assertThat(this.fake.nativeSetScanKeys).containsOnly(this.store.sessionRunsKey(SESSION));
		verify(this.fake.setOps, never()).members(anyString());
	}

	@Test
	void fallbackActiveRunReturnsNullWhenSessionRunIndexFails() {
		this.fake.failNativeSetScan = new IllegalStateException("run index down");
		long before = RedisDegradation.count(RedisDegradation.C1_RUN_INDEX_PRUNE);

		Object fallback = ReflectionTestUtils.invokeMethod(this.store, "fallbackActiveRun", SESSION, "run-cur");

		assertThat(fallback).isNull();
		assertThat(RedisDegradation.count(RedisDegradation.C1_RUN_INDEX_PRUNE)).isEqualTo(before + 1);
		assertThat(this.fake.nativeSetScanCalls.get()).isEqualTo(1);
	}

	@Test
	void clearSessionCurrentFallbackFailureDegradesWithoutThrowingOrGuessing() {
		this.store.markSessionCurrent(SESSION, "run-cur");
		this.fake.dropKey(this.store.sessionActiveKey(SESSION));
		this.fake.failNativeSetScan = new IllegalStateException("run index down");
		clearInvocations(this.fake.setOps);
		long before = RedisDegradation.count(RedisDegradation.C1_RUN_INDEX_PRUNE);

		assertThatCode(() -> this.store.clearSessionCurrent(SESSION, "run-cur")).doesNotThrowAnyException();

		assertThat(this.store.sessionCurrentRunId(SESSION)).isNull();
		assertThat(this.fake.zsetsByKey).doesNotContainKey(this.store.sessionActiveKey(SESSION));
		assertThat(RedisDegradation.count(RedisDegradation.C1_RUN_INDEX_PRUNE)).isEqualTo(before + 1);
		assertThat(this.fake.nativeSetScanKeys).containsOnly(this.store.sessionRunsKey(SESSION));
		verify(this.fake.setOps, never()).members(anyString());
	}

}
