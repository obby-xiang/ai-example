package com.example.configmgr.ai.fact;

import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.common.AiStateUnavailableException;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.math.NumberUtils;
import org.apache.commons.lang3.Strings;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.List;

/**
 * B4 purge guard：集中 PURGING/PURGED 的 Redis 状态、状态解析与原子结束。
 *
 * <p>守卫值形如 {@code STATE:fence:tenantId}。PURGED 必须在同一 Lua 内校验
 * {@code PURGING:fence:tenant}、PTTL 与 {@code SET XX PX}；任何 null/异常失败关闭。
 */
public final class ConversationPurgeGuard {

    private static final RedisScript<Long> ACQUIRE = new DefaultRedisScript<>("""
            -- FACT_GUARD_ACQUIRE
            local fence = ARGV[1]
            local tenant = ARGV[2]
            local existing = redis.call('GET', KEYS[1])
            if existing then
              local state, valueFence, valueTenant = string.match(existing, '^([A-Z]+):(%d+):(%d+)$')
              if not state then return -2 end
              if state == 'PURGED' then
                if valueFence == fence and valueTenant == tenant then return 0 end
                return -2
              end
              if state == 'PURGING' then
                if valueFence == fence and valueTenant == tenant then return 1 end
                return -1
              end
              return -2
            end
            redis.call('SET', KEYS[1], 'PURGING:' .. fence .. ':' .. tenant, 'PX', ARGV[3], 'NX')
            return 1
            """, Long.class);

    private static final RedisScript<Long> FINISH = new DefaultRedisScript<>("""
            -- FACT_GUARD_FINISH
            local expected = 'PURGING:' .. ARGV[1] .. ':' .. ARGV[2]
            if redis.call('GET', KEYS[1]) ~= expected then return 0 end
            local ttl = redis.call('PTTL', KEYS[1])
            if ttl <= 0 then return 0 end
            redis.call('SET', KEYS[1], 'PURGED:' .. ARGV[1] .. ':' .. ARGV[2], 'XX', 'PX', ttl)
            return 1
            """, Long.class);

    private final StringRedisTemplate redis;

    public ConversationPurgeGuard(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /**
     * 尝试取得或续用 guard。code：1=可执行（新建或同 fence/tenant PURGING 续跑），
     * 0=同 fence/tenant 已 PURGED，-1=其他 owner，-2=状态损坏/其他 fence 的 PURGED。
     */
    public AcquireResult acquire(String conversationId, long fence, long tenantId, Duration ttl) {
        Long result = this.redis.execute(ACQUIRE,
                List.of(ConversationFactStore.guardKey(conversationId)),
                String.valueOf(fence), String.valueOf(tenantId), String.valueOf(ttl.toMillis()));
        if (result == null) {
            throw new IllegalStateException("purge guard acquire returned no result conversationId="
                    + conversationId);
        }
        return new AcquireResult(Math.toIntExact(result), state(conversationId));
    }

    /**
     * 原子结束 guard：校验 PURGING:fence:tenant + PTTL，再 SET XX PX；null/异常由调用方失败关闭。
     */
    public boolean finish(String conversationId, long fence, long tenantId) {
        Long result = this.redis.execute(FINISH,
                List.of(ConversationFactStore.guardKey(conversationId)),
                String.valueOf(fence), String.valueOf(tenantId));
        return result != null && result == 1L;
    }

    /**
     * 读取并解析 guard；不存在返回 null，损坏返回 {@link GuardState#corrupt()}。
     */
    public GuardState state(String conversationId) {
        String raw = this.redis.opsForValue().get(ConversationFactStore.guardKey(conversationId));
        if (StringUtils.isBlank(raw)) {
            return null;
        }
        return parse(raw);
    }

    /**
     * 当前身份是否命中该会话的 PURGING/PURGED guard。guard 不可读或损坏时失败关闭。
     */
    public boolean isArmed(String conversationId) {
        TenantUser identity = RequestContextUtils.require();
        return isArmed(conversationId, identity.tenantId());
    }

    /**
     * 指定租户是否命中该会话的 PURGING/PURGED guard。guard 不可读或损坏时失败关闭。
     */
    public boolean isArmed(String conversationId, long tenantId) {
        GuardState current;
        try {
            current = state(conversationId);
        } catch (AiStateUnavailableException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new AiStateUnavailableException(
                    "purge guard read failed conversationId=" + conversationId, ex);
        }
        if (current == null) {
            return false;
        }
        if (current.corrupt()) {
            throw new AiStateUnavailableException(
                    "purge guard state is corrupt conversationId=" + conversationId);
        }
        return current.tenantId() == tenantId
                && (Strings.CS.equals("PURGING", current.state())
                || Strings.CS.equals("PURGED", current.state()));
    }

    /**
     * 解析 {@code STATE:fence:tenantId}；格式非法返回 corrupt 状态。
     */
    public static GuardState parse(String raw) {
        String[] parts = StringUtils.split(raw, ':');
        if (parts == null || parts.length != 3) {
            return GuardState.corrupted();
        }
        long fence = NumberUtils.toLong(parts[1], Long.MIN_VALUE);
        long tenantId = NumberUtils.toLong(parts[2], Long.MIN_VALUE);
        if (fence == Long.MIN_VALUE || tenantId == Long.MIN_VALUE
                || (!Strings.CS.equals("PURGING", parts[0]) && !Strings.CS.equals("PURGED", parts[0]))) {
            return GuardState.corrupted();
        }
        return new GuardState(parts[0], fence, tenantId);
    }

    /**
     * guard 解析结果；{@code corrupt=true} 表示状态不可用。
     */
    public record GuardState(String state, long fence, long tenantId, boolean corrupt) {

        public GuardState(String state, long fence, long tenantId) {
            this(state, fence, tenantId, false);
        }

        public static GuardState corrupted() {
            return new GuardState("CORRUPT", 0L, 0L, true);
        }

        public boolean isPurging(long expectedFence, long expectedTenant) {
            return !this.corrupt && Strings.CS.equals("PURGING", this.state)
                    && this.fence == expectedFence && this.tenantId == expectedTenant;
        }

        public boolean isPurged(long expectedFence, long expectedTenant) {
            return !this.corrupt && Strings.CS.equals("PURGED", this.state)
                    && this.fence == expectedFence && this.tenantId == expectedTenant;
        }
    }

    /**
     * acquire 结果与当前 guard 快照。
     */
    public record AcquireResult(int code, GuardState state) {

        public boolean isProceed() {
            return this.code == 1;
        }

        public boolean isAlreadyPurged() {
            return this.code == 0;
        }

        public boolean isBusy() {
            return this.code == -1;
        }
    }
}
