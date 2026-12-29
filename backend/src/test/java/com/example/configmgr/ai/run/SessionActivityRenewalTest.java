package com.example.configmgr.ai.run;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.memory.RedisChatMemoryRepository;
import com.example.configmgr.ai.memory.SessionKeyCodec;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantKeyScope;
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import io.lettuce.core.MapScanCursor;
import io.lettuce.core.RedisFuture;
import io.lettuce.core.ScanArgs;
import io.lettuce.core.ValueScanCursor;
import io.lettuce.core.cluster.api.async.RedisClusterAsyncCommands;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.invocation.InvocationOnMock;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SessionActivityRenewalTest {

    private static final long TENANT = 1L;

    private static final long USER = 101L;

    private static final String SESSION = "1001";

    private static final String DATA_KEY = "data-key";

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void openIdentity() {
        this.identity = RequestContextUtils.useContext(TENANT, USER);
    }

    @AfterEach
    void closeIdentity() {
        if (this.identity != null) {
            this.identity.close();
        }
    }

    @Test
    void invalidSessionIdIsRejectedBeforeAnyRedisInteraction() {
        RenewalFake fake = new RenewalFake();
        SessionActivityRenewal renewal = new SessionActivityRenewal(fake.template, new AiProperties());

        assertThat(renewal.renewActivity(TENANT, USER, "{}", "run-a", DATA_KEY))
                .isEqualTo(SessionActivityRenewal.Result.FAILED);

        assertThat(fake.throttleWrites).as("非法号不得写续期节流键").isZero();
        assertThat(fake.renewed).as("非法号不得续期任何数据键").isEmpty();
        assertThat(fake.cursorState).as("非法号不得读写游标").isEmpty();
        assertThat(fake.entriesCalled).as("非法号不得读取游标状态").isFalse();
        assertThat(fake.multiGetCalls).isZero();
        assertThat(fake.hscanCalls).isZero();
    }

    /**
     * 小会话：会话级键恒续 + run 键 + 待决确认索引；游标页全部走完时不残留任何游标字段。
     */
    @Test
    void renewsSessionRunAndFormKeysWithoutLeavingCursorState() {
        RenewalFake fake = new RenewalFake();
        fake.currentRunId = "run-a";
        fake.setIndex(runsKey(), List.of("run-a"), 8);
        fake.hashIndex(RunStore.runScopedKey(RunStore.PENDING_PREFIX, "run-a"), List.of(Map.of("call-a", "{}")));
        SessionActivityRenewal renewal = new SessionActivityRenewal(fake.template, new AiProperties());

        assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-a", DATA_KEY))
                .isEqualTo(SessionActivityRenewal.Result.RENEWED);

        assertThat(fake.renewed).contains(DATA_KEY,
                TenantKeyScope.scoped(SessionActivityRenewal.SHARD_CURSOR_PREFIX, TENANT, USER, SESSION),
                ExportFilterDraftStore.draftKey(SESSION, "run-a"),
                ExportFilterDraftStore.confirmedKey("run-a", "call-a"),
                RunStore.runScopedKey(RunStore.RUN_PREFIX, "run-a"));
        assertThat(fake.cursorState).as("页内全部完成 ⇒ 不残留游标字段").isEmpty();
    }

    /**
     * 游标状态里的 pending 字段若是 JSON {@code null}（损坏值），按空页处理：
     * 本拍照常续期，不把整拍判失败，也不把损坏字段留在游标里。
     */
    @Test
    void jsonNullPendingPageIsTreatedAsEmptyAndThePassStillRenews() {
        RenewalFake fake = new RenewalFake();
        fake.setIndex(runsKey(), List.of("run-a"), 8);
        fake.cursorState.put("runsPending", "null");
        SessionActivityRenewal renewal = new SessionActivityRenewal(fake.template, new AiProperties());

        assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-a", DATA_KEY))
                .isEqualTo(SessionActivityRenewal.Result.RENEWED);

        assertThat(fake.renewed).contains(RunStore.runScopedKey(RunStore.RUN_PREFIX, "run-a"));
        assertThat(fake.cursorState).as("按空页处理后清掉损坏的 pending 字段").doesNotContainKey("runsPending");
    }

    /**
     * 新规格：一次真实活动在同一 owner 内走完全部 run 页与页内待决确认，结束时不留任何游标字段。
     */
    @Test
    void runPageDrainsAllRunsAndPendingFormsInOneActivity() {
        RenewalFake fake = new RenewalFake();
        List<String> runs = runs(24);
        fake.setIndex(runsKey(), runs, 8);
        fake.hashIndex(RunStore.runScopedKey(RunStore.PENDING_PREFIX, "run-0"),
                List.of(Map.of("call-0", "{}"), Map.of("call-1", "{}")));
        SessionActivityRenewal renewal = new SessionActivityRenewal(fake.template, new AiProperties());

        assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-0", DATA_KEY))
                .isEqualTo(SessionActivityRenewal.Result.RENEWED);
        Set<String> renewed = new LinkedHashSet<>(fake.takeRenewed());

        assertThat(fake.cursorState).as("同轮走完 ⇒ 不残留任何游标字段").isEmpty();
        for (String runId : runs) {
            assertThat(renewed).contains(RunStore.runScopedKey(RunStore.RUN_PREFIX, runId));
        }
        assertThat(renewed).contains(ExportFilterDraftStore.confirmedKey("run-0", "call-0"),
                ExportFilterDraftStore.confirmedKey("run-0", "call-1"));
        assertThat(fake.maxKeysPerPage).as("每页键预算 ≤ 1024").isLessThanOrEqualTo(1024);
    }

    @Test
    void exportPendingRenewsLatestAlongsideConfirmedAndSkipsLatestForNonExportPending() {
        RenewalFake fake = new RenewalFake();
        fake.currentRunId = "run-a";
        fake.setIndex(runsKey(), List.of("run-a"), 8);
        Map<String, String> entries = new LinkedHashMap<>();
        entries.put("call-a", pendingJson(AiToolNames.START_EXPORT, 7L));
        entries.put("call-b", pendingJson("check_job_status", 9L));
        entries.put("call-c", "{}");
        fake.hashSinglePage(RunStore.runScopedKey(RunStore.PENDING_PREFIX, "run-a"), entries);
        SessionActivityRenewal renewal = new SessionActivityRenewal(fake.template, new AiProperties());

        assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-a", DATA_KEY))
                .isEqualTo(SessionActivityRenewal.Result.RENEWED);

        assertThat(fake.renewed).contains(
                ExportFilterDraftStore.confirmedKey("run-a", "call-a"),
                ExportFilterDraftStore.latestKey(7L),
                ExportFilterDraftStore.confirmedKey("run-a", "call-b"),
                ExportFilterDraftStore.confirmedKey("run-a", "call-c"))
                .doesNotContain(ExportFilterDraftStore.latestKey(9L));
        assertThat(fake.cursorState).isEmpty();
    }

    @Test
    void missingLatestKeyRenewalSucceedsAndDoesNotRebuildLatest() {
        RenewalFake fake = new RenewalFake();
        fake.currentRunId = "run-a";
        fake.setIndex(runsKey(), List.of("run-a"), 8);
        fake.hashSinglePage(RunStore.runScopedKey(RunStore.PENDING_PREFIX, "run-a"),
                Map.of("call-a", pendingJson(AiToolNames.START_EXPORT, 7L)));
        fake.missingKey = ExportFilterDraftStore.latestKey(7L);
        SessionActivityRenewal renewal = new SessionActivityRenewal(fake.template, new AiProperties());

        assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-a", DATA_KEY))
                .as("latest 缺失只是 PEXPIRE 跳过，不把整拍判失败")
                .isEqualTo(SessionActivityRenewal.Result.RENEWED);

        assertThat(fake.renewed).contains(
                ExportFilterDraftStore.confirmedKey("run-a", "call-a"),
                ExportFilterDraftStore.latestKey(7L));
        assertThat(fake.cursorState).isEmpty();
    }

    @Test
    void persistedFormPendingBacklogKeepsTaskIdMappingAcrossSlices() {
        RenewalFake fake = new RenewalFake();
        fake.setSinglePage(runsKey(), List.of("run-a"));
        fake.cursorState.put("formCursor:run-a", "0");
        fake.cursorState.put("formNext:run-a", "2");
        fake.cursorState.put("formPending:run-a", formBacklogJson(100L, 8));
        SessionActivityRenewal renewal = new SessionActivityRenewal(fake.template, new AiProperties());

        assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-a", DATA_KEY))
                .isEqualTo(SessionActivityRenewal.Result.RENEWED);
        Set<String> renewed = new LinkedHashSet<>(fake.takeRenewed());

        assertThat(fake.cursorState).isEmpty();
        assertThat(fake.maxKeysPerPage).isLessThanOrEqualTo(1024);
        for (int index = 0; index < 8; index++) {
            String call = "call-" + index;
            assertThat(renewed).contains(ExportFilterDraftStore.confirmedKey("run-a", call),
                    ExportFilterDraftStore.latestKey(100L + index));
        }
    }

    @Test
    void multiPageFormScanRenewsLatestForEveryExportPendingAndClearsCursors() {
        RenewalFake fake = new RenewalFake();
        fake.setSinglePage(runsKey(), List.of("run-a"));
        List<Map<String, String>> pages = new ArrayList<>();
        Map<String, String> first = new LinkedHashMap<>();
        Map<String, String> second = new LinkedHashMap<>();
        for (int index = 0; index < 6; index++) {
            first.put("call-" + index, pendingJson(AiToolNames.START_EXPORT, 20L + index));
        }
        for (int index = 6; index < 8; index++) {
            second.put("call-" + index, pendingJson(AiToolNames.START_EXPORT, 20L + index));
        }
        pages.add(first);
        pages.add(second);
        fake.hashIndex(RunStore.runScopedKey(RunStore.PENDING_PREFIX, "run-a"), pages);
        SessionActivityRenewal renewal = new SessionActivityRenewal(fake.template, new AiProperties());

        assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-a", DATA_KEY))
                .isEqualTo(SessionActivityRenewal.Result.RENEWED);
        Set<String> renewed = new LinkedHashSet<>(fake.takeRenewed());

        assertThat(fake.cursorState).isEmpty();
        assertThat(fake.maxKeysPerPage).isLessThanOrEqualTo(1024);
        for (int index = 0; index < 8; index++) {
            String call = "call-" + index;
            assertThat(renewed).contains(ExportFilterDraftStore.confirmedKey("run-a", call),
                    ExportFilterDraftStore.latestKey(20L + index));
        }
    }

    /**
     * 失败页不推进：失败后不落任何游标、只释放本 owner 的 60s 窗口；重试从同一位置一次走完。
     */
    @Test
    void failedPageReportsFailureAndRetryCompletesFromTheSamePage() {
        RenewalFake fake = new RenewalFake();
        List<String> runs = runs(24);
        fake.setIndex(runsKey(), runs, 8);
        SessionActivityRenewal renewal = new SessionActivityRenewal(fake.template, new AiProperties());

        fake.failNextPipeline = true;
        assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-0", DATA_KEY))
                .as("失败不得包装成成功").isEqualTo(SessionActivityRenewal.Result.FAILED);
        assertThat(fake.cursorState).as("失败页不推进").isEmpty();
        assertThat(fake.throttleDeletes).as("失败只释放本 owner 的 60s 窗口").isEqualTo(1);
        fake.takeRenewed();

        assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-0", DATA_KEY))
                .isEqualTo(SessionActivityRenewal.Result.RENEWED);
        Set<String> retried = new LinkedHashSet<>(fake.takeRenewed());
        assertThat(fake.cursorState).as("重试从失败页继续并一次走完").isEmpty();
        for (String runId : runs) {
            assertThat(retried).contains(RunStore.runScopedKey(RunStore.RUN_PREFIX, runId));
        }
    }

    /**
     * 单次 SSCAN 合法返回超过 COUNT 的整页（64 run，cursor=0）：同一活动内全部处理完、不丢成员，
     * 且每页键数不超过 1024。
     */
    @Test
    void oversizedRunPageDrainsInOneActivityWithoutLosingMembers() {
        RenewalFake fake = new RenewalFake();
        List<String> runs = runs(64);
        fake.setSinglePage(runsKey(), runs);
        SessionActivityRenewal renewal = new SessionActivityRenewal(fake.template, new AiProperties());

        assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-0", DATA_KEY))
                .as("大页不得让整拍失败").isEqualTo(SessionActivityRenewal.Result.RENEWED);
        Set<String> renewed = new LinkedHashSet<>(fake.takeRenewed());

        assertThat(fake.cursorState).as("全部成员在同一活动内处理完").isEmpty();
        assertThat(fake.maxKeysPerPage).as("每页键预算 ≤ 1024").isLessThanOrEqualTo(1024);
        for (String runId : runs) {
            assertThat(renewed).contains(RunStore.runScopedKey(RunStore.RUN_PREFIX, runId));
        }
    }

    /**
     * 单次 HSCAN 合法返回 64 条待决确认（超过 COUNT 与每页配额）：同一活动内走完，不丢成员。
     */
    @Test
    void oversizedFormPageDrainsInOneActivityWithoutLosingMembers() {
        RenewalFake fake = new RenewalFake();
        fake.setSinglePage(runsKey(), List.of("run-a"));
        Map<String, String> entries = new LinkedHashMap<>();
        for (int index = 0; index < 64; index++) {
            entries.put("call-" + index, "{}");
        }
        fake.hashSinglePage(RunStore.runScopedKey(RunStore.PENDING_PREFIX, "run-a"), entries);
        SessionActivityRenewal renewal = new SessionActivityRenewal(fake.template, new AiProperties());

        assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-a", DATA_KEY))
                .isEqualTo(SessionActivityRenewal.Result.RENEWED);
        Set<String> renewed = new LinkedHashSet<>(fake.takeRenewed());

        assertThat(fake.cursorState).as("64 条待决确认在同一活动内走完").isEmpty();
        assertThat(fake.maxKeysPerPage).as("每页键预算 ≤ 1024").isLessThanOrEqualTo(1024);
        for (int index = 0; index < 64; index++) {
            assertThat(renewed).contains(ExportFilterDraftStore.confirmedKey("run-a", "call-" + index));
        }
    }

    /**
     * 单次 SSCAN 合法返回 100 个暂存 token（超过 COUNT 与每页配额）：同一活动内走完。
     */
    @Test
    void oversizedStagingPageDrainsInOneActivityWithoutLosingMembers() {
        RenewalFake fake = new RenewalFake();
        List<String> tokens = new ArrayList<>();
        for (int index = 0; index < 100; index++) {
            tokens.add("tok_" + index);
        }
        fake.setSinglePage(RedisChatMemoryRepository.stagingIndexKey(SESSION), tokens);
        SessionActivityRenewal renewal = new SessionActivityRenewal(fake.template, new AiProperties());

        Set<String> renewed = new LinkedHashSet<>();
        int passes = 0;
        while (!fake.cursorState.isEmpty() || passes == 0) {
            assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-trigger", DATA_KEY))
                    .isEqualTo(SessionActivityRenewal.Result.RENEWED);
            List<String> passKeys = fake.takeRenewed();
            assertThat(passKeys).hasSizeLessThanOrEqualTo(1024);
            renewed.addAll(passKeys);
            passes++;
            if (passes > 20) {
                fail("oversized staging page did not converge within 20 passes");
            }
        }

        for (String token : tokens) {
            assertThat(renewed).contains(stagingKey(token));
        }
    }

    /**
     * 容量：状态读取不得用 HGETALL；固定字段 + 当前页 pending/确认字段有硬上限。
     */
    @Test
    void renewalStateUsesTargetedReadsAndStaysWithinCapacity() {
        RenewalFake fake = new RenewalFake();
        fake.setSinglePage(runsKey(), runs(64));
        SessionActivityRenewal renewal = new SessionActivityRenewal(fake.template, new AiProperties());

        assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-0", DATA_KEY))
                .isEqualTo(SessionActivityRenewal.Result.RENEWED);

        assertThat(fake.entriesCalled).as("不得每拍 HGETALL 全量状态").isFalse();
        assertThat(fake.multiGetCalls).as("按需读取当前拍字段").isGreaterThan(0);
        assertThat(fake.cursorState.size()).as("字段数有固定上界").isLessThanOrEqualTo(40);
        for (Map.Entry<String, String> entry : fake.cursorState.entrySet()) {
            assertThat(entry.getValue().length()).as("字段 %s 的序列化字节有上界", entry.getKey())
                    .isLessThanOrEqualTo(64 * 1024);
        }
    }

    /**
     * 容量：不同触发轮/当前轮在大 run 页跨拍期间不得各自累积确认游标字段。
     */
    @Test
    void extraTriggerAndCurrentRunsDoNotAccumulateFormCursorFields() {
        RenewalFake fake = new RenewalFake();
        fake.setSinglePage(runsKey(), runs(16));
        SessionActivityRenewal renewal = new SessionActivityRenewal(fake.template, new AiProperties());

        for (int index = 0; index < 3; index++) {
            fake.hashIndex(RunStore.runScopedKey(RunStore.PENDING_PREFIX, "extra-" + index),
                    List.of(Map.of("c0", "{}"), Map.of("c1", "{}"), Map.of("c2", "{}")));
            fake.currentRunId = "extra-" + index;
            assertThat(renewal.renewActivity(TENANT, USER, SESSION, "trigger-" + index, DATA_KEY))
                    .isEqualTo(SessionActivityRenewal.Result.RENEWED);
        }

        assertThat(fake.cursorState.keySet()).noneMatch(field -> field.startsWith("formCursor:extra-")
                || field.startsWith("formNext:extra-") || field.startsWith("formPending:extra-")
                || field.startsWith("formCursor:trigger-") || field.startsWith("formNext:trigger-")
                || field.startsWith("formPending:trigger-"));
        assertThat(fake.cursorState.size()).isLessThanOrEqualTo(40);
    }

    /**
     * 容量：单次合法返回 600 个暂存 token（超过 512 的 pending 硬容量）时，整页在本拍消费完，
     * 不落超容量 pending、不丢成员、不永久失败。
     */
    @Test
    void overCapacityScanPageIsConsumedInPlaceWithoutLosingMembers() {
        RenewalFake fake = new RenewalFake();
        List<String> tokens = new ArrayList<>();
        for (int index = 0; index < 600; index++) {
            tokens.add("tok_" + index);
        }
        fake.setSinglePage(RedisChatMemoryRepository.stagingIndexKey(SESSION), tokens);
        SessionActivityRenewal renewal = new SessionActivityRenewal(fake.template, new AiProperties());

        assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-trigger", DATA_KEY))
                .isEqualTo(SessionActivityRenewal.Result.RENEWED);

        assertThat(fake.cursorState).as("超容量页不落 pending").doesNotContainKey("stagingPending");
        List<String> passKeys = fake.takeRenewed();
        for (String token : tokens) {
            assertThat(passKeys).contains(stagingKey(token));
        }
    }

    /**
     * 513 run 的超容量页在同一活动内走完：每个 run 最多一次 HSCAN 响应，每页键预算 ≤ 1024，
     * 全部成员都续到（不丢成员）。
     */
    @Test
    void oversizedRunPageDrains513RunsWithOneScanPerPendingRun() {
        RenewalFake fake = new RenewalFake();
        List<String> runs = runs(513);
        fake.setSinglePage(runsKey(), runs);
        fake.hashIndex(RunStore.runScopedKey(RunStore.PENDING_PREFIX, "run-0"),
                List.of(Map.of("c0", "{}"), Map.of("c1", "{}"), Map.of("c2", "{}")));
        SessionActivityRenewal renewal = new SessionActivityRenewal(fake.template, new AiProperties());

        assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-0", DATA_KEY))
                .isEqualTo(SessionActivityRenewal.Result.RENEWED);
        Set<String> renewed = new LinkedHashSet<>(fake.takeRenewed());
        assertThat(fake.takeHscanCalls()).as("每个 run 的待决项按其页数各一次 HSCAN 响应")
                .isBetween(1, 513 + 3);
        assertThat(fake.cursorState).as("一次活动内走完全部 513 个 run").isEmpty();
        assertThat(fake.maxKeysPerPage).as("每页键预算 ≤ 1024").isLessThanOrEqualTo(1024);

        for (String runId : runs) {
            assertThat(renewed).contains(RunStore.runScopedKey(RunStore.RUN_PREFIX, runId));
        }
        for (String call : List.of("c0", "c1", "c2")) {
            assertThat(renewed).contains(ExportFilterDraftStore.confirmedKey("run-0", call));
        }
    }

    /**
     * Minor：仅字节超容量（成员数与键数都不超上限）时也必须产生 oversized 专用 WARN。
     */
    @Test
    void byteOnlyOversizedPageStillEmitsTheOversizedWarning() {
        RenewalFake fake = new RenewalFake();
        List<String> tokens = new ArrayList<>();
        String padding = "x".repeat(400);
        for (int index = 0; index < 200; index++) {
            tokens.add("tok_" + index + "_" + padding);
        }
        fake.setSinglePage(RedisChatMemoryRepository.stagingIndexKey(SESSION), tokens);
        SessionActivityRenewal renewal = new SessionActivityRenewal(fake.template, new AiProperties());
        Logger logger = (Logger) LoggerFactory.getLogger(SessionActivityRenewal.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);

        try {
            assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-trigger", DATA_KEY))
                    .isEqualTo(SessionActivityRenewal.Result.RENEWED);
        } finally {
            logger.detachAppender(appender);
        }

        assertThat(appender.list).anySatisfy(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.WARN);
            assertThat(event.getFormattedMessage()).contains("oversized");
        });
        assertThat(fake.cursorState).as("超容量页不落 pending").doesNotContainKey("stagingPending");
        List<String> passKeys = fake.takeRenewed();
        assertThat(passKeys).hasSizeLessThanOrEqualTo(1024);
        for (String token : tokens) {
            assertThat(passKeys).contains(stagingKey(token));
        }
    }

    /**
     * 吞吐：1441 run 的超容量页按每拍最多 8 个 run 推进；无待决确认时约 181 拍（181 分钟 < 24h）完成，
     * 每拍 HSCAN ≤ 8、失败原位、最终全覆盖。
     */
    @Test
    void oversizedRunPageCompletesInOneActivityWithoutLosingMembers() {
        RenewalFake fake = new RenewalFake();
        List<String> runs = runs(1441);
        fake.setSinglePage(runsKey(), runs);
        SessionActivityRenewal renewal = new SessionActivityRenewal(fake.template, new AiProperties());

        assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-0", DATA_KEY))
                .isEqualTo(SessionActivityRenewal.Result.RENEWED);
        Set<String> renewed = new LinkedHashSet<>(fake.takeRenewed());

        assertThat(fake.cursorState).as("一次活动内走完全部 1441 个 run").isEmpty();
        assertThat(fake.maxKeysPerPage).as("每页键预算 ≤ 1024").isLessThanOrEqualTo(1024);
        assertThat(fake.takeHscanCalls()).as("每个 run 最多一次 HSCAN 响应").isLessThanOrEqualTo(1441);
        for (String runId : runs) {
            assertThat(renewed).contains(RunStore.runScopedKey(RunStore.RUN_PREFIX, runId));
        }
    }

    /**
     * 同轮全量：内容键按 26h（内容 TTL）续，口子只在最后按 24h 续一次。
     */
    @Test
    void contentKeysUseContentTtlAndTheGateIsRenewedLast() {
        RenewalFake fake = new RenewalFake();
        fake.setSinglePage(runsKey(), List.of("run-a"));
        SessionActivityRenewal renewal = new SessionActivityRenewal(fake.template, new AiProperties());

        assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-a", DATA_KEY))
                .isEqualTo(SessionActivityRenewal.Result.RENEWED);

        String gate = TenantKeyScope.scoped("ai:session:", TENANT, USER, SESSION);
        assertThat(fake.ttlMillisByKey.get(gate)).as("口子 = 24h").isEqualTo(Duration.ofHours(24).toMillis());
        assertThat(fake.ttlMillisByKey.get(DATA_KEY)).as("内容 = 26h").isEqualTo(Duration.ofHours(26).toMillis());
        assertThat(fake.ttlMillisByKey.get(RunStore.runScopedKey(RunStore.RUN_PREFIX, "run-a")))
                .as("run 内容 = 26h").isEqualTo(Duration.ofHours(26).toMillis());
        assertThat(fake.renewed).as("口子在最后才续").endsWith(gate);
    }

    /**
     * SKIPPED：别人持有窗口时既不续期、也不释放别人的窗口。
     */
    @Test
    void skippedWindowIsNotReleasedAndNothingIsRenewed() {
        RenewalFake fake = new RenewalFake();
        fake.skipWindow = true;
        SessionActivityRenewal renewal = new SessionActivityRenewal(fake.template, new AiProperties());

        assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-a", DATA_KEY))
                .isEqualTo(SessionActivityRenewal.Result.SKIPPED);
        assertThat(fake.throttleDeletes).as("SKIPPED 不得删除别人的窗口").isZero();
        assertThat(fake.renewed).as("SKIPPED 不续任何键").isEmpty();
    }

    /**
     * 主 dataKey 消失：本轮失败、口子不续（不得无依据放宽）。
     */
    @Test
    void missingMainDataKeyFailsWithoutRenewingTheGate() {
        RenewalFake fake = new RenewalFake();
        fake.setSinglePage(runsKey(), List.of("run-a"));
        fake.missingKey = DATA_KEY;
        SessionActivityRenewal renewal = new SessionActivityRenewal(fake.template, new AiProperties());

        assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-a", DATA_KEY))
                .isEqualTo(SessionActivityRenewal.Result.FAILED);
        assertThat(fake.throttleDeletes).as("失败释放本 owner 窗口").isEqualTo(1);
        assertThat(fake.renewed).as("口子未续").doesNotContain(TenantKeyScope.scoped("ai:session:", TENANT, USER, SESSION));
    }

    /**
     * 口子消失：即使内容全部成功也不得报 RENEWED。
     */
    @Test
    void missingGateFailsEvenWhenContentSucceeds() {
        RenewalFake fake = new RenewalFake();
        fake.setSinglePage(runsKey(), List.of("run-a"));
        String gate = TenantKeyScope.scoped("ai:session:", TENANT, USER, SESSION);
        fake.missingKey = gate;
        SessionActivityRenewal renewal = new SessionActivityRenewal(fake.template, new AiProperties());

        assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-a", DATA_KEY))
                .isEqualTo(SessionActivityRenewal.Result.FAILED);
    }

    /**
     * xtrim 低水位在 HEARTBEAT 内容面：真实活动会续它（缺失时 PEXPIRE 不重建）。
     */
    @Test
    void xtrimLowWatermarkIsRenewedOnActivity() {
        RenewalFake fake = new RenewalFake();
        fake.setSinglePage(runsKey(), List.of("run-a"));
        SessionActivityRenewal renewal = new SessionActivityRenewal(fake.template, new AiProperties());

        assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-a", DATA_KEY))
                .isEqualTo(SessionActivityRenewal.Result.RENEWED);
        assertThat(fake.renewed).contains(RunStore.runScopedKey("ai:xtrim:", "run-a"));
    }

    /**
     * 单 run 的表单扫描跨 9 个单成员/空 HSCAN 页：同一活动内全部续完、游标清空，口子最后续。
     *
     * <p>覆盖"每个非零后续游标都计入剩余工作量"：固定 8 页的预算必须按实际表单页增长，
     * 否则第 9 页会被页预算截断，留下游标并丢掉该页的确认键。
     */
    @Test
    void singleMemberAndEmptyFormPagesDrainInOneActivityAndTheGateIsLast() {
        RenewalFake fake = new RenewalFake();
        fake.setSinglePage(runsKey(), List.of("run-a"));
        List<Map<String, String>> pages = new ArrayList<>();
        List<String> expectedCalls = new ArrayList<>();
        for (int index = 0; index < 9; index++) {
            if (index % 2 == 0) {
                pages.add(Map.of("call-" + index, "{}"));
                expectedCalls.add("call-" + index);
            } else {
                pages.add(Map.of());
            }
        }
        fake.hashIndex(RunStore.runScopedKey(RunStore.PENDING_PREFIX, "run-a"), pages);
        SessionActivityRenewal renewal = new SessionActivityRenewal(fake.template, new AiProperties());

        assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-a", DATA_KEY))
                .isEqualTo(SessionActivityRenewal.Result.RENEWED);

        String gate = TenantKeyScope.scoped("ai:session:", TENANT, USER, SESSION);
        assertThat(fake.cursorState).as("9 页全部走完 ⇒ 不残留任何游标字段").isEmpty();
        for (String call : expectedCalls) {
            assertThat(fake.renewed).contains(ExportFilterDraftStore.confirmedKey("run-a", call));
        }
        assertThat(fake.renewed).as("口子在全部内容之后才续").endsWith(gate);
        assertThat(fake.ttlMillisByKey.get(gate)).as("口子 = 24h").isEqualTo(Duration.ofHours(24).toMillis());
        assertThat(fake.ttlMillisByKey.get(DATA_KEY)).as("内容 = 26h").isEqualTo(Duration.ofHours(26).toMillis());
    }

    /**
     * 第二页失败：第一页已落盘的游标不得被覆盖，口子不续；重试从第二页继续并一次走完。
     */
    @Test
    void secondPageFailureKeepsTheFirstPageCursorAndRetryResumesThere() {
        RenewalFake fake = new RenewalFake();
        List<String> runs = runs(24);
        fake.setIndex(runsKey(), runs, 8);
        fake.failPipelineContaining = RunStore.runScopedKey(RunStore.RUN_PREFIX, "run-8");
        SessionActivityRenewal renewal = new SessionActivityRenewal(fake.template, new AiProperties());

        assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-0", DATA_KEY))
                .as("失败不得包装成成功").isEqualTo(SessionActivityRenewal.Result.FAILED);

        String gate = TenantKeyScope.scoped("ai:session:", TENANT, USER, SESSION);
        assertThat(fake.cursorState.get("runsCursor")).as("第一页已落盘的游标不被失败页覆盖").isEqualTo("1");
        assertThat(fake.renewed).as("失败本拍不续口子").doesNotContain(gate);
        assertThat(fake.throttleDeletes).as("失败只释放本 owner 的 60s 窗口").isEqualTo(1);
        fake.takeRenewed();

        assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-0", DATA_KEY))
                .isEqualTo(SessionActivityRenewal.Result.RENEWED);
        Set<String> retried = new LinkedHashSet<>(fake.takeRenewed());
        assertThat(fake.cursorState).as("重试从第二页继续并一次走完").isEmpty();
        for (String runId : runs.subList(8, runs.size())) {
            assertThat(retried).contains(RunStore.runScopedKey(RunStore.RUN_PREFIX, runId));
        }
        assertThat(retried).as("重试成功后口子最后续").contains(gate);
    }

    /**
     * 没有预绑身份：预算与暂存扫描仍按显式 tenant/user 拼键，不依赖 ThreadLocal。
     */
    @Test
    void renewalWithoutBoundIdentityUsesTheExplicitIdentityForBudgetAndStaging() {
        this.identity.close();
        this.identity = null;
        RenewalFake fake = new RenewalFake();
        List<String> tokens = List.of("tok-a", "tok-b");
        fake.setSinglePage(RedisChatMemoryRepository.stagingIndexKey(SESSION, TENANT, USER), tokens);
        SessionActivityRenewal renewal = new SessionActivityRenewal(fake.template, new AiProperties());

        assertThat(renewal.renewActivity(TENANT, USER, SESSION, null, DATA_KEY))
                .as("无上下文也必须能按显式身份完成续期").isEqualTo(SessionActivityRenewal.Result.RENEWED);

        assertThat(fake.sizedKeys).as("预算的暂存基数用显式身份键")
                .contains(RedisChatMemoryRepository.stagingIndexKey(SESSION, TENANT, USER));
        for (String token : tokens) {
            assertThat(fake.renewed).contains(stagingKey(token));
        }
    }

    /**
     * 预绑了别的身份：本次续期仍只用入参的显式 tenant/user，不得串到线程上下文身份。
     */
    @Test
    void renewalIgnoresADifferentBoundIdentityAndUsesTheExplicitOne() {
        RenewalFake fake = new RenewalFake();
        List<String> tokens = List.of("tok-a");
        fake.setSinglePage(RedisChatMemoryRepository.stagingIndexKey(SESSION, TENANT, USER), tokens);
        SessionActivityRenewal renewal = new SessionActivityRenewal(fake.template, new AiProperties());

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(2L, 202L)) {
            assertThat(renewal.renewActivity(TENANT, USER, SESSION, null, DATA_KEY))
                    .isEqualTo(SessionActivityRenewal.Result.RENEWED);
        }

        assertThat(fake.sizedKeys).as("预算的暂存基数用入参身份键")
                .contains(RedisChatMemoryRepository.stagingIndexKey(SESSION, TENANT, USER));
        assertThat(fake.sizedKeys).noneMatch(key -> key.contains(TenantKeyScope.segmentOf(2L, 202L)));
        for (String token : tokens) {
            assertThat(fake.renewed).contains(stagingKey(token));
        }
        assertThat(fake.renewed).as("不得续到线程上下文身份的键")
                .noneMatch(key -> key.contains(TenantKeyScope.segmentOf(2L, 202L)));
    }

    /**
     * 释放只删本拍自己写的窗口：键值仍等于本拍 token 时才 DEL。
     */
    @Test
    void failedPageReleasesTheOwnerTokenItAcquired() {
        RenewalFake fake = new RenewalFake();
        fake.setSinglePage(runsKey(), List.of("run-a"));
        fake.missingKey = DATA_KEY;
        SessionActivityRenewal renewal = new SessionActivityRenewal(fake.template, new AiProperties());

        assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-a", DATA_KEY))
                .isEqualTo(SessionActivityRenewal.Result.FAILED);

        assertThat(fake.throttleWrites).isEqualTo(1);
        assertThat(fake.throttleDeletes).as("token 相等才删").isEqualTo(1);
        assertThat(fake.throttleTokens).as("本拍自己的窗口已释放").isEmpty();
    }

    /**
     * 窗口已被别的实例接管（键值不再等于本拍 token）：释放不得删别人的窗口。
     */
    @Test
    void releaseKeepsAWindowAlreadyTakenOverByAnotherOwner() {
        RenewalFake fake = new RenewalFake();
        fake.setSinglePage(runsKey(), List.of("run-a"));
        fake.missingKey = DATA_KEY;
        fake.windowTakenOverBeforeRelease = true;
        SessionActivityRenewal renewal = new SessionActivityRenewal(fake.template, new AiProperties());

        assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-a", DATA_KEY))
                .isEqualTo(SessionActivityRenewal.Result.FAILED);

        assertThat(fake.throttleDeletes).as("值不匹配不得删除").isZero();
        assertThat(fake.throttleTokens).as("别人的窗口原样保留")
                .containsValue("another-instance-token");
    }

    private static List<String> runs(int count) {
        List<String> runs = new ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            runs.add("run-" + index);
        }
        return runs;
    }

    private static String runsKey() {
        return TenantKeyScope.scoped(RunStore.SESSION_RUNS_PREFIX, TENANT, USER, SESSION);
    }

    private static String pendingJson(String name, long taskId) {
        PendingToolCall pending = new PendingToolCall();
        pending.setName(name);
        pending.setArguments("{\"taskId\":" + taskId + "}");
        try {
            return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(pending);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String formBacklogJson(long firstTaskId, int count) {
        List<Map<String, Object>> entries = new ArrayList<>();
        for (int index = 0; index < count; index++) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("toolCallId", "call-" + index);
            entry.put("taskId", firstTaskId + index);
            entries.add(entry);
        }
        try {
            return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(entries);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String stagingKey(String token) {
        return "chat:mem:staging:" + TenantKeyScope.segmentOf(TENANT, USER) + SessionKeyCodec.hashTag(SESSION) + ":"
                + token;
    }

    /**
     * 测试替身：只建模 SessionActivityRenewal 实际发出的命令面（节流、游标 HASH、SSCAN/HSCAN、
     * ZSET 页、pipeline PEXPIRE、游标写回）。
     */
    private static final class RenewalFake {

        private final Map<String, String> cursorState = new LinkedHashMap<>();

        private final Map<String, List<List<String>>> setPages = new LinkedHashMap<>();

        private final Map<String, List<Map<String, String>>> hashPages = new LinkedHashMap<>();

        private final List<String> activeRuns = new ArrayList<>();

        private final List<String> renewed = new ArrayList<>();

        private final StringRedisTemplate template;

        private String currentRunId;

        private boolean failNextPipeline;

        private String failPipelineContaining;

        private boolean skipWindow;

        private boolean windowTakenOverBeforeRelease;

        private final Map<String, String> throttleTokens = new LinkedHashMap<>();

        private final List<String> sizedKeys = new ArrayList<>();

        private String missingKey;

        private boolean entriesCalled;

        private int multiGetCalls;

        private int hscanCalls;

        private int throttleWrites;

        private int throttleDeletes;

        private final Map<String, Long> ttlMillisByKey = new LinkedHashMap<>();

        private int keysSincePersist;

        private int maxKeysPerPage;

        private final Map<String, ValueScanCursor<byte[]>> setPageCache = new LinkedHashMap<>();

        @SuppressWarnings("unchecked")
        private RenewalFake() {
            this.template = mock(StringRedisTemplate.class);
            ValueOperations<String, String> values = mock(ValueOperations.class);
            HashOperations<String, Object, Object> hashes = mock(HashOperations.class);
            ZSetOperations<String, String> zsets = mock(ZSetOperations.class);
            when(this.template.opsForValue()).thenReturn(values);
            SetOperations<String, String> sets = mock(SetOperations.class);
            when(this.template.opsForSet()).thenReturn(sets);
            when(sets.size(anyString())).thenAnswer(invocation -> {
                String key = invocation.getArgument(0);
                this.sizedKeys.add(key);
                List<List<String>> pages = this.setPages.get(key);
                if (pages == null) {
                    return 0L;
                }
                long total = 0L;
                for (List<String> page : pages) {
                    total += page.size();
                }
                return total;
            });
            when(this.template.opsForHash()).thenReturn(hashes);
            when(this.template.opsForZSet()).thenReturn(zsets);
            when(this.template.hasKey(anyString())).thenReturn(false);
            when(values.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenAnswer(invocation -> {
                this.throttleWrites++;
                this.throttleTokens.put(invocation.getArgument(0), invocation.getArgument(1));
                return !this.skipWindow;
            });
            when(values.get(anyString())).thenAnswer(invocation -> {
                String key = invocation.getArgument(0);
                if (AiSessionService.keyFor(SESSION, TENANT, USER).equals(key)) {
                    return "{\"sessionId\":\"" + SESSION + "\",\"conversationVersion\":1}";
                }
                return this.currentRunId;
            });
            when(hashes.entries(anyString())).thenAnswer(invocation -> {
                this.entriesCalled = true;
                return new LinkedHashMap<Object, Object>(this.cursorState);
            });
            when(hashes.multiGet(anyString(), anyCollection())).thenAnswer(invocation -> {
                this.multiGetCalls++;
                List<String> resultValues = new ArrayList<>();
                for (Object field : (java.util.Collection<?>) invocation.getArgument(1)) {
                    resultValues.add(this.cursorState.get(String.valueOf(field)));
                }
                return resultValues;
            });
            when(zsets.size(anyString())).thenAnswer(invocation -> (long) this.activeRuns.size());
            when(zsets.range(anyString(), anyLong(), anyLong()))
                    .thenAnswer(invocation -> rangePage(invocation.getArgument(1), invocation.getArgument(2)));
            RedisConnection connection = mock(RedisConnection.class);
            RedisClusterAsyncCommands<byte[], byte[]> commands = mock(RedisClusterAsyncCommands.class);
            when(connection.getNativeConnection()).thenReturn(commands);
            when(commands.sscan(any(byte[].class), any(io.lettuce.core.ScanCursor.class), any(ScanArgs.class)))
                    .thenAnswer(invocation -> completedSetPage(text(invocation.getArgument(0)),
                            ((io.lettuce.core.ScanCursor) invocation.getArgument(1)).getCursor()));
            when(commands.hscan(any(byte[].class), any(io.lettuce.core.ScanCursor.class), any(ScanArgs.class)))
                    .thenAnswer(invocation -> {
                        this.hscanCalls++;
                        return completedHashPage(text(invocation.getArgument(0)),
                                ((io.lettuce.core.ScanCursor) invocation.getArgument(1)).getCursor());
                    });
            when(this.template.execute(any(RedisCallback.class)))
                    .thenAnswer(invocation -> ((RedisCallback<?>) invocation.getArgument(0)).doInRedis(connection));
            when(this.template.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                    .thenAnswer(invocation -> {
                        RedisScript<?> script = invocation.getArgument(0);
                        String body = script == null ? null : script.getScriptAsString();
                        if (body != null && body.contains("redis.call('DEL', KEYS[1])")) {
                            return releaseOwner(invocation);
                        }
                        return applyState(invocation);
                    });
            when(this.template.executePipelined(any(RedisCallback.class))).thenAnswer(this::pipeline);
        }

        private void setIndex(String key, List<String> members, int pageSize) {
            List<List<String>> pages = new ArrayList<>();
            for (int from = 0; from < members.size(); from += pageSize) {
                pages.add(new ArrayList<>(members.subList(from, Math.min(members.size(), from + pageSize))));
            }
            this.setPages.put(key, pages);
        }

        private void hashIndex(String key, List<Map<String, String>> pages) {
            this.hashPages.put(key, pages);
        }

        private void setSinglePage(String key, List<String> members) {
            this.setPages.put(key, List.of(new ArrayList<>(members)));
        }

        private void hashSinglePage(String key, Map<String, String> members) {
            this.hashPages.put(key, List.of(new LinkedHashMap<>(members)));
        }

        private List<String> takeRenewed() {
            List<String> copy = new ArrayList<>(this.renewed);
            this.renewed.clear();
            return copy;
        }

        private int takeHscanCalls() {
            int calls = this.hscanCalls;
            this.hscanCalls = 0;
            return calls;
        }

        private Object applyState(InvocationOnMock invocation) {
            this.maxKeysPerPage = Math.max(this.maxKeysPerPage, this.keysSincePersist);
            this.keysSincePersist = 0;
            Object[] arguments = invocation.getArguments();
            List<Object> flat = new ArrayList<>();
            for (int index = 2; index < arguments.length; index++) {
                if (arguments[index] instanceof Object[] nested) {
                    Collections.addAll(flat, nested);
                } else {
                    flat.add(arguments[index]);
                }
            }
            for (int index = 1; index + 1 < flat.size(); index += 2) {
                String field = String.valueOf(flat.get(index));
                String value = String.valueOf(flat.get(index + 1));
                if (value.isEmpty()) {
                    this.cursorState.remove(field);
                } else {
                    this.cursorState.put(field, value);
                }
            }
            return 1L;
        }

        private Object pipeline(InvocationOnMock invocation) {
            if (this.failNextPipeline) {
                this.failNextPipeline = false;
                throw new IllegalStateException("simulated pipeline failure");
            }
            RedisCallback<Object> callback = invocation.getArgument(0);
            RedisConnection connection = mock(RedisConnection.class);
            Map<String, Long> pageTtl = new LinkedHashMap<>();
            doAnswer(command -> {
                pageTtl.put(text(command.getArgument(0)), command.getArgument(1));
                return true;
            }).when(connection).pExpire(any(byte[].class), anyLong());
            callback.doInRedis(connection);
            if (this.failPipelineContaining != null && pageTtl.containsKey(this.failPipelineContaining)) {
                String failingKey = this.failPipelineContaining;
                this.failPipelineContaining = null;
                throw new IllegalStateException("simulated pipeline failure for " + failingKey);
            }
            List<String> batch = new ArrayList<>(pageTtl.keySet());
            for (Map.Entry<String, Long> entry : pageTtl.entrySet()) {
                this.ttlMillisByKey.put(entry.getKey(), entry.getValue());
                this.keysSincePersist++;
            }
            this.renewed.addAll(batch);
            List<Boolean> results = new ArrayList<>(batch.size());
            for (String key : batch) {
                results.add(!key.equals(this.missingKey));
            }
            return results;
        }

        /**
         * 建模 {@code RELEASE_OWNER}：只有键值仍等于本拍 token 才删（模拟 {@code GET == ARGV[1]}）。
         */
        private Object releaseOwner(InvocationOnMock invocation) {
            List<?> keys = invocation.getArgument(1);
            String key = String.valueOf(keys.getFirst());
            String provided = String.valueOf(firstScriptArgument(invocation));
            if (this.windowTakenOverBeforeRelease) {
                this.throttleTokens.put(key, "another-instance-token");
            }
            if (provided.equals(this.throttleTokens.get(key))) {
                this.throttleTokens.remove(key);
                this.throttleDeletes++;
                return 1L;
            }
            return 0L;
        }

        private static Object firstScriptArgument(InvocationOnMock invocation) {
            Object[] arguments = invocation.getArguments();
            for (int index = 2; index < arguments.length; index++) {
                if (arguments[index] instanceof Object[] nested) {
                    return nested.length == 0 ? null : nested[0];
                }
                return arguments[index];
            }
            return null;
        }

        private Object completedSetPage(String key, String cursor) {
            String cacheKey = key + "|" + cursor;
            ValueScanCursor<byte[]> value = this.setPageCache.get(cacheKey);
            if (value == null) {
                List<List<String>> pages = this.setPages.get(key);
                int page = pageIndex(pages, cursor);
                value = mock(ValueScanCursor.class);
                List<String> members = pages == null || page < 0 ? List.of() : pages.get(page);
                when(value.getValues()).thenReturn(members.stream()
                        .map(member -> member.getBytes(StandardCharsets.UTF_8))
                        .toList());
                when(value.getCursor()).thenReturn(page < 0 || pages == null || page + 1 >= pages.size()
                        ? "0" : String.valueOf(page + 1));
                this.setPageCache.put(cacheKey, value);
            }
            RedisFuture<ValueScanCursor<byte[]>> future = mock(RedisFuture.class);
            when(future.toCompletableFuture()).thenReturn(CompletableFuture.completedFuture(value));
            return future;
        }

        private Object completedHashPage(String key, String cursor) {
            List<Map<String, String>> pages = this.hashPages.get(key);
            int page = pageIndex(pages, cursor);
            MapScanCursor<byte[], byte[]> value = mock(MapScanCursor.class);
            Map<byte[], byte[]> members = new LinkedHashMap<>();
            if (pages != null && page >= 0) {
                for (Map.Entry<String, String> entry : pages.get(page).entrySet()) {
                    members.put(entry.getKey().getBytes(StandardCharsets.UTF_8),
                            entry.getValue().getBytes(StandardCharsets.UTF_8));
                }
            }
            when(value.getMap()).thenReturn(members);
            when(value.getCursor()).thenReturn(page < 0 || pages == null || page + 1 >= pages.size()
                    ? "0" : String.valueOf(page + 1));
            RedisFuture<MapScanCursor<byte[], byte[]>> future = mock(RedisFuture.class);
            when(future.toCompletableFuture()).thenReturn(CompletableFuture.completedFuture(value));
            return future;
        }

        private static int pageIndex(List<?> pages, String cursor) {
            if (pages == null || pages.isEmpty() || "0".equals(cursor)) {
                return pages == null || pages.isEmpty() ? -1 : 0;
            }
            try {
                int page = Integer.parseInt(cursor);
                return page < pages.size() ? page : -1;
            } catch (NumberFormatException ex) {
                return -1;
            }
        }

        private Set<String> rangePage(Object from, Object to) {
            long start = (Long) from;
            long end = (Long) to;
            if (start >= this.activeRuns.size()) {
                return Set.of();
            }
            int last = (int) Math.min(this.activeRuns.size() - 1L, end);
            return new LinkedHashSet<>(this.activeRuns.subList((int) start, last + 1));
        }

        private static String text(Object value) {
            if (value instanceof byte[] bytes) {
                return new String(bytes, StandardCharsets.UTF_8);
            }
            return String.valueOf(value);
        }
    }
}
