package com.example.configmgr.file;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.form.ImportPrepareSubmission;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.ConflictException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.common.ResourceNotFoundException;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.RegExUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 两段式配置上传：通用上传（POST /api/files）取得字符串 fileId，配置上传（JSON kind + fileIds +
 * defCodes）校验全部 ID、身份、digest/大小、扩展名、defCode 与 originalName 后 CAS 消费并写 TaskFile。
 *
 * <p>单请求全成或全败：校验失败不写引用、不消费元数据；事务回滚释放消费；提交成功后由 TaskFile
 * 接管字节（EXCEL 直接引用 fileId），只结算并清理元数据；ZIP 解出的条目文件接管字节，zip 原文件
 * 提交后清理。元数据与未消费物理文件按 TTL 清理。
 */
@Slf4j
@Service
public class FileUploadService {

    private static final String UPLOAD = "UPLOAD";

    private static final String KIND_EXCEL = "EXCEL";

    private static final String KIND_ZIP = "ZIP";

    private static final int MAX_NAME_LENGTH = 255;

    private static final ObjectReader UNMATCHED_FACTS_READER = AiJsonUtils.OBJECT_MAPPER.reader()
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private final FileStorageService fileStorage;

    private final FileUploadMetadataStore metadataStore;

    private final TaskFileRepository taskFileRepository;

    private final DefinitionService definitionService;

    public FileUploadService(FileStorageService fileStorage, FileUploadMetadataStore metadataStore,
                             TaskFileRepository taskFileRepository, DefinitionService definitionService) {
        this.fileStorage = fileStorage;
        this.metadataStore = metadataStore;
        this.taskFileRepository = taskFileRepository;
        this.definitionService = definitionService;
    }

    /**
     * 通用上传：保存物理文件、计算摘要并写元数据；元数据失败时删除本次物理文件且不发放 ID。
     */
    public String uploadGeneral(MultipartFile file) throws IOException {
        TenantUser identity = RequestContextUtils.require();
        String originalName = normalizeName(file.getOriginalFilename());
        requireSupportedExtension(originalName);
        StoredFile stored = this.fileStorage.store(file.getInputStream(), originalName);
        try {
            FileStorageService.FileDigest digest = this.fileStorage.digest(stored.key());
            FileUploadMetadataStore.FileUploadMetadata metadata = new FileUploadMetadataStore.FileUploadMetadata(
                    identity.tenantId(), identity.userId(), stored.key(), originalName, digest.size(),
                    digest.sha256(), FileUploadMetadataStore.STATUS_AVAILABLE, null, null, null, null);
            this.metadataStore.save(metadata);
            return stored.key();
        } catch (IOException | RuntimeException ex) {
            this.fileStorage.delete(stored.key());
            throw ex;
        }
    }

    /**
     * 配置上传（JSON kind + fileIds + defCodes）：单请求全成或全败。
     */
    public Map<String, Object> uploadToTask(Task task, String kind, List<String> fileIds, List<String> defCodes)
            throws IOException {
        TenantUser identity = RequestContextUtils.require();
        String normalizedKind = normalizeKind(kind);
        List<String> codes = normalizeDefCodes(defCodes);
        List<String> ids = normalizeFileIds(fileIds);
        validateCounts(normalizedKind, codes, ids);
        Long taskId = task.getId();
        Optional<Map<String, Object>> replay = replayIfSettled(taskId, normalizedKind, ids, codes);
        if (replay.isPresent()) {
            return replay.get();
        }
        UploadPlan plan = KIND_ZIP.equals(normalizedKind)
                ? planZip(taskId, identity, ids.getFirst(), codes)
                : planExcel(taskId, identity, ids, codes);
        return applyPlan(task, normalizedKind, codes, plan);
    }

    /**
     * AI 导入临时引用只读校验：从通用上传元数据与原始字节推导覆盖/摘要，不写 TaskFile/决策/submission。
     * ZIP 必须完整覆盖全部选中 defCodes、无重复/非 Excel/未匹配条目；EXCEL 必须按服务端文件名匹配且恰好覆盖。
     */
    public TempImportPlan validateTempImport(TenantUser identity, String modeRaw, List<String> defCodesRaw,
                                             List<ImportPrepareSubmission.File> candidateFiles) throws IOException {
        String mode = normalizeImportMode(modeRaw);
        List<String> selected = normalizeImportCodes(defCodesRaw);
        if (CollectionUtils.isEmpty(candidateFiles)) {
            throw importRejected("Import submission files are required");
        }
        List<String> fileIds = importFileIds(candidateFiles);
        if (KIND_ZIP.equals(mode)) {
            if (fileIds.size() != 1) {
                throw importRejected("ZIP upload requires exactly one temporary file reference");
            }
            return validateZipTempImport(identity, selected, fileIds.getFirst());
        }
        if (fileIds.size() != selected.size()) {
            throw importRejected("EXCEL upload requires exactly one temporary file per selected configuration");
        }
        return validateExcelTempImport(identity, selected, fileIds);
    }

