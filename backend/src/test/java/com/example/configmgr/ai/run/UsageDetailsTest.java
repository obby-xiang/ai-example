package com.example.configmgr.ai.run;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * DC-14 T8 用例：{@code done} 帧 usage 的可选维度（{@code cachedTokens} / {@code reasoningTokens}）。
 *
 * <p>
 * 官方 {@code Usage} 接口只保证三维度，缓存/推理维度在<b>各厂商的 native usage</b> 里，
 * 且命名不一致（OpenAI 兼容是嵌套 record，DeepSeek 顶层另有 {@code prompt_cache_hit_tokens}）。
 * 因此用三组形态各异的替身锁住"多路兜底 + 无则省略"两条契约。
 */
class UsageDetailsTest {

    /** OpenAI 兼容形态：{@code OpenAiApi.Usage}（record 访问器 + 嵌套 details）。 */
    record PromptDetails(Integer cachedTokens) {
    }

    record CompletionTokenDetails(Integer reasoningTokens) {
    }

    record OpenAiLikeUsage(PromptDetails promptTokensDetails, CompletionTokenDetails completionTokenDetails) {
    }

    /** 另一种命名（completionTokensDetails 带 s）：兜底路径必须也能命中。 */
    record AltCompletionDetails(Integer reasoningTokens) {
    }

    record AltUsage(PromptDetails promptTokensDetails, AltCompletionDetails completionTokensDetails) {
    }

    record MinimalUsage(Integer promptTokens) {
    }

    record SnakeCachedDetails(Integer cached_tokens) {
    }

    record MixedNestedCacheUsage(SnakeCachedDetails promptTokensDetails) {
    }

    record SnakeTopCacheUsage(PromptDetails prompt_tokens_details) {
    }

    record SnakeReasoningDetails(Integer reasoning_tokens) {
    }

    record MixedNestedCompletionUsage(SnakeReasoningDetails completionTokenDetails) {
    }

    record SnakeTopCompletionUsage(CompletionTokenDetails completion_tokens_details) {
    }

    record TopSnakeReasoningUsage(Integer reasoning_tokens) {
    }

    record PromptCacheHitValue(Integer value) {
    }

    record SnakePromptCacheHitUsage(PromptCacheHitValue prompt_cache_hit_tokens) {
    }

    @Test
    void extractsCachedAndReasoningFromOpenAiLikeNativeUsage() {
        Map<String, Object> usage = usage();

        UsageDetails.enrich(usage, new OpenAiLikeUsage(new PromptDetails(896), new CompletionTokenDetails(128)));

        assertThat(usage).containsEntry("cachedTokens", 896).containsEntry("reasoningTokens", 128);
    }

    @Test
    void extractsFromAlternateNamingAndMapShape() {
        Map<String, Object> alt = usage();
        UsageDetails.enrich(alt, new AltUsage(new PromptDetails(12), new AltCompletionDetails(34)));
        assertThat(alt).containsEntry("cachedTokens", 12).containsEntry("reasoningTokens", 34);

        // native usage 本身是 Map（下划线命名）时同样可取
        Map<String, Object> asMap = usage();
        UsageDetails.enrich(asMap, Map.of(
                "prompt_tokens_details", Map.of("cached_tokens", 5),
                "completion_tokens_details", Map.of("reasoning_tokens", 6)));
        assertThat(asMap).containsEntry("cachedTokens", 5).containsEntry("reasoningTokens", 6);
    }

    @Test
    void omitsWhenAbsentAndNeverThrows() {
        Map<String, Object> missing = usage();
        UsageDetails.enrich(missing, new OpenAiLikeUsage(null, null));
        // 无则省略：键不存在（而不是写 null —— 展示层不该纠结"是 0 还是未知"）
        assertThat(missing).doesNotContainKeys("cachedTokens", "reasoningTokens");

        Map<String, Object> nullNative = usage();
        UsageDetails.enrich(nullNative, null);
        assertThat(nullNative).doesNotContainKeys("cachedTokens", "reasoningTokens");

        // 形态完全不符（字符串/异常 getter）也不外抛：用量维度是观测，不能影响轮次
        Map<String, Object> garbage = usage();
        UsageDetails.enrich(garbage, "not-a-usage");
        assertThat(garbage).containsOnlyKeys("promptTokens", "completionTokens", "totalTokens");
    }

