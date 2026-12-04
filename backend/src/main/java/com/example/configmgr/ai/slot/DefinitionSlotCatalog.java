package com.example.configmgr.ai.slot;

import com.example.configmgr.ai.observe.LogSampling;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import com.example.configmgr.definition.service.DefinitionService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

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

    private final ObjectMapper objectMapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

    @org.springframework.beans.factory.annotation.Autowired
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

    private SlotDefinition toSlot(ConfigDefinition definition) {
        List<SlotDefinition.SlotField> fields = new ArrayList<>();
        if (definition.getFields() != null) {
            for (ConfigField field : definition.getFields()) {
                List<SlotDefinition.SlotOption> options = options(field.getOptionsJson());
                fields.add(new SlotDefinition.SlotField(field.getCode(), field.getLabel(), field.isKey(),
                        options.stream().map(SlotDefinition.SlotOption::value).toList(), options,
                        field.getFieldType() == ConfigField.FieldType.STRING));
            }
        }
        return new SlotDefinition(definition.getCode(), definition.getName(),
                definition.getLevel() == null ? null : definition.getLevel().name(), fields);
    }

    public List<SlotDefinition.SlotOption> options(String optionsJson) {
        if (StringUtils.isBlank(optionsJson)) {
            return List.of();
        }
        try {
            JsonNode root = this.objectMapper.readTree(optionsJson);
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
            if (LogSampling.canAcquire("slot-options-parse")) {
                log.warn("could not parse options_json; treating options as unenumerable", ex);
            }
            return List.of();
        }
    }
}
