package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.LeaseService;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.TestRunIds;
import com.example.configmgr.ai.run.TestRunRegistryFactory;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.ai.tool.AiContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 确认门在无身份线程上的入口拒绝：{@code awaitDecision} 不得在缺身份时进入等待。
 */
class ConfirmGateHandOffIdentityTest {

	private static final String SESSION_ID = "s-handoff-identity";

	private static final String RUN_ID = TestRunIds.of(SESSION_ID, "handoff-identity");

	private static final String TOOL_CALL_ID = "call-handoff-identity";

	private static final TenantUser RECORD_IDENTITY = new TenantUser(9001L, 7L);

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final AiProperties properties = new AiProperties();

	private final InMemoryRunStore store = new InMemoryRunStore();

	private final RunRegistry registry = TestRunRegistryFactory.create(this.store, this.properties);

	private final SseChatEmitter emitter = mock(SseChatEmitter.class);

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);

	private final LeaseService leases = mock(LeaseService.class);

	private final FakeRetryScheduler retry = new FakeRetryScheduler();

	private final ConfirmGate gate;

	ConfirmGateHandOffIdentityTest() {
		this.gate = new ConfirmGate(this.store, this.registry, this.properties, this.cancellations, this.beacon,
				List.of(), Runnable::run, this.leases, this.retry);
	}

	@Test
	void anonymousWaiterIsRejectedBeforePark() {
		seedSuspendedUnderRecordIdentity();
		when(this.leases.acquireFenced(anyString(), anyString(), any(), isNull()))
			.thenReturn(new LeaseService.AcquireResult(LeaseService.AcquireOutcome.ACQUIRED,
				new LeaseService.Lease(this.store.runLeaseKey(RUN_ID), 1L, "inst-a", true), true));

		assertThat(RequestContextUtils.currentOrNull()).as("前置：本线程无身份").isNull();
		org.assertj.core.api.Assertions.assertThatThrownBy(
				() -> this.gate.awaitDecision(RUN_ID, pendingEntry()))
			.as("无身份不得进入等待（LocalRunKey 身份分段的前置拒绝）")
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("identity");
	}

	// ───────────────────────── helpers ─────────────────────────

	private void seedSuspendedUnderRecordIdentity() {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(RECORD_IDENTITY.tenantId(),
				RECORD_IDENTITY.userId())) {
			this.store.create(RUN_ID, SESSION_ID, AiContext.empty(), List.of(),
					new MessageJsonCodec(), null, null,
					new RunSnapshot.FrozenParams(null, null, 4096, false));
			RunSnapshot snapshot = this.store.get(RUN_ID);
			snapshot.setStatus(RunSnapshot.SUSPENDED);
			this.store.save(snapshot);
		}
		PendingToolCall entry = pendingEntry();
		this.store.seedPending(RUN_ID, entry);
	}

	private static PendingToolCall pendingEntry() {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(TOOL_CALL_ID);
		pending.setName("start_publish");
		pending.setType("function");
		pending.setArguments("{}");
		pending.setKind(PendingToolCall.KIND_CONFIRM);
		pending.setStatus(PendingToolCall.PENDING);
		return pending;
	}

	/** 一次性延迟重试的替身（本用例不涉及真实等待）。 */
	static final class FakeRetryScheduler implements ConfirmGate.RetryScheduler {

		final List<Runnable> tasks = new ArrayList<>();

		@Override
		public AutoCloseable schedule(Runnable task, Duration delay) {
			this.tasks.add(task);
			return () -> {
			};
		}

	}

}
