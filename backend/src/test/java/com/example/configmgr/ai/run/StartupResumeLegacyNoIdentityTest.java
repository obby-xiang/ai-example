package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunIdentityScope;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 系统扫描对 {@code 0/0}、负数与正常 long 身份一视同仁：身份 id 任意 long 值均有效，
 * 两条扫描都按下发记录身份推进，不引入额外无效判断。
 */
class StartupResumeLegacyNoIdentityTest {

	private static final String LEGACY_RUN = "run-legacy-no-identity";

	private static final String NEGATIVE_RUN = "run-negative-identity";

	private static final String OWNED_RUN = "run-owned-identity";

	private static final long TENANT_ID = 1L;

	private static final long USER_ID = 101L;

	/** 超龄（远大于 180s 僵尸窗口）：若无守卫，两条扫描都会把它判死并接管。 */
	private static final long AGED_AT_MS = System.currentTimeMillis() - 600_000L;

	private final ResumeService resumeService = mock(ResumeService.class);

	private final RunStore store = mock(RunStore.class);

	private final AiAvailability availability = mock(AiAvailability.class);

	private final AiProperties properties = new AiProperties();

	private StartupResumeRunner runner;

	@BeforeEach
	void setUp() {
		when(this.availability.isAvailable()).thenReturn(true);
		when(this.store.instanceId()).thenReturn("test-instance");
		when(this.resumeService.listRunsForRecoveryAfter(org.mockito.ArgumentMatchers.anyInt(),
				org.mockito.ArgumentMatchers.anyLong(), any()))
			.thenReturn(List.of(agedSuspendedRun(LEGACY_RUN, 0L, 0L),
					agedSuspendedRun(NEGATIVE_RUN, -5L, -7L), agedSuspendedRun(OWNED_RUN, TENANT_ID, USER_ID)));
		when(this.resumeService.resume(any(), anyBoolean()))
			.thenReturn(new ResumeService.ResumeResult(ResumeService.Outcome.ACCEPTED, Map.of()));
		this.runner = new StartupResumeRunner(this.resumeService, this.store, this.properties, this.availability);
	}

	@Test
	void systemScanAndSweepDriveZeroNegativeAndPositiveIdentities() {
		try (RunIdentityScope.Scope ignored = RunIdentityScope.denied()) {
			Map<String, Object> scan = this.runner.scan(true);
			Map<String, Object> sweep = this.runner.sweep();

			assertThat(skippedReasons(scan)).as("0/负数身份不得被追加无效判断").isEmpty();
			assertThat(resumedRunIds(scan)).containsExactlyInAnyOrder(LEGACY_RUN, NEGATIVE_RUN, OWNED_RUN);
			assertThat(skippedReasons(sweep)).as("0/负数身份不得被追加无效判断").isEmpty();
			assertThat(resumedRunIds(sweep)).containsExactlyInAnyOrder(LEGACY_RUN, NEGATIVE_RUN, OWNED_RUN);
			assertThat(RequestContextUtils.currentOrNull()).as("扫描结束不得残留身份").isNull();
		}

		verify(this.resumeService, times(2)).resume(eq(LEGACY_RUN), anyBoolean());
		verify(this.resumeService, times(2)).resume(eq(NEGATIVE_RUN), anyBoolean());
		verify(this.resumeService, times(2)).resume(eq(OWNED_RUN), anyBoolean());
	}

	/** 一条超龄、无驱动、无待决外部项的 SUSPENDED 轮次。 */
	private static Map<String, Object> agedSuspendedRun(String runId, long tenantId, long userId) {
		Map<String, Object> run = new LinkedHashMap<>();
		run.put("runId", runId);
		run.put("tenantId", tenantId);
		run.put("userId", userId);
		run.put("status", RunSnapshot.SUSPENDED);
		run.put("cancelled", false);
		run.put("unresolvedExternal", List.of());
		run.put("zombieRunning", false);
		run.put("updatedAtMs", AGED_AT_MS);
		run.put("activeAtMs", AGED_AT_MS);
		return run;
	}

	@SuppressWarnings("unchecked")
	private static List<Map<String, Object>> items(Map<String, Object> report, String key) {
		return (List<Map<String, Object>>) report.getOrDefault(key, List.of());
	}

	private static List<String> resumedRunIds(Map<String, Object> report) {
		return items(report, "resumed").stream().map(item -> String.valueOf(item.get("runId"))).toList();
	}

	private static Map<String, String> skippedReasons(Map<String, Object> report) {
		Map<String, String> reasons = new LinkedHashMap<>();
		for (Map<String, Object> item : items(report, "skipped")) {
			reasons.put(String.valueOf(item.get("runId")), String.valueOf(item.get("reason")));
		}
		return reasons;
	}

}
