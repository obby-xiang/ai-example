package com.example.configmgr.ai.gate;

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
import com.fasterxml.jackson.databind.JsonNode;
import com.example.configmgr.ai.config.AiJsonUtils;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

@Slf4j
@Component
public class CreateTaskReferenceResolver {

    public static final String UNRESOLVED_CODE = "CREATE_TASK_REFERENCES_UNRESOLVED";

    public static final String FAILED_CODE = "CREATE_TASK_REFERENCE_RESOLUTION_FAILED";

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
            JsonNode parsed = AiJsonUtils.OBJECT_MAPPER.readTree(argumentsJson);
            if (!(parsed instanceof ObjectNode root)) {
                throw new IllegalArgumentException("create_task arguments must be a JSON object");
            }
            List<SlotDefinition> catalogEntries = this.catalog.list();
            if (catalogEntries == null) {
                throw new IllegalStateException("definition catalog returned null");
            }
            List<UnresolvedReference> unresolved = new ArrayList<>();
            String originalConditions = root.path("conditions").isMissingNode() ? null : root.get("conditions").toString();
            DefinitionResolution definitions = resolveDefinitions(root, catalogEntries, unresolved);
            if (!unresolved.isEmpty()) {
                return new Resolution(Status.UNRESOLVED, argumentsJson, unresolved, UNRESOLVED_CODE);
            }
            ConditionPrefill prefill = resolveOptionalConditions(root, definitions.definitions(), definitions.audits(),
                    originalConditions);
            return new Resolution(Status.RESOLVED, AiJsonUtils.OBJECT_MAPPER.writeValueAsString(root), List.of(), null,
                    prefill.originalConditions(), prefill.discarded(), prefill.audits());
        } catch (Exception ex) {
            log.warn("could not resolve structured create_task references; creation remains blocked", ex);
            return new Resolution(Status.FAILED, argumentsJson, List.of(), FAILED_CODE);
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
        if (!invalid.isEmpty()) {
            discarded.addAll(discardInvalidFields(root, invalid));
        }
        if (this.exportFilterConditionValidator != null && !root.path("conditions").isEmpty()
                && !defCodes(root).isEmpty()) {
            try {
                this.exportFilterConditionValidator.normalizeCreateConditions(defCodes(root), root.get("conditions"));
            } catch (IllegalArgumentException ex) {
                String candidate = root.get("conditions").toString();
                clearConditions(root);
                discarded.add(new DiscardedCondition(-1, "EXPORT_FILTER", "INVALID_PREFILL", candidate));
            }
        }
        return new ConditionPrefill(discarded.isEmpty() && audits.isEmpty() ? null : original, discarded, audits);
    }

    private List<DiscardedCondition> discardInvalidFields(ObjectNode root, List<UnresolvedReference> invalid) {
        JsonNode fields = root.path("conditions").get("fields");
        if (!(fields instanceof ArrayNode array)) {
            clearConditions(root);
            return List.of(new DiscardedCondition(-1, "CONDITIONS", "INVALID_STRUCTURE", fields.toString()));
        }
        List<DiscardedCondition> discarded = new ArrayList<>();
        ArrayNode retained = AiJsonUtils.OBJECT_MAPPER.getNodeFactory().arrayNode();
        for (int index = 0; index < array.size(); index++) {
            int current = index;
            List<UnresolvedReference> issues = invalid.stream().filter(issue -> issue.fieldIndex() == current).toList();
            if (issues.isEmpty()) {
                retained.add(array.get(index));
                continue;
            }
            UnresolvedReference issue = issues.getFirst();
            discarded.add(new DiscardedCondition(index, issue.kind().name(), issue.reason().name(),
                    array.get(index).toString()));
        }
        if (retained.isEmpty()) {
            clearConditions(root);
        } else {
            ((ObjectNode) root.get("conditions")).set("fields", retained);
        }
        return discarded;
    }

    private void clearConditions(ObjectNode root) {
        root.set("conditions", AiJsonUtils.OBJECT_MAPPER.getNodeFactory().objectNode());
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
     * 引用未决纠正中的 EXPORT 必须显式给出条件对象，且不得用空对象或空 fields 清空条件。
     */
    public boolean hasEmptyConditions(String argumentsJson) {
        try {
            JsonNode root = AiJsonUtils.OBJECT_MAPPER.readTree(argumentsJson);
            if (!"EXPORT".equalsIgnoreCase(root.path("type").asText())) {
                return false;
            }
            JsonNode conditions = root.get("conditions");
            if (conditions == null || conditions.isNull()) {
                return true;
            }
            if (!conditions.isObject()) {
                return false;
            }
            if (conditions.isEmpty()) {
                return true;
            }
            JsonNode fields = conditions.get("fields");
            return fields != null && fields.isArray() && fields.isEmpty();
        } catch (Exception ex) {
            return false;
        }
    }

    private DefinitionResolution resolveDefinitions(ObjectNode root, List<SlotDefinition> catalogEntries,
                                                    List<UnresolvedReference> unresolved) {
        JsonNode references = root.get("defCodes");
        if (references == null || references.isNull()) {
            root.set("defCodes", AiJsonUtils.OBJECT_MAPPER.getNodeFactory().arrayNode());
            return new DefinitionResolution(List.of(), List.of());
        }
        if (!(references instanceof ArrayNode array)) {
            throw new IllegalArgumentException("defCodes must be an array");
        }
        List<SlotDefinition> resolved = new ArrayList<>();
        List<ResolutionAudit> audits = new ArrayList<>();
        JsonNode originalConditions = root.get("conditions");
        ArrayNode retained = AiJsonUtils.OBJECT_MAPPER.getNodeFactory().arrayNode();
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
            List<SlotDefinition> matches = StringUtils.isBlank(reference) ? List.of()
                    : catalogEntries.stream().filter(entry -> isDefinitionMatch(reference, entry)).toList();
            CompositeDefinition composite = matches.isEmpty() ? compositeDefinition(index, reference, catalogEntries) : null;
            if (composite != null) {
                matches = composite.matches();
                if (composite.audit() != null) {
                    audits.add(composite.audit());
                }
            }
            if (matches.size() == 1) {
                SlotDefinition match = matches.getFirst();
                retained.add(AiJsonUtils.OBJECT_MAPPER.getNodeFactory().textNode(match.code()));
                resolved.add(match);
                continue;
            }
            if (matches.size() > 1) {
                retained.add(referenceNode);
                List<String> candidates = matches.stream().map(SlotDefinition::code).distinct().limit(20).toList();
                unresolved.add(unresolved(Kind.DEFINITION, index, -1, reference, candidates,
                        matchReason(reference, matches.size())));
                continue;
            }
            if (looksLikeCompositeReference(reference, catalogEntries)) {
                retained.add(referenceNode);
                unresolved.add(unresolved(Kind.DEFINITION, index, -1, reference, List.of(), Reason.NOT_FOUND));
                continue;
            }
            TaxUnitMatch taxUnit = taxUnitMatch(reference);
            if (taxUnit.exact().size() == 1) {
                audits.add(new ResolutionAudit(index, "TAX_UNIT_REFERENCE", "EXACT_TAX_UNIT", reference, null,
                        inferredTaxUnitCondition(taxUnit.exact().getFirst())));
            } else {
                // 未识别的配置项不阻断创建：丢弃该引用，由创建后的选择配置卡让用户选择。
                audits.add(new ResolutionAudit(index, "DEFINITION", "DROPPED_NOT_FOUND", reference, null, null));
            }
        }
        root.set("defCodes", retained);
        applyInferredConditions(root, originalConditions, audits);
        return new DefinitionResolution(resolved, audits);
    }

    private CompositeDefinition compositeDefinition(int index, String reference, List<SlotDefinition> catalogEntries) {
        String candidate = StringUtils.trim(reference);
        List<SlotDefinition> matches = catalogEntries.stream()
                .filter(entry -> entry != null && StringUtils.isNotBlank(entry.name())
                        && candidate.length() > entry.name().trim().length()
                        && candidate.endsWith(entry.name().trim()))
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
            root.set("conditions", AiJsonUtils.OBJECT_MAPPER.readTree(selected.condition()));
            audits.replaceAll(audit -> audit == selected ? selected.withApplied(true) : audit);
        } catch (Exception ex) {
            throw new IllegalStateException("Could not apply directory-driven condition prefill", ex);
        }
    }

    private static boolean isEmptyConditions(JsonNode conditions) {
        return conditions == null || conditions.isNull() || conditions.isObject() && conditions.isEmpty();
    }

    private String inferredTaxUnitCondition(TaxUnitOption unit) {
        ObjectNode conditions = AiJsonUtils.OBJECT_MAPPER.createObjectNode();
        ArrayNode fields = conditions.putArray("fields");
        ObjectNode field = fields.addObject();
        field.put("fieldCode", TaxUnitCatalog.COMMON_FIELD_CODE);
        field.put("operator", "IN");
        field.putArray("value").add(unit.taxCalcCommunityCode());
        return conditions.toString();
    }

    private String compositePrefix(String reference, List<SlotDefinition> catalogEntries) {
        String candidate = StringUtils.trim(reference);
        String prefix = null;
        int longestName = -1;
        for (SlotDefinition entry : catalogEntries) {
            if (entry == null || StringUtils.isBlank(entry.name())) {
                continue;
            }
            String name = entry.name().trim();
            if (candidate.length() > name.length() && candidate.endsWith(name) && name.length() > longestName) {
                prefix = candidate.substring(0, candidate.length() - name.length()).trim();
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
        return definition != null && (StringUtils.equalsIgnoreCase(reference, definition.code())
                || StringUtils.equals(StringUtils.trim(reference), StringUtils.trim(definition.name())));
    }

    private static boolean looksLikeCompositeReference(String reference, List<SlotDefinition> catalogEntries) {
        String candidate = StringUtils.trim(reference);
        if (StringUtils.isBlank(candidate)) {
            return false;
        }
        return catalogEntries.stream().anyMatch(entry -> entry != null && StringUtils.isNotBlank(entry.name())
                && candidate.length() > entry.name().trim().length()
                && candidate.endsWith(entry.name().trim()));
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
        JsonNode fields = conditions.get("fields");
        if (fields == null || fields.isNull()) {
            return;
        }
        if (!(fields instanceof ArrayNode fieldArray)) {
            throw new IllegalArgumentException("conditions.fields must be an array");
        }
        if (fieldArray.isEmpty()) {
            return;
        }
        if (definitions.isEmpty()) {
            if (allSharedTaxUnitFields(fieldArray)) {
                for (int index = 0; index < fieldArray.size(); index++) {
                    if (!(fieldArray.get(index) instanceof ObjectNode field)) {
                        throw new IllegalArgumentException("conditions.fields entries must be objects");
                    }
                    resolveTaxUnitValues(field, index, unresolved);
                }
                return;
            }
            unresolved.add(unresolved(Kind.DEFINITION, 0, -1, null, List.of(), Reason.NO_UNIQUE_OWNER));
            addFieldsWithoutUniqueDefinition(fieldArray, unresolved);
            return;
        }
        for (int index = 0; index < fieldArray.size(); index++) {
            if (!(fieldArray.get(index) instanceof ObjectNode field)) {
                throw new IllegalArgumentException("conditions.fields entries must be objects");
            }
            SlotDefinition owner = resolveOwner(field, definitions, index, unresolved);
            if (owner == null && !isSharedTaxUnit(field, definitions)) {
                continue;
            }
            if (isTaxUnitField(field)) {
                resolveTaxUnitValues(field, index, unresolved);
            } else {
                resolveField(field, owner, (ObjectNode) conditions, index, unresolved);
            }
        }
    }

    private SlotDefinition resolveOwner(ObjectNode field, List<SlotDefinition> definitions, int fieldIndex,
                                        List<UnresolvedReference> unresolved) {
        JsonNode ownerNode = field.get("defCode");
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
        return definitions.size() > 1 && isTaxUnitField(field) && !field.has("defCode");
    }

    private static boolean allSharedTaxUnitFields(ArrayNode fields) {
        if (fields.isEmpty()) {
            return false;
        }
        for (int index = 0; index < fields.size(); index++) {
            if (!(fields.get(index) instanceof ObjectNode field) || !isTaxUnitField(field) || field.has("defCode")) {
                return false;
            }
        }
        return true;
    }

    private static void addFieldsWithoutUniqueDefinition(ArrayNode fields, List<UnresolvedReference> unresolved) {
        for (int index = 0; index < fields.size(); index++) {
            if (!(fields.get(index) instanceof ObjectNode field)) {
                throw new IllegalArgumentException("conditions.fields entries must be objects");
            }
            JsonNode referenceNode = field.get("fieldCode");
            if (referenceNode == null || !referenceNode.isNull() && !referenceNode.isTextual()) {
                throw new IllegalArgumentException("fieldCode must be a string or null");
            }
            String reference = referenceNode.isNull() ? null : referenceNode.asText();
            unresolved.add(unresolved(Kind.FIELD, 0, index, reference, List.of(), Reason.NO_UNIQUE_OWNER));
        }
    }

    private void resolveTaxUnitValues(ObjectNode field, int fieldIndex, List<UnresolvedReference> unresolved) {
        String operator = field.path("operator").asText();
        JsonNode source = field.get("value");
        ArrayNode values = taxUnitValues(operator, source);
        String original = source == null ? "null" : source.toString();
        boolean isArray = "IN".equals(operator);
        List<String> resolved = new ArrayList<>();
        for (JsonNode value : values) {
            if (!value.isTextual()) {
                throw new IllegalArgumentException("Tax unit references must be strings");
            }
            TaxUnitMatch match = taxUnitMatch(value.asText());
            if (match.exact().size() == 1) {
                resolved.add(match.exact().getFirst().taxCalcCommunityCode());
                continue;
            }
            List<String> candidates = match.candidates().stream().limit(20)
                    .map(TaxUnitOption::taxCalcCommunityCode).toList();
            unresolved.add(new UnresolvedReference(Kind.TAX_UNIT_VALUE, 0, fieldIndex, original, candidates,
                    match.reason(), isArray, resolved.stream().distinct().toList()));
            return;
        }
        ArrayNode canonical = AiJsonUtils.OBJECT_MAPPER.getNodeFactory().arrayNode();
        resolved.stream().distinct().forEach(canonical::add);
        field.put("operator", "IN");
        field.set("value", canonical);
    }

    private ArrayNode taxUnitValues(String operator, JsonNode source) {
        if ("EQ".equals(operator) && source != null && source.isTextual()) {
            return AiJsonUtils.OBJECT_MAPPER.getNodeFactory().arrayNode().add(source.asText());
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
        if (!exact.isEmpty()) {
            return new TaxUnitMatch(exact, exact, Reason.AMBIGUOUS);
        }
        String lower = reference.toLowerCase(Locale.ROOT);
        List<TaxUnitOption> candidates = this.taxUnitCatalog.enabledUnits().stream()
                .filter(unit -> unit.taxCalcCommunityCode().toLowerCase(Locale.ROOT).contains(lower)
                        || unit.taxCalcCommunityName().toLowerCase(Locale.ROOT).contains(lower)
                        || unit.taxCalcCommunityNameAlias().contains(reference)).toList();
        Reason reason = candidates.size() > 1 ? Reason.AMBIGUOUS : Reason.NOT_FOUND;
        return new TaxUnitMatch(List.of(), candidates, reason);
    }

    public List<TaxUnitOption> taxUnitCandidates(String argumentsJson) {
        try {
            JsonNode references = AiJsonUtils.OBJECT_MAPPER.readTree(argumentsJson).path("defCodes");
            if (!(references instanceof ArrayNode array)) {
                return List.of();
            }
            List<SlotDefinition> definitions = this.catalog.list();
            Set<TaxUnitOption> candidates = new LinkedHashSet<>();
            for (JsonNode reference : array) {
                if (!reference.isTextual()) {
                    continue;
                }
                String prefix = compositePrefix(reference.asText(), definitions);
                if (prefix == null) {
                    continue;
                }
                TaxUnitMatch match = taxUnitMatch(prefix);
                if (!match.exact().isEmpty()) {
                    candidates.addAll(match.exact());
                } else {
                    candidates.addAll(match.candidates().stream().limit(20).toList());
                }
            }
            return List.copyOf(candidates);
        } catch (Exception ex) {
            log.warn("could not resolve tax unit candidates for create correction", ex);
            return List.of();
        }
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
        if (referenceNode != null && referenceNode.isNull()) {
            Optional<SlotField> key = definition.keyField();
            if (key.isPresent()) {
                field.put("fieldCode", key.get().code());
                resolveValue(field, definition, key.get(), conditions, fieldIndex, unresolved);
            } else {
                unresolved.add(unresolvedField(fieldIndex, null, Reason.NO_UNIQUE_KEY));
            }
            return;
        }
        if (referenceNode == null || !referenceNode.isTextual()) {
            throw new IllegalArgumentException("fieldCode must be a string or null");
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
        if (!fieldDefinition.optionValues().isEmpty()) {
            resolveEnumValue(field, fieldDefinition, fieldIndex, unresolved);
            return;
        }
        if (fieldDefinition.isKey()) {
            resolvePrimaryKeyValue(field, owner, conditions);
        }
    }

    private void resolvePrimaryKeyValue(ObjectNode field, SlotDefinition definition, ObjectNode conditions) {
        if (!canResolvePrimaryKeyValue(field, definition)) {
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
        candidates.add(original.toUpperCase(Locale.ROOT));
        candidates.add(original.toLowerCase(Locale.ROOT));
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
        return field != null && (StringUtils.equalsIgnoreCase(reference, field.code())
                || StringUtils.equals(StringUtils.trim(reference), StringUtils.trim(field.label())));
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
        String original = values.toString();
        List<String> resolvedValues = new ArrayList<>();
        Reason reason = null;
        for (int index = 0; index < values.size(); index++) {
            JsonNode value = values.get(index);
            if (!value.isTextual()) {
                throw new IllegalArgumentException("IN enum values must be strings");
            }
            List<String> matches = optionMatches(value.asText(), definition.options());
            if (matches.size() == 1) {
                values.set(index, AiJsonUtils.OBJECT_MAPPER.getNodeFactory().textNode(matches.getFirst()));
                resolvedValues.add(matches.getFirst());
            } else if (reason == null && isUnresolvedOption(definition, matches)) {
                reason = matchReason(value.asText(), matches.size());
            }
        }
        if (reason == null) {
            return;
        }
        unresolved.add(new UnresolvedReference(Kind.ENUM_VALUE, 0, fieldIndex, original,
                definition.optionValues(), reason, true, resolvedValues.stream().distinct().toList()));
    }

    private static boolean isUnresolvedOption(SlotField definition, List<String> matches) {
        return matches.size() > 1 || !definition.openText();
    }

    private static List<String> optionMatches(String reference, List<SlotOption> options) {
        List<String> exact = options.stream()
                .filter(option -> StringUtils.equals(reference, option.value())
                        || StringUtils.equals(reference, option.label()))
                .map(SlotOption::value).distinct().toList();
        if (!exact.isEmpty()) {
            return exact;
        }
        return options.stream()
                .filter(option -> StringUtils.equalsIgnoreCase(reference, option.value())
                        || StringUtils.equalsIgnoreCase(reference, option.label()))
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
        UNRESOLVED,
        FAILED
    }

    public enum Kind {
        DEFINITION,
        FIELD,
        ENUM_VALUE,
        TAX_UNIT_VALUE
    }

    public record Resolution(Status status, String canonicalArguments, List<UnresolvedReference> unresolved,
                             String failureCode, String originalConditions,
                             List<DiscardedCondition> discardedConditions, List<ResolutionAudit> resolutionAudits) {
        public Resolution(Status status, String canonicalArguments, List<UnresolvedReference> unresolved,
                          String failureCode, String originalConditions,
                          List<DiscardedCondition> discardedConditions) {
            this(status, canonicalArguments, unresolved, failureCode, originalConditions, discardedConditions, List.of());
        }

        public Resolution(Status status, String canonicalArguments, List<UnresolvedReference> unresolved,
                          String failureCode) {
            this(status, canonicalArguments, unresolved, failureCode, null, List.of(), List.of());
        }

        public Resolution {
            unresolved = unresolved == null ? List.of() : List.copyOf(unresolved);
            discardedConditions = discardedConditions == null ? List.of() : List.copyOf(discardedConditions);
            resolutionAudits = resolutionAudits == null ? List.of() : List.copyOf(resolutionAudits);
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
        NO_UNIQUE_OWNER,
        NO_UNIQUE_KEY
    }

    public record UnresolvedReference(Kind kind, int definitionIndex, int fieldIndex, String reference,
                                      List<String> options, Reason reason, boolean isArray,
                                      List<String> resolvedValues) {
        public UnresolvedReference(Kind kind, int definitionIndex, int fieldIndex, String reference,
                                   List<String> options) {
            this(kind, definitionIndex, fieldIndex, reference, options, Reason.NOT_FOUND, false, List.of());
        }

        public UnresolvedReference {
            options = options == null ? List.of() : List.copyOf(options);
            resolvedValues = resolvedValues == null ? List.of() : List.copyOf(resolvedValues);
        }
    }
}
