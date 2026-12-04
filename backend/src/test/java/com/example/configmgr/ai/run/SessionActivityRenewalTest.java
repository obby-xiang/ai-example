package com.example.configmgr.ai.run;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.memory.RedisChatMemoryRepository;
import com.example.configmgr.ai.memory.SessionKeyCodec;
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
     * 小会话：会话级键恒续 + run 键 + 表单索引；游标页全部走完时不残留任何游标字段。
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
                RunStore.runScopedKey(RunStore.RUN_PREFIX, "run-a"),
                formIndexKey("run-a", "call-a"));
        assertThat(fake.cursorState).as("页内全部完成 ⇒ 不残留游标字段").isEmpty();
    }

    /**
     * C-1：附件索引超过 1024 件时，每拍只取一页且只在整页成功后推进；多拍并集必须覆盖全部附件键。
     */
    @Test
    void everyAttachmentIsEventuallyRenewedAcrossBoundedPages() {
        RenewalFake fake = new RenewalFake();
        List<String> fileIds = new ArrayList<>();
        for (int index = 0; index < 1050; index++) {
            fileIds.add("att_" + index);
        }
        fake.setIndex(attachmentIndexKey(), fileIds, 24);
        SessionActivityRenewal renewal = new SessionActivityRenewal(fake.template, new AiProperties());

        Set<String> renewed = new LinkedHashSet<>();
        int passes = 0;
        while (!fake.cursorState.isEmpty() || passes == 0) {
            assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-trigger", DATA_KEY))
                    .as("第 %s 拍必须成功", passes + 1)
                    .isEqualTo(SessionActivityRenewal.Result.RENEWED);
            List<String> passKeys = fake.takeRenewed();
            assertThat(passKeys).as("单拍仍然有界").hasSizeLessThanOrEqualTo(1024);
            renewed.addAll(passKeys);
            passes++;
            if (passes > 60) {
                fail("attachment pages did not converge within 60 passes");
            }
        }

        assertThat(passes).isEqualTo(44);
        for (int index = 0; index < fileIds.size(); index++) {
            String fileId = fileIds.get(index);
            assertThat(renewed).contains("ai:form:att:1:101:" + fileId, "ai:form:att:used:1:101:" + fileId);
        }
    }

    /**
     * C-1：附件页与暂存页有各自配额和游标；附件页处理完不能挤掉同一拍的暂存页。
     */
    @Test
    void stagingIsRenewedEvenWhenTheAttachmentPageIsFull() {
        RenewalFake fake = new RenewalFake();
        List<String> fileIds = new ArrayList<>();
        for (int index = 0; index < 32; index++) {
            fileIds.add("att_" + index);
        }
        fake.setIndex(attachmentIndexKey(), fileIds, 24);
        List<String> tokens = new ArrayList<>();
        for (int index = 0; index < 40; index++) {
            tokens.add("tok_" + index);
        }
        fake.setIndex(RedisChatMemoryRepository.stagingIndexKey(SESSION), tokens, 24);
        SessionActivityRenewal renewal = new SessionActivityRenewal(fake.template, new AiProperties());

        assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-trigger", DATA_KEY))
                .isEqualTo(SessionActivityRenewal.Result.RENEWED);
        Set<String> firstPass = new LinkedHashSet<>(fake.takeRenewed());
        assertThat(firstPass).contains("ai:form:att:1:101:att_0", stagingKey("tok_0"), stagingKey("tok_23"));

        assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-trigger", DATA_KEY))
                .isEqualTo(SessionActivityRenewal.Result.RENEWED);
        assertThat(fake.takeRenewed()).as("暂存第二页不被附件页饿死").contains(stagingKey("tok_24"),
                stagingKey("tok_39"));
    }

    /**
     * C-1：全量 run 页只有"页内所有 run（含表单索引）都续期成功"才推进 SSCAN 游标；
     * 页内表单未扫完时保留页内未完成列表，下一拍继续，多拍并集覆盖整页与后续页。
     */
    @Test
    void runPageCursorAdvancesOnlyAfterTheWholePageIsRenewed() {
        RenewalFake fake = new RenewalFake();
        List<String> runs = runs(24);
        fake.setIndex(runsKey(), runs, 8);
        fake.hashIndex(RunStore.runScopedKey(RunStore.PENDING_PREFIX, "run-0"),
                List.of(Map.of("call-0", "{}"), Map.of("call-1", "{}")));
        SessionActivityRenewal renewal = new SessionActivityRenewal(fake.template, new AiProperties());

        assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-0", DATA_KEY))
                .isEqualTo(SessionActivityRenewal.Result.RENEWED);
        Set<String> firstPass = new LinkedHashSet<>(fake.takeRenewed());
        assertThat(fake.cursorState.get("runsPending")).as("run-0 的表单索引还没扫完").contains("run-0");
        assertThat(fake.cursorState.get("runsNext")).as("下一页游标已取到但页未完成").isEqualTo("1");
        assertThat(fake.cursorState.get("formCursor:run-0")).as("表单游标保留在页内继续").isEqualTo("1");
        assertThat(fake.cursorState).doesNotContainKey("runsCursor");
        for (int index = 0; index < 8; index++) {
            assertThat(firstPass).contains(RunStore.runScopedKey(RunStore.RUN_PREFIX, "run-" + index));
        }

        assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-0", DATA_KEY))
                .isEqualTo(SessionActivityRenewal.Result.RENEWED);
        assertThat(fake.cursorState).doesNotContainKey("runsPending").doesNotContainKey("formCursor:run-0");
        assertThat(fake.cursorState.get("runsCursor")).as("整页完成才推进到下一页").isEqualTo("1");

        assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-0", DATA_KEY))
                .isEqualTo(SessionActivityRenewal.Result.RENEWED);
        assertThat(fake.cursorState.get("runsCursor")).as("第二页完成，推进到第三页").isEqualTo("2");

        assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-0", DATA_KEY))
                .isEqualTo(SessionActivityRenewal.Result.RENEWED);
        Set<String> lastPass = new LinkedHashSet<>(fake.takeRenewed());
        assertThat(fake.cursorState).doesNotContainKey("runsCursor");
        assertThat(lastPass).contains(RunStore.runScopedKey(RunStore.RUN_PREFIX, "run-23"));
    }

    /**
     * C-1：某一拍的续期失败必须返回 FAILED，且不推进任何游标；重试从同一位置继续。
     */
    @Test
    void failedPassKeepsTheRunCursorAndReportsFailure() {
        RenewalFake fake = new RenewalFake();
        fake.setIndex(runsKey(), runs(24), 8);
        SessionActivityRenewal renewal = new SessionActivityRenewal(fake.template, new AiProperties());

        assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-0", DATA_KEY))
                .isEqualTo(SessionActivityRenewal.Result.RENEWED);
        assertThat(fake.cursorState.get("runsCursor")).isEqualTo("1");

        fake.failNextPipeline = true;
        assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-0", DATA_KEY))
                .as("失败不得包装成成功").isEqualTo(SessionActivityRenewal.Result.FAILED);
        assertThat(fake.cursorState.get("runsCursor")).as("失败保留位置，不回退也不推进").isEqualTo("1");

        assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-0", DATA_KEY))
                .isEqualTo(SessionActivityRenewal.Result.RENEWED);
        Set<String> retried = new LinkedHashSet<>(fake.takeRenewed());
        assertThat(fake.cursorState.get("runsCursor")).as("重试推进到下一页").isEqualTo("2");
        assertThat(retried).contains(RunStore.runScopedKey(RunStore.RUN_PREFIX, "run-8"));
    }

    /**
     * C-1：单次 SSCAN 合法地返回超过 COUNT / 原硬上限的整页（64 run，cursor=0）；必须分拍处理完、
     * 不得整拍永久失败、不得丢成员，且每拍键数不超过 1024。
     */
    @Test
    void oversizedRunPageIsProcessedAcrossPassesWithoutLosingMembers() {
        RenewalFake fake = new RenewalFake();
        List<String> runs = runs(64);
        fake.setSinglePage(runsKey(), runs);
        SessionActivityRenewal renewal = new SessionActivityRenewal(fake.template, new AiProperties());

        assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-0", DATA_KEY))
                .as("大页不得让整拍失败").isEqualTo(SessionActivityRenewal.Result.RENEWED);
        List<String> firstPass = fake.takeRenewed();
        assertThat(firstPass).hasSizeLessThanOrEqualTo(1024);
        assertThat(fake.cursorState).as("页未处理完，SSCAN 游标不得推进").doesNotContainKey("runsCursor");
        assertThat(fake.cursorState.get("runsPending")).isNotNull();
        Set<String> renewed = new LinkedHashSet<>(firstPass);

        int passes = 1;
        while (!fake.cursorState.isEmpty()) {
            assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-0", DATA_KEY))
                    .as("第 %s 拍必须继续成功", passes + 1)
                    .isEqualTo(SessionActivityRenewal.Result.RENEWED);
            List<String> passKeys = fake.takeRenewed();
            assertThat(passKeys).hasSizeLessThanOrEqualTo(1024);
            renewed.addAll(passKeys);
            passes++;
            if (passes > 20) {
                fail("oversized run page did not converge within 20 passes");
            }
        }

        assertThat(fake.cursorState).as("全部成员处理完才清空状态").isEmpty();
        for (String runId : runs) {
            assertThat(renewed).contains(RunStore.runScopedKey(RunStore.RUN_PREFIX, runId));
        }
    }

    /**
     * C-1：单次 HSCAN 合法返回 64 条表单（超过 COUNT 与每拍配额）；分拍处理完才让 run 页推进。
     */
    @Test
    void oversizedFormPageIsProcessedAcrossPassesWithoutLosingMembers() {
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
        List<String> firstPass = fake.takeRenewed();
        assertThat(firstPass).hasSizeLessThanOrEqualTo(1024);
        assertThat(fake.cursorState).containsKey("runsPending");
        assertThat(fake.cursorState).containsKey("formPending:run-a");
        Set<String> renewed = new LinkedHashSet<>(firstPass);

        int passes = 1;
        while (!fake.cursorState.isEmpty()) {
            assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-a", DATA_KEY))
                    .isEqualTo(SessionActivityRenewal.Result.RENEWED);
            List<String> passKeys = fake.takeRenewed();
            assertThat(passKeys).hasSizeLessThanOrEqualTo(1024);
            renewed.addAll(passKeys);
            passes++;
            if (passes > 30) {
                fail("oversized form page did not converge within 30 passes");
            }
        }

        for (int index = 0; index < 64; index++) {
            assertThat(renewed).contains(formIndexKey("run-a", "call-" + index));
        }
    }

    /**
     * C-1：单次 SSCAN 合法返回 200 件附件（超过 COUNT 与每拍配额）；分拍处理完才推进游标。
     */
    @Test
    void oversizedAttachmentPageIsProcessedAcrossPassesWithoutLosingMembers() {
        RenewalFake fake = new RenewalFake();
        List<String> fileIds = new ArrayList<>();
        for (int index = 0; index < 200; index++) {
            fileIds.add("att_" + index);
        }
        fake.setSinglePage(attachmentIndexKey(), fileIds);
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
                fail("oversized attachment page did not converge within 20 passes");
            }
        }

        for (String fileId : fileIds) {
            assertThat(renewed).contains("ai:form:att:1:101:" + fileId);
        }
    }

    /**
     * C-1：单次 SSCAN 合法返回 100 个暂存 token（超过 COUNT 与每拍配额）；分拍处理完才推进游标。
     */
    @Test
    void oversizedStagingPageIsProcessedAcrossPassesWithoutLosingMembers() {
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
     * 容量：状态读取不得用 HGETALL；固定字段 + 当前页 pending/表单字段有硬上限。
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
     * 容量：不同触发轮/当前轮在大 run 页跨拍期间不得各自累积表单游标字段。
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
     * 容量：单次合法返回 600 件附件（超过 512 的 pending 硬容量）时，整页在本拍消费完，
     * 不落超容量 pending、不丢成员、不永久失败。
     */
    @Test
    void overCapacityScanPageIsConsumedInPlaceWithoutLosingMembers() {
        RenewalFake fake = new RenewalFake();
        List<String> fileIds = new ArrayList<>();
        for (int index = 0; index < 600; index++) {
            fileIds.add("att_" + index);
        }
        fake.setSinglePage(attachmentIndexKey(), fileIds);
        SessionActivityRenewal renewal = new SessionActivityRenewal(fake.template, new AiProperties());

        assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-trigger", DATA_KEY))
                .isEqualTo(SessionActivityRenewal.Result.RENEWED);

        assertThat(fake.cursorState).as("超容量页不落 pending").doesNotContainKey("attachPending");
        List<String> passKeys = fake.takeRenewed();
        for (String fileId : fileIds) {
            assertThat(passKeys).contains("ai:form:att:1:101:" + fileId);
        }
    }

    /**
     * 超容量 run 页每拍最多处理 8 个 run、每个 run 最多一次 HSCAN 响应；首个表单未完成的 run
     * 停止本拍窗口并保留表单游标待下一拍，失败原位；多拍后才完成整页并覆盖全部 run。
     */
    @Test
    void oversizedRunPageProcessesEightRunsPerWindowWithOneScanPerRun() {
        RenewalFake fake = new RenewalFake();
        List<String> runs = runs(513);
        fake.setSinglePage(runsKey(), runs);
        fake.hashIndex(RunStore.runScopedKey(RunStore.PENDING_PREFIX, "run-0"),
                List.of(Map.of("c0", "{}"), Map.of("c1", "{}"), Map.of("c2", "{}")));
        SessionActivityRenewal renewal = new SessionActivityRenewal(fake.template, new AiProperties());

        assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-0", DATA_KEY))
                .isEqualTo(SessionActivityRenewal.Result.RENEWED);
        Set<String> renewed = new LinkedHashSet<>(fake.takeRenewed());
        assertThat(fake.takeHscanCalls()).as("首拍停在首个 run，只发一次 HSCAN").isEqualTo(1);
        assertThat(fake.cursorState).as("游标非 0 时保留表单游标")
                .containsKey("runsOffset")
                .containsKey("formCursor:run-0")
                .doesNotContainKey("runsCursor");

        String offsetBefore = fake.cursorState.get("runsOffset");
        String formBefore = fake.cursorState.get("formCursor:run-0");
        fake.failNextPipeline = true;
        assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-0", DATA_KEY))
                .isEqualTo(SessionActivityRenewal.Result.FAILED);
        fake.takeHscanCalls();
        fake.takeRenewed();
        assertThat(fake.cursorState.get("runsOffset")).as("失败原位").isEqualTo(offsetBefore);
        assertThat(fake.cursorState.get("formCursor:run-0")).as("失败原位").isEqualTo(formBefore);

        int passes = 1;
        while (!fake.cursorState.isEmpty()) {
            assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-0", DATA_KEY))
                    .isEqualTo(SessionActivityRenewal.Result.RENEWED);
            assertThat(fake.takeHscanCalls()).as("每拍最多 8 个 HSCAN 响应").isLessThanOrEqualTo(8);
            List<String> passKeys = fake.takeRenewed();
            assertThat(passKeys).hasSizeLessThanOrEqualTo(1024);
            renewed.addAll(passKeys);
            passes++;
            if (passes > 700) {
                fail("oversized run page did not converge within 700 passes");
            }
        }

        assertThat(fake.cursorState).as("整页完成才清空状态").isEmpty();
        for (String runId : runs) {
            assertThat(renewed).contains(RunStore.runScopedKey(RunStore.RUN_PREFIX, runId));
        }
    }

    /**
     * Minor：仅字节超容量（成员数与键数都不超上限）时也必须产生 oversized 专用 WARN。
     */
    @Test
    void byteOnlyOversizedPageStillEmitsTheOversizedWarning() {
        RenewalFake fake = new RenewalFake();
        List<String> fileIds = new ArrayList<>();
        String padding = "x".repeat(400);
        for (int index = 0; index < 200; index++) {
            fileIds.add("att_" + index + "_" + padding);
        }
        fake.setSinglePage(attachmentIndexKey(), fileIds);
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
        assertThat(fake.cursorState).as("超容量页不落 pending").doesNotContainKey("attachPending");
        List<String> passKeys = fake.takeRenewed();
        assertThat(passKeys).hasSizeLessThanOrEqualTo(1024);
        for (String fileId : fileIds) {
            assertThat(passKeys).contains("ai:form:att:1:101:" + fileId);
        }
    }

    /**
     * 吞吐：1441 run 的超容量页按每拍最多 8 个 run 推进；无表单时约 181 拍（181 分钟 < 24h）完成，
     * 每拍 HSCAN ≤ 8、失败原位、最终全覆盖。
     */
    @Test
    void oversizedRunPageCompletesAtEightRunsPerPassWithinTheTtlWindow() {
        RenewalFake fake = new RenewalFake();
        List<String> runs = runs(1441);
        fake.setSinglePage(runsKey(), runs);
        SessionActivityRenewal renewal = new SessionActivityRenewal(fake.template, new AiProperties());

        Set<String> renewed = new LinkedHashSet<>();
        int successfulPasses = 0;
        int maxHscanPerPass = 0;
        boolean failedOnce = false;
        while (!fake.cursorState.isEmpty() || successfulPasses == 0) {
            if (!failedOnce && successfulPasses == 10) {
                String offsetBefore = fake.cursorState.get("runsOffset");
                fake.failNextPipeline = true;
                assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-0", DATA_KEY))
                        .as("失败不得包装成成功").isEqualTo(SessionActivityRenewal.Result.FAILED);
                fake.takeHscanCalls();
                fake.takeRenewed();
                assertThat(fake.cursorState.get("runsOffset")).as("失败原位").isEqualTo(offsetBefore);
                failedOnce = true;
                continue;
            }
            assertThat(renewal.renewActivity(TENANT, USER, SESSION, "run-0", DATA_KEY))
                    .isEqualTo(SessionActivityRenewal.Result.RENEWED);
            maxHscanPerPass = Math.max(maxHscanPerPass, fake.takeHscanCalls());
            List<String> passKeys = fake.takeRenewed();
            assertThat(passKeys).hasSizeLessThanOrEqualTo(1024);
            renewed.addAll(passKeys);
            successfulPasses++;
            if (successfulPasses > 200) {
                fail("oversized run page did not converge within 200 successful passes");
            }
        }

        assertThat(successfulPasses).as("1441 run / 每拍 8 个 = 181 拍").isEqualTo(181);
        assertThat(maxHscanPerPass).as("每拍最多 8 个 HSCAN 响应").isLessThanOrEqualTo(8);
        assertThat(successfulPasses * SessionActivityRenewal.THROTTLE_WINDOW.toMinutes())
                .as("181 × 60s = 181 分钟 < 24h 滑动 TTL")
                .isLessThan(Duration.ofDays(1).toMinutes());
        assertThat(fake.cursorState).as("整页完成才清空状态").isEmpty();
        for (String runId : runs) {
            assertThat(renewed).contains(RunStore.runScopedKey(RunStore.RUN_PREFIX, runId));
        }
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

    private static String attachmentIndexKey() {
        return TenantKeyScope.scoped("ai:form:att:sess:", TENANT, USER, SESSION);
    }

    private static String stagingKey(String token) {
        return "chat:mem:staging:" + TenantKeyScope.segmentOf(TENANT, USER) + SessionKeyCodec.hashTag(SESSION) + ":"
                + token;
    }

    private static String formIndexKey(String runId, String toolCallId) {
        return "ai:form:att:form:" + TenantKeyScope.segmentOf(TENANT, USER) + runId + ":" + toolCallId;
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

        private boolean entriesCalled;

        private int multiGetCalls;

        private int hscanCalls;

        private int throttleWrites;

        private final Map<String, ValueScanCursor<byte[]>> setPageCache = new LinkedHashMap<>();

        @SuppressWarnings("unchecked")
        private RenewalFake() {
            this.template = mock(StringRedisTemplate.class);
            ValueOperations<String, String> values = mock(ValueOperations.class);
            HashOperations<String, Object, Object> hashes = mock(HashOperations.class);
            ZSetOperations<String, String> zsets = mock(ZSetOperations.class);
            when(this.template.opsForValue()).thenReturn(values);
            when(this.template.opsForHash()).thenReturn(hashes);
            when(this.template.opsForZSet()).thenReturn(zsets);
            when(values.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenAnswer(invocation -> {
                this.throttleWrites++;
                return true;
            });
            when(values.get(anyString())).thenAnswer(invocation -> this.currentRunId);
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
                    .thenAnswer(this::applyState);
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
            List<String> batch = new ArrayList<>();
            doAnswer(command -> {
                batch.add(text(command.getArgument(0)));
                return true;
            }).when(connection).pExpire(any(byte[].class), anyLong());
            callback.doInRedis(connection);
            this.renewed.addAll(batch);
            return Collections.nCopies(batch.size(), Boolean.TRUE);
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