    @Test
    void extractsMixedCamelSnakeTopLevelReasoningAndPromptCacheHitValue() {
        Map<String, Object> nestedSnakeCache = usage();
        UsageDetails.enrich(nestedSnakeCache, new MixedNestedCacheUsage(new SnakeCachedDetails(11)));
        assertThat(nestedSnakeCache).containsEntry("cachedTokens", 11);

        Map<String, Object> snakeTopCache = usage();
        UsageDetails.enrich(snakeTopCache, new SnakeTopCacheUsage(new PromptDetails(12)));
        assertThat(snakeTopCache).containsEntry("cachedTokens", 12);

        Map<String, Object> nestedSnakeReasoning = usage();
        UsageDetails.enrich(nestedSnakeReasoning, new MixedNestedCompletionUsage(new SnakeReasoningDetails(21)));
        assertThat(nestedSnakeReasoning).containsEntry("reasoningTokens", 21);

        Map<String, Object> snakeTopCompletion = usage();
        UsageDetails.enrich(snakeTopCompletion, new SnakeTopCompletionUsage(new CompletionTokenDetails(22)));
        assertThat(snakeTopCompletion).containsEntry("reasoningTokens", 22);

        Map<String, Object> topLevelReasoning = usage();
        UsageDetails.enrich(topLevelReasoning, new TopSnakeReasoningUsage(31));
        assertThat(topLevelReasoning).containsEntry("reasoningTokens", 31);

        Map<String, Object> promptCacheHitValue = usage();
        UsageDetails.enrich(promptCacheHitValue, new SnakePromptCacheHitUsage(new PromptCacheHitValue(41)));
        assertThat(promptCacheHitValue).containsEntry("cachedTokens", 41);
    }

    @Test
    void explicitJsonNullFallsBackToSnakeAliasBeforeLaterPathsAtTopLevelAndNested() {
        Map<String, Object> topLevel = new LinkedHashMap<>();
        topLevel.put("promptTokensDetails", null);
        topLevel.put("prompt_tokens_details", Map.of("cached_tokens", 5));
        topLevel.put("promptCacheHitTokens", 6);
        Map<String, Object> topUsage = usage();
        UsageDetails.enrich(topUsage, topLevel);
        assertThat(topUsage).as("顶层原键显式 null 时沿第一路径 snake 别名继续，而不是跳到后续路径")
                .containsEntry("cachedTokens", 5);

        Map<String, Object> nestedDetails = new LinkedHashMap<>();
        nestedDetails.put("cachedTokens", null);
        nestedDetails.put("cached_tokens", 8);
        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("promptTokensDetails", nestedDetails);
        nested.put("prompt_tokens_details", Map.of("cached_tokens", 5));
        nested.put("promptCacheHitTokens", 6);
        Map<String, Object> nestedUsage = usage();
        UsageDetails.enrich(nestedUsage, nested);
        assertThat(nestedUsage).as("嵌套原键显式 null 时先回退 snake 别名，而不是后一路径")
                .containsEntry("cachedTokens", 8);

        Map<String, Object> nestedReasoningDetails = new LinkedHashMap<>();
        nestedReasoningDetails.put("reasoningTokens", null);
        nestedReasoningDetails.put("reasoning_tokens", 9);
        Map<String, Object> nestedReasoning = new LinkedHashMap<>();
        nestedReasoning.put("completionTokenDetails", nestedReasoningDetails);
        nestedReasoning.put("reasoningTokens", 4);
        Map<String, Object> reasoningUsage = usage();
        UsageDetails.enrich(reasoningUsage, nestedReasoning);
        assertThat(reasoningUsage).as("嵌套推理字段显式 null 时回退 snake 别名")
                .containsEntry("reasoningTokens", 9);

        Map<String, Object> topReasoning = new LinkedHashMap<>();
        topReasoning.put("reasoningTokens", null);
        topReasoning.put("reasoning_tokens", 10);
        Map<String, Object> topReasoningUsage = usage();
        UsageDetails.enrich(topReasoningUsage, topReasoning);
        assertThat(topReasoningUsage).as("顶层推理字段显式 null 时回退 snake 别名")
                .containsEntry("reasoningTokens", 10);
    }

    @Test
    void missingOptionalFieldsAreSilentWithoutNoSuchMethodOrAccessorWarnings() {
        Logger logger = (Logger) LoggerFactory.getLogger(UsageDetails.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            Map<String, Object> missing = usage();
            UsageDetails.enrich(missing, new OpenAiLikeUsage(null, null));
            assertThat(missing).containsOnlyKeys("promptTokens", "completionTokens", "totalTokens");

            Map<String, Object> minimal = usage();
            UsageDetails.enrich(minimal, new MinimalUsage(5));
            assertThat(minimal).containsOnlyKeys("promptTokens", "completionTokens", "totalTokens");

            assertThat(appender.list).as("缺失可选字段不得产生 NoSuchMethodException/usage accessor WARN")
                    .noneMatch(event -> event.getLevel().isGreaterOrEqual(Level.WARN));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void invalidNumericValueWarnsWithThrowableWhileMissingDoesNot() {
        Logger logger = (Logger) LoggerFactory.getLogger(UsageDetails.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            Map<String, Object> invalid = usage();
            UsageDetails.enrich(invalid, Map.of("reasoningTokens", "abc"));
            assertThat(invalid).doesNotContainKey("reasoningTokens");
            assertThat(appender.list).anySatisfy(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.WARN);
                assertThat(event.getFormattedMessage()).contains("non-numeric usage dimension value");
                assertThat(event.getThrowableProxy()).isNotNull();
                assertThat(event.getThrowableProxy().getClassName())
                        .isEqualTo(NumberFormatException.class.getName());
            });
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    private static Map<String, Object> usage() {
        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("promptTokens", 1000);
        usage.put("completionTokens", 200);
        usage.put("totalTokens", 1200);
        return usage;
    }

}
