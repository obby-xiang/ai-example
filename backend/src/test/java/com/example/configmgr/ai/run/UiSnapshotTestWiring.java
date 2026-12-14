package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.fasterxml.jackson.core.JsonProcessingException;

import java.util.Map;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * 轻装配下 {@link RunStore} 与 {@link InMemoryFrameStore} 的快照读链接线（测试专用）。
 *
 * <p>生产里物化快照落在 Redis 键上，由 {@code RunStore.readUiSnapshot/readUiSnapshotVersion}
 * 读回；轻装配把帧面与运行态拆成两个替身时，必须把这条读链显式接回帧面的物化结果，
 * 否则新写出器按“快照缺失”失败关闭（这是生产语义，不得在测试里放宽）。
 */
public final class UiSnapshotTestWiring {

	private UiSnapshotTestWiring() {
	}

	/**
	 * 外部包测试替身无法直接调用包级 {@code buildProjection}；由本包测试工具统一接线，
	 * 让 conformance 测试可以使用真实 {@link RecoveryCoordinator} 而不复制投影实现。
	 */
	public static void stubProjection(ResilientChatService chat,
			com.example.configmgr.ai.projection.ModelProjection projection) {
		when(chat.buildProjection(anyString(),
				org.mockito.ArgumentMatchers.any(com.example.configmgr.ai.tool.AiContext.class),
				org.mockito.ArgumentMatchers.anyBoolean(), org.mockito.ArgumentMatchers.any()))
				.thenReturn(projection);
	}

	static void readSnapshotsFrom(RunStore store, InMemoryFrameStore frames) {
		when(store.readUiSnapshot(anyString())).thenAnswer(invocation -> frames.uiSnapshot(invocation.getArgument(0)));
		when(store.readUiSnapshotVersion(anyString()))
				.thenAnswer(invocation -> frames.uiSnapshotVersion(invocation.getArgument(0)));
	}

	/**
	 * 声明“这个帧面替身背后没有既有 Stream”。
	 *
	 * <p>新写出器的 hydrate 以 {@code lastSeqIfKnown} 区分“空开始”与“帧在但末号不可知”：
	 * 前者返回 {@code 0}，后者返回 {@code empty} 并失败关闭。Mockito 对 {@code OptionalLong}
	 * 的默认返回值是 {@code empty}，等价于“末号不可知”，因此用 mock 帧面时必须显式声明真实语义
	 * （空流的末号是 0），不能靠默认桩把失败关闭误触发。
	 */
	static void declareEmptyStream(FrameStore frames) {
		if (frames == null || frames instanceof InMemoryFrameStore) {
			return;
		}
		if (!org.mockito.Mockito.mockingDetails(frames).isMock()
				|| org.mockito.Mockito.mockingDetails(frames).isSpy()) {
			return;
		}
		org.mockito.Mockito.lenient().when(frames.lastSeqIfKnown(anyString()))
				.thenReturn(java.util.OptionalLong.of(0L));
	}

	/**
	 * 为“直接铺归档”的用例补一份与归档同源的权威 UI 快照。
	 *
	 * <p>生产写出器在边界帧落档时同一拍物化快照；用例只 {@code seedArchive} 铺帧而不落快照，
	 * 新写出器会按“已有 Stream 但快照缺失”失败关闭（设计语义）。这里按同一份归档重放投影后落快照，
	 * 使夹具回到生产的“帧 + 快照同源”事实。
	 */
	public static void seedSnapshotForArchive(InMemoryRunStore store, String runId, long tenantId, long userId) {
		UiRunProjector projector = new UiRunProjector(runId);
		for (Map<String, Object> frame : store.events(runId)) {
			recordFrame(projector, frame);
		}
		UiRunSnapshot snapshot = projector.snapshot(0L, tenantId, userId);
		store.seedUiSnapshot(runId, jsonOf(snapshot, runId), snapshot.snapshotVersion());
	}

	/**
	 * 为 `InMemoryFrameStore.seed(...)` 直接铺的归档帧补一份同源快照（轻装配走帧面自身读侧）。
	 */
	static void seedSnapshotForFrames(InMemoryFrameStore frames, String runId, long tenantId, long userId) {
		UiRunProjector projector = new UiRunProjector(runId);
		for (Map<String, Object> frame : frames.readFrom(runId, 0L, 0)) {
			recordFrame(projector, frame);
		}
		UiRunSnapshot snapshot = projector.snapshot(0L, tenantId, userId);
		frames.seedUiSnapshot(runId, jsonOf(snapshot, runId), snapshot.snapshotVersion());
	}

	/**
	 * 同上，但归档在任意 {@link FrameStore}（如共享 Redis 帧面）而上层是 {@link InMemoryRunStore}：
	 * 按帧面已有归档重放投影后写进该 store 的快照读口，保持"帧 + 快照同源"。
	 */
	static void seedSnapshotForFrames(InMemoryRunStore store, FrameStore frames, String runId,
			long tenantId, long userId) {
		UiRunProjector projector = new UiRunProjector(runId);
		for (Map<String, Object> frame : frames.readFrom(runId, 0L, 0)) {
			recordFrame(projector, frame);
		}
		UiRunSnapshot snapshot = projector.snapshot(0L, tenantId, userId);
		store.seedUiSnapshot(runId, jsonOf(snapshot, runId), snapshot.snapshotVersion());
	}

	private static void recordFrame(UiRunProjector projector, Map<String, Object> frame) {
		Object rawSeq = frame.get("seq");
		if (rawSeq instanceof Number number) {
			projector.recordFrame(frame, number.longValue());
		}
	}

	private static String jsonOf(UiRunSnapshot snapshot, String runId) {
		try {
			return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(snapshot);
		} catch (JsonProcessingException ex) {
			throw new IllegalStateException("测试快照序列化失败 runId=" + runId, ex);
		}
	}
}
