package com.example.configmgr.ai.gate;

/**
 * 测试专用：把 {@link ConfirmGate#submitFrontendResult} 的 7 参签名收敛成便捷重载。
 *
 * <p>生产契约为
 * {@code (runId, toolCallId, result, source, cancelled, outcome, code)}；
 * 旧用例大多只关心前 4-6 个位置参数。这里只补齐"未提供 = 不声明"的尾部参数，
 * 不改变任何默认语义（{@code outcome}/{@code code} 为 null）。
 */
public final class GateCalls {

	private GateCalls() {
	}

	public static ConfirmGate.Submission submit(ConfirmGate gate, String runId, String toolCallId, String result,
			String source) {
		return submit(gate, runId, toolCallId, result, source, false);
	}

	public static ConfirmGate.Submission submit(ConfirmGate gate, String runId, String toolCallId, String result,
			String source, boolean cancelled) {
		return submit(gate, runId, toolCallId, result, source, cancelled, null);
	}

	public static ConfirmGate.Submission submit(ConfirmGate gate, String runId, String toolCallId, String result,
			String source, boolean cancelled, String outcome) {
		return gate.submitFrontendResult(runId, toolCallId, result, source, cancelled, outcome, null);
	}
}
