package com.example.configmgr.ai.slot;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.apache.commons.collections4.ListUtils;

import java.util.List;

/**
 * 定义目录的一行（配置定义及其字段的<b>只读快照</b>）：解析器只依赖这个形状，
 * 不依赖 JPA 实体，因此可以脱离 Spring 直接断言（见 {@code TaskSlotResolverTest}）。
 *
 * @param code   配置定义编码（权威值，比较一律大小写安全）
 * @param name   配置定义中文名（创建引用由 {@code CreateTaskReferenceResolver} 去首尾空白后精确匹配）
 * @param fields 字段快照（含 {@code isKey} 与枚举可选值）
 */
public record SlotDefinition(@JsonProperty("code") String code, @JsonProperty("name") String name,
                             @JsonProperty("level") String level,
                             @JsonProperty("fields") List<SlotField> fields) {

    public SlotDefinition(String code, String name, List<SlotField> fields) {
        this(code, name, null, fields);
    }

    public SlotDefinition {
        fields = fields == null ? List.of() : List.copyOf(fields);
    }

    /**
     * 主键字段（{@code is_key}）：恰好一个时才允许用于"CONFIG_CODE+CONFIG_VALUE"这类唯一主键缩写。
     */
    public List<SlotField> keyFields() {
        return fields.stream().filter(SlotField::isKey).toList();
    }

    /**
     * 字段快照。
     *
     * @param code         字段编码
     * @param label        字段标签（创建引用由 {@code CreateTaskReferenceResolver} 去首尾空白后精确匹配）
     * @param key          是否主键字段（{@code config_fields.is_key}）
     * @param optionValues 枚举值或开放文本建议值（空 = 规则层无声明选项）
     * @param options      枚举声明或开放文本建议快照（权威值及显示标签）
     * @param openText     是否开放文本建议；true 时未命中保留原文，歧义仍未决
     */
    public record SlotField(@JsonProperty("code") String code, @JsonProperty("label") String label,
                            @JsonProperty("key") boolean isKey, @JsonProperty("optionValues") List<String> optionValues,
                            @JsonProperty("options") List<SlotOption> options,
                            @JsonProperty("openText") boolean openText) {

        public SlotField(String code, String label, boolean isKey, List<String> optionValues) {
            this(code, label, isKey, optionValues,
                    ListUtils.emptyIfNull(optionValues).stream().map(value -> new SlotOption(value, value)).toList(),
                    false);
        }

        public SlotField(String code, String label, boolean isKey, List<String> optionValues, List<SlotOption> options) {
            this(code, label, isKey, optionValues, options, false);
        }

        public SlotField {
            optionValues = List.copyOf(ListUtils.emptyIfNull(optionValues));
            options = List.copyOf(ListUtils.emptyIfNull(options));
        }

        @JsonIgnore
        public boolean key() {
            return isKey();
        }
    }

    public record SlotOption(@JsonProperty("value") String value, @JsonProperty("label") String label) {
    }
}
