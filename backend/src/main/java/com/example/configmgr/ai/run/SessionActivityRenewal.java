package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.gate.ToolTargetResolver;
import com.example.configmgr.ai.history.ConversationTranscriptStore;
import com.example.configmgr.ai.memory.RedisChatMemoryRepository;
import com.example.configmgr.ai.memory.SessionKeyCodec;
import com.example.configmgr.ai.session.AiConversationVersionGuard;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.session.SessionPurgeGuard;
import com.example.configmgr.ai.tenant.RunContextScope;
import com.example.configmgr.ai.tenant.TenantKeyScope;
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import com.example.configmgr.job.entity.Job;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import io.lettuce.core.MapScanCursor;
import io.lettuce.core.RedisFuture;
import io.lettuce.core.ScanArgs;
import io.lettuce.core.ScanCursor;
import io.lettuce.core.ValueScanCursor;
import io.lettuce.core.cluster.api.async.RedisClusterAsyncCommands;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.ObjectUtils;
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
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 会话活动的<b>按索引分页续期</b>：一次真实用户活动在 {@link #THROTTLE_WINDOW} 内只由一个实例执行，
 * 把会话级键恒续、并按各自的续传游标处理一段 run / 待决确认 / 暂存键。
 *
 * <h2>状态容量（本轮容量修复）</h2>
 * <ul>
 *   <li><b>不每拍 HGETALL</b>：只 {@code HMGET} 固定的 8 个游标字段（含超容量 run 页的页内偏移）；
 *       待决确认字段只对"本拍切片内的 run"再 {@code HMGET} 一次（≤ {@link #RUNS_PER_PASS} × 3 个字段）。
 *       字段数有固定上界，读取量不随字段增长。</li>
 *   <li><b>额外轮不建待决确认游标</b>：触发 run / current run 若不在当前 run 页切片里，只续其 18 条登记键；
 *       待决条目确认键交给全量 run 页处理。确认游标只为"当前切片内、尚未扫完"的 run 保留，
 *       因此同时存在的确认字段 ≤ {@link #RUNS_PER_PASS} × 3。</li>
 *   <li><b>pending 有成员与字节上限</b>：每个 pending 最多 {@link #PENDING_MEMBER_CAP} 个成员、
 *       {@link #PENDING_BYTE_CAP} 字节（序列化前检查）。页内剩余成员只在"整页可放入 pending"时持久化。
 *       单次扫描返回超过容量时：暂存/确认页把<b>这一页</b>在本拍按多批 pipeline 消费（不循环追游标，
 *       下一拍从该页的下一页游标继续）；超容量 run 页则每拍最多处理 {@link #RUNS_PER_PASS} 个 run、
 *       每个 run 最多一次 HSCAN，首个未完成的 run 停止本拍窗口并由 `runsOffset` + 确认游标跨拍续接。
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
 * 一次活动在 60s 窗口内由<b>唯一 owner</b>执行：同轮按有界游标把 run / 表单 / 暂存页走完，
 * 每成功一页才落游标；任一页失败即停止（口子不续），并用 owner 原子 compare-delete 释放本拍节流窗，
 * 下一次真实访问可立即从失败页重试。{@code SKIPPED} 不释放别人的窗口。
 * 内容是<b>内容 TTL</b>（{@link AiProperties#getEffectiveSessionContentTtl()}，口子 + 固定 2h 宽限），
 * 会话口子 {@code ai:session:<t>:<u>:<sid>} 在全部内容成功后<b>最后</b>按
 * {@link AiProperties#getEffectiveSessionTtl()}（≤24h）续一次。所有游标与 pending 都存在会话级 HASH
 * {@code ai:session:user-activity-shard:<tenantId>:<userId>:<sessionId>}（内容 TTL），会话销毁按同一键删除。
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
     * 暂存索引每拍最多处理多少个 token（每个 token 1 条键）。
     */
    private static final int STAGING_TOKENS_PER_PASS = 24;

    /**
     * 单个 run 的待决确认每拍最多处理多少条待决条目（每条确认键，EXPORT 待决另计可选 latest 键）。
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

        /**
         * 本页观察到的"还需继续的表单页"数：表单 HSCAN 返回非零游标即计一页；
         * 由实际游标推导，不是固定页数。
         */
        private long extraPages;
    }

    /**
     * 一页 SET 扫描结果：成员与下一页 SSCAN 游标。
     */
    private record ScanPage(List<String> members, String nextCursor) {
    }

    /**
     * 一条待决确认的续期映射：confirmed 键按 toolCallId，EXPORT 待决还携带最新确认索引的 taskId。
     */
    private record FormPending(@JsonProperty("toolCallId") String toolCallId,
                               @JsonProperty("taskId") Long taskId) {
    }

    /**
     * 一页表单 HASH 扫描结果：待决条目（含 taskId 映射）与下一页 HSCAN 游标。
     */
    private record FormPage(List<FormPending> entries, String nextCursor) {
    }

    /**
     * 一个扫描族的当前页状态：起始游标、下一页游标、本页尚未处理的成员。
     */
    private record PageState(String cursor, String next, List<String> pending) {
    }

    /**
     * 表单确认扫描的当前页状态：pending 保留 toolCallId→taskId 映射，供跨拍/积压继续续期。
     */
    private record FormPendingPage(String cursor, String next, List<FormPending> pending) {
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

    private final AiConversationVersionGuard conversationVersionGuard;

    private SessionPurgeGuard purgeGuard;

    public SessionActivityRenewal(StringRedisTemplate redis, AiProperties properties) {
        this.redis = redis;
        this.properties = properties;
        this.conversationVersionGuard = new AiConversationVersionGuard(redis);
    }

    @Autowired(required = false)
    void setPurgeGuard(SessionPurgeGuard purgeGuard) {
        this.purgeGuard = purgeGuard;
    }

    public boolean isActivityRenewed(long tenantId, long userId, String sessionId, String runId, String dataKey) {
        return renewActivity(tenantId, userId, sessionId, runId, dataKey) == Result.RENEWED;
    }

    public Result renewActivity(long tenantId, long userId, String sessionId, String runId, String dataKey) {
        if (!AiSessionService.isValidSessionId(sessionId) || StringUtils.isBlank(dataKey)) {
            return Result.FAILED;
        }
        try {
            if (this.purgeGuard != null && this.purgeGuard.isArmed(sessionId, tenantId, userId)) {
                return Result.SKIPPED;
            }
        } catch (RuntimeException ex) {
            log.warn(
                    "session activity purge guard read failed sessionId={}", sessionId, ex);
            return Result.FAILED;
        }
        AiConversationVersionGuard.VersionDecision versionDecision =
                this.conversationVersionGuard.evaluate(sessionId, tenantId, userId);
        if (versionDecision != AiConversationVersionGuard.VersionDecision.CURRENT) {
            return Result.SKIPPED;
        }
        String throttleKey = TenantKeyScope.scoped("ai:session:user-activity:", tenantId, userId, sessionId);
        String ownerToken = UUID.randomUUID().toString();
        Boolean acquired;
        try {
            acquired = this.redis.opsForValue().setIfAbsent(throttleKey, ownerToken, THROTTLE_WINDOW);
        } catch (RuntimeException ex) {
            log.warn(
                    "session activity renewal window claim failed sessionId={} runId={}", sessionId, runId, ex);
            return Result.FAILED;
        }
        if (acquired == null) {
            return Result.FAILED;
        }
        if (BooleanUtils.isFalse(acquired)) {
            return Result.SKIPPED;
        }
        if (!isAllActivityRenewed(tenantId, userId, sessionId, runId, dataKey)) {
            releaseOwner(throttleKey, ownerToken, sessionId);
            return Result.FAILED;
        }
        return Result.RENEWED;
    }

    /**
     * 失败时释放<b>本 owner</b> 的节流键：下一次真实访问可立即重试，不必等 60s 窗口自然过期。
     *
     * <p>值不匹配（窗口已被别的实例接管）时不删；释放本身失败只记 WARN，由 60s TTL 兜底。
     * {@code SKIPPED} 路径不走这里 —— 别人的窗口不得释放。
     */
    private void releaseOwner(String throttleKey, String ownerToken, String sessionId) {
        try {
            this.redis.execute(RELEASE_OWNER, List.of(throttleKey), ownerToken);
        } catch (RuntimeException ex) {
            log.warn(
                    "session activity owner release failed sessionId={} (60s window backstop)", sessionId, ex);
        }
    }

    /**
     * 本次活动的页数上界：由会话自身基数推导，而不是写死常数。
     *
     * <p>基数 = {@code SCARD ai:session:runs} + {@code ZCARD ai:session:active} +
     * {@code SCARD staging 索引} + 2（触发 run 与 current run 的额外页）；再叠加各族按现有配额
     * （{@link #RUNS_PER_PASS} / {@link #ACTIVE_RUNS_PER_PASS} / {@link #STAGING_TOKENS_PER_PASS}）
     * 需要的页数。基数读取失败（回包 {@code null}）与"游标不动"一样按失败上报，绝不无限循环。
     */
    private long pageBudget(long tenantId, long userId, String sessionId) {
        Long runs = this.redis.opsForSet().size(runsIndexKey(tenantId, userId, sessionId));
        Long active = this.redis.opsForZSet()
                .size(TenantKeyScope.scoped(RunStore.SESSION_ACTIVE_PREFIX, tenantId, userId, sessionId));
        Long staging = this.redis.opsForSet()
                .size(RedisChatMemoryRepository.stagingIndexKey(sessionId, tenantId, userId));
        if (runs == null || active == null || staging == null) {
            log.warn(
                    "session activity renewal base size unavailable sessionId={}", sessionId);
            return 0L;
        }
        long base = runs + active + staging + 2L;
        return base
                + ceilDiv(runs, RUNS_PER_PASS)
                + ceilDiv(active, ACTIVE_RUNS_PER_PASS)
                + ceilDiv(staging, STAGING_TOKENS_PER_PASS)
                + 4L;
    }

    private static long ceilDiv(long value, long divisor) {
        return (value + divisor - 1L) / divisor;
    }

    /**
     * 本页的"推进签名"：只含 run / 暂存游标与按 run 的表单游标，<b>不含</b>活动 ZSET 的滚动页码
     * （它每拍自增，会把"原地打转"伪装成推进）。签名与上一页相同 ⇒ 游标没动 ⇒ 立即失败。
     */
    private static String progressSignature(Map<String, String> updates) {
        StringBuilder signature = new StringBuilder();
        for (String field : List.of(RUNS_PAGES.cursorField(), RUNS_PAGES.nextField(), RUNS_PAGES.pendingField(),
                RUNS_OFFSET_FIELD, STAGING_PAGES.cursorField(), STAGING_PAGES.nextField(),
                STAGING_PAGES.pendingField())) {
            signature.append(field).append('=').append(updates.getOrDefault(field, "")).append(';');
        }
        updates.entrySet().stream()
                .filter(entry -> entry.getKey().startsWith(FORM_CURSOR_PREFIX)
                        || entry.getKey().startsWith(FORM_NEXT_PREFIX)
                        || entry.getKey().startsWith(FORM_PENDING_PREFIX))
                .sorted(Map.Entry.comparingByKey())
                .forEach(entry -> signature.append(entry.getKey()).append('=').append(entry.getValue()).append(';'));
        return signature.toString();
    }

    /**
     * 本页是否仍留有按 run 的待决确认积压（{@code formPending:<runId>} 非空）。
     */
    private static boolean hasFormBacklog(Map<String, String> updates) {
        return updates.entrySet().stream()
                .anyMatch(entry -> entry.getKey().startsWith(FORM_PENDING_PREFIX)
                        && StringUtils.isNotBlank(entry.getValue()));
    }

    private boolean isAllActivityRenewed(long tenantId, long userId, String sessionId, String runId, String dataKey) {
        String cursorKey = shardCursorKey(tenantId, userId, sessionId);
        String gateKey = TenantKeyScope.scoped("ai:session:", tenantId, userId, sessionId);
        Duration contentTtl = this.properties.getEffectiveSessionContentTtl();
        Duration gateTtl = this.properties.getEffectiveSessionTtl();
        try {
            long pagesBound = pageBudget(tenantId, userId, sessionId);
            if (pagesBound <= 0L) {
                return false;
            }
            return isRenewalPagesRun(tenantId, userId, sessionId, runId, dataKey, cursorKey, gateKey,
                    contentTtl, gateTtl, pagesBound);
        } catch (RuntimeException ex) {
            log.warn(
                    "session activity renewal failed sessionId={} runId={}", sessionId, runId, ex);
            return false;
        }
    }

    /**
     * 同轮把游标走完：每页规划 → 续期并落游标 → 判完成/推进；预算按本页实际观察到的
     * 表单后续页与积压增长（不使用固定页数，也不无条件递增）。
     */
    private boolean isRenewalPagesRun(long tenantId, long userId, String sessionId, String runId, String dataKey,
                                      String cursorKey, String gateKey, Duration contentTtl, Duration gateTtl,
                                      long pagesBound) {
        String previousProgress = null;
        long page = 0L;
        while (page < pagesBound) {
            RenewalPlan plan = planPage(tenantId, userId, sessionId, runId, dataKey, gateKey, cursorKey);
            if (!isRenewalPageRenewed(plan, contentTtl, cursorKey, sessionId, dataKey)) {
                return false;
            }
            if (isDrained(plan.updates)) {
                return isGateRenewed(gateKey, gateTtl, sessionId);
            }
            String progress = progressSignature(plan.updates);
            if (progress.equals(previousProgress)) {
                logNoProgress(sessionId, page, progress);
                return false;
            }
            previousProgress = progress;
            pagesBound += plan.extraPages + (hasFormBacklog(plan.updates) ? 1L : 0L);
            page++;
        }
        log.warn(
                "session activity renewal page budget exhausted sessionId={} pages={}", sessionId, pagesBound);
        return false;
    }

    private RenewalPlan planPage(long tenantId, long userId, String sessionId, String runId, String dataKey,
                                 String gateKey, String cursorKey) {
        Map<String, String> fixed = readFields(cursorKey, FIXED_FIELDS);
        RenewalPlan plan = new RenewalPlan();
        try (RunContextScope.Scope ignored = RunContextScope.open(tenantId, userId)) {
            plan.keys.addAll(contentKeys(tenantId, userId, sessionId, dataKey, gateKey));
            planRuns(tenantId, userId, sessionId, runId, cursorKey, fixed, plan);
            planStaging(tenantId, userId, sessionId, fixed, plan);
        }
        return plan;
    }

    private boolean isRenewalPageRenewed(RenewalPlan plan, Duration contentTtl, String cursorKey, String sessionId,
                                         String dataKey) {
        if (plan.oversized) {
            log.warn(
                    "session activity oversized scan page processed with a bounded budget sessionId={} keys={}",
                    sessionId, plan.keys.size());
        }
        if (plan.keys.size() > KEYS_PER_PASS && !plan.oversized) {
            log.error("session activity renewal page exceeds the key budget sessionId={} keys={} cap={}",
                    sessionId, plan.keys.size(), KEYS_PER_PASS);
            return false;
        }
        if (!isContentKeysRenewed(new ArrayList<>(plan.keys), contentTtl, sessionId, dataKey)) {
            return false;
        }
        // 成功页先落游标：失败页不推进，下一窗从同一位置继续。
        persistState(cursorKey, plan.updates, contentTtl, sessionId);
        return true;
    }

    private void logNoProgress(String sessionId, long page, String progress) {
        log.warn(
                "session activity renewal made no cursor progress sessionId={} page={} sig={}", sessionId,
                page, progress);
    }

    /**
     * 本页是否已把所有游标走完：run 页与暂存页的游标字段全部为空（终态/已无更多成员）。
     *
     * <p>活动 run 的滑动页码 {@link #ACTIVE_PAGE_FIELD} 不参与判定 —— 它是一个滚动窗口，
     * 正常会话里永远不会"归零"；终态 run 由全量 run SET 覆盖，不靠它。
     */
    private static boolean isDrained(Map<String, String> updates) {
        if (StringUtils.isNotBlank(updates.get(RUNS_OFFSET_FIELD))) {
            return false;
        }
        for (PageFields fields : List.of(RUNS_PAGES, STAGING_PAGES)) {
            for (String field : fields.all()) {
                if (StringUtils.isNotBlank(updates.get(field))) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * 口子（会话锚点）续期：只对现存键 PEXPIRE，绝不重建。
     *
     * @return {@code false} = 锚点已不存在（本次不宣称 RENEWED）
     */
    private boolean isGateRenewed(String gateKey, Duration ttl, String sessionId) {
        try {
            List<Object> results = this.redis.executePipelined((RedisCallback<Object>) connection -> {
                connection.pExpire(bytes(gateKey), ttl.toMillis());
                return null;
            });
            if (results == null || results.size() != 1 || !(results.getFirst() instanceof Boolean renewed)) {
                return false;
            }
            if (BooleanUtils.isNotTrue(renewed)) {
                if (log.isDebugEnabled()) {
                    log.debug("session activity gate missing sessionId={} (not renewed)", sessionId);
                }
                return false;
            }
            return true;
        } catch (RuntimeException ex) {
            log.warn(
                    "session activity gate renewal failed sessionId={}", sessionId, ex);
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
     * 只删除<b>本 owner</b> 的节流键：值仍等于本拍 token 才 DEL（失败释放不误删别人的窗口）。
     */
    private static final RedisScript<Long> RELEASE_OWNER = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then
                return redis.call('DEL', KEYS[1])
            end
            return 0
            """, Long.class);

    /**
     * 把本页游标更新原子写入会话游标键；空字符串值删除字段，不产生空切片。
     *
     * @throws IllegalStateException 游标没有写成功（本页按失败上报，下一窗从同一位置重试）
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
            log.warn(
                    "session activity cursor persist failed sessionId={}", sessionId, ex);
            throw new IllegalStateException("Failed to persist the session activity cursor state", ex);
        }
    }

    /**
     * 规划本拍的 run 键：全量 SET 的一页（按 {@link #RUNS_PER_PASS} 分拍）+ 触发/当前 run 的登记键 + 活动 ZSET 一页。
     *
     * <p>额外轮（触发 run / current run）<b>不</b>建立待决确认游标：它们不在当前页切片里时只续 18 条登记键，
     * 待决条目确认键由全量 run 页覆盖，避免不同轮在跨拍期间累积确认字段。
     */
    private void planRuns(long tenantId, long userId, String sessionId, String runId, String cursorKey,
                          Map<String, String> fixed, RenewalPlan plan) {
        PageState page = readPageState(fixed, RUNS_PAGES, sessionId);
        long offset = longValue(fixed.get(RUNS_OFFSET_FIELD));
        List<String> slice = List.of();
        if (CollectionUtils.isNotEmpty(page.pending())) {
            plan.updates.put(RUNS_OFFSET_FIELD, "");
            slice = planRunPageSlice(sessionId, cursorKey, page, plan);
        } else {
            ScanPage fetched = scanSetPage(runsIndexKey(tenantId, userId, sessionId), page.cursor(),
                    SCAN_HINT_COUNT);
            if (canFitPending(fetched.members())) {
                plan.updates.put(RUNS_OFFSET_FIELD, "");
                slice = planRunPageSlice(sessionId, cursorKey,
                        new PageState(page.cursor(), valueOrZero(fetched.nextCursor()), fetched.members()), plan);
            } else {
                planOversizedRunPage(sessionId, cursorKey, page.cursor(), fetched, offset, plan);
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
    private void planOversizedRunPage(String sessionId, String cursorKey,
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
            if (!isFormPagePlanned(sessionId, runId, formState, plan)) {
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
    private List<String> planRunPageSlice(String sessionId, String cursorKey,
                                          PageState page, RenewalPlan plan) {
        List<String> slice = take(page.pending(), RUNS_PER_PASS);
        Map<String, String> formState = readFormFields(cursorKey, slice);
        List<String> remaining = new ArrayList<>();
        for (String pageRunId : slice) {
            addRunKeysFor(plan, sessionId, pageRunId);
            if (!isFormPagePlanned(sessionId, pageRunId, formState, plan)) {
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
     * 额外轮只续 18 条登记键；不建立/推进表单游标（表单交给全量 run 页）。
     */
    private void planExtraRunKeys(RenewalPlan plan, String sessionId, String runId, Set<String> processed) {
        if (StringUtils.isBlank(runId) || !processed.add(runId)) {
            return;
        }
        addRunKeysFor(plan, sessionId, runId);
    }

    /**
     * 处理切片内某个 run 的待决确认：整页成员按 {@link #FORM_ITEMS_PER_PASS} 分拍消费；
     * 整页消费完且下一页游标为 {@code 0} 才算该 run 的确认扫描完成。
     *
     * @return {@code true} = 该 run 的确认扫描已完整结束（本拍或更早）
     */
    private boolean isFormPagePlanned(String sessionId, String runId, Map<String, String> formState, RenewalPlan plan) {
        PageFields fields = formFields(runId);
        FormPendingPage page = readFormPageState(formState, fields, sessionId);
        if (CollectionUtils.isNotEmpty(page.pending()) && !canFitFormPending(page.pending())) {
            addFormKeys(plan, runId, page.pending());
            boolean finished = INITIAL_CURSOR.equals(page.next());
            countFormPage(plan, page.next(), finished);
            recordFormPage(plan, fields, new FormPendingPage(valueOrZero(page.next()), INITIAL_CURSOR, List.of()));
            plan.oversized = true;
            return finished;
        }
        if (page.pending().isEmpty()) {
            FormPage fetched = scanHashPage(RunStore.runScopedKey(RunStore.PENDING_PREFIX, runId),
                    page.cursor(), SCAN_HINT_COUNT, runId);
            if (!canFitFormPending(fetched.entries())) {
                addFormKeys(plan, runId, fetched.entries());
                boolean finished = INITIAL_CURSOR.equals(fetched.nextCursor());
                countFormPage(plan, fetched.nextCursor(), finished);
                recordFormPage(plan, fields,
                        new FormPendingPage(valueOrZero(fetched.nextCursor()), INITIAL_CURSOR, List.of()));
                plan.oversized = true;
                return finished;
            }
            if (CollectionUtils.isEmpty(fetched.entries())) {
                boolean finished = INITIAL_CURSOR.equals(fetched.nextCursor());
                countFormPage(plan, fetched.nextCursor(), finished);
                recordFormPage(plan, fields,
                        new FormPendingPage(valueOrZero(fetched.nextCursor()), INITIAL_CURSOR, List.of()));
                return finished;
            }
            page = new FormPendingPage(page.cursor(), valueOrZero(fetched.nextCursor()), fetched.entries());
        }
        List<FormPending> slice = take(page.pending(), FORM_ITEMS_PER_PASS);
        addFormKeys(plan, runId, slice);
        boolean consumedAll = slice.size() == page.pending().size();
        boolean finished = consumedAll && INITIAL_CURSOR.equals(page.next());
        if (consumedAll) {
            countFormPage(plan, page.next(), finished);
        }
        recordFormPage(plan, fields, consumedAll
                ? new FormPendingPage(valueOrZero(page.next()), INITIAL_CURSOR, List.of())
                : new FormPendingPage(page.cursor(), page.next(), page.pending().subList(slice.size(),
                page.pending().size())));
        return finished;
    }

    /**
     * 把"还有后续表单页"计入本页预算增量：只要后续游标非零就至少还有一页要续，
     * 与本页是否形成 {@code formPending} 积压无关（空 HSCAN 页同样计入）。
     */
    private static void countFormPage(RenewalPlan plan, String nextCursor, boolean finished) {
        if (!finished && !INITIAL_CURSOR.equals(valueOrZero(nextCursor))) {
            plan.extraPages++;
        }
    }

    /**
     * 待决条目对应的筛选确认键（{@code ai:export:confirmed:…}）与 EXPORT 待决的最新确认索引键
     * （{@code ai:export:latest:…}）。
     *
     * <p>确认键与会话同 TTL；挂起等得久时仍需随活动续期，否则确认事实会在卡被处理前过期。
     * latest 的 taskId 来自既有有界 pending 值中的 EXPORT 入参，与本拍键集合同样计入键预算；
     * 缺失键由 PEXPIRE 自然跳过，绝不重建。
     */
    private void addFormKeys(RenewalPlan plan, String runId, List<FormPending> entries) {
        for (FormPending entry : entries) {
            plan.keys.add(ExportFilterDraftStore.confirmedKey(runId, entry.toolCallId()));
            if (entry.taskId() != null) {
                plan.keys.add(ExportFilterDraftStore.latestKey(entry.taskId()));
            }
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
        if (Objects.equals(total, 0L)) {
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
     * 暂存索引一页：按 {@link #STAGING_TOKENS_PER_PASS} 分拍消费，整页成功才推进 SSCAN 游标。
     */
    private void planStaging(long tenantId, long userId, String sessionId, Map<String, String> fixed,
                             RenewalPlan plan) {
        String prefix = "chat:mem:staging:" + TenantKeyScope.segmentOf(tenantId, userId)
                + SessionKeyCodec.hashTag(sessionId) + ":";
        planSetFamily(fixed, RedisChatMemoryRepository.stagingIndexKey(sessionId, tenantId, userId), STAGING_PAGES,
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
        if (CollectionUtils.isNotEmpty(page.pending()) && !canFitPending(page.pending())) {
            for (String member : page.pending()) {
                keyAdder.accept(member);
            }
            recordPage(plan, fields, new PageState(valueOrZero(page.next()), INITIAL_CURSOR, List.of()));
            plan.oversized = true;
            return;
        }
        if (page.pending().isEmpty()) {
            ScanPage fetched = scanSetPage(key, page.cursor(), SCAN_HINT_COUNT);
            if (!canFitPending(fetched.members())) {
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

    private FormPendingPage readFormPageState(Map<String, String> state, PageFields fields, String sessionId) {
        return new FormPendingPage(valueOrZero(state.get(fields.cursorField())),
                valueOrZero(state.get(fields.nextField())),
                decodeFormEntries(state.get(fields.pendingField()), sessionId));
    }

    private static void recordFormPage(RenewalPlan plan, PageFields fields, FormPendingPage page) {
        plan.updates.put(fields.cursorField(), initialAsEmpty(page.cursor()));
        plan.updates.put(fields.nextField(), initialAsEmpty(page.next()));
        plan.updates.put(fields.pendingField(), page.pending().isEmpty() ? "" : encodeFormEntries(page.pending()));
    }

    /**
     * 单个 run 的 19 条续期键：18 条登记键 + 1 条导出草稿键。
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
     * 一页 {@code HSCAN}：用于单个 run 的待决条目；返回的成员可以多于 COUNT 提示。
     */
    private FormPage scanHashPage(String key, String cursor, int count, String runId) {
        Object page = this.redis.execute((RedisCallback<Object>) connection -> {
            RedisClusterAsyncCommands<byte[], byte[]> commands = nativeCommands(connection);
            RedisFuture<MapScanCursor<byte[], byte[]>> future = commands.hscan(bytes(key), ScanCursor.of(cursor),
                    ScanArgs.Builder.limit(count));
            return future.toCompletableFuture().join();
        });
        if (!(page instanceof MapScanCursor<?, ?> scan)) {
            throw new IllegalStateException("Session activity hash scan returned no scan cursor page");
        }
        List<FormPending> entries = new ArrayList<>();
        for (Map.Entry<?, ?> entry : scan.getMap().entrySet()) {
            if (entry.getKey() instanceof byte[] encoded) {
                String toolCallId = new String(encoded, StandardCharsets.UTF_8);
                byte[] rawValue = entry.getValue() instanceof byte[] value ? value : null;
                entries.add(new FormPending(toolCallId, exportTaskIdOf(rawValue, runId)));
            }
        }
        return new FormPage(entries, scan.getCursor());
    }

    /**
     * 从有界 HSCAN 返回值读取 EXPORT 待决的权威 taskId；非 EXPORT、缺失或不可解析一律 null（仅续确认键）。
     */
    private static Long exportTaskIdOf(byte[] rawValue, String runId) {
        if (rawValue == null) {
            return null;
        }
        try {
            PendingToolCall pending = AiJsonUtils.OBJECT_MAPPER.readValue(rawValue, PendingToolCall.class);
            if (pending == null || ToolTargetResolver.jobTypeOf(pending.getName()) != Job.JobType.EXPORT) {
                return null;
            }
            return ToolTargetResolver.taskIdOf(pending.getArguments());
        } catch (Exception ex) {
            log.warn("session activity pending entry is unreadable runId={}; renewing only its confirmed key",
                    runId, ex);
            return null;
        }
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

    private static <T> List<T> take(List<T> values, int limit) {
        if (values.isEmpty() || limit <= 0) {
            return List.of();
        }
        return values.subList(0, Math.min(values.size(), limit));
    }

    /**
     * 页成员是否放得进一个 pending 字段（成员数与序列化字节双重上限）。
     */
    private static boolean canFitPending(List<String> members) {
        if (members.size() > PENDING_MEMBER_CAP) {
            return false;
        }
        return encodedBytes(members) <= PENDING_BYTE_CAP;
    }

    private static boolean canFitFormPending(List<FormPending> entries) {
        if (CollectionUtils.size(entries) > PENDING_MEMBER_CAP) {
            return false;
        }
        return encodedBytes(entries) <= PENDING_BYTE_CAP;
    }

    private static int encodedBytes(Object value) {
        try {
            return AiJsonUtils.OBJECT_MAPPER.writeValueAsBytes(value).length;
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
            log.warn("Ignoring malformed numeric value in session activity renewal", ex);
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

    private static String encodeFormEntries(List<FormPending> entries) {
        try {
            return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(entries);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to encode the session renewal form pending entries", ex);
        }
    }

    private List<FormPending> decodeFormEntries(String raw, String sessionId) {
        if (StringUtils.isBlank(raw)) {
            return new ArrayList<>();
        }
        try {
            List<FormPending> decoded = AiJsonUtils.OBJECT_MAPPER.readValue(raw,
                    new TypeReference<List<FormPending>>() {
                    });
            List<FormPending> entries = new ArrayList<>();
            if (decoded == null) {
                return entries;
            }
            for (FormPending entry : decoded) {
                if (entry != null && StringUtils.isNotBlank(entry.toolCallId())) {
                    entries.add(entry);
                }
            }
            return entries;
        } catch (JsonProcessingException ex) {
            log.warn(
                    "session activity form pending is unreadable (re-read from the stored cursor) sessionId={}",
                    sessionId, ex);
            return new ArrayList<>();
        }
    }

    /**
     * 解析页内剩余成员：JSON {@code null} 或损坏值 ⇒ 无 pending；列表内 {@code null}/空白成员逐个过滤，
     * 合法成员保持原顺序。调用方（{@link #planRuns}）在本拍从已存游标重读当前页，游标只在整拍成功后推进。
     */
    private List<String> decodeIds(String raw, String sessionId) {
        if (StringUtils.isBlank(raw)) {
            return new ArrayList<>();
        }
        try {
            List<String> decoded = AiJsonUtils.OBJECT_MAPPER.readValue(raw, new TypeReference<List<String>>() {
            });
            List<String> ids = new ArrayList<>();
            if (decoded == null) {
                return ids;
            }
            for (String id : decoded) {
                if (StringUtils.isNotBlank(id)) {
                    ids.add(id);
                }
            }
            return ids;
        } catch (JsonProcessingException ex) {
            log.warn(
                    "session activity cursor page is unreadable (re-read from the stored cursor) sessionId={}",
                    sessionId, ex);
            return new ArrayList<>();
        }
    }

    /**
     * 单次会话活动续该会话的<b>内容</b>键（不含口子）：口子由 {@link #isGateRenewed} 在全部内容成功后单独续。
     *
     * <p>{@code dataKey} 仅在它不是口子时并入内容集合（极少数调用方传入非锚点键），
     * 以免同一键在一拍里被续两次、也避免把口子按内容 TTL 续长。
     */
    private Set<String> contentKeys(long tenantId, long userId, String sessionId, String dataKey, String gateKey) {
        Set<String> keys = new LinkedHashSet<>();
        if (StringUtils.isNotBlank(dataKey) && ObjectUtils.notEqual(dataKey, gateKey)) {
            keys.add(dataKey);
        }
        keys.add(TenantKeyScope.scoped(RunStore.SESSION_CURRENT_PREFIX, tenantId, userId, sessionId));
        keys.add(TenantKeyScope.scoped(RunStore.SESSION_RUNS_PREFIX, tenantId, userId, sessionId));
        keys.add(TenantKeyScope.scoped(RunStore.SESSION_ACTIVE_PREFIX, tenantId, userId, sessionId));
        keys.add(shardCursorKey(tenantId, userId, sessionId));
        keys.add(TenantKeyScope.scoped(RunStore.CONTEXT_PREFIX, tenantId, userId, sessionId));
        keys.add(TenantKeyScope.scoped(RunStore.CONTEXT_LEDGER_PREFIX, tenantId, userId, sessionId));
        keys.add(TenantKeyScope.scoped("ai:ctx:events:", tenantId, userId, sessionId));
        keys.add(TenantKeyScope.scoped(RunStore.SAFETY_PREFIX, tenantId, userId, sessionId));
        keys.add(TenantKeyScope.scoped(ClientRequestRegistry.KEY_PREFIX, tenantId, userId, sessionId));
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
        keys.add(RedisChatMemoryRepository.stagingIndexKey(sessionId, tenantId, userId));
        return keys;
    }

    private static void addRunKeys(Set<String> keys, SessionKeyRegistry.Renewal renewal, String runId) {
        for (Function<String, String> builder : SessionKeyRegistry.renewalKeys(renewal)) {
            keys.add(builder.apply(runId));
        }
    }

    /**
     * 内容键续期：逐批 {@code PEXPIRE}，只在键存在时生效（缺失即跳过，绝不重建）。
     *
     * <p>缺键不是失败（可选键、已过期键都属正常）；命令失败或回包形状不符才算本页失败。
     */
    private boolean isContentKeysRenewed(List<String> ordered, Duration ttl, String sessionId, String dataKey) {
        boolean success = true;
        boolean dataKeyPlanned = StringUtils.isNotBlank(dataKey) && ordered.contains(dataKey);
        boolean dataKeyRenewed = false;
        int missingKeys = 0;
        for (int from = 0; from < ordered.size(); from += PIPELINE_BATCH_SIZE) {
            List<String> batch = ordered.subList(from, Math.min(ordered.size(), from + PIPELINE_BATCH_SIZE));
            ContentBatchOutcome outcome = renewContentBatch(batch, ttl, sessionId, dataKeyPlanned, dataKey);
            success = success && outcome.success();
            dataKeyRenewed = dataKeyRenewed || outcome.dataKeyRenewed();
            missingKeys += outcome.missingKeys();
        }
        if (missingKeys > 0 && log.isDebugEnabled()) {
            log.debug("session activity renewal skipped missing keys sessionId={} count={} dataKey={}", sessionId,
                    missingKeys, dataKey);
        }
        // 主 dataKey 由本页承载时，它消失即本轮失败（口子自身由 renewGate 单独把关）。
        return success && (!dataKeyPlanned || dataKeyRenewed);
    }

    private ContentBatchOutcome renewContentBatch(List<String> batch, Duration ttl, String sessionId,
                                                  boolean dataKeyPlanned, String dataKey) {
        try {
            List<Object> results = this.redis.executePipelined((RedisCallback<Object>) connection -> {
                for (String key : batch) {
                    connection.pExpire(bytes(key), ttl.toMillis());
                }
                return null;
            });
            if (results == null || results.size() != batch.size()) {
                return new ContentBatchOutcome(false, false, 0);
            }
            boolean success = true;
            boolean dataKeyRenewed = false;
            int missingKeys = 0;
            for (int index = 0; index < batch.size(); index++) {
                Object result = results.get(index);
                String key = batch.get(index);
                if (!(result instanceof Boolean value)) {
                    success = false;
                } else if (BooleanUtils.isFalse(value)) {
                    missingKeys++;
                } else if (dataKeyPlanned && key.equals(dataKey)) {
                    dataKeyRenewed = true;
                }
            }
            return new ContentBatchOutcome(success, dataKeyRenewed, missingKeys);
        } catch (RuntimeException ex) {
            log.warn(
                    "session activity renewal batch failed sessionId={} keys={}", sessionId, batch.size(), ex);
            return new ContentBatchOutcome(false, false, 0);
        }
    }

    private record ContentBatchOutcome(boolean success, boolean dataKeyRenewed, int missingKeys) {
    }
}
