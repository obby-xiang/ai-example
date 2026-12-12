package com.example.configmgr.ai.form;

import com.example.configmgr.common.LogThrottler;
import com.example.configmgr.common.ResourceNotFoundException;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.service.DefinitionService;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 选项数据源（G-D 原语④ {@code optionsFrom.sourceId} 的<b>唯一开放面</b>）。
 *
 * <p><b>闭集</b>：只有本包内注册的实现可被引用；外部输入（URL / 脚本 / 任意标识）一律拒绝。
 * 这是"远程校验器开放注册面"被明确排除后的最小落地：<b>两个</b>内置数据源
 * （{@code definition_fields} 定义字段 / {@code definitions} 定义枚举），都只读既有
 * {@link DefinitionService}，不新增任何外部访问面。
 */
public interface FormOptionSource {

    /**
     * 单次展开的选项上限（固定筛选下拉的展示预算）。
     */
    int MAX_SOURCE_OPTIONS = 50;

    /**
     * 数据源 id（必须出现在 {@link FormOptionSourceRegistry#REGISTERED_SOURCE_IDS} 中）。
     */
    String id();

    /**
     * 按父值解析选项。
     *
     * @param parentValue 父字段的当前值（具体含义由闭集实现定义）
     * @return 选项列表（{@code value/label}）；父值不可解析时返回空列表
     * @throws FormOptionSourceUnavailableException 已注册数据源读取失败，不转换为空列表
     */
    List<Map<String, String>> options(String parentValue);

    /**
     * 配置定义字段选项源（{@code definition_fields}）：父值 = 配置定义编码，
     * 选项 = 该定义的字段（value=字段编码，label=字段名）。
     *
     * <p>用途示例：模型先让用户选"哪个配置定义"，再让用户从"该定义的字段"里多选。
     * 数据来自既有 {@link DefinitionService}，不新增任何外部访问面。
     */
    @Slf4j
    @Component
    class DefinitionFieldOptionSource implements FormOptionSource {

        public static final String ID = "definition_fields";

        private final DefinitionService definitionService;

        public DefinitionFieldOptionSource(DefinitionService definitionService) {
            this.definitionService = definitionService;
        }

        @Override
        public String id() {
            return ID;
        }

        @Override
        public List<Map<String, String>> options(String parentValue) {
            List<Map<String, String>> out = new ArrayList<>();
            if (StringUtils.isBlank(parentValue)) {
                return CollectionUtils.isEmpty(out) ? List.of() : out;
            }
            ConfigDefinition definition;
            try {
                definition = this.definitionService.findByCode(parentValue);
            } catch (ResourceNotFoundException ex) {
                return List.of();
            } catch (RuntimeException ex) {
                LogThrottler.warn(log, "form-option-source:definition_fields",
                        "form option source read failed sourceId={} parentValueLength={}", ID,
                        StringUtils.length(parentValue), ex);
                throw new FormOptionSourceUnavailableException(ID, ex);
            }
            if (definition == null || definition.getFields() == null) {
                return CollectionUtils.isEmpty(out) ? List.of() : out;
            }
            for (var field : definition.getFields()) {
                if (field == null) {
                    continue;
                }
                Map<String, String> option = new LinkedHashMap<>();
                option.put("value", field.getCode());
                option.put("label", StringUtils.isBlank(field.getLabel())
                        ? field.getCode() : field.getLabel());
                out.add(option);
            }
            return CollectionUtils.isEmpty(out) ? List.of() : out;
        }
    }

    /**
     * 配置定义枚举选项源（{@code definitions}）：父值 = 配置定义层级
     * （{@code GLOBAL/COUNTRY/TAX_UNIT}，大小写不敏感），选项 = 该层级的配置定义
     * （value=定义编码，label=定义名称）。
     *
     * <p>用途：先让用户选"哪个层级的哪个配置项"（模型硬编码静态 options 会随数据变化失真），再用 {@link DefinitionFieldOptionSource} 展开该定义的字段。
     *
     * <p><b>空值不是通配符</b>：父值为空、空白或不是已知层级时返回<b>空列表</b>，
     * 绝不回退成"列出全部定义"。清空是用户在上层字段上的显式动作，
     * 不允许空串在数据源里被当成"未筛选"的隐式语义，也不与非法空值混用。
     *
     * <p>上限 = {@link #MAX_SOURCE_OPTIONS}（固定筛选下拉的展示预算），
     * 顺序按 {@code sortOrder, code} 稳定输出，避免下拉项每次刷新换序。
     */
    @Slf4j
    @Component
    class DefinitionOptionSource implements FormOptionSource {

        public static final String ID = "definitions";

        private final DefinitionService definitionService;

        public DefinitionOptionSource(DefinitionService definitionService) {
            this.definitionService = definitionService;
        }

        @Override
        public String id() {
            return ID;
        }

        @Override
        public List<Map<String, String>> options(String parentValue) {
            List<Map<String, String>> out = new ArrayList<>();
            ConfigDefinition.ConfigLevel level = levelOf(parentValue);
            if (level == null) {
                return CollectionUtils.isEmpty(out) ? List.of() : out;
            }
            List<ConfigDefinition> definitions;
            try {
                definitions = this.definitionService.findByLevel(level);
            } catch (RuntimeException ex) {
                LogThrottler.warn(log, "form-option-source:definitions",
                        "form option source read failed sourceId={} parentValueLength={}", ID,
                        StringUtils.length(parentValue), ex);
                throw new FormOptionSourceUnavailableException(ID, ex);
            }
            if (definitions == null) {
                return CollectionUtils.isEmpty(out) ? List.of() : out;
            }
            List<ConfigDefinition> ordered = new ArrayList<>();
            for (ConfigDefinition definition : definitions) {
                if (definition != null && StringUtils.isNotBlank(definition.getCode())) {
                    ordered.add(definition);
                }
            }
            ordered.sort(Comparator.comparingInt(ConfigDefinition::getSortOrder)
                    .thenComparing(ConfigDefinition::getCode));
            for (ConfigDefinition definition : ordered) {
                if (CollectionUtils.size(out) >= MAX_SOURCE_OPTIONS) {
                    break;
                }
                Map<String, String> option = new LinkedHashMap<>();
                option.put("value", definition.getCode());
                option.put("label", StringUtils.isBlank(definition.getName())
                        ? definition.getCode() : definition.getName());
                out.add(option);
            }
            return CollectionUtils.isEmpty(out) ? List.of() : out;
        }

        /**
         * 父值 → 层级；空/未知一律 null（调用方据此返回空列表，不做"全部"回落）。
         */
        private static ConfigDefinition.ConfigLevel levelOf(String parentValue) {
            if (StringUtils.isBlank(parentValue)) {
                return null;
            }
            try {
                return ConfigDefinition.ConfigLevel.valueOf(
                        StringUtils.upperCase(StringUtils.trim(parentValue), Locale.ROOT));
            } catch (IllegalArgumentException ex) {
                log.warn("unknown config level in form option source; returning no options parentValueLength={}",
                        StringUtils.length(parentValue), ex);
                return null;
            }
        }
    }

}
