package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RunKeyScope;
import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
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

}
