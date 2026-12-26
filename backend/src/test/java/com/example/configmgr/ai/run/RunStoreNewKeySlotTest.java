package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * RunStore 新键形 {@code prefix{tenant:user}:run:<runId>} 的 deleteRun 全键同槽与租约解析。
 */
class RunStoreNewKeySlotTest {

    private static final String RUN_ID = "run-new-key";
    private static final String OTHER_RUN = "run-new-key-other";

    private final FakeLeaseRedis fake = new FakeLeaseRedis();
    private final AiProperties properties = new AiProperties();
    private final RunStore store = new RunStore(this.fake.redis, this.properties);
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
    void deleteRunSendsAllFourteenKeysInOneSameSlotCommand() {
        this.fake.enableClusterMode();
        Set<String> expected = new LinkedHashSet<>(List.of(this.store.runKey(RUN_ID),
                this.store.runStateKey(RUN_ID), this.store.pendingKey(RUN_ID), this.store.claimKey(RUN_ID),
                this.store.ledgerKey(RUN_ID), this.store.idemKey(RUN_ID), this.store.seqKey(RUN_ID),
                this.store.xeventsKey(RUN_ID), this.store.runLeaseKey(RUN_ID), this.store.fenceKey(RUN_ID),
                this.store.reqKey(RUN_ID), this.store.decidedKey(RUN_ID), this.store.runLeaseEpochKey(RUN_ID),
                AiTaskCreationStore.runSlotKey(RUN_ID)));
        assertThat(expected).hasSize(14);
        assertThat(expected).allSatisfy(key -> assertThat(key).contains("{1:101}:run:"));
        int slot = FakeLeaseRedis.slot(this.store.runKey(RUN_ID));
        assertThat(expected).allSatisfy(key -> assertThat(FakeLeaseRedis.slot(key)).isEqualTo(slot));

        this.store.deleteRun(RUN_ID);

        assertThat(this.fake.lastDeletedKeys).hasSize(14);
        assertThat(new LinkedHashSet<>(this.fake.lastDeletedKeys)).isEqualTo(expected);
    }

    @Test
    void leaseRunRefParsesNewShapeAndEpochKeyMatchesRunStore() {
        String leaseKey = this.store.runLeaseKey(RUN_ID);
        assertThat(leaseKey).isEqualTo("ai:lease:run:{1:101}:run:" + RUN_ID);
        assertThat(RunStore.runIdFromLeaseKey(leaseKey)).isEqualTo(RUN_ID);
        assertThat(RunStore.runRefFromLeaseKey(leaseKey).identity().tenantId()).isEqualTo(1L);
        assertThat(RunStore.runRefFromLeaseKey(leaseKey).identity().userId()).isEqualTo(101L);
        assertThat(LeaseService.epochKeyFor(leaseKey)).isEqualTo(this.store.runLeaseEpochKey(RUN_ID));
        assertThat(LeaseService.epochKeyFor(this.store.runLeaseKey(OTHER_RUN)))
                .isNotEqualTo(this.store.runLeaseEpochKey(RUN_ID))
                .isEqualTo(this.store.runLeaseEpochKey(OTHER_RUN));
        assertThat(RunStore.runIdFromLeaseKey("ai:lease:run:{1:101:run:" + RUN_ID + "}")).isNull();
    }
}
