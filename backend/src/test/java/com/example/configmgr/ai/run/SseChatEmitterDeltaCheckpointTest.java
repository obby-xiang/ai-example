package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.observe.RedisDegradation;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.sse.SseWriteBudget;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P1：delta 尾部检查点。阈值 = {@link FrameStore#effectiveReplayWindow}（与落档同一个窗口值），
 * 达到阈值的那一帧附加<b>普通</b>快照候选；只有候选被接受才归零，被明确拒绝且帧确定未归档时
 * 复用同一条出帧链普通落档（不丢 delta），未知回包不盲重试。
 */
@ExtendWith(OutputCaptureExtension.class)
class SseChatEmitterDeltaCheckpointTest {
	private static final String SESSION_ID = "session-checkpoint";

	private static final String RUN_ID = TestRunIds.of(SESSION_ID, "delta-checkpoint");

	private static final int MAX_FRAME_BYTES = 4096;

	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void bindIdentity() {
		this.identity = RequestContextUtils.useContext(1L, 101L);
	}

	@AfterEach
	void closeIdentity() {
		this.identity.close();
	}

	@Test
	void deltaBelowThresholdArchivesPlainWithoutCandidate() {
		ScriptedFrameStore frames = new ScriptedFrameStore(3);
		SseChatEmitter emitter = emitter(frames);
		FrameWire wire = FrameWire.attachTo(emitter);

		emitter.delta("一");
		emitter.delta("二");
		emitter.delta("三");

		assertThat(frames.candidateCalls).as("阈值内不物化候选").isZero();
		assertThat(frames.appendedSeqs).containsExactly(1L, 2L, 3L);
		assertThat(textOf(wire.frames())).isEqualTo("一二三");
	}

	@Test
	void deltaReachingThresholdAttachesCandidateAndResetsAfterAcceptance() {
		ScriptedFrameStore frames = new ScriptedFrameStore(3);
		SseChatEmitter emitter = emitter(frames);
		FrameWire wire = FrameWire.attachTo(emitter);

		emitter.delta("一");
		emitter.delta("二");
		emitter.delta("三");
		emitter.delta("四");
		assertThat(frames.candidateCalls).as("第 4 帧（尾部已达阈值 3）必须带检查点候选").isEqualTo(1);
		assertThat(frames.acceptedCandidates).as("候选被接受").isEqualTo(1);
		emitter.delta("五");
		emitter.delta("六");
		emitter.delta("七");
		assertThat(frames.candidateCalls).as("接受后计数归零，未再达阈值前不再物化").isEqualTo(1);
		emitter.delta("八");
		assertThat(frames.candidateCalls).as("再次累积到阈值才再检查点").isEqualTo(2);

		assertThat(textOf(wire.frames())).isEqualTo("一二三四五六七八");
		assertThat(frames.appendedSeqs).doesNotHaveDuplicates().isSorted();
	}

	@Test
	void rejectedOptionalCheckpointFallsBackToPlainAppendKeepsDeltaAndText() {
		ScriptedFrameStore frames = new ScriptedFrameStore(3);
		frames.checkpointMode = ScriptedFrameStore.Mode.REJECTED;
		SseChatEmitter emitter = emitter(frames);
		FrameWire wire = FrameWire.attachTo(emitter);

		emitter.delta("一");
		emitter.delta("二");
		emitter.delta("三");
		emitter.delta("四");

		assertThat(frames.candidateCalls).as("尝试了一次可选检查点").isEqualTo(1);
		assertThat(frames.plainCalls).as("被明确拒绝后回退普通落档（同一出帧链）").isEqualTo(4);
		assertThat(frames.rejectedCandidates).isEqualTo(1);
		assertThat(frames.appendedSeqs).as("四帧全部归档，无重号").containsExactly(1L, 2L, 3L, 4L);
		assertThat(textOf(wire.frames())).as("回退后正文完整、不丢字").isEqualTo("一二三四");
	}

	@Test
	void unknownAppendResultNeverBlindRetriesTheDelta() {
		ScriptedFrameStore frames = new ScriptedFrameStore(3);
		frames.checkpointMode = ScriptedFrameStore.Mode.UNKNOWN;
		SseChatEmitter emitter = emitter(frames);
		FrameWire wire = FrameWire.attachTo(emitter);

		emitter.delta("一");
		emitter.delta("二");
		emitter.delta("三");
		emitter.delta("四");

		assertThat(frames.candidateCalls).isEqualTo(1);
		assertThat(frames.plainCalls).as("未知回包不得为这一帧盲重试（只有阈值内的 3 次普通落档）").isEqualTo(3);
		assertThat(frames.appendedSeqs).as("没有多出来的第二次归档").containsExactly(1L, 2L, 3L);
		assertThat(textOf(wire.frames())).as("未归档的帧不交付（既有失败链）").isEqualTo("一二三");
	}

	@Test
	void archivedButUnacceptedCandidateKeepsCounterAndDeliversDelta() {
		ScriptedFrameStore frames = new ScriptedFrameStore(3);
		frames.checkpointMode = ScriptedFrameStore.Mode.ARCHIVED_NOT_ACCEPTED;
		SseChatEmitter emitter = emitter(frames);
		FrameWire wire = FrameWire.attachTo(emitter);

		emitter.delta("一");
		emitter.delta("二");
		emitter.delta("三");
		emitter.delta("四");

		assertThat(frames.candidateCalls).isEqualTo(1);
		assertThat(frames.plainCalls).as("候选未获胜但帧已归档：不需要回退重试").isEqualTo(3);
		assertThat(frames.appendedSeqs).containsExactly(1L, 2L, 3L, 4L);
		assertThat(textOf(wire.frames())).isEqualTo("一二三四");
	}

	@Test
	void rejectedBoundaryCandidateIsRecordedAsAppendFailure(CapturedOutput output) {
		ScriptedFrameStore frames = new ScriptedFrameStore(3);
		frames.checkpointMode = ScriptedFrameStore.Mode.REJECTED;
		SseChatEmitter emitter = emitter(frames);
		long a7Before = RedisDegradation.count(RedisDegradation.A7_FRAME_APPEND);

		emitter.start("session-boundary-rejected");

		assertThat(RedisDegradation.count(RedisDegradation.A7_FRAME_APPEND))
			.as("边界帧的快照是必需事实：确实未归档就必须计 A7").isEqualTo(a7Before + 1);
		assertThat(output.getAll()).as("边界帧不回退：必须如实告警未交付").contains("not delivered");
		assertThat(frames.plainCalls).as("边界帧不享受普通落档回退").isZero();
	}

	@Test
	void rejectedOptionalCheckpointIsNotCountedAsAppendFailureNorClaimedUndelivered(CapturedOutput output) {
		ScriptedFrameStore frames = new ScriptedFrameStore(3);
		frames.checkpointMode = ScriptedFrameStore.Mode.REJECTED;
		SseChatEmitter emitter = emitter(frames);
		FrameWire wire = FrameWire.attachTo(emitter);
		long a7Before = RedisDegradation.count(RedisDegradation.A7_FRAME_APPEND);

		emitter.delta("一");
		emitter.delta("二");
		emitter.delta("三");
		emitter.delta("四");

		assertThat(RedisDegradation.count(RedisDegradation.A7_FRAME_APPEND))
			.as("可选检查点被拒且回退成功：不得记落档失败").isEqualTo(a7Before);
		assertThat(output.getAll()).as("回退成功的帧不得声称未交付")
			.doesNotContain("not delivered")
			.doesNotContain("ui snapshot materialization failed");
		assertThat(output.getAll()).contains("optional delta checkpoint rejected");
		assertThat(textOf(wire.frames())).isEqualTo("一二三四");
	}

	@Test
	void repeatedCheckpointRejectionWarnsOnlyOncePerRun(CapturedOutput output) {
		ScriptedFrameStore frames = new ScriptedFrameStore(3);
		frames.checkpointMode = ScriptedFrameStore.Mode.REJECTED;
		SseChatEmitter emitter = emitter(frames);
		FrameWire wire = FrameWire.attachTo(emitter);

		StringBuilder expected = new StringBuilder();
		for (int i = 0; i < 8; i++) {
			emitter.delta("段" + i);
			expected.append("段").append(i);
		}

		assertThat(occurrences(output.getAll(), "optional delta checkpoint rejected"))
			.as("持续 stale 也只 WARN 一次（计数在，日志限频）").isEqualTo(1);
		assertThat(frames.candidateCalls).as("从第 4 帧起每帧都尝试（失败不重置）").isGreaterThanOrEqualTo(5);
		assertThat(textOf(wire.frames())).isEqualTo(expected.toString());
	}

	@Test
	void rollbackFailedResultNeverBlindRetriesTheDelta() {
		ScriptedFrameStore frames = new ScriptedFrameStore(3);
		frames.checkpointMode = ScriptedFrameStore.Mode.ROLLBACK_FAILED;
		SseChatEmitter emitter = emitter(frames);
		FrameWire wire = FrameWire.attachTo(emitter);

		emitter.delta("一");
		emitter.delta("二");
		emitter.delta("三");
		emitter.delta("四");

		assertThat(frames.candidateCalls).isEqualTo(1);
		assertThat(frames.plainCalls)
			.as("回滚失败无法证明未归档：不得回退重试（否则可能两条记录）").isEqualTo(3);
		assertThat(frames.appendedSeqs).containsExactly(1L, 2L, 3L);
		assertThat(textOf(wire.frames())).isEqualTo("一二三");
	}

	@Test
	void rejectedCheckpointKeepsCounterSoTheNextDeltaTriggersAgain() {
		ScriptedFrameStore frames = new ScriptedFrameStore(3);
		frames.checkpointMode = ScriptedFrameStore.Mode.REJECTED;
		SseChatEmitter emitter = emitter(frames);

		for (int i = 0; i < 4; i++) {
			emitter.delta("d" + i);
		}
		assertThat(frames.candidateCalls).isEqualTo(1);
		emitter.delta("d4");
		assertThat(frames.candidateCalls).as("拒绝不重置计数：第 5 帧再次触发检查点").isEqualTo(2);
	}

	/**
	 * 候选"已归档但未获胜"（幂等重放形态）：投影按既有契约重置并在下一帧重新 hydrate，
	 * 计数由权威 backlog 重新推导（不是"简单从 0 开始"由调用方猜测）。
	 *
	 * <p>该形态下若存储侧没有可用快照，hydrate 会失败并拒绝后续帧 —— 这是既有失败关闭，
	 * 本用例只锁"确实重新探测了归档"，不伪造一条不存在的快照。
	 */
	@Test
	void unacceptedCandidateResetsProjectionAndReprobesTheArchive() {
		ScriptedFrameStore frames = new ScriptedFrameStore(3);
		frames.checkpointMode = ScriptedFrameStore.Mode.ARCHIVED_NOT_ACCEPTED;
		SseChatEmitter emitter = emitter(frames);

		for (int i = 0; i < 4; i++) {
			emitter.delta("d" + i);
		}
		assertThat(frames.candidateCalls).isEqualTo(1);
		int probesBefore = frames.lastSeqProbes;
		emitter.delta("d4");
		assertThat(frames.lastSeqProbes)
			.as("候选未获胜 ⇒ 投影重置，下一帧重新 hydrate 取权威 backlog").isGreaterThan(probesBefore);
	}

	@Test
	void hydratedEmitterInitialisesTheUncoveredTailFromLastSeqMinusCoveredSeq() {
		InMemoryRunStore store = new InMemoryRunStore();
		InMemoryFrameStore frames = new InMemoryFrameStore(new ArrayList<>());
		frames.bindUiSnapshotStore(store);
		frames.effectiveReplayWindowOverride = 3;
		SseChatEmitter first = emitter(store, frames);
		first.start("session-checkpoint");
		// 已有 5 条未被检查点覆盖的尾部（seq 2..6）
		for (long seq = 2L; seq <= 6L; seq++) {
			frames.append(RUN_ID, deltaFrame(seq));
		}

		SseChatEmitter rebuilt = emitter(store, frames);
		FrameWire wire = FrameWire.attachTo(rebuilt);
		int candidatesBefore = frames.snapshotCandidateCalls;
		rebuilt.delta("续写");

		assertThat(frames.snapshotCandidateCalls - candidatesBefore)
			.as("新写出器必须按 max(0,lastSeq−coveredSeq)=5 ≥ 阈值 3 立即检查点").isEqualTo(1);
		assertThat(textOf(wire.frames())).contains("续写");
	}

	private static Map<String, Object> deltaFrame(long seq) {
		Map<String, Object> frame = new LinkedHashMap<>();
		frame.put("type", "delta");
		frame.put("atMs", 1_000L);
		frame.put("seq", seq);
		frame.put("text", "尾部" + seq);
		return frame;
	}

	private static int occurrences(String haystack, String needle) {
		int count = 0;
		int index = haystack.indexOf(needle);
		while (index >= 0) {
			count++;
			index = haystack.indexOf(needle, index + needle.length());
		}
		return count;
	}

	private static String textOf(List<Map<String, Object>> frames) {		StringBuilder text = new StringBuilder();
		for (Map<String, Object> frame : frames) {
			if ("delta".equals(frame.get("type")) && frame.get("text") instanceof String value) {
				text.append(value);
			}
		}
		return text.toString();
	}

	private SseChatEmitter emitter(FrameStore frames) {
		return new SseChatEmitter(RUN_ID, new InMemoryRunStore(), frames, Runnable::run, 256, MAX_FRAME_BYTES,
				SseWriteBudget.direct(), null, null, null);
	}

	private SseChatEmitter emitter(InMemoryRunStore store, FrameStore frames) {
		return new SseChatEmitter(RUN_ID, store, frames, Runnable::run, 256, MAX_FRAME_BYTES,
				SseWriteBudget.direct(), null, null, null);
	}

	/**
	 * 可编排的帧存储：记录候选/普通落档调用，并按 {@link Mode} 决定检查点那一帧的结局。
	 */
	private static final class ScriptedFrameStore implements FrameStore {

		enum Mode {
			ACCEPTED,
			REJECTED,
			ARCHIVED_NOT_ACCEPTED,
			UNKNOWN,
			ROLLBACK_FAILED
		}

		private final int window;

		private long seq;

		private long snapshotVersion;

		private int candidateCalls;

		private int plainCalls;

		private int acceptedCandidates;

		private int rejectedCandidates;

		private int lastSeqProbes;

		private final List<Long> appendedSeqs = new ArrayList<>();

		private Mode checkpointMode = Mode.ACCEPTED;

		ScriptedFrameStore(int window) {
			this.window = window;
		}

		@Override
		public int effectiveReplayWindow(String runId) {
			return this.window;
		}

		@Override
		public boolean supportsUiSnapshotMaterialization() {
			return true;
		}

		@Override
		public long nextSeq(String runId) {
			return this.seq + 1L;
		}

		@Override
		public void append(String runId, Map<String, Object> frame) {
			archive(frame, true);
		}

		@Override
		public AppendResult appendAndAllocateSeq(String runId, Map<String, Object> frame, PayloadFactory payloadFactory,
				long expectedEpoch) {
			this.plainCalls++;
			return archive(frame, true);
		}

		@Override
		public AppendResult appendAndAllocateSeq(String runId, Map<String, Object> frame, PayloadFactory payloadFactory,
				SnapshotCandidate snapshot, long expectedEpoch) {
			this.candidateCalls++;
			switch (this.checkpointMode) {
				case REJECTED -> {
					this.rejectedCandidates++;
					return new AppendResult(0L, null, AppendOutcome.SNAPSHOT_REJECTED, false, 0L, true);
				}
				case UNKNOWN -> {
					return AppendResult.skipped();
				}
				case ROLLBACK_FAILED -> {
					// 生产形态：快照可能已写/帧可能已归档但无法证明 ⇒ snapshotMaterializedFailed
					return AppendResult.snapshotMaterializationFailed();
				}
				case ARCHIVED_NOT_ACCEPTED -> {
					return archive(frame, false);
				}
				default -> {
					this.acceptedCandidates++;
					return archive(frame, true);
				}
			}
		}

		private AppendResult archive(Map<String, Object> frame, boolean snapshotAccepted) {
			long next = ++this.seq;
			frame.put("seq", next);
			this.appendedSeqs.add(next);
			byte[] payload;
			try {
				payload = AiJsonUtils.OBJECT_MAPPER.writeValueAsBytes(frame);
			}
			catch (Exception ex) {
				throw new IllegalStateException(ex);
			}
			long version = snapshotAccepted ? ++this.snapshotVersion : 0L;
			return new AppendResult(next, payload, AppendOutcome.APPENDED, snapshotAccepted, version, false);
		}

		@Override
		public List<Map<String, Object>> readFrom(String runId, long afterSeq, int limit) {
			return List.of();
		}

		@Override
		public ReadResult readFromWithStatus(String runId, long afterSeq, int limit) {
			return new ReadResult(List.of(), false, false, 0L, 0L);
		}

		@Override
		public ReadResult replayMeta(String runId, long afterSeq) {
			return new ReadResult(List.of(), false, false, 0L, 0L);
		}

		@Override
		public OptionalLong lastSeqIfKnown(String runId) {
			this.lastSeqProbes++;
			return OptionalLong.of(0L);
		}

		@Override
		public List<RawFrame> readRawFrom(String runId, long afterSeq, int limit) {
			return List.of();
		}

		@Override
		public RawEntryPage readRawAfterEntry(String runId, String afterEntryId, int limit) {
			return new RawEntryPage(List.of(), false);
		}

		@Override
		public long lastSeq(String runId) {
			return 0L;
		}

		@Override
		public void forget(String runId) {
		}

	}

}
