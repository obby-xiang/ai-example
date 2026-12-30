package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.ProtocolJson;
import com.example.configmgr.ai.slot.DefinitionCatalog;
import com.example.configmgr.ai.slot.SlotDefinition;
import com.example.configmgr.ai.slot.SlotDefinition.SlotField;
import com.example.configmgr.ai.slot.SlotDefinition.SlotOption;
import com.example.configmgr.data.entity.ConfigDataRow;
import com.example.configmgr.data.repo.ConfigDataRowRepository;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigDefinition.ConfigLevel;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.export.filter.ExportFilterConditionValidator;
import com.example.configmgr.export.filter.TaxUnitCatalog;
import com.example.configmgr.export.filter.TaxUnitOption;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

@Slf4j
@Component
public class CreateTaskReferenceResolver {

    public static final String FAILED_CODE = "CREATE_TASK_REFERENCE_RESOLUTION_FAILED";

    private static final Set<String> CONDITION_FIELD_KEYS = Set.of("fieldCode", "operator", "value", "defCode");

    private static final ObjectReader MODEL_ARGUMENTS_READER = ProtocolJson.READER
            .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .with(JsonNodeFactory.withExactBigDecimals(true));

    private final DefinitionCatalog catalog;

    private final DefinitionService definitionService;

    private final ConfigDataRowRepository dataRowRepository;

    private final TaxUnitCatalog taxUnitCatalog;

    private final ExportFilterConditionValidator exportFilterConditionValidator;

    public CreateTaskReferenceResolver(DefinitionCatalog catalog) {
        this(catalog, null, null, new TaxUnitCatalog());
    }

    public CreateTaskReferenceResolver(DefinitionCatalog catalog,
                                       DefinitionService definitionService, ConfigDataRowRepository dataRowRepository) {
        this(catalog, definitionService, dataRowRepository, new TaxUnitCatalog());
    }

    public CreateTaskReferenceResolver(DefinitionCatalog catalog,
                                       DefinitionService definitionService, ConfigDataRowRepository dataRowRepository,
                                       TaxUnitCatalog taxUnitCatalog) {
        this(catalog, definitionService, dataRowRepository, taxUnitCatalog, null);
    }

    @Autowired
    public CreateTaskReferenceResolver(DefinitionCatalog catalog, DefinitionService definitionService,
                                       ConfigDataRowRepository dataRowRepository, TaxUnitCatalog taxUnitCatalog,
                                       ExportFilterConditionValidator exportFilterConditionValidator) {
        this.catalog = catalog;
        this.definitionService = definitionService;
        this.dataRowRepository = dataRowRepository;
        this.taxUnitCatalog = taxUnitCatalog;
        this.exportFilterConditionValidator = exportFilterConditionValidator;
    }

    public Resolution resolve(String argumentsJson) {
        try {
            JsonNode parsed = MODEL_ARGUMENTS_READER.readTree(argumentsJson);
            if (!(parsed instanceof ObjectNode root)) {
                throw new IllegalArgumentException("create_task arguments must be a JSON object");
            }
            List<SlotDefinition> catalogEntries = this.catalog.list();
            if (catalogEntries == null) {
                throw new IllegalStateException("definition catalog returned null");
            }
            String originalConditions = root.path("conditions").isMissingNode() ? null : writeNode(root.get("conditions"));
            DefinitionResolution definitions = resolveDefinitions(root, catalogEntries);
            ConditionPrefill prefill = resolveOptionalConditions(root, definitions.definitions(), definitions.audits(),
                    originalConditions);
            return new Resolution(Status.RESOLVED, ProtocolJson.WRITER.writeValueAsString(root), null,
                    prefill.originalConditions(), prefill.discarded(), prefill.audits());
        } catch (Exception ex) {
            log.warn("could not resolve structured create_task references; creation remains blocked", ex);
            return new Resolution(Status.FAILED, argumentsJson, FAILED_CODE);
        }
    }

    private ConditionPrefill resolveOptionalConditions(ObjectNode root, List<SlotDefinition> definitions,
                                                       List<ResolutionAudit> audits, String original) {
        List<UnresolvedReference> invalid = new ArrayList<>();
        List<DiscardedCondition> discarded = new ArrayList<>();
        try {
            resolveFields(root, definitions, invalid);
        } catch (IllegalArgumentException ex) {
            clearConditions(root);
            return new ConditionPrefill(original,
                    List.of(new DiscardedCondition(-1, "CONDITIONS", "INVALID_STRUCTURE", original)), audits);
        }
        if (CollectionUtils.isNotEmpty(invalid)) {
            discarded.addAll(discardInvalidFields(root, invalid));
        }
        discarded.addAll(discardOutsideFixedSchema(root));
        deduplicateCanonicalFields(root);
        return new ConditionPrefill(discarded.isEmpty() && audits.isEmpty() ? null : original, discarded, audits);
    }

