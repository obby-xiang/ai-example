package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.form.ImportPrepareSubmission;
import com.example.configmgr.task.entity.TaskFile;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.springframework.lang.NonNull;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 导入准备提交候选的校验与规范化（{@code start_precheck} 批准时唯一的提交值入口）。
 *
 * <p><b>权威来源</b>：{@code defCodes} 以任务条目为权威，{@code serverFiles} 以当前 UPLOAD 行为权威，
 * 文件身份以 UPLOAD 行的来源文件 {@code originalPath} 为权威；客户端只提供展示型的文件名/大小/类型，
 * 展示字段必须有界，服务端能提供时以服务端为准，且不参与 {@code reportHash}。
 *
 * <p><b>size 契约</b>：客户端 {@code size} 可缺省（缺省不得拒绝）；有值时须有界。规范化时 EXCEL 由同一
 * launch facts 的服务端权威 size 填充（客户端展示值被替换），ZIP 无单文件权威事实时保留有界展示值、
 * 缺省即 {@code null}（不伪造 0）。
 */
final class ImportSubmissionRules {

    private static final String MODE_EXCEL = "EXCEL";

    private static final String MODE_ZIP = "ZIP";

    private static final String UPLOAD = "UPLOAD";

    private static final int MAX_FILE_NAME_LENGTH = 255;

    private static final int MAX_TYPE_LENGTH = 64;

    /**
     * 与 {@code spring.servlet.multipart.max-file-size: 5MB} 同一上限。
     */
    private static final long MAX_FILE_SIZE_BYTES = 5L * 1024 * 1024;

    private ImportSubmissionRules() {
    }

    record Result(boolean pass, String detail, ImportPrepareSubmission submission) {

        static Result rejected(String detail) {
            return new Result(false, detail, null);
        }
    }

    private record RowsResult(@NonNull Map<String, TaskFile> rows, boolean valid) {
    }

    private record FilesResult(@NonNull List<ImportPrepareSubmission.File> files, boolean valid) {
    }

    /**
     * 校验候选并按权威行规范化；任一缺项、混合 fileId、重复编码、越界或禁止字段即拒绝（不产出提交值）。
     */
    static Result validate(ImportPrepareSubmission candidate, List<String> selectedDefCodes,
                           List<TaskFile> uploads, ImportPrecheckFacts.LaunchSnapshot launch, boolean english) {
        if (candidate == null) {
            return Result.rejected(detail(english, "提交内容缺失", "import submission is missing"));
        }
        if (candidate.hasUnknownFields()) {
            return Result.rejected(detail(english, "提交内容包含禁止字段",
                    "import submission contains forbidden fields"));
        }
        String mode = StringUtils.trimToNull(candidate.getMode());
        if (!MODE_EXCEL.equals(mode) && !MODE_ZIP.equals(mode)) {
            return Result.rejected(detail(english, "上传方式只能是 EXCEL 或 ZIP", "mode must be EXCEL or ZIP"));
        }
        List<String> selected = CollectionUtils.emptyIfNull(selectedDefCodes).stream()
                .filter(StringUtils::isNotBlank).distinct().sorted().toList();
        if (CollectionUtils.isEmpty(selected) || launch == null || !launch.isComplete()) {
            return Result.rejected(detail(english, "权威上传事实不完整",
                    "authoritative upload facts are incomplete"));
        }
        if (!hasSameDefCodes(candidate.getDefCodes(), selected)) {
            return Result.rejected(detail(english, "提交的配置项与任务选择不一致",
                    "submitted defCodes do not match the task selection"));
        }
        RowsResult rowsResult = rowsByDefCode(uploads, selected);
        if (!rowsResult.valid()) {
            return Result.rejected(detail(english, "权威上传行不完整或缺少来源文件标识",
                    "authoritative upload rows are incomplete or lack upload identity"));
        }
        Map<String, TaskFile> rowsByCode = rowsResult.rows();
        Map<String, List<String>> groups = uploadGroups(rowsByCode);
        FilesResult filesResult = normalizeFiles(candidate.getFiles(), mode, selected, rowsByCode,
                groups, launch, english);
        if (!filesResult.valid()) {
            return Result.rejected(detail(english, "提交文件与权威上传记录不一致",
                    "submitted files do not match authoritative uploads"));
        }
        List<ImportPrepareSubmission.File> files = filesResult.files();
        if (!hasSameServerFiles(candidate.getServerFiles(), rowsByCode, selected)) {
            return Result.rejected(detail(english, "提交的服务端文件清单与权威上传行不一致",
                    "submitted serverFiles do not match authoritative upload rows"));
        }
        return new Result(true, "", new ImportPrepareSubmission(mode, selected, files,
                authoritativeServerFiles(rowsByCode, selected)));
    }

    private static String detail(boolean english, String zh, String en) {
        return english ? en : zh;
    }

