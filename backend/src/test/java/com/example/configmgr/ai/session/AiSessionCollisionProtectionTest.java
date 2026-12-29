package com.example.configmgr.ai.session;

import com.example.configmgr.ai.config.AiProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 撞号保护：新号落在<b>已存在的会话键</b>上时，{@code register} 只能报告 EXISTED，
 * <b>不得重写会话记录、不得覆盖版本、不得续期 TTL</b>（旧会话的归属、历史与 TTL 不能被另一个号改写）。
 *
 * <p>发号方（{@code POST /api/ai/session}）据"已存在"<b>有界重取号</b>（最多
 * {@code AiSessionController.SESSION_ID_ATTEMPTS} 次，每次重新向 {@code IdGenerator} 取号）；
 * 重取到上界仍撞号才返回 503，而不是"登记成功"——静默覆盖等于把两个会话合并成一个。
 */
class AiSessionCollisionProtectionTest {

	private static final long TENANT = 1L;

	private static final long USER = 101L;

	private static final String SESSION = "1700000000000007000";

	private final PurgeFakeRedis fake = new PurgeFakeRedis();

	private final AiSessionService sessions = new AiSessionService(this.fake.redis,
			new AiProperties());

	@Test
	void registerDoesNotOverwriteAnExistingSessionRecord() {
		String key = AiSessionService.keyFor(SESSION, TENANT, USER);
		String existing = "{\"sessionId\":\"" + SESSION
				+ "\",\"lastActivity\":\"2026-10-29T00:00:00Z\",\"rounds\":7,\"tenantId\":1,\"userId\":101}";
		this.fake.strings.put(key, existing);
		this.fake.ttls.put(key, Duration.ofMinutes(1));

		AiSessionService.Registration registration = this.sessions.register(SESSION, TENANT, USER);

		assertThat(registration).as("已存在的号必须报告 EXISTED，发号方据此换号")
			.isEqualTo(AiSessionService.Registration.EXISTED);
		assertThat(this.fake.strings).as("撞号不得重写旧会话记录（归属/历史保持原样）").containsEntry(key, existing);
		assertThat(this.fake.ttls.get(key)).as("撞号不得续期：原 1 分钟 TTL 保持不变").isEqualTo(Duration.ofMinutes(1));
	}

}
