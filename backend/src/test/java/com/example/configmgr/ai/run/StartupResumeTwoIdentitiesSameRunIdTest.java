package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunIdentityScope;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * <b>知道他人 cid+runId 也不能接管记录</b>：runId 自带会话、记录身份是唯一归属证明。
 *
 * <h2>被钉住的缺陷</h2>
 * 旧实现把 runId 当成跨身份可复用的标识，允许"同一 runId 两身份"各写一份；run 级键改成
 * {@code {c:<cid>}:<runId>} 之后，同一 runId 只有一个键，第二个身份若还能创建/覆盖，就会直接
 * 接管别人的快照、会话与恢复索引。另一个身份即使知道完整 cid+runId，也只能读到"不存在"。
 *
 * <h2>本组口径</h2>
 * <ul>
 * <li>A 先挂起一条记录；B 知道 A 的 cid+runId 后尝试创建同键记录 ⇒ 不覆盖、B 读不到；</li>
 * <li>系统扫描只恢复 A 的那条记录，身份与会话一一对应；</li>
 * <li>扫描结束不残留线程身份。</li>
 * </ul>
 */
class StartupResumeTwoIdentitiesSameRunIdTest {

	private static final TenantUser IDENTITY_A = new TenantUser(1L, 101L);

	private static final TenantUser IDENTITY_B = new TenantUser(2L, 202L);

	private static final String SESSION_A = "sess-a-of-shared-run";

	private static final String RUN_ID = TestRunIds.of(SESSION_A, "startup-shared");

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final AiProperties properties = new AiProperties();

	private final FakeLeaseRedis fake = new FakeLeaseRedis();