    private static boolean hasSameDefCodes(List<String> candidateCodes, List<String> selected) {
        if (CollectionUtils.isEmpty(candidateCodes)) {
            return false;
        }
        Set<String> seen = new HashSet<>();
        List<String> normalized = new ArrayList<>();
        for (String raw : candidateCodes) {
            String code = StringUtils.trimToNull(raw);
            if (code == null || !seen.add(code)) {
                return false;
            }
            normalized.add(code);
        }
        return normalized.stream().sorted().toList().equals(selected);
    }

    private static RowsResult rowsByDefCode(List<TaskFile> uploads, List<String> selected) {
        Map<String, List<TaskFile>> byCode = new LinkedHashMap<>();
        for (TaskFile upload : CollectionUtils.emptyIfNull(uploads)) {
            if (upload == null || StringUtils.isBlank(upload.getDefCode())
                    || !Strings.CS.equals(UPLOAD, upload.getFileType())) {
                continue;
            }
            byCode.computeIfAbsent(StringUtils.trim(upload.getDefCode()), key -> new ArrayList<>()).add(upload);
        }
        Map<String, TaskFile> rows = new LinkedHashMap<>();
        for (String code : selected) {
            List<TaskFile> matched = byCode.getOrDefault(code, List.of());
            if (CollectionUtils.size(matched) != 1 || StringUtils.isBlank(matched.getFirst().getOriginalPath())) {
                return new RowsResult(Map.of(), false);
            }
            rows.put(code, matched.getFirst());
        }
        return new RowsResult(rows, true);
    }

    private static Map<String, List<String>> uploadGroups(Map<String, TaskFile> rowsByCode) {
        Map<String, List<String>> groups = new LinkedHashMap<>();
        for (Map.Entry<String, TaskFile> entry : rowsByCode.entrySet()) {
            String uploadFileId = StringUtils.trim(entry.getValue().getOriginalPath());
            groups.computeIfAbsent(uploadFileId, key -> new ArrayList<>()).add(entry.getKey());
        }
        groups.values().forEach(codes -> codes.sort(Comparator.naturalOrder()));
        return groups;
    }

    private static FilesResult normalizeFiles(List<ImportPrepareSubmission.File> candidateFiles,
                                              String mode, List<String> selected,
                                              Map<String, TaskFile> rowsByCode,
                                              Map<String, List<String>> groups,
                                              ImportPrecheckFacts.LaunchSnapshot launch,
                                              boolean english) {
        if (CollectionUtils.isEmpty(candidateFiles)) {
            return new FilesResult(List.of(), false);
        }
        for (ImportPrepareSubmission.File file : candidateFiles) {
            if (file == null || !hasBoundedDisplayFields(file)) {
                return new FilesResult(List.of(), false);
            }
        }
        if (MODE_ZIP.equals(mode)) {
            return normalizeZipFiles(candidateFiles, selected, rowsByCode, groups);
        }
        return normalizeExcelFiles(candidateFiles, selected, rowsByCode, launch);
    }

    private static FilesResult normalizeZipFiles(
            List<ImportPrepareSubmission.File> candidateFiles, List<String> selected,
            Map<String, TaskFile> rowsByCode, Map<String, List<String>> groups) {
        if (CollectionUtils.size(groups) != 1 || CollectionUtils.size(candidateFiles) != 1) {
            return new FilesResult(List.of(), false);
        }
        String authorityId = groups.keySet().iterator().next();
        List<String> groupCodes = groups.get(authorityId);
        if (!groupCodes.equals(selected)) {
            return new FilesResult(List.of(), false);
        }
        ImportPrepareSubmission.File file = candidateFiles.getFirst();
        String uploadId = uploadIdentity(file);
        if (uploadId == null || !Strings.CS.equals(uploadId, authorityId)
                || !hasExactCoverage(file.getCoveredDefCodes(), groupCodes)) {
            return new FilesResult(List.of(), false);
        }
        // ZIP 的来源包大小无服务端权威事实：保留有界的客户端展示值，缺省即 null（不得伪造 0）。
        Long displaySize = file.getSize();
        ImportPrepareSubmission.File normalized = new ImportPrepareSubmission.File(authorityId,
                StringUtils.trim(file.getFileName()), displaySize, "zip", groupCodes);
        return new FilesResult(List.of(normalized), true);
    }

