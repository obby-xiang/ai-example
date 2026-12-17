package com.example.configmgr.ai.tenant;

import com.example.configmgr.common.StrictNumberParser;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;

/**
 * run 级 Redis 键的<b>身份段 / hash tag</b>唯一拼接口（租户任务 2 核心组）。
 *
 * <h2>键形</h2>
 * <ul>
 * <li>{@code <prefix>{<tenantId>:<userId>:run:<runId>}}，例如
 * {@code ai:run:{1:101:run:9f…}}。</li>
 * </ul>
 * 身份缺失时拼键直接失败（与 {@link TenantKeyScope} 同一口径）—— 不存在"无身份 run 键"。
 *
 * <h2>为什么 tag 必须同时含身份与 runId</h2>
 * <ul>
 * <li><b>隔离</b>：两个租户各自生成同形 runId 是合法且必然的（runId 不是跨租户唯一性证明）。
 * tag 进键之后，"同 id 不同身份"落到两个键上，读写删不再依赖"每次都记得查归属"；</li>
 * <li><b>同槽</b>：一轮的 13 个键共享同一 tag ⇒ {@code deleteRun} 的多键 {@code DEL} 是一条原子命令；
 * {@code FENCED_SET}（快照+fence）、{@code IDEM_PUSH}（台账+索引）、{@code ACQUIRE}（租约+取号计数器
 * +fence）三条多键 Lua 不会 {@code CROSSSLOT}。取号计数器必须与租约键同槽（号与占用同序）。</li>
 * </ul>
 *
 * <h2>解析口径</h2>
 * {@link #parseScopedKey(String, String)} 只认<b>带身份</b>的 tag：无 tag 的键、以及 tag 内不含
 * {@code <tenantId>:<userId>} 身份段的键都返回 {@code null}（"无归属"）—— 判据退化比猜一个身份安全。
 * 需要按记录恢复身份的路径一律先取复合索引成员（{@link #parseIndexMember(String)}）再 {@code useContext}。
 */
@Slf4j
public final class RunKeyScope {

    /**
     * 全局索引成员的分隔符（设计稿：{@code tenantId/userId/recordId}）。
     */
    public static final String INDEX_SEPARATOR = "/";

    private static final String RUN_MARK = "run:";

    private RunKeyScope() {
    }

    /**
     * 当前线程身份的 run tag（无上下文 = 失败，不生成无身份 tag）。
     */
    public static String tag(String runId) {
        return tagContent(TenantKeyScope.currentSegment(), runId);
    }

    /**
     * 显式身份的 run tag。
     */
    public static String tag(long tenantId, long userId, String runId) {
        return tagContent(TenantKeyScope.segmentOf(tenantId, userId), runId);
    }

    public static String tag(TenantUser identity, String runId) {
        return tagContent(TenantKeyScope.segmentOf(identity), runId);
    }

    private static String tagContent(String identitySegment, String runId) {
        if (StringUtils.isEmpty(identitySegment)) {
            throw new IllegalArgumentException("Tenant/user identity is required; identity-less run keys are forbidden");
        }
        if (StringUtils.isBlank(runId)) {
            throw new IllegalArgumentException("runId must not be blank; a run key hash tag consists of identity and runId");
        }
        if (Strings.CS.containsAny(runId, "{", "}")) {
            throw new IllegalArgumentException("runId must not contain braces because they break hash tag boundaries: " + runId);
        }
        return "{" + identitySegment + RUN_MARK + runId + "}";
    }

    /**
     * 当前线程身份的 run 级键。
     */
    public static String scoped(String prefix, String runId) {
        return prefix + tag(runId);
    }

    /**
     * 显式身份的 run 级键。
     */
    public static String scoped(String prefix, long tenantId, long userId, String runId) {
        return prefix + tag(tenantId, userId, runId);
    }

    public static String scoped(String prefix, TenantUser identity, String runId) {
        return prefix + tag(identity, runId);
    }

    /**
     * 全局索引成员：{@code tenantId/userId/runId}（无身份 = 失败）。
     */
    public static String indexMember(String runId) {
        return indexMember(TenantKeyScope.currentSegment(), runId);
    }

    public static String indexMember(long tenantId, long userId, String runId) {
        return indexMember(TenantKeyScope.segmentOf(tenantId, userId), runId);
    }

    public static String indexMember(TenantUser identity, String runId) {
        return indexMember(identity.tenantId(), identity.userId(), runId);
    }

