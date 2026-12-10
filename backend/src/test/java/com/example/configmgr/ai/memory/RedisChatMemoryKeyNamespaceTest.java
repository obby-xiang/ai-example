package com.example.configmgr.ai.memory;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantContextExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.ai.chat.messages.UserMessage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * <b>记忆键命名空间不得互相穿透</b>（会话记忆键修复批）。
 *
 * <h2>键形</h2>
 * 数据键 = {@code chat:mem:<tenantId>:<userId>:{<escapedId>}}：身份段与转义后的会话 id 都在键里。
 * 同一身份下，{@code "{x}"}（转义为 {@code %7Bx%7D}）与 {@code x} 必须是两个键；同一会话 id 在
 * 不同租户/用户下也必须是两个键。读、写、删都只碰当前身份 + 当前 id 拼出的那一个键。
 *
 * <h2>本批口径</h2>
 * 特殊 id（带花括号、酷似保留索引名）不是通配符：它们只操作自己的键，另一个会话的数据一个字节都
 * 不动。跨身份隔离由用例内 {@code useContext} 显式表达，类级身份由
 * {@link TenantContextExtension} 提供。
 */
@ExtendWith(TenantContextExtension.class)
class RedisChatMemoryKeyNamespaceTest {

	/** 被保护的另一个会话：{@code "{x}"} 的转义键不得与 {@code x} 互相穿透。 */
	private static final String VICTIM = "x";

	private static final String BRACED = "{x}";

	private final FakeMemoryRedis fake = new FakeMemoryRedis();

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final RedisChatMemoryRepository repository = new RedisChatMemoryRepository(this.fake.redis, this.codec,
			Duration.ofHours(6));

	@Test
	void bracedSessionIdReadsNothingFromTheSessionItCollidesWith() {
		seedVictimMemory();

		assertEquals(List.of(), this.repository.findByConversationId(BRACED),
				"sessionId=\"{x}\" 不得读到会话 x 的记忆（legacy 键撞了 x 的 tagged 键）");
		assertNotEquals(this.repository.keyFor(BRACED), this.repository.keyFor(VICTIM),
				"带括号的 sessionId 不得与会话 x 共用同一 tagged 键");
	}

	@Test
	void bracedSessionIdDeleteKeepsTheCollidingSessionMemoryAndIndex() {
		seedVictimMemory();

		this.repository.deleteByConversationId(BRACED);

		assertTrue(this.fake.hasKey(tagged(VICTIM)), "会话 x 的记忆键必须保留");
		assertFalse(this.fake.deletedKeys.contains(tagged(VICTIM)), "不得对 x 的键发 DEL");
	}

	@Test
	void bracedSessionIdWriteKeepsTheCollidingSessionMemory() {
		List<String> seeded = seedVictimMemory();

		this.repository.saveAll(BRACED, List.of(new UserMessage("mine")));

		assertEquals(seeded, this.fake.list(tagged(VICTIM)),
				"会话 x 的记忆内容必须原样保留（写侧清理 legacy 时不得删到 x 的键）");
		assertFalse(this.fake.list(this.repository.keyFor(BRACED)).isEmpty(), "\"{x}\" 自己的 tagged 键写入成功");
	}

	@Test
	void reservedIndexNameIsTreatedAsAPlainConversationKeyOnly() {
		seedVictimMemory();
		String ownKey = tagged("__ids__");
		this.fake.lists.put(ownKey,
				new CopyOnWriteArrayList<>(this.codec.serializeAll(List.of(new UserMessage("index-lookalike")))));

		this.repository.deleteByConversationId("__ids__");

		assertTrue(this.fake.hasKey(tagged(VICTIM)), "删除 __ids__ 不得牵连会话 x 的记忆");
		assertFalse(this.fake.deletedKeys.contains(tagged(VICTIM)), "不得对 x 的键发 DEL");
		assertFalse(this.fake.hasKey(ownKey), "只删除 __ids__ 自己的键");
	}

	@Test
	void reservedIndexNameWriteOnlyTouchesItsOwnConversation() {
		seedVictimMemory();

		this.repository.saveAll("__ids__", List.of(new UserMessage("index-lookalike")));

		assertTrue(this.fake.hasKey(tagged(VICTIM)), "写回 __ids__ 不得动会话 x 的键");
		assertFalse(this.fake.list(tagged("__ids__")).isEmpty(), "只写 __ids__ 自己的键");
	}

	@Test
	void sameConversationIdUnderAnotherIdentityUsesADistinctKey() {
		this.repository.saveAll("s-1", List.of(new UserMessage("tenant-1")));
		String ownKey = tagged("s-1");

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(2L, 202L)) {
			assertNotEquals(ownKey, this.repository.keyFor("s-1"),
					"同一会话 id 在不同身份下必须落在不同键");
			assertEquals(List.of(), this.repository.findByConversationId("s-1"),
					"另一身份不得读到本会话的历史");
			this.repository.saveAll("s-1", List.of(new UserMessage("tenant-2")));
		}

		assertEquals(List.of("tenant-1"),
				this.repository.findByConversationId("s-1").stream()
					.map(org.springframework.ai.chat.messages.Message::getText).toList(),
				"另一身份的写入不得覆盖本会话的历史");
	}

	private List<String> seedVictimMemory() {
		List<String> payload = this.codec.serializeAll(List.of(new UserMessage("victim")));
		this.fake.lists.put(tagged(VICTIM), new CopyOnWriteArrayList<>(payload));
		return payload;
	}

	private String tagged(String conversationId) {
		return this.repository.keyFor(conversationId);
	}

}
