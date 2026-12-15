package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 轻装配测试的统一 {@link RunRegistry} 工厂。
 */
public final class TestRunRegistryFactory {

	private TestRunRegistryFactory() {
	}

	/** 默认装配：{@link RunRegistry} 的测试构造路径。 */
	public static RunRegistry create(RunStore store) {
		return create(store, (AiProperties) null);
	}

	/** 默认装配：{@link RunRegistry} 的测试构造路径。 */
	public static RunRegistry create(RunStore store, AiProperties properties) {
		Map<String, long[]> sequences = new ConcurrentHashMap<>();
		RunStore protocolStore = mock(RunStore.class);
		when(protocolStore.claimFor(anyString())).thenReturn(
				new ClaimToken("protocol-test-owner", 1L, Instant.now()));
		when(protocolStore.heldRunEpoch(anyString())).thenReturn(1L);
		when(protocolStore.get(anyString())).thenAnswer(invocation -> store == null ? null
				: store.get((String) invocation.getArgument(0)));
		ConversationEventStore events = mock(ConversationEventStore.class);
		ConversationSnapshotProjector projector = mock(ConversationSnapshotProjector.class);
		when(projector.project(anyString())).thenAnswer(invocation -> {
			String conversationId = invocation.getArgument(0);
			long coveredSeq = sequences.computeIfAbsent(conversationId, ignored -> new long[]{0L})[0];
			return new ConversationViewSnapshot(conversationId, 1L, coveredSeq, null,
					RunSnapshot.RUNNING, List.of(), List.of(), false);
		});
		when(projector.applyCandidate(any(ConversationViewSnapshot.class), any(ConversationDelta.class)))
				.thenAnswer(invocation -> invocation.getArgument(0));
		when(events.activeRunEvents(anyString(), anyString(), anyInt())).thenReturn(List.of());
		when(events.head(anyString())).thenAnswer(invocation -> {
			String conversationId = invocation.getArgument(0);
			long coveredSeq = sequences.computeIfAbsent(conversationId, ignored -> new long[]{0L})[0];
			return new ConversationEventStore.ConversationHead(1L, coveredSeq, null,
					RunSnapshot.RUNNING, 1L, 0L);
		});
		when(events.append(any(ConversationEventCandidate.class))).thenAnswer(invocation -> {
			ConversationEventCandidate candidate = invocation.getArgument(0);
			long[] sequence = sequences.computeIfAbsent(candidate.conversationId(),
					ignored -> new long[]{candidate.baseCoveredSeq()});
			sequence[0]++;
			return new AppendResult(candidate.conversationId(), candidate.runId(), candidate.eventId(),
					sequence[0], Math.max(1L, candidate.version()), sequence[0], 1L, false, "{}");
		});
		return new RunRegistry(protocolStore, properties, events, projector, null);
	}

	/** 固定写出器替身：决策侧与续跑侧必须拿到同一个实例时使用。 */
	public static RunRegistry create(RunStore store, AiProperties properties, SseChatEmitter fixedEmitter) {
		return new RunRegistry(store, properties) {
			@Override
			public SseChatEmitter of(String runId) {
				return fixedEmitter;
			}
		};
	}
}
