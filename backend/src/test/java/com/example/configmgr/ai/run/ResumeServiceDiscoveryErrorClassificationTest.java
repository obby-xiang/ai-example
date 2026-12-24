package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContext;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunKeyScope;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 恢复发现逐候选异常分类：基础设施读失败（Redis 不可用等）归为 {@code READ_FAILED}，
 * 损坏快照的 {@link IllegalStateException} 归为 {@code SNAPSHOT_INVALID}，坏候选逐条跳过且不影响后续正常项。
 */
class ResumeServiceDiscoveryErrorClassificationTest {

	private static final long TENANT_ID = 1L;

	private static final long USER_ID = 101L;

	private final RunStore store = mock(RunStore.class);

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final ResumeService service = new ResumeService(this.store, null, null, null, null, null,
			new AiProperties(), this.cancellations, null);

	@Test
	void redisUnavailableIsReadFailedAndCorruptSnapshotIsSnapshotInvalidWhileOtherCandidatesContinue() {
		String readFailedMember = "01/101/run-read-failed";
		String plainRuntimeMember = "01/101/run-runtime-failed";
		String corruptMember = "01/101/run-corrupt";
		String okMember = "01/101/run-ok";
		when(this.store.recoveryDueRecordsAfter(anyLong(), anyLong(), any(), anyInt())).thenReturn(List.of(
				new RunStore.RecoveryCandidate(new RunKeyScope.IndexRef(TENANT_ID, USER_ID, "run-read-failed"),
						500L, readFailedMember),
				new RunStore.RecoveryCandidate(new RunKeyScope.IndexRef(TENANT_ID, USER_ID, "run-runtime-failed"),
						500L, plainRuntimeMember),
				new RunStore.RecoveryCandidate(new RunKeyScope.IndexRef(TENANT_ID, USER_ID, "run-corrupt"),
						500L, corruptMember),
				new RunStore.RecoveryCandidate(new RunKeyScope.IndexRef(TENANT_ID, USER_ID, "run-ok"),
						500L, okMember)));
		when(this.store.get(eq("run-read-failed"), eq(TENANT_ID), eq(USER_ID)))
			.thenThrow(new AiStateUnavailableException("redis unavailable",
					new IllegalStateException("connection refused")));
		when(this.store.get(eq("run-runtime-failed"), eq(TENANT_ID), eq(USER_ID)))
			.thenThrow(new RuntimeException("infrastructure failure"));
		when(this.store.get(eq("run-corrupt"), eq(TENANT_ID), eq(USER_ID)))
			.thenThrow(new IllegalStateException("Failed to read run snapshot run-corrupt",
					new IllegalArgumentException("bad json")));
		RunSnapshot ok = new RunSnapshot();
		ok.setRunId("run-ok");
		ok.setSessionId("s-run-ok");
		ok.setStatus(RunSnapshot.DONE);
		ok.setTenantId(TENANT_ID);
		ok.setUserId(USER_ID);
		ok.setLanguage(RequestContext.ZH);
		ok.setUpdatedAtMs(1000L);
		when(this.store.get(eq("run-ok"), eq(TENANT_ID), eq(USER_ID))).thenReturn(ok);
		when(this.store.pendings("run-ok")).thenReturn(List.of());
		when(this.cancellations.cancelState("run-ok")).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);

		List<Map<String, Object>> items = this.service.listRunsForRecoveryAfter(10, 0L, null);

