package com.example.configmgr.ai.run;

import com.example.configmgr.ai.memory.SessionKeyCodec;
import org.apache.commons.lang3.StringUtils;

import java.util.UUID;

/**
 * runId 自描述形态 {@code <conversationId>.<canonical-lowercase-uuid>} 的唯一拼写与解析实现（B3c·R31）。
 *
 * <h2>为什么 runId 必须自带会话</h2>
 * run 级 Redis 键的 hash tag 是会话槽 {@code {c:<escaped-conversationId>}}（见
 * {@code RunKeyScope}），不再携带租户/用户身份。runId 是唯一的键内事实来源：从 runId 反解出
 * 会话即得到槽位，所以拼键、反解键和"这一轮属于哪个会话"永远同一口径，不需要第二份映射或反向索引。
 *
 * <h2>分隔与合法性</h2>
 * conversationId 自身允许包含 {@code .}，因此只按<b>最后一个</b> {@code .} 切分；UUID 必须是
 * 36 位小写 canonical 形态。裸 UUID、大写、无连字符缩写、分组长度不符和尾随内容一律非法——
 * 解析失败必须抛 {@link IllegalArgumentException}，不允许退化成"猜一个会话"。
 */
public final class RunIds {

    private static final char SEPARATOR = '.';

    private static final int UUID_LENGTH = 36;

    private static final int DASH_AFTER_8 = 8;

    private static final int DASH_AFTER_12 = 13;

    private static final int DASH_AFTER_16 = 18;

    private static final int DASH_AFTER_20 = 23;

    private RunIds() {
    }

    /**
     * 新建一轮的 runId：{@code <conversationId>.<random-uuid>}。
     *
     * @throws IllegalArgumentException 会话 id 为空白
     */
    public static String newRunId(String conversationId) {
        return SessionKeyCodec.requireId(conversationId) + SEPARATOR + UUID.randomUUID();
    }

    /**
     * 从合法 runId 反解会话 id（按最后一个 {@code .} 切分）。
     *
     * @throws IllegalArgumentException runId 为空、没有分隔符、会话 id 空白或 UUID 不是 canonical lowercase
     */
    public static String conversationIdOf(String runId) {
        int lastSeparator = StringUtils.lastIndexOf(runId, SEPARATOR);
        boolean uuidValid = lastSeparator > 0
                && isCanonicalLowercaseUuid(StringUtils.substring(runId, lastSeparator + 1));
        if (!uuidValid) {
            throw new IllegalArgumentException(
                    "runId must be <conversationId>.<canonical-lowercase-uuid>: " + runId);
        }
        return SessionKeyCodec.requireId(StringUtils.substring(runId, 0, lastSeparator));
    }

    /**
     * 是否为本类定义的合法 runId（不抛异常，供键解析等"候选过滤"路径使用）。
     */
    public static boolean isValid(String runId) {
        int lastSeparator = StringUtils.lastIndexOf(runId, SEPARATOR);
        if (lastSeparator <= 0) {
            return false;
        }
        if (!isCanonicalLowercaseUuid(StringUtils.substring(runId, lastSeparator + 1))) {
            return false;
        }
        return StringUtils.isNotBlank(StringUtils.substring(runId, 0, lastSeparator));
    }

    private static boolean isCanonicalLowercaseUuid(String uuid) {
        if (StringUtils.length(uuid) != UUID_LENGTH) {
            return false;
        }
        for (int index = 0; index < UUID_LENGTH; index++) {
            char current = uuid.charAt(index);
            if (index == DASH_AFTER_8 || index == DASH_AFTER_12 || index == DASH_AFTER_16
                    || index == DASH_AFTER_20) {
                if (current != '-') {
                    return false;
                }
                continue;
            }
            if (!isLowercaseHex(current)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isLowercaseHex(char value) {
        return (value >= '0' && value <= '9') || (value >= 'a' && value <= 'f');
    }

}