    /**
     * 解析和审计完成后，仅对 canonical fields 中 defCode/fieldCode/operator/value 完全等价的 entry
     * 保序去重，保留首次出现；不同条件语义的 entry 全部保留。
     */
    private void deduplicateCanonicalFields(ObjectNode root) {
        JsonNode conditions = root.get("conditions");
        JsonNode fields = conditions == null ? null : conditions.get("fields");
        if (!(fields instanceof ArrayNode array) || array.size() < 2) {
            return;
        }
        ArrayNode retained = newArrayNode();
        Set<ConditionIdentity> seen = new LinkedHashSet<>();
        for (JsonNode entry : array) {
            if (seen.add(ConditionIdentity.of(entry))) {
                retained.add(entry);
            }
        }
        if (retained.size() != array.size()) {
            ((ObjectNode) conditions).set("fields", retained);
        }
    }

    private record ConditionIdentity(String defCode, String fieldCode, String operator, JsonNode value) {
        private static ConditionIdentity of(JsonNode entry) {
            String defCode = entry.hasNonNull("defCode") ? entry.get("defCode").asText() : null;
            String fieldCode = entry.hasNonNull("fieldCode") ? entry.get("fieldCode").asText() : null;
            return new ConditionIdentity(defCode, fieldCode, entry.path("operator").asText(null),
                    entry.get("value"));
        }
    }

    /**
     * 创建阶段只做展示解析：固定 schema 之外的字段（含未选配置的专属字段）直接丢弃，不校验、不阻断。
     */
    private List<DiscardedCondition> discardOutsideFixedSchema(ObjectNode root) {
        if (this.exportFilterConditionValidator == null) {
            return List.of();
        }
        JsonNode conditions = root.get("conditions");
        JsonNode source = conditions == null ? null : conditions.get("fields");
        if (!(source instanceof ArrayNode array) || array.isEmpty()) {
            return List.of();
        }
        List<String> resolvedCodes = defCodes(root);
        Set<String> codes = Set.copyOf(resolvedCodes);
        Map<String, Set<String>> schemas = this.exportFilterConditionValidator.fixedSchemaFields(resolvedCodes);
        ArrayNode retained = newArrayNode();
        List<DiscardedCondition> discarded = new ArrayList<>();
        for (int index = 0; index < array.size(); index++) {
            JsonNode entry = array.get(index);
            String fieldCode = entry.path("fieldCode").asText("");
            String owner = entry.hasNonNull("defCode") ? entry.get("defCode").asText() : null;
            if (!isFixedSchemaField(codes, schemas, owner, fieldCode)) {
                discarded.add(new DiscardedCondition(index, "EXPORT_FILTER", "NOT_IN_FIXED_SCHEMA",
                        writeNode(entry)));
                continue;
            }
            retained.add(entry);
        }
        if (retained.isEmpty()) {
            clearConditions(root);
        } else {
            ((ObjectNode) conditions).set("fields", retained);
        }
        return discarded;
    }

    private static boolean isFixedSchemaField(Set<String> codes, Map<String, Set<String>> schemas, String owner,
                                              String fieldCode) {
        if (StringUtils.isBlank(fieldCode)) {
            return false;
        }
        if (owner != null) {
            return codes.contains(owner) && schemas.getOrDefault(owner, Set.of()).contains(fieldCode);
        }
        if (codes.isEmpty()) {
            return TaxUnitCatalog.COMMON_FIELD_CODE.equals(fieldCode);
        }
        return codes.stream().anyMatch(code -> schemas.getOrDefault(code, Set.of()).contains(fieldCode));
    }

    private List<DiscardedCondition> discardInvalidFields(ObjectNode root, List<UnresolvedReference> invalid) {
        JsonNode fields = root.path("conditions").get("fields");
        if (!(fields instanceof ArrayNode array)) {
            clearConditions(root);
            return List.of(new DiscardedCondition(-1, "CONDITIONS", "INVALID_STRUCTURE",
                    fields == null ? "null" : writeNode(fields)));
        }
        List<DiscardedCondition> discarded = new ArrayList<>();
        ArrayNode retained = newArrayNode();
        for (int index = 0; index < array.size(); index++) {
            int current = index;
            List<UnresolvedReference> issues = invalid.stream().filter(issue -> issue.fieldIndex() == current).toList();
            if (issues.isEmpty()) {
                retained.add(array.get(index));
                continue;
            }
            UnresolvedReference issue = issues.getFirst();
            if (issue.kind() == Kind.TAX_UNIT_VALUE && CollectionUtils.isNotEmpty(issue.resolvedValues())) {
                retained.add(array.get(index));
                discarded.add(new DiscardedCondition(index, issue.kind().name(), issue.reason().name(),
                        issue.reference()));
                continue;
            }
            if (issue.kind() == Kind.ENUM_VALUE && CollectionUtils.isNotEmpty(issue.resolvedValues())) {
                retained.add(array.get(index));
                discarded.add(new DiscardedCondition(index, issue.kind().name(), issue.reason().name(),
                        issue.reference()));
                continue;
            }
            discarded.add(new DiscardedCondition(index, issue.kind().name(), issue.reason().name(),
                    writeNode(array.get(index))));
        }
        if (retained.isEmpty()) {
            clearConditions(root);
        } else {
            ((ObjectNode) root.get("conditions")).set("fields", retained);
        }
        return discarded;
    }

