package com.example.configmgr.data.service;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.common.BlankText;
import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.common.LogThrottler;
import com.example.configmgr.common.ResourceNotFoundException;
import com.example.configmgr.data.entity.ConfigDataRow;
import com.example.configmgr.data.entity.ConfigStagingRow;
import com.example.configmgr.data.repo.ConfigDataRowRepository;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import com.example.configmgr.definition.service.ConfigRowIdentity;
import com.example.configmgr.definition.service.DefinitionService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class ConfigDataService {

    public static final int MAX_FILTER_ROWS = 50_000;

    private static final int FILTER_READ_BATCH_SIZE = 500;

    @PersistenceContext
    private EntityManager entityManager;

    private final ConfigDataRowRepository dataRowRepository;
    private final DefinitionService definitionService;

    /**
     * 带查询条件的分页列表。
     *
     * <p>口径与导出作业（{@link com.example.configmgr.job.service.ExportJobRunner}）<b>同源</b>：
     * 都走 {@link ConditionEvaluator} 逐行求值，故"翻页看到的行"与"导出的行"不会打架。
     *
     * <p>注意口径细节：有条件时按该配置的<b>全部已发布行</b>过滤（仅按 scopeKey 收窄，
     * 不再按 scopeType 收窄）；无条件时仍走 DB 分页并按 scopeType + scopeKey 收窄。
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page<ConfigDataRow> findPagedFiltered(String defCode, String scopeKey, QueryCondition condition,
                                                 int page, int size) {
        Map<String, ConfigField.FieldType> fieldTypes = fieldTypes(defCode, condition);
        if (condition != null) {
            ConditionEvaluator.validate(condition, fieldTypes);
        }
        List<ConfigDataRow> matched = filterRows(defCode, scopeKey, condition, fieldTypes);
        PageRequest pageable = PageRequest.of(page, size);
        int from = (int) Math.min(pageable.getOffset(), CollectionUtils.size(matched));
        long requestedEnd = (long) from + pageable.getPageSize();
        int to = (int) Math.min(requestedEnd, CollectionUtils.size(matched));
        return new PageImpl<>(matched.subList(from, to), pageable, CollectionUtils.size(matched));
    }

    /**
     * 条件 JSON（可为空）→ {@link QueryCondition}；解析失败或操作符未登记即 400（口径与导出作业一致）。
     *
     * <p>这里在<b>逐行求值之前</b>做操作符白名单校验（{@link ConditionEvaluator#validate}），
     * 故"未知操作符"不依赖行数据是否命中即可得到 400（行数为 0 时同样失败），
     * 也不会被 {@link #filterRows} 的逐行兜底吞掉。
     */
    public QueryCondition parseCondition(String conditions) {
        if (BlankText.isBlank(conditions)) {
            return null;
        }
        QueryCondition cond;
        try {
            JsonNode conditionNode = AiJsonUtils.OBJECT_MAPPER.readTree(conditions);
            ConditionEvaluator.validateShape(conditionNode);
            cond = AiJsonUtils.OBJECT_MAPPER.treeToValue(conditionNode, QueryCondition.class);
        } catch (CodedIllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            LogThrottler.warn(log, "ConfigDataService.invalidCondition", "Invalid condition JSON", e);
            throw new CodedIllegalArgumentException(ErrorCodes.CONDITION_JSON_INVALID, "Invalid condition JSON", e);
        }
        ConditionEvaluator.validate(cond);
        return cond;
    }

    /**
     * 逐行求值：范围键收窄 + {@link ConditionEvaluator} 字段级条件（AND）。
     *
     * <p>按 rowKey 顺序分批读取，扫描总行数硬上限 {@value #MAX_FILTER_ROWS}；数据库、坏 JSON
     * 或预算超限全部向上抛出，不返回部分结果。合法零行返回空列表。
     */
    private List<ConfigDataRow> filterRows(String defCode, String scopeKey, QueryCondition cond,
                                           Map<String, ConfigField.FieldType> fieldTypes) {
        List<ConfigDataRow> matched = new ArrayList<>();
        int offset = 0;
        int scanned = 0;
        while (true) {
            int fetchSize = Math.min(FILTER_READ_BATCH_SIZE, MAX_FILTER_ROWS - scanned + 1);
            List<ConfigDataRow> batch = entityManager.createQuery(
                            "SELECT r FROM ConfigDataRow r WHERE r.defCode = :defCode ORDER BY r.rowKey",
                            ConfigDataRow.class)
                    .setParameter("defCode", defCode)
                    .setFirstResult(offset)
                    .setMaxResults(fetchSize)
                    .getResultList();
            if (CollectionUtils.isEmpty(batch)) {
                break;
            }
            if (scanned + batch.size() > MAX_FILTER_ROWS) {
                throw new IllegalStateException("Config data row scan exceeded limit " + MAX_FILTER_ROWS
                        + " (defCode=" + defCode + ")");
            }
            for (ConfigDataRow row : batch) {
                scanned++;
                if (StringUtils.isNotBlank(scopeKey) && !scopeKey.equals(row.getScopeKey())) {
                    continue;
                }
                Map<String, Object> data;
                try {
                    data = AiJsonUtils.OBJECT_MAPPER.readValue(row.getDataJson(), new TypeReference<>() {
                    });
                } catch (Exception e) {
                    throw new IllegalStateException("Stored row JSON is invalid (defCode=" + defCode
                            + ", rowKey=" + row.getRowKey() + ")", e);
                }
                // 求值异常（如未登记的操作符）必须冒泡 → 400，不能被"行级兜底"吞成 0 行
                if (ConditionEvaluator.matches(data, cond, fieldTypes)) {
                    matched.add(row);
                }
            }
            offset += batch.size();
            if (batch.size() < fetchSize) {
                break;
            }
        }
        return matched;
    }

    /**
     * 条件涉及的字段类型（字段类型上下文只由定义提供；未涉及/无条件时返回空表）。
     */
    private Map<String, ConfigField.FieldType> fieldTypes(String defCode, QueryCondition condition) {
        if (condition == null || CollectionUtils.isEmpty(condition.getFields())) {
            return Map.of();
        }
        ConfigDefinition definition;
        try {
            definition = definitionService.findByCode(defCode);
        } catch (ResourceNotFoundException e) {
            return Map.of();
        }
        return ConditionEvaluator.fieldTypes(definition);
    }

    @Transactional
    public ConfigDataRow save(String defCode, String scopeType, String scopeKey,
                              String rowKey, Map<String, Object> data) throws Exception {
        ConfigRowIdentity.requireWritable(definitionService.findByCode(defCode));
        String dataJson = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(data);
        String effectiveScopeType = StringUtils.defaultIfBlank(scopeType, "GLOBAL");
        Optional<ConfigDataRow> existing = dataRowRepository
                .findRow(defCode, effectiveScopeType, scopeKey, rowKey);

        ConfigDataRow row = existing.orElseGet(ConfigDataRow::new);
        row.setDefCode(defCode);
        row.setScopeType(effectiveScopeType);
        row.setScopeKey(scopeKey);
        row.setRowKey(rowKey);
        row.setDataJson(dataJson);
        return dataRowRepository.save(row);
    }

    @Transactional
    public int batchSave(String defCode, String scopeType, String scopeKey,
                         List<Map<String, Object>> rows, List<String> keyFields) throws Exception {
        int count = 0;
        for (Map<String, Object> data : rows) {
            String rowKey = buildRowKey(data, keyFields);
            save(defCode, scopeType, scopeKey, rowKey, data);
            count++;
        }
        return count;
    }

    public Map<String, Object> parseRow(ConfigDataRow row) throws Exception {
        return AiJsonUtils.OBJECT_MAPPER.readValue(row.getDataJson(), new TypeReference<>() {
        });
    }

    public static String buildRowKey(Map<String, Object> data, List<String> keyFields) {
        return keyFields.stream()
                .map(k -> Objects.toString(data.get(k), ""))
                .collect(Collectors.joining("|"));
    }

    // ────────────── 发布路径（行级 upsert + 范围差集删除）──────────────

    /**
     * 行级 upsert：按「配置项 × 业务键（含范围维度）」定位已发布行。
     *
     * <ul>
     * <li>{@code existing != null}：原地更新字段值，<b>保留行 id</b>（行身份延续，非删建），
     * 并施加 {@code OPTIMISTIC_FORCE_INCREMENT} —— combined 原语义：即使内容与库中一致
     * 也强制版本递增，否则 Hibernate 脏检查会跳过 UPDATE，快照比对（并发冲突检测）将失效；</li>
     * <li>{@code existing == null}：插入新业务键行，版本从 1 起。</li>
     * </ul>
     */
    @Transactional
    public ConfigDataRow upsertPublished(String defCode, String scopeType, String scopeKey,
                                         String rowKey, String dataJson, ConfigDataRow existing) {
        ConfigRowIdentity.requireWritable(definitionService.findByCode(defCode));
        ConfigDataRow row = ObjectUtils.getIfNull(existing, ConfigDataRow::new);
        row.setDefCode(defCode);
        row.setScopeType(scopeType);
        row.setScopeKey(scopeKey);
        row.setRowKey(rowKey);
        row.setDataJson(dataJson);
        if (existing != null) {
            entityManager.lock(existing, LockModeType.OPTIMISTIC_FORCE_INCREMENT);
        }
        return dataRowRepository.save(row);
    }

    /**
     * 范围差集删除：删除「本次导入覆盖范围」内、未出现在导入数据中的旧 PUBLISHED 行
     * —— "范围内替换"业务语义的实现（glm 语义等价的 upsert 版）。
     *
     * <p>
     * 并发保护（无静默覆盖）：未出现在导入数据、但在本次导入之后被其他操作修改过的行
     * <b>不删除</b>，作为冲突候选返回给调用方落 issue —— 否则并发发布同范围时，
     * 后发者会静默删掉先发者刚写入的行（该行不在后发者的导入数据里，行级快照比对覆盖不到）。
     *
     * @param staged     本次导入涉及的暂存行（其 scopeKey 集合 = 覆盖范围，rowKey 集合 = 保留键）
     * @param importedAt 本次导入时刻（暂存行创建时间的最早值）；null 表示不做并发保护
     * @return 被并发保护而未删除的已发布行
     */
    @Transactional
    public List<ConfigDataRow> deleteRowsOutOfRange(String defCode, String scopeType,
                                                    List<ConfigStagingRow> staged,
                                                    LocalDateTime importedAt) {
        Map<String, Set<String>> keptKeysByScope = new HashMap<>();
        for (ConfigStagingRow sr : staged) {
            keptKeysByScope.computeIfAbsent(sr.getScopeKey(), k -> new HashSet<>()).add(sr.getRowKey());
        }

        List<ConfigDataRow> protectedRows = new ArrayList<>();
        for (Map.Entry<String, Set<String>> entry : keptKeysByScope.entrySet()) {
            for (ConfigDataRow row : dataRowRepository.findRowsInScope(defCode, scopeType, entry.getKey())) {
                if (entry.getValue().contains(row.getRowKey())) {
                    continue; // 出现在导入数据中：交给 upsert 更新，行 id 保留
                }
                if (importedAt != null && row.getUpdatedAt() != null
                        && !row.getUpdatedAt().isBefore(importedAt)) {
                    protectedRows.add(row);
                    continue;
                }
                dataRowRepository.delete(row);
            }
        }
        return CollectionUtils.isEmpty(protectedRows) ? List.of() : protectedRows;
    }
}
