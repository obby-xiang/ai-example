package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.config.AppProperties;
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import com.example.configmgr.export.filter.ExportJobInput;
import com.example.configmgr.export.filter.ExportJobInputStore;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.apache.commons.codec.digest.DigestUtils;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.math.BigInteger;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 导出 canonical 指纹的当前契约。
 *
 * <p>唯一 {@link AiJsonUtils#OBJECT_MAPPER} 把 Long/long 序列化为十进制字符串，canonical 只额外
 * 启用 {@code ORDER_MAP_ENTRIES_BY_KEYS}。{@link ToolPreflightService#exportFingerprint(long, List)}
 * 与 {@code ExportJobInputStore} 的冻结指纹、{@code ConfirmGate} 的提交校验共用这一表示；本测试
 * 固定该表示与指纹算法，不恢复旧 Long number 语义或双读兼容。
 */
class ToolPreflightExportFingerprintTest {

    private static final ObjectWriter CANONICAL = AiJsonUtils.OBJECT_MAPPER.writer()
            .with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

    @Test
    void exportFingerprintUsesAiJsonCanonicalStringLongsAndSortedMapKeys() throws Exception {
        Map<String, Object> firstOrder = new LinkedHashMap<>();
        firstOrder.put("minAmount", 9007199254740993L);
        firstOrder.put("name", "x");
        Map<String, Object> secondOrder = new LinkedHashMap<>();
        secondOrder.put("name", "x");
        secondOrder.put("minAmount", 9007199254740993L);
        List<ExportJobInput.Item> items = List.of(new ExportJobInput.Item("def-a", firstOrder));
        List<ExportJobInput.Item> sameItemsDifferentOrder = List.of(
                new ExportJobInput.Item("def-a", secondOrder));

        String canonical = CANONICAL.writeValueAsString(items);
        assertThat(canonical).contains("\"minAmount\":\"9007199254740993\"");
        assertThat(canonical).doesNotContain("\"minAmount\":9007199254740993");

        String expected = "sha256:" + DigestUtils.sha256Hex(7L + "\n" + canonical);
        assertThat(ToolPreflightService.exportFingerprint(7L, items)).isEqualTo(expected);
        assertThat(ToolPreflightService.exportFingerprint(7L, sameItemsDifferentOrder)).isEqualTo(expected);
    }

    @Test
    @SuppressWarnings("unchecked")
    void storeFingerprintMatchesCanonicalPreflightAndPreservesDecimalStringsAndNulls() throws Exception {
        Map<String, Object> conditions = new LinkedHashMap<>();
        conditions.put("minAmount", 9007199254740993L);
        conditions.put("bigInteger", new BigInteger("123456789012345678901234567890"));
        conditions.put("optional", null);
        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("deep", null);
        nested.put("value", "x");
        conditions.put("nested", nested);
        List<ExportJobInput.Item> items = List.of(new ExportJobInput.Item("def-a", conditions));
        Map<String, String> storage = new HashMap<>();
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(anyString())).thenAnswer(invocation -> storage.get(invocation.getArgument(0)));
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenAnswer(invocation -> {
            List<String> keys = invocation.getArgument(1);
            storage.put(keys.getFirst(), invocation.getArgument(2));
            return 1L;
        });
        ExportJobInputStore store = new ExportJobInputStore(redis, new AppProperties());

        ExportJobInput frozen = store.freeze(1L, 101L, 501L, 7L,
                new ExportFilterDraftStore.Draft(items, 3L), true);

        assertThat(frozen.fingerprint()).isEqualTo(ToolPreflightService.exportFingerprint(7L, items));
        String raw = storage.values().iterator().next();
        assertThat(raw).contains("\"minAmount\":\"9007199254740993\"");
        assertThat(raw).contains("\"bigInteger\":\"123456789012345678901234567890\"");
        assertThat(raw).contains("\"optional\":null");
        assertThat(raw).contains("\"nested\":{\"deep\":null,\"value\":\"x\"}");
        ExportJobInputStore.Frozen stored = store.readFrozen(1L, 101L, 501L);
        Map<String, Object> storedConditions = stored.input().items().getFirst().conditions();
        assertThat(storedConditions).containsEntry("minAmount", "9007199254740993");
        assertThat(storedConditions).containsEntry("bigInteger", "123456789012345678901234567890");
        assertThat(storedConditions).containsKey("optional");
        assertThat(storedConditions.get("optional")).isNull();
        assertThat((Map<String, Object>) storedConditions.get("nested"))
                .containsEntry("value", "x").containsEntry("deep", null);
        assertThat(stored.conditionsDropped()).isTrue();
    }
}