    private void clearConditions(ObjectNode root) {
        root.set("conditions", ProtocolJson.newObjectNode());
    }

    private static List<String> defCodes(ObjectNode root) {
        List<String> codes = new ArrayList<>();
        root.path("defCodes").forEach(code -> codes.add(code.asText()));
        return codes;
    }

    private record ConditionPrefill(String originalConditions, List<DiscardedCondition> discarded,
                                    List<ResolutionAudit> audits) {
    }

    /**
     * 配置项引用只做解析：无法唯一识别的引用直接丢弃，由创建后的宿主选择卡让用户选择。
     */
    private DefinitionResolution resolveDefinitions(ObjectNode root, List<SlotDefinition> catalogEntries) {
        JsonNode references = root.get("defCodes");
        if (references == null || references.isNull()) {
            root.set("defCodes", newArrayNode());
            return new DefinitionResolution(List.of(), List.of());
        }
        if (!(references instanceof ArrayNode array)) {
            throw new IllegalArgumentException("defCodes must be an array");
        }
        List<SlotDefinition> resolved = new ArrayList<>();
        List<ResolutionAudit> audits = new ArrayList<>();
        JsonNode originalConditions = root.get("conditions");
        ArrayNode retained = newArrayNode();
        for (int index = 0; index < array.size(); index++) {
            JsonNode referenceNode = array.get(index);
            if (referenceNode.isNull()) {
                // 缺失/空白配置项引用表示“尚未指定”，不阻断创建。
                continue;
            }
            if (!referenceNode.isTextual()) {
                throw new IllegalArgumentException("defCodes entries must be strings");
            }
            String reference = referenceNode.asText();
            List<SlotDefinition> matches = matchDefinitions(index, reference, catalogEntries, audits);
            if (matches.size() == 1) {
                SlotDefinition match = matches.getFirst();
                retained.add(TextNode.valueOf(match.code()));
                resolved.add(match);
                continue;
            }
            if (matches.size() > 1) {
                auditAmbiguousDefinition(index, reference, matches, audits);
                continue;
            }
            auditUnresolvedDefinition(index, reference, audits);
        }
        root.set("defCodes", retained);
        applyInferredConditions(root, originalConditions, audits);
        return new DefinitionResolution(resolved, audits);
    }

    private List<SlotDefinition> matchDefinitions(int index, String reference, List<SlotDefinition> catalogEntries,
                                                  List<ResolutionAudit> audits) {
        List<SlotDefinition> matches = StringUtils.isBlank(reference) ? List.of()
                : catalogEntries.stream().filter(entry -> isDefinitionMatch(reference, entry)).toList();
        CompositeDefinition composite = matches.isEmpty() ? compositeDefinition(index, reference, catalogEntries) : null;
        if (composite != null) {
            if (composite.audit() != null) {
                audits.add(composite.audit());
            }
            return composite.matches();
        }
        return matches;
    }

    private void auditAmbiguousDefinition(int index, String reference, List<SlotDefinition> matches,
                                          List<ResolutionAudit> audits) {
        List<String> candidates = matches.stream().map(SlotDefinition::code).distinct().limit(20).toList();
        log.info("create_task definition reference is ambiguous; dropped and left to the selection card reference={} candidates={}",
                reference, candidates);
        audits.add(new ResolutionAudit(index, "DEFINITION", "AMBIGUOUS", reference, null, null));
    }

    private void auditUnresolvedDefinition(int index, String reference, List<ResolutionAudit> audits) {
        TaxUnitMatch taxUnit = taxUnitMatch(reference);
        if (taxUnit.exact().size() == 1) {
            audits.add(new ResolutionAudit(index, "TAX_UNIT_REFERENCE", "EXACT_TAX_UNIT", reference, null,
                    inferredTaxUnitCondition(taxUnit.exact().getFirst())));
        } else {
            // 未识别的配置项不阻断创建：丢弃该引用，由创建后的选择配置卡让用户选择。
            audits.add(new ResolutionAudit(index, "DEFINITION", "DROPPED_NOT_FOUND", reference, null, null));
        }
    }