    private TempImportPlan validateExcelTempImport(TenantUser identity, List<String> selected, List<String> fileIds)
            throws IOException {
        Map<String, FileUploadMetadataStore.FileUploadMetadata> metadataByCode = new LinkedHashMap<>();
        Set<String> seenIds = new LinkedHashSet<>();
        for (String fileId : fileIds) {
            if (!seenIds.add(fileId)) {
                throw importRejected("Duplicate temporary file reference");
            }
            FileUploadMetadataStore.FileUploadMetadata metadata = requireTempMetadata(identity, fileId);
            requireExtension(metadata.originalName(), ".xlsx", KIND_EXCEL);
            verifyBytes(metadata);
            String defCode = matchDefCode(selected, metadata.originalName());
            if (defCode == null) {
                throw importRejected("Temporary Excel file name does not match any selected configuration code");
            }
            if (metadataByCode.putIfAbsent(defCode, metadata) != null) {
                throw importRejected("Multiple temporary files match the same configuration code");
            }
        }
        if (!metadataByCode.keySet().equals(new LinkedHashSet<>(selected))) {
            throw importRejected("Temporary Excel files must cover every selected configuration code");
        }
        List<TempImportFile> files = new ArrayList<>();
        List<ImportPrepareSubmission.File> submissionFiles = new ArrayList<>();
        List<ImportPrepareSubmission.ServerFile> serverFiles = new ArrayList<>();
        for (String code : selected) {
            FileUploadMetadataStore.FileUploadMetadata metadata = metadataByCode.get(code);
            files.add(new TempImportFile(code, metadata.originalName(), metadata.fileId(), metadata.fileId(),
                    metadata));
            submissionFiles.add(new ImportPrepareSubmission.File(metadata.fileId(), metadata.originalName(),
                    metadata.size(), "xlsx", List.of(code)));
            serverFiles.add(new ImportPrepareSubmission.ServerFile(code, metadata.originalName(), UPLOAD,
                    metadata.fileId()));
        }
        ImportPrepareSubmission submission = new ImportPrepareSubmission(KIND_EXCEL, selected, submissionFiles,
                serverFiles);
        return new TempImportPlan(KIND_EXCEL, selected, files, List.copyOf(seenIds), List.of(), submission);
    }

    private TempImportPlan validateZipTempImport(TenantUser identity, List<String> selected, String fileId)
            throws IOException {
        FileUploadMetadataStore.FileUploadMetadata metadata = requireTempMetadata(identity, fileId);
        requireExtension(metadata.originalName(), ".zip", KIND_ZIP);
        verifyBytes(metadata);
        List<ZipEntryData> entries = readZipEntries(this.fileStorage.read(fileId));
        if (CollectionUtils.isEmpty(entries)) {
            throw importRejected("The ZIP archive is empty");
        }
        Map<String, ZipEntryData> byCode = new LinkedHashMap<>();
        for (ZipEntryData entry : entries) {
            if (!Strings.CS.endsWith(StringUtils.lowerCase(entry.name(), Locale.ROOT), ".xlsx")) {
                throw importRejected("The ZIP archive contains non-Excel entries");
            }
            String defCode = matchDefCode(selected, entry.name());
            if (defCode == null) {
                throw importRejected("The ZIP archive contains an entry that matches no selected configuration code");
            }
            if (byCode.putIfAbsent(defCode, entry) != null) {
                throw importRejected("Multiple ZIP entries match the same configuration code");
            }
        }
        if (!byCode.keySet().equals(new LinkedHashSet<>(selected))) {
            throw importRejected("The ZIP archive must cover every selected configuration code");
        }
        List<TempImportFile> files = new ArrayList<>();
        List<String> derivedKeys = new ArrayList<>();
        List<ImportPrepareSubmission.ServerFile> serverFiles = new ArrayList<>();
        try {
            for (String code : selected) {
                ZipEntryData entry = byCode.get(code);
                StoredFile stored = this.fileStorage.store(new ByteArrayInputStream(entry.content()), entry.name());
                derivedKeys.add(stored.key());
                files.add(new TempImportFile(code, entry.name(), stored.key(), fileId, metadata));
                serverFiles.add(new ImportPrepareSubmission.ServerFile(code, entry.name(), UPLOAD, stored.key()));
            }
        } catch (IOException | RuntimeException ex) {
            derivedKeys.forEach(this.fileStorage::delete);
            throw ex;
        }
        ImportPrepareSubmission.File submissionFile = new ImportPrepareSubmission.File(fileId, metadata.originalName(),
                metadata.size(), "zip", selected);
        ImportPrepareSubmission submission = new ImportPrepareSubmission(KIND_ZIP, selected,
                List.of(submissionFile), serverFiles);
        return new TempImportPlan(KIND_ZIP, selected, files, List.of(fileId), List.copyOf(derivedKeys), submission);
    }

