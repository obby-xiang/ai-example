package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.history.ConversationTranscriptStore;
import com.example.configmgr.ai.memory.RedisChatMemoryRepository;
import com.example.configmgr.ai.memory.SessionKeyCodec;
import com.example.configmgr.ai.observe.LogSampling;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.session.SessionPurgeGuard;
import com.example.configmgr.ai.tenant.RunIdentityScope;
import com.example.configmgr.ai.tenant.TenantKeyScope;
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import io.lettuce.core.MapScanCursor;
import io.lettuce.core.RedisFuture;
import io.lettuce.core.ScanArgs;
import io.lettuce.core.ScanCursor;
import io.lettuce.core.ValueScanCursor;
import io.lettuce.core.cluster.api.async.RedisClusterAsyncCommands;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 会话活动的<b>按索引分页续期</b>：一次真实用户活动在 {@link #THROTTLE_WINDOW} 内只由一个实例执行，
 * 把会话级键恒续、并按各自的续传游标处理一段 run / 表单 / 附件 / 暂存键。
 *
 * <h2>状态容量（本轮容量修复）</h2>
 * <ul>
 *   <li><b>不每拍 HGETALL</b>：只 {@code HMGET} 固定的 11 个游标字段（含超容量 run 页的页内偏移）；
 *       表单字段只对"本拍切片内的 run"再 {@code HMGET} 一次（≤ {@link #RUNS_PER_PASS} × 3 个字段）。
 *       字段数有固定上界，读取量不随字段增长。</li>
 *   <li><b>额外轮不建表单游标</b>：触发 run / current run 若不在当前 run 页切片里，只续其 17 条登记键；
 *       表单索引交给全量 run 页处理。表单游标只为"当前切片内、尚未扫完"的 run 保留，
 *       因此同时存在的表单字段 ≤ {@link #RUNS_PER_PASS} × 3。</li>
 *   <li><b>pending 有成员与字节上限</b>：每个 pending 最多 {@link #PENDING_MEMBER_CAP} 个成员、
 *       {@link #PENDING_BYTE_CAP} 字节（序列化前检查）。页内剩余成员只在"整页可放入 pending"时持久化。
 *       单次扫描返回超过容量时：附件/暂存/表单页把<b>这一页</b>在本拍按多批 pipeline 消费（不循环追游标，
 *       下一拍从该页的下一页游标继续）；超容量 run 页则每拍最多处理 {@link #RUNS_PER_PASS} 个 run、
 *       每个 run 最多一次 HSCAN，首个未完成的 run 停止本拍窗口并由 `runsOffset` + 表单游标跨拍续接。
 *       两条路径都不丢成员、不永久失败；该异常路径以 WARN 记录，属于"单次 Redis 响应"这一自然上界。</li>
 *   <li><b>背压</b>：pending 非空时不再拉取新页，只按配额消费 pending；整页成员全部成功后才推进游标。</li>
 * </ul>
 *
 * <h2>SCAN COUNT 不是页大小上限</h2>
 * {@code SSCAN}/{@code HSCAN} 的 {@code COUNT} 只是单次调用的工作量提示。代码用
 * {@link #SCAN_HINT_COUNT} 发提示，但按实际返回成员处理；{@link #PIPELINE_BATCH_SIZE} 只影响一次往返的
 * {@code PEXPIRE} 条数，{@link #KEYS_PER_PASS} 是正常路径的整拍键预算（由各来源配额决定，与返回大小无关）。
 *
 * <h2>失败与 TTL</h2>
 * 任一批 {@code PEXPIRE} 失败、扫描失败或游标写入失败都返回 {@code FAILED}；失败不写任何状态、不释放节流窗，
 * 下一窗从同一位置重试。所有游标与 pending 都存在会话级 HASH
 * {@code ai:session:user-activity-shard:<tenantId>:<userId>:<sessionId>}，TTL 取
 * {@link AiProperties#getEffectiveSessionTtl()}（≤24h），每拍随会话键续期；会话销毁按同一键删除。
 */
@Slf4j
@Component
public class SessionActivityRenewal {

    /**
     * 会话活动续期的节流窗：窗口内同一会话只允许一个实例执行一次续期。
     */
    public static final Duration THROTTLE_WINDOW = Duration.ofSeconds(60);

    /**
     * 会话级游标键前缀（会话级 HASH；身份段与其他会话键同源，单键命令不需要 hash tag）。
     */
    public static final String SHARD_CURSOR_PREFIX = "ai:session:user-activity-shard:";

    /**
     * 单条 pipeline 的命令数（只影响一次往返的 {@code PEXPIRE} 条数，与扫描返回大小无关）。
     */
    private static final int PIPELINE_BATCH_SIZE = 64;

    /**
     * 单次 {@code SSCAN}/{@code HSCAN} 的 {@code COUNT} 提示；它<b>不是</b>返回成员数的上限。
     */
    private static final int SCAN_HINT_COUNT = 64;

    /**
     * 全量 run SET 每拍最多处理多少条 run（配额，与实际返回页大小无关）。
     */
    private static final int RUNS_PER_PASS = 8;

    /**
     * 活动 run ZSET 每拍最多处理多少条 run；起点每拍滑动 1，连续若干拍覆盖全部活动轮。
     */
    private static final int ACTIVE_RUNS_PER_PASS = 4;

    /**
     * 附件会话索引每拍最多处理多少件附件（每件 2 条键）。
     */
    private static final int ATTACHMENTS_PER_PASS = 24;

    /**
     * 暂存索引每拍最多处理多少个 token（每个 token 1 条键）。
     */
    private static final int STAGING_TOKENS_PER_PASS = 24;

    /**
     * 单个 run 的表单索引每拍最多处理多少条待决条目（每条 2 条键）。
     */
    private static final int FORM_ITEMS_PER_PASS = 6;

    /**
     * 正常路径的整拍键数硬上限：来源配额叠加后的安全余量；与扫描实际返回大小无关。
     */
    private static final int KEYS_PER_PASS = 1024;

    /**
     * 单个 pending 字段最多保存多少成员；超过则整页在本拍消费，不落超容量 pending。
     */
    private static final int PENDING_MEMBER_CAP = 512;

    /**
     * 单个 pending 字段序列化后的最大字节数；超过则整页在本拍消费，不落超容量 pending。
     */
    private static final int PENDING_BYTE_CAP = 64 * 1024;

    /**
     * 未推进的游标值（Redis SCAN 家族的起始/结束游标）。
     */
    private static final String INITIAL_CURSOR = "0";

    /**
     * 附件登记键前缀（与会话索引、表单索引共用一个命名空间）。
     */
    private static final String ATTACHMENT_PREFIX = "ai:form:att:";

    /**
     * 附件已消费墓碑前缀。
     */
    private static final String ATTACHMENT_CONSUMED_PREFIX = "ai:form:att:used:";

    /**
     * 附件会话索引前缀。
     */
    private static final String ATTACHMENT_INDEX_PREFIX = "ai:form:att:sess:";

    /**
     * 表单索引前缀。
     */
    private static final String FORM_INDEX_PREFIX = "ai:form:att:form:";

    /**
     * 全量 run SET 的游标字段组：当前页起始游标、下一页游标、本页剩余 runId。
     */
    private static final PageFields RUNS_PAGES = new PageFields("runsCursor", "runsNext", "runsPending");

    /**
     * 超容量 run 页的页内偏移：已经完整处理（含表单扫描）的 run 数；只在该异常路径使用。
     */
    private static final String RUNS_OFFSET_FIELD = "runsOffset";

    /**
     * 活动 run ZSET 的页起点字段。
     */
    private static final String ACTIVE_PAGE_FIELD = "activePage";

    /**
     * 附件会话索引的游标字段组。
     */
    private static final PageFields ATTACHMENT_PAGES = new PageFields("attachCursor", "attachNext", "attachPending");

    /**
     * 暂存索引的游标字段组。
     */
    private static final PageFields STAGING_PAGES = new PageFields("stagingCursor", "stagingNext", "stagingPending");

    /**
     * 表单游标字段组前缀：{@code formCursor:<runId>} / {@code formNext:<runId>} / {@code formPending:<runId>}。
     */
    private static final String FORM_CURSOR_PREFIX = "formCursor:";

    /**
     * 表单下一页游标字段前缀。
     */
    private static final String FORM_NEXT_PREFIX = "formNext:";

    /**
     * 表单本页剩余 toolCallId 字段前缀。
     */
    private static final String FORM_PENDING_PREFIX = "formPending:";

    /**
     * 每拍固定读取的游标字段（不含按 run 区分的表单字段）。
     */
    private static final List<String> FIXED_FIELDS = List.of(
            RUNS_PAGES.cursorField(), RUNS_PAGES.nextField(), RUNS_PAGES.pendingField(),
            RUNS_OFFSET_FIELD,
            ACTIVE_PAGE_FIELD,
            ATTACHMENT_PAGES.cursorField(), ATTACHMENT_PAGES.nextField(), ATTACHMENT_PAGES.pendingField(),
            STAGING_PAGES.cursorField(), STAGING_PAGES.nextField(), STAGING_PAGES.pendingField());

    /**
     * 把本拍游标更新原子写入会话游标 HASH：{@code ARGV[1]} 是 TTL，其余为字段/值对，空值表示删除。
     */
    private static final RedisScript<Long> STORE_STATE = new DefaultRedisScript<>("""
            local ttl = ARGV[1]
            for index = 2, #ARGV, 2 do
                local field = ARGV[index]
                local value = ARGV[index + 1]
                if value == '' then
                    redis.call('HDEL', KEYS[1], field)
                else
                    redis.call('HSET', KEYS[1], field, value)
                end
            end
            redis.call('PEXPIRE', KEYS[1], ttl)
            return 1
            """, Long.class);

    public enum Result {

        RENEWED,

        SKIPPED,

        FAILED
    }

    /**
     * 本拍要续期的键与游标更新；{@code oversized} 标记本拍消费了超过 pending 容量的单次扫描响应。
     */
    private static final class RenewalPlan {

        private final Set<String> keys = new LinkedHashSet<>();

        private final Map<String, String> updates = new LinkedHashMap<>();

        private boolean oversized;
    }

    /**
     * 一页 SET 扫描结果：成员与下一页 SSCAN 游标。
     */
    private record ScanPage(List<String> members, String nextCursor) {
    }

    /**
     * 一页表单 HASH 扫描结果：toolCallId 与下一页 HSCAN 游标。
     */
    private record FormPage(List<String> toolCallIds, String nextCursor) {
    }

    /**
     * 一个扫描族的当前页状态：起始游标、下一页游标、本页尚未处理的成员。
     */
    private record PageState(String cursor, String next, List<String> pending) {
    }

    /**
     * 一个扫描族的三个 HASH 字段名。
     */
    private record PageFields(String cursorField, String nextField, String pendingField) {

        private List<String> all() {
            return List.of(this.cursorField, this.nextField, this.pendingField);
        }
    }

    private final StringRedisTemplate redis;

    private final AiProperties properties;

    private SessionPurgeGuard purgeGuard;

    public SessionActivityRenewal(StringRedisTemplate redis, AiProperties properties) {
        this.redis = redis;
        this.properties = properties;
    }

    @Autowired(required = false)
    void setPurgeGuard(SessionPurgeGuard purgeGuard) {
        this.purgeGuard = purgeGuard;
    }

    public boolean isActivityRenewed(long tenantId, long userId, String sessionId, String runId, String dataKey) {
        return renewActivity(tenantId, userId, sessionId, runId, dataKey) == Result.RENEWED;
    }

    public Result renewActivity(long tenantId, long userId, String sessionId, String runId, String dataKey) {
        if (!TenantKeyScope.hasIdentity(tenantId, userId) || !AiSessionService.isValidSessionId(sessionId)
                || StringUtils.isBlank(dataKey)) {
            return Result.FAILED;
        }
        try {
            if (this.purgeGuard != null && this.purgeGuard.isArmed(sessionId, tenantId, userId)) {
                return Result.SKIPPED;
            }
        } catch (RuntimeException ex) {
            if (LogSampling.canAcquire("session-activity-purge-guard")) {
                log.warn("session activity purge guard read failed sessionId={}", sessionId, ex);
            }
            return Result.FAILED;
        }
        String throttleKey = TenantKeyScope.scoped("ai:session:user-activity:", tenantId, userId, sessionId);
        String ownerToken = UUID.randomUUID().toString();
        Boolean acquired;
        try {
            acquired = this.redis.opsForValue().setIfAbsent(throttleKey, ownerToken, THROTTLE_WINDOW);
        } catch (RuntimeException ex) {
            if (LogSampling.canAcquire("session-activity-window")) {
                log.warn("session activity renewal window claim failed sessionId={} runId={}", sessionId, runId, ex);
            }
            return Result.FAILED;
        }
        if (acquired == null) {
            return Result.FAILED;
        }
        if (Boolean.FALSE.equals(acquired)) {
            return Result.SKIPPED;
        }
        return renewAll(tenantId, userId, sessionId, runId, dataKey) ? Result.RENEWED : Result.FAILED;
    }

    private boolean renewAll(long tenantId, long userId, String sessionId, String runId, String dataKey) {
        try {
            Duration ttl = this.properties.getEffectiveSessionTtl();
            String cursorKey = shardCursorKey(tenantId, userId, sessionId);
            Map<String, String> fixed = readFields(cursorKey, FIXED_FIELDS);
            RenewalPlan plan = new RenewalPlan();
            try (RunIdentityScope.Scope ignored = RunIdentityScope.open(tenantId, userId)) {
                plan.keys.addAll(sessionKeys(tenantId, userId, sessionId, dataKey));
                planRuns(tenantId, userId, sessionId, runId, cursorKey, fixed, plan);
                planAttachments(tenantId, userId, sessionId, fixed, plan);
                planStaging(tenantId, userId, sessionId, fixed, plan);
            }
            if (plan.oversized && LogSampling.canAcquire("session-activity-oversized-page")) {
                log.warn("session activity oversized scan page processed with a bounded budget sessionId={} keys={}",
                        sessionId, plan.keys.size());
            }
            if (plan.keys.size() > KEYS_PER_PASS && !plan.oversized) {
                log.error("session activity renewal pass exceeds the key budget sessionId={} keys={} cap={}",
                        sessionId, plan.keys.size(), KEYS_PER_PASS);
                return false;
            }
            if (!renewKeys(new ArrayList<>(plan.keys), ttl, sessionId, dataKey)) {
                return false;
            }
            persistState(cursorKey, plan.updates, ttl, sessionId);
            return true;
        } catch (RuntimeException ex) {
            if (LogSampling.canAcquire("session-activity-renew-all")) {
                log.warn("session activity renewal failed sessionId={} runId={}", sessionId, runId, ex);
            }
            return false;
        }
    }

    /**
     * 只读取指定字段（{@code HMGET}），不做每拍 HGETALL；缺失字段不出现在结果里。
     */
    private Map<String, String> readFields(String cursorKey, List<String> fields) {
        Map<String, String> state = new LinkedHashMap<>();
        if (fields.isEmpty()) {
            return state;
        }
        HashOperations<String, String, String> hashes = this.redis.opsForHash();
        List<String> values = hashes.multiGet(cursorKey, fields);
        if (values == null) {
            return state;
        }
        for (int index = 0; index < fields.size() && index < values.size(); index++) {
            if (values.get(index) != null) {
                state.put(fields.get(index), values.get(index));
            }
        }
        return state;
    }

    /**
     * 把本拍游标更新原子写入会话游标键；空字符串值删除字段，不产生空切片。
     *
     * @throws IllegalStateException 游标没有写成功（本拍按失败上报，下一窗从同一位置重试）
     */
    private void persistState(String cursorKey, Map<String, String> updates, Duration ttl, String sessionId) {
        if (updates.isEmpty()) {
            return;
        }
        List<Object> arguments = new ArrayList<>(updates.size() * 2 + 1);
        arguments.add(String.valueOf(ttl.toMillis()));
        for (Map.Entry<String, String> entry : updates.entrySet()) {
            arguments.add(entry.getKey());
            arguments.add(entry.getValue() == null ? "" : entry.getValue());
        }
        try {
            Long stored = this.redis.execute(STORE_STATE, List.of(cursorKey), arguments.toArray());
            if (stored == null) {
                throw new IllegalStateException("Session activity cursor state was not stored");
            }
        } catch (RuntimeException ex) {
            if (LogSampling.canAcquire("session-activity-cursor-store")) {
                log.warn("session activity cursor persist failed sessionId={}", sessionId, ex);
            }
            throw new IllegalStateException("Failed to persist the session activity cursor state", ex);
        }
    }

    /**
     * 规划本拍的 run 键：全量 SET 的一页（按 {@link #RUNS_PER_PASS} 分拍）+ 触发/当前 run 的登记键 + 活动 ZSET 一页。
     *
     * <p>额外轮（触发 run / current run）<b>不</b>建立表单游标：它们不在当前页切片里时只续 17 条登记键，
     * 表单索引由全量 run 页覆盖，避免不同轮在跨拍期间累积表单字段。
     */
    private void planRuns(long tenantId, long userId, String sessionId, String runId, String cursorKey,
                          Map<String, String> fixed, RenewalPlan plan) {
        PageState page = readPageState(fixed, RUNS_PAGES, sessionId);
        long offset = longValue(fixed.get(RUNS_OFFSET_FIELD));
        List<String> slice = List.of();
        if (!page.pending().isEmpty()) {
            plan.updates.put(RUNS_OFFSET_FIELD, "");
            slice = planRunPageSlice(tenantId, userId, sessionId, cursorKey, page, plan);
        } else {
            ScanPage fetched = scanSetPage(runsIndexKey(tenantId, userId, sessionId), page.cursor(),
                    SCAN_HINT_COUNT);
            if (fitsPending(fetched.members())) {
                plan.updates.put(RUNS_OFFSET_FIELD, "");
                slice = planRunPageSlice(tenantId, userId, sessionId, cursorKey,
                        new PageState(page.cursor(), valueOrZero(fetched.nextCursor()), fetched.members()), plan);
            } else {
                planOversizedRunPage(tenantId, userId, sessionId, cursorKey, page.cursor(), fetched, offset, plan);
            }
        }
        Set<String> processed = new LinkedHashSet<>(slice);
        String currentRun = readCurrentRunId(tenantId, userId, sessionId);
        planExtraRunKeys(plan, sessionId, runId, processed);
        planExtraRunKeys(plan, sessionId, currentRun, processed);
        planActiveRunKeys(tenantId, userId, sessionId, fixed, plan);
    }

    /**
     * 超容量 run 页：本拍从页内偏移 {@code offset} 起最多处理 {@link #RUNS_PER_PASS} 个 run，
     * 每个 run 最多一次 HSCAN 响应；按页内顺序遇到第一个表单未完成的 run 就停止本拍窗口，
     * 保留 `runsOffset` 与该 run 的表单游标，下一拍从同一位置继续。整页所有 run（含表单扫描）
     * 完成后才把 SSCAN 游标推进到下一页。页每拍重新读取一次（单次 SSCAN 响应），不做无界级联扫描。
     */
    private void planOversizedRunPage(long tenantId, long userId, String sessionId, String cursorKey,
                                      String pageCursor, ScanPage fetched, long offset, RenewalPlan plan) {
        List<String> members = fetched.members();
        long nextOffset = offset;
        int limit = (int) Math.min((long) RUNS_PER_PASS, members.size() - nextOffset);
        List<String> window = new ArrayList<>(Math.max(limit, 0));
        for (int index = 0; index < limit; index++) {
            window.add(members.get((int) nextOffset + index));
        }
        Map<String, String> formState = readFormFields(cursorKey, window);
        for (String runId : window) {
            addRunKeysFor(plan, sessionId, runId);
            if (!planFormPage(tenantId, userId, sessionId, runId, formState, plan)) {
                break;
            }
            nextOffset++;
        }
        if (nextOffset >= members.size()) {
            recordPage(plan, RUNS_PAGES, new PageState(valueOrZero(fetched.nextCursor()), INITIAL_CURSOR, List.of()));
            plan.updates.put(RUNS_OFFSET_FIELD, "");
        } else {
            recordPage(plan, RUNS_PAGES, new PageState(valueOrZero(pageCursor),
                    valueOrZero(fetched.nextCursor()), List.of()));
            plan.updates.put(RUNS_OFFSET_FIELD, Long.toString(nextOffset));
        }
        plan.oversized = true;
    }

    /**
     * 正常路径：处理当前页切片（≤ {@link #RUNS_PER_PASS}），表单未完成的 run 留在 pending，整页完成才推进游标。
     */
    private List<String> planRunPageSlice(long tenantId, long userId, String sessionId, String cursorKey,
                                          PageState page, RenewalPlan plan) {
        List<String> slice = take(page.pending(), RUNS_PER_PASS);
        Map<String, String> formState = readFormFields(cursorKey, slice);
        List<String> remaining = new ArrayList<>();
        for (String pageRunId : slice) {
            addRunKeysFor(plan, sessionId, pageRunId);
            if (!planFormPage(tenantId, userId, sessionId, pageRunId, formState, plan)) {
                remaining.add(pageRunId);
            }
        }
        remaining.addAll(page.pending().subList(slice.size(), page.pending().size()));
        recordPage(plan, RUNS_PAGES, remaining.isEmpty()
                ? new PageState(valueOrZero(page.next()), INITIAL_CURSOR, List.of())
                : new PageState(page.cursor(), page.next(), remaining));
        return slice;
    }

    /**
     * 一次读取切片内 run 的表单字段（≤ {@link #RUNS_PER_PASS} × 3），不做全量读取。
     */
    private Map<String, String> readFormFields(String cursorKey, List<String> runs) {
        List<String> fields = new ArrayList<>(runs.size() * 3);
        for (String runId : runs) {
            fields.addAll(formFields(runId).all());
        }
        return readFields(cursorKey, fields);
    }

    /**
     * 额外轮只续 17 条登记键；不建立/推进表单游标（表单交给全量 run 页）。
     */
    private void planExtraRunKeys(RenewalPlan plan, String sessionId, String runId, Set<String> processed) {
        if (StringUtils.isBlank(runId) || !processed.add(runId)) {
            return;
        }
        addRunKeysFor(plan, sessionId, runId);
    }

    /**
     * 处理切片内某个 run 的表单索引：整页成员按 {@link #FORM_ITEMS_PER_PASS} 分拍消费；
     * 整页消费完且下一页游标为 {@code 0} 才算该 run 的表单扫描完成。
     *
     * @return {@code true} = 该 run 的表单扫描已完整结束（本拍或更早）
     */
    private boolean planFormPage(long tenantId, long userId, String sessionId, String runId,
                                 Map<String, String> formState, RenewalPlan plan) {
        PageFields fields = formFields(runId);
        PageState page = readPageState(formState, fields, sessionId);
        if (!page.pending().isEmpty() && !fitsPending(page.pending())) {
            addFormKeys(plan, tenantId, userId, runId, page.pending());
            boolean finished = INITIAL_CURSOR.equals(page.next());
            recordPage(plan, fields, new PageState(valueOrZero(page.next()), INITIAL_CURSOR, List.of()));
            plan.oversized = true;
            return finished;
        }
        if (page.pending().isEmpty()) {
            FormPage fetched = scanHashPage(RunStore.runScopedKey(RunStore.PENDING_PREFIX, runId),
                    page.cursor(), SCAN_HINT_COUNT);
            if (!fitsPending(fetched.toolCallIds())) {
                addFormKeys(plan, tenantId, userId, runId, fetched.toolCallIds());
                boolean finished = INITIAL_CURSOR.equals(fetched.nextCursor());
                recordPage(plan, fields,
                        new PageState(valueOrZero(fetched.nextCursor()), INITIAL_CURSOR, List.of()));
                plan.oversized = true;
                return finished;
            }
            if (fetched.toolCallIds().isEmpty()) {
                boolean finished = INITIAL_CURSOR.equals(fetched.nextCursor());
                recordPage(plan, fields,
                        new PageState(valueOrZero(fetched.nextCursor()), INITIAL_CURSOR, List.of()));
                return finished;
            }
            page = new PageState(page.cursor(), valueOrZero(fetched.nextCursor()), fetched.toolCallIds());
        }
        List<String> slice = take(page.pending(), FORM_ITEMS_PER_PASS);
        addFormKeys(plan, tenantId, userId, runId, slice);
        boolean consumedAll = slice.size() == page.pending().size();
        boolean finished = consumedAll && INITIAL_CURSOR.equals(page.next());
        recordPage(plan, fields, consumedAll
                ? new PageState(valueOrZero(page.next()), INITIAL_CURSOR, List.of())
                : new PageState(page.cursor(), page.next(), page.pending().subList(slice.size(),
                        page.pending().size())));
        return finished;
    }

    private void addFormKeys(RenewalPlan plan, long tenantId, long userId, String runId, List<String> toolCallIds) {
        for (String toolCallId : toolCallIds) {
            plan.keys.add(formIndexKey(tenantId, userId, runId, toolCallId));
            plan.keys.add(ExportFilterDraftStore.confirmedKey(runId, toolCallId));
        }
    }

    /**
     * 活动 run ZSET 一页：按 activePage 滑动 1 格取 {@link #ACTIVE_RUNS_PER_PASS} 条，只续登记键。
     */
    private void planActiveRunKeys(long tenantId, long userId, String sessionId, Map<String, String> fixed,
                                   RenewalPlan plan) {
        String key = TenantKeyScope.scoped(RunStore.SESSION_ACTIVE_PREFIX, tenantId, userId, sessionId);
        Long total = this.redis.opsForZSet().size(key);
        if (total == null) {
            throw new IllegalStateException("Session activity active-run index size is unavailable");
        }
        if (total == 0L) {
            plan.updates.put(ACTIVE_PAGE_FIELD, "");
            return;
        }
        int page = (int) Math.min(ACTIVE_RUNS_PER_PASS, total);
        int start = (int) Math.floorMod(longValue(fixed.get(ACTIVE_PAGE_FIELD)), total);
        addActivePage(key, start, page, sessionId, plan);
        long overflow = start + (long) page - total;
        if (overflow > 0L) {
            addActivePage(key, 0, (int) overflow, sessionId, plan);
        }
        plan.updates.put(ACTIVE_PAGE_FIELD, total > ACTIVE_RUNS_PER_PASS
                ? Long.toString(start + 1L) : "");
    }

    /**
     * 取活动 ZSET 的一段并登记其 run 键。
     *
     * @throws IllegalStateException ZSET 页读取结果不可用（本拍按失败上报）
     */
    private void addActivePage(String key, long start, int count, String sessionId, RenewalPlan plan) {
        Set<String> runs = this.redis.opsForZSet().range(key, start, start + count - 1L);
        if (runs == null) {
            throw new IllegalStateException("Session activity active-run page is unavailable");
        }
        for (String runId : runs) {
            if (StringUtils.isNotBlank(runId)) {
                addRunKeysFor(plan, sessionId, runId);
            }
        }
    }

    /**
     * 附件会话索引一页：按 {@link #ATTACHMENTS_PER_PASS} 分拍消费，整页成功才推进 SSCAN 游标。
     */
    private void planAttachments(long tenantId, long userId, String sessionId, Map<String, String> fixed,
                                 RenewalPlan plan) {
        String segment = TenantKeyScope.segmentOf(tenantId, userId);
        planSetFamily(fixed, TenantKeyScope.scoped(ATTACHMENT_INDEX_PREFIX, tenantId, userId, sessionId),
                ATTACHMENT_PAGES, ATTACHMENTS_PER_PASS, sessionId, plan, fileId -> {
                    if (StringUtils.isNotBlank(fileId)) {
                        plan.keys.add(ATTACHMENT_PREFIX + segment + fileId);
                        plan.keys.add(ATTACHMENT_CONSUMED_PREFIX + segment + fileId);
                    }
                });
    }

    /**
     * 暂存索引一页：按 {@link #STAGING_TOKENS_PER_PASS} 分拍消费，整页成功才推进 SSCAN 游标。
     */
    private void planStaging(long tenantId, long userId, String sessionId, Map<String, String> fixed,
                             RenewalPlan plan) {
        String prefix = "chat:mem:staging:" + TenantKeyScope.segmentOf(tenantId, userId)
                + SessionKeyCodec.hashTag(sessionId) + ":";
        planSetFamily(fixed, RedisChatMemoryRepository.stagingIndexKey(sessionId), STAGING_PAGES,
                STAGING_TOKENS_PER_PASS, sessionId, plan, token -> {
                    if (StringUtils.isNotBlank(token)) {
                        plan.keys.add(prefix + token);
                    }
                });
    }

    /**
     * 通用 SET 扫描族：pending 非空时背压消费；空时取一页；整页放不进 pending 容量则本拍整页消费。
     */
    private void planSetFamily(Map<String, String> fixed, String key, PageFields fields, int perPass,
                               String sessionId, RenewalPlan plan, Consumer<String> keyAdder) {
        PageState page = readPageState(fixed, fields, sessionId);
        if (!page.pending().isEmpty() && !fitsPending(page.pending())) {
            for (String member : page.pending()) {
                keyAdder.accept(member);
            }
            recordPage(plan, fields, new PageState(valueOrZero(page.next()), INITIAL_CURSOR, List.of()));
            plan.oversized = true;
            return;
        }
        if (page.pending().isEmpty()) {
            ScanPage fetched = scanSetPage(key, page.cursor(), SCAN_HINT_COUNT);
            if (!fitsPending(fetched.members())) {
                for (String member : fetched.members()) {
                    keyAdder.accept(member);
                }
                recordPage(plan, fields,
                        new PageState(valueOrZero(fetched.nextCursor()), INITIAL_CURSOR, List.of()));
                plan.oversized = true;
                return;
            }
            page = new PageState(page.cursor(), valueOrZero(fetched.nextCursor()), fetched.members());
        }
        List<String> slice = take(page.pending(), perPass);
        for (String member : slice) {
            keyAdder.accept(member);
        }
        boolean consumedAll = slice.size() == page.pending().size();
        recordPage(plan, fields, consumedAll
                ? new PageState(valueOrZero(page.next()), INITIAL_CURSOR, List.of())
                : new PageState(page.cursor(), page.next(), page.pending().subList(slice.size(),
                        page.pending().size())));
    }

    /**
     * 读取一个扫描族的当前页状态（游标/下一页/本页剩余成员）。
     */
    private PageState readPageState(Map<String, String> state, PageFields fields, String sessionId) {
        return new PageState(valueOrZero(state.get(fields.cursorField())),
                valueOrZero(state.get(fields.nextField())),
                decodeIds(state.get(fields.pendingField()), sessionId));
    }

    /**
     * 记录一个扫描族的页状态；{@code 0} 游标/空 pending 以删除字段表示，避免产生空切片。
     */
    private static void recordPage(RenewalPlan plan, PageFields fields, PageState page) {
        plan.updates.put(fields.cursorField(), initialAsEmpty(page.cursor()));
        plan.updates.put(fields.nextField(), initialAsEmpty(page.next()));
        plan.updates.put(fields.pendingField(), page.pending().isEmpty() ? "" : encodeIds(page.pending()));
    }

    /**
     * 单个 run 的 17 条续期键：16 条登记键 + 1 条导出草稿键。
     */
    private void addRunKeysFor(RenewalPlan plan, String sessionId, String runId) {
        addRunKeys(plan.keys, SessionKeyRegistry.Renewal.HEARTBEAT, runId);
        addRunKeys(plan.keys, SessionKeyRegistry.Renewal.READ, runId);
        addRunKeys(plan.keys, SessionKeyRegistry.Renewal.WRITE, runId);
        if (sessionId != null) {
            plan.keys.add(ExportFilterDraftStore.draftKey(sessionId, runId));
        }
    }

    /**
     * 当前挂起轮索引（读失败按本拍失败处理，不把未知当空）。
     */
    private String readCurrentRunId(long tenantId, long userId, String sessionId) {
        return this.redis.opsForValue()
                .get(TenantKeyScope.scoped(RunStore.SESSION_CURRENT_PREFIX, tenantId, userId, sessionId));
    }

    /**
     * 一页 {@code SSCAN}：单键命令按 key 路由；一次只发一个 COUNT 提示，返回的成员可以多于该提示。
     */
    private ScanPage scanSetPage(String key, String cursor, int count) {
        Object page = this.redis.execute((RedisCallback<Object>) connection -> {
            RedisClusterAsyncCommands<byte[], byte[]> commands = nativeCommands(connection);
            RedisFuture<ValueScanCursor<byte[]>> future = commands.sscan(bytes(key), ScanCursor.of(cursor),
                    ScanArgs.Builder.limit(count));
            return future.toCompletableFuture().join();
        });
        if (!(page instanceof ValueScanCursor<?> scan)) {
            throw new IllegalStateException("Session activity set scan returned no scan cursor page");
        }
        List<String> members = new ArrayList<>();
        for (Object value : scan.getValues()) {
            if (value instanceof byte[] encoded) {
                members.add(new String(encoded, StandardCharsets.UTF_8));
            }
        }
        return new ScanPage(members, scan.getCursor());
    }

    /**
     * 一页 {@code HSCAN}：用于单个 run 的待决表单索引；返回的成员可以多于 COUNT 提示。
     */
    private FormPage scanHashPage(String key, String cursor, int count) {
        Object page = this.redis.execute((RedisCallback<Object>) connection -> {
            RedisClusterAsyncCommands<byte[], byte[]> commands = nativeCommands(connection);
            RedisFuture<MapScanCursor<byte[], byte[]>> future = commands.hscan(bytes(key), ScanCursor.of(cursor),
                    ScanArgs.Builder.limit(count));
            return future.toCompletableFuture().join();
        });
        if (!(page instanceof MapScanCursor<?, ?> scan)) {
            throw new IllegalStateException("Session activity hash scan returned no scan cursor page");
        }
        List<String> toolCallIds = new ArrayList<>();
        for (Object field : scan.getMap().keySet()) {
            if (field instanceof byte[] encoded) {
                toolCallIds.add(new String(encoded, StandardCharsets.UTF_8));
            }
        }
        return new FormPage(toolCallIds, scan.getCursor());
    }

    @SuppressWarnings("unchecked")
    private static RedisClusterAsyncCommands<byte[], byte[]> nativeCommands(RedisConnection connection) {
        Object nativeConnection = connection.getNativeConnection();
        if (!(nativeConnection instanceof RedisClusterAsyncCommands<?, ?>)) {
            throw new IllegalStateException("Session activity pagination requires Lettuce async commands");
        }
        return (RedisClusterAsyncCommands<byte[], byte[]>) nativeConnection;
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * 会话活动续期游标键（会话级 HASH；身份段与其他会话键同源，单键命令不需要 hash tag）。
     */
    private static String shardCursorKey(long tenantId, long userId, String sessionId) {
        return TenantKeyScope.scoped(SHARD_CURSOR_PREFIX, tenantId, userId, sessionId);
    }

    private static String runsIndexKey(long tenantId, long userId, String sessionId) {
        return TenantKeyScope.scoped(RunStore.SESSION_RUNS_PREFIX, tenantId, userId, sessionId);
    }

    private static PageFields formFields(String runId) {
        return new PageFields(FORM_CURSOR_PREFIX + runId, FORM_NEXT_PREFIX + runId, FORM_PENDING_PREFIX + runId);
    }

    private static String formIndexKey(long tenantId, long userId, String runId, String toolCallId) {
        return FORM_INDEX_PREFIX + TenantKeyScope.segmentOf(tenantId, userId) + runId + ":" + toolCallId;
    }

    private static <T> List<T> take(List<T> values, int limit) {
        if (values.isEmpty() || limit <= 0) {
            return List.of();
        }
        return values.subList(0, Math.min(values.size(), limit));
    }

    /**
     * 页成员是否放得进一个 pending 字段（成员数与序列化字节双重上限）。
     */
    private static boolean fitsPending(List<String> members) {
        if (members.size() > PENDING_MEMBER_CAP) {
            return false;
        }
        return encodedBytes(members) <= PENDING_BYTE_CAP;
    }

    private static int encodedBytes(List<String> ids) {
        try {
            return AiJsonUtils.OBJECT_MAPPER.writeValueAsBytes(ids).length;
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to size the session renewal cursor page", ex);
        }
    }

    private static String valueOrZero(String value) {
        return StringUtils.isBlank(value) ? INITIAL_CURSOR : value;
    }

    private static String initialAsEmpty(String cursor) {
        return INITIAL_CURSOR.equals(cursor) ? "" : cursor;
    }

    private static long longValue(String value) {
        if (StringUtils.isBlank(value)) {
            return 0L;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException ex) {
            return 0L;
        }
    }

    /**
     * 页内剩余成员编码为 JSON；长度受 {@link #PENDING_BYTE_CAP} 约束。
     */
    private static String encodeIds(List<String> ids) {
        try {
            return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(ids);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to encode the session renewal cursor page", ex);
        }
    }

    /**
     * 解析页内剩余成员；损坏的值按空页处理（游标未推进，下一拍会重新读取同一页）。
     */
    private List<String> decodeIds(String raw, String sessionId) {
        if (StringUtils.isBlank(raw)) {
            return new ArrayList<>();
        }
        try {
            return new ArrayList<>(AiJsonUtils.OBJECT_MAPPER.readValue(raw, new TypeReference<List<String>>() {
            }));
        } catch (JsonProcessingException ex) {
            if (LogSampling.canAcquire("session-activity-cursor-decode")) {
                log.warn("session activity cursor page is unreadable (re-read from the stored cursor) sessionId={}",
                        sessionId, ex);
            }
            return new ArrayList<>();
        }
    }

    /**
     * 单次会话活动只续该会话及其 run 的键；跨会话恢复索引和身份 run 列表索引由真实 run 写入/恢复活动维护。
     */
    private Set<String> sessionKeys(long tenantId, long userId, String sessionId, String dataKey) {
        Set<String> keys = new LinkedHashSet<>();
        keys.add(dataKey);
        keys.add(TenantKeyScope.scoped("ai:session:", tenantId, userId, sessionId));
        keys.add(TenantKeyScope.scoped(RunStore.SESSION_CURRENT_PREFIX, tenantId, userId, sessionId));
        keys.add(TenantKeyScope.scoped(RunStore.SESSION_RUNS_PREFIX, tenantId, userId, sessionId));
        keys.add(TenantKeyScope.scoped(RunStore.SESSION_ACTIVE_PREFIX, tenantId, userId, sessionId));
        keys.add(shardCursorKey(tenantId, userId, sessionId));
        keys.add(TenantKeyScope.scoped(RunStore.CONTEXT_PREFIX, tenantId, userId, sessionId));
        keys.add(TenantKeyScope.scoped(RunStore.CONTEXT_LEDGER_PREFIX, tenantId, userId, sessionId));
        keys.add(TenantKeyScope.scoped("ai:ctx:events:", tenantId, userId, sessionId));
        keys.add(TenantKeyScope.scoped(RunStore.SAFETY_PREFIX, tenantId, userId, sessionId));
        keys.add(TenantKeyScope.scoped(ClientRequestRegistry.KEY_PREFIX, tenantId, userId, sessionId));
        keys.add(TenantKeyScope.scoped(ATTACHMENT_INDEX_PREFIX, tenantId, userId, sessionId));
        keys.add(CreateTaskDraftStore.KEY_PREFIX + "{" + TenantKeyScope.segmentOf(tenantId, userId) + "session:"
                + SessionKeyCodec.escapedId(sessionId) + "}");
        String memoryKey = "chat:mem:" + TenantKeyScope.segmentOf(tenantId, userId)
                + SessionKeyCodec.hashTag(sessionId);
        keys.add(memoryKey);
        keys.add(memoryKey + ":ver");
        keys.add(memoryKey + ":gen");
        keys.add(ConversationTranscriptStore.dataKey(sessionId, tenantId, userId));
        keys.add(ConversationTranscriptStore.orderKey(sessionId, tenantId, userId));
        keys.add(ConversationTranscriptStore.metaKey(sessionId, tenantId, userId));
        keys.add(ConversationTranscriptStore.truncatedKey(sessionId, tenantId, userId));
        keys.add(RedisChatMemoryRepository.stagingIndexKey(sessionId));
        return keys;
    }

    private static void addRunKeys(Set<String> keys, SessionKeyRegistry.Renewal renewal, String runId) {
        for (Function<String, String> builder : SessionKeyRegistry.renewalKeys(renewal)) {
            keys.add(builder.apply(runId));
        }
    }

    private boolean renewKeys(List<String> ordered, Duration ttl, String sessionId, String dataKey) {
        boolean success = true;
        boolean dataKeyRenewed = false;
        int missingKeys = 0;
        for (int from = 0; from < ordered.size(); from += PIPELINE_BATCH_SIZE) {
            List<String> batch = ordered.subList(from, Math.min(ordered.size(), from + PIPELINE_BATCH_SIZE));
            try {
                List<Object> results = this.redis.executePipelined((RedisCallback<Object>) connection -> {
                    for (String key : batch) {
                        connection.pExpire(bytes(key), ttl.toMillis());
                    }
                    return null;
                });
                if (results == null || results.size() != batch.size()) {
                    success = false;
                    continue;
                }
                for (int index = 0; index < batch.size(); index++) {
                    Object result = results.get(index);
                    String key = batch.get(index);
                    if (!(result instanceof Boolean)) {
                        success = false;
                    } else if (Boolean.TRUE.equals(result)) {
                        if (dataKey.equals(key)) {
                            dataKeyRenewed = true;
                        }
                    } else {
                        missingKeys++;
                        if (dataKey.equals(key)) {
                            success = false;
                        }
                    }
                }
            } catch (RuntimeException ex) {
                success = false;
                if (LogSampling.canAcquire("session-activity-renew-batch")) {
                    log.warn("session activity renewal batch failed sessionId={} keys={}", sessionId, batch.size(), ex);
                }
            }
        }
        if (missingKeys > 0 && log.isDebugEnabled()) {
            log.debug("session activity renewal skipped missing keys sessionId={} count={}", sessionId, missingKeys);
        }
        return success && dataKeyRenewed;
    }
}