    private CompositeDefinition compositeDefinition(int index, String reference, List<SlotDefinition> catalogEntries) {
        String candidate = StringUtils.trim(reference);
        List<SlotDefinition> matches = catalogEntries.stream()
                .filter(entry -> entry != null && StringUtils.isNotBlank(entry.name())
                        && candidate.length() > StringUtils.trim(entry.name()).length()
                        && candidate.endsWith(StringUtils.trim(entry.name())))
                .toList();
        if (matches.isEmpty()) {
            return null;
        }
        if (matches.size() > 1) {
            return new CompositeDefinition(matches, null);
        }
        SlotDefinition definition = matches.getFirst();
        String prefix = compositePrefix(candidate, List.of(definition));
        TaxUnitMatch taxUnit = taxUnitMatch(prefix);
        if (taxUnit.exact().isEmpty() && taxUnit.candidates().isEmpty()) {
            return null;
        }
        String reason = taxUnit.exact().size() == 1 ? "EXACT_TAX_UNIT"
                : taxUnit.reason() == Reason.AMBIGUOUS ? "TAX_UNIT_AMBIGUOUS" : "TAX_UNIT_NOT_FOUND";
        String condition = taxUnit.exact().size() == 1 ? inferredTaxUnitCondition(taxUnit.exact().getFirst()) : null;
        return new CompositeDefinition(matches,
                new ResolutionAudit(index, "DIRECTORY_COMPOSITE", reason, reference, definition.code(), condition));
    }

    private void applyInferredConditions(ObjectNode root, JsonNode originalConditions, List<ResolutionAudit> audits) {
        if (!isEmptyConditions(originalConditions)) {
            return;
        }
        List<ResolutionAudit> candidates = audits.stream().filter(audit -> audit.condition() != null).toList();
        Set<String> owners = candidates.stream().map(ResolutionAudit::resolvedDefCode).collect(Collectors.toSet());
        Set<String> conditions = candidates.stream().map(ResolutionAudit::condition).collect(Collectors.toSet());
        if (candidates.isEmpty() || owners.size() != 1 || conditions.size() != 1) {
            return;
        }
        ResolutionAudit selected = candidates.getFirst();
        try {
            root.set("conditions", MODEL_ARGUMENTS_READER.readTree(selected.condition()));
            audits.replaceAll(audit -> audit == selected ? selected.withApplied(true) : audit);
        } catch (Exception ex) {
            throw new IllegalStateException("Could not apply directory-driven condition prefill", ex);
        }
    }

    private static boolean isEmptyConditions(JsonNode conditions) {
        return conditions == null || conditions.isNull() || conditions.isObject() && conditions.isEmpty();
    }

    private String inferredTaxUnitCondition(TaxUnitOption unit) {
        ObjectNode conditions = ProtocolJson.newObjectNode();
        ArrayNode fields = conditions.putArray("fields");
        ObjectNode field = fields.addObject();
        field.put("fieldCode", TaxUnitCatalog.COMMON_FIELD_CODE);
        field.put("operator", "IN");
        field.putArray("value").add(unit.taxCalcCommunityCode());
        return writeNode(conditions);
    }

    private String compositePrefix(String reference, List<SlotDefinition> catalogEntries) {
        String candidate = StringUtils.trim(reference);
        String prefix = null;
        int longestName = -1;
        for (SlotDefinition entry : catalogEntries) {
            if (entry == null || StringUtils.isBlank(entry.name())) {
                continue;
            }
            String name = StringUtils.trim(entry.name());
            if (candidate.length() > name.length() && candidate.endsWith(name) && name.length() > longestName) {
                prefix = StringUtils.trim(Strings.CS.removeEnd(candidate, name));
                longestName = name.length();
            }
        }
        return prefix;
    }

    private record CompositeDefinition(List<SlotDefinition> matches, ResolutionAudit audit) {
    }

    private record DefinitionResolution(List<SlotDefinition> definitions, List<ResolutionAudit> audits) {
    }

    private static boolean isDefinitionMatch(String reference, SlotDefinition definition) {
        return definition != null && (Strings.CI.equals(normalizedDefinitionCode(reference),
                normalizedDefinitionCode(definition.code()))
                || Strings.CS.equals(StringUtils.trim(reference), StringUtils.trim(definition.name())));
    }

    private static String normalizedDefinitionCode(String code) {
        if (code == null) {
            return null;
        }
        return Normalizer.normalize(code, Normalizer.Form.NFKC);
    }

    private void resolveFields(ObjectNode root, List<SlotDefinition> definitions,
                               List<UnresolvedReference> unresolved) {
        JsonNode conditions = root.get("conditions");
        if (conditions == null || conditions.isNull()) {
            return;
        }
        if (!conditions.isObject()) {
            throw new IllegalArgumentException("conditions must be an object");
        }
        if (!conditions.isEmpty() && (conditions.size() != 1 || !conditions.has("fields"))) {
            throw new IllegalArgumentException("create_task conditions support only fields");
        }
        ArrayNode fieldArray = requireFieldArray(root, conditions.get("fields"));
        if (fieldArray == null) {
            return;
        }
        validateConditionShapes(fieldArray);
        defaultUnspecifiedFields(fieldArray);
        if (definitions.isEmpty()) {
            resolveFieldsWithoutDefinitions(fieldArray, unresolved);
            return;
        }
        for (int index = 0; index < fieldArray.size(); index++) {
            resolveFieldAt(fieldArray, index, conditions, definitions, unresolved);
        }
    }

