package com.example.configmgr.ai.session;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.run.SessionActivityRenewal;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantKeyScope;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.common.SessionPurgedException;
import com.example.configmgr.ai.observe.LogSampling;
import com.example.configmgr.ai.config.AiJsonUtils;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.apache.commons.lang3.math.NumberUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.context.support.ServletRequestHandledEvent;
import org.springframework.web.util.UriUtils;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * 会话生命周期（S4.2 §2 {@code session/AiSessionService}，§3 时序第 1 步）。
 *
 * <h2>职责边界（DC-02 / D1：会话不做长期留存）</h2>
 * <p>
 * 会话有效期 <b>24h</b>，滑动续期（活跃即续），
 * 整个会话维度，<b>无绝对上限</b> —— 挂起等人的卡可以跨过任何"创建时刻"封顶。
 * 这里只维护"页签会话还活着"这一件事：{@code ai:session:<sessionId>} 一个带
 * <b>滑动 TTL</b>（min(配置 session TTL, 24h)）的轻量记录。真实用户对话、历史查询和会话操作
 * 统一委托 {@link SessionActivityRenewal} 的 60 秒分布式窗口续整组关联数据；
 * 不使用实例本地 Map/时间戳，也不维护第二套节流键。后台重试不进入该用户活动入口，
 * 短锁/租约不随整组续期。
 * 记忆窗口（{@code chat:mem:{<sessionId>}}，官方 {@code ChatMemoryRepository} 实现；整窗覆盖写走
 * {@code saveAll}，空窗即删除）
 * 与挂起态（{@code ai:run:<runId>}）各有自己的 TTL，本类不复制它们的内容，
 * 也不做"会话不属于谁"的权限判定（DC-10：权限/认证不在本规格范围）。
 *
 * <h2>身份归属（2026-10-30）</h2>
 * 每条会话记录额外登记 {@code tenantId/userId}：值由服务端从请求身份上下文取得，
 * 不读请求体。"会话属于谁"的判定由<b>键形隔离</b>保证：
 * 记录键为 {@code ai:session:<tenantId>:<userId>:<sessionId>}（见 {@link TenantKeyScope}），
 * 跨租户/跨用户即使 sessionId 相同也落在不同键上，互不可见。
 * 身份缺失时拼键直接失败：不存在不含身份段的会话记录键。
 *
 * <h2>为什么"校验"其实是"创建或续期"</h2>
 * 会话号由后端发号（{@code POST /api/ai/session}，毫秒时间戳），但对话入口仍接受调用方带来的
 * {@code sessionId}（必须是正十进制 {@code long} 字符串，见 {@link #requireValidSessionId(String)}）：
 * 校验语义是"存在则续期、不存在则登记"（首聊即登记，重复请求幂等）。
 * 登记结局有两种口径：{@link #register} 回三态（{@link Registration}，发号入口用），
 * {@link #ensure} 回布尔（{@code true = 已存在}，对话路径用；登记失败按"首次登记"处理，
 * 只影响日志取证）。
 *
 * <h2>撞号保护（写一次 + 只续期）</h2>
 * 登记走 Redis 原子 {@code SET NX EX}：键不存在才写，已存在<b>只刷新 TTL、不重写记录</b>。
 * 因此发号若撞上已有号，旧会话的归属与内容原样保留，{@link #register} 报
 * {@link Registration#EXISTED} 让发号入口<b>换号重取</b>（有界），绝不会把两条会话静默合并成一条。
 * 登记失败（Redis 不可用）与"新建成功"必须分开报告（{@link Registration#UNAVAILABLE}）：
 * 把没登记报成已创建，会让发号入口 200 返回一个本实例之外并不存在的会话号。
 */
@Slf4j
@Component
public class AiSessionService {

    public static final String KEY_PREFIX = "ai:session:";

    static final Duration DEFAULT_SESSION_DATA_TTL = Duration.ofHours(24);

    /**
     * 会话号的唯一合法形态：正十进制 {@code long} 字符串（无空白、无符号、无前后导零）。
     */
    private static final Pattern POSITIVE_LONG_TEXT = Pattern.compile("[1-9][0-9]*");

    /**
     * 校验会话号形态；非法时由 {@link #requireValidSessionId(String)} 统一抛 400。
     *
     * <p>该判据同时挡住空白、花括号、非数字、0/负数、越界等键形注入输入；合法号由后端
     * 发号入口生成，不受影响。
     */
    public static boolean isValidSessionId(String sessionId) {
        if (sessionId == null || !POSITIVE_LONG_TEXT.matcher(sessionId).matches()) {
            return false;
        }
        return NumberUtils.createLong(sessionId) != null;
    }

    /**
     * 会话号校验的唯一入口：非法号必须以 400 失败，且调用方须在任何 Redis 写入之前调用。
     */
    public static String requireValidSessionId(String sessionId) {
        if (!isValidSessionId(sessionId)) {
            throw new CodedIllegalArgumentException(ErrorCodes.BAD_REQUEST,
                    "sessionId must be a positive decimal long string");
        }
        return sessionId;
    }

    private final StringRedisTemplate redis;

    private final AiProperties properties;

    @Autowired(required = false)
    private SessionActivityRenewal activityRenewal;

    @Autowired
    public AiSessionService(StringRedisTemplate redis, AiProperties properties) {
        this.redis = redis;
        this.properties = properties;
    }

    /**
     * 会话记录键（<b>带当前身份</b>）：{@code ai:session:<t>:<u>:<sessionId>}。
     *
     * <p>无身份上下文 = 失败（不生成无身份键）。
     */
    public static String keyFor(String sessionId) {
        return TenantKeyScope.scoped(KEY_PREFIX, sessionId);
    }

    /**
     * 会话记录键（<b>显式身份</b>；身份来自记录/调用方，不读线程上下文）。
     */
    public static String keyFor(String sessionId, long tenantId, long userId) {
        return TenantKeyScope.scoped(KEY_PREFIX, tenantId, userId, sessionId);
    }

    /**
     * 会话记录键（显式身份；{@code null}/非法身份 = 失败）。
     */
    public static String keyFor(String sessionId, TenantUser identity) {
        return KEY_PREFIX + TenantKeyScope.segmentOf(identity) + sessionId;
    }

    /**
     * 校验并续期会话（滑动 TTL），身份取当前 {@link RequestContextUtils} 上下文。
     *
     * <p>没有上下文 = 失败：不生成无身份会话记录。
     *
     * @return true = 该 sessionId 此前已存在（续期）；false = 首次登记
     */
    public boolean ensure(String sessionId) {
        return isEnsureInternal(sessionId, RequestContextUtils.require());
    }

    /**
     * 校验并续期会话，并<b>显式登记</b>这次操作的身份归属。
     *
     * <p>归属只认服务端传入的 {@code tenantId/userId}（HTTP 边界从请求头校验后取得），
     * 不读客户端请求体 —— 否则前端可以自报另一个租户。
     *
     * @return true = 该 sessionId 此前已存在（续期）；false = 首次登记
     */
    public boolean ensure(String sessionId, long tenantId, long userId) {
        return isEnsureInternal(sessionId, new TenantUser(tenantId, userId));
    }

    /**
     * 会话登记结局（发号入口据此决定换号重取还是报不可用）。
     */
    public enum Registration {

        /**
         * 本次真正写入了新记录。
         */
        CREATED,

        /**
         * 号已存在（同身份撞号）：旧记录未被覆盖，调用方应换号重取。
         */
        EXISTED,

        /**
         * 登记无法确认（Redis 异常/不可用）：记录<b>没有</b>写成。
         *
         * <p>必须与 {@link #CREATED} 分开：把"没登记"报成"已创建"会让发号入口 200 返回一个
         * 本实例之外并不存在的会话号（会话归属、记忆窗口、会话门全部落在空处）。
         */
        UNAVAILABLE

    }

    /**
     * 登记会话并报告<b>结局</b>（发号入口 {@code POST /api/ai/session} 的唯一登记口）。
     *
     * <p>归属只认服务端传入的 {@code tenantId/userId}，不读客户端请求体 ——
     * 否则前端可以自报另一个租户。写路径与 {@link #ensure} 完全相同（{@code SET NX EX} +
     * 已存在只续期），区别只在异常：这里如实回 {@link Registration#UNAVAILABLE}，
     * 而不是压成与"首次登记"同义的 {@code false}。
     */
    public Registration register(String sessionId, long tenantId, long userId) {
        return registerInternal(sessionId, new TenantUser(tenantId, userId));
    }

    private Registration registerInternal(String sessionId, TenantUser identity) {
        requireValidSessionId(sessionId);
        String key = keyFor(sessionId, identity);
        Duration ttl = sessionDataTtl(this.properties);
        try {
            if (isPurgeGuarded(sessionId, identity)) {
                return Registration.EXISTED;
            }
            // 原子"不存在才创建"（SET NX EX）：两个实例拿到同一个号时，只有先到者写入。
            if (BooleanUtils.isTrue(this.redis.opsForValue().setIfAbsent(key, valueOf(sessionId, identity), ttl))) {
                return Registration.CREATED;
            }
            refreshUserActivity(sessionId, identity);
            return Registration.EXISTED;
        } catch (Exception ex) {
            // 会话登记失败不应阻断本轮对话：记忆与挂起态各自有键，AI 能力不因此降级。
            // 但"没登记"是事实，必须能传给发号入口（不得当创建成功）。
            log.warn("Session registration failed sessionId={}", sessionId, ex);
            return Registration.UNAVAILABLE;
        }
    }

    private boolean isEnsureInternal(String sessionId, TenantUser identity) {
        // 布尔口径保持原语义：只有"已存在"才是 true；登记失败仍按"首次登记"处理（只影响日志取证）。
        return registerInternal(sessionId, identity) == Registration.EXISTED;
    }

    static Duration sessionDataTtl(AiProperties properties) {
        Duration configured = properties == null ? null : properties.getSessionTtl();
        return boundedSessionDataTtl(configured);
    }

    static Duration boundedSessionDataTtl(Duration configured) {
        Duration effective = configured == null || configured.isZero() || configured.isNegative()
                ? DEFAULT_SESSION_DATA_TTL : configured;
        return effective.compareTo(DEFAULT_SESSION_DATA_TTL) > 0 ? DEFAULT_SESSION_DATA_TTL : effective;
    }

    private String valueOf(String sessionId, TenantUser identity) throws Exception {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("sessionId", sessionId);
        // 首次登记时刻（记录写一次后不再改写，见 registerInternal）。
        value.put("lastActivity", Instant.now().toString());
        // 归属随会话记录落 Redis：取证面；隔离本身由键形（身份段）保证。
        value.put("tenantId", identity.tenantId());
        value.put("userId", identity.userId());
        return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(value);
    }

    public boolean exists(String sessionId) {
        requireValidSessionId(sessionId);
        try {
            TenantUser identity = RequestContextUtils.require();
            refreshUserActivity(sessionId, identity);
            return BooleanUtils.isTrue(this.redis.hasKey(keyFor(sessionId, identity)));
        } catch (Exception ex) {
            if (LogSampling.canAcquire("session-exists-probe-failed")) {
                log.warn("session exists probe failed sessionId={} (treated as absent)", sessionId, ex);
            }
            return false;
        }
    }

    /**
     * 严格会话锚点存在判断（R2 反馈防孤儿）：<b>只读、不续期</b>，Redis 异常向外抛，不吞成 false。
     *
     * <p>与 {@link #exists(String)} 的区别：后者会先续期并把任何异常归为 false，无法区分"不存在"
     * 与"Redis 不可知"；需要 fail-closed 的写入口（反馈 POST）只能用本方法。
     */
    public boolean anchorExists(String sessionId, long tenantId, long userId) {
        requireValidSessionId(sessionId);
        try {
            return BooleanUtils.isTrue(this.redis.hasKey(keyFor(sessionId, tenantId, userId)));
        } catch (RuntimeException ex) {
            throw new AiStateUnavailableException("Failed to read session anchor", ex);
        }
    }

    /**
     * 只读会话状态投影（{@code GET /api/ai/session/{sessionId}/status} 的唯一实现点）。
     *
     * <p>
     * 语义边界：<b>不</b>调用 ensure/register/refreshUserActivity/touchActiveRun，不写任何键、不续 TTL；
     * 只读 purge guard（guard/pending）与当前身份下的会话口子。
     *
     * @throws AiStateUnavailableException Redis 读失败（状态未知，调用方不得按 EXPIRED 处理）
     */
    public SessionState status(String sessionId) {
        requireValidSessionId(sessionId);
        TenantUser identity = RequestContextUtils.require();
        try {
            if (isPurgeGuarded(sessionId, identity)) {
                return SessionState.PURGED;
            }
            return BooleanUtils.isTrue(this.redis.hasKey(keyFor(sessionId, identity)))
                    ? SessionState.ALIVE : SessionState.EXPIRED;
        } catch (RuntimeException ex) {
            throw new AiStateUnavailableException("Failed to read session status", ex);
        }
    }

    /**
     * 已有会话的续期口令：<b>不创建</b>、只确认并续期已存在的口子。
     *
     * <p>
     * 与 {@link #ensure(String)} 的区别：口子不存在时返回 {@code false} 且不写任何键
     * （不复活已过期会话）；存在时按既有口径续期，续期后再确认 purge guard 与口子仍在
     * （缩短窗口并失败关闭，不是原子消除）。
     *
     * @return true = 口子存在、续期后仍在且未 purge；false = 口子不存在（不得重建）
     * @throws SessionPurgedException      续期期间开始 purge
     * @throws AiStateUnavailableException Redis 读/续期失败
     */
    public boolean ensureExisting(String sessionId) {
        requireValidSessionId(sessionId);
        TenantUser identity = RequestContextUtils.require();
        boolean exists;
        try {
            exists = BooleanUtils.isTrue(this.redis.hasKey(keyFor(sessionId, identity)));
        } catch (RuntimeException ex) {
            throw new AiStateUnavailableException("Failed to read session anchor", ex);
        }
        if (!exists) {
            return false;
        }
        try {
            refreshUserActivity(sessionId, identity);
        } catch (RuntimeException ex) {
            throw new AiStateUnavailableException("Failed to renew session anchor", ex);
        }
        // 续期期间口子可能已消失或被 purge：返回前再确认一次，失败关闭（缩短窗口，非原子消除）。
        boolean purged;
        try {
            purged = isPurgeGuarded(sessionId, identity);
        } catch (RuntimeException ex) {
            throw new AiStateUnavailableException("Failed to re-read purge guard", ex);
        }
        if (purged) {
            throw new SessionPurgedException(sessionId);
        }
        boolean stillExists;
        try {
            stillExists = BooleanUtils.isTrue(this.redis.hasKey(keyFor(sessionId, identity)));
        } catch (RuntimeException ex) {
            throw new AiStateUnavailableException("Failed to re-read session anchor", ex);
        }
        return stillExists;
    }

    /**
     * 会话状态的三个可观测值。Redis/服务异常不在此列：异常必须上抛为
     * {@link AiStateUnavailableException}（503/UNKNOWN），不得冒充 {@link #EXPIRED}。
     */
    public enum SessionState {

        ALIVE,

        EXPIRED,

        PURGED

    }

    private void refreshUserActivity(String sessionId, TenantUser identity) {
        if (!isValidSessionId(sessionId)) {
            return;
        }
        if (isRetainedPurge(sessionId, identity)) {
            return;
        }
        if (this.activityRenewal != null) {
            this.activityRenewal.isActivityRenewed(identity.tenantId(), identity.userId(), sessionId, null,
                    keyFor(sessionId, identity));
            return;
        }
        this.redis.expire(keyFor(sessionId, identity), sessionDataTtl(this.properties));
    }

    @EventListener
    public void onUserSessionRead(ServletRequestHandledEvent event) {
        if (!Objects.equals("GET", event.getMethod()) || event.getFailureCause() != null
                || event.getStatusCode() < 200 || event.getStatusCode() >= 300) {
            return;
        }
        String uri = event.getRequestUrl();
        if (uri != null && event.getSource() instanceof HttpServletRequest request) {
            String contextPath = request.getContextPath();
            if (StringUtils.isNotEmpty(contextPath) && Strings.CS.startsWith(uri, contextPath)) {
                uri = Strings.CS.removeStart(uri, contextPath);
            }
        }
        String sessionId = userReadSessionId(uri);
        if (!isValidSessionId(sessionId)) {
            return;
        }
        try {
            refreshUserActivity(sessionId, RequestContextUtils.require());
        } catch (RuntimeException ex) {
            log.warn("Session user-activity refresh after history read failed sessionId={}", sessionId, ex);
        }
    }

    private static String userReadSessionId(String uri) {
        String sessionId = sessionIdAfterPrefix(uri, "/api/ai/history/");
        return sessionId != null ? sessionId : sessionIdAfterPrefix(uri, "/api/ai/context/");
    }

    private static String sessionIdAfterPrefix(String uri, String prefix) {
        if (uri == null || !Strings.CS.startsWith(uri, prefix)) {
            return null;
        }
        String raw = Strings.CS.removeStart(uri, prefix);
        return StringUtils.isEmpty(raw) || Strings.CS.indexOf(raw, "/") >= 0 ? null
                : UriUtils.decode(raw, StandardCharsets.UTF_8);
    }

    private boolean isPurgeGuarded(String sessionId, TenantUser identity) {
        return BooleanUtils.isTrue(this.redis.hasKey(SessionPurgeGuard.keyFor(sessionId, identity.tenantId(), identity.userId())))
                || BooleanUtils.isTrue(this.redis.hasKey(
                SessionPurgePendingStore.pendingKey(sessionId, identity.tenantId(), identity.userId())));
    }

    private boolean isRetainedPurge(String sessionId, TenantUser identity) {
        boolean guarded = BooleanUtils.isTrue(this.redis.hasKey(
                SessionPurgeGuard.keyFor(sessionId, identity.tenantId(), identity.userId())));
        boolean pending = BooleanUtils.isTrue(this.redis.hasKey(
                SessionPurgePendingStore.pendingKey(sessionId, identity.tenantId(), identity.userId())));
        return guarded && !pending;
    }

}
