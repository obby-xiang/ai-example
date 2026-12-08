package com.example.configmgr.ai.memory;

import java.time.Duration;
import java.util.List;

import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code deleteByConversationId} 的 Cluster 安全契约（R1-04 + fix round 1）。
 *
 * <p>删除不再做「数据键 + 全局索引」两键 Lua（Cluster 下必然 {@code CROSSSLOT}），而是：
 * <b>tagged 单键 DEL → legacy 单键 DEL → 索引单键 SREM</b>。三条都是单键命令，任何一条都不跨槽；
 * SREM 让索引在删除时立即收敛，避免 {@code chat:mem:__ids__} 随会话数无界增长。
 */
class RedisChatMemoryRepositoryDeleteTest {

	private static final String CID = "s-1";

	private static final String LEGACY_KEY = "chat:mem:s-1";

	private final FakeMemoryRedis fake = new FakeMemoryRedis();

	private final RedisChatMemoryRepository repository = new RedisChatMemoryRepository(this.fake.redis,
			new MessageJsonCodec(), Duration.ofHours(6));

	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void bindIdentity() {
		this.identity = RequestContextUtils.useContext(1L, 101L);
	}

	@AfterEach
	void releaseIdentity() {
		if (this.identity != null) {
			this.identity.close();
			this.identity = null;
		}
	}

	@Test
	void deleteClearsTaggedLegacyAndIndexAndKeepsTombstoneCounters() {
		this.fake.enableClusterMode();
		String versionKey = this.repository.keyFor(CID) + RedisChatMemoryRepository.VERSION_SUFFIX;
		String generationKey = this.repository.keyFor(CID) + RedisChatMemoryRepository.GENERATION_SUFFIX;
		this.fake.lists.put(this.repository.keyFor(CID),
				new java.util.concurrent.CopyOnWriteArrayList<>(List.of("tagged")));
		this.fake.lists.put(LEGACY_KEY, new java.util.concurrent.CopyOnWriteArrayList<>(List.of("legacy")));
		this.fake.values.put(versionKey, "7");

		this.repository.deleteByConversationId(CID);

		assertFalse(this.fake.hasKey(this.repository.keyFor(CID)), "tagged 键应删除");
		assertTrue(this.fake.hasKey(LEGACY_KEY), "裸 legacy 键不属于当前命名空间，删除不再触碰它");
		assertEquals(1, this.fake.scriptCalls.get(),
				"清空必须是一条同槽脚本（删数据 + 推进代次/版本 + 续 TTL 原子完成），不得拆成多条命令");
		assertEquals(List.of(this.repository.keyFor(CID)), this.fake.deletedKeys,
				"只删当前命名空间的数据键；计数器与裸 legacy 不删");
		assertEquals("8", this.fake.values.get(versionKey), "清空要推进合并版本：清空前的 expected 版本一律失效");
		assertEquals("1", this.fake.values.get(generationKey), "清空要推进代次（tombstone）");
		assertEquals(java.time.Duration.ofHours(8), this.fake.expiry(versionKey), "版本键保留并续内容 TTL");
		assertEquals(java.time.Duration.ofHours(8), this.fake.expiry(generationKey), "代次键保留并续内容 TTL");
	}


	@Test
	void dataKeyCarriesSessionHashTag() {
		assertEquals("chat:mem:1:101:{s-1}", this.repository.keyFor(CID));
	}

	@Test
	void blankConversationIdIsRejectedWithoutTouchingRedis() {
		assertThrows(IllegalArgumentException.class, () -> this.repository.deleteByConversationId(""));
		assertThrows(IllegalArgumentException.class, () -> this.repository.deleteByConversationId("   "));
		assertThrows(IllegalArgumentException.class, () -> this.repository.deleteByConversationId(null));
		assertEquals(0, this.fake.deletes.get());
	}

}
