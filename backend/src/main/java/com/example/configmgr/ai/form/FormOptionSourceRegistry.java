package com.example.configmgr.ai.form;

import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 固定筛选选项数据源注册表（{@code sourceId} 的唯一解析入口）。
 *
 * <p>注册面是<b>编译期闭集</b>：只有实现 {@link FormOptionSource} 的 Bean 会被登记，
 * 且 id 必须出现在 {@link #REGISTERED_SOURCE_IDS}（调用侧据此判定
 * "是不是注册过的数据源"）。两边漂移时启动日志告警、调用侧按未注册处理（拒绝解析）——
 * 宁可选项空，也不执行未注册来源。
 */
@Slf4j
@Component
public class FormOptionSourceRegistry {

    /**
     * 已注册数据源 id 的编译期闭集（与实现 Bean 漂移时启动日志告警、调用侧按未注册处理）。
     */
    public static final Set<String> REGISTERED_SOURCE_IDS = Set.of("definition_fields", "definitions");

    private final Map<String, FormOptionSource> sources = new LinkedHashMap<>();

    public FormOptionSourceRegistry(List<FormOptionSource> registered) {
        if (registered != null) {
            for (FormOptionSource source : registered) {
                if (source == null || StringUtils.isBlank(source.id())) {
                    log.warn("option source with no id is ignored; it stays unavailable");
                    continue;
                }
                String sourceId = source.id();
                this.sources.put(sourceId, source);
                if (!REGISTERED_SOURCE_IDS.contains(sourceId)) {
                    log.warn("option source {} is not registered in FormOptionSourceRegistry.REGISTERED_SOURCE_IDS; it stays unavailable", sourceId);
                }
            }
        }
    }

    /**
     * 按 id 解析选项；未注册返回空列表（调用方按"未知数据源"处理，绝不回落到任何外部来源）。
     */
    public List<Map<String, String>> options(String sourceId, String parentValue) {
        FormOptionSource source = this.sources.get(sourceId);
        return source == null ? List.of() : source.options(parentValue);
    }

}
