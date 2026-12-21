package com.example.configmgr.data.service;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.common.BlankText;
import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.ManagedEntityReleaser;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.common.ResourceNotFoundException;
import com.example.configmgr.data.entity.ConfigDataRow;
import com.example.configmgr.data.repo.ConfigDataRowRepository;
import com.example.configmgr.data.repo.ConfigStagingRowRepository;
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
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;

@Slf4j
@Service
@RequiredArgsConstructor
public class ConfigDataService {

    private static final int REPLACE_PAGE_SIZE = 200;

    @PersistenceContext
    private EntityManager entityManager;

    private final ConfigDataRowRepository dataRowRepository;
    private final DefinitionService definitionService;
    private final ConfigStagingRowRepository stagingRowRepository;
    private final ManagedEntityReleaser entityReleaser;

    /**
     * 带查询条件的分页列表。
     *
     * <p>口径与导出作业（{@link com.example.configmgr.job.service.ExportJobRunner}）<b>同源</b>：
     * 都走 {@link ConditionEvaluator} 逐行求值，故"翻页看到的行"与"导出的行"不会打架。
     *
     * <p>注意口径细节：有条件时按该配置的<b>全部已发布行</b>过滤（仅按 scopeKey 收窄，
     * 不再按 scopeType 收窄）；无条件时仍走 DB 分页并按 scopeType + scopeKey 收窄。
     */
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
            log.warn("Invalid condition JSON", e);
            throw new CodedIllegalArgumentException(ErrorCodes.CONDITION_JSON_INVALID, "Invalid condition JSON", e);
        }
        ConditionEvaluator.validate(cond);
        return cond;
    }

    /**
     * 逐行求值：范围键收窄 + {@link ConditionEvaluator} 字段级条件（AND）。
     */
    private List<ConfigDataRow> filterRows(String defCode, String scopeKey, QueryCondition cond,
                                           Map<String, ConfigField.FieldType> fieldTypes) {
        return dataRowRepository.findByDefCodeOrderByRowKey(defCode).stream()
                .filter(r -> StringUtils.isBlank(scopeKey) || Objects.equals(scopeKey, r.getScopeKey()))
                .filter(r -> {
                    Map<String, Object> data;
                    try {
                        data = AiJsonUtils.OBJECT_MAPPER.readValue(r.getDataJson(), new TypeReference<>() {
                        });
                    } catch (Exception e) {
                        log.warn("Stored row JSON is invalid; excluding row", e);
                        return false;
                    }
                    if (data == null) {
                        log.warn("Stored row JSON is literal null; excluding row defCode={} rowKey={}",
                                defCode, r.getRowKey());
                        return false;
                    }
                    // 求值异常（如未登记的操作符）必须冒泡 → 400，不能被"行级兜底"吞成 0 行
                    return ConditionEvaluator.isMatched(data, cond, fieldTypes);
                })
                .toList();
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
            log.warn("Definition not found for field types; using empty map", e);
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
        return StringUtils.join(keyFields.stream()
                .map(k -> Objects.toString(data.get(k), ""))
                .toList(), "|");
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
     * <b>不删除</b>，逐页立即交给调用方落 issue —— 否则并发发布同范围时，
     * 后发者会静默删掉先发者刚写入的行（该行不在后发者的导入数据里，行级快照比对覆盖不到）。
     *
     * @param taskId                本轮暂存所属任务（暂存行即覆盖范围与保留键的唯一事实源）
     * @param importedAt            预检暂存时间（本轮暂存行创建时间的最早值）；范围删除的并发保护起点随之前移；
     *                              null 表示不做并发保护
     * @param protectedRowConsumer  每页发现并发保护行时即时消费，不跨分页累积 List
     * @return 被并发保护而未删除的行数
     */
    @Transactional
    public int deleteRowsOutOfRange(String defCode, String scopeType, Long taskId, LocalDateTime importedAt,
                                    Consumer<ConfigDataRow> protectedRowConsumer) {
        if (taskId == null) {
            return 0;
        }
        int conflicts = 0;
        int scopePage = 0;
        while (true) {
            Page<String> scopes = stagingRowRepository.findDistinctScopeKeysPaged(taskId, defCode,
                    PageRequest.of(scopePage++, REPLACE_PAGE_SIZE));
            if (scopes.isEmpty()) {
                break;
            }
            for (String scopeKey : scopes.getContent()) {
                conflicts += consumeProtectedRows(defCode, scopeType, scopeKey, taskId, importedAt,
                        protectedRowConsumer);
                dataRowRepository.deleteRangeExcludingStaged(defCode, scopeType, scopeKey, taskId, importedAt);
            }
            if (scopes.getContent().size() < REPLACE_PAGE_SIZE) {
                break;
            }
        }
        return conflicts;
    }

    private int consumeProtectedRows(String defCode, String scopeType, String scopeKey, Long taskId,
                                     LocalDateTime importedAt, Consumer<ConfigDataRow> protectedRowConsumer) {
        if (importedAt == null) {
            return 0;
        }
        int conflicts = 0;
        long afterId = 0L;
        while (true) {
            List<ConfigDataRow> page = dataRowRepository.findProtectedRowsAfterId(defCode, scopeType, scopeKey,
                    taskId, importedAt, afterId, PageRequest.of(0, REPLACE_PAGE_SIZE));
            if (CollectionUtils.isEmpty(page)) {
                return conflicts;
            }
            for (ConfigDataRow row : page) {
                protectedRowConsumer.accept(row);
                conflicts++;
            }
            afterId = page.getLast().getId();
            entityReleaser.detachAll(page);
        }
    }
}
