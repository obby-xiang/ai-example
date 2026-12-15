package com.example.configmgr.ai.run;

import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class RunRegistryTerminalRecycleTest {

	private static final String RUN_ID = TestRunIds.of("s-1", "terminal-recycle");

	private final InMemoryRunStore store = new InMemoryRunStore();

	private RequestContextUtils.SafeCloseable identityScope;

	@BeforeEach
	void enterIdentity() {
		this.identityScope = RequestContextUtils.useContext(1L, 101L);
	}

	@AfterEach
	void leaveIdentity() {
		if (this.identityScope != null) {
			this.identityScope.close();
		}
	}

	@Test
	void terminalCompletionReleasesTheRegistryEntry() {
		RunRegistry registry = TestRunRegistryFactory.create(this.store, null);
		SseChatEmitter out = registry.of(RUN_ID);
		FrameWire wire = FrameWire.attachTo(out);

		out.start("s-1");
		assertThat(registry.find(RUN_ID)).isSameAs(out);
		assertThat(registry.hasLiveSubscriber(RUN_ID)).isTrue();

		out.complete();

		assertThat(wire.size()).isEqualTo(1);
		assertThat(registry.find(RUN_ID)).isNull();
		assertThat(registry.hasLiveSubscriber(RUN_ID)).isFalse();
	}

	@Test
	void subscriberDetachWithoutTerminalKeepsTheEmitterForReattach() {
		RunRegistry registry = TestRunRegistryFactory.create(this.store, null);
		SseChatEmitter out = registry.of(RUN_ID);
		FrameWire wire = FrameWire.attachTo(out);

		out.start("s-1");
		int before = out.subscriberCount();
		out.completeSubscriptions();

		assertThat(before).isEqualTo(1);
		assertThat(wire.size()).isEqualTo(1);
		assertThat(out.subscriberCount()).isZero();
		assertThat(registry.find(RUN_ID)).isSameAs(out);
	}

	@Test
	void closeReleasesTheCurrentIdentityEntry() {
		RunRegistry registry = TestRunRegistryFactory.create(this.store, null);
		SseChatEmitter out = registry.of(RUN_ID);

		registry.close(RUN_ID);

		assertThat(registry.find(RUN_ID)).isNull();
		assertThat(out.isTerminating()).isTrue();
	}

}