    private FileUploadMetadataStore.FileUploadMetadata requireTempMetadata(TenantUser identity, String fileId)
            throws IOException {
        Optional<FileUploadMetadataStore.FileUploadMetadata> found = this.metadataStore.find(identity.tenantId(),
                identity.userId(), fileId);
        if (found.isEmpty()) {
            throw importRejected("Unknown or expired temporary file reference");
        }
        FileUploadMetadataStore.FileUploadMetadata metadata = found.get();
        if (metadata.tenantId() != identity.tenantId() || metadata.userId() != identity.userId()
                || ObjectUtils.notEqual(fileId, metadata.fileId())) {
            throw importRejected("Temporary file reference does not belong to the current identity");
        }
        if (!FileUploadMetadataStore.STATUS_AVAILABLE.equals(metadata.status())
                && !FileUploadMetadataStore.STATUS_CONSUMING.equals(metadata.status())) {
            throw importRejected("Temporary file reference is not consumable");
        }
        return metadata;
    }

    private List<String> importFileIds(List<ImportPrepareSubmission.File> candidateFiles) {
        List<String> fileIds = new ArrayList<>();
        for (ImportPrepareSubmission.File file : candidateFiles) {
            if (file == null) {
                throw importRejected("Import submission file reference is missing");
            }
            String fileId = StringUtils.trimToNull(file.getFileId());
            String uploadFileId = StringUtils.trimToNull(file.getUploadFileId());
            if (fileId != null && uploadFileId != null && !Strings.CS.equals(fileId, uploadFileId)) {
                throw importRejected("Import submission file reference conflicts");
            }
            String resolved = fileId != null ? fileId : uploadFileId;
            if (resolved == null) {
                throw importRejected("Import submission file reference is missing");
            }
            if (fileIds.contains(resolved)) {
                throw importRejected("Duplicate temporary file reference");
            }
            fileIds.add(resolved);
        }
        return fileIds;
    }

    private static String normalizeImportMode(String raw) {
        String mode = StringUtils.upperCase(StringUtils.trimToEmpty(raw), Locale.ROOT);
        if (!KIND_EXCEL.equals(mode) && !KIND_ZIP.equals(mode)) {
            throw importRejected("Upload mode must be EXCEL or ZIP");
        }
        return mode;
    }

    private static List<String> normalizeImportCodes(List<String> rawCodes) {
        if (CollectionUtils.isEmpty(rawCodes)) {
            throw importRejected("defCodes is required");
        }
        Set<String> codes = new LinkedHashSet<>();
        for (String raw : rawCodes) {
            String code = StringUtils.trimToNull(raw);
            if (code == null) {
                throw importRejected("defCodes must not contain blank configuration codes");
            }
            codes.add(code);
        }
        List<String> sorted = new ArrayList<>(codes);
        sorted.sort(String::compareTo);
        return sorted;
    }

    private static CodedIllegalArgumentException importRejected(String message) {
        return new CodedIllegalArgumentException(ErrorCodes.BAD_REQUEST, message);
    }

    /**
     * 事务内消费当前临时引用并复核原始字节未变化；AVAILABLE 或同目标 CONSUMING 可被接管。
     */
    public List<ConsumedTemp> consumeTempImport(TenantUser identity, TempImportPlan plan, long taskId,
                                                String batchId) {
        List<ConsumedTemp> consumed = new ArrayList<>();
        Set<String> handled = new LinkedHashSet<>();
        for (TempImportFile file : plan.files()) {
            String originalId = file.originalPath();
            String defKey = KIND_ZIP.equals(plan.mode()) ? StringUtils.join(plan.defCodes(), ",") : file.defCode();
            String key = originalId + "|" + defKey;
            if (!handled.add(key)) {
                continue;
            }
            FileUploadMetadataStore.FileUploadMetadata metadata;
            try {
                metadata = requireTempMetadata(identity, originalId);
                verifyBytes(metadata);
            } catch (IOException ex) {
                log.warn("Temporary upload bytes unavailable before formal persistence fileId={}", originalId, ex);
                throw importRejected("Temporary upload bytes are unavailable");
            }
            FileUploadMetadataStore.ConsumeResult result = this.metadataStore.consumeForImport(metadata, taskId,
                    defKey, plan.mode(), batchId);
            if (result.outcome() != FileUploadMetadataStore.ConsumeResult.Outcome.CONSUMED) {
                throw new ConflictException(ErrorCodes.BAD_REQUEST,
                        "Temporary upload reference is unavailable or used by another target");
            }
            consumed.add(new ConsumedTemp(metadata, defKey));
        }
        return consumed;
    }

    /**
     * 事务内写正式 TaskFile：旧 storageKey 仅在提交后删除；新临时/派生文件回滚时删除。
     */
    public void writeTempTaskFiles(TempImportPlan plan, long taskId) {
        String unmatchedJson = KIND_ZIP.equals(plan.mode()) ? unmatchedJson(List.of()) : null;
        for (TempImportFile file : plan.files()) {
            Optional<TaskFile> existing = this.taskFileRepository
                    .findByTaskIdAndDefCodeAndFileType(taskId, file.defCode(), UPLOAD);
            TaskFile taskFile = existing.orElseGet(TaskFile::new);
            String previousKey = existing.map(TaskFile::getStoragePath).orElse(null);
            taskFile.setTaskId(taskId);
            taskFile.setDefCode(file.defCode());
            taskFile.setFileType(UPLOAD);
            taskFile.setStoragePath(file.storageKey());
            taskFile.setOriginalPath(file.originalPath());
            taskFile.setFileName(file.fileName());
            taskFile.setUnmatchedFilesJson(unmatchedJson);
            this.taskFileRepository.saveAndFlush(taskFile);
            if (ObjectUtils.notEqual(previousKey, file.storageKey())) {
                this.fileStorage.deleteAfterRollback(file.storageKey());
            }
            if (previousKey != null && ObjectUtils.notEqual(previousKey, file.storageKey())) {
                this.fileStorage.deleteAfterCommit(previousKey);
            }
        }
    }