		assertThat(items).hasSize(4);
		assertThat(items.get(0)).as("AiStateUnavailableException 必须归类为 READ_FAILED")
			.containsEntry("runId", "run-read-failed")
			.containsEntry("discoveryError", "READ_FAILED")
			.containsEntry("recoveryMember", readFailedMember)
			.containsEntry("dueAtMs", 500L);
		assertThat(items.get(1)).as("其他非 IllegalStateException 运行时异常归类为 READ_FAILED")
			.containsEntry("runId", "run-runtime-failed")
			.containsEntry("discoveryError", "READ_FAILED")
			.containsEntry("recoveryMember", plainRuntimeMember);
		assertThat(items.get(2)).as("损坏快照的 IllegalStateException 归类为 SNAPSHOT_INVALID")
			.containsEntry("runId", "run-corrupt")
			.containsEntry("discoveryError", "SNAPSHOT_INVALID")
			.containsEntry("recoveryMember", corruptMember);
		assertThat(items.get(3)).as("坏候选之后正常项继续处理并携带原始 member")
			.containsEntry("runId", "run-ok")
			.containsEntry("status", RunSnapshot.DONE)
			.containsEntry("recoveryMember", okMember)
			.doesNotContainKey("discoveryError");
	}

	@Test
	void recoveryDiscoveryReadsSnapshotThenOpensSnapshotFullContext() {
		String runId = "run-discovery-en";
		RunSnapshot en = new RunSnapshot();
		en.setRunId(runId);
		en.setSessionId("s-en");
		en.setStatus(RunSnapshot.DONE);
		en.setTenantId(TENANT_ID);
		en.setUserId(USER_ID);
		en.setLanguage(RequestContext.EN);
		en.setUpdatedAtMs(1000L);
		when(this.store.recoveryDueRecordsAfter(anyLong(), anyLong(), any(), anyInt()))
			.thenReturn(List.of(new RunStore.RecoveryCandidate(
					new RunKeyScope.IndexRef(TENANT_ID, USER_ID, runId), 500L, "1/101/" + runId)));
		when(this.store.get(eq(runId), eq(TENANT_ID), eq(USER_ID))).thenReturn(en);
		List<Observation> observations = new ArrayList<>();
		when(this.store.pendings(runId)).thenAnswer(invocation -> {
			observations.add(observe());
			return List.of();
		});
		when(this.store.lastActivityAtMs(runId)).thenReturn(0L);
		when(this.cancellations.cancelState(runId)).thenAnswer(invocation -> {
			observations.add(observe());
			return CancellationRegistry.CancelState.NOT_CANCELLED;
		});

		List<Map<String, Object>> items;
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(
				new TenantUser(TENANT_ID, USER_ID), RequestContext.ZH)) {
			items = this.service.listRunsForRecoveryAfter(10, 0L, null);
		}

		assertThat(items).singleElement().satisfies(item -> assertThat(item).containsEntry("runId", runId));
		assertThat(observations).as("恢复候选读取快照后必须按快照语言 EN 开完整作用域").isNotEmpty()
			.allSatisfy(observation -> {
				assertThat(observation.language()).isEqualTo(RequestContext.EN);
				assertThat(observation.identity()).isEqualTo(new TenantUser(TENANT_ID, USER_ID));
			});
	}

	@Test
	void recoveryDiscoveryRejectsSnapshotWithoutValidContextWithoutOpeningScope() {
		String runId = "run-discovery-invalid-context";
		RunSnapshot invalid = new RunSnapshot();
		invalid.setRunId(runId);
		invalid.setSessionId("s-invalid");
		invalid.setStatus(RunSnapshot.DONE);
		invalid.setTenantId(TENANT_ID);
		invalid.setUserId(USER_ID);
		invalid.setLanguage(null);
		invalid.setUpdatedAtMs(1000L);
		when(this.store.recoveryDueRecordsAfter(anyLong(), anyLong(), any(), anyInt()))
			.thenReturn(List.of(new RunStore.RecoveryCandidate(
					new RunKeyScope.IndexRef(TENANT_ID, USER_ID, runId), 500L, "1/101/" + runId)));
		when(this.store.get(eq(runId), eq(TENANT_ID), eq(USER_ID))).thenReturn(invalid);

		List<Map<String, Object>> items = this.service.listRunsForRecoveryAfter(10, 0L, null);

		assertThat(items).singleElement().satisfies(item -> assertThat(item)
			.containsEntry("runId", runId)
			.containsEntry("discoveryError", "SNAPSHOT_INVALID"));
		verify(this.store, never()).pendings(runId);
		verify(this.cancellations, never()).cancelState(runId);
	}

	private static Observation observe() {
		return new Observation(RequestContextUtils.currentLocale(), RequestContextUtils.currentOrNull());
	}

	private record Observation(String language, TenantUser identity) {
	}

}
