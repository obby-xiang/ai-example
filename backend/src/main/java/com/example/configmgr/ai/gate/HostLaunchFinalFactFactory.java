package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.ProtocolJson;
import com.example.configmgr.ai.form.ImportPrepareSubmission;
import com.example.configmgr.export.filter.ExportJobInput;
import com.example.configmgr.export.filter.TaxUnitCatalog;
import com.example.configmgr.job.entity.Job;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.ListUtils;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 宿主启动最终事实的唯一构造入口：仅正常执行返回与超时精确对账可调用。
 */
@Slf4j
public final class HostLaunchFinalFactFactory {

    private static final String CONFIRMED_PREFIX = "经用户确认，";

    private static final String EXPORT_SUFFIX = "；进度由页面展示。本轮收尾，不自动查询进度或下载，不就预检和启动确认已处理的筛选条件"
            + "追问或再次请求确认，也不追问或建议补回未采用值。";

    private static final String PRECHECK_SUFFIX = "；进度由页面展示。本轮收尾，不查询或等待终态。";

    private static final String NO_FILTER = "不筛选（全部数据）";

    private static final String DROPPED_NO_FILTER = "未识别到有效的筛选条件；本次未应用筛选（全部数据）";

    private static final String NOT_DETERMINED = "暂未确定";

    private static final String MODE_EXCEL = "EXCEL";

    private static final String MODE_ZIP = "ZIP";

    private HostLaunchFinalFactFactory() {
    }

    /**
     * 构造导出启动最终事实：冻结输入、真实 dropped 与精确匹配的成功作业缺一不可。
     */
    public static HostLaunchFinalFact export(Job job, ExportJobInput frozenInput, boolean conditionsDropped,
                                             String conditionSummary, String argumentsJson, boolean reconciled) {
        requireSuccessJob(job, Job.JobType.EXPORT);
        requireExportTask(job, frozenInput);
        List<FrozenExportConditionReader.Item> items = FrozenExportConditionReader.read(frozenInput);
        List<String> defCodes = items.stream().map(FrozenExportConditionReader.Item::defCode).toList();
        Map<String, Object> conditions = exportConditions(items);
        boolean hasFields = CollectionUtils.isNotEmpty(castList(conditions.get("fields")));
        String summary = resolveConditionSummary(hasFields, conditionsDropped, conditionSummary);
        String configSummary = exportConfigSummary(argumentsJson, defCodes);
        Map<String, Object> target = new LinkedHashMap<>();
        target.put("taskId", String.valueOf(job.getTaskId()));
        target.put("jobId", String.valueOf(job.getId()));
        target.put("defCodes", defCodes);
        target.put("configSummary", configSummary);
        target.put("conditions", conditions);
        target.put("conditionSummary", summary);
        return new HostLaunchFinalFact(target, exportMessage(job, configSummary, summary, reconciled));
    }

    /**
     * 构造导入预检启动最终事实：只读取批准时持久化的 canonical submission。
     */
    public static HostLaunchFinalFact precheck(Job job, Map<String, Object> preflight, String argumentsJson,
                                               boolean reconciled) {
        requireSuccessJob(job, Job.JobType.PRECHECK);
        requireArgumentsTask(job, argumentsJson);
        if (MapUtils.isEmpty(preflight)) {
            throw new IllegalArgumentException("Import preflight facts are missing");
        }
        ImportPrepareSubmission submission = readSubmission(preflight.get("submission"));
        String mode = normalizeMode(submission.getMode());
        List<String> defCodes = validateDefCodes(submission.getDefCodes());
        List<Map<String, Object>> files = buildFiles(submission, defCodes, mode);
        List<Map<String, Object>> serverFiles = buildServerFiles(submission, defCodes);
        String configSummary = preflightConfigSummary(preflight, defCodes);
        Map<String, Object> target = new LinkedHashMap<>();
        target.put("taskId", String.valueOf(job.getTaskId()));
        target.put("jobId", String.valueOf(job.getId()));
        target.put("mode", mode);
        target.put("defCodes", defCodes);
        target.put("configSummary", configSummary);
        target.put("files", files);
        target.put("serverFiles", serverFiles);
        return new HostLaunchFinalFact(target, precheckMessage(job, mode, configSummary, reconciled));
    }

