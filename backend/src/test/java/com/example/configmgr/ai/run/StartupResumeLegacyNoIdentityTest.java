package com.example.configmgr.ai.run;

import ch.qos.logback.classic.Level;
import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunContextScope;
import com.example.configmgr.ai.tenant.RunKeyScope;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.common.TestLogCapture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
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
		when(this.store.get(any(), anyLong(), anyLong())).thenAnswer(invocation -> {
			RunSnapshot snapshot = new RunSnapshot();
			snapshot.setRunId(invocation.getArgument(0));
			snapshot.setTenantId(invocation.getArgument(1));
			snapshot.setUserId(invocation.getArgument(2));
			snapshot.setSessionId("1001");
			snapshot.setLanguage(com.example.configmgr.ai.tenant.RequestContext.ZH);
			snapshot.setStatus(RunSnapshot.SUSPENDED);
			snapshot.setContext(AiContext.empty().toMap());
			return snapshot;
		});
		this.runner = new StartupResumeRunner(this.resumeService, this.store, this.properties, this.availability);
	}

	@Test
	void systemScanAndSweepDriveZeroNegativeAndPositiveIdentities() {
		try (RunContextScope.Scope ignored = RunContextScope.denied()) {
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

	@Test
	void missingOrNonIntegerIdentityCandidatesAreSkippedWhileExplicitValuesContinue() {
		Map<String, Object> missingBoth = agedBase("run-missing-both");
		Map<String, Object> missingTenant = agedBase("run-missing-tenant");
		missingTenant.put("userId", 101L);
		Map<String, Object> missingUser = agedBase("run-missing-user");
		missingUser.put("tenantId", 1L);
		Map<String, Object> nonIntegerTenant = agedBase("run-non-integer-tenant");
		nonIntegerTenant.put("tenantId", "abc");
		nonIntegerTenant.put("userId", 101L);
		Map<String, Object> nonIntegerUser = agedBase("run-non-integer-user");
		nonIntegerUser.put("tenantId", 1L);
		nonIntegerUser.put("userId", "1.5");
		Map<String, Object> zero = agedSuspendedRun("run-zero", 0L, 0L);
		Map<String, Object> negative = agedSuspendedRun("run-negative", -5L, -7L);
		Map<String, Object> positive = agedSuspendedRun("run-positive", TENANT_ID, USER_ID);
		when(this.resumeService.listRunsForRecoveryAfter(anyInt(), anyLong(), any()))
			.thenReturn(List.of(missingBoth, missingTenant, missingUser, nonIntegerTenant, nonIntegerUser,
					zero, negative, positive));

		try (RunContextScope.Scope ignored = RunContextScope.denied()) {
			Map<String, Object> scan = this.runner.scan(true);
			Map<String, Object> sweep = this.runner.sweep();

			for (Map<String, Object> report : List.of(scan, sweep)) {
				List<String> skippedRunIds = items(report, "skipped").stream()
					.map(item -> String.valueOf(item.get("runId"))).toList();
				assertThat(skippedRunIds).as("缺少/非法身份候选必须逐条跳过")
					.containsExactlyInAnyOrder("run-missing-both", "run-missing-tenant", "run-missing-user",
							"run-non-integer-tenant", "run-non-integer-user");
				assertThat(items(report, "skipped")).allSatisfy(item -> assertThat(item)
					.containsEntry("reason", "IDENTITY_INVALID"));
				assertThat(resumedRunIds(report)).as("显式 0、负数与正数候选必须正常处理")
					.containsExactlyInAnyOrder("run-zero", "run-negative", "run-positive");
			}
		}

		for (String invalidRun : List.of("run-missing-both", "run-missing-tenant", "run-missing-user",
				"run-non-integer-tenant", "run-non-integer-user")) {
			verify(this.resumeService, never()).resume(eq(invalidRun), anyBoolean());
		}
		verify(this.resumeService, times(2)).resume(eq("run-zero"), anyBoolean());
		verify(this.resumeService, times(2)).resume(eq("run-negative"), anyBoolean());
		verify(this.resumeService, times(2)).resume(eq("run-positive"), anyBoolean());
	}

	@Test
	void discoveryErrorCandidatesAreSkippedWithoutSideEffects() {
		Map<String, Object> broken = agedSuspendedRun("run-discovery-error", TENANT_ID, USER_ID);
		broken.put("discoveryError", "SNAPSHOT_INVALID");
		broken.put("dueAtMs", 500L);
		broken.put("recoveryMember", "1/101/run-discovery-error");
		Map<String, Object> healthy = agedSuspendedRun("run-discovery-healthy", TENANT_ID, USER_ID);
		healthy.put("dueAtMs", 500L);
		healthy.put("recoveryMember", "1/101/run-discovery-healthy");
		when(this.resumeService.listRunsForRecoveryAfter(anyInt(), anyLong(), any()))
			.thenReturn(List.of(broken, healthy));

		try (RunContextScope.Scope ignored = RunContextScope.denied()) {
			Map<String, Object> scan = this.runner.scan(true);
			Map<String, Object> sweep = this.runner.sweep();

			for (Map<String, Object> report : List.of(scan, sweep)) {
				assertThat(items(report, "skipped")).anySatisfy(item -> {
					assertThat(item).containsEntry("runId", "run-discovery-error");
					assertThat(item).containsEntry("reason", "DISCOVERY_ERROR");
				});
				assertThat(resumedRunIds(report)).containsExactly("run-discovery-healthy");
			}
		}
		verify(this.resumeService, never()).resume(eq("run-discovery-error"), anyBoolean());
	}

	@Test
	void cursorUsesRawRecoveryMemberFromLastCandidateEvenWhenItWasSkipped() {
		Map<String, Object> headSkipped = discoveryErrorCandidate("run-head", 500L, "01/1/run-head");
		Map<String, Object> validMiddle = agedCandidate("run-middle", 1L, 1L, 500L, "01/1/run-middle");
		Map<String, Object> tailSkipped = discoveryErrorCandidate("run-tail", 500L, "01/1/run-tail");
		List<Map<String, Object>> nextPage =
			List.of(agedCandidate("run-next", 1L, 1L, 600L, "1/1/run-next"));
		when(this.resumeService.listRunsForRecoveryAfter(anyInt(), anyLong(), any()))
			.thenReturn(List.of(headSkipped, validMiddle, tailSkipped), nextPage);

		try (RunContextScope.Scope ignored = RunContextScope.denied()) {
			Map<String, Object> first = this.runner.scan(true);
			assertThat(resumedRunIds(first)).containsExactly("run-middle");
			assertThat(items(first, "skipped")).extracting(item -> item.get("runId"))
				.containsExactlyInAnyOrder("run-head", "run-tail");

			Map<String, Object> second = this.runner.scan(true);
			assertThat(resumedRunIds(second)).containsExactly("run-next");
		}

		verify(this.resumeService).listRunsForRecoveryAfter(anyInt(), eq(500L), eq("01/1/run-tail"));
	}

	@Test
	void allInvalidPageStillAdvancesCursorWithLastRawMember() {
		Map<String, Object> first = discoveryErrorCandidate("run-invalid-a", 500L, "01/1/run-invalid-a");
		Map<String, Object> second = discoveryErrorCandidate("run-invalid-b", 500L, "01/1/run-invalid-b");
		List<Map<String, Object>> nextPage = List.of(agedCandidate("run-after-invalid",
				1L, 1L, 500L, "1/1/run-after-invalid"));
		when(this.resumeService.listRunsForRecoveryAfter(anyInt(), anyLong(), any()))
			.thenReturn(List.of(first, second), nextPage);

		try (RunContextScope.Scope ignored = RunContextScope.denied()) {
			Map<String, Object> firstReport = this.runner.scan(true);
			assertThat(resumedRunIds(firstReport)).isEmpty();
			assertThat(items(firstReport, "skipped")).hasSize(2);

			Map<String, Object> secondReport = this.runner.scan(true);
			assertThat(resumedRunIds(secondReport)).containsExactly("run-after-invalid");
		}

		verify(this.resumeService).listRunsForRecoveryAfter(anyInt(), eq(500L), eq("01/1/run-invalid-b"));
		verify(this.resumeService, never()).resume(eq("run-invalid-a"), anyBoolean());
		verify(this.resumeService, never()).resume(eq("run-invalid-b"), anyBoolean());
	}

	@Test
	void missingRecoveryMemberIsLoggedAndNeverRebuiltFromIdentity() {
		Map<String, Object> noMember = agedCandidate("run-no-member", 1L, 1L, 500L, null);
		when(this.resumeService.listRunsForRecoveryAfter(anyInt(), anyLong(), any()))
			.thenReturn(List.of(noMember));

		try (TestLogCapture logs = TestLogCapture.attachTo(StartupResumeRunner.class);
				RunContextScope.Scope ignored = RunContextScope.denied()) {
			this.runner.scan(true);
			this.runner.scan(true);

			assertThat(logs.messages(Level.ERROR)).anySatisfy(message -> assertThat(message)
				.contains("recoveryMember").contains("run-no-member"));
		}
		verify(this.resumeService, times(2)).listRunsForRecoveryAfter(anyInt(), anyLong(), isNull());
	}

	@Test
	void ownedItemsDoNotMatchMissingIdentityReportItemsToZeroIdentityCaller() {
		Map<String, Object> unowned = new LinkedHashMap<>();
		unowned.put("runId", "run-unowned");
		unowned.put("reason", "IDENTITY_INVALID");
		Map<String, Object> zeroOwned = new LinkedHashMap<>();
		zeroOwned.put("runId", "run-zero");
		zeroOwned.put("tenantId", 0L);
		zeroOwned.put("userId", 0L);
		Map<String, Object> negativeOwned = new LinkedHashMap<>();
		negativeOwned.put("runId", "run-negative");
		negativeOwned.put("tenantId", -5L);
		negativeOwned.put("userId", -7L);
		Map<String, Object> report = new LinkedHashMap<>();
		report.put("scanned", true);
		report.put("resumed", List.of());
		report.put("expired", List.of());
		report.put("skipped", List.of(unowned, zeroOwned, negativeOwned));
		ReflectionTestUtils.setField(this.runner, "lastScan", report);

		Map<String, Object> zeroView = this.runner.lastScanForIdentity(new TenantUser(0L, 0L));
		assertThat(items(zeroView, "skipped")).extracting(item -> item.get("runId"))
			.as("缺身份报告项不得匹配 0/0 调用者；显式 0/0 项正常匹配").containsExactly("run-zero");

		Map<String, Object> negativeView = this.runner.lastScanForIdentity(new TenantUser(-5L, -7L));
		assertThat(items(negativeView, "skipped")).extracting(item -> item.get("runId"))
			.containsExactly("run-negative");
	}

	@Test
	void lastScanForIdentityZeroZeroExcludesDiscoveryErrorItemsButKeepsNormalZeroAndOtherIdentities() {
		Map<String, Object> zeroMissing = discoveryErrorCandidate("run-zero-missing", 0L, 0L, 500L,
				"SNAPSHOT_MISSING");
		Map<String, Object> zeroInvalid = discoveryErrorCandidate("run-zero-invalid", 0L, 0L, 500L,
				"SNAPSHOT_INVALID");
		Map<String, Object> zeroReadFailed = discoveryErrorCandidate("run-zero-read-failed", 0L, 0L, 500L,
				"READ_FAILED");
		Map<String, Object> zeroNormal = agedSuspendedRun("run-zero-normal", 0L, 0L);
		zeroNormal.put("dueAtMs", 500L);
		zeroNormal.put("recoveryMember", RunKeyScope.indexMember(0L, 0L, "run-zero-normal"));
		Map<String, Object> zeroNormalSkip = agedCandidate("run-zero-normal-skip", 0L, 0L, 500L,
				RunKeyScope.indexMember(0L, 0L, "run-zero-normal-skip"));
		zeroNormalSkip.put("status", RunSnapshot.DONE);
		Map<String, Object> negativeDiscovery = discoveryErrorCandidate("run-negative-discovery", 0L, -7L, 500L,
				"SNAPSHOT_INVALID");
		Map<String, Object> positiveDiscovery = discoveryErrorCandidate("run-positive-discovery", 1L, 101L, 500L,
				"READ_FAILED");
		when(this.resumeService.listRunsForRecoveryAfter(anyInt(), anyLong(), any()))
			.thenReturn(List.of(zeroMissing, zeroInvalid, zeroReadFailed, zeroNormal, zeroNormalSkip,
					negativeDiscovery, positiveDiscovery));

		try (RunContextScope.Scope ignored = RunContextScope.denied()) {
			this.runner.scan(true);
		}

		Map<String, Object> zeroView = this.runner.lastScanForIdentity(new TenantUser(0L, 0L));
		assertThat(resumedRunIds(zeroView)).as("正常 0/0 候选必须保留").containsExactly("run-zero-normal");
		assertThat(items(zeroView, "skipped")).extracting(item -> item.get("runId"))
			.as("0/0 调用者不得看到带 discoveryError 的 0/0 报告项，但正常 0/0 报告项必须保留")
			.containsExactly("run-zero-normal-skip");

		Map<String, Object> negativeView = this.runner.lastScanForIdentity(new TenantUser(0L, -7L));
		assertThat(items(negativeView, "skipped")).extracting(item -> item.get("runId"))
			.as("其他身份（含负 userId）的发现错误报告项路径不变")
			.containsExactly("run-negative-discovery");

		Map<String, Object> positiveView = this.runner.lastScanForIdentity(new TenantUser(1L, 101L));
		assertThat(items(positiveView, "skipped")).extracting(item -> item.get("runId"))
			.as("其他正数身份的发现错误报告项路径不变")
			.containsExactly("run-positive-discovery");
	}

	/** 一条超龄、无驱动、无待决外部项的 SUSPENDED 轮次。 */
	private static Map<String, Object> agedSuspendedRun(String runId, long tenantId, long userId) {
		return agedCandidate(runId, tenantId, userId, 0L, RunKeyScope.indexMember(tenantId, userId, runId));
	}

	private static Map<String, Object> agedCandidate(String runId, long tenantId, long userId, long dueAtMs,
			String recoveryMember) {
		Map<String, Object> run = agedBase(runId);
		run.put("tenantId", tenantId);
		run.put("userId", userId);
		run.put("dueAtMs", dueAtMs);
		if (recoveryMember != null) {
			run.put("recoveryMember", recoveryMember);
		}
		return run;
	}

	private static Map<String, Object> discoveryErrorCandidate(String runId, long dueAtMs, String recoveryMember) {
		return discoveryErrorCandidate(runId, 1L, 1L, dueAtMs, "SNAPSHOT_INVALID", recoveryMember);
	}

	private static Map<String, Object> discoveryErrorCandidate(String runId, long tenantId, long userId,
			long dueAtMs, String discoveryError) {
		return discoveryErrorCandidate(runId, tenantId, userId, dueAtMs, discoveryError,
				RunKeyScope.indexMember(tenantId, userId, runId));
	}

	private static Map<String, Object> discoveryErrorCandidate(String runId, long tenantId, long userId,
			long dueAtMs, String discoveryError, String recoveryMember) {
		Map<String, Object> run = agedCandidate(runId, tenantId, userId, dueAtMs, recoveryMember);
		run.put("discoveryError", discoveryError);
		return run;
	}

	private static Map<String, Object> agedBase(String runId) {
		Map<String, Object> run = new LinkedHashMap<>();
		run.put("runId", runId);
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