    private ArrayNode requireFieldArray(ObjectNode root, JsonNode fields) {
        if (fields == null || fields.isNull()) {
            clearConditions(root);
            return null;
        }
        if (!(fields instanceof ArrayNode fieldArray)) {
            throw new IllegalArgumentException("conditions.fields must be an array");
        }
        if (fieldArray.isEmpty()) {
            clearConditions(root);
            return null;
        }
        return fieldArray;
    }

    private void resolveFieldsWithoutDefinitions(ArrayNode fieldArray, List<UnresolvedReference> unresolved) {
        for (int index = 0; index < fieldArray.size(); index++) {
            if (!(fieldArray.get(index) instanceof ObjectNode field)) {
                throw new IllegalArgumentException("conditions.fields entries must be objects");
            }
            if (isTaxUnitField(field) && !field.hasNonNull("defCode")) {
                resolveTaxUnitValues(field, index, unresolved);
                continue;
            }
            unresolved.add(unresolvedField(index, field.path("fieldCode").asText(), Reason.NO_UNIQUE_OWNER));
        }
    }

    private void resolveFieldAt(ArrayNode fieldArray, int index, JsonNode conditions,
                                List<SlotDefinition> definitions, List<UnresolvedReference> unresolved) {
        if (!(fieldArray.get(index) instanceof ObjectNode field)) {
            throw new IllegalArgumentException("conditions.fields entries must be objects");
        }
        SlotDefinition owner = resolveOwner(field, definitions, index, unresolved);
        if (owner == null && !isSharedTaxUnit(field, definitions)) {
            return;
        }
        if (isTaxUnitField(field)) {
            resolveTaxUnitValues(field, index, unresolved);
        } else {
            resolveField(field, owner, (ObjectNode) conditions, index, unresolved);
        }
    }

    /**
     * 条件项形状：operator 非空文本、value 为标量或标量数组、defCode 可选非空文本、未知键拒绝。
     * 任一条目不满足 ⇒ 整体按"解析失败"清空条件，不进入业务校验。
     */
    private static void validateConditionShapes(ArrayNode fields) {
        for (JsonNode node : fields) {
            if (!(node instanceof ObjectNode field)) {
                throw new IllegalArgumentException("conditions.fields entries must be objects");
            }
            JsonNode operator = field.get("operator");
            if (operator == null || !operator.isTextual() || StringUtils.isBlank(operator.asText())) {
                throw new IllegalArgumentException("condition operator must be a non-blank string");
            }
            JsonNode value = field.get("value");
            if (value == null || !isUsableConditionValue(value)) {
                throw new IllegalArgumentException("condition value must be a scalar or an array of scalars");
            }
            JsonNode defCode = field.get("defCode");
            if (defCode != null && !defCode.isNull()
                    && (!defCode.isTextual() || StringUtils.isBlank(defCode.asText()))) {
                throw new IllegalArgumentException("condition defCode must be a non-blank string");
            }
            Iterator<String> names = field.fieldNames();
            while (names.hasNext()) {
                if (!CONDITION_FIELD_KEYS.contains(names.next())) {
                    throw new IllegalArgumentException("conditions support only fieldCode/operator/value/defCode");
                }
            }
        }
    }

    private static boolean isUsableConditionValue(JsonNode value) {
        if (value.isNull() || value.isTextual() || value.isNumber() || value.isBoolean()) {
            return true;
        }
        if (!value.isArray()) {
            return false;
        }
        for (JsonNode element : value) {
            if (!(element.isTextual() || element.isNumber() || element.isBoolean())) {
                return false;
            }
        }
        return true;
    }

    /**
     * 未提供字段（缺键、空白文本或显式 {@code null}）的条件项统一归入公共计税单元；
     * 指定配置的专属条件仍按 defCode 归属。
     */
    private static void defaultUnspecifiedFields(ArrayNode fields) {
        for (JsonNode node : fields) {
            ObjectNode field = (ObjectNode) node;
            JsonNode fieldCode = field.get("fieldCode");
            if (fieldCode == null || fieldCode.isNull()
                    || fieldCode.isTextual() && StringUtils.isBlank(fieldCode.asText())) {
                field.put("fieldCode", TaxUnitCatalog.COMMON_FIELD_CODE);
            }
        }
    }

    private SlotDefinition resolveOwner(ObjectNode field, List<SlotDefinition> definitions, int fieldIndex,
                                        List<UnresolvedReference> unresolved) {
        JsonNode rawOwner = field.get("defCode");
        JsonNode ownerNode = rawOwner != null && rawOwner.isNull() ? null : rawOwner;
        if (definitions.size() == 1 && ownerNode == null) {
            return definitions.getFirst();
        }
        if (ownerNode == null && isTaxUnitField(field)) {
            return null;
        }
        if (ownerNode == null) {
            unresolved.add(unresolvedField(fieldIndex, null, Reason.NO_UNIQUE_OWNER));
            return null;
        }
        if (!ownerNode.isTextual() || StringUtils.isBlank(ownerNode.asText())) {
            throw new IllegalArgumentException("condition defCode must be a non-blank string");
        }
        List<SlotDefinition> matches = definitions.stream()
                .filter(definition -> isDefinitionMatch(ownerNode.asText(), definition)).toList();
        if (matches.size() != 1) {
            unresolved.add(unresolved(Kind.DEFINITION, fieldIndex, fieldIndex, ownerNode.asText(), List.of(),
                    matchReason(ownerNode.asText(), matches.size())));
            return null;
        }
        field.put("defCode", matches.getFirst().code());
        return matches.getFirst();
    }

