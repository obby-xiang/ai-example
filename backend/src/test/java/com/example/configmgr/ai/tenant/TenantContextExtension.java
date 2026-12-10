package com.example.configmgr.ai.tenant;

import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

/**
 * 身份作用域夹具：给<b>尚未建立身份</b>的测试类补一个最小、可关闭的 tenant/user 上下文。
 *
 * <p>
 * 只用于补齐夹具缺口：生产侧 {@link RequestContextUtils#require()} 在缺身份时 fail-closed，
 * 而注册表/租约/预算台账的本地键都按身份拼出，缺身份会让用例在 setUp 或首个工具调用处直接炸掉，
 * 遮蔽真实断言。显式“无身份 / 错身份 / 跨租户”负例<b>不得</b>套用本夹具，应由用例自己
 * {@code useContext} 或 {@code clearContext} 表达。
 *
 * <p>
 * 作用域按用例开启、在 {@code @AfterEach} 关闭（同线程），不会把身份泄漏给后续用例。
 * 需要<b>字段初始化阶段</b>就有身份的类（字段里直接建注册表/写出器）用不了本夹具，
 * 应自行声明 {@code SafeCloseable} 字段并在 {@code @AfterEach} 关闭。
 */
public final class TenantContextExtension implements BeforeEachCallback, AfterEachCallback {

	/** 测试统一租户（与既有 conformance 夹具一致）。 */
	public static final long TENANT_ID = 1L;

	/** 测试统一用户（与既有 conformance 夹具一致）。 */
	public static final long USER_ID = 101L;

	private static final ExtensionContext.Namespace NAMESPACE = ExtensionContext.Namespace
		.create(TenantContextExtension.class);

	@Override
	public void beforeEach(ExtensionContext context) {
		context.getStore(NAMESPACE).put(RequestContextUtils.SafeCloseable.class,
				RequestContextUtils.useContext(TENANT_ID, USER_ID));
	}

	@Override
	public void afterEach(ExtensionContext context) {
		RequestContextUtils.SafeCloseable scope = context.getStore(NAMESPACE)
			.remove(RequestContextUtils.SafeCloseable.class, RequestContextUtils.SafeCloseable.class);
		if (scope != null) {
			scope.close();
		}
	}

}
