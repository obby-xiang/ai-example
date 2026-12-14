package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;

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
		return new RunRegistry(store, properties);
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