    private static boolean isTaxUnitField(ObjectNode field) {
        return field.path("fieldCode").isTextual()
                && TaxUnitCatalog.COMMON_FIELD_CODE.equals(field.path("fieldCode").asText());
    }

    private static boolean isSharedTaxUnit(ObjectNode field, List<SlotDefinition> definitions) {
        return definitions.size() > 1 && isTaxUnitField(field) && !field.hasNonNull("defCode");
    }

    private void resolveTaxUnitValues(ObjectNode field, int fieldIndex, List<UnresolvedReference> unresolved) {
        String operator = field.path("operator").asText();
        JsonNode source = field.get("value");
        ArrayNode values = taxUnitValues(operator, source);
        String original = source == null ? "null" : writeNode(source);
        boolean isArray = "IN".equals(operator);
        List<String> resolved = new ArrayList<>();
        List<String> candidates = List.of();
        Reason reason = null;
        for (JsonNode value : values) {
            if (!value.isTextual()) {
                throw new IllegalArgumentException("Tax unit references must be strings");
            }
            TaxUnitMatch match = taxUnitMatch(value.asText());
            if (match.exact().size() == 1) {
                resolved.add(match.exact().getFirst().taxCalcCommunityCode());
                continue;
            }
            if (reason == null) {
                candidates = match.candidates().stream().limit(20)
                        .map(TaxUnitOption::taxCalcCommunityCode).toList();
                reason = match.reason();
            }
        }
        List<String> distinctResolved = resolved.stream().distinct().toList();
        if (reason != null) {
            unresolved.add(new UnresolvedReference(Kind.TAX_UNIT_VALUE, 0, fieldIndex, original, candidates,
                    reason, isArray, distinctResolved));
        }
        if (CollectionUtils.isEmpty(distinctResolved)) {
            return;
        }
        ArrayNode canonical = newArrayNode();
        distinctResolved.forEach(canonical::add);
        field.put("operator", "IN");
        field.set("value", canonical);
    }

    private ArrayNode taxUnitValues(String operator, JsonNode source) {
        if ("EQ".equals(operator) && source != null && source.isTextual()) {
            return newArrayNode().add(source.asText());
        }
        if ("IN".equals(operator) && source instanceof ArrayNode values) {
            return values;
        }
        throw new IllegalArgumentException("Tax unit references must use EQ text or an IN string array");
    }

    private TaxUnitMatch taxUnitMatch(String rawReference) {
        String reference = StringUtils.trim(rawReference);
        if (StringUtils.isBlank(reference)) {
            return new TaxUnitMatch(List.of(), List.of(), Reason.BLANK);
        }
        List<TaxUnitOption> exact = this.taxUnitCatalog.enabledUnits().stream()
                .filter(unit -> isExactTaxUnit(reference, unit)).toList();
        if (exact.size() == 1) {
            return new TaxUnitMatch(exact, exact, null);
        }
        if (CollectionUtils.isNotEmpty(exact)) {
            return new TaxUnitMatch(exact, exact, Reason.AMBIGUOUS);
        }
        String lower = StringUtils.lowerCase(reference, Locale.ROOT);
        List<TaxUnitOption> candidates = this.taxUnitCatalog.enabledUnits().stream()
                .filter(unit -> Strings.CS.contains(StringUtils.lowerCase(unit.taxCalcCommunityCode(), Locale.ROOT), lower)
                        || Strings.CS.contains(StringUtils.lowerCase(unit.taxCalcCommunityName(), Locale.ROOT), lower)
                        || Strings.CS.contains(unit.taxCalcCommunityNameAlias(), reference)).toList();
        Reason reason = candidates.size() > 1 ? Reason.AMBIGUOUS : Reason.NOT_FOUND;
        return new TaxUnitMatch(List.of(), candidates, reason);
    }

    private static boolean isExactTaxUnit(String reference, TaxUnitOption unit) {
        return reference.equals(unit.taxCalcCommunityCode()) || reference.equals(unit.taxCalcCommunityName())
                || reference.equals(unit.taxCalcCommunityNameAlias());
    }

    private record TaxUnitMatch(List<TaxUnitOption> exact, List<TaxUnitOption> candidates, Reason reason) {
    }