    /**
     * 提交成功后结算临时元数据（保留已接管正式字节）并删除 ZIP 原始临时文件。
     */
    public void registerTempSettlement(TempImportPlan plan, List<ConsumedTemp> consumed, long taskId,
                                       String batchId) {
        Runnable commit = () -> {
            for (ConsumedTemp item : consumed) {
                try {
                    this.metadataStore.settleAndDelete(item.metadata(), taskId, item.defKey(), batchId);
                } catch (RuntimeException ex) {
                    log.warn("Import temporary metadata settlement failed after commit fileId={} defKey={} (TTL fallback)",
                            item.metadata().fileId(), item.defKey(), ex);
                }
            }
            if (KIND_ZIP.equals(plan.mode())) {
                try {
                    this.fileStorage.delete(plan.originalFileIds().getFirst());
                } catch (RuntimeException ex) {
                    log.warn("Import ZIP temporary file cleanup failed after commit fileId={} (TTL/orphan fallback)",
                            plan.originalFileIds().getFirst(), ex);
                }
            }
        };
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            commit.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                commit.run();
            }
        });
    }

    public void releaseTempConsumed(List<ConsumedTemp> consumed, long taskId, String batchId) {
        for (ConsumedTemp item : consumed) {
            this.metadataStore.release(item.metadata(), taskId, batchId);
        }
    }

    public record TempImportFile(String defCode, String fileName, String storageKey, String originalPath,
                                 FileUploadMetadataStore.FileUploadMetadata metadata) {
    }

    public record TempImportPlan(String mode, List<String> defCodes, List<TempImportFile> files,
                                 List<String> originalFileIds, List<String> derivedKeys,
                                 ImportPrepareSubmission submission) {
    }

    public record ConsumedTemp(FileUploadMetadataStore.FileUploadMetadata metadata, String defKey) {
    }

    private UploadPlan planExcel(long taskId, TenantUser identity, List<String> ids, List<String> codes)
            throws IOException {
        List<PlannedFile> planned = new ArrayList<>();
        Set<String> seenDefCodes = new LinkedHashSet<>();
        for (String fileId : ids) {
            FileUploadMetadataStore.FileUploadMetadata metadata = requireMetadata(identity, fileId);
            requireExtension(metadata.originalName(), ".xlsx", KIND_EXCEL);
            verifyBytes(metadata);
            String defCode = matchDefCode(codes, metadata.originalName());
            if (defCode == null) {
                throw new CodedIllegalArgumentException(ErrorCodes.BAD_REQUEST,
                        "Could not match a configuration code from the file name: " + metadata.originalName());
            }
            if (!seenDefCodes.add(defCode)) {
                throw new ConflictException(ErrorCodes.BAD_REQUEST,
                        "Multiple files match the same configuration code: " + defCode);
            }
            planned.add(new PlannedFile(defCode, metadata.originalName(), fileId, fileId, metadata));
        }
        return new UploadPlan(planned, List.of(), null, null);
    }

    private UploadPlan planZip(long taskId, TenantUser identity, String fileId, List<String> codes)
            throws IOException {
        FileUploadMetadataStore.FileUploadMetadata metadata = requireMetadata(identity, fileId);
        requireExtension(metadata.originalName(), ".zip", KIND_ZIP);
        verifyBytes(metadata);
        List<ZipEntryData> entries = readZipEntries(this.fileStorage.read(fileId));
        List<PlannedFile> planned = new ArrayList<>();
        List<String> unmatched = new ArrayList<>();
        Set<String> seenDefCodes = new LinkedHashSet<>();
        List<String> extracted = new ArrayList<>();
        try {
            for (ZipEntryData entry : entries) {
                if (!Strings.CS.endsWith(StringUtils.lowerCase(entry.name(), Locale.ROOT), ".xlsx")) {
                    unmatched.add(entry.name() + "（非 Excel 文件）");
                    continue;
                }
                String defCode = matchDefCode(codes, entry.name());
                if (defCode == null) {
                    unmatched.add(entry.name() + "（无法匹配配置编码）");
                    continue;
                }
                if (!seenDefCodes.add(defCode)) {
                    throw new ConflictException(ErrorCodes.BAD_REQUEST,
                            "Multiple ZIP entries match the same configuration code: " + defCode);
                }
                StoredFile stored = this.fileStorage.store(new ByteArrayInputStream(entry.content()), entry.name());
                extracted.add(stored.key());
                planned.add(new PlannedFile(defCode, entry.name(), stored.key(), fileId, metadata));
            }
        } catch (IOException | RuntimeException ex) {
            extracted.forEach(this.fileStorage::delete);
            throw ex;
        }
        if (planned.isEmpty()) {
            throw new CodedIllegalArgumentException(ErrorCodes.BAD_REQUEST,
                    "The ZIP archive contains no matchable files; unmatched: " + unmatched);
        }
        return new UploadPlan(planned, unmatched, fileId, metadata);
    }

    private Map<String, Object> applyPlan(Task task, String kind, List<String> codes, UploadPlan plan)
            throws IOException {
        long taskId = task.getId();
        String batchId = UUID.randomUUID().toString();
        List<Consumed> consumed = new ArrayList<>();
        boolean oldSync = TransactionSynchronizationManager.isSynchronizationActive();
        try {
            consumeAll(plan, taskId, kind, batchId, consumed);
            writeTaskFiles(taskId, plan);
        } catch (DataIntegrityViolationException ex) {
            releaseConsumed(consumed, taskId, batchId);
            deleteExtractedOnFailure(plan);
            log.warn("Upload persistence failed because task is unavailable taskId={}", taskId, ex);
            throw ResourceNotFoundException.of("Task", taskId, ex);
        } catch (RuntimeException ex) {
            releaseConsumed(consumed, taskId, batchId);
            deleteExtractedOnFailure(plan);
            throw ex;
        }
        registerSettlement(plan, consumed, taskId, batchId, oldSync);
        return response(plan, kind);
    }

    private void consumeAll(UploadPlan plan, long taskId, String kind, String batchId, List<Consumed> consumed) {
        Set<String> handled = new LinkedHashSet<>();
        for (PlannedFile file : plan.files()) {
            String defKey = defKeyFor(plan, file, kind);
            String metadataKey = file.metadata().fileId() + "|" + defKey;
            if (!handled.add(metadataKey)) {
                continue;
            }
            FileUploadMetadataStore.ConsumeResult result = this.metadataStore.consume(file.metadata(), taskId,
                    defKey, kind, batchId);
            switch (result.outcome()) {
                case CONSUMED -> consumed.add(new Consumed(file.metadata(), defKey));
                case ALREADY_SETTLED, SAME_TARGET_IN_PROGRESS -> {
                    if (!matchesExisting(taskId, file, plan, kind)) {
                        throw new ConflictException(ErrorCodes.BAD_REQUEST,
                                "File reference is already being used by another target: " + file.metadata().fileId());
                    }
                }
                case IDENTITY -> throw new CodedIllegalArgumentException(ErrorCodes.BAD_REQUEST,
                        "File reference does not belong to the current identity");
                default -> throw new ConflictException(ErrorCodes.BAD_REQUEST,
                        "File reference is unavailable, expired or used by another target");
            }
        }
    }

    private static String defKeyFor(UploadPlan plan, PlannedFile file, String kind) {
        if (!KIND_ZIP.equals(kind)) {
            return file.defCode();
        }
        return StringUtils.join(plan.files().stream().map(PlannedFile::defCode).distinct().sorted().toList(), ",");
    }

    private boolean matchesExisting(long taskId, PlannedFile file, UploadPlan plan, String kind) {
        if (KIND_ZIP.equals(kind)) {
            return CollectionUtils.isNotEmpty(this.taskFileRepository.findByTaskIdAndFileTypeAndOriginalPath(taskId,
                    UPLOAD, file.metadata().fileId()));
        }
        return CollectionUtils.isNotEmpty(this.taskFileRepository.findByTaskIdAndFileTypeAndStoragePath(taskId, UPLOAD,
                file.metadata().fileId()));
    }

    private void writeTaskFiles(long taskId, UploadPlan plan) {
        String unmatchedJson = plan.zipMetadata() == null ? null : unmatchedJson(plan.unmatched());
        for (PlannedFile file : plan.files()) {
            Optional<TaskFile> existing = this.taskFileRepository
                    .findByTaskIdAndDefCodeAndFileType(taskId, file.defCode(), UPLOAD);
            TaskFile tf = existing.orElseGet(TaskFile::new);
            String previousKey = existing.map(TaskFile::getStoragePath).orElse(null);
            tf.setTaskId(taskId);
            tf.setDefCode(file.defCode());
            tf.setFileType(UPLOAD);
            tf.setStoragePath(file.storageKey());
            tf.setOriginalPath(file.originalPath());
            tf.setFileName(file.fileName());
            tf.setUnmatchedFilesJson(unmatchedJson);
            this.taskFileRepository.save(tf);
            if (previousKey != null && ObjectUtils.notEqual(previousKey, file.storageKey())) {
                this.fileStorage.deleteAfterCommit(previousKey);
            }
        }
    }

    private static String unmatchedJson(List<String> unmatched) {
        try {
            return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(unmatched);
        } catch (Exception ex) {
            log.warn("Failed to serialize ZIP upload unmatched file facts count={}", unmatched.size(), ex);
            throw new IllegalStateException("ZIP upload unmatched files could not be serialized", ex);
        }
    }

    private void registerSettlement(UploadPlan plan, List<Consumed> consumed, long taskId, String batchId,
                                    boolean syncActive) {
        Runnable commit = () -> {
            for (Consumed item : consumed) {
                this.metadataStore.settleAndDelete(item.metadata(), taskId, item.defKey(), batchId);
            }
            if (plan.zipMetadata() != null) {
                this.fileStorage.delete(plan.zipFileId());
            }
        };
        if (!syncActive) {
            commit.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                commit.run();
            }

            @Override
            public void afterCompletion(int status) {
                if (status != TransactionSynchronization.STATUS_COMMITTED) {
                    releaseConsumed(consumed, taskId, batchId);
                    deleteExtractedOnFailure(plan);
                }
            }
        });
    }

    private void releaseConsumed(List<Consumed> consumed, long taskId, String batchId) {
        for (Consumed item : consumed) {
            this.metadataStore.release(item.metadata(), taskId, batchId);
        }
    }

    private void deleteExtractedOnFailure(UploadPlan plan) {
        if (plan.zipMetadata() == null) {
            return;
        }
        for (PlannedFile file : plan.files()) {
            this.fileStorage.delete(file.storageKey());
        }
    }

    private Map<String, Object> response(UploadPlan plan, String kind) {
        List<Map<String, String>> matched = new ArrayList<>();
        for (PlannedFile file : plan.files()) {
            matched.add(Map.of("defCode", file.defCode(), "fileName", file.fileName()));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        if (!KIND_ZIP.equals(kind)) {
            result.put("defCode", plan.files().getFirst().defCode());
            result.put("fileName", plan.files().getFirst().fileName());
        }
        putUploadFileId(result, plan.files().stream().map(PlannedFile::originalPath).toList());
        result.put("matchedFiles", matched);
        result.put("unmatchedFiles", plan.unmatched());
        result.put("count", matched.size());
        return result;
    }

    /**
     * 上传结果携带来源上传文件标识（第一段 {@code fileId}，与 TaskFile.uploadFileId 同源）：
     * 单次上传只有一个来源文件时输出，供同页 UNKNOWN 对账与提交值身份使用。
     */
    private static void putUploadFileId(Map<String, Object> result, List<String> uploadFileIds) {
        List<String> distinct = uploadFileIds.stream().filter(StringUtils::isNotBlank).distinct().toList();
        if (CollectionUtils.size(distinct) == 1) {
            result.put("fileId", distinct.getFirst());
        }
    }

    private Optional<Map<String, Object>> replayIfSettled(long taskId, String kind, List<String> ids,
                                                          List<String> codes) {
        List<Map<String, String>> matched = new ArrayList<>();
        List<String> uploadFileIds = new ArrayList<>();
        TaskFile firstRow = null;
        for (String fileId : ids) {
            List<TaskFile> rows = replayRows(taskId, kind, fileId);
            if (CollectionUtils.isEmpty(rows)) {
                return Optional.empty();
            }
            for (TaskFile row : rows) {
                if (ObjectUtils.notEqual(taskId, row.getTaskId())) {
                    throw new ConflictException(ErrorCodes.BAD_REQUEST,
                            "File reference belongs to another task");
                }
                if (!codes.contains(row.getDefCode())) {
                    throw new ConflictException(ErrorCodes.BAD_REQUEST,
                            "File reference was already used for another configuration code");
                }
                if (firstRow == null) {
                    firstRow = row;
                }
                uploadFileIds.add(row.getOriginalPath());
                matched.add(Map.of("defCode", row.getDefCode(),
                        "fileName", StringUtils.defaultString(row.getFileName())));
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        if (!KIND_ZIP.equals(kind)) {
            Map<String, String> first = matched.getFirst();
            result.put("defCode", first.get("defCode"));
            result.put("fileName", first.get("fileName"));
        }
        putUploadFileId(result, uploadFileIds);
        result.put("matchedFiles", matched);
        result.put("unmatchedFiles", KIND_ZIP.equals(kind) ? replayUnmatchedFiles(firstRow) : List.of());
        result.put("count", matched.size());
        return Optional.of(result);
    }

    private static List<String> replayUnmatchedFiles(TaskFile row) {
        String originalPath = row == null ? null : row.getOriginalPath();
        String json = row == null ? null : row.getUnmatchedFilesJson();
        if (StringUtils.isBlank(json)) {
            log.warn("ZIP upload replay unmatched facts are missing originalPath={}", originalPath);
            throw new IllegalStateException("ZIP upload replay unmatched facts are missing");
        }
        JsonNode root;
        try {
            root = UNMATCHED_FACTS_READER.readValue(json, JsonNode.class);
        } catch (Exception ex) {
            log.warn("ZIP upload replay unmatched facts are unreadable originalPath={}", originalPath, ex);
            throw new IllegalStateException("ZIP upload replay unmatched facts are unreadable", ex);
        }
        if (root == null || !root.isArray()) {
            log.warn("ZIP upload replay unmatched facts must be a JSON string array originalPath={} nodeType={}",
                    originalPath, root == null ? "null" : root.getNodeType());
            throw new IllegalStateException("ZIP upload replay unmatched facts must be a JSON string array");
        }
        List<String> unmatched = new ArrayList<>(root.size());
        for (int index = 0; index < root.size(); index++) {
            JsonNode element = root.get(index);
            if (element == null || !element.isTextual() || StringUtils.isBlank(element.asText())) {
                log.warn("ZIP upload replay unmatched facts contain invalid element originalPath={} index={}",
                        originalPath, index);
                throw new IllegalStateException("ZIP upload replay unmatched facts contain invalid element");
            }
            unmatched.add(element.asText());
        }
        return List.copyOf(unmatched);
    }

    /**
     * 同目标重放的行必须同时满足 taskId + defCode + kind + 文件引用一致：
     * EXCEL 行 {@code storagePath == fileId && originalPath == fileId}；ZIP 行 {@code originalPath == fileId}
     * 且条目已解出到独立存储键（{@code storagePath != fileId}），因此两种 kind 不会互相命中。
     */
    private List<TaskFile> replayRows(long taskId, String kind, String fileId) {
        List<TaskFile> candidates = KIND_ZIP.equals(kind)
                ? this.taskFileRepository.findByTaskIdAndFileTypeAndOriginalPath(taskId, UPLOAD, fileId)
                : this.taskFileRepository.findByTaskIdAndFileTypeAndStoragePath(taskId, UPLOAD, fileId);
        if (CollectionUtils.isEmpty(candidates)) {
            return List.of();
        }
        List<TaskFile> matched = new ArrayList<>();
        for (TaskFile row : candidates) {
            if (row == null || ObjectUtils.notEqual(taskId, row.getTaskId())) {
                continue;
            }
            if (KIND_ZIP.equals(kind)) {
                if (Strings.CS.equals(fileId, row.getOriginalPath())
                        && StringUtils.isNotBlank(row.getStoragePath())
                        && ObjectUtils.notEqual(fileId, row.getStoragePath())) {
                    matched.add(row);
                }
            } else if (Strings.CS.equals(fileId, row.getStoragePath())
                    && Strings.CS.equals(fileId, row.getOriginalPath())) {
                matched.add(row);
            }
        }
        return matched;
    }

    private FileUploadMetadataStore.FileUploadMetadata requireMetadata(TenantUser identity, String fileId) {
        Optional<FileUploadMetadataStore.FileUploadMetadata> found = this.metadataStore.find(identity.tenantId(),
                identity.userId(), fileId);
        if (found.isEmpty()) {
            throw new ConflictException(ErrorCodes.BAD_REQUEST,
                    "Unknown or expired file reference");
        }
        FileUploadMetadataStore.FileUploadMetadata metadata = found.get();
        if (metadata.tenantId() != identity.tenantId() || metadata.userId() != identity.userId()
                || ObjectUtils.notEqual(fileId, metadata.fileId())) {
            throw new CodedIllegalArgumentException(ErrorCodes.BAD_REQUEST,
                    "File reference does not belong to the current identity");
        }
        if (!FileUploadMetadataStore.STATUS_AVAILABLE.equals(metadata.status())
                && !FileUploadMetadataStore.STATUS_CONSUMING.equals(metadata.status())) {
            throw new ConflictException(ErrorCodes.BAD_REQUEST, "File reference is not consumable");
        }
        return metadata;
    }

    private void verifyBytes(FileUploadMetadataStore.FileUploadMetadata metadata) throws IOException {
        FileStorageService.FileDigest actual;
        try {
            actual = this.fileStorage.digest(metadata.fileId());
        } catch (IOException | RuntimeException ex) {
            log.warn("Uploaded file bytes are unavailable fileId={}", metadata.fileId(), ex);
            throw new CodedIllegalArgumentException(ErrorCodes.BAD_REQUEST,
                    "Uploaded file is missing or unreadable");
        }
        if (actual.size() != metadata.size() || ObjectUtils.notEqual(actual.sha256(), metadata.digest())) {
            throw new CodedIllegalArgumentException(ErrorCodes.BAD_REQUEST,
                    "Uploaded file content does not match its metadata");
        }
    }

    private void validateCounts(String kind, List<String> codes, List<String> ids) {
        if (KIND_ZIP.equals(kind) && ids.size() != 1) {
            throw new CodedIllegalArgumentException(ErrorCodes.BAD_REQUEST,
                    "ZIP upload requires exactly one fileId");
        }
        if (!KIND_EXCEL.equals(kind)) {
            return;
        }
        if (codes.size() == 1 && ids.size() != 1) {
            throw new CodedIllegalArgumentException(ErrorCodes.BAD_REQUEST,
                    "Single configuration EXCEL upload requires exactly one fileId");
        }
        if (ids.size() > codes.size()) {
            throw new CodedIllegalArgumentException(ErrorCodes.BAD_REQUEST,
                    "EXCEL fileIds exceed the selected configuration count");
        }
    }

    private static String normalizeKind(String kind) {
        String normalized = StringUtils.upperCase(StringUtils.trimToEmpty(kind), Locale.ROOT);
        if (!KIND_EXCEL.equals(normalized) && !KIND_ZIP.equals(normalized)) {
            throw new CodedIllegalArgumentException(ErrorCodes.BAD_REQUEST,
                    "kind must be EXCEL or ZIP");
        }
        return normalized;
    }

    private List<String> normalizeDefCodes(List<String> requested) {
        if (CollectionUtils.isEmpty(requested)) {
            throw new CodedIllegalArgumentException(ErrorCodes.BAD_REQUEST,
                    "defCodes is required: send the currently selected configuration codes");
        }
        List<String> codes = new ArrayList<>();
        for (String raw : requested) {
            String code = StringUtils.trimToNull(raw);
            if (code == null) {
                throw new CodedIllegalArgumentException(ErrorCodes.BAD_REQUEST,
                        "defCodes must not contain blank configuration codes");
            }
            if (codes.contains(code)) {
                continue;
            }
            assertDefinitionExists(code);
            codes.add(code);
        }
        return codes;
    }

    private static List<String> normalizeFileIds(List<String> requested) {
        if (CollectionUtils.isEmpty(requested)) {
            throw new CodedIllegalArgumentException(ErrorCodes.BAD_REQUEST, "fileIds is required");
        }
        List<String> ids = new ArrayList<>();
        for (String raw : requested) {
            String id = StringUtils.trimToNull(raw);
            if (id == null || !ids.add(id)) {
                throw new CodedIllegalArgumentException(ErrorCodes.BAD_REQUEST,
                        "fileIds must not contain blank or duplicate references");
            }
        }
        return ids;
    }

    private void assertDefinitionExists(String code) {
        try {
            this.definitionService.findByCode(code);
        } catch (ResourceNotFoundException ex) {
            log.warn("Upload rejected for unknown configuration code defCode={}", code, ex);
            throw new CodedIllegalArgumentException(ErrorCodes.BAD_REQUEST,
                    "defCodes contains an unknown configuration code: " + code, ex);
        }
    }

    private static String normalizeName(String raw) {
        String name = StringUtils.defaultIfBlank(StringUtils.trim(raw), "upload.xlsx");
        if (name.length() > MAX_NAME_LENGTH) {
            throw new CodedIllegalArgumentException(ErrorCodes.BAD_REQUEST,
                    "File name is too long; maximum length is " + MAX_NAME_LENGTH);
        }
        return name;
    }

    private static void requireSupportedExtension(String name) {
        String lower = StringUtils.lowerCase(name, Locale.ROOT);
        if (!Strings.CS.endsWith(lower, ".xlsx") && !Strings.CS.endsWith(lower, ".zip")) {
            throw new CodedIllegalArgumentException(ErrorCodes.FILE_TYPE_UNSUPPORTED,
                    "Only .xlsx or .zip files are supported");
        }
    }

    private static void requireExtension(String name, String expected, String kind) {
        String lower = StringUtils.lowerCase(name, Locale.ROOT);
        if (!Strings.CS.endsWith(lower, expected)) {
            throw new CodedIllegalArgumentException(ErrorCodes.FILE_TYPE_UNSUPPORTED,
                    "Upload kind " + kind + " requires a " + expected + " file");
        }
    }

    private static String matchDefCode(List<String> defCodes, String filename) {
        String base = StringUtils.upperCase(RegExUtils.replaceAll(filename, "(?i)\\.xlsx?$", ""), Locale.ROOT);
        String best = null;
        int bestLen = 0;
        for (String defCode : defCodes) {
            String code = StringUtils.upperCase(defCode, Locale.ROOT);
            if (Strings.CS.equals(base, code) || Strings.CS.startsWith(base, code + "_")
                    || Strings.CS.startsWith(base, code + "-")) {
                if (StringUtils.length(code) > bestLen) {
                    best = defCode;
                    bestLen = StringUtils.length(code);
                }
            }
        }
        return best;
    }

    private static List<ZipEntryData> readZipEntries(byte[] zipBytes) throws IOException {
        List<ZipEntryData> utf8 = extractZip(zipBytes, StandardCharsets.UTF_8);
        for (ZipEntryData entry : utf8) {
            if (Strings.CS.contains(entry.name(), "\uFFFD")) {
                return extractZip(zipBytes, Charset.forName("GBK"));
            }
        }
        return utf8;
    }

    private static List<ZipEntryData> extractZip(byte[] zipBytes, Charset charset) throws IOException {
        List<ZipEntryData> result = new ArrayList<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes), charset)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (!entry.isDirectory()) {
                    result.add(new ZipEntryData(entry.getName(), zis.readAllBytes()));
                }
                zis.closeEntry();
            }
        }
        return result;
    }

    private record PlannedFile(String defCode, String fileName, String storageKey, String originalPath,
                               FileUploadMetadataStore.FileUploadMetadata metadata) {
    }

    private record UploadPlan(List<PlannedFile> files, List<String> unmatched, String zipFileId,
                              FileUploadMetadataStore.FileUploadMetadata zipMetadata) {
    }

    private record Consumed(FileUploadMetadataStore.FileUploadMetadata metadata, String defKey) {
    }

    private record ZipEntryData(String name, byte[] content) {
    }
}
