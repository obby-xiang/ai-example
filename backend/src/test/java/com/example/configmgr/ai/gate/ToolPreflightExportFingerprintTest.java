package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.export.filter.ExportJobInput;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.apache.commons.codec.digest.DigestUtils;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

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
}
