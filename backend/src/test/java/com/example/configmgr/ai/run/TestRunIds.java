package com.example.configmgr.ai.run;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * 测试侧确定性 runId 夹具：{@code <conversationId>.<canonical-lowercase-uuid>}。
 *
 * <p>用 {@link UUID#nameUUIDFromBytes(byte[])} 由 {@code seed} 派生第三版 UUID，
 * 同一 {@code (conversationId, seed)} 永远得到同一 runId，跨用例/跨身份测试可以直接比较键形。
 */
public final class TestRunIds {

	private TestRunIds() {
	}

	/**
	 * 生成确定性合法 runId。
	 */
	public static String of(String conversationId, String seed) {
		return conversationId + "." + UUID.nameUUIDFromBytes(seed.getBytes(StandardCharsets.UTF_8));
	}

}
