package com.example.configmgr.ai.memory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.AiStateUnavailableException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RedisChatMemoryWindowBudgetTest {

	private static final int BUDGET = 4096;

	private static final String CID = "s-window-budget";

	private static final String KEY = "chat:mem:1:101:{" + CID + "}";

	private static final MemoryTurn RUN = new MemoryTurn("run-a", 1_000L);

	private final FakeMemoryRedis fake = new FakeMemoryRedis();

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final RedisChatMemoryRepository repository = new RedisChatMemoryRepository(this.fake.redis,
			this.codec, Duration.ofHours(6));

	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void setUp() {
		this.identity = RequestContextUtils.useContext(1L, 101L);
	}

	@AfterEach
	void tearDown() {
		this.identity.close();
	}

	@Test
	void emptyWindowReadsEmpty() {
		assertThat(this.repository.findByConversationId(CID)).isEmpty();
		assertThat(this.repository.readWindow(CID).messages()).isEmpty();
	}

	@Test
	void completeWindowBeyondMaxMessagesIsPreservedWithoutTruncation() {
		List<Message> messages = new ArrayList<>();
		for (int i = 0; i < 45; i++) {
			messages.add(new UserMessage("m-" + i));
		}
		this.repository.saveAll(CID, messages);

		assertThat(this.repository.findByConversationId(CID)).hasSize(45);
		assertThat(this.repository.readWindow(CID).messages()).hasSize(45);
	}

	@Test
	void exactlyBudgetAndOverBudgetSentinelBehaveAsBoundedCompleteWindow() {
		String one = this.codec.serializeAll(List.of(new UserMessage("m"))).get(0);
		List<String> atBudget = new ArrayList<>();
		for (int i = 0; i < BUDGET; i++) {
			atBudget.add(one);
		}
		this.fake.lists.put(KEY, new CopyOnWriteArrayList<>(atBudget));

		assertThat(this.repository.findByConversationId(CID)).hasSize(BUDGET);
		assertThat(this.repository.readWindow(CID).messages()).hasSize(BUDGET);

		List<String> overBudget = new ArrayList<>(atBudget);
		overBudget.add(one);
		this.fake.lists.put(KEY, new CopyOnWriteArrayList<>(overBudget));

		assertThatThrownBy(() -> this.repository.findByConversationId(CID))
			.isInstanceOf(AiStateUnavailableException.class);
		assertThatThrownBy(() -> this.repository.readWindow(CID))
			.isInstanceOf(AiStateUnavailableException.class);
	}

	@Test
	void overBudgetMergeFailsBeforeStagingOrCas() {
		String one = this.codec.serializeAll(List.of(new UserMessage("m"))).get(0);
		List<String> overBudget = new ArrayList<>();
		for (int i = 0; i < BUDGET + 1; i++) {
			overBudget.add(one);
		}
		this.fake.lists.put(KEY, new CopyOnWriteArrayList<>(overBudget));
		this.fake.resetCounters();

		assertThatThrownBy(() -> this.repository.isRunUpserted(CID, RUN, List.of(new UserMessage("incoming")), 40, true))
			.isInstanceOf(AiStateUnavailableException.class);

		assertThat(this.fake.pushes.get()).as("超额读取须在 staging 写入前失败").isZero();
		assertThat(this.fake.scriptCalls.get()).isZero();
		assertThat(this.fake.renames.get()).isZero();
		assertThat(this.fake.lists.get(KEY)).hasSize(BUDGET + 1);
	}

}
