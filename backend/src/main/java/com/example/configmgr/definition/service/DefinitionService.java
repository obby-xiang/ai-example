package com.example.configmgr.definition.service;

import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.ConflictException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.common.ResourceNotFoundException;
import com.example.configmgr.data.repo.ConfigDataRowRepository;
import com.example.configmgr.data.repo.ConfigStagingRowRepository;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import com.example.configmgr.definition.repo.ConfigDefinitionRepository;
import com.example.configmgr.definition.repo.ConfigFieldRepository;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.repo.TaskItemRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class DefinitionService {

    private final ConfigDefinitionRepository definitionRepository;
    private final ConfigFieldRepository fieldRepository;
    private final ConfigDataRowRepository dataRowRepository;
    private final ConfigStagingRowRepository stagingRowRepository;
    private final TaskItemRepository taskItemRepository;

    /**
     * 全部定义（稳定顺序：{@code sortOrder, code}）。
     *
     * <p>顺序是 AI 工具 {@code list_config_defs} 的稳定顺序口径（同一份库两次调用必须同序；
     * 模型据权威总数和层级分布核对完整目录）。
     */
    public List<ConfigDefinition> findAll() {
        return definitionRepository.findAllOrdered();
    }

    /**
     * 按层级筛选（<b>同一稳定顺序</b>：{@code sortOrder, code}；不再依赖数据库返回顺序）。
     */
    public List<ConfigDefinition> findByLevel(ConfigDefinition.ConfigLevel level) {
        return definitionRepository.findByLevelOrdered(level);
    }

    public ConfigDefinition findByCode(String code) {
        return definitionRepository.findByCode(code)
                .orElseThrow(() -> ResourceNotFoundException.of("Configuration definition", code));
    }

    /**
     * 新建定义（M1 收尾守卫④：编码重复 → 409 {@code DEFINITION_CODE_DUPLICATE}）。
     *
     * <p>原先唯一约束命中会抛 {@code DataIntegrityViolationException} → 落到全局处理器的 500 分支，
     * 报文里带原始 JDBC/SQL 片段（S5.b §6.2 实测）。现改为显式前置校验：
     * 409 + 机器可读码 + 友好文案（与 {@link #delete} 的 409 口径一致），不泄漏 SQL。
     * 种子播种路径先按业务 code 判重（{@code DataSeedRunner}），不受影响。
     */
    @Transactional
    public ConfigDefinition save(ConfigDefinition definition) {
        validateDefinitionIdentity(definition.getCode(), definition.getName());
        validateFields(definition);
        // 定义身份/字段结构先于任何仓库调用校验；这里只拦"已存在的编码"
        if (definition.getCode() != null && definitionRepository.findByCode(definition.getCode()).isPresent()) {
            throw new ConflictException(ErrorCodes.DEFINITION_CODE_DUPLICATE,
                    "Configuration definition code " + definition.getCode()
                            + " already exists (DEFINITION_CODE_DUPLICATE); use a different code or the update endpoint");
        }
        validateDependencies(definition);
        // Set defCode on all fields
        if (definition.getFields() != null) {
            for (int i = 0; i < definition.getFields().size(); i++) {
                ConfigField f = definition.getFields().get(i);
                f.setDefCode(definition.getCode());
                f.setSortOrder(i);
            }
        }
        ConfigDefinition saved = definitionRepository.save(definition);
        log.info("audit action=CREATE_DEFINITION object=def#{} summary=name={} level={} fields={} source=ui/api at={}",
                saved.getCode(), saved.getName(), saved.getLevel(), saved.getFields().size(), LocalDateTime.now());
        return saved;
    }

    /**
     * 删除定义（FR-1.4 / ADR-11b：被引用检查 + 级联策略 + 无主体操作流水）。
     *
     * <h2>被引用检查（命中即拒绝，409 + 机器可读码）</h2>
     * <ol>
     * <li>{@code DEFINITION_HAS_DATA}：已发布数据行（{@code config_data_rows}）非空 ——
     *     <b>不做级联删除</b>。已发布数据是业务事实，删除定义不得连带删除它（ADR-7 的"发布"语义：
     *     数据由导入/发布通路写入与清理）；要删定义须先移除数据。</li>
     * <li>{@code DEFINITION_REFERENCED}：仍被他定义的 REFERENCE 字段指向 —— 否则被引用方消失后，
     *     引用方的字段级校验/动态渲染会指向不存在的配置（FR-1.2 引用完整性）。</li>
     * <li>{@code DEFINITION_IN_ACTIVE_TASK}：被未终态任务（ACTIVE）选中 —— 该任务的
     *     检查/导入/发布作业仍会按 defCode 取定义，删掉即任务中途断裂。</li>
     * </ol>
     *
     * <h2>级联策略（放行的场景）</h2>
     * <ul>
     * <li>{@code config_fields}：随定义删除（{@code @OneToMany cascade=ALL, orphanRemoval}）。</li>
     * <li>{@code config_staging_rows}：清理该配置的未发布暂存行（导入中间态；定义已不存在，
     *     这些行再没有可发布的落点）。仅历史任务（终态）的暂存行可能残留到这一步。</li>
     * <li>{@code task_items}：<b>保留</b>——历史任务的任务条目是任务台账的一部分，删除会篡改
     *     已完成任务的内容；定义消失只让该条目失去可打开的定义详情，不影响任务自身的终态记录。</li>
     * </ul>
     *
     * @return 级联清理计数（供调用方回显与操作流水留痕）
     */
    @Transactional
    public DeleteResult delete(String code) {
        ConfigDefinition existing = findByCode(code);

        long publishedRows = dataRowRepository.countByDefCode(code);
        if (publishedRows > 0) {
            throw new ConflictException(ErrorCodes.DEFINITION_HAS_DATA,
                    "Configuration definition " + code + " has " + publishedRows
                            + " published rows and cannot be deleted; business data is not deleted by cascade");
        }

        List<ConfigField> referencing = fieldRepository.findByRefDefCode(code);
        if (CollectionUtils.isNotEmpty(referencing)) {
            String refs = referencing.stream()
                    .map(f -> f.getDefCode() + "." + f.getCode())
                    .distinct().sorted().collect(Collectors.joining(", "));
            throw new ConflictException(ErrorCodes.DEFINITION_REFERENCED,
                    "Configuration definition " + code + " is referenced by " + refs + "; remove those references first");
        }

        long activeTaskRefs = taskItemRepository.countByDefCodeAndTaskStatus(code, Task.TaskStatus.ACTIVE);
        if (activeTaskRefs > 0) {
            throw new ConflictException(ErrorCodes.DEFINITION_IN_ACTIVE_TASK,
                    "Configuration definition " + code + " is selected by " + activeTaskRefs
                            + " active tasks; finish or delete those tasks first");
        }

        long cascadedStagingRows = stagingRowRepository.countByDefCode(code);
        long cascadedFields = existing.getFields().size();
        String before = "name=" + existing.getName() + ",level=" + existing.getLevel()
                + ",fields=" + cascadedFields + ",stagingRows=" + cascadedStagingRows
                + ",publishedRows=0,referencedBy=0";

        stagingRowRepository.deleteByDefCode(code);
        definitionRepository.delete(existing); // fields 随 cascade=ALL + orphanRemoval 删除

        // FR-1.4「变更记录流水」本期形态：结构化日志行（动作/对象/前值摘要/来源/时间，无主体维度）。
        // AuditLog 表尚未落库，当前只写日志。
        log.info("audit action=DELETE_DEFINITION object=def#{} before={} source=ui/api at={}",
                code, before, LocalDateTime.now());

        return new DeleteResult(code, cascadedFields, cascadedStagingRows);
    }

    /**
     * 删除结果：级联清理计数（回显给调用方，同时作为操作流水的落点摘要）。
     */
    public record DeleteResult(String code, long cascadedFields, long cascadedStagingRows) {
    }

    /**
     * 更新定义（整份 fields 替换语义，S4.4b 缺陷 2 修复）。
     *
     * <p><b>为什么不能"清空集合 + 挂 id=null 的新实体"</b>：{@code config_fields} 上有唯一键
     * {@code (def_code, code)}（V1__schema.sql {@code uq_field_def_code}），而 Hibernate 的
     * 动作顺序是 <b>先 INSERT 后 DELETE</b> —— 旧行还没删，新行（同 def_code + 同 code）已经插入
     * → 唯一键冲突 500（实测报文见 docs/evidence/S44b-五页视图验证.md §7.1）。
     *
     * <p>故这里按<b>字段编码匹配合并</b>：命中同编码的旧行原地改属性（保留 id，不产生 INSERT），
     * 未命中的旧行随 {@code orphanRemoval} 删除，编码不在旧集里才插入。三者与"Hibernate 先插后删"
     * 均不冲突：保留项无 INSERT、删除项与新增项的编码互不相交。
     */
    @Transactional
    public ConfigDefinition update(String code, ConfigDefinition update) {
        validateDefinitionIdentity(code, update.getName());
        validateFields(update);
        ConfigDefinition existing = findByCode(code);
        existing.setName(update.getName());
        existing.setDescription(update.getDescription());
        existing.setLevel(update.getLevel());
        existing.setSortOrder(update.getSortOrder());
        existing.setDeps(update.getDeps());
        existing.setKeyword(update.getKeyword());

        // 校验依赖目标（字段结构已在入口前校验）。
        update.setCode(code);
        validateDependencies(update);

        mergeFields(existing, update.getFields());
        ConfigDefinition saved = definitionRepository.save(existing);
        log.info("audit action=UPDATE_DEFINITION object=def#{} summary=name={} level={} fields={}({}) source=ui/api at={}",
                code, existing.getName(), existing.getLevel(), existing.getFields().size(),
                existing.getFields().stream().map(ConfigField::getCode).toList(), LocalDateTime.now());
        return saved;
    }

    /**
     * 按字段编码合并字段集：同编码原地改属性（保留行 id，避免唯一键"先插后删"冲突）、
     * 旧集中未出现的编码随 orphanRemoval 删除、新编码才新建实体；sortOrder 一律按入参顺序重排。
     */
    private void mergeFields(ConfigDefinition existing, List<ConfigField> incoming) {
        Map<String, ConfigField> retained = new LinkedHashMap<>();
        for (ConfigField f : existing.getFields()) {
            retained.put(f.getCode(), f);
        }

        List<ConfigField> merged = new ArrayList<>();
        int order = 0;
        for (ConfigField src : CollectionUtils.emptyIfNull(incoming)) {
            ConfigField target = retained.remove(src.getCode());
            if (target == null) {
                target = new ConfigField();
                target.setCode(src.getCode());
            }
            target.setDefCode(existing.getCode());
            target.setLabel(src.getLabel());
            target.setFieldType(src.getFieldType());
            target.setRequired(src.isRequired());
            target.setKey(src.isKey());
            target.setOptionsJson(src.getOptionsJson());
            target.setRefDefCode(src.getRefDefCode());
            target.setRefFieldCode(src.getRefFieldCode());
            target.setSortOrder(order++);
            merged.add(target);
        }

        // retained 中剩余 = 入参里已移除的字段：从集合移除即被 orphanRemoval 删除
        existing.getFields().clear();
        existing.getFields().addAll(merged);
    }

    private void validateDefinitionIdentity(String code, String name) {
        if (StringUtils.isBlank(code)) {
            throw new CodedIllegalArgumentException(ErrorCodes.DEFINITION_CODE_EMPTY,
                    "Configuration definition code must not be blank");
        }
        if (StringUtils.isBlank(name)) {
            throw new CodedIllegalArgumentException(ErrorCodes.DEFINITION_NAME_EMPTY,
                    "Configuration definition name must not be blank");
        }
    }

    /**
     * 字段结构校验：定义编码/名称、字段编码/标签/类型、编码唯一、REFERENCE 字段必须声明引用目标。
     */
    private void validateFields(ConfigDefinition definition) {
        List<ConfigField> fields = definition.getFields();
        if (fields == null) {
            throw new CodedIllegalArgumentException(ErrorCodes.ILLEGAL_ARGUMENT,
                    "fields must not be null; use an empty list for an empty definition");
        }
        if (fields.isEmpty()) {
            return; // 允许空定义（后续再补字段）
        }
        Set<String> codes = new HashSet<>();
        for (ConfigField f : fields) {
            if (f == null) {
                throw new CodedIllegalArgumentException(ErrorCodes.ILLEGAL_ARGUMENT,
                        "fields must not contain null entries");
            }
            if (StringUtils.isBlank(f.getCode())) {
                throw new CodedIllegalArgumentException(ErrorCodes.DEFINITION_FIELD_CODE_EMPTY,
                        "Field code must not be blank");
            }
            if (!f.getCode().matches("[A-Za-z][A-Za-z0-9_]*")) {
                throw new CodedIllegalArgumentException(ErrorCodes.DEFINITION_FIELD_CODE_INVALID,
                        "Field code must start with a letter and contain only letters, digits, and underscores: "
                                + f.getCode());
            }
            if (StringUtils.isBlank(f.getLabel())) {
                throw new CodedIllegalArgumentException(ErrorCodes.DEFINITION_FIELD_LABEL_EMPTY,
                        "Field label must not be blank: " + f.getCode());
            }
            if (f.getFieldType() == null) {
                throw new CodedIllegalArgumentException(ErrorCodes.DEFINITION_FIELD_TYPE_EMPTY,
                        "Field type must not be blank: " + f.getCode());
            }
            if (!codes.add(f.getCode())) {
                throw new CodedIllegalArgumentException(ErrorCodes.DEFINITION_FIELD_CODE_DUPLICATE,
                        "Duplicate field code: " + f.getCode());
            }
            if (f.getFieldType() == ConfigField.FieldType.REFERENCE
                    && (f.getRefDefCode() == null || f.getRefFieldCode() == null)) {
                throw new CodedIllegalArgumentException(ErrorCodes.DEFINITION_FIELD_REFERENCE_INCOMPLETE,
                        "REFERENCE field [" + f.getCode() + "] must specify both a referenced definition and field");
            }
        }
    }

    private void validateDependencies(ConfigDefinition definition) {
        if (StringUtils.isNotBlank(definition.getDeps())
                && !definitionRepository.existsByCode(definition.getDeps())) {
            throw new CodedIllegalArgumentException(ErrorCodes.DEFINITION_DEPENDENCY_NOT_FOUND,
                    "Referenced configuration dependency does not exist: " + definition.getDeps());
        }
    }

    public long count() {
        return definitionRepository.count();
    }
}