    private void resolveField(ObjectNode field, SlotDefinition definition, ObjectNode conditions, int fieldIndex,
                              List<UnresolvedReference> unresolved) {
        JsonNode referenceNode = field.get("fieldCode");
        if (referenceNode == null || !referenceNode.isTextual()) {
            throw new IllegalArgumentException("fieldCode must be a string");
        }
        String reference = referenceNode.asText();
        List<SlotField> matches = StringUtils.isBlank(reference) ? List.of()
                : definition.fields().stream().filter(candidate -> isFieldMatch(reference, candidate)).toList();
        if (matches.size() != 1) {
            unresolved.add(unresolvedField(fieldIndex, reference, matchReason(reference, matches.size())));
            return;
        }
        SlotField match = matches.getFirst();
        field.put("fieldCode", match.code());
        resolveValue(field, definition, match, conditions, fieldIndex, unresolved);
    }

    private void resolveValue(ObjectNode field, SlotDefinition owner, SlotField fieldDefinition,
                              ObjectNode conditions, int fieldIndex, List<UnresolvedReference> unresolved) {
        if (CollectionUtils.isNotEmpty(fieldDefinition.optionValues())) {
            resolveEnumValue(field, fieldDefinition, fieldIndex, unresolved);
            return;
        }
        if (fieldDefinition.isKey()) {
            resolvePrimaryKeyValue(field, owner, conditions);
        }
    }

    private void resolvePrimaryKeyValue(ObjectNode field, SlotDefinition definition, ObjectNode conditions) {
        if (this.definitionService == null || this.dataRowRepository == null
                || !canResolvePrimaryKeyValue(field, definition)) {
            return;
        }
        ConfigDefinition authoritative = this.definitionService.findByCode(definition.code());
        if (authoritative == null || authoritative.getLevel() == null) {
            return;
        }
        ConfigLevel level = authoritative.getLevel();
        if (level != ConfigLevel.GLOBAL) {
            return;
        }
        String original = field.path("value").asText();
        Optional<ConfigDataRow> exact = this.dataRowRepository.findRow(definition.code(), level.name(), null,
                original);
        if (exact.isPresent()) {
            field.put("value", authoritativeRowKey(exact.get()));
            return;
        }
        Set<String> candidates = new LinkedHashSet<>();
        candidates.add(StringUtils.upperCase(original, Locale.ROOT));
        candidates.add(StringUtils.lowerCase(original, Locale.ROOT));
        candidates.remove(original);
        LinkedHashSet<String> matchedRowKeys = new LinkedHashSet<>();
        for (String candidate : candidates) {
            Optional<ConfigDataRow> row = this.dataRowRepository.findRow(definition.code(), level.name(), null,
                    candidate);
            if (row.isPresent()) {
                matchedRowKeys.add(authoritativeRowKey(row.get()));
            }
        }
        if (matchedRowKeys.size() == 1) {
            field.put("value", matchedRowKeys.getFirst());
        }
    }

    private boolean canResolvePrimaryKeyValue(ObjectNode field, SlotDefinition definition) {
        JsonNode value = field.get("value");
        return value != null && value.isTextual() && "EQ".equals(field.path("operator").asText())
                && definition.keyFields().size() == 1 && this.definitionService != null && this.dataRowRepository != null;
    }

    private static String authoritativeRowKey(ConfigDataRow row) {
        if (row.getRowKey() == null) {
            throw new IllegalStateException("primary key row has no authoritative rowKey");
        }
        return row.getRowKey();
    }

    private static boolean isFieldMatch(String reference, SlotField field) {
        return field != null && (Strings.CI.equals(reference, field.code())
                || Strings.CS.equals(StringUtils.trim(reference), StringUtils.trim(field.label())));
    }

    private void resolveEnumValue(ObjectNode field, SlotField definition, int fieldIndex,
                                  List<UnresolvedReference> unresolved) {
        if (definition.optionValues().isEmpty()) {
            return;
        }
        JsonNode value = field.get("value");
        if (value == null || value.isNull()) {
            return;
        }
        if (value.isArray() && "IN".equals(field.path("operator").asText())) {
            resolveEnumArray(field, (ArrayNode) value, definition, fieldIndex, unresolved);
            return;
        }
        resolveScalarEnum(field, value.asText(), definition, fieldIndex, unresolved);
    }

    private void resolveScalarEnum(ObjectNode field, String reference, SlotField definition, int fieldIndex,
                                   List<UnresolvedReference> unresolved) {
        List<String> matches = optionMatches(reference, definition.options());
        if (matches.size() == 1) {
            field.put("value", matches.getFirst());
            return;
        }
        if (!isUnresolvedOption(definition, matches)) {
            return;
        }
        unresolved.add(unresolved(Kind.ENUM_VALUE, 0, fieldIndex, reference, definition.optionValues(),
                matchReason(reference, matches.size())));
    }