    private static void requireSuccessJob(Job job, Job.JobType expectedType) {
        if (job == null || job.getId() == null || job.getId() <= 0L || job.getTaskId() == null
                || job.getTaskId() <= 0L) {
            throw new IllegalArgumentException("Host launch job identity is incomplete");
        }
        if (job.getJobType() != expectedType) {
            throw new IllegalArgumentException("Host launch job type mismatch");
        }
        if (job.getStatus() == null || !HostLaunchFinalFact.isSuccessStatus(job.getStatus().name())) {
            throw new IllegalArgumentException("Host launch final fact requires a successful job status");
        }
    }

    private static void requireExportTask(Job job, ExportJobInput frozenInput) {
        if (frozenInput == null || frozenInput.taskId() <= 0L
                || ObjectUtils.notEqual(job.getTaskId(), frozenInput.taskId())) {
            throw new IllegalArgumentException("Export frozen input task does not match the created job");
        }
    }

    private static void requireArgumentsTask(Job job, String argumentsJson) {
        Long taskId = ToolTargetResolver.taskIdOf(argumentsJson);
        if (taskId == null || ObjectUtils.notEqual(taskId, job.getTaskId())) {
            throw new IllegalArgumentException("Import launch arguments task does not match the created job");
        }
    }

    private static Map<String, Object> exportConditions(List<FrozenExportConditionReader.Item> items) {
        List<Map<String, Object>> fields = new ArrayList<>();
        Map<String, Object> common = null;
        for (FrozenExportConditionReader.Item item : items) {
            for (FrozenExportConditionReader.Field field : item.fields()) {
                Map<String, Object> entry = fieldEntry(field);
                if (TaxUnitCatalog.COMMON_FIELD_CODE.equals(field.fieldCode())) {
                    if (common == null) {
                        common = entry;
                        fields.add(entry);
                    } else {
                        mergeCommonField(common, entry);
                    }
                    continue;
                }
                entry.put("defCode", item.defCode());
                fields.add(entry);
            }
        }
        Map<String, Object> conditions = new LinkedHashMap<>();
        conditions.put("fields", List.copyOf(fields));
        return conditions;
    }

    private static void mergeCommonField(Map<String, Object> existing, Map<String, Object> candidate) {
        if (ObjectUtils.notEqual(existing, candidate)) {
            throw new IllegalArgumentException("Frozen common export condition conflicts");
        }
    }

