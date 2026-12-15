package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.ClaimCoordinator;
import com.example.configmgr.ai.run.ClaimToken;
import com.example.configmgr.ai.run.LeaseService;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunParkedException;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.TestRunIds;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 挂起收口**文案**的回归锁（等待治理批 A / W-01 的配套文案改实；2026-10-20 裁决后重写）。
 *
 * <h2>锁的是什么</h2>
 * <ol>
 * <li><b>前端工具回执超时</b>（{@code FRONTEND_TIMEOUT}）—— 只对即时执行类前端工具（本类用
 * {@code download_export_files}）生效：旧文案「未在 N 秒内回传执行结果（前端超时），本次调用未获得数据」
 * 的后半句是<b>误导</b>（副作用可能已经发生），现为"未在 N 秒内收到前端回执，本次调用结局未知
 * （不表示未发生）"，本类把它钉死，防日后被静默改回旧口径；</li>
 * <li><b>确认门不再超时</b>（裁决第 1 条）：确认卡没有等待上限，只有在人决策 / 取消时才收口 ——
 * 跨过原上限量级的等待之后仍是未决，且<b>永不</b>发出 {@code decision=timeout} 帧；</li>
 * <li><b>{@code generative_form} 不超时</b>（裁决第 2 条）：同一 {@code awaitFrontendResult} 路径，
 * 按工具名区分 —— 即使 {@code frontend-tool-timeout} 小到 1s，表单也照样等。</li>
 * </ol>
 *
 * <h2>为什么前端工具用例注入两个「非 1 且非默认」的上限</h2>
 * 断言与实现同源会让「把 N 硬编码成 1」的错误实现照样全绿。因此：① 注入 {@code 2} 与 {@code 3}
 * 两个互不相同、既不是 1 也不是默认值（{@code frontend-tool-timeout} 120s）的上限（参数化，任一
 * 硬编码常量都只能巧合于其中一个值）；② 断言不拼串，而是用正则从**产出的文案里**读回秒数再与注入值
 * 比较（{@link #secondsInText}），断言不再与实现共享字面来源。
 *
 * <p>上限的注入走生产路径（{@code app.ai.hitl.frontend-tool-timeout}），故前端工具用例真等到
 * 该秒数才收口（{@code 2s + 3s}）。
 */
class ConfirmGateFrontendTimeoutTextTest {

    private static final String RUN_ID = TestRunIds.of("run-timeout-text", "timeout-text");

    private static final String TOOL_CALL_ID = "call-timeout-text";

    /** 从文案里读秒（"未在 N 秒内收到前端回执"），只认产出物本身，不认注入值。 */
    private static final Pattern SECONDS_IN_TEXT = Pattern.compile("未在 (\\d+) 秒内收到前端回执");

    private final RunStore store = mock(RunStore.class);

	{
		// C2：生产读侧已改为 pendingLenient/pendingsLenient；Mockito 桩只需把非抛读口委托给原桩。
		when(this.store.pendingLenient(org.mockito.ArgumentMatchers.anyString(),
				org.mockito.ArgumentMatchers.anyString()))
			.thenAnswer(invocation -> this.store.pending((String) invocation.getArgument(0),
					(String) invocation.getArgument(1)));
		when(this.store.pendingsLenient(org.mockito.ArgumentMatchers.anyString()))
			.thenAnswer(invocation -> this.store.pendings((String) invocation.getArgument(0)));
	}


    private final RunRegistry registry = mock(RunRegistry.class);

    private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

    private final ToolActivityBeacon beacon = new ToolActivityBeacon();

    private final SseChatEmitter emitter = mock(SseChatEmitter.class);

    private final ClaimCoordinator claimCoordinator = mock(ClaimCoordinator.class);

    private final ControlledRetryScheduler scheduler = new ControlledRetryScheduler();

    @ParameterizedTest(name = "注入 {0} 秒 ⇒ 文案秒数为 {0}")
    @ValueSource(ints = { 2, 3 })
    @DisplayName("前端工具回执超时：文案里的秒数随注入的配置值走，不再说「未获得数据」")
    void frontendToolTimeoutTextFollowsConfiguredSeconds(int injectedSeconds) {
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            ConfirmGate gate = gateWithFrontendTimeoutSeconds(injectedSeconds);
            PendingToolCall entry = pending(PendingToolCall.KIND_FRONTEND, "download_export_files");
            stubCommon(entry);

            assertThatThrownBy(() -> gate.awaitFrontendResult(RUN_ID, entry))
                    .isInstanceOf(RunParkedException.class);
            assertThat(this.scheduler.tasks).as("park 后按注入上限调度到期收敛").hasSize(1);
            this.scheduler.runAll();
            ArgumentCaptor<PendingToolCall> captor = ArgumentCaptor.forClass(PendingToolCall.class);
            verify(this.store).putPending(eq(RUN_ID), captor.capture());
            PendingToolCall resolved = captor.getValue();

            assertThat(resolved.getStatus()).isEqualTo(PendingToolCall.TIMEOUT);
            assertThat(resolved.getReason()).isEqualTo("FRONTEND_TIMEOUT");
            assertThat(resolved.isExecuted()).as("超时不认领执行").isFalse();
            assertThat(secondsInText(resolved.getResultText()))
                    .as("文案秒数必须等于注入的 app.ai.hitl.frontend-tool-timeout（硬编码常量过不了两个用例）")
                    .isEqualTo(injectedSeconds);
            assertThat(resolved.getResultText())
                    .contains("结局未知")
                    .contains("不表示未发生");
            assertThat(resolved.getResultText())
                    .as("旧措辞必须消失：它会被模型读成「什么都没发生」")
                    .doesNotContain("未获得数据")
                    .doesNotContain("回传执行结果");
            assertThat(resolved.getResultText())
                    .as("确认门专属措辞不得串进前端工具分支：本分支的结局是「未知」，说「工具未执行」自相矛盾")
                    .doesNotContain("工具未执行");
            verify(this.emitter).frontendToolRequest(entry, injectedSeconds);
            verify(this.emitter).frontendToolResult(resolved, resolved.getResultText());
        }
    }

    /** {@code generative_form}：同一路径、按工具名豁免 —— 即使前端工具上限只有 1s，表单也照样等。 */
    @Test
    @DisplayName("generative_form 不超时：前端工具上限 1s 也不排到期任务，决策照常受理")
    void generativeFormIgnoresFrontendToolTimeout() {
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            ConfirmGate gate = gateWithFrontendTimeoutSeconds(1);
            PendingToolCall entry = pending(PendingToolCall.KIND_FRONTEND, "generative_form");
            stubCommon(entry);

            assertThatThrownBy(() -> gate.awaitFrontendResult(RUN_ID, entry))
                    .isInstanceOf(RunParkedException.class);
            assertThat(this.scheduler.tasks)
                    .as("生成式表单没有死线（裁决第 2 条）：1s 上限对它不生效")
                    .isEmpty();

            ConfirmGate.Submission submission = GateCalls.submit(gate, RUN_ID, TOOL_CALL_ID,
                    "{\"keyword\":\"CNY\"}", "test");
            assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
            assertThat(entry.getStatus()).isEqualTo(PendingToolCall.FRONTEND_RESULT);
            verify(this.emitter).frontendToolRequest(entry, null);
        }
    }

    // ───────────────────────── helpers ─────────────────────────

    private ConfirmGate gateWithFrontendTimeoutSeconds(int seconds) {
        return gate(properties -> properties.getHitl().setFrontendToolTimeout(Duration.ofSeconds(seconds)));
    }

    private ConfirmGate gate(Consumer<AiProperties> tune) {
        AiProperties properties = new AiProperties();
        tune.accept(properties);
        ConfirmGate gate = new ConfirmGate(this.store, this.registry, properties, this.cancellations, this.beacon,
                List.of(), Runnable::run, null, this.scheduler);
        when(this.claimCoordinator.tryClaim(any())).thenReturn(Optional.of(
                new ClaimToken("gate-timeout", 1L, Instant.now().plusSeconds(300))));
        when(this.claimCoordinator.release(anyString(), any(ClaimToken.class))).thenReturn(true);
        gate.setClaimCoordinator(this.claimCoordinator);
        return gate;
    }

    /** 只 stub park/到期路径真会读到的东西：帧出口、取消通道、快照与待决状态读取。 */
    private void stubCommon(PendingToolCall entry) {
        when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
        when(this.cancellations.cancelState(RUN_ID)).thenReturn(com.example.configmgr.ai.run.CancellationRegistry.CancelState.NOT_CANCELLED);
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(RUN_ID);
        snapshot.setSessionId("s-timeout-text");
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setStatus(RunSnapshot.SUSPENDED);
        when(this.store.get(RUN_ID)).thenReturn(snapshot);
        // 等待/到期路径复读待决条目；返回同一实例 = 未决时一直 PENDING。
        when(this.store.pending(RUN_ID, TOOL_CALL_ID)).thenReturn(entry);
    }

    /** 可控重试调度替身：不真等秒数，由用例显式驱动到期任务。 */
    static final class ControlledRetryScheduler implements ConfirmGate.RetryScheduler {

        final List<Runnable> tasks = new ArrayList<>();

        @Override
        public AutoCloseable schedule(Runnable task, Duration delay) {
            this.tasks.add(task);
            return () -> {
            };
        }

        void runAll() {
            List<Runnable> copy = new ArrayList<>(this.tasks);
            this.tasks.clear();
            copy.forEach(Runnable::run);
        }

    }

    /** 从产出的文案里读回秒数（正则提取，不用注入值拼串 —— 否则断言与实现同源）。 */
    private static int secondsInText(String text) {
        Matcher matcher = SECONDS_IN_TEXT.matcher(text == null ? "" : text);
        assertThat(matcher.find()).as("文案里应出现「未在 N 秒内收到前端回执」").isTrue();
        return Integer.parseInt(matcher.group(1));
    }

    private static PendingToolCall pending(String kind, String name) {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(TOOL_CALL_ID);
        pending.setName(name);
        pending.setKind(kind);
        pending.setStatus(PendingToolCall.PENDING);
        return pending;
    }
}