    private void resolveEnumArray(ObjectNode field, ArrayNode values, SlotField definition, int fieldIndex,
                                  List<UnresolvedReference> unresolved) {
        String original = writeNode(values);
        List<String> kept = new ArrayList<>();
        Reason reason = null;
        for (JsonNode value : values) {
            if (!value.isTextual()) {
                throw new IllegalArgumentException("IN enum values must be strings");
            }
            String text = value.asText();
            List<String> matches = optionMatches(text, definition.options());
            if (matches.size() == 1) {
                kept.add(matches.getFirst());
            } else if (isUnresolvedOption(definition, matches)) {
                if (reason == null) {
                    reason = matchReason(text, matches.size());
                }
            } else {
                kept.add(text);
            }
        }
        List<String> distinctKept = kept.stream().distinct().toList();
        if (reason != null) {
            unresolved.add(new UnresolvedReference(Kind.ENUM_VALUE, 0, fieldIndex, original,
                    definition.optionValues(), reason, true, distinctKept));
        }
        if (CollectionUtils.isEmpty(distinctKept)) {
            return;
        }
        ArrayNode canonical = newArrayNode();
        distinctKept.forEach(canonical::add);
        field.set("value", canonical);
    }

    private static boolean isUnresolvedOption(SlotField definition, List<String> matches) {
        return matches.size() > 1 || !definition.openText();
    }

    private static List<String> optionMatches(String reference, List<SlotOption> options) {
        List<String> exact = options.stream()
                .filter(option -> Strings.CS.equals(reference, option.value())
                        || Strings.CS.equals(reference, option.label()))
                .map(SlotOption::value).distinct().toList();
        if (CollectionUtils.isNotEmpty(exact)) {
            return exact;
        }
        return options.stream()
                .filter(option -> Strings.CI.equals(reference, option.value())
                        || Strings.CI.equals(reference, option.label()))
                .map(SlotOption::value).distinct().toList();
    }

    private static Reason matchReason(String reference, int matchCount) {
        if (StringUtils.isBlank(reference)) {
            return Reason.BLANK;
        }
        return matchCount > 1 ? Reason.AMBIGUOUS : Reason.NOT_FOUND;
    }

    private static UnresolvedReference unresolvedField(int fieldIndex, String reference, Reason reason) {
        return unresolved(Kind.FIELD, 0, fieldIndex, reference, List.of(), reason);
    }

    private static UnresolvedReference unresolved(Kind kind, int definitionIndex, int fieldIndex, String reference,
                                                  List<String> options, Reason reason) {
        return new UnresolvedReference(kind, definitionIndex, fieldIndex, reference, options, reason, false, List.of());
    }

    public enum Status {
        RESOLVED,
        FAILED
    }

    public enum Kind {
        DEFINITION,
        FIELD,
        ENUM_VALUE,
        TAX_UNIT_VALUE
    }

    public record Resolution(Status status, String canonicalArguments, String failureCode, String originalConditions,
                             List<DiscardedCondition> discardedConditions, List<ResolutionAudit> resolutionAudits) {
        public Resolution(Status status, String canonicalArguments, String failureCode) {
            this(status, canonicalArguments, failureCode, null, List.of(), List.of());
        }

        public Resolution {
            discardedConditions = List.copyOf(CollectionUtils.emptyIfNull(discardedConditions));
            resolutionAudits = List.copyOf(CollectionUtils.emptyIfNull(resolutionAudits));
        }

        public boolean hasDroppedConditions() {
            return CollectionUtils.isNotEmpty(this.discardedConditions);
        }
    }

    public record ResolutionAudit(int fieldIndex, String kind, String reason, String originalReference,
                                  String resolvedDefCode, String condition, boolean applied) {
        public ResolutionAudit(int fieldIndex, String kind, String reason, String originalReference,
                               String resolvedDefCode, String condition) {
            this(fieldIndex, kind, reason, originalReference, resolvedDefCode, condition, false);
        }

        private ResolutionAudit withApplied(boolean applied) {
            return new ResolutionAudit(this.fieldIndex, this.kind, this.reason, this.originalReference,
                    this.resolvedDefCode, this.condition, applied);
        }
    }

    public record DiscardedCondition(int fieldIndex, String kind, String reason, String originalCondition) {
    }

    public enum Reason {
        NOT_FOUND,
        AMBIGUOUS,
        BLANK,
        NO_UNIQUE_OWNER
    }

    public record UnresolvedReference(Kind kind, int definitionIndex, int fieldIndex, String reference,
                                      List<String> options, Reason reason, boolean isArray,
                                      List<String> resolvedValues) {
        public UnresolvedReference(Kind kind, int definitionIndex, int fieldIndex, String reference,
                                   List<String> options) {
            this(kind, definitionIndex, fieldIndex, reference, options, Reason.NOT_FOUND, false, List.of());
        }

        public UnresolvedReference {
            options = List.copyOf(CollectionUtils.emptyIfNull(options));
            resolvedValues = List.copyOf(CollectionUtils.emptyIfNull(resolvedValues));
        }
    }

    private static ArrayNode newArrayNode() {
        return ProtocolJson.newObjectNode().arrayNode();
    }

    private static String writeNode(JsonNode node) {
        try {
            return ProtocolJson.WRITER.writeValueAsString(node);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize create_task arguments", ex);
        }
    }
}