    private static Map<String, Object> fieldEntry(FrozenExportConditionReader.Field field) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("fieldCode", field.fieldCode());
        entry.put("operator", field.operator());
        entry.put("value", field.value());
        return entry;
    }

    private static String resolveConditionSummary(boolean hasFields, boolean dropped, String conditionSummary) {
        if (!hasFields) {
            return dropped ? DROPPED_NO_FILTER : NO_FILTER;
        }
        String text = StringUtils.trimToNull(conditionSummary);
        if (text == null || NOT_DETERMINED.equals(text)) {
            throw new IllegalArgumentException("Export final condition summary is missing");
        }
        return conditionSummary;
    }

    private static String exportConfigSummary(String argumentsJson, List<String> defCodes) {
        Map<String, String> names = schemaNames(argumentsJson);
        if (MapUtils.isEmpty(names)) {
            return CollectionUtils.isEmpty(defCodes) ? NOT_DETERMINED : StringUtils.join(defCodes, "、");
        }
        List<String> parts = new ArrayList<>(CollectionUtils.size(defCodes));
        for (String defCode : defCodes) {
            parts.add(configPart(defCode, names.get(defCode)));
        }
        return StringUtils.join(parts, "、");
    }

    private static Map<String, String> schemaNames(String argumentsJson) {
        if (StringUtils.isBlank(argumentsJson)) {
            return Map.of();
        }
        try {
            JsonNode schema = ProtocolJson.readTree(argumentsJson).path("schema");
            Map<String, String> names = new LinkedHashMap<>();
            if (schema.isArray()) {
                for (JsonNode entry : schema) {
                    String code = StringUtils.trimToNull(entry.path("defCode").asText());
                    String name = StringUtils.trimToNull(entry.path("defName").asText());
                    if (code != null && name != null) {
                        names.putIfAbsent(code, name);
                    }
                }
            }
            return names;
        } catch (Exception ex) {
            log.warn("Failed to read export schema names for final fact; falling back to defCodes", ex);
            return Map.of();
        }
    }

    private static String configPart(String defCode, String name) {
        if (StringUtils.isBlank(name) || defCode.equals(StringUtils.trim(name))) {
            return defCode;
        }
        return defCode + "（" + StringUtils.trim(name) + "）";
    }

    private static ImportPrepareSubmission readSubmission(Object raw) {
        if (raw == null) {
            throw new IllegalArgumentException("Import preflight submission is missing");
        }
        ImportPrepareSubmission submission;
        try {
            submission = ProtocolJson.READER.readValue(ProtocolJson.WRITER.writeValueAsString(raw),
                    ImportPrepareSubmission.class);
        } catch (Exception ex) {
            log.warn("Failed to parse persisted import submission for final fact", ex);
            throw new IllegalArgumentException("Import preflight submission is malformed", ex);
        }
        if (submission == null || submission.hasUnknownFields()) {
            throw new IllegalArgumentException("Import preflight submission contains invalid fields");
        }
        return submission;
    }

    private static List<String> validateDefCodes(List<String> rawCodes) {
        if (CollectionUtils.isEmpty(rawCodes)) {
            throw new IllegalArgumentException("Import submission defCodes must not be empty");
        }
        Set<String> seen = new HashSet<>();
        List<String> codes = new ArrayList<>(CollectionUtils.size(rawCodes));
        for (String raw : rawCodes) {
            String code = StringUtils.trimToNull(raw);
            if (code == null || !seen.add(code)) {
                throw new IllegalArgumentException("Import submission defCodes must be non-blank and distinct");
            }
            codes.add(code);
        }
        return List.copyOf(codes);
    }

    private static String normalizeMode(String raw) {
        String mode = StringUtils.trimToNull(raw);
        if (ObjectUtils.notEqual(mode, MODE_EXCEL) && ObjectUtils.notEqual(mode, MODE_ZIP)) {
            throw new IllegalArgumentException("Import submission mode must be EXCEL or ZIP");
        }
        return mode;
    }

    private static List<Map<String, Object>> buildFiles(ImportPrepareSubmission submission, List<String> defCodes,
                                                        String mode) {
        List<Map<String, Object>> files = new ArrayList<>();
        if (CollectionUtils.isEmpty(submission.getFiles())) {
            throw new IllegalArgumentException("Import submission files must not be empty");
        }
        if (MODE_ZIP.equals(mode) && CollectionUtils.size(submission.getFiles()) != 1) {
            throw new IllegalArgumentException("ZIP final fact requires exactly one source file");
        }
        Set<String> covered = new HashSet<>();
        for (ImportPrepareSubmission.File file : submission.getFiles()) {
            Map<String, Object> entry = toFile(file, mode);
            covered.addAll(castStringList(file.getCoveredDefCodes()));
            files.add(entry);
        }
        if (MODE_ZIP.equals(mode) && !covered.containsAll(defCodes)) {
            throw new IllegalArgumentException("ZIP final fact must cover all selected defCodes");
        }
        assertExactCoverage(covered, defCodes);
        return List.copyOf(files);
    }

    private static Map<String, Object> toFile(ImportPrepareSubmission.File file, String mode) {
        if (file == null || file.hasUnknownFields()) {
            throw new IllegalArgumentException("Import submission file contains invalid fields");
        }
        String uploadFileId = StringUtils.trimToNull(file.getUploadFileId());
        String fileName = StringUtils.trimToNull(file.getFileName());
        String type = StringUtils.trimToNull(file.getType());
        List<String> covered = validateCoveredCodes(file.getCoveredDefCodes());
        if (MODE_EXCEL.equals(mode) && CollectionUtils.size(covered) != 1) {
            throw new IllegalArgumentException("EXCEL final fact requires one defCode per file");
        }
        if (uploadFileId == null || fileName == null || type == null) {
            throw new IllegalArgumentException("Import submission file identity is incomplete");
        }
        Long size = file.getSize();
        if (MODE_EXCEL.equals(mode) && (size == null || size < 0L || size > Integer.MAX_VALUE)) {
            throw new IllegalArgumentException("EXCEL final fact requires authoritative file size");
        }
        if (size != null && (size < 0L || size > Integer.MAX_VALUE)) {
            throw new IllegalArgumentException("Import submission file size is out of bounds");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("uploadFileId", uploadFileId);
        out.put("fileName", fileName);
        if (size != null) {
            out.put("size", size.intValue());
        }
        out.put("type", type);
        out.put("coveredDefCodes", covered);
        return out;
    }

    private static List<String> validateCoveredCodes(List<String> rawCodes) {
        if (CollectionUtils.isEmpty(rawCodes)) {
            throw new IllegalArgumentException("Import submission file coveredDefCodes must not be empty");
        }
        List<String> codes = new ArrayList<>(CollectionUtils.size(rawCodes));
        Set<String> seen = new HashSet<>();
        for (String raw : rawCodes) {
            String code = StringUtils.trimToNull(raw);
            if (code == null || !seen.add(code)) {
                throw new IllegalArgumentException("Import submission coveredDefCodes must be non-blank and distinct");
            }
            codes.add(code);
        }
        return List.copyOf(codes);
    }

    private static List<Map<String, Object>> buildServerFiles(ImportPrepareSubmission submission,
                                                              List<String> defCodes) {
        if (CollectionUtils.isEmpty(submission.getServerFiles())) {
            throw new IllegalArgumentException("Import submission serverFiles must not be empty");
        }
        List<Map<String, Object>> serverFiles = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (ImportPrepareSubmission.ServerFile serverFile : submission.getServerFiles()) {
            if (serverFile == null || serverFile.hasUnknownFields()) {
                throw new IllegalArgumentException("Import submission serverFile contains invalid fields");
            }
            String code = StringUtils.trimToNull(serverFile.getDefCode());
            String fileName = StringUtils.trimToNull(serverFile.getFileName());
            String fileType = StringUtils.trimToNull(serverFile.getFileType());
            if (code == null || fileName == null || fileType == null || !seen.add(code)) {
                throw new IllegalArgumentException("Import submission serverFile identity is invalid");
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("defCode", code);
            entry.put("fileName", fileName);
            entry.put("fileType", fileType);
            serverFiles.add(entry);
        }
        assertExactCoverage(seen, defCodes);
        return List.copyOf(serverFiles);
    }

    private static void assertExactCoverage(Set<String> actual, List<String> defCodes) {
        if (CollectionUtils.size(actual) != CollectionUtils.size(defCodes) || !actual.containsAll(defCodes)) {
            throw new IllegalArgumentException("Import submission files must cover the selected defCodes exactly");
        }
    }

    private static String preflightConfigSummary(Map<String, Object> preflight, List<String> defCodes) {
        Object raw = preflight.get("configSummary");
        if (raw instanceof String text && StringUtils.isNotBlank(text)) {
            return text;
        }
        return StringUtils.join(defCodes, "、");
    }

    private static String exportMessage(Job job, String configSummary, String conditionSummary,
                                        boolean reconciled) {
        return CONFIRMED_PREFIX + "导出作业已创建（作业 #" + job.getId() + "），"
                + timeStatusLabel(reconciled) + job.getStatus().name() + "。配置项：" + configSummary
                + "；筛选：" + conditionSummary + EXPORT_SUFFIX;
    }

    private static String precheckMessage(Job job, String mode, String configSummary, boolean reconciled) {
        return CONFIRMED_PREFIX + "预检作业已创建（作业 #" + job.getId() + "），"
                + timeStatusLabel(reconciled) + job.getStatus().name() + "。配置项：" + configSummary
                + "；上传方式：" + mode + PRECHECK_SUFFIX;
    }

    private static String timeStatusLabel(boolean reconciled) {
        return reconciled ? "对账时状态：" : "启动返回时状态：";
    }

    private static List<?> castList(Object raw) {
        return raw instanceof List<?> list ? list : List.of();
    }

    private static List<String> castStringList(List<String> raw) {
        return ListUtils.emptyIfNull(raw);
    }
}