    private static String indexMember(String identitySegment, String runId) {
        if (StringUtils.isBlank(runId)) {
            throw new IllegalArgumentException("runId must not be blank; a global index member consists of identity and runId");
        }
        if (StringUtils.isEmpty(identitySegment)) {
            throw new IllegalArgumentException("Tenant/user identity is required; identity-less index members are forbidden");
        }
        // segment 形如 "<tenantId>:<userId>:" → 成员形如 "<tenantId>/<userId>/<runId>"
        return identitySegment.replace(':', INDEX_SEPARATOR.charAt(0)) + runId;
    }

    /**
     * 解析全局索引成员。
     *
     * @return 复合成员；不是 {@code tenantId/userId/runId} 形态（无归属成员）返回 {@code null}
     * —— 调用方必须把它当"无归属"，不得猜成任何真实身份
     */
    public static IndexRef parseIndexMember(String member) {
        if (StringUtils.isBlank(member)) {
            return null;
        }
        String tenantText = StringUtils.substringBefore(member, INDEX_SEPARATOR);
        String remainder = StringUtils.substringAfter(member, INDEX_SEPARATOR);
        if (StringUtils.isEmpty(tenantText) || !Strings.CS.contains(remainder, INDEX_SEPARATOR)) {
            return null;
        }
        String userText = StringUtils.substringBefore(remainder, INDEX_SEPARATOR);
        if (StringUtils.isEmpty(userText)) {
            return null;
        }
        String runId = StringUtils.substringAfter(remainder, INDEX_SEPARATOR);
        if (StringUtils.isBlank(runId)) {
            return null;
        }
        try {
            long tenantId = StrictNumberParser.parseLong(tenantText);
            long userId = StrictNumberParser.parseLong(userText);
            return new IndexRef(tenantId, userId, runId);
        } catch (NumberFormatException ex) {
            log.warn("run key index member has a non-numeric identity; treating as unowned memberLength={}",
                    StringUtils.length(member), ex);
            return null;
        }
    }

    /**
     * 从带 tag 的 run 级键反解身份与 runId。
     *
     * <p>只认当前键形 {@code <prefix>{<tenantId>:<userId>:run:<runId>}}；不带该身份 tag 的键
     * 没有可恢复的身份，返回 {@code null}。
     */
    public static RunRef parseScopedKey(String prefix, String key) {
        if (!Strings.CS.startsWith(key, prefix)) {
            return null;
        }
        String tail = StringUtils.substring(key, prefix.length());
        if (!Strings.CS.startsWith(tail, "{") || !Strings.CS.endsWith(tail, "}")) {
            return null;
        }
        String inner = Strings.CS.removeEnd(Strings.CS.removeStart(tail, "{"), "}");
        if (!Strings.CS.contains(inner, RUN_MARK)) {
            return null;
        }
        String identity = StringUtils.substringBefore(inner, RUN_MARK);
        if (identity.isEmpty() || !identity.endsWith(":")) {
            return null;
        }
        String runId = StringUtils.substringAfter(inner, RUN_MARK);
        if (StringUtils.isEmpty(runId)) {
            return null;
        }
        String numbers = Strings.CS.removeEnd(identity, ":");
        if (!Strings.CS.contains(numbers, ":")) {
            return null;
        }
        try {
            long tenantId = StrictNumberParser.parseLong(StringUtils.substringBefore(numbers, ":"));
            long userId = StrictNumberParser.parseLong(StringUtils.substringAfter(numbers, ":"));
            return new RunRef(tenantId, userId, runId);
        } catch (NumberFormatException ex) {
            log.warn("run scoped key has a non-numeric identity tag; treating as unowned prefixLength={} "
                    + "keyLength={}", StringUtils.length(prefix), StringUtils.length(key), ex);
            return null;
        }
    }

    /**
     * 解析出的 run 级键归属。
     */
    public record RunRef(long tenantId, long userId, String runId) {

        public TenantUser identity() {
            return new TenantUser(this.tenantId, this.userId);
        }

    }

    /**
     * 解析出的全局索引成员归属。
     */
    public record IndexRef(long tenantId, long userId, String runId) {

        public TenantUser identity() {
            return new TenantUser(this.tenantId, this.userId);
        }

        public String member() {
            return RunKeyScope.indexMember(this.tenantId, this.userId, this.runId);
        }

    }

}
