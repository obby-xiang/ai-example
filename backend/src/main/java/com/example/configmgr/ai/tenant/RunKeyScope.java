package com.example.configmgr.ai.tenant;

import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;

/**
 * run 级 Redis 键的<b>身份段 / hash tag</b>唯一拼接口（租户任务 2 核心组）。
 *
 * <h2>键形</h2>
 * <ul>
 * <li><b>RunStore 系列（新形）</b>：{@code <prefix>{<tenantId>:<userId>}:run:<runId>}，例如
 * {@code ai:run:{1:101}:run:9f…}；hash tag 只含 tenant/user，runId 位于 tag 外；
 * 由 {@link #tenantUserScoped} 拼、{@link #parseTenantUserScopedKey} 解析。</li>
 * <li><b>RecoveryWorkStore / LocalRunKey 等（旧形）</b>：{@code <prefix>{<tenantId>:<userId>:run:<runId>}}，例如
 * {@code ai:recovery:work:{1:101:run:9f…}}；由 {@link #scoped}/{@link #tag} 拼、{@link #parseScopedKey} 解析。</li>
 * </ul>
 * 身份缺失时拼键直接失败（与 {@link TenantKeyScope} 同一口径）—— 不存在"无身份 run 键"。
 *
 * <h2>为什么 tag 必须含身份</h2>
 * <ul>
 * <li><b>隔离</b>：两个租户各自生成同形 runId 是合法且必然的（runId 不是跨租户唯一性证明）。
 * 身份进 tag 之后，"同 id 不同身份"落到两个键上，读写删不再依赖"每次都记得查归属"；</li>
 * <li><b>同槽</b>：同一身份下一轮的 14 个键共享 {@code {<tenantId>:<userId>}} 槽（runId 位于 tag 外，仍唯一区分不同 run）⇒
 * {@code deleteRun} 的多键 {@code DEL} 是一条原子命令；{@code FENCED_SET}（快照+fence）、{@code IDEM_PUSH}（台账+索引）、
 * {@code ACQUIRE}（租约+取号计数器 +fence）等三条多键 Lua 不会 {@code CROSSSLOT}。取号计数器必须与租约键同槽（号与占用同序）。</li>
 * </ul>
 *
 * <h2>解析口径</h2>
 * {@link #parseScopedKey(String, String)} 只认旧形的<b>带身份 + runId</b> tag；{@link #parseTenantUserScopedKey(String, String)}
 * 只认新形的<b>带身份</b> tag。无 tag、或身份形不符的键都返回 {@code null}（"无归属"）—— 判据退化比猜一个身份安全。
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
     * RunStore 新键形：{@code <prefix>{<tenantId>:<userId>}:run:<runId>}。
     *
     * <p>runId 留在 hash tag 外，同用户不同 run 共享 {@code {tenantId:userId}} 槽，供 EXPORT
     * 决策/认领同槽脚本使用；旧 {@link #scoped} 键形保持不变。
     */
    public static String tenantUserScoped(String prefix, String runId) {
        return prefix + tenantUserTagContent(TenantKeyScope.currentSegment(), runId);
    }

    /**
     * 显式身份的 RunStore 新键形。
     */
    public static String tenantUserScoped(String prefix, long tenantId, long userId, String runId) {
        return prefix + tenantUserTagContent(TenantKeyScope.segmentOf(tenantId, userId), runId);
    }

    /**
     * 显式身份的 RunStore 新键形。
     */
    public static String tenantUserScoped(String prefix, TenantUser identity, String runId) {
        return prefix + tenantUserTagContent(TenantKeyScope.segmentOf(identity), runId);
    }

    private static String tenantUserTagContent(String identitySegment, String runId) {
        if (StringUtils.isBlank(runId)) {
            throw new IllegalArgumentException("runId must not be blank; a RunStore key requires a runId");
        }
        if (Strings.CS.containsAny(runId, "{", "}")) {
            throw new IllegalArgumentException("runId must not contain braces because they break hash tag boundaries: " + runId);
        }
        if (!Strings.CS.endsWith(identitySegment, ":") || identitySegment.length() < 4) {
            throw new IllegalStateException("Tenant/user identity segment is malformed");
        }
        return "{" + Strings.CS.removeEnd(identitySegment, ":") + "}:run:" + runId;
    }

    /**
     * 解析 RunStore 新键形 {@code <prefix>{<tenantId>:<userId>}:run:<runId>}。
     *
     * <p>只认新键形；旧能力由 {@link #parseScopedKey} 保留给无关模块。无身份、旧 tag 或格式不符返回 null。
     */
    public static RunRef parseTenantUserScopedKey(String prefix, String key) {
        if (!Strings.CS.startsWith(key, prefix)) {
            return null;
        }
        String tail = StringUtils.substring(key, prefix.length());
        if (!Strings.CS.startsWith(tail, "{")) {
            return null;
        }
        int close = tail.indexOf('}');
        if (close <= 1) {
            return null;
        }
        String inner = StringUtils.substring(tail, 1, close);
        String suffix = StringUtils.substring(tail, close + 1);
        String mark = ":run:";
        if (!Strings.CS.startsWith(suffix, mark)) {
            return null;
        }
        String runId = StringUtils.substring(suffix, mark.length());
        if (StringUtils.isBlank(runId)) {
            return null;
        }
        int separator = inner.indexOf(':');
        if (separator <= 0 || inner.indexOf(':', separator + 1) >= 0) {
            return null;
        }
        try {
            long tenantId = Long.parseLong(StringUtils.substringBefore(inner, ":"));
            long userId = Long.parseLong(StringUtils.substringAfter(inner, ":"));
            return new RunRef(tenantId, userId, runId);
        } catch (NumberFormatException ex) {
            log.warn("run scoped key has a non-numeric identity tag; treating as unowned prefixLength={} keyLength={}",
                    StringUtils.length(prefix), StringUtils.length(key), ex);
            return null;
        }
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
            long tenantId = Long.parseLong(tenantText);
            long userId = Long.parseLong(userText);
            return new IndexRef(tenantId, userId, runId);
        } catch (NumberFormatException ex) {
            log.warn("run key index member has a non-numeric identity; treating as unowned memberLength={}",
                    StringUtils.length(member), ex);
            return null;
        }
    }

    /**
     * 从带 tag 的旧形 run 级键反解身份与 runId（{@link #scoped}/{@link #tag} 的配对解析，供 RecoveryWorkStore/LocalRunKey 等使用）。
     *
     * <p>只认旧形 {@code <prefix>{<tenantId>:<userId>:run:<runId>}}；新形请用 {@link #parseTenantUserScopedKey}，
     * 不带该身份 tag 的键没有可恢复的身份，返回 {@code null}。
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
            long tenantId = Long.parseLong(StringUtils.substringBefore(numbers, ":"));
            long userId = Long.parseLong(StringUtils.substringAfter(numbers, ":"));
            return new RunRef(tenantId, userId, runId);
        } catch (NumberFormatException ex) {
            log.warn("run scoped key has a non-numeric identity tag; treating as unowned prefixLength={} keyLength={}",
                    StringUtils.length(prefix), StringUtils.length(key), ex);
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
