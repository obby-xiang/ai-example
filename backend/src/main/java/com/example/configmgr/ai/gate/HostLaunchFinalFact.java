package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.export.filter.TaxUnitCatalog;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 宿主启动工具的一次性最终事实 DTO：只保存对外安全业务字段与人读回执。
 */
public record HostLaunchFinalFact(@JsonProperty("target") Map<String, Object> target,
                                  @JsonProperty("message") String message) {

    public static final String PREFLIGHT_KEY = "finalFact";

    public static final String HOST_FINAL_FACT_INVALID_TEXT = "最终事实缺失或无效，工具结局未知，需人工核对。";

    private static final Set<String> SENSITIVE_KEYS = Set.of("storageKey", "digest", "sha256", "@Version",
            "version", "reportHash", "launchFactsHash", "preparationHash");

    private static final Set<String> SUCCESS_STATUSES = Set.of("PENDING", "RUNNING", "COMPLETED");

    private static final Set<String> EXPORT_KEYS = Set.of("taskId", "jobId", "defCodes", "configSummary",
            "conditions", "conditionSummary");

    private static final Set<String> IMPORT_KEYS = Set.of("taskId", "jobId", "mode", "defCodes", "configSummary",
            "files", "serverFiles");

    private static final Set<String> IMPORT_FILE_ALLOWED_KEYS = Set.of("uploadFileId", "fileName", "size", "type",
            "coveredDefCodes");

    private static final Set<String> IMPORT_FILE_REQUIRED_KEYS = Set.of("uploadFileId", "fileName", "type",
            "coveredDefCodes");

    private static final Set<String> IMPORT_SERVER_FILE_KEYS = Set.of("defCode", "fileName", "fileType");

    private static final Set<String> CONDITION_KEYS = Set.of("fields");

    private static final Set<String> CONDITION_FIELD_ALLOWED_KEYS = Set.of("fieldCode", "operator", "value",
            "defCode");

    private static final Set<String> CONDITION_FIELD_REQUIRED_KEYS = Set.of("fieldCode", "operator", "value");

    private static final Set<String> OPERATORS = Set.of("EQ", "IN", "CONTAINS");

    private static final String MODE_EXCEL = "EXCEL";

    private static final String MODE_ZIP = "ZIP";

    public HostLaunchFinalFact {
        target = normalizeTarget(target);
        if (StringUtils.isBlank(message)) {
            throw new IllegalArgumentException("Host launch final fact message must not be blank");
        }
        validateSchema(target);
    }

    /**
     * 是否宿主启动工具（最终事实唯一消费范围）。
     */
    public static boolean isHostLaunchTool(String toolName) {
        return AiToolNames.START_EXPORT.equals(toolName) || AiToolNames.START_PRECHECK.equals(toolName);
    }

    /**
     * 启动成功状态白名单；缺失或非成功状态不得输出成功 DTO。
     */
    public static boolean isSuccessStatus(String status) {
        return status != null && SUCCESS_STATUSES.contains(status);
    }

    /**
     * 目标里的 taskId/jobId 必须完整存在且与给定真实身份一致；缺失真实身份不得接受 DTO。
     */
    public static boolean isIdentityMatched(Map<String, Object> target, Long taskId, Long jobId) {
        return isTargetIdMatched(target, "taskId", taskId) && isTargetIdMatched(target, "jobId", jobId);
    }

    private static boolean isTargetIdMatched(Map<String, Object> target, String key, Long expected) {
        if (expected == null || expected <= 0L) {
            return false;
        }
        Object actual = target == null ? null : target.get(key);
        return actual != null && Objects.equals(String.valueOf(expected), String.valueOf(actual));
    }

    /**
     * 持久化形态：严格白名单字段 {@code target} 与 {@code message}。
     */
    public Map<String, Object> toMap() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("target", this.target);
        out.put("message", this.message);
        return Collections.unmodifiableMap(out);
    }

    /**
     * 严格读取持久化最终事实；缺失根字段、额外键、空目标、空白文案、非法敏感键均抛异常。
     */
    public static HostLaunchFinalFact fromMap(Object raw) {
        if (!(raw instanceof Map<?, ?> root)) {
            throw new IllegalArgumentException("Host launch final fact must be an object");
        }
        if (MapUtils.size(root) != 2 || !root.containsKey("target") || !root.containsKey("message")) {
            throw new IllegalArgumentException("Host launch final fact must contain exactly target and message");
        }
        Object message = root.get("message");
        if (!(message instanceof String text)) {
            throw new IllegalArgumentException("Host launch final fact message must be a string");
        }
        return new HostLaunchFinalFact(castMap(root.get("target")), text);
    }

    /**
     * 从 pending preflight 读取最终事实；键缺失返回 null，键存在但畸形抛异常。
     */
    public static HostLaunchFinalFact fromPreflight(Map<String, Object> preflight) {
        if (MapUtils.isEmpty(preflight) || !preflight.containsKey(PREFLIGHT_KEY)) {
            return null;
        }
        return fromMap(preflight.get(PREFLIGHT_KEY));
    }

    private static Map<String, Object> castMap(Object raw) {
        if (!(raw instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("Host launch final fact target must be an object");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (!(entry.getKey() instanceof String key)) {
                throw new IllegalArgumentException("Host launch final fact target key must be a string");
            }
            out.put(key, entry.getValue());
        }
        return out;
    }

    private static void validateSchema(Map<String, Object> target) {
        if (target.containsKey("mode") || target.containsKey("files") || target.containsKey("serverFiles")) {
            validateImportTarget(target);
        } else {
            validateExportTarget(target);
        }
    }

    private static void validateExportTarget(Map<String, Object> target) {
        requireExactKeys(target, EXPORT_KEYS, "EXPORT");
        validateDecimalId(target.get("taskId"), "taskId");
        validateDecimalId(target.get("jobId"), "jobId");
        validateStringList(target.get("defCodes"), "defCodes", true);
        requireNonBlankString(target.get("configSummary"), "configSummary");
        requireNonBlankString(target.get("conditionSummary"), "conditionSummary");
        validateConditions(target.get("conditions"));
    }

    private static void validateImportTarget(Map<String, Object> target) {
        requireExactKeys(target, IMPORT_KEYS, "IMPORT");
        validateDecimalId(target.get("taskId"), "taskId");
        validateDecimalId(target.get("jobId"), "jobId");
        String mode = requireMode(target.get("mode"));
        List<String> defCodes = validateStringList(target.get("defCodes"), "defCodes", false);
        requireNonBlankString(target.get("configSummary"), "configSummary");
        validateImportFiles(target.get("files"), mode, defCodes);
        validateImportServerFiles(target.get("serverFiles"), defCodes);
    }

    private static String requireMode(Object raw) {
        String mode = requireNonBlankString(raw, "mode");
        if (ObjectUtils.notEqual(mode, StringUtils.trim(mode))
                || ObjectUtils.notEqual(mode, MODE_EXCEL) && ObjectUtils.notEqual(mode, MODE_ZIP)) {
            throw new IllegalArgumentException("Host launch final fact mode must be EXCEL or ZIP");
        }
        return mode;
    }

    private static void validateImportFiles(Object raw, String mode, List<String> defCodes) {
        List<?> files = requireList(raw, "files");
        if (CollectionUtils.isEmpty(files) || MODE_ZIP.equals(mode) && CollectionUtils.size(files) != 1) {
            throw new IllegalArgumentException("Host launch final fact files are invalid");
        }
        Set<String> coveredAll = new HashSet<>();
        Set<String> excelCodes = new HashSet<>();
        for (Object rawFile : files) {
            Map<?, ?> file = requireMap(rawFile, "files[]");
            requireAllowedKeys(file, IMPORT_FILE_ALLOWED_KEYS, "files[]");
            requireRequiredKeys(file, IMPORT_FILE_REQUIRED_KEYS, "files[]");
            List<String> covered = validateStringList(file.get("coveredDefCodes"), "coveredDefCodes", false);
            validateFileFields(file, mode, covered, excelCodes);
            coveredAll.addAll(covered);
        }
        if (ObjectUtils.notEqual(coveredAll, new HashSet<>(defCodes))) {
            throw new IllegalArgumentException("Host launch final fact files must cover defCodes exactly");
        }
    }

    private static void validateFileFields(Map<?, ?> file, String mode, List<String> covered,
                                           Set<String> excelCodes) {
        requireNonBlankString(file.get("uploadFileId"), "uploadFileId");
        requireNonBlankString(file.get("fileName"), "fileName");
        requireNonBlankString(file.get("type"), "type");
        boolean excel = MODE_EXCEL.equals(mode);
        if (file.containsKey("size")) {
            validateSize(file.get("size"));
        } else if (excel) {
            throw new IllegalArgumentException("EXCEL final fact file size is required");
        }
        if (excel && (CollectionUtils.size(covered) != 1 || !excelCodes.add(covered.getFirst()))) {
            throw new IllegalArgumentException("EXCEL final fact requires one distinct defCode per file");
        }
    }

    private static void validateSize(Object raw) {
        if (!(raw instanceof Integer || raw instanceof Long || raw instanceof Short)) {
            throw new IllegalArgumentException("Host launch final fact file size must be an integer");
        }
        long size = ((Number) raw).longValue();
        if (size < 0L || size > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Host launch final fact file size is out of bounds");
        }
    }

    private static void validateImportServerFiles(Object raw, List<String> defCodes) {
        List<?> serverFiles = requireList(raw, "serverFiles");
        if (CollectionUtils.isEmpty(serverFiles)) {
            throw new IllegalArgumentException("Host launch final fact serverFiles must not be empty");
        }
        Set<String> seen = new HashSet<>();
        for (Object rawFile : serverFiles) {
            Map<?, ?> file = requireMap(rawFile, "serverFiles[]");
            requireExactKeys(file, IMPORT_SERVER_FILE_KEYS, "serverFiles[]");
            String defCode = requireNonBlankString(file.get("defCode"), "serverFiles.defCode");
            requireNonBlankString(file.get("fileName"), "serverFiles.fileName");
            requireNonBlankString(file.get("fileType"), "serverFiles.fileType");
            if (!seen.add(defCode)) {
                throw new IllegalArgumentException("Host launch final fact serverFiles defCode is duplicated");
            }
        }
        if (ObjectUtils.notEqual(seen, new HashSet<>(defCodes))) {
            throw new IllegalArgumentException("Host launch final fact serverFiles must match defCodes exactly");
        }
    }

    private static void validateConditions(Object raw) {
        Map<?, ?> conditions = requireMap(raw, "conditions");
        requireExactKeys(conditions, CONDITION_KEYS, "conditions");
        List<?> fields = requireList(conditions.get("fields"), "conditions.fields");
        for (Object rawField : fields) {
            validateConditionField(requireMap(rawField, "conditions.fields[]"));
        }
    }

    private static void validateConditionField(Map<?, ?> field) {
        requireAllowedKeys(field, CONDITION_FIELD_ALLOWED_KEYS, "conditions.fields[]");
        requireRequiredKeys(field, CONDITION_FIELD_REQUIRED_KEYS, "conditions.fields[]");
        String fieldCode = requireNonBlankString(field.get("fieldCode"), "fieldCode");
        String operator = requireNonBlankString(field.get("operator"), "operator");
        if (!OPERATORS.contains(operator)) {
            throw new IllegalArgumentException("Host launch final fact condition operator is invalid");
        }
        if (TaxUnitCatalog.COMMON_FIELD_CODE.equals(fieldCode)) {
            if (field.containsKey("defCode")) {
                throw new IllegalArgumentException("Common condition must not carry defCode");
            }
        } else {
            requireNonBlankString(field.get("defCode"), "defCode");
        }
        if ("IN".equals(operator)) {
            validateStringList(field.get("value"), "value", false);
        } else {
            requireNonBlankString(field.get("value"), "value");
        }
    }

    private static List<String> validateStringList(Object raw, String label, boolean allowEmpty) {
        List<?> list = requireList(raw, label);
        if (!allowEmpty && CollectionUtils.isEmpty(list)) {
            throw new IllegalArgumentException("Host launch final fact " + label + " must not be empty");
        }
        List<String> values = new ArrayList<>(CollectionUtils.size(list));
        Set<String> seen = new HashSet<>();
        for (Object item : list) {
            String text = requireNonBlankString(item, label + " element");
            if (!seen.add(text)) {
                throw new IllegalArgumentException("Host launch final fact " + label + " contains duplicates");
            }
            values.add(text);
        }
        return List.copyOf(values);
    }

    private static void validateDecimalId(Object raw, String label) {
        if (!(raw instanceof String text) || !StringUtils.isNumeric(text)) {
            throw new IllegalArgumentException("Host launch final fact " + label + " must be a positive decimal id");
        }
        BigInteger value = new BigInteger(text);
        if (value.signum() <= 0 || value.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0) {
            throw new IllegalArgumentException("Host launch final fact " + label + " must be a positive decimal id");
        }
    }

    private static String requireNonBlankString(Object raw, String label) {
        if (!(raw instanceof String text) || StringUtils.isBlank(text)) {
            throw new IllegalArgumentException("Host launch final fact " + label + " must be a non-blank string");
        }
        return text;
    }

    private static List<?> requireList(Object raw, String label) {
        if (!(raw instanceof List<?> list)) {
            throw new IllegalArgumentException("Host launch final fact " + label + " must be an array");
        }
        return list;
    }

    private static Map<?, ?> requireMap(Object raw, String label) {
        if (!(raw instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("Host launch final fact " + label + " must be an object");
        }
        return map;
    }

    private static void requireExactKeys(Map<?, ?> map, Set<String> expected, String label) {
        if (ObjectUtils.notEqual(map.keySet(), expected)) {
            throw new IllegalArgumentException("Host launch final fact " + label + " keys are invalid");
        }
    }

    private static void requireAllowedKeys(Map<?, ?> map, Set<String> allowed, String label) {
        if (!allowed.containsAll(map.keySet())) {
            throw new IllegalArgumentException("Host launch final fact " + label + " contains unknown keys");
        }
    }

    private static void requireRequiredKeys(Map<?, ?> map, Set<String> required, String label) {
        if (!map.keySet().containsAll(required)) {
            throw new IllegalArgumentException("Host launch final fact " + label + " is missing required keys");
        }
    }

    private static Map<String, Object> normalizeTarget(Map<String, Object> target) {
        if (MapUtils.isEmpty(target)) {
            throw new IllegalArgumentException("Host launch final fact target must not be empty");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : target.entrySet()) {
            assertSafeKey(entry.getKey());
            out.put(entry.getKey(), normalizeValue(entry.getValue()));
        }
        return Collections.unmodifiableMap(out);
    }

    private static Object normalizeValue(Object value) {
        if (value == null) {
            throw new IllegalArgumentException("Host launch final fact target value must not be null");
        }
        if (value instanceof Map<?, ?> map) {
            return normalizeNestedMap(map);
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>(CollectionUtils.size(list));
            for (Object item : list) {
                out.add(normalizeValue(item));
            }
            return Collections.unmodifiableList(out);
        }
        if (value instanceof String || value instanceof Number || value instanceof Boolean) {
            return value;
        }
        throw new IllegalArgumentException("Host launch final fact target contains unsupported value");
    }

    private static Map<String, Object> normalizeNestedMap(Map<?, ?> map) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (!(entry.getKey() instanceof String key)) {
                throw new IllegalArgumentException("Host launch final fact nested key must be a string");
            }
            assertSafeKey(key);
            out.put(key, normalizeValue(entry.getValue()));
        }
        return Collections.unmodifiableMap(out);
    }

    private static void assertSafeKey(String key) {
        if (SENSITIVE_KEYS.contains(key)) {
            throw new IllegalArgumentException("Sensitive field is forbidden in host launch final fact: " + key);
        }
    }
}
