package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.ConversationSnapshot;
import com.example.configmgr.ai.fact.FactAccessException;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunKeyScope;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.common.AiStateUnavailableException;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;

import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * B3b 会话单飞（claim-coordinator）的<b>行为契约</b>测试。
 *
 * <h2>返修轮契约（R30）</h2>
 * owner 校验只走 {@code ConversationFactStore.ownerAccess} 的 meta-only 结果
 * （OWNED/NOT_FOUND/EXPIRED/PURGING），不得全量 {@code load}；正常不存在/跨身份/过期/清理中
 * 不 WARN；schema 与基础设施不可确认按 UNAVAILABLE/false 映射并 WARN+Throwable；null token
 * 在任何 owner 读取或 Redis 访问之前抛 IllegalArgumentException；release 无论成功失败都
 * 经 try/finally 停止该 token 的续租任务。
 *
 * <h2>契约来源</h2>
 * R29（{@code docs/delivery/ai-dialogue-architecture-rulings-2026-12-13.md}）与
 * {@code .superpowers/sdd/2026-12-12-ai-dialogue-target-implementation/task-B3-implementation.md} §B3b：
 * 每 conversationId 一把 claim；键 {@code ai:v1:{c:<cid>}:claim} 与 {@code ...:claim:fence} 同槽，
 * 计数器复用 {@link LeaseService#EPOCH_PREFIX}；Redis 值 {@code <fence>|<ownerToken>}；TTL 60s、
 * 续租 20s；第二次 tryClaim（含同 owner 重试）返回 empty；UNAVAILABLE 失败关闭；
 * 续租/释放同时校验 owner+fence；expiresAt 由协调器时钟生成，Redis TTL 是失效权威。
 *
 * <h2>为什么不是 mock 断言</h2>
 * 用例驱动真实 {@link LeaseService} + {@code FakeLeaseRedis}（按脚本标记复刻 Lua 语义、复刻
 * Cluster 槽算法、可控时钟），断言落在<b>Redis 键值/TTL/fence/槽</b>与调度器真实登记上，
 * 不验证"调用了几次 mock"。
 *
 * <h2>构造器与 owner 校验</h2>
 * {@code new ClaimCoordinator(LeaseService, ConversationFactStore, LongSupplier clock)}；
 * owner 校验走 {@code ConversationFactStore.ownerAccess(String)}（结果为
 * {@code OwnerAccess.OWNED/NOT_FOUND/EXPIRED/PURGING}），全量 {@code load/loadTail}
 * 一旦被调用即失败。
 */
class ClaimCoordinatorTest {

    private static final String CID = "conv-b3b";

    private static final String OWNER_A = "owner-a";

    private static final String OWNER_B = "owner-b";

    private static final Duration CLAIM_TTL = Duration.ofSeconds(60);

    private static final Duration RENEW_INTERVAL = Duration.ofSeconds(20);

    private final FakeLeaseRedis fake = new FakeLeaseRedis();

    private final AiProperties properties = new AiProperties();

    private final FakeRenewScheduler renewScheduler = new FakeRenewScheduler();

    private final LeaseService leases = new LeaseService(this.fake.redis, this.properties, this.renewScheduler,
            "inst-b3b");

    private final MetaOnlyFactStore facts = new MetaOnlyFactStore();

    private ClaimCoordinator coordinator;

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        // 会话必须已登记：MetaOnlyFactStore#ownerAccess 只在会话已创建时返回 OWNED。
        this.facts.create(CID, Instant.now());
        this.coordinator = new ClaimCoordinator(this.leases, this.facts, this.fake::nowMs);
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    private String claimKey() {
        return ConversationFactStore.baseKey(CID) + ":claim";
    }

    private String claimFenceKey() {
        return ConversationFactStore.baseKey(CID) + ":claim:fence";
    }

    private String claimEpochKey() {
        // 计数器必须与 claim 键同槽（{c:<cid>}），不能退化成 {<cid>} 的另一槽。
        return ClaimCoordinator.claimEpochKey(CID);
    }

    private ClaimRequest request(String runId, String kind, String ownerToken) {
        return new ClaimRequest(CID, runId, kind, ownerToken);
    }

    private ClaimToken claim(String runId, String kind, String ownerToken) {
        return this.coordinator.tryClaim(request(runId, kind, ownerToken))
                .orElseThrow(() -> new AssertionError("claim 应成功：" + runId + "/" + kind + "/" + ownerToken));
    }

    /**
     * 每 conversationId 只有一把：同会话不同 runId/kind 的第二次 claim 必须 empty。
     *
     * <p>契约：{@code tryClaim} 按 conversationId 单飞，{@code (runId,kind)} 只作诊断；
     * 实现复用 {@code LeaseService.acquireFenced} 的同槽 claim/fence/计数器键，不自拼异槽键。
     */
    @Test
    void tryClaimConversationSingleFlightAcrossRunAndKind() {
        ClaimToken first = claim("run-a", "run", OWNER_A);
        String epochBefore = this.fake.string(claimEpochKey());
        assertThat(epochBefore).isNotNull();

        Optional<ClaimToken> second = this.coordinator.tryClaim(request("run-b", "compaction", OWNER_B));

        assertThat(second).as("runId/kind 只作诊断，不得分键").isEmpty();
        assertThat(this.fake.string(claimKey())).isEqualTo(first.fence() + "|" + OWNER_A);
        assertThat(this.fake.string(claimEpochKey())).isEqualTo(epochBefore);
        assertThat(this.fake.expiry(claimKey())).isEqualTo(CLAIM_TTL);
    }

    /**
     * claim 计数器与 run 计数器必须各成一条线：claim 后缀是 {@code :claim}，run 后缀是完整 runId。
     *
     * <p>契约：{@code epochKeyFor} 在会话 tag 后接完整后缀（claim 为 {@code :claim}，run 为
     * {@code :<runId>}）。同会话取得 claim 后再抢 run 租约，不得复用或推进 claim 的 fence 线；
     * 反过来 claim 的取号也不得推进任何 run 的计数器。
     */
    @Test
    void claimCounterIsIndependentOfRunCounter() {
        String runId = TestRunIds.of(CID, "claim-vs-run");
        RunStore store = new RunStore(this.fake.redis, this.properties, this.leases);
        String tag = RunKeyScope.tag(runId);

        ClaimToken claim = claim(runId, "run", OWNER_A);

        String claimEpoch = claimEpochKey();
        String runEpoch = store.runLeaseEpochKey(runId);

        assertThat(claimEpoch).as("claim 计数器 = tag + :claim")
            .isEqualTo(LeaseService.EPOCH_PREFIX + tag + ":claim");
        assertThat(runEpoch).as("run 计数器 = tag + :<runId>")
            .isEqualTo(LeaseService.EPOCH_PREFIX + tag + ":" + runId);
        assertThat(claimEpoch).as("claim 与 run 不得共用一个计数器键").isNotEqualTo(runEpoch);
        assertThat(this.fake.string(claimEpoch)).isEqualTo(String.valueOf(claim.fence()));

        LeaseService.Lease lease = store.tryAcquireRunLease(runId).orElseThrow();

        assertThat(lease.epoch()).as("run 计数器从自己的线起算").isEqualTo(1L);
        assertThat(this.fake.string(runEpoch)).isEqualTo("1");
        assertThat(this.fake.string(claimEpoch)).as("run 取号不得推进 claim 计数器")
            .isEqualTo(String.valueOf(claim.fence()));
        assertThat(this.fake.string(claimKey())).isEqualTo(claim.fence() + "|" + OWNER_A);
    }

    /**
     * 同 owner 的第二次 tryClaim（含网络重试）也返回 empty：{@code created=false} 的可重入不算成功。
     *
     * <p>契约：只有 {@code ACQUIRED} 且 {@code created=true} 才返回 token；同 owner 的重试
     * （{@code created=false}）必须返回 empty，不得因可重入拿到第二个 token。
     */
    @Test
    void tryClaimSameOwnerRetryReturnsEmpty() {
        ClaimToken first = claim("run-a", "run", OWNER_A);
        String valueBefore = this.fake.string(claimKey());
        String epochBefore = this.fake.string(claimEpochKey());
        Duration ttlBefore = this.fake.expiry(claimKey());
        Long deadlineBefore = this.fake.deadlines.get(claimKey());

        Optional<ClaimToken> retry = this.coordinator.tryClaim(request("run-a", "run", OWNER_A));

        assertThat(retry).isEmpty();
        assertThat(this.fake.string(claimKey())).isEqualTo(valueBefore);
        assertThat(this.fake.string(claimEpochKey())).isEqualTo(epochBefore);
        assertThat(this.fake.expiry(claimKey())).isEqualTo(ttlBefore);
        assertThat(this.fake.deadlines.get(claimKey())).isEqualTo(deadlineBefore);
        assertThat(first.fence()).isPositive();
    }

    /**
     * 60s 过期后可被新 owner 接管，且 fence 严格增大；旧 owner 既不能续也不能释放。
     *
     * <p>契约：fence 取自独立同槽计数器，过期接管后严格增大；旧 token 的续租与释放都因
     * owner+fence 不匹配而失败，不得续期或删除新租约。
     */
    @Test
    void tryClaimAfterExpiryGetsHigherFence() {
        ClaimToken first = claim("run-a", "run", OWNER_A);
        this.fake.advanceTime(CLAIM_TTL.plusSeconds(1));

        ClaimToken second = claim("run-b", "run", OWNER_B);

        assertThat(second.fence()).isGreaterThan(first.fence());
        assertThat(this.fake.string(claimKey())).isEqualTo(second.fence() + "|" + OWNER_B);

        ClaimRenewal oldRenew = this.coordinator.renew(CID, first);
        assertThat(oldRenew.status()).isEqualTo(ClaimRenewal.Status.LOST);
        assertThat(this.coordinator.release(CID, first)).isFalse();
        assertThat(this.fake.string(claimKey())).isEqualTo(second.fence() + "|" + OWNER_B);
    }

    /**
     * Redis 不可确认时必须抛 {@link AiStateUnavailableException}，不得折成 empty 或伪成功。
     *
     * <p>契约：{@code AcquireOutcome.UNAVAILABLE} 必须抛 {@link AiStateUnavailableException}，
     * 不得折成 empty 或伪成功，也不得留下 claim/fence 键。
     */
    @Test
    void tryClaimUnavailableFailsClosed() {
        this.fake.goDown();

        assertThatThrownBy(() -> this.coordinator.tryClaim(request("run-a", "run", OWNER_A)))
                .isInstanceOf(AiStateUnavailableException.class);

        this.fake.heal();
        assertThat(this.fake.string(claimKey())).isNull();
        assertThat(this.fake.string(claimFenceKey())).isNull();
    }

    /**
     * 续租只认 owner+fence：异 owner 与错 fence 都必须 LOST，且不延长 TTL、不改值。
     *
     * <p>契约：renew 同时校验 ownerToken 与 fence，两类错配都返回 LOST，且失败路径不 PEXPIRE。
     */
    @Test
    void renewRequiresMatchingOwnerAndFence() {
        ClaimToken token = claim("run-a", "run", OWNER_A);
        String value = this.fake.string(claimKey());
        Long deadlineBefore = this.fake.deadlines.get(claimKey());

        ClaimRenewal foreignOwner = this.coordinator.renew(CID,
                new ClaimToken(OWNER_B, token.fence(), token.expiresAt()));
        assertThat(foreignOwner.status()).isEqualTo(ClaimRenewal.Status.LOST);

        ClaimRenewal wrongFence = this.coordinator.renew(CID,
                new ClaimToken(OWNER_A, token.fence() + 1, token.expiresAt()));
        assertThat(wrongFence.status()).isEqualTo(ClaimRenewal.Status.LOST);

        assertThat(this.fake.string(claimKey())).isEqualTo(value);
        assertThat(this.fake.deadlines.get(claimKey())).isEqualTo(deadlineBefore);
        assertThat(this.fake.expiry(claimKey())).isEqualTo(CLAIM_TTL);

        ClaimRenewal valid = this.coordinator.renew(CID, token);
        assertThat(valid.status()).isEqualTo(ClaimRenewal.Status.RENEWED);
    }

    /**
     * 续租成功返回同 owner/fence、但 expiresAt 前移的新 token；Redis TTL 仍为 60s。
     *
     * <p>契约：expiresAt 由协调器注入时钟生成（now+60s）；续租返回同 owner/fence 的新 token，
     * Redis TTL 仍为 60s。
     */
    @Test
    void renewReturnsUpdatedExpiresAt() {
        long claimedAtMs = this.fake.nowMs();
        ClaimToken token = claim("run-a", "run", OWNER_A);
        assertThat(token.expiresAt()).isEqualTo(Instant.ofEpochMilli(claimedAtMs).plus(CLAIM_TTL));

        this.fake.advanceTime(RENEW_INTERVAL);
        ClaimRenewal renewal = this.coordinator.renew(CID, token);

        assertThat(renewal.status()).isEqualTo(ClaimRenewal.Status.RENEWED);
        assertThat(renewal.token()).isNotNull();
        assertThat(renewal.token().ownerToken()).isEqualTo(OWNER_A);
        assertThat(renewal.token().fence()).isEqualTo(token.fence());
        assertThat(renewal.token().expiresAt()).isEqualTo(Instant.ofEpochMilli(this.fake.nowMs()).plus(CLAIM_TTL));
        assertThat(renewal.token().expiresAt()).isAfter(token.expiresAt());
        assertThat(this.fake.deadlines.get(claimKey())).isEqualTo(this.fake.nowMs() + CLAIM_TTL.toMillis());
        assertThat(this.fake.expiry(claimKey())).isEqualTo(CLAIM_TTL);
    }

    /**
     * LOST 后旧持有者不得再写：不能续、不能删、不能改 TTL；UNAVAILABLE 不伪报成功。
     *
     * <p>契约：LOST 后旧持有者不能再续、不能删、不能改 TTL；UNAVAILABLE 返回空 token，
     * 不得伪报 RENEWED。
     */
    @Test
    void renewLostStopsWrites() {
        ClaimToken first = claim("run-a", "run", OWNER_A);
        this.fake.advanceTime(CLAIM_TTL.plusSeconds(1));
        ClaimToken takeover = claim("run-b", "run", OWNER_B);
        String takeoverValue = this.fake.string(claimKey());
        Long deadlineBefore = this.fake.deadlines.get(claimKey());

        ClaimRenewal lost = this.coordinator.renew(CID, first);
        assertThat(lost.status()).isEqualTo(ClaimRenewal.Status.LOST);
        assertThat(this.coordinator.release(CID, first)).isFalse();
        assertThat(this.fake.string(claimKey())).isEqualTo(takeoverValue);
        assertThat(this.fake.deadlines.get(claimKey())).isEqualTo(deadlineBefore);

        this.fake.failRenew(true);
        ClaimRenewal unavailable = this.coordinator.renew(CID, takeover);
        assertThat(unavailable.status()).isEqualTo(ClaimRenewal.Status.UNAVAILABLE);
        assertThat(unavailable.token()).isNull();
        assertThat(this.fake.string(claimKey())).isEqualTo(takeoverValue);
        this.fake.failRenew(false);
    }

    /**
     * 释放是 compare-and-delete：异 owner、错 fence 都不删；正确 token 才删，且不动 fence。
     *
     * <p>契约：release 是 owner+fence 的 compare-delete；错配不删，正确 token 才删，且不动 fence。
     */
    @Test
    void releaseComparesOwnerAndFence() {
        ClaimToken token = claim("run-a", "run", OWNER_A);
        String value = this.fake.string(claimKey());
        Long deadline = this.fake.deadlines.get(claimKey());

        assertThat(this.coordinator.release(CID, new ClaimToken(OWNER_B, token.fence(), token.expiresAt())))
                .as("异 owner 不得删除他人 claim").isFalse();
        assertThat(this.coordinator.release(CID, new ClaimToken(OWNER_A, token.fence() + 1, token.expiresAt())))
                .as("错 fence 不得删除他人 claim").isFalse();
        assertThat(this.fake.string(claimKey())).isEqualTo(value);
        assertThat(this.fake.deadlines.get(claimKey())).isEqualTo(deadline);

        assertThat(this.coordinator.release(CID, token)).isTrue();
        assertThat(this.fake.string(claimKey())).isNull();
        assertThat(this.fake.string(claimFenceKey())).isEqualTo(String.valueOf(token.fence()));
        assertThat(this.fake.templateDeletes.get()).as("释放必须走 Lua compare-delete，不得裸 DEL").isZero();
    }

    /**
     * claim 走 B1 owner 校验；三键必须同 {@code {c:<cid>}} 槽（Cluster 无 CROSSSLOT）。
     *
     * <p>契约：claim 先做 B1 owner 校验，且 claim/fence/计数器三键必须同 {@code {c:<cid>}} 槽
     * （Cluster 下整条 EVAL 不得 CROSSSLOT）；跨 tenant/user 必须被拒绝且不落 claim。
     */
    @Test
    void claimChecksOwnerAndSharesConversationSlot() {
        this.fake.enableClusterMode();

        ClaimToken token = claim("run-a", "run", OWNER_A);

        assertThat(this.fake.lastScriptKeys()).containsExactly(claimKey(), claimEpochKey(), claimFenceKey());
        assertThat(new HashSet<>(this.fake.lastScriptSlots)).hasSize(1);
        assertThat(this.fake.lastScriptSlots.get(0)).isEqualTo(FakeLeaseRedis.slot(claimKey()));
        assertThat(this.fake.string(claimKey())).isEqualTo(token.fence() + "|" + OWNER_A);
        assertThat(this.fake.string(claimEpochKey())).isEqualTo(String.valueOf(token.fence()));

        assertThat(this.coordinator.release(CID, token)).isTrue();
        this.identity.close();
        this.identity = RequestContextUtils.useContext(2L, 202L);

        boolean rejected;
        try {
            rejected = this.coordinator.tryClaim(request("run-a", "run", OWNER_B)).isEmpty();
        } catch (RuntimeException ex) {
            // 拒绝的具体错误载体未在 R29 冻结；本用例只钉"不得取得 claim"这一安全不变量。
            rejected = true;
        }
        assertThat(rejected).as("跨 tenant/user 的 claim 必须被拒绝").isTrue();
        assertThat(this.fake.string(claimKey())).isNull();
    }

    /**
     * 续租复用 LeaseService 有界调度，但间隔显式 20s；释放后不留任务。
     *
     * <p>契约：claim 显式使用 20s 续租间隔并复用同一有界调度器；release 后不残留续租任务。
     */
    @Test
    void renewSchedulerUses20sAndStops() {
        ClaimToken token = claim("run-a", "run", OWNER_A);

        assertThat(this.renewScheduler.interval()).as("claim 必须显式用 20s 续租间隔").isEqualTo(RENEW_INTERVAL);
        assertThat(this.renewScheduler.activeCount()).isEqualTo(1);

        this.fake.advanceTime(RENEW_INTERVAL);
        assertThat(this.renewScheduler.tick()).isEqualTo(1);
        assertThat(this.fake.renewCalls.get()).isEqualTo(1);
        assertThat(this.fake.string(claimKey())).isEqualTo(token.fence() + "|" + OWNER_A);
        assertThat(this.fake.expiry(claimKey())).isEqualTo(CLAIM_TTL);

        assertThat(this.coordinator.release(CID, token)).isTrue();
        assertThat(this.renewScheduler.activeCount()).as("释放后不得留续租任务").isZero();
    }

    /**
     * R30：释放脚本失败也必须停续租并精确摘掉本进程 held；Redis 键由原 60s TTL 收敛，
     * 到期后同 owner 可重新 claim 到更高 fence（旧 held 不得永久挡住重入）。
     */
    @Test
    void releaseFailureAllowsTtlExpiryAndSameOwnerReclaim() {
        ClaimToken first = claim("run-a", "run", OWNER_A);
        this.fake.failRelease(true);

        assertThat(this.coordinator.release(CID, first)).isFalse();

        assertThat(this.renewScheduler.activeCount()).as("release 失败也必须停止续租").isZero();
        assertThat(this.fake.string(claimKey())).as("Redis 键由原 TTL 收敛，不做伪删除")
                .isEqualTo(first.fence() + "|" + OWNER_A);
        assertThat(this.fake.expiry(claimKey())).isEqualTo(CLAIM_TTL);

        this.fake.failRelease(false);
        this.fake.advanceTime(CLAIM_TTL.plusSeconds(1));
        ClaimToken second = claim("run-a", "run", OWNER_A);
        assertThat(second.fence()).as("TTL 到期后同 owner 必须能重新 claim").isGreaterThan(first.fence());
    }

    /**
     * release 路径的 owner 读失败：返回 false、停止续租、WARN+Throwable，且不得把异常抛给调用方。
     */
    @Test
    void ownerFailureDuringReleaseStopsRenew() {
        ClaimToken token = claim("run-a", "run", OWNER_A);
        this.facts.failOwnerAccess(new AiStateUnavailableException("meta read down"));
        ListAppender<ILoggingEvent> appender = attachWarnAppender();
        try {
            assertThat(this.coordinator.release(CID, token)).isFalse();
            assertThat(this.renewScheduler.activeCount()).isZero();
            assertThat(this.fake.string(claimKey())).isEqualTo(token.fence() + "|" + OWNER_A);
            assertThat(this.fake.expiry(claimKey())).isEqualTo(CLAIM_TTL);
            assertWarnWithThrowable(appender, "release owner 读取故障必须 WARN");
        } finally {
            detachWarnAppender(appender);
        }
    }

    /**
     * owner 校验只能走 meta-only 读口：claim/renew/release 都不得调用全量 {@code load/loadTail}。
     *
     * <p>{@link MetaOnlyFactStore} 在 {@code load} 被调用时直接失败，因此 claim 能成功本身就证明
     * 走了 meta-only 路径；调用计数再钉住每个生命周期操作只校验一次。
     */
    @Test
    void ownerCheckUsesMetaOnlyRead() {
        ClaimToken token = claim("run-a", "run", OWNER_A);
        assertThat(this.coordinator.renew(CID, token).status()).isEqualTo(ClaimRenewal.Status.RENEWED);
        assertThat(this.coordinator.release(CID, token)).isTrue();

        assertThat(this.facts.loadCalls()).as("claim/renew/release 都不得全量读取历史").isZero();
        assertThat(this.facts.ownerAccessCalls()).as("每个生命周期操作一次 meta-only owner 校验")
                .isEqualTo(3);
    }

    /**
     * 跨 tenant/user 在 B1 统一表现为 NOT_FOUND：tryClaim 按 NOT_FOUND 失败、release 只返回 false，
     * 二者都不得 WARN（正常业务拒绝不是基础设施故障）。
     */
    @Test
    void crossOwnerIsNotFoundWithoutWarn() {
        ClaimToken token = claim("run-a", "run", OWNER_A);
        this.identity.close();
        this.identity = RequestContextUtils.useContext(2L, 202L);
        ListAppender<ILoggingEvent> appender = attachWarnAppender();
        try {
            assertThatThrownBy(() -> this.coordinator.tryClaim(request("run-a", "run", OWNER_B)))
                    .isInstanceOfSatisfying(FactAccessException.class,
                            ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.NOT_FOUND));
            assertThat(this.coordinator.release(CID, token)).as("跨身份 release 只返回 false").isFalse();
            assertThat(appender.list).as("正常 NOT_FOUND 不得 WARN").isEmpty();
            assertThat(this.fake.string(claimKey())).isEqualTo(token.fence() + "|" + OWNER_A);
        } finally {
            detachWarnAppender(appender);
        }
    }

    /**
     * renew 前的 owner 读失败：返回 UNAVAILABLE（本拍只读），WARN+Throwable，不产生 Redis 写，
     * 也不停止下一拍的有界重试。
     */
    @Test
    void renewOwnerReadFailureReturnsUnavailableAndWarns() {
        ClaimToken token = claim("run-a", "run", OWNER_A);
        Long deadline = this.fake.deadlines.get(claimKey());
        int renewCalls = this.fake.renewCalls.get();
        this.facts.failOwnerAccess(new DataAccessResourceFailureException("meta read down"));
        ListAppender<ILoggingEvent> appender = attachWarnAppender();
        try {
            ClaimRenewal renewal = this.coordinator.renew(CID, token);
            assertThat(renewal.status()).isEqualTo(ClaimRenewal.Status.UNAVAILABLE);
            assertThat(renewal.token()).isNull();
            assertThat(this.fake.renewCalls.get()).isEqualTo(renewCalls);
            assertThat(this.fake.deadlines.get(claimKey())).isEqualTo(deadline);
            assertThat(this.renewScheduler.activeCount()).as("一次读失败不得停掉下一拍重试").isEqualTo(1);
            assertWarnWithThrowable(appender, "renew owner 读取故障必须 WARN");
        } finally {
            detachWarnAppender(appender);
        }
    }

    /**
     * release 前的 owner 读失败：false + 停续租 + WARN+Throwable，且不得产生任何 Redis 写。
     */
    @Test
    void releaseOwnerReadFailureReturnsFalseStopsRenewAndWarns() {
        ClaimToken token = claim("run-a", "run", OWNER_A);
        int scripts = this.fake.scriptCalls.get();
        this.facts.failOwnerAccess(new DataAccessResourceFailureException("meta read down"));
        ListAppender<ILoggingEvent> appender = attachWarnAppender();
        try {
            assertThat(this.coordinator.release(CID, token)).isFalse();
            assertThat(this.renewScheduler.activeCount()).isZero();
            assertThat(this.fake.scriptCalls.get()).as("owner 读取失败不得再访问 Redis").isEqualTo(scripts);
            assertThat(this.fake.scriptDeletes.get()).isZero();
            assertThat(this.fake.string(claimKey())).isEqualTo(token.fence() + "|" + OWNER_A);
            assertWarnWithThrowable(appender, "release owner 读取故障必须 WARN");
        } finally {
            detachWarnAppender(appender);
        }
    }

    /**
     * null token 是调用方非法输入：必须在任何 owner 读取/Redis 访问之前抛 IllegalArgumentException，
     * 不得映射成 UNAVAILABLE。
     */
    @Test
    void renewNullTokenIsRejectedAsInvalidInput() {
        this.facts.failOwnerAccess(new DataAccessResourceFailureException("owner read must not happen"));

        assertThatThrownBy(() -> this.coordinator.renew(CID, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("claim token must not be null");

        assertThat(this.facts.ownerAccessCalls()).isZero();
        assertThat(this.fake.scriptCalls.get()).isZero();
    }

    /**
     * 同上：release(null) 同样是非法输入，不得返回 false 冒充正常拒绝，也不得先读 owner/Redis。
     */
    @Test
    void releaseNullTokenIsRejectedAsInvalidInput() {
        this.facts.failOwnerAccess(new DataAccessResourceFailureException("owner read must not happen"));

        assertThatThrownBy(() -> this.coordinator.release(CID, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("claim token must not be null");

        assertThat(this.facts.ownerAccessCalls()).isZero();
        assertThat(this.fake.scriptCalls.get()).isZero();
    }

    private static ListAppender<ILoggingEvent> attachWarnAppender() {
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        ((Logger) LoggerFactory.getLogger(ClaimCoordinator.class)).addAppender(appender);
        return appender;
    }

    private static void detachWarnAppender(ListAppender<ILoggingEvent> appender) {
        ((Logger) LoggerFactory.getLogger(ClaimCoordinator.class)).detachAppender(appender);
    }

    private static void assertWarnWithThrowable(ListAppender<ILoggingEvent> appender, String context) {
        assertThat(appender.list).as(context).anySatisfy(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.WARN);
            assertThat(event.getThrowableProxy()).as("WARN 必须保留 Throwable").isNotNull();
        });
    }

    /**
     * B3b 专用事实替身：
     * <ul>
     * <li>owner 校验只实现 meta-only {@code ownerAccess}，按"会话已创建 + 当前身份 = 1/101"返回
     *     {@code OWNED}，否则 {@code NOT_FOUND}（与 B1 的跨身份 NOT_FOUND 口径一致）；</li>
     * <li>全量 {@code load/loadTail} 一旦被调用立即失败 —— 把"禁止全量读取"变成可观测断言；</li>
     * <li>可注入 owner 读故障，验证 UNAVAILABLE/false + WARN。</li>
     * </ul>
     */
    private static final class MetaOnlyFactStore extends B1TestFactStore {

        private final Set<String> created = ConcurrentHashMap.newKeySet();

        private final AtomicInteger loadCalls = new AtomicInteger();

        private final AtomicInteger ownerAccessCalls = new AtomicInteger();

        private volatile RuntimeException ownerFailure;

        @Override
        public void create(String conversationId, Instant createdAt) {
            this.created.add(conversationId);
            super.create(conversationId, createdAt);
        }

        @Override
        public ConversationFactStore.OwnerAccess ownerAccess(String conversationId) {
            this.ownerAccessCalls.incrementAndGet();
            RuntimeException failure = this.ownerFailure;
            if (failure != null) {
                throw failure;
            }
            if (!this.created.contains(conversationId)) {
                return ConversationFactStore.OwnerAccess.NOT_FOUND;
            }
            TenantUser current = RequestContextUtils.currentOrNull();
            if (current == null || current.tenantId() != 1L || current.userId() != 101L) {
                return ConversationFactStore.OwnerAccess.NOT_FOUND;
            }
            return ConversationFactStore.OwnerAccess.OWNED;
        }

        @Override
        public ConversationSnapshot load(String conversationId) {
            this.loadCalls.incrementAndGet();
            throw new AssertionError("claim owner check must not load full history: " + conversationId);
        }

        @Override
        public ConversationSnapshot loadTail(String conversationId, int maxTurns) {
            this.loadCalls.incrementAndGet();
            throw new AssertionError("claim owner check must not load turns: " + conversationId);
        }

        @Override
        public ConversationSnapshot loadTail(String conversationId, int maxTurns, Set<String> requiredTurnIds) {
            this.loadCalls.incrementAndGet();
            throw new AssertionError("claim owner check must not load turns: " + conversationId);
        }

        void failOwnerAccess(RuntimeException failure) {
            this.ownerFailure = failure;
        }

        int loadCalls() {
            return this.loadCalls.get();
        }

        int ownerAccessCalls() {
            return this.ownerAccessCalls.get();
        }
    }
}