    private static FilesResult normalizeExcelFiles(
            List<ImportPrepareSubmission.File> candidateFiles, List<String> selected,
            Map<String, TaskFile> rowsByCode, ImportPrecheckFacts.LaunchSnapshot launch) {
        if (CollectionUtils.size(candidateFiles) > CollectionUtils.size(selected)) {
            return new FilesResult(List.of(), false);
        }
        Map<String, Long> sizes = launchSizes(launch);
        Map<String, ImportPrepareSubmission.File> byDefCode = new LinkedHashMap<>();
        for (ImportPrepareSubmission.File file : candidateFiles) {
            List<String> covered = file.getCoveredDefCodes();
            if (CollectionUtils.size(covered) != 1) {
                return new FilesResult(List.of(), false);
            }
            String defCode = StringUtils.trimToNull(covered.getFirst());
            if (defCode == null || !selected.contains(defCode) || byDefCode.containsKey(defCode)) {
                return new FilesResult(List.of(), false);
            }
            TaskFile row = rowsByCode.get(defCode);
            String uploadId = uploadIdentity(file);
            String authorityId = StringUtils.trimToNull(row == null ? null : row.getOriginalPath());
            if (row == null || uploadId == null || !Strings.CS.equals(uploadId, authorityId)
                    || !Objects.equals(StringUtils.trim(file.getFileName()),
                    StringUtils.trim(StringUtils.defaultString(row.getFileName())))
                    || !sizes.containsKey(defCode)) {
                return new FilesResult(List.of(), false);
            }
            byDefCode.put(defCode, new ImportPrepareSubmission.File(authorityId,
                    StringUtils.trim(StringUtils.defaultString(row.getFileName())), sizes.get(defCode), "xlsx",
                    List.of(defCode)));
        }
        if (!byDefCode.keySet().equals(new HashSet<>(selected))) {
            return new FilesResult(List.of(), false);
        }
        return new FilesResult(selected.stream().map(byDefCode::get).toList(), true);
    }

    private static Map<String, Long> launchSizes(ImportPrecheckFacts.LaunchSnapshot launch) {
        Map<String, Long> sizes = new LinkedHashMap<>();
        for (ImportPrecheckFacts.LaunchFact fact : launch.files()) {
            sizes.putIfAbsent(fact.defCode(), fact.size());
        }
        return sizes;
    }

    private static boolean hasExactCoverage(List<String> candidateCodes, List<String> groupCodes) {
        if (CollectionUtils.isEmpty(candidateCodes)) {
            return false;
        }
        Set<String> seen = new HashSet<>();
        List<String> normalized = new ArrayList<>();
        for (String raw : candidateCodes) {
            String code = StringUtils.trimToNull(raw);
            if (code == null || !seen.add(code)) {
                return false;
            }
            normalized.add(code);
        }
        normalized.sort(Comparator.naturalOrder());
        return normalized.equals(groupCodes);
    }

    /**
     * 候选来源文件身份：{@code fileId}/{@code uploadFileId} 任给其一或同值；两值冲突或都缺失为无效。
     */
    private static String uploadIdentity(ImportPrepareSubmission.File file) {
        String fileId = StringUtils.trimToNull(file.getFileId());
        String uploadFileId = StringUtils.trimToNull(file.getUploadFileId());
        if (fileId != null && uploadFileId != null && !Strings.CS.equals(fileId, uploadFileId)) {
            return null;
        }
        return fileId != null ? fileId : uploadFileId;
    }

    private static boolean hasBoundedDisplayFields(ImportPrepareSubmission.File file) {
        String fileName = StringUtils.trim(file.getFileName());
        String type = StringUtils.trimToNull(file.getType());
        Long size = file.getSize();
        return StringUtils.isNotEmpty(fileName)
                && StringUtils.length(fileName) <= MAX_FILE_NAME_LENGTH
                && (size == null || (size >= 0L && size <= MAX_FILE_SIZE_BYTES))
                && type != null && StringUtils.length(type) <= MAX_TYPE_LENGTH;
    }

    private static boolean hasSameServerFiles(List<ImportPrepareSubmission.ServerFile> candidateServerFiles,
                                              Map<String, TaskFile> rowsByCode, List<String> selected) {
        if (CollectionUtils.isEmpty(candidateServerFiles)
                || CollectionUtils.size(candidateServerFiles) != CollectionUtils.size(selected)) {
            return false;
        }
        Set<String> seen = new HashSet<>();
        for (ImportPrepareSubmission.ServerFile serverFile : candidateServerFiles) {
            if (serverFile == null || serverFile.hasUnknownFields()) {
                return false;
            }
            String defCode = StringUtils.trimToNull(serverFile.getDefCode());
            if (defCode == null || !seen.add(defCode) || !rowsByCode.containsKey(defCode)) {
                return false;
            }
            TaskFile row = rowsByCode.get(defCode);
            String storageKey = StringUtils.trimToNull(serverFile.getStorageKey());
            if (!Strings.CS.equals(UPLOAD, serverFile.getFileType())
                    || !Objects.equals(StringUtils.trim(serverFile.getFileName()),
                    StringUtils.trim(StringUtils.defaultString(row.getFileName())))
                    || !Objects.equals(storageKey, StringUtils.trim(row.getStoragePath()))) {
                return false;
            }
        }
        return seen.equals(new HashSet<>(selected));
    }

    private static List<ImportPrepareSubmission.ServerFile> authoritativeServerFiles(Map<String, TaskFile> rowsByCode,
                                                                                    List<String> selected) {
        List<ImportPrepareSubmission.ServerFile> serverFiles = new ArrayList<>();
        for (String defCode : selected) {
            TaskFile row = rowsByCode.get(defCode);
            serverFiles.add(new ImportPrepareSubmission.ServerFile(defCode,
                    StringUtils.trim(StringUtils.defaultString(row.getFileName())), UPLOAD,
                    StringUtils.trim(row.getStoragePath())));
        }
        return serverFiles;
    }
}
