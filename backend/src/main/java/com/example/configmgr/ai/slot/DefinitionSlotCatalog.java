package com.example.configmgr.ai.slot;

import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import com.example.configmgr.definition.service.DefinitionService;
import com.fasterxml.jackson.databind.JsonNode;
import com.example.configmgr.ai.config.AiJsonUtils;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 生产侧目录：{@code DefinitionService#findAll()} → {@link SlotDefinition} 快照。
 *
 * <p>每次请求现读（定义数量是"字典规模"，不是数据行规模）；解析器只看到不可变快照，
 * 因此单测不需要 JPA。{@code options_json} 解析失败按"无法枚举"处理（空列表）——
 * 这只影响"缩写值是否在枚举内"的保守判定，不影响选择。
 */
@Slf4j
@Component
public class DefinitionSlotCatalog implements DefinitionCatalog {

    private final DefinitionService definitionService;


    @Autowired
    public DefinitionSlotCatalog(DefinitionService definitionService) {
        this.definitionService = definitionService;
    }

    @Override
    public List<SlotDefinition> list() {
        List<ConfigDefinition> definitions = this.definitionService.findAll();
        if (CollectionUtils.isEmpty(definitions)) {
            return List.of();
        }
        List<SlotDefinition> out = new ArrayList<>(definitions.size());
        for (ConfigDefinition definition : definitions) {
            out.add(toSlot(definition));
        }
        return out.isEmpty() ? List.of() : out;
    }

    /**
     * 操作内只读快照：一次 {@link #list()} 读取后按编码查找，不跨操作复用。
     */
    public Snapshot snapshot() {
        return Snapshot.of(list());
    }

    /**
     * 不可变目录快照；仅承载单次操作内读取结果，不提供缓存或刷新语义。
     */
    public static final class Snapshot {

        private final Map<String, SlotDefinition> byCode;

        private Snapshot(Map<String, SlotDefinition> byCode) {
            this.byCode = byCode;
        }

        public static Snapshot of(List<SlotDefinition> definitions) {
            Map<String, SlotDefinition> byCode = new LinkedHashMap<>();
            for (SlotDefinition definition : CollectionUtils.emptyIfNull(definitions)) {
                if (definition != null && !byCode.containsKey(definition.code())) {
                    byCode.put(definition.code(), definition);
                }
            }
            return new Snapshot(Collections.unmodifiableMap(byCode));
        }

        public SlotDefinition definitionFor(String defCode) {
            return defCode == null ? null : byCode.get(defCode);
        }

        public boolean contains(String defCode) {
            return definitionFor(defCode) != null;
        }

        public String displayNameFor(String defCode) {
            SlotDefinition definition = definitionFor(defCode);
            return definition == null ? defCode : StringUtils.defaultIfBlank(definition.name(), defCode);
        }

        public String levelFor(String defCode) {
            SlotDefinition definition = definitionFor(defCode);
            return definition == null ? null : definition.level();
        }
    }

    private SlotDefinition toSlot(ConfigDefinition definition) {
        List<SlotDefinition.SlotField> fields = new ArrayList<>();
        for (ConfigField field : CollectionUtils.emptyIfNull(definition.getFields())) {
            List<SlotDefinition.SlotOption> options = options(field.getOptionsJson());
            fields.add(new SlotDefinition.SlotField(field.getCode(), field.getLabel(), field.isKey(),
                    options.stream().map(SlotDefinition.SlotOption::value).toList(), options,
                    field.getFieldType() == ConfigField.FieldType.STRING));
        }
        return new SlotDefinition(definition.getCode(), definition.getName(),
                definition.getLevel() == null ? null : definition.getLevel().name(), fields);
    }

    public List<SlotDefinition.SlotOption> options(String optionsJson) {
        if (StringUtils.isBlank(optionsJson)) {
            return List.of();
        }
        try {
            JsonNode root = AiJsonUtils.OBJECT_MAPPER.readTree(optionsJson);
            if (!root.isArray()) {
                return List.of();
            }
            List<SlotDefinition.SlotOption> options = new ArrayList<>();
            for (JsonNode option : root) {
                String value = option.path("value").asText(null);
                if (StringUtils.isNotBlank(value)) {
                    String label = StringUtils.defaultIfBlank(option.path("label").asText(null), value);
                    options.add(new SlotDefinition.SlotOption(value, label));
                }
            }
            return options.isEmpty() ? List.of() : options;
        } catch (Exception ex) {
            log.warn("could not parse options_json; treating options as unenumerable", ex);
            return List.of();
        }
    }
}
