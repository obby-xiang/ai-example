package com.example.configmgr.ai.tenant;

import com.example.configmgr.ai.memory.SessionKeyCodec;
import com.example.configmgr.ai.run.RunIds;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.apache.commons.lang3.math.NumberUtils;

/**
 * run 级 Redis 键的<b>会话槽 hash tag</b>唯一拼接口（B3c·R31）。
 *
 * <h2>键形</h2>
 * <ul>
 * <li>{@code <prefix>{c:<escaped-conversationId>}:<runId>}，例如
 * {@code ai:run:{c:conv-a}:conv-a.6f1c2f8a-0b1c-4d2e-8f3a-1a2b3c4d5e6f}}。</li>
 * </ul>
 * runId 自带会话（{@link RunIds}），tag 只保留会话槽：同一轮的 run/lease/fence/claim/ledger/
 * stream/cancel/xack/xtrim 键共享同一 tag ⇒ {@code deleteRun} 的多键 {@code DEL} 与三条多键 Lua
 * 不会 {@code CROSSSLOT}。租户/用户隔离由会话归属与记录身份校验保证，键内不再编码身份。
 *
 * <h2>解析口径</h2>
 * {@link #parseScopedKey(String, String)} 只认当前键形：tag 必须是 {@code {c:<escaped-cid>}}，
 * 且转义后的会话必须与 runId 自带的会话逐字一致；旧身份 tag、无 tag、不匹配的 tag 一律返回
 * {@code null}（"无归属"）—— 判据退化比猜一个会话安全。需要按记录恢复身份的路径先取复合索引
 * 成员（{@link #parseIndexMember(String)}）再 {@code useContext}。
 */
public final class RunKeyScope {

    /**
     * 全局索引成员的分隔符（设计稿：{@code tenantId/userId/recordId}）。
     */
    public static final String INDEX_SEPARATOR = "/";

    private static final String CONVERSATION_MARK = "c:";

    private static final String TAG_OPEN = "{";

    private static final String TAG_CLOSE = "}";

    private static final String RUN_SEPARATOR = ":";

    private RunKeyScope() {
    }

    /**
     * runId 的会话槽 tag：{@code {c:<escaped-conversationId>}}（runId 非法 = 失败）。
     */
    public static String tag(String runId) {
        return TAG_OPEN + CONVERSATION_MARK + SessionKeyCodec.escapedId(RunIds.conversationIdOf(runId))
                + TAG_CLOSE;
    }

    /**
     * run 级键：{@code prefix + tag + ":" + runId}。
     */
    public static String scoped(String prefix, String runId) {
        return prefix + tag(runId) + RUN_SEPARATOR + runId;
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
        return StringUtils.replaceChars(identitySegment, ':', INDEX_SEPARATOR.charAt(0)) + runId;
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
        int first = Strings.CS.indexOf(member, INDEX_SEPARATOR);
        int second = first < 0 ? -1 : Strings.CS.indexOf(member, INDEX_SEPARATOR, first + 1);
        if (first <= 0 || second <= first + 1) {
            return null;
        }
        String runId = StringUtils.substring(member, second + 1);
        if (StringUtils.isBlank(runId)) {
            return null;
        }
        long tenantId = NumberUtils.toLong(StringUtils.substring(member, 0, first), 0L);
        long userId = NumberUtils.toLong(StringUtils.substring(member, first + 1, second), 0L);
        if (tenantId <= 0L || (userId <= 0L && userId != TenantUser.SYSTEM_USER_ID)) {
            return null;
        }
        return new IndexRef(tenantId, userId, runId);
    }

    /**
     * 从带会话槽 tag 的 run 级键反解会话与 runId。
     *
     * <p>只认当前键形 {@code <prefix>{c:<escaped-cid>}:<runId>}，并要求 tag 内转义后的会话与
     * runId 自带的会话一致；旧身份 tag、无 tag、不匹配、runId 非法都返回 {@code null}。
     */
    public static RunRef parseScopedKey(String prefix, String key) {
        if (StringUtils.isEmpty(prefix) || StringUtils.isEmpty(key) || !Strings.CS.startsWith(key, prefix)) {
            return null;
        }
        String tail = StringUtils.substring(key, StringUtils.length(prefix));
        if (!Strings.CS.startsWith(tail, TAG_OPEN + CONVERSATION_MARK)) {
            return null;
        }
        int tagEnd = Strings.CS.indexOf(tail, TAG_CLOSE);
        if (tagEnd <= 0) {
            return null;
        }
        String suffix = StringUtils.substring(tail, tagEnd + 1);
        if (!Strings.CS.startsWith(suffix, RUN_SEPARATOR)) {
            return null;
        }
        String runId = StringUtils.substring(suffix, 1);
        if (!RunIds.isValid(runId)) {
            return null;
        }
        String escapedConversationId = StringUtils.substring(tail, 1 + StringUtils.length(CONVERSATION_MARK), tagEnd);
        String conversationId = RunIds.conversationIdOf(runId);
        if (!Strings.CS.equals(escapedConversationId, SessionKeyCodec.escapedId(conversationId))) {
            return null;
        }
        return new RunRef(conversationId, runId);
    }

    /**
     * 解析出的 run 级键会话槽归属（身份由 runId 对应的会话记录提供，不在键内）。
     */
    public record RunRef(String conversationId, String runId) {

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