	private final RunStore store = new RunStore(this.fake.redis, this.properties);

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	@Test
	void knowingCidAndRunIdDoesNotLetAnotherIdentityTakeOverOrBleedTheRecord() {
		when(this.cancellations.cancelState(anyString())).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
		seedSuspendedRun(IDENTITY_A);

		// B 知道 A 的完整 cid+runId，尝试在同一键上创建自己的记录。
		try (RunIdentityScope.Scope ignored = RunIdentityScope.open(IDENTITY_B)) {
			try {
				this.store.create(RUN_ID, SESSION_A, AiContext.empty(), List.of(new UserMessage("继续这一轮")),
						this.codec, null, "test-model", new RunSnapshot.FrozenParams(null, null, 4096, false), null,
						"继续这一轮", System.currentTimeMillis());
			} catch (RuntimeException rejected) {
				// create-if-absent 可以以异常拒绝既有记录；关键是不得覆盖 A 的记录。
			}
			assertThat(this.store.get(RUN_ID)).as("B 不能以知道的 cid+runId 读到 A 的记录").isNull();
		}

		RunSnapshot afterForeignAttempt = this.store.get(RUN_ID, IDENTITY_A.tenantId(), IDENTITY_A.userId());
		assertThat(afterForeignAttempt).as("A 的记录必须仍然存在").isNotNull();
		assertThat(afterForeignAttempt.getSessionId()).as("B 的 create 不得覆盖 A 的会话").isEqualTo(SESSION_A);
		assertThat(afterForeignAttempt.getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
		assertThat(afterForeignAttempt.getTenantId()).isEqualTo(IDENTITY_A.tenantId());
		assertThat(afterForeignAttempt.getUserId()).isEqualTo(IDENTITY_A.userId());

		ResumeService realService = new ResumeService(this.store, mock(RunRegistry.class), this.codec,
				mock(ResilientChatService.class), mock(SpToolCallingManager.class), mock(ThreadPoolTaskExecutor.class),
				this.properties, this.cancellations,
				new ToolResultLimiter(this.properties));
		ResumeService service = spy(realService);
		List<TenantUser> resumedIdentities = new ArrayList<>();
		List<String> resumedSessions = new ArrayList<>();
		doAnswer(invocation -> {
			resumedIdentities.add(RequestContextUtils.currentOrNull());
			RunSnapshot snapshot = this.store.get((String) invocation.getArgument(0));
			resumedSessions.add(snapshot == null ? null : snapshot.getSessionId());
			return new ResumeService.ResumeResult(ResumeService.Outcome.ACCEPTED, Map.of());
		}).when(service).resume(anyString(), anyBoolean());
		AiAvailability availability = mock(AiAvailability.class);
		when(availability.isAvailable()).thenReturn(true);
		StartupResumeRunner runner = new StartupResumeRunner(service, this.store, this.properties, availability);

		Map<String, Object> report;
		try (RunIdentityScope.Scope ignored = RunIdentityScope.denied()) {
			report = runner.scan(true);
		}

		assertThat(report).containsEntry("scanned", true);
		assertThat(report).containsEntry("candidates", 1);
		assertThat(resumedItems(report)).as("只恢复记录身份自己的那一条").hasSize(1);
		assertThat(resumedItems(report).getFirst()).containsEntry("runId", RUN_ID);
		assertThat(resumedIdentities).as("续跑必须按记录身份建立作用域，而不是知道 cid+runId 的 B")
			.containsExactly(IDENTITY_A);
		assertThat(resumedSessions).as("恢复读到的必须是 A 自己的会话").containsExactly(SESSION_A);
		assertThat(reportIdentityPairs(report)).as("报告项只携带记录身份").containsExactly("1/101");
		assertThat(RequestContextUtils.currentOrNull()).as("扫描结束不得在扫描线程残留身份").isNull();

		assertThat(this.store.get(RUN_ID, IDENTITY_B.tenantId(), IDENTITY_B.userId()))
			.as("B 仍然读不到这条记录").isNull();
		assertThat(this.store.get(RUN_ID, IDENTITY_A.tenantId(), IDENTITY_A.userId()).getSessionId())
			.as("A 的快照与会话未被任何他人操作改写").isEqualTo(SESSION_A);
	}

	/** A 的挂起记录：走真实 {@code ai:runs} 复合成员，系统扫描据此发现。 */
	private void seedSuspendedRun(TenantUser identity) {
		try (RunIdentityScope.Scope ignored = RunIdentityScope.open(identity)) {
			RunSnapshot snapshot = this.store.create(RUN_ID, SESSION_A, AiContext.empty(),
					List.of(new UserMessage("继续这一轮")), this.codec, null, "test-model",
					new RunSnapshot.FrozenParams(null, null, 4096, false), null, "继续这一轮",
					System.currentTimeMillis());
			snapshot.setStatus(RunSnapshot.SUSPENDED);
			this.store.save(snapshot);
			// 启动扫描的发现面是恢复 due 索引（due = updatedAt + zombie-age）；本用例要的是"这一条已到期"的现场。
			String member = com.example.configmgr.ai.tenant.RunKeyScope.indexMember(identity.tenantId(),
					identity.userId(), RUN_ID);
			this.fake.zsetsByKey
				.computeIfAbsent(RunStore.RECOVERY_DUE_INDEX, key -> new java.util.concurrent.ConcurrentHashMap<>())
				.put(member, 0.0);
			this.fake.zsetsByKey
				.computeIfAbsent(RunStore.RECOVERY_DUE_IDENTITY_PREFIX + identity.tenantId() + ":"
						+ identity.userId(), key -> new java.util.concurrent.ConcurrentHashMap<>())
				.put(RUN_ID, 0.0);
		}
	}

	@SuppressWarnings("unchecked")
	private static List<Map<String, Object>> resumedItems(Map<String, Object> report) {
		return (List<Map<String, Object>>) report.getOrDefault("resumed", List.of());
	}

	private static Set<String> reportIdentityPairs(Map<String, Object> report) {
		Set<String> pairs = new java.util.LinkedHashSet<>();
		for (Map<String, Object> item : resumedItems(report)) {
			pairs.add(item.get("tenantId") + "/" + item.get("userId"));
		}
		return pairs;
	}

}
